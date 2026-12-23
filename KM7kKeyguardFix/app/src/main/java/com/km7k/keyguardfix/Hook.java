package com.km7k.keyguardfix;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {
    private static final String TAG = "KM7kKeyguardFix";
    private static final String TRAN_FP_IFACE =
            "vendor.mediatek.hardware.biometrics.fingerprint@2.1::ITranBiometricsFingerprint";
    private static final String BRIGHTNESS_PATH = "/sys/class/leds/lcd-backlight/brightness";
    private static final String HBM_BRIGHTNESS = "5119";
    private static final int TRAN_TX_SEND_COMMAND = 11;

    private static final Object LOCK = new Object();
    private static boolean active = false;
    private static long lastDownMs = 0L;
    private static int savedBrightness = -1;
    private static Handler mainHandler;
    private static final Runnable AUTO_RESTORE_TASK = () -> exitFod("timeout");

    private static Object cachedTranBinder = null;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("com.android.systemui".equals(lpparam.packageName)) {
            hookSystemUi(lpparam.classLoader);
        } else if ("android".equals(lpparam.packageName)) {
            hookSystemServer(lpparam.classLoader);
        }
    }

    private void hookSystemUi(ClassLoader cl) {
        try {
            Class<?> pinCtrl = XposedHelpers.findClass(
                    "com.android.keyguard.KeyguardPinViewController", cl);
            XposedBridge.hookAllMethods(pinCtrl, "updateEmergencyButtonPos", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(null);
                }
            });
            Log.e(TAG, "Hooked KeyguardPinViewController.updateEmergencyButtonPos");
        } catch (Throwable t) {
            Log.e(TAG, "SystemUI hook error: " + t);
        }
    }

    private void hookSystemServer(ClassLoader cl) {
        // 1) Force Sensor 0 to TYPE_UDFPS_OPTICAL with KM7k coordinates (541, 2179, R=85)
        try {
            Class<?> propsClass = XposedHelpers.findClass(
                    "android.hardware.fingerprint.FingerprintSensorPropertiesInternal", cl);
            Class<?> locClass = XposedHelpers.findClass(
                    "android.hardware.biometrics.SensorLocationInternal", cl);

            XposedBridge.hookAllConstructors(propsClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        int sensorId = XposedHelpers.getIntField(self, "sensorId");
                        if (sensorId != 0) return;

                        XposedHelpers.setIntField(self, "sensorType", 3); // TYPE_UDFPS_OPTICAL
                        try {
                            XposedHelpers.setBooleanField(self, "halControlsIllumination", false);
                        } catch (Throwable ignored) {}

                        Constructor<?> locCtor = locClass.getDeclaredConstructor(
                                String.class, int.class, int.class, int.class);
                        locCtor.setAccessible(true);
                        Object loc = locCtor.newInstance("", 541, 2179, 85);

                        List<Object> locs = new ArrayList<>();
                        locs.add(loc);

                        Field locField = XposedHelpers.findField(propsClass, "mSensorLocations");
                        locField.setAccessible(true);
                        locField.set(self, locs);
                        Log.e(TAG, "Forced Sensor 0 -> UDFPS_OPTICAL (541, 2179, 85)");
                    } catch (Throwable t) {
                        Log.e(TAG, "FingerprintSensorPropertiesInternal hook err: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook FingerprintSensorPropertiesInternal: " + t);
        }

        // 2) Hook HidlToAidlSessionAdapter (safe backlight boost + TranFP sendCommand)
        try {
            Class<?> adapterClass = XposedHelpers.findClass(
                    "com.android.server.biometrics.sensors.fingerprint.hidl.HidlToAidlSessionAdapter", cl);

            XposedBridge.hookAllMethods(adapterClass, "onPointerDown", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    enterFod("onPointerDown");
                }
            });

            XposedBridge.hookAllMethods(adapterClass, "onUiReady", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    enterFod("onUiReady");
                    param.setResult(null);
                }
            });

            XposedBridge.hookAllMethods(adapterClass, "onPointerUp", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    exitFod("onPointerUp");
                }
            });

            XposedBridge.hookAllMethods(adapterClass, "close", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    exitFod("close");
                }
            });

            Log.e(TAG, "Hooked HidlToAidlSessionAdapter (Safe Backlight + TranFP)");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook HidlToAidlSessionAdapter: " + t);
        }
    }

    private static Handler getHandler() {
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        return mainHandler;
    }

    private static void enterFod(String src) {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            getHandler().removeCallbacks(AUTO_RESTORE_TASK);
            getHandler().postDelayed(AUTO_RESTORE_TASK, 1200L);

            if (active && (now - lastDownMs) < 250L) {
                return;
            }
            if (!active) {
                int cur = readBrightness();
                if (cur >= 300 && cur < 4500) {
                    savedBrightness = cur;
                }
            }
            active = true;
            lastDownMs = now;
        }

        Log.e(TAG, "enterFod from " + src);
        writeBrightness(HBM_BRIGHTNESS);
        try { Thread.sleep(40); } catch (InterruptedException ignored) {}
        writeBrightness(HBM_BRIGHTNESS);
        try { Thread.sleep(40); } catch (InterruptedException ignored) {}
        sendTranFpCommand(10, 1);
        sendTranFpCommand(11, 1);
    }

    private static void exitFod(String src) {
        int restoreVal;
        synchronized (LOCK) {
            getHandler().removeCallbacks(AUTO_RESTORE_TASK);
            if (!active) return;
            active = false;
            restoreVal = savedBrightness;
            savedBrightness = -1;
        }

        Log.e(TAG, "exitFod from " + src);
        sendTranFpCommand(11, 0);
        sendTranFpCommand(10, 0);
        if (restoreVal >= 300) {
            writeBrightness(String.valueOf(restoreVal));
        }
    }

    private static int readBrightness() {
        try (BufferedReader br = new BufferedReader(new FileReader(BRIGHTNESS_PATH))) {
            String line = br.readLine();
            if (line != null) return Integer.parseInt(line.trim());
        } catch (Throwable ignored) {}
        return -1;
    }

    private static void writeBrightness(String val) {
        try (FileOutputStream fos = new FileOutputStream(BRIGHTNESS_PATH)) {
            fos.write(val.getBytes());
            fos.flush();
        } catch (Throwable t) {
            Log.e(TAG, "brightness write failed: " + t);
        }
    }

    private static Object getTranBinder() {
        if (cachedTranBinder != null) return cachedTranBinder;
        try {
            Class<?> hwBinderClass = Class.forName("android.os.HwBinder");
            Method getService = hwBinderClass.getMethod(
                    "getService", String.class, String.class, boolean.class);
            cachedTranBinder = getService.invoke(null, TRAN_FP_IFACE, "default", true);
        } catch (Throwable t) {
            Log.e(TAG, "getService(ITranBiometricsFingerprint) failed: " + t);
            cachedTranBinder = null;
        }
        return cachedTranBinder;
    }

    private static void sendTranFpCommand(int cmd, int extras) {
        Object binder = getTranBinder();
        if (binder == null) return;
        Object reply = null;
        try {
            Class<?> hwParcelClass = Class.forName("android.os.HwParcel");
            Class<?> iHwBinderClass = Class.forName("android.os.IHwBinder");

            Object req = hwParcelClass.getDeclaredConstructor().newInstance();
            reply = hwParcelClass.getDeclaredConstructor().newInstance();

            hwParcelClass.getMethod("writeInterfaceToken", String.class)
                    .invoke(req, TRAN_FP_IFACE);
            hwParcelClass.getMethod("writeInt32", int.class).invoke(req, cmd);
            hwParcelClass.getMethod("writeInt32", int.class).invoke(req, extras);

            iHwBinderClass.getMethod("transact", int.class, hwParcelClass, hwParcelClass, int.class)
                    .invoke(binder, TRAN_TX_SEND_COMMAND, req, reply, 0);

            hwParcelClass.getMethod("verifySuccess").invoke(reply);
            hwParcelClass.getMethod("releaseTemporaryStorage").invoke(req);
            Log.e(TAG, "TranFP sendCommand(" + cmd + ", " + extras + ") -> OK");
        } catch (Throwable t) {
            Log.e(TAG, "TranFP sendCommand(" + cmd + ", " + extras + ") failed: " + t);
            cachedTranBinder = null;
        } finally {
            if (reply != null) {
                try {
                    reply.getClass().getMethod("release").invoke(reply);
                } catch (Throwable ignored) {}
            }
        }
    }
}
