package io.github.luoyangshovel.migratetome;

import android.os.IBinder;
import android.os.Process;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Runs once per package under root via app_process to query the exact same StorageStats source
 * used by Honor's native PackageSizeUtils (logic/a0.h: queryStatsForPackage -> getDataBytes()),
 * with no caching and no batch pre-scan. Usage: RootAppDataSize <packageName>
 */
public class RootAppDataSize {
    public static void main(String[] args) {
        try {
            if (args == null || args.length < 1 || args[0].isEmpty()) {
                System.out.println("MTM_SIZE_ERR=bad_args");
                System.exit(2);
                return;
            }
            String pkg = args[0];
            Class<?> smCls = Class.forName("android.os.ServiceManager");
            Method getService = smCls.getMethod("getService", String.class);
            Object binder = getService.invoke(null, "storagestats");
            Class<?> issmCls = Class.forName("android.app.usage.IStorageStatsManager");
            Object asInterface = Class.forName("android.app.usage.IStorageStatsManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);

            Method queryMethod = null;
            for (Method m : issmCls.getMethods()) {
                if ("queryStatsForPackage".equals(m.getName())) { queryMethod = m; break; }
            }
            if (asInterface == null || queryMethod == null) {
                System.out.println("MTM_SIZE_ERR=no_binder");
                System.exit(3);
                return;
            }
            Object[] callArgs = buildArgs(queryMethod.getParameterTypes(), pkg);
            Object ssObj = queryMethod.invoke(asInterface, callArgs);
            long dataBytes = 0L;
            if (ssObj != null) {
                dataBytes = (Long) ssObj.getClass().getMethod("getDataBytes").invoke(ssObj);
            }
            System.out.println("MTM_SIZE_ONE=" + dataBytes);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("MTM_SIZE_ERR=" + c);
        }
        System.exit(0);
    }

    private static Object[] buildArgs(Class<?>[] types, String pkg) {
        Object[] out = new Object[types.length];
        if (types.length >= 4 && types[0] == String.class) {
            int strIdx = 0;
            for (int i = 0; i < types.length; i++) {
                Class<?> t = types[i];
                if (t == String.class) {
                    strIdx++;
                    if (strIdx == 1) out[i] = null;          // volumeUuid: null = internal storage
                    else if (strIdx == 2) out[i] = pkg;      // packageName
                    else out[i] = "android";                 // callingPackage
                } else if (t == int.class) {
                    out[i] = 0;                              // userId 0
                } else if (t == long.class) {
                    out[i] = 0L;
                } else if (t == boolean.class) {
                    out[i] = false;
                }
            }
            return out;
        }
        boolean uuidUsed = false, pkgUsed = false;
        for (int i = 0; i < types.length; i++) {
            Class<?> t = types[i];
            if (!uuidUsed && t == UUID.class) { out[i] = new UUID(0L, 0L); uuidUsed = true; }
            else if (!pkgUsed && t == String.class) { out[i] = pkg; pkgUsed = true; }
            else if (t.getName().equals("android.os.UserHandle")) {
                try { out[i] = Process.class.getMethod("myUserHandle").invoke(null); } catch (Throwable ignored) { }
            } else if (t == boolean.class) out[i] = false;
            else if (t == int.class) out[i] = 0;
            else if (t == long.class) out[i] = 0L;
        }
        return out;
    }
}
