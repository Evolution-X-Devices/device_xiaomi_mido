/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.appopt;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

import androidx.preference.PreferenceManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class AppOptimizationUtils {

    private static final String TAG = "AppOptimization";

    // ODEX precompile: ahead-of-time compile everything, ignoring usage profiles
    public static final String FILTER_FULL = "speed";
    // What background dexopt uses: compile the hot code from usage profiles
    public static final String FILTER_DEFAULT = "speed-profile";

    public static final int STATUS_UNKNOWN = 0;
    public static final int STATUS_NOT_OPTIMIZED = 1;
    public static final int STATUS_OPTIMIZED = 2;
    public static final int STATUS_PRECOMPILED = 3;
    // Not compiled because the user chose to leave it (GMS switch off)
    public static final int STATUS_LEFT_AS_IS = 4;

    private static final String PREF_FULL_PACKAGES = "app_opt_full_packages";
    private static final String PREF_LAST_BUILD = "app_opt_last_build";
    private static final String PREF_LAST_RUN = "app_opt_last_run";
    // Persisted by the switch in app_optimization_settings.xml
    public static final String PREF_COMPILE_GMS = "app_opt_compile_gms";

    // Shared with other apps and huge, so ART leaves it uncompiled without a
    // profile and a full compile costs hundreds of MB and many minutes
    public static final String GMS_PACKAGE = "com.google.android.gms";

    // Handled by the xiaomiparts_appopt init service, which runs as shell because
    // ART only takes compile requests from root or shell
    private static final String PROP = "sys.xiaomiparts.appopt";
    private static final String PROP_REQUEST = PROP + ".request";
    private static final String PROP_SVC = "init.svc.xiaomiparts_appopt";
    private static final long COMPILE_TIMEOUT_MS = 2 * 60 * 1000;
    // A full speed compile of a large app (GMS, Chrome) takes several minutes on msm8953
    private static final long COMPILE_FULL_TIMEOUT_MS = 15 * 60 * 1000;

    private static final ExecutorService sExecutor = Executors.newSingleThreadExecutor();
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());

    private static volatile boolean sOptimizingAll;
    private static volatile int sProgress;
    private static volatile int sTotal;
    private static ProgressListener sListener;

    public interface ProgressListener {
        void onProgress(int done, int total);
        void onFinished();
    }

    private AppOptimizationUtils() {}

    public static boolean isOptimizingAll() {
        return sOptimizingAll;
    }

    public static int getProgress() {
        return sProgress;
    }

    public static int getTotal() {
        return sTotal;
    }

    public static long getLastRun(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        if (!Build.FINGERPRINT.equals(prefs.getString(PREF_LAST_BUILD, null))) {
            return 0;
        }
        return prefs.getLong(PREF_LAST_RUN, 0);
    }

    public static boolean shouldCompileGms(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(PREF_COMPILE_GMS, false);
    }

    /**
     * Whether Start optimization leaves this app as ART compiled it: GMS,
     * unless the user turned on compiling it or picked ODEX precompile for it.
     */
    public static boolean isLeftAsIs(Context context, String packageName) {
        return GMS_PACKAGE.equals(packageName)
                && !shouldCompileGms(context)
                && !isFullyOptimized(context, packageName);
    }

    /**
     * Turning GMS compiling off puts GMS back on what ART picks by itself,
     * dropping the large speed odex. Turning it on takes effect on the next
     * Start optimization, since a full compile takes many minutes.
     */
    public static void onCompileGmsChanged(Context context, boolean compile) {
        if (compile || isFullyOptimized(context, GMS_PACKAGE)) {
            return;
        }
        sExecutor.execute(() -> {
            compile(GMS_PACKAGE, FILTER_DEFAULT, true);
            notifyFinished();
        });
    }

    public static void setProgressListener(ProgressListener listener) {
        sListener = listener;
    }

    public static Set<String> getFullPackages(Context context) {
        return new HashSet<>(PreferenceManager.getDefaultSharedPreferences(context)
                .getStringSet(PREF_FULL_PACKAGES, new HashSet<>()));
    }

    public static boolean isFullyOptimized(Context context, String packageName) {
        return getFullPackages(context).contains(packageName);
    }

    public static void setFullyOptimized(Context context, String packageName, boolean full) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        Set<String> packages = getFullPackages(context);
        if (full) {
            packages.add(packageName);
        } else {
            packages.remove(packageName);
        }
        prefs.edit().putStringSet(PREF_FULL_PACKAGES, packages).apply();

        sExecutor.execute(() -> {
            compile(packageName, full ? FILTER_FULL : FILTER_DEFAULT, true);
            notifyFinished();
        });
    }

    /**
     * Every enabled app on the device that ART can compile: user apps and
     * system apps, with or without a launcher icon.
     */
    public static List<ApplicationInfo> getOptimizableApps(PackageManager pm) {
        final List<ApplicationInfo> apps = new ArrayList<>();
        for (ApplicationInfo info : pm.getInstalledApplications(PackageManager.MATCH_ALL)) {
            if (!info.enabled || (info.flags & ApplicationInfo.FLAG_HAS_CODE) == 0) {
                continue;
            }
            // APEX modules and the core android package cannot be compiled
            if ("android".equals(info.packageName)
                    || info.sourceDir == null
                    || info.sourceDir.startsWith("/apex")
                    || info.sourceDir.contains("/apex/")) {
                continue;
            }
            apps.add(info);
        }
        return apps;
    }

    public static boolean isSystemApp(ApplicationInfo info) {
        return (info.flags & (ApplicationInfo.FLAG_SYSTEM
                | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
    }

    public static void optimizeAll(Context context) {
        if (sOptimizingAll) {
            return;
        }
        final Context appContext = context.getApplicationContext();
        final Set<String> full = getFullPackages(appContext);
        final boolean compileGms = shouldCompileGms(appContext);
        final List<ApplicationInfo> packages = getOptimizableApps(appContext.getPackageManager());

        sOptimizingAll = true;
        sProgress = 0;
        sTotal = packages.size();
        sExecutor.execute(() -> {
            for (ApplicationInfo info : packages) {
                final String packageName = info.packageName;
                if (full.contains(packageName)) {
                    // Keep precompiled apps on their filter
                    compile(packageName, FILTER_FULL, false);
                } else {
                    compile(packageName, FILTER_DEFAULT, false);
                    // ART turns speed-profile into verify (or quicken for shared
                    // packages) when the app has no usable profile yet, which is
                    // the case for most system apps and anything rarely opened,
                    // so nothing gets compiled. Compile those ahead of time.
                    if ((compileGms || !GMS_PACKAGE.equals(packageName))
                            && getStatus(info) == STATUS_NOT_OPTIMIZED) {
                        compile(packageName, FILTER_FULL, false);
                    }
                }
                sProgress++;
                sMainHandler.post(() -> {
                    if (sListener != null) sListener.onProgress(sProgress, sTotal);
                });
            }
            PreferenceManager.getDefaultSharedPreferences(appContext).edit()
                    .putString(PREF_LAST_BUILD, Build.FINGERPRINT)
                    .putLong(PREF_LAST_RUN, System.currentTimeMillis()).apply();
            sOptimizingAll = false;
            notifyFinished();
        });
    }

    private static void notifyFinished() {
        sMainHandler.post(() -> {
            if (sListener != null) sListener.onFinished();
        });
    }

    // Runs on sExecutor only, so requests never overlap
    private static boolean compile(String packageName, String filter, boolean force) {
        // Wait for the previous oneshot service instance to be fully reaped by
        // init, otherwise init sees the service as still running and silently
        // drops the next start, which makes us spin until the timeout.
        // If the previous request timed out, its compile may still be running,
        // so allow as long as a full compile takes.
        long reapDeadline = SystemClock.elapsedRealtime() + COMPILE_FULL_TIMEOUT_MS;
        while (SystemClock.elapsedRealtime() < reapDeadline) {
            String svcState = SystemProperties.get(PROP_SVC, "stopped");
            if ("stopped".equals(svcState) || svcState.isEmpty()) {
                break;
            }
            SystemClock.sleep(50);
        }

        // Clear the request property first so the poll loop below cannot
        // read a stale "done"/"failed" from the previous compile.
        SystemProperties.set(PROP_REQUEST, "idle");
        SystemProperties.set(PROP + ".pkg", packageName);
        SystemProperties.set(PROP + ".filter", filter);
        SystemProperties.set(PROP + ".force", force ? "1" : "0");

        // Brief pause to let the property service propagate "idle" before
        // the edge transition to "start" that triggers the init service.
        SystemClock.sleep(50);

        SystemProperties.set(PROP_REQUEST, "start");

        final long deadline = SystemClock.elapsedRealtime()
                + (FILTER_FULL.equals(filter) ? COMPILE_FULL_TIMEOUT_MS : COMPILE_TIMEOUT_MS);
        while (SystemClock.elapsedRealtime() < deadline) {
            String result = SystemProperties.get(PROP_REQUEST);
            if ("done".equals(result)) {
                return true;
            }
            if ("failed".equals(result)) {
                Log.w(TAG, "Compiling " + packageName + " with " + filter + " failed");
                return false;
            }
            SystemClock.sleep(100);
        }

        Log.e(TAG, "Timed out compiling " + packageName);
        SystemProperties.set(PROP_REQUEST, "failed");
        return false;
    }

    /**
     * Reads the compiler filter of the app's primary dex code, the same way
     * ART reports it in dumpsys package dexopt.
     */
    public static int getStatus(ApplicationInfo info) {
        String abi = info.primaryCpuAbi != null ? info.primaryCpuAbi : Build.SUPPORTED_ABIS[0];
        String filter;
        try {
            // Module-lib API, so not in the platform stubs Parts builds against
            Method method = Class.forName("dalvik.system.DexFile").getMethod(
                    "getDexFileOptimizationInfo", String.class, String.class);
            Object optInfo = method.invoke(null, info.sourceDir, instructionSet(abi));
            filter = (String) optInfo.getClass().getMethod("getStatus").invoke(optInfo);
        } catch (Exception e) {
            Log.d(TAG, "Unable to read the optimization status of " + info.packageName, e);
            return STATUS_UNKNOWN;
        }

        switch (filter) {
            case "speed":
            case "everything":
                return STATUS_PRECOMPILED;
            case "speed-profile":
                return STATUS_OPTIMIZED;
            case "verify":
            case "quicken":
            case "space":
            case "space-profile":
            case "extract":
            case "assume-verified":
            case "run-from-apk":
            case "run-from-apk-fallback":
                return STATUS_NOT_OPTIMIZED;
            default:
                return STATUS_UNKNOWN;
        }
    }

    private static String instructionSet(String abi) {
        if (abi.startsWith("arm64")) return "arm64";
        if (abi.startsWith("armeabi")) return "arm";
        if (abi.startsWith("x86_64")) return "x86_64";
        if (abi.startsWith("x86")) return "x86";
        return abi;
    }

    /**
     * App updates are compiled with the install filter, so restore ODEX
     * precompile for the apps that asked for it.
     */
    public static void registerUpdateReceiver(Context context) {
        IntentFilter filter = new IntentFilter(Intent.ACTION_PACKAGE_REPLACED);
        filter.addDataScheme("package");
        context.getApplicationContext().registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String packageName = intent.getData() != null
                        ? intent.getData().getSchemeSpecificPart() : null;
                if (packageName != null && isFullyOptimized(context, packageName)) {
                    sExecutor.execute(() -> compile(packageName, FILTER_FULL, true));
                }
            }
        }, filter, Context.RECEIVER_NOT_EXPORTED);
    }
}
