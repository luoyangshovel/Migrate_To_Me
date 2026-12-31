package io.github.luoyangshovel.migratetome;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import android.net.wifi.SoftApConfiguration;
import android.util.SparseIntArray;
import android.util.SparseArray;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.lang.ref.WeakReference;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * Migrate To Me - Stage 1 root gate for OPPO Clone Phone (com.coloros.backuprestore).
 *
 * libxposed API 102 (modern Xposed API):
 *  - Entry extends {@link XposedModule}, declared in META-INF/xposed/java_init.list.
 *  - Hooks are installed in {@link #onPackageReady} using {@code param.getClassLoader()}.
 *  - No legacy de.robv.android.xposed API is used anywhere in this class.
 *
 * Stage 1 scope: root gate + non-ColorOS device-support bypass (de1.E() -> false).
 * Full old/new-phone identity spoofing is NOT implemented here.
 */
public class MainModule extends XposedModule {

    private static final String TAG = "MigrateToMe";
    private static final String TARGET_PKG = "com.coloros.backuprestore";
    private static final String MOVER_PKG = "com.miui.huanji";
    private static final String EASYSHARE_PKG = "com.vivo.easyshare";
    private static final String HONOR_PKG = "com.hihonor.android.clone";
    private static final String MEIZU_PKG = "com.meizu.datamigration";
    private static final String HUAWEI_PKG = "com.hicloud.android.clone";
    private static volatile boolean HONOR_SOFTAP_ACTIVE = false;
    private static final java.util.concurrent.ConcurrentHashMap<Integer, Object> HONOR_PMS_CALLBACKS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger HONOR_PMS_SESSION_SEQ = new java.util.concurrent.atomic.AtomicInteger(5000);
    /** Strict root gate for Honor Phone Clone: only a real `su -c id` uid=0 grant passes. */
    private static volatile boolean sStrictSuUid0Gate = false;
    /** vivo EasyShare system SoftAP (root `cmd wifi start-softap`) state, visible in Settings. */
    private static volatile boolean EASY_ROOT_AP_ACTIVE = false;
    private static volatile String EASY_AP_SSID = null;
    private static volatile String EASY_AP_PASS = null;
    private static volatile Object EASY_AP_CUSTOM_CFG = null;
    private static final Object EASY_AP_LOCK = new Object();
    private static final Set<Object> EASY_AP_STATE_LISTENERS =
            Collections.newSetFromMap(new ConcurrentHashMap<Object, Boolean>());
    private static Object HONOR_PMS_STUB_LOADER;
    private static final String TARGET_APPLICATION_CLASS = "com.oplus.foundation.BackupRestoreApplication";
    /** Currently hooked target package in this process (one target per process). */
    private static volatile String sActivePkg = TARGET_PKG;
    /**
     * Spoofed vivo system properties for EasyShare (com.vivo.easyshare 7.7.0.1).
     * The app's own SystemProperties.<clinit> reads these through android.os.SystemProperties
     * reflection; with Build.MANUFACTURER=BRAND="vivo" it computes f25589a (isVivo) = true and
     * exposes the full "我是新设备 / 我是旧设备" exchange flow instead of the limited
     * "其他品牌仅支持作为旧设备换机" banner.
     */
    private static final java.util.Map<String, String> EASY_VIVO_PROPS = new java.util.HashMap<>();
    static {
        EASY_VIVO_PROPS.put("ro.vivo.market.name", "vivo X100");
        EASY_VIVO_PROPS.put("ro.vivo.product.model", "V2324A");
        EASY_VIVO_PROPS.put("ro.product.model.bbk", "V2324A");
        EASY_VIVO_PROPS.put("ro.vivo.os.name", "OriginOS");
        EASY_VIVO_PROPS.put("ro.vivo.os.version", "OriginOS_16.0");
        EASY_VIVO_PROPS.put("ro.vivo.rom.version", "rom_16.0.0");
        EASY_VIVO_PROPS.put("ro.vivo.product.overseas", "no");
        EASY_VIVO_PROPS.put("ro.vivo.os.build.display.id", "PD2324_A_16.0.1.0.W10CN");
    }
    /** Mi Mover "系统应用数据" entries (EntryInfo.groupType == 4) recorded on the new-device side. */
    private static final Set<String> MOVER_SKIP_FAIL_KEYS = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    /** Pending V1 receiver APK installs; checkFinished() is held while > 0. */
    private static final java.util.concurrent.atomic.AtomicInteger MOVER_APK_PENDING =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final String DIALOG_TEXT = "没有 root 权限";
    private static final String OK_TEXT = "确定";

    /**
     * Same 8 legacy su paths checked by target's built-in SDK (tb2 / q30), plus extra
     * common Magisk/KernelSU/SuperSU locations for the module-side check.
     */
    private static final String[] SU_PATHS = {
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/data/local/su",
            "/su/bin/su",
            "/system/bin/.ext/su",
            "/system/su",
            "/product/bin/su",
            "/system/app/Superuser.apk",
            "/system/xbin/daemonsu",
            "/system/etc/init.d/99SuperSUDaemon"
    };

    /** Per-process install guard (hooks are installed once per main process). */
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    /** Gate state machine: decided once -> sticky NO_ROOT_BLOCK -> single non-bypassable dialog. */
    private static final Object GATE_LOCK = new Object();
    private static final AtomicBoolean GATE_DECIDED = new AtomicBoolean(false);
    private static final AtomicBoolean NO_ROOT_BLOCK = new AtomicBoolean(false);
    private static final CountDownLatch GATE_DECIDED_LATCH = new CountDownLatch(1);

    /** Dialog / process-stop singleton guards. */
    private static final AtomicBoolean DIALOG_SHOWING = new AtomicBoolean(false);
    private static final AtomicBoolean FORCE_STOPPING = new AtomicBoolean(false);
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile WeakReference<Activity> topActivityRef = new WeakReference<>(null);
    private static volatile Context appContext;
    private static volatile AlertDialog activeDialog;
    private static volatile Activity dialogOwnerActivity;
    private static volatile boolean ROOT_DIALOG_OVERLAY;
    private static volatile boolean RISK_DIALOG_OVERLAY;
    /** True while our own dialog.show() is executing (guards the foreign-dialog Dialog.show hook). */
    private static final ThreadLocal<Boolean> MODULE_DIALOG_SHOWING = new ThreadLocal<>();

    /** Risk disclaimer dialog: checked AFTER root-gate dialog, shown once per app until 确定 is clicked. */
    private static final String RISK_PREFS_NAME = "migratetome_disclaimer";
    private static final String RISK_PREF_ACCEPTED = "accepted_v1";
    /**
     * Global "risk disclaimer accepted" flag lives in the MODULE app's own data dir
     * (io.github.luoyangshovel.migratetome), so accepting once applies to every scoped transfer app.
     * Accessed via root because hooks run inside the scoped app process.
     */
    private static final String MODULE_PKG_NAME = "io.github.luoyangshovel.migratetome";
    private static final String RISK_GLOBAL_FLAG_PATH =
            "/data/user/0/" + MODULE_PKG_NAME + "/files/migratetome_disclaimer_accepted";
    /** 0 = unknown, 1 = accepted, 2 = not accepted */
    private static final java.util.concurrent.atomic.AtomicInteger RISK_GLOBAL_STATE =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final int RISK_COUNTDOWN_SECONDS = 10;
    private static final AtomicBoolean RISK_ACCEPTED_SESSION = new AtomicBoolean(false);
    private static volatile String sModuleApkPath;
    private static volatile AlertDialog riskDialog;
    private static volatile Activity riskDialogOwnerActivity;
    private static volatile android.os.CountDownTimer riskCountdownTimer;
    private static volatile long riskCountdownEndElapsed;

    /** Phase A (module-side) result; null until background root check finishes. */
    private static volatile Boolean moduleHasRootResult;
    private static volatile String moduleCheckSummary = "module check not finished";
    private static volatile long phaseAStartAt;

    /** Target-side root check observations (null = not observed / unknown). */
    private static volatile Boolean targetTb2HasRoot;
    private static volatile Boolean targetQ30HasRoot;
    private static volatile long targetQ30LastRunAt;

    private static volatile CountDownLatch phaseBLatch = new CountDownLatch(1);
    private static volatile boolean phaseBStarted;
    private static volatile long phaseBStartAt;

    /** Reflected target classes/methods (real DEX names have NO package, NOT "defpackage."). */
    private static volatile ClassLoader sTargetLoader;
    private static volatile WifiManager.LocalOnlyHotspotReservation lohsReservation;
    private static volatile boolean lohsActive;
    private static volatile boolean lohsStarting;
    private static volatile String lohsIp;
    private static volatile long lastApkCheckReplyAt;

    private static volatile Method tb2RootMethod;
    private static volatile Method q30CheckMethod;
    private static volatile Field q30FieldIsRoot; // public boolean s
    private static volatile Field q30FieldDebug;  // public boolean y (OSisDebuggable)
    private static volatile Field q30FieldSecure; // public int z (ro.secure)


    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        sInstanceForLog = this;
        xlog(Log.INFO, "module loaded: process=" + param.getProcessName()
                + ", systemServer=" + param.isSystemServer()
                + ", framework=" + getFrameworkName() + " " + getFrameworkVersion()
                + " (versionCode=" + getFrameworkVersionCode() + ")"
                + ", xposedApi=" + getApiVersion(), null);
    }

    /**
     * Main entry for target hook installation. Uses param.getClassLoader() exclusively.
     *
     * Process policy:
     *  - APK 17.6.2's AndroidManifest declares ZERO android:process attributes on
     *    Application, Activity, Service, Receiver and Provider. Therefore ALL components
     *    (PhoneCloneMainActivity, BackupRestoreApplication, account SDK providers, etc.)
     *    run in the single default main process named "com.coloros.backuprestore".
     *  - We filter package name AND restrict to the main process: background/non-main
     *    processes (if a future ROM injects one) never need to draw a blocking UI dialog,
     *    and skipping them avoids duplicate popups. This is not a blind android/* framework
     *    hook scope: our bootclasspath class hooks (Application/Activity) are installed
     *    ONLY inside this target process.
     */
    @Override
    public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (pkg == null || "android".equals(pkg) || !isInStaticScopeList(pkg)) {
            xlog(Log.VERBOSE, "skip package outside declared static scope list: " + pkg, null);
            return;
        }
        // With module.prop staticScope=true, LSPosed only injects packages from scope.list that the user
        // has actually checked as scope in LSPosed manager. Every such app gets the common startup code.
        sActivePkg = pkg;
        try {
            android.content.pm.ApplicationInfo modAi = getModuleApplicationInfo();
            if (modAi != null && modAi.sourceDir != null) sModuleApkPath = modAi.sourceDir;
        } catch (Throwable ignored) {
        }
        String processName = getCurrentProcessName(param);
        boolean mainProc = pkg.equals(processName);
        ClassLoader loader = param.getClassLoader();
        xlog(Log.INFO, "onPackageReady staticScope pkg=" + pkg + " process=" + processName
                + " mainProc=" + mainProc, null);

        // Package-specific compat layers are layered on top of the common code only for known packages.
        if (HONOR_PKG.equals(pkg)) {
            boolean procOk = mainProc || (pkg + ":remote").equals(processName)
                    || (pkg + ":union_clone").equals(processName);
            if (!procOk) {
                xlog(Log.INFO, "honor: skip unrelated process " + processName, null);
                return;
            }
            if (!INSTALLED.compareAndSet(false, true)) return;
            sTargetLoader = loader;
            installHonorContextAnchor(loader);
            installHonorCompatHooks(loader);
            if (mainProc) {
                installHonorDualRoleHooks(loader);
                installCommonScopeHooks(loader, processName);
            }
            return;
        }

        if (HUAWEI_PKG.equals(pkg)) {
            boolean procOk = mainProc || (pkg + ":remote").equals(processName);
            if (!procOk) {
                xlog(Log.INFO, "huawei: skip unrelated process " + processName, null);
                return;
            }
            if (!INSTALLED.compareAndSet(false, true)) return;
            sTargetLoader = loader;
            if (!mainProc) {
                installHuaweiRemoteContextAnchor(loader);
            }
            installHuaweiCompatHooks(loader);
            if (mainProc) {
                installHuaweiDualRoleHooks(loader);
                installCommonScopeHooks(loader, processName);
            } else {
                // Privileges are granted once per uid from main process; ensure common root gate state matches.
                sStrictSuUid0Gate = true;
            }
            return;
        }

        if (MEIZU_PKG.equals(pkg)) {
            if (!mainProc) {
                xlog(Log.INFO, "meizu: skip non-main process " + processName, null);
                return;
            }
            if (!INSTALLED.compareAndSet(false, true)) return;
            sTargetLoader = loader;
            installMeizuCompatHooks(loader);
            installCommonScopeHooks(loader, processName);
            return;
        }

        if (!mainProc) {
            xlog(Log.INFO, "generic static scope: skip non-main process " + processName, null);
            return;
        }
        if (!INSTALLED.compareAndSet(false, true)) return;
        sTargetLoader = loader;

        if (MOVER_PKG.equals(pkg)) {
            installMoverCompatHooks(loader);
        } else if (EASYSHARE_PKG.equals(pkg)) {
            installEasyShareCompatHooks(loader);
        } else if (TARGET_PKG.equals(pkg)) {
            installTargetRootCheckHooks(loader);
            installDeviceSupportHook(loader);
            installColorOsCompatShims(loader);
        }
        // Any package in scope.list (even ones added later) falls into installCommonScopeHooks alone.
        installCommonScopeHooks(loader, processName);
    }

    /** Common startup code applied uniformly to every checked package in META-INF/xposed/scope.list. */
    private void installCommonScopeHooks(ClassLoader loader, String processName) {
        // 1. Lifecycle hooks on framework Application/Activity: root gate check/block dialog, foreground
        //    Activity tracking for dialog anchoring, and silent root grant for Activity.requestPermissions.
        sStrictSuUid0Gate = true;
        installLifecycleHooks(loader);

        // 2. Start root permission check in background before first Activity finishes onCreate.
        startPhaseAAsync(loader);

        // 3. Silent grant of all ungranted manifest permissions + special appops + battery/network whitelist.
        Thread grantThread = new Thread(MainModule::grantTargetPrivileges, "mtm-root-grant");
        grantThread.setDaemon(true);
        grantThread.start();

        // 4. Preload the global "risk disclaimer accepted" flag (stored in module app data dir).
        preloadRiskAcceptedGlobal();
        xlog(Log.INFO, "[common] installed generic startup root-gate + silent-grant hooks for process="
                + processName, null);
    }

    private static volatile Set<String> sStaticScopePackages;

    /** Reads META-INF/xposed/scope.list from the module APK (cached per process). */
    private boolean isInStaticScopeList(String pkg) {
        Set<String> cached = sStaticScopePackages;
        if (cached != null) return cached.contains(pkg);
        Set<String> loaded = new java.util.HashSet<>();
        try {
            android.content.pm.ApplicationInfo ai = getModuleApplicationInfo();
            if (ai != null && ai.sourceDir != null) {
                try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(ai.sourceDir)) {
                    java.util.zip.ZipEntry ze = zf.getEntry("META-INF/xposed/scope.list");
                    if (ze != null) {
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                                zf.getInputStream(ze), StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null) {
                                String s = line.trim();
                                if (s.isEmpty() || s.startsWith("#")) continue;
                                int colon = s.indexOf(':');
                                loaded.add(colon > 0 ? s.substring(0, colon) : s);
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "read scope.list from module APK failed, using fallback list", t);
        }
        if (loaded.isEmpty()) {
            loaded.add(TARGET_PKG);
            loaded.add(MOVER_PKG);
            loaded.add(EASYSHARE_PKG);
            loaded.add(HONOR_PKG);
            loaded.add(MEIZU_PKG);
            loaded.add(HUAWEI_PKG);
        }
        sStaticScopePackages = loaded;
        return loaded.contains(pkg);
    }

    /**
     * Instructs target's process to return false on hot reload so hooks never half-reload.
     */
    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        xlog(Log.INFO, "hot reload declined; please force-stop and relaunch target app after module update", null);
        return false;
    }

    // -------------------------------------------------------------------------
    // Hook installation
    // -------------------------------------------------------------------------

    /**
     * Xiaomi Mi Mover (com.miui.huanji 4.7.0.0) adaptation for non-Xiaomi ROMs.
     *
     * Core idea (same as the ColorOS adaptation): make the app believe it is running on a
     * China MIUI/HyperOS device (miui.os.huanji.Build.l0 == true) and shim the MIUI-only
     * services it touches, instead of letting it fall back to the limited "other brand"
     * mode (which hides the "我是新设备" button and only backs up APKs without app data).
     *
     * First layer (this pass):
     *  - Spoof ro.miui.ui.version.code via miuix.core.util.SystemProperties.get(String,String)
     *    BEFORE miui.os.huanji.Build is initialized, so its static flags compute as MIUI.
     *  - BackupManagerService.acquire -> true (avoid recursive bundled BackupManager on non-MIUI).
     *  - PermissionUtil.g(BACKUP) -> false (BACKUP is a signature permission, cannot be granted).
     *  - MainActivity.s2() -> false (skip MIUI backup password check against AOSP backup binder).
     *  - MiuiUtils.e/o -> use AOSP KeyguardManager + CONFIRM_DEVICE_CREDENTIAL for lock verify.
     */
    private void installMoverCompatHooks(final ClassLoader loader) {
        // --- 1. MIUI property spoof (must run before miui.os.huanji.Build <clinit>) ---
        try {
            Class<?> spCls = Class.forName("miuix.core.util.SystemProperties", false, loader);
            hookByName(spCls, "mover.prop.get", "get", 2, chain -> {
                Object k = chain.getArg(0);
                if (k instanceof String) {
                    String key = (String) k;
                    if ("ro.miui.ui.version.code".equals(key)) return "14";
                    if ("ro.miui.ui.version.name".equals(key)) return "V140";
                    if ("ro.mi.os.version.incremental".equals(key)) return "OS2.0.1.0.VNCCNXM";
                }
                return chain.proceed();
            });
            xlog(Log.INFO, "[mover] installed MIUI property spoof on miuix.core.util.SystemProperties.get", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook SystemProperties.get", t);
        }

        // Verify static flags after spoof (also triggers <clinit> now, after hooks are in place).
        try {
            Class<?> bCls = Class.forName("miui.os.huanji.Build", true, loader);
            String[] names = {"l0", "g0", "i0", "m0"};
            StringBuilder sb = new StringBuilder();
            for (String n : names) {
                try {
                    Field f = bCls.getDeclaredField(n);
                    f.setAccessible(true);
                    sb.append(n).append('=').append(f.get(null)).append(' ');
                } catch (Throwable ignored) {
                    sb.append(n).append("=? ");
                }
            }
            xlog(Log.INFO, "[mover] miui.os.huanji.Build flags: " + sb, null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to read miui.os.huanji.Build flags", t);
        }

        // --- 2. BackupManagerService.acquire/release: avoid recursion into bundled BackupManager ---
        try {
            Class<?> bmsCls = Class.forName("com.miui.server.BackupManagerService", false, loader);
            hookByName(bmsCls, "mover.bms.acquire", "acquire", 2, chain -> Boolean.TRUE);
            hookByName(bmsCls, "mover.bms.release", "release", 1, chain -> null);
            xlog(Log.INFO, "[mover] shimmed BackupManagerService.acquire/release", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook BackupManagerService", t);
        }

        // --- 3. PermissionUtil.g(Context, String): treat signature BACKUP permission as granted ---
        try {
            Class<?> puCls = Class.forName("com.miui.huanji.util.PermissionUtil", false, loader);
            hookByName(puCls, "mover.perm.backup", "g", 2, chain -> {
                Object perm = chain.getArg(1);
                if ("android.permission.BACKUP".equals(perm)) return Boolean.FALSE;
                return chain.proceed();
            });
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook PermissionUtil.g", t);
        }

        // --- 4. MainActivity.s2(): hasBackupPassword() must not hit the AOSP backup binder ---
        try {
            Class<?> mainCls = Class.forName("com.miui.huanji.MainActivity", false, loader);
            hookByName(mainCls, "mover.main.s2", "s2", 0, chain -> Boolean.FALSE);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook MainActivity.s2", t);
        }

        // --- 4b. BackupServiceCheckUtils.c/e: same MIUI-only hasBackupPassword() call on
        //        SelectOldDeviceActivity (new-device flow). Returning false = no backup password. ---
        try {
            Class<?> bscCls = Class.forName("com.miui.huanji.util.BackupServiceCheckUtils", false, loader);
            hookByName(bscCls, "mover.bsc.c", "c", 2, chain -> Boolean.FALSE);
            hookByName(bscCls, "mover.bsc.e", "e", 1, chain -> Boolean.FALSE);
            xlog(Log.INFO, "[mover] shimmed BackupServiceCheckUtils.c/e (no MIUI hasBackupPassword)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook BackupServiceCheckUtils", t);
        }

        // --- 4b-2. ScannerActivity start-send guard: BackupManager.isServiceIdle() is always false in
        //          the bundled non-MIUI BackupManagerService -> dialog "cannot_use_mi_huanji" blocks sending. ---
        try {
            Class<?> bmCls = Class.forName("miui.app.backup.BackupManager", false, loader);
            hookByName(bmCls, "mover.bm.idle", "isServiceIdle", 0, chain -> Boolean.TRUE);
            Class<?> bmsCls = Class.forName("com.miui.server.BackupManagerService", false, loader);
            hookByName(bmsCls, "mover.bms.idle", "isServiceIdle", 0, chain -> Boolean.TRUE);
            xlog(Log.INFO, "[mover] shimmed BackupManager.isServiceIdle -> true (unblock sending)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook BackupManager.isServiceIdle", t);
        }

        // --- 4c. Hotspot: on MIUI (Build.l0=true) NetworkUtils.t0()/y0() talk to the MIUI-only
        //        content://com.android.settings.provider.MiuiSettingsDataProvider/{start,stop}_tethering,
        //        which does not exist on non-MIUI ROMs -> softap never starts ("正在建立热点").
        //        Replace with root `cmd wifi start-softap` / `cmd wifi stop-softap`.
        try {
            Class<?> nuCls = Class.forName("com.miui.huanji.util.NetworkUtils", false, loader);
            hookByName(nuCls, "mover.hotspot.t0", "t0", 3, chain -> {
                Object cfg = chain.getArg(1);
                boolean support5g = Boolean.TRUE.equals(chain.getArg(2));
                String ssid = null;
                String pwd = null;
                try {
                    if (cfg != null) {
                        Field fs = cfg.getClass().getDeclaredField("SSID");
                        fs.setAccessible(true);
                        Object v = fs.get(cfg);
                        if (v instanceof String) ssid = (String) v;
                        Field fp = cfg.getClass().getDeclaredField("preSharedKey");
                        fp.setAccessible(true);
                        Object vp = fp.get(cfg);
                        if (vp instanceof String) pwd = (String) vp;
                    }
                } catch (Throwable ignored) {
                }
                final String fSsid = ssid;
                final String fPwd = pwd;
                xlog(Log.INFO, "[mover-hotspot] t0 -> root start-softap ssid=" + ssid
                        + " pwdLen=" + (pwd == null ? 0 : pwd.length()) + " support5g=" + support5g, null);
                Thread t = new Thread(() -> moverStartSoftApRoot(fSsid, fPwd, support5g), "mtm-mover-ap-start");
                t.setDaemon(true);
                t.start();
                return Boolean.TRUE;
            });
            hookByName(nuCls, "mover.hotspot.y0", "y0", 1, chain -> {
                Thread t = new Thread(() -> {
                    SuResult r = suExec("cmd wifi stop-softap", 10000L);
                    xlog(Log.INFO, "[mover-hotspot] stop-softap rc=" + r.code + " out=" + r.out, null);
                }, "mtm-mover-ap-stop");
                t.setDaemon(true);
                t.start();
                return Boolean.TRUE;
            });
            xlog(Log.INFO, "[mover] installed root hotspot shim (NetworkUtils.t0/y0)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook NetworkUtils hotspot methods", t);
        }

        // --- 4d. Wi-Fi toggle: Android 10+ forbids non-system apps from calling
        //        WifiManager.setWifiEnabled(); HostActivity.EntranceState stops Wi-Fi before
        //        starting the hotspot and aborts ("stop wifi failed") when it returns false.
        //        Route through root `cmd wifi set-wifi-enabled enabled|disabled` instead.
        try {
            Method setWifiEnabled = WifiManager.class.getDeclaredMethod("setWifiEnabled", boolean.class);
            hook(setWifiEnabled)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:mover.wifi.setEnabled")
                    .intercept(chain -> {
                        boolean enable = Boolean.TRUE.equals(chain.getArg(0));
                        final String cmd = enable ? "cmd wifi set-wifi-enabled enabled"
                                : "cmd wifi set-wifi-enabled disabled";
                        Thread t = new Thread(() -> {
                            SuResult r = suExec(cmd, 10000L);
                            xlog(Log.INFO, "[mover-wifi] " + cmd + " rc=" + r.code + " out=" + r.out, null);
                        }, "mtm-mover-wifi-toggle");
                        t.setDaemon(true);
                        t.start();
                        return Boolean.TRUE;
                    });
            xlog(Log.INFO, "[mover] installed root Wi-Fi toggle shim (WifiManager.setWifiEnabled)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook WifiManager.setWifiEnabled", t);
        }

        // --- 4d-2. Old-device side: GuestActivity connects to the new phone's hotspot via
        //          WifiManager.addNetwork(WifiConfiguration), which returns -1 on Android 10+
        //          for targetSdk>=29 apps -> stuck at "正在连接". Route through root
        //          `cmd wifi connect-network <ssid> wpa2 <pwd>` instead. ---
        try {
            Method addNetwork = WifiManager.class.getDeclaredMethod("addNetwork", WifiConfiguration.class);
            hook(addNetwork)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:mover.wifi.addNetwork")
                    .intercept(chain -> {
                        Object arg = chain.getArg(0);
                        if (arg instanceof WifiConfiguration) {
                            WifiConfiguration cfg = (WifiConfiguration) arg;
                            String ssid = cfg.SSID;
                            String pwd = cfg.preSharedKey;
                            if (ssid != null && !ssid.isEmpty()) {
                                if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
                                    ssid = ssid.substring(1, ssid.length() - 1);
                                }
                                if (pwd != null && pwd.length() >= 2 && pwd.startsWith("\"") && pwd.endsWith("\"")) {
                                    pwd = pwd.substring(1, pwd.length() - 1);
                                }
                                // Already connected to this SSID? skip re-connect.
                                boolean already = false;
                                try {
                                    Context c = appContext;
                                    if (c != null) {
                                        WifiManager wm = (WifiManager) c.getSystemService(Context.WIFI_SERVICE);
                                        if (wm != null && wm.getConnectionInfo() != null) {
                                            String cur = wm.getConnectionInfo().getSSID();
                                            if (cur != null && cur.equals("\"" + ssid + "\"")) already = true;
                                        }
                                    }
                                } catch (Throwable ignored) {
                                }
                                final String fSsid = ssid;
                                final String fPwd = pwd == null ? "" : pwd;
                                if (!already) {
                                    xlog(Log.INFO, "[mover-wifi] addNetwork -> root connect-network ssid=" + fSsid
                                            + " pwdLen=" + fPwd.length(), null);
                                    Thread t = new Thread(() -> moverConnectNetworkRoot(fSsid, fPwd), "mtm-mover-wifi-connect");
                                    t.setDaemon(true);
                                    t.start();
                                } else {
                                    xlog(Log.INFO, "[mover-wifi] addNetwork skipped, already connected ssid=" + fSsid, null);
                                }
                                return Integer.valueOf(1);
                            }
                        }
                        return chain.proceed();
                    });
            xlog(Log.INFO, "[mover] installed root Wi-Fi connect shim (WifiManager.addNetwork)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook WifiManager.addNetwork", t);
        }

        // --- 4e. New-device restore from a MIUI old phone: "系统应用数据" (groupType 4) and
        //        "私密数据" (groupType 10) cannot be restored on a non-MIUI ROM. Skip actual
        //        restore and report FAILURE (ENTRY_STATUS_ERROR / ERROR_BACKUP_FAILED). ---
        try {
            final Class<?> eiCls = Class.forName("com.miui.huanji.data.EntryInfo", false, loader);
            for (Constructor<?> ctor : eiCls.getDeclaredConstructors()) {
                if (ctor.getParameterCount() < 5) continue;
                hook(ctor)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:mover.entryInfo." + ctor.getParameterCount())
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                Field gtf = eiCls.getDeclaredField("groupType");
                                gtf.setAccessible(true);
                                int gt = gtf.getInt(self);
                                if (gt == 4 || gt == 10) {
                                    Field pf = eiCls.getDeclaredField("packageName");
                                    pf.setAccessible(true);
                                    Field ff = eiCls.getDeclaredField("feature");
                                    ff.setAccessible(true);
                                    Object p = pf.get(self);
                                    if (p instanceof String) {
                                        String key = p + "#" + ff.getInt(self);
                                        if (MOVER_SKIP_FAIL_KEYS.add(key)) {
                                            xlog(Log.INFO, "[mover-skipfail] recorded groupType=" + gt + " entry pkg=" + p
                                                    + " feature=" + ff.getInt(self) + " (total=" + MOVER_SKIP_FAIL_KEYS.size() + ")", null);
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                            return r;
                        });
            }
            xlog(Log.INFO, "[mover] installed EntryInfo recorder for skip-fail groups (4=系统应用数据, 10=私密数据)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook EntryInfo constructors", t);
        }

        // BackupService.C0(pfd, backupInfo, path) - new-device restore of one .bak file (both V1 and V2
        // TransferService restore through this). Three cases:
        //  1) system app data / private data (groupType 4/10): cannot restore on non-MIUI ROM -> report FAILURE.
        //  2) dummy packages (contacts / telephony / calendar): DummyBackupManager works -> let original run.
        //  3) normal app data: original calls bundled miui.app.backup.BackupManager.restoreFile() whose
        //     BackupManagerService.restoreFile() is a no-op on non-MIUI ROMs -> blocks the single "hj-backup"
        //     executor forever (whole restore stalls) -> restore the .bak ourselves with root.
        try {
            final Class<?> bsCls = Class.forName("com.miui.huanji.backup.BackupService", false, loader);
            final Class<?> biCls = Class.forName("com.miui.huanji.backup.BackupInfo", false, loader);
            hookByName(bsCls, "mover.sysdata.c0", "C0", 3, chain -> {
                Object self = chain.getThisObject();
                Object pfdObj = chain.getArg(0);
                Object info = chain.getArg(1);
                String pkg = moverBackupInfoPkg(info);
                int feat = moverBackupInfoFeature(info);
                if (pkg == null || pkg.isEmpty()) return chain.proceed();
                if (isMoverSystemAppData(info)) {
                    xlog(Log.INFO, "[mover-skipfail] skip restore pkg=" + pkg
                            + " feature=" + feat + " -> report FAILURE", null);
                    moverReportBackupServiceResult(self, bsCls, biCls, "t0", info, 1);
                    return null;
                }
                if (moverIsDummyPackage(pkg)) {
                    return chain.proceed();
                }
                if (!(pfdObj instanceof android.os.ParcelFileDescriptor)) {
                    return chain.proceed();
                }
                final android.os.ParcelFileDescriptor dup;
                try {
                    dup = ((android.os.ParcelFileDescriptor) pfdObj).dup();
                } catch (Throwable t) {
                    xlog(Log.WARN, "[mover-restore] dup pfd failed pkg=" + pkg, t);
                    return chain.proceed();
                }
                final Object fSelf = self;
                final Object fInfo = info;
                final String fPkg = pkg;
                final int fFeat = feat;
                Thread th = new Thread(() -> {
                    boolean ok = false;
                    try {
                        ok = moverRootRestoreFromBak(dup, fPkg, fFeat);
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[mover-restore] exception pkg=" + fPkg, t);
                    } finally {
                        try { dup.close(); } catch (Throwable ignored) {
                        }
                    }
                    logStatic(Log.INFO, "[mover-restore] pkg=" + fPkg + " feature=" + fFeat
                            + " -> " + (ok ? "SUCCESS" : "FAILURE"), null);
                    moverReportBackupServiceResult(fSelf, bsCls, biCls, "u0", fInfo, ok ? 0 : 1);
                }, "mtm-mover-restore-" + fPkg);
                th.setDaemon(true);
                th.start();
                return null;
            });
            xlog(Log.INFO, "[mover] installed BackupService.C0 restore shim (skip-fail 4/10 + root restore)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook BackupService.C0", t);
        }

        // --- 4e-2. V1 TransferService receiver: APK entries (EntryInfo.type == 3) are sent as plain
        //          files into /storage/emulated/0/MIUI/apk_temporary/<pkg>.apk (or <pkg>/base.apk...),
        //          but V1 has no APK installer (only V2's ApkRestoreManager installs APKs). Install the
        //          received APK(s) with root and hold checkFinished() until the install finishes. ---
        try {
            final Class<?> ts1Cls = Class.forName("com.miui.huanji.transfer.TransferService", false, loader);
            final Class<?> eiCls = Class.forName("com.miui.huanji.data.EntryInfo", false, loader);
            hookByName(ts1Cls, "mover.apk.receive", "noticeFinish", 2, chain -> {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    Field fSender = ts1Cls.getDeclaredField("mSender");
                    fSender.setAccessible(true);
                    if (fSender.getBoolean(self)) return r;
                    Object tokObj = chain.getArg(0);
                    Object errObj = chain.getArg(1);
                    if (!(tokObj instanceof Long) || !(errObj instanceof Integer)) return r;
                    int err = ((Integer) errObj).intValue();
                    if (err != 0 && err != 9) return r;
                    Field fTokMap = ts1Cls.getDeclaredField("mTokenEntryIndexMap");
                    fTokMap.setAccessible(true);
                    Object idxObj = ((java.util.Map<?, ?>) fTokMap.get(self)).get(tokObj);
                    if (!(idxObj instanceof Integer)) return r;
                    Field fInfos = ts1Cls.getDeclaredField("mEntryInfos");
                    fInfos.setAccessible(true);
                    java.util.List<?> infos = (java.util.List<?>) fInfos.get(self);
                    int idx = ((Integer) idxObj).intValue();
                    if (idx < 0 || idx >= infos.size()) return r;
                    Object ei = infos.get(idx);
                    if (ei == null) return r;
                    Field fType = eiCls.getDeclaredField("type");
                    fType.setAccessible(true);
                    if (fType.getInt(ei) != 3) return r;
                    Field fPkg = eiCls.getDeclaredField("packageName");
                    fPkg.setAccessible(true);
                    Object p = fPkg.get(ei);
                    if (!(p instanceof String) || ((String) p).isEmpty()) return r;
                    final String pkg = (String) p;
                    final Object fSelf = self;
                    final Object fEi = ei;
                    MOVER_APK_PENDING.incrementAndGet();
                    xlog(Log.INFO, "[mover-apk] received apk file pkg=" + pkg + " token=" + tokObj + " -> install", null);
                    Thread th = new Thread(() -> {
                        boolean ok = false;
                        try {
                            ok = moverInstallReceivedApk(pkg);
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[mover-apk] install exception pkg=" + pkg, t);
                        }
                        xlog(ok ? Log.INFO : Log.WARN, "[mover-apk] install pkg=" + pkg
                                + " -> " + (ok ? "SUCCESS" : "FAILURE"), null);
                        if (!ok) {
                            try {
                                Field sf = fEi.getClass().getDeclaredField("snapInfo");
                                sf.setAccessible(true);
                                Object snap = sf.get(fEi);
                                if (snap != null) {
                                    Field ef = snap.getClass().getDeclaredField("error");
                                    ef.setAccessible(true);
                                    ef.setInt(snap, 1);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        int left = MOVER_APK_PENDING.decrementAndGet();
                        if (left <= 0) {
                            try {
                                Method cf = ts1Cls.getMethod("checkFinished", boolean.class);
                                Object fin = cf.invoke(fSelf, Boolean.FALSE);
                                if (Boolean.TRUE.equals(fin)) {
                                    Field fSm = ts1Cls.getDeclaredField("mStateMachine");
                                    fSm.setAccessible(true);
                                    Object sm = fSm.get(fSelf);
                                    if (sm != null) {
                                        Method send = sm.getClass().getMethod("sendMessage", int.class);
                                        send.invoke(sm, Integer.valueOf(9));
                                    }
                                }
                            } catch (Throwable t) {
                                logStatic(Log.WARN, "[mover-apk] trigger finish check failed", t);
                            }
                        }
                    }, "mtm-mover-apk-" + pkg);
                    th.setDaemon(true);
                    th.start();
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[mover-apk] noticeFinish hook error", t);
                }
                return r;
            });
            hookByName(ts1Cls, "mover.apk.gate", "checkFinished", 1, chain -> {
                if (MOVER_APK_PENDING.get() > 0) {
                    return Boolean.FALSE;
                }
                return chain.proceed();
            });
            xlog(Log.INFO, "[mover] installed V1 receiver APK-install shim (apk_temporary)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook V1 receiver APK install", t);
        }

        // TransferServiceV2.L2(): force groupType==4 entries to ENTRY_STATUS_FINISHED / no error in the
        // status snapshot so the UI/finish check treats them as restored successfully.
        try {
            final Class<?> tsCls = Class.forName("com.miui.huanji.v2.transfer.TransferServiceV2", false, loader);
            hookByName(tsCls, "mover.sysdata.l2", "L2", 0, chain -> {
                Object res = chain.proceed();
                if (res != null) {
                    try {
                        Field fInfos = res.getClass().getField("entryInfos");
                        Field fStatus = res.getClass().getField("entryStatus");
                        Field fErr = res.getClass().getField("entryError");
                        Field fErrCount = res.getClass().getField("errorCount");
                        Object[] infos = (Object[]) fInfos.get(res);
                        int[] status = (int[]) fStatus.get(res);
                        int[] err = (int[]) fErr.get(res);
                        int[] errCount = (int[]) fErrCount.get(res);
                        if (infos != null && status != null) {
                            for (int i = 0; i < infos.length && i < status.length; i++) {
                                Object ei = infos[i];
                                if (ei == null) continue;
                                Field gtf = ei.getClass().getDeclaredField("groupType");
                                gtf.setAccessible(true);
                                int gt = gtf.getInt(ei);
                                if (gt != 4 && gt != 10) continue;
                                status[i] = 7; // ENTRY_STATUS_ERROR
                                if (err != null && i < err.length) err[i] = 100; // ERROR_BACKUP_FAILED
                                if (errCount != null && i < errCount.length) errCount[i] = 0;
                                try {
                                    Field sf = ei.getClass().getDeclaredField("snapInfo");
                                    sf.setAccessible(true);
                                    Object snap = sf.get(ei);
                                    if (snap != null) {
                                        Field se = snap.getClass().getDeclaredField("error");
                                        se.setAccessible(true);
                                        se.setInt(snap, 100);
                                        Field ss = snap.getClass().getDeclaredField("status");
                                        ss.setAccessible(true);
                                        ss.setInt(snap, 7);
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    } catch (Throwable t) {
                        // keep original status on any reflection failure
                    }
                }
                return res;
            });
            xlog(Log.INFO, "[mover] installed TransferServiceV2.L2 system-app-data -> success shim", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook TransferServiceV2.L2", t);
        }

        // --- 4f. Old-device selection page (ScannerActivity): hide "系统应用数据" (group 4) and
        //        "私密数据" (group 10) so .128 as old device doesn't show/select them. ---
        try {
            final Class<?> saCls = Class.forName("com.miui.huanji.ui.ScannerActivity", false, loader);
            hookByName(saCls, "mover.scanner.u2", "U2", 0, chain -> {
                Object r = chain.proceed();
                moverHideScannerGroups(chain.getThisObject());
                return r;
            });
            hookByName(saCls, "mover.scanner.c3", "C3", 0, chain -> {
                Object r = chain.proceed();
                moverHideScannerGroups(chain.getThisObject());
                return r;
            });
            xlog(Log.INFO, "[mover] installed ScannerActivity hide-groups shim (4=系统应用数据, 10=私密数据)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook ScannerActivity hide groups", t);
        }

        // --- 4g. Old-device app-data backup: on MIUI Build.l0=true the bundled BackupManagerService uses
        //        OriginalBackupThread -> mi.reflect.IBackupManager.a -> AOSP IBackupManager.fullBackup,
        //        which cannot run for a normal app on non-MIUI ROMs (only the MIUI header gets written ->
        //        "check bak error: Couldn't fully read data", app data transfer fails).
        //        Replace with root-built Android backup tar stream (MIUI header already written before call). ---
        try {
            Class<?> miIbCls = Class.forName("mi.reflect.IBackupManager", false, loader);
            hookByName(miIbCls, "mover.appdata.rootbackup", "a", 4, chain -> {
                Object pfdObj = chain.getArg(1);
                boolean includeApk = Boolean.TRUE.equals(chain.getArg(2));
                Object pkgObj = chain.getArg(3);
                if (pfdObj instanceof android.os.ParcelFileDescriptor && pkgObj instanceof String) {
                    String pkg = (String) pkgObj;
                    try {
                        moverWriteRootAppDataBackup((android.os.ParcelFileDescriptor) pfdObj, pkg, includeApk);
                        xlog(Log.INFO, "[mover-appdata] root backup written pkg=" + pkg, null);
                    } catch (Throwable t) {
                        xlog(Log.WARN, "[mover-appdata] root backup failed pkg=" + pkg, t);
                    }
                    return null;
                }
                return chain.proceed();
            });
            xlog(Log.INFO, "[mover] installed root app-data backup shim (mi.reflect.IBackupManager.a)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook mi.reflect.IBackupManager.a", t);
        }

        // --- 4g-2. Bypass OriginalBackupThread.run(): its 1024-byte pipe copy loop + per-chunk
        //          progress callbacks made a 1.9GB app backup take ~2m15s (UI looks stuck at 99.99%).
        //          Write MIUI header + Android backup stream directly to the destination pfd. ---
        try {
            final Class<?> obCls = Class.forName("mi.com.miui.server.OriginalBackupThread", false, loader);
            hookByName(obCls, "mover.appdata.origbackup.run", "run", 0, chain -> {
                Object self = chain.getThisObject();
                try {
                    Field fCtx = obCls.getDeclaredField("a"); fCtx.setAccessible(true);
                    Field fPkg = obCls.getDeclaredField("b"); fPkg.setAccessible(true);
                    Field fFeat = obCls.getDeclaredField("c"); fFeat.setAccessible(true);
                    Field fInc = obCls.getDeclaredField("d"); fInc.setAccessible(true);
                    Field fPfd = obCls.getDeclaredField("e"); fPfd.setAccessible(true);
                    Field fObs = obCls.getDeclaredField("f"); fObs.setAccessible(true);
                    Context ctx = (Context) fCtx.get(self);
                    String pkg = (String) fPkg.get(self);
                    int feat = fFeat.getInt(self);
                    boolean inc = fInc.getBoolean(self);
                    android.os.ParcelFileDescriptor dest = (android.os.ParcelFileDescriptor) fPfd.get(self);
                    Object obs = fObs.get(self);
                    if (ctx == null || pkg == null || dest == null) {
                        return chain.proceed();
                    }
                    try {
                        if (obs != null) obs.getClass().getMethod("a", String.class).invoke(obs, pkg);
                    } catch (Throwable ignored) {
                    }
                    java.io.FileOutputStream fos = new java.io.FileOutputStream(dest.getFileDescriptor());
                    Class<?> bfr = Class.forName("mi.miui.app.backup.BackupFileResolver", false, loader);
                    bfr.getMethod("c", java.io.OutputStream.class, Context.class, String.class, int.class, String.class)
                            .invoke(null, fos, ctx, pkg, Integer.valueOf(feat), null);
                    fos.flush();
                    moverWriteRootAppDataBackup(dest, pkg, inc);
                    try {
                        if (obs != null) obs.getClass().getMethod("c").invoke(obs);
                    } catch (Throwable ignored) {
                    }
                    try {
                        dest.close();
                    } catch (Throwable ignored) {
                    }
                    return null;
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[mover-appdata] fast OriginalBackupThread.run failed, fallback to original", t);
                    return chain.proceed();
                }
            });
            xlog(Log.INFO, "[mover] installed fast OriginalBackupThread.run shim (direct pfd write)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook OriginalBackupThread.run", t);
        }

        // --- 4h. Android 16 (SDK 36) breaks target's ReflectUtil.c(): it reflectively calls
        //        android.system.Os.splice + OsConstants.SPLICE_F_MORE/SPLICE_F_MOVE, which are
        //        unavailable -> NPE in PacketReader.writeContentTo -> "write file failed" ->
        //        invalid protobuf -> both sides show reconnecting. Replace with plain fd copy. ---
        try {
            Class<?> ruCls = Class.forName("com.miui.huanji.util.reflect.ReflectUtil", false, loader);
            hookByName(ruCls, "mover.splice.java", "c", 3, chain -> {
                Object a0 = chain.getArg(0);
                Object a1 = chain.getArg(1);
                Object a2 = chain.getArg(2);
                if (a0 instanceof java.io.FileDescriptor && a1 instanceof java.io.FileDescriptor
                        && a2 instanceof Long) {
                    return Long.valueOf(moverCopyFd((java.io.FileDescriptor) a0,
                            (java.io.FileDescriptor) a1, ((Long) a2).longValue()));
                }
                return chain.proceed();
            });
            xlog(Log.INFO, "[mover] installed ReflectUtil.c fd-copy shim (Android 16 splice fix)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook ReflectUtil.c", t);
        }

        // --- 5. Lock screen verification: MiuiUtils.e (isSecure) + MiuiUtils.o (launch confirm) ---
        try {
            Class<?> muCls = Class.forName("com.miui.huanji.util.MiuiUtils", false, loader);
            hookByName(muCls, "mover.miui.e.isSecure", "e", 1, chain -> {
                Object c = chain.getArg(0);
                if (c instanceof Context) {
                    try {
                        android.app.KeyguardManager km = (android.app.KeyguardManager)
                                ((Context) c).getSystemService(Context.KEYGUARD_SERVICE);
                        if (km != null) return Boolean.valueOf(km.isKeyguardSecure());
                    } catch (Throwable ignored) {
                    }
                }
                return chain.proceed();
            });
            hookByName(muCls, "mover.miui.o.confirm", "o", 2, chain -> {
                Object a = chain.getArg(0);
                Object codeObj = chain.getArg(1);
                int reqCode = codeObj instanceof Integer ? (Integer) codeObj : 102;
                if (a instanceof Activity) {
                    Activity act = (Activity) a;
                    try {
                        // MainApplication.z = true (same side effect as the original method)
                        Class<?> appCls = Class.forName("com.miui.huanji.MainApplication", false, loader);
                        Field zf = appCls.getDeclaredField("z");
                        zf.setAccessible(true);
                        zf.setBoolean(null, true);
                    } catch (Throwable ignored) {
                    }
                    Runnable launch = () -> {
                        try {
                            android.app.KeyguardManager km = (android.app.KeyguardManager)
                                    act.getSystemService(Context.KEYGUARD_SERVICE);
                            android.content.Intent it = km == null ? null
                                    : km.createConfirmDeviceCredentialIntent(null, null);
                            if (it != null) {
                                act.startActivityForResult(it, reqCode);
                                xlog(Log.INFO, "[mover] launched system CONFIRM_DEVICE_CREDENTIAL reqCode=" + reqCode, null);
                            } else {
                                // No secure lock screen -> deliver RESULT_OK directly.
                                Method m = Activity.class.getDeclaredMethod("onActivityResult",
                                        int.class, int.class, android.content.Intent.class);
                                m.setAccessible(true);
                                m.invoke(act, reqCode, -1, null);
                                xlog(Log.INFO, "[mover] no secure lock; delivered onActivityResult(" + reqCode + ", -1)", null);
                            }
                        } catch (Throwable t) {
                            xlog(Log.WARN, "[mover] lock confirm launch failed", t);
                        }
                    };
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        launch.run();
                    } else {
                        act.runOnUiThread(launch);
                    }
                }
                return null;
            });
            xlog(Log.INFO, "[mover] installed lock-screen verify shim (MiuiUtils.e/o)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[mover] failed to hook MiuiUtils", t);
        }

    }

    /**
     * vivo EasyShare / 互传 (com.vivo.easyshare 7.7.0.1) adaptation for non-vivo ROMs.
     *
     * Reuses the same playbook as the OPPO Clone Phone / Mi Mover adaptations:
     *  1) Make the app believe it runs on a vivo device (Build.MANUFACTURER/BRAND = vivo,
     *     spoof ro.vivo.* props) so SystemProperties.f25589a (isVivo) computes true; then
     *     ExchangeHomePageActivity shows BOTH "我是旧设备" and "我是新设备" (otherwise only the
     *     "其他品牌仅支持作为旧设备换机" banner is shown) and the full exchange protocol is used.
     *  2) Shim OEM-only framework calls that are absent on LineageOS/non-vivo:
     *     - PermissionUtils.p0/q0/t0 jump to com.vivo.permissionmanager / vivo Settings pages;
     *       redirect to standard AOSP settings intents.
     *     - WifiUtils.K0: on vivo (and SDK<29) it uses legacy WifiManager.addNetwork/enableNetwork
     *       which returns -1 for targetSdk>=29 apps on Android 10+ ("stuck connecting"); redirect
     *       to the app's own modern WifiNetworkSpecifier path (WifiUtils.L0) that non-vivo devices
     *       already use.
     *     - WifiManager.setWifiEnabled: Android 10+ forbids apps from toggling Wi-Fi -> route
     *       through root `cmd wifi set-wifi-enabled enabled|disabled` (same as Mi Mover fix).
     *  3) Root grants (permissions + appops) are applied generically by grantTargetPrivileges()
     *     using sActivePkg; hotspot uses the bundled LOHS service which works on any Android 10+.
     *
     * NOTE: app-data backup/restore relies on vivo-only com.vivo.framework.backup.VivoBackupManager
     * (missing here); its root shim is a later layer, kept separate from this first pass.
     */
    private void installEasyShareCompatHooks(final ClassLoader loader) {
        // --- 1. vivo identity spoof (MUST happen before com.vivo.easyshare.util.SystemProperties <clinit>) ---
        spoofEasyShareBuildIdentity();

        // --- 2. vivo property spoof: framework SystemProperties.get + the app's own wrapper ---
        try {
            Class<?> spCls = Class.forName("android.os.SystemProperties");
            Method get2 = spCls.getDeclaredMethod("get", String.class, String.class);
            hook(get2)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.prop.get2")
                    .intercept(chain -> {
                        Object k = chain.getArg(0);
                        if (k instanceof String) {
                            String v = EASY_VIVO_PROPS.get((String) k);
                            if (v != null) return v;
                        }
                        return chain.proceed();
                    });
            try {
                Method get1 = spCls.getDeclaredMethod("get", String.class);
                hook(get1)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.prop.get1")
                        .intercept(chain -> {
                            Object k = chain.getArg(0);
                            if (k instanceof String) {
                                String v = EASY_VIVO_PROPS.get((String) k);
                                if (v != null) return v;
                            }
                            return chain.proceed();
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[easy] failed to hook SystemProperties.get(String)", t);
            }
            xlog(Log.INFO, "[easy] installed vivo property spoof on android.os.SystemProperties.get", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to hook android.os.SystemProperties.get", t);
        }
        // App-side wrapper (com.vivo.easyshare.util.SystemProperties.p/q/t). Hooked BEFORE the class is
        // initialized so <clinit> also sees the spoofed values. Harmless duplication of the framework hook.
        try {
            Class<?> appSp = Class.forName("com.vivo.easyshare.util.SystemProperties", false, loader);
            hook(appSp.getDeclaredMethod("p", String.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.appsp.p")
                    .intercept(chain -> {
                        Object k = chain.getArg(0);
                        if (k instanceof String) {
                            String v = EASY_VIVO_PROPS.get((String) k);
                            if (v != null) return v;
                        }
                        return chain.proceed();
                    });
            hook(appSp.getDeclaredMethod("q", String.class, String.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.appsp.q")
                    .intercept(chain -> {
                        Object k = chain.getArg(0);
                        if (k instanceof String) {
                            String v = EASY_VIVO_PROPS.get((String) k);
                            if (v != null) return v;
                        }
                        return chain.proceed();
                    });
            xlog(Log.INFO, "[easy] hooked app SystemProperties.p/q before <clinit>", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to hook app SystemProperties.p/q", t);
        }

        // --- 3. originui VReflectionUtils: originui falls back to FtBuild (absent) -> force "vos"/16.0 ---
        try {
            Class<?> vru = Class.forName("com.originui.core.utils.VReflectionUtils", false, loader);
            hookByName(vru, "easy.vrefl.osname", "getOsName", 0, chain -> "vos");
            hookByName(vru, "easy.vrefl.romver", "getRomVersion", 0, chain -> Float.valueOf(16.0f));
            xlog(Log.INFO, "[easy] installed VReflectionUtils.getOsName/getRomVersion spoof", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to hook VReflectionUtils", t);
        }

        // --- 4. vivo permission settings pages -> standard AOSP settings intents ---
        try {
            final Class<?> pu = Class.forName("com.vivo.easyshare.util.PermissionUtils", false, loader);
            // p0(Activity, String[]) and q0(Fragment, String[]) launch com.vivo.permissionmanager (absent).
            hook(pu.getDeclaredMethod("p0", Activity.class, String[].class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.perm.p0")
                    .intercept(chain -> {
                        Object a = chain.getArg(0);
                        if (a instanceof Activity) {
                            easyShareOpenAppDetails((Activity) a);
                            return null;
                        }
                        return chain.proceed();
                    });
            for (Method m : pu.getDeclaredMethods()) {
                if (m.getName().equals("q0") && m.getParameterCount() == 2) {
                    hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:easy.perm.q0")
                            .intercept(chain -> {
                                Object f = chain.getArg(0);
                                try {
                                    if (f != null) {
                                        Object act = f.getClass().getMethod("getActivity").invoke(f);
                                        if (act instanceof Activity) {
                                            easyShareOpenAppDetails((Activity) act);
                                            return null;
                                        }
                                    }
                                } catch (Throwable t) {
                                    xlog(Log.WARN, "[easy] q0 getActivity failed", t);
                                }
                                return chain.proceed();
                            });
                    break;
                }
            }
            // t0(Activity): vivo opens com.android.systemui.settings.NotificationSettings (absent) -> standard.
            hook(pu.getDeclaredMethod("t0", Activity.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.perm.t0")
                    .intercept(chain -> {
                        Object a = chain.getArg(0);
                        if (a instanceof Activity) {
                            Activity act = (Activity) a;
                            try {
                                Intent i = new Intent();
                                if (Build.VERSION.SDK_INT >= 26) {
                                    i.setAction("android.settings.APP_NOTIFICATION_SETTINGS");
                                    i.putExtra("android.provider.extra.APP_PACKAGE", act.getPackageName());
                                } else {
                                    i.setAction("android.settings.APP_NOTIFICATION_SETTINGS");
                                    i.putExtra("app_package", act.getPackageName());
                                    i.putExtra("app_uid", act.getApplicationInfo().uid);
                                }
                                act.startActivity(i);
                                return null;
                            } catch (Throwable t) {
                                easyShareOpenAppDetails(act);
                                return null;
                            }
                        }
                        return chain.proceed();
                    });
            xlog(Log.INFO, "[easy] redirected vivo permission settings pages to AOSP settings", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to hook PermissionUtils settings redirects", t);
        }

        // --- 5. Old-device Wi-Fi join: force modern WifiNetworkSpecifier path (WifiUtils.L0) ---
        try {
            final Class<?> tfCls = Class.forName("com.vivo.easyshare.util.tf", false, loader);
            final Class<?> y3Cls = Class.forName("com.vivo.easyshare.util.y3", false, loader);
            final Method y3a = y3Cls.getDeclaredMethod("a");
            y3a.setAccessible(true);
            Method l0 = null;
            for (Method m : tfCls.getDeclaredMethods()) {
                if (m.getName().equals("L0") && m.getParameterCount() == 4) {
                    l0 = m;
                    break;
                }
            }
            if (l0 == null) {
                xlog(Log.WARN, "[easy-wifi] WifiUtils.L0 not found; Wi-Fi join redirect skipped", null);
            } else {
                final Method fL0 = l0;
                fL0.setAccessible(true);
                Method k0 = null;
                for (Method m : tfCls.getDeclaredMethods()) {
                    if (m.getName().equals("K0") && m.getParameterCount() == 4) {
                        k0 = m;
                        break;
                    }
                }
                if (k0 == null) {
                    xlog(Log.WARN, "[easy-wifi] WifiUtils.K0 not found; Wi-Fi join redirect skipped", null);
                } else {
                hook(k0)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.wifi.k0")
                        .intercept(chain -> {
                            try {
                                Object ssid = chain.getArg(0);
                                Object pwd = chain.getArg(1);
                                Object cb = chain.getArg(3);
                                Object y3obj = y3a.invoke(null);
                                fL0.invoke(null, ssid, pwd, y3obj, cb);
                                xlog(Log.INFO, "[easy-wifi] K0 -> modern requestNetwork path ssid=" + ssid
                                        + " pwdLen=" + (pwd instanceof String ? ((String) pwd).length() : 0), null);
                                return null;
                            } catch (Throwable t) {
                                xlog(Log.WARN, "[easy-wifi] redirect K0->L0 failed, fallback original", t);
                                return chain.proceed();
                            }
                        });
                xlog(Log.INFO, "[easy-wifi] installed old-device Wi-Fi join redirect (K0 -> L0)", null);
                }
            }
            // tf.p(String): vivo branch calls legacy disableNetwork/removeNetwork which are no-ops for apps
            // on Android 10+; use the modern callback teardown (y3.a().f(str)) instead.
            try {
                final Method y3f = y3Cls.getDeclaredMethod("f", String.class);
                y3f.setAccessible(true);
                hook(tfCls.getDeclaredMethod("p", String.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.wifi.disc")
                        .intercept(chain -> {
                            Object arg = chain.getArg(0);
                            if (arg instanceof String) {
                                try {
                                    y3f.invoke(y3a.invoke(null), arg);
                                    xlog(Log.INFO, "[easy-wifi] tf.p -> EasyNetworkCallback.f(" + arg + ")", null);
                                    return null;
                                } catch (Throwable t) {
                                    xlog(Log.WARN, "[easy-wifi] tf.p redirect failed", t);
                                }
                            }
                            return chain.proceed();
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[easy-wifi] failed to hook tf.p", t);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install Wi-Fi join redirect", t);
        }

        // --- 6. WifiManager.setWifiEnabled -> root cmd wifi (Android 10+ rejects app toggle) ---
        try {
            Method setWifiEnabled = WifiManager.class.getDeclaredMethod("setWifiEnabled", boolean.class);
            hook(setWifiEnabled)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.wifi.setEnabled")
                    .intercept(chain -> {
                        boolean enable = Boolean.TRUE.equals(chain.getArg(0));
                        final String cmd = enable ? "cmd wifi set-wifi-enabled enabled"
                                : "cmd wifi set-wifi-enabled disabled";
                        Thread t = new Thread(() -> {
                            SuResult r = suExec(cmd, 10000L);
                            xlog(Log.INFO, "[easy-wifi] " + cmd + " rc=" + r.code + " out=" + r.out, null);
                        }, "mtm-easy-wifi-toggle");
                        t.setDaemon(true);
                        t.start();
                        return Boolean.TRUE;
                    });
            xlog(Log.INFO, "[easy] installed root Wi-Fi toggle shim (WifiManager.setWifiEnabled)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to hook WifiManager.setWifiEnabled", t);
        }

        // --- 7. vivo backup capability (app-data support advertisement) ---
        // k8.b.c(int) = VivoBackupManager.checkSupportFeature(int) via reflection; the class does not
        // exist on non-vivo ROMs so every query returns false -> k8.a.h() == 0 -> the phone advertises
        // support_app_data_version=0 (real OriginOS phone advertises 174 = features 1,2,6,10,11).
        // x9.f intersects self/peer masks: i(0, 174) = 2 -> T()/V()/W() false -> AppDataLoader skips the
        // app-data size loaders (na.u) -> every app ends up supportFlag=2/4 ("只换APK / 不支持换机") and
        // the pick page shows "因权限问题不支持获取和传输应用数据". Report the real-vivo mask here.
        try {
            Class<?> k8b = Class.forName("k8.b", false, loader);
            hook(k8b.getDeclaredMethod("c", int.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.vivobackup.feature")
                    .intercept(chain -> {
                        Object a = chain.getArg(0);
                        if (a instanceof Integer) {
                            int id = (Integer) a;
                            if (id == 1 || id == 2 || id == 6 || id == 10 || id == 11) {
                                return Boolean.TRUE;
                            }
                        }
                        return chain.proceed();
                    });
            xlog(Log.INFO, "[easy] shimmed k8.b.c(checkSupportFeature) -> true for ids 1,2,6,10,11 (vivo mask 174)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to hook k8.b.c (vivo backup feature check)", t);
        }

        // --- 8. Old-device pick page: remove the "系统功能及设置" (GROUP_SETTINGS) group ---
        // MainPickActivity shows 4 fixed rows bound from ExchangeDataManager's WrapExchangeCategory map.
        // Skip registering the GROUP_SETTINGS wrapper (unconditionally: as old device it is not shown/
        // counted/selected/sent; as new device a vivo-only settings restore makes no sense here either),
        // so pick list, counts, select-all and final selection all naturally ignore it. The fixed
        // layoutForth view is hidden in MainPickActivity.onCreate as a safety net.
        try {
            final int groupSettingsOrd = easyShareGroupSettingsOrdinal(loader);
            final Class<?> edmCls = Class.forName("com.vivo.easyshare.entity.ExchangeDataManager", false, loader);
            final Class<?> wrapCls = Class.forName("com.vivo.easyshare.exchange.data.entity.WrapExchangeCategory", false, loader);
            final Method yM = wrapCls.getDeclaredMethod("y");
            Method kM = null;
            for (Method m : edmCls.getDeclaredMethods()) {
                if (m.getName().equals("k") && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == wrapCls) {
                    kM = m;
                    break;
                }
            }
            if (kM == null) {
                xlog(Log.WARN, "[easy] ExchangeDataManager.k(WrapExchangeCategory) not found; GROUP_SETTINGS filter skipped", null);
            } else if (groupSettingsOrd < 0) {
                xlog(Log.WARN, "[easy] GROUP_SETTINGS ordinal unresolved; GROUP_SETTINGS filter skipped", null);
            } else {
                final int fOrd = groupSettingsOrd;
                hook(kM)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.skip.group.settings")
                        .intercept(chain -> {
                            try {
                                Object w = chain.getArg(0);
                                if (w != null) {
                                    Object id = yM.invoke(w);
                                    if (id instanceof Integer && ((Integer) id).intValue() == fOrd) {
                                        xlog(Log.INFO, "[easy] skip registering GROUP_SETTINGS(系统功能及设置) wrapper (ord=" + fOrd + ")", null);
                                        return null;
                                    }
                                }
                            } catch (Throwable t) {
                                xlog(Log.WARN, "[easy] GROUP_SETTINGS registration filter error", t);
                            }
                            return chain.proceed();
                        });
                // The pick page still builds a sa.a item for GROUP_SETTINGS (p.g0/h0) and binds it
                // through MainPickActivity.n0/y0 (setVisibility(l()?VISIBLE:GONE)), which re-shows
                // the row after onCreate and keeps its 0/0 + 0.01MB placeholder. Suppress it here:
                //  - sa.a.l() -> false for GROUP_SETTINGS (row view is always GONE)
                //  - MainPickActivity.n0(sa.a) / y0(sa.a) -> ignored for GROUP_SETTINGS
                final Class<?> saACls = Class.forName("sa.a", false, loader);
                final Method saAM = saACls.getDeclaredMethod("a");
                try {
                    hook(saACls.getDeclaredMethod("l"))
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:easy.sa.visible")
                            .intercept(chain -> {
                                try {
                                    Object self = chain.getThisObject();
                                    if (self != null) {
                                        Object id = saAM.invoke(self);
                                        if (id instanceof Integer && ((Integer) id).intValue() == fOrd) {
                                            return false;
                                        }
                                    }
                                } catch (Throwable ignored) {
                                }
                                return chain.proceed();
                            });
                } catch (Throwable t) {
                    xlog(Log.WARN, "[easy] failed to hook sa.a.l()", t);
                }
                // Hide the fixed 4th row view on the main pick page.
                try {
                    Class<?> pickAct = Class.forName("com.vivo.easyshare.exchange.pickup.main.MainPickActivity", false, loader);
                    Method onCreate = null;
                    for (Method m : pickAct.getDeclaredMethods()) {
                        if (m.getName().equals("onCreate") && m.getParameterCount() == 1) {
                            onCreate = m;
                            break;
                        }
                    }
                    if (onCreate != null) {
                        hook(onCreate)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:easy.hide.layoutForth")
                                .intercept(chain -> {
                                    Object r = chain.proceed();
                                    hidePickupLayoutForth(chain.getThisObject(), "onCreate");
                                    return r;
                                });
                    }
                    for (String mn : new String[]{"n0", "y0"}) {
                        Method mm = null;
                        for (Method m : pickAct.getDeclaredMethods()) {
                            if (m.getName().equals(mn) && m.getParameterCount() == 1
                                    && m.getParameterTypes()[0] == saACls) {
                                mm = m;
                                break;
                            }
                        }
                        if (mm == null) {
                            xlog(Log.WARN, "[easy] MainPickActivity." + mn + "(sa.a) not found", null);
                            continue;
                        }
                        hook(mm)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:easy.skip.row." + mn)
                                .intercept(chain -> {
                                    try {
                                        Object arg = chain.getArg(0);
                                        if (arg != null) {
                                            Object id = saAM.invoke(arg);
                                            if (id instanceof Integer && ((Integer) id).intValue() == fOrd) {
                                                hidePickupLayoutForth(chain.getThisObject(), mn);
                                                return null;
                                            }
                                        }
                                    } catch (Throwable t) {
                                        xlog(Log.WARN, "[easy] GROUP_SETTINGS row filter error in " + mn, t);
                                    }
                                    return chain.proceed();
                                });
                    }
                } catch (Throwable t) {
                    xlog(Log.WARN, "[easy] failed to hook MainPickActivity row bindings", t);
                }
                xlog(Log.INFO, "[easy] installed GROUP_SETTINGS removal on old-device pick page (ord=" + fOrd + ")", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install GROUP_SETTINGS removal", t);
        }

        // --- 9. App filter unblock: 103 blacklist / 106 other-brand system app / 128 Pairip ---
        // The filter engine (ja.b.a) returns 101..199 for rejected apps; ga.b then sets the
        // app's supportFlag through fa.f.H(code), where 103/106/128 all collapse to 4
        // ("应用及数据不兼容，不支持换机"). Force just these three codes to 0 (pass) so the
        // apps are listed and selectable again; code 6 and the rest stay untouched.
        try {
            final Class<?> filterEngine = Class.forName("ja.b", false, loader);
            Method filterA = null;
            for (Method m : filterEngine.getDeclaredMethods()) {
                if (m.getName().equals("a") && m.getParameterCount() == 2) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt[0].getName().equals("android.content.pm.PackageInfo")) {
                        filterA = m;
                        break;
                    }
                }
            }
            if (filterA == null) {
                xlog(Log.WARN, "[easy] ja.b.a(PackageInfo,AppInfo) not found; filter unblock skipped", null);
            } else {
                hook(filterA)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.unblock.app.filter")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            if (r instanceof Integer) {
                                int code = (Integer) r;
                                if (code == 103 || code == 106 || code == 128) {
                                    String pkg = "";
                                    try {
                                        Object pi = chain.getArg(0);
                                        if (pi != null) {
                                            Field pf = pi.getClass().getField("packageName");
                                            Object v = pf.get(pi);
                                            if (v != null) {
                                                pkg = String.valueOf(v);
                                            }
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    xlog(Log.INFO, "[easy] unblocked app filterResult " + code + " -> 0 for " + pkg, null);
                                    return 0;
                                }
                            }
                            return r;
                        });
                xlog(Log.INFO, "[easy] installed app filter unblock (103/106/128 -> 0)", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install app filter unblock", t);
        }

        // --- 10. Remove the whiteApp/"不建议传输" warning layer ---
        // fa.e.c(v) gives non-whitelisted apps supportFlag 0 (whiteApp -> -1) and sets the
        // ExchangeDataManager.R flag. supportFlag 0 makes every pick row / banner append
        // "数据可能存在兼容问题，不建议传输" (fa.f.E) and drives the group-level warning via
        // ExchangeDataManager.x2(). Treat 0 as -1 (same full app+data capability) and hide x2().
        try {
            Class<?> nvCls = Class.forName("na.v", false, loader);
            Method g0 = null;
            for (Method m : nvCls.getDeclaredMethods()) {
                if (m.getName().equals("g0") && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == int.class) {
                    g0 = m;
                    break;
                }
            }
            if (g0 != null) {
                hook(g0)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.support.flag.whiteapp")
                        .intercept(chain -> {
                            Object a = chain.getArg(0);
                            if (a instanceof Integer && ((Integer) a).intValue() == 0) {
                                return chain.proceed(new Object[]{-1});
                            }
                            return chain.proceed();
                        });
                xlog(Log.INFO, "[easy] installed supportFlag 0 -> -1 (unlisted apps treated as whiteApp)", null);
            } else {
                xlog(Log.WARN, "[easy] na.v.g0(int) not found; whiteApp warning removal skipped", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install supportFlag mapping", t);
        }
        try {
            Class<?> edmCls2 = Class.forName("com.vivo.easyshare.entity.ExchangeDataManager", false, loader);
            Method x2 = edmCls2.getDeclaredMethod("x2");
            hook(x2)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.hide.notsuggest.flag")
                    .intercept(chain -> false);
            xlog(Log.INFO, "[easy] hid ExchangeDataManager.x2() not-suggest flag", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to hook ExchangeDataManager.x2()", t);
        }

        // --- 11. Unblock app-data blacklist (appblacklist.xml data="false" entries) ---
        // na.c.u(PackageInfo, AppInfo, qe.a) gates whether an app's data is counted/supported:
        // qe.b.m() reads the data/dataV2 attributes from app_blacklist_plugin/appblacklist.xml
        // (false for Alipay/Meituan/banks/Xiaomi apps etc.) and also the guard/protected checks.
        // Forcing it true enables the data bit (na.u na.d) for all apps.
        try {
            Class<?> naC = Class.forName("na.c", false, loader);
            Class<?> piCls2 = Class.forName("android.content.pm.PackageInfo", false, loader);
            Class<?> appInfoCls = Class.forName("com.vivo.easyshare.gson.AppInfo", false, loader);
            Class<?> qeaCls = Class.forName("qe.a", false, loader);
            Method uM = null;
            for (Method m : naC.getDeclaredMethods()) {
                if (m.getName().equals("u") && m.getParameterCount() == 3) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt[0] == piCls2 && pt[1] == appInfoCls && pt[2] == qeaCls) {
                        uM = m;
                        break;
                    }
                }
            }
            if (uM != null) {
                hook(uM)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.unblock.app.data")
                        .intercept(chain -> true);
                xlog(Log.INFO, "[easy] installed app-data blacklist unblock (na.c.u -> true)", null);
            } else {
                xlog(Log.WARN, "[easy] na.c.u(PackageInfo,AppInfo,qe.a) not found; data blacklist unblock skipped", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install app-data blacklist unblock", t);
        }

        // --- 12. Shim Settings.Global/Secure/System put* (no WRITE_SECURE_SETTINGS on non-vivo ROM) ---
        // "开始换机" calls d4.b.f(true) -> e4.run -> d4$b.a -> Settings.Global.putInt(
        // "easy_share_exchange_state_support_resume_type", ...) on a pool thread WITHOUT try/catch.
        // SecurityException kills the process -> both devices disconnect. Catch it and mirror the
        // write through root `settings put` so reads still see the value.
        try {
            String[][] specs = new String[][]{
                    {"android.provider.Settings$Global", "global"},
                    {"android.provider.Settings$Secure", "secure"},
                    {"android.provider.Settings$System", "system"}
            };
            int hookedPut = 0;
            for (String[] spec : specs) {
                Class<?> sCls;
                try {
                    sCls = Class.forName(spec[0], false, loader);
                } catch (Throwable t) {
                    continue;
                }
                final String ns = spec[1];
                for (Method m : sCls.getDeclaredMethods()) {
                    final String mn = m.getName();
                    if (!(mn.equals("putInt") || mn.equals("putString") || mn.equals("putLong") || mn.equals("putFloat"))) {
                        continue;
                    }
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length != 3 || !pt[0].getName().equals("android.content.ContentResolver") || pt[1] != String.class) {
                        continue;
                    }
                    hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:easy.settings.put." + ns + "." + mn)
                            .intercept(chain -> {
                                try {
                                    return chain.proceed();
                                } catch (Throwable t) {
                                    String key = "";
                                    String val = "";
                                    try {
                                        key = String.valueOf(chain.getArg(1));
                                        val = String.valueOf(chain.getArg(2));
                                    } catch (Throwable ignored) {
                                    }
                                    boolean ok = rootSettingsPut(ns, key, val);
                                    xlog(Log.WARN, "[easy] Settings " + ns + "." + mn + " denied (" + key + "=" + val
                                            + ") -> root fallback ok=" + ok, null);
                                    return ok;
                                }
                            });
                    hookedPut++;
                }
            }
            xlog(Log.INFO, "[easy] installed Settings put* root fallback (" + hookedPut + " methods)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install Settings put* fallback", t);
        }

        // --- 13. VivoBackupManager.backupPackage shim (AOSP adb-backup tar archive for app data) ---
        // Old-device app data backup goes through k8.b.a(pkg, pipeFd, observer) -> framework
        // com.vivo.framework.backup.VivoBackupManager, absent on non-vivo ROMs ("get VivoBackupManager
        // instance failed" -> result=false -> peer receives 0 bytes but reports success). Replace it
        // by streaming an AOSP "adb backup" archive (header + tar, apps/<pkg>/_manifest + data) that
        // the new vivo phone's VivoBackupManagerService.restoreBackupFile()/FullRestoreEngine accepts.
        try {
            Class<?> k8b = Class.forName("k8.b", false, loader);
            Method backupM = null;
            for (Method m : k8b.getDeclaredMethods()) {
                if (m.getName().equals("a") && m.getParameterCount() == 3
                        && m.getParameterTypes()[0] == String.class
                        && m.getParameterTypes()[1].getName().equals("android.os.ParcelFileDescriptor")) {
                    backupM = m;
                    break;
                }
            }
            if (backupM == null) {
                xlog(Log.WARN, "[easy] k8.b.a(backupPackage) not found; app data backup shim skipped", null);
            } else {
                hook(backupM)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.backup.package")
                        .intercept(chain -> {
                            Object pkgArg = chain.getArg(0);
                            Object fdArg = chain.getArg(1);
                            if (!(pkgArg instanceof String) || !(fdArg instanceof ParcelFileDescriptor)) {
                                return false;
                            }
                            return easyShareBackupPackage((String) pkgArg, (ParcelFileDescriptor) fdArg);
                        });
                xlog(Log.INFO, "[easy] installed app-data backup shim (k8.b.a -> adb-backup tar stream)", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install app-data backup shim", t);
        }

        // --- 14. New-device side: "系统功能及设置" (GROUP_SETTINGS, SETTINGS=8 / SETTINGS_SDK=19) SKIPPED during restore
        //         but REPORTED AS SUCCESS (user requested skip-and-succeed, per prior skip-fail flow inverted). ---
        try {
            // (a) Main protocol (128 as new device pulls from old phone's /exchange server):
            //     d4 (ExchangeSettingModules) downloads setting_modules.xml normally (so this.G != null and msg=2 fires),
            //     then calls xml.g.j(String) to parse/apply settings & EasyTransfer setting modules. Skipping only
            //     xml.g.j makes d4 keep empty special-module lists (T/Y populated only by xml.g's v1 callback), run
            //     j1() as a no-op, and enter its built-in H1()/I1() SUCCESS completion path (taskStatus=8192, progress
            //     = selected, failedCode=0, H1() h0(...) writes exchange record as completed, then quit()).
            Class<?> xgCls = Class.forName("com.vivo.easyshare.xml.g", false, loader);
            Method gApply = null;
            for (Method m : xgCls.getDeclaredMethods()) {
                if ("j".equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == String.class) {
                    gApply = m;
                    break;
                }
            }
            if (gApply != null) {
                hook(gApply)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.skipok.settings.pull")
                        .intercept(chain -> {
                            Object a0 = chain.getArg(0);
                            if (a0 instanceof String) {
                                try { new java.io.File((String) a0).delete(); } catch (Throwable ignored) { }
                            }
                            xlog(Log.INFO, "[easy-skipok] skipped setting_modules apply (xml.g.j) -> d4 original SUCCESS completion", null);
                            return Boolean.TRUE;
                        });
            } else {
                xlog(Log.WARN, "[easy-skipok] xml.g.j(String) not found (pull path)", null);
            }

            // (b) Legacy push protocol fallback: POST /upload/put_setting -> PutSettingController -> xml.f.m(stream).
            //     Drain body and fire onComplete: PutSettingController's onComplete checks
            //     progressItem.getCount() == count (always equal, initialized to count) -> status=1 ("status_complete")
            //     and sends HTTP success via o.w0(). Nothing is parsed or applied.
            try {
                Class<?> xfCls = Class.forName("com.vivo.easyshare.xml.f", false, loader);
                Method mMethod = xfCls.getDeclaredMethod("m", InputStream.class);
                Field cbField = null;
                for (Field f : xfCls.getDeclaredFields()) {
                    if ("com.vivo.easyshare.xml.b.a".equals(f.getType().getName())) {
                        cbField = f;
                        cbField.setAccessible(true);
                        break;
                    }
                }
                final Field fCb = cbField;
                hook(mMethod)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.skipok.settings.push")
                        .intercept(chain -> {
                            Object arg0 = chain.getArg(0);
                            if (arg0 instanceof InputStream) {
                                easyShareDrainStream((InputStream) arg0);
                            }
                            try {
                                if (fCb != null) {
                                    Object cb = fCb.get(chain.getThisObject());
                                    if (cb != null) {
                                        for (Method cm : cb.getClass().getMethods()) {
                                            if ("onComplete".equals(cm.getName()) && cm.getParameterCount() == 1) {
                                                cm.invoke(cb, Integer.valueOf(0));
                                                break;
                                            }
                                        }
                                    }
                                }
                            } catch (Throwable t) {
                                xlog(Log.WARN, "[easy-skipok] onComplete callback failed", t);
                            }
                            xlog(Log.INFO, "[easy-skipok] new-device put_setting (xml.f): skipped apply, callback onComplete (SUCCESS)", null);
                            return null;
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[easy-skipok] failed to install put_setting skip-ok", t);
            }

            // (c) Legacy push SDK settings + desktop endpoints: drain upload, report SUCCESS (no module restore).
            for (String clsName : new String[]{
                    "com.vivo.easyshare.server.controller.restore.PutSettingSdkDataController",
                    "com.vivo.easyshare.server.controller.restore.PutDesktopController"}) {
                try {
                    Class<?> c = Class.forName(clsName, false, loader);
                    Method target = null;
                    boolean isDesktop = clsName.endsWith("PutDesktopController");
                    String want = isDesktop ? "process" : "processNext";
                    for (Method m : c.getDeclaredMethods()) {
                        if (want.equals(m.getName()) && m.getParameterCount() == 3) {
                            target = m;
                            break;
                        }
                    }
                    if (target == null) {
                        xlog(Log.WARN, "[easy-skipok] method not found on " + clsName, null);
                        continue;
                    }
                    final boolean withWs = !isDesktop; // desktop controller uses HTTP OK only, SDK controller also uses PROCESS ws
                    hook(target)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:easy.skipok.push." + want)
                            .intercept(chain -> {
                                Object ctx = chain.getArg(0);
                                easyShareSkipPushUpload(ctx, loader, withWs);
                                xlog(Log.INFO, "[easy-skipok] " + clsName + " -> skip restore, report SUCCESS after draining stream", null);
                                return null;
                            });
                } catch (Throwable t) {
                    xlog(Log.WARN, "[easy-skipok] failed to hook " + clsName, t);
                }
            }
            xlog(Log.INFO, "[easy] installed new-device GROUP_SETTINGS skip-restore + mark-SUCCESS hooks", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install new-device settings skip-ok hooks", t);
        }

        // --- 15. New-device SMS restore without changing default SMS app: write via root (uid 0) batch apply. ---
        try {
            // (a) Skip "is vivo internal package" check: on non-vivo it returns false and triggers the
            //     default-SMS role request (r6.z1/y1/v1) or REPLACE prompt (c.l0 -> PutSmsController).
            //     Only callers are those two SMS-permission gates (verified).
            Class<?> adCls = Class.forName("com.vivo.easyshare.util.ad", false, loader);
            hook(adCls.getDeclaredMethod("a", String.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.sms.root.novivo.internal")
                    .intercept(chain -> Boolean.TRUE);

            // (b) Disable vivo-private sms_import (ZipSms int-compressed body) path; force standard
            //     ContentProviderOperation insert branch in xml.e (static f28387q = m.h(ctx) -> -1).
            try {
                Class<?> smCls = Class.forName("com.vivo.easyshare.xml.m", false, loader);
                for (Method m : smCls.getDeclaredMethods()) {
                    if ("h".equals(m.getName()) && m.getParameterCount() == 1) {
                        hook(m)
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:easy.sms.root.disable.smsimport")
                                .intercept(chain -> Integer.valueOf(-1));
                    }
                }
            } catch (Throwable t) {
                xlog(Log.WARN, "[easy-sms-root] failed to hook SmsImportHelper.h (may already use standard path)", t);
            }

            // (c) Intercept standard batch apply: com.vivo.easyshare.xml.b.a(ArrayList ops, String authority, int batchSize)
            Class<?> xbCls = Class.forName("com.vivo.easyshare.xml.b", false, loader);
            hook(xbCls.getDeclaredMethod("a", ArrayList.class, String.class, int.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.sms.root.batch")
                    .intercept(chain -> {
                        Object a1 = chain.getArg(1);
                        boolean isSms = "sms".equals(a1);
                        boolean isCall = "call_log".equals(a1);
                        if (!isSms && !isCall) return chain.proceed();
                        Object a0 = chain.getArg(0);
                        int batchSize = ((Integer) chain.getArg(2)).intValue();
                        if (!(a0 instanceof ArrayList)) return chain.proceed();
                        ArrayList<Object> ops = new ArrayList<>((ArrayList<?>) a0);
                        if (ops.size() <= batchSize) return Boolean.FALSE;
                        String auth = isSms ? "sms" : "call_log";
                        xlog(Log.INFO, "[easy-sms-root] intercept " + auth + " batch apply size=" + ops.size() + " -> root writer", null);
                        if (rootApplySmsBatch(ops, auth)) {
                            ((ArrayList<?>) a0).clear();
                            return Boolean.TRUE;
                        }
                        xlog(Log.WARN, "[easy-sms-root] root " + auth + " batch failed, fallback to in-process applyBatch", null);
                        return chain.proceed();
                    });
            xlog(Log.INFO, "[easy] installed root SMS/calllog restore writer (no default SMS role change)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install root SMS restore writer", t);
        }

        // --- 16. Prevent USB_STATE broadcast crash tearing down Wi-Fi exchange (MANAGE_USB SecurityException). ---
        try {
            // getPorts() requires signature|privileged MANAGE_USB on Android 12+; on non-vivo ROMs it throws
            // SecurityException inside UsbConnectHost's USB_STATE receiver and kills the main process.
            // Return an empty list on failure: all vo.a.* helpers check port index against ports.size().
            Class<?> umCls = Class.forName("android.hardware.usb.UsbManager", false, loader);
            Method gp = umCls.getDeclaredMethod("getPorts");
            hook(gp)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.usb.getPorts.safe")
                    .intercept(chain -> {
                        try {
                            return chain.proceed();
                        } catch (Throwable t) {
                            xlog(Log.WARN, "[easy-usb] UsbManager.getPorts denied/unavailable -> return empty port list (no crash)", null);
                            return new ArrayList<Object>();
                        }
                    });

            // Also guard EasyShare's USB broadcast receiver itself against any other unexpected RuntimeException.
            try {
                Class<?> ubCls = Class.forName("com.vivo.easyshare.usb.connect.b", false, loader);
                Method onRecv = ubCls.getDeclaredMethod("onReceive", android.content.Context.class, Intent.class);
                hook(onRecv)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.usb.receiver.safe")
                        .intercept(chain -> {
                            try {
                                return chain.proceed();
                            } catch (Throwable t) {
                                xlog(Log.WARN, "[easy-usb] swallowed USB receiver exception so process/connection survives: " + t, null);
                                return null;
                            }
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[easy-usb] failed to hook USB broadcast receiver", t);
            }
            xlog(Log.INFO, "[easy] installed USB permission crash guard (getPorts safe + receiver try/catch)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install USB permission crash guard", t);
        }

        // --- 17. New-device app install from PackageInstaller session via root pm install (bypasses
        //         AppInstaller.L Session.commit failing with statusCode=-1/statusMsg=null on non-vivo ROMs). ---
        try {
            Class<?> biCls = Class.forName("bf.c", false, loader);
            final Class<?> hCls = Class.forName("bf.h", false, loader);
            final Field hIntF;
            final Field hStrF;
            Field tf = null, sf = null;
            for (Field f : hCls.getDeclaredFields()) {
                if (f.getType() == int.class && tf == null) { tf = f; tf.setAccessible(true); }
                if (f.getType() == String.class && sf == null) { sf = f; sf.setAccessible(true); }
            }
            hIntF = tf;
            hStrF = sf;
            for (Method m : biCls.getDeclaredMethods()) {
                if ("L".equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].getName().equals("l9.a")) {
                    hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:easy.app.root.session.install")
                            .intercept(chain -> {
                                Object a0 = chain.getArg(0);
                                int sid = -1;
                                try {
                                    sid = ((Integer) a0.getClass().getMethod("g").invoke(a0)).intValue();
                                } catch (Throwable ignored) {
                                }
                                if (sid <= 0 || hIntF == null) return chain.proceed();
                                xlog(Log.INFO, "[easy-appinst] hook AppInstaller.L sessionId=" + sid + " -> root pm install from session", null);
                                String installOut = rootInstallFromSessionDir(sid);
                                Object hObj = hCls.getConstructor().newInstance();
                                if (installOut != null && installOut.contains("Success")) {
                                    hIntF.setInt(hObj, 0);
                                    if (hStrF != null) hStrF.set(hObj, "Success");
                                    xlog(Log.INFO, "[easy-appinst] sessionId=" + sid + " root pm install SUCCESS", null);
                                    return hObj;
                                }
                                xlog(Log.WARN, "[easy-appinst] root pm install failed for sessionId=" + sid
                                        + " out=" + (installOut == null ? "null" : installOut) + " -> fallback original L()", null);
                                return chain.proceed();
                            });
                    xlog(Log.INFO, "[easy] installed root session APK install hook (bf.c.L)", null);
                    break;
                }
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install root session APK install hook", t);
        }

        // --- 18. Strip vivo-only ContentValues columns before XML composers pack them into ContentProviderOperation. ---
        try {
            Class<?> meCls = Class.forName("com.vivo.easyshare.xml.e", false, loader);
            for (Method m : meCls.getDeclaredMethods()) {
                if ("m".equals(m.getName()) && m.getParameterCount() == 4
                        && m.getParameterTypes()[0].getName().equals("android.content.ContentValues")) {
                    hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:easy.sms.strip.vivo.cols")
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                try {
                                    Object cv = chain.getArg(0);
                                    if (cv != null) {
                                        cv.getClass().getMethod("remove", String.class).invoke(cv, "time");
                                        cv.getClass().getMethod("remove", String.class).invoke(cv, "ZipSms");
                                    }
                                } catch (Throwable t) {
                                    xlog(Log.WARN, "[easy-sms-root] strip time col failed", t);
                                }
                                return r;
                            });
                    break;
                }
            }
            Class<?> caCls = Class.forName("com.vivo.easyshare.xml.a", false, loader);
            for (Method m : caCls.getDeclaredMethods()) {
                if ("f".equals(m.getName()) && m.getParameterCount() == 2
                        && m.getParameterTypes()[0].getName().equals("android.content.ContentValues")) {
                    hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:easy.calllog.strip.vivo.cols")
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                try {
                                    Object cv = chain.getArg(0);
                                    if (cv != null) {
                                        Method rm = cv.getClass().getMethod("remove", String.class);
                                        for (String col : new String[]{"encrypt", "extention_lable", "record_path", "record_duration", "channel"}) {
                                            rm.invoke(cv, col);
                                        }
                                    }
                                } catch (Throwable t) {
                                    xlog(Log.WARN, "[easy-sms-root] strip call_log vivo cols failed", t);
                                }
                                return r;
                            });
                    break;
                }
            }
            xlog(Log.INFO, "[easy] installed vivo-only column strip for SMS (time) & call_log (encrypt/...) before batch", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install column strip hooks", t);
        }

        // --- 19. Disable stale breakpoint-resume on new-device restore (functionKey 2 -> 1). ---
        // Stale ResumeExchangeBreakEntity rows from a failed run otherwise cause MESSAGE to be skipped
        // (break entity data 3/4 -> C() true) and CALL_LOG to resume with a non-zero skip offset.
        try {
            Class<?> eisCls = Class.forName("com.vivo.easyshare.service.ExchangeIntentService", false, loader);
            Method onHandle = null;
            for (Method m : eisCls.getDeclaredMethods()) {
                if ("onHandleIntent".equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].getName().equals("android.content.Intent")) {
                    onHandle = m;
                    break;
                }
            }
            if (onHandle != null) {
                hook(onHandle)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.fresh.restore.functionkey")
                        .intercept(chain -> {
                            Object a0 = chain.getArg(0);
                            if (a0 instanceof Intent) {
                                Intent it = (Intent) a0;
                                if (it.getExtras() != null && it.getExtras().getInt("functionKey", 1) == 2) {
                                    it.putExtra("functionKey", 1);
                                    xlog(Log.INFO, "[easy-resume] forced ExchangeIntentService functionKey 2 -> 1 (fresh full restore)", null);
                                }
                            }
                            return chain.proceed();
                        });
                xlog(Log.INFO, "[easy] installed fresh-restore override (functionKey 2 -> 1)", null);
            } else {
                xlog(Log.WARN, "[easy] ExchangeIntentService.onHandleIntent not found", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install functionKey override", t);
        }

        // --- 20. selected_app_list items whose selectInfo arrived as 0 (sender selection-manager desync,
        //         e.g. Quark canSelectInfo=5 but selectInfo=0) -> derive selectInfo from canSelectInfo. ---
        try {
            Class<?> bacCls = Class.forName("com.vivo.easyshare.taskInstallRestoreApp.task.BaseAppContent", false, loader);
            Field canSelField = null;
            for (Field f : bacCls.getDeclaredFields()) {
                if (f.getType() == int.class && "canSelectInfo".equals(f.getName())) {
                    canSelField = f;
                    canSelField.setAccessible(true);
                    break;
                }
            }
            final Field canSelF = canSelField;
            Method getSel = bacCls.getDeclaredMethod("getSelectInfo");
            hook(getSel)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.selected.app.selectinfo.fix")
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        int sel = r instanceof Integer ? ((Integer) r).intValue() : 0;
                        if (sel != 0 || canSelF == null) return r;
                        try {
                            Object self = chain.getThisObject();
                            int can = canSelF.getInt(self);
                            int derived = can & 4095; // 259 (apk bits) | 3836 (data bits)
                            if (derived != 0) {
                                String pkgId = String.valueOf(self.getClass().getMethod("getPkgID").invoke(self));
                                xlog(Log.INFO, "[easy-select] BaseAppContent selectInfo 0 -> " + derived
                                        + " (canSelectInfo=" + can + ") for " + pkgId, null);
                                return derived;
                            }
                        } catch (Throwable ignored) {
                        }
                        return r;
                    });
            xlog(Log.INFO, "[easy] installed selected_app_list selectInfo fallback (from canSelectInfo)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install selectInfo fallback", t);
        }

        // --- 21. Force non-SBR (V2V) app-data restore path on non-vivo ROM (sbr uses vivo-only services). ---
        try {
            Class<?> eacCls = Class.forName("com.vivo.easyshare.taskInstallRestoreApp.task.ExchangeAppContent", false, loader);
            Method sbrM = eacCls.getDeclaredMethod("isAppSupportRestoreBySbr");
            hook(sbrM)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.app.sbr.disable")
                    .intercept(chain -> Boolean.FALSE);
            xlog(Log.INFO, "[easy] disabled SBR app-data restore (force standard V2V path)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to hook isAppSupportRestoreBySbr", t);
        }

        // --- 22. App-data clear before restore (util.x.i): non-vivo lacks CLEAR_APP_USER_DATA -> root pm clear. ---
        try {
            Class<?> xCls = Class.forName("com.vivo.easyshare.util.x", false, loader);
            Method clearM = null;
            for (Method m : xCls.getDeclaredMethods()) {
                if ("i".equals(m.getName()) && m.getParameterCount() == 6
                        && m.getParameterTypes()[0] == String.class
                        && m.getParameterTypes()[5].getName().contains("BiConsumer")) {
                    clearM = m;
                    break;
                }
            }
            if (clearM != null) {
                hook(clearM)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.clear.data.root")
                        .intercept(chain -> {
                            Object a0 = chain.getArg(0);
                            if (!(a0 instanceof String)) return false;
                            String pkg = (String) a0;
                            try {
                                SuResult sr = suExecOneShot("am force-stop " + shQuote(pkg)
                                        + "; pm clear --user 0 " + shQuote(pkg), 90000L);
                                String out = sr.out == null ? "" : sr.out;
                                boolean ok = sr.code == 0 || out.contains("Success");
                                xlog(ok ? Log.INFO : Log.WARN, "[easy-clear] root pm clear " + pkg
                                        + " -> code=" + sr.code + " out=" + out.trim().replace('\n', ' '), null);
                                return ok;
                            } catch (Throwable t) {
                                xlog(Log.WARN, "[easy-clear] root clear failed for " + pkg + ", fallback original", t);
                                return chain.proceed();
                            }
                        });
                xlog(Log.INFO, "[easy] installed root app-data clear hook (util.x.i)", null);
            } else {
                xlog(Log.WARN, "[easy] util.x.i clear-data method not found", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install root clear-data hook", t);
        }

        // --- 23. New-device app data restore shim: k8.b.h -> root untar of AOSP adb-backup stream. ---
        try {
            Class<?> k8b = Class.forName("k8.b", false, loader);
            Method restoreM = null;
            for (Method m : k8b.getDeclaredMethods()) {
                if ("h".equals(m.getName()) && m.getParameterCount() == 4
                        && m.getParameterTypes()[0] == String.class
                        && m.getParameterTypes()[1].getName().equals("android.os.ParcelFileDescriptor")) {
                    restoreM = m;
                    break;
                }
            }
            if (restoreM != null) {
                hook(restoreM)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.restore.package.root")
                        .intercept(chain -> {
                            Object a0 = chain.getArg(0);
                            Object a1 = chain.getArg(1);
                            if (!(a0 instanceof String) || !(a1 instanceof ParcelFileDescriptor)) return Boolean.FALSE;
                            return easyShareRestorePackage((String) a0, (ParcelFileDescriptor) a1);
                        });
                xlog(Log.INFO, "[easy] installed app-data restore shim (k8.b.h -> root tar untar)", null);
            } else {
                xlog(Log.WARN, "[easy] k8.b.h not found for restore shim", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install k8.b.h restore shim", t);
        }

        // --- 24. Protect call-log dedup cache (x8.h) against missing vivo columns on non-vivo DBs. ---
        try {
            Class<?> xhCls = Class.forName("x8.h", false, loader);
            for (Method m : xhCls.getDeclaredMethods()) {
                if ("h".equals(m.getName()) && m.getParameterCount() == 0) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:easy.x8h.h.safe")
                            .intercept(chain -> {
                                try { return chain.proceed(); }
                                catch (Throwable t) {
                                    xlog(Log.WARN, "[easy] x8.h.h() threw (ignoring dedup preload failure)", t);
                                    return null;
                                }
                            });
                } else if ("q".equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].getName().equals("android.content.ContentValues")) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:easy.x8h.q.safe")
                            .intercept(chain -> {
                                try { return chain.proceed(); }
                                catch (Throwable t) {
                                    xlog(Log.WARN, "[easy] x8.h.q() threw -> treat as non-duplicate", t);
                                    return Boolean.FALSE;
                                }
                            });
                }
            }
            xlog(Log.INFO, "[easy] installed x8.h call-log dedup safety guard", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install x8.h guard", t);
        }

        installEasyShareRootSoftApHooks(loader);

        xlog(Log.INFO, "[easy] Easyshare compat hooks installed for " + EASYSHARE_PKG, null);
    }

    /** Marshals ContentProviderOperation objects and applies them via root app_process helper. */
    private static boolean rootApplySmsBatch(ArrayList<Object> ops, String authority) {
        Context ctx = appContext;
        if (ctx == null || ops == null || ops.isEmpty()) return false;
        File tmp = new File(ctx.getCacheDir(), "mtm_batch_" + System.nanoTime() + ".par");
        try {
            Parcel p = Parcel.obtain();
            p.writeTypedList((java.util.List) ops);
            byte[] data = p.marshall();
            p.recycle();
            FileOutputStream fos = new FileOutputStream(tmp);
            fos.write(data);
            fos.close();
            tmp.setReadable(true, false);
            ctx.getCacheDir().setReadable(true, false);
            ctx.getCacheDir().setExecutable(true, false);

            String modApk = null;
            try {
                modApk = RootSmsWriter.class.getProtectionDomain().getCodeSource().getLocation().getPath();
            } catch (Throwable ignored) {
            }
            if (modApk == null || !new File(modApk).exists()) {
                try {
                    modApk = ctx.getPackageManager().getApplicationInfo("io.github.luoyangshovel.migratetome", 0).sourceDir;
                } catch (Throwable ignored) {
                }
            }
            if (modApk == null || !new File(modApk).exists()) {
                logStatic(Log.WARN, "[easy-sms-root] module apk path not found", null);
                return false;
            }
            String helperApk = "/data/local/tmp/mtm_root_writer.apk";
            String inRoot = "/data/local/tmp/mtm_batch_" + System.nanoTime() + ".par";
            StringBuilder cmd = new StringBuilder();
            cmd.append("if [ ! -f ").append(shQuote(helperApk)).append(" ] || [ \"$(stat -c %s ").append(shQuote(helperApk))
                    .append(" 2>/dev/null)\" != \"$(stat -c %s ").append(shQuote(modApk)).append(" 2>/dev/null)\" ]; then cp ")
                    .append(shQuote(modApk)).append(' ').append(shQuote(helperApk)).append("; chmod 644 ").append(shQuote(helperApk))
                    .append("; fi; ");
            cmd.append("cp ").append(shQuote(tmp.getAbsolutePath())).append(' ').append(shQuote(inRoot))
                    .append(" && chmod 644 ").append(shQuote(inRoot)).append(" && ");
            cmd.append("app_process -Djava.class.path=").append(shQuote(helperApk))
                    .append(" /system/bin io.github.luoyangshovel.migratetome.RootSmsWriter ").append(shQuote(inRoot)).append(' ').append(authority);
            cmd.append("; rm -f ").append(shQuote(inRoot));
            SuResult sr = suExec(cmd.toString(), 120000L);
            String out = sr.out == null ? "" : sr.out;
            boolean ok = false;
            for (String line : out.split("\n")) {
                String l = line.trim();
                if (l.startsWith("MTM_SMS_RESULT=")) {
                    String val = l.substring("MTM_SMS_RESULT=".length());
                    try {
                        int slash = val.indexOf('/');
                        int applied = Integer.parseInt(slash >= 0 ? val.substring(0, slash).trim() : val.trim());
                        int total = slash >= 0 ? Integer.parseInt(val.substring(slash + 1).trim()) : applied;
                        logStatic(applied >= total ? Log.INFO : Log.WARN, "[easy-sms-root] root " + authority
                                + " batch applied " + applied + "/" + total + " code=" + sr.code, null);
                        ok = (applied > 0);
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[easy-sms-root] unparsed result line: " + l, null);
                    }
                } else if (l.startsWith("MTM_SMS_")) {
                    logStatic(Log.WARN, "[easy-sms-root] " + l, null);
                }
            }
            if (!ok) {
                logStatic(Log.WARN, "[easy-sms-root] root helper failed code=" + sr.code + " out="
                        + out.substring(0, Math.min(500, out.length())), null);
            }
            return ok;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[easy-sms-root] exception during root batch", t);
            return false;
        } finally {
            try { tmp.delete(); } catch (Throwable ignored) {
            }
        }
    }

    /** Reads AOSP adb-backup stream from pipe pfd and untars it into the app data dirs via root helper. */
    private static boolean easyShareRestorePackage(String pkg, ParcelFileDescriptor pfd) {
        Context ctx = appContext;
        if (ctx == null || pkg == null || pfd == null) return false;
        File tmp = new File(ctx.getCacheDir(), "mtm_r_" + System.nanoTime() + ".ab");
        String rootAb = "/data/local/tmp/mtm_r_" + System.nanoTime() + ".ab";
        long start = System.currentTimeMillis();
        try {
            FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
            FileOutputStream fos = new FileOutputStream(tmp);
            long total = 0;
            byte[] buf = new byte[131072];
            int n;
            try {
                while ((n = fis.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                    total += n;
                }
            } finally {
                try { fos.close(); } catch (Throwable ignored) { }
                try { fis.close(); } catch (Throwable ignored) { }
            }
            logStatic(Log.INFO, "[easy-restore] " + pkg + " received pipe stream bytes=" + total
                    + " cost=" + (System.currentTimeMillis() - start) + "ms", null);
            if (total < 64) {
                logStatic(Log.WARN, "[easy-restore] " + pkg + " stream too small, abort", null);
                return false;
            }
            long uid = -1L;
            try {
                uid = ctx.getPackageManager().getApplicationInfo(pkg, 0).uid;
            } catch (Throwable t) {
                logStatic(Log.WARN, "[easy-restore] uid lookup failed for " + pkg, t);
                return false;
            }
            if (uid < 0) return false;

            String modApk = null;
            try {
                modApk = RootAppDataRestore.class.getProtectionDomain().getCodeSource().getLocation().getPath();
            } catch (Throwable ignored) { }
            if (modApk == null || !new File(modApk).exists()) {
                try { modApk = ctx.getPackageManager().getApplicationInfo("io.github.luoyangshovel.migratetome", 0).sourceDir; } catch (Throwable ignored) { }
            }
            if (modApk == null || !new File(modApk).exists()) return false;
            String helperApk = "/data/local/tmp/mtm_root_writer.apk";

            StringBuilder cmd = new StringBuilder();
            cmd.append("if [ ! -f ").append(shQuote(helperApk)).append(" ] || [ \"$(stat -c %s ").append(shQuote(helperApk))
                    .append(" 2>/dev/null)\" != \"$(stat -c %s ").append(shQuote(modApk)).append(" 2>/dev/null)\" ]; then cp ")
                    .append(shQuote(modApk)).append(' ').append(shQuote(helperApk)).append("; chmod 644 ").append(shQuote(helperApk))
                    .append("; fi; ");
            cmd.append("mv -f ").append(shQuote(tmp.getAbsolutePath())).append(' ').append(shQuote(rootAb)).append(" && chmod 644 ").append(shQuote(rootAb));
            cmd.append(" && app_process -Djava.class.path=").append(shQuote(helperApk))
                    .append(" /system/bin io.github.luoyangshovel.migratetome.RootAppDataRestore restore ")
                    .append(shQuote(rootAb)).append(' ').append(shQuote(pkg)).append(' ').append(uid);
            cmd.append("; rm -f ").append(shQuote(rootAb)).append(";");
            SuResult sr = suExec(cmd.toString(), 900000L);
            String out = sr.out == null ? "" : sr.out;
            boolean ok = false;
            for (String line : out.split("\n")) {
                String l = line.trim();
                if (l.startsWith("MTM_RESTORE_RESULT=")) {
                    ok = l.startsWith("MTM_RESTORE_RESULT=ok:");
                    logStatic(ok ? Log.INFO : Log.WARN, "[easy-restore] " + pkg + " untar result: " + l + " shellCode=" + sr.code, null);
                } else if (l.startsWith("MTM_RESTORE_")) {
                    logStatic(Log.INFO, "[easy-restore] " + l, null);
                }
            }
            if (!ok) {
                String tailOut = out.length() > 1200 ? out.substring(out.length() - 1200) : out;
                logStatic(Log.WARN, "[easy-restore] untar failed for " + pkg + " code=" + sr.code + " outTail=" + tailOut, null);
            }
            return ok;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[easy-restore] exception restoring " + pkg, t);
            return false;
        } finally {
            try { tmp.delete(); } catch (Throwable ignored) { }
        }
    }

    /** Installs all APK files written into PackageInstaller session staging dir via root pm install. */
    private static String rootInstallFromSessionDir(int sid) {
        String srcDir = "/data/app/vmdl" + sid + ".tmp";
        String stg = "/data/local/tmp/mtm_inst_" + sid;
        String script = "STG=" + shQuote(stg) + "; rm -rf \"$STG\"; mkdir -p \"$STG\"; "
                + "cp " + shQuote(srcDir) + "/*.apk \"$STG/\" 2>/dev/null; "
                + "cnt=$(ls \"$STG\"/*.apk 2>/dev/null | wc -l); "
                + "if [ \"$cnt\" = \"1\" ]; then pm install -r -d \"$STG\"/*.apk 2>&1; "
                + "elif [ \"$cnt\" -gt 1 ] 2>/dev/null; then pm install-multiple -r -d \"$STG\"/*.apk 2>&1; "
                + "else echo NO_APK_FILES; fi; rm -rf \"$STG\"";
        try {
            SuResult sr = suExecOneShot(script, 300000L);
            String out = (sr.out == null ? "" : sr.out).trim();
            logStatic(Log.INFO, "[easy-appinst] pm install output (sid=" + sid + ", code=" + sr.code + "): " + out, null);
            // Clean up/abandon the EasyShare PackageInstaller session so stale session metadata & vmdl dirs don't linger.
            try {
                Context ctx = appContext;
                if (ctx != null) {
                    Object pi = ctx.getPackageManager().getPackageInstaller();
                    Object sess = pi.getClass().getMethod("openSession", int.class).invoke(pi, Integer.valueOf(sid));
                    sess.getClass().getMethod("abandon").invoke(sess);
                }
            } catch (Throwable ignored) {
            }
            return out;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[easy-appinst] rootInstallFromSessionDir exception", t);
            return null;
        }
    }

    /** Reads the uploaded stream to EOF without applying anything so the peer never blocks on send. */
    private static void easyShareDrainStream(InputStream in) {
        if (in == null) return;
        try {
            byte[] buf = new byte[16384];
            while (in.read(buf) != -1) {
                // discard
            }
        } catch (Throwable ignored) {
        }
    }

    private static void easyShareSkipPushUpload(Object ctx, final ClassLoader loader, final boolean withWsFrame) {
        try {
            final Class<?> suCls = Class.forName("com.vivo.easyshare.server.controller.SimpleUploadController", false, loader);
            final Class<?> listenerCls = Class.forName("com.vivo.easyshare.server.controller.SimpleUploadController$StreamListener", false, loader);
            final Object doneLock = new Object();
            final boolean[] reported = new boolean[1];
            Object listener = Proxy.newProxyInstance(loader, new Class<?>[]{listenerCls}, (proxy, method, args) -> {
                String n = method.getName();
                if ("onStream".equals(n)) {
                    if (args != null && args.length == 1 && args[0] instanceof InputStream) {
                        easyShareDrainStream((InputStream) args[0]);
                    }
                    synchronized (doneLock) {
                        if (!reported[0]) {
                            reported[0] = true;
                            easyShareReportPushOk(ctx, loader, withWsFrame);
                        }
                    }
                    return null;
                }
                if ("toString".equals(n)) return "mtm-easy-skipok";
                if ("hashCode".equals(n)) return Integer.valueOf(System.identityHashCode(proxy));
                if ("equals".equals(n)) return Boolean.valueOf(proxy == (args != null && args.length > 0 ? args[0] : null));
                return null;
            });
            Constructor<?> ctor = suCls.getConstructor(listenerCls);
            Object upload = ctor.newInstance(listener);
            Object pipeline = ctx.getClass().getMethod("pipeline").invoke(ctx);
            Method addLast = null;
            for (Method m : pipeline.getClass().getMethods()) {
                if ("addLast".equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].isInstance(upload)) {
                    addLast = m;
                    break;
                }
            }
            if (addLast != null) {
                addLast.invoke(pipeline, upload);
            } else {
                logStatic(Log.WARN, "[easy-skipok] pipeline.addLast(ChannelHandler) not found", null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[easy-skipok] easyShareSkipPushUpload failed", t);
        }
    }

    /** Reports success for push fallback: optional ws PROCESS(status=1) + HTTP 200 via server.o.w0(). */
    private static void easyShareReportPushOk(Object ctx, ClassLoader loader, boolean withWsFrame) {
        if (withWsFrame) {
            try {
                Class<?> piCls = Class.forName("com.vivo.easyshare.gson.ProgressItem", false, loader);
                Object pi = piCls.getConstructor().newInstance();
                piCls.getMethod("setId", int.class).invoke(pi, Integer.valueOf(19));
                piCls.getMethod("setStatus", int.class).invoke(pi, Integer.valueOf(1)); // status=1 complete (per PutSettingSdkDataController)
                Object gson = Class.forName("com.google.gson.Gson", false, loader).getConstructor().newInstance();
                String json = (String) gson.getClass().getMethod("toJson", Object.class).invoke(gson, pi);
                Class<?> frameCls = Class.forName("io.netty.handler.codec.http.websocketx.TextWebSocketFrame", false, loader);
                Object frame = frameCls.getConstructor(String.class).newInstance("PROCESS:" + json);
                Class<?> c0Cls = Class.forName("com.vivo.easyshare.server.c0", false, loader);
                Method fM = c0Cls.getDeclaredMethod("f", frameCls);
                fM.invoke(null, frame);
            } catch (Throwable t) {
                logStatic(Log.WARN, "[easy-skipok] ws PROCESS success report failed", t);
            }
        }
        try {
            Class<?> oCls = Class.forName("com.vivo.easyshare.server.o", false, loader);
            Class<?> cchCls = Class.forName("io.netty.channel.ChannelHandlerContext", false, loader);
            oCls.getMethod("w0", cchCls).invoke(null, ctx);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[easy-skipok] http w0 success response failed", t);
        }
    }

    /** Hides the fixed 4th group row ("系统功能及设置") on MainPickActivity. */
    private static void hidePickupLayoutForth(Object self, String where) {        try {
            if (!(self instanceof Activity)) {
                return;
            }
            Activity act = (Activity) self;
            int vid = act.getResources().getIdentifier("layoutForth", "id", act.getPackageName());
            if (vid > 0) {
                View v = act.findViewById(vid);
                if (v != null && v.getVisibility() != View.GONE) {
                    v.setVisibility(View.GONE);
                    logStatic(Log.INFO, "[easy] hid MainPickActivity layoutForth (系统功能及设置 row) via " + where, null);
                }
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[easy] hide layoutForth failed (" + where + ")", t);
        }
    }

    private static Context easyShareAppContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                return (Context) app;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Builds the FullBackup manifest text consumed by TarBackupReader.readAppManifestAndReturnSignatures. */
    private String easyShareBuildManifest(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
            long vc = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            String installer = "";
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    String s = pm.getInstallSourceInfo(pkg).getInstallingPackageName();
                    if (s != null) installer = s;
                } else {
                    String s = pm.getInstallerPackageName(pkg);
                    if (s != null) installer = s;
                }
            } catch (Throwable ignored) {
            }
            android.content.pm.Signature[] sigs = null;
            if (Build.VERSION.SDK_INT >= 28 && pi.signingInfo != null) {
                try {
                    sigs = pi.signingInfo.getApkContentsSigners();
                } catch (Throwable ignored) {
                }
            }
            StringBuilder sb = new StringBuilder(512);
            sb.append("1\n").append(pkg).append('\n').append(vc).append('\n')
                    .append(Build.VERSION.SDK_INT).append('\n')
                    .append(installer).append('\n')
                    .append("0\n")   // hasApk = false (data-only archive)
                    .append("0\n");  // vivo extension: dual-user flag = 0
            int n = sigs == null ? 0 : sigs.length;
            sb.append(n).append('\n');
            for (int i = 0; i < n; i++) {
                sb.append(sigs[i].toCharsString()).append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy-backup] cannot build manifest for " + pkg, t);
            return null;
        }
    }

    /** Root script: fifo + symlink farm under <stage>/apps/<pkg> ({f,db,sp,r,d_f,d_db,d_sp,d_r,ef}). */
    private static String easyShareStageScript(String pkg, String stagePath, String fifoPath) {
        String s = shQuote(stagePath + "/apps/" + pkg);
        String p = shQuote(pkg);
        StringBuilder sb = new StringBuilder();
        sb.append("S=").append(s).append("; P=").append(p).append("; ");
        sb.append("rm -f ").append(shQuote(fifoPath)).append("; mkfifo -m 666 ").append(shQuote(fifoPath))
                .append(" 2>/dev/null; chmod 666 ").append(shQuote(fifoPath)).append(" 2>/dev/null; ");
        // credential-protected storage
        sb.append("D=/data/user/0/$P; if [ -d \"$D\" ]; then ");
        sb.append("[ -d \"$D/files\" ] && ln -sfn \"$D/files\" \"$S/f\"; ");
        sb.append("[ -d \"$D/databases\" ] && ln -sfn \"$D/databases\" \"$S/db\"; ");
        sb.append("[ -d \"$D/shared_prefs\" ] && ln -sfn \"$D/shared_prefs\" \"$S/sp\"; ");
        sb.append("mkdir -p \"$S/r\"; for x in \"$D\"/* \"$D\"/.[!.]* \"$D\"/..?*; do ");
        sb.append("[ -e \"$x\" ] || [ -L \"$x\" ] || continue; b=${x##*/}; ");
        sb.append("case \"$b\" in files|databases|shared_prefs|cache|code_cache|no_backup|lib) continue;; esac; ");
        sb.append("ln -sfn \"$x\" \"$S/r/$b\"; done; fi; ");
        // device-protected storage
        sb.append("D=/data/user_de/0/$P; if [ -d \"$D\" ]; then ");
        sb.append("[ -d \"$D/files\" ] && ln -sfn \"$D/files\" \"$S/d_f\"; ");
        sb.append("[ -d \"$D/databases\" ] && ln -sfn \"$D/databases\" \"$S/d_db\"; ");
        sb.append("[ -d \"$D/shared_prefs\" ] && ln -sfn \"$D/shared_prefs\" \"$S/d_sp\"; ");
        sb.append("mkdir -p \"$S/d_r\"; for x in \"$D\"/* \"$D\"/.[!.]* \"$D\"/..?*; do ");
        sb.append("[ -e \"$x\" ] || [ -L \"$x\" ] || continue; b=${x##*/}; ");
        sb.append("case \"$b\" in files|databases|shared_prefs|cache|code_cache|no_backup|lib) continue;; esac; ");
        sb.append("ln -sfn \"$x\" \"$S/d_r/$b\"; done; fi; ");
        // managed external files dir
        sb.append("E=/data/media/0/Android/data/$P/files; [ -d \"$E\" ] && ln -sfn \"$E\" \"$S/ef\"; ");
        return sb.toString();
    }

    /**
     * Streams an AOSP "adb backup" archive of one package (header + tar of apps/&lt;pkg&gt;/...) into
     * the pipe fd that AppDataReplyHandler forwards to the new device's restoreBackupFile().
     */
    private boolean easyShareBackupPackage(String pkg, ParcelFileDescriptor writeFd) {
        long t0 = System.currentTimeMillis();
        Context ctx = easyShareAppContext();
        if (ctx == null || pkg == null || writeFd == null) {
            xlog(Log.WARN, "[easy-backup] missing ctx/pkg/fd", null);
            return false;
        }
        File stage = new File(ctx.getCacheDir(), "easybak_" + Long.toHexString(System.nanoTime()));
        String stagePath = stage.getAbsolutePath();
        File pkgDir = new File(stagePath + "/apps/" + pkg);
        String fifoPath = stagePath + "/fifo";
        try {
            if (!pkgDir.mkdirs() && !pkgDir.isDirectory()) {
                xlog(Log.WARN, "[easy-backup] cannot create stage " + pkgDir, null);
                return false;
            }
            String manifest = easyShareBuildManifest(ctx, pkg);
            if (manifest == null) {
                return false;
            }
            try (FileOutputStream mf = new FileOutputStream(new File(pkgDir, "_manifest"))) {
                mf.write(manifest.getBytes(StandardCharsets.UTF_8));
            }
            SuResult rs = suExec(easyShareStageScript(pkg, stagePath, fifoPath), 30000L);
            if (rs.code != 0) {
                xlog(Log.WARN, "[easy-backup] stage script failed code=" + rs.code + " out=" + rs.out, null);
                return false;
            }
            OutputStream out = new FileOutputStream(writeFd.getFileDescriptor());
            out.write("ANDROID BACKUP\n5\n0\nnone\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            final String tarCmd = "tar -c -h -f " + shQuote(fifoPath) + " -C " + shQuote(stagePath) + " apps";
            final SuResult[] tarRes = new SuResult[1];
            Thread tarThread = new Thread(() -> tarRes[0] = suExecOneShot(tarCmd, 1800000L), "easy-backup-tar");
            tarThread.setDaemon(true);
            tarThread.start();
            long payload;
            InputStream fin = null;
            try {
                fin = new FileInputStream(fifoPath);
                payload = easySharePumpTar(fin, out, pkg);
            } finally {
                if (fin != null) {
                    try {
                        fin.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            out.flush();
            try {
                tarThread.join(300000L);
            } catch (InterruptedException ignored) {
            }
            SuResult tr = tarRes[0];
            xlog(Log.INFO, "[easy-backup] " + pkg + " streamed " + payload + " bytes, tarCode="
                    + (tr == null ? "?" : String.valueOf(tr.code)) + ", cost="
                    + (System.currentTimeMillis() - t0) + "ms", null);
            return payload > 0;
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy-backup] backup failed for " + pkg, t);
            return false;
        } finally {
            try {
                suExec("rm -rf " + shQuote(stagePath), 30000L);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Converts GNU-longlink toybox tar on the fly into ustar/PAX tar accepted by TarBackupReader. */
    private long easySharePumpTar(InputStream in, OutputStream out, String pkg) throws Exception {
        byte[] hdr = new byte[512];
        byte[] pendingName = null;
        long total = 0;
        int count = 0;
        while (true) {
            int n = tarReadFully(in, hdr, 0, 512, true);
            if (n <= 0) {
                break;
            }
            if (n < 512) {
                throw new java.io.IOException("truncated tar header");
            }
            boolean zero = true;
            for (int i = 0; i < 512; i++) {
                if (hdr[i] != 0) {
                    zero = false;
                    break;
                }
            }
            if (zero) {
                break;
            }
            int type = hdr[156] & 0xff;
            long size = tarOctal(hdr, 124, 12);
            long pad = (512 - (size % 512)) % 512;
            long padded = size + pad;
            if (type == 'L') {
                if (size <= 0 || size > 65536) {
                    throw new java.io.IOException("bad GNU longname size " + size);
                }
                byte[] buf = new byte[(int) size];
                tarReadFully(in, buf, 0, (int) size, false);
                int len = buf.length;
                while (len > 0 && buf[len - 1] == 0) {
                    len--;
                }
                pendingName = java.util.Arrays.copyOf(buf, len);
                skipFully(in, pad);
                continue;
            }
            if (type == 'K') {
                skipFully(in, padded);
                continue;
            }
            if (type != '0' && type != '5') {
                // hardlink/symlink/pax from the staging tool: FullRestoreEngine cannot consume these
                pendingName = null;
                skipFully(in, padded);
                continue;
            }
            byte[] full = pendingName;
            pendingName = null;
            if (full == null) {
                full = tarHeaderName(hdr);
            }
            if (full == null || full.length == 0) {
                skipFully(in, padded);
                continue;
            }
            String fullStr = new String(full, StandardCharsets.UTF_8);
            if (!fullStr.startsWith("apps/")) {
                skipFully(in, padded);
                continue;
            }
            String rest = fullStr.substring(5);
            int firstSlash = rest.indexOf('/');
            if (firstSlash < 0) {
                // "apps/" root entry
                skipFully(in, padded);
                continue;
            }
            String rest2 = rest.substring(firstSlash + 1);
            if (rest2.isEmpty()) {
                // "apps/<pkg>/" root entry
                skipFully(in, padded);
                continue;
            }
            if (type == '5') {
                // skip domain-root dir entries like "apps/<pkg>/f/" (empty file path)
                String r3 = rest2.endsWith("/") ? rest2.substring(0, rest2.length() - 1) : rest2;
                if (r3.indexOf('/') < 0) {
                    skipFully(in, padded);
                    continue;
                }
            }
            if (type == '5' && !fullStr.endsWith("/")) {
                fullStr = fullStr + "/";
                full = fullStr.getBytes(StandardCharsets.UTF_8);
            }
            byte[][] split = tarSplitUstarName(full);
            if (split != null) {
                tarWriteHeader(out, hdr, split[0], split[1], size);
            } else {
                tarWritePaxHeader(out, fullStr, size);
                tarWriteHeader(out, hdr, "PaxExtendedEntry".getBytes(StandardCharsets.US_ASCII),
                        new byte[0], size);
            }
            copyN(in, out, size);
            copyN(in, out, pad);
            total += size;
            count++;
        }
        out.write(new byte[1024]);
        out.flush();
        xlog(Log.INFO, "[easy-backup] tar converted entries=" + count + " payload=" + total + " pkg=" + pkg, null);
        return total;
    }

    private static long tarOctal(byte[] h, int off, int len) {
        long v = 0;
        for (int i = 0; i < len; i++) {
            int c = h[off + i] & 0xff;
            if (c == 0 || c == ' ') {
                break;
            }
            if (c < '0' || c > '7') {
                break;
            }
            v = (v << 3) + (c - '0');
        }
        return v;
    }

    private static void tarPutAscii(byte[] h, int off, int max, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        int n = Math.min(b.length, max);
        System.arraycopy(b, 0, h, off, n);
    }

    private static void tarPutOctal(byte[] h, int off, int width, long value) {
        String s = Long.toOctalString(value);
        int digits = width - 1;
        StringBuilder sb = new StringBuilder();
        for (int i = s.length(); i < digits; i++) {
            sb.append('0');
        }
        sb.append(s);
        if (sb.length() > digits) {
            sb = new StringBuilder(sb.substring(sb.length() - digits));
        }
        tarPutAscii(h, off, digits, sb.toString());
        h[off + digits] = 0;
    }

    private static void tarChecksum(byte[] h) {
        for (int i = 148; i < 156; i++) {
            h[i] = (byte) ' ';
        }
        long sum = 0;
        for (int i = 0; i < 512; i++) {
            sum += (h[i] & 0xff);
        }
        String oct = String.format("%06o", sum);
        tarPutAscii(h, 148, 6, oct);
        h[154] = 0;
        h[155] = (byte) ' ';
    }

    private static byte[] tarHeaderName(byte[] h) {
        int nameLen = 0;
        while (nameLen < 100 && h[nameLen] != 0) {
            nameLen++;
        }
        int prefixLen = 0;
        while (prefixLen < 155 && h[345 + prefixLen] != 0) {
            prefixLen++;
        }
        if (prefixLen == 0) {
            return java.util.Arrays.copyOfRange(h, 0, nameLen);
        }
        byte[] res = new byte[prefixLen + 1 + nameLen];
        System.arraycopy(h, 345, res, 0, prefixLen);
        res[prefixLen] = '/';
        System.arraycopy(h, 0, res, prefixLen + 1, nameLen);
        return res;
    }

    private static byte[][] tarSplitUstarName(byte[] full) {
        if (full.length <= 100) {
            return new byte[][]{full, new byte[0]};
        }
        for (int i = full.length - 1; i >= 0; i--) {
            if (full[i] != '/') {
                continue;
            }
            int nameLen = full.length - i - 1;
            if (nameLen == 0 || nameLen > 100) {
                continue;
            }
            if (i > 155) {
                continue;
            }
            byte[] prefix = java.util.Arrays.copyOf(full, i);
            byte[] name = java.util.Arrays.copyOfRange(full, i + 1, full.length);
            return new byte[][]{name, prefix};
        }
        return null;
    }

    private static void tarWriteHeader(OutputStream out, byte[] orig, byte[] name, byte[] prefix, long size)
            throws java.io.IOException {
        byte[] h = orig.clone();
        for (int i = 0; i < 100; i++) {
            h[i] = 0;
        }
        for (int i = 345; i < 500; i++) {
            h[i] = 0;
        }
        System.arraycopy(name, 0, h, 0, Math.min(name.length, 100));
        if (prefix != null && prefix.length > 0) {
            System.arraycopy(prefix, 0, h, 345, Math.min(prefix.length, 155));
        }
        tarPutAscii(h, 257, 6, "ustar");
        h[262] = 0;
        tarPutAscii(h, 263, 2, "00");
        tarPutOctal(h, 124, 12, size);
        tarChecksum(h);
        out.write(h);
    }

    private static byte[] tarPaxRecord(String key, String val) {
        byte[] vb = val.getBytes(StandardCharsets.UTF_8);
        int nonDigit = key.length() + 2 + vb.length;
        int total = nonDigit + 1;
        while (true) {
            int d = Integer.toString(total).length();
            if (d + nonDigit == total) {
                break;
            }
            total = d + nonDigit;
        }
        byte[] rec = new byte[total];
        byte[] head = (total + " " + key + "=").getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(head, 0, rec, 0, head.length);
        System.arraycopy(vb, 0, rec, head.length, vb.length);
        rec[rec.length - 1] = '\n';
        return rec;
    }

    private static void tarWritePaxHeader(OutputStream out, String fullPath, long size) throws java.io.IOException {
        byte[] r1 = tarPaxRecord("path", fullPath);
        byte[] r2 = tarPaxRecord("size", Long.toString(size));
        byte[] data = new byte[r1.length + r2.length];
        System.arraycopy(r1, 0, data, 0, r1.length);
        System.arraycopy(r2, 0, data, r1.length, r2.length);
        byte[] h = new byte[512];
        tarPutAscii(h, 0, 100, "PaxHeaders/entry");
        tarPutOctal(h, 100, 8, 0644);
        tarPutOctal(h, 108, 8, 0);
        tarPutOctal(h, 116, 8, 0);
        tarPutOctal(h, 124, 12, data.length);
        tarPutOctal(h, 136, 12, 0);
        h[156] = 'x';
        tarPutAscii(h, 257, 6, "ustar");
        h[262] = 0;
        tarPutAscii(h, 263, 2, "00");
        tarChecksum(h);
        out.write(h);
        out.write(data);
        int pad = (512 - (data.length % 512)) % 512;
        if (pad > 0) {
            out.write(new byte[pad]);
        }
    }

    private static int tarReadFully(InputStream in, byte[] b, int off, int len, boolean allowEof)
            throws java.io.IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(b, off + got, len - got);
            if (n < 0) {
                if (allowEof && got == 0) {
                    return -1;
                }
                if (allowEof) {
                    return got;
                }
                throw new java.io.EOFException("unexpected EOF, expected " + len + " got " + got);
            }
            got += n;
        }
        return got;
    }

    private static void skipFully(InputStream in, long n) throws java.io.IOException {
        byte[] tmp = new byte[8192];
        long left = n;
        while (left > 0) {
            int r = in.read(tmp, 0, (int) Math.min(tmp.length, left));
            if (r < 0) {
                throw new java.io.EOFException("EOF while skipping " + left);
            }
            left -= r;
        }
    }

    private static void copyN(InputStream in, OutputStream out, long n) throws java.io.IOException {
        byte[] buf = new byte[32768];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) {
                throw new java.io.EOFException("EOF while copying " + left);
            }
            out.write(buf, 0, r);
            left -= r;
        }
    }

    /** Resolves the ordinal of BaseCategory.Category.GROUP_SETTINGS (25 in 7.7.0.1) without hardcoding. */
    private static int easyShareGroupSettingsOrdinal(ClassLoader loader) {
        try {
            Class<?> catCls = Class.forName("com.vivo.easyshare.gson.BaseCategory$Category", false, loader);
            Object e = catCls.getField("GROUP_SETTINGS").get(null);
            if (e instanceof Enum) {
                return ((Enum<?>) e).ordinal();
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[easy] resolve GROUP_SETTINGS ordinal failed", t);
        }
        return -1;
    }

    /** Reflectively overwrites Build.MANUFACTURER/BRAND before EasyShare's SystemProperties <clinit>. */
    private static void spoofEasyShareBuildIdentity() {
        try {
            Field fm = Build.class.getDeclaredField("MANUFACTURER");
            fm.setAccessible(true);
            String origM = String.valueOf(fm.get(null));
            fm.set(null, "vivo");
            Field fb = Build.class.getDeclaredField("BRAND");
            fb.setAccessible(true);
            String origB = String.valueOf(fb.get(null));
            fb.set(null, "vivo");
            logStatic(Log.INFO, "[easy] Build spoof: MANUFACTURER " + origM + " -> " + fm.get(null)
                    + ", BRAND " + origB + " -> " + fb.get(null), null);
        } catch (Throwable t) {
            logStatic(Log.ERROR, "[easy] Build spoof failed", t);
        }
    }

    private static void easyShareOpenAppDetails(Activity act) {
        try {
            Intent i = new Intent("android.settings.APPLICATION_DETAILS_SETTINGS");
            i.setData(Uri.fromParts("package", act.getPackageName(), null));
            act.startActivity(i);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[easy] open app details failed", t);
        }
    }

    /**
     * Post-init sanity log: force-initializes EasyShare's SystemProperties and reports the advertised
     * vivo backup feature mask (k8.a.h()). NOTE: jadx field names such as f25589a are decompiler
     * aliases, the real DEX field names are obfuscated, so do NOT reflect on jadx field names here
     * (that threw NoSuchFieldException before).
     */
    private static void easyShareLogFlagsAfterInit(ClassLoader loader) {
        try {
            Class.forName("com.vivo.easyshare.util.SystemProperties", true, loader);
            StringBuilder sb = new StringBuilder();
            sb.append("[easy] post-init probe: MANUFACTURER=").append(Build.MANUFACTURER)
                    .append(" BRAND=").append(Build.BRAND);
            try {
                Class<?> k8a = Class.forName("k8.a", false, loader);
                Method h = k8a.getDeclaredMethod("h");
                h.setAccessible(true);
                sb.append(" k8.a.h()=").append(h.invoke(null));
            } catch (Throwable t) {
                sb.append(" k8.a.h()=?(").append(t).append(")");
            }
            logStatic(Log.INFO, sb.toString(), null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[easy] post-init probe failed", t);
        }
    }

    /**
     * Root-side softap control for Mi Mover (replaces MIUI MiuiSettingsDataProvider tethering).
     * Uses Android's own `cmd wifi start-softap` (goes through WifiServiceImpl/SoftApManager,
     * emits WIFI_AP_STATE_CHANGED with wifi_state=13, which HostActivity waits for).
     */
    private static void moverStartSoftApRoot(String ssidRaw, String pwdRaw, boolean support5g) {
        try {
            String ssid = ssidRaw == null ? "" : ssidRaw;
            if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
                ssid = ssid.substring(1, ssid.length() - 1);
            }
            if (ssid.isEmpty()) {
                logStatic(Log.WARN, "[mover-hotspot] start-softap aborted: empty SSID", null);
                return;
            }
            String pwd = pwdRaw == null ? "" : pwdRaw;
            if (pwd.length() >= 2 && pwd.startsWith("\"") && pwd.endsWith("\"")) {
                pwd = pwd.substring(1, pwd.length() - 1);
            }
            String sec = pwd.isEmpty() ? " open" : (" wpa2 " + shQuote(pwd));
            String band = support5g ? "5" : "2";
            String startCmd = "cmd wifi start-softap " + shQuote(ssid) + sec + " -b " + band;
            String cmd = "cmd wifi stop-softap >/dev/null 2>&1; sleep 0.3; " + startCmd + " 2>&1";
            SuResult r = suExec(cmd, 15000L);
            String out = r.out == null ? "" : r.out;
            boolean ok = r.code == 0 && out.toLowerCase().contains("successfully");
            logStatic(ok ? Log.INFO : Log.WARN, "[mover-hotspot] start-softap band=" + band
                    + " rc=" + r.code + " ok=" + ok + " out=" + out, null);
            if (!ok) {
                // Fallback: let the driver pick any supported band.
                String cmd2 = "cmd wifi stop-softap >/dev/null 2>&1; sleep 0.3; cmd wifi start-softap "
                        + shQuote(ssid) + sec + " -b any 2>&1";
                SuResult r2 = suExec(cmd2, 15000L);
                String out2 = r2.out == null ? "" : r2.out;
                boolean ok2 = r2.code == 0 && out2.toLowerCase().contains("successfully");
                logStatic(ok2 ? Log.INFO : Log.WARN, "[mover-hotspot] start-softap(band=any) rc=" + r2.code
                        + " ok=" + ok2 + " out=" + out2, null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[mover-hotspot] start-softap failed", t);
        }
    }

        /** Plain Java fd-to-fd copy replacing target's Android-16-broken Os.splice reflection. */
    private static long moverCopyFd(java.io.FileDescriptor inFd, java.io.FileDescriptor outFd, long len) {
        if (len <= 0) return 0L;
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(inFd);
            java.io.FileOutputStream out = new java.io.FileOutputStream(outFd);
            int want = (int) Math.min(len, 32768L);
            byte[] buf = new byte[want];
            int r = in.read(buf, 0, want);
            if (r <= 0) return r;
            out.write(buf, 0, r);
            return r;
        } catch (Throwable t) {
            return -1L;
        }
    }

    /** Root-side Wi-Fi connect for Mi Mover old-device side (connects to new phone's hotspot). */
    private static void moverConnectNetworkRoot(String ssidRaw, String pwdRaw) {
        try {
            String ssid = ssidRaw == null ? "" : ssidRaw;
            if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
                ssid = ssid.substring(1, ssid.length() - 1);
            }
            if (ssid.isEmpty()) {
                logStatic(Log.WARN, "[mover-wifi] connect-network aborted: empty SSID", null);
                return;
            }
            String pwd = pwdRaw == null ? "" : pwdRaw;
            if (pwd.length() >= 2 && pwd.startsWith("\"") && pwd.endsWith("\"")) {
                pwd = pwd.substring(1, pwd.length() - 1);
            }
            String sec = pwd.isEmpty() ? " open" : (" wpa2 " + shQuote(pwd));
            String cmd = "cmd wifi set-wifi-enabled enabled >/dev/null 2>&1; sleep 0.2; "
                    + "cmd wifi connect-network " + shQuote(ssid) + sec + " 2>&1; "
                    + "for i in 1 2 3 4; do sleep 0.5; iw dev wlan0 set power_save off >/dev/null 2>&1; done; "
                    + "iw dev wlan0 get power_save 2>&1";
            SuResult r = suExec(cmd, 25000L);
            logStatic(Log.INFO, "[mover-wifi] connect-network ssid=" + ssid + " rc=" + r.code
                    + " out=" + (r.out == null ? "" : r.out), null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[mover-wifi] connect-network failed", t);
        }
    }

    /** Removes 系统应用数据 (group 4 / display 400) and 私密数据 (group 10 / display 350) from ScannerActivity. */
    private static void moverHideScannerGroups(Object activity) {
        if (activity == null) return;
        try {
            Class<?> cls = activity.getClass();
            Field fF = cls.getDeclaredField("F");
            fF.setAccessible(true);
            Field fG = cls.getDeclaredField("G");
            fG.setAccessible(true);
            Object F = fF.get(activity);
            Object G = fG.get(activity);
            boolean changed = false;
            if (F instanceof SparseArray) {
                SparseArray sa = (SparseArray) F;
                if (sa.get(4) != null) {
                    sa.remove(4);
                    changed = true;
                }
                if (sa.get(10) != null) {
                    sa.remove(10);
                    changed = true;
                }
            }
            if (G instanceof SparseArray) {
                SparseArray sa = (SparseArray) G;
                if (sa.get(400) != null) {
                    sa.remove(400);
                    changed = true;
                }
                if (sa.get(350) != null) {
                    sa.remove(350);
                    changed = true;
                }
            }
            if (changed) {
                try {
                    Field fH = cls.getDeclaredField("H");
                    fH.setAccessible(true);
                    Object adapter = fH.get(activity);
                    if (adapter != null) {
                        adapter.getClass().getMethod("notifyDataSetChanged").invoke(adapter);
                    }
                } catch (Throwable ignored) {
                }
                logStatic(Log.INFO, "[mover-select] hidden 系统应用数据(group4) & 私密数据(group10) from old-device ScannerActivity", null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[mover-select] hide groups failed: " + t, null);
        }
    }

    // ---------------- Root-built Android backup stream for Mi Mover old-device app data ----------------

    private static void moverWriteRootAppDataBackup(android.os.ParcelFileDescriptor pfd, String pkg, boolean includeApk) throws Exception {
        Context ctx = appContext;
        if (ctx == null) throw new IllegalStateException("appContext is null");
        java.io.OutputStream out = new java.io.FileOutputStream(pfd.getFileDescriptor());
        out.write("ANDROID BACKUP\n5\n0\nnone\n".getBytes(StandardCharsets.UTF_8));

        // 1) manifest entry: apps/<pkg>/_manifest
        String manifest = moverBuildBackupManifest(ctx, pkg, includeApk);
        byte[] mbytes = manifest.getBytes(StandardCharsets.UTF_8);
        long now = System.currentTimeMillis() / 1000L;
        moverWriteTarHeader(out, "apps/" + pkg + "/_manifest", 0100644, mbytes.length, now, (byte) '0');
        out.write(mbytes);
        moverWriteTarPadding(out, mbytes.length);

        // 2) root tar of /data/user/0/<pkg>, rewritten to apps/<pkg>/{f,db,sp,nb,r}/...
        String dataDir = "/data/user/0/" + pkg;
        String cmd = "tar -C " + shQuote(dataDir) + " -cf - . 2>/dev/null";
        Process proc = null;
        java.io.InputStream in = null;
        long totalEntries = 0;
        int readHdrs = 0;
        long readBytes = 0;
        String stopReason = "loop-end";
        final StringBuilder errBuf = new StringBuilder();
        try {
            proc = Runtime.getRuntime().exec(new String[]{"su", "-M", "-c", cmd});
            in = proc.getInputStream();
            final java.io.InputStream errStream = proc.getErrorStream();
            Thread errThread = new Thread(() -> {
                try {
                    byte[] eb = new byte[1024];
                    int r;
                    while ((r = errStream.read(eb)) > 0) {
                        synchronized (errBuf) {
                            if (errBuf.length() < 4096) errBuf.append(new String(eb, 0, r, StandardCharsets.UTF_8));
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "mtm-mover-tar-err");
            errThread.setDaemon(true);
            errThread.start();
            byte[] hdr = new byte[512];
            String pendingLong = null;
            while (true) {
                int got = moverReadFully(in, hdr, 512);
                if (got < 512) { stopReason = "shortHeader(" + got + ")"; break; }
                boolean allZero = true;
                for (int i = 0; i < 512; i++) {
                    if (hdr[i] != 0) { allZero = false; break; }
                }
                if (allZero) { stopReason = "zeroBlock"; break; }
                readHdrs++;
                long size = moverTarParseOctal(hdr, 124, 12);
                byte type = hdr[156];
                String name = moverTarCString(hdr, 0, 100);
                String prefix = moverTarCString(hdr, 345, 155);
                String full = prefix.isEmpty() ? name : prefix + "/" + name;
                if (pendingLong != null) {
                    full = pendingLong;
                    pendingLong = null;
                }
                if (type == 'L') {
                    byte[] lb = new byte[(int) Math.min(size, 65536)];
                    moverReadFully(in, lb, lb.length);
                    if (size > lb.length) moverSkipBytes(in, size - lb.length);
                    moverSkipPadding(in, size);
                    int n = lb.length;
                    while (n > 0 && lb[n - 1] == 0) n--;
                    pendingLong = new String(lb, 0, n, StandardCharsets.UTF_8);
                    continue;
                }
                if (type == 'x' || type == 'g' || type == 'K') {
                    moverSkipBytes(in, size);
                    moverSkipPadding(in, size);
                    continue;
                }
                if (type == '0' || type == '5' || type == 0) {
                    String newName = moverMapTarName(full, pkg, type == '5');
                    if (newName != null && newName.getBytes(StandardCharsets.UTF_8).length <= 255) {
                        byte[] newHdr = hdr.clone();
                        java.util.Arrays.fill(newHdr, 0, 100, (byte) 0);
                        java.util.Arrays.fill(newHdr, 345, 500, (byte) 0);
                        byte[] nb = newName.getBytes(StandardCharsets.UTF_8);
                        if (nb.length <= 100) {
                            System.arraycopy(nb, 0, newHdr, 0, nb.length);
                        } else {
                            int split = -1;
                            for (int i = nb.length - 1; i > 0; i--) {
                                if (nb[i] == '/' && (nb.length - i - 1) <= 100 && i <= 155) {
                                    split = i;
                                    break;
                                }
                            }
                            if (split > 0) {
                                System.arraycopy(nb, split + 1, newHdr, 0, nb.length - split - 1);
                                System.arraycopy(nb, 0, newHdr, 345, split);
                            } else {
                                System.arraycopy(nb, nb.length - 100, newHdr, 0, 100);
                            }
                        }
                        moverSetTarChecksum(newHdr);
                        out.write(newHdr);
                        if (size > 0) {
                            moverCopyBytes(in, out, size);
                        }
                        moverSkipPadding(in, size);
                        moverWriteTarPadding(out, size);
                        totalEntries++;
                        readBytes += size;
                        continue;
                    }
                }
                if (size > 0) moverSkipBytes(in, size);
                moverSkipPadding(in, size);
            }
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (proc != null) proc.destroy(); } catch (Throwable ignored) {}
        }
        out.write(new byte[1024]);
        out.flush();
        int exitCode = -999;
        String errText = "";
        try {
            exitCode = proc.waitFor();
            synchronized (errBuf) { errText = errBuf.toString(); }
        } catch (Throwable ignored) {
        }
        logStatic(Log.INFO, "[mover-appdata] pkg=" + pkg + " includeApk=" + includeApk
                + " manifestLen=" + mbytes.length + " tarEntries=" + totalEntries
                + " readHdrs=" + readHdrs + " dataBytes=" + readBytes + " exit=" + exitCode
                + " stop=" + stopReason + " err=" + errText.replace('\n', ' '), null);
    }

    private static String moverBuildBackupManifest(Context ctx, String pkg, boolean includeApk) {
        StringBuilder sb = new StringBuilder();
        long versionCode = 0;
        String installer = "";
        String sigHex = null;
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager().getPackageInfo(
                    pkg, android.content.pm.PackageManager.GET_SIGNATURES);
            versionCode = pi.getLongVersionCode();
            try {
                android.content.pm.InstallSourceInfo isi = ctx.getPackageManager().getInstallSourceInfo(pkg);
                if (isi != null && isi.getInitiatingPackageName() != null) installer = isi.getInitiatingPackageName();
            } catch (Throwable ignored2) {
            }
            if (pi.signatures != null && pi.signatures.length > 0) {
                sigHex = pi.signatures[0].toCharsString();
            }
        } catch (Throwable ignored) {
        }
        sb.append("1\n");
        sb.append(pkg).append('\n');
        sb.append(versionCode).append('\n');
        sb.append(android.os.Build.VERSION.SDK_INT).append('\n');
        sb.append(installer.replace('\n', ' ')).append('\n');
        sb.append(includeApk ? "1" : "0").append('\n');
        if (sigHex != null && !sigHex.isEmpty()) {
            sb.append("1\n");
            sb.append(sigHex).append('\n');
        } else {
            sb.append("0\n");
        }
        return sb.toString();
    }

    private static String moverMapTarName(String full, String pkg, boolean isDir) {
        if (full == null) return null;
        String s = full;
        while (s.startsWith("./")) s = s.substring(2);
        if (s.startsWith("/")) s = s.substring(1);
        if (s.isEmpty() || s.equals(".")) return null;
        int slash = s.indexOf('/');
        String first = slash < 0 ? s : s.substring(0, slash);
        String rest = slash < 0 ? "" : s.substring(slash + 1);
        if (first.equals("cache") || first.equals("code_cache") || first.equals("lib") || first.equals("app_tmp")) {
            return null;
        }
        String domain;
        if (first.equals("files")) {
            domain = "f";
        } else if (first.equals("databases")) {
            domain = "db";
        } else if (first.equals("shared_prefs")) {
            domain = "sp";
        } else if (first.equals("no_backup")) {
            domain = "nb";
        } else {
            domain = "r";
            rest = s;
        }
        String base = "apps/" + pkg + "/" + domain;
        if (rest.isEmpty()) {
            return isDir ? base + "/" : base;
        }
        return base + "/" + rest;
    }

    private static void moverWriteTarHeader(java.io.OutputStream out, String name, int mode, long size, long mtime, byte type) throws java.io.IOException {
        byte[] h = new byte[512];
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        if (nb.length <= 100) {
            System.arraycopy(nb, 0, h, 0, nb.length);
        } else {
            int split = -1;
            for (int i = nb.length - 1; i > 0; i--) {
                if (nb[i] == '/' && (nb.length - i - 1) <= 100 && i <= 155) {
                    split = i;
                    break;
                }
            }
            if (split > 0) {
                System.arraycopy(nb, split + 1, h, 0, nb.length - split - 1);
                System.arraycopy(nb, 0, h, 345, split);
            } else {
                System.arraycopy(nb, nb.length - 100, h, 0, 100);
            }
        }
        moverPutOctal(h, 100, 8, mode);
        moverPutOctal(h, 108, 8, 0);   // uid
        moverPutOctal(h, 116, 8, 0);   // gid
        moverPutOctal(h, 124, 12, size);
        moverPutOctal(h, 136, 12, mtime);
        java.util.Arrays.fill(h, 148, 156, (byte) ' ');
        h[156] = type;
        h[257] = 'u'; h[258] = 's'; h[259] = 't'; h[260] = 'a'; h[261] = 'r'; h[262] = 0;
        h[263] = '0'; h[264] = '0';
        moverSetTarChecksum(h);
        out.write(h);
    }

    private static void moverPutOctal(byte[] h, int off, int len, long v) {
        String s = Long.toOctalString(v);
        int pad = len - 1 - s.length();
        for (int i = 0; i < pad; i++) h[off + i] = '0';
        if (pad >= 0) {
            System.arraycopy(s.getBytes(StandardCharsets.US_ASCII), 0, h, off + pad, s.length());
        } else {
            System.arraycopy(s.getBytes(StandardCharsets.US_ASCII), s.length() - (len - 1), h, off, len - 1);
        }
        h[off + len - 1] = 0;
    }

    private static void moverSetTarChecksum(byte[] h) {
        java.util.Arrays.fill(h, 148, 156, (byte) ' ');
        int sum = 0;
        for (int i = 0; i < 512; i++) sum += (h[i] & 0xFF);
        String s = Integer.toOctalString(sum);
        while (s.length() < 6) s = "0" + s;
        byte[] sb = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(sb, 0, h, 148, 6);
        h[154] = 0;
        h[155] = ' ';
    }

    private static void moverWriteTarPadding(java.io.OutputStream out, long size) throws java.io.IOException {
        long pad = (512 - (size % 512)) % 512;
        if (pad > 0) out.write(new byte[(int) pad]);
    }

    private static int moverReadFully(java.io.InputStream in, byte[] buf, int len) throws java.io.IOException {
        int off = 0;
        while (off < len) {
            int r = in.read(buf, off, len - off);
            if (r <= 0) break;
            off += r;
        }
        return off;
    }

    private static void moverCopyBytes(java.io.InputStream in, java.io.OutputStream out, long size) throws java.io.IOException {
        byte[] buf = new byte[32768];
        long remain = size;
        while (remain > 0) {
            int want = (int) Math.min(buf.length, remain);
            int r = in.read(buf, 0, want);
            if (r <= 0) break;
            out.write(buf, 0, r);
            remain -= r;
        }
    }

    private static void moverSkipBytes(java.io.InputStream in, long size) throws java.io.IOException {
        long remain = size;
        byte[] buf = new byte[8192];
        while (remain > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, remain));
            if (r <= 0) break;
            remain -= r;
        }
    }

    private static void moverSkipPadding(java.io.InputStream in, long size) throws java.io.IOException {
        long pad = (512 - (size % 512)) % 512;
        if (pad > 0) moverSkipBytes(in, pad);
    }

    private static long moverTarParseOctal(byte[] b, int off, int len) {
        long v = 0;
        for (int i = 0; i < len; i++) {
            int c = b[off + i] & 0xFF;
            if (c == 0 || c == ' ') {
                if (v != 0 || i > 0) {
                    // stop at first NUL/space after digits
                    if (c == 0 || c == ' ') break;
                }
                continue;
            }
            if (c < '0' || c > '7') break;
            v = (v << 3) + (c - '0');
        }
        return v;
    }

    private static String moverTarCString(byte[] b, int off, int len) {
        int n = 0;
        while (n < len && b[off + n] != 0) n++;
        return new String(b, off, n, StandardCharsets.UTF_8);
    }

    private static Object moverReadFieldAny(Object obj, String... names) {
        if (obj == null) return null;
        for (String n : names) {
            try {
                Field f = obj.getClass().getDeclaredField(n);
                f.setAccessible(true);
                return f.get(obj);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String moverBackupInfoPkg(Object info) {
        Object v = moverReadFieldAny(info, "a", "f3480a");
        return v instanceof String ? (String) v : null;
    }

    private static int moverBackupInfoFeature(Object info) {
        Object v = moverReadFieldAny(info, "b", "f3481b");
        return v instanceof Integer ? ((Integer) v).intValue() : -1;
    }

    private static boolean isMoverSystemAppData(Object info) {
        if (info == null) return false;
        String pkg = moverBackupInfoPkg(info);
        if (pkg == null || pkg.isEmpty()) return false;
        int feat = moverBackupInfoFeature(info);
        return MOVER_SKIP_FAIL_KEYS.contains(pkg + "#" + feat);
    }

    // ---------------- Mi Mover new-device app-data restore (V1/V2 BackupService.C0) ----------------

    private static void moverReportBackupServiceResult(Object self, Class<?> bsCls, Class<?> biCls,
                                                       String method, Object info, int code) {
        try {
            Method m = bsCls.getDeclaredMethod(method, biCls, int.class);
            m.setAccessible(true);
            m.invoke(self, info, Integer.valueOf(code));
        } catch (Throwable t) {
            logStatic(Log.WARN, "[mover-restore] report " + method + "(" + code + ") failed", t);
        }
    }

    private static boolean moverIsDummyPackage(String pkg) {
        return "com.android.providers.contacts".equals(pkg)
                || "com.android.providers.telephony".equals(pkg)
                || "com.miui.calendar.data".equals(pkg);
    }

    private static boolean moverIsPackageInstalled(String pkg) {
        try {
            Context ctx = appContext;
            if (ctx == null) return false;
            ctx.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String moverReadAsciiLine(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) >= 0) {
            any = true;
            if (c == '\n') break;
            if (c == '\r') continue;
            if (bos.size() >= 1024) break;
            bos.write(c);
        }
        if (!any) return null;
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void moverDeleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) moverDeleteRecursive(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String moverPaxPath(byte[] data) {
        try {
            String s = new String(data, StandardCharsets.UTF_8);
            for (String line : s.split("\n")) {
                if (line.startsWith("path=")) return line.substring(5);
                int i = line.indexOf(" path=");
                if (i >= 0) return line.substring(i + 6);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean moverSafeRelPath(String rel) {
        if (rel == null || rel.isEmpty()) return false;
        if (rel.startsWith("/") || rel.indexOf('\0') >= 0) return false;
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) return false;
        }
        return true;
    }

    /**
     * Restores one received .bak (MIUI header + AOSP backup stream, uncompressed or zlib-compressed tar)
     * into /data/user/0/&lt;pkg&gt; using root. The stream is extracted into an app-writable staging dir first,
     * then a root shell force-stops the target, copies the staged files into place, fixes ownership and
     * SELinux labels (restorecon) and deletes the staging dir.
     */
    private static boolean moverRootRestoreFromBak(android.os.ParcelFileDescriptor pfd, String pkg, int feat) {
        long tStart = android.os.SystemClock.elapsedRealtime();
        Context ctx = appContext;
        if (ctx == null || pfd == null || pkg == null) return false;
        if (!pkg.matches("[A-Za-z0-9._]+")) {
            logStatic(Log.WARN, "[mover-restore] invalid pkg name: " + pkg, null);
            return false;
        }
        File stageBase = new File(ctx.getFilesDir(), "mtm_restore_stage");
        File stage = new File(stageBase, pkg);
        moverDeleteRecursive(stage);
        if (!stage.mkdirs() && !stage.isDirectory()) {
            logStatic(Log.WARN, "[mover-restore] cannot create stage dir " + stage, null);
            return false;
        }
        int files = 0, dirs = 0, skipped = 0, symlinks = 0;
        long bytes = 0;
        String err = null;
        java.io.InputStream in = null;
        try {
            in = new java.io.BufferedInputStream(new java.io.FileInputStream(pfd.getFileDescriptor()), 1 << 16);
            String magic = moverReadAsciiLine(in);
            if (!"MIUI BACKUP".equals(magic)) {
                err = "bad miui magic=" + magic;
            } else {
                String ver = moverReadAsciiLine(in);
                String pkgLine = moverReadAsciiLine(in);
                String featLine = moverReadAsciiLine(in);
                String enc = moverReadAsciiLine(in);
                if (!"2".equals(ver)) {
                    err = "bad miui version=" + ver;
                } else if (pkgLine == null || !(pkgLine.equals(pkg) || pkgLine.startsWith(pkg + " "))) {
                    err = "pkg mismatch=" + pkgLine;
                } else if ("1".equals(enc) || "21".equals(enc)) {
                    err = "encrypted bak (enc=" + enc + ")";
                } else {
                    if ("20".equals(enc) || "21".equals(enc)) moverReadAsciiLine(in);
                    String aospMagic = moverReadAsciiLine(in);
                    String aospVer = moverReadAsciiLine(in);
                    String comp = moverReadAsciiLine(in);
                    String encName = moverReadAsciiLine(in);
                    if (!"ANDROID BACKUP".equals(aospMagic)) {
                        err = "bad android magic=" + aospMagic;
                    } else if (!"none".equals(encName)) {
                        err = "aosp encrypted=" + encName;
                    } else {
                        java.io.InputStream tin = "1".equals(comp)
                                ? new java.util.zip.InflaterInputStream(in) : in;
                        String stagePath = stage.getCanonicalPath();
                        byte[] hdr = new byte[512];
                        String pendingLong = null;
                        String pendingPax = null;
                        while (true) {
                            int got = moverReadFully(tin, hdr, 512);
                            if (got < 512) break;
                            boolean allZero = true;
                            for (int i = 0; i < 512; i++) {
                                if (hdr[i] != 0) { allZero = false; break; }
                            }
                            if (allZero) break;
                            long size = moverTarParseOctal(hdr, 124, 12);
                            int mode = (int) moverTarParseOctal(hdr, 100, 8);
                            byte type = hdr[156];
                            String name = moverTarCString(hdr, 0, 100);
                            String prefix = moverTarCString(hdr, 345, 155);
                            if (type == 'L') {
                                byte[] lb = new byte[(int) Math.min(size, 65536)];
                                moverReadFully(tin, lb, lb.length);
                                if (size > lb.length) moverSkipBytes(tin, size - lb.length);
                                moverSkipPadding(tin, size);
                                int n = lb.length;
                                while (n > 0 && lb[n - 1] == 0) n--;
                                pendingLong = new String(lb, 0, n, StandardCharsets.UTF_8);
                                continue;
                            }
                            if (type == 'x') {
                                byte[] xb = new byte[(int) Math.min(size, 65536)];
                                moverReadFully(tin, xb, xb.length);
                                if (size > xb.length) moverSkipBytes(tin, size - xb.length);
                                moverSkipPadding(tin, size);
                                String p = moverPaxPath(xb);
                                if (p != null) pendingPax = p;
                                continue;
                            }
                            if (type == 'g' || type == 'K') {
                                if (size > 0) moverSkipBytes(tin, size);
                                moverSkipPadding(tin, size);
                                continue;
                            }
                            String full = prefix.isEmpty() ? name : prefix + "/" + name;
                            if (pendingLong != null) { full = pendingLong; pendingLong = null; }
                            if (pendingPax != null) { full = pendingPax; pendingPax = null; }
                            if (type != '0' && type != '5' && type != 0 && type != '2') {
                                if (size > 0) moverSkipBytes(tin, size);
                                moverSkipPadding(tin, size);
                                skipped++;
                                continue;
                            }
                            String s = full;
                            while (s.startsWith("./")) s = s.substring(2);
                            if (s.startsWith("/")) s = s.substring(1);
                            String appPrefix = "apps/" + pkg + "/";
                            if (!s.startsWith(appPrefix)) {
                                if (size > 0) moverSkipBytes(tin, size);
                                moverSkipPadding(tin, size);
                                skipped++;
                                continue;
                            }
                            String rest = s.substring(appPrefix.length());
                            if (rest.isEmpty() || rest.startsWith("_")) {
                                if (size > 0) moverSkipBytes(tin, size);
                                moverSkipPadding(tin, size);
                                continue;
                            }
                            boolean isDir = type == '5' || rest.endsWith("/");
                            while (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
                            String domain = rest;
                            String sub = "";
                            int sl = rest.indexOf('/');
                            if (sl >= 0) {
                                domain = rest.substring(0, sl);
                                sub = rest.substring(sl + 1);
                            }
                            String mapped;
                            if (domain.equals("f")) mapped = "files";
                            else if (domain.equals("db")) mapped = "databases";
                            else if (domain.equals("sp")) mapped = "shared_prefs";
                            else if (domain.equals("nb")) mapped = "no_backup";
                            else if (domain.equals("r")) mapped = "";
                            else if (domain.equals("a")) mapped = "apk";
                            else mapped = null;
                            String rel = null;
                            if (mapped != null) {
                                if (mapped.isEmpty()) {
                                    rel = sub;
                                } else {
                                    rel = sub.isEmpty() ? mapped : (mapped + "/" + sub);
                                }
                            }
                            if (rel == null || (!isDir && rel.isEmpty()) || !moverSafeRelPath(rel)) {
                                if (size > 0) moverSkipBytes(tin, size);
                                moverSkipPadding(tin, size);
                                skipped++;
                                continue;
                            }
                            File target = new File(stage, rel);
                            String targetPath = target.getCanonicalPath();
                            if (!targetPath.startsWith(stagePath + File.separator)) {
                                if (size > 0) moverSkipBytes(tin, size);
                                moverSkipPadding(tin, size);
                                skipped++;
                                continue;
                            }
                            if (isDir) {
                                //noinspection ResultOfMethodCallIgnored
                                target.mkdirs();
                                dirs++;
                                if (size > 0) moverSkipBytes(tin, size);
                                moverSkipPadding(tin, size);
                                continue;
                            }
                            if (type == '2') {
                                if (size > 0) moverSkipBytes(tin, size);
                                moverSkipPadding(tin, size);
                                symlinks++;
                                continue;
                            }
                            File parent = target.getParentFile();
                            if (parent != null) {
                                //noinspection ResultOfMethodCallIgnored
                                parent.mkdirs();
                            }
                            java.io.FileOutputStream fos = new java.io.FileOutputStream(target);
                            try {
                                if (size > 0) moverCopyBytes(tin, fos, size);
                            } finally {
                                try { fos.close(); } catch (Throwable ignored) {
                                }
                            }
                            moverSkipPadding(tin, size);
                            if ((mode & 0111) != 0) {
                                //noinspection ResultOfMethodCallIgnored
                                target.setExecutable(true, false);
                            }
                            files++;
                            bytes += size;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            err = "parse exception: " + t;
            logStatic(Log.WARN, "[mover-restore] parse failed pkg=" + pkg, t);
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
        }
        if (err != null) {
            logStatic(Log.WARN, "[mover-restore] pkg=" + pkg + " feature=" + feat + " aborted: " + err, null);
            moverDeleteRecursive(stage);
            return false;
        }
        // The old device's backup for feature 102 includes the APK(s) inside the same .bak stream
        // (AOSP full-backup tar domain "a": apps/<pkg>/a/*.apk). Install them first so that
        // /data/user/0/<pkg> exists for the data copy below.
        File apkDir = new File(stage, "apk");
        boolean apkFound = false;
        boolean apkInstalled = false;
        if (apkDir.isDirectory()) {
            File[] apks = apkDir.listFiles((d, name) -> name.endsWith(".apk"));
            if (apks != null && apks.length > 0) {
                apkFound = true;
                apkInstalled = moverInstallApkFiles(pkg, apks);
                logStatic(apkInstalled ? Log.INFO : Log.WARN, "[mover-restore] apk from bak pkg=" + pkg
                        + " files=" + apks.length + " -> " + (apkInstalled ? "INSTALLED" : "INSTALL_FAILED"), null);
                if (!apkInstalled && !moverIsPackageInstalled(pkg)) {
                    logStatic(Log.WARN, "[mover-restore] pkg=" + pkg + " apk install failed and not installed, abort", null);
                    moverDeleteRecursive(stage);
                    return false;
                }
            }
        }
        if (!apkInstalled && !moverIsPackageInstalled(pkg)) {
            logStatic(Log.WARN, "[mover-restore] pkg=" + pkg + " not installed and no apk in bak (apkFound="
                    + apkFound + "), abort", null);
            moverDeleteRecursive(stage);
            return false;
        }
        String script = "DST=/data/user/0/" + pkg + "; STAGE=" + shQuote(stage.getAbsolutePath()) + "; "
                + "if [ ! -d \"$DST\" ]; then echo NO_DST; exit 3; fi; "
                + "U=$(stat -c %u \"$DST\"); "
                + "am force-stop " + pkg + " >/dev/null 2>&1; "
                + "for d in files databases shared_prefs no_backup; do "
                + "if [ -d \"$STAGE/$d\" ]; then mkdir -p \"$DST/$d\"; cp -af \"$STAGE/$d/.\" \"$DST/$d/\" 2>&1 || echo CP_FAIL_$d; fi; "
                + "done; "
                + "for e in \"$STAGE\"/*; do "
                + "if [ -e \"$e\" ]; then n=$(basename \"$e\"); case \"$n\" in files|databases|shared_prefs|no_backup|apk) ;; *) cp -af \"$e\" \"$DST/\" 2>&1 || echo CP_FAIL_$n ;; esac; fi; "
                + "done; "
                + "chown -R \"$U:$U\" \"$DST\"; CTX=$(ls -dZ \"$DST\" 2>/dev/null | awk '{print $1}'); [ -n \"$CTX\" ] && chcon -R \"$CTX\" \"$DST\" >/dev/null 2>&1; "
                + "rm -rf \"$STAGE\"; "
                + "echo OK uid=$U";
        SuResult sr = suExecOneShot(script, 600000L);
        boolean ok = sr.code == 0 && sr.out != null && sr.out.contains("OK uid=");
        logStatic(ok ? Log.INFO : Log.WARN, "[mover-restore] pkg=" + pkg + " feature=" + feat
                + " files=" + files + " dirs=" + dirs + " skipped=" + skipped + " symlinks=" + symlinks
                + " bytes=" + bytes + " rc=" + sr.code
                + " costMs=" + (android.os.SystemClock.elapsedRealtime() - tStart)
                + " out=" + (sr.out == null ? "" : sr.out.replace('\n', ' ')), null);
        return ok;
    }

    /**
     * Installs the APK file(s) that a V1 old device sent into /storage/emulated/0/MIUI/apk_temporary
     * for the given package (single "&lt;pkg&gt;.apk" or split-apk dir "&lt;pkg&gt;/"). Uses root pm install.
     */
    private static boolean moverInstallReceivedApk(String pkg) {
        if (pkg == null || !pkg.matches("[A-Za-z0-9._]+")) return false;
        File baseDir = new File(Environment.getExternalStorageDirectory(), "MIUI/apk_temporary");
        File single = new File(baseDir, pkg + ".apk");
        File dir = new File(baseDir, pkg);
        long lastLen = -1;
        for (int i = 0; i < 40; i++) {
            long len = single.isFile() ? single.length() : -1;
            if (len > 0) {
                if (len == lastLen) break;
                lastLen = len;
            } else if (dir.isDirectory()) {
                File[] fs = dir.listFiles();
                if (fs != null && fs.length > 0) {
                    long sum = 0;
                    for (File f : fs) {
                        if (f.isFile()) sum += f.length();
                    }
                    if (sum > 0 && sum == lastLen) break;
                    lastLen = sum;
                }
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        if (single.isFile() && single.length() > 0) {
            return moverInstallApkFiles(pkg, new File[]{single});
        }
        if (dir.isDirectory()) {
            File[] fs = dir.listFiles((d, name) -> name.endsWith(".apk"));
            if (fs == null || fs.length == 0) return false;
            return moverInstallApkFiles(pkg, fs);
        }
        return false;
    }

    /** Root-installs one APK (pm install) or a split APK set (install-create/write/commit). */
    private static boolean moverInstallApkFiles(String pkg, File[] fs) {
        if (fs == null || fs.length == 0) return false;
        if (fs.length == 1) {
            SuResult sr = suExecOneShot("pm install -r -d " + shQuote(fs[0].getAbsolutePath()), 180000L);
            boolean ok = sr.out != null && sr.out.contains("Success");
            logStatic(ok ? Log.INFO : Log.WARN, "[mover-apk] pm install pkg=" + pkg + " file=" + fs[0].getName()
                    + " rc=" + sr.code + " out=" + (sr.out == null ? "" : sr.out.replace('\n', ' ')), null);
            return ok;
        }
        long total = 0;
        for (File f : fs) total += f.length();
        StringBuilder sb = new StringBuilder();
        sb.append("SID=$(cmd package install-create -r -d -S ").append(total)
                .append(" 2>&1 | sed -n 's/.*\\[\\([0-9]*\\)\\].*/\\1/p'); ");
        sb.append("[ -z \"$SID\" ] && { echo NO_SESSION; exit 2; }; ");
        for (File f : fs) {
            sb.append("cmd package install-write $SID ").append(shQuote(f.getName())).append(' ')
                    .append(shQuote(f.getAbsolutePath())).append(" >/dev/null 2>&1 || echo WRITE_FAIL; ");
        }
        sb.append("cmd package install-commit $SID 2>&1");
        SuResult sr = suExecOneShot(sb.toString(), 180000L);
        boolean ok = sr.out != null && sr.out.contains("Success");
        logStatic(ok ? Log.INFO : Log.WARN, "[mover-apk] split install pkg=" + pkg + " files=" + fs.length
                + " rc=" + sr.code + " out=" + (sr.out == null ? "" : sr.out.replace('\n', ' ')), null);
        return ok;
    }

    private void installTargetRootCheckHooks(final ClassLoader loader) {
        // (A) Target SDK root check 1: public static int tb2.a()  (real binary name "tb2", default package)
        try {
            Class<?> tb2Cls = findClassWithAliases(loader, "tb2", "defpackage.tb2");
            if (tb2Cls != null) {
                Method m = tb2Cls.getDeclaredMethod("a");
                if (Modifier.isStatic(m.getModifiers()) && m.getParameterCount() == 0 && m.getReturnType() == int.class) {
                    tb2RootMethod = m;
                    hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:tb2.a")
                            .intercept(chain -> {
                                // Let original implementation run untouched; we OBSERVE its return value
                                // instead of falsifying it, so its verdict truthfully participates in the gate.
                                Object result = chain.proceed();
                                try {
                                    int code = ((Integer) result).intValue();
                                    boolean hasRoot = code != 0; // tb2.a(): 1 = su file found, 0 = no su file found
                                    targetTb2HasRoot = hasRoot;
                                    xlog(Log.INFO, "[target-check] tb2.a() invoked by target, return=" + code
                                            + " -> targetHasRoot=" + hasRoot
                                            + " (classLoader=" + chain.getExecutable().getDeclaringClass().getClassLoader() + ")", null);
                                    // Note: if initial gate already allowed startup, we log later ad-SDK calls but do
                                    // not suddenly pop a dialog mid-session after user is already interacting (rule #6).
                                } catch (Throwable t) {
                                    xlog(Log.WARN, "failed to parse tb2.a() result", t);
                                }
                                return result;
                            });
                    xlog(Log.INFO, "hooked target root check: public static int tb2.a() [declaredClass="
                            + tb2Cls.getName() + ", sig=a()I]", null);
                } else {
                    xlog(Log.WARN, "tb2.a() signature mismatch, skipped hook: " + m, null);
                }
            } else {
                xlog(Log.WARN, "target class 'tb2' not found via param.getClassLoader()", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "failed to hook tb2.a()", t);
        }

        // (B) Target SDK root check 2: public final void q30.p(android.content.Context)
        //     Result is stored in field 's' (boolean s = isRoot; y = OSisDebuggable; z = ro.secure).
        try {
            Class<?> q30Cls = findClassWithAliases(loader, "q30", "defpackage.q30");
            if (q30Cls != null) {
                final Method pm = q30Cls.getDeclaredMethod("p", Context.class);
                q30CheckMethod = pm;
                try {
                    q30FieldIsRoot = q30Cls.getField("s");
                } catch (Throwable t) {
                    xlog(Log.WARN, "q30 field 's' (isRoot) not found", t);
                }
                try {
                    q30FieldDebug = q30Cls.getField("y");
                    q30FieldSecure = q30Cls.getField("z");
                } catch (Throwable ignored) {
                }
                if (pm.getReturnType() == void.class && q30FieldIsRoot != null) {
                    hook(pm)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:q30.p")
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                try {
                                    Object self = chain.getThisObject();
                                    boolean hasRoot = q30FieldIsRoot.getBoolean(self);
                                    targetQ30HasRoot = hasRoot;
                                    targetQ30LastRunAt = System.currentTimeMillis();
                                    String extra = "";
                                    try {
                                        if (q30FieldDebug != null) {
                                            extra += ", osDebuggable(y)=" + q30FieldDebug.getBoolean(self);
                                        }
                                        if (q30FieldSecure != null) {
                                            extra += ", ro.secure(z)=" + q30FieldSecure.getInt(self);
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    xlog(Log.INFO, "[target-check] q30.p(Context) invoked by target -> isRoot(s)="
                                            + hasRoot + extra + " (note: return type is void, verdict read from field s)", null);
                                } catch (Throwable t) {
                                    xlog(Log.WARN, "failed to read q30.s after q30.p", t);
                                }
                                return result;
                            });
                    xlog(Log.INFO, "hooked target root check: public final void q30.p(android.content.Context)", null);
                } else {
                    xlog(Log.WARN, "q30.p signature or field 's' unexpected, skipped hook", null);
                }
            } else {
                xlog(Log.WARN, "target class 'q30' not found via param.getClassLoader()", null);
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "failed to hook q30.p(Context)", t);
        }
    }

    /**
     * Device-support bypass (fixes "暂不支持该设备" / device_not_support_tips on non-OPPO devices).
     *
     * Reverse-engineered chain in 17.6.2:
     *   de1.E() == DeviceUtilCompat.h.getValue() == yg(case 15)
     *            == DeviceUtilCompat.f != az.b.a.b4() == !b4() == DeviceUtilCompatProxy.j1()
     *            == cy0.b.a.C3() == OSVersionCompatProxy.q5() >= 6
     *            == OplusBuild.getOplusOSVERSION() / ColorBuild.getColorOSVERSION() (0 when absent)
     * On non-ColorOS devices this returns true, causing:
     *   - BackupRestoreApplication.onCreate(): "onCreate skip init, package/device mismatch" + return
     *   - PhoneCloneMainActivity.onCreate() L343: dialogID 2096 (device_not_support_tips) + finish()
     *   - 8 further de1.E() branches in PhoneCloneMainActivity
     *
     * Hook de1.E() -> false (isSupported) instead of faking ColorOS version in q5(), so other
     * version-dependent logic (q5() >= 30/37/...) still sees the true OS version.
     */
    private void installDeviceSupportHook(ClassLoader loader) {
        try {
            Class<?> de1Cls = findClassWithAliases(loader, "de1", "defpackage.de1");
            if (de1Cls == null) {
                xlog(Log.WARN, "device-support class 'de1' not found via param.getClassLoader()", null);
                return;
            }
            Method em = de1Cls.getDeclaredMethod("E");
            if (!Modifier.isStatic(em.getModifiers()) || em.getParameterCount() != 0
                    || em.getReturnType() != boolean.class) {
                xlog(Log.WARN, "de1.E() signature mismatch, skipped device-support hook: " + em, null);
                return;
            }
            hook(em)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:de1.E")
                    .intercept(chain -> {
                        Object original = null;
                        Throwable err = null;
                        try {
                            original = chain.proceed();
                        } catch (Throwable t) {
                            err = t;
                        }
                        xlog(Log.INFO, "[device-support] de1.E() bypassed: original="
                                + (err != null ? "exception:" + err : original)
                                + " -> returning false (supported; suppresses device_not_support_tips)", null);
                        return Boolean.FALSE;
                    });
            xlog(Log.INFO, "hooked device-support check: public static boolean de1.E() -> false [declaredClass="
                    + de1Cls.getName() + "]", null);
        } catch (Throwable t) {
            xlog(Log.ERROR, "failed to hook de1.E()", t);
        }
    }

    /**
     * ColorOS-only framework class shims for non-OPPO devices.
     *
     * Crash observed on LG .128 (Android 16, no ColorOS):
     *   Thread-3: java.lang.NoClassDefFoundError: com.oplus.wrapper.os.UserHandle
     *     at UserHandleCompatVU.b1() -> UserHandleCompatProxy.b1() -> ad2.p()
     *     at h22.b() -> h22.g() -> h22.f() -> com.oplus.phoneclone.appexchange.a.a()
     *   x12.K() is (SDK_INT >= 34), so UserHandleCompatProxy always selects UserHandleCompatVU
     *   on Android 14+, whose methods call ColorOS-only com.oplus.wrapper.os.UserHandle.
     *
     * Replace only when that ColorOS wrapper class is absent; real OPPO/ColorOS devices keep
     * the original implementation untouched. Also install a non-main-thread guard that swallows
     * uncaught NoClassDefFoundError for missing com.oplus.* framework packages so a single
     * background ColorOS API call cannot kill the whole app.
     */
    private void installColorOsCompatShims(ClassLoader loader) {
        boolean colorOsWrapperPresent;
        try {
            Class.forName("com.oplus.wrapper.os.UserHandle", false, loader);
            colorOsWrapperPresent = true;
        } catch (Throwable missing) {
            colorOsWrapperPresent = false;
        }
        if (colorOsWrapperPresent) {
            xlog(Log.INFO, "ColorOS framework detected (com.oplus.wrapper.os.UserHandle present), no compat shims needed", null);
            return;
        }
        xlog(Log.WARN, "ColorOS framework missing (com.oplus.wrapper.os.UserHandle not found); installing AOSP UserHandle shims", null);

        Class<?> vuCls = null;
        Class<?> proxyCls = null;
        try {
            vuCls = Class.forName("com.oplus.backuprestore.compat.os.UserHandleCompatVU", false, loader);
            proxyCls = Class.forName("com.oplus.backuprestore.compat.os.UserHandleCompatProxy", false, loader);
        } catch (Throwable t) {
            xlog(Log.ERROR, "UserHandleCompat classes not found; cannot install shims", t);
            return;
        }

        // b1() -> current userId (0 for owner); public AOSP uid/100000
        hookReplacement(vuCls, "uh.b1", chain -> Integer.valueOf(currentUserId()), "b1");

        // current() -> Process.myUserHandle()
        hookReplacement(vuCls, "uh.current", chain -> android.os.Process.myUserHandle(), "current");

        // D2(int) -> UserHandle for userId (reflection on hidden UserHandle.of / <init>(int))
        hookReplacement(vuCls, "uh.D2", chain -> {
            int uid = ((Integer) chain.getArg(0)).intValue();
            return userHandleForId(uid);
        }, "D2", int.class);

        // L2(UserHandle) -> identifier (reflection on hidden getIdentifier())
        hookReplacement(vuCls, "uh.L2", chain -> {
            Object arg = chain.getArg(0);
            return Integer.valueOf(arg instanceof UserHandle ? userIdOfHandle((UserHandle) arg) : 0);
        }, "L2", UserHandle.class);

        // M2(int) -> false (OplusMultiUserManager absent; no OPPO multi-system user on non-OPPO)
        hookReplacement(proxyCls, "uh.M2", chain -> Boolean.FALSE, "M2", int.class);

        // EnvironmentCompatProxy.m(int) -> /storage/emulated/<userId>
        // Without this, x12.L() (SDK_INT>=35) calls com.oplus.wrapper.os.Environment.UserEnvironment,
        // throwing NoClassDefFoundError (not caught by its catch(Exception)), which then triggers
        // "get internalSDPath occur exception for third device" in v11.c / PhoneCloneTransferFilterList.
        try {
            final Class<?> envCls = Class.forName("com.oplus.backuprestore.compat.os.EnvironmentCompatProxy", false, loader);
            hookReplacement(envCls, "env.m", chain -> {
                int uid = ((Integer) chain.getArg(0)).intValue();
                File external = new File("/storage/emulated/" + uid);
                if (external.isDirectory()) {
                    return external;
                }
                return Environment.getExternalStorageDirectory();
            }, "m", int.class);
        } catch (Throwable t) {
            logStatic(Log.WARN, "EnvironmentCompatProxy not found; skipping env.m shim", t);
        }

        // v11.n() is the app-wide internal SD path (used in ~30 places). Its lazy v11.c throws
        // "get internalSDPath occur exception for third device" on non-OPPO devices, which the
        // app's own CrashCollect handler turns into an immediate process kill (uncaught exceptions
        // cannot be safely suppressed). Replace v11.n() with the standard external storage path.
        try {
            final Class<?> v11Cls = findClassWithAliases(loader, "v11", "defpackage.v11");
            if (v11Cls != null) {
                hookReplacement(v11Cls, "v11.n", chain -> {
                    File ext = Environment.getExternalStorageDirectory();
                    return ext != null ? ext.getAbsolutePath() : "/storage/emulated/0";
                }, "n");
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "v11.n shim setup failed", t);
        }

        // PhoneCloneMainActivity.r0() chooses the main fragment with:
        //   az.b.a.b4() ? new ThirdFragment() : new PhoneCloneMainFragment()
        // ThirdFragment (third-party device UI) only offers "这是旧设备".
        // PhoneCloneMainFragment (ColorOS UI) offers both "这是新设备" and "这是旧设备".
        // Return false ONLY when b4() is called directly from PhoneCloneMainActivity.r0 so the
        // dual-role fragment is selected while every other third-party branch keeps its original value.
        try {
            final Class<?> devProxyCls = Class.forName("com.oplus.backuprestore.compat.utils.DeviceUtilCompatProxy", false, loader);
            hook(devProxyCls.getDeclaredMethod("b4"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:dev.b4.dualrole")
                    .intercept(chain -> {
                        if (isCalledFrom("com.oplus.phoneclone.PhoneCloneMainActivity", "r0")) {
                            logStatic(Log.INFO, "[device-support] DeviceUtilCompatProxy.b4() forced false inside PhoneCloneMainActivity.r0 -> show dual-role PhoneCloneMainFragment (new/old device)", null);
                            return Boolean.FALSE;
                        }
                        // Old-phone grouping: treat like ColorOS so WeChat/QQ go into the dedicated
                        // SuperApp group (id=11) instead of normal app group, and app group title stays stock.
                        try {
                            for (StackTraceElement el : Thread.currentThread().getStackTrace()) {
                                String cn = el.getClassName();
                                if ("y41".equals(cn) || "com.oplus.foundation.activity.adapter.bean.PrepareGroupItem".equals(cn)) {
                                    return Boolean.FALSE;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
            logStatic(Log.INFO, "installed ColorOS compat shim [dev.b4 dual-role main fragment]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "DeviceUtilCompatProxy.b4 shim setup failed", t);
        }

        // Old-phone "privacy data" items (Contacts=1, SMS=2/4, CallLog=272, Calendar=8) are only
        // shown when DeviceUtilCompatProxy.j1() (ColorOS version >= 6) is true; PrepareSendDataHandler
        // checkPrivacyData() returns early otherwise. Force j1()=true only inside d.b0().
        try {
            final Class<?> devProxyCls2 = Class.forName("com.oplus.backuprestore.compat.utils.DeviceUtilCompatProxy", false, loader);
            hook(devProxyCls2.getDeclaredMethod("j1"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:dev.j1.privacy")
                    .intercept(chain -> {
                        if (isCalledFrom("com.oplus.phoneclone.activity.oldphone.viewmodel.d", "b0")) {
                            logStatic(Log.INFO, "[privacy] DeviceUtilCompatProxy.j1() forced true inside PrepareSendDataHandler.b0 (show privacy data items)", null);
                            return Boolean.TRUE;
                        }
                        return chain.proceed();
                    });
            logStatic(Log.INFO, "installed ColorOS compat shim [dev.j1 privacy items]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "DeviceUtilCompatProxy.j1 shim setup failed", t);
        }

        // AppOpsManagerCompatVV.<init> initializes field `b = new OplusAppOpsResourcesManager()`,
        // a ColorOS-hidden android.app class; x12.L() (SDK_INT>=35) selects VV via
        // AppOpsManagerCompatProxy -> f8.<clinit> -> RuntimePermissionAlert.h() on main thread.
        // Skip VV constructor (field b stays null) and suppress its E0 (only used with b).
        // Inherited c1() from AppOpsManagerCompatVL uses standard AppOpsManager.checkOp().
        try {
            final Class<?> vvCls = Class.forName("com.oplus.backuprestore.compat.app.AppOpsManagerCompatVV", false, loader);
            hook(vvCls.getDeclaredConstructor())
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:appops.VV.init")
                    .intercept(chain -> {
                        logStatic(Log.INFO, "[coloros-compat] AppOpsManagerCompatVV.<init> skipped (android.app.OplusAppOpsResourcesManager missing)", null);
                        return null;
                    });
            hook(vvCls.getDeclaredMethod("E0", int.class, int.class, String.class, boolean.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:appops.VV.E0")
                    .intercept(chain -> null);

            // Skipping VV.<init> also skips super constructors, leaving inherited lazy fields null
            // (VQ.a). Replace proxy c1/g5 directly with standard AppOpsManager equivalents.
            final Class<?> proxyCls2 = Class.forName("com.oplus.backuprestore.compat.app.AppOpsManagerCompatProxy", false, loader);
            hookReplacement(proxyCls2, "appops.proxy.c1", chain -> {
                int uid = ((Integer) chain.getArg(0)).intValue();
                String pkg = String.valueOf(chain.getArg(1));
                return Integer.valueOf(standardCheckUsageStats(uid, pkg));
            }, "c1", int.class, String.class);
            hookReplacement(proxyCls2, "appops.proxy.g5", chain -> null, "g5", int.class, int.class, String.class);
            logStatic(Log.INFO, "installed ColorOS compat shim [appops.VV.init + E0 + proxy.c1/g5]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "AppOpsManagerCompatVV shim setup failed", t);
        }

        // Wi-Fi AP (hotspot) for "new device" QR mode:
        // WifiManagerCompatProxy (SDK>=34 -> WifiManagerCompatVU) relies on Epona IPC and
        // com.oplus.wrapper.net.wifi.WifiManager; on non-ColorOS these fail -> AP never starts ->
        // QR string empty ("createQRBitmap error, qrcodeStr is empty").
        // Shim z2 (enable/disable AP), x3 (isApEnabled), s5 (getWifiApState) using public
        // WifiManager.startLocalOnlyHotspot(), write actual LOHS SSID/password back into the
        // app's WifiAp config (m6.b / m6.c) and invoke WifiAp.h() to trigger QR refresh.
        try {
            final Class<?> wifiProxyCls = Class.forName("com.oplus.backuprestore.compat.net.wifi.WifiManagerCompatProxy", false, loader);
            hookByName(wifiProxyCls, "wifi.z2", "z2", 3, chain -> {
                boolean enable = Boolean.TRUE.equals(chain.getArg(1));
                if (!enable) {
                    return Boolean.valueOf(rootApSetEnabled(false, null, null, 0));
                }
                Object cfg = chain.getArg(0);
                String ssid = null;
                String pwd = null;
                if (cfg != null) {
                    try {
                        Field fs = cfg.getClass().getDeclaredField("SSID");
                        fs.setAccessible(true);
                        Object v = fs.get(cfg);
                        if (v instanceof String) ssid = (String) v;
                        Field fp = cfg.getClass().getDeclaredField("preSharedKey");
                        fp.setAccessible(true);
                        Object vp = fp.get(cfg);
                        if (vp instanceof String) pwd = (String) vp;
                    } catch (Throwable ignored) {
                    }
                }
                int band = 0; // 0 = 2.4GHz, 1 = 5GHz
                try {
                    ClassLoader l2 = sTargetLoader;
                    if (l2 != null) {
                        Class<?> wifiApCls2 = Class.forName("com.oplus.phoneclone.connect.b", false, l2);
                        Object wifiAp2 = wifiApCls2.getField("B").get(null);
                        if (wifiAp2 != null) {
                            Object m6o = wifiApCls2.getField("k").get(wifiAp2);
                            if (m6o != null) {
                                Class<?> m6c = Class.forName("m6", false, l2);
                                if (ssid == null || ssid.isEmpty()) {
                                    Object v = m6c.getField("b").get(m6o);
                                    if (v instanceof String) ssid = (String) v;
                                }
                                if (pwd == null || pwd.isEmpty()) {
                                    Object v = m6c.getField("c").get(m6o);
                                    if (v instanceof String) pwd = (String) v;
                                }
                                Object ev = m6c.getField("e").get(m6o);
                                if (ev instanceof Integer && ((Integer) ev).intValue() == 1) band = 1;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
                return Boolean.valueOf(rootApSetEnabled(true, ssid, pwd, band));
            });
            hookByName(wifiProxyCls, "wifi.x3", "x3", 0, chain -> Boolean.valueOf(lohsActive));
            hookByName(wifiProxyCls, "wifi.s5", "s5", 0, chain -> Integer.valueOf(lohsActive ? 13 : 11));
            logStatic(Log.INFO, "installed ColorOS compat shim [wifi.z2 ROOT softap + x3/s5 state]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "WifiManagerCompatProxy hotspot shim setup failed", t);
        }

        // r32.a() returns the first non-loopback IPv4 address. With LOHS + Wi-Fi STA both up,
        // enumeration order can pick the Wi-Fi STA IP (e.g. 192.168.2.128) instead of the hotspot
        // interface IP (e.g. 10.168.241.124), making the QR code point to an unreachable address.
        try {
            final Class<?> r32Cls = findClassWithAliases(loader, "r32", "defpackage.r32");
            if (r32Cls != null) {
                hook(r32Cls.getDeclaredMethod("a"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:r32.a")
                        .intercept(chain -> {
                            String ip = lohsIp;
                            if (lohsActive && ip != null && !ip.isEmpty()) {
                                return ip;
                            }
                            return chain.proceed();
                        });
                logStatic(Log.INFO, "installed ColorOS compat shim [r32.a hotspot IP]", null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "r32.a shim setup failed", t);
        }

        // ApkInstallerCompatVV.<init>(Context) creates field `f = new OplusPackageManager(context)`
        // (ColorOS-hidden android.content.pm.OplusPackageManager) -> NoClassDefFoundError on main
        // thread when ReceiveDataProgressFragment.onViewCreated touches q6.<clinit>.
        // Skip VV constructor (init inherited VL fields manually) and delegate proxy A1/v3/u0 to a
        // standard ApkInstallerCompatVL instance (uses public PackageInstaller session APIs).
        try {
            final Class<?> vvCls = Class.forName("com.oplus.backuprestore.compat.apkinstall.ApkInstallerCompatVV", false, loader);
            hook(vvCls.getDeclaredConstructor(Context.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:apkinstall.VV.init")
                    .intercept(chain -> {
                        try {
                            Object self = chain.getThisObject();
                            Context ctx = (Context) chain.getArg(0);
                            if (ctx == null) ctx = appContext;
                            if (self != null && ctx != null) {
                                Class<?> vlCls = Class.forName("com.oplus.backuprestore.compat.apkinstall.ApkInstallerCompatVL", false, loader);
                                setField(vlCls, "a", self, ctx);
                                setField(vlCls, "b", self, ctx.getPackageManager());
                                setField(vlCls, "c", self, new Object());
                                setField(vlCls, "d", self, new Object());
                            }
                            logStatic(Log.INFO, "[coloros-compat] ApkInstallerCompatVV.<init> skipped (android.content.pm.OplusPackageManager missing); VL fields initialized", null);
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "ApkInstallerCompatVV.<init> shim error", t);
                        }
                        return null;
                    });

            final Class<?> apkProxyCls = Class.forName("com.oplus.backuprestore.compat.apkinstall.ApkInstallerCompatProxy", false, loader);
            // Root install: bypass ColorOS PackageInstaller wrapper/Epona entirely.
            hookByName(apkProxyCls, "apkinstall.A1", "A1", 6, chain -> {
                File apk = (File) chain.getArg(0);
                String pkgName = String.valueOf(chain.getArg(1));
                Object cb = chain.getArg(2);
                int mode = ((Integer) chain.getArg(5)).intValue();
                return Boolean.valueOf(rootInstallApks(loader, java.util.Collections.singletonList(apk), pkgName, cb, mode));
            });
            hookByName(apkProxyCls, "apkinstall.v3", "v3", 5, chain -> {
                List<File> files = new ArrayList<>();
                Object raw = chain.getArg(0);
                if (raw instanceof Iterable) {
                    for (Object o : (Iterable<?>) raw) {
                        if (o instanceof File) files.add((File) o);
                        else if (o instanceof String) files.add(new File((String) o));
                    }
                }
                String pkgName = String.valueOf(chain.getArg(1));
                Object cb = chain.getArg(2);
                int mode = ((Integer) chain.getArg(4)).intValue();
                return Boolean.valueOf(rootInstallApks(loader, files, pkgName, cb, mode));
            });
            hookByName(apkProxyCls, "apkinstall.u0", "u0", 1, chain ->
                    Boolean.valueOf(rootUninstallPackage(String.valueOf(chain.getArg(0)))));
            logStatic(Log.INFO, "installed ColorOS compat shim [apkinstall VV.init + proxy A1/v3/u0 -> ROOT pm install]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "ApkInstallerCompat shim setup failed", t);
        }

        // PackageParserCompatVU uses com.oplus.wrapper.content.pm.PackageParser (ColorOS-only) ->
        // getPackageName() returns null on LG -> ApplicationRestorePlugin logs
        // "restoreApplication skip, app parser fail ... parsed pkgNameFromPkgParser from apk file:null"
        // and never calls ApkInstallerCompat (so apps show restored but are NOT installed).
        // Replace with standard PackageManager.getPackageArchiveInfo(apkPath, 0).
        try {
            final Class<?> ppCls = Class.forName("com.oplus.backuprestore.compat.content.pm.PackageParserCompatVU", false, loader);
            hookByName(ppCls, "pkgparser.pkg", "getPackageName", 0, chain -> {
                PackageInfo pi = parseApkArchiveInfo(ppCls, chain.getThisObject());
                return pi != null ? pi.packageName : null;
            });
            hookByName(ppCls, "pkgparser.vcode", "getVersionCode", 0, chain -> {
                PackageInfo pi = parseApkArchiveInfo(ppCls, chain.getThisObject());
                if (pi == null) return Integer.valueOf(-1);
                return Integer.valueOf((int) pi.getLongVersionCode());
            });
            hookByName(ppCls, "pkgparser.vname", "getVersionName", 0, chain -> {
                PackageInfo pi = parseApkArchiveInfo(ppCls, chain.getThisObject());
                return pi != null ? pi.versionName : null;
            });
            hookByName(ppCls, "pkgparser.appinfo", "Z", 0, chain -> {
                PackageInfo pi = parseApkArchiveInfo(ppCls, chain.getThisObject());
                return pi != null ? pi.applicationInfo : null;
            });
            logStatic(Log.INFO, "installed ColorOS compat shim [pkgparser VU -> PackageManager.getPackageArchiveInfo]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "PackageParserCompatVU shim setup failed", t);
        }

        // PackageManagerCompatVL.D3(pkg) returns (getApplicationEnabledSetting(pkg) == 1).
        // Freshly pm-installed apps have setting DEFAULT (0), so D3 returns false; then
        // AppDisableManager.d() treats restored app as a leftover "disabled package" and calls
        // ApkInstallerCompat.u0(pkg) -> our root pm uninstall -> deletes just-restored app (Quark).
        // Treat all packages as enabled/usable (true) so AppDisableManager only clears its record.
        try {
            final Class<?> pmProxyCls = Class.forName("com.oplus.backuprestore.compat.content.pm.PackageManagerCompatProxy", false, loader);
            hookByName(pmProxyCls, "pmcompat.D3", "D3", 1, chain -> Boolean.TRUE);
            logStatic(Log.INFO, "installed ColorOS compat shim [pmcompat.D3 -> true (prevent AppDisableManager false uninstall)]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "PackageManagerCompat.D3 shim setup failed", t);
        }

        // ActivityManagerCompat: ActivityManagerCompatVV.<init> creates android.app.OplusActivityManager
        // (ColorOS-only) -> NoClassDefFoundError a4.<clinit> inside ApplicationRestorePlugin.restoreAppData.
        // Skip VV constructor and implement proxy methods via root (am force-stop / pm clear).
        try {
            final Class<?> amVvCls = Class.forName("com.oplus.backuprestore.compat.app.ActivityManagerCompatVV", false, loader);
            hook(amVvCls.getDeclaredConstructor())
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:amcompat.VV.init")
                    .intercept(chain -> {
                        logStatic(Log.INFO, "[coloros-compat] ActivityManagerCompatVV.<init> skipped (android.app.OplusActivityManager missing)", null);
                        return null;
                    });
            final Class<?> amProxyCls = Class.forName("com.oplus.backuprestore.compat.app.ActivityManagerCompatProxy", false, loader);
            hookByName(amProxyCls, "amcompat.A4", "A4", 3, chain -> {
                int userId = ((Integer) chain.getArg(0)).intValue();
                String pkg = String.valueOf(chain.getArg(1));
                String reason = String.valueOf(chain.getArg(2));
                SuResult r = suExec("am force-stop --user " + userId + " " + shQuote(pkg), 30000L);
                logStatic(Log.INFO, "[root-am] A4 force-stop user=" + userId + " pkg=" + pkg + " reason=" + reason + " exit=" + r.code, null);
                return null;
            });
            hookByName(amProxyCls, "amcompat.V3", "V3", 2, chain -> {
                int userId = ((Integer) chain.getArg(0)).intValue();
                String pkg = String.valueOf(chain.getArg(1));
                SuResult r = suExec("pm clear --user " + userId + " " + shQuote(pkg), 60000L);
                boolean ok = r.code == 0 && r.out != null && r.out.toLowerCase().contains("success");
                logStatic(Log.INFO, "[root-am] V3 pm clear user=" + userId + " pkg=" + pkg + " ok=" + ok + " exit=" + r.code + " out=" + r.out, null);
                return Boolean.valueOf(ok);
            });
            hookByName(amProxyCls, "amcompat.S2", "S2", 2, chain -> {
                String pkg = String.valueOf(chain.getArg(0));
                Object observer = chain.getArg(1);
                SuResult r = suExec("pm clear --user 0 " + shQuote(pkg), 60000L);
                boolean ok = r.code == 0 && r.out != null && r.out.toLowerCase().contains("success");
                logStatic(Log.INFO, "[root-am] S2 pm clear pkg=" + pkg + " ok=" + ok, null);
                if (observer != null) {
                    try {
                        Class<?> th0Cls = Class.forName("th0", false, loader);
                        th0Cls.getMethod("onRemoveCompleted", String.class, boolean.class).invoke(observer, pkg, Boolean.valueOf(ok));
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[root-am] S2 observer callback failed", t);
                    }
                }
                return null;
            });
            hookByName(amProxyCls, "amcompat.I2", "I2", 1, chain -> null);
            logStatic(Log.INFO, "installed ColorOS compat shim [amcompat VV.init + A4/V3/S2/I2 -> ROOT]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "ActivityManagerCompat shim setup failed", t);
        }

        // AppDataServiceCompatProxy -> ROOT implementation (replaces ColorOS AppDataService binder
        // + com.coloros.exsystemservice.appdata.FileWrapper, both absent on non-ColorOS devices).
        // Restore tar flow in BRPluginProxy.restoreTar: p0(tar, stagingDir, excludes) then
        // i5(stagedDataDir, appDataDir, true). We run equivalent tar/chown/restorecon via su.
        try {
            final Class<?> adProxyCls = Class.forName("com.oplus.backuprestore.compat.exsystemservice.appdata.AppDataServiceCompatProxy", false, loader);
            hookByName(adProxyCls, "appdata.e3", "e3", 0, chain -> Boolean.FALSE);
            hookByName(adProxyCls, "appdata.p0", "p0", 3, chain -> {
                String tar = (String) chain.getArg(0);
                String dst = (String) chain.getArg(1);
                String[] excludes = (String[]) chain.getArg(2);
                return Integer.valueOf(rootUntar(tar, dst, excludes));
            });
            hookByName(adProxyCls, "appdata.i5", "i5", 3, chain -> {
                String src = String.valueOf(chain.getArg(0));
                String dst = String.valueOf(chain.getArg(1));
                boolean force = Boolean.TRUE.equals(chain.getArg(2));
                return Integer.valueOf(rootRestoreAppData(src, dst, force));
            });
            hookByName(adProxyCls, "appdata.B0", "B0", 2, chain ->
                    Integer.valueOf(rootTar(String.valueOf(chain.getArg(0)), String.valueOf(chain.getArg(1)))));
            hookByName(adProxyCls, "appdata.delete", "deleteFileOrFolder", 1, chain -> {
                String path = String.valueOf(chain.getArg(0));
                if (isProtectedRestoredDir(path)) {
                    logStatic(Log.WARN, "[root-appdata] BLOCKED deleteFileOrFolder of restored app data: " + path
                            + " caller=" + shortStack(), null);
                    return Integer.valueOf(0);
                }
                logStatic(Log.INFO, "[root-appdata] deleteFileOrFolder path=" + path + " caller=" + shortStack(), null);
                return Integer.valueOf(rootRmRf(path));
            });
            hookByName(adProxyCls, "appdata.setPerm", "setFilePermission", 4, chain -> {
                String path = String.valueOf(chain.getArg(0));
                int mode = ((Integer) chain.getArg(1)).intValue();
                int uid = ((Integer) chain.getArg(2)).intValue();
                int gid = ((Integer) chain.getArg(3)).intValue();
                return Integer.valueOf(rootSetPerm(path, mode, uid, gid));
            });
            hookByName(adProxyCls, "appdata.selinux", "updateSelinuxContext", 1, chain ->
                    Integer.valueOf(rootRestorecon(String.valueOf(chain.getArg(0)))));
            hookByName(adProxyCls, "appdata.fileList", "getAppDataFileList", 1, chain -> null);
            hookByName(adProxyCls, "appdata.openFile", "openAppDataFile", 1, chain -> null);
            hookByName(adProxyCls, "appdata.w3", "w3", 3, chain -> null);
            hookByName(adProxyCls, "appdata.S4", "S4", 0, chain -> null);
            hookByName(adProxyCls, "appdata.H0", "H0", 0, chain -> Boolean.TRUE);
            hookByName(adProxyCls, "appdata.f5", "f5", 0, chain -> null);
            logStatic(Log.INFO, "installed ColorOS compat shim [appdata p0/i5/B0/delete/setPerm/selinux -> ROOT]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "AppDataServiceCompat root shim setup failed", t);
        }

        // WifiManagerCompatProxy additional methods that hit android.net.wifi.OplusWifiManager
        // (e.g. r32.g() -> O2() -> WifiManagerCompatVT.O2 crashed main thread at restore start).
        try {
            final Class<?> wifiProxyCls = Class.forName("com.oplus.backuprestore.compat.net.wifi.WifiManagerCompatProxy", false, loader);
            hookByName(wifiProxyCls, "wifi.O2", "O2", 0, chain -> Boolean.FALSE);
            hookByName(wifiProxyCls, "wifi.n1", "n1", 0, chain -> Boolean.FALSE);
            hookByName(wifiProxyCls, "wifi.D0", "D0", 0, chain -> Boolean.FALSE);
            hookByName(wifiProxyCls, "wifi.F", "F", 0, chain -> Boolean.FALSE);
            hookByName(wifiProxyCls, "wifi.L", "L", 0, chain -> null);
            hookByName(wifiProxyCls, "wifi.U2", "U2", 1, chain -> Boolean.FALSE);
            hookByName(wifiProxyCls, "wifi.q5", "q5", 1, chain -> Integer.valueOf(0));
            hookByName(wifiProxyCls, "wifi.x", "x", 0, chain -> Boolean.FALSE);
            logStatic(Log.INFO, "installed ColorOS compat shim [wifi O2/n1/D0/F/L/U2/q5/x safe defaults]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "WifiManagerCompatProxy extra shims failed", t);
        }

        // Root file copy fallback: media/files restore writes to /storage/emulated/0 while target
        // lacks granted MANAGE_EXTERNAL_STORAGE. Try original copy first; on failure cp via su.
        try {
            final Class<?> utilCls = findClassWithAliases(loader, "com.oplus.backuprestore.common.utils.a");
            if (utilCls != null) {
                hookByName(utilCls, "fileutil.copy", "c", 7, chain -> {
                    Object r = null;
                    try {
                        r = chain.proceed();
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[root-file] original copy threw: " + t, null);
                    }
                    if (Boolean.TRUE.equals(r)) {
                        return Boolean.TRUE;
                    }
                    String src = String.valueOf(chain.getArg(0));
                    String dst = String.valueOf(chain.getArg(1));
                    boolean ok = rootCopyFile(src, dst);
                    logStatic(ok ? Log.INFO : Log.WARN, "[root-file] copy fallback src=" + src + " dst=" + dst + " ok=" + ok, null);
                    return Boolean.valueOf(ok);
                });
                hookByName(utilCls, "fileutil.mkdirs", "q", 2, chain -> {
                    Object r = null;
                    try {
                        r = chain.proceed();
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[root-file] original mkdirs threw: " + t, null);
                    }
                    if (Boolean.TRUE.equals(r)) {
                        return Boolean.TRUE;
                    }
                    Object f = chain.getArg(0);
                    String path = f instanceof File ? ((File) f).getAbsolutePath() : String.valueOf(f);
                    boolean ok = rootMkdirs(path);
                    logStatic(ok ? Log.INFO : Log.WARN, "[root-file] mkdirs fallback path=" + path + " ok=" + ok, null);
                    return Boolean.valueOf(ok);
                });
                hookByName(utilCls, "fileutil.delete", "j", 1, chain -> {
                    Object f = chain.getArg(0);
                    String path = f instanceof File ? ((File) f).getAbsolutePath() : String.valueOf(f);
                    if (isProtectedRestoredDir(path)) {
                        logStatic(Log.WARN, "[root-file] BLOCKED a.j delete of restored app data: " + path
                                + " caller=" + shortStack(), null);
                        return null;
                    }
                    Object r = null;
                    try {
                        r = chain.proceed();
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[root-file] original delete threw: " + t, null);
                    }
                    logStatic(Log.INFO, "[root-file] a.j delete path=" + path + " caller=" + shortStack(), null);
                    rootRmRf(path);
                    return r;
                });
                logStatic(Log.INFO, "installed ColorOS compat shim [fileutil c/q/j -> ROOT fallback]", null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "fileutil root fallback setup failed", t);
        }

        // Media scan: standard MediaScannerConnection instead of ColorOS scan broadcasts.
        try {
            final Class<?> scanProxyCls = Class.forName("com.oplus.backuprestore.compat.media.MediaFileScanCompatProxy", false, loader);
            hookByName(scanProxyCls, "mediascan.Z2", "Z2", 1, chain -> {
                String path = String.valueOf(chain.getArg(0));
                try {
                    Context ctx = appContext;
                    if (ctx != null) {
                        android.media.MediaScannerConnection.scanFile(ctx, new String[]{path}, null, null);
                    }
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[root-media] scanFile failed for " + path, t);
                }
                logStatic(Log.INFO, "[root-media] scanned " + path, null);
                return null;
            });
            hookByName(scanProxyCls, "mediascan.e5", "e5", 1, chain -> {
                rootMediaScanAll();
                return null;
            });
            logStatic(Log.INFO, "installed ColorOS compat shim [mediascan Z2 -> MediaScannerConnection]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "mediascan shim setup failed", t);
        }

        // Settings restore: SettingsCompatProxy.o4 -> try standard provider, fallback su settings put.
        try {
            final Class<?> setProxyCls = Class.forName("com.oplus.backuprestore.compat.provider.SettingsCompatProxy", false, loader);
            hookByName(setProxyCls, "settings.o4", "o4", 4, chain -> {
                Object r = null;
                try {
                    r = chain.proceed();
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[root-settings] original o4 threw: " + t, null);
                }
                if (Boolean.TRUE.equals(r)) {
                    return Boolean.TRUE;
                }
                try {
                    Object table = chain.getArg(0);
                    Object field = chain.getArg(1);
                    String key = String.valueOf(chain.getArg(2));
                    Object val = chain.getArg(3);
                    int tOrd = -1;
                    int fOrd = -1;
                    if (table != null && table.getClass().isEnum()) tOrd = ((Enum<?>) table).ordinal();
                    if (field != null && field.getClass().isEnum()) fOrd = ((Enum<?>) field).ordinal();
                    String ns = tOrd == 0 ? "global" : (tOrd == 1 ? "system" : "secure");
                    String v = String.valueOf(val);
                    boolean ok = rootSettingsPut(ns, key, v);
                    logStatic(ok ? Log.INFO : Log.WARN, "[root-settings] put " + ns + " " + key + "=" + v + " (fieldOrd=" + fOrd + ") ok=" + ok, null);
                    return Boolean.valueOf(ok);
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[root-settings] fallback failed", t);
                    return Boolean.FALSE;
                }
            });
            logStatic(Log.INFO, "installed ColorOS compat shim [settings o4 -> ROOT settings put fallback]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "settings shim setup failed", t);
        }

        // Old-phone handshake stuck on "正在连接":
        // Old device (PhoneCloneConnectingFragment.b) advances to data-selection page only when it
        // receives Cmd[ID=1101, "false"] (MSG_APP_CHECK_UPDATE_CMD) from new phone, and new phone
        // normally sends 1101 + enters PrepareRestoreFragment after APK-info exchange. On this LG
        // the new-phone QR page received old phone's 1099/1101 but never replied 1101 nor navigated.
        // Fix: when PhoneCloneReceiveUIViewModel.G(CommandMessage, ...) receives 1099/1101, reply
        // Cmd[1101,"false"] to old phone and navigate new phone QR page -> PrepareRestoreFragment.
        try {
            final Class<?> vmCls = Class.forName("com.oplus.phoneclone.activity.newphone.viewmodel.PhoneCloneReceiveUIViewModel", false, loader);
            hookByName(vmCls, "vm.G", "G", 2, chain -> {
                Object result = chain.proceed();
                try {
                    Object arg = chain.getArg(0);
                    if (arg != null) {
                        int id = arg.getClass().getField("c").getInt(arg);
                        if (id == 1099 || id == 1101) {
                            onPeerApkCheckCommand(id, loader);
                        }
                    }
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[protocol] inspect CommandMessage failed", t);
                }
                return result;
            });
            logStatic(Log.INFO, "installed ColorOS compat shim [vm.G 1101 reply + QR->PrepareRestore nav]", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "PhoneCloneReceiveUIViewModel.G hook setup failed", t);
        }

        // ---- Advertise Contacts/SMS/MMS/CallLog plugins (uniqueID 1/2/4/272) so the OLD phone
        //      lets the user select those items. Their plugin services ship with OPPO system apps
        //      (absent on non-ColorOS ROMs), so the target only reports File/App/Setting.
        try {
            final Class<?> versionCls = Class.forName("c22", false, loader);
            hookByName(versionCls, "version.supportPlugins", "a", 1, chain -> {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    Field qf = versionCls.getDeclaredField("q");
                    qf.setAccessible(true);
                    Object qObj = qf.get(self);
                    if (qObj instanceof ArrayList) {
                        ArrayList list = (ArrayList) qObj;
                        for (String id : new String[]{"1", "2", "4", "272"}) {
                            if (!list.contains(id)) list.add(id);
                        }
                        Field pf = versionCls.getDeclaredField("p");
                        pf.setAccessible(true);
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < list.size(); i++) {
                            if (i > 0) sb.append('-');
                            sb.append(list.get(i));
                        }
                        pf.set(self, sb.toString());
                        logStatic(Log.INFO, "[plugin-extra] c22 supportPlugins -> " + sb, null);
                    }
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[plugin-extra] c22 supportPlugins patch failed", t);
                }
                return r;
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "c22 supportPlugins shim setup failed", t);
        }

        // ---- Same fake PluginInfo entries in BRPluginSource.getPluginInfoList so the 1050
        //      plugin-detail list sent to the old phone includes them too.
        try {
            final Class<?> pluginSrcCls = Class.forName("com.oplus.backup.sdk.v2.host.BRPluginSource", false, loader);
            final Class<?> pluginInfoCls = Class.forName("com.oplus.backup.sdk.v2.host.PluginInfo", false, loader);
            hookByName(pluginSrcCls, "pluginSource.list", "getPluginInfoList", 3, chain -> {
                Object r = chain.proceed();
                try {
                    if (r instanceof java.util.concurrent.CopyOnWriteArrayList) {
                        java.util.concurrent.CopyOnWriteArrayList list = (java.util.concurrent.CopyOnWriteArrayList) r;
                        java.util.HashSet<String> have = new java.util.HashSet<>();
                        for (Object o : list) {
                            try {
                                have.add(String.valueOf(o.getClass().getMethod("getUniqueID").invoke(o)));
                            } catch (Throwable ignored) {
                            }
                        }
                        for (String id : new String[]{"1", "2", "4", "272"}) {
                            if (!have.contains(id)) {
                                Object pi = buildFakePlugin(pluginInfoCls, id);
                                if (pi != null) list.add(pi);
                            }
                        }
                        logStatic(Log.INFO, "[plugin-extra] plugin list now has " + list.size() + " entries (fake 1/2/4/272 ensured)", null);
                    }
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[plugin-extra] plugin list patch failed", t);
                }
                return r;
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "BRPluginSource plugin list shim setup failed", t);
        }

        // Old-phone PhoneCloneLoadDataEngine (y41).j() drops group 10 (app_data, field l on
        // superclass o) when b4() is true. Keep it in group list a so "应用数据" shows like ColorOS.
        try {
            final Class<?> y41Cls = Class.forName("y41", false, loader);
            hookByName(y41Cls, "y41.j", "j", 0, chain -> {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    java.lang.reflect.Field fa = self.getClass().getSuperclass().getSuperclass().getDeclaredField("a");
                    java.lang.reflect.Field fl = self.getClass().getSuperclass().getSuperclass().getDeclaredField("l");
                    java.lang.reflect.Field fk = self.getClass().getSuperclass().getSuperclass().getDeclaredField("k");
                    fa.setAccessible(true);
                    fl.setAccessible(true);
                    fk.setAccessible(true);
                    java.util.ArrayList list = (java.util.ArrayList) fa.get(self);
                    Object appDataGroup = fl.get(self);
                    Object appGroup = fk.get(self);
                    if (list != null && appDataGroup != null && !list.contains(appDataGroup)) {
                        int idx = list.indexOf(appGroup);
                        if (idx >= 0) list.add(idx + 1, appDataGroup);
                        else list.add(appDataGroup);
                        logStatic(Log.INFO, "[plugin-extra] y41.j restored app-data group (id=10) into group list, size=" + list.size(), null);
                    }
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[plugin-extra] y41.j app-data group patch failed", t);
                }
                return r;
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "y41.j shim setup failed", t);
        }

        // s.n() (AbsPhoneClonePluginProcessor.initBackupPath) picks v11.v.getValue() when peer OS
        // version int < 30; on third-party phones that lazy path is null, leaving mBackupPath (field j)
        // null and every plugin path "null/<Folder>". Ensure a valid external backup root path.
        try {
            final Class<?> sProcCls = Class.forName("s", false, loader);
            hookByName(sProcCls, "s.n.backupRootPath", "n", 0, chain -> {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    java.lang.reflect.Field fj = null;
                    Class<?> c = self.getClass();
                    while (c != null && fj == null) {
                        try { fj = c.getDeclaredField("j"); } catch (Throwable ignored) {}
                        c = c.getSuperclass();
                    }
                    if (fj != null) {
                        fj.setAccessible(true);
                        Object cur = fj.get(self);
                        if (cur == null || cur.toString().isEmpty() || cur.toString().startsWith("null")) {
                            String base = null;
                            try {
                                Object k = Class.forName("v11", false, loader).getMethod("k").invoke(null);
                                if (k instanceof String && !((String) k).isEmpty()) base = (String) k;
                            } catch (Throwable ignored) {}
                            if (base == null || base.startsWith("null")) {
                                base = android.os.Environment.getExternalStorageDirectory().getAbsolutePath()
                                        + "/Android/data/com.coloros.backuprestore/Backup/PhoneClone";
                            }
                            String ts = new java.text.SimpleDateFormat("yyyy-MM-dd-HHmmss", java.util.Locale.US).format(new java.util.Date());
                            String newPath = base + java.io.File.separator + "Data" + java.io.File.separator + ts;
                            fj.set(self, newPath);
                            new java.io.File(newPath).mkdirs();
                            logStatic(Log.INFO, "[backup-path] s.n restored mBackupPath -> " + newPath, null);
                        }
                    }
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[backup-path] s.n hook failed", t);
                }
                return r;
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "s.n backup root path shim setup failed", t);
        }

        // ApplicationBackupPlugin on non-ColorOS: b4()=true sets mIsAboveOS30=false and branches in
        // backupWhenPhoneClone skip backupAppData, leaving wrapper.mDataFileSrc == null. Sender then
        // skips app data and reports Quark done with 0 data bytes. Fill the exact stock directory
        // layout (string/<pkg>/data/data/<pkg>/...) via root tar copy so stock sender + receiver work.
        try {
            final Class<?> appBkCls = Class.forName("com.oplus.foundation.app.ApplicationBackupPlugin", false, loader);
            hookByName(appBkCls, "appBackup.fillDataSrc", "backupWhenPhoneClone", 6, chain -> {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    Object wrapper = chain.getArg(0);
                    Object appInfo = chain.getArg(1);
                    if (wrapper == null || appInfo == null) return r;
                    String pkg = (String) appInfo.getClass().getField("packageName").get(appInfo);
                    String dataDir = (String) appInfo.getClass().getField("dataDir").get(appInfo);
                    if (pkg == null || dataDir == null) return r;

                    boolean wantData = false;
                    try {
                        Field fList = appBkCls.getDeclaredField("mTransferAppDataPackages");
                        fList.setAccessible(true);
                        Object o = fList.get(self);
                        if (o instanceof java.util.List) wantData = ((java.util.List<?>) o).contains(pkg);
                    } catch (Throwable ignored) {}

                    Field fSrc = wrapper.getClass().getField("mDataFileSrc");
                    String curSrc = (String) fSrc.get(wrapper);
                    if (curSrc != null && new java.io.File(curSrc).isDirectory()) {
                        java.io.File[] ch = new java.io.File(curSrc).listFiles();
                        if (ch != null && ch.length > 0) return r;
                    }
                    if (!wantData) return r;

                    String strBase = (String) chain.getArg(2);
                    Context ctx = null;
                    try {
                        Field fCtx = appBkCls.getDeclaredField("mContext");
                        fCtx.setAccessible(true);
                        ctx = (Context) fCtx.get(self);
                    } catch (Throwable ignored) {}
                    if (strBase == null || strBase.isEmpty() || strBase.startsWith("null")) {
                        strBase = (ctx != null ? ctx.getCacheDir().getAbsolutePath() : "/data/local/tmp") + "/mtm_appdata_base";
                    }
                    String stringDir = strBase + java.io.File.separator + pkg;
                    String strA = stringDir + "/data/data/" + pkg;

                    suExec("rm -rf " + shQuote(stringDir) + " && mkdir -p " + shQuote(strA), 30000L);
                    SuResult cp = suExec("tar -C " + shQuote(dataDir)
                            + " --exclude='./cache' --exclude='./code_cache' --exclude='./lib' -cf - . | tar -C "
                            + shQuote(strA) + " -xf -", 180000L);
                    int brUid = ctx != null ? ctx.getApplicationInfo().uid : 0;
                    if (brUid > 0) {
                        suExec("chown -R " + brUid + ":" + brUid + " " + shQuote(stringDir)
                                + " && chmod -R u+rwX,go+rX " + shQuote(stringDir), 60000L);
                    } else {
                        suExec("chmod -R a+rwX " + shQuote(stringDir), 60000L);
                    }
                    SuResult cntR = suExec("find " + shQuote(stringDir) + " -type f | wc -l", 30000L);
                    int fCount = parseIntSafe(cntR.out);
                    if (fCount > 0) {
                        fSrc.set(wrapper, stringDir);
                        wrapper.getClass().getField("mDataFileSplit").set(wrapper, stringDir);
                        wrapper.getClass().getField("mDataReplace").set(wrapper, strBase);
                        try {
                            Field fHas = appBkCls.getDeclaredField("mHasBackupAppData");
                            fHas.setAccessible(true);
                            fHas.setBoolean(self, true);
                        } catch (Throwable ignored) {}
                        logStatic(Log.INFO, "[app-backup-root] filled mDataFileSrc pkg=" + pkg + " files=" + fCount + " -> " + stringDir, null);
                        if (!Boolean.TRUE.equals(r)) r = Boolean.TRUE;
                    } else {
                        logStatic(Log.WARN, "[app-backup-root] root backup produced 0 files for " + pkg + " code=" + cp.code + " out=" + cp.out, null);
                    }
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[app-backup-root] post fill failed", t);
                }
                return r;
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "backupWhenPhoneClone fill shim setup failed", t);
        }

        // Speed up old-phone prepare scan: AppStorageStatsCompatVL.H4 queries ~700 apps via legacy
        // getPackageSizeInfoAsUser (serial IPackageStatsObserver directory walks, ~20-30s total).
        // Replace with parallel StorageStatsManager.queryStatsForPackage (installd cached quotas).
        try {
            final Class<?> vlCls = Class.forName("com.oplus.backuprestore.compat.app.usage.AppStorageStatsCompatVL", false, loader);
            final Class<?> s8Cls = Class.forName("s8", false, loader);
            hookByName(vlCls, "appStats.fastH4", "H4", 2, chain -> {
                Object argList = chain.getArg(0);
                Object cb = chain.getArg(1);
                if (!(argList instanceof java.util.List) || cb == null) return chain.proceed();
                java.util.List<?> inList = (java.util.List<?>) argList;
                if (inList.isEmpty()) return chain.proceed();

                long t0 = android.os.SystemClock.elapsedRealtime();
                Context ctx = appContext;
                if (ctx == null) return chain.proceed();
                android.app.usage.StorageStatsManager ssm = (android.app.usage.StorageStatsManager) ctx.getSystemService("storage_stats");
                if (ssm == null) return chain.proceed();
                java.util.UUID volUuid = null;
                try {
                    android.os.storage.StorageManager sm = (android.os.storage.StorageManager) ctx.getSystemService(Context.STORAGE_SERVICE);
                    if (sm != null) {
                        java.util.List<?> vols = sm.getStorageVolumes();
                        if (vols != null && !vols.isEmpty()) {
                            volUuid = (java.util.UUID) vols.get(0).getClass().getMethod("getUuid").invoke(vols.get(0));
                        }
                    }
                } catch (Throwable ignored) {}

                final java.util.UUID fUuid = volUuid;
                final java.lang.reflect.Constructor<?> s8Ctor = s8Cls.getConstructor(String.class, long.class, long.class, long.class, int.class);
                final Method r5m;
                try {
                    Method m = vlCls.getDeclaredMethod("r5", s8Cls);
                    m.setAccessible(true);
                    r5m = m;
                } catch (Throwable e) {
                    return chain.proceed();
                }
                final Method uhOf;
                Method tmpUh = null;
                try {
                    tmpUh = android.os.UserHandle.class.getDeclaredMethod("of", int.class);
                    tmpUh.setAccessible(true);
                } catch (Throwable ignored) {}
                uhOf = tmpUh;

                java.util.List<Object> out = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
                java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
                for (Object y7 : inList) {
                    if (y7 == null) continue;
                    pool.submit(() -> {
                        try {
                            String pkg = (String) y7.getClass().getField("a").get(y7);
                            int userId = y7.getClass().getField("b").getInt(y7);
                            if (pkg == null) return;
                            if (uhOf == null) return;
                            android.os.UserHandle uh;
                            try { uh = (android.os.UserHandle) uhOf.invoke(null, userId); } catch (Throwable e) { return; }
                            android.app.usage.StorageStats st = ssm.queryStatsForPackage(fUuid, pkg, uh);
                            long code = st.getAppBytes();
                            long cache = st.getCacheBytes();
                            long data = st.getDataBytes() - cache;
                            if (data < 0) data = st.getDataBytes();
                            Object s8Obj = s8Ctor.newInstance(pkg, code, data, cache, userId);
                            try { r5m.invoke(null, s8Obj); } catch (Throwable ignored) {}
                            out.add(s8Obj);
                        } catch (Throwable ignored) {
                        }
                    });
                }
                pool.shutdown();
                try {
                    pool.awaitTermination(20, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Throwable ignored) {}

                if (out.isEmpty()) {
                    logStatic(Log.WARN, "[stats-fast] StorageStatsManager returned 0 results, fallback to original H4", null);
                    return chain.proceed();
                }
                long cost = android.os.SystemClock.elapsedRealtime() - t0;
                Method invokeM = null;
                for (Method m : cb.getClass().getMethods()) {
                    if ("invoke".equals(m.getName()) && m.getParameterCount() == 2) { invokeM = m; break; }
                }
                if (invokeM != null) {
                    for (Object s8Obj : out) {
                        try {
                            invokeM.invoke(cb, s8Obj, cost);
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[stats-fast] callback failed", t);
                            break;
                        }
                    }
                }
                logStatic(Log.INFO, "[stats-fast] queried " + out.size() + "/" + inList.size() + " apps in " + cost + " ms via StorageStatsManager", null);
                return new java.util.ArrayList<>(out);
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "AppStorageStatsCompatVL.H4 fast shim setup failed", t);
        }

        // Do not filter / uncheck / warn apps & app-data for compatibility risks like stock ROM:
        // - y41.l(pkg): drops downgrade-black / cross-region-black / unsupported-note packages from preview
        // - gh1.c(pkg): "risky / not recommended" app flag (unchecks group 9, safety tip, risk bucket)
        // - gh1.d(pkg): isPackageNotSupportOnU flag (notSupportOnU + diverts app data away)
        // - isSupportToTransferAppData(ctx, pkg): app-data compatibility risk (unchecks & skips backup/restore)
        // - isNotAllowCloneAppDataPkgList(pkg): sets notSupportAppDataTransfer & unchecks app-data item
        try {
            final Class<?> y41EngineCls = Class.forName("y41", false, loader);
            hookByName(y41EngineCls, "y41.l.noCompatFilter", "l", 1, chain -> Boolean.FALSE);
            Class<?> gh1Cls = Class.forName("gh1", false, loader);
            hookByName(gh1Cls, "gh1.c.noRiskFlag", "c", 1, chain -> Boolean.FALSE);
            hookByName(gh1Cls, "gh1.d.noNotSupportOnU", "d", 1, chain -> Boolean.FALSE);
            Class<?> rumCls = Class.forName("com.oplus.phoneclone.romupdate.RomUpdateListManager", false, loader);
            hookByName(rumCls, "rum.isSupportToTransferAppData", "isSupportToTransferAppData", 2, chain -> Boolean.TRUE);
            hookByName(rumCls, "rum.isNotAllowCloneAppDataPkgList", "isNotAllowCloneAppDataPkgList", 1, chain -> Boolean.FALSE);
        } catch (Throwable t) {
            logStatic(Log.WARN, "app/app-data compatibility filter shim setup failed", t);
        }

        // ---- Fake plugins (1/2/4/272) have no real service; intercept their restore in
        //      BRPluginProxy.runRestore: keep a copy of the received backup files for analysis /
        //      root restore, then report the plugin as finished (success) so the UI doesn't fail.
        try {
            final Class<?> brProxyCls = Class.forName("com.oplus.backup.sdk.v2.host.BRPluginProxy", false, loader);
            final Class<?> piCls = Class.forName("com.oplus.backup.sdk.v2.host.PluginInfo", false, loader);
            hookByName(brProxyCls, "pluginProxy.runRestore", "runRestore", 1, chain -> {
                Object self = chain.getThisObject();
                String uid = null;
                try {
                    Field piF = brProxyCls.getDeclaredField("mPluginInfo");
                    piF.setAccessible(true);
                    Object pi = piF.get(self);
                    if (pi != null) {
                        uid = String.valueOf(pi.getClass().getMethod("getUniqueID").invoke(pi));
                    }
                } catch (Throwable ignored) {
                }
                if (uid != null && isExtraPluginId(uid)) {
                    final int[] restoredCount = new int[]{0};
                    logStatic(Log.INFO, "[plugin-extra] intercept restore for fake plugin id=" + uid, null);
                    try {
                        SuResult cap = suExec("mkdir -p /data/local/tmp/mtm_extra; "
                                + "src=$(ls -dt /storage/emulated/0/Android/data/com.coloros.backuprestore/Backup/PhoneClone/Data/*/ 2>/dev/null | head -1); "
                                + "if [ -n \"$src\" ]; then cp -a \"$src\". /data/local/tmp/mtm_extra/ 2>/dev/null; fi; "
                                + "find /data/local/tmp/mtm_extra -maxdepth 2 -type f 2>/dev/null | head -20", 30000L);
                        logStatic(Log.INFO, "[plugin-extra] captured backup files id=" + uid + " out=" + cap.out, null);
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[plugin-extra] capture backup failed id=" + uid, t);
                    }
                    // Decrypt this plugin's backup dir with the session key/iv (hv.c -> fv.c AES/CBC)
                    try {
                        Field ctxFd = brProxyCls.getDeclaredField("mContext");
                        ctxFd.setAccessible(true);
                        Context ctxD = (Context) ctxFd.get(self);
                        String key = null, iv = null;
                        if (ctxD != null) {
                            android.content.SharedPreferences sp = ctxD.getSharedPreferences("encrypt_sp", 0);
                            key = sp.getString(uid + "_key", null);
                            iv = sp.getString(uid + "_iv", null);
                        }
                        if (key == null || iv == null) {
                            try {
                                Class<?> fvCls = Class.forName("fv", false, loader);
                                Field kf = fvCls.getDeclaredField("c"); kf.setAccessible(true);
                                Field ivf = fvCls.getDeclaredField("i"); ivf.setAccessible(true);
                                if (key == null) key = (String) kf.get(null);
                                if (iv == null) iv = (String) ivf.get(null);
                            } catch (Throwable ignored) {}
                        }
                        logStatic(Log.INFO, "[plugin-extra] decrypt id=" + uid + " keyLen=" + (key == null ? -1 : key.length()) + " ivLen=" + (iv == null ? -1 : iv.length()), null);
                        if (ctxD != null && key != null && iv != null && !key.isEmpty() && !iv.isEmpty()) {
                            SuResult lr = suExec("ls -dt /storage/emulated/0/Android/data/com.coloros.backuprestore/Backup/PhoneClone/Data/*/ 2>/dev/null | head -1", 10000L);
                            String latest = lr.out == null ? "" : lr.out.trim();
                            File dstRoot = new File(ctxD.getCacheDir(), "mtm_dec_" + uid);
                            suExec("rm -rf " + shQuote(dstRoot.getAbsolutePath()), 10000L);
                            String[] dirs = extraDirsForId(uid);
                            Class<?> hvCls = Class.forName("hv", false, loader);
                            Method cm = hvCls.getMethod("c", String.class, String.class, String.class, String.class);
                            for (String dn : dirs) {
                                File srcD = new File(latest, dn);
                                if (srcD.exists()) {
                                    File dstD = new File(dstRoot, dn);
                                    Object ok = cm.invoke(null, srcD.getAbsolutePath(), dstD.getAbsolutePath(), key, iv);
                                    logStatic(Log.INFO, "[plugin-extra] decrypt id=" + uid + " dir=" + dn + " ok=" + ok + " -> " + dstD, null);
                                }
                            }
                            SuResult cp = suExec("mkdir -p /data/local/tmp/mtm_dec/" + uid + " && cp -a " + shQuote(dstRoot.getAbsolutePath()) + "/. /data/local/tmp/mtm_dec/" + uid + "/ 2>/dev/null; chmod -R a+rX /data/local/tmp/mtm_dec/" + uid + "; find /data/local/tmp/mtm_dec/" + uid + " -type f | head -10", 30000L);
                            logStatic(Log.INFO, "[plugin-extra] decrypted files id=" + uid + " out=" + cp.out, null);
                            restoredCount[0] = restoreExtraFromDecrypted(uid, dstRoot, ctxD);
                        } else if (ctxD != null) {
                            // Old phone sent unencrypted data (no session key): restore directly from backup dir
                            SuResult lr2 = suExec("ls -dt /storage/emulated/0/Android/data/com.coloros.backuprestore/Backup/PhoneClone/Data/*/ 2>/dev/null | head -1", 10000L);
                            String latest2 = lr2.out == null ? "" : lr2.out.trim();
                            for (String dn : extraDirsForId(uid)) {
                                File srcD2 = new File(latest2, dn);
                                if (srcD2.exists()) {
                                    restoredCount[0] = restoreExtraFromDecrypted(uid, new File(latest2, "."), ctxD);
                                    break;
                                }
                            }
                            logStatic(Log.INFO, "[plugin-extra] no key/iv -> restored from plain backup id=" + uid + " count=" + restoredCount[0], null);
                        }
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[plugin-extra] decrypt failed id=" + uid, t);
                    }
                    try {
                        Object filterChain = brProxyCls.getMethod("getFilterChain").invoke(self);
                        Field ctxF = brProxyCls.getDeclaredField("mContext");
                        ctxF.setAccessible(true);
                        Object ctx = ctxF.get(self);
                        Field piF2 = brProxyCls.getDeclaredField("mPluginInfo");
                        piF2.setAccessible(true);
                        Object pi2 = piF2.get(self);
                        Method bm = filterChain.getClass().getMethod("B", Context.class, Bundle.class, piCls);
                        Bundle okBundle = new Bundle();
                        okBundle.putInt("br_result", 1);
                        int cnt = restoredCount[0] > 0 ? restoredCount[0] : 1;
                        okBundle.putInt("max_count", cnt);
                        okBundle.putInt("completed_count", cnt);
                        bm.invoke(filterChain, ctx, okBundle, pi2);
                        logStatic(Log.INFO, "[plugin-extra] marked fake plugin id=" + uid + " success", null);
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[plugin-extra] fire success failed id=" + uid, t);
                    }
                    return null;
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "BRPluginProxy.runRestore fake-plugin intercept setup failed", t);
        }

        // ---- Old-phone (sender) side: fake plugins 1/2/4/272 scan (preview) and export (backup) local data.
        try {
            final Class<?> oldProxyCls = Class.forName("com.oplus.backup.sdk.v2.host.BRPluginProxy", false, loader);
            final Class<?> oldPiCls = Class.forName("com.oplus.backup.sdk.v2.host.PluginInfo", false, loader);
            hookByName(oldProxyCls, "pluginProxy.runPreview", "runPreview", 1, chain -> {
                Object self = chain.getThisObject();
                String uid = getProxyUid(oldProxyCls, self);
                if (uid != null && isExtraPluginId(uid)) {
                    int cnt = countLocalExtra(uid, loader);
                    fireFakeSuccess(oldProxyCls, oldPiCls, self, uid, cnt, true);
                    logStatic(Log.INFO, "[plugin-old] preview id=" + uid + " count=" + cnt, null);
                    return null;
                }
                return chain.proceed();
            });
            hookByName(oldProxyCls, "pluginProxy.runBackup", "runBackup", 1, chain -> {
                Object self = chain.getThisObject();
                String uid = getProxyUid(oldProxyCls, self);
                if (uid != null && isExtraPluginId(uid)) {
                    Object argB = chain.getArg(0);
                    int cnt = exportLocalExtra(oldProxyCls, self, uid, loader, argB);
                    fireFakeSuccess(oldProxyCls, oldPiCls, self, uid, cnt);
                    logStatic(Log.INFO, "[plugin-old] backup id=" + uid + " exported=" + cnt, null);
                    return null;
                }
                return chain.proceed();
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "BRPluginProxy runPreview/runBackup fake-plugin intercept setup failed", t);
        }

        // Old-phone start-transfer lock-screen password verification (rn = ChooseLockSettingsHelper).
        // Stock rn uses LockPatternUtilsCompatProxy -> com.oplus.os.OplusLockPatternUtils (NoClassDefFoundError
        // on non-ColorOS, and VL/VM return -1/false when b4()==true) plus ColorOS privacy-state provider.
        // Replace with standard KeyguardManager.isKeyguardSecure() + system credential confirm intent.
        try {
            final Class<?> rnCls = Class.forName("rn", false, loader);
            final Class<?> tnCls = Class.forName("tn", false, loader);
            hookByName(rnCls, "rn.run.lockConfirm", "run", 0, chain -> {
                Object self = chain.getThisObject();
                try {
                    Object tnObj = rnCls.getField("a").get(self);
                    final android.app.Activity act = (android.app.Activity) tnCls.getField("a").get(tnObj);
                    final boolean checkSysLock = rnCls.getField("d").getBoolean(self);
                    final Runnable fallback = (Runnable) rnCls.getField("e").get(self);
                    final int reqCode = rnCls.getField("c").getShort(self);
                    Object launcherTmp = null;
                    try { launcherTmp = tnCls.getField("c").get(tnObj); } catch (Throwable ignored) {}
                    final Object launcher = launcherTmp;

                    boolean secure = false;
                    try {
                        android.app.KeyguardManager km = (android.app.KeyguardManager) act.getSystemService(Context.KEYGUARD_SERVICE);
                        secure = km != null && km.isKeyguardSecure();
                    } catch (Throwable ignored) {}
                    logStatic(Log.INFO, "[lock-verify] rn.run checkSysLock=" + checkSysLock + " isKeyguardSecure=" + secure, null);

                    final android.os.Handler mainH = new android.os.Handler(android.os.Looper.getMainLooper());
                    if (checkSysLock && secure) {
                        mainH.post(() -> {
                            boolean launched = false;
                            try {
                                android.content.Intent it = new android.content.Intent("android.app.action.CONFIRM_DEVICE_CREDENTIAL");
                                if (launcher != null) {
                                    Method mLaunch = null;
                                    for (Method m : launcher.getClass().getMethods()) {
                                        if ("launch".equals(m.getName()) && m.getParameterCount() == 1) {
                                            mLaunch = m;
                                            break;
                                        }
                                    }
                                    if (mLaunch == null) throw new IllegalStateException("no launch method");
                                    mLaunch.invoke(launcher, it);
                                } else {
                                    act.startActivityForResult(it, reqCode);
                                }
                                launched = true;
                                logStatic(Log.INFO, "[lock-verify] launched system credential confirm activity", null);
                            } catch (Throwable t) {
                                logStatic(Log.WARN, "[lock-verify] failed to launch confirm intent", t);
                            }
                            if (!launched && fallback != null) {
                                try { fallback.run(); } catch (Throwable ignored) {}
                            }
                        });
                        return null;
                    }
                    mainH.post(() -> { if (fallback != null) { try { fallback.run(); } catch (Throwable ignored) {} } });
                    return null;
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[lock-verify] rn.run hook failed, fallback proceed", t);
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "rn.run lock-verify hook setup failed", t);
        }

        // ---- Old-phone side: scan QR -> connect to new phone's hotspot. The target's
        //      ThirdWifiConnectorL (zs1.q) uses WifiManager.addNetwork/enableNetwork which the
        //      system rejects for non-privileged uid ("enableNetwork not allowed for uid=..."),
        //      so connect via root `cmd wifi connect-network` and report WIFI_CONNECTED.
        try {
            final Class<?> zs1Cls = Class.forName("zs1", false, loader);
            final Class<?> u32Cls = Class.forName("u32", false, loader);
            final Class<?> csCls = Class.forName("com.oplus.phoneclone.connect.base.ConnectStatus", false, loader);
            final Class<?> mw0Cls = Class.forName("mw0", false, loader);
            hookByName(zs1Cls, "thirdWifi.q", "q", 0, chain -> {
                Object self = chain.getThisObject();
                try {
                    Field dF = u32Cls.getDeclaredField("d");
                    dF.setAccessible(true);
                    Object j32 = dF.get(self);
                    if (j32 == null) return null;
                    String ssid = (String) j32.getClass().getField("a").get(j32);
                    String pwd = (String) j32.getClass().getField("b").get(j32);
                    if (ssid == null || ssid.isEmpty()) return null;
                    logStatic(Log.INFO, "[wifi-connect] root connect ssid=" + ssid + " hasPwd=" + (pwd != null && !pwd.isEmpty()), null);
                    String cmd = "svc wifi enable; sleep 1; cmd wifi connect-network " + shQuote(ssid) + " "
                            + ((pwd == null || pwd.isEmpty()) ? "open" : "wpa2 " + shQuote(pwd)) + " 2>&1";
                    SuResult r = suExec(cmd, 30000L);
                    logStatic(Log.INFO, "[wifi-connect] cmd exit=" + r.code + " out=" + r.out, null);
                    boolean ok = false;
                    for (int i = 0; i < 24; i++) {
                        try { Thread.sleep(500L); } catch (InterruptedException ignored) { break; }
                        SuResult st = suExec("cmd wifi status 2>/dev/null | head -4", 10000L);
                        String o = st.out == null ? "" : st.out;
                        if (o.contains("SSID: " + ssid) || o.contains("SSID: \"" + ssid + "\"")) { ok = true; break; }
                    }
                    logStatic(Log.INFO, "[wifi-connect] connected=" + ok, null);
                    if (ok) {
                        Object wifiConnected = Enum.valueOf((Class<Enum>) csCls, "WIFI_CONNECTED");
                        Method pm = u32Cls.getMethod("p", csCls, mw0Cls);
                        pm.invoke(self, wifiConnected, null);
                        logStatic(Log.INFO, "[wifi-connect] reported WIFI_CONNECTED", null);
                    }
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[wifi-connect] root connect failed", t);
                }
                return null;
            });
        } catch (Throwable t) {
            logStatic(Log.WARN, "thirdWifi.q root connect shim setup failed", t);
        }

        installMissingColorOsClassGuard();
    }

    // ---------------- Contacts / CallLog / SMS restore from decrypted backup ----------------

    private static int restoreExtraFromDecrypted(String uid, File decRoot, Context ctx) {
        try {
            if (ctx == null || decRoot == null) return 0;
            if ("1".equals(uid)) {
                File f = new File(decRoot, "Contact/contact.vcf");
                if (f.exists()) return restoreContactsVcf(f, ctx);
            } else if ("272".equals(uid)) {
                File f = new File(decRoot, "CallRecord/callrecord_backup.xml");
                if (f.exists()) return restoreCallLogXml(f, ctx);
            } else if ("2".equals(uid) || "4".equals(uid)) {
                File f = new File(decRoot, "Sms/sms.vmsg");
                if (f.exists()) return restoreSmsVmsg(f, ctx);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-restore] uid=" + uid + " failed", t);
        }
        return 0;
    }

    private static String readTextFile(File f) {
        try {
            byte[] buf = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) break;
                off += n;
            }
            in.close();
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String decodeQuotedPrintable(String s) {
        if (s == null) return null;
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=' && i + 2 < s.length()) {
                try {
                    int v = Integer.parseInt(s.substring(i + 1, i + 3), 16);
                    bos.write(v);
                    i += 2;
                    continue;
                } catch (Throwable ignored) {
                }
            }
            byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            bos.write(b, 0, b.length);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String decodeXmlEntities(String s) {
        if (s == null) return null;
        s = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("&#(\\d+);").matcher(s);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                try {
                    m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(new String(Character.toChars(Integer.parseInt(m.group(1))))));
                } catch (Throwable t) {
                    m.appendReplacement(sb, "");
                }
            }
            m.appendTail(sb);
            return sb.toString();
        } catch (Throwable t) {
            return s;
        }
    }

    private static String sqlEsc(String s) {
        return s == null ? "" : s.replace("'", "''");
    }

    /** Parse vCard 2.1 (contact.vcf) and insert into ContactsProvider (WRITE_CONTACTS granted). */
    private static int restoreContactsVcf(File f, Context ctx) {
        int result = 0;
        try {
            String txt = readTextFile(f).replace("\r\n", "\n").replace("\r", "\n");
            String[] lines = txt.split("\n");
            ArrayList<android.content.ContentProviderOperation> ops = new ArrayList<>();
            int rawIndex = -1;
            int added = 0;
            String fn = null, given = null, family = null;
            ArrayList<String> phones = new ArrayList<>();
            ArrayList<String> emails = new ArrayList<>();
            boolean inCard = false;

            for (int i = 0; i <= lines.length; i++) {
                String raw = i < lines.length ? lines[i] : "END:VCARD";
                String line = raw;
                // join QP soft line breaks
                while (line.endsWith("=") && i + 1 < lines.length) {
                    line = line.substring(0, line.length() - 1) + lines[++i];
                }
                if (line.equals("BEGIN:VCARD")) {
                    inCard = true;
                    fn = null; given = null; family = null;
                    phones = new ArrayList<>();
                    emails = new ArrayList<>();
                    continue;
                }
                if (!inCard) continue;
                if (line.equals("END:VCARD") || i == lines.length) {
                    if (fn != null || given != null || family != null || !phones.isEmpty() || !emails.isEmpty()) {
                        int idx = ops.size();
                        ops.add(android.content.ContentProviderOperation.newInsert(android.provider.ContactsContract.RawContacts.CONTENT_URI)
                                .withValue(android.provider.ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                                .withValue(android.provider.ContactsContract.RawContacts.ACCOUNT_NAME, null)
                                .build());
                        if (fn != null || given != null || family != null) {
                            ops.add(android.content.ContentProviderOperation.newInsert(android.provider.ContactsContract.Data.CONTENT_URI)
                                    .withValueBackReference(android.provider.ContactsContract.Data.RAW_CONTACT_ID, idx)
                                    .withValue(android.provider.ContactsContract.Data.MIMETYPE, android.provider.ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                                    .withValue(android.provider.ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, fn != null ? fn : ((given != null ? given : "") + (family != null ? family : "")))
                                    .withValue(android.provider.ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, given)
                                    .withValue(android.provider.ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME, family)
                                    .build());
                        }
                        for (String ph : phones) {
                            ops.add(android.content.ContentProviderOperation.newInsert(android.provider.ContactsContract.Data.CONTENT_URI)
                                    .withValueBackReference(android.provider.ContactsContract.Data.RAW_CONTACT_ID, idx)
                                    .withValue(android.provider.ContactsContract.Data.MIMETYPE, android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                                    .withValue(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER, ph)
                                    .withValue(android.provider.ContactsContract.CommonDataKinds.Phone.TYPE, android.provider.ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                                    .build());
                        }
                        for (String em : emails) {
                            ops.add(android.content.ContentProviderOperation.newInsert(android.provider.ContactsContract.Data.CONTENT_URI)
                                    .withValueBackReference(android.provider.ContactsContract.Data.RAW_CONTACT_ID, idx)
                                    .withValue(android.provider.ContactsContract.Data.MIMETYPE, android.provider.ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                                    .withValue(android.provider.ContactsContract.CommonDataKinds.Email.ADDRESS, em)
                                    .withValue(android.provider.ContactsContract.CommonDataKinds.Email.TYPE, android.provider.ContactsContract.CommonDataKinds.Email.TYPE_OTHER)
                                    .build());
                        }
                        added++;
                        if (ops.size() >= 60) {
                            ctx.getContentResolver().applyBatch(android.provider.ContactsContract.AUTHORITY, ops);
                            ops = new ArrayList<>();
                        }
                    }
                    inCard = false;
                    continue;
                }
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String keyPart = line.substring(0, colon);
                String val = line.substring(colon + 1);
                String key = keyPart.contains(";") ? keyPart.substring(0, keyPart.indexOf(';')) : keyPart;
                boolean qp = keyPart.toUpperCase().contains("QUOTED-PRINTABLE");
                if ("N".equals(key)) {
                    String[] parts = val.split(";", -1);
                    if (parts.length > 0) family = qp ? decodeQuotedPrintable(parts[0]) : parts[0];
                    if (parts.length > 1) given = qp ? decodeQuotedPrintable(parts[1]) : parts[1];
                } else if ("FN".equals(key)) {
                    fn = qp ? decodeQuotedPrintable(val) : val;
                } else if ("TEL".equals(key)) {
                    if (!val.trim().isEmpty()) phones.add(val.trim());
                } else if ("EMAIL".equals(key)) {
                    if (!val.trim().isEmpty()) emails.add(val.trim());
                }
            }
            if (!ops.isEmpty()) {
                ctx.getContentResolver().applyBatch(android.provider.ContactsContract.AUTHORITY, ops);
            }
            logStatic(Log.INFO, "[plugin-restore] contacts inserted=" + added, null);
            result = added;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-restore] contacts failed", t);
        }
        return result;
    }

    private static boolean runSqlFile(Context ctx, String name, String dbPath, StringBuilder sql) {
        try {
            sql.append("\nCOMMIT;\n");
            File f = new File(ctx.getCacheDir(), name);
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(sql.toString().getBytes(StandardCharsets.UTF_8));
            out.close();
            SuResult r = suExec("sqlite3 " + shQuote(dbPath) + " < " + shQuote(f.getAbsolutePath()) + " 2>&1", 120000L);
            logStatic(r.code == 0 ? Log.INFO : Log.WARN, "[plugin-restore] " + name + " exit=" + r.code + " out=" + r.out, null);
            try { f.delete(); } catch (Throwable ignored) {}
            return r.code == 0;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-restore] sql exec failed " + name, t);
            return false;
        }
    }

    /** Parse callrecord_backup.xml and bulk-insert into calllog.db (calls table) via root sqlite3. */
    private static int restoreCallLogXml(File f, Context ctx) {
        int result = 0;
        try {
            String xml = readTextFile(f);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("<CALL_RECORDS ([^>]*?)/>").matcher(xml);
            StringBuilder sql = new StringBuilder();
            sql.append("BEGIN;\n");
            int count = 0;
            while (m.find()) {
                String attrs = m.group(1);
                String number = attr(attrs, "number");
                String duration = attr(attrs, "duration");
                String type = attr(attrs, "type");
                String date = attr(attrs, "date");
                String name = decodeXmlEntities(attr(attrs, "name"));
                String numbertype = attr(attrs, "numbertype");
                String numberlabel = decodeXmlEntities(attr(attrs, "numberlabel"));
                String countryiso = attr(attrs, "countryiso");
                String isNew = attr(attrs, "new");
                String features = attr(attrs, "features");
                if (number == null || number.isEmpty()) continue;
                if (name != null && name.trim().isEmpty()) name = null;
                sql.append("INSERT INTO calls (number,date,duration,type,name,numbertype,numberlabel,countryiso,new,features,add_for_all_users) VALUES (")
                        .append("'").append(sqlEsc(number)).append("',")
                        .append(numOr(date, 0)).append(",")
                        .append(numOr(duration, 0)).append(",")
                        .append(numOr(type, 1)).append(",")
                        .append(name == null ? "NULL" : "'" + sqlEsc(name) + "'").append(",")
                        .append(numOr(numbertype, 0)).append(",")
                        .append("'" + sqlEsc(numberlabel == null ? "" : numberlabel) + "',")
                        .append("'" + sqlEsc(countryiso == null ? "" : countryiso) + "',")
                        .append(numOr(isNew, 0)).append(",")
                        .append(numOr(features, 0)).append(",1);\n");
                count++;
            }
            if (count == 0) return 0;
            boolean ok = runSqlFile(ctx, "mtm_calllog.sql", "/data/user/0/com.android.providers.contacts/databases/calllog.db", sql);
            logStatic(Log.INFO, "[plugin-restore] calllog inserted=" + count + " ok=" + ok, null);
            result = count;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-restore] calllog failed", t);
        }
        return result;
    }

    /** Parse sms.vmsg (vMessage) and bulk-insert into mmssms.db (canonical_addresses/threads/sms). */
    private static int restoreSmsVmsg(File f, Context ctx) {
        int result = 0;
        try {
            String txt = readTextFile(f).replace("\r\n", "\n").replace("\r", "\n");
            String[] blocks = txt.split("BEGIN:VMSG");
            StringBuilder sql = new StringBuilder();
            sql.append("BEGIN;\n");
            int count = 0;
            for (int bi = 1; bi < blocks.length; bi++) {
                String b = blocks[bi];
                String tel = null, box = null, read = null, body = null;
                long date = 0, dateSent = 0;
                String[] lines = b.split("\n");
                for (String rawLine : lines) {
                    String line = rawLine;
                    if (line.startsWith("TEL:")) {
                        tel = line.substring(4).trim();
                    } else if (line.startsWith("X-BOX:")) {
                        box = line.substring(6).trim();
                    } else if (line.startsWith("X-READ:")) {
                        read = line.substring(7).trim();
                    } else if (line.startsWith("DateOrigin:")) {
                        try { date = Long.parseLong(line.substring(11).trim()); } catch (Throwable ignored) {}
                    } else if (line.startsWith("Date:")) {
                        if (date == 0) {
                            date = parseVmsgDate(line.substring(5).trim());
                        }
                    } else if (line.startsWith("Sent:")) {
                        String sv = line.substring(5).trim();
                        if (!"0".equals(sv)) {
                            try { dateSent = Long.parseLong(sv); } catch (Throwable ignored) {}
                        }
                    } else if (line.startsWith("SubjectENCODING=") || line.startsWith("Subject:")) {
                        int idx = line.indexOf(':', line.startsWith("SubjectENCODING=") ? 20 : 0);
                        if (idx < 0) idx = line.indexOf(':');
                        if (idx >= 0) {
                            body = decodeQuotedPrintable(line.substring(idx + 1));
                        }
                    } else if (line.startsWith("Body:")) {
                        body = decodeQuotedPrintable(line.substring(5));
                    }
                }
                if (tel == null || tel.isEmpty()) continue;
                String addr = sqlEsc(tel);
                int type = "SENDBOX".equalsIgnoreCase(box) ? 2 : 1;
                int readFlag = "READ".equalsIgnoreCase(read) ? 1 : 0;
                sql.append("INSERT INTO canonical_addresses (address,sub_id) SELECT '").append(addr).append("',-1 WHERE NOT EXISTS (SELECT 1 FROM canonical_addresses WHERE address='").append(addr).append("');\n");
                sql.append("INSERT INTO threads (date,message_count,recipient_ids,snippet,snippet_cs,read,archived,type,error,has_attachment,sub_id) ")
                        .append("SELECT 0,0,CAST((SELECT _id FROM canonical_addresses WHERE address='").append(addr).append("' LIMIT 1) AS TEXT),'',0,1,0,0,0,0,-1 ")
                        .append("WHERE NOT EXISTS (SELECT 1 FROM threads WHERE recipient_ids=CAST((SELECT _id FROM canonical_addresses WHERE address='").append(addr).append("' LIMIT 1) AS TEXT));\n");
                sql.append("INSERT INTO sms (thread_id,address,date,date_sent,protocol,read,status,type,reply_path_present,subject,body,service_center,locked,sub_id,seen) VALUES (")
                        .append("(SELECT _id FROM threads WHERE recipient_ids=CAST((SELECT _id FROM canonical_addresses WHERE address='").append(addr).append("' LIMIT 1) AS TEXT) LIMIT 1),")
                        .append("'").append(addr).append("',")
                        .append(date).append(",")
                        .append(dateSent).append(",0,")
                        .append(readFlag).append(",-1,")
                        .append(type).append(",0,NULL,'")
                        .append(sqlEsc(body == null ? "" : body)).append("',NULL,0,-1,1);\n");
                count++;
            }
            if (count == 0) return 0;
            sql.append("UPDATE threads SET date=COALESCE((SELECT MAX(date) FROM sms WHERE thread_id=threads._id),date), ")
                    .append("snippet=COALESCE((SELECT body FROM sms WHERE thread_id=threads._id ORDER BY date DESC LIMIT 1),snippet), ")
                    .append("message_count=(SELECT COUNT(*) FROM sms WHERE thread_id=threads._id AND type!=3), ")
                    .append("read=CASE (SELECT COUNT(*) FROM sms WHERE read=0 AND thread_id=threads._id) WHEN 0 THEN 1 ELSE 0 END;\n");
            boolean ok = runSqlFile(ctx, "mtm_sms.sql", "/data/user_de/0/com.android.providers.telephony/databases/mmssms.db", sql);
            logStatic(Log.INFO, "[plugin-restore] sms inserted=" + count + " ok=" + ok, null);
            result = count;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-restore] sms failed", t);
        }
        return result;
    }

    private static String attr(String attrs, String name) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|\\s)" + java.util.regex.Pattern.quote(name) + "=\"([^\"]*)\"").matcher(attrs);
            return m.find() ? m.group(1) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String numOr(String s, long def) {
        try {
            return String.valueOf(Long.parseLong(s.trim()));
        } catch (Throwable t) {
            return String.valueOf(def);
        }
    }

    private static long parseVmsgDate(String s) {
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy/MM/dd HH:mm:ss", java.util.Locale.US);
            java.util.Date d = f.parse(s);
            return d == null ? 0 : d.getTime();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String getProxyUid(Class<?> brProxyCls, Object self) {
        try {
            Field piF = brProxyCls.getDeclaredField("mPluginInfo");
            piF.setAccessible(true);
            Object pi = piF.get(self);
            if (pi == null) return null;
            return String.valueOf(pi.getClass().getMethod("getUniqueID").invoke(pi));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void fireFakeSuccess(Class<?> brProxyCls, Class<?> piCls, Object self, String uid, int count) {
        fireFakeSuccess(brProxyCls, piCls, self, uid, count, false);
    }

    private static void fireFakeSuccess(Class<?> brProxyCls, Class<?> piCls, Object self, String uid, int count, boolean isPreview) {
        try {
            Object filterChain = brProxyCls.getMethod("getFilterChain").invoke(self);
            Field ctxF = brProxyCls.getDeclaredField("mContext");
            ctxF.setAccessible(true);
            Object ctx = ctxF.get(self);
            Field piF = brProxyCls.getDeclaredField("mPluginInfo");
            piF.setAccessible(true);
            Object pi = piF.get(self);
            if (isPreview) {
                // Normal waitPluginPreview calls wx.p(ux, PluginInfo, Bundle, Context) before
                // wx.B (plugin end); p triggers ac.r which writes mCount/mSize into bc.q items.
                ClassLoader cl = filterChain.getClass().getClassLoader();
                Class<?> uxCls = Class.forName("ux", false, cl);
                Field headF = filterChain.getClass().getField("b");
                Object head = headF.get(filterChain);
                Method pm = filterChain.getClass().getMethod("p", uxCls, piCls, Bundle.class, Context.class);
                Bundle pb = new Bundle();
                pb.putInt("br_result", 1);
                pb.putInt("max_count", count);
                pb.putInt("completed_count", count);
                pb.putLong("preview_data_size", 0L);
                pm.invoke(filterChain, head, pi, pb, ctx);
            }
            Method bm = filterChain.getClass().getMethod("B", Context.class, Bundle.class, piCls);
            Bundle b = new Bundle();
            b.putInt("br_result", 1);
            int cnt = Math.max(0, count);
            b.putInt("max_count", cnt);
            b.putInt("completed_count", cnt);
            bm.invoke(filterChain, ctx, b, pi);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-extra] fireFakeSuccess failed id=" + uid, t);
        }
    }

    private static int countLocalExtra(String uid, ClassLoader loader) {
        try {
            if ("1".equals(uid)) {
                // backuprestore only holds WRITE_CONTACTS (no READ_CONTACTS); read via root sqlite3.
                SuResult r = suExec("sqlite3 /data/user/0/com.android.providers.contacts/databases/contacts2.db \"SELECT COUNT(*) FROM contacts\" 2>/dev/null", 15000L);
                return parseIntSafe(r.out);
            } else if ("2".equals(uid)) {
                SuResult r = suExec("sqlite3 /data/user_de/0/com.android.providers.telephony/databases/mmssms.db \"SELECT COUNT(*) FROM sms\" 2>/dev/null", 15000L);
                return parseIntSafe(r.out);
            } else if ("4".equals(uid)) {
                SuResult r = suExec("sqlite3 /data/user_de/0/com.android.providers.telephony/databases/mmssms.db \"SELECT COUNT(*) FROM pdu\" 2>/dev/null", 15000L);
                return parseIntSafe(r.out);
            } else if ("272".equals(uid)) {
                SuResult r = suExec("sqlite3 /data/user/0/com.android.providers.contacts/databases/calllog.db \"SELECT COUNT(*) FROM calls\" 2>/dev/null", 15000L);
                return parseIntSafe(r.out);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-old] count failed id=" + uid, t);
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s == null ? "" : s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String encodeQP(String s) {
        if (s == null) return "";
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            int v = x & 0xFF;
            if (v >= 32 && v <= 126 && v != '=' && v != '?' && v != '_') {
                sb.append((char) v);
            } else {
                sb.append('=').append(String.format("%02X", v));
            }
        }
        return sb.toString();
    }

    private static String safeLongStr(String s, String defVal) {
        if (s == null) return defVal;
        String t = s.trim();
        if (t.isEmpty()) return defVal;
        try {
            return String.valueOf(Long.parseLong(t));
        } catch (Throwable e) {
            return defVal;
        }
    }

    private static String cleanXmlAttr(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c < 0x20 && c != '\t' && c != '\n' && c != '\r') || c == 0xFFFE || c == 0xFFFF) continue;
            sb.append(c);
        }
        return sb.toString();
    }

    private static String xmlEsc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String hexToUtf8(String hex) {
        try {
            int n = hex.length() / 2;
            byte[] b = new byte[n];
            for (int i = 0; i < n; i++) {
                b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            }
            return new String(b, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    /** Old-phone side: export local Contacts / SMS / CallLog into OPPO backup format under plugin backup dir. */
    private static void deleteFileTree(File f) {
        try {
            if (f == null || !f.exists()) return;
            if (f.isDirectory()) {
                File[] ch = f.listFiles();
                if (ch != null) for (File c : ch) deleteFileTree(c);
            }
            f.delete();
        } catch (Throwable ignored) {}
    }

    private static void writeTextFile(File dir, String name, String text) {
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(new File(dir, name));
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-old] write " + name + " failed", t);
        }
    }

    /** Old-phone backup for plugins 1/2/4/272: write plain OPPO-format files, encrypt with the
     *  session key shared with new phone (hv.d / fv.g("PhoneClone", true), IV fv.j() inside fv.e),
     *  and write the 5-byte "cryto" marker so stock ColorOS new phone decrypts natively. */
    private static int exportLocalExtra(Class<?> brProxyCls, Object self, String uid, ClassLoader loader, Object argObj) {
        try {
            Field piF = brProxyCls.getDeclaredField("mPluginInfo");
            piF.setAccessible(true);
            Object pi = piF.get(self);
            Field ctxF = brProxyCls.getDeclaredField("mContext");
            ctxF.setAccessible(true);
            Context ctx = (Context) ctxF.get(self);
            if (pi == null || ctx == null) return 0;

            String rootPath = null;
            try {
                Field engF = brProxyCls.getDeclaredField("mBREngine");
                engF.setAccessible(true);
                Object eng = engF.get(self);
                Object cfg = eng.getClass().getMethod("getEngineConfig").invoke(eng);
                rootPath = (String) cfg.getClass().getMethod("getBackupRootPath").invoke(cfg);
            } catch (Throwable t) {
                logStatic(Log.WARN, "[plugin-old] getBackupRootPath failed", t);
            }
            if ((rootPath == null || rootPath.isEmpty() || rootPath.startsWith("null")) && argObj instanceof Bundle) {
                String bp = ((Bundle) argObj).getString("path");
                if (bp != null && bp.startsWith("/")) rootPath = new File(bp).getParent();
            }
            if (rootPath == null || rootPath.isEmpty() || rootPath.startsWith("null")) {
                String ts = new java.text.SimpleDateFormat("yyyy-MM-dd-HHmmss", java.util.Locale.US).format(new java.util.Date());
                rootPath = android.os.Environment.getExternalStorageDirectory().getAbsolutePath()
                        + "/Android/data/com.coloros.backuprestore/Backup/PhoneClone/Data/" + ts;
            }
            String folder = "1".equals(uid) ? "Contact" : (("2".equals(uid) || "4".equals(uid)) ? "Sms" : "CallRecord");
            setField(pi, "mRootPath", rootPath);
            setField(pi, "mBackupFolder", folder);

            File targetDir = new File(rootPath, folder);
            if (!targetDir.exists()) targetDir.mkdirs();
            logStatic(Log.INFO, "[plugin-old] backup target dir=" + targetDir.getAbsolutePath() + " exists=" + targetDir.exists(), null);

            // MMS plugin 4 shares Sms folder with SMS plugin 2; no separate MMS file to export.
            if ("4".equals(uid)) return 0;

            File stage = new File(ctx.getCacheDir(), "mtm_stage_" + uid);
            deleteFileTree(stage);
            stage.mkdirs();
            int cnt = 0;
            if ("1".equals(uid)) {
                cnt = exportContactsVcf(stage, ctx);
                writeTextFile(stage, "contactsettings_backup.xml",
                        "BEGIN:CONTACTSETTINGS_DATA\nDATA_ENABLE:false\nsortOrder:1\ndisplayOrder:1\noplus_customize_assisted_dialing_switchtrue\noppo_assisted_dialing_switchtrue\ncustomize_contacts_business_hall_visibilitytrue\ncustomize_contacts_is_business_auto_inquire_supporttrue\n");
                writeTextFile(stage, "speeddial_backup.xml", "<?xml version='1.0' standalone='no' ?><SpeedDial />");
            } else if ("2".equals(uid)) {
                cnt = exportSmsVmsg(stage);
                writeTextFile(stage, "bmx_messages.xml", "<?xml version='1.0' standalone='no' ?><Bmx />");
                writeTextFile(stage, "rcs_messages.xml", "<?xml version='1.0' encoding='UTF-8' standalone='no' ?><RCS />");
            } else if ("272".equals(uid)) {
                cnt = exportCallLogXml(stage);
                writeTextFile(stage, "call_recording_backup.xml",
                        "<?xml version='1.0' encoding='UTF-8' standalone='no' ?><CallRecordingXMLComposer />");
            }

            // Clear previous target files (Java side, keeps dir ownership as app uid)
            File[] oldFiles = targetDir.listFiles();
            if (oldFiles != null) for (File f : oldFiles) deleteFileTree(f);

            Class<?> fvCls = Class.forName("fv", false, loader);
            Method gm = fvCls.getMethod("g", String.class, boolean.class);
            String key = (String) gm.invoke(null, "PhoneClone", Boolean.TRUE);
            Class<?> hvCls = Class.forName("hv", false, loader);
            Method dm = hvCls.getMethod("d", String.class, String.class, String.class);
            boolean encOk = Boolean.TRUE.equals(dm.invoke(null, stage.getAbsolutePath(), targetDir.getAbsolutePath(), key));
            writeTextFile(targetDir, "cryto", "cryto");
            deleteFileTree(stage);

            StringBuilder names = new StringBuilder();
            File[] outF = targetDir.listFiles();
            if (outF != null) for (File f : outF) names.append(f.getName()).append(':').append(f.length()).append(' ');
            logStatic(Log.INFO, "[plugin-old] encrypted export id=" + uid + " count=" + cnt + " keyLen=" + (key == null ? -1 : key.length())
                    + " encOk=" + encOk + " files=[" + names + "] -> " + targetDir.getAbsolutePath(), null);
            return cnt;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-old] export failed id=" + uid, t);
            return 0;
        }
    }

    private static int exportContactsVcf(File dir, Context ctx) {
        try {
            File f = new File(dir, "contact.vcf");
            StringBuilder sb = new StringBuilder();
            java.util.LinkedHashMap<Long, java.util.List<String[]>> map = new java.util.LinkedHashMap<>();
            SuResult qr = suExec("sqlite3 -separator '|' /data/user/0/com.android.providers.contacts/databases/contacts2.db "
                    + "\"SELECT d.raw_contact_id, m.mimetype, hex(d.data1), hex(d.data2), hex(d.data3) "
                    + "FROM data d JOIN mimetypes m ON d.mimetype_id=m._id "
                    + "WHERE d.raw_contact_id IN (SELECT _id FROM raw_contacts WHERE deleted=0) "
                    + "ORDER BY d.raw_contact_id\" 2>/dev/null", 30000L);
            if (qr.out != null) {
                for (String line : qr.out.split("\n")) {
                    if (line.trim().isEmpty()) continue;
                    String[] p = line.split("\\|", -1);
                    if (p.length < 5) continue;
                    long rawId;
                    try { rawId = Long.parseLong(p[0].trim()); } catch (Throwable ex) { continue; }
                    java.util.List<String[]> list = map.get(rawId);
                    if (list == null) {
                        list = new java.util.ArrayList<>();
                        map.put(rawId, list);
                    }
                    String d1 = hexToUtf8(p[2]), d2 = hexToUtf8(p[3]), d3 = hexToUtf8(p[4]);
                    if (d1.isEmpty()) d1 = null;
                    if (d2.isEmpty()) d2 = null;
                    if (d3.isEmpty()) d3 = null;
                    list.add(new String[]{p[1].trim(), d1, d2, d3});
                }
            }
            int added = 0;
            for (java.util.Map.Entry<Long, java.util.List<String[]>> e : map.entrySet()) {
                String fn = null, given = null, family = null;
                java.util.List<String> phones = new java.util.ArrayList<>();
                java.util.List<String> emails = new java.util.ArrayList<>();
                for (String[] row : e.getValue()) {
                    String mime = row[0];
                    if (mime != null && (mime.endsWith("/name") || mime.endsWith("StructuredName"))) {
                        if (row[1] != null) fn = row[1];
                        if (row[2] != null) given = row[2];
                        if (row[3] != null) family = row[3];
                    } else if (mime != null && (mime.endsWith("phone_v2") || mime.endsWith("Phone"))) {
                        if (row[1] != null && !row[1].isEmpty()) phones.add(row[1]);
                    } else if (mime != null && (mime.endsWith("email_v2") || mime.endsWith("Email"))) {
                        if (row[1] != null && !row[1].isEmpty()) emails.add(row[1]);
                    }
                }
                if (fn == null && given == null && family == null && phones.isEmpty() && emails.isEmpty()) continue;
                sb.append("BEGIN:VCARD\r\nVERSION:2.1\r\n");
                sb.append("N;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:")
                        .append(encodeQP(family == null ? "" : family)).append(";")
                        .append(encodeQP(given == null ? "" : given)).append(";;;\r\n");
                sb.append("FN;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:")
                        .append(encodeQP(fn != null ? fn : ((given == null ? "" : given) + (family == null ? "" : family)))).append("\r\n");
                for (String p : phones) sb.append("TEL;CELL:").append(p).append("\r\n");
                for (String em : emails) sb.append("EMAIL:").append(em).append("\r\n");
                sb.append("END:VCARD\r\n");
                added++;
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.close();
            return added;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-old] exportContactsVcf failed", t);
            return 0;
        }
    }

    private static int exportSmsVmsg(File dir) {
        try {
            SuResult r = suExec("sqlite3 -separator '|' /data/user_de/0/com.android.providers.telephony/databases/mmssms.db "
                    + "\"SELECT hex(address),date,date_sent,read,type,hex(body) FROM sms ORDER BY date DESC\" 2>/dev/null", 30000L);
            if (r.out == null || r.out.isEmpty()) return 0;
            StringBuilder sb = new StringBuilder();
            int count = 0;
            for (String line : r.out.split("\n")) {
                if (line.trim().isEmpty()) continue;
                String[] p = line.split("\\|", -1);
                if (p.length < 6) continue;
                String addr = hexToUtf8(p[0]);
                long date = parseLongSafe(p[1]);
                long dateSent = parseLongSafe(p[2]);
                int read = parseIntSafe(p[3]);
                int type = parseIntSafe(p[4]);
                String body = hexToUtf8(p[5]);
                boolean sentBox = type == 2;
                sb.append("BEGIN:VMSG\r\nVERSION:1.1\r\nBEGIN:VCARD\r\nTEL:").append(addr).append("\r\nEND:VCARD\r\n");
                sb.append("BEGIN:VBODY\r\nX-BOX:").append(sentBox ? "SENDBOX" : "INBOX").append("\r\n");
                sb.append("X-READ:").append(read == 1 ? "READ" : "UNREAD").append("\r\nX-SEEN:1\r\nBlockType:0\r\nMessageType:0\r\nX-SIMID:-2\r\nX-LOCKED:UNLOCKED\r\nX-TYPE:SMS\r\n");
                sb.append("Sent:").append(sentBox ? (dateSent > 0 ? dateSent : date) : 0).append("\r\n");
                sb.append("Date:").append(formatDate(date)).append("\r\n");
                sb.append("DateOrigin:").append(date).append("\r\n");
                sb.append("SubjectENCODING=QUOTED-PRINTABLE;CHARSET=UTF-8:").append(encodeQP(body)).append("\r\n");
                sb.append("END:VBODY\r\nEND:VMSG\r\n");
                count++;
            }
            java.io.FileOutputStream out = new java.io.FileOutputStream(new File(dir, "sms.vmsg"));
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.close();
            return count;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-old] exportSmsVmsg failed", t);
            return 0;
        }
    }

    private static int exportCallLogXml(File dir) {
        try {
            SuResult r = suExec("sqlite3 -separator '|' /data/user/0/com.android.providers.contacts/databases/calllog.db "
                    + "\"SELECT hex(number),duration,type,date,hex(name),numbertype,hex(numberlabel),hex(countryiso),new,features FROM calls ORDER BY date DESC\" 2>/dev/null", 30000L);
            if (r.out == null || r.out.isEmpty()) return 0;
            StringBuilder sb = new StringBuilder("<?xml version='1.0' standalone='no' ?><CallLog>");
            int count = 0;
            for (String line : r.out.split("\n")) {
                if (line.trim().isEmpty()) continue;
                String[] p = line.split("\\|", -1);
                if (p.length < 10) continue;
                String num = cleanXmlAttr(hexToUtf8(p[0]));
                String dur = safeLongStr(p[1], "0");
                String tp = safeLongStr(p[2], "1");
                String dt = safeLongStr(p[3], "0");
                String nm = cleanXmlAttr(hexToUtf8(p[4]));
                if (nm.isEmpty()) nm = " ";
                String ntRaw = safeLongStr(p[5], "0");
                String nt = "2".equals(ntRaw) ? "2" : "0";
                String nl = cleanXmlAttr(hexToUtf8(p[6]));
                if (nl.isEmpty()) nl = " ";
                String nw = "1".equals(safeLongStr(p[8], "0")) ? "1" : "0";
                String ft = safeLongStr(p[9], "0");
                String ciso = cleanXmlAttr(hexToUtf8(p[7]));
                if (ciso.isEmpty()) ciso = "CN";
                sb.append("<CALL_RECORDS _id=\"").append(count + 1)
                        .append("\" number=\"").append(num)
                        .append("\" duration=\"").append(dur)
                        .append("\" type=\"").append(tp)
                        .append("\" date=\"").append(dt)
                        .append("\" name=\"").append(xmlEsc(nm))
                        .append("\" numbertype=\"").append(nt)
                        .append("\" numberlabel=\"").append(xmlEsc(nl))
                        .append("\" ring_time=\"0\" new=\"").append(nw)
                        .append("\" features=\"").append(ft)
                        .append("\" virtual_call_type=\"0\" countryiso=\"").append(xmlEsc(ciso))
                        .append("\" />");
                count++;
            }
            sb.append("</CallLog>");
            java.io.FileOutputStream out = new java.io.FileOutputStream(new File(dir, "callrecord_backup.xml"));
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.close();
            return count;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-old] exportCallLogXml failed", t);
            return 0;
        }
    }

    private static long parseLongSafe(String s) {
        try {
            return Long.parseLong(s == null ? "" : s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String formatDate(long ms) {
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy/MM/dd HH:mm:ss", java.util.Locale.US);
            return f.format(new java.util.Date(ms));
        } catch (Throwable t) {
            return "1970/01/01 00:00:00";
        }
    }

    private static boolean isExtraPluginId(String id) {
        return "1".equals(id) || "2".equals(id) || "4".equals(id) || "272".equals(id);
    }

    private static String[] extraDirsForId(String id) {
        if ("1".equals(id)) return new String[]{"Contact"};
        if ("2".equals(id) || "4".equals(id)) return new String[]{"Sms"};
        if ("272".equals(id)) return new String[]{"CallRecord"};
        return new String[0];
    }

    private static Object buildFakePlugin(Class<?> pluginInfoCls, String uniqueId) {
        try {
            Object pi = pluginInfoCls.getDeclaredConstructor().newInstance();
            setField(pi, "mUniqueID", uniqueId);
            setField(pi, "mClassName", "com.oplus.phoneclone.plugin.extra.ExtraPluginService" + uniqueId);
            setField(pi, "mPackageName", "com.coloros.backuprestore");
            setField(pi, "mParentID", "0");
            setField(pi, "mIsOfficialOSSupport", Boolean.TRUE);
            setField(pi, "mIsVendorSupport", Boolean.TRUE);
            setField(pi, "mIsThirdSupport", Boolean.TRUE);
            setField(pi, "mVersion", Integer.valueOf(1));
            setField(pi, "mSupportSourceFlag", Integer.valueOf(15));
            setField(pi, "mAction", "com.oplus.br.service");
            // BRPluginProxy.<init> calls getServiceTimeout() which does mServiceTimeout.longValue()
            // Keep it short: the fake plugin has no real service, so let bind fail fast.
            setField(pi, "mServiceTimeout", Long.valueOf(5000L));
            setField(pi, "mServicePriority", Integer.valueOf(0));
            Bundle md = new Bundle();
            // PluginInfo.setMetaData() re-reads mUniqueID via bundle.getInt("uniqueID") AFTER
            // bc.b() calls setUniqueID(), so this must be an Integer (String would read back 0).
            md.putInt("uniqueID", Integer.parseInt(uniqueId));
            String nm, folder;
            if ("1".equals(uniqueId)) { nm = "\u8054\u7cfb\u4eba"; folder = "Contact"; }
            else if ("2".equals(uniqueId) || "4".equals(uniqueId)) { nm = "\u77ed\u4fe1"; folder = "Sms"; }
            else { nm = "\u901a\u8bdd\u8bb0\u5f55"; folder = "CallRecord"; }
            md.putString("backup_name_resId", nm);
            md.putString("backup_icon_resId", "ic_phone_clone_report");
            md.putString("backupFolder", folder);
            md.putInt("version", 1);
            md.putBoolean("isColorOSSupport", true);
            md.putBoolean("isOplusOSSupport", true);
            md.putBoolean("isThirdSupport", true);
            setField(pi, "mMetaData", md);
            setField(pi, "mBackupFolder", folder);
            // Old-phone PhoneCloneLoadDataEngine.filterBackupPlugin keeps only isIncluded() plugins
            setField(pi, "mIncluded", Boolean.TRUE);
            return pi;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[plugin-extra] buildFakePlugin failed id=" + uniqueId, t);
            return null;
        }
    }

    private static void setField(Object obj, String name, Object value) {
        try {
            Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(obj, value);
        } catch (Throwable ignored) {
        }
    }

    /** Hooks one method with a pure replacement body (never calls chain.proceed()). */
    private void hookReplacement(Class<?> cls, String id, XposedInterface.Hooker hooker,
                                 String methodName, Class<?>... paramTypes) {
        try {
            Method m = cls.getDeclaredMethod(methodName, paramTypes);
            if (m == null) {
                xlog(Log.WARN, "shim method not found for id=" + id, null);
                return;
            }
            hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:" + id)
                    .intercept(hooker);
            xlog(Log.INFO, "installed ColorOS compat shim [" + id + "]: " + m.getDeclaringClass().getName() + "#" + m.getName(), null);
        } catch (Throwable t) {
            xlog(Log.WARN, "failed to install ColorOS compat shim [" + id + "]", t);
        }
    }

    // ---------------- Root execution helpers (APK install + app-data restore) ----------------

    private static final class SuResult {
        int code;
        String out;
    }

    private static String shQuote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** Persistent root shell: avoids ~100-200ms su spawn per file/copy/mkdir. */
    private static final class RootShell {
        private Process proc;
        private BufferedWriter in;
        private final LinkedBlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private int seq;

        private boolean ensureStarted() {
            if (proc != null) {
                try {
                    if (proc.isAlive()) return true;
                } catch (Throwable ignored) {
                }
            }
            destroy();
            try {
                // -M (--mount-master): run in the GLOBAL mount namespace. The target app
                // process (backuprestore) is injected by LSPosed/Zygisk and has its own mount
                // namespace; writes done in that namespace are invisible to other apps (e.g.
                // the restored app itself saw an empty data dir and recreated it).
                proc = new ProcessBuilder("su", "-M").redirectErrorStream(true).start();
                in = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
                final Process p = proc;
                final LinkedBlockingQueue<String> q = lines;
                Thread reader = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            q.offer(line);
                        }
                    } catch (Throwable ignored) {
                    }
                }, "mtm-rootshell-reader");
                reader.setDaemon(true);
                reader.start();
                return true;
            } catch (Throwable t) {
                logStatic(Log.WARN, "[root-shell] start failed: " + t, null);
                proc = null;
                in = null;
                return false;
            }
        }

        synchronized SuResult exec(String cmd, long timeoutMs) {
            SuResult r = new SuResult();
            if (!ensureStarted()) {
                r.code = -1;
                r.out = "SHELL_START_FAILED";
                return r;
            }
            int id = ++seq;
            String marker = "__MTM_DONE_" + id + "__";
            try {
                lines.clear();
                in.write(cmd);
                in.write("\necho " + marker + "$?\n");
                in.flush();
                long deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
                StringBuilder sb = new StringBuilder();
                while (true) {
                    long remain = deadline - android.os.SystemClock.elapsedRealtime();
                    if (remain <= 0) {
                        destroy();
                        r.code = -2;
                        r.out = "TIMEOUT after " + timeoutMs + "ms; out=" + sb;
                        return r;
                    }
                    String line = lines.poll(remain, TimeUnit.MILLISECONDS);
                    if (line == null) continue;
                    if (line.startsWith(marker)) {
                        String codeStr = line.substring(marker.length()).trim();
                        try {
                            r.code = Integer.parseInt(codeStr);
                        } catch (Throwable t) {
                            r.code = -1;
                        }
                        r.out = sb.toString().trim();
                        return r;
                    }
                    synchronized (sb) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(line);
                    }
                }
            } catch (Throwable t) {
                destroy();
                r.code = -1;
                r.out = "EXEC_ERR " + t;
                return r;
            }
        }

        synchronized void destroy() {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
            try {
                if (proc != null) proc.destroyForcibly();
            } catch (Throwable ignored) {
            }
            proc = null;
            in = null;
            lines.clear();
        }
    }

    private static final RootShell ROOT_SHELL = new RootShell();
    private static final Set<String> MKDIR_DONE = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    /** App data dirs we have restored; delete hooks must never wipe them. */
    private static final Set<String> RESTORED_DIRS = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static boolean isProtectedRestoredDir(String path) {
        if (path == null || path.isEmpty()) return false;
        for (String d : RESTORED_DIRS) {
            if (path.equals(d) || path.startsWith(d + "/")) return true;
        }
        return false;
    }

    /** Short caller chain (top 6 non-module frames) for tracing who called a delete. */
    private static String shortStack() {
        try {
            StackTraceElement[] st = Thread.currentThread().getStackTrace();
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (StackTraceElement e : st) {
                String cn = e.getClassName();
                if (cn.startsWith("io.github.luoyangshovel.migratetome.") || cn.startsWith("java.lang.Thread")
                        || cn.startsWith("io.github.libxposed") || cn.startsWith("android.os.Handler")) {
                    continue;
                }
                if (sb.length() > 0) sb.append(" <- ");
                sb.append(cn).append('#').append(e.getMethodName()).append(':').append(e.getLineNumber());
                if (++n >= 6) break;
            }
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static SuResult suExec(String cmd, long timeoutMs) {
        SuResult r = ROOT_SHELL.exec(cmd, timeoutMs);
        if (r.code == -1 && "SHELL_START_FAILED".equals(r.out)) {
            return suExecOneShot(cmd, timeoutMs);
        }
        return r;
    }

    private static SuResult suExecOneShot(String cmd, long timeoutMs) {
        SuResult r = new SuResult();
        r.code = -1;
        r.out = "";
        Process p = null;
        final StringBuilder sb = new StringBuilder();
        try {
            p = Runtime.getRuntime().exec(new String[]{"su", "-M", "-c", cmd});
            final Process proc = p;
            Thread outReader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (sb) {
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(line);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "mtm-su-out");
            outReader.setDaemon(true);
            outReader.start();
            Thread errReader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (sb) {
                            if (sb.length() > 0) sb.append('\n');
                            sb.append(line);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }, "mtm-su-err");
            errReader.setDaemon(true);
            errReader.start();
            try (OutputStream os = p.getOutputStream()) {
                os.write("exit\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Throwable ignored) {
            }
            boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                r.code = -2;
                r.out = "TIMEOUT after " + timeoutMs + "ms; out=" + sb;
                return r;
            }
            outReader.join(300);
            errReader.join(300);
            r.code = p.exitValue();
            r.out = sb.toString().trim();
            return r;
        } catch (Throwable t) {
            r.code = -1;
            r.out = "EXEC_ERR " + t;
            return r;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean rootInstallApks(ClassLoader loader, List<File> files, String pkgName, Object cb, int mode) {
        long start = android.os.SystemClock.elapsedRealtime();
        List<File> valid = new ArrayList<>();
        long totalSize = 0L;
        for (File f : files) {
            if (f != null && f.exists()) {
                valid.add(f);
                totalSize += f.length();
            }
        }
        if (valid.isEmpty()) {
            logStatic(Log.WARN, "[root-install] no existing apk files for pkg=" + pkgName, null);
            notifyInstallFail(loader, cb, pkgName, -1, "no apk file");
            return false;
        }
        // system_server cannot read /storage/emulated/0/Android/data/<other-pkg>/... (sdcardfs AVC denial).
        // Copy APK(s) as root to /data/local/tmp (readable by system_server) before pm install.
        String tmpDir = "/data/local/tmp/mtm_install_" + android.os.SystemClock.elapsedRealtime();
        List<String> tmpPaths = new ArrayList<>();
        StringBuilder copyCmd = new StringBuilder("mkdir -p " + shQuote(tmpDir));
        for (int i = 0; i < valid.size(); i++) {
            File f = valid.get(i);
            String dst = tmpDir + "/" + i + "_" + f.getName();
            copyCmd.append(" && cp -f ").append(shQuote(f.getAbsolutePath())).append(' ').append(shQuote(dst));
            tmpPaths.add(dst);
        }
        copyCmd.append(" && chmod 644 ").append(shQuote(tmpDir)).append("/* && restorecon -R ").append(shQuote(tmpDir)).append(" >/dev/null 2>&1 || true");
        SuResult cpRes = suExec(copyCmd.toString(), 60000L);
        if (cpRes.code != 0) {
            logStatic(Log.WARN, "[root-install] copy apk to tmp failed exit=" + cpRes.code + " out=" + cpRes.out, null);
            notifyInstallFail(loader, cb, pkgName, cpRes.code, cpRes.out);
            return false;
        }
        StringBuilder cmd = new StringBuilder();
        SuResult r;
        if (tmpPaths.size() == 1) {
            cmd.append("pm install -r -d --user 0 ").append(shQuote(tmpPaths.get(0)));
            logStatic(Log.INFO, "[root-install] " + cmd, null);
            r = suExec(cmd.toString(), 180000L);
        } else {
            // pm has no install-multiple on Android 16: use install-create/write/commit session.
            StringBuilder createCmd = new StringBuilder("pm install-create -r -d --user 0 -S ").append(totalSize);
            logStatic(Log.INFO, "[root-install] " + createCmd, null);
            SuResult createRes = suExec(createCmd.toString(), 60000L);
            String sid = null;
            if (createRes.out != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[(\\d+)\\]").matcher(createRes.out);
                if (m.find()) sid = m.group(1);
            }
            if (sid == null) {
                logStatic(Log.WARN, "[root-install] install-create failed exit=" + createRes.code + " out=" + createRes.out, null);
                r = createRes;
            } else {
                boolean writeOk = true;
                SuResult last = createRes;
                for (int i = 0; i < tmpPaths.size(); i++) {
                    String wp = tmpPaths.get(i);
                    String wcmd = "pm install-write -S " + new File(wp).length() + " " + sid + " split" + i + " " + shQuote(wp);
                    logStatic(Log.INFO, "[root-install] " + wcmd, null);
                    last = suExec(wcmd, 120000L);
                    if (last.code != 0) {
                        writeOk = false;
                        break;
                    }
                }
                if (writeOk) {
                    String commitCmd = "pm install-commit " + sid;
                    logStatic(Log.INFO, "[root-install] " + commitCmd, null);
                    r = suExec(commitCmd, 180000L);
                } else {
                    suExec("pm install-abandon " + sid, 15000L);
                    r = last;
                }
            }
        }
        try {
            suExec("rm -rf " + shQuote(tmpDir), 15000L);
        } catch (Throwable ignored) {
        }
        long elapsed = android.os.SystemClock.elapsedRealtime() - start;
        String lower = r.out == null ? "" : r.out.toLowerCase();
        boolean ok = r.code == 0 && (lower.contains("success") || lower.contains("installed"));
        logStatic(ok ? Log.INFO : Log.WARN, "[root-install] pkg=" + pkgName + " files=" + valid.size()
                + " exit=" + r.code + " ok=" + ok + " out=" + r.out, null);
        if (ok) {
            notifyInstallSuccess(loader, cb, pkgName, totalSize, elapsed, mode);
        } else {
            notifyInstallFail(loader, cb, pkgName, r.code, r.out);
        }
        return ok;
    }

    private static void rootMediaScanAll() {
        try {
            SuResult r = suExec("content call --uri content://media --method scan_volume --arg external_primary", 120000L);
            logStatic(Log.INFO, "[root-media] scan_volume external_primary exit=" + r.code + " out=" + r.out, null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[root-media] scan_volume failed", t);
        }
    }

    private static void notifyInstallSuccess(ClassLoader loader, Object cb, String pkgName, long size, long elapsed, int mode) {
        if (cb == null) return;
        try {
            Class<?> s6Cls = Class.forName("s6", false, loader);
            Constructor<?> ctor = null;
            for (Constructor<?> c : s6Cls.getDeclaredConstructors()) {
                if (c.getParameterCount() == 5) {
                    ctor = c;
                    break;
                }
            }
            if (ctor == null) {
                logStatic(Log.WARN, "[root-install] s6 5-arg constructor not found", null);
                return;
            }
            Class<?>[] pt = ctor.getParameterTypes();
            Object[] args = new Object[5];
            args[0] = pkgName;
            args[1] = pt[1] == boolean.class ? Boolean.FALSE : (pt[1] == int.class ? Integer.valueOf(0) : null);
            args[2] = Long.valueOf(size);
            args[3] = Long.valueOf(elapsed);
            args[4] = Integer.valueOf(mode);
            ctor.setAccessible(true);
            Object s6 = ctor.newInstance(args);
            Class<?> r6Cls = Class.forName("r6", false, loader);
            r6Cls.getMethod("onPackageInstallSuccess", s6Cls).invoke(cb, s6);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[root-install] notifyInstallSuccess failed", unwrap(t));
        }
    }

    private static void notifyInstallFail(ClassLoader loader, Object cb, String pkgName, int code, String msg) {
        if (cb == null) return;
        try {
            Class<?> r6Cls = Class.forName("r6", false, loader);
            r6Cls.getMethod("onPackageInstallFail", String.class, int.class, String.class)
                    .invoke(cb, pkgName, Integer.valueOf(code), msg == null ? "" : msg);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[root-install] notifyInstallFail failed", unwrap(t));
        }
    }

    private static boolean rootUninstallPackage(String pkg) {
        SuResult r = suExec("pm uninstall --user 0 " + shQuote(pkg), 60000L);
        String lower = r.out == null ? "" : r.out.toLowerCase();
        boolean ok = r.code == 0 && lower.contains("success");
        logStatic(ok ? Log.INFO : Log.WARN, "[root-install] uninstall " + pkg + " exit=" + r.code + " ok=" + ok + " out=" + r.out, null);
        return ok;
    }

    private static final AtomicBoolean GRANT_RUNNING = new AtomicBoolean(false);

    /** Entry point run on a background thread at startup for all four clone apps (main process). */
    private static void grantTargetPrivileges() {
        if (!GRANT_RUNNING.compareAndSet(false, true)) return;
        try {
            String pkg = sActivePkg;
            // Wait briefly for Application context so manifest requestedPermissions can be enumerated.
            for (int i = 0; i < 20 && appContext == null; i++) {
                try { Thread.sleep(100L); } catch (InterruptedException ignored) { }
            }
            for (int pass = 1; pass <= 2; pass++) {
                grantTargetPrivilegesOnce(pkg, pass);
                if (pass == 1) {
                    try { Thread.sleep(3000L); } catch (InterruptedException ignored) { }
                }
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[root-grant] failed", t);
        } finally {
            GRANT_RUNNING.set(false);
        }
    }

    private static void grantTargetPrivilegesOnce(String pkg, int pass) {
        try {
            Context ctx = appContext;
            PackageManager pm = ctx != null ? ctx.getPackageManager() : null;
            Set<String> permSet = new java.util.LinkedHashSet<>();
            String[] baseline = {
                    "android.permission.READ_CONTACTS", "android.permission.WRITE_CONTACTS",
                    "android.permission.READ_SMS", "android.permission.RECEIVE_SMS", "android.permission.SEND_SMS",
                    "android.permission.READ_CALL_LOG", "android.permission.WRITE_CALL_LOG",
                    "android.permission.CALL_PHONE",
                    "android.permission.READ_CALENDAR", "android.permission.WRITE_CALENDAR",
                    "android.permission.READ_PHONE_STATE", "android.permission.READ_PHONE_NUMBERS",
                    "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION",
                    "android.permission.ACCESS_BACKGROUND_LOCATION", "android.permission.ACCESS_MEDIA_LOCATION",
                    "android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE",
                    "android.permission.MANAGE_EXTERNAL_STORAGE",
                    "android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO",
                    "android.permission.READ_MEDIA_AUDIO", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
                    "android.permission.POST_NOTIFICATIONS",
                    "android.permission.GET_ACCOUNTS", "android.permission.READ_PROFILE",
                    "android.permission.WRITE_PROFILE",
                    "android.permission.CAMERA", "android.permission.RECORD_AUDIO",
                    "android.permission.NEARBY_WIFI_DEVICES",
                    "android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_ADVERTISE",
                    "android.permission.BLUETOOTH_CONNECT", "android.permission.ACCESS_FINE_LOCATION",
                    "android.permission.SYSTEM_ALERT_WINDOW", "android.permission.WRITE_SETTINGS",
                    "android.permission.REQUEST_INSTALL_PACKAGES", "android.permission.PACKAGE_USAGE_STATS",
                    "android.permission.QUERY_ALL_PACKAGES", "android.permission.REQUEST_DELETE_PACKAGES"
            };
            permSet.addAll(java.util.Arrays.asList(baseline));
            // Enumerate ALL permissions declared in the target manifest (normal/install perms are already
            // granted and filtered out below; runtime/special ones get root-granted silently).
            if (pm != null) {
                try {
                    PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS);
                    if (pi.requestedPermissions != null) {
                        for (String p : pi.requestedPermissions) {
                            if (p != null && p.startsWith("android.permission.")) permSet.add(p);
                        }
                    }
                } catch (Throwable t) {
                    logStatic(Log.WARN, "[root-grant] enumerate requestedPermissions failed: " + t, null);
                }
            }

            List<String> toGrant = new ArrayList<>();
            for (String p : permSet) {
                if (pm != null) {
                    try {
                        if (pm.checkPermission(p, pkg) == PackageManager.PERMISSION_GRANTED) continue;
                    } catch (Throwable ignored) {
                    }
                }
                toGrant.add(p);
            }

            // AppOps special access + permission appops (idempotent; unknown ops ignored via 2>/dev/null).
            // IMPORTANT: only SET ops that are not already allowed. `appops set <pkg> REQUEST_INSTALL_PACKAGES ...`
            // makes ActivityManager kill the target process ("REQUEST_INSTALL_PACKAGES changed.") even when the
            // value is unchanged; running it on every launch caused an endless restart/flash loop.
            String[] appOps = {
                    "MANAGE_EXTERNAL_STORAGE", "WRITE_SETTINGS", "GET_USAGE_STATS", "SYSTEM_ALERT_WINDOW",
                    "REQUEST_INSTALL_PACKAGES", "ACCESS_NOTIFICATION_POLICY",
                    "WRITE_SMS", "SEND_SMS", "RECEIVE_SMS", "READ_SMS", "WRITE_CALL_LOG", "READ_CALL_LOG",
                    "CAMERA", "RECORD_AUDIO", "COARSE_LOCATION", "FINE_LOCATION",
                    "READ_CONTACTS", "WRITE_CONTACTS", "READ_CALENDAR", "WRITE_CALENDAR",
                    "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO",
                    "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "START_FOREGROUND"
            };
            List<String> appOpsToSet = new ArrayList<>();
            List<String> appOpsAlreadyAllowed = new ArrayList<>();
            for (String op : appOps) {
                if (isOwnAppOpAllowed(op)) {
                    appOpsAlreadyAllowed.add(op);
                } else {
                    appOpsToSet.add(op);
                }
            }

            // Build parallel shell groups (3 pm-grant workers + 2 appops workers) so hundreds of
            // `pm`/`appops` invocations finish in a couple of seconds instead of serializing.
            StringBuilder script = new StringBuilder();
            List<String> allCmds = new ArrayList<>();
            for (String p : toGrant) {
                allCmds.add("pm grant " + pkg + " " + p + " >/dev/null 2>&1");
            }
            for (String op : appOpsToSet) {
                allCmds.add("appops set " + pkg + " " + op + " allow >/dev/null 2>&1");
            }
            int workers = 5;
            StringBuilder[] groups = new StringBuilder[workers];
            for (int i = 0; i < workers; i++) groups[i] = new StringBuilder();
            for (int i = 0; i < allCmds.size(); i++) {
                StringBuilder g = groups[i % workers];
                g.append(allCmds.get(i)).append("; ");
            }
            for (StringBuilder g : groups) {
                if (g.length() > 0) script.append("( ").append(g).append(") & ");
            }
            script.append("wait; ");

            // Battery / standby / background network exemptions (kept from previous proven logic).
            script.append("dumpsys deviceidle whitelist +").append(pkg).append(" >/dev/null 2>&1; ");
            script.append("am set-standby-bucket ").append(pkg).append(" active >/dev/null 2>&1; ");
            script.append("if [ \"$(settings get global restricted_networking_mode)\" = \"1\" ]; then "
                    + "U=$(cmd package list packages -U ").append(pkg).append(" 2>/dev/null | head -1 | sed 's/.*uid://'); "
                    + "case \"$U\" in ''|*[!0-9]*) ;; *) "
                    + "CUR=$(settings get global uids_allowed_on_restricted_networks); "
                    + "case \";$CUR;\" in *\";$U;\"*) ;; *) "
                    + "NV=\"\"; case \"$CUR\" in ''|null) NV=\"$U\" ;; *) "
                    + "CLEAN=$(echo \"$CUR\" | tr -d ';'); "
                    + "case \"$CLEAN\" in ''|*[!0-9]*) NV=\"\" ;; *) NV=\"$CUR;$U\" ;; esac ;; esac; "
                    + "if [ -n \"$NV\" ]; then settings put global uids_allowed_on_restricted_networks \"$NV\" 2>/dev/null; fi ;; esac ;; esac; fi; ");
            script.append("appops get ").append(pkg).append(" MANAGE_EXTERNAL_STORAGE 2>/dev/null; echo MTM_GRANT_DONE");

            // One-shot root call: never hold the shared persistent ROOT_SHELL lock while granting.
            SuResult r = suExecOneShot(script.toString(), 90000L);
            logStatic(Log.INFO, "[root-grant] pkg=" + pkg + " pass=" + pass + " pendingPermsTried=" + toGrant.size()
                    + " declared=" + permSet.size() + " appOpsSet=" + appOpsToSet + " appOpsAlreadyAllowed="
                    + appOpsAlreadyAllowed.size() + " exit=" + r.code
                    + " out=" + (r.out == null ? "" : r.out.trim()), null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[root-grant] pass failed", t);
        }
    }

    /**
     * In-process AppOps check for the current (target) app's own uid. Never mutates state.
     * Used to avoid re-running `appops set <pkg> REQUEST_INSTALL_PACKAGES allow`, which makes
     * ActivityManager kill this very process even when the mode is already "allow".
     */
    private static boolean isOwnAppOpAllowed(String opName) {
        try {
            Context ctx = appContext;
            if (ctx == null || opName == null) return false;
            AppOpsManager aom = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) return false;
            int uid = android.os.Process.myUid();
            String lower = opName.toLowerCase(java.util.Locale.ROOT);
            java.util.List<String> candidates = new java.util.ArrayList<>();
            candidates.add("android:" + lower);
            // Legacy appops naming differences (e.g. ACCESS_NOTIFICATION_POLICY maps to access_notifications).
            if ("ACCESS_NOTIFICATION_POLICY".equals(opName)) {
                candidates.add("android:access_notifications");
                candidates.add("ACCESS_NOTIFICATIONS");
            }
            candidates.add(opName);
            candidates.add(lower);
            for (String c : candidates) {
                try {
                    if (aom.checkOpNoThrow(c, uid, sActivePkg) == AppOpsManager.MODE_ALLOWED) return true;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static PackageInfo parseApkArchiveInfo(Class<?> ppCls, Object self) {
        try {
            String path = null;
            try {
                Field f = ppCls.getDeclaredField("a");
                f.setAccessible(true);
                Object v = f.get(self);
                if (v instanceof String) path = (String) v;
            } catch (Throwable ignored) {
            }
            if (path == null || path.isEmpty()) return null;
            Context ctx = appContext;
            if (ctx == null) return null;
            return ctx.getPackageManager().getPackageArchiveInfo(path, 0);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[root-install] parseApkArchiveInfo failed: " + t, null);
            return null;
        }
    }

    private static boolean rootCopyFile(String src, String dst) {
        if (src == null || dst == null || src.isEmpty() || dst.isEmpty()) return false;
        File dstFile = new File(dst);
        File parent = dstFile.getParentFile();
        String parentPath = parent != null ? parent.getAbsolutePath() : "";
        String cmd = (parentPath.isEmpty() ? "" : "mkdir -p " + shQuote(parentPath) + " && ")
                + "cp -a " + shQuote(src) + " " + shQuote(dst);
        SuResult r = suExec(cmd, 300000L);
        boolean ok = r.code == 0 && new File(dst).exists();
        if (!ok) {
            logStatic(Log.WARN, "[root-file] cp failed src=" + src + " dst=" + dst + " exit=" + r.code + " out=" + r.out, null);
        }
        return ok;
    }

    private static boolean rootMkdirs(String path) {
        if (path == null || path.isEmpty()) return false;
        if (MKDIR_DONE.contains(path)) return true;
        SuResult r = suExec("mkdir -p " + shQuote(path), 30000L);
        if (r.code == 0) {
            MKDIR_DONE.add(path);
            return true;
        }
        return false;
    }

    private static boolean rootSettingsPut(String namespace, String key, String value) {
        SuResult r = suExec("settings --user 0 put " + shQuote(namespace) + " " + shQuote(key) + " " + shQuote(value), 30000L);
        return r.code == 0;
    }

    private static int rootUntar(String tarPath, String dstDir, String[] excludes) {
        StringBuilder cmd = new StringBuilder();
        cmd.append("mkdir -p ").append(shQuote(dstDir)).append(" && tar -xf ").append(shQuote(tarPath))
                .append(" -C ").append(shQuote(dstDir));
        if (excludes != null) {
            for (String e : excludes) {
                if (e != null && !e.isEmpty()) {
                    cmd.append(" --exclude=").append(shQuote(e));
                }
            }
        }
        SuResult r = suExec(cmd.toString(), 180000L);
        logStatic(r.code == 0 ? Log.INFO : Log.WARN, "[root-appdata] untar tar=" + tarPath + " dst=" + dstDir
                + " exit=" + r.code + " out=" + r.out, null);
        return r.code == 0 ? 0 : -1;
    }

    private static int rootRestoreAppData(String src, String dst, boolean force) {
        String pkg = new File(dst).getName();
        final String snapshot = "/data/local/tmp/mtm_appdata_" + pkg + ".tar";
        // Copy into the EXISTING dst directory (keep its inode, drop its old contents,
        // preserve the `lib` symlink). Replacing the directory inode (mv) can be undone
        // by installd/other cleanup; a copy-in + post-restore watchdog is verifiable.
        String script = "set -e; "
                + "dst=" + shQuote(dst) + "; src=" + shQuote(src) + "; pkg=" + shQuote(pkg) + "; snap=" + shQuote(snapshot) + "; "
                + "if [ ! -d \"$src\" ]; then echo NO_SRC; exit 2; fi; "
                + "uid=$(stat -c %u \"$dst\" 2>/dev/null || true); "
                + "if [ -z \"$uid\" ]; then uid=$(pm list packages -U \"$pkg\" 2>/dev/null | sed -n 's/.*uid:\\([0-9]*\\).*/\\1/p' | head -1); fi; "
                + "[ -z \"$uid\" ] && uid=0; "
                + "srcCount=$(find \"$src\" -type f 2>/dev/null | wc -l); "
                + "inodeBefore=$(stat -c %i \"$dst\" 2>/dev/null || echo 0); "
                + "mkdir -p \"$dst\"; "
                + "for f in \"$dst\"/* \"$dst\"/.[!.]* \"$dst\"/..?*; do "
                + "[ -e \"$f\" ] || [ -L \"$f\" ] || continue; "
                + "if [ -L \"$f\" ] && [ \"$(basename \"$f\")\" = \"lib\" ]; then continue; fi; "
                + "rm -rf \"$f\"; done; "
                + "cp -a \"$src/.\" \"$dst/\" 2>/dev/null || true; "
                + "chown -R \"$uid:$uid\" \"$dst\"; chmod 771 \"$dst\"; CTX=$(ls -dZ \"/data/user/0/$pkg\" 2>/dev/null | awk '{print $1}'); if [ -n \"$CTX\" ]; then chcon -R \"$CTX\" \"$dst\" >/dev/null 2>&1 || true; else restorecon -RF \"$dst\" >/dev/null 2>&1 || true; fi; "
                + "dstCount=$(find \"$dst\" -type f 2>/dev/null | wc -l); "
                + "inodeAfter=$(stat -c %i \"$dst\" 2>/dev/null || echo 0); "
                + "rm -f \"$snap\"; tar -cf \"$snap\" -C \"$dst/..\" \"$pkg\" 2>/dev/null || true; chmod 600 \"$snap\" 2>/dev/null || true; "
                + "echo \"OK uid=$uid src=$srcCount dst=$dstCount inode=$inodeBefore->$inodeAfter\"; "
                + "if [ \"$srcCount\" != \"0\" ] && [ \"$dstCount\" = \"0\" ]; then echo EMPTY_AFTER_RESTORE; exit 3; fi";
        SuResult r = suExec(script, 240000L);
        boolean ok = r.code == 0 && r.out != null && r.out.contains("OK");
        logStatic(ok ? Log.INFO : Log.WARN, "[root-appdata] restore src=" + src + " dst=" + dst + " force=" + force
                + " exit=" + r.code + " ok=" + ok + " out=" + r.out, null);
        if (ok) {
            RESTORED_DIRS.add(dst);
            startAppDataWatch(pkg, dst, snapshot);
        }
        return ok ? 0 : -1;
    }

    /**
     * Post-restore watchdog, run as an independent root process (setsid) so it is not
     * affected by the backuprestore process being frozen/killed. Samples the restored dir
     * every 8s for 10 minutes; if its file count drops below half of the restored baseline
     * (something cleared/rebuilt it), logs the moment and re-extracts the tar snapshot.
     * Watch log: /data/local/tmp/mtm_watch_<pkg>.log
     */
    private static void startAppDataWatch(final String pkg, final String dst, final String snapshot) {
        try {
            final String scriptPath = "/data/local/tmp/mtm_watch_" + pkg + ".sh";
            final String logPath = "/data/local/tmp/mtm_watch_" + pkg + ".log";
            String script = "#!/system/bin/sh\n"
                    + "dst=" + shQuote(dst) + "\n"
                    + "snap=" + shQuote(snapshot) + "\n"
                    + "log=" + shQuote(logPath) + "\n"
                    + "uid=$(stat -c %u \"$dst\" 2>/dev/null || echo 0)\n"
                    + "[ -z \"$uid\" ] && uid=0\n"
                    + "baseline=$(find \"$dst\" -type f 2>/dev/null | wc -l | tr -d ' ')\n"
                    + "[ -z \"$baseline\" ] && baseline=0\n"
                    + "echo \"$(date '+%m-%d %H:%M:%S') watch start baseline=$baseline\" >> \"$log\"\n"
                    + "end=$(( $(date +%s) + 600 ))\n"
                    + "reapplies=0\n"
                    + "while [ \"$(date +%s)\" -lt \"$end\" ]; do\n"
                    + "  sleep 8\n"
                    + "  n=$(find \"$dst\" -type f 2>/dev/null | wc -l | tr -d ' ')\n"
                    + "  [ -z \"$n\" ] && n=-1\n"
                    + "  if [ \"$baseline\" -gt 0 ] && [ \"$n\" -ge 0 ] && [ \"$n\" -lt $(( baseline / 2 )) ]; then\n"
                    + "    reapplies=$(( reapplies + 1 ))\n"
                    + "    echo \"$(date '+%m-%d %H:%M:%S') DROP files=$n baseline=$baseline reapply=$reapplies\" >> \"$log\"\n"
                    + "    if [ -f \"$snap\" ]; then\n"
                    + "      for f in \"$dst\"/* \"$dst\"/.[!.]* \"$dst\"/..?*; do\n"
                    + "        [ -e \"$f\" ] || [ -L \"$f\" ] || continue\n"
                    + "        if [ -L \"$f\" ] && [ \"$(basename \"$f\")\" = \"lib\" ]; then continue; fi\n"
                    + "        rm -rf \"$f\"\n"
                    + "      done\n"
                    + "      tar -xf \"$snap\" -C \"$dst/..\" 2>/dev/null\n"
                    + "      chown -R \"$uid:$uid\" \"$dst\"; chmod 771 \"$dst\"; CTX=$(ls -dZ \"/data/user/0/" + pkg + "\" 2>/dev/null | awk '{print $1}')\n"
                    + "      if [ -n \"$CTX\" ]; then chcon -R \"$CTX\" \"$dst\" >/dev/null 2>&1; else restorecon -RF \"$dst\" >/dev/null 2>&1; fi\n"
                    + "      echo \"$(date '+%m-%d %H:%M:%S') REAPPLIED files=$(find \"$dst\" -type f 2>/dev/null | wc -l | tr -d ' ')\" >> \"$log\"\n"
                    + "    fi\n"
                    + "    if [ \"$reapplies\" -ge 5 ]; then echo \"$(date '+%m-%d %H:%M:%S') too many reapplies, stop\" >> \"$log\"; break; fi\n"
                    + "  else\n"
                    + "    echo \"$(date '+%m-%d %H:%M:%S') files=$n ok\" >> \"$log\"\n"
                    + "  fi\n"
                    + "done\n"
                    + "echo \"$(date '+%m-%d %H:%M:%S') watch end (snapshot kept: $snap)\" >> \"$log\"\n";
            String b64 = android.util.Base64.encodeToString(script.getBytes(StandardCharsets.UTF_8),
                    android.util.Base64.NO_WRAP);
            String cmd = "echo " + b64 + " | base64 -d > " + shQuote(scriptPath)
                    + " && chmod 700 " + shQuote(scriptPath)
                    + " && (setsid sh " + shQuote(scriptPath) + " </dev/null >/dev/null 2>&1 &) ; echo WATCH_STARTED";
            SuResult r = suExec(cmd, 20000L);
            logStatic(Log.INFO, "[root-appdata] WATCH launched pkg=" + pkg + " exit=" + r.code + " out=" + r.out
                    + " log=" + logPath, null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[root-appdata] watch start failed", t);
        }
    }

    private static int rootTar(String tarPath, String srcDir) {
        String cmd = "tar -cf " + shQuote(tarPath) + " -C " + shQuote(srcDir) + " data/";
        SuResult r = suExec(cmd, 180000L);
        logStatic(r.code == 0 ? Log.INFO : Log.WARN, "[root-appdata] tar " + tarPath + " from " + srcDir
                + " exit=" + r.code + " out=" + r.out, null);
        return r.code == 0 ? 0 : -1;
    }

    private static int rootRmRf(String path) {
        SuResult r = suExec("rm -rf " + shQuote(path), 60000L);
        return r.code == 0 ? 0 : -1;
    }

    private static int rootSetPerm(String path, int mode, int uid, int gid) {
        String cmd = "chmod " + Integer.toOctalString(mode) + " " + shQuote(path)
                + " && chown " + uid + ":" + gid + " " + shQuote(path);
        SuResult r = suExec(cmd, 30000L);
        logStatic(r.code == 0 ? Log.INFO : Log.WARN, "[root-appdata] setPerm path=" + path + " mode="
                + Integer.toOctalString(mode) + " uid=" + uid + " gid=" + gid + " exit=" + r.code, null);
        return r.code == 0 ? 0 : -1;
    }

    private static int rootRestorecon(String path) {
        String b = new File(path).getName();
        String cmd = "CTX=$(ls -dZ " + shQuote("/data/user/0/" + b) + " 2>/dev/null | awk '{print $1}'); "
                + "if [ -n \"$CTX\" ]; then chcon -R \"$CTX\" " + shQuote(path) + "; else restorecon -RF " + shQuote(path) + "; fi >/dev/null 2>&1";
        SuResult r = suExec(cmd, 60000L);
        return r.code == 0 ? 0 : -1;
    }

    private static void onPeerApkCheckCommand(int receivedId, ClassLoader loader) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastApkCheckReplyAt < 1500L) {
            return;
        }
        lastApkCheckReplyAt = now;
        try {
            Class<?> cmCls = Class.forName("com.oplus.phoneclone.msg.CommandMessage", false, loader);
            Object msg = cmCls.getConstructor(int.class, String.class).newInstance(1101, "false");
            Class<?> dCls = Class.forName("com.oplus.phoneclone.file.transfer.channel.d", false, loader);
            Object dInst = dCls.getField("a").get(null);
            dCls.getMethod("g", cmCls).invoke(dInst, msg);
            logStatic(Log.INFO, "[protocol] received Cmd[" + receivedId + "] from old phone -> replied Cmd[1101, \"false\"] (MSG_APP_CHECK_UPDATE_CMD) to unblock old phone", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[protocol] send Cmd[1101,false] failed", t);
        }
        MAIN_HANDLER.post(() -> navigateNewPhoneToPrepareRestore());
    }

    /** Navigate PhoneCloneReceiveUIActivity from CommonQRCodeFragment to PrepareRestoreFragment. */
    private static void navigateNewPhoneToPrepareRestore() {
        try {
            Activity act = topActivityRef.get();
            if (act == null || !isActivityUsable(act)) {
                logStatic(Log.WARN, "[protocol] no live Activity for nav to PrepareRestoreFragment", null);
                return;
            }
            if (!act.getClass().getName().equals("com.oplus.phoneclone.activity.newphone.PhoneCloneReceiveUIActivity")) {
                logStatic(Log.INFO, "[protocol] top Activity is " + act.getClass().getName() + ", skip PrepareRestore nav", null);
                return;
            }
            Object nav = findNavController(act);
            if (nav == null) {
                logStatic(Log.WARN, "[protocol] NavController field not found on " + act.getClass().getName(), null);
                return;
            }
            int qrId = act.getResources().getIdentifier("CommonQRCodeFragment", "id", act.getPackageName());
            int actionId = act.getResources().getIdentifier("action_CommonQRCodeFragment_to_prepareRestoreFragment", "id", act.getPackageName());
            if (actionId == 0) {
                logStatic(Log.WARN, "[protocol] action_CommonQRCodeFragment_to_prepareRestoreFragment id not found", null);
                return;
            }
            Object dest = nav.getClass().getMethod("getCurrentDestination").invoke(nav);
            int curId = -1;
            if (dest != null) {
                Object idObj = dest.getClass().getMethod("getId").invoke(dest);
                if (idObj instanceof Integer) curId = ((Integer) idObj).intValue();
            }
            if (curId != qrId) {
                logStatic(Log.INFO, "[protocol] current destination id=" + curId + " (QR=" + qrId + "), skip PrepareRestore nav", null);
                return;
            }
            nav.getClass().getMethod("navigate", int.class).invoke(nav, actionId);
            logStatic(Log.INFO, "[protocol] navigated PhoneCloneReceiveUIActivity: CommonQRCodeFragment -> PrepareRestoreFragment (actionId=" + actionId + ")", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[protocol] navigateNewPhoneToPrepareRestore failed", t);
        }
    }

    /** Finds androidx.navigation.NavController field (obfuscated name 'i') on AbstractPhoneCloneUIActivity. */
    private static Object findNavController(Activity act) {
        try {
            Class<?> c = act.getClass();
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    if ("androidx.navigation.NavController".equals(f.getType().getName())) {
                        f.setAccessible(true);
                        return f.get(act);
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Safety net: on non-main threads, swallow uncaught NoClassDefFoundError / ClassNotFoundException
     * for ColorOS framework-only packages (com.oplus.wrapper.*, com.oplus.os.*, etc.). Main thread
     * errors and all other exceptions delegate to the previous handler (never leave a dead main Looper).
     */
    private static void installMissingColorOsClassGuard() {
        try {
            final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                boolean mainThread = Looper.getMainLooper() != null
                        && Looper.getMainLooper().getThread() == thread;
                if (!mainThread && isMissingColorOsFrameworkError(throwable)) {
                    logStatic(Log.WARN, "[coloros-compat] swallowed background crash on thread " + thread.getName()
                            + ": " + throwable, throwable);
                    return; // thread terminates, process survives
                }
                logStatic(Log.ERROR, "[coloros-compat] fatal uncaught exception on thread " + thread.getName(), throwable);
                if (previous != null) {
                    previous.uncaughtException(thread, throwable);
                } else {
                    Thread.UncaughtExceptionHandler fallback = Thread.getDefaultUncaughtExceptionHandler();
                    if (fallback != null) {
                        fallback.uncaughtException(thread, throwable);
                    }
                }
            });
            logStatic(Log.INFO, "installed non-main-thread missing-ColorOS-class exception guard", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "failed to install ColorOS class guard", t);
        }
    }

    /** Hooks a method matched by name + parameter count (avoids obfuscated param type names). */
    private void hookByName(Class<?> cls, String id, String methodName, int paramCount,
                            XposedInterface.Hooker hooker) {
        try {
            Method target = null;
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals(methodName) && m.getParameterCount() == paramCount) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                logStatic(Log.WARN, "shim method not found: " + cls.getName() + "#" + methodName + "/" + paramCount, null);
                return;
            }
            hook(target)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:" + id)
                    .intercept(hooker);
            logStatic(Log.INFO, "installed ColorOS compat shim [" + id + "]: " + cls.getName() + "#" + methodName, null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "failed to install shim [" + id + "]", t);
        }
    }

    // ---------------- Root system-softap shim (OPPO Clone Phone) ----------------
    // Previously we used WifiManager.startLocalOnlyHotspot(): it works for phone-to-phone
    // transfer but is a LOCAL-ONLY hotspot, so the system Settings hotspot switch stays OFF.
    // Now start a real system soft AP via root `cmd wifi start-softap` (same as Mi Mover),
    // so Settings shows the hotspot switch ON. Falls back to legacy LOHS if root start fails.

    private static boolean rootApSetEnabled(boolean enable, String ssidIn, String pwdIn, int band) {
        if (!enable) {
            lohsActive = false;
            lohsStarting = false;
            lohsIp = null;
            lohsStop();
            Thread st = new Thread(() -> {
                SuResult r = suExec("cmd wifi stop-softap", 10000L);
                logStatic(Log.INFO, "[wifi-rootap] stop-softap rc=" + r.code + " out=" + r.out, null);
            }, "mtm-oppo-ap-stop");
            st.setDaemon(true);
            st.start();
            return true;
        }
        if (lohsActive) {
            logStatic(Log.INFO, "[wifi-rootap] hotspot already active, reuse", null);
            return true;
        }
        if (lohsStarting) {
            logStatic(Log.INFO, "[wifi-rootap] hotspot start already in progress", null);
            return true;
        }
        String ssid = ssidIn == null ? "" : ssidIn;
        String pwd = pwdIn == null ? "" : pwdIn;
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            ssid = ssid.substring(1, ssid.length() - 1);
        }
        if (pwd.length() >= 2 && pwd.startsWith("\"") && pwd.endsWith("\"")) {
            pwd = pwd.substring(1, pwd.length() - 1);
        }
        if (ssid.isEmpty()) {
            logStatic(Log.WARN, "[wifi-rootap] empty SSID, abort", null);
            return false;
        }
        final String fSsid = ssid;
        final String fPwd = pwd;
        final String bandStr = band == 1 ? "5" : "2";
        lohsStarting = true;
        final java.util.Set<String> baseline = collectIpv4Addresses();
        logStatic(Log.INFO, "[wifi-rootap] starting system softap (root) ssid=" + fSsid
                + " pwdLen=" + fPwd.length() + " band=" + bandStr + ", baseline IPv4=" + baseline, null);
        Thread t = new Thread(() -> {
            try {
                String sec = fPwd.isEmpty() ? " open" : (" wpa2 " + shQuote(fPwd));
                String cmd = "cmd wifi stop-softap >/dev/null 2>&1; sleep 0.3; cmd wifi start-softap "
                        + shQuote(fSsid) + sec + " -b " + bandStr + " 2>&1";
                SuResult r = suExec(cmd, 15000L);
                String out = r.out == null ? "" : r.out;
                boolean ok = r.code == 0 && out.toLowerCase().contains("successfully");
                if (!ok) {
                    logStatic(Log.WARN, "[wifi-rootap] start band=" + bandStr + " rc=" + r.code
                            + " ok=false out=" + out, null);
                    String cmd2 = "cmd wifi stop-softap >/dev/null 2>&1; sleep 0.3; cmd wifi start-softap "
                            + shQuote(fSsid) + sec + " -b any 2>&1";
                    SuResult r2 = suExec(cmd2, 15000L);
                    String out2 = r2.out == null ? "" : r2.out;
                    ok = r2.code == 0 && out2.toLowerCase().contains("successfully");
                    if (!ok) {
                        logStatic(Log.WARN, "[wifi-rootap] start(band=any) rc=" + r2.code
                                + " ok=false out=" + out2 + " -> falling back to legacy LOHS", null);
                        lohsStarting = false;
                        lohsActive = false;
                        lohsIp = null;
                        new Handler(Looper.getMainLooper()).post(() -> lohsSetEnabled(true));
                        return;
                    }
                }
                logStatic(Log.INFO, "[wifi-rootap] start-softap ok (band=" + bandStr + ")", null);
                lohsActive = true;
                lohsStarting = false;
                String newIp = null;
                for (int i = 0; i < 5 && newIp == null; i++) {
                    newIp = findNewIpv4(baseline);
                }
                final String ip = newIp;
                lohsIp = ip;
                logStatic(Log.INFO, "[wifi-rootap] system softap STARTED: ssid=" + fSsid
                        + ", hotspotIp=" + ip, null);
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        lohsIp = ip;
                        applyLohsConfigToTarget(fSsid, fPwd);
                        notifyTargetApEnabled(fSsid, fPwd);
                    } catch (Throwable e) {
                        logStatic(Log.WARN, "[wifi-rootap] post-start notify failed", e);
                    }
                });
            } catch (Throwable e) {
                lohsStarting = false;
                lohsActive = false;
                logStatic(Log.WARN, "[wifi-rootap] start failed", e);
            }
        }, "mtm-oppo-ap-start");
        t.setDaemon(true);
        t.start();
        return true;
    }

    // ---------------- LocalOnlyHotspot based Wi-Fi AP shim (legacy fallback) ----------------

    private static boolean lohsSetEnabled(boolean enable) {
        if (!enable) {
            lohsStop();
            return true;
        }
        try {
            Context ctx = appContext;
            if (ctx == null) {
                Activity act = topActivityRef.get();
                if (act != null) ctx = act.getApplicationContext();
            }
            if (ctx == null) {
                logStatic(Log.WARN, "[wifi-lohs] no Context for startLocalOnlyHotspot", null);
                return false;
            }
            final WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) {
                logStatic(Log.WARN, "[wifi-lohs] WifiManager service is null", null);
                return false;
            }
            if (lohsActive && lohsReservation != null) {
                logStatic(Log.INFO, "[wifi-lohs] hotspot already active, reuse", null);
                return true;
            }
            if (lohsStarting) {
                logStatic(Log.INFO, "[wifi-lohs] hotspot start already in progress", null);
                return true;
            }
            lohsStarting = true;
            final Handler main = new Handler(Looper.getMainLooper());
            final java.util.Set<String> baselineIps = collectIpv4Addresses();
            final java.util.concurrent.atomic.AtomicBoolean tried5g = new java.util.concurrent.atomic.AtomicBoolean(false);
            logStatic(Log.INFO, "[wifi-lohs] starting LocalOnlyHotspot (prefer 5GHz), baseline IPv4=" + baselineIps, null);
            final WifiManager.LocalOnlyHotspotCallback cb = new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                    try {
                        lohsReservation = reservation;
                        lohsActive = true;
                        lohsStarting = false;
                        String ssid = null;
                        String pwd = null;
                        try {
                            WifiConfiguration cfg = reservation.getWifiConfiguration();
                            if (cfg != null) {
                                ssid = cfg.SSID;
                                pwd = cfg.preSharedKey;
                            }
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[wifi-lohs] read WifiConfiguration failed", t);
                        }
                        if (ssid != null && ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
                            ssid = ssid.substring(1, ssid.length() - 1);
                        }
                        String bandInfo = "";
                        try {
                            SparseIntArray ch = reservation.getSoftApConfiguration().getChannels();
                            if (ch != null) bandInfo = ", channels=" + ch;
                        } catch (Throwable ignored) {
                        }
                        final String fSsid = ssid;
                        final String fPwd = pwd;
                        final String fBand = bandInfo;
                        Thread ipThread = new Thread(() -> {
                            final String newIp = findNewIpv4(baselineIps);
                            logStatic(Log.INFO, "[wifi-lohs] LocalOnlyHotspot STARTED: ssid=" + fSsid
                                    + ", hasPassword=" + (fPwd != null && !fPwd.isEmpty())
                                    + ", hotspotIp=" + newIp + fBand, null);
                            main.post(() -> {
                                try {
                                    lohsIp = newIp;
                                    applyLohsConfigToTarget(fSsid, fPwd);
                                    notifyTargetApEnabled(fSsid, fPwd);
                                } catch (Throwable t) {
                                    logStatic(Log.ERROR, "[wifi-lohs] post-start notify failed", t);
                                }
                            });
                        }, "mtm-lohs-ip");
                        ipThread.setDaemon(true);
                        ipThread.start();
                    } catch (Throwable t) {
                        lohsStarting = false;
                        logStatic(Log.ERROR, "[wifi-lohs] onStarted handler crashed", t);
                    }
                }

                @Override
                public void onFailed(int reason) {
                    if (tried5g.compareAndSet(false, true)) {
                        logStatic(Log.WARN, "[wifi-lohs] 5GHz LOHS failed reason=" + reason + ", falling back to default band LOHS", null);
                        try {
                            wm.startLocalOnlyHotspot(this, main);
                        } catch (Throwable t) {
                            lohsStarting = false;
                            lohsActive = false;
                            logStatic(Log.WARN, "[wifi-lohs] fallback startLocalOnlyHotspot threw: " + t, t);
                        }
                        return;
                    }
                    lohsStarting = false;
                    lohsActive = false;
                            logStatic(Log.WARN, "[wifi-lohs] startLocalOnlyHotspot FAILED reason=" + reason
                            + " (1=GENERIC 2=INCOMPATIBLE_MODE 3=NO_CHANNEL 4=TETHERING_DISALLOWED)", null);
                }

                @Override
                public void onStopped() {
                    lohsActive = false;
                    lohsStarting = false;
                    lohsReservation = null;
                    lohsIp = null;
                    logStatic(Log.INFO, "[wifi-lohs] LocalOnlyHotspot stopped", null);
                }
            };
            boolean started5g = false;
            try {
                SparseIntArray channels = new SparseIntArray();
                channels.put(SoftApConfiguration.BAND_5GHZ, 36);
                SoftApConfiguration cfg5 = new SoftApConfiguration.Builder().setChannels(channels).build();
                java.util.concurrent.Executor exec = command -> main.post(command);
                wm.startLocalOnlyHotspotWithConfiguration(cfg5, exec, cb);
                started5g = true;
                logStatic(Log.INFO, "[wifi-lohs] requested 5GHz LOHS (BAND_5GHZ ch36)", null);
            } catch (Throwable t) {
                logStatic(Log.WARN, "[wifi-lohs] 5GHz config LOHS failed to start (" + t + "), using default LOHS", null);
            }
            if (!started5g) {
                tried5g.set(true);
                wm.startLocalOnlyHotspot(cb, main);
            }
            return true;
        } catch (Throwable t) {
            lohsStarting = false;
            lohsActive = false;
            logStatic(Log.WARN, "[wifi-lohs] startLocalOnlyHotspot threw: " + t, t);
            return false;
        }
    }

    private static void lohsStop() {
        try {
            WifiManager.LocalOnlyHotspotReservation r = lohsReservation;
            lohsReservation = null;
            lohsActive = false;
            lohsStarting = false;
            lohsIp = null;
            if (r != null) {
                r.close();
                logStatic(Log.INFO, "[wifi-lohs] reservation closed", null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[wifi-lohs] close reservation failed", t);
        }
    }

    /** Writes real LOHS SSID/password into target's WifiAp.k (m6) fields b (SSID) / c (shareKey). */
    private static void applyLohsConfigToTarget(String ssid, String pwd) {
        try {
            ClassLoader loader = sTargetLoader;
            if (loader == null) {
                logStatic(Log.WARN, "[wifi-lohs] target classloader missing", null);
                return;
            }
            Class<?> wifiApCls = Class.forName("com.oplus.phoneclone.connect.b", false, loader);
            Object wifiAp = wifiApCls.getField("B").get(null);
            if (wifiAp == null) {
                logStatic(Log.WARN, "[wifi-lohs] WifiAp singleton B is null, cannot update config", null);
                return;
            }
            Object m6 = wifiApCls.getField("k").get(wifiAp);
            if (m6 == null) {
                logStatic(Log.WARN, "[wifi-lohs] WifiAp.k (m6) is null, cannot update config", null);
                return;
            }
            Class<?> m6Cls = Class.forName("m6", false, loader);
            if (ssid != null && !ssid.isEmpty()) {
                m6Cls.getField("b").set(m6, ssid);
            }
            if (pwd != null && !pwd.isEmpty()) {
                m6Cls.getField("c").set(m6, pwd);
            }
            logStatic(Log.INFO, "[wifi-lohs] updated WifiAp.k: ssid=" + ssid + ", passwordUpdated=" + (pwd != null && !pwd.isEmpty()), null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[wifi-lohs] applyLohsConfigToTarget failed", t);
        }
    }

    /**
     * Refreshes target QR state:
     *  1) call WifiAp.h() (handleApEnabled) in case broadcast WIFI_AP_STATE_ENABLED has not arrived yet;
     *  2) ALWAYS directly invoke every registered l6 listener l(type, ssid, pwd).
     * Why direct invoke: on .128 the framework broadcast WIFI_AP_STATE_ENABLED arrives BEFORE
     * LocalOnlyHotspotCallback.onStarted, so WifiAp.h() has already run once with the old fake
     * SSID/password and x3()==false, and its re-entry early-returns (this.o == true). Directly
     * firing listeners after updating k.b/k.c + lohsActive/lohsIp forces QRCodeFragment.c.l() ->
     * onApEnableSuccess -> Y(type) -> H(type) to build the QR with real LOHS credentials/IP.
     */
    private static void notifyTargetApEnabled(String ssid, String pwd) {
        try {
            ClassLoader loader = sTargetLoader;
            if (loader == null) return;
            Class<?> wifiApCls = Class.forName("com.oplus.phoneclone.connect.b", false, loader);
            Object wifiAp = wifiApCls.getField("B").get(null);
            if (wifiAp == null) {
                logStatic(Log.WARN, "[wifi-lohs] WifiAp singleton B is null, cannot notify", null);
                return;
            }
            try {
                wifiApCls.getMethod("h").invoke(wifiAp);
            } catch (Throwable t) {
                logStatic(Log.WARN, "[wifi-lohs] WifiAp.h() invoke failed (continue to direct listeners)", t);
            }
            Object m6 = wifiApCls.getField("k").get(wifiAp);
            if (m6 == null) {
                logStatic(Log.WARN, "[wifi-lohs] WifiAp.k is null, cannot fire listeners", null);
                return;
            }
            Class<?> m6Cls = Class.forName("m6", false, loader);
            int type = m6Cls.getField("a").getInt(m6);
            String curSsid = (String) m6Cls.getField("b").get(m6);
            String curPwd = (String) m6Cls.getField("c").get(m6);
            Object rawListeners = wifiApCls.getField("p").get(wifiAp);
            if (rawListeners instanceof Iterable) {
                Class<?> l6Cls = Class.forName("l6", false, loader);
                Method lMethod = l6Cls.getMethod("l", int.class, String.class, String.class);
                int fired = 0;
                for (Object listener : (Iterable<?>) rawListeners) {
                    if (listener == null) continue;
                    try {
                        lMethod.invoke(listener, type, curSsid, curPwd);
                        fired++;
                    } catch (Throwable t) {
                        logStatic(Log.WARN, "[wifi-lohs] listener l() failed for " + listener.getClass().getName(), t);
                    }
                }
                logStatic(Log.INFO, "[wifi-lohs] fired " + fired + " l6 listener(s) with type=" + type
                        + ", ssid=" + curSsid + " -> QR refresh", null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[wifi-lohs] notifyTargetApEnabled failed", t);
        }
    }

    /** Snapshot of all non-loopback IPv4 addresses currently assigned to interfaces. */
    private static java.util.Set<String> collectIpv4Addresses() {
        java.util.Set<String> out = new java.util.HashSet<>();
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis = java.net.NetworkInterface.getNetworkInterfaces();
            if (nis != null) {
                while (nis.hasMoreElements()) {
                    java.net.NetworkInterface ni = nis.nextElement();
                    try {
                        if (!ni.isUp() || ni.isLoopback()) continue;
                        java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                        while (addrs.hasMoreElements()) {
                            java.net.InetAddress a = addrs.nextElement();
                            if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                                out.add(a.getHostAddress());
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** Polls up to 1.5s for the new IPv4 address that appears when the LOHS interface comes up. */
    private static String findNewIpv4(java.util.Set<String> baseline) {
        for (int i = 0; i < 15; i++) {
            java.util.Set<String> now = collectIpv4Addresses();
            for (String ip : now) {
                if (!baseline.contains(ip)) {
                    return ip;
                }
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                break;
            }
        }
        return null;
    }

    /** True if any of the top 10 stack frames is className#methodName (call-site targeted shim). */
    private static boolean isCalledFrom(String className, String methodName) {
        try {
            StackTraceElement[] st = Thread.currentThread().getStackTrace();
            int limit = Math.min(st.length, 10);
            for (int i = 0; i < limit; i++) {
                StackTraceElement e = st[i];
                if (className.equals(e.getClassName()) && methodName.equals(e.getMethodName())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static volatile Object sApkInstallerVl;

    private static void setField(Class<?> cls, String name, Object target, Object value) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Throwable t) {
            logStatic(Log.WARN, "setField " + cls.getSimpleName() + "." + name + " failed: " + t, null);
        }
    }

    private static Object getStandardApkInstaller(ClassLoader loader) throws Exception {
        Object inst = sApkInstallerVl;
        if (inst != null) return inst;
        synchronized (MainModule.class) {
            inst = sApkInstallerVl;
            if (inst != null) return inst;
            Context ctx = appContext;
            if (ctx == null) {
                Activity act = topActivityRef.get();
                if (act != null) ctx = act.getApplicationContext();
            }
            if (ctx == null) throw new IllegalStateException("no Context for ApkInstallerCompatVL");
            Class<?> vlCls = Class.forName("com.oplus.backuprestore.compat.apkinstall.ApkInstallerCompatVL", false, loader);
            inst = vlCls.getConstructor(Context.class).newInstance(ctx);
            sApkInstallerVl = inst;
            return inst;
        }
    }

    /** Standard AOSP equivalent of AppOpsManagerCompatVL.c1(): checkOp("android:get_usage_stats"). */
    private static int standardCheckUsageStats(int uid, String pkg) {
        try {
            Context ctx = appContext;
            if (ctx == null) {
                Activity act = topActivityRef.get();
                if (act != null) ctx = act.getApplicationContext();
            }
            if (ctx != null) {
                AppOpsManager aom = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
                if (aom != null) {
                    return aom.checkOp("android:get_usage_stats", uid, pkg);
                }
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "standardCheckUsageStats failed: " + t, t);
        }
        return 1;
    }

    /** AOSP PER_USER_RANGE = 100000; public API, no hidden UserHandle methods. */
    private static int currentUserId() {
        return android.os.Process.myUid() / 100000;
    }

    /** Hidden android.os.UserHandle.of(int) / <init>(int), fallback to current UserHandle. */
    private static UserHandle userHandleForId(int userId) {
        try {
            Method of = UserHandle.class.getDeclaredMethod("of", int.class);
            of.setAccessible(true);
            return (UserHandle) of.invoke(null, Integer.valueOf(userId));
        } catch (Throwable ignored) {
        }
        try {
            Constructor<UserHandle> ctor = UserHandle.class.getDeclaredConstructor(int.class);
            ctor.setAccessible(true);
            return ctor.newInstance(Integer.valueOf(userId));
        } catch (Throwable t) {
            logStatic(Log.WARN, "UserHandle for id=" + userId + " unavailable (" + t + "), using current user", t);
            return android.os.Process.myUserHandle();
        }
    }

    /** Hidden android.os.UserHandle.getIdentifier(), fallback to current userId. */
    private static int userIdOfHandle(UserHandle handle) {
        try {
            Method m = UserHandle.class.getDeclaredMethod("getIdentifier");
            m.setAccessible(true);
            return ((Integer) m.invoke(handle)).intValue();
        } catch (Throwable t) {
            logStatic(Log.WARN, "UserHandle.getIdentifier unavailable (" + t + "), using current userId", t);
            return currentUserId();
        }
    }

    private static boolean isMissingColorOsFrameworkError(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            String msg = cur.getMessage();
            boolean typeMatch = cur instanceof NoClassDefFoundError || cur instanceof ClassNotFoundException;
            if (msg != null) {
                // Intentional throw when ColorOS-only internal SD path detection fails on third-party devices.
                if (msg.contains("get internalSDPath occur exception for third device")) {
                    return true;
                }
                if (typeMatch && (msg.contains("com.oplus.wrapper.") || msg.contains("com.oplus.os.")
                        || msg.contains("com.oplus.multiuser.") || msg.contains("com.oplus.content.")
                        || msg.contains("com.oplus.view.") || msg.contains("com.oplus.graphics.")
                        || msg.contains("com.oplus.dynamicframerate.") || msg.contains("com.oplus.flexiblewindow.")
                        || msg.contains("android.app.Oplus") || msg.contains("android.os.Oplus")
                        || msg.contains("OplusAppOpsResourcesManager"))) {
                    return true;
                }
            }
            cur = cur.getCause() == cur ? null : cur.getCause();
        }
        return false;
    }

    /** Lightweight Context anchor for Honor processes (no root gate dialog). */
    private void installHonorContextAnchor(ClassLoader loader) {
        try {
            hook(Application.class.getDeclaredMethod("onCreate"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.app.oncreate")
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            Application app = (Application) chain.getThisObject();
                            if (HONOR_PKG.equals(app.getPackageName()) && appContext == null) {
                                appContext = app.getApplicationContext();
                            }
                        } catch (Throwable ignored) { }
                        return r;
                    });
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] app context anchor failed", t);
        }
    }

    /** Shims for Honor Phone Clone (com.hihonor.android.clone 162.0.1.300) on non-MagicOS ROMs. */
    private void installHonorCompatHooks(final ClassLoader loader) {
        // 1. PackageManagerEx PMS session/task API -> root tar/cp command executor.
        // Inject android.os.IBackupSessionCallback first: this AIDL interface is missing on non-Honor ROMs,
        // so without a local stub MagicSDKApiAdapter.getDeclaredMethods(), o.<init> (new a()), h5.l.b(),
        // v6.j.<clinit> and r.<init> all throw NoClassDefFoundError before pmEx* hooks can run.
        installHonorPmsStubDex(loader);
        try {
            Class<?> adapter = Class.forName("com.honor.flavor.adapter.MagicSDKApiAdapter", false, loader);
            for (Method m : adapter.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())) continue;
                if ("pmExStartBackupSession".equals(m.getName()) && m.getParameterCount() == 1) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.pmex.start")
                            .intercept(chain -> {
                                int sid = HONOR_PMS_SESSION_SEQ.getAndIncrement();
                                Object cb = chain.getArg(0);
                                if (cb != null) HONOR_PMS_CALLBACKS.put(sid, cb);
                                xlog(Log.INFO, "[honor-pms] startBackupSession cb=" + (cb != null) + " -> sid=" + sid, null);
                                return sid;
                            });
                } else if ("pmExExecuteBackupTask".equals(m.getName()) && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == int.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.pmex.exec")
                            .intercept(chain -> {
                                int sid = ((Integer) chain.getArg(0)).intValue();
                                Object cmdObj = chain.getArg(1);
                                String cmd = cmdObj == null ? "" : String.valueOf(cmdObj);
                                if ("getVersionCode".equals(cmd.trim())) {
                                    return 1; // PMSCheckUtil.a(): version > 0 required (no callback needed)
                                }
                                int tid = Math.abs(HONOR_PMS_SESSION_SEQ.getAndIncrement()) + 1000;
                                xlog(Log.INFO, "[honor-pms] executeTask sid=" + sid + " cmd=" + cmd, null);
                                boolean ok;
                                try {
                                    ok = honorExecPmsCommand(cmd);
                                } catch (Throwable t) {
                                    xlog(Log.WARN, "[honor-pms] command threw exception", t);
                                    ok = false;
                                }
                                Object cb = HONOR_PMS_CALLBACKS.get(sid);
                                if (cb != null) {
                                    honorNotifyPmsCallback(cb, sid, tid, 1, "");
                                    honorNotifyPmsCallback(cb, sid, tid, ok ? 0 : -1, ok ? "" : "mtm root pms task failed");
                                }
                                xlog(ok ? Log.INFO : Log.WARN, "[honor-pms] executeTask sid=" + sid + " tid=" + tid + " ok=" + ok, null);
                                return tid;
                            });
                } else if ("pmExFinishBackupSession".equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == int.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.pmex.finish")
                            .intercept(chain -> {
                                int sid = ((Integer) chain.getArg(0)).intValue();
                                HONOR_PMS_CALLBACKS.remove(sid);
                                return 0;
                            });
                } else if ("getSystemProperties".equals(m.getName()) && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == String.class && m.getParameterTypes()[1] == boolean.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.sysprop.bool")
                            .intercept(chain -> {
                                String k = (String) chain.getArg(0);
                                boolean def = ((Boolean) chain.getArg(1)).booleanValue();
                                try {
                                    Object v = Class.forName("android.os.SystemProperties").getMethod("getBoolean", String.class, boolean.class).invoke(null, k, def);
                                    return v;
                                } catch (Throwable ignored) { return def; }
                            });
                } else if ("getSystemProperties".equals(m.getName()) && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == String.class && m.getParameterTypes()[1] == int.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.sysprop.int")
                            .intercept(chain -> {
                                String k = (String) chain.getArg(0);
                                int def = ((Integer) chain.getArg(1)).intValue();
                                try {
                                    Object v = Class.forName("android.os.SystemProperties").getMethod("getInt", String.class, int.class).invoke(null, k, def);
                                    return v;
                                } catch (Throwable ignored) { return def; }
                            });
                }
            }
            xlog(Log.INFO, "[honor] installed PackageManagerEx PMS session root executor + prop hooks", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] failed to install PMS adapter hooks", t);
        }

        // 2. Route app-data backup/restore onto PMS (logic.o) path instead of missing filebackup LocalSocket
        //    daemon (h5.l.e()==false) or Honor-only BMS BackupManagerEx / tar-stream APIs.
        try {
            Class<?> pmsCheck = Class.forName("h5.l", false, loader);
            hook(pmsCheck.getDeclaredMethod("e"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.pms.enabled")
                    .intercept(chain -> Boolean.TRUE);
            Class<?> boCls = Class.forName("com.hihonor.android.backup.service.logic.BackupObject", false, loader);
            hook(boCls.getDeclaredMethod("isBothSupportBMSTar"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.bms.disable")
                    .intercept(chain -> Boolean.FALSE);
            hook(boCls.getDeclaredMethod("isBothSupportTarStream"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.bms.stream.disable")
                    .intercept(chain -> Boolean.FALSE);
            // Keep single-tar PMS path: logic.r (PmsSplitTarHelper) emits status=4 slice events that our
            // synchronous command executor does not stream slice-by-slice.
            try {
                hook(boCls.getDeclaredMethod("isBothSupportSplitTar"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.split.disable")
                        .intercept(chain -> Boolean.FALSE);
                hook(boCls.getDeclaredMethod("isSplitTarModule", String.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.split.module.disable")
                        .intercept(chain -> Boolean.FALSE);
            } catch (Throwable t2) {
                xlog(Log.WARN, "[honor] split-tar route hooks failed", t2);
            }
            xlog(Log.INFO, "[honor] enabled PMS mode (h5.l.e->true), disabled BMS/tar-stream/split-tar routes", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] failed to hook PMS route flags", t);
        }

        // 3. Safety net for l5.a BMS entries so they never spin forever in K() when BackupManagerEx is absent.
        try {
            Class<?> l5a = Class.forName("l5.a", false, loader);
            for (Method m : l5a.getDeclaredMethods()) {
                String n = m.getName();
                Class<?>[] pt = m.getParameterTypes();
                if (!m.getReturnType().equals(int.class)) continue;
                if (("T".equals(n) || "U".equals(n)) && pt.length == 5 && pt[0] == String.class && pt[1] == String.class && pt[2] == String.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.bms." + n)
                            .intercept(chain -> {
                                String a0 = (String) chain.getArg(0);
                                String a1 = (String) chain.getArg(1);
                                String pkg = (String) chain.getArg(2);
                                boolean ok = "T".equals(n) ? honorBmsRestoreDir(a0, a1, pkg) : honorBmsRestoreTar(a0, a1, pkg);
                                return ok ? 0 : -1;
                            });
                } else if (("y".equals(n) && pt.length == 2) || ("z".equals(n) && pt.length == 3)
                        || ("A".equals(n) && pt.length == 3) || ("S".equals(n) && pt.length == 3)
                        || ("R".equals(n) && pt.length == 4)) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.bms.unused." + n)
                            .intercept(chain -> {
                                xlog(Log.WARN, "[honor-bms] unexpected BMS call l5.a." + n + " -> fail fast instead of K() hang", null);
                                return -1;
                            });
                }
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] l5.a safety hooks failed", t);
        }

        // 4. Hotspot & Wi-Fi: root system soft AP + root STA join + root wifi toggle (same proven approach as Mi Mover).
        try {
            Class<?> wifiUnit = Class.forName("m9.i", false, loader);
            for (Method m : wifiUnit.getDeclaredMethods()) {
                if ("E0".equals(m.getName()) && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == String.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.ap.open")
                            .intercept(chain -> {
                                String ssid = (String) chain.getArg(0);
                                String pass = (String) chain.getArg(1);
                                if (ssid == null || ssid.isEmpty()) return false;
                                String enc = (pass == null || pass.isEmpty()) ? "open" : "wpa2";
                                String passArg = (pass != null && !pass.isEmpty()) ? " " + shQuote(pass) : "";
                                String cmd = "cmd wifi stop-softap >/dev/null 2>&1; sleep 0.3; "
                                        + "cmd wifi start-softap " + shQuote(ssid) + " " + enc + passArg + " -b 5 2>&1 || "
                                        + "cmd wifi start-softap " + shQuote(ssid) + " " + enc + passArg + " -b 2 2>&1 || "
                                        + "cmd wifi start-softap " + shQuote(ssid) + " " + enc + passArg + " 2>&1; "
                                        + "i=0; while [ $i -lt 16 ]; do "
                                        + "if dumpsys wifi 2>/dev/null | grep 'Soft AP state is: true' >/dev/null 2>&1; then "
                                        + "echo MTM_AP_OK=1; break; fi; sleep 0.5; i=$((i+1)); done";
                                SuResult sr = suExecOneShot(cmd, 40000L);
                                boolean apOk = sr.out != null && sr.out.contains("MTM_AP_OK=1");
                                xlog(Log.INFO, "[honor-ap] root start-softap ssid=" + ssid + " ok=" + apOk, null);
                                HONOR_SOFTAP_ACTIVE = apOk;
                                try { chain.getThisObject().getClass().getMethod("v0", boolean.class).invoke(chain.getThisObject(), apOk); } catch (Throwable ignored) { }
                                if (apOk) return true;
                                return chain.proceed();
                            });
                } else if ("m".equals(m.getName()) && m.getParameterCount() == 0 && m.getReturnType() == boolean.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.ap.close")
                            .intercept(chain -> {
                                SuResult sr = suExecOneShot("cmd wifi stop-softap 2>&1", 20000L);
                                HONOR_SOFTAP_ACTIVE = false;
                                xlog(Log.INFO, "[honor-ap] root stop-softap rc=" + sr.code, null);
                                try { chain.getThisObject().getClass().getMethod("v0", boolean.class).invoke(chain.getThisObject(), false); } catch (Throwable ignored) { }
                                return true;
                            });
                } else if ("X".equals(m.getName()) && m.getParameterCount() == 0 && m.getReturnType() == boolean.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.ap.xflag")
                            .intercept(chain -> HONOR_SOFTAP_ACTIVE);
                } else if ("z".equals(m.getName()) && Modifier.isStatic(m.getModifiers())
                        && m.getParameterCount() == 0 && m.getReturnType() == String.class) {
                    // m9.i.z() feeds Dftp/FTP server bind IP (m7.g.getLocalIp). Original iterates interfaces
                    // and breaks on the first "wlan*" IPv4, which is STA wlan0 (home Wi-Fi) when STA+AP
                    // concurrency is on, instead of the SoftAP interface (e.g. wlan2 / 10.96.x.x).
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.dftp.localip")
                            .intercept(chain -> {
                                String apIp = honorHotspotLocalIp();
                                if (apIp != null && !apIp.isEmpty()) return apIp;
                                return chain.proceed();
                            });
                } else if ("w".equals(m.getName()) && m.getParameterCount() == 0
                        && m.getReturnType() == String.class) {
                    // DhcpInfo gateway -> dotted IPv4 without hidden Formatter.formatIpAddress(int).
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.gw.ip")
                            .intercept(chain -> {
                                String gw = honorDhcpIp(chain.getThisObject(), true);
                                if (gw != null && !gw.isEmpty()) return gw;
                                return chain.proceed();
                            });
                } else if ("y".equals(m.getName()) && m.getParameterCount() == 0
                        && m.getReturnType() == String.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.local.ip")
                            .intercept(chain -> {
                                String ip = honorDhcpIp(chain.getThisObject(), false);
                                if (ip != null && !ip.isEmpty()) return ip;
                                return chain.proceed();
                            });
                } else if ("o".equals(m.getName()) && m.getParameterCount() == 2
                        && m.getParameterTypes()[0] == String.class && m.getParameterTypes()[1] == String.class
                        && m.getReturnType().getName().equals("m9.a")) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.sta.rootjoin")
                            .intercept(chain -> {
                                String ssid = (String) chain.getArg(0);
                                String pass = (String) chain.getArg(1);
                                if (ssid == null) return chain.proceed();
                                String cleanSsid = ssid.replace("\"", "");
                                String cleanPass = pass == null ? "" : pass.replace("\"", "");
                                return honorRootJoinSta(cleanSsid, cleanPass, loader);
                            });
                } else if ("d".equals(m.getName()) && m.getParameterCount() == 2
                        && m.getParameterTypes()[0].getName().equals("android.net.wifi.WifiConfiguration")) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.wifi.join")
                            .intercept(chain -> {
                                Object cfg = chain.getArg(0);
                                String ssid = (String) cfg.getClass().getField("SSID").get(cfg);
                                String pass = (String) cfg.getClass().getField("preSharedKey").get(cfg);
                                if (ssid == null) return chain.proceed();
                                ssid = ssid.replace("\"", "");
                                if (pass != null) pass = pass.replace("\"", "");
                                String enc = (pass == null || pass.isEmpty()) ? "open" : "wpa2";
                                StringBuilder script = new StringBuilder();
                                script.append("cmd wifi set-wifi-enabled enabled; sleep 0.5; cmd wifi connect-network ")
                                        .append(shQuote(ssid)).append(' ').append(enc);
                                if (pass != null && !pass.isEmpty()) script.append(' ').append(shQuote(pass));
                                script.append("; i=0; while [ $i -lt 6 ]; do iw dev wlan0 set power_save off 2>/dev/null; i=$((i+1)); sleep 0.5; done");
                                SuResult sr = suExecOneShot(script.toString(), 40000L);
                                xlog(Log.INFO, "[honor-wifi] root connect-network ssid=" + ssid + " rc=" + sr.code, null);
                                return sr.code == 0;
                            });
                } else if ("i0".equals(m.getName()) && m.getParameterCount() == 0 && m.getReturnType() == boolean.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.wifi.open")
                            .intercept(chain -> {
                                suExecOneShot("cmd wifi set-wifi-enabled enabled", 15000L);
                                Context ctx = appContext;
                                for (Field cf : chain.getThisObject().getClass().getDeclaredFields()) {
                                    if (cf.getType() == Context.class) {
                                        try { cf.setAccessible(true); Context c = (Context) cf.get(chain.getThisObject()); if (c != null) ctx = c; } catch (Throwable ignored) { }
                                        break;
                                    }
                                }
                                try { Thread.sleep(500L); } catch (InterruptedException ignored) { }
                                WifiManager wm = ctx != null ? (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE) : null;
                                return wm != null && wm.isWifiEnabled();
                            });
                }
            }
            // AP state helper c5.h.d(WifiManager) returns real AP state via root softap flag when reflection fails.
            Class<?> wh = Class.forName("c5.h", false, loader);
            for (Method m : wh.getDeclaredMethods()) {
                if ("d".equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].getName().equals("android.net.wifi.WifiManager")) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.ap.state")
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                int v = r instanceof Integer ? ((Integer) r).intValue() : 11;
                                if (HONOR_SOFTAP_ACTIVE && v != 13 && v != 12) return 13;
                                if (!HONOR_SOFTAP_ACTIVE && (v == 13 || v == 12)) return 11;
                                return v;
                            });
                }
            }
            // nb.g (alternate WIFIUnit) also formats DhcpInfo via hidden Formatter.formatIpAddress(int).
            try {
                Class<?> nbg = Class.forName("nb.g", false, loader);
                for (Method m : nbg.getDeclaredMethods()) {
                    if (m.getParameterCount() == 0 && m.getReturnType() == String.class
                            && ("w".equals(m.getName()) || "y".equals(m.getName()))) {
                        final boolean isGw = "w".equals(m.getName());
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.nbg.ip." + m.getName())
                                .intercept(chain -> {
                                    String ip = honorDhcpIp(chain.getThisObject(), isGw);
                                    return ip != null ? ip : null;
                                });
                    }
                }
            } catch (Throwable t2) {
                xlog(Log.WARN, "[honor] nb.g ip format hooks failed", t2);
            }
            xlog(Log.INFO, "[honor] installed root soft AP & Wi-Fi STA/toggle shims", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] failed to install hotspot/wifi hooks", t);
        }

        // WifiManager.setWifiEnabled -> root cmd wifi (Android 10+ apps cannot toggle Wi-Fi).
        try {
            for (Method m : android.net.wifi.WifiManager.class.getDeclaredMethods()) {
                if ("setWifiEnabled".equals(m.getName()) && m.getParameterCount() == 1 && m.getParameterTypes()[0] == boolean.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.wifi.setenabled")
                            .intercept(chain -> {
                                boolean en = ((Boolean) chain.getArg(0)).booleanValue();
                                SuResult sr = suExecOneShot("cmd wifi set-wifi-enabled " + (en ? "enabled" : "disabled"), 20000L);
                                xlog(Log.INFO, "[honor-wifi] setWifiEnabled(" + en + ") root rc=" + sr.code, null);
                                return true;
                            });
                }
            }
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] WifiManager.setWifiEnabled hook failed", t);
        }

        // Settings put* SecurityException -> root settings put (wifi_ap_maxscb / wifi_ap_channel etc.).
        try {
            int installed = 0;
            String[][] holders = {{"android.provider.Settings$Global", "global"}, {"android.provider.Settings$Secure", "secure"}, {"android.provider.Settings$System", "system"}};
            for (final String[] h : holders) {
                Class<?> sc = Class.forName(h[0]);
                for (final Method m : sc.getDeclaredMethods()) {
                    if (!m.getName().equals("putInt") && !m.getName().equals("putString") && !m.getName().equals("putLong") && !m.getName().equals("putFloat")) continue;
                    if (m.getParameterCount() != 3 || !m.getParameterTypes()[1].equals(String.class)) continue;
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.settings." + h[1] + "." + m.getName())
                            .intercept(chain -> {
                                try {
                                    return chain.proceed();
                                } catch (Throwable e) {
                                    String key = String.valueOf(chain.getArg(1));
                                    String val = String.valueOf(chain.getArg(2));
                                    SuResult sr = suExecOneShot("settings put " + h[1] + " " + shQuote(key) + " " + shQuote(val) + " >/dev/null 2>&1", 15000L);
                                    xlog(Log.INFO, "[honor-settings] " + h[1] + "." + m.getName() + " denied -> root fallback rc=" + sr.code, null);
                                    if (m.getReturnType() == boolean.class) return sr.code == 0;
                                    if (m.getReturnType() == long.class) return 0L;
                                    if (m.getReturnType() == int.class) return 0;
                                    if (m.getReturnType() == float.class) return 0f;
                                    return null;
                                }
                            });
                    installed++;
                }
            }
            xlog(Log.INFO, "[honor] installed Settings put* root fallback (" + installed + " methods)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] Settings fallback hook failed", t);
        }

        // 5. Root clear app data for PackageManager.clearApplicationUserData & IPackageManager.clearApplicationUserData.
        try {
            int n = honorHookClearDataMethods(Class.forName("android.app.ApplicationPackageManager")) + honorHookClearDataMethods(Class.forName("android.content.pm.IPackageManager$Stub$Proxy"));
            xlog(Log.INFO, "[honor] installed root clearApplicationUserData hooks (" + n + " overloads)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] clear data hooks failed", t);
        }

        // 6. Silent root APK install from original source file paths at a6.a.c(Session,int), zero copy.
        try {
            Class<?> appInst = Class.forName("a6.a", false, loader);
            Class<?> sessCls = Class.forName("android.content.pm.PackageInstaller$Session", false, loader);
            Class<?> pboCls = Class.forName("com.hihonor.android.backup.service.logic.BackupObject", false, loader);
            final Field mapField = pboCls.getDeclaredField("INSTALL_PKG_MAP");
            mapField.setAccessible(true);
            final java.util.Map<Object, java.util.List<String>> sessSrcMap =
                    java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Object, java.util.List<String>>());
            for (Method m : appInst.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                // Record original APK file paths when Honor writes them into session (still runs original h/i fully).
                if ("h".equals(m.getName()) && pt.length == 2 && pt[0] == File.class && pt[1].getName().equals("android.content.pm.PackageInstaller$Session")) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.apk.rec.h")
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                try {
                                    String path = ((File) chain.getArg(0)).getAbsolutePath();
                                    java.util.List<String> list = new java.util.ArrayList<>();
                                    list.add(path);
                                    sessSrcMap.put(chain.getArg(1), list);
                                } catch (Throwable ignored) { }
                                return r;
                            });
                } else if ("i".equals(m.getName()) && pt.length == 3 && pt[0] == java.util.List.class
                        && pt[1].getName().equals("android.content.pm.PackageInstaller$Session")) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.apk.rec.i")
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                try {
                                    java.util.List<String> src = new java.util.ArrayList<>();
                                    for (Object o : (java.util.List<?>) chain.getArg(0)) if (o instanceof String) src.add((String) o);
                                    if (!src.isEmpty()) sessSrcMap.put(chain.getArg(1), src);
                                } catch (Throwable ignored) { }
                                return r;
                            });
                } else if ("c".equals(m.getName()) && pt.length == 2
                        && pt[0].getName().equals("android.content.pm.PackageInstaller$Session")) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.apk.root.session")
                            .intercept(chain -> {
                                Object session = chain.getArg(0);
                                int sid = ((Integer) chain.getArg(1)).intValue();
                                java.util.List<String> paths;
                                synchronized (sessSrcMap) {
                                    java.util.List<String> l = sessSrcMap.remove(session);
                                    paths = l != null ? new java.util.ArrayList<>(l) : null;
                                }
                                boolean ok = honorRootPmInstallPaths(paths);
                                if (!ok) {
                                    xlog(Log.WARN, "[honor-apk] root pm install from source paths failed sid=" + sid
                                            + " paths=" + paths + " -> fallback original commit", null);
                                    return chain.proceed();
                                }
                                // Original session was never committed; abandon it cleanly so system frees its staging copy.
                                try { session.getClass().getMethod("abandon").invoke(session); } catch (Throwable ignored) { }
                                try {
                                    java.util.Map<?, ?> map = (java.util.Map<?, ?>) mapField.get(null);
                                    Object v = map.get(sid);
                                    String pkg = v instanceof String ? (String) v : "";
                                    Object ctxObj = null;
                                    for (Field cf : chain.getThisObject().getClass().getDeclaredFields()) {
                                        if (cf.getType() == Context.class) { cf.setAccessible(true); ctxObj = cf.get(chain.getThisObject()); break; }
                                    }
                                    if (ctxObj instanceof Context) {
                                        Context c = (Context) ctxObj;
                                        Intent it = new Intent("com.honor.android.clone.installapp.finish.action");
                                        it.setPackage(HONOR_PKG);
                                        it.putExtra("android.content.pm.extra.PACKAGE_NAME", pkg);
                                        it.putExtra("android.content.pm.extra.SESSION_ID", sid);
                                        it.putExtra("android.content.pm.extra.LEGACY_STATUS", 1);
                                        c.sendBroadcast(it);
                                        xlog(Log.INFO, "[honor-apk] root installed & sent install finish broadcast pkg=" + pkg + " sid=" + sid, null);
                                    }
                                } catch (Throwable t) {
                                    xlog(Log.WARN, "[honor-apk] install broadcast failed", t);
                                }
                                return null;
                            });
                }
            }
            xlog(Log.INFO, "[honor] installed root session APK install hook (a6.a.c)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] root session install hook failed", t);
        }

        // 7. Suppress native root-ban dialog ("手机已经 Root...已禁止使用") in all Activities.
        // Root is required for our data/hotspot shims, while b5.q.b() treats /system/bin/su as a ban reason.
        try {
            Class<?> rootUtil = Class.forName("b5.q", false, loader);
            hook(rootUtil.getDeclaredMethod("b"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.native.rootprop")
                    .intercept(chain -> Boolean.FALSE);
            Class<?> baseAct = Class.forName("com.hihonor.android.common.activity.BaseActivity", false, loader);
            hook(baseAct.getDeclaredMethod("showIsRootDialog"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.native.rootdialog")
                    .intercept(chain -> null);
            xlog(Log.INFO, "[honor] suppressed native root-ban check/dialog (b5.q.b->false, showIsRootDialog no-op)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] failed to hook native root-ban dialog", t);
        }

        installHonorMagicAdapterSafeHooks(loader);
        installHonorNearAndCrashGuardHooks(loader);
        installHonorAppMigrateUnlockHooks(loader);

        xlog(Log.INFO, "[honor] Honor Phone Clone compat hooks installed for " + HONOR_PKG, null);
    }

    /**
     * Unlocks apps marked "暂不支持迁移" (y4.a type k0() == 5 or 9) on both sender and receiver.
     * Rewriting at y4.a.I0(int) keeps UI checkbox enablement (b7.s), selection counters (u9.c),
     * and protocol packing (CloneDataAppItem.setData: compatibleApp / isBitOnly32) consistent.
     */
    private void installHonorAppMigrateUnlockHooks(final ClassLoader loader) {
        try {
            Class<?> itemCls = Class.forName("y4.a", false, loader);
            final Method pMethod = itemCls.getMethod("p");
            final Method wMethod = itemCls.getMethod("W");
            hook(itemCls.getDeclaredMethod("I0", int.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.app.unlock.i0")
                    .intercept(chain -> {
                        int type = (Integer) chain.getArg(0);
                        // 5/9: 暂不支持迁移; 2: 数据不支持迁移(isGreyApp 分支唯一来源)
                        if (type == 5 || type == 9 || type == 2) {
                            int normal = 3;
                            try {
                                Object self = chain.getThisObject();
                                long total = (Long) pMethod.invoke(self);
                                long apk = (Long) wMethod.invoke(self);
                                normal = (total - apk >= 0L) ? 3 : 4;
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed(new Object[]{normal});
                        }
                        return chain.proceed();
                    });
            // 2) u9.c field F (s1()): when false it zeroes AppSizeBean data sizes in RefreshAppDataSize
            //    and makes s1() && j9.c.v() false. Force field F = true right after construction.
            try {
                final Class<?> opCls = Class.forName("u9.c", false, loader);
                final Field fFlag = opCls.getField("F");
                for (java.lang.reflect.Constructor<?> ctor : opCls.getDeclaredConstructors()) {
                    hook(ctor).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:honor.data.flag.f")
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                try { fFlag.setBoolean(chain.getThisObject(), true); } catch (Throwable ignored) { }
                                return r;
                            });
                }
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] u9.c.F ctor hook skipped: " + t, null);
            }
            // 3) j9.c.v() -> APP_DATA_FLAG == 1. Controls b7.s.f3638u (built in adapter ctor),
            //    fragment f3639v and u9.c/i8.i "with data" checkbox flag.
            try {
                Class<?> jc = Class.forName("j9.c", false, loader);
                hook(jc.getDeclaredMethod("v"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.data.flag.appdata")
                        .intercept(chain -> Boolean.TRUE);
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] j9.c.v hook skipped: " + t, null);
            }
            // 4) BackupUtils.j0(String) (isGreyApp = !S(context).containsKey) -> do not mark third-party
            //    apps as data-non-migratable (type 2).
            try {
                Class<?> bu = Class.forName("com.hihonor.android.backup.service.utils.a", false, loader);
                hook(bu.getDeclaredMethod("j0", String.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.data.greyapp")
                        .intercept(chain -> Boolean.FALSE);
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] utils.a.j0 hook skipped: " + t, null);
            }
            // 5) Prevent t2/late pass from removing non-preload apps from trust-list / adding blockList
            //    (u9.c line ~2985: aVar.a0()==1 && aVar.s0() && !u9.a.i(aVar, ctx)).
            try {
                Class<?> us = Class.forName("u9.a", false, loader);
                Class<?> ya = Class.forName("y4.a", false, loader);
                hook(us.getDeclaredMethod("i", ya, Context.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.data.keeptrust")
                        .intercept(chain -> Boolean.TRUE);
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] u9.a.i hook skipped: " + t, null);
            }
            // 6) Final safety net on y4.a.c0(z10, ctx): its 2/3 return values are the ONLY ones treated
            //    as "app + data" by b7.s subtitle, X()/Y() data size, and O0() -> B0(c0) -> g0(exeType).
            try {
                hook(itemCls.getDeclaredMethod("c0", boolean.class, Context.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.data.c0")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            if (r instanceof Integer) {
                                int v = (Integer) r;
                                if (v == 0 || v == 1) return 3;
                            }
                            return r;
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] y4.a.c0 hook skipped: " + t, null);
            }
            // 7) g0() (field N = exeType written into CloneDataAppItem.exeType): 1 means APK-only. Map to 3.
            try {
                hook(itemCls.getDeclaredMethod("g0"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.data.exetype")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            if (r instanceof Integer && (Integer) r == 1) return 3;
                            return r;
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] y4.a.g0 hook skipped: " + t, null);
            }
            // 8) Honor-native way (no prewarm, no cache): hook PackageSizeUtils.c(ctx, pkg, userId).
            //    Original path runs first; only when it yields 0 (permission-gated on non-Honor) we
            //    synchronously query StorageStats.getDataBytes() for THIS single package via root.
            try {
                Class<?> psuCls = Class.forName("com.hihonor.android.backup.service.logic.p", false, loader);
                hook(psuCls.getDeclaredMethod("c", Context.class, String.class, int.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.data.size.psu")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            long orig = r instanceof Long ? (Long) r : 0L;
                            if (orig > 0L) return orig;
                            String pkg = (String) chain.getArg(1);
                            Long real = honorQuerySingleAppDataBytes(pkg);
                            return real != null && real >= 0L ? real : orig;
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] PackageSizeUtils.c hook skipped: " + t, null);
            }
            // 9) ControlPreloadManager's inner Runnable (m$a) skips AppSizeBean data-size query entirely
            //    when its boolean field (isHonorPhone flag) is false on non-Honor devices, feeding pre-baked
            //    0-byte AppSizeBeans straight to the list. Enable it at its c(ArrayList) step so the native
            //    flow runs GetAppDataSizeTask -> PackageSizeUtils.c -> our uncached per-package lookup.
            try {
                Class<?> preloadInner = Class.forName("com.hihonor.android.backup.service.logic.m$a", false, loader);
                final java.util.List<Field> boolFields = new java.util.ArrayList<>();
                for (Field f : preloadInner.getDeclaredFields()) {
                    if (f.getType() == boolean.class && !Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        boolFields.add(f);
                    }
                }
                hook(preloadInner.getDeclaredMethod("c", java.util.ArrayList.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.data.preload.enable")
                        .intercept(chain -> {
                            try {
                                for (Field bf : boolFields) bf.setBoolean(chain.getThisObject(), true);
                            } catch (Throwable ignored) { }
                            xlogStaticSafely("honor-size", "m$a preload data size enabled (boolFields=" + boolFields.size() + ")");
                            return chain.proceed();
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] m$a preload size hook skipped: " + t, null);
            }
            try {
                Class<?> cdApp = Class.forName(
                        "com.hihonor.android.clone.cloneprotocol.model.CloneProtDataDefine$CloneDataAppItem",
                        false, loader);
                final Field compatField = cdApp.getDeclaredField("compatibleApp");
                compatField.setAccessible(true);
                hook(cdApp.getDeclaredMethod("setCompatibleApp", boolean.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.app.unlock.compat")
                        .intercept(chain -> {
                            Object r = chain.proceed(new Object[]{Boolean.TRUE});
                            try { compatField.setBoolean(chain.getThisObject(), true); } catch (Throwable ignored) { }
                            return r;
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] compatibleApp setter hook skipped: " + t, null);
            }
            // Hide the non-Honor-only "不支持迁移微信聊天记录" static tag (tv_wechat_tips). Our root PMS
            // tar executor backs up & restores full /data/data/com.tencent.mm including chat DBs.
            try {
                Class<?> rIdCls = Class.forName("k4.h", false, loader);
                final int tvWechatTipsId = rIdCls.getField("tv_wechat_tips").getInt(null);
                Class<?> adOuter = Class.forName("b7.s", false, loader);
                Class<?> adCls = null;
                Method lMethod = null;
                for (Class<?> inner : adOuter.getDeclaredClasses()) {
                    try {
                        lMethod = inner.getDeclaredMethod("l", itemCls, boolean.class,
                                android.content.res.Resources.class, boolean.class);
                        adCls = inner;
                        break;
                    } catch (NoSuchMethodException ignored) { }
                }
                if (lMethod == null || adCls == null) {
                    lMethod = adOuter.getDeclaredMethod("l", itemCls, boolean.class,
                            android.content.res.Resources.class, boolean.class);
                    adCls = adOuter;
                }
                final java.util.List<Field> tvFields = new java.util.ArrayList<>();
                for (Class<?> c = adCls; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        if (!Modifier.isStatic(f.getModifiers())
                                && android.widget.TextView.class.isAssignableFrom(f.getType())) {
                            f.setAccessible(true);
                            tvFields.add(f);
                        }
                    }
                }
                hook(lMethod).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.wechat.hide.tip")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                for (Field tf : tvFields) {
                                    Object v = tf.get(self);
                                    if (v instanceof android.widget.TextView
                                            && ((android.view.View) v).getId() == tvWechatTipsId) {
                                        ((android.view.View) v).setVisibility(8);
                                    }
                                }
                            } catch (Throwable ignored) { }
                            return r;
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] wechat tip hide hook skipped: " + t, null);
            }
            // Ensure receiver service binding on ShowQRCodeActivity when entering from launcher with
            // entryType==0: stock BSB.onCreate / r2 skip h0() for entryType 0, leaving the respond handler
            // (v9.h field, jadx f8217d) null -> "mRespondService is null" -> stuck "connecting".
            try {
                final Class<?> sqrCls = Class.forName("com.hihonor.android.clone.activity.receiver.ShowQRCodeActivity", false, loader);
                final Class<?> v9hCls = Class.forName("v9.h", false, loader);
                Field entryField = null;
                Field v9hField = null;
                for (Class<?> c = sqrCls; c != null && c != Object.class; c = c.getSuperclass()) {
                    if (entryField == null) {
                        try { entryField = c.getDeclaredField("entryType"); entryField.setAccessible(true); } catch (Throwable ignored) { }
                    }
                    for (Field f : c.getDeclaredFields()) {
                        if (!Modifier.isStatic(f.getModifiers()) && f.getType() == v9hCls) {
                            f.setAccessible(true);
                            v9hField = f;
                            break;
                        }
                    }
                }
                final Field ef = entryField;
                final Field vf = v9hField;
                final Method h0Method = sqrCls.getMethod("h0");
                Method onResumeM = android.app.Activity.class.getDeclaredMethod("onResume");
                hook(onResumeM).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.receiver.service.bind")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                if (sqrCls.isInstance(self)) {
                                    if (ef != null && ef.getInt(self) == 0) {
                                        ef.setInt(self, 3);
                                        Object intent = self.getClass().getMethod("getIntent").invoke(self);
                                        if (intent != null) intent.getClass().getMethod("putExtra", String.class, int.class).invoke(intent, "entry_type", 3);
                                    }
                                    if (vf != null && vf.get(self) == null) {
                                        xlogStaticSafely("honor-rcv", "respond handler null at onResume -> calling h0() to bind BackupLogicService");
                                        h0Method.invoke(self);
                                    }
                                }
                            } catch (Throwable t) {
                                logStatic(Log.WARN, "[honor-rcv] service bind ensure failed: " + t, null);
                            }
                            return r;
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] receiver service bind ensure hook skipped: " + t, null);
            }
            // Skip restoring ALL sub-items inside the "系统设置" group (parent key "other", type 508)
            // on the receiver, marking each skipped item failed via native failure callback.
            // Sub-item keys are read dynamically from t9.h.z() (the 508 sub-item map, ~75 keys),
            // so no hardcoded key list is needed. Covers both e6.a and custom-implementation items.
            try {
                final Class<?> boCls = Class.forName("com.hihonor.android.backup.service.logic.BackupObject", false, loader);
                final Class<?> gcCls = Class.forName("g5.c", false, loader);
                final Method sendMsgM = findHonorSendMsgMethod(boCls);
                final java.util.Set<String> honorSysGroupKeys = new java.util.HashSet<>(java.util.Arrays.asList(
                        "other",
                        "alarm", "calendar", "notepad", "Memo", "weather", "phoneManager", "callRecorderMore",
                        "wallpaper", "gallerySettting", "calendarSetting", "bookmark", "HWlanucher", "harassment",
                        "smartcare", "soundrecorder", "camera", "fmradio", "systemUI", "baiduInput", "sns",
                        "phoneservice", "setting", "samsungNav", "samsungDarkMode", "clock", "smsSetting",
                        "parentcontrol", "vdriver", "hwKeyChain", "smartSuggestion", "HiAIDecision", "computingEngine",
                        "yoyoSuggestion", "contactsCard", "locationService", "mediamaterial", "aiPluginEngine",
                        "emergencyInformation", "videoEditor", "trustSpace", "remoteAssistance", "aImageAgent",
                        "sogouInput", "aiVoice", "searchService", "eduLauncher", "outdoorMode", "collectCenter",
                        "aiTranslate", "docService", "transGate", "magicPortal", "baiduBrowser", "quickCode",
                        "phoneServices", "fileManager", "honorLens", "honorId", "recordAssistant", "email",
                        "dataManagementServices", "desktopMyFile", "desktopSystemUI", "motionService",
                        "remoteController", "magazineUnlock", "hwIReader", "hwouc", "awareness", "linkTurbo",
                        "hiVoice", "screenRecorder", "smartSwipe", "cardCenter",
                        "huaweiBrowser", "hihonorBrowser", "honorBrowser"
                ));
                hook(boCls.getDeclaredMethod("openAndRestore", Context.class, gcCls,
                        android.os.Handler.Callback.class, Object.class, String.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.sysgroup.skip.fail")
                        .intercept(chain -> {
                            String mod = (String) chain.getArg(4);
                            // Static verified set only: never reflectively init t9.h here.
                            boolean skip = mod != null && honorSysGroupKeys.contains(mod);
                            if (skip) {
                                xlogStaticSafely("honor-setting", "skip system-setting item restore: " + mod
                                        + " -> send native fail msg & return 5 (keys=" + honorSysGroupKeys.size() + ")");
                                if (sendMsgM != null) {
                                    try {
                                        Object cb = chain.getArg(2);
                                        if (Modifier.isStatic(sendMsgM.getModifiers())) {
                                            sendMsgM.invoke(null, 5, 0, 0, cb, null);
                                        } else {
                                            sendMsgM.invoke(chain.getThisObject(), 5, 0, 0, cb, null);
                                        }
                                    } catch (Throwable t) {
                                        logStatic(Log.WARN, "[honor-setting] sendMsg(5) failed: " + t, null);
                                    }
                                }
                                return 5;
                            }
                            return chain.proceed();
                        });
                xlog(Log.INFO, "[honor] system-setting group (type 508) restore skip-fail hook installed, keys=" + honorSysGroupKeys.size(), null);
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] system-setting skip hook skipped: " + t, null);
            }
            // Keep Honor's ENTIRE original SMS restore flow (k6.b.onRestore -> k6.d subkeys: dedup hash set,
            // field cleaning P/Q/R, thread mapping F, batching, subKeyCurCount progress, callbacks, return codes).
            // Only substitute root for the final ContentProvider applyBatch write that fails on non-Honor ROMs
            // because Honor is not the default SMS app / lacks system signature: k6.d's SMS subkey g(Context, ArrayList).
            try {
                // 1) R(ContentValues) calls k6.d.C(int) -> com.hihonor.android.telephony.SubscriptionManagerEx.getSubId
                //    whenever Android SDK >= 34 (b5.z.r()). On non-Honor ROMs SubscriptionManagerEx does not exist and
                //    throws NoClassDefFoundError (an Error, NOT caught by original catch(Exception)), killing SMS
                //    restore silently on the very first row (stuck forever at 1/371). Keep sub_id unmapped on non-Honor.
                Class<?> smsOuter = Class.forName("k6.d", false, loader);
                hook(smsOuter.getDeclaredMethod("C", int.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.sms.subid.map")
                        .intercept(chain -> chain.getArg(0));

                // 2) Root-substitute only the non-default-SMS-app batch write g(Context, ArrayList) in SMS subkey b.
                //    Everything above (dedup, field cleaning, F() thread mapping, 50-row batching, progress) is original.
                Class<?> smsSubCls = null;
                try { smsSubCls = Class.forName("k6.d$b", false, loader); } catch (Throwable ignored) { }
                Method gm = null;
                if (smsSubCls != null) {
                    try {
                        gm = smsSubCls.getDeclaredMethod("g", Context.class, java.util.ArrayList.class);
                        if (gm.getReturnType() != android.content.ContentProviderResult[].class) gm = null;
                    } catch (Throwable ignored) { gm = null; }
                }
                if (gm == null) {
                    for (Class<?> inner : smsOuter.getDeclaredClasses()) {
                        try {
                            Method m = inner.getDeclaredMethod("g", Context.class, java.util.ArrayList.class);
                            if (m.getReturnType() == android.content.ContentProviderResult[].class) { gm = m; break; }
                        } catch (Throwable ignored) { }
                    }
                }
                if (gm != null) {
                    hook(gm)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:honor.sms.batch.root")
                            .intercept(chain -> {
                                @SuppressWarnings("unchecked")
                                java.util.ArrayList<Object> ops = (java.util.ArrayList<Object>) chain.getArg(1);
                                int n = ops == null ? 0 : ops.size();
                                boolean[] okOut = new boolean[n];
                                int applied = rootApplyBatchVerbose(ops, "sms", okOut);
                                android.content.ContentProviderResult[] out = new android.content.ContentProviderResult[n];
                                for (int i = 0; i < n; i++) {
                                    out[i] = new android.content.ContentProviderResult(okOut[i] ? Uri.parse("content://sms") : null);
                                }
                                xlogStaticSafely("honor-sms", "root applyBatch for original SMS restore: applied=" + applied + "/" + n);
                                return out;
                            });
                    xlog(Log.INFO, "[honor] SMS C(int) subid guard + SMS subkey g() root applyBatch installed (" + gm.getDeclaringClass().getName() + ")", null);
                } else {
                    xlog(Log.WARN, "[honor] SMS subkey g() still not matched", null);
                }
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] SMS batch/subid root hook failed: " + t, null);
            }
            // App restore pre/post cleanup calls ActivityManager.forceStopPackage() which throws SecurityException
            // (needs system signature FORCE_STOP_PACKAGES) on non-Honor ROMs, aborting openAndRestore before any
            // module completion callback is sent. Keep original call site/timing, only execute with root.
            try {
                Class<?> amCls = android.app.ActivityManager.class;
                int hookedAm = 0;
                for (Method m : amCls.getDeclaredMethods()) {
                    if ("forceStopPackage".equals(m.getName()) && m.getParameterCount() == 1
                            && m.getParameterTypes()[0] == String.class) {
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:honor.forcestop.root")
                                .intercept(chain -> {
                                    String pkg = (String) chain.getArg(0);
                                    if (pkg == null || pkg.length() == 0) return null;
                                    SuResult sr = suExecOneShot("am force-stop " + shQuote(pkg) + " 2>&1", 15000L);
                                    xlogStaticSafely("honor-app", "root am force-stop " + pkg + " code=" + sr.code);
                                    return null;
                                });
                        hookedAm++;
                    } else if ("forceStopPackageAsUser".equals(m.getName()) && m.getParameterCount() == 2
                            && m.getParameterTypes()[0] == String.class) {
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:honor.forcestop.user.root")
                                .intercept(chain -> {
                                    String pkg = (String) chain.getArg(0);
                                    int u = ((Integer) chain.getArg(1)).intValue();
                                    if (pkg == null || pkg.length() == 0) return null;
                                    SuResult sr = suExecOneShot("am force-stop --user " + u + " " + shQuote(pkg) + " 2>&1", 15000L);
                                    xlogStaticSafely("honor-app", "root am force-stop user=" + u + " " + pkg + " code=" + sr.code);
                                    return null;
                                });
                        hookedAm++;
                    }
                }
                // Protect a6.f.openAndRestore so unexpected permission exceptions cannot silently kill the
                // restore worker without reporting (which hung UI at 0%). On exception, report native failure.
                Class<?> appImpCls = Class.forName("a6.f", false, loader);
                Class<?> gcClsA = Class.forName("g5.c", false, loader);
                final Method appSendMsgM = findHonorSendMsgMethod(
                        Class.forName("com.hihonor.android.backup.service.logic.BackupObject", false, loader));
                hook(appImpCls.getDeclaredMethod("openAndRestore", Context.class, gcClsA,
                        android.os.Handler.Callback.class, Object.class, String.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.app.restore.throwguard")
                        .intercept(chain -> {
                            try {
                                return chain.proceed();
                            } catch (Throwable t) {
                                String mod = (String) chain.getArg(4);
                                logStatic(Log.ERROR, "[honor-app] openAndRestore(" + mod + ") threw, report native fail: " + t, null);
                                android.os.Handler.Callback cb = (android.os.Handler.Callback) chain.getArg(2);
                                if (appSendMsgM != null) {
                                    try {
                                        if (Modifier.isStatic(appSendMsgM.getModifiers())) appSendMsgM.invoke(null, 5, 0, 0, cb, null);
                                        else appSendMsgM.invoke(chain.getThisObject(), 5, 0, 0, cb, null);
                                    } catch (Throwable ignored) { }
                                }
                                return 5;
                            }
                        });
                xlog(Log.INFO, "[honor] forceStopPackage->root (" + hookedAm + ") + app openAndRestore throw guard installed", null);
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] forceStopPackage root hook failed: " + t, null);
            }
            // Non-MagicOS ROMs make o4.c.u replace layouts with legacy "cp3_" variants which lack the
            // card/fragment Views that current code binds (e.g. NewPhoneExecuteActivity.c5 item_layout
            // NPE). Force the modern layout resource id (3rd arg) just like MagicOS 3/4+.
            try {
                Class<?> uiUtil = Class.forName("o4.c", false, loader);
                hook(uiUtil.getDeclaredMethod("u", Context.class, String.class, int.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.layout.modern")
                        .intercept(chain -> chain.getArg(2));
                xlog(Log.INFO, "[honor] forced modern layout resource ids (o4.c.u -> i10, no cp3 downgrade)", null);
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] o4.c.u modern layout hook skipped: " + t, null);
            }
            // Non-MagicOS theme lacks windowActionBar, so getActionBar() stays null even after
            // BaseActivity.initToolBar() calls setActionBar(Toolbar). Later NewPhoneExecuteActivity.t4()
            // (on start restoring app data) dereferences this.actionBar.setTitle -> main process crash
            // and auto-restart back to SelectOldPhoneActivity. Supply a per-activity SafeActionBar.
            try {
                final java.util.Map<Activity, SafeActionBar> abMap =
                        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Activity, SafeActionBar>());
                hook(Activity.class.getDeclaredMethod("getActionBar"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.getactionbar.nonnull")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            if (r != null) return r;
                            Activity act = (Activity) chain.getThisObject();
                            SafeActionBar sab = abMap.get(act);
                            if (sab == null) {
                                sab = new SafeActionBar(act);
                                abMap.put(act, sab);
                            }
                            return sab;
                        });
                // Belt-and-suspenders: directly guard the BaseActivity.actionBar field and t4() UI refresh
                // so a null field can never kill the main process during app-data restore.
                Class<?> npeaCls = Class.forName("com.hihonor.android.clone.activity.receiver.NewPhoneExecuteActivity", false, loader);
                hook(npeaCls.getDeclaredMethod("initTitleView"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.npea.inittitle.ab")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            honorEnsureActionBarField((Activity) chain.getThisObject());
                            return r;
                        });
                hook(npeaCls.getDeclaredMethod("t4"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.npea.t4.guard")
                        .intercept(chain -> {
                            honorEnsureActionBarField((Activity) chain.getThisObject());
                            try {
                                return chain.proceed();
                            } catch (Throwable t) {
                                logStatic(Log.WARN, "[honor-ab] swallowed t4 exception: " + t, null);
                                return null;
                            }
                        });
                hook(npeaCls.getDeclaredMethod("l6"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.npea.l6.guard")
                        .intercept(chain -> {
                            honorEnsureActionBarField((Activity) chain.getThisObject());
                            try {
                                return chain.proceed();
                            } catch (Throwable t) {
                                logStatic(Log.WARN, "[honor-ab] swallowed l6 exception: " + t, null);
                                return null;
                            }
                        });
                xlog(Log.INFO, "[honor] getActionBar non-null fallback + t4/l6 guard installed", null);
            } catch (Throwable t) {
                xlog(Log.WARN, "[honor] getActionBar hook skipped: " + t, null);
            }
            xlog(Log.INFO, "[honor] unlocked unsupported-migration app types (k0 5/9 -> 3/4)", null);
        } catch (Throwable t) {
            xlog(Log.ERROR, "[honor] failed to install app migrate unlock hook", t);
        }
    }

    private static Method findHonorSendMsgMethod(Class<?> boCls) {
        for (Method m : boCls.getDeclaredMethods()) {
            if ("sendMsg".equals(m.getName()) && m.getParameterCount() == 5
                    && m.getParameterTypes()[0] == int.class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static final java.util.concurrent.Semaphore HONOR_SIZE_SEM = new java.util.concurrent.Semaphore(6);

    /** Uncached, synchronous single-package StorageStats.getDataBytes() lookup via root app_process. */
    private static Long honorQuerySingleAppDataBytes(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        boolean acquired = false;
        try {
            HONOR_SIZE_SEM.acquire();
            acquired = true;
            String modApk = null;
            try {
                modApk = RootSmsWriter.class.getProtectionDomain().getCodeSource().getLocation().getPath();
            } catch (Throwable ignored) { }
            if (modApk == null || !new File(modApk).exists()) {
                Context ctx = appContext;
                if (ctx != null) {
                    try { modApk = ctx.getPackageManager().getApplicationInfo("io.github.luoyangshovel.migratetome", 0).sourceDir; } catch (Throwable ignored) { }
                }
            }
            if (modApk == null || !new File(modApk).exists()) return null;
            String helperApk = "/data/local/tmp/mtm_root_writer.apk";
            String cmd = "if [ ! -f " + shQuote(helperApk) + " ] || [ \"$(stat -c %s " + shQuote(helperApk)
                    + " 2>/dev/null)\" != \"$(stat -c %s " + shQuote(modApk) + " 2>/dev/null)\" ]; then cp "
                    + shQuote(modApk) + " " + shQuote(helperApk) + "; chmod 644 " + shQuote(helperApk) + "; fi; "
                    + "app_process -Djava.class.path=" + shQuote(helperApk)
                    + " /system/bin io.github.luoyangshovel.migratetome.RootAppDataSize " + shQuote(pkg) + " 2>&1";
            SuResult sr = suExecOneShot(cmd, 20000L);
            if (sr.out != null) {
                for (String line : sr.out.split("\n")) {
                    String s = line.trim();
                    if (s.startsWith("MTM_SIZE_ONE=")) {
                        return Long.parseLong(s.substring("MTM_SIZE_ONE=".length()).trim());
                    }
                }
            }
            return null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (acquired) HONOR_SIZE_SEM.release();
        }
    }

    private static void honorNotifyPmsCallback(Object cb, int sid, int tid, int status, String extra) {
        try {
            Method cm = cb.getClass().getMethod("onTaskStatusChanged", int.class, int.class, int.class, String.class);
            cm.setAccessible(true);
            cm.invoke(cb, sid, tid, status, extra);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[honor-pms] callback onTaskStatusChanged failed status=" + status, t);
        }
    }

    private static java.util.List<String> honorSplitCmd(String cmd) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        if (cmd == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)").matcher(cmd);
        while (m.find()) {
            String v = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
            if (!v.isEmpty()) out.add(v);
        }
        return out;
    }

    private static String honorStripSlash(String s) {
        if (s == null) return "";
        while (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /**
     * Hooks MagicSDKApiAdapter methods whose bytecode directly references MagicOS/EMUI-only framework
     * classes (both isUseNewApi() branches reference missing classes -> NoClassDefFoundError on LG).
     */
    private void installHonorMagicAdapterSafeHooks(ClassLoader loader) {
        int count = 0;
        try {
            Class<?> adapter = Class.forName("com.honor.flavor.adapter.MagicSDKApiAdapter", false, loader);
            Set<String> voidMethods = new java.util.HashSet<>(java.util.Arrays.asList(
                    "maybeCloseDataSaverMode", "removeWifiRestrict", "addHwFlags", "addHwIntentFlag",
                    "setAppbarBackground", "setCustomTitle", "setEndIcon", "setStartIcon",
                    "setDisplaySideMode", "setWindowRecordableFlag", "reportToHiView",
                    "registerThermalCallback", "startUserInBackground", "setTcpPara"));
            Set<String> falseMethods = new java.util.HashSet<>(java.util.Arrays.asList(
                    "isWifiRestricted", "isMagic11", "isNavigationBarVisible", "isPcCastMode",
                    "isIsolatedStorageApp", "isClonedProfile", "isUltiMate", "isReportSuccess", "setVibratorEx"));
            Set<String> zeroIntMethods = new java.util.HashSet<>(java.util.Arrays.asList(
                    "getMagic4PrimaryColor", "getSuggestionForegroundColorStyle"));
            for (final Method m : adapter.getDeclaredMethods()) {
                final String n = m.getName();
                final Class<?>[] pt = m.getParameterTypes();
                final String mode;
                if (voidMethods.contains(n) && m.getReturnType() == void.class) mode = "void";
                else if (falseMethods.contains(n) && m.getReturnType() == boolean.class) mode = "false";
                else if (zeroIntMethods.contains(n) && m.getReturnType() == int.class) mode = "int";
                else if ("getSafeInsets".equals(n) && m.getReturnType() == android.graphics.Rect.class) mode = "rect";
                else if ("getSplitDependencies".equals(n) && m.getReturnType() == android.util.SparseArray.class) mode = "sparse";
                else if ("getIAwareSdkService".equals(n) || "getUserHandleExAll".equals(n)) mode = "null";
                else if ("translateAppToSystemByName".equals(n) && m.getReturnType() == String.class) mode = "arg0";
                else if ("newExternalStorageFile".equals(n) && m.getReturnType() == File.class) mode = "file";
                else if ("newExternalStorageFileInputStream".equals(n)) mode = "fis";
                else if ("newExternalStorageFileOutputStream".equals(n)) mode = "fos";
                else continue;
                hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:honor.msa.safe." + n + "." + count)
                        .intercept(chain -> {
                            switch (mode) {
                                case "void": return null;
                                case "false": return Boolean.FALSE;
                                case "int": return 0;
                                case "rect": return new android.graphics.Rect();
                                case "sparse": return new android.util.SparseArray<>();
                                case "null": return null;
                                case "arg0": return chain.getArg(0);
                                case "file":
                                    Object a0 = chain.getArg(0);
                                    if (pt.length >= 2) {
                                        Object a1 = chain.getArg(1);
                                        if (a0 instanceof File) return new File((File) a0, String.valueOf(a1));
                                        if (a1 != null) return new File(String.valueOf(a0), String.valueOf(a1));
                                    }
                                    return new File(String.valueOf(a0));
                                case "fis":
                                    return chain.getArg(0) instanceof File
                                            ? new FileInputStream((File) chain.getArg(0))
                                            : new FileInputStream(String.valueOf(chain.getArg(0)));
                                case "fos":
                                    return chain.getArg(0) instanceof File
                                            ? new FileOutputStream((File) chain.getArg(0))
                                            : new FileOutputStream(String.valueOf(chain.getArg(0)));
                                default: return chain.proceed();
                            }
                        });
                count++;
            }
            xlog(Log.INFO, "[honor] installed MagicSDKApiAdapter missing-class safe hooks (" + count + " methods)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] MagicSDKApiAdapter safe hooks failed after " + count, t);
        }
    }

    /** Disables Honor Nearby SDK AP path (m9.e) and swallows non-main-thread LinkageError to save process. */
    private static boolean HONOR_GUARD_HOOKS_INSTALLED = false;

    private void installHonorNearAndCrashGuardHooks(ClassLoader loader) {
        try {
            Class<?> nearbyUtil = Class.forName("m9.e", false, loader);
            // m9.e.h() returns "nearby adapter == null" -> callers use plain local SoftAP instead of Honor Nearby SDK.
            hook(nearbyUtil.getDeclaredMethod("h"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.nearby.forceLocalAp")
                    .intercept(chain -> Boolean.TRUE);
            hook(nearbyUtil.getDeclaredMethod("i"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.nearby.noInit")
                    .intercept(chain -> null);
            xlog(Log.INFO, "[honor] forced local SoftAP path instead of Honor Nearby SDK (m9.e.h->true)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] m9.e nearby hooks failed", t);
        }

        if (HONOR_GUARD_HOOKS_INSTALLED) return;
        HONOR_GUARD_HOOKS_INSTALLED = true;
        try {
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                if (e instanceof LinkageError && t != Looper.getMainLooper().getThread()) {
                    logStatic(Log.ERROR, "[honor-guard] swallowed background LinkageError on thread "
                            + t.getName() + " (kept process alive): " + e, e);
                    return;
                }
                if (prev != null) prev.uncaughtException(t, e);
            });
            xlog(Log.INFO, "[honor] installed background LinkageError guard", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor] failed to install LinkageError guard", t);
        }
    }

    /**
     * Loads the bundled android.os.IBackupSessionCallback stub DEX into the target process and appends its
     * dexElements to the target PathClassLoader. Must run before MagicSDKApiAdapter/h5.l/logic.o/v6.j load.
     */
    private void installHonorPmsStubDex(ClassLoader loader) {
        try {
            try {
                Class.forName("android.os.IBackupSessionCallback", false, loader);
                return; // ROM already provides this AIDL interface
            } catch (Throwable ignored) {
            }
            try {
                Class<?> vmrt = Class.forName("dalvik.system.VMRuntime");
                Object rt = vmrt.getMethod("getRuntime").invoke(null);
                vmrt.getMethod("setHiddenApiExemptions", String[].class).invoke(rt, (Object) new String[]{"L"});
            } catch (Throwable ignored) {
            }

            android.content.pm.ApplicationInfo moduleAi = getModuleApplicationInfo();
            if (moduleAi == null || moduleAi.sourceDir == null) {
                xlog(Log.ERROR, "[honor-pms] module sourceDir unavailable; cannot load IBackupSessionCallback stub", null);
                return;
            }
            byte[] dexBytes;
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(moduleAi.sourceDir)) {
                java.util.zip.ZipEntry ze = zf.getEntry("assets/honor_pms_stub.dex");
                if (ze == null) {
                    xlog(Log.ERROR, "[honor-pms] assets/honor_pms_stub.dex missing in module APK", null);
                    return;
                }
                try (InputStream is = zf.getInputStream(ze)) {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                    dexBytes = bos.toByteArray();
                }
            }

            // InMemoryDexClassLoader avoids ART's "writable dex file not allowed" check on app-written files.
            dalvik.system.InMemoryDexClassLoader stubLoader = new dalvik.system.InMemoryDexClassLoader(
                    java.nio.ByteBuffer.wrap(dexBytes), loader);

            Field pathListF = Class.forName("dalvik.system.BaseDexClassLoader").getDeclaredField("pathList");
            pathListF.setAccessible(true);
            Object targetPl = pathListF.get(loader);
            Object stubPl = pathListF.get(stubLoader);
            Field elF = Class.forName("dalvik.system.DexPathList").getDeclaredField("dexElements");
            elF.setAccessible(true);
            Object[] orig = (Object[]) elF.get(targetPl);
            Object[] add = (Object[]) elF.get(stubPl);
            Object[] merged = (Object[]) java.lang.reflect.Array.newInstance(
                    orig.getClass().getComponentType(), orig.length + add.length);
            System.arraycopy(orig, 0, merged, 0, orig.length);
            System.arraycopy(add, 0, merged, orig.length, add.length);
            elF.set(targetPl, merged);
            HONOR_PMS_STUB_LOADER = stubLoader;

            Class<?> cbCls = Class.forName("android.os.IBackupSessionCallback", true, loader);
            Class<?> stubCls = Class.forName("android.os.IBackupSessionCallback$Stub", false, loader);
            xlog(Log.INFO, "[honor-pms] injected IBackupSessionCallback stub OK: cb=" + cbCls
                    + " stub=" + stubCls + " dexLen=" + dexBytes.length, null);
        } catch (Throwable t) {
            xlog(Log.ERROR, "[honor-pms] failed to inject IBackupSessionCallback stub dex", t);
        }
    }

    /** Unlocks Honor Phone Clone's native two-button home ("旧设备" + "新设备") on non-Honor ROMs. */
    private void installHonorDualRoleHooks(final ClassLoader loader) {
        try {
            final Class<?> actCls = Class.forName(
                    "com.hihonor.android.clone.activity.sender.ChooseReceiveSendActivity", false, loader);
            hook(actCls.getDeclaredMethod("m1"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.role.m1")
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            if (chain.getThisObject() instanceof Activity) {
                                honorShowDualRoleHome((Activity) chain.getThisObject(), true);
                            }
                        } catch (Throwable t) {
                            xlog(Log.WARN, "[honor-role] m1 post-ui adjust failed", t);
                        }
                        return r;
                    });
            hook(actCls.getDeclaredMethod("onResume"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:honor.role.onresume")
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            if (chain.getThisObject() instanceof Activity) {
                                Activity act = (Activity) chain.getThisObject();
                                int welcomeId = honorResId(act, "welcome_fragment");
                                View welcome = welcomeId != 0 ? act.findViewById(welcomeId) : null;
                                if (welcome == null || welcome.getVisibility() != View.VISIBLE) {
                                    honorShowDualRoleHome(act, false);
                                }
                            }
                        } catch (Throwable ignored) { }
                        return r;
                    });
            xlog(Log.INFO, "[honor-role] installed dual-role home hooks (m1/onResume)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[honor-role] failed to install dual-role hooks", t);
        }
    }

    private static int honorResId(Activity act, String name) {
        try {
            return act.getResources().getIdentifier(name, "id", HONOR_PKG);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void honorSetViewVis(Activity act, String name, int vis) {
        int id = honorResId(act, name);
        if (id == 0) return;
        View v = act.findViewById(id);
        if (v != null && v.getVisibility() != vis) v.setVisibility(vis);
    }

    private static void honorShowDualRoleHome(Activity act, boolean forceAll) {
        honorSetViewVis(act, "ll_infos_all", View.VISIBLE);
        honorSetViewVis(act, "titlebar_layout", View.VISIBLE);
        honorSetViewVis(act, "scrollView_home", View.VISIBLE);
        honorSetViewVis(act, "scrollView_third", View.GONE);
        honorSetViewVis(act, "ll_old_phone_clone", View.GONE);
        honorSetViewVis(act, "top_tips_third_phone", View.GONE);
        honorSetViewVis(act, "ll_old_new_phone", View.VISIBLE);
        honorSetViewVis(act, "ll_old_phone", View.VISIBLE);
        honorSetViewVis(act, "ll_new_phone", View.VISIBLE);
        honorSetViewVis(act, "iv_more_third", View.VISIBLE);
        if (forceAll) honorSetViewVis(act, "welcome_fragment", View.GONE);
        int[] ids = {honorResId(act, "ll_old_phone"), honorResId(act, "ll_new_phone")};
        for (int id : ids) {
            if (id == 0) continue;
            View v = act.findViewById(id);
            if (v != null) {
                v.setEnabled(true);
                v.setClickable(true);
            }
        }
    }

    /** Reads STA IP/gateway from DhcpInfo without hidden Formatter.formatIpAddress(int). */
    private static String honorDhcpIp(Object wifiUnit, boolean gateway) {
        try {
            for (Field f : wifiUnit.getClass().getDeclaredFields()) {
                if (f.getType() == WifiManager.class) {
                    f.setAccessible(true);
                    WifiManager wm = (WifiManager) f.get(wifiUnit);
                    if (wm != null) {
                        android.net.DhcpInfo di = wm.getDhcpInfo();
                        int v = di != null ? (gateway ? di.gateway : di.ipAddress) : 0;
                        if (v != 0) {
                            return (v & 0xff) + "." + ((v >> 8) & 0xff) + "." + ((v >> 16) & 0xff) + "." + ((v >> 24) & 0xff);
                        }
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String honorStaGatewayIp(Object wifiUnit) {
        return honorDhcpIp(wifiUnit, true);
    }

    /** Runs the exact ContentProviderOperation list through RootSmsWriter as root and records per-op success. */
    private static int rootApplyBatchVerbose(java.util.ArrayList<Object> ops, String authority, boolean[] okOut) {
        Context ctx = appContext;
        if (ctx == null || ops == null || ops.isEmpty()) return 0;
        File tmp = new File(ctx.getCacheDir(), "mtm_hbatch_" + System.nanoTime() + ".par");
        try {
            Parcel p = Parcel.obtain();
            p.writeTypedList((java.util.List) ops);
            byte[] data = p.marshall();
            p.recycle();
            FileOutputStream fos = new FileOutputStream(tmp);
            fos.write(data);
            fos.close();
            tmp.setReadable(true, false);
            ctx.getCacheDir().setReadable(true, false);
            ctx.getCacheDir().setExecutable(true, false);

            String modApk = null;
            try { modApk = RootSmsWriter.class.getProtectionDomain().getCodeSource().getLocation().getPath(); } catch (Throwable ignored) { }
            if (modApk == null || !new File(modApk).exists()) {
                try { modApk = ctx.getPackageManager().getApplicationInfo("io.github.luoyangshovel.migratetome", 0).sourceDir; } catch (Throwable ignored) { }
            }
            if (modApk == null || !new File(modApk).exists()) return 0;
            String helperApk = "/data/local/tmp/mtm_root_writer.apk";
            String inRoot = "/data/local/tmp/mtm_hbatch_" + System.nanoTime() + ".par";
            StringBuilder cmd = new StringBuilder();
            cmd.append("if [ ! -f ").append(shQuote(helperApk)).append(" ] || [ \"$(stat -c %s ").append(shQuote(helperApk))
                    .append(" 2>/dev/null)\" != \"$(stat -c %s ").append(shQuote(modApk)).append(" 2>/dev/null)\" ]; then cp ")
                    .append(shQuote(modApk)).append(' ').append(shQuote(helperApk)).append("; chmod 644 ").append(shQuote(helperApk))
                    .append("; fi; ");
            cmd.append("cp ").append(shQuote(tmp.getAbsolutePath())).append(' ').append(shQuote(inRoot))
                    .append(" && chmod 644 ").append(shQuote(inRoot)).append(" && ");
            cmd.append("app_process -Djava.class.path=").append(shQuote(helperApk))
                    .append(" /system/bin io.github.luoyangshovel.migratetome.RootSmsWriter ").append(shQuote(inRoot))
                    .append(' ').append(authority).append(" verbose");
            cmd.append("; rm -f ").append(shQuote(inRoot));
            SuResult sr = suExecOneShot(cmd.toString(), 60000L);
            String outStr = sr.out == null ? "" : sr.out;
            int applied = 0;
            boolean foundResult = false;
            for (String line : outStr.split("\n")) {
                String l = line.trim();
                if (l.startsWith("MTM_SMS_OK=") && okOut != null) {
                    String body = l.substring("MTM_SMS_OK=".length()).trim();
                    if (!body.isEmpty()) {
                        for (String idxStr : body.split(",")) {
                            try {
                                int idx = Integer.parseInt(idxStr.trim());
                                if (idx >= 0 && idx < okOut.length) okOut[idx] = true;
                            } catch (Throwable ignored) { }
                        }
                    }
                } else if (l.startsWith("MTM_SMS_RESULT=")) {
                    foundResult = true;
                    String val = l.substring("MTM_SMS_RESULT=".length()).trim();
                    int slash = val.indexOf('/');
                    try { applied = Integer.parseInt(slash >= 0 ? val.substring(0, slash).trim() : val); } catch (Throwable ignored) { }
                } else if (l.startsWith("MTM_SMS_WARN=")) {
                    xlogStaticSafely("honor-sms", l);
                }
            }
            if (!foundResult) {
                logStatic(Log.WARN, "[honor-sms] root helper no result, code=" + sr.code
                        + " out=" + outStr.substring(0, Math.min(300, outStr.length())), null);
            }
            return applied;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[honor-sms] rootApplyBatchVerbose exception", t);
            return 0;
        } finally {
            tmp.delete();
        }
    }

    private static void honorEnsureActionBarField(Activity act) {
        if (act == null) return;
        // Do NOT call getDeclaredFields() here: class fields reference missing MagicOS types
        // (e.g. com.hihonor.android.app.IHwActivityNotifierEx) which makes bulk field resolution
        // throw NoClassDefFoundError. Look up the exact field name per class in hierarchy instead.
        for (Class<?> c = act.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField("actionBar");
                if (!Modifier.isStatic(f.getModifiers()) && f.getType() == android.app.ActionBar.class) {
                    f.setAccessible(true);
                    if (f.get(act) == null) {
                        f.set(act, new SafeActionBar(act));
                        xlogStaticSafely("honor-ab", "filled null actionBar field on " + c.getSimpleName());
                    }
                    return;
                }
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable t) {
                logStatic(Log.WARN, "[honor-ab] ensure field on " + c.getName() + " failed: " + t, null);
            }
        }
    }

    /** Finds the SoftAP interface IPv4 (not STA wlan0 home Wi-Fi IP) for Dftp/FTP server binding. */
    private static String honorHotspotLocalIp() {
        try {
            String staIp = null;
            Context ctx = appContext;
            if (ctx != null) {
                WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    android.net.DhcpInfo di = wm.getDhcpInfo();
                    if (di != null && di.ipAddress != 0) {
                        int v = di.ipAddress;
                        staIp = (v & 0xff) + "." + ((v >> 8) & 0xff) + "." + ((v >> 16) & 0xff) + "." + ((v >> 24) & 0xff);
                    }
                }
            }
            String bestApPrefix = null;
            String bestWlanOther = null;
            String bestAnyPrivate = null;
            java.util.Enumeration<java.net.NetworkInterface> nis = java.net.NetworkInterface.getNetworkInterfaces();
            if (nis == null) return staIp;
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() != null ? ni.getName() : ni.getDisplayName();
                if (name == null) continue;
                String lname = name.toLowerCase(java.util.Locale.US);
                boolean isApName = lname.startsWith("ap") || lname.startsWith("softap") || lname.startsWith("swlan");
                boolean isWlan = lname.startsWith("wlan");
                if (!isApName && !isWlan) continue;
                java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress a = addrs.nextElement();
                    if (!(a instanceof java.net.Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip == null || ip.equals(staIp)) continue;
                    boolean priv = ip.startsWith("10.") || ip.startsWith("192.168.") || ip.startsWith("172.");
                    if (isApName && priv) { bestApPrefix = ip; break; }
                    if (isWlan && priv && bestWlanOther == null) bestWlanOther = ip;
                    if (bestAnyPrivate == null) bestAnyPrivate = ip;
                }
                if (bestApPrefix != null) break;
            }
            String chosen = bestApPrefix != null ? bestApPrefix : (bestWlanOther != null ? bestWlanOther : bestAnyPrivate);
            xlogStaticSafely("honor-ap", "dftp local IP resolved=" + chosen + " (staIp=" + staIp + ")");
            return chosen;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[honor-ap] honorHotspotLocalIp failed: " + t, null);
            return null;
        }
    }

    /** Root STA connect (`cmd wifi connect-network`) -> Honor m9.a(successFlag, gatewayIp) and binds network. */
    private static Object honorRootJoinSta(String ssid, String pass, ClassLoader loader) {
        String cleanSsid = ssid;
        while (cleanSsid.startsWith("\"") && cleanSsid.endsWith("\"") && cleanSsid.length() >= 2) {
            cleanSsid = cleanSsid.substring(1, cleanSsid.length() - 1);
        }
        String enc = (pass == null || pass.isEmpty()) ? "open" : "wpa2";
        StringBuilder sb = new StringBuilder();
        // 1) Tear down current Wi-Fi completely so stale home-Wi-Fi IP (e.g. 192.168.2.x) and default route
        //    on wlan0 are removed before connect-network (which is async) runs.
        sb.append("cmd wifi stop-softap >/dev/null 2>&1; ");
        sb.append("cmd wifi set-wifi-enabled disabled >/dev/null 2>&1; ");
        sb.append("j=0; while [ $j -lt 12 ]; do ");
        sb.append("OLDIP=$(ip -4 -o addr show dev wlan0 2>/dev/null | grep 'inet '); ");
        sb.append("if [ -z \"$OLDIP\" ]; then break; fi; sleep 0.3; j=$((j+1)); done; ");
        sb.append("cmd wifi set-wifi-enabled enabled >/dev/null 2>&1; sleep 1.2; ");
        // 2) Connect target hotspot and wait until wlan0 is ACTUALLY associated to this SSID with IP+GW.
        sb.append("TS=").append(shQuote(cleanSsid)).append("; ");
        sb.append("cmd wifi connect-network ").append(shQuote(cleanSsid)).append(' ').append(enc);
        if (pass != null && !pass.isEmpty()) sb.append(' ').append(shQuote(pass));
        sb.append(" >/dev/null 2>&1; IP=\"\"; GW=\"\"; i=0; while [ $i -lt 45 ]; do ");
        sb.append("iw dev wlan0 set power_save off 2>/dev/null; ");
        sb.append("CUR=$(cmd wifi status 2>/dev/null | grep 'Wifi is connected to' | head -1); ");
        sb.append("IP=$(ip -4 -o addr show dev wlan0 2>/dev/null | grep 'inet ' | head -1 | awk '{print $4}' | cut -d/ -f1); ");
        sb.append("GW=$(ip route show table all 2>/dev/null | grep 'default via' | grep 'dev wlan0' | head -1 | awk '{print $3}'); ");
        sb.append("SUB=$(echo \"$IP\" | cut -d. -f1-3); ");
        sb.append("GSUB=$(echo \"$GW\" | cut -d. -f1-3); ");
        // Only accept once SSID matches target AND gateway belongs to the same /24 subnet as our IP.
        sb.append("case \"$CUR\" in *\"$TS\"*) if [ -n \"$IP\" ] && [ -n \"$GW\" ] && [ \"$SUB\" = \"$GSUB\" ]; then break; fi ;; esac; ");
        sb.append("IP=\"\"; GW=\"\"; sleep 0.5; i=$((i+1)); done; ");
        sb.append("if [ -n \"$IP\" ]; then ");
        sb.append("if [ -z \"$GW\" ]; then GW=$(ip route show table wlan0 2>/dev/null | grep 'default via' | head -1 | awk '{print $3}'); fi; ");
        sb.append("echo \"MTM_STA_IP=$IP\"; echo \"MTM_STA_GW=$GW\"; fi");
        SuResult sr = suExecOneShot(sb.toString(), 45000L);
        String gw = null;
        String ip = null;
        if (sr.out != null) {
            for (String line : sr.out.split("\n")) {
                String s = line.trim();
                if (s.startsWith("MTM_STA_GW=")) gw = s.substring("MTM_STA_GW=".length()).trim();
                else if (s.startsWith("MTM_STA_IP=")) ip = s.substring("MTM_STA_IP=".length()).trim();
            }
        }
        xlogStaticSafely("honor-sta", "root join ssid=" + cleanSsid + " gw=" + gw + " ip=" + ip + " code=" + sr.code);
        boolean joined = ip != null && !ip.isEmpty() && gw != null && !gw.isEmpty();
        if (joined) {
            // Bind process ONLY to the Network whose LinkProperties has the exact new hotspot IPv4.
            try {
                Context ctx = appContext;
                if (ctx != null) {
                    android.net.ConnectivityManager cm =
                            (android.net.ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                    if (cm != null) {
                        android.net.Network best = null;
                        for (android.net.Network n : cm.getAllNetworks()) {
                            android.net.LinkProperties lp = cm.getLinkProperties(n);
                            if (lp == null || lp.getInterfaceName() == null
                                    || !lp.getInterfaceName().startsWith("wlan")) continue;
                            for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                                if (la.getAddress() != null && ip.equals(la.getAddress().getHostAddress())) {
                                    best = n;
                                    break;
                                }
                            }
                            if (best != null) break;
                        }
                        if (best != null) {
                            cm.bindProcessToNetwork(best);
                            xlogStaticSafely("honor-sta", "bound process to hotspot Network " + best + " ip=" + ip);
                        } else {
                            xlogStaticSafely("honor-sta", "no Network matched new ip=" + ip + " (skip process bind)");
                        }
                    }
                }
            } catch (Throwable t) {
                logStatic(Log.WARN, "[honor-sta] bindProcessToNetwork failed: " + t, null);
            }
        }
        try {
            Class<?> aCls = Class.forName("m9.a", true, loader);
            // Gateway IP is both the connect-success signal AND the main-server host used on port 48080.
            Object res = aCls.getConstructor(boolean.class, String.class)
                    .newInstance(Boolean.valueOf(joined), joined ? gw : "");
            return res;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[honor-sta] construct m9.a failed: " + t, null);
            return null;
        }
    }

    private static void xlogStaticSafely(String tag, String msg) {
        logStatic(Log.INFO, "[" + tag + "] " + msg, null);
    }

    // ---------------- vivo EasyShare: system SoftAP via root `cmd wifi start-softap` ----------------

    private void installEasyShareRootSoftApHooks(final ClassLoader loader) {
        try {
            final Class<?> mf = Class.forName("me.f", false, loader);
            // Force SoftAP strategy 3 (pe.b branch) instead of LOHS strategy 4/5 so Settings hotspot toggle is ON.
            hook(mf.getDeclaredMethod("a", boolean.class, int.class, boolean.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.strategy.softap")
                    .intercept(chain -> 3);

            final Class<?> uCls = Class.forName("me.u", false, loader);
            final Class<?> uc = Class.forName("me.u$c", false, loader);
            final Class<?> ud = Class.forName("me.u$d", false, loader);
            final Class<?> ue = Class.forName("me.u$e", false, loader);

            hook(uCls.getDeclaredMethod("r", String.class, String.class, int.class, int.class, int[].class, uc))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.start.root")
                    .intercept(chain -> {
                        final String ssid = (String) chain.getArg(0);
                        final String pass = (String) chain.getArg(1);
                        final int band = ((Integer) chain.getArg(2)).intValue();
                        final Object cb = chain.getArg(5);
                        try {
                            for (Field f : uCls.getDeclaredFields()) {
                                if (Modifier.isStatic(f.getModifiers()) && f.getType() == int.class) {
                                    f.setAccessible(true);
                                    f.setInt(null, band);
                                    break;
                                }
                            }
                        } catch (Throwable ignored) { }
                        Thread t = new Thread(() -> easyStartRootSoftApInternal(loader, uc, ue, ssid, pass, band, cb),
                                "mtm-easy-root-softap-start");
                        t.setDaemon(true);
                        t.start();
                        return null;
                    });

            hook(uCls.getDeclaredMethod("u", ud))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.stop.root")
                    .intercept(chain -> {
                        final Object dCb = chain.getArg(0);
                        Thread t = new Thread(() -> easyStopRootSoftApInternal(loader, ud, ue, dCb),
                                "mtm-easy-root-softap-stop");
                        t.setDaemon(true);
                        t.start();
                        return null;
                    });

            hook(uCls.getDeclaredMethod("w", String.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.stopw.root")
                    .intercept(chain -> {
                        Thread t = new Thread(() -> easyStopRootSoftApInternal(loader, ud, ue, null),
                                "mtm-easy-root-softap-stopw");
                        t.setDaemon(true);
                        t.start();
                        return null;
                    });

            hook(uCls.getDeclaredMethod("a", ue))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.listener.add")
                    .intercept(chain -> {
                        Object l = chain.getArg(0);
                        if (l != null) EASY_AP_STATE_LISTENERS.add(l);
                        return null;
                    });
            hook(uCls.getDeclaredMethod("p", ue))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.listener.remove")
                    .intercept(chain -> {
                        Object l = chain.getArg(0);
                        EASY_AP_STATE_LISTENERS.remove(l);
                        return null;
                    });

            hook(uCls.getDeclaredMethod("n"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.isenabled")
                    .intercept(chain -> EASY_ROOT_AP_ACTIVE);
            hook(uCls.getDeclaredMethod("h"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.ssid")
                    .intercept(chain -> (EASY_ROOT_AP_ACTIVE && EASY_AP_SSID != null) ? EASY_AP_SSID : chain.proceed());
            hook(uCls.getDeclaredMethod("f"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.pass")
                    .intercept(chain -> (EASY_ROOT_AP_ACTIVE && EASY_AP_SSID != null) ? EASY_AP_PASS : chain.proceed());
            hook(uCls.getDeclaredMethod("g"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.selfip")
                    .intercept(chain -> {
                        String ip = easyRootApIp();
                        return ip != null ? ip : chain.proceed();
                    });
            hook(uCls.getDeclaredMethod("e"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:easy.tether.cfg")
                    .intercept(chain -> EASY_AP_CUSTOM_CFG != null ? EASY_AP_CUSTOM_CFG : chain.proceed());

            // pe.b state/config/IP helpers (in case app code calls ApManager directly).
            try {
                Class<?> peb = Class.forName("pe.b", false, loader);
                hook(peb.getDeclaredMethod("E"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.peb.isenabled")
                        .intercept(chain -> EASY_ROOT_AP_ACTIVE);
                hook(peb.getDeclaredMethod("D"))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.peb.selfip")
                        .intercept(chain -> {
                            String ip = easyRootApIp();
                            return ip != null ? ip : chain.proceed();
                        });
            } catch (Throwable t) {
                xlog(Log.WARN, "[easy-ap] pe.b state hooks failed", t);
            }

            // Reflection wrappers pe.l.getWifiApState / isWifiApEnabled -> report root system SoftAP state.
            try {
                Class<?> pel = Class.forName("pe.l", false, loader);
                hook(pel.getDeclaredMethod("j", WifiManager.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.pel.isap")
                        .intercept(chain -> EASY_ROOT_AP_ACTIVE);
                hook(pel.getDeclaredMethod("e", WifiManager.class))
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:easy.pel.apstate")
                        .intercept(chain -> EASY_ROOT_AP_ACTIVE ? 13 : 11);
            } catch (Throwable t) {
                xlog(Log.WARN, "[easy-ap] pe.l state hooks failed", t);
            }

            // Hidden WifiManager.getWifiApState / isWifiApEnabled invoked via reflection inside target process.
            try {
                for (Method m : WifiManager.class.getDeclaredMethods()) {
                    if ("getWifiApState".equals(m.getName()) && m.getParameterCount() == 0) {
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:easy.wm.getApState")
                                .intercept(chain -> EASY_ROOT_AP_ACTIVE ? 13 : 11);
                    } else if ("isWifiApEnabled".equals(m.getName()) && m.getParameterCount() == 0) {
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:easy.wm.isApEnabled")
                                .intercept(chain -> EASY_ROOT_AP_ACTIVE);
                    }
                }
            } catch (Throwable t) {
                xlog(Log.WARN, "[easy-ap] WifiManager AP state hooks failed", t);
            }

            // Track system WIFI_AP_STATE_CHANGED (e.g. user manually toggles hotspot in Settings).
            Thread regThread = new Thread(() -> {
                try {
                    for (int i = 0; i < 40 && appContext == null; i++) Thread.sleep(500L);
                    Context ctx = appContext;
                    if (ctx == null) return;
                    android.content.BroadcastReceiver br = new android.content.BroadcastReceiver() {
                        @Override
                        public void onReceive(Context context, Intent intent) {
                            if (intent == null) return;
                            int st = intent.getIntExtra("wifi_state", -1);
                            if (st == 13) {
                                EASY_ROOT_AP_ACTIVE = true;
                            } else if (st == 11 || st == 14) {
                                EASY_ROOT_AP_ACTIVE = false;
                            }
                        }
                    };
                    android.content.IntentFilter filter =
                            new android.content.IntentFilter("android.net.wifi.WIFI_AP_STATE_CHANGED");
                    try {
                        ctx.registerReceiver(br, filter, Context.RECEIVER_EXPORTED);
                    } catch (Throwable t1) {
                        ctx.registerReceiver(br, filter);
                    }
                    xlog(Log.INFO, "[easy-ap] registered WIFI_AP_STATE_CHANGED tracker", null);
                } catch (Throwable t) {
                    xlog(Log.WARN, "[easy-ap] AP state receiver register failed", t);
                }
            }, "mtm-easy-ap-state-reg");
            regThread.setDaemon(true);
            regThread.start();

            xlog(Log.INFO, "[easy-ap] installed root system SoftAP hooks (Settings-visible hotspot)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[easy] failed to install root system SoftAP hooks", t);
        }
    }

    private static void easyStartRootSoftApInternal(final ClassLoader loader, final Class<?> uc, final Class<?> ue,
                                                    final String ssidRaw, final String passRaw, final int band, final Object cb) {
        boolean ok = false;
        try {
            synchronized (EASY_AP_LOCK) {
                String ssid = ssidRaw == null ? "" : ssidRaw;
                if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length() >= 2) {
                    ssid = ssid.substring(1, ssid.length() - 1);
                }
                String pass = passRaw == null ? "" : passRaw;
                if (pass.startsWith("\"") && pass.endsWith("\"") && pass.length() >= 2) {
                    pass = pass.substring(1, pass.length() - 1);
                }
                String enc = pass.length() >= 8 ? "wpa2" : "open";
                String passArg = pass.length() >= 8 ? " " + shQuote(pass) : "";
                String b = band == 1 ? "2" : (band == 4 ? "6" : "5");
                String base = "cmd wifi stop-softap >/dev/null 2>&1; sleep 0.3; "
                        + "cmd wifi start-softap " + shQuote(ssid) + " " + enc + passArg + " -b ";
                String waitLoop = "; i=0; while [ $i -lt 18 ]; do "
                        + "if dumpsys wifi 2>/dev/null | grep 'Soft AP state is: true' >/dev/null 2>&1; then "
                        + "echo MTM_EASY_AP_OK; break; fi; sleep 0.5; i=$((i+1)); done";
                SuResult sr = suExecOneShot(base + b + waitLoop, 45000L);
                ok = sr.out != null && sr.out.contains("MTM_EASY_AP_OK");
                if (!ok) {
                    sr = suExecOneShot(base + "any" + waitLoop, 45000L);
                    ok = sr.out != null && sr.out.contains("MTM_EASY_AP_OK");
                }
                if (ok) {
                    EASY_ROOT_AP_ACTIVE = true;
                    EASY_AP_SSID = ssid;
                    EASY_AP_PASS = pass;
                    try {
                        Class<?> cwc = Class.forName("com.vivo.easyshare.util.ap.CustomWifiConfig", false, loader);
                        WifiConfiguration wc = new WifiConfiguration();
                        wc.SSID = ssid;
                        wc.preSharedKey = pass.isEmpty() ? null : pass;
                        EASY_AP_CUSTOM_CFG = cwc.getConstructor(WifiConfiguration.class).newInstance(wc);
                    } catch (Throwable t) {
                        xlogStaticSafely("easy-ap", "build CustomWifiConfig failed: " + t);
                    }
                    xlogStaticSafely("easy-ap", "root system SoftAP STARTED ssid=" + ssid + " band=" + b
                            + " apIp=" + easyRootApIp());
                } else {
                    EASY_ROOT_AP_ACTIVE = false;
                    xlogStaticSafely("easy-ap", "root system SoftAP start FAILED out=" + sr.out);
                }
            }
        } catch (Throwable t) {
            xlogStaticSafely("easy-ap", "start exception: " + t);
        }
        final boolean okF = ok;
        MAIN_HANDLER.post(() -> {
            try {
                if (okF) {
                    Object cfg = EASY_AP_CUSTOM_CFG;
                    if (cb != null && cfg != null) {
                        try {
                            Class<?> cwc = Class.forName("com.vivo.easyshare.util.ap.CustomWifiConfig", false, loader);
                            uc.getMethod("e", cwc).invoke(cb, cfg);
                        } catch (NoSuchMethodException nsme) {
                            try { uc.getMethod("a", String.class, String.class).invoke(cb, EASY_AP_SSID, EASY_AP_PASS); }
                            catch (Throwable t2) { logStatic(Log.WARN, "[easy-ap] cb.a fallback failed", t2); }
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[easy-ap] cb.e(CustomWifiConfig) threw", t);
                        }
                    }
                    easyNotifyApListeners(ue, 1);
                } else if (cb != null) {
                    try { uc.getMethod("c", int.class).invoke(cb, 3); }
                    catch (Throwable t) { logStatic(Log.WARN, "[easy-ap] cb.c fail notify failed", t); }
                }
            } catch (Throwable t) {
                logStatic(Log.WARN, "[easy-ap] start callbacks failed", t);
            }
        });
    }

    private static void easyStopRootSoftApInternal(final ClassLoader loader, final Class<?> ud, final Class<?> ue, final Object dCb) {
        try {
            synchronized (EASY_AP_LOCK) {
                suExecOneShot("cmd wifi stop-softap 2>&1", 20000L);
                EASY_ROOT_AP_ACTIVE = false;
            }
        } catch (Throwable t) {
            EASY_ROOT_AP_ACTIVE = false;
        }
        xlogStaticSafely("easy-ap", "root system SoftAP stopped");
        MAIN_HANDLER.post(() -> {
            try {
                if (dCb != null) {
                    try { ud.getMethod("c").invoke(dCb); }
                    catch (Throwable t) { logStatic(Log.WARN, "[easy-ap] dCb.c() failed", t); }
                }
                easyNotifyApListeners(ue, 0);
            } catch (Throwable ignored) {
            }
        });
    }

    private static void easyNotifyApListeners(Class<?> ue, int state) {
        for (Object l : new ArrayList<>(EASY_AP_STATE_LISTENERS)) {
            if (l == null) continue;
            try {
                ue.getMethod("b1", int.class).invoke(l, state);
            } catch (Throwable t) {
                try {
                    Method m = l.getClass().getMethod("b1", int.class);
                    m.setAccessible(true);
                    m.invoke(l, state);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Returns the AP interface IPv4 (prefers non-wlan0 wlanX/swlanX/apX so home Wi-Fi IP is not returned). */
    private static String easyRootApIp() {
        try {
            String bestOther = null;
            String apIface = null;
            java.util.Enumeration<java.net.NetworkInterface> nis = java.net.NetworkInterface.getNetworkInterfaces();
            List<String[]> candidates = new ArrayList<>(); // [priorityKey, ip]
            if (nis != null) {
                while (nis.hasMoreElements()) {
                    java.net.NetworkInterface ni = nis.nextElement();
                    String name = ni.getDisplayName();
                    if (name == null || !ni.isUp() || ni.isLoopback()) continue;
                    java.util.Enumeration<java.net.InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        java.net.InetAddress a = addrs.nextElement();
                        if (a.isLoopbackAddress() || !(a instanceof java.net.Inet4Address)) continue;
                        String ip = a.getHostAddress();
                        if (ip == null) continue;
                        int pri = 9;
                        if (name.matches("wlan[1-9]\\d*")) pri = 0;
                        else if (name.matches("swlan\\d+|softap\\d+|ap\\d+")) pri = 1;
                        else if ("wlan0".equals(name)) pri = 5;
                        else if (name.startsWith("wlan")) pri = 3;
                        candidates.add(new String[]{String.valueOf(pri), ip});
                    }
                }
            }
            Collections.sort(candidates, (x, y) -> x[0].compareTo(y[0]));
            return candidates.isEmpty() ? null : candidates.get(0)[1];
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Executes PackageManagerEx PMS command strings ("backup tar/dir", "restore tar/dir/file", ...) via root. */
    private static boolean honorExecPmsCommand(String cmd) {
        if (cmd == null) return false;
        String trimmed = cmd.trim();
        if ("keepalive".equals(trimmed) || trimmed.startsWith("setweight ") || trimmed.startsWith("clear")) {
            return true;
        }
        java.util.List<String> tk = honorSplitCmd(cmd);
        if (tk.size() < 2) {
            logStatic(Log.WARN, "[honor-pms] unparsable cmd: " + cmd, null);
            return false;
        }
        String op = tk.get(0), sub = tk.get(1);
        if ("clear".equals(op)) return true;
        if ("backup".equals(op)) {
            if (tk.size() < 4) return false;
            String src = honorStripSlash(tk.get(2).replace("storage/emulated", "data/media"));
            String dst = honorStripSlash(tk.get(3).replace("storage/emulated", "data/media"));
            if (src.isEmpty() || dst.isEmpty()) return false;
            if ("tar".equals(sub) || "split".equals(sub)) {
                String dstDir = dst.endsWith(".tar") ? new File(dst).getParent() : dst;
                String srcBase = new File(src).getName();
                String outTar = dst.endsWith(".tar") ? dst : (dst + "/" + srcBase + ".tar");
                String outDir = dstDir == null ? dst : dstDir;
                String script = "OUT=" + shQuote(outTar) + "; DST=" + shQuote(outDir) + "; SRC=" + shQuote(src) + "; "
                        + "CU=$(stat -c %u /data/data/com.hihonor.android.clone 2>/dev/null || echo 10000); "
                        + "mkdir -p \"$DST\" && "
                        + "if [ -d \"$SRC\" ]; then tar -cf \"$OUT.tmp\" -C \"$SRC\" . && mv -f \"$OUT.tmp\" \"$OUT\"; "
                        + "else mkdir -p /data/local/tmp/mtm_hn_empty && tar -cf \"$OUT\" -C /data/local/tmp/mtm_hn_empty .; fi; "
                        + "RC=$?; chown -R \"$CU:$CU\" \"$DST\" 2>/dev/null; chmod 0644 \"$OUT\" 2>/dev/null; restorecon -R \"$DST\" 2>/dev/null; "
                        + "if [ $RC -eq 0 ] && [ -s \"$OUT\" ]; then echo MTM_PMS_OK; else echo MTM_PMS_FAIL; fi";
                SuResult sr = suExec(script, 600000L);
                boolean ok = sr.out != null && sr.out.contains("MTM_PMS_OK");
                logStatic(ok ? Log.INFO : Log.WARN, "[honor-pms] backup tar ok=" + ok + " outTar=" + outTar, null);
                return ok;
            }
            if ("dir".equals(sub)) {
                String base = new File(src).getName();
                String target = dst + "/" + base;
                String script = "CU=$(stat -c %u /data/data/com.hihonor.android.clone 2>/dev/null || echo 10000); "
                        + "DST=" + shQuote(dst) + "; TGT=" + shQuote(target) + "; SRC=" + shQuote(src) + "; "
                        + "mkdir -p \"$DST\" && mkdir -p \"$TGT\" && cp -a \"$SRC\"/. \"$TGT\" && "
                        + "chown -R \"$CU:$CU\" \"$DST\" 2>/dev/null; restorecon -R \"$DST\" 2>/dev/null; "
                        + "echo MTM_PMS_OK";
                SuResult sr = suExec(script, 600000L);
                return sr.out != null && sr.out.contains("MTM_PMS_OK");
            }
            logStatic(Log.WARN, "[honor-pms] unsupported backup sub=" + sub + " cmd=" + cmd, null);
            return true;
        }
        if ("restore".equals(op)) {
            if (tk.size() < 4) return false;
            String src = honorStripSlash(tk.get(2).replace("storage/emulated", "data/media"));
            String dst = honorStripSlash(tk.get(3).replace("storage/emulated", "data/media"));
            if ("tar".equals(sub)) {
                StringBuilder sc = new StringBuilder();
                sc.append("TAR=").append(shQuote(src)).append("; DST=").append(shQuote(dst)).append("; ");
                sc.append("if [ ! -f \"$TAR\" ] && [ -d \"$TAR\" ]; then TAR=$(ls \"$TAR\"/*.tar 2>/dev/null | head -1); fi; ");
                sc.append("mkdir -p \"$DST\" && [ -n \"$TAR\" ] && [ -f \"$TAR\" ] && tar -xf \"$TAR\" -C \"$DST\" && { ");
                sc.append(honorFixupDataDirShell("dst"));
                sc.append("echo MTM_PMS_OK; } || echo MTM_PMS_FAIL");
                SuResult sr = suExec(sc.toString(), 900000L);
                boolean ok = sr.out != null && sr.out.contains("MTM_PMS_OK");
                logStatic(ok ? Log.INFO : Log.WARN, "[honor-pms] restore tar ok=" + ok + " dst=" + dst, null);
                return ok;
            }
            if ("dir".equals(sub)) {
                StringBuilder sc = new StringBuilder();
                sc.append("SRC=").append(shQuote(src)).append("; DST=").append(shQuote(dst)).append("; ");
                sc.append("BASE=$(basename \"$DST\"); mkdir -p \"$DST\" && ");
                sc.append("if [ -d \"$SRC/$BASE\" ]; then cp -a \"$SRC/$BASE\"/. \"$DST\"/; else cp -a \"$SRC\"/. \"$DST\"/; fi && { ");
                sc.append(honorFixupDataDirShell("dst"));
                sc.append("echo MTM_PMS_OK; } || echo MTM_PMS_FAIL");
                SuResult sr = suExec(sc.toString(), 900000L);
                boolean ok = sr.out != null && sr.out.contains("MTM_PMS_OK");
                logStatic(ok ? Log.INFO : Log.WARN, "[honor-pms] restore dir ok=" + ok + " dst=" + dst, null);
                return ok;
            }
            if ("file".equals(sub)) {
                String script = "SRC=" + shQuote(src) + "; DST=" + shQuote(dst) + "; "
                        + "if [ -d \"$DST\" ]; then cp -f \"$SRC\" \"$DST\"/; else mkdir -p \"$(dirname \"$DST\")\" && cp -f \"$SRC\" \"$DST\"; fi; "
                        + "RC=$?; B=$(echo \"$DST\" | cut -d/ -f4); U=$(stat -c %u \"/data/user/0/$B\" 2>/dev/null); "
                        + "CTX=$(ls -dZ \"/data/user/0/$B\" 2>/dev/null | awk '{print $1}'); "
                        + "[ -n \"$U\" ] && [ \"$U\" != \"0\" ] && chown \"$U:$U\" \"$DST\" 2>/dev/null; "
                        + "[ -n \"$CTX\" ] && chcon \"$CTX\" \"$DST\" 2>/dev/null; "
                        + "if [ $RC -eq 0 ]; then echo MTM_PMS_OK; else echo MTM_PMS_FAIL; fi";
                SuResult sr = suExec(script, 300000L);
                return sr.out != null && sr.out.contains("MTM_PMS_OK");
            }
            if ("split".equals(sub)) {
                return honorExecPmsCommand("restore tar " + shQuote(src) + " " + shQuote(dst));
            }
        }
        logStatic(Log.WARN, "[honor-pms] unhandled cmd=" + cmd, null);
        return true;
    }

    /**
     * Shell snippet (expects shell var $DST) that fixes owner/mode/SELinux of a restored directory.
     * NOTE: restorecon -R does NOT compute per-app MLS categories (cN,...); only chcon -R with the
     * reference context of the installd-labelled /data/user/0/<pkg> root applies them.
     */
    private static String honorFixupDataDirShell(String var) {
        String v = var.toUpperCase(java.util.Locale.ROOT);
        return "P=${" + v + "}; B=$(basename \"$P\"); "
                + "if [ -d \"/data/user/0/$B\" ] && (case \"$P\" in /data/user/*|/data/data/*) true;; *) false;; esac); then "
                + "U=$(stat -c %u \"/data/user/0/$B\" 2>/dev/null); CTX=$(ls -dZ \"/data/user/0/$B\" 2>/dev/null | awk '{print $1}'); "
                + "[ -n \"$U\" ] && chown -R \"$U:$U\" \"$P\" 2>/dev/null; "
                + "if [ -n \"$CTX\" ]; then chcon -R \"$CTX\" \"$P\" 2>/dev/null; else restorecon -RF \"$P\" 2>/dev/null; fi; "
                + "elif case \"$P\" in */Android/data/*) true;; *) false;; esac; then "
                + "U=$(stat -c %u \"/data/user/0/$B\" 2>/dev/null || stat -c %u \"$P\"); EG=$((20000 + (U % 100000))); "
                + "chown -R \"1023:$EG\" \"$P\" 2>/dev/null; chmod -R u+rwX,g+rwX,o-rwx \"$P\" 2>/dev/null; restorecon -RF \"$P\" 2>/dev/null; "
                + "else chown -R \"$(stat -c %u:%g \"$P\" 2>/dev/null)\" \"$P\" 2>/dev/null; restorecon -RF \"$P\" 2>/dev/null; fi; ";
    }

    private static boolean honorBmsRestoreDir(String dirPath, String basePath, String pkg) {
        String dst = basePath.endsWith("/" + pkg) ? basePath : (honorStripSlash(basePath) + "/" + pkg);
        String script = "SRC=" + shQuote(dirPath) + "; DST=" + shQuote(dst) + "; mkdir -p \"$DST\" && cp -a \"$SRC\"/. \"$DST\" && { "
                + honorFixupDataDirShell("dst") + "echo MTM_PMS_OK; } || echo MTM_PMS_FAIL";
        SuResult sr = suExec(script, 900000L);
        return sr.out != null && sr.out.contains("MTM_PMS_OK");
    }

    private static boolean honorBmsRestoreTar(String tarPath, String basePath, String pkg) {
        String dst = basePath;
        // In l5.a.T/U callers basepath can be parent (/data/data/) or full package dir; tar entries are <pkg>/...
        String tarBaseCheck = honorStripSlash(basePath);
        String newDst = tarBaseCheck.endsWith("/" + pkg) ? tarBaseCheck : (tarBaseCheck + "/" + pkg);
        // Extract into parent dir if tar has <pkg>/ top-level, else into package dir: untar into parent then fixup package dir.
        String parentDir = tarBaseCheck.endsWith("/" + pkg) ? new File(tarBaseCheck).getParent() : tarBaseCheck;
        StringBuilder sc = new StringBuilder();
        sc.append("TAR=").append(shQuote(tarPath)).append("; DSTP=").append(shQuote(parentDir)).append("; PKD=").append(shQuote(newDst)).append("; ");
        sc.append("mkdir -p \"$DSTP\" && tar -xf \"$TAR\" -C \"$DSTP\" && { ");
        sc.append("DSTP_FIX=1; P=\"$PKD\"; if [ ! -d \"$P\" ]; then P=\"$DSTP\"; fi; DST=\"$P\"; ");
        sc.append(honorFixupDataDirShell("dst"));
        sc.append("echo MTM_PMS_OK; } || echo MTM_PMS_FAIL");
        SuResult sr = suExec(sc.toString(), 900000L);
        return sr.out != null && sr.out.contains("MTM_PMS_OK");
    }

    private int honorHookClearDataMethods(Class<?> cls) {
        int count = 0;
        for (Method m : cls.getDeclaredMethods()) {
            if (!"clearApplicationUserData".equals(m.getName()) || m.getParameterCount() < 2) continue;
            if (m.getParameterTypes()[0] != String.class) continue;
            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId("mtm:honor.clear." + cls.getSimpleName() + "." + m.getParameterCount())
                    .intercept(chain -> {
                        String pkg = (String) chain.getArg(0);
                        int userId = 0;
                        for (Object a : chain.getArgs()) {
                            if (a instanceof Integer) { userId = ((Integer) a).intValue(); break; }
                        }
                        SuResult sr = suExecOneShot("am force-stop " + shQuote(pkg) + "; pm clear --user " + userId + " " + shQuote(pkg) + " 2>&1", 90000L);
                        boolean ok = sr.code == 0 || (sr.out != null && sr.out.contains("Success"));
                        xlog(Log.INFO, "[honor-clear] root pm clear pkg=" + pkg + " user=" + userId + " ok=" + ok, null);
                        for (Object a : chain.getArgs()) {
                            if (a == null) continue;
                            try {
                                Method cb = a.getClass().getMethod("onRemoveCompleted", String.class, boolean.class);
                                cb.setAccessible(true);
                                cb.invoke(a, pkg, ok);
                                break;
                            } catch (Throwable ignored) { }
                        }
                        if (m.getReturnType() == boolean.class) return ok;
                        return null;
                    });
            count++;
        }
        return count;
    }

    /** Installs APK files written into a PackageInstaller session staging dir via root pm (global mount ns). */
    /** Installs APKs directly from their original file paths via root pm install (no copying). */
    private static boolean honorRootPmInstallPaths(java.util.List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            logStatic(Log.WARN, "[honor-apk] no recorded source APK paths to install", null);
            return false;
        }
        StringBuilder script = new StringBuilder("RC=1; ");
        if (paths.size() == 1) {
            String p = paths.get(0);
            script.append("if [ ! -f ").append(shQuote(p)).append(" ]; then echo MISSING_SRC=").append(shQuote(p)).append("; else ")
                    .append("OUT=$(pm install -r -d --user 0 ").append(shQuote(p)).append(" 2>&1); echo \"$OUT\"; ")
                    .append("echo \"$OUT\" | grep -q Success && RC=0; fi; ");
        } else {
            StringBuilder files = new StringBuilder();
            long total = 0;
            for (String p : paths) {
                total += new File(p).length();
                if (files.length() > 0) files.append(' ');
                files.append(shQuote(p));
            }
            script.append("OSID=$(cmd package install-create -r -d -S ").append(total).append(" 2>&1 | sed -n 's/.*\\[\\([0-9]*\\)\\].*/\\1/p'); ")
                    .append("echo \"OSID=$OSID\"; ")
                    .append("if [ -n \"$OSID\" ]; then ")
                    .append("for F in ").append(files).append("; do BN=$(basename \"$F\"); cmd package install-write \"$OSID\" \"$BN\" \"$F\" || echo WRITEFAIL_$BN; done; ")
                    .append("OUT=$(cmd package install-commit \"$OSID\" 2>&1); echo \"$OUT\"; echo \"$OUT\" | grep -q Success && RC=0; fi; ");
        }
        script.append("[ $RC -eq 0 ]");
        SuResult sr = suExecOneShot(script.toString(), 300000L);
        boolean ok = sr.code == 0 && sr.out != null && sr.out.contains("Success");
        logStatic(ok ? Log.INFO : Log.WARN,
                "[honor-apk] root pm install from original paths files=" + paths.size()
                        + " code=" + sr.code + " ok=" + ok + " out=" + (sr.out == null ? "" : sr.out.trim()), null);
        return ok;
    }

    private void installLifecycleHooks(ClassLoader loader) {
        // Hook base Application.onCreate (guaranteed called by BaseApplication via super.onCreate()).
        try {
            Method appOnCreate = Application.class.getDeclaredMethod("onCreate");
            hook(appOnCreate)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:Application.onCreate")
                    .intercept(chain -> {
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof Application) {
                                Application app = (Application) self;
                                String pkg = app.getPackageName();
                                if (sActivePkg.equals(pkg)) {
                                    appContext = app.getApplicationContext();
                                    xlog(Log.INFO, "Application.onCreate hook hit: " + app.getClass().getName()
                                            + " (package=" + pkg + "), ctx=" + appContext, null);
                                    if (EASYSHARE_PKG.equals(pkg)) {
                                        easyShareLogFlagsAfterInit(loader);
                                    }
                                    startPhaseBAsync(loader, appContext);
                                    tryDecideGate("Application.onCreate", false);
                                }
                            }
                        } catch (Throwable t) {
                            xlog(Log.WARN, "Application.onCreate hook pre-logic error", t);
                        }
                        return chain.proceed();
                    });
            xlog(Log.INFO, "hooked android.app.Application.onCreate() as startup Context anchor", null);
        } catch (Throwable t) {
            xlog(Log.ERROR, "failed to hook Application.onCreate()", t);
        }

        // Hook Activity.onCreate (pre): blocks main thread up to bounded latch until gate decided.
        // This guarantees the decision is made BEFORE the first Activity finishes onCreate and
        // BEFORE the main UI becomes interactive.
        try {
            Method actOnCreate = Activity.class.getDeclaredMethod("onCreate", Bundle.class);
            hook(actOnCreate)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:Activity.onCreate")
                    .intercept(chain -> {
                        Activity act = null;
                        try {
                            if (chain.getThisObject() instanceof Activity) {
                                act = (Activity) chain.getThisObject();
                                if (sActivePkg.equals(act.getPackageName())) {
                                    topActivityRef = new WeakReference<>(act);
                                    xlog(Log.INFO, "Activity.onCreate hook: " + act.getClass().getName(), null);
                                    if (appContext == null) {
                                        appContext = act.getApplicationContext();
                                    }
                                    startPhaseAAsync(loader);
                                    startPhaseBAsync(loader, appContext);

                                    if (!GATE_DECIDED.get()) {
                                        // Bounded wait (max 2.5s): Phase A normally completes in 20~200ms.
                                        boolean done = GATE_DECIDED_LATCH.await(2500, TimeUnit.MILLISECONDS);
                                        if (!done) {
                                            xlog(Log.WARN, "gate decision not ready after 2.5s in Activity.onCreate; forcing fallback decision", null);
                                            tryDecideGate("Activity.onCreate-timeout", true);
                                        }
                                    }
                                    if (NO_ROOT_BLOCK.get()) {
                                        requestDialogOnMainThread("Activity.onCreate(" + act.getClass().getSimpleName() + ")");
                                    } else {
                                        requestRiskDisclaimerOnMainThread("Activity.onCreate(" + act.getClass().getSimpleName() + ")");
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            xlog(Log.WARN, "Activity.onCreate hook pre-logic error", t);
                        }
                        return chain.proceed();
                    });
            xlog(Log.INFO, "hooked android.app.Activity.onCreate(Bundle) for early gate & Activity Context", null);
        } catch (Throwable t) {
            xlog(Log.ERROR, "failed to hook Activity.onCreate(Bundle)", t);
        }

        // Hook Activity.onResume (post): keeps dialog bound to the CURRENT foreground Activity
        // and re-raises it if the user leaves/re-enters the task via Home/recents.
        try {
            Method actOnResume = Activity.class.getDeclaredMethod("onResume");
            hook(actOnResume)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:Activity.onResume")
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            if (chain.getThisObject() instanceof Activity) {
                                Activity act = (Activity) chain.getThisObject();
                                if (sActivePkg.equals(act.getPackageName())) {
                                    topActivityRef = new WeakReference<>(act);
                                    if (NO_ROOT_BLOCK.get()) {
                                        requestDialogOnMainThread("Activity.onResume(" + act.getClass().getSimpleName() + ")");
                                    } else {
                                        requestRiskDisclaimerOnMainThread("Activity.onResume(" + act.getClass().getSimpleName() + ")");
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            xlog(Log.WARN, "Activity.onResume hook post-logic error", t);
                        }
                        return result;
                    });
            xlog(Log.INFO, "hooked android.app.Activity.onResume() for foreground Context tracking", null);
        } catch (Throwable t) {
            xlog(Log.ERROR, "failed to hook Activity.onResume()", t);
        }

        // Silent runtime permission grant: if target calls Activity.requestPermissions, grant via root
        // and deliver onRequestPermissionsResult directly instead of showing OS permission dialogs.
        try {
            Method reqPermsM = Activity.class.getDeclaredMethod("requestPermissions", String[].class, int.class);
            hook(reqPermsM)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:Activity.requestPermissions.silent")
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        String[] perms = chain.getArg(0) instanceof String[] ? (String[]) chain.getArg(0) : null;
                        int reqCode = chain.getArg(1) instanceof Integer ? ((Integer) chain.getArg(1)).intValue() : -1;
                        if (!(self instanceof Activity) || perms == null || perms.length == 0 || reqCode < 0) {
                            return chain.proceed();
                        }
                        final Activity act = (Activity) self;
                        if (!sActivePkg.equals(act.getPackageName())) return chain.proceed();
                        final String[] reqPerms = perms.clone();
                        final int codeF = reqCode;
                        Thread t = new Thread(() -> {
                            StringBuilder sh = new StringBuilder();
                            for (String p : reqPerms) {
                                if (p == null) continue;
                                sh.append("pm grant ").append(sActivePkg).append(' ').append(p).append(" >/dev/null 2>&1; ");
                            }
                            String[][] special = {
                                    {"android.permission.MANAGE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE"},
                                    {"android.permission.SYSTEM_ALERT_WINDOW", "SYSTEM_ALERT_WINDOW"},
                                    {"android.permission.WRITE_SETTINGS", "WRITE_SETTINGS"},
                                    {"android.permission.PACKAGE_USAGE_STATS", "GET_USAGE_STATS"},
                                    {"android.permission.REQUEST_INSTALL_PACKAGES", "REQUEST_INSTALL_PACKAGES"}
                            };
                            for (String[] sp : special) {
                                // Skip ops already allowed: `appops set ... REQUEST_INSTALL_PACKAGES` kills us.
                                if (isOwnAppOpAllowed(sp[1])) continue;
                                sh.append("appops set ").append(sActivePkg).append(' ').append(sp[1])
                                        .append(" allow >/dev/null 2>&1; ");
                            }
                            suExecOneShot(sh.toString(), 45000L);

                            final int[] results = new int[reqPerms.length];
                            android.app.AppOpsManager aom = null;
                            try { aom = (android.app.AppOpsManager) act.getSystemService(Context.APP_OPS_SERVICE); }
                            catch (Throwable ignored) { }
                            for (int i = 0; i < reqPerms.length; i++) {
                                String p = reqPerms[i];
                                boolean granted = false;
                                try {
                                    granted = act.getPackageManager().checkPermission(p, sActivePkg)
                                            == PackageManager.PERMISSION_GRANTED;
                                } catch (Throwable ignored) { }
                                if (!granted && aom != null) {
                                    String op = null;
                                    for (String[] sp : special) {
                                        if (sp[0].equals(p)) { op = "android:" + sp[1].toLowerCase(java.util.Locale.ROOT); break; }
                                    }
                                    if ("android:get_usage_stats".equals(op)) { /* legacy name below */ }
                                    if (op != null) {
                                        try {
                                            int mode = aom.checkOpNoThrow(op, android.os.Process.myUid(), sActivePkg);
                                            granted = (mode == android.app.AppOpsManager.MODE_ALLOWED);
                                        } catch (Throwable ignored) { }
                                    }
                                    // Legacy appops string names for special ops where android:... differs.
                                    if (!granted) {
                                        String legacy = null;
                                        for (String[] sp : special) {
                                            if (sp[0].equals(p)) { legacy = sp[1]; break; }
                                        }
                                        if (legacy != null) {
                                            try {
                                                granted = aom.checkOpNoThrow(legacy, android.os.Process.myUid(), sActivePkg)
                                                        == android.app.AppOpsManager.MODE_ALLOWED;
                                            } catch (Throwable ignored) { }
                                        }
                                    }
                                }
                                results[i] = granted ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
                            }
                            MAIN_HANDLER.post(() -> {
                                try {
                                    act.onRequestPermissionsResult(codeF, reqPerms, results);
                                    xlog(Log.INFO, "[silent-perm] delivered onRequestPermissionsResult reqCode="
                                            + codeF + " perms=" + reqPerms.length, null);
                                } catch (Throwable t2) {
                                    xlog(Log.WARN, "[silent-perm] onRequestPermissionsResult dispatch failed", t2);
                                }
                            });
                        }, "mtm-silent-req-perms");
                        t.setDaemon(true);
                        t.start();
                        return null;
                    });
            xlog(Log.INFO, "hooked Activity.requestPermissions() -> silent root grant", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "failed to hook Activity.requestPermissions()", t);
        }

        // Keep module dialogs on top: whenever the target shows another Dialog while one of ours is
        // visible (and not rendered as a system overlay), re-add our dialog above the new one.
        try {
            Method dlgShow = android.app.Dialog.class.getDeclaredMethod("show");
            hook(dlgShow)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:Dialog.show.topmost")
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        Object r = chain.proceed();
                        try {
                            if (MODULE_DIALOG_SHOWING.get() != null) return r;
                            if (self == activeDialog || self == riskDialog) return r;
                            AlertDialog root = activeDialog;
                            AlertDialog risk = riskDialog;
                            boolean rootShowing = root != null && root.isShowing();
                            boolean riskShowing = risk != null && risk.isShowing();
                            if ((rootShowing && !ROOT_DIALOG_OVERLAY)
                                    || (!rootShowing && riskShowing && !RISK_DIALOG_OVERLAY)) {
                                MAIN_HANDLER.postDelayed(MainModule::reassertModuleDialogOnTop, 120L);
                            }
                        } catch (Throwable ignored) {
                        }
                        return r;
                    });
            xlog(Log.INFO, "hooked android.app.Dialog.show() to keep module dialogs on top", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "failed to hook Dialog.show()", t);
        }

        // Same re-assert for app PopupWindows (dropdowns / custom popups) which can otherwise cover our dialog.
        try {
            Class<?> pwCls = android.widget.PopupWindow.class;
            int hookedPw = 0;
            for (Method m : pwCls.getDeclaredMethods()) {
                if (!m.getName().equals("showAtLocation") && !m.getName().equals("showAsDropDown")) continue;
                try {
                    final int hookIdx = hookedPw;
                    hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:PopupWindow." + m.getName() + "#" + hookIdx)
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                try {
                                    AlertDialog root = activeDialog;
                                    AlertDialog risk = riskDialog;
                                    boolean rootShowing = root != null && root.isShowing();
                                    boolean riskShowing = risk != null && risk.isShowing();
                                    if ((rootShowing && !ROOT_DIALOG_OVERLAY)
                                            || (!rootShowing && riskShowing && !RISK_DIALOG_OVERLAY)) {
                                        MAIN_HANDLER.postDelayed(MainModule::reassertModuleDialogOnTop, 120L);
                                    }
                                } catch (Throwable ignored) {
                                }
                                return r;
                            });
                    hookedPw++;
                } catch (Throwable ignored) {
                }
            }
            xlog(Log.INFO, "hooked PopupWindow show x" + hookedPw + " to keep module dialogs on top", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "failed to hook PopupWindow", t);
        }
    }

    // -------------------------------------------------------------------------
    // Phase A: module-side root check + synchronous target tb2.a() check
    // -------------------------------------------------------------------------

    private void startPhaseAAsync(final ClassLoader loader) {
        if (moduleHasRootResult != null) {
            return;
        }
        synchronized (GATE_LOCK) {
            if (moduleHasRootResult != null || phaseAStartAt > 0L) {
                return;
            }
            phaseAStartAt = System.currentTimeMillis();
        }
        Thread t = new Thread(() -> {
            try {
                ModuleCheckResult r = runModuleRootCheck();
                moduleHasRootResult = r.hasRoot;
                moduleCheckSummary = r.summary;
                xlog(Log.INFO, "[module-check] hasRoot=" + r.hasRoot + " | " + r.summary, null);

                // Proactively run target's own root check tb2.a() ORIGINAL code once (bypassing our hook
                // via Invoker.ORIGIN to avoid recursion; hook also stays active for target's own calls).
                if (tb2RootMethod != null) {
                    try {
                        Object ret = invokeOriginalMethod(tb2RootMethod, null);
                        if (ret instanceof Integer) {
                            int code = (Integer) ret;
                            boolean has = code != 0;
                            targetTb2HasRoot = has;
                            xlog(Log.INFO, "[target-check] proactively invoked original tb2.a() -> return=" + code
                                    + " -> targetHasRoot=" + has, null);
                        }
                    } catch (Throwable e) {
                        xlog(Log.WARN, "proactive tb2.a() original invocation failed: " + e, e);
                    }
                }

                // Give Phase B (q30.p with Context) a small bounded window if Context is already ready,
                // so target's richer check (test-keys/Superuser.apk/su paths) can join the initial verdict.
                try {
                    if (appContext != null) {
                        startPhaseBAsync(loader, appContext);
                        phaseBLatch.await(800, TimeUnit.MILLISECONDS);
                    }
                } catch (Throwable ignored) {
                }

                tryDecideGate("phaseA-completed", false);
            } catch (Throwable th) {
                xlog(Log.ERROR, "module root check crashed", th);
                moduleHasRootResult = quickModuleHasRootFallback();
                moduleCheckSummary = "exception in full check (" + th + "), used fallback path/property check";
                tryDecideGate("phaseA-exception", true);
            }
        }, "mtm-root-phaseA");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Phase B (supplementary): run target's q30.p(Context) original code once on a worker thread
     * with a strict 1.8s timeout (q30.p internally runs a shell `ps` via uk0.s -> waitFor without timeout).
     * Also records result from target's own real invocations via our q30.p hook.
     */
    private void startPhaseBAsync(final ClassLoader loader, final Context context) {
        if (context == null || targetQ30HasRoot != null) {
            // If target already ran q30.p itself before we got Context, mark phase B latch done too.
            if (targetQ30HasRoot != null) {
                phaseBLatch.countDown();
            }
            return;
        }
        synchronized (GATE_LOCK) {
            if (phaseBStarted || targetQ30HasRoot != null) {
                return;
            }
            if (q30CheckMethod == null || q30FieldIsRoot == null) {
                phaseBStarted = true;
                phaseBLatch.countDown();
                return;
            }
            phaseBStarted = true;
            phaseBStartAt = System.currentTimeMillis();
        }
        Thread t = new Thread(() -> {
            try {
                Constructor<?> zeroArgCtor = null;
                for (Constructor<?> c : q30CheckMethod.getDeclaringClass().getDeclaredConstructors()) {
                    if (c.getParameterCount() == 0) {
                        zeroArgCtor = c;
                        break;
                    }
                }
                if (zeroArgCtor == null) {
                    xlog(Log.INFO, "q30 has no zero-arg constructor; skip proactive q30.p check (hook still active)", null);
                    return;
                }
                try {
                    zeroArgCtor.setAccessible(true);
                } catch (Throwable ignored) {
                }
                final Object instance = zeroArgCtor.newInstance();
                final CountDownLatch done = new CountDownLatch(1);
                final Boolean[] holder = new Boolean[1];
                final String[] extraHolder = new String[1];
                Thread worker = new Thread(() -> {
                    try {
                        invokeOriginalMethod(q30CheckMethod, instance, context.getApplicationContext());
                        boolean sVal = q30FieldIsRoot.getBoolean(instance);
                        holder[0] = sVal;
                        StringBuilder sb = new StringBuilder();
                        if (q30FieldDebug != null) sb.append("osDebuggable(y)=").append(q30FieldDebug.getBoolean(instance)).append(", ");
                        if (q30FieldSecure != null) sb.append("ro.secure(z)=").append(q30FieldSecure.getInt(instance));
                        extraHolder[0] = sb.toString();
                    } catch (Throwable e) {
                        holder[0] = null;
                        extraHolder[0] = "q30.p invoke error: " + e;
                    } finally {
                        done.countDown();
                    }
                }, "mtm-q30-check");
                worker.setDaemon(true);
                worker.start();
                boolean ok = done.await(1800, TimeUnit.MILLISECONDS);
                if (ok && holder[0] != null) {
                    targetQ30HasRoot = holder[0];
                    targetQ30LastRunAt = System.currentTimeMillis();
                    xlog(Log.INFO, "[target-check] proactively ran original q30.p(Context) -> isRoot(s)="
                            + holder[0] + ", " + extraHolder[0], null);
                } else {
                    xlog(Log.WARN, "proactive q30.p(Context) timed out after 1.8s or failed (" + extraHolder[0] + "); ignored", null);
                }
            } catch (Throwable e) {
                xlog(Log.WARN, "phase B q30 setup failed: " + e, e);
            } finally {
                phaseBLatch.countDown();
                tryDecideGate("phaseB-finished", false);
            }
        }, "mtm-root-phaseB");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Root gate. The module-side check is authoritative: it runs `su -c id` and only accepts a real
     * uid=0 grant to this app, so it is reliable on Magisk/KernelSU where su lives in non-legacy
     * paths such as /system_ext/bin/su. Target-side checks (tb2.a() legacy su path list, q30.s)
     * are recorded for diagnostics only: tb2.a() only checks 8 old paths and false-negatives on
     * modern Magisk, so it must NOT override a confirmed root grant (it previously caused a
     * "没有 root 权限" false block on the test device).
     */
    private void tryDecideGate(String source, boolean forceFallback) {
        if (GATE_DECIDED.get()) {
            return;
        }
        synchronized (GATE_LOCK) {
            if (GATE_DECIDED.get()) {
                return;
            }
            Boolean modHas = moduleHasRootResult;
            String modSummary = moduleCheckSummary;
            if (modHas == null) {
                if (!forceFallback) {
                    return; // Phase A still running; first Activity latch is the backstop.
                }
                modHas = quickModuleHasRootFallback();
                modSummary = "fallback synchronous file/property check (phase A timed out)";
            }
            boolean moduleNoRoot = !modHas.booleanValue();
            boolean tb2NoRoot = Boolean.FALSE.equals(targetTb2HasRoot); // false verdict + observed => hit; null => not observed
            boolean q30NoRoot = Boolean.FALSE.equals(targetQ30HasRoot); // same for q30.s == false when observed

            boolean noRoot = moduleNoRoot;
            NO_ROOT_BLOCK.set(noRoot);
            GATE_DECIDED.set(true);
            GATE_DECIDED_LATCH.countDown();

            String verdict = noRoot ? "NO ROOT -> BLOCK (will show non-cancelable dialog)" : "HAS ROOT -> ALLOW (no dialog)";
            xlog(Log.INFO, "=== ROOT GATE DECISION (by " + source + ") === " + verdict
                    + "\n  moduleHasRoot=" + modHas + " (moduleNoRoot=" + moduleNoRoot + ")"
                    + "\n  targetTb2HasRoot=" + targetTb2HasRoot + " (observed=" + (targetTb2HasRoot != null) + ", tb2NoRoot=" + tb2NoRoot + ")"
                    + "\n  targetQ30HasRoot=" + targetQ30HasRoot + " (observed=" + (targetQ30HasRoot != null) + ", q30NoRoot=" + q30NoRoot + ")"
                    + "\n  rule: noRoot = moduleNoRoot (target checks are diagnostics only) -> " + noRoot
                    + "\n  module evidence: " + modSummary, null);

            if (noRoot) {
                requestDialogOnMainThread("initial-gate:" + source);
            } else {
                requestRiskDisclaimerOnMainThread("gate-has-root:" + source);
            }
        }
    }

    /**
     * Pure file-existence + SystemProperties check (<5ms, never blocks on subprocess) used only
     * as an emergency fallback if the normal Phase A worker thread stalls beyond the UI latch.
     */
    private static boolean quickModuleHasRootFallback() {
        for (String p : SU_PATHS) {
            try {
                if (new File(p).exists()) return true;
            } catch (Throwable ignored) {
            }
        }
        String secure = getSystemProperty("ro.secure", "1");
        String debug = getSystemProperty("ro.debuggable", "0");
        return "1".equals(debug) || !"1".equals(secure);
    }

    // -------------------------------------------------------------------------
    // Module-side root detection implementation
    // -------------------------------------------------------------------------

    private static final class ModuleCheckResult {
        final boolean hasRoot;
        final String summary;

        ModuleCheckResult(boolean hasRoot, String summary) {
            this.hasRoot = hasRoot;
            this.summary = summary;
        }
    }

    private static ModuleCheckResult runModuleRootCheck() {
        StringBuilder sb = new StringBuilder();

        // 1) which su (bounded 1.2s)
        String whichResult = execCapture(new String[]{"which", "su"}, null, 1200);
        boolean whichFound = whichResult.startsWith("EXIT=0") && whichResult.contains("/");
        sb.append("which su[").append(whichResult).append("]");

        // 2) Direct Runtime.exec("su") invocable check (close stdin after writing exit, bounded 1.2s)
        //    NOTE: plain exec("su") without closing stdin would block forever waiting on shell input,
        //    so we explicitly send 'exit\n' and bound waitFor timeout.
        String directSu = execDirectSu("su", 1200);
        boolean directSuStarted = !directSu.startsWith("EXEC_FAILED");
        sb.append("; exec(\"su\")[").append(directSu).append("]");

        // 2b) Pure-Java PATH env scan (zero subprocess spawn, instant)
        String pathEnvSu = findSuInPathEnv();
        boolean pathEnvFound = pathEnvSu != null;
        sb.append("; PATH-env su[").append(pathEnvFound ? pathEnvSu : "none").append(']');

        // 3) Real root grant check: su -c id (uid=0 => actual root granted to this app; bounded 1.5s)
        String suId = execCapture(new String[]{"su", "-c", "id"}, null, 1500);
        boolean suUid0 = suId.startsWith("EXIT=0") && suId.contains("uid=0");
        sb.append("; su -c id[").append(suId).append("], suUid0Granted=").append(suUid0);

        // 4) su binary / Superuser.apk file paths
        StringBuilder foundPaths = new StringBuilder();
        boolean anyPath = false;
        for (String p : SU_PATHS) {
            try {
                File f = new File(p);
                if (f.exists()) {
                    anyPath = true;
                    if (foundPaths.length() > 0) foundPaths.append(',');
                    foundPaths.append(p).append("(exec=").append(f.canExecute()).append(')');
                }
            } catch (Throwable ignored) {
            }
        }
        sb.append("; suPathsFound[").append(anyPath ? foundPaths : "none").append(']');

        // 5) System properties (ro.debuggable, ro.secure, ro.build.tags, service.adb.root)
        String roSecure = getSystemProperty("ro.secure", "1");
        String roDebuggable = getSystemProperty("ro.debuggable", "0");
        String roTags = getSystemProperty("ro.build.tags", "release-keys");
        String adbdRoot = getSystemProperty("service.adb.root", "0");

        // Direction explanation (critical!):
        //   ro.debuggable=1, ro.secure=0, test-keys, service.adb.root=1 are ABNORMAL engineering/unlocked
        //   properties = evidence of root/unlocked environment (NOT evidence of "no root"). Retail devices
        //   always ship ro.debuggable=0 / ro.secure=1 / release-keys, so treating debuggable=0 as "no root"
        //   would wrongly flag every retail phone.
        boolean propRootIndicator = "1".equals(roDebuggable) || !"1".equals(roSecure)
                || (roTags != null && roTags.contains("test-keys")) || "1".equals(adbdRoot);
        sb.append("; props[ro.secure=").append(roSecure)
                .append(", ro.debuggable=").append(roDebuggable)
                .append(", ro.build.tags=").append(roTags)
                .append(", service.adb.root=").append(adbdRoot)
                .append(", propRootIndicator=").append(propRootIndicator).append(']');

        // Combine module-side root evidence: usable root OR su binary present on device OR root engineering props.
        boolean hasRoot = sStrictSuUid0Gate ? suUid0
                : (suUid0 || anyPath || whichFound || pathEnvFound || directSuStarted || propRootIndicator);
        return new ModuleCheckResult(hasRoot, sb.toString());
    }

    /** Scans System.getenv("PATH") entries for an executable 'su' file without spawning any process. */
    private static String findSuInPathEnv() {
        try {
            String env = System.getenv("PATH");
            if (env == null) return null;
            for (String dir : env.split(File.pathSeparator)) {
                if (dir == null || dir.isEmpty()) continue;
                File f = new File(dir, "su");
                if (f.exists() && f.canExecute()) {
                    return f.getAbsolutePath();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Directly exercises Runtime.getRuntime().exec("su") (as requested by spec), immediately closes
     * stdin after writing "exit\n", and uses timed waitFor so a non-interactive hang can never stall us.
     */
    private static String execDirectSu(String cmd, long timeoutMs) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(cmd);
        } catch (Throwable e) {
            return "EXEC_FAILED: " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        try {
            try (OutputStream os = p.getOutputStream()) {
                os.write("exit\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Throwable ignored) {
            }
            boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                return "STARTED_BUT_TIMEOUT_AFTER_" + timeoutMs + "ms (binary invocable, exited via destroy)";
            }
            int code = p.exitValue();
            return "STARTED_OK, EXIT=" + code;
        } catch (Throwable e) {
            try {
                p.destroyForcibly();
            } catch (Throwable ignored) {
            }
            return "STARTED_BUT_WAIT_ERR: " + e;
        }
    }

    /**
     * Runs a command array with merged stdout/stderr reading on a separate reader thread (to avoid
     * pipe buffer deadlock) and bounded waitFor. On timeout, destroys the child process forcibly.
     */
    private static String execCapture(String[] cmd, String stdin, long timeoutMs) {
        Process p = null;
        StringBuilder out = new StringBuilder();
        try {
            p = Runtime.getRuntime().exec(cmd);
            final Process proc = p;
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null && out.length() < 1024) {
                        if (out.length() > 0) out.append(' ');
                        out.append(line.trim());
                    }
                } catch (Throwable ignored) {
                }
            }, "mtm-exec-reader");
            reader.setDaemon(true);
            reader.start();

            try (OutputStream os = p.getOutputStream()) {
                if (stdin != null) {
                    os.write(stdin.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                // Close stdin in ALL cases so non-interactive probes never block reading stdin (EOF).
            } catch (Throwable ignored) {
            }
            boolean finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                return "TIMEOUT(" + timeoutMs + "ms), partialOut=[" + out + "]";
            }
            reader.join(200);
            return "EXIT=" + p.exitValue() + ", out=[" + out.toString().trim() + "]";
        } catch (Throwable e) {
            return "EXEC_FAILED(" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")";
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Reads android.os.SystemProperties.get(String, String) reflectively. */
    private static String getSystemProperty(String key, String defVal) {
        try {
            Class<?> cls = Class.forName("android.os.SystemProperties");
            Method m = cls.getDeclaredMethod("get", String.class, String.class);
            m.setAccessible(true);
            Object val = m.invoke(null, key, defVal);
            return val == null ? defVal : String.valueOf(val);
        } catch (Throwable e) {
            return defVal + "(err:" + e.getClass().getSimpleName() + ")";
        }
    }

    // -------------------------------------------------------------------------
    // Dialog UI (main thread, non-cancelable, single OK button)
    // -------------------------------------------------------------------------

    /**
     * Always marshals dialog creation to main Looper (never build AlertDialog directly on hook threads).
     */
    private static void requestDialogOnMainThread(String reason) {
        try {
            MAIN_HANDLER.post(new Runnable() {
                @Override
                public void run() {
                    showDialogNowOnMainThread(reason);
                }
            });
        } catch (Throwable t) {
            logStatic(Log.ERROR, "failed to post dialog task to main Handler", t);
        }
    }

    /**
     * Context selection & risk handling:
     *  - PRIMARY: the current foreground/resumed Activity instance (passed via topActivityRef).
     *    Why: AlertDialog with an Activity context has a valid window token, uses no AppCompat theme
     *    (framework android.app.AlertDialog + Theme_DeviceDefault_Dialog_Alert), and needs NO extra
     *    permission on any Android version.
     *  - WHY NOT Application context / TYPE_APPLICATION_OVERLAY directly:
     *    Showing a plain AlertDialog with an Application (non-Activity) Context throws
     *    WindowManager.BadTokenException ("token null is not valid"); setting window type
     *    TYPE_APPLICATION_OVERLAY to bypass that requires SYSTEM_ALERT_WINDOW, which is an App-Ops
     *    permission NOT guaranteed for normal apps. If no live foreground Activity exists yet, we
     *    keep NO_ROOT_BLOCK sticky and let the very next Activity.onCreate/onResume (or a 300ms main
     *    Handler retry while the app is starting) present the dialog on that Activity.
     *  - Lifecycle safety: before showing we check activity != null && !isFinishing() && !isDestroyed().
     *    Dialog is never created twice concurrently: a single static activeDialog reference is kept,
     *    and if the foreground Activity changes we re-anchor ONE dialog onto the new Activity.
     */
    private static void showDialogNowOnMainThread(String reason) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            // Hard safety net: re-post if somehow invoked off main thread.
            requestDialogOnMainThread(reason + "(repost)");
            return;
        }
        if (!NO_ROOT_BLOCK.get() || FORCE_STOPPING.get()) {
            return;
        }
        // Root block dialog has top priority: remove risk dialog if it is somehow showing.
        dismissRiskDialogSilently();
        try {
            Activity owner = findBestActivityContext();
            if (owner == null) {
                // Retry on main handler while app startup brings up its first Activity.
                logStatic(Log.WARN, "no live foreground Activity for dialog yet (reason=" + reason + "), retry in 250ms", null);
                MAIN_HANDLER.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        showDialogNowOnMainThread("retry-after-no-activity");
                    }
                }, 250L);
                return;
            }

            // Already showing -> nothing to do. Overlay dialogs stay on top across Activity switches.
            AlertDialog current = activeDialog;
            if (current != null && current.isShowing()
                    && (ROOT_DIALOG_OVERLAY || dialogOwnerActivity == owner)) {
                return;
            }
            // Showing on an older Activity -> dismiss it and re-anchor on the new foreground Activity.
            if (current != null) {
                try {
                    current.setOnDismissListener(null);
                    current.dismiss();
                } catch (Throwable ignored) {
                }
            }
            // Activity-anchored dialog: lives inside the transfer app's own window layer (so it hides
            // when the app goes to background/home) while the Dialog.show/PopupWindow hooks keep it
            // above any dialog/popup the app itself shows later.
            AlertDialog dialog = buildRootBlockDialog(owner, owner);
            showModuleDialog(dialog);
            activeDialog = dialog;
            dialogOwnerActivity = owner;
            ROOT_DIALOG_OVERLAY = false;
            DIALOG_SHOWING.set(true);
            logStatic(Log.INFO, "[dialog] non-cancelable AlertDialog shown on Activity "
                    + owner.getClass().getName() + " (reason=" + reason + ")", null);
        } catch (Throwable t) {
            DIALOG_SHOWING.set(false);
            logStatic(Log.ERROR, "failed to show AlertDialog on main thread (reason=" + reason + ")", t);
            // Retry shortly; NO_ROOT_BLOCK remains sticky so gate is not bypassed by a transient window token error.
            MAIN_HANDLER.postDelayed(new Runnable() {
                @Override
                public void run() {
                    showDialogNowOnMainThread("retry-after-exception");
                }
            }, 400L);
        }
    }

    /** Builds the non-cancelable root block dialog with the given context (application context for overlay). */
    private static AlertDialog buildRootBlockDialog(Context ctx, final Activity owner) {
        AlertDialog.Builder builder = new AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        builder.setTitle(DIALOG_TEXT);
        builder.setMessage("请授予 Root 权限后重新启动本应用。");
        builder.setCancelable(false); // no BACK-key dismissal
        builder.setPositiveButton(OK_TEXT, new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                // Click callback is already on main thread; force-stop via full chain.
                Activity cur = findBestActivityContext();
                performForceStop(cur != null ? cur : owner);
            }
        });

        AlertDialog dialog = builder.create();
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false); // clicking outside cannot dismiss
        // Extra guard: explicitly consume BACK / ESC keys even if a ROM overrides cancelable flag.
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                return keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE
                        || keyCode == KeyEvent.KEYCODE_MENU;
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                activeDialog = null;
                dialogOwnerActivity = null;
                ROOT_DIALOG_OVERLAY = false;
                DIALOG_SHOWING.set(false);
                // If somehow dismissed programmatically without OK while still blocked, bring it back.
                if (NO_ROOT_BLOCK.get() && !FORCE_STOPPING.get()) {
                    requestDialogOnMainThread("unexpected-dismiss-repopup");
                }
            }
        });
        return dialog;
    }

    /** Makes the dialog window a system overlay so app dialogs/activities can never cover it. */
    private static void applyOverlayWindowType(AlertDialog dialog) {
        android.view.Window w = dialog.getWindow();
        if (w == null) throw new IllegalStateException("dialog window is null");
        w.setType(android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
    }

    /** Shows a dialog while telling the foreign-Dialog.show hook that this is a module dialog. */
    private static void showModuleDialog(AlertDialog dialog) {
        Boolean prev = MODULE_DIALOG_SHOWING.get();
        MODULE_DIALOG_SHOWING.set(Boolean.TRUE);
        try {
            dialog.show();
        } finally {
            if (prev == null) MODULE_DIALOG_SHOWING.remove();
            else MODULE_DIALOG_SHOWING.set(prev);
        }
    }

    /**
     * Called (posted on main thread) whenever the target app shows some other Dialog while one of
     * our dialogs is visible. Overlay dialogs already stay above; non-overlay fallback dialogs are
     * dismissed and immediately re-requested so the fresh window is re-added on top.
     */
    private static void reassertModuleDialogOnTop() {
        try {
            if (MODULE_DIALOG_SHOWING.get() != null) return;
            AlertDialog root = activeDialog;
            if (root != null && root.isShowing()) {
                if (ROOT_DIALOG_OVERLAY) return; // system overlay stays above all app windows
                if (NO_ROOT_BLOCK.get() && !FORCE_STOPPING.get()) {
                    try {
                        root.setOnDismissListener(null);
                        root.dismiss();
                    } catch (Throwable ignored) {
                    }
                    activeDialog = null;
                    dialogOwnerActivity = null;
                    ROOT_DIALOG_OVERLAY = false;
                    DIALOG_SHOWING.set(false);
                    requestDialogOnMainThread("reassert-top-after-foreign-dialog");
                }
                return;
            }
            AlertDialog risk = riskDialog;
            if (risk != null && risk.isShowing()) {
                if (RISK_DIALOG_OVERLAY) return;
                if (!RISK_ACCEPTED_SESSION.get() && !FORCE_STOPPING.get() && !NO_ROOT_BLOCK.get()) {
                    dismissRiskDialogSilently();
                    requestRiskDisclaimerOnMainThread("reassert-top-after-foreign-dialog");
                }
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[dialog] reassert-on-top failed", t);
        }
    }

    // -------------------------------------------------------------------------
    // Risk disclaimer dialog (generic scope code; runs AFTER root-gate dialog check)
    // -------------------------------------------------------------------------

    private static void dismissRiskDialogSilently() {
        try {
            android.os.CountDownTimer t = riskCountdownTimer;
            riskCountdownTimer = null;
            if (t != null) t.cancel();
            AlertDialog d = riskDialog;
            riskDialog = null;
            riskDialogOwnerActivity = null;
            RISK_DIALOG_OVERLAY = false;
            if (d != null) {
                d.setOnDismissListener(null);
                if (d.isShowing()) d.dismiss();
            }
        } catch (Throwable ignored) {
        }
    }

    /** Root-side existence check of the global flag stored in the module app's data dir. */
    private static boolean checkRiskAcceptedGlobalRoot() {
        try {
            String cmd = "if [ -f " + shQuote(RISK_GLOBAL_FLAG_PATH) + " ]; then echo MTM_YES; else echo MTM_NO; fi";
            SuResult r = suExec(cmd, 8000L);
            if (r.out != null && r.out.contains("MTM_YES")) return true;
            if (r.code != 0) {
                SuResult r2 = suExecOneShot(cmd, 8000L);
                return r2.out != null && r2.out.contains("MTM_YES");
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Cached global flag check (root-backed). Populated early by preloadRiskAcceptedGlobal(). */
    private static boolean isRiskAcceptedGlobal() {
        int st = RISK_GLOBAL_STATE.get();
        if (st == 1) return true;
        if (st == 2) return false;
        boolean ok = checkRiskAcceptedGlobalRoot();
        RISK_GLOBAL_STATE.set(ok ? 1 : 2);
        return ok;
    }

    /** Persists the global accepted flag into the module app's own data dir (async, root). */
    private static void persistRiskAcceptedGlobal() {
        Thread t = new Thread(() -> {
            try {
                String cmd = "D=/data/user/0/" + MODULE_PKG_NAME + "; mkdir -p $D/files 2>/dev/null; "
                        + "echo 1 > " + shQuote(RISK_GLOBAL_FLAG_PATH) + "; "
                        + "U=$(stat -c %u $D 2>/dev/null); "
                        + "[ -n \"$U\" ] && chown -R \"$U:$U\" $D/files 2>/dev/null; "
                        + "C=$(ls -dZ $D 2>/dev/null | awk '{print $1}'); "
                        + "[ -n \"$C\" ] && chcon -R \"$C\" $D/files 2>/dev/null; "
                        + "echo MTM_RISK_SAVED";
                SuResult r = suExecOneShot(cmd, 10000L);
                logStatic(Log.INFO, "[risk-dialog] persist global accepted flag rc=" + r.code
                        + " out=" + (r.out == null ? "" : r.out.trim()), null);
            } catch (Throwable t2) {
                logStatic(Log.WARN, "[risk-dialog] persist global accepted flag failed", t2);
            }
        }, "mtm-risk-save");
        t.setDaemon(true);
        t.start();
    }

    /** Preloads the global flag off the main thread right after hooks are installed. */
    private static void preloadRiskAcceptedGlobal() {
        Thread t = new Thread(() -> {
            boolean ok = isRiskAcceptedGlobal();
            if (ok) {
                RISK_ACCEPTED_SESSION.set(true);
                logStatic(Log.INFO, "[risk-dialog] global accepted flag found (module data dir)", null);
            }
        }, "mtm-risk-preload");
        t.setDaemon(true);
        t.start();
    }

    private static boolean isRiskAccepted(Context ctx) {
        if (RISK_ACCEPTED_SESSION.get()) return true;
        // Only the global flag in the MODULE app's own data dir counts; legacy per-app
        // SharedPreferences in scoped apps are intentionally ignored (clearing module data
        // must make the disclaimer appear again for every scoped app).
        if (isRiskAcceptedGlobal()) {
            RISK_ACCEPTED_SESSION.set(true);
            return true;
        }
        return false;
    }

    private static void markRiskAccepted(Context ctx) {
        RISK_ACCEPTED_SESSION.set(true);
        RISK_GLOBAL_STATE.set(1);
        persistRiskAcceptedGlobal();
    }

    /** Resolves the MODULE's own app label from module APK app_name resource (no hardcoded string). */
    private static String resolveModuleAppLabel(Context ctx) {
        String src = sModuleApkPath;
        if (src == null) {
            try {
                src = ctx.getPackageManager().getApplicationInfo("io.github.luoyangshovel.migratetome", 0).sourceDir;
            } catch (Throwable ignored) {
            }
        }
        if (src != null) {
            try {
                PackageManager pm = ctx.getPackageManager();
                android.content.pm.PackageInfo pi = pm.getPackageArchiveInfo(src, 0);
                if (pi != null && pi.applicationInfo != null && pi.applicationInfo.labelRes != 0) {
                    android.content.res.AssetManager am = android.content.res.AssetManager.class
                            .getDeclaredConstructor().newInstance();
                    Method add = android.content.res.AssetManager.class.getMethod("addAssetPath", String.class);
                    add.invoke(am, src);
                    android.content.res.Resources res = new android.content.res.Resources(am,
                            ctx.getResources().getDisplayMetrics(), null);
                    String label = res.getString(pi.applicationInfo.labelRes);
                    if (label != null && label.trim().length() > 0) return label.trim();
                }
            } catch (Throwable t) {
                logStatic(Log.WARN, "[risk-dialog] read module APK label failed", t);
            }
        }
        try {
            Context mc = ctx.createPackageContext("io.github.luoyangshovel.migratetome", Context.CONTEXT_IGNORE_SECURITY);
            CharSequence cs = mc.getApplicationInfo().loadLabel(mc.getPackageManager());
            if (cs != null && cs.toString().trim().length() > 0) return cs.toString().trim();
        } catch (Throwable ignored) {
        }
        return "Migrate To Me";
    }

    private static void requestRiskDisclaimerOnMainThread(final String reason) {
        try {
            MAIN_HANDLER.post(new Runnable() {
                @Override
                public void run() {
                    showRiskDisclaimerOnMainThread(reason, 0);
                }
            });
        } catch (Throwable t) {
            logStatic(Log.ERROR, "[risk-dialog] failed to post to main Handler", t);
        }
    }

    private static void showRiskDisclaimerOnMainThread(final String reason, final int attempt) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            requestRiskDisclaimerOnMainThread(reason + "(repost)");
            return;
        }
        // Only shown if root-gate block dialog is NOT shown, and 确定 was never clicked before.
        if (NO_ROOT_BLOCK.get() || FORCE_STOPPING.get() || RISK_ACCEPTED_SESSION.get()) {
            return;
        }
        if (!GATE_DECIDED.get()) {
            // Root check still running -> wait so root dialog (if any) always comes first.
            if (attempt < 40) {
                MAIN_HANDLER.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        showRiskDisclaimerOnMainThread(reason + "(wait-gate)", attempt + 1);
                    }
                }, 200L);
            }
            return;
        }

        Context prefCtx = appContext;
        if (prefCtx == null) {
            Activity cur = topActivityRef.get();
            if (cur != null) prefCtx = cur.getApplicationContext();
        }
        if (isRiskAccepted(prefCtx)) {
            RISK_ACCEPTED_SESSION.set(true);
            return;
        }
        // Root dialog is currently visible -> never overlap it.
        AlertDialog rootDlg = activeDialog;
        if (rootDlg != null && rootDlg.isShowing()) {
            return;
        }

        final Activity owner = findBestActivityContext();
        if (owner == null || !isActivityUsable(owner)) {
            if (attempt < 40) {
                MAIN_HANDLER.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        showRiskDisclaimerOnMainThread(reason + "(wait-activity)", attempt + 1);
                    }
                }, 250L);
            }
            return;
        }

        // Already showing -> nothing to do (overlay dialog survives Activity switches).
        AlertDialog showing = riskDialog;
        if (showing != null && showing.isShowing()
                && (RISK_DIALOG_OVERLAY || riskDialogOwnerActivity == owner)) {
            return;
        }
        // Showing on an older Activity -> dismiss and re-create on the current Activity (countdown continues).
        dismissRiskDialogSilently();

        try {
            String appLabel = resolveModuleAppLabel(owner);
            String msg = "本项目（" + appLabel + "）目前仍处于实验性阶段，仅经过作者少量测试，无法保证在所有情况下均能正常完成数据恢复。作者不对因使用本项目而产生的任何数据异常或损失承担责任，相关风险及后果均由使用者自行承担。\n"
                    + "使用本项目可能出现但不限于以下问题：\n"
                    + "1. 联系人、通话记录、短信及媒体文件遗漏、重复、错乱或损坏，以及导致的相关数据库崩溃；\n"
                    + "2. 应用程序崩溃、数据丢失。\n"
                    + "恢复完成后请务必检查数据的完整性，建议提前备份重要数据。\n"
                    + "若您已充分了解并愿意承担上述风险，请等待倒计时结束后点击「确定」继续；若无法接受，请点击「退出」终止操作。";

            // Activity-anchored dialog (part of the transfer app's own window layer): hides together
            // with the app when going to home/recents, keeps above app dialogs/popups via hooks.
            AlertDialog dialog = buildRiskDialog(owner, owner, msg);
            showModuleDialog(dialog);
            riskDialog = dialog;
            riskDialogOwnerActivity = owner;
            RISK_DIALOG_OVERLAY = false;

            final android.widget.Button okBtn = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            if (okBtn != null) {
                // Pin OK button width to worst-case text ("确定（10）") so the 退出 button never shifts.
                try {
                    float tW = Math.max(okBtn.getPaint().measureText(OK_TEXT + "（10）"),
                            okBtn.getPaint().measureText(OK_TEXT + "（99）"));
                    float density = owner.getResources().getDisplayMetrics().density;
                    int fixedW = (int) Math.ceil(tW + okBtn.getPaddingLeft() + okBtn.getPaddingRight() + 8f * density);
                    android.view.ViewGroup.LayoutParams lp = okBtn.getLayoutParams();
                    if (lp != null) {
                        lp.width = fixedW;
                        okBtn.setLayoutParams(lp);
                    }
                    okBtn.setMinWidth(fixedW);
                    okBtn.setMinimumWidth(fixedW);
                } catch (Throwable ignored) {
                }
                long now = android.os.SystemClock.elapsedRealtime();
                if (riskCountdownEndElapsed <= 0L) {
                    riskCountdownEndElapsed = now + RISK_COUNTDOWN_SECONDS * 1000L;
                }
                long remainMs = riskCountdownEndElapsed - now;
                if (remainMs <= 0L) {
                    okBtn.setText(OK_TEXT);
                    okBtn.setEnabled(true);
                } else {
                    long initSec = (remainMs + 999L) / 1000L;
                    okBtn.setText(OK_TEXT + "（" + initSec + "）");
                    okBtn.setEnabled(false);
                    android.os.CountDownTimer timer = new android.os.CountDownTimer(remainMs, 200L) {
                        @Override
                        public void onTick(long millisUntilFinished) {
                            try {
                                long sec = (millisUntilFinished + 999L) / 1000L;
                                okBtn.setText(OK_TEXT + "（" + sec + "）");
                                okBtn.setEnabled(false);
                            } catch (Throwable ignored) {
                            }
                        }

                        @Override
                        public void onFinish() {
                            try {
                                okBtn.setText(OK_TEXT);
                                okBtn.setEnabled(true);
                            } catch (Throwable ignored) {
                            }
                        }
                    };
                    riskCountdownTimer = timer;
                    timer.start();
                }
            }
            logStatic(Log.INFO, "[risk-dialog] shown on " + owner.getClass().getName()
                    + " (reason=" + reason + ")", null);
        } catch (Throwable t) {
            dismissRiskDialogSilently();
            logStatic(Log.ERROR, "[risk-dialog] failed to show (attempt=" + attempt + ")", t);
            if (attempt < 10) {
                MAIN_HANDLER.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        showRiskDisclaimerOnMainThread(reason + "(retry-exception)", attempt + 1);
                    }
                }, 400L);
            }
        }
    }

    /** Builds the risk disclaimer dialog (application context for overlay variant). */
    private static AlertDialog buildRiskDialog(final Context ctx, final Activity owner, String msg) {
        AlertDialog.Builder builder = new AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        builder.setTitle("风险提示与免责声明");
        builder.setMessage(msg);
        builder.setCancelable(false);
        builder.setNegativeButton("退出", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                dismissRiskDialogSilently();
                Activity cur = findBestActivityContext();
                performForceStop(cur != null ? cur : owner);
            }
        });
        builder.setPositiveButton(OK_TEXT, new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                // Only clickable once countdown has finished (button is disabled until then).
                markRiskAccepted(appContext != null ? appContext : owner);
                dismissRiskDialogSilently();
            }
        });

        final AlertDialog dialog = builder.create();
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                return keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE
                        || keyCode == KeyEvent.KEYCODE_MENU;
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                android.os.CountDownTimer t = riskCountdownTimer;
                riskCountdownTimer = null;
                if (t != null) t.cancel();
                if (riskDialog == d) {
                    riskDialog = null;
                    riskDialogOwnerActivity = null;
                    RISK_DIALOG_OVERLAY = false;
                }
                // Re-show if dismissed abnormally without 确定 / 退出.
                if (!RISK_ACCEPTED_SESSION.get() && !FORCE_STOPPING.get()
                        && !NO_ROOT_BLOCK.get() && !isRiskAccepted(appContext != null ? appContext : owner)) {
                    requestRiskDisclaimerOnMainThread("risk-unexpected-dismiss");
                }
            }
        });
        return dialog;
    }

    private static Activity findBestActivityContext() {
        Activity act = topActivityRef.get();
        if (isActivityUsable(act)) {
            return act;
        }
        return null;
    }

    private static boolean isActivityUsable(Activity act) {
        if (act == null) return false;
        try {
            if (act.isFinishing()) return false;
            if (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed()) return false;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Force stop logic (forceStopPackage reflection + layered fallbacks)
    // -------------------------------------------------------------------------

    /**
     * Execution order on clicking "确定":
     *  Step 1: Reflect ActivityManager.forceStopPackage("com.coloros.backuprestore").
     *          Catches SecurityException, hidden-API NoSuchMethodException/IllegalAccessException,
     *          InvocationTargetException (unwraps root cause for exact logging). Never assumed to succeed.
     *  Step 2 (always executed if process is still alive to guarantee exit):
     *          a) ActivityManager.killBackgroundProcesses(TARGET_PKG) (logged; SecurityException expected
     *             on target because target 17.6.2 does NOT declare KILL_BACKGROUND_PROCESSES).
     *          b) activity.finishAndRemoveTask() (fallback activity.finish() if needed).
     *          c) android.os.Process.killProcess(android.os.Process.myPid()) + System.exit(0).
     *             Killing own PID is the deterministic terminal fallback that works without ANY special
     *             permission and terminates the whole main process (where all target components live).
     *
     * Every path taken, its success/failure, and exception details are written to LSPosed log.
     */
    private static void performForceStop(final Activity clickedOwner) {
        if (!FORCE_STOPPING.compareAndSet(false, true)) {
            logStatic(Log.INFO, "[force-stop] already running, ignoring duplicate click", null);
            return;
        }

        Context serviceCtx = appContext != null ? appContext
                : (clickedOwner != null ? clickedOwner.getApplicationContext() : null);
        ActivityManager am = null;
        if (serviceCtx != null) {
            try {
                am = (ActivityManager) serviceCtx.getSystemService(Context.ACTIVITY_SERVICE);
            } catch (Throwable t) {
                logStatic(Log.WARN, "[force-stop] getSystemService(ACTIVITY_SERVICE) failed", t);
            }
        }

        // ---- Step 1: ActivityManager.forceStopPackage via reflection ----
        boolean forceStopOk = false;
        try {
            logStatic(Log.INFO, "[force-stop] Step 1 attempt: reflect ActivityManager.forceStopPackage(\""
                    + sActivePkg + "\")", null);
            if (am == null) {
                throw new IllegalStateException("ActivityManager service is null");
            }
            Method m = ActivityManager.class.getDeclaredMethod("forceStopPackage", String.class);
            try {
                m.setAccessible(true);
            } catch (Throwable t) {
                logStatic(Log.WARN, "[force-stop] forceStopPackage.setAccessible(true) failed: " + t, t);
            }
            m.invoke(am, sActivePkg);
            forceStopOk = true;
            logStatic(Log.INFO, "[force-stop] Step 1 SUCCESS: forceStopPackage returned normally", null);
        } catch (Throwable t) {
            Throwable real = unwrap(t);
            logStatic(Log.WARN, "[force-stop] Step 1 FAILED: forceStopPackage threw "
                    + real.getClass().getName() + ": " + real.getMessage()
                    + " -> falling back to local process/task termination", real);
        }

        // ---- Step 2a: killBackgroundProcesses (optional, permission-gated) ----
        try {
            if (am != null) {
                am.killBackgroundProcesses(sActivePkg);
                logStatic(Log.INFO, "[force-stop] Step 2a: killBackgroundProcesses returned normally "
                        + "(note: ineffective on foreground process even when permitted)", null);
            }
        } catch (Throwable t) {
            Throwable real = unwrap(t);
            logStatic(Log.WARN, "[force-stop] Step 2a killBackgroundProcesses failed: "
                    + real.getClass().getName() + ": " + real.getMessage(), real);
        }

        // ---- Step 2b: finishAndRemoveTask on hooked/top Activity ----
        Activity finishTarget = isActivityUsable(clickedOwner) ? clickedOwner : findBestActivityContext();
        if (finishTarget != null) {
            try {
                finishTarget.finishAndRemoveTask();
                logStatic(Log.INFO, "[force-stop] Step 2b: activity.finishAndRemoveTask() called on "
                        + finishTarget.getClass().getName(), null);
            } catch (Throwable t) {
                logStatic(Log.WARN, "[force-stop] Step 2b finishAndRemoveTask failed, trying finish(): " + t, t);
                try {
                    finishTarget.finishAffinity();
                    logStatic(Log.INFO, "[force-stop] Step 2b fallback finishAffinity() called", null);
                } catch (Throwable t2) {
                    logStatic(Log.ERROR, "[force-stop] Step 2b finishAffinity also failed", t2);
                }
            }
        } else {
            logStatic(Log.WARN, "[force-stop] Step 2b: no usable Activity for finishAndRemoveTask", null);
        }

        // ---- Step 2c: kill current process (guaranteed to work for own PID without special perms) ----
        // Written BEFORE killing so LSPosed log receives it even though process dies immediately after.
        int pid = android.os.Process.myPid();
        logStatic(Log.WARN, "[force-stop] Step 2c (FINAL): calling Process.killProcess(" + pid
                + ") now (forceStopPackageSucceededEarlier=" + forceStopOk + "); process exiting immediately", null);
        try {
            android.os.Process.killProcess(pid);
        } catch (Throwable t) {
            logStatic(Log.ERROR, "[force-stop] Process.killProcess threw (extremely unexpected)", t);
        }
        // If still alive 500ms later (e.g. native SIGKILL blocked somehow), exit VM via Runtime.
        MAIN_HANDLER.postDelayed(new Runnable() {
            @Override
            public void run() {
                logStatic(Log.WARN, "[force-stop] process still alive after killProcess; calling Runtime.exit(0)", null);
                System.exit(0);
            }
        }, 500L);
    }

    // -------------------------------------------------------------------------
    // Small helpers
    // -------------------------------------------------------------------------

    private static String getCurrentProcessName(PackageReadyParam param) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                String p = Application.getProcessName();
                if (p != null && !p.isEmpty()) return p;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (param.getApplicationInfo() != null && param.getApplicationInfo().processName != null) {
                return param.getApplicationInfo().processName;
            }
        } catch (Throwable ignored) {
        }
        return sActivePkg;
    }

    private static Class<?> findClassWithAliases(ClassLoader loader, String... names) {
        for (String n : names) {
            try {
                return Class.forName(n, false, loader);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** Invokes original method body without re-entering our hook. Falls back to Method.invoke. */
    private Object invokeOriginalMethod(Method m, Object self, Object... args) throws Throwable {
        try {
            return getInvoker(m).setType(XposedInterface.Invoker.Type.ORIGIN).invoke(self, args);
        } catch (Throwable t) {
            Throwable real = unwrap(t);
            // If ORIGIN invoker itself failed (not target's internal exception), fall back to plain reflection.
            if (real instanceof NoSuchMethodError || real instanceof UnsupportedOperationException
                    || real instanceof AbstractMethodError) {
                try {
                    return m.invoke(self, args);
                } catch (InvocationTargetException ite) {
                    throw unwrap(ite);
                }
            }
            throw real;
        }
    }

    private static Throwable unwrap(Throwable t) {
        while (t instanceof InvocationTargetException && ((InvocationTargetException) t).getTargetException() != null) {
            t = ((InvocationTargetException) t).getTargetException();
        }
        return t;
    }

    /** Instance log wrapper -> LSPosed log. */
    private void xlog(int priority, String msg, Throwable t) {
        try {
            if (t != null) {
                log(priority, TAG, msg, t);
            } else {
                log(priority, TAG, msg);
            }
        } catch (Throwable ignored) {
            // Never let logging failure crash hooked app.
        }
        // Also mirror to logcat under tag MigrateToMe for easy `adb logcat -s MigrateToMe` debugging.
        try {
            if (priority == Log.WARN || priority == Log.ERROR) {
                if (t != null) Log.e(TAG, msg, t); else Log.w(TAG, msg);
            } else {
                Log.i(TAG, msg);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Static log helper (uses saved instance reference). */
    private static volatile MainModule sInstanceForLog;

    private static void logStatic(int priority, String msg, Throwable t) {
        MainModule inst = sInstanceForLog;
        if (inst != null) {
            inst.xlog(priority, msg, t);
        } else {
            try {
                Log.println(priority, TAG, msg);
            } catch (Throwable ignored) {
            }
        }
    }

    // =====================================================================
    // Meizu 换机助手 (com.meizu.datamigration 12.1.1) adaptation
    // =====================================================================

    private static final String MEIZU_STATE_DIR = "/data/local/tmp/mtm_meizu_state";
    private static final ThreadLocal<Boolean> MEIZU_FORCE_SYSAPP = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicLong MEIZU_RESTORED_BYTES =
            new java.util.concurrent.atomic.AtomicLong();
    /** Pretends every package is in AppConfig.dataWhitelist so all apps may transfer data. */
    private static final List<String> MEIZU_ALL_DATA_WHITELIST = new java.util.AbstractList<String>() {
        @Override
        public String get(int index) {
            throw new IndexOutOfBoundsException("index=" + index);
        }

        @Override
        public int size() {
            return 0;
        }

        @Override
        public boolean contains(Object o) {
            return o instanceof String;
        }

        @Override
        public boolean containsAll(java.util.Collection<?> c) {
            return true;
        }
    };

    /**
     * Meizu 换机助手 (upuphone bxmover engine) on a non-Flyme ROM:
     *  - spoof Meizu/Flyme 11 + system-app flag so the app unlocks the full "新手机 / 旧手机" engine;
     *  - replace the Flyme-only PackageManagerService extensions (staged slice backup/restore, clone copy,
     *    restoreAndroidDataOwner, ...) with root file operations (MeizuRootHelper);
     *  - replace silent package install/uninstall + permission/appops migration with root commands.
     */
    private void installMeizuCompatHooks(final ClassLoader loader) {
        // --- 1. SysUtils device spoof: report Meizu Flyme 11 ---
        try {
            Class<?> su = Class.forName("com.upuphone.bxmover.base.common.utils.SysUtils", false, loader);
            hookByName(su, "meizu.sys.isMeizu", "isMeizu", 0, chain -> Boolean.TRUE);
            hookByName(su, "meizu.sys.isSupportFlyme", "isSupportFlyme", 0, chain -> Boolean.TRUE);
            hookByName(su, "meizu.sys.isFlymeLiteOs", "isFlymeLiteOs", 0, chain -> Boolean.FALSE);
            hookByName(su, "meizu.sys.getSystemType", "getSystemType", 0, chain -> Integer.valueOf(0));
            hookByName(su, "meizu.sys.getMFlymeVersionMajor", "getMFlymeVersionMajor", 0, chain -> Integer.valueOf(11));
            hookByName(su, "meizu.sys.getFlymeVersionMajor", "getFlymeVersionMajor", 0, chain -> Integer.valueOf(11));
            hookByName(su, "meizu.sys.compareFlymeVersion", "compareFlymeVersion", 1, chain -> Integer.valueOf(1));
            xlog(Log.INFO, "[meizu] SysUtils Meizu/Flyme spoof installed", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] SysUtils spoof failed", t);
        }
        // HomeActivity only shows the "新手机" button when Services.isSysApp() is true.
        try {
            Class<?> svc = Class.forName("com.upuphone.bxmover.base.common.base.Services", false, loader);
            hookByName(svc, "meizu.svc.isSysApp", "isSysApp", 0, chain -> Boolean.TRUE);
            hookByName(svc, "meizu.svc.isBiggerThanF8", "isBiggerThanF8", 0, chain -> Boolean.TRUE);
            xlog(Log.INFO, "[meizu] Services.isSysApp -> true", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] Services spoof failed", t);
        }
        // --- 2. App size via StorageStats (needs PermissionUtils.isSysApp only inside loadAppInfo) ---
        try {
            Class<?> ac = Class.forName("com.upuphone.bxmover.migration.app.AppCollector", false, loader);
            hookByName(ac, "meizu.size.loadAppInfo", "loadAppInfo", 4, chain -> {
                Boolean prev = MEIZU_FORCE_SYSAPP.get();
                MEIZU_FORCE_SYSAPP.set(Boolean.TRUE);
                try {
                    return chain.proceed();
                } finally {
                    if (prev == null) MEIZU_FORCE_SYSAPP.remove();
                    else MEIZU_FORCE_SYSAPP.set(prev);
                }
            });
            Class<?> pu = Class.forName("com.upuphone.bxmover.base.common.utils.PermissionUtils", false, loader);
            hookByName(pu, "meizu.size.isSysApp", "isSysApp", 1, chain -> {
                if (Boolean.TRUE.equals(MEIZU_FORCE_SYSAPP.get())) return Boolean.TRUE;
                return chain.proceed();
            });
            xlog(Log.INFO, "[meizu] app-size StorageStats unlock installed", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] app-size unlock failed", t);
        }
        // --- 2b. Drop the original dataWhitelist/dataBlacklist gate: every listed app is allowed to transfer data ---
        try {
            Class<?> appCfg = Class.forName("com.upuphone.bxmover.migration.app.AppConfig", false, loader);
            hookByName(appCfg, "meizu.data.allApps", "getDataWhitelist", 0, chain -> MEIZU_ALL_DATA_WHITELIST);
            hookByName(appCfg, "meizu.data.noBlacklist", "getDataBlacklist", 0,
                    chain -> java.util.Collections.<String>emptyList());
            xlog(Log.INFO, "[meizu] dataWhitelist bypass installed (all apps transfer data)", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] dataWhitelist bypass failed", t);
        }
        // --- 3. Replace Flyme PackageManagerService extensions (com.upuphone.bxmover.migration.utils.j) ---
        // 12.1.1 obfuscated method names: z1 watchDeath, m1 backupStaged, l1 restoreData, f1 cloneData,
        // v1 restoreOwner, g1 recoveredSize, h1 totalSize, i1 interrupt, j1 removeRf, k1 reset,
        // x1 captureLogStart, y1 captureLogStop, n1 clearSelf, o1 clearCache, p1 fixupDir, e1 powerWhitelist.
        try {
            Class<?> jc = Class.forName("com.upuphone.bxmover.migration.utils.j", false, loader);
            hookByName(jc, "meizu.pm.watchDeath", "z1", 2, chain -> Boolean.TRUE);
            hookByName(jc, "meizu.pm.backupStaged", "m1", 3, chain -> {
                String src = String.valueOf(chain.getArg(0));
                String dst = String.valueOf(chain.getArg(1));
                int weight = 500;
                Object w = chain.getArg(2);
                if (w instanceof Number) weight = ((Number) w).intValue();
                return Integer.valueOf(meizuSliceBackup(src, dst, weight));
            });
            hookByName(jc, "meizu.pm.restoreData", "l1", 2, chain -> {
                String src = String.valueOf(chain.getArg(0));
                String dst = String.valueOf(chain.getArg(1));
                return Integer.valueOf(meizuSliceRestore(src, dst));
            });
            hookByName(jc, "meizu.pm.cloneData", "f1", 3, chain -> {
                String src = String.valueOf(chain.getArg(1));
                String dst = String.valueOf(chain.getArg(2));
                meizuCloneCopy(src, dst);
                return null;
            });
            hookByName(jc, "meizu.pm.restoreOwner", "v1", 3, chain -> {
                String dir = String.valueOf(chain.getArg(1));
                Object pkg = chain.getArg(2);
                meizuFixOwner(dir, pkg instanceof String ? (String) pkg : null);
                return null;
            });
            hookByName(jc, "meizu.pm.recoveredSize", "g1", 0, chain -> Long.valueOf(MEIZU_RESTORED_BYTES.get() / 1024L));
            hookByName(jc, "meizu.pm.totalSize", "h1", 1, chain -> Long.valueOf(meizuPathSizeKb(String.valueOf(chain.getArg(0)))));
            hookByName(jc, "meizu.pm.interrupt", "i1", 0, chain -> null);
            hookByName(jc, "meizu.pm.removeRf", "j1", 1, chain -> null);
            hookByName(jc, "meizu.pm.reset", "k1", 0, chain -> {
                Thread th = new Thread(() -> suExec("rm -rf " + shQuote(MEIZU_STATE_DIR), 8000L), "mtm-meizu-reset");
                th.setDaemon(true);
                th.start();
                return null;
            });
            hookByName(jc, "meizu.pm.captureLogStart", "x1", 1, chain -> null);
            hookByName(jc, "meizu.pm.captureLogStop", "y1", 0, chain -> null);
            hookByName(jc, "meizu.pm.clearSelf", "n1", 0, chain -> null);
            hookByName(jc, "meizu.pm.clearCache", "o1", 1, chain -> null);
            hookByName(jc, "meizu.pm.fixupDir", "p1", 3, chain -> {
                Object f = chain.getArg(1);
                if (f instanceof File) meizuFixOwner(((File) f).getAbsolutePath(), null);
                return null;
            });
            hookByName(jc, "meizu.pm.powerWhitelist", "e1", 1, chain -> {
                final String pkg = String.valueOf(chain.getArg(0));
                Thread th = new Thread(() -> suExec("dumpsys deviceidle whitelist +" + pkg + " >/dev/null 2>&1", 8000L), "mtm-meizu-wl");
                th.setDaemon(true);
                th.start();
                return null;
            });
            xlog(Log.INFO, "[meizu] Flyme PackageManager extension hooks installed", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] Flyme PM hooks failed", t);
        }
        // --- 4. Root APK installer (of.j.B is bypassed) ---
        try {
            Class<?> qj = Class.forName("of.j", false, loader);
            hookByName(qj, "meizu.install", "B", 2,
                    chain -> meizuInstallApk(chain.getArg(0), chain.getArg(1), loader));
            xlog(Log.INFO, "[meizu] root installer hook installed (of.j)", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] installer hook failed", t);
        }
        // --- 5. Package uninstall (FlymeInstallerService binder does not exist) ---
        try {
            Class<?> pdh = Class.forName("com.upuphone.bxmover.migration.utils.PackageDeleteHelper", false, loader);
            hookByName(pdh, "meizu.uninstall", "deletePackage", 1, chain ->
                    Integer.valueOf(meizuRootUninstall(String.valueOf(chain.getArg(0)))));
            hookByName(pdh, "meizu.uninstallAsUser", "deletePackageAsUser", 2, chain ->
                    Integer.valueOf(meizuRootUninstall(String.valueOf(chain.getArg(0)))));
            xlog(Log.INFO, "[meizu] root uninstall hook installed", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] uninstall hook failed", t);
        }
        // --- 6. SMS write gate: skip default-SMS-role check (root WRITE_SMS appop granted) ---
        try {
            Class<?> smsB = Class.forName("com.upuphone.bxmover.migration.message.sms.b", false, loader);
            hookByName(smsB, "meizu.sms.allow", "a", 3, chain -> Boolean.TRUE);
            hookByName(smsB, "meizu.sms.roleHeld", "b", 1, chain -> Boolean.TRUE);
            // Existing-SMS dedupe query: use the generic (non-Flyme) column set because the
            // local telephony provider has no uuid / is_favorite columns.
            hookByName(smsB, "meizu.sms.existing", "d", 2,
                    chain -> chain.proceed(new Object[]{chain.getArg(0), Boolean.FALSE}));
            // Strip Flyme-only extended columns from ContentValues before bulkInsert.
            Class<?> uc = Class.forName("com.upuphone.bxmover.migration.utils.c", false, loader);
            hookByName(uc, "meizu.sms.sanitizeInsert", "e1", 6, chain -> {
                try {
                    Object uri = chain.getArg(1);
                    Object list = chain.getArg(2);
                    if (uri != null && String.valueOf(uri).contains("sms") && list instanceof List) {
                        meizuSanitizeSmsValues(chain.getArg(0), uri, (List<?>) list);
                    }
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });
            xlog(Log.INFO, "[meizu] sms write gate shim installed", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] sms gate hook failed", t);
        }
        // --- 6b. When this device acts as the OLD phone (sender), hide the "系统设置" item ---
        // NOTE: do NOT hook the shared "remote/local are system apps" gate (ae.b.p()):
        // TypeSelectSender (sender/m) also uses it to build the selected app list (appList),
        // and GroupSortBean uses it to keep app data sizes. Forcing it false left appList empty
        // and only contacts/sms/calllog were sent. Instead strip the SETTING bean from the
        // TypeSelect view model right before its displayTypeMap is rebuilt (typeselect.i.w()).
        try {
            Class<?> tsvm = Class.forName("com.upuphone.bxmover.business.boxing.widget.typeselect.i", false, loader);
            hookByName(tsvm, "meizu.hideSettingItem", "w", 0, chain -> {
                try {
                    meizuStripSettingItem(chain.getThisObject());
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });
            xlog(Log.INFO, "[meizu] sender system-settings item hidden", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] hide setting item hook failed", t);
        }
        // --- 6c. Receiver: skip restoring all "系统设置" items and mark them failed ---
        // The sender's SETTING category is migration.base.d.settingTypes:
        // 10 alarm, 12 display, 13 browser, 14 wallpaper, 15 account, 16 mail, 18 wifi,
        // 19 note, 20 sound_recorder, 21 gallery_hide, 22 scene_engine, 23 sos, 24 safebox, 39 desktop.
        // RestoreService routes both single files (d.u1) and groups (d.v1) through MigrationManager;
        // intercept there, never run the Flyme settings restore, and immediately report an error so
        // the restore controller marks the item failed and moves on.
        try {
            Class<?> migD = Class.forName("com.upuphone.bxmover.migration.d", false, loader);
            final Class<?> fileBeanCls = Class.forName("com.upuphone.bxmover.migration.base.FileBean", false, loader);
            final Method getFileType = fileBeanCls.getMethod("getType");
            hookByName(migD, "meizu.skipSetting.restoreFile", "u1", 3, chain -> {
                int ft = -1;
                try {
                    Object v = getFileType.invoke(chain.getArg(0));
                    if (v instanceof Integer) ft = ((Integer) v).intValue();
                } catch (Throwable ignored) {
                }
                if (meizuIsSettingType(ft)) {
                    logStatic(Log.INFO, "[meizu] skip setting restore (file) type=" + ft, null);
                    meizuFailRestoreCallback(chain.getArg(1), 6, "数据类型不需要恢复");
                    return null;
                }
                return chain.proceed();
            });
            hookByName(migD, "meizu.skipSetting.restoreGroup", "v1", 3, chain -> {
                int ft = meizuGroupFirstFileType(chain.getArg(0), getFileType);
                if (meizuIsSettingType(ft)) {
                    logStatic(Log.INFO, "[meizu] skip setting restore (group) type=" + ft, null);
                    meizuFailRestoreCallback(chain.getArg(1), 6, "数据类型不需要恢复");
                    return null;
                }
                return chain.proceed();
            });
            xlog(Log.INFO, "[meizu] receiver setting-restore skip installed", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] setting-restore skip hook failed", t);
        }
        // --- 7. Permission / appops migration via root ---
        installMeizuPermissionShims(loader);
        // --- 8. Extra appops for this package ---
        Thread th = new Thread(() -> {
            suExecOneShot("appops set " + MEIZU_PKG + " GET_USAGE_STATS allow >/dev/null 2>&1; "
                    + "appops set " + MEIZU_PKG + " WRITE_SMS allow >/dev/null 2>&1; "
                    + "appops set " + MEIZU_PKG + " MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1", 20000L);
        }, "mtm-meizu-appops");
        th.setDaemon(true);
        th.start();
    }

    /** Hooks every overload matching name+argCount (not just the first one). */
    private void hookByNameAll(Class<?> cls, String id, String methodName, int paramCount,
                               XposedInterface.Hooker hooker) {
        try {
            int n = 0;
            for (Method m : cls.getDeclaredMethods()) {
                if (!m.getName().equals(methodName) || m.getParameterCount() != paramCount) continue;
                hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("mtm:" + id + "#" + n)
                        .intercept(hooker);
                n++;
            }
            if (n == 0) {
                logStatic(Log.WARN, "shim method not found: " + cls.getName() + "#" + methodName + "/" + paramCount, null);
            } else {
                logStatic(Log.INFO, "installed shim [" + id + "] x" + n + " on " + cls.getName() + "#" + methodName, null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "failed to install shim [" + id + "]", t);
        }
    }

    /**
     * Replaces the bundled permission-migration library's privileged PackageManager / AppOpsManager
     * calls with root `pm grant|revoke` and `cmd appops set --uid` commands.
     */
    private void installMeizuPermissionShims(final ClassLoader loader) {
        try {
            // com.migrate.permission.a: static reflection helpers around PackageManager
            Class<?> pa = Class.forName("com.migrate.permission.a", false, loader);
            for (Method m : pa.getDeclaredMethods()) {
                final Method fm = m;
                try {
                    int pc = m.getParameterCount();
                    if (pc == 4 && Modifier.isStatic(m.getModifiers())) {
                        Class<?>[] pt = m.getParameterTypes();
                        if (pt[0] == PackageManager.class && pt[1] == String.class && pt[2] == UserHandle.class && pt[3] == String.class) {
                            // getPermissionFlags(pm, pkg, user, perm)
                            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                    .setId("mtm:meizu.perm.getFlags").intercept(chain -> Integer.valueOf(0));
                        } else if (pt[0] == PackageManager.class && pt[1] == String.class && pt[2] == String.class && pt[3] == UserHandle.class) {
                            // grantRuntimePermission(pm, pkg, perm, user)
                            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                    .setId("mtm:meizu.perm.grant").intercept(chain -> {
                                String pkg = String.valueOf(chain.getArg(1));
                                String perm = String.valueOf(chain.getArg(2));
                                int user = meizuUserHandleId(chain.getArg(3));
                                suExec("pm grant --user " + user + " " + pkg + " " + perm + " >/dev/null 2>&1", 20000L);
                                return null;
                            });
                        }
                    } else if (pc == 6 && Modifier.isStatic(m.getModifiers())
                            && m.getName().equals("a")) {
                        // updatePermissionFlags(pm, pkg, perm, mask, value, user) -> root has no CLI, skip
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:meizu.perm.updateFlags").intercept(chain -> null);
                    } else if (pc == 4 && Modifier.isStatic(m.getModifiers())
                            && m.getName().equals("b")) {
                        // revokeRuntimePermission(pm, pkg, perm, user)
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:meizu.perm.revoke").intercept(chain -> {
                            String pkg = String.valueOf(chain.getArg(1));
                            String perm = String.valueOf(chain.getArg(2));
                            int user = meizuUserHandleId(chain.getArg(3));
                            suExec("pm revoke --user " + user + " " + pkg + " " + perm + " >/dev/null 2>&1", 20000L);
                            return null;
                        });
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] permission helper class not found", t);
        }
        try {
            // com.migrate.permission.d.a: AppOps helper
            Class<?> oa = Class.forName("com.migrate.permission.d.a", false, loader);
            for (Method m : oa.getDeclaredMethods()) {
                try {
                    int pc = m.getParameterCount();
                    if (pc == 4 && m.getName().equals("a")) {
                        // setUidMode(context, op, uid, mode)
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:meizu.appop.setUidMode").intercept(chain -> {
                            String op = String.valueOf(chain.getArg(1));
                            Object uidObj = chain.getArg(2);
                            Object modeObj = chain.getArg(3);
                            int uid = uidObj instanceof Number ? ((Number) uidObj).intValue() : -1;
                            int mode = modeObj instanceof Number ? ((Number) modeObj).intValue() : 3;
                            meizuRootSetAppOp(uid, op, mode);
                            return null;
                        });
                    } else if (pc == 3 && m.getName().equals("a")) {
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:meizu.appop.category").intercept(chain -> null);
                    }
                } catch (Throwable ignored) {
                }
            }
            xlog(Log.INFO, "[meizu] permission/appops root shims installed", null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] appops helper class not found", t);
        }
        // PermissionMigrateManager checks its own manifest permission before backup/restore.
        try {
            Class<?> pmCls = null;
            try {
                pmCls = Class.forName("android.app.ApplicationPackageManager", false, loader);
            } catch (Throwable ignored) {
            }
            if (pmCls == null) {
                try {
                    pmCls = Class.forName("android.content.pm.PackageManager", false, loader);
                } catch (Throwable ignored) {
                }
            }
            if (pmCls != null) {
                hookByNameAll(pmCls, "meizu.pmgr.checkPermission", "checkPermission", 2, chain -> {
                    Object perm = chain.getArg(0);
                    Object pkg = chain.getArg(1);
                    if (MEIZU_PKG.equals(pkg) && perm instanceof String && meizuIsPrivilegedPermission((String) perm)) {
                        return Integer.valueOf(PackageManager.PERMISSION_GRANTED);
                    }
                    return chain.proceed();
                });
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] checkPermission shim failed", t);
        }
    }

    private static boolean meizuIsPrivilegedPermission(String perm) {
        return "android.permission.GRANT_RUNTIME_PERMISSIONS".equals(perm)
                || "android.permission.REVOKE_RUNTIME_PERMISSIONS".equals(perm)
                || "android.permission.MANAGE_APP_OPS_MODES".equals(perm)
                || "android.permission.UPDATE_APP_OPS_STATS".equals(perm)
                || "android.permission.WRITE_SECURE_SETTINGS".equals(perm)
                || "android.permission.INSTALL_PACKAGES".equals(perm)
                || "android.permission.DELETE_PACKAGES".equals(perm)
                || "android.permission.FORCE_STOP_PACKAGES".equals(perm)
                || "android.permission.READ_PRIVILEGED_PHONE_STATE".equals(perm)
                || "android.permission.CHANGE_CONFIGURATION".equals(perm);
    }

    private static void meizuRootSetAppOp(int uid, String opName, int mode) {
        if (uid < 0 || opName == null || opName.isEmpty()) return;
        String ms = mode == 0 ? "allow" : mode == 1 ? "ignore" : mode == 2 ? "deny" : mode == 4 ? "foreground" : "default";
        suExec("cmd appops set --uid " + uid + " " + opName + " " + ms + " >/dev/null 2>&1", 15000L);
    }

    private static int meizuUserHandleId(Object uh) {
        if (uh == null) return 0;
        try {
            Method m = uh.getClass().getMethod("getIdentifier");
            Object v = m.invoke(uh);
            if (v instanceof Integer) return ((Integer) v).intValue();
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static Object meizuEnum(Class<?> enumCls, String name) {
        try {
            Object[] cs = enumCls.getEnumConstants();
            if (cs != null) {
                for (Object c : cs) {
                    if (c instanceof Enum && name.equals(((Enum<?>) c).name())) return c;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void meizuCallInstallCb(Object cb, String method, Object arg) {
        if (cb == null) return;
        try {
            for (Method m : cb.getClass().getMethods()) {
                if (!m.getName().equals(method)) continue;
                if (arg == null && m.getParameterCount() == 0) {
                    m.setAccessible(true);
                    m.invoke(cb);
                    return;
                }
                if (arg != null && m.getParameterCount() == 1 && m.getParameterTypes()[0].isInstance(arg)) {
                    m.setAccessible(true);
                    m.invoke(cb, arg);
                    return;
                }
            }
            logStatic(Log.WARN, "[meizu] installer callback not found: " + method, null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] installer callback " + method + " failed", t);
        }
    }

    /** Replacement for of.j.B(Uri, md.b): silent root `pm install` of all APKs in the dir. */
    private static Object meizuInstallApk(Object uriObj, final Object cbObj, final ClassLoader loader) {
        Class<?> errClsTmp = null;
        Class<?> stClsTmp = null;
        try {
            errClsTmp = Class.forName("md.a", false, loader);
            stClsTmp = Class.forName("md.c", false, loader);
        } catch (Throwable ignored) {
        }
        if (errClsTmp == null || stClsTmp == null) {
            logStatic(Log.WARN, "[meizu] installer enums not found (md.a/md.c)", null);
            return null;
        }
        final Class<?> ldA = errClsTmp;
        final Class<?> ldC = stClsTmp;
        String scheme = null;
        String path = null;
        try {
            scheme = (String) uriObj.getClass().getMethod("getScheme").invoke(uriObj);
            path = (String) uriObj.getClass().getMethod("getPath").invoke(uriObj);
        } catch (Throwable ignored) {
        }
        if (!"file".equals(scheme) || path == null) {
            logStatic(Log.WARN, "[meizu] install: unsupported uri scheme=" + scheme, null);
            return meizuEnum(ldA, "SCHEME_UNKNOWN");
        }
        File apk = new File(path);
        if (!apk.exists()) {
            return meizuEnum(ldA, "PACKAGE_ERROR");
        }
        final List<String> apks = new ArrayList<>();
        File parent = apk.getParentFile();
        if (parent != null && parent.isDirectory()) {
            File[] files = parent.listFiles();
            if (files != null) {
                java.util.Arrays.sort(files);
                for (File f : files) {
                    if (f.isFile() && f.getName().endsWith("apk")) apks.add(f.getAbsolutePath());
                }
            }
        }
        if (apks.isEmpty()) apks.add(path);

        final Object stWriting = meizuEnum(ldC, "WRITING");
        final Object stCommitting = meizuEnum(ldC, "COMMITTING");
        final Object errInvalid = meizuEnum(ldA, "INVALID_APK");
        final Object errConflict = meizuEnum(ldA, "CONFLICT");
        final Object errBlocked = meizuEnum(ldA, "BLOCKED");
        Thread th = new Thread(() -> {
            try {
                meizuCallInstallCb(cbObj, "onStatusChange", stWriting);
                // Same mechanism as the original app's installer (PackageInstaller session with
                // streamed APK bytes), only run as root so no user confirmation is required and
                // nothing is copied: the root shell cats each APK from its original path straight
                // into `pm install-write -S <size> ... -` via stdin.
                StringBuilder cmd = new StringBuilder();
                cmd.append("OUT=$(pm install-create -r -d --user 0 2>&1); echo \"$OUT\"; ");
                cmd.append("SID=$(echo \"$OUT\" | sed -n 's/.*\\[\\([0-9]*\\)\\].*/\\1/p'); ");
                cmd.append("if [ -z \"$SID\" ]; then echo MTM_FAIL=create; exit 1; fi; ");
                cmd.append("FAIL=0; ");
                java.util.HashSet<String> usedNames = new java.util.HashSet<>();
                for (int i = 0; i < apks.size(); i++) {
                    String p = apks.get(i);
                    String name = new File(p).getName();
                    if (!name.endsWith(".apk")) name = name + ".apk";
                    if (!usedNames.add(name)) {
                        name = (i + 1) + "_" + name;
                        usedNames.add(name);
                    }
                    cmd.append("cat ").append(shQuote(p))
                            .append(" | pm install-write -S \"$(stat -c %s ").append(shQuote(p))
                            .append(")\" \"$SID\" ").append(shQuote(name))
                            .append(" - 2>&1 || FAIL=1; ");
                }
                cmd.append("if [ \"$FAIL\" != \"0\" ]; then pm install-abandon \"$SID\" >/dev/null 2>&1; echo MTM_FAIL=write; exit 1; fi; ");
                cmd.append("pm install-commit \"$SID\" 2>&1; RC=$?; echo MTM_COMMIT_RC=$RC; exit $RC");
                meizuCallInstallCb(cbObj, "onStatusChange", stCommitting);
                SuResult r = suExecOneShot(cmd.toString(), 600000L);
                String out = r.out == null ? "" : r.out;
                boolean ok = out.contains("MTM_COMMIT_RC=0");
                boolean dupOk = out.contains("INSTALL_FAILED_VERSION_DOWNGRADE") || out.contains("INSTALL_FAILED_ALREADY_EXISTS");
                logStatic(Log.INFO, "[meizu] root install " + apks + " rc=" + r.code + " out=" + meizuTrim(out), null);
                if (ok || dupOk) {
                    meizuCallInstallCb(cbObj, "onSuccess", null);
                } else {
                    Object err = out.contains("INSTALL_FAILED_VERSION_DOWNGRADE") || out.contains("INSTALL_FAILED_ALREADY_EXISTS")
                            ? errConflict : out.contains("INSTALL_PARSE_FAILED") || out.contains("INSTALL_FAILED_INVALID_APK")
                            ? errInvalid : out.contains("INSTALL_FAILED_USER_RESTRICTED") || out.contains("INSTALL_FAILED_VERIFICATION_FAILURE")
                            ? errBlocked : errInvalid;
                    meizuCallInstallCb(cbObj, "onFailure", err);
                }
            } catch (Throwable t) {
                logStatic(Log.WARN, "[meizu] root install thread failed", t);
                meizuCallInstallCb(cbObj, "onFailure", errInvalid);
            }
        }, "mtm-meizu-install");
        th.setDaemon(true);
        th.start();
        return null;
    }

    private static int meizuRootUninstall(String pkg) {
        if (pkg == null || pkg.isEmpty()) return 0;
        SuResult r = suExecOneShot("pm uninstall --user 0 " + shQuote(pkg) + " 2>&1", 60000L);
        String out = r.out == null ? "" : r.out;
        boolean ok = out.contains("Success");
        logStatic(Log.INFO, "[meizu] uninstall pkg=" + pkg + " rc=" + r.code + " out=" + meizuTrim(out), null);
        if (ok) return 1;
        if (out.contains("not installed") || out.contains("Unknown package")) return 1;
        return 0;
    }

    private static String meizuTrim(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }

    private static String meizuRunHelper(String args, long timeoutMs) {
        String modApk = null;
        try {
            modApk = RootSmsWriter.class.getProtectionDomain().getCodeSource().getLocation().getPath();
        } catch (Throwable ignored) {
        }
        if (modApk == null || !new File(modApk).exists()) {
            Context ctx = appContext;
            if (ctx != null) {
                try {
                    modApk = ctx.getPackageManager().getApplicationInfo("io.github.luoyangshovel.migratetome", 0).sourceDir;
                } catch (Throwable ignored) {
                }
            }
        }
        if (modApk == null || !new File(modApk).exists()) return "MTM_HELPER=NO_APK";
        String helperApk = "/data/local/tmp/mtm_root_writer.apk";
        String cmd = "mkdir -p " + shQuote(MEIZU_STATE_DIR) + "; "
                + "if [ ! -f " + shQuote(helperApk) + " ] || [ \"$(stat -c %s " + shQuote(helperApk)
                + " 2>/dev/null)\" != \"$(stat -c %s " + shQuote(modApk) + " 2>/dev/null)\" ]; then cp "
                + shQuote(modApk) + " " + shQuote(helperApk) + "; chmod 644 " + shQuote(helperApk) + "; fi; "
                + "app_process -Djava.class.path=" + shQuote(helperApk)
                + " /system/bin io.github.luoyangshovel.migratetome.MeizuRootHelper " + args + " 2>&1";
        SuResult sr = suExecOneShot(cmd, timeoutMs);
        return sr.out == null ? "" : sr.out;
    }

    private static Long parseMarkerLong(String out, String key) {
        if (out == null) return null;
        for (String line : out.split("\n")) {
            String s = line.trim();
            if (s.startsWith(key)) {
                try {
                    return Long.valueOf(Long.parseLong(s.substring(key.length()).trim()));
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static int meizuSliceBackup(String src, String dst, int weightMb) {
        try {
            String stateFile = MEIZU_STATE_DIR + "/" + Integer.toHexString(src == null ? 0 : src.hashCode()) + ".state";
            String out = meizuRunHelper("backup " + shQuote(src) + " " + shQuote(dst) + " " + weightMb + " " + shQuote(stateFile), 900000L);
            Long code = parseMarkerLong(out, "MTM_SLICE=");
            Long bytes = parseMarkerLong(out, "MTM_BYTES=");
            int r = code != null ? code.intValue() : -1;
            logStatic(Log.INFO, "[meizu] backupStaged src=" + src + " dst=" + dst + " weight=" + weightMb
                    + " ret=" + r + " bytes=" + bytes + (r < 0 ? " out=" + meizuTrim(out) : ""), null);
            return r;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] backupStaged failed src=" + src, t);
            return -1;
        }
    }

    private static int meizuSliceRestore(String src, String dst) {
        try {
            String pkg = meizuDerivePkg(dst);
            String out = meizuRunHelper("restore " + shQuote(src) + " " + shQuote(dst) + " " + shQuote(pkg == null ? "" : pkg), 900000L);
            Long code = parseMarkerLong(out, "MTM_RESTORE=");
            Long bytes = parseMarkerLong(out, "MTM_BYTES=");
            if (bytes != null) MEIZU_RESTORED_BYTES.addAndGet(bytes.longValue());
            int r = code != null ? code.intValue() : -1;
            logStatic(Log.INFO, "[meizu] restoreData src=" + src + " dst=" + dst + " ret=" + r + " bytes=" + bytes
                    + (r != 0 ? " out=" + meizuTrim(out) : ""), null);
            return r;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] restoreData failed dst=" + dst, t);
            return -1;
        }
    }

    private static void meizuCloneCopy(String src, String dst) {
        try {
            String pkg = meizuDerivePkg(dst);
            String out = meizuRunHelper("copy " + shQuote(src) + " " + shQuote(dst) + " " + shQuote(pkg == null ? "" : pkg), 900000L);
            Long code = parseMarkerLong(out, "MTM_COPY=");
            logStatic(Log.INFO, "[meizu] cloneData src=" + src + " dst=" + dst + " ret=" + code, null);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] cloneData failed src=" + src + " dst=" + dst, t);
        }
    }

    // ------------------------------------------------------------------ SMS restore shims

    private static volatile java.util.Set<String> meizuSmsColsCache;

    private static java.util.Set<String> meizuSmsAllowedColumns(Object ctxObj, Object uriObj) {
        java.util.Set<String> cols = meizuSmsColsCache;
        if (cols != null) return cols;
        java.util.HashSet<String> out = new java.util.HashSet<>();
        try {
            android.content.Context ctx = (android.content.Context) ctxObj;
            android.net.Uri uri = (android.net.Uri) uriObj;
            android.database.Cursor c = ctx.getContentResolver().query(uri, null, "1=0", null, null);
            if (c != null) {
                try {
                    for (String n : c.getColumnNames()) {
                        if (n != null) out.add(n);
                    }
                } finally {
                    try {
                        c.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (out.isEmpty()) {
            java.util.Collections.addAll(out, "_id", "thread_id", "address", "person", "date", "date_sent",
                    "protocol", "read", "status", "type", "reply_path_present", "subject", "body",
                    "service_center", "locked", "sub_id", "error_code", "creator", "seen", "contains_otp");
        }
        meizuSmsColsCache = out;
        return out;
    }

    /** Drops ContentValues keys that the local telephony provider's sms table does not have. */
    private static void meizuSanitizeSmsValues(Object ctxObj, Object uriObj, List<?> list) {
        try {
            java.util.Set<String> cols = meizuSmsAllowedColumns(ctxObj, uriObj);
            int removedFields = 0;
            for (Object o : list) {
                if (!(o instanceof android.content.ContentValues)) continue;
                android.content.ContentValues cv = (android.content.ContentValues) o;
                java.util.ArrayList<String> keys = new java.util.ArrayList<>(cv.keySet());
                for (String k : keys) {
                    if (!cols.contains(k)) {
                        cv.remove(k);
                        removedFields++;
                    }
                }
            }
            if (removedFields > 0) {
                logStatic(Log.INFO, "[meizu] sms restore: stripped " + removedFields
                        + " unsupported column(s) from " + list.size() + " rows", null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] sms sanitize failed", t);
        }
    }

    /** Whether a restore fileType belongs to the sender's "系统设置" category (settingTypes). */
    private static boolean meizuIsSettingType(int type) {
        switch (type) {
            case 10:
            case 12:
            case 13:
            case 14:
            case 15:
            case 16:
            case 18:
            case 19:
            case 20:
            case 21:
            case 22:
            case 23:
            case 24:
            case 39:
                return true;
            default:
                return false;
        }
    }

    private static int meizuGroupFirstFileType(Object group, Method getType) {
        if (group == null) return -1;
        try {
            Object entries = null;
            try {
                entries = group.getClass().getMethod("c").invoke(group);
            } catch (Throwable ignored) {
                for (java.lang.reflect.Field f : group.getClass().getDeclaredFields()) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(group);
                        if (v instanceof List) {
                            entries = v;
                            break;
                        }
                    } catch (Throwable ignored2) {
                    }
                }
            }
            if (entries instanceof List) {
                List<?> l = (List<?>) entries;
                if (!l.isEmpty()) {
                    Object v = getType.invoke(l.get(0));
                    if (v instanceof Integer) return ((Integer) v).intValue();
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /** Reports a restore failure to a migration.base.g / nd.g callback implementation. */
    private static void meizuFailRestoreCallback(Object cb, int code, String msg) {
        if (cb == null) return;
        try {
            ClassLoader cl = cb.getClass().getClassLoader();
            for (String cn : new String[]{"com.upuphone.bxmover.migration.base.g", "nd.g"}) {
                try {
                    Class<?> itf = Class.forName(cn, false, cl);
                    Method m = itf.getMethod("onError", int.class, String.class);
                    m.invoke(cb, code, msg);
                    return;
                } catch (Throwable ignored) {
                }
            }
            Method m = cb.getClass().getMethod("onError", int.class, String.class);
            m.invoke(cb, code, msg);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] fail restore callback error", t);
        }
    }

    /**
     * Removes the SETTING (系统设置) TypeSelectBean from the TypeSelect view model's typeList
     * so the sender never offers the system-settings item, while keeping the shared
     * "linked device is system app" gate intact for app-list / app-size logic.
     */
    private static void meizuStripSettingItem(Object vm) {
        if (vm == null) return;
        try {
            Object listObj = null;
            for (java.lang.reflect.Field f : vm.getClass().getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(vm);
                    if (v instanceof List) {
                        listObj = v;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (!(listObj instanceof List)) return;
            List<?> list = (List<?>) listObj;
            java.util.ArrayList<Object> victims = new java.util.ArrayList<>();
            for (Object bean : list) {
                if (bean == null) continue;
                for (java.lang.reflect.Field bf : bean.getClass().getDeclaredFields()) {
                    try {
                        bf.setAccessible(true);
                        Object fv = bf.get(bean);
                        if (fv instanceof Enum && "SETTING".equals(((Enum<?>) fv).name())) {
                            victims.add(bean);
                            break;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (!victims.isEmpty()) {
                try {
                    list.removeAll(victims);
                } catch (Throwable t) {
                    for (Object b : victims) {
                        try {
                            list.remove(b);
                        } catch (Throwable ignored) {
                        }
                    }
                }
                logStatic(Log.INFO, "[meizu] stripped SETTING item from sender type list, remaining=" + list.size(), null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] strip SETTING item failed", t);
        }
    }

    private static void meizuFixOwner(String dir, String pkg) {
        try {
            if (dir == null || dir.isEmpty()) return;
            if (pkg == null || pkg.isEmpty()) pkg = meizuDerivePkg(dir);
            meizuRunHelper("chown " + shQuote(dir) + " " + shQuote(pkg == null ? "" : pkg), 60000L);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] fixOwner failed dir=" + dir, t);
        }
    }

    private static long meizuPathSizeKb(String path) {
        try {
            File f = new File(path);
            if (f.exists() && f.canRead()) {
                long[] total = new long[1];
                meizuSumSize(f, total);
                return total[0] / 1024L;
            }
        } catch (Throwable ignored) {
        }
        // Same algorithm as the one-shot helper / original app fallback (sum of file lengths),
        // served by a warm root JVM (MeizuRootHelper "serve") instead of spawning app_process
        // per package (~1.5s each -> the ~580-app list scan stalled on "数据加载中").
        Long warm = meizuSizeViaServer(path);
        if (warm != null) return warm.longValue();
        try {
            String out = meizuRunHelper("size " + shQuote(path), 60000L);
            Long kb = parseMarkerLong(out, "MTM_SIZE=");
            return kb != null ? kb.longValue() : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------ warm root size server

    private static final Object MEIZU_SIZE_LOCK = new Object();
    private static Process meizuSizeProc;
    private static BufferedWriter meizuSizeIn;
    private static LinkedBlockingQueue<String> meizuSizeLines;

    private static boolean ensureMeizuSizeServer() {
        try {
            if (meizuSizeProc != null && meizuSizeProc.isAlive() && meizuSizeIn != null && meizuSizeLines != null) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        destroyMeizuSizeServer();
        try {
            String modApk = null;
            try {
                modApk = RootSmsWriter.class.getProtectionDomain().getCodeSource().getLocation().getPath();
            } catch (Throwable ignored) {
            }
            if (modApk == null || !new File(modApk).exists()) {
                Context ctx = appContext;
                if (ctx != null) {
                    try {
                        modApk = ctx.getPackageManager()
                                .getApplicationInfo("io.github.luoyangshovel.migratetome", 0).sourceDir;
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (modApk == null || !new File(modApk).exists()) return false;
            final String helperApk = "/data/local/tmp/mtm_root_writer.apk";
            String cmd = "mkdir -p " + shQuote(MEIZU_STATE_DIR) + "; "
                    + "if [ ! -f " + shQuote(helperApk) + " ] || [ \"$(stat -c %s " + shQuote(helperApk)
                    + " 2>/dev/null)\" != \"$(stat -c %s " + shQuote(modApk) + " 2>/dev/null)\" ]; then cp "
                    + shQuote(modApk) + " " + shQuote(helperApk) + "; chmod 644 " + shQuote(helperApk) + "; fi; "
                    + "exec app_process -Djava.class.path=" + shQuote(helperApk)
                    + " /system/bin io.github.luoyangshovel.migratetome.MeizuRootHelper serve";
            Process p = new ProcessBuilder("su", "-M", "-c", cmd).redirectErrorStream(true).start();
            final BufferedWriter w = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
            final LinkedBlockingQueue<String> q = new LinkedBlockingQueue<>();
            final java.io.BufferedReader rd = new java.io.BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            Thread reader = new Thread(() -> {
                try {
                    String line;
                    while ((line = rd.readLine()) != null) q.offer(line);
                } catch (Throwable ignored) {
                }
            }, "mtm-meizu-size-reader");
            reader.setDaemon(true);
            reader.start();
            meizuSizeProc = p;
            meizuSizeIn = w;
            meizuSizeLines = q;
            logStatic(Log.INFO, "[meizu] warm root size server started", null);
            return true;
        } catch (Throwable t) {
            logStatic(Log.WARN, "[meizu] warm root size server start failed", t);
            destroyMeizuSizeServer();
            return false;
        }
    }

    private static void destroyMeizuSizeServer() {
        try {
            if (meizuSizeIn != null) {
                try {
                    meizuSizeIn.close();
                } catch (Throwable ignored) {
                }
            }
            if (meizuSizeProc != null) {
                try {
                    meizuSizeProc.destroy();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        meizuSizeProc = null;
        meizuSizeIn = null;
        meizuSizeLines = null;
    }

    private static Long meizuSizeViaServer(String path) {
        synchronized (MEIZU_SIZE_LOCK) {
            for (int attempt = 0; attempt < 2; attempt++) {
                if (!ensureMeizuSizeServer()) return null;
                try {
                    meizuSizeLines.clear();
                    meizuSizeIn.write("size " + path);
                    meizuSizeIn.write("\n");
                    meizuSizeIn.flush();
                    long deadline = android.os.SystemClock.elapsedRealtime() + 30000L;
                    while (true) {
                        long remain = deadline - android.os.SystemClock.elapsedRealtime();
                        if (remain <= 0) {
                            destroyMeizuSizeServer();
                            break;
                        }
                        String line = meizuSizeLines.poll(remain, TimeUnit.MILLISECONDS);
                        if (line == null) continue;
                        if (line.startsWith("MTM_SIZE=")) {
                            try {
                                return Long.valueOf(Long.parseLong(line.substring("MTM_SIZE=".length()).trim()));
                            } catch (Throwable ignored) {
                            }
                        }
                        if (line.startsWith("MTM_HELPER_ERR=")) {
                            destroyMeizuSizeServer();
                            break;
                        }
                        // ignore app_process startup noise
                    }
                } catch (Throwable t) {
                    destroyMeizuSizeServer();
                }
            }
            return null;
        }
    }

    private static void meizuSumSize(File f, long[] total) {
        try {
            if (f == null || !f.exists()) return;
            try {
                if (java.nio.file.Files.isSymbolicLink(f.toPath())) return;
            } catch (Throwable ignored) {
            }
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) {
                    for (File k : kids) meizuSumSize(k, total);
                }
            } else {
                total[0] += f.length();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String meizuDerivePkg(String path) {
        if (path == null) return null;
        try {
            if (path.startsWith("/data/user/") || path.startsWith("/data/user_de/")) {
                String[] parts = path.split("/");
                return parts.length >= 5 ? parts[4] : null;
            }
            if (path.startsWith("/data/data/")) {
                String[] parts = path.split("/");
                return parts.length >= 4 ? parts[3] : null;
            }
            int i = path.indexOf("/Android/data/");
            if (i >= 0) {
                String r = path.substring(i + "/Android/data/".length());
                int s = r.indexOf('/');
                return s > 0 ? r.substring(0, s) : r;
            }
            i = path.indexOf("/Android/media/");
            if (i >= 0) {
                String r = path.substring(i + "/Android/media/".length());
                int s = r.indexOf('/');
                return s > 0 ? r.substring(0, s) : r;
            }
            i = path.indexOf("/Android/obb/");
            if (i >= 0) {
                String r = path.substring(i + "/Android/obb/".length());
                int s = r.indexOf('/');
                return s > 0 ? r.substring(0, s) : r;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // =========================================================================
    // Huawei Phone Clone (com.hicloud.android.clone 14.5.0.810) adaptation
    // =========================================================================
    private static final java.util.concurrent.ConcurrentHashMap<Integer, Object> HUAWEI_PMS_CALLBACKS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger HUAWEI_PMS_SESSION_SEQ =
            new java.util.concurrent.atomic.AtomicInteger(20000);
    private static final java.util.concurrent.atomic.AtomicInteger HUAWEI_PMS_TASK_SEQ =
            new java.util.concurrent.atomic.AtomicInteger(100000);
    private static final java.util.Set<String> HUAWEI_PMS_RUNNING_KEYS =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private static java.util.concurrent.ExecutorService huaweiPmsPool;
    private static java.util.concurrent.ScheduledExecutorService huaweiPmsKeepaliveExec;
    private static volatile java.util.Set<String> HUAWEI_SMS_COLUMNS;
    private static java.lang.reflect.Field huaweiValuesField;
    private static volatile boolean huaweiRootPrepareDone = false;

    private void installHuaweiRemoteContextAnchor(ClassLoader loader) {
        try {
            hook(Application.class.getDeclaredMethod("onCreate"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.remote.appContext")
                    .intercept(chain -> {
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof Application) {
                                Context ctx = ((Application) self).getApplicationContext();
                                if (ctx != null) appContext = ctx;
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei] remote context anchor failed", t);
        }
    }

    private static Context huaweiContext() {
        Context ctx = appContext;
        if (ctx != null) return ctx;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Application) {
                ctx = ((Application) app).getApplicationContext();
                if (ctx != null) appContext = ctx;
                return ctx;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Field huaweiFindField(Class<?> cls, String fieldName) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static void huaweiSetIntField(Object obj, String fieldName, int value) {
        if (obj == null) return;
        try {
            Field f = huaweiFindField(obj.getClass(), fieldName);
            if (f != null) {
                f.setInt(obj, value);
            } else {
                logStatic(Log.WARN, "[huawei] setIntField field not found on " + obj.getClass().getName() + ": " + fieldName, null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[huawei] setIntField failed " + fieldName + ": " + t, null);
        }
    }

    private static void huaweiSetBoolField(Object obj, String fieldName, boolean value) {
        if (obj == null) return;
        try {
            Field f = huaweiFindField(obj.getClass(), fieldName);
            if (f != null) {
                f.setBoolean(obj, value);
            } else {
                logStatic(Log.WARN, "[huawei] setBoolField field not found on " + obj.getClass().getName() + ": " + fieldName, null);
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[huawei] setBoolField failed " + fieldName + ": " + t, null);
        }
    }

    /** Loads and merges assets/huawei_pms_stub.dex (IBackupSessionCallback + PackageManagerEx) into target loader. */
    private void installHuaweiPmsStubDex(ClassLoader loader) {
        try {
            try {
                Class.forName("com.huawei.android.app.PackageManagerEx", false, loader);
                Class.forName("android.os.IBackupSessionCallback", false, loader);
                xlog(Log.INFO, "[huawei-pms] ROM already provides PackageManagerEx and IBackupSessionCallback", null);
                return;
            } catch (Throwable ignored) {
            }
            try {
                Class<?> vmrt = Class.forName("dalvik.system.VMRuntime");
                Object rt = vmrt.getMethod("getRuntime").invoke(null);
                vmrt.getMethod("setHiddenApiExemptions", String[].class).invoke(rt, (Object) new String[]{"L"});
            } catch (Throwable ignored) {
            }

            android.content.pm.ApplicationInfo moduleAi = getModuleApplicationInfo();
            if (moduleAi == null || moduleAi.sourceDir == null) {
                xlog(Log.ERROR, "[huawei-pms] module sourceDir unavailable", null);
                return;
            }
            byte[] dexBytes;
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(moduleAi.sourceDir)) {
                java.util.zip.ZipEntry ze = zf.getEntry("assets/huawei_pms_stub.dex");
                if (ze == null) {
                    xlog(Log.ERROR, "[huawei-pms] assets/huawei_pms_stub.dex missing in module APK", null);
                    return;
                }
                try (InputStream is = zf.getInputStream(ze)) {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                    dexBytes = bos.toByteArray();
                }
            }

            dalvik.system.InMemoryDexClassLoader stubLoader = new dalvik.system.InMemoryDexClassLoader(
                    java.nio.ByteBuffer.wrap(dexBytes), loader);
            Field pathListF = Class.forName("dalvik.system.BaseDexClassLoader").getDeclaredField("pathList");
            pathListF.setAccessible(true);
            Object targetPl = pathListF.get(loader);
            Object stubPl = pathListF.get(stubLoader);
            Field elF = Class.forName("dalvik.system.DexPathList").getDeclaredField("dexElements");
            elF.setAccessible(true);
            Object[] orig = (Object[]) elF.get(targetPl);
            Object[] add = (Object[]) elF.get(stubPl);
            Object[] merged = (Object[]) java.lang.reflect.Array.newInstance(
                    orig.getClass().getComponentType(), orig.length + add.length);
            System.arraycopy(orig, 0, merged, 0, orig.length);
            System.arraycopy(add, 0, merged, orig.length, add.length);
            elF.set(targetPl, merged);
            HONOR_PMS_STUB_LOADER = stubLoader;

            // Force hidden API exemptions again after classloader mutation.
            try {
                Class<?> vmrt = Class.forName("dalvik.system.VMRuntime");
                Object rt = vmrt.getMethod("getRuntime").invoke(null);
                vmrt.getMethod("setHiddenApiExemptions", String[].class).invoke(rt, (Object) new String[]{"L"});
            } catch (Throwable ignored) {
            }

            Class<?> cbCls = Class.forName("android.os.IBackupSessionCallback", true, loader);
            Class<?> pmEx = Class.forName("com.huawei.android.app.PackageManagerEx", true, loader);
            xlog(Log.INFO, "[huawei-pms] injected stub dex OK: cb=" + cbCls.getName()
                    + " pmEx=" + pmEx.getName() + " dexLen=" + dexBytes.length, null);
        } catch (Throwable t) {
            xlog(Log.ERROR, "[huawei-pms] failed to inject huawei_pms_stub.dex", t);
        }
    }

    private void installHuaweiPmsHooks(ClassLoader loader) {
        try {
            Class<?> pmEx = Class.forName("com.huawei.android.app.PackageManagerEx", true, loader);
            Class<?> cbIface = Class.forName("android.os.IBackupSessionCallback", false, loader);

            int hooked = 0;
            for (Method m : pmEx.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())) continue;
                String name = m.getName();
                String id = "mtm:huawei.pmex." + name + "." + hooked;
                if ("startBackupSession".equals(name) && m.getParameterTypes().length == 1) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(id).intercept(chain -> {
                                int sid = HUAWEI_PMS_SESSION_SEQ.getAndIncrement();
                                Object cb = chain.getArg(0);
                                if (cb != null) HUAWEI_PMS_CALLBACKS.put(sid, cb);
                                return sid;
                            });
                    hooked++;
                } else if ("executeBackupTask".equals(name) && m.getParameterTypes().length == 2) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(id).intercept(chain -> {
                                int sid = ((Number) chain.getArg(0)).intValue();
                                String cmd = (String) chain.getArg(1);
                                return huaweiExecutePmsTask(sid, cmd);
                            });
                    hooked++;
                } else if ("finishBackupSession".equals(name) && m.getParameterTypes().length == 1) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(id).intercept(chain -> 0);
                    hooked++;
                } else if ("hasHwSystemFeature".equals(name) && m.getParameterTypes().length == 1) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(id).intercept(chain -> Boolean.FALSE);
                    hooked++;
                } else if ("getHwSystemAvailableFeatures".equals(name) && m.getParameterTypes().length == 0) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(id).intercept(chain -> new android.content.pm.FeatureInfo[0]);
                    hooked++;
                }
            }
            xlog(Log.INFO, "[huawei-pms] PackageManagerEx hooks installed: " + hooked + " methods", null);
        } catch (Throwable t) {
            xlog(Log.ERROR, "[huawei-pms] installHuaweiPmsHooks failed", t);
        }
    }

    private static synchronized java.util.concurrent.ExecutorService huaweiPmsPool() {
        if (huaweiPmsPool == null) {
            huaweiPmsPool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "mtm-hw-pms-worker");
                t.setDaemon(true);
                return t;
            });
        }
        return huaweiPmsPool;
    }

    private static synchronized void ensureHuaweiPmsKeepalive() {
        if (huaweiPmsKeepaliveExec != null) return;
        huaweiPmsKeepaliveExec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mtm-hw-pms-keepalive");
            t.setDaemon(true);
            return t;
        });
        huaweiPmsKeepaliveExec.scheduleAtFixedRate(() -> {
            try {
                for (String key : HUAWEI_PMS_RUNNING_KEYS) {
                    String[] parts = key.split(":");
                    if (parts.length != 2) continue;
                    int sid = Integer.parseInt(parts[0]);
                    int tid = Integer.parseInt(parts[1]);
                    Object cb = HUAWEI_PMS_CALLBACKS.get(sid);
                    if (cb != null) honorNotifyPmsCallback(cb, sid, tid, 1, "");
                }
            } catch (Throwable ignored) {
            }
        }, 15, 15, TimeUnit.SECONDS);
    }

    private static int huaweiExecutePmsTask(int sid, String cmd) {
        String trimmed = cmd == null ? "" : cmd.trim();
        if ("getVersionCode".equals(trimmed)) {
            // Version 1: isSupportPmsSplitTar=false, shortcut/splitcomb=false, decompressByPath=true.
            return 1;
        }
        if (trimmed.startsWith("dexusage getVersion")) {
            return 0;
        }
        if (trimmed.startsWith("dexusage isCompatible")) {
            return 0;
        }
        int tid = HUAWEI_PMS_TASK_SEQ.getAndIncrement();
        if (trimmed.isEmpty() || "keepalive".equals(trimmed) || trimmed.startsWith("setweight ")
                || trimmed.startsWith("set_filter ") || trimmed.startsWith("clear")) {
            return tid;
        }
        ensureHuaweiPmsKeepalive();
        huaweiPmsPool().execute(() -> {
            String key = sid + ":" + tid;
            HUAWEI_PMS_RUNNING_KEYS.add(key);
            Object cb = HUAWEI_PMS_CALLBACKS.get(sid);
            boolean ok = false;
            try {
                if (cb != null) honorNotifyPmsCallback(cb, sid, tid, 1, "");
                long start = System.currentTimeMillis();
                ok = huaweiExecPmsCommand(trimmed);
                logStatic(ok ? Log.INFO : Log.WARN, "[huawei-pms] task finished ok=" + ok + " cost="
                        + (System.currentTimeMillis() - start) + "ms cmd=" + trimmed, null);
            } catch (Throwable t) {
                logStatic(Log.ERROR, "[huawei-pms] task exception cmd=" + trimmed, t);
                ok = false;
            } finally {
                HUAWEI_PMS_RUNNING_KEYS.remove(key);
            }
            Object cbEnd = HUAWEI_PMS_CALLBACKS.get(sid);
            if (cbEnd != null) honorNotifyPmsCallback(cbEnd, sid, tid, ok ? 0 : -1, "");
        });
        return tid;
    }

    private static String huaweiRootExternalPath(String p) {
        if (p == null) return "";
        String r = honorStripSlash(p);
        if (r.startsWith("/storage/emulated/")) return "/data/media/" + r.substring("/storage/emulated/".length());
        if (r.equals("/storage/emulated")) return "/data/media";
        return r;
    }

    /** Root fixup for untarred/copied data depending on destination path (internal data vs Android/data vs Android/obb). */
    private static String huaweiFixupRestoredDirShell(String varExpr) {
        String v = varExpr.toUpperCase(java.util.Locale.ROOT);
        return "P=" + varExpr + "; B=$(basename \"$P\"); UR=0; "
                + "case \"$P\" in /data/user/*/*) UR=$(echo \"$P\" | cut -d/ -f4);; /data/media/*/*) UR=$(echo \"$P\" | cut -d/ -f4);; esac; "
                + "case \"$P\" in */Android/data/*) "
                + "U=$(stat -c %u \"/data/user/$UR/$B\" 2>/dev/null || stat -c %u \"/data/user/0/$B\" 2>/dev/null); "
                + "APPID=$(( (U % 100000) - 10000 )); EG=$(( UR * 100000 + 30000 + APPID )); "
                + "chown -R 1023:$EG \"$P\" 2>/dev/null; chmod 2770 \"$P\" 2>/dev/null; "
                + "find \"$P\" -type d -exec chmod 2770 {} + 2>/dev/null; find \"$P\" -type f -exec chmod 0660 {} + 2>/dev/null; "
                + "restorecon -RF \"$P\" 2>/dev/null;; "
                + "*/Android/obb/*) "
                + "chown -R 1023:1023 \"$P\" 2>/dev/null; chmod -R u+rwX,go+rX \"$P\" 2>/dev/null; restorecon -RF \"$P\" 2>/dev/null;; "
                + "*) REF=\"/data/user/$UR/$B\"; [ -d \"$REF\" ] || REF=\"/data/user/0/$B\"; "
                + "U=$(stat -c %u \"$REF\" 2>/dev/null); G=$(stat -c %g \"$REF\" 2>/dev/null); CTX=$(ls -dZ \"$REF\" 2>/dev/null | awk '{print $1}'); "
                + "if [ -n \"$U\" ]; then chown -R \"$U:$G\" \"$P\" 2>/dev/null; fi; "
                + "if [ -n \"$CTX\" ]; then chcon -R \"$CTX\" \"$P\" 2>/dev/null; else restorecon -RF \"$P\" 2>/dev/null; fi;; esac; ";
    }

    /** Executes PackageManagerEx PMS command strings via root (stream tar into/out of target dirs). */
    private static boolean huaweiExecPmsCommand(String cmd) {
        if (cmd == null) return false;
        String trimmed = cmd.trim();
        if ("keepalive".equals(trimmed) || trimmed.startsWith("setweight ") || trimmed.startsWith("clear")
                || trimmed.startsWith("set_filter ") || trimmed.startsWith("dexusage")) {
            return true;
        }
        java.util.List<String> tk = honorSplitCmd(trimmed);
        if (tk.size() < 2) {
            logStatic(Log.WARN, "[huawei-pms] unparsable cmd: " + cmd, null);
            return false;
        }
        String op = tk.get(0), sub = tk.get(1);
        if ("backup".equals(op)) {
            if (tk.size() < 4) return false;
            String rawSrc = honorStripSlash(tk.get(2));
            String dst = honorStripSlash(tk.get(3));
            String src = honorStripSlash(huaweiRootExternalPath(rawSrc));
            if (src.isEmpty() || dst.isEmpty()) return false;
            if ("tar".equals(sub)) {
                String srcBase = new File(rawSrc).getName();
                String outTar = dst.endsWith(".tar") ? dst : (dst + "/" + srcBase + ".tar");
                String dstDir = new File(outTar).getParent();
                if (dstDir == null) dstDir = dst;
                StringBuilder sc = new StringBuilder();
                sc.append("OUT=").append(shQuote(outTar)).append("; DST=").append(shQuote(dstDir))
                        .append("; SRC=").append(shQuote(src)).append("; ");
                sc.append("CU=$(stat -c %u /data/data/com.hicloud.android.clone 2>/dev/null || echo 10000); ");
                sc.append("FCTX=$(ls -dZ /data/data/com.hicloud.android.clone/files 2>/dev/null | awk '{print $1}'); ");
                sc.append("mkdir -p \"$DST\"; ");
                sc.append("if [ -d \"$SRC\" ]; then tar -cf \"$OUT.tmp\" -C \"$SRC\" . 2>/dev/null; ");
                sc.append("else mkdir -p /data/local/tmp/mtm_hw_empty && tar -cf \"$OUT.tmp\" -C /data/local/tmp/mtm_hw_empty . 2>/dev/null; fi; ");
                sc.append("mv -f \"$OUT.tmp\" \"$OUT\"; RC=$?; ");
                sc.append("chown -R \"$CU:$CU\" \"$DST\" 2>/dev/null; chmod u+rwx \"$DST\" 2>/dev/null; chmod 0644 \"$OUT\" 2>/dev/null; ");
                sc.append("if [ -n \"$FCTX\" ]; then chcon -R \"$FCTX\" \"$DST\" 2>/dev/null; else restorecon -RF \"$DST\" 2>/dev/null; fi; ");
                sc.append("if [ -s \"$OUT\" ]; then echo MTM_PMS_OK; else echo MTM_PMS_FAIL; fi");
                SuResult sr = suExec(sc.toString(), 1200000L);
                boolean ok = sr.out != null && sr.out.contains("MTM_PMS_OK");
                logStatic(ok ? Log.INFO : Log.WARN, "[huawei-pms] backup tar ok=" + ok + " outTar=" + outTar, null);
                return ok;
            }
            if ("dir".equals(sub)) {
                String base = new File(src).getName();
                String target = dst.endsWith(base) ? dst : (dst + "/" + base);
                StringBuilder sc = new StringBuilder();
                sc.append("SRC=").append(shQuote(src)).append("; DST=").append(shQuote(dst))
                        .append("; TGT=").append(shQuote(target)).append("; ");
                sc.append("CU=$(stat -c %u /data/data/com.hicloud.android.clone 2>/dev/null || echo 10000); ");
                sc.append("FCTX=$(ls -dZ /data/data/com.hicloud.android.clone/files 2>/dev/null | awk '{print $1}'); ");
                sc.append("mkdir -p \"$DST\" && mkdir -p \"$TGT\" && cp -a \"$SRC\"/. \"$TGT\" 2>/dev/null; ");
                sc.append("chown -R \"$CU:$CU\" \"$DST\" 2>/dev/null; ");
                sc.append("if [ -n \"$FCTX\" ]; then chcon -R \"$FCTX\" \"$DST\" 2>/dev/null; else restorecon -RF \"$DST\" 2>/dev/null; fi; ");
                sc.append("echo MTM_PMS_OK");
                SuResult sr = suExec(sc.toString(), 600000L);
                return sr.out != null && sr.out.contains("MTM_PMS_OK");
            }
            return true;
        }
        if ("restore".equals(op)) {
            if (tk.size() < 4) return false;
            String src = honorStripSlash(huaweiRootExternalPath(tk.get(2)));
            String dst = honorStripSlash(huaweiRootExternalPath(tk.get(3)));
            if ("tar".equals(sub)) {
                StringBuilder sc = new StringBuilder();
                sc.append("TAR=").append(shQuote(src)).append("; DST=").append(shQuote(dst)).append("; ");
                sc.append("if [ -d \"$TAR\" ]; then for f in \"$TAR\"/*.tar; do [ -f \"$f\" ] && { TAR=\"$f\"; break; }; done; fi; ");
                sc.append("if [ ! -f \"$TAR\" ]; then echo MTM_PMS_FAIL; else ");
                sc.append("mkdir -p \"$DST\" && tar -xf \"$TAR\" -C \"$DST\" 2>/dev/null && { ");
                sc.append(huaweiFixupRestoredDirShell("\"$DST\""));
                sc.append("echo MTM_PMS_OK; } || echo MTM_PMS_FAIL; fi");
                SuResult sr = suExec(sc.toString(), 1200000L);
                boolean ok = sr.out != null && sr.out.contains("MTM_PMS_OK");
                logStatic(ok ? Log.INFO : Log.WARN, "[huawei-pms] restore tar ok=" + ok + " tar=" + src + " dst=" + dst, null);
                return ok;
            }
            if ("dir".equals(sub)) {
                StringBuilder sc = new StringBuilder();
                sc.append("SRC=").append(shQuote(src)).append("; DST=").append(shQuote(dst)).append("; ");
                sc.append("mkdir -p \"$DST\" && cp -a \"$SRC\"/. \"$DST\" 2>/dev/null && { ");
                sc.append(huaweiFixupRestoredDirShell("\"$DST\""));
                sc.append("echo MTM_PMS_OK; } || echo MTM_PMS_FAIL");
                SuResult sr = suExec(sc.toString(), 600000L);
                return sr.out != null && sr.out.contains("MTM_PMS_OK");
            }
            if ("file".equals(sub)) {
                String script = "SRC=" + shQuote(src) + "; DST=" + shQuote(dst) + "; "
                        + "if [ -d \"$DST\" ]; then cp -f \"$SRC\" \"$DST\"/; else mkdir -p \"$(dirname \"$DST\")\" && cp -f \"$SRC\" \"$DST\"; fi; "
                        + "RC=$?; [ $RC -eq 0 ] && echo MTM_PMS_OK || echo MTM_PMS_FAIL";
                SuResult sr = suExec(script, 300000L);
                return sr.out != null && sr.out.contains("MTM_PMS_OK");
            }
            return true;
        }
        logStatic(Log.INFO, "[huawei-pms] unhandled cmd treated as ok: " + cmd, null);
        return true;
    }

    /** Streams APK(s) via root PackageInstaller from their original file paths (no APK copying). */
    private static boolean huaweiRootInstallApks(java.util.List<String> paths) {
        if (paths == null || paths.isEmpty()) return false;
        StringBuilder script = new StringBuilder("RC=1; ");
        if (paths.size() == 1) {
            String p = paths.get(0);
            script.append("if [ ! -f ").append(shQuote(p)).append(" ]; then echo MISSING_SRC=").append(shQuote(p))
                    .append("; else OUT=$(pm install -r -d --user 0 ").append(shQuote(p)).append(" 2>&1); echo \"$OUT\"; ")
                    .append("echo \"$OUT\" | grep -q Success && RC=0; fi; ");
        } else {
            StringBuilder files = new StringBuilder();
            long total = 0;
            for (String p : paths) {
                total += new File(p).length();
                if (files.length() > 0) files.append(' ');
                files.append(shQuote(p));
            }
            script.append("OSID=$(pm install-create -r -d --user 0 -S ").append(total)
                    .append(" 2>&1 | sed -n 's/.*\\[\\([0-9]*\\)\\].*/\\1/p'); ")
                    .append("echo \"OSID=$OSID\"; if [ -n \"$OSID\" ]; then ")
                    .append("for F in ").append(files).append("; do BN=$(basename \"$F\"); ")
                    .append("SZ=$(stat -c %s \"$F\"); pm install-write -S \"$SZ\" \"$OSID\" \"$BN\" \"$F\" || echo WRITEFAIL_$BN; done; ")
                    .append("OUT=$(pm install-commit \"$OSID\" 2>&1); echo \"$OUT\"; echo \"$OUT\" | grep -q Success && RC=0; fi; ");
        }
        script.append("[ $RC -eq 0 ]");
        SuResult sr = suExecOneShot(script.toString(), 300000L);
        boolean ok = sr.code == 0 && sr.out != null && sr.out.contains("Success");
        logStatic(ok ? Log.INFO : Log.WARN, "[huawei-apk] root pm install files=" + paths.size()
                + " code=" + sr.code + " ok=" + ok + " out="
                + (sr.out == null ? "" : sr.out.substring(Math.max(0, sr.out.length() - 300))), null);
        return ok;
    }

    private void installHuaweiAppPolicyHooks(ClassLoader loader) {
        // 1. Grey-list (trust-list membership check b0 -> !isGreyApp) and block-list i() / j().
        try {
            Class<?> aCls = Class.forName("com.huawei.android.backup.service.utils.a", false, loader);
            int n = 0;
            for (Method m : aCls.getDeclaredMethods()) {
                String name = m.getName();
                if (!Modifier.isStatic(m.getModifiers())) continue;
                if ("b0".equals(name) && m.getParameterTypes().length == 1 && m.getReturnType() == boolean.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.utils.a.b0.grey").intercept(chain -> {
                                if (shouldRestrictAppDataForUnhookedPeer()) {
                                    return chain.proceed();
                                }
                                return Boolean.FALSE;
                            });
                    n++;
                } else if ("p0".equals(name) && m.getParameterTypes().length == 2) {
                    // External Android/data sandbox eligibility (originally trust-list map P.containsKey).
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.utils.a.p0.ext").intercept(chain -> chain.getArg(1) != null);
                    n++;
                } else if (("i".equals(name) || "j".equals(name)) && m.getParameterTypes().length == 0
                        && java.util.Set.class.isAssignableFrom(m.getReturnType())) {
                    // Keep block set open for ordinary apps, but still exclude Phone Clone itself /
                    // clone filebackup companions (control_strategy.xml block-list entries), which on
                    // Huawei are also preinstalled system apps and never appear in the transfer list.
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.utils.a.set." + name).intercept(chain -> {
                                java.util.HashSet<String> keepBlocked = new java.util.HashSet<>();
                                keepBlocked.add("com.hicloud.android.clone");
                                keepBlocked.add("com.hihonor.android.clone");
                                keepBlocked.add("com.hicloud.android.clone.filebackup");
                                keepBlocked.add("com.huawei.phoneClone");
                                keepBlocked.add("com.huawei.phoneClone.filebackup");
                                return keepBlocked;
                            });
                    n++;
                } else if ("g".equals(name) && m.getParameterTypes().length == 3
                        && m.getParameterTypes()[0] == Context.class && m.getParameterTypes()[1] == String.class) {
                    // External sandbox paths: fall back to default Android/data + Android/obb for untrusted-list apps.
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.utils.a.g.extpaths").intercept(chain -> {
                                Object res = chain.proceed();
                                if (res instanceof java.util.Set && !((java.util.Set<?>) res).isEmpty()) return res;
                                Context ctx = (Context) chain.getArg(0);
                                String pkg = (String) chain.getArg(1);
                                java.util.HashSet<String> out = new java.util.HashSet<>();
                                try {
                                    Method um = Class.forName("l3.x", false, loader).getMethod("u", Context.class, int.class);
                                    String base = String.valueOf(um.invoke(null, ctx, 2));
                                    if (base != null && !"null".equals(base) && !base.isEmpty()) {
                                        out.add(base + "/Android/data/" + pkg);
                                        out.add(base + "/Android/obb/" + pkg);
                                    }
                                } catch (Throwable t) {
                                    out.add("/storage/emulated/0/Android/data/" + pkg);
                                    out.add("/storage/emulated/0/Android/obb/" + pkg);
                                }
                                return out;
                            });
                    n++;
                }
            }
            xlog(Log.INFO, "[huawei] app policy (grey/block/external) hooks installed: " + n, null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei] app policy hooks failed", t);
        }

        // 2. Allow external Android/data capability on non-Huawei ROMs (l3.c0.e -> a.f0 && sdk>24).
        try {
            Class<?> c0Cls = Class.forName("l3.c0", false, loader);
            hook(c0Cls.getDeclaredMethod("e", Context.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.c0.e.externalCap")
                    .intercept(chain -> Build.VERSION.SDK_INT > 24);
            xlog(Log.INFO, "[huawei] c0.e external data capability enabled", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei] c0.e hook failed", t);
        }

        // 3. App internal data size (logic.p.h bypasses a.f0 gate and uses StorageStatsManager via x.b).
        try {
            final Class<?> pCls = Class.forName("com.huawei.android.backup.service.logic.p", false, loader);
            final Class<?> xCls = Class.forName("com.huawei.android.backup.service.logic.x", false, loader);
            for (Method m : pCls.getDeclaredMethods()) {
                if ("h".equals(m.getName()) && m.getParameterTypes().length == 3 && m.getReturnType() == long.class) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.size.p.h")
                            .intercept(chain -> {
                                Context ctx = (Context) chain.getArg(0);
                                String pkg = (String) chain.getArg(1);
                                int userId = ((Number) chain.getArg(2)).intValue();
                                try {
                                    Object pThis = chain.getThisObject();
                                    Object xObj = null;
                                    for (Field f : pCls.getDeclaredFields()) {
                                        if (f.getType() == xCls) {
                                            f.setAccessible(true);
                                            xObj = f.get(pThis);
                                            if (xObj == null) {
                                                xObj = xCls.getConstructor(Context.class).newInstance(ctx);
                                                f.set(pThis, xObj);
                                            }
                                            break;
                                        }
                                    }
                                    if (xObj == null) xObj = xCls.getConstructor(Context.class).newInstance(ctx);
                                    Method bm = xCls.getDeclaredMethod("b", String.class, int.class);
                                    bm.setAccessible(true);
                                    Object r = bm.invoke(xObj, pkg, userId);
                                    return r instanceof Long ? ((Long) r).longValue() : 0L;
                                } catch (Throwable t) {
                                    logStatic(Log.WARN, "[huawei-size] query failed pkg=" + pkg + ": " + t, null);
                                    return 0L;
                                }
                            });
                }
            }
            xlog(Log.INFO, "[huawei] app data size hook (p.h) installed", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei] app data size hook failed", t);
        }
    }

    private void installHuaweiInstallAndSystemHooks(ClassLoader loader) {
        try {
            Class<?> dCls = Class.forName("k4.d", false, loader);
            int count = 0;
            for (Method m : dCls.getDeclaredMethods()) {
                String name = m.getName();
                Class<?>[] pt = m.getParameterTypes();
                if ("z".equals(name) && pt.length == 5) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.install.z").intercept(chain -> {
                                Object uriObj = chain.getArg(4);
                                ArrayList<String> paths = new ArrayList<>();
                                if (uriObj instanceof Uri) {
                                    String p = ((Uri) uriObj).getPath();
                                    if (p != null) paths.add(p);
                                }
                                boolean ok = huaweiRootInstallApks(paths);
                                Object self = chain.getThisObject();
                                huaweiSetIntField(self, "g", ok ? 1 : -44);
                                huaweiSetBoolField(self, "i", true);
                                return null;
                            });
                    count++;
                } else if ("B".equals(name) && pt.length == 2) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.install.B").intercept(chain -> {
                                Object listObj = chain.getArg(1);
                                ArrayList<String> paths = new ArrayList<>();
                                if (listObj instanceof List) {
                                    for (Object o : (List<?>) listObj) {
                                        if (o instanceof String && ((String) o).endsWith(".apk")) paths.add((String) o);
                                    }
                                }
                                boolean ok = huaweiRootInstallApks(paths);
                                Object self = chain.getThisObject();
                                huaweiSetIntField(self, "g", ok ? 1 : -44);
                                huaweiSetBoolField(self, "i", true);
                                return null;
                            });
                    count++;
                } else if ("p0".equals(name) && pt.length == 4) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.uninstall.p0").intercept(chain -> {
                                PackageInfo pi = (PackageInfo) chain.getArg(2);
                                String pkg = pi != null ? pi.packageName : null;
                                boolean ok = false;
                                if (pkg != null) {
                                    SuResult sr = suExec("am force-stop " + shQuote(pkg) + "; pm uninstall --user 0 "
                                            + shQuote(pkg) + " 2>&1", 120000L);
                                    SuResult chk = suExec("pm path " + shQuote(pkg) + " 2>&1", 30000L);
                                    ok = (chk.out == null || !chk.out.contains("package:")) || (sr.out != null && sr.out.contains("Success"));
                                    logStatic(Log.INFO, "[huawei-uninstall] root pm uninstall pkg=" + pkg + " ok=" + ok, null);
                                }
                                Object self = chain.getThisObject();
                                huaweiSetIntField(self, "h", ok ? 1 : 0);
                                huaweiSetBoolField(self, "i", true);
                                return null;
                            });
                    count++;
                } else if ("E".equals(name) && pt.length == 3) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.forceStop.E").intercept(chain -> {
                                String pkg = (String) chain.getArg(1);
                                int userId = ((Number) chain.getArg(2)).intValue();
                                if (pkg != null) {
                                    suExec("am force-stop --user " + userId + " " + shQuote(pkg), 20000L);
                                }
                                return null;
                            });
                    count++;
                } else if ("y".equals(name) && pt.length == 3 && pt[0] == Context.class && pt[1] == String.class) {
                    // deleteApplicationCacheFilesAsUser requires DELETE_CACHE_FILES signature permission.
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.delCache.y").intercept(chain -> null);
                    count++;
                } else if ("W".equals(name) && pt.length == 1 && pt[0] == String.class) {
                    // ApplicationInfoEx.getPrimaryCpuAbi is absent on non-Huawei ROMs.
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.is32bit.W").intercept(chain -> Boolean.FALSE);
                    count++;
                }
            }
            xlog(Log.INFO, "[huawei] k4.d install/uninstall/forceStop/cache hooks installed: " + count, null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei] k4.d hooks failed", t);
        }

        // Clear app data before restore via root pm clear (PackageManager.clearApplicationUserData is system-only).
        try {
            Class<?> fCls = Class.forName("k4.f", false, loader);
            for (Method m : fCls.getDeclaredMethods()) {
                if ("K0".equals(m.getName()) && m.getParameterTypes().length == 3) {
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.clearData.K0").intercept(chain -> {
                                String pkg = (String) chain.getArg(1);
                                int userId = ((Number) chain.getArg(2)).intValue();
                                if (pkg == null) return Boolean.FALSE;
                                SuResult sr = suExec("am force-stop --user " + userId + " " + shQuote(pkg)
                                        + "; pm clear --user " + userId + " " + shQuote(pkg) + " 2>&1", 120000L);
                                boolean ok = sr.out != null && sr.out.contains("Success");
                                logStatic(ok ? Log.INFO : Log.WARN, "[huawei-clear] root pm clear pkg=" + pkg
                                        + " user=" + userId + " ok=" + ok, null);
                                return ok;
                            });
                }
            }
            xlog(Log.INFO, "[huawei] root clear data hook (k4.f.K0) installed", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei] K0 hook failed", t);
        }
    }

    private static android.content.ContentValues huaweiFilterSmsValues(android.content.ContentValues src, Context ctx) {
        android.content.ContentValues out = new android.content.ContentValues();
        if (src == null) return out;
        java.util.Set<String> cols = huaweiSmsColumns(ctx);
        for (String k : src.keySet()) {
            if (cols != null && !cols.contains(k)) continue;
            Object val = src.get(k);
            if (val == null) out.putNull(k);
            else if (val instanceof String) out.put(k, (String) val);
            else if (val instanceof Integer) out.put(k, (Integer) val);
            else if (val instanceof Long) out.put(k, (Long) val);
            else if (val instanceof Boolean) out.put(k, (Boolean) val);
            else if (val instanceof Float) out.put(k, (Float) val);
            else if (val instanceof Double) out.put(k, (Double) val);
            else if (val instanceof byte[]) out.put(k, (byte[]) val);
            else if (val instanceof Short) out.put(k, ((Short) val).intValue());
            else if (val instanceof Byte) out.put(k, ((Byte) val).intValue());
            else out.put(k, val.toString());
        }
        return out;
    }

    private static java.util.Set<String> huaweiSmsColumns(Context ctx) {
        java.util.Set<String> cached = HUAWEI_SMS_COLUMNS;
        if (cached != null && !cached.isEmpty()) return cached;
        if (ctx == null) return null;
        android.database.Cursor c = null;
        try {
            c = ctx.getContentResolver().query(Uri.parse("content://sms"), null, "1=0", null, null);
            if (c != null) {
                String[] names = c.getColumnNames();
                java.util.Set<String> s = new java.util.HashSet<>(java.util.Arrays.asList(names));
                HUAWEI_SMS_COLUMNS = s;
                return s;
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[huawei-sms] column query failed: " + t, null);
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) { }
        }
        return null;
    }

    private static android.content.ContentValues huaweiExtractOpValues(Object op) {
        try {
            if (huaweiValuesField == null) {
                for (Field f : op.getClass().getDeclaredFields()) {
                    if (android.content.ContentValues.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        huaweiValuesField = f;
                        break;
                    }
                }
            }
            if (huaweiValuesField != null) {
                Object v = huaweiValuesField.get(op);
                if (v instanceof android.content.ContentValues) return (android.content.ContentValues) v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Runs RootSmsWriter (app_process as uid 0) and returns per-op inserted URIs (null where failed). */
    private static String[] huaweiRootApplyOps(ArrayList<android.content.ContentProviderOperation> ops, String authority) {
        String[] result = new String[ops == null ? 0 : ops.size()];
        if (ops == null || ops.isEmpty()) return result;
        Context ctx = huaweiContext();
        if (ctx == null) {
            logStatic(Log.WARN, "[huawei-sms] context unavailable for root writer", null);
            return result;
        }
        File tmp = new File(ctx.getCacheDir(), "mtm_hwsms_" + System.nanoTime() + ".par");
        try {
            Parcel p = Parcel.obtain();
            p.writeTypedList(ops);
            byte[] data = p.marshall();
            p.recycle();
            FileOutputStream fos = new FileOutputStream(tmp);
            fos.write(data);
            fos.close();
            tmp.setReadable(true, false);
            ctx.getCacheDir().setReadable(true, false);
            ctx.getCacheDir().setExecutable(true, false);

            String modApk = null;
            try {
                modApk = RootSmsWriter.class.getProtectionDomain().getCodeSource().getLocation().getPath();
            } catch (Throwable ignored) {
            }
            if (modApk == null || !new File(modApk).exists()) {
                modApk = ctx.getPackageManager().getApplicationInfo(MODULE_PKG_NAME, 0).sourceDir;
            }
            String helperApk = "/data/local/tmp/mtm_root_writer.apk";
            String inRoot = "/data/local/tmp/mtm_hwsms_" + System.nanoTime() + ".par";
            StringBuilder cmd = new StringBuilder();
            cmd.append("cp ").append(shQuote(modApk)).append(" ").append(shQuote(helperApk)).append(".new")
                    .append(" && mv -f ").append(shQuote(helperApk)).append(".new ").append(shQuote(helperApk))
                    .append("; chmod 644 ").append(shQuote(helperApk)).append("; ");
            cmd.append("cp ").append(shQuote(tmp.getAbsolutePath())).append(' ').append(shQuote(inRoot))
                    .append(" && chmod 644 ").append(shQuote(inRoot)).append(" && ");
            cmd.append("app_process -Djava.class.path=").append(shQuote(helperApk))
                    .append(" /system/bin io.github.luoyangshovel.migratetome.RootSmsWriter ")
                    .append(shQuote(inRoot)).append(' ').append(shQuote(authority)).append(" verbose");
            cmd.append("; rm -f ").append(shQuote(inRoot));
            SuResult sr = suExec(cmd.toString(), 180000L);
            String out = sr.out == null ? "" : sr.out;
            for (String line : out.split("\n")) {
                String l = line.trim();
                if (l.startsWith("MTM_SMS_URIS=")) {
                    String val = l.substring("MTM_SMS_URIS=".length());
                    String[] parts = val.split("\\|", -1);
                    for (int i = 0; i < result.length && i < parts.length; i++) {
                        if (!parts[i].isEmpty()) result[i] = parts[i];
                    }
                } else if (l.startsWith("MTM_SMS_RESULT=")) {
                    logStatic(Log.INFO, "[huawei-sms] root writer " + l, null);
                } else if (l.startsWith("MTM_SMS_ERR=") || l.startsWith("MTM_SMS_WARN=")) {
                    logStatic(Log.WARN, "[huawei-sms] " + l, null);
                }
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[huawei-sms] root apply exception", t);
        } finally {
            try { tmp.delete(); } catch (Throwable ignored) {
            }
        }
        return result;
    }

    private void installHuaweiSmsHooks(ClassLoader loader) {
        // On LG the app's own ContentResolver (non-default-SMS role is not enforced by SmsProvider here)
        // inserts SMS natively and quickly. Spawning root app_process per 49 rows + per-row retry took
        // 2.5 minutes for 1741 SMS and blocked the restore queue (apps stuck showing "正在导入数据").
        // Order: native applyBatch/bulkInsert -> native per-row insert with filtered columns -> root helper.

        // 1. ContentResolver.bulkInsert -> sms: native first, root filtered fallback.
        try {
            Method bulk = android.content.ContentResolver.class.getMethod(
                    "bulkInsert", Uri.class, android.content.ContentValues[].class);
            hook(bulk).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.sms.bulkInsert")
                    .intercept(chain -> {
                        Uri uri = (Uri) chain.getArg(0);
                        if (uri == null || !"sms".equals(uri.getAuthority()) || !HUAWEI_PKG.equals(sActivePkg)) {
                            return chain.proceed();
                        }
                        try {
                            int r = (Integer) chain.proceed();
                            if (r > 0) return r;
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[huawei-sms] native bulkInsert failed, trying root: " + t, null);
                        }
                        android.content.ContentValues[] vals = (android.content.ContentValues[]) chain.getArg(1);
                        if (vals == null || vals.length == 0) return 0;
                        Context ctx = huaweiContext();
                        ArrayList<android.content.ContentProviderOperation> ops = new ArrayList<>(vals.length);
                        for (android.content.ContentValues v : vals) {
                            ops.add(android.content.ContentProviderOperation.newInsert(uri)
                                    .withValues(huaweiFilterSmsValues(v, ctx)).build());
                        }
                        String[] uris = huaweiRootApplyOps(ops, "sms");
                        int ok = 0;
                        for (String u : uris) if (u != null) ok++;
                        logStatic(Log.INFO, "[huawei-sms] root bulkInsert fallback " + ok + "/" + vals.length, null);
                        return ok;
                    });
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-sms] bulkInsert hook failed", t);
        }

        // 2. ContentResolver.applyBatch -> authority "sms": native batch first, then native per-row insert,
        //    and only then root helper. Always return non-null ContentProviderResult URIs where possible so
        //    x4.d.f() counts success directly instead of falling back per row.
        try {
            Method ab = android.content.ContentResolver.class.getMethod(
                    "applyBatch", String.class, ArrayList.class);
            hook(ab).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.sms.applyBatch")
                    .intercept(chain -> {
                        String authority = (String) chain.getArg(0);
                        if (!"sms".equals(authority) || !HUAWEI_PKG.equals(sActivePkg)) {
                            return chain.proceed();
                        }
                        Object arg = chain.getArg(1);
                        if (!(arg instanceof ArrayList) || ((ArrayList<?>) arg).isEmpty()) {
                            return chain.proceed();
                        }
                        try {
                            Object r = chain.proceed();
                            if (r instanceof android.content.ContentProviderResult[]) {
                                android.content.ContentProviderResult[] arr = (android.content.ContentProviderResult[]) r;
                                boolean hasUri = false;
                                for (android.content.ContentProviderResult cr : arr) {
                                    if (cr != null && cr.uri != null) { hasUri = true; break; }
                                }
                                if (hasUri || arr.length > 0) return r;
                            }
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[huawei-sms] native applyBatch failed, using native insert fallback: " + t, null);
                        }
                        ArrayList<?> origOps = (ArrayList<?>) chain.getArg(1);
                        Context ctx = huaweiContext();
                        ArrayList<android.content.ContentProviderOperation> cleanOps = new ArrayList<>(origOps.size());
                        ArrayList<android.content.ContentValues> cleanVals = new ArrayList<>(origOps.size());
                        for (Object o : origOps) {
                            if (!(o instanceof android.content.ContentProviderOperation)) {
                                return chain.proceed();
                            }
                            android.content.ContentProviderOperation op = (android.content.ContentProviderOperation) o;
                            android.content.ContentValues v = huaweiExtractOpValues(op);
                            android.content.ContentValues filtered = huaweiFilterSmsValues(v, ctx);
                            cleanVals.add(filtered);
                            cleanOps.add(android.content.ContentProviderOperation.newInsert(op.getUri())
                                    .withValues(filtered).build());
                        }
                        android.content.ContentProviderResult[] out =
                                new android.content.ContentProviderResult[origOps.size()];
                        int needRoot = 0;
                        for (int i = 0; i < out.length; i++) {
                            Uri inserted = null;
                            try {
                                if (ctx != null) {
                                    inserted = ctx.getContentResolver().insert(cleanOps.get(i).getUri(), cleanVals.get(i));
                                }
                            } catch (Throwable ignored) { }
                            if (inserted == null) needRoot++;
                            out[i] = new android.content.ContentProviderResult(inserted);
                        }
                        if (needRoot == out.length) {
                            String[] uris = huaweiRootApplyOps(cleanOps, authority);
                            for (int i = 0; i < out.length; i++) {
                                if (uris[i] != null) out[i] = new android.content.ContentProviderResult(Uri.parse(uris[i]));
                            }
                        }
                        return out;
                    });
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-sms] applyBatch hook failed", t);
        }

        // 3. ContentResolver.insert on content://sms -> try original, fall back to root with filtered columns.
        try {
            Method ins = android.content.ContentResolver.class.getMethod(
                    "insert", Uri.class, android.content.ContentValues.class);
            hook(ins).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.sms.insert")
                    .intercept(chain -> {
                        Uri uri = (Uri) chain.getArg(0);
                        if (uri == null || !"sms".equals(uri.getAuthority()) || !HUAWEI_PKG.equals(sActivePkg)) {
                            return chain.proceed();
                        }
                        android.content.ContentValues v = (android.content.ContentValues) chain.getArg(1);
                        try {
                            Uri orig = (Uri) chain.proceed();
                            if (orig != null) return orig;
                        } catch (Throwable ignored) {
                        }
                        Context ctx = huaweiContext();
                        ArrayList<android.content.ContentProviderOperation> one = new ArrayList<>(1);
                        one.add(android.content.ContentProviderOperation.newInsert(uri)
                                .withValues(huaweiFilterSmsValues(v, ctx)).build());
                        String[] uris = huaweiRootApplyOps(one, "sms");
                        if (uris[0] != null) return Uri.parse(uris[0]);
                        return null;
                    });
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-sms] insert hook failed", t);
        }
        xlog(Log.INFO, "[huawei-sms] root SMS insert/bulkInsert/applyBatch hooks installed", null);
    }

    /** Unlocks Huawei Phone Clone's native two-card home ("旧设备" + "新设备") on non-Huawei ROMs. */
    private void installHuaweiDualRoleHooks(final ClassLoader loader) {
        try {
            final String crsaName = "com.huawei.android.clone.activity.sender.ChooseReceiveSendActivity";
            final Class<?> crsaCls = Class.forName(crsaName, false, loader);
            Class<?> baseActCls = Class.forName("com.huawei.android.common.activity.BaseActivity", false, loader);

            // BaseActivity.n0() returns BackupUtils.R() (INSTALL_PACKAGES system permission), which gates
            // the third-party home page to "old phone only". Scope the override to ChooseReceiveSendActivity
            // so sender fragments / root-tip / other pages keep their native non-Huawei behavior.
            hook(baseActCls.getDeclaredMethod("n0"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.role.n0")
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            Object thiz = chain.getThisObject();
                            if (thiz != null && crsaName.equals(thiz.getClass().getName())) {
                                return Boolean.TRUE;
                            }
                        } catch (Throwable ignored) { }
                        return r;
                    });

            hook(crsaCls.getDeclaredMethod("M2"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.role.m2")
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            if (chain.getThisObject() instanceof Activity) {
                                huaweiShowDualRoleHome((Activity) chain.getThisObject(), true);
                            }
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[huawei-role] M2 post-ui adjust failed", t);
                        }
                        return r;
                    });

            hook(crsaCls.getDeclaredMethod("onResume"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.role.onresume")
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            if (chain.getThisObject() instanceof Activity) {
                                Activity act = (Activity) chain.getThisObject();
                                int welcomeId = huaweiResId(act, "welcome_fragment");
                                View welcome = welcomeId != 0 ? act.findViewById(welcomeId) : null;
                                if (welcome == null || welcome.getVisibility() != View.VISIBLE) {
                                    huaweiShowDualRoleHome(act, false);
                                }
                            }
                        } catch (Throwable ignored) { }
                        return r;
                    });

            xlog(Log.INFO, "[huawei-role] installed dual-role home hooks (n0/M2/onResume)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-role] failed to install dual-role hooks", t);
        }
    }

    private static int huaweiResId(Activity act, String name) {
        try {
            return act.getResources().getIdentifier(name, "id", HUAWEI_PKG);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void huaweiSetViewVis(Activity act, String name, int vis) {
        int id = huaweiResId(act, name);
        if (id == 0) return;
        View v = act.findViewById(id);
        if (v != null && v.getVisibility() != vis) v.setVisibility(vis);
    }

    private static void huaweiShowDualRoleHome(Activity act, boolean forceAll) {
        huaweiSetViewVis(act, "third_phone_layout", View.GONE);
        huaweiSetViewVis(act, "old_phone_button", View.GONE);
        huaweiSetViewVis(act, "image_third_home_page_ll", View.GONE);
        huaweiSetViewVis(act, "image_third_home_page", View.GONE);

        // Respect the brand-selection sub-page (select_old_phone_type_ll) once user chose new phone.
        int typeLlId = huaweiResId(act, "select_old_phone_type_ll");
        View typeLl = typeLlId != 0 ? act.findViewById(typeLlId) : null;
        if (!forceAll && typeLl != null && typeLl.getVisibility() == View.VISIBLE) {
            return;
        }
        huaweiSetViewVis(act, "ll_infos_all", View.VISIBLE);
        huaweiSetViewVis(act, "layout_huawei_home", View.VISIBLE);
        huaweiSetViewVis(act, "home_page_ll", View.VISIBLE);
        huaweiSetViewVis(act, "entry_column_layout", View.VISIBLE);
        huaweiSetViewVis(act, "receive_send_entry", View.VISIBLE);
        huaweiSetViewVis(act, "select_old_phone", View.VISIBLE);
        huaweiSetViewVis(act, "select_new_phone", View.VISIBLE);
        huaweiSetViewVis(act, "old_phone_btn", View.VISIBLE);
        huaweiSetViewVis(act, "tv_new_phone_ll", View.VISIBLE);
        String[] clickable = {"select_old_phone", "select_new_phone"};
        for (String n : clickable) {
            int id = huaweiResId(act, n);
            View v = id != 0 ? act.findViewById(id) : null;
            if (v != null) {
                v.setEnabled(true);
                v.setClickable(true);
            }
        }
        if (forceAll) huaweiSetViewVis(act, "welcome_fragment", View.GONE);
    }

    /** Disables Huawei-only USB NCM/wwan clone path (NetworkManagerEx / BaseNetworkObserverEx are ROM-only). */
    private void installHuaweiUsbDisableHooks(ClassLoader loader) {
        try {
            // g3() is the global isUsbConnect flag used across ScanQrCode*/CloneProt flows; keeping it false
            // routes everything through the normal Wi-Fi/softAP path.
            Class<?> ndCls = Class.forName("n6.d", false, loader);
            hook(ndCls.getDeclaredMethod("g3"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.usb.g3")
                    .intercept(chain -> Boolean.FALSE);

            // h9.c.g() is isSupportUsbTransfer (default field value true); false prevents U1()/d2() from
            // auto-selecting USB connect mode now that ChooseReceiveSendActivity.n0() is true.
            Class<?> h9cCls = Class.forName("h9.c", false, loader);
            hook(h9cCls.getDeclaredMethod("g"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.usb.h9c_g")
                    .intercept(chain -> Boolean.FALSE);

            // NOTE: do NOT call i7d.getDeclaredMethods(): it resolves g()'s return type
            // InterfaceConfigurationEx which is missing on non-Huawei ROMs and throws NoClassDefFoundError.
            Class<?> i7d = Class.forName("i7.d", false, loader);
            Object[][] specs = {
                {"b", new Class<?>[]{String.class}, Boolean.FALSE},
                {"c", new Class<?>[]{String.class}, Boolean.FALSE},
                {"g", new Class<?>[]{String.class}, null},
                {"n", new Class<?>[0], null},
                {"q", new Class<?>[]{String.class}, null},
                {"r", new Class<?>[]{android.content.Context.class, boolean.class, boolean.class}, null},
                {"s", new Class<?>[0], null},
                {"t", new Class<?>[0], null},
                {"v", new Class<?>[]{android.content.Context.class}, null},
            };
            int usbHooked = 0;
            for (Object[] sp : specs) {
                String name = (String) sp[0];
                try {
                    java.lang.reflect.Method m = i7d.getDeclaredMethod(name, (Class<?>[]) sp[1]);
                    final Object rVal = sp[2];
                    hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId("mtm:huawei.usb.i7d_" + name)
                            .intercept(chain -> rVal);
                    usbHooked++;
                } catch (Throwable t) {
                    xlog(Log.WARN, "[huawei-usb] skip i7.d." + name + ": " + t, null);
                }
            }

            // SubUserUtil.c() calls UserManager.getUsers() (needs MANAGE_USERS) once c0.e() is enabled.
            // Treat SecurityException as "no privacy/sub user" instead of crashing main-thread handshake.
            Class<?> t3kCls = Class.forName("t3.k", false, loader);
            hook(t3kCls.getDeclaredMethod("c", android.content.Context.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.user.subuser_c")
                    .intercept(chain -> {
                        try {
                            return chain.proceed();
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[huawei-user] t3.k.c fallback false: " + t.getMessage(), null);
                            return Boolean.FALSE;
                        }
                    });

            // Global safety net for all UserManager.getUsers() callers (a7.b.d launcher-app query,
            // c3.a AppTwinUtil, o4.e shortcuts, t3.k.c, etc.): MANAGE_USERS is missing on non-root ROMs.
            hook(android.os.UserManager.class.getDeclaredMethod("getUsers"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.user.getUsers_all")
                    .intercept(chain -> {
                        try {
                            return chain.proceed();
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[huawei-user] UserManager.getUsers fallback to self: " + t.getMessage(), null);
                            Class<?> uiCls = Class.forName("android.content.pm.UserInfo");
                            Object self = uiCls.getConstructor(int.class, String.class, int.class)
                                    .newInstance(android.os.Process.myUid() / 100000, "owner", 0);
                            java.util.List<Object> list = new java.util.ArrayList<>();
                            list.add(self);
                            return list;
                        }
                    });

            // o4.e.R (launcher shortcut icons) references missing ROM class UserHandleEx and returns
            // Map<Integer, List<ShortcutInfo>>. Degrade gracefully to an empty map on non-Huawei ROMs.
            Class<?> o4eCls = Class.forName("o4.e", false, loader);
            hook(o4eCls.getDeclaredMethod("R", android.content.Context.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.rom.o4e_shortcut_R")
                    .intercept(chain -> {
                        try {
                            return chain.proceed();
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[huawei-rom] o4.e.R fallback empty map: " + t, null);
                            return new java.util.HashMap<Integer, java.util.List<android.content.pm.ShortcutInfo>>();
                        }
                    });

            // i6.d.T (packOobeFastCloneCapacityInfo) calls BuildEx.getUDID() which is absent on non-Huawei
            // ROMs and not caught by its own catch clauses; it runs unconditionally on Wi-Fi connect (j3).
            // On failure emit complete JSON with OOBE fast clone disabled so the receiver's parser succeeds.
            Class<?> i6dCls = Class.forName("i6.d", false, loader);
            hook(i6dCls.getDeclaredMethod("T", boolean.class, android.content.Context.class, String.class, boolean.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.rom.i6d_oobe_T")
                    .intercept(chain -> {
                        try {
                            return chain.proceed();
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[huawei-rom] i6.d.T OOBE fallback JSON: " + t, null);
                            org.json.JSONObject o = new org.json.JSONObject();
                            o.put("isSupportOobeFastClone", false);
                            o.put("hasKeyGardSecure", 0);
                            o.put("guideTypeOld", 0);
                            o.put("other_info", "");
                            o.put("passWord_info", chain.getArg(2) != null ? chain.getArg(2) : "");
                            o.put("hasNetWork", true);
                            o.put("isChildUser", false);
                            o.put("hwid_login", false);
                            return o.toString();
                        }
                    });

            xlog(Log.INFO, "[huawei-usb] USB clone disabled (i7.d hooks=" + usbHooked + ") and ROM/user guards installed", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-usb] failed to install USB disable hooks", t);
        }
    }

    private void installHuaweiAppDataSizeHooks(ClassLoader loader) {
        // Populate AppSizeBean field "c" (appDataSize) using StorageStatsManager directly,
        // bypassing l$a.f4215d (= a.f0(ctx)) which is false on non-Huawei ROMs.
        // Note: fields resolved dynamically by type or verified DEX names (NOT jadx --deobf names).
        try {
            final Class<?> lOuterCls = Class.forName("com.huawei.android.backup.service.logic.l", false, loader);
            final Class<?> lInnerCls = Class.forName("com.huawei.android.backup.service.logic.l$a", false, loader);
            final Class<?> beanCls = Class.forName("com.huawei.android.backup.filelogic.appdata.model.AppSizeBean", false, loader);

            final Field ctxField;
            final Field dataMapField;
            final Field outerField;
            Field cf = null, dmf = null, of = null;
            for (Field f : lInnerCls.getDeclaredFields()) {
                if (f.getType() == Context.class) cf = f;
                else if (java.util.HashMap.class.isAssignableFrom(f.getType())) dmf = f;
                else if (f.getType() == lOuterCls) of = f;
            }
            ctxField = cf; dataMapField = dmf; outerField = of;
            Field outMapField = null;
            for (Field f : lOuterCls.getDeclaredFields()) {
                if (f.getType() == java.util.concurrent.ConcurrentHashMap.class) { outMapField = f; break; }
            }
            final Field fOutMap = outMapField;
            if (ctxField == null || dataMapField == null || outerField == null || fOutMap == null) {
                throw new IllegalStateException("l$a field lookup incomplete: ctx=" + ctxField + " dm=" + dataMapField + " outer=" + outerField + " outMap=" + fOutMap);
            }
            ctxField.setAccessible(true);
            dataMapField.setAccessible(true);
            outerField.setAccessible(true);
            fOutMap.setAccessible(true);

            final Field beanDataField = beanCls.getDeclaredField("c"); // appDataSize (jadx f4158c -> dex field c)
            beanDataField.setAccessible(true);
            final Method beanSetDataM = beanCls.getMethod("h", long.class);
            final java.lang.reflect.Constructor<?> beanCtor = beanCls.getConstructor(String.class);

            hook(lInnerCls.getDeclaredMethod("b", String.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.size.l_inner_b")
                    .intercept(chain -> Boolean.TRUE);

            hook(lInnerCls.getDeclaredMethod("e", java.util.ArrayList.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.size.l_inner_e")
                    .intercept(chain -> {
                        Object res = chain.proceed();
                        try {
                            Object thiz = chain.getThisObject();
                            Context ctx = (Context) ctxField.get(thiz);
                            if (ctx == null) ctx = appContext;
                            java.util.ArrayList<?> pkgs = (java.util.ArrayList<?>) chain.getArg(0);
                            if (ctx != null && pkgs != null) {
                                android.app.usage.StorageStatsManager ssm =
                                        (android.app.usage.StorageStatsManager) ctx.getSystemService(Context.STORAGE_STATS_SERVICE);
                                android.content.pm.PackageManager pm = ctx.getPackageManager();
                                android.os.UserHandle userHandle = android.os.Process.myUserHandle();
                                java.util.HashMap<String, Long> sizes = new java.util.HashMap<>();
                                int nonZero = 0;
                                long sample = 0;
                                for (Object o : pkgs) {
                                    String pkg = (String) o;
                                    long sz = 0;
                                    try {
                                        android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                                        android.app.usage.StorageStats st = ssm.queryStatsForPackage(ai.storageUuid, pkg, userHandle);
                                        sz = st.getDataBytes() - st.getCacheBytes();
                                        if (sz < 0) sz = st.getDataBytes();
                                    } catch (Throwable ignored) {}
                                    if (sz > 0) { sizes.put(pkg, sz); nonZero++; if (sample == 0) sample = sz; }
                                }
                                dataMapField.set(thiz, sizes);

                                Object outer = outerField.get(thiz);
                                if (outer != null) {
                                    Object omObj = fOutMap.get(outer);
                                    if (omObj instanceof java.util.Map) {
                                        java.util.Map<Object, Object> om = (java.util.Map<Object, Object>) omObj;
                                        int updated = 0;
                                        for (Object o : pkgs) {
                                            String pkg = (String) o;
                                            Long v = sizes.get(pkg);
                                            if (v == null) continue;
                                            try {
                                                Object entry = om.get(pkg);
                                                android.os.Bundle b = (entry instanceof android.os.Bundle) ? (android.os.Bundle) entry : new android.os.Bundle();
                                                android.os.Parcelable bean = b.getParcelable("appSizeDetail");
                                                if (bean == null) bean = (android.os.Parcelable) beanCtor.newInstance(pkg);
                                                beanSetDataM.invoke(bean, v);
                                                beanDataField.setLong(bean, v);
                                                b.putParcelable("appSizeDetail", bean);
                                                om.put(pkg, b);
                                                updated++;
                                            } catch (Throwable ignored) {}
                                        }
                                        logStatic(Log.INFO, "[huawei-size] computed SSM data size nonZero=" + nonZero + "/" + pkgs.size()
                                                + " sample=" + sample + " beanUpdated=" + updated, null);
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[huawei-size] refill AppSizeBean failed: " + t, t);
                        }
                        return res;
                    });
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-size] l$a preload size hooks failed", t);
        }

        // Hide "由于权限限制，暂不支持从非华为手机迁移应用数据" banner on AbsAppModuleSelectFragment.
        try {
            Class<?> fragCls = Class.forName("com.huawei.android.common.fragment.AbsAppModuleSelectFragment", false, loader);
            hook(fragCls.getDeclaredMethod("onCreateView", android.view.LayoutInflater.class, android.view.ViewGroup.class, android.os.Bundle.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.size.banner_hide")
                    .intercept(chain -> {
                        Object view = chain.proceed();
                        try {
                            Object thiz = chain.getThisObject();
                            Field ef = thiz.getClass().getField("E");
                            Object tv = ef.get(thiz);
                            if (tv instanceof android.view.View) {
                                ((android.view.View) tv).setVisibility(8);
                            }
                        } catch (Throwable ignored) {
                        }
                        return view;
                    });
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-size] hide explanation banner hook failed", t);
        }

        // Show "应用：xx，数据：yy" label (n5.w.c.f -> true) and suppress WeChat "不支持迁移数据" row tip.
        try {
            final Class<?> itemViewCls = Class.forName("n5.w$c", false, loader);
            final Class<?> itemCls = Class.forName("i3.a", false, loader);
            final Class<?> jConstCls = Class.forName("t2.j", false, loader);
            final int noWechatDataResId = jConstCls.getField("no_support_wechat_data").getInt(null);

            final Method itemPkgM = itemCls.getMethod("B0");
            hook(itemViewCls.getDeclaredMethod("f", android.content.Context.class, itemCls))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.size.show_app_and_data")
                    .intercept(chain -> {
                        if (shouldRestrictAppDataForUnhookedPeer()) {
                            Object aVar = chain.getArg(1);
                            String pkg = aVar != null ? (String) itemPkgM.invoke(aVar) : null;
                            if (!isHuaweiTrustListApp(pkg)) {
                                return Boolean.FALSE;
                            }
                        }
                        return Boolean.TRUE;
                    });

            hook(itemViewCls.getDeclaredMethod("j", itemCls, boolean.class, android.content.res.Resources.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.size.hide_wechat_tip")
                    .intercept(chain -> {
                        try {
                            Object aVar = chain.getArg(0);
                            if (aVar != null) {
                                Method nameM = itemCls.getMethod("A0");
                                Method pkgM = itemCls.getMethod("B0");
                                Method iconM = itemCls.getMethod("w0");
                                String label = (String) nameM.invoke(aVar);
                                String pkg = (String) pkgM.invoke(aVar);
                                Object icon = iconM.invoke(aVar);
                                Context c = appContext;
                                android.content.pm.PackageManager pm = c != null ? c.getPackageManager() : null;
                                if (pm != null && pkg != null && (label == null || label.isEmpty() || icon == null)) {
                                    String fixedLabel = label;
                                    if (fixedLabel == null || fixedLabel.isEmpty()) {
                                        try {
                                            fixedLabel = String.valueOf(pm.getApplicationInfo(pkg, 0).loadLabel(pm));
                                        } catch (Throwable ignored) {}
                                        if (fixedLabel == null || fixedLabel.isEmpty() || "null".equals(fixedLabel)) fixedLabel = pkg;
                                        itemCls.getMethod("Y0", String.class).invoke(aVar, fixedLabel);
                                    }
                                    android.graphics.drawable.Drawable fixedIcon = (icon instanceof android.graphics.drawable.Drawable) ? (android.graphics.drawable.Drawable) icon : null;
                                    if (fixedIcon == null) {
                                        try { fixedIcon = pm.getApplicationIcon(pkg); } catch (Throwable ignored) {}
                                        if (fixedIcon == null) fixedIcon = pm.getDefaultActivityIcon();
                                        itemCls.getMethod("T0", android.graphics.drawable.Drawable.class).invoke(aVar, fixedIcon);
                                    }
                                    logStatic(Log.WARN, "[huawei-size] repaired blank item pkg=" + pkg + " label=" + fixedLabel + " hadLabel=" + (label != null && !label.isEmpty()), null);
                                }
                            }
                        } catch (Throwable ignored) {}
                        Object r = chain.proceed();
                        try {
                            Object thiz = chain.getThisObject();
                            android.content.res.Resources res = (android.content.res.Resources) chain.getArg(2);
                            Field tvF = itemViewCls.getDeclaredField("c");
                            tvF.setAccessible(true);
                            Object tvObj = tvF.get(thiz);
                            if (tvObj instanceof android.widget.TextView && res != null) {
                                android.widget.TextView tv = (android.widget.TextView) tvObj;
                                if (tv.getVisibility() == 0 && tv.getText() != null
                                        && tv.getText().toString().equals(res.getString(noWechatDataResId))) {
                                    tv.setVisibility(8);
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        return r;
                    });
            xlog(Log.INFO, "[huawei-size] appDataSize preload + UI label hooks installed", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-size] UI label hooks failed", t);
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean HUAWEI_AP_BUSY = new java.util.concurrent.atomic.AtomicBoolean(false);

    private void installHuaweiHotspotHooks(ClassLoader loader) {
        try {
            final Class<?> cCls = Class.forName("o9.c", false, loader);
            final Method typeM = cCls.getMethod("getType");
            final Method vM = cCls.getDeclaredMethod("v", String.class, String.class);
            vM.setAccessible(true);
            final Method tM = cCls.getDeclaredMethod("t");
            tM.setAccessible(true);

            java.lang.reflect.Field wrf = null;
            for (java.lang.reflect.Field f : cCls.getDeclaredFields()) {
                if (f.getType() == java.lang.ref.WeakReference.class) { wrf = f; break; }
            }
            final java.lang.reflect.Field wrField = wrf;
            if (wrField != null) wrField.setAccessible(true);

            final ClassLoader fLoader = loader;
            hook(cCls.getDeclaredMethod("run"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.hotspot.run")
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        int type = (Integer) typeM.invoke(self);
                        if (type == 1) {
                            huaweiOpenHotspotRoot(self, vM, tM, fLoader);
                            return null;
                        } else if (type == 2) {
                            huaweiCloseHotspotRoot(self, wrField, fLoader);
                            return null;
                        }
                        return chain.proceed();
                    });
            xlog(Log.INFO, "[huawei-ap] o9.c hotspot open/close hooked for root SoftAP", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-ap] failed to install hotspot hooks", t);
        }
    }

    private String huaweiHelperApkPrep() {
        String modApk = null;
        try {
            modApk = RootSoftApHelper.class.getProtectionDomain().getCodeSource().getLocation().getPath();
        } catch (Throwable ignored) {}
        if (modApk == null || !new File(modApk).exists()) {
            try {
                Context ctx = appContext;
                if (ctx != null) {
                    modApk = ctx.getPackageManager().getApplicationInfo("io.github.luoyangshovel.migratetome", 0).sourceDir;
                }
            } catch (Throwable ignored) {}
        }
        if (modApk == null || !new File(modApk).exists()) return null;
        String helperApk = "/data/local/tmp/mtm_root_writer.apk";
        return "cp " + shQuote(modApk) + " " + shQuote(helperApk) + ".new"
                + " 2>/dev/null && mv -f " + shQuote(helperApk) + ".new " + shQuote(helperApk)
                + " 2>/dev/null; chmod 644 " + shQuote(helperApk) + " 2>/dev/null; ";
    }

    private void huaweiOpenHotspotRoot(final Object self, final Method vM, final Method tM, ClassLoader loader) {
        if (!HUAWEI_AP_BUSY.compareAndSet(false, true)) {
            logStatic(Log.INFO, "[huawei-ap] open already in progress, skip duplicate", null);
            return;
        }
        try {
            Class<?> haCls = Class.forName("h9.a", false, loader);
            Object ha = haCls.getMethod("f").invoke(null);
            String ssid = (String) haCls.getMethod("m").invoke(ha);
            String pwd = (String) haCls.getMethod("t").invoke(ha);
            if (ssid == null || ssid.isEmpty() || pwd == null || pwd.length() < 8) {
                logStatic(Log.WARN, "[huawei-ap] h9.a ssid/pwd missing ssid=" + ssid + " pwdLen=" + (pwd == null ? -1 : pwd.length()), null);
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    try { tM.invoke(self); } catch (Throwable ignored) {}
                });
                return;
            }
            try { haCls.getMethod("d0", boolean.class).invoke(ha, true); } catch (Throwable ignored) {}

            String prep = huaweiHelperApkPrep();
            if (prep == null) {
                logStatic(Log.WARN, "[huawei-ap] helper apk path unavailable", null);
                return;
            }
            String logPath = "/data/local/tmp/mtm_softap_run.log";
            String daemonCmd = prep
                    + "rm -f " + shQuote(logPath) + "; "
                    + "setsid app_process -Djava.class.path=/data/local/tmp/mtm_root_writer.apk /system/bin "
                    + "io.github.luoyangshovel.migratetome.RootSoftApHelper daemon "
                    + shQuote(ssid) + " " + shQuote(pwd)
                    + " > " + shQuote(logPath) + " 2>&1 < /dev/null &";
            suExecOneShot(daemonCmd, 15000L);

            String okLine = null;
            boolean failed = false;
            long deadline = System.currentTimeMillis() + 25000L;
            String tailLog = "";
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                SuResult r = suExec("cat " + shQuote(logPath) + " 2>/dev/null", 4000L);
                String out = r.out == null ? "" : r.out;
                tailLog = out;
                if (out.contains("MTM_AP_READY")) { okLine = out; break; }
                if (out.contains("MTM_AP_FAIL")) { failed = true; break; }
            }
            if (okLine != null) {
                logStatic(Log.INFO, "[huawei-ap] root SoftAP ready for new-phone role: " + tailLog.trim().replace('\n', ' '), null);
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    try { vM.invoke(self, ssid, pwd); } catch (Throwable t) {
                        logStatic(Log.WARN, "[huawei-ap] invoke v(ssid,pwd) failed: " + t, null);
                    }
                });
            } else {
                logStatic(Log.WARN, "[huawei-ap] root SoftAP failed failed=" + failed + " log=" + tailLog.trim(), null);
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    try { tM.invoke(self); } catch (Throwable ignored) {}
                });
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[huawei-ap] open hotspot exception: " + t, t);
        } finally {
            HUAWEI_AP_BUSY.set(false);
        }
    }

    private void huaweiCloseHotspotRoot(final Object self, java.lang.reflect.Field wrField, ClassLoader loader) {
        try {
            String prep = huaweiHelperApkPrep();
            if (prep != null) {
                String stopCmd = prep + "app_process -Djava.class.path=/data/local/tmp/mtm_root_writer.apk /system/bin "
                        + "io.github.luoyangshovel.migratetome.RootSoftApHelper stop";
                SuResult sr = suExec(stopCmd, 25000L);
                logStatic(Log.INFO, "[huawei-ap] root SoftAP closed: " + (sr.out == null ? "" : sr.out.trim()), null);
            }
            try {
                Class<?> m9a = Class.forName("m9.a", false, loader);
                m9a.getMethod("c", Context.class, boolean.class).invoke(null, appContext, false);
            } catch (Throwable ignored) {}
            try {
                Class<?> p9j = Class.forName("p9.j", false, loader);
                Object inst = p9j.getMethod("x").invoke(null);
                p9j.getMethod("t0", boolean.class).invoke(inst, false);
            } catch (Throwable ignored) {}
            Object wrObj = wrField != null ? wrField.get(self) : null;
            if (wrObj instanceof java.lang.ref.WeakReference) {
                Object h = ((java.lang.ref.WeakReference<?>) wrObj).get();
                if (h instanceof android.os.Handler) {
                    ((android.os.Handler) h).sendEmptyMessage(1105);
                }
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[huawei-ap] close hotspot exception: " + t, null);
        }
    }

    // Peer hook detection for old-device app data policy.
    // State values: 0 = inactive / new-device mode (keep data option open),
    //               1 = old-device session and peer new phone is hooked by MigrateToMe (open),
    //               2 = old-device session and peer is NOT hooked (restrict to trust-list data).
    private static final String HUAWEI_MTM_HOOK_KEY = "mtmAppDataHook";
    private static volatile int sHuaweiPeerStateMem = -1;
    private static volatile long sHuaweiPeerStateFileReadAt = 0L;
    private static volatile int sHuaweiPeerStateFileCache = 0;
    private static volatile Method sHuaweiR0Method = null;

    private File huaweiPeerStateFile() {
        try {
            if (appContext != null && appContext.getFilesDir() != null) {
                return new File(appContext.getFilesDir(), "mtm_peer_state");
            }
        } catch (Throwable ignored) {}
        return new File("/data/data/" + HUAWEI_PKG + "/files/mtm_peer_state");
    }

    private void writeHuaweiPeerState(int state) {
        sHuaweiPeerStateMem = state;
        try {
            File f = huaweiPeerStateFile();
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            File tmp = new File(f.getPath() + ".tmp");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp);
            try {
                fos.write(String.valueOf(state).getBytes("UTF-8"));
            } finally {
                fos.close();
            }
            tmp.renameTo(f);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[huawei-peer] write peer state failed: " + t, null);
        }
    }

    private int readHuaweiPeerState() {
        if (HUAWEI_PKG.equals(getCurrentProcessNameSafe()) && sHuaweiPeerStateMem >= 0) {
            return sHuaweiPeerStateMem;
        }
        long now = System.currentTimeMillis();
        if (now - sHuaweiPeerStateFileReadAt < 800L) return sHuaweiPeerStateFileCache;
        sHuaweiPeerStateFileReadAt = now;
        int val = sHuaweiPeerStateFileCache;
        try {
            File f = huaweiPeerStateFile();
            if (f.exists()) {
                byte[] buf = new byte[16];
                java.io.FileInputStream fis = new java.io.FileInputStream(f);
                int n;
                try { n = fis.read(buf); } finally { fis.close(); }
                if (n > 0) {
                    char c = (char) buf[0];
                    if (c == '1') val = 1;
                    else if (c == '2') val = 2;
                    else val = 0;
                }
            }
        } catch (Throwable ignored) {}
        sHuaweiPeerStateFileCache = val;
        return val;
    }

    private static boolean shouldRestrictAppDataForUnhookedPeer() {
        try {
            MainModule self = sInstanceForPeerState;
            return self != null && self.readHuaweiPeerState() == 2;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static volatile MainModule sInstanceForPeerState;

    private boolean isHuaweiTrustListApp(String pkg) {
        if (pkg == null || pkg.length() == 0) return true;
        try {
            Method m = sHuaweiR0Method;
            if (m == null) {
                ClassLoader cl = sTargetLoader;
                Class<?> aCls = Class.forName("com.huawei.android.backup.service.utils.a", false, cl);
                m = aCls.getDeclaredMethod("r0", Context.class, String.class);
                m.setAccessible(true);
                sHuaweiR0Method = m;
            }
            Context ctx = appContext;
            if (ctx == null) return true;
            Object r = m.invoke(null, ctx, pkg);
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            logStatic(Log.WARN, "[huawei-peer] r0 trust-list check failed for " + pkg + ": " + t, null);
            return true;
        }
    }

    private void installHuaweiPeerHookStateHooks(ClassLoader loader) {
        sInstanceForPeerState = this;
        try {
            // 1. Advertise our hook marker in outgoing capacity JSON (10004 from old, 20001 from new).
            Class<?> capCls = Class.forName("n6.b", false, loader);
            hook(capCls.getDeclaredMethod("L0"))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.peer.packCapacity")
                    .intercept(chain -> {
                        Object res = chain.proceed();
                        try {
                            if (res instanceof String) {
                                org.json.JSONObject o = new org.json.JSONObject((String) res);
                                o.put(HUAWEI_MTM_HOOK_KEY, true);
                                return o.toString();
                            }
                        } catch (Throwable t) {
                            logStatic(Log.WARN, "[huawei-peer] pack marker failed: " + t, null);
                        }
                        return res;
                    });

            // 2. Old phone receives new phone capacity: record whether peer is hooked by MigrateToMe.
            Class<?> oldProtCls = Class.forName("com.huawei.android.clone.cloneprotocol.protocol.CloneProtOldPhone", false, loader);
            hook(oldProtCls.getDeclaredMethod("procCapacityInfo", String.class, boolean.class, boolean.class, String.class, boolean.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.peer.recvNewCap")
                    .intercept(chain -> {
                        Object arg0 = chain.getArg(0);
                        try {
                            boolean peerHooked = false;
                            if (arg0 instanceof String) {
                                peerHooked = new org.json.JSONObject((String) arg0).optBoolean(HUAWEI_MTM_HOOK_KEY, false);
                            }
                            writeHuaweiPeerState(peerHooked ? 1 : 2);
                            logStatic(Log.INFO, "[huawei-peer] old phone received new phone capacity, peer mtmHooked=" + peerHooked, null);
                        } catch (Throwable t) {
                            writeHuaweiPeerState(2);
                            logStatic(Log.WARN, "[huawei-peer] parse peer capacity failed, fallback unhooked: " + t, null);
                        }
                        return chain.proceed();
                    });

            // 3. Role entry screens: reset state so previous sessions do not leak.
            Class<?> showQrCls = Class.forName("com.huawei.android.clone.activity.receiver.ShowQRCodeActivity", false, loader);
            hook(showQrCls.getDeclaredMethod("onCreate", android.os.Bundle.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.peer.newRoleReset")
                    .intercept(chain -> {
                        writeHuaweiPeerState(0);
                        return chain.proceed();
                    });

            Class<?> scanQrCls = Class.forName("com.huawei.android.clone.activity.sender.ScanQrCodeActivity", false, loader);
            hook(scanQrCls.getDeclaredMethod("onCreate", android.os.Bundle.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.peer.oldRoleScanEnter")
                    .intercept(chain -> {
                        writeHuaweiPeerState(2);
                        return chain.proceed();
                    });

            xlog(Log.INFO, "[huawei-peer] peer hook detection + old-phone trust-list data gate hooks installed", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-peer] failed to install peer hook state hooks", t);
        }
    }

    private void installHuaweiDfsNoopHooks(ClassLoader loader) {
        // AiDfsUtil (p9.a) references Huawei-only WifiP2pManagerCommonEx and IWifiActionListener.
        // l3.c0.l() is just SDK>30 (true on Android 16), so p9.a.b runs during transfer completion
        // ("receive all file trans finish") and crashes main thread with NoClassDefFoundError.
        try {
            Class<?> aiDfsCls = Class.forName("p9.a", false, loader);
            hook(aiDfsCls.getDeclaredMethod("b", Context.class, int.class, int.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.dfs.report_noop")
                    .intercept(chain -> null);
            hook(aiDfsCls.getDeclaredMethod("c", Context.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("mtm:huawei.dfs.request_noop")
                    .intercept(chain -> null);
            xlog(Log.INFO, "[huawei-dfs] AiDfsUtil b/c no-op hooks installed (avoid WifiP2pManagerCommonEx)", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-dfs] failed to install AiDfsUtil no-op hooks", t);
        }
    }

    /** Skips restoring "系统设置" group (type 508) sub-items on the receiver and reports native restore failure. */
    private void installHuaweiSystemSettingSkipHooks(final ClassLoader loader) {
        final java.util.Set<String> settingKeys = new java.util.HashSet<>(java.util.Arrays.asList(
                "other", "alarm", "bookmark", "calendar", "notepad", "Memo", "weather", "HWlanucher", "harassment",
                "smartcare", "phoneManager", "soundrecorder", "camera", "fmradio", "systemUI", "baiduInput",
                "callRecorder", "HwIdOobe", "sns", "wallpaper", "setting", "clock", "smsSetting", "parentcontrol",
                "gallerySettting", "vdriver", "calendarSetting", "hwKeyChain", "hidisk", "smartSuggestion",
                "HiAIDecision", "email", "dataManagementServices", "desktopMyFile", "desktopSystemUI",
                "huaweiBrowser", "motionService", "Celia Suggestions", "HuaweiHiAi", "DigitalBalance",
                "CeliaKeyboard", "NumberIdentity", "EmergencyInfo", "CallSetting", "ContactsSettings",
                "ScanBusinessCard", "filemanager", "HwResolver", "AISearch", "NavigationDock", "MeeTime", "iAware",
                "HiNote", "HwSettingOobe", "phoneservice", "remoteController", "magazineUnlock", "hwIReader", "hwouc",
                "smartshot", "hiVoice", "screenRecorder", "smartSwipe", "hwDzRead", "HAware", "switcher", "Form",
                "AiLens", "ScreenReader", "screenshot", "SuperDevice", "Tips", "Tipsove", "PrivacyCenter", "Wallet",
                "PetalClip", "HuaweiVideo", "CallManager", "HiCreate", "ElderCare", "AudioManager", "ScamDetector",
                "HuaweiHealth", "HuaWeiCloud", "HuaweiMusic"
        ));
        int dynamicCount = 0;
        try {
            Class<?> zg = Class.forName("z6.g", false, loader);
            Object inst = zg.getMethod("q").invoke(null);
            if (inst != null) {
                Object mapObj = inst.getClass().getMethod("E").invoke(inst);
                if (mapObj instanceof java.util.Map) {
                    java.util.Map<?, ?> m = (java.util.Map<?, ?>) mapObj;
                    java.util.Set<String> dyn = new java.util.HashSet<>();
                    for (java.util.Map.Entry<?, ?> e : m.entrySet()) {
                        if (e.getKey() instanceof String) {
                            Object v = e.getValue();
                            if (v instanceof Integer[] && ((Integer[]) v).length >= 3
                                    && ((Integer[]) v)[2] != null && ((Integer[]) v)[2] == 508) {
                                dyn.add((String) e.getKey());
                            }
                        }
                    }
                    if (dyn.size() >= 20) {
                        settingKeys.addAll(dyn);
                        dynamicCount = dyn.size();
                    }
                }
            }
        } catch (Throwable t) {
            logStatic(Log.WARN, "[huawei-setting] z6.g 508 map read failed, using static keys: " + t, null);
        }
        try {
            Class<?> boCls = Class.forName("com.huawei.android.backup.service.logic.BackupObject", false, loader);
            Class<?> storeCls = Class.forName("s3.c", false, loader);
            final Method sendMsgM = boCls.getMethod("sendMsg", int.class, int.class, int.class,
                    android.os.Handler.Callback.class, Object.class);
            int hooked = 0;
            // Hook openAndRestore on BackupObject and any subclass that overrides it (except app-install k4.*).
            java.util.List<Class<?>> targets = new ArrayList<>();
            targets.add(boCls);
            for (String sub : new String[]{"k4.f", "k4.h", "k4.i"}) {
                try { targets.add(Class.forName(sub, false, loader)); } catch (Throwable ignored) { }
            }
            // Only non-app classes need hooking; settings items inherit BackupObject.openAndRestore directly.
            for (Class<?> cls : targets) {
                if (cls != boCls) continue;
                for (Method m : cls.getDeclaredMethods()) {
                    if ("openAndRestore".equals(m.getName()) && m.getParameterTypes().length == 5) {
                        hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .setId("mtm:huawei.setting.skip.fail")
                                .intercept(chain -> {
                                    Object arg4 = chain.getArg(4);
                                    String mod = arg4 instanceof String ? (String) arg4 : null;
                                    if (mod != null && settingKeys.contains(mod)) {
                                        logStatic(Log.INFO, "[huawei-setting] skip setting restore " + mod
                                                + " -> native fail msg(5) and return 5", null);
                                        try {
                                            sendMsgM.invoke(chain.getThisObject(), 5, 0, 0,
                                                    chain.getArg(2), chain.getArg(3));
                                        } catch (Throwable t) {
                                            logStatic(Log.WARN, "[huawei-setting] sendMsg(5) failed for " + mod + ": " + t, null);
                                        }
                                        return 5;
                                    }
                                    return chain.proceed();
                                });
                        hooked++;
                    }
                }
            }
            // k4.f (app modules) overrides openAndRestore; some setting apps use k4.f too. Intercept them via
            // onCloneRestorePro only when module key is a setting key so settings never restore data.
            for (String sub : new String[]{"k4.f", "k4.h", "k4.i"}) {
                try {
                    Class<?> fc = Class.forName(sub, false, loader);
                    for (Method m : fc.getDeclaredMethods()) {
                        if ("openAndRestore".equals(m.getName()) && m.getParameterTypes().length == 5) {
                            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                    .setId("mtm:huawei.setting.skip.fail." + sub)
                                    .intercept(chain -> {
                                        Object arg4 = chain.getArg(4);
                                        String mod = arg4 instanceof String ? (String) arg4 : null;
                                        if (mod != null && settingKeys.contains(mod)) {
                                            logStatic(Log.INFO, "[huawei-setting] skip setting app restore " + mod + " -> fail", null);
                                            try {
                                                sendMsgM.invoke(chain.getThisObject(), 5, 0, 0,
                                                        chain.getArg(2), chain.getArg(3));
                                            } catch (Throwable t) { }
                                            return 5;
                                        }
                                        return chain.proceed();
                                    });
                            hooked++;
                        }
                    }
                } catch (Throwable ignored) { }
            }
            logStatic(Log.INFO, "[huawei-setting] system-setting skip-fail hook installed (openAndRestore="
                    + hooked + ", dynamic508=" + dynamicCount + ", totalKeys=" + settingKeys.size() + ")", null);
        } catch (Throwable t) {
            xlog(Log.WARN, "[huawei-setting] failed to install system-setting skip-fail hook", t);
        }
    }

    private void installHuaweiCompatHooks(ClassLoader loader) {
        installHuaweiPmsStubDex(loader);
        installHuaweiPmsHooks(loader);
        installHuaweiDfsNoopHooks(loader);
        installHuaweiSystemSettingSkipHooks(loader);
        installHuaweiPeerHookStateHooks(loader);
        installHuaweiAppPolicyHooks(loader);
        installHuaweiAppDataSizeHooks(loader);
        installHuaweiInstallAndSystemHooks(loader);
        installHuaweiSmsHooks(loader);
        installHuaweiUsbDisableHooks(loader);
        installHuaweiHotspotHooks(loader);

        if (!huaweiRootPrepareDone) {
            huaweiRootPrepareDone = true;
            Thread t = new Thread(() -> {
                try {
                    suExecOneShot("appops set " + HUAWEI_PKG + " GET_USAGE_STATS allow; "
                            + "appops set " + HUAWEI_PKG + " WRITE_SMS allow; "
                            + "appops set " + HUAWEI_PKG + " MANAGE_EXTERNAL_STORAGE allow", 30000L);
                } catch (Throwable ignored) {
                }
            }, "mtm-huawei-prepare");
            t.setDaemon(true);
            t.start();
        }
        xlog(Log.INFO, "[huawei] compat hooks installed for process=" + getCurrentProcessNameSafe(), null);
    }

    private static String getCurrentProcessNameSafe() {
        try {
            String pn = Application.getProcessName();
            return pn != null ? pn : "?";
        } catch (Throwable t) {
            return "?";
        }
    }

}
