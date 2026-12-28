package io.github.luoyangshovel.migratetome;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Root-side app-data archive extractor for EasyShare ("互传") new-device restore.
 * Vivo's VivoBackupManager.backupPackage() produces a standard uncompressed AOSP adb-backup stream
 * (ServiceManager "backup".adbBackup with compress=false). On non-vivo ROMs VivoBackupManager is
 * missing, so we extract that tar stream directly with root into the target app's data dirs.
 *
 * Usage (run via root app_process):
 *   production: io.github.luoyangshovel.migratetome.RootAppDataRestore restore <abFile> <pkg> <uid>
 *   self-test:  io.github.luoyangshovel.migratetome.RootAppDataRestore test <abFile> <outDir>
 */
public class RootAppDataRestore {

    public static void main(String[] args) {
        try {
            if (args != null && args.length >= 4 && "test".equals(args[0])) {
                extract(new File(args[1]), args[2], null, new File(args[3]), null);
                return;
            }
            if (args == null || args.length < 4 || !"restore".equals(args[0])) {
                System.out.println("MTM_RESTORE_RESULT=fail:BAD_ARGS");
                System.exit(2);
                return;
            }
            String abPath = args[1];
            String pkg = args[2];
            long uid = Long.parseLong(args[3]);
            extract(new File(abPath), pkg, Long.valueOf(uid), null, null);
        } catch (Throwable t) {
            System.out.println("MTM_RESTORE_RESULT=fail:EXC:" + String.valueOf(t));
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void extract(File archive, String pkg, Long uid, File testOutDir, Map<String, Object> unused) throws Exception {
        boolean testMode = testOutDir != null;
        if (!archive.isFile()) {
            System.out.println("MTM_RESTORE_RESULT=fail:NO_FILE");
            System.exit(3);
            return;
        }
        String appPrefix = "apps/" + pkg + "/";
        long filesWritten = 0;
        long bytesWritten = 0;
        boolean touchedCe = false, touchedDe = false, touchedExt = false, touchedObb = false;

        FileInputStream fis = new FileInputStream(archive);
        BufferedInputStream in = new BufferedInputStream(fis, 131072);
        try {
            String l1 = readLine(in);
            String l2 = readLine(in);
            String l3 = readLine(in);
            String l4 = readLine(in);
            if (!"ANDROID BACKUP".equals(l1)) {
                System.out.println("MTM_RESTORE_RESULT=fail:BAD_HEADER:" + l1);
                System.exit(4);
                return;
            }
            if (l4 == null || !"none".equals(l4.trim())) {
                System.out.println("MTM_RESTORE_RESULT=fail:ENCRYPTION:" + l4);
                System.exit(5);
                return;
            }

            String pendingLongName = null;
            String paxPath = null;
            Long paxSize = null;
            long zeroBlocks = 0;

            byte[] hdr = new byte[512];
            byte[] copyBuf = new byte[65536];
            while (true) {
                int r = readFully(in, hdr, 0, 512);
                if (r < 512) break;
                boolean allZero = true;
                for (int i = 0; i < 512; i++) {
                    if (hdr[i] != 0) { allZero = false; break; }
                }
                if (allZero) {
                    zeroBlocks++;
                    if (zeroBlocks >= 2) break;
                    continue;
                }
                zeroBlocks = 0;

                String name = readStr(hdr, 0, 100);
                String prefix = isUstar(hdr) ? readStr(hdr, 345, 155) : "";
                int type = hdr[156] & 0xFF;
                if (type == 0) type = '0';
                long size = readSize(hdr, 124, 12);
                long mtime = readOctal(hdr, 136, 12) * 1000L;

                if (type == 'L' || type == 'K') {
                    byte[] data = readBytes(in, size);
                    skipFully(in, padOf(size));
                    if (type == 'L') pendingLongName = trimNul(data);
                    continue;
                }
                if (type == 'x' || type == 'g') {
                    byte[] data = readBytes(in, size);
                    skipFully(in, padOf(size));
                    if (type == 'x') {
                        Map<String, String> kv = parsePax(data);
                        if (kv.containsKey("path")) paxPath = kv.get("path");
                        if (kv.containsKey("size")) {
                            try { paxSize = Long.valueOf(kv.get("size")); } catch (Throwable ignored) { }
                        }
                    }
                    continue;
                }

                String effName = paxPath != null ? paxPath : (pendingLongName != null ? pendingLongName : (prefix.length() > 0 ? prefix + "/" + name : name));
                long effSize = paxSize != null ? paxSize.longValue() : size;
                long effPad = padOf(effSize);
                pendingLongName = null;
                paxPath = null;
                paxSize = null;

                if (!effName.startsWith(appPrefix) || hasParentTraversal(effName)) {
                    skipFully(in, effSize + effPad);
                    continue;
                }
                String rest = effName.substring(appPrefix.length());
                int slash = rest.indexOf('/');
                if (slash <= 0 || slash == rest.length() - 1) {
                    // Domain root dir entry (e.g. apps/<pkg>/ or apps/<pkg>/f/) or _manifest -> skip
                    skipFully(in, effSize + effPad);
                    continue;
                }
                String domain = rest.substring(0, slash);
                String rel = rest.substring(slash + 1);
                String basePath = domainBase(domain, pkg, testOutDir);
                if (basePath == null) {
                    skipFully(in, effSize + effPad);
                    continue;
                }

                if (type == '5') {
                    File dir = safeChild(basePath, rel);
                    if (dir != null) {
                        dir.mkdirs();
                        chmodQuiet(dir, testMode ? 0755 : 0700);
                        if (isCeDomain(domain)) touchedCe = true;
                        else if (domain.startsWith("d_")) touchedDe = true;
                        else if ("ef".equals(domain)) touchedExt = true;
                        else if ("obb".equals(domain)) touchedObb = true;
                    }
                    skipFully(in, effSize + effPad);
                } else if (type == '0' || type == '7') {
                    File f = safeChild(basePath, rel);
                    if (f != null) {
                        File parent = f.getParentFile();
                        if (parent != null) {
                            parent.mkdirs();
                            chmodQuiet(parent, testMode ? 0755 : 0700);
                        }
                        OutputStream out = new BufferedOutputStream(new FileOutputStream(f, false), 65536);
                        try {
                            long rem = effSize;
                            while (rem > 0) {
                                int want = (int) Math.min((long) copyBuf.length, rem);
                                int n = in.read(copyBuf, 0, want);
                                if (n < 0) throw new EOFException("truncated tar entry " + effName);
                                out.write(copyBuf, 0, n);
                                rem -= n;
                            }
                        } finally {
                            out.close();
                        }
                        skipFully(in, effPad);
                        chmodQuiet(f, testMode ? 0644 : 0600);
                        if (mtime > 0) {
                            try { f.setLastModified(mtime); } catch (Throwable ignored) { }
                        }
                        filesWritten++;
                        bytesWritten += effSize;
                        if (isCeDomain(domain)) touchedCe = true;
                        else if (domain.startsWith("d_")) touchedDe = true;
                        else if ("ef".equals(domain)) touchedExt = true;
                        else if ("obb".equals(domain)) touchedObb = true;
                    } else {
                        skipFully(in, effSize + effPad);
                    }
                } else {
                    // Skip symlinks, hardlinks and other non-regular entries
                    skipFully(in, effSize + effPad);
                }
            }
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }

        if (!testMode && uid != null) {
            fixOwnershipAndLabels(pkg, uid.longValue(), touchedCe, touchedDe, touchedExt, touchedObb);
        }
        System.out.println("MTM_RESTORE_RESULT=ok:" + filesWritten + ":" + bytesWritten);
        System.out.flush();
    }

    private static boolean isCeDomain(String d) {
        return "f".equals(d) || "db".equals(d) || "sp".equals(d) || "r".equals(d) || "nb".equals(d);
    }


    private static String domainBase(String domain, String pkg, File testOutDir) {
        if (testOutDir != null) {
            String root = testOutDir.getAbsolutePath();
            switch (domain) {
                case "f": return root + "/ce/files";
                case "db": return root + "/ce/databases";
                case "sp": return root + "/ce/shared_prefs";
                case "r": return root + "/ce";
                case "nb": return root + "/ce/no_backup";
                case "d_f": return root + "/de/files";
                case "d_db": return root + "/de/databases";
                case "d_sp": return root + "/de/shared_prefs";
                case "d_r": return root + "/de";
                case "d_nb": return root + "/de/no_backup";
                case "ef": return root + "/ext/files";
                case "obb": return root + "/obb";
                default: return null;
            }
        }
        switch (domain) {
            case "f": return "/data/user/0/" + pkg + "/files";
            case "db": return "/data/user/0/" + pkg + "/databases";
            case "sp": return "/data/user/0/" + pkg + "/shared_prefs";
            case "r": return "/data/user/0/" + pkg;
            case "nb": return "/data/user/0/" + pkg + "/no_backup";
            case "d_f": return "/data/user_de/0/" + pkg + "/files";
            case "d_db": return "/data/user_de/0/" + pkg + "/databases";
            case "d_sp": return "/data/user_de/0/" + pkg + "/shared_prefs";
            case "d_r": return "/data/user_de/0/" + pkg;
            case "d_nb": return "/data/user_de/0/" + pkg + "/no_backup";
            case "ef": return "/data/media/0/Android/data/" + pkg + "/files";
            case "obb": return "/data/media/0/Android/obb/" + pkg;
            default: return null;
        }
    }

    private static void fixOwnershipAndLabels(String pkg, long uid, boolean touchedCe, boolean touchedDe, boolean touchedExt, boolean touchedObb) throws Exception {
        long appId = uid % 100000L;
        long extGid = 20000L + appId;
        StringBuilder sb = new StringBuilder();
        sb.append("set -e; ");
        if (touchedCe) {
            String p = "/data/user/0/" + pkg;
            sb.append("chown -R ").append(uid).append(':').append(uid).append(' ').append(q(p)).append("; ");
            sb.append("chmod -R u+rwX,go-rwx ").append(q(p)).append("; ");
        }
        if (touchedDe) {
            String p = "/data/user_de/0/" + pkg;
            sb.append("chown -R ").append(uid).append(':').append(uid).append(' ').append(q(p)).append("; ");
            sb.append("chmod -R u+rwX,go-rwx ").append(q(p)).append("; ");
        }
        if (touchedExt) {
            String p = "/data/media/0/Android/data/" + pkg;
            sb.append("mkdir -p ").append(q(p)).append("; ");
            sb.append("chown -R 1023:").append(extGid).append(' ').append(q(p)).append("; ");
            sb.append("chmod -R u+rwX,g+rwX,o-rwx ").append(q(p)).append("; ");
        }
        if (touchedObb) {
            String p = "/data/media/0/Android/obb/" + pkg;
            sb.append("mkdir -p ").append(q(p)).append("; ");
            sb.append("chown -R 1023:").append(extGid).append(' ').append(q(p)).append("; ");
        }
        sb.append("exit 0");
        String out = runShell(sb.toString(), 300000L);
        System.out.println("MTM_RESTORE_FIXUP_DONE code=" + out);

        // SELinux relabel best-effort (never fail the restore if restorecon is unavailable)
        StringBuilder rc = new StringBuilder();
        if (touchedCe) rc.append("restorecon -R ").append(q("/data/user/0/" + pkg)).append(" 2>/dev/null; ");
        if (touchedDe) rc.append("restorecon -R ").append(q("/data/user_de/0/" + pkg)).append(" 2>/dev/null; ");
        if (touchedExt) rc.append("restorecon -R ").append(q("/data/media/0/Android/data/" + pkg)).append(" 2>/dev/null; ");
        if (touchedObb) rc.append("restorecon -R ").append(q("/data/media/0/Android/obb/" + pkg)).append(" 2>/dev/null; ");
        if (rc.length() > 0) {
            rc.append("exit 0");
            runShell(rc.toString(), 180000L);
        }
    }

    private static String runShell(String script, long timeoutMs) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", script);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        InputStream is = p.getInputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        is.close();
        boolean finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (!finished) {
            p.destroyForcibly();
            return "TIMEOUT:" + bos.toString("UTF-8");
        }
        return String.valueOf(p.exitValue());
    }

    private static File safeChild(String basePath, String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.contains("\\")) return null;
        String[] parts = rel.split("/");
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return null;
        }
        File base = new File(basePath);
        File target = new File(base, rel);
        try {
            String cb = base.getCanonicalPath();
            String ct = target.getCanonicalPath();
            if (!ct.equals(cb) && !ct.startsWith(cb + File.separator)) return null;
        } catch (IOException e) {
            return null;
        }
        return target;
    }

    private static boolean hasParentTraversal(String s) {
        return s.contains("../") || s.contains("/..") || s.startsWith("..");
    }

    private static void chmodQuiet(File f, int mode) {
        try {
            android.system.Os.chmod(f.getAbsolutePath(), mode);
        } catch (Throwable ignored) {
        }
    }

    private static boolean isUstar(byte[] h) {
        return h[257] == 'u' && h[258] == 's' && h[259] == 't' && h[260] == 'a' && h[261] == 'r';
    }

    private static String readStr(byte[] h, int off, int maxLen) {
        int end = off;
        int limit = off + maxLen;
        while (end < limit && h[end] != 0) end++;
        return new String(h, off, end - off, StandardCharsets.UTF_8);
    }

    private static long readOctal(byte[] h, int off, int len) {
        long val = 0;
        boolean started = false;
        for (int i = 0; i < len; i++) {
            byte b = h[off + i];
            if (b == 0) break;
            if (b == ' ' && !started) continue;
            if (b >= '0' && b <= '7') {
                started = true;
                val = (val << 3) + (b - '0');
            }
        }
        return val;
    }

    private static long readSize(byte[] h, int off, int len) {
        if ((h[off] & 0x80) != 0) {
            long val = h[off] & 0x7F;
            for (int i = 1; i < len; i++) val = (val << 8) | (h[off + i] & 0xFFL);
            return val;
        }
        return readOctal(h, off, len);
    }

    private static long padOf(long size) {
        long m = size % 512L;
        return m == 0 ? 0 : (512L - m);
    }

    private static String trimNul(byte[] data) {
        int end = data.length;
        while (end > 0 && (data[end - 1] == 0 || data[end - 1] == '\n')) end--;
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }

    private static Map<String, String> parsePax(byte[] data) {
        Map<String, String> out = new HashMap<>();
        int pos = 0;
        while (pos < data.length) {
            int sp = -1;
            for (int i = pos; i < data.length && i < pos + 16; i++) {
                if (data[i] == ' ') { sp = i; break; }
            }
            if (sp < 0) break;
            int len;
            try {
                len = Integer.parseInt(new String(data, pos, sp - pos, StandardCharsets.US_ASCII).trim());
            } catch (Throwable t) {
                break;
            }
            if (len <= 0 || pos + len > data.length) break;
            String rec = new String(data, sp + 1, pos + len - sp - 2, StandardCharsets.UTF_8);
            int eq = rec.indexOf('=');
            if (eq > 0) out.put(rec.substring(0, eq), rec.substring(eq + 1));
            pos += len;
        }
        return out;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(64);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    private static int readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int r = in.read(buf, off + total, len - total);
            if (r < 0) break;
            total += r;
        }
        return total;
    }

    private static byte[] readBytes(InputStream in, long size) throws IOException {
        if (size < 0 || size > 64L * 1024 * 1024) throw new IOException("Bad tar meta size " + size);
        byte[] b = new byte[(int) size];
        int r = readFully(in, b, 0, (int) size);
        if (r < (int) size) throw new EOFException("meta eof");
        return b;
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long rem = n;
        byte[] tmp = new byte[16384];
        while (rem > 0) {
            long sk = in.skip(rem);
            if (sk > 0) { rem -= sk; continue; }
            int r = in.read(tmp, 0, (int) Math.min((long) tmp.length, rem));
            if (r < 0) break;
            rem -= r;
        }
    }

    private static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
