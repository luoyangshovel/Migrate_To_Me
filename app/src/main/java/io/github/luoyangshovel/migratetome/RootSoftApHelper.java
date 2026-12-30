package io.github.luoyangshovel.migratetome;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Root app_process helper used to host the Wi-Fi SoftAP for Phone Clone's "new phone" role on non-Huawei ROMs.
 *
 * Why needed: the stock Nearby AAR path calls WifiManager.setWifiApConfiguration (requires privileged permission)
 * and ConnectivityManager.startTethering (which fails to bring up IP/DHCP on this ROM). Here we call IWifiManager
 * directly from uid 0, assign a static gateway IPv4 on the new AP interface, and serve DHCP ourselves so the old
 * phone gets a lease and reaches the clone server at the gateway address.
 */
public class RootSoftApHelper {
    private static final String PKG = "com.hicloud.android.clone";
    private static final String PID_FILE = "/data/local/tmp/mtm_softap_dhcp.pid";
    private static final String GW_IP = "192.168.43.1";
    private static final String BROADCAST_IP = "192.168.43.255";

    private static volatile DatagramSocket sDhcpSocket;
    private static final ConcurrentHashMap<String, Integer> sMacToHost = new ConcurrentHashMap<>();
    private static final Set<Integer> sUsedHosts = ConcurrentHashMap.newKeySet();
    private static volatile int sNextHost = 100;

    public static void main(String[] args) {
        try {
            if (args == null || args.length == 0) {
                System.out.println("MTM_AP_FAIL usage");
                System.out.flush();
                System.exit(2);
            }
            String cmd = args[0];
            if ("stop".equals(cmd)) {
                doStop();
                System.out.println("MTM_AP_STOPPED");
                System.out.flush();
                System.exit(0);
            } else if ("daemon".equals(cmd)) {
                String ssid = args.length > 1 ? args[1] : null;
                String pwd = args.length > 2 ? args[2] : null;
                if (ssid == null || ssid.isEmpty() || pwd == null || pwd.length() < 8) {
                    System.out.println("MTM_AP_FAIL bad ssid/pwd");
                    System.out.flush();
                    System.exit(2);
                }
                doStartDaemon(ssid, pwd);
                return; // non-daemon DHCP thread keeps JVM alive
            } else {
                System.out.println("MTM_AP_FAIL unknown cmd");
                System.out.flush();
                System.exit(2);
            }
        } catch (Throwable t) {
            System.out.println("MTM_AP_FAIL exc=" + t);
            t.printStackTrace(System.out);
            System.out.flush();
            System.exit(1);
        }
    }

    private static Object getWifiService() throws Exception {
        android.os.IBinder b = (android.os.IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "wifi");
        Object svc = Class.forName("android.net.wifi.IWifiManager$Stub")
                .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, b);
        return svc;
    }

    private static int getApState(Object svc) throws Exception {
        return (Integer) Class.forName("android.net.wifi.IWifiManager")
                .getMethod("getWifiApEnabledState").invoke(svc);
    }

    private static int killOldDaemon() {
        int me = android.os.Process.myPid();
        int killed = -1;
        try {
            File pf = new File(PID_FILE);
            if (pf.exists()) {
                try (BufferedReader br = new BufferedReader(new FileReader(pf))) {
                    String line = br.readLine();
                    if (line != null) {
                        int old = Integer.parseInt(line.trim());
                        if (old > 0 && old != me) {
                            Runtime.getRuntime().exec(new String[]{"/system/bin/kill", "-9", String.valueOf(old)}).waitFor();
                            killed = old;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return killed;
    }

    private static void writePidFile() {
        try (FileWriter w = new FileWriter(PID_FILE)) {
            w.write(String.valueOf(android.os.Process.myPid()));
            w.flush();
        } catch (Throwable ignored) {}
    }

    private static void doStop() throws Exception {
        killOldDaemon();
        cleanupPolicyRoutes();
        try { new File(PID_FILE).delete(); } catch (Throwable ignored) {}
        Object svc = getWifiService();
        Class<?> iface = Class.forName("android.net.wifi.IWifiManager");
        try {
            iface.getMethod("stopSoftAp").invoke(svc);
        } catch (Throwable t) {
            System.out.println("MTM_AP_WARN stopSoftAp " + t);
        }
        // Re-enable STA Wi-Fi so normal Wi-Fi scanning/usage is restored afterwards.
        try {
            iface.getMethod("setWifiEnabled", String.class, boolean.class).invoke(svc, PKG, true);
        } catch (Throwable t) {
            System.out.println("MTM_AP_WARN setWifiEnabled " + t);
        }
        Thread.sleep(1500);
    }

    private static Set<String> netIfNames() {
        Set<String> out = new HashSet<>();
        String[] list = new File("/sys/class/net").list();
        if (list != null) out.addAll(Arrays.asList(list));
        return out;
    }

    private static void doStartDaemon(String ssid, String pwd) throws Exception {
        killOldDaemon();
        Object svc = getWifiService();
        Class<?> iface = Class.forName("android.net.wifi.IWifiManager");

        // Stop any leftover SoftAP from previous attempts.
        try {
            int prev = getApState(svc);
            if (prev == 12 || prev == 13) {
                iface.getMethod("stopSoftAp").invoke(svc);
                for (int i = 0; i < 20; i++) {
                    Thread.sleep(200);
                    if (getApState(svc) == 11) break;
                }
            }
        } catch (Throwable ignored) {}

        Set<String> beforeIfs = netIfNames();

        Class<?> cfgCls = Class.forName("android.net.wifi.SoftApConfiguration");
        Class<?> builderCls = Class.forName("android.net.wifi.SoftApConfiguration$Builder");
        Object builder = builderCls.getConstructor().newInstance();
        builderCls.getMethod("setSsid", String.class).invoke(builder, ssid);
        int secWpa2 = cfgCls.getField("SECURITY_TYPE_WPA2_PSK").getInt(null);
        builderCls.getMethod("setPassphrase", String.class, int.class).invoke(builder, pwd, secWpa2);
        builderCls.getMethod("setAutoShutdownEnabled", boolean.class).invoke(builder, false);
        // Prefer 2.4GHz band for maximum compatibility with old phones (BAND_2GHZ = 1).
        int band2g = cfgCls.getField("BAND_2GHZ").getInt(null);
        try {
            builderCls.getMethod("setBand", int.class).invoke(builder, band2g);
        } catch (Throwable ignored) {}
        Object cfg = builderCls.getMethod("build").invoke(builder);

        Method setSoftCfg = iface.getMethod("setSoftApConfiguration", cfgCls, String.class);
        Method startSoft = iface.getMethod("startSoftAp", Class.forName("android.net.wifi.WifiConfiguration"), String.class);
        Method getWifiApCfg = iface.getMethod("getWifiApConfiguration");

        Object setRes = setSoftCfg.invoke(svc, cfg, PKG);
        Object wc = getWifiApCfg.invoke(svc);
        Object startRes = startSoft.invoke(svc, wc, PKG);
        System.out.println("MTM_AP_START invoked setCfg=" + setRes + " start=" + startRes);
        System.out.flush();

        boolean enabled = false;
        for (int i = 0; i < 60; i++) {
            Thread.sleep(300);
            int st = getApState(svc);
            if (st == 13) { enabled = true; break; }
            if (st == 11 && i > 10) {
                // Stayed disabled too long -> fail early.
                break;
            }
        }
        if (!enabled) {
            System.out.println("MTM_AP_FAIL state not enabled");
            System.out.flush();
            System.exit(1);
        }

        // Re-apply config on running SoftApManager to disable idle auto-shutdown.
        try { setSoftCfg.invoke(svc, cfg, PKG); } catch (Throwable ignored) {}

        // Identify the newly created SoftAP interface.
        String apIf = null;
        for (int attempt = 0; attempt < 20 && apIf == null; attempt++) {
            Set<String> now = netIfNames();
            List<String> candidates = new ArrayList<>();
            for (String n : now) {
                if (beforeIfs.contains(n)) continue;
                if (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan")) candidates.add(n);
            }
            if (candidates.isEmpty()) {
                // Fallback: wlan interface other than primary STA wlan0 that is not in beforeIfs? Try dumpsys wifi identifier.
                apIf = findApIfaceFromDumpsys();
            } else {
                apIf = candidates.get(0);
            }
            if (apIf == null) Thread.sleep(300);
        }
        if (apIf == null) {
            System.out.println("MTM_AP_FAIL ap interface not found");
            System.out.flush();
            System.exit(1);
        }

        // Configure static gateway IP on AP interface.
        execShell(new String[]{"/system/bin/ip", "addr", "flush", "dev", apIf});
        execShell(new String[]{"/system/bin/ip", "link", "set", "dev", apIf, "up"});
        String ipOut = execShell(new String[]{"/system/bin/ip", "addr", "add", GW_IP + "/24", "dev", apIf});
        Thread.sleep(500);
        String check = execShell(new String[]{"/system/bin/ip", "-4", "addr", "show", "dev", apIf});
        if (!check.contains(GW_IP)) {
            System.out.println("MTM_AP_FAIL ip config failed out=" + ipOut + " check=" + check);
            System.out.flush();
            System.exit(1);
        }

        // Android policy routing: rules 18000/19000/20000 only consult legacy_system / legacy_network /
        // local_network, not main. Without routes there, SYN-ACK replies to 192.168.43.100 get dropped
        // by rule 32000 (unreachable). Add explicit high-priority rules + routes into those tables.
        setupPolicyRoutes(apIf);
        Thread.sleep(300);
        String routeCheck = execShell(new String[]{"/system/bin/ip", "route", "get", "192.168.43.200"}).trim();
        System.out.println("MTM_ROUTE_CHECK " + routeCheck.replace('\n', ' '));
        if (!routeCheck.contains("dev " + apIf)) {
            Thread.sleep(500);
            setupPolicyRoutes(apIf);
            routeCheck = execShell(new String[]{"/system/bin/ip", "route", "get", "192.168.43.200"}).trim();
            System.out.println("MTM_ROUTE_RETRY " + routeCheck.replace('\n', ' '));
        }
        System.out.flush();

        writePidFile();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { if (sDhcpSocket != null) sDhcpSocket.close(); } catch (Throwable ignored) {}
        }));

        // Non-daemon thread: keeps process alive and serves DHCP on 192.168.43.1:67.
        final String apIfFinal = apIf;
        Thread dhcpThread = new Thread(() -> runDhcpServer(apIfFinal), "mtm-dhcp-server");
        dhcpThread.setDaemon(false);
        dhcpThread.start();

        System.out.println("MTM_AP_READY iface=" + apIf + " gw=" + GW_IP + " ssid=" + ssid);
        System.out.flush();

        // Watchdog in main thread: exit if AP gets disabled externally so state never goes stale.
        for (int i = 0; i < 7200; i++) {
            Thread.sleep(5000);
            try {
                int st = getApState(svc);
                if (st == 11) {
                    System.out.println("MTM_AP_EXIT ap disabled externally");
                    System.out.flush();
                    try { if (sDhcpSocket != null) sDhcpSocket.close(); } catch (Throwable ignored) {}
                    System.exit(0);
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void setupPolicyRoutes(String apIf) {
        cleanupPolicyRoutes();
        execShell(new String[]{"/system/bin/ip", "rule", "add", "to", "192.168.43.0/24", "lookup", "main", "pref", "15000"});
        execShell(new String[]{"/system/bin/ip", "rule", "add", "from", "192.168.43.0/24", "lookup", "main", "pref", "15000"});
        String[] tables = {"main", "local_network", "legacy_network", "legacy_system"};
        for (String t : tables) {
            execShell(new String[]{"/system/bin/ip", "route", "replace", "192.168.43.0/24", "dev", apIf, "table", t});
        }
    }

    private static void cleanupPolicyRoutes() {
        for (int i = 0; i < 3; i++) {
            execShell(new String[]{"/system/bin/ip", "rule", "del", "to", "192.168.43.0/24", "lookup", "main", "pref", "15000"});
            execShell(new String[]{"/system/bin/ip", "rule", "del", "from", "192.168.43.0/24", "lookup", "main", "pref", "15000"});
        }
        String[] tables = {"local_network", "legacy_network", "legacy_system"};
        for (String t : tables) {
            execShell(new String[]{"/system/bin/ip", "route", "del", "192.168.43.0/24", "table", t});
        }
    }

    private static String findApIfaceFromDumpsys() {
        try {
            String out = execShell(new String[]{"/system/bin/dumpsys", "wifi"});
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("mApInstanceIdentifier=\\s*(\\S+)").matcher(out);
            String last = null;
            while (m.find()) last = m.group(1);
            return last;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String execShell(String[] cmd) {
        StringBuilder sb = new StringBuilder();
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
            }
            p.waitFor();
        } catch (Throwable ignored) {
        } finally {
            if (p != null) p.destroy();
        }
        return sb.toString();
    }

    private static void runDhcpServer(String apIf) {
        try {
            // Bind wildcard so 255.255.255.255 broadcast Discover packets are delivered too.
            // Replies are always sent to 192.168.43.255:68, which routes out the AP interface only.
            DatagramSocket sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.setBroadcast(true);
            sock.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 67));
            sDhcpSocket = sock;
            System.out.println("MTM_DHCP_BOUND 67 on " + apIf);
            System.out.flush();

            byte[] gwBytes = InetAddress.getByName(GW_IP).getAddress();
            byte[] maskBytes = new byte[]{(byte) 255, (byte) 255, (byte) 255, 0};
            byte[] bcastDest = InetAddress.getByName(BROADCAST_IP).getAddress();
            byte[] buf = new byte[2048];

            while (true) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    sock.receive(pkt);
                    byte[] data = pkt.getData();
                    int len = pkt.getLength();
                    if (len < 240) continue;
                    if ((data[236] & 0xff) != 0x63 || (data[237] & 0xff) != 0x82
                            || (data[238] & 0xff) != 0x53 || (data[239] & 0xff) != 0x63) continue;

                    int msgType = 0;
                    byte[] reqIp = null;
                    for (int i = 240; i < len; ) {
                        int opt = data[i] & 0xff;
                        if (opt == 255) break;
                        if (opt == 0) { i++; continue; }
                        if (i + 1 >= len) break;
                        int olen = data[i + 1] & 0xff;
                        if (i + 2 + olen > len) break;
                        if (opt == 53 && olen >= 1) msgType = data[i + 2] & 0xff;
                        else if (opt == 50 && olen == 4) {
                            reqIp = new byte[4];
                            System.arraycopy(data, i + 2, reqIp, 0, 4);
                        }
                        i += 2 + olen;
                    }
                    if (msgType != 1 && msgType != 3 && msgType != 8) continue; // Discover, Request, Inform

                    StringBuilder macKey = new StringBuilder();
                    for (int i = 28; i < 34; i++) macKey.append(String.format("%02x", data[i] & 0xff));
                    String mac = macKey.toString();

                    if (msgType == 8) {
                        // DHCP INFORM: ACK without yiaddr
                        byte[] reply = buildDhcpReply(data, null, 5, gwBytes, maskBytes);
                        sendDhcp(sock, reply, bcastDest);
                        continue;
                    }

                    Integer host = sMacToHost.get(mac);
                    byte[] yiaddr;
                    if (msgType == 1) {
                        if (host == null) {
                            int cand = allocHost();
                            sMacToHost.put(mac, cand);
                            host = cand;
                        }
                        yiaddr = new byte[]{(byte) 192, (byte) 168, 43, host.byteValue()};
                        byte[] reply = buildDhcpReply(data, yiaddr, 2, gwBytes, maskBytes);
                        sendDhcp(sock, reply, bcastDest);
                        System.out.println("MTM_DHCP_OFFER mac=" + mac + " ip=192.168.43." + host);
                        System.out.flush();
                    } else {
                        // Request
                        byte[] desired = reqIp;
                        if (desired == null || (desired[0] & 0xff) == 0) {
                            byte[] ci = new byte[4];
                            System.arraycopy(data, 12, ci, 0, 4);
                            if ((ci[0] & 0xff) != 0) desired = ci;
                        }
                        if (desired != null && (desired[0] & 0xff) == 192 && (desired[1] & 0xff) == 168
                                && (desired[2] & 0xff) == 43) {
                            int h = desired[3] & 0xff;
                            if (h >= 2 && h <= 250 && h != 1) {
                                Integer cur = sMacToHost.get(mac);
                                if (cur == null || cur == h || !sUsedHosts.contains(h)) {
                                    sMacToHost.put(mac, h);
                                    sUsedHosts.add(h);
                                    yiaddr = new byte[]{(byte) 192, (byte) 168, 43, (byte) h};
                                    byte[] reply = buildDhcpReply(data, yiaddr, 5, gwBytes, maskBytes);
                                    sendDhcp(sock, reply, bcastDest);
                                    System.out.println("MTM_DHCP_ACK mac=" + mac + " ip=" + GW_IP.substring(0, GW_IP.lastIndexOf('.')) + "." + h);
                                    System.out.flush();
                                    continue;
                                }
                            }
                        }
                        // NAK
                        byte[] reply = buildDhcpReply(data, null, 6, gwBytes, maskBytes);
                        sendDhcp(sock, reply, bcastDest);
                    }
                } catch (Throwable t) {
                    if (sock.isClosed()) return;
                    try { Thread.sleep(50); } catch (InterruptedException ignored) {}
                }
            }
        } catch (Throwable t) {
            System.out.println("MTM_DHCP_ERR " + t);
            System.out.flush();
        }
    }

    private static int allocHost() {
        for (int i = 0; i < 150; i++) {
            int h = sNextHost;
            sNextHost++;
            if (sNextHost > 230) sNextHost = 100;
            if (sUsedHosts.add(h)) return h;
        }
        return 100 + ((int) (System.currentTimeMillis() % 130));
    }

    private static byte[] buildDhcpReply(byte[] req, byte[] yiaddr, int type, byte[] gw, byte[] mask) {
        byte[] r = new byte[300];
        System.arraycopy(req, 0, r, 0, 240); // header + chaddr + cookie
        r[0] = 2; // BOOTREPLY
        r[1] = 1;
        r[2] = 6;
        r[3] = 0;
        r[8] = 0; r[9] = 0; // secs
        r[10] = (byte) 0x80; r[11] = 0; // broadcast flag
        if (type == 2 || type == 5) {
            if (yiaddr != null) System.arraycopy(yiaddr, 0, r, 16, 4);
            // keep ciaddr zero for Offer/ACK simplicity
            r[12] = 0; r[13] = 0; r[14] = 0; r[15] = 0;
            System.arraycopy(gw, 0, r, 20, 4); // siaddr
        }
        // zero sname/file area
        for (int i = 44; i < 236; i++) r[i] = 0;
        int p = 240;
        // 53 message type
        r[p++] = 53; r[p++] = 1; r[p++] = (byte) type;
        // 54 server identifier
        r[p++] = 54; r[p++] = 4; System.arraycopy(gw, 0, r, p, 4); p += 4;
        if (type != 6) {
            // 51 lease time 3600
            r[p++] = 51; r[p++] = 4; r[p++] = 0; r[p++] = 0; r[p++] = 0x0e; r[p++] = 0x10;
            // 1 subnet mask
            r[p++] = 1; r[p++] = 4; System.arraycopy(mask, 0, r, p, 4); p += 4;
            // 3 router
            r[p++] = 3; r[p++] = 4; System.arraycopy(gw, 0, r, p, 4); p += 4;
            // 6 DNS
            r[p++] = 6; r[p++] = 4; System.arraycopy(gw, 0, r, p, 4); p += 4;
        }
        r[p] = (byte) 255;
        return r;
    }

    private static void sendDhcp(DatagramSocket sock, byte[] data, byte[] destBcast) throws Exception {
        DatagramPacket out = new DatagramPacket(data, data.length, new InetSocketAddress(InetAddress.getByAddress(destBcast), 68));
        sock.send(out);
    }
}
