package com.km7k.keyguardfix;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {
    private static final String TAG = "KM7kKeyguardFix";
    private static final String TRAN_FP_IFACE =
            "vendor.mediatek.hardware.biometrics.fingerprint@2.1::ITranBiometricsFingerprint";
    private static final String BRIGHTNESS_PATH = "/sys/class/leds/lcd-backlight/brightness";
    private static final String HBM_BRIGHTNESS = "5119";
    private static final int TRAN_SEND_COMMAND = 11;
    private static final int UDFPS_X = 541;
    private static final int UDFPS_Y = 2179;
    private static final int UDFPS_R = 85;
    private static final int TYPE_UDFPS_OPTICAL = 3;

    private static final Object HBM_LOCK = new Object();
    private static boolean hbmActive = false;
    private static long lastStartMs = 0L;
    private static String savedBrightness = "1024";
    private static Handler mainHandler = null;
    private static Runnable autoRestoreTask = null;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("android".equals(lpparam.packageName)) {
            hookFrameworkUdfps(lpparam.classLoader);
            hookHidlSessionTran(lpparam.classLoader);
        } else if ("com.android.systemui".equals(lpparam.packageName)) {
            hookSystemUiKeyguard(lpparam.classLoader);
        }
    }

    private void hookFrameworkUdfps(ClassLoader cl) {
        try {
            Class<?> fpPropsClass = XposedHelpers.findClass(
                    "android.hardware.fingerprint.FingerprintSensorPropertiesInternal", cl);
            final Class<?> locClass = XposedHelpers.findClass(
                    "android.hardware.biometrics.SensorLocationInternal", cl);

            XposedBridge.hookAllConstructors(fpPropsClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        int sensorId = XposedHelpers.getIntField(self, "sensorId");
                        if (sensorId != 0) return;

                        XposedHelpers.setIntField(self, "sensorType", TYPE_UDFPS_OPTICAL);
                        try {
                            XposedHelpers.setBooleanField(self, "halControlsIllumination", false);
                        } catch (Throwable ignored) {}

                        Object loc = XposedHelpers.newInstance(locClass, "", UDFPS_X, UDFPS_Y, UDFPS_R);
                        XposedHelpers.setObjectField(self, "mSensorLocations", Collections.singletonList(loc));
                    } catch (Throwable t) {
                        Log.e(TAG, "UDFPS patch error: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook framework UDFPS: " + t);
        }
    }

    private void ensureHandler() {
        if (mainHandler == null) {
            Looper looper = Looper.getMainLooper();
            if (looper != null) {
                mainHandler = new Handler(looper);
            }
        }
    }

    private void restoreHbm(ClassLoader cl) {
        synchronized (HBM_LOCK) {
            if (mainHandler != null && autoRestoreTask != null) {
                mainHandler.removeCallbacks(autoRestoreTask);
                autoRestoreTask = null;
            }
            sendTranCmd(cl, 11, 0);
            sendTranCmd(cl, 10, 0);
            if (hbmActive) {
                writeFile(BRIGHTNESS_PATH, savedBrightness);
                hbmActive = false;
            }
        }
    }

    private void hookHidlSessionTran(final ClassLoader cl) {
        String[] candidates = new String[] {
                "com.android.server.biometrics.sensors.fingerprint.hidl.HidlToAidlSessionAdapter",
                "com.android.server.biometrics.sensors.fingerprint.aidl.HidlToAidlSessionAdapter"
        };
        Class<?> adapterCls = null;
        for (String name : candidates) {
            adapterCls = XposedHelpers.findClassIfExists(name, cl);
            if (adapterCls != null) break;
        }
        if (adapterCls == null) {
            Log.e(TAG, "HidlToAidlSessionAdapter not found");
            return;
        }

        XC_MethodHook startHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                synchronized (HBM_LOCK) {
                    long now = System.currentTimeMillis();
                    if (hbmActive && (now - lastStartMs) < 300L) {
                        return;
                    }
                    lastStartMs = now;
                    if (!hbmActive) {
                        String cur = readFile(BRIGHTNESS_PATH);
                        if (cur != null && !cur.isEmpty() && !HBM_BRIGHTNESS.equals(cur)) {
                            savedBrightness = cur;
                        }
                    }
                    writeFile(BRIGHTNESS_PATH, HBM_BRIGHTNESS);
                    hbmActive = true;
                    try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                    sendTranCmd(cl, 10, 1);
                    sendTranCmd(cl, 11, 1);

                    ensureHandler();
                    if (mainHandler != null) {
                        if (autoRestoreTask != null) {
                            mainHandler.removeCallbacks(autoRestoreTask);
                        }
                        autoRestoreTask = new Runnable() {
                            @Override
                            public void run() {
                                restoreHbm(cl);
                            }
                        };
                        mainHandler.postDelayed(autoRestoreTask, 1500L);
                    }
                }
            }
        };

        XC_MethodHook stopHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                restoreHbm(cl);
            }
        };

        try { XposedBridge.hookAllMethods(adapterCls, "onPointerDown", startHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(adapterCls, "onPointerDownWithContext", startHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(adapterCls, "onUiReady", startHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(adapterCls, "onPointerUp", stopHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(adapterCls, "onPointerUpWithContext", stopHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(adapterCls, "close", stopHook); } catch (Throwable ignored) {}
    }

    private String readFile(String path) {
        try (FileInputStream fis = new FileInputStream(path)) {
            byte[] buf = new byte[64];
            int n = fis.read(buf);
            if (n > 0) return new String(buf, 0, n, StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            Log.e(TAG, "readFile failed: " + t);
        }
        return null;
    }

    private void writeFile(String path, String val) {
        try (FileOutputStream fos = new FileOutputStream(path)) {
            fos.write(val.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            Log.e(TAG, "Wrote brightness=" + val);
        } catch (Throwable t) {
            Log.e(TAG, "writeFile(" + val + ") failed: " + t);
        }
    }

    private void sendTranCmd(ClassLoader cl, int cmd, int extras) {
        try {
            Class<?> hwBinderCls = XposedHelpers.findClass("android.os.HwBinder", cl);
            Class<?> hwParcelCls = XposedHelpers.findClass("android.os.HwParcel", cl);
            Object binder = XposedHelpers.callStaticMethod(
                    hwBinderCls, "getService", TRAN_FP_IFACE, "default");
            if (binder == null) {
                Log.e(TAG, "TranFP binder is null");
                return;
            }
            Object req = XposedHelpers.newInstance(hwParcelCls);
            Object reply = XposedHelpers.newInstance(hwParcelCls);
            try {
                XposedHelpers.callMethod(req, "writeInterfaceToken", TRAN_FP_IFACE);
                XposedHelpers.callMethod(req, "writeInt32", cmd);
                XposedHelpers.callMethod(req, "writeInt32", extras);
                XposedHelpers.callMethod(binder, "transact", TRAN_SEND_COMMAND, req, reply, 0);
                XposedHelpers.callMethod(reply, "verifySuccess");
                Log.e(TAG, "TranFP sendCommand(" + cmd + ", " + extras + ") -> OK");
            } finally {
                try { XposedHelpers.callMethod(reply, "release"); } catch (Throwable ignored) {}
                try { XposedHelpers.callMethod(req, "release"); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            Log.e(TAG, "TranFP sendCommand(" + cmd + ", " + extras + ") failed: " + t);
        }
    }

    private void hookSystemUiKeyguard(ClassLoader cl) {
        try {
            Class<?> pinCtrl = XposedHelpers.findClass(
                    "com.android.keyguard.KeyguardPinViewController", cl);
            XposedBridge.hookAllMethods(pinCtrl, "updateEmergencyButtonPos",
                    XC_MethodReplacement.DO_NOTHING);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook updateEmergencyButtonPos: " + t);
        }
    }
}
