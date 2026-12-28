package io.github.luoyangshovel.migratetome;

import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;

/**
 * Standalone entry point executed via root app_process to insert SMS / CallLog batches into the
 * telephony providers without requiring EasyShare to become the default SMS/call-log app. Runs in
 * uid 0 and talks to the provider via IActivityManager.getContentProviderExternal +
 * IContentProvider.applyBatch (the same transport the system `content` CLI uses).
 */
public class RootSmsWriter {

    public static void main(String[] args) {
        try {
            Class<?> attrCls = Class.forName("android.content.AttributionSource");
            Constructor<?> attrCtor = attrCls.getConstructor(int.class, String.class, String.class);
            Object attr = attrCtor.newInstance(0, "android", null);

            Class<?> amCls = Class.forName("android.app.ActivityManager");
            Object am = amCls.getMethod("getService").invoke(null);
            Class<?> iamCls = Class.forName("android.app.IActivityManager");
            Method getExt = iamCls.getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class);
            Class<?> holderCls = Class.forName("android.app.ContentProviderHolder");
            Field providerField = holderCls.getField("provider");
            Class<?> icpCls = Class.forName("android.content.IContentProvider");

            if (args != null && args.length >= 1 && "selftest".equals(args[0])) {
                selftestProvider(icpCls, providerField, getExt, am, attr, "sms", Uri.parse("content://sms"),
                        "address", "10097");
                selftestProvider(icpCls, providerField, getExt, am, attr, "call_log", Uri.parse("content://call_log/calls"),
                        "number", "10098");
                System.exit(0);
            }

            if (args == null || args.length < 2) {
                System.out.println("MTM_SMS_ERR=bad_args");
                System.exit(2);
                return;
            }
            byte[] data = Files.readAllBytes(new File(args[0]).toPath());
            Parcel p = Parcel.obtain();
            ArrayList<ContentProviderOperation> ops;
            try {
                p.unmarshall(data, 0, data.length);
                p.setDataPosition(0);
                ops = p.createTypedArrayList(ContentProviderOperation.CREATOR);
            } finally {
                p.recycle();
            }
            String authority = args[1];
            IBinder token = new Binder();
            Object holder = getExt.invoke(am, authority, 0, token, "mtm-root-batch");
            if (holder == null) throw new IllegalStateException("ContentProviderHolder is null");
            Object provider = providerField.get(holder);
            Method applyBatch = icpCls.getMethod("applyBatch", attrCls, String.class, ArrayList.class);

            boolean verbose = args.length >= 3 && "verbose".equals(args[2]);
            boolean[] okOut = verbose ? new boolean[ops == null ? 0 : ops.size()] : null;
            int applied = applyOps(provider, applyBatch, attr, authority, ops, okOut);
            int total = ops == null ? 0 : ops.size();
            if (verbose) {
                StringBuilder sb = new StringBuilder("MTM_SMS_OK=");
                boolean first = true;
                for (int i = 0; i < okOut.length; i++) {
                    if (okOut[i]) {
                        if (!first) sb.append(',');
                        sb.append(i);
                        first = false;
                    }
                }
                System.out.println(sb.toString());
            }
            System.out.println("MTM_SMS_RESULT=" + applied + "/" + total);
            System.exit(0);
        } catch (Throwable t) {
            System.out.println("MTM_SMS_ERR=" + t);
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void selftestProvider(Class<?> icpCls, Field providerField, Method getExt, Object am, Object attr,
                                         String authority, Uri uri, String keyCol, String val) throws Exception {
        IBinder token = new Binder();
        Object holder = getExt.invoke(am, authority, 0, token, "mtm-selftest");
        Object provider = providerField.get(holder);
        Method applyBatch = icpCls.getMethod("applyBatch", Class.forName("android.content.AttributionSource"), String.class, ArrayList.class);
        ArrayList<ContentProviderOperation> list = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ContentValues v = new ContentValues();
            v.put("date", System.currentTimeMillis() + i);
            if ("sms".equals(authority)) {
                v.put("address", val);
                v.put("read", 1);
                v.put("seen", 1);
                v.put("type", 1);
                v.put("body", "test_" + val + "_" + i);
            } else {
                v.put("number", val);
                v.put("type", 1);
                v.put("duration", 10);
            }
            list.add(ContentProviderOperation.newInsert(uri).withValues(v).withYieldAllowed(true).build());
        }
        int applied = applyOps(provider, applyBatch, attr, authority, list);
        System.out.println("MTM_SELFTEST_" + authority.toUpperCase() + "_INSERT=" + applied + "/3");
        Method delM = icpCls.getMethod("delete", String.class, Uri.class, String.class, String[].class);
        int del = (Integer) delM.invoke(provider, "android", uri, keyCol + "=?", new String[]{val});
        System.out.println("MTM_SELFTEST_" + authority.toUpperCase() + "_DELETE=" + del);
    }

    private static int applyOps(Object provider, Method applyBatch, Object attr, String authority, ArrayList<ContentProviderOperation> ops) {
        return applyOps(provider, applyBatch, attr, authority, ops, null);
    }

    private static int applyOps(Object provider, Method applyBatch, Object attr, String authority, ArrayList<ContentProviderOperation> ops, boolean[] okOut) {
        if (ops == null || ops.isEmpty()) return 0;
        int applied = 0;
        boolean loggedFirstError = false;
        for (int i = 0; i < ops.size(); i += 150) {
            ArrayList<ContentProviderOperation> chunk = new ArrayList<>(ops.subList(i, Math.min(ops.size(), i + 150)));
            try {
                ContentProviderResult[] r = (ContentProviderResult[]) applyBatch.invoke(provider, attr, authority, chunk);
                if (r != null) {
                    applied += r.length;
                    if (okOut != null) {
                        for (int j = 0; j < r.length && i + j < okOut.length; j++) {
                            if (r[j] != null && r[j].uri != null) okOut[i + j] = true;
                        }
                    }
                }
            } catch (Throwable chunkErr) {
                if (!loggedFirstError) {
                    loggedFirstError = true;
                    System.out.println("MTM_SMS_WARN=chunk failed: " + unwrap(chunkErr));
                }
                for (int j = 0; j < chunk.size(); j++) {
                    try {
                        ArrayList<ContentProviderOperation> one = new ArrayList<>(1);
                        one.add(chunk.get(j));
                        ContentProviderResult[] sr = (ContentProviderResult[]) applyBatch.invoke(provider, attr, authority, one);
                        applied++;
                        if (okOut != null && i + j < okOut.length) okOut[i + j] = sr != null && sr.length > 0 && (sr[0] == null || sr[0].uri != null);
                    } catch (Throwable singleErr) {
                        if (!loggedFirstError) {
                            loggedFirstError = true;
                            System.out.println("MTM_SMS_WARN=op failed: " + unwrap(singleErr));
                        }
                    }
                }
            }
        }
        return applied;
    }

    private static String unwrap(Throwable t) {
        Throwable cur = t;
        int n = 0;
        while (cur.getCause() != null && n < 6) {
            cur = cur.getCause();
            n++;
        }
        String s = cur.toString();
        return s.length() > 300 ? s.substring(0, 300) : s;
    }
}
