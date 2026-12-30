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
            Uri[] uriOut = verbose ? new Uri[ops == null ? 0 : ops.size()] : null;
            int applied = applyOps(provider, applyBatch, attr, authority, ops, okOut, uriOut);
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
                StringBuilder us = new StringBuilder("MTM_SMS_URIS=");
                for (int i = 0; i < uriOut.length; i++) {
                    if (i > 0) us.append('|');
                    if (uriOut[i] != null) us.append(uriOut[i].toString());
                }
                System.out.println(us.toString());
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
        return applyOps(provider, applyBatch, attr, authority, ops, null, null);
    }

    private static int applyOps(Object provider, Method applyBatch, Object attr, String authority, ArrayList<ContentProviderOperation> ops, boolean[] okOut, Uri[] uriOut) {
        if (ops == null || ops.isEmpty()) return 0;
        // Map each op object identity to its global index for result tracking.
        java.util.IdentityHashMap<ContentProviderOperation, Integer> indexMap = new java.util.IdentityHashMap<>();
        for (int i = 0; i < ops.size(); i++) indexMap.put(ops.get(i), i);
        boolean[] logged = new boolean[1];
        return applyRange(provider, applyBatch, attr, authority, ops, okOut, uriOut, indexMap, logged);
    }

    private static int applyRange(Object provider, Method applyBatch, Object attr, String authority,
                                  ArrayList<ContentProviderOperation> chunk, boolean[] okOut, Uri[] uriOut,
                                  java.util.IdentityHashMap<ContentProviderOperation, Integer> indexMap, boolean[] logged) {
        if (chunk.isEmpty()) return 0;
        try {
            ContentProviderResult[] r = (ContentProviderResult[]) applyBatch.invoke(provider, attr, authority, chunk);
            int applied = 0;
            if (r != null) {
                for (int j = 0; j < r.length && j < chunk.size(); j++) {
                    Uri u = (r[j] != null) ? r[j].uri : null;
                    Integer idx = indexMap.get(chunk.get(j));
                    if (u != null) applied++;
                    if (idx != null) {
                        if (okOut != null) okOut[idx] = u != null;
                        if (uriOut != null) uriOut[idx] = u;
                    }
                }
            }
            return applied;
        } catch (Throwable err) {
            if (chunk.size() == 1) {
                if (!logged[0]) {
                    logged[0] = true;
                    System.out.println("MTM_SMS_WARN=op failed: " + unwrap(err));
                    err.printStackTrace(System.out);
                }
                return 0;
            }
            if (!logged[0]) {
                logged[0] = true;
                System.out.println("MTM_SMS_WARN=chunk split due to: " + unwrap(err));
            }
            int mid = chunk.size() / 2;
            int left = applyRange(provider, applyBatch, attr, authority, new ArrayList<>(chunk.subList(0, mid)), okOut, uriOut, indexMap, logged);
            int right = applyRange(provider, applyBatch, attr, authority, new ArrayList<>(chunk.subList(mid, chunk.size())), okOut, uriOut, indexMap, logged);
            return left + right;
        }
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
