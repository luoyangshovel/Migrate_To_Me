package io.github.luoyangshovel.migratetome;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Root-side helper for Meizu "换机助手" (com.meizu.datamigration / upuphone bxmover) on non-Flyme ROMs.
 *
 * Flyme's PackageManagerService adds several vendor-only binder APIs (backupDataStaged /
 * backupDataRestore / backupData ...) which the app uses to slice app data out of one device and
 * merge it back on the other. Those transactions do not exist on AOSP/LG, so this helper emulates
 * them with root file operations:
 *
 *   backup  <srcDir> <dstSliceDir> <weightMb> <stateFile>   staged slice backup (returns 0 all / 1 more / -3 missing)
 *   restore <srcCategoryDir> <dstDir> <pkg>                 merge slice_* dirs back into dst dir + fix owner/context
 *   copy    <srcDir> <dstDir> <pkg>                         dir -> dir merge copy + fix owner/context
 *   chown   <dir> <pkg>                                     fix owner/SELinux context only
 *   size    <path>                                          total size in KB (for progress estimates)
 *
 * All commands print machine-readable markers consumed by MainModule.
 */
public class MeizuRootHelper {

    private static final int TYPE_DIR = 0;
    private static final int TYPE_FILE = 1;
    private static final int TYPE_LINK = 2;

    private static final class Entry {
        final String rel;
        final int type;
        final long size;
        final boolean exec;

        Entry(String rel, int type, long size, boolean exec) {
            this.rel = rel;
            this.type = type;
            this.size = size;
            this.exec = exec;
        }
    }

    public static void main(String[] args) {
        try {
            if (args == null || args.length < 1) {
                System.out.println("MTM_HELPER=BAD_ARGS");
                return;
            }
            String cmd = args[0];
            if ("serve".equals(cmd)) {
                serve();
                return;
            }
            if (args.length < 2) {
                System.out.println("MTM_HELPER=BAD_ARGS");
                return;
            }
            if ("backup".equals(cmd)) {
                backup(args);
            } else if ("restore".equals(cmd)) {
                restore(args);
            } else if ("copy".equals(cmd)) {
                copyCmd(args);
            } else if ("chown".equals(cmd)) {
                chownCmd(args);
            } else if ("size".equals(cmd)) {
                sizeCmd(args);
            } else {
                System.out.println("MTM_HELPER=UNKNOWN_CMD");
            }
        } catch (Throwable t) {
            System.out.println("MTM_HELPER_ERR=" + t);
            t.printStackTrace(System.out);
        }
    }

    // ---------------------------------------------------------------- backup

    private static void backup(String[] args) throws Exception {
        String srcPath = toRealPath(args[1]);
        String dstPath = toRealPath(args[2]);
        long weightMb = 500L;
        if (args.length > 3) {
            try {
                weightMb = Long.parseLong(args[3]);
            } catch (Throwable ignored) {
            }
        }
        String stateFile = args.length > 4 ? args[4] : null;
        File src = new File(srcPath);
        if (!src.exists()) {
            System.out.println("MTM_SLICE=-3");
            return;
        }
        long limit = Math.max(1L, weightMb) * 1024L * 1024L;

        List<Entry> entries = new ArrayList<>();
        if (src.isDirectory()) {
            collect(src, "", entries);
        } else {
            entries.add(new Entry("", TYPE_FILE, src.length(), src.canExecute()));
        }
        Collections.sort(entries, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return a.rel.compareTo(b.rel);
            }
        });

        long done = 0;
        if (stateFile != null) {
            try {
                File sf = new File(stateFile);
                if (sf.isFile()) {
                    String s = new String(Files.readAllBytes(sf.toPath()), StandardCharsets.UTF_8).trim();
                    done = Long.parseLong(s);
                }
            } catch (Throwable ignored) {
            }
        }
        if (done < 0) done = 0;

        File dstRoot = new File(dstPath);
        if (!dstRoot.exists()) dstRoot.mkdirs();

        long copied = 0;
        long idx = done;
        while (idx < entries.size()) {
            Entry e = entries.get((int) idx);
            if (e.type == TYPE_FILE && e.size > 0 && copied > 0 && copied + e.size > limit) {
                break;
            }
            try {
                if (e.rel.isEmpty()) {
                    // single file source
                    File out = new File(dstRoot, src.getName());
                    copyFile(src, out);
                    copied += src.length();
                } else {
                    File out = new File(dstRoot, e.rel);
                    if (e.type == TYPE_DIR) {
                        if (!out.exists()) out.mkdirs();
                    } else if (e.type == TYPE_FILE) {
                        File in = new File(src, e.rel);
                        copyFile(in, out);
                        if (e.exec) out.setExecutable(true, false);
                        copied += e.size;
                    } else if (e.type == TYPE_LINK) {
                        String target = readLink(new File(src, e.rel));
                        if (target != null) {
                            ensureParent(out);
                            try {
                                if (out.exists()) out.delete();
                            } catch (Throwable ignored) {
                            }
                            makeSymlink(target, out);
                        }
                    }
                }
            } catch (Throwable ignored) {
                // skip problematic entry, keep going
            }
            idx++;
            if (copied >= limit) break;
        }

        boolean allDone = idx >= entries.size();
        if (stateFile != null) {
            try {
                File sf = new File(stateFile);
                if (allDone) {
                    if (sf.exists()) sf.delete();
                } else {
                    ensureParent(sf);
                    FileOutputStream fos = new FileOutputStream(sf);
                    fos.write(String.valueOf(idx).getBytes(StandardCharsets.UTF_8));
                    fos.close();
                }
            } catch (Throwable ignored) {
            }
        }
        System.out.println("MTM_SLICE=" + (allDone ? 0 : 1));
        System.out.println("MTM_BYTES=" + copied);
    }

    private static void collect(File dir, String prefix, List<Entry> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        Arrays.sort(kids, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (File f : kids) {
            String rel = prefix.isEmpty() ? f.getName() : prefix + "/" + f.getName();
            try {
                if (isSymlink(f)) {
                    out.add(new Entry(rel, TYPE_LINK, 0, false));
                } else if (f.isDirectory()) {
                    out.add(new Entry(rel, TYPE_DIR, 0, false));
                    collect(f, rel, out);
                } else if (f.isFile()) {
                    out.add(new Entry(rel, TYPE_FILE, f.length(), f.canExecute()));
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- restore

    private static void restore(String[] args) throws Exception {
        File srcRoot = new File(toRealPath(args[1]));
        File dstRoot = new File(toRealPath(args[2]));
        String pkg = null;
        if (args.length > 3 && args[3] != null && !args[3].isEmpty() && !"null".equals(args[3])) {
            pkg = args[3];
        } else {
            pkg = derivePkg(dstRoot.getAbsolutePath());
        }
        if (!dstRoot.exists()) dstRoot.mkdirs();
        long[] bytes = new long[1];
        if (srcRoot.isDirectory()) {
            File[] kids = srcRoot.listFiles();
            if (kids != null) {
                Arrays.sort(kids, new Comparator<File>() {
                    @Override
                    public int compare(File a, File b) {
                        return a.getName().compareTo(b.getName());
                    }
                });
                for (File k : kids) {
                    try {
                        if (k.isDirectory() && k.getName().matches("slice_\\d+")) {
                            File[] sub = k.listFiles();
                            if (sub != null) {
                                Arrays.sort(sub, new Comparator<File>() {
                                    @Override
                                    public int compare(File a, File b) {
                                        return a.getName().compareTo(b.getName());
                                    }
                                });
                                for (File c : sub) {
                                    copyTree(c, dstRoot, bytes);
                                }
                            }
                        } else {
                            copyTree(k, dstRoot, bytes);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        fixup(dstRoot.getAbsolutePath(), pkg);
        System.out.println("MTM_RESTORE=0");
        System.out.println("MTM_BYTES=" + bytes[0]);
    }

    private static void copyCmd(String[] args) throws Exception {
        File src = new File(toRealPath(args[1]));
        File dst = new File(toRealPath(args[2]));
        String pkg = args.length > 3 && args[3] != null && !args[3].isEmpty() && !"null".equals(args[3]) ? args[3] : derivePkg(dst.getAbsolutePath());
        if (!dst.exists()) dst.mkdirs();
        long[] bytes = new long[1];
        if (src.isDirectory()) {
            File[] kids = src.listFiles();
            if (kids != null) {
                Arrays.sort(kids, new Comparator<File>() {
                    @Override
                    public int compare(File a, File b) {
                        return a.getName().compareTo(b.getName());
                    }
                });
                for (File k : kids) {
                    try {
                        copyTree(k, dst, bytes);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } else if (src.isFile()) {
            try {
                copyFile(src, new File(dst, src.getName()));
            } catch (Throwable ignored) {
            }
        }
        fixup(dst.getAbsolutePath(), pkg);
        System.out.println("MTM_COPY=0");
        System.out.println("MTM_BYTES=" + bytes[0]);
    }

    private static void chownCmd(String[] args) throws Exception {
        String dir = toRealPath(args[1]);
        String pkg = args.length > 2 && args[2] != null && !args[2].isEmpty() && !"null".equals(args[2]) ? args[2] : derivePkg(dir);
        fixup(dir, pkg);
        System.out.println("MTM_CHOWN=0");
    }

    private static void sizeCmd(String[] args) throws Exception {
        File f = new File(toRealPath(args[1]));
        long[] total = new long[1];
        sumSize(f, total);
        System.out.println("MTM_SIZE=" + (total[0] / 1024L));
    }

    /**
     * Long-lived mode used for the app-list scan: one warm root JVM answers repeated `size <path>`
     * queries on stdin (same sum-of-file-lengths algorithm as sizeCmd). Avoids paying app_process
     * startup (~1.5s) for every one of the hundreds of installed packages.
     */
    private static void serve() throws Exception {
        java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = br.readLine()) != null) {
            if ("exit".equals(line) || "quit".equals(line)) break;
            if (line.startsWith("size ")) {
                try {
                    String p = line.substring(5);
                    File f = new File(toRealPath(p));
                    long[] total = new long[1];
                    sumSize(f, total);
                    System.out.println("MTM_SIZE=" + (total[0] / 1024L));
                } catch (Throwable t) {
                    System.out.println("MTM_HELPER_ERR=" + t);
                }
            } else {
                System.out.println("MTM_HELPER=UNKNOWN_CMD");
            }
            System.out.flush();
        }
    }

    private static void sumSize(File f, long[] total) {
        if (f == null || !f.exists()) return;
        try {
            if (isSymlink(f)) return;
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) {
                    for (File k : kids) sumSize(k, total);
                }
            } else {
                total[0] += f.length();
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String readLink(File f) {
        try {
            Class<?> os = Class.forName("android.system.Os");
            java.lang.reflect.Method m = os.getMethod("readlink", String.class);
            Object r = m.invoke(null, f.getAbsolutePath());
            if (r instanceof String) return (String) r;
        } catch (Throwable ignored) {
        }
        try {
            return Files.readSymbolicLink(f.toPath()).toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isSymlink(File f) {
        if (f == null) return false;
        try {
            Class<?> os = Class.forName("android.system.Os");
            java.lang.reflect.Method m = os.getMethod("lstat", String.class);
            Object st = m.invoke(null, f.getAbsolutePath());
            if (st != null) {
                Class<?> stCls = st.getClass();
                // android.system.StructStat.st_mode is public field
                java.lang.reflect.Field mode = stCls.getField("st_mode");
                int m0 = mode.getInt(st);
                return (m0 & 0170000) == 0120000;
            }
        } catch (Throwable ignored) {
        }
        return readLink(f) != null;
    }

    private static void makeSymlink(String target, File link) {
        try {
            Class<?> os = Class.forName("android.system.Os");
            java.lang.reflect.Method m = os.getMethod("symlink", String.class, String.class);
            m.invoke(null, target, link.getAbsolutePath());
            return;
        } catch (Throwable ignored) {
        }
        try {
            Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(target));
        } catch (Throwable ignored) {
        }
    }

    private static void copyTree(File src, File dstDir, long[] bytes) throws Exception {
        if (src == null || !src.exists()) return;
        if (isSymlink(src)) {
            String target = readLink(src);
            if (target == null) return;
            File out = new File(dstDir, src.getName());
            try {
                if (out.exists()) out.delete();
            } catch (Throwable ignored) {
            }
            makeSymlink(target, out);
            return;
        }
        if (src.isDirectory()) {
            File target = new File(dstDir, src.getName());
            if (!target.exists()) target.mkdirs();
            File[] kids = src.listFiles();
            if (kids != null) {
                Arrays.sort(kids, new Comparator<File>() {
                    @Override
                    public int compare(File a, File b) {
                        return a.getName().compareTo(b.getName());
                    }
                });
                for (File k : kids) {
                    copyTree(k, target, bytes);
                }
            }
            return;
        }
        if (src.isFile()) {
            File out = new File(dstDir, src.getName());
            copyFile(src, out);
            if (src.canExecute()) out.setExecutable(true, false);
            bytes[0] += src.length();
        }
    }

    private static void copyFile(File in, File out) throws Exception {
        ensureParent(out);
        if (out.exists() && out.isDirectory()) {
            // weird: target exists as dir; skip
            return;
        }
        InputStream is = new FileInputStream(in);
        OutputStream os = new FileOutputStream(out);
        try {
            byte[] buf = new byte[262144];
            int r;
            while ((r = is.read(buf)) > 0) {
                os.write(buf, 0, r);
            }
        } finally {
            try {
                is.close();
            } catch (Throwable ignored) {
            }
            try {
                os.close();
            } catch (Throwable ignored) {
            }
        }
        try {
            out.setLastModified(in.lastModified());
        } catch (Throwable ignored) {
        }
    }

    private static void ensureParent(File f) {
        try {
            File p = f.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
        } catch (Throwable ignored) {
        }
    }

    /** /storage/emulated/N -> /data/media/N so root file ops bypass FUSE. */
    private static String toRealPath(String p) {
        if (p == null) return "";
        if (p.startsWith("/storage/emulated/0/")) return "/data/media/0/" + p.substring("/storage/emulated/0/".length());
        if (p.equals("/storage/emulated/0")) return "/data/media/0";
        if (p.startsWith("/sdcard/")) return "/data/media/0/" + p.substring("/sdcard/".length());
        if (p.equals("/sdcard")) return "/data/media/0";
        return p;
    }

    /** Extracts a package name from an app data / external data directory path. */
    private static String derivePkg(String path) {
        if (path == null) return null;
        try {
            if (path.startsWith("/data/user/") || path.startsWith("/data/user_de/") || path.startsWith("/data/data/")) {
                // /data/user/0/<pkg> or /data/user_de/0/<pkg> or /data/data/<pkg>
                String rest;
                if (path.startsWith("/data/data/")) {
                    rest = path.substring("/data/data/".length());
                } else if (path.startsWith("/data/user_de/")) {
                    rest = path.substring("/data/user_de/".length());
                    int slash = rest.indexOf('/');
                    rest = slash >= 0 ? rest.substring(slash + 1) : "";
                } else {
                    rest = path.substring("/data/user/".length());
                    int slash = rest.indexOf('/');
                    rest = slash >= 0 ? rest.substring(slash + 1) : "";
                }
                int slash = rest.indexOf('/');
                if (slash > 0) rest = rest.substring(0, slash);
                if (!rest.isEmpty()) return rest;
            }
            int idx = path.indexOf("/Android/data/");
            if (idx >= 0) {
                String rest = path.substring(idx + "/Android/data/".length());
                int slash = rest.indexOf('/');
                return slash > 0 ? rest.substring(0, slash) : rest;
            }
            idx = path.indexOf("/Android/media/");
            if (idx >= 0) {
                String rest = path.substring(idx + "/Android/media/".length());
                int slash = rest.indexOf('/');
                return slash > 0 ? rest.substring(0, slash) : rest;
            }
            idx = path.indexOf("/Android/obb/");
            if (idx >= 0) {
                String rest = path.substring(idx + "/Android/obb/".length());
                int slash = rest.indexOf('/');
                return slash > 0 ? rest.substring(0, slash) : rest;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Fix ownership + SELinux label of a restored directory so the target app can read it.
     * Mirrors installd conventions: app data dirs use the root dir's uid/gid and MLS context;
     * external Android/data|media|obb dirs use media_rw:<ext gid> and media_rw_data_file label.
     */
    private static void fixup(String dir, String pkg) {
        if (dir == null || dir.isEmpty()) return;
        String script =
                "D=\"$1\"; PKG=\"$2\"\n"
                        + "[ -e \"$D\" ] || exit 0\n"
                        + "C=$(ls -dZ \"$D\" 2>/dev/null | awk '{print $1}')\n"
                        + "case \"$D\" in\n"
                        + "  /data/user/*/*|/data/data/*|/data/user_de/*/*)\n"
                        + "    U=$(stat -c %u \"$D\" 2>/dev/null)\n"
                        + "    [ -n \"$U\" ] && chown -R \"$U:$U\" \"$D\" 2>/dev/null\n"
                        + "    ;;\n"
                        + "  /data/media/*/Android/data/*|/data/media/*/Android/obb/*|/data/media/*/Android/media/*)\n"
                        + "    U=$(stat -c %u \"$D\" 2>/dev/null); G=$(stat -c %g \"$D\" 2>/dev/null)\n"
                        + "    if [ \"$U\" = \"0\" ] && [ -n \"$PKG\" ]; then AU=$(stat -c %u \"/data/user/0/$PKG\" 2>/dev/null); [ -n \"$AU\" ] && U=1023 && G=$((20000 + (AU % 100000))); fi\n"
                        + "    [ -n \"$U\" ] && chown -R \"$U:$G\" \"$D\" 2>/dev/null\n"
                        + "    ;;\n"
                        + "  *)\n"
                        + "    U=$(stat -c %u \"$D\" 2>/dev/null); G=$(stat -c %g \"$D\" 2>/dev/null)\n"
                        + "    [ -n \"$U\" ] && chown -R \"$U:$G\" \"$D\" 2>/dev/null\n"
                        + "    ;;\n"
                        + "esac\n"
                        + "[ -n \"$C\" ] && chcon -R \"$C\" \"$D\" 2>/dev/null\n"
                        + "exit 0\n";
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", script, "sh", dir, pkg == null ? "" : pkg);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            InputStream in = p.getInputStream();
            byte[] buf = new byte[2048];
            try {
                while (in.read(buf) > 0) {
                    // drain
                }
            } catch (Throwable ignored) {
            }
            try {
                in.close();
            } catch (Throwable ignored) {
            }
            p.waitFor();
        } catch (Throwable ignored) {
        }
    }
}
