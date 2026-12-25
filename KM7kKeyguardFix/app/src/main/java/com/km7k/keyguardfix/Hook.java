package com.km7k.keyguardfix;

import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {
    private static final String TAG = "KM7kKeyguardFix";

    // KM7k Goodix Optical UDFPS constants (verified from libgf_hal.so)
    private static final int FOD_X = 541;
    private static final int FOD_Y = 2179;
    private static final int FOD_R = 85;
    private static final int TYPE_UDFPS_OPTICAL = 3;

    private static final String TRAN_FP_IFACE =
            "vendor.mediatek.hardware.biometrics.fingerprint@2.1::ITranBiometricsFingerprint";
    private static final int TRAN_FP_TX_SEND_COMMAND = 11;
    private static final int CMD_UPDATE_UI_READY_STATUS = 10;
    private static final int CMD_UPDATE_UI_READY = 11;

    private static final String HBM_NODE = "/sys/kernel/tran_display/lcm_hbm_state";
    private static final String TOUCH_DEV = "/dev/input/event4"; // mtk-tpd
    private static final int FOD_KEY_CODE = 195; // 0xc3 in libgf_hal.so
    private static final long FOD_TIMEOUT_MS = 1200L;

    private static final Object FOD_LOCK = new Object();
    private static volatile boolean sFodActive = false;
    private static Handler sTimeoutHandler;
    private static final Runnable sTimeoutRunnable = () -> exitFod("timeout");

    private static Handler getTimeoutHandler() {
        if (sTimeoutHandler == null) {
            synchronized (FOD_LOCK) {
                if (sTimeoutHandler == null) {
                    HandlerThread ht = new HandlerThread("KM7kFodTimeout");
                    ht.start();
                    sTimeoutHandler = new Handler(ht.getLooper());
                }
            }
        }
        return sTimeoutHandler;
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("com.android.systemui".equals(lpparam.packageName)) {
            hookSystemUi(lpparam.classLoader);
            hookAmbientDisplay(lpparam.classLoader);
        } else if ("android".equals(lpparam.packageName)) {
            hookFramework(lpparam.classLoader);
            hookAmbientDisplay(lpparam.classLoader);
        } else if ("com.android.settings".equals(lpparam.packageName)) {
            hookAmbientDisplay(lpparam.classLoader);
        }
    }

    // 1. Fix NothingOS 3.0 Keyguard PIN/Password crash
    private void hookSystemUi(ClassLoader cl) {
        try {
            Class<?> pinCtrl = XposedHelpers.findClass(
                    "com.android.keyguard.KeyguardPinViewController", cl);
            XposedBridge.hookAllMethods(
                    pinCtrl, "updateEmergencyButtonPos", XC_MethodReplacement.DO_NOTHING);
            Log.e(TAG, "Hooked KeyguardPinViewController.updateEmergencyButtonPos");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking KeyguardPinViewController: " + t);
        }
    }

    // 2. Enable Always-On Display & Screen-Off UDFPS on GSI
    private void hookAmbientDisplay(ClassLoader cl) {
        try {
            Class<?> adcClass = XposedHelpers.findClassIfExists(
                    "android.hardware.display.AmbientDisplayConfiguration", cl);
            if (adcClass == null) return;
            XposedBridge.hookAllMethods(adcClass, "alwaysOnAvailable",
                    XC_MethodReplacement.returnConstant(true));
            XposedBridge.hookAllMethods(adcClass, "alwaysOnAvailableForUser",
                    XC_MethodReplacement.returnConstant(true));
            XposedBridge.hookAllMethods(adcClass, "screenOffUdfpsEnabled",
                    XC_MethodReplacement.returnConstant(true));
            Log.e(TAG, "Hooked AmbientDisplayConfiguration (AOD + ScreenOffUdfps)");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking AmbientDisplayConfiguration: " + t);
        }
    }

    // 3. Fix KM7k Optical UDFPS sensor properties + Goodix HAL FOD lifecycle
    private void hookFramework(ClassLoader cl) {
        // 3a. Force Sensor 0 -> TYPE_UDFPS_OPTICAL (3) with exact KM7k coordinates
        try {
            Class<?> propsClass = XposedHelpers.findClass(
                    "android.hardware.fingerprint.FingerprintSensorPropertiesInternal", cl);
            XposedBridge.hookAllConstructors(propsClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object self = param.thisObject;
                        int sensorId = XposedHelpers.getIntField(self, "sensorId");
                        if (sensorId != 0) return;

                        XposedHelpers.setIntField(self, "sensorType", TYPE_UDFPS_OPTICAL);
                        XposedHelpers.setBooleanField(self, "halControlsIllumination", false);

                        List<?> locs = null;
                        try {
                            locs = (List<?>) XposedHelpers.getObjectField(self, "mSensorLocations");
                        } catch (Throwable ignored) {
                            try {
                                locs = (List<?>) XposedHelpers.getObjectField(self, "sensorLocations");
                            } catch (Throwable ignored2) {}
                        }
                        if (locs != null) {
                            for (Object loc : locs) {
                                if (loc != null) {
                                    XposedHelpers.setIntField(loc, "sensorLocationX", FOD_X);
                                    XposedHelpers.setIntField(loc, "sensorLocationY", FOD_Y);
                                    XposedHelpers.setIntField(loc, "sensorRadius", FOD_R);
                                }
                            }
                        }
                        Log.e(TAG, "Patched FingerprintSensorPropertiesInternal sensorId=0 -> OPTICAL ("
                                + FOD_X + "," + FOD_Y + ",r=" + FOD_R + ")");
                    } catch (Throwable t) {
                        Log.e(TAG, "Error patching FingerprintSensorPropertiesInternal: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking FingerprintSensorPropertiesInternal: " + t);
        }

        // 3b. Hook HidlToAidlSessionAdapter for enterFod / exitFod
        try {
            Class<?> adapterClass = XposedHelpers.findClass(
                    "com.android.server.biometrics.sensors.fingerprint.hidl.HidlToAidlSessionAdapter",
                    cl);

            XposedBridge.hookAllMethods(adapterClass, "onUiReady", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    enterFod("onUiReady");
                }
            });

            XposedBridge.hookAllMethods(adapterClass, "onPointerUp", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    exitFod("onPointerUp");
                }
            });

            XposedBridge.hookAllMethods(adapterClass, "cancel", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sFodActive) {
                        exitFod("cancel");
                    }
                }
            });

            Log.e(TAG, "Hooked HidlToAidlSessionAdapter (onUiReady, onPointerUp, cancel)");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking HidlToAidlSessionAdapter: " + t);
        }

        // 3c. Instant HBM off when authentication succeeds or stops
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.hidl.HidlToAidlCallbackConverter",
                "onAuthenticated", "hidlAuth");
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.hidl.HidlToAidlCallbackConverter",
                "onError", "hidlError");
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.aidl.FingerprintAuthenticationClient",
                "onAuthenticated", "aidlAuth");
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.aidl.FingerprintAuthenticationClient",
                "stopHalOperation", "aidlStop");
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.hidl.FingerprintAuthenticationClient",
                "onAuthenticated", "hidlClientAuth");
    }

    private void hookExitMethod(ClassLoader cl, String className, String methodName, String reason) {
        try {
            Class<?> cls = XposedHelpers.findClassIfExists(className, cl);
            if (cls == null) return;
            XposedBridge.hookAllMethods(cls, methodName, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sFodActive) {
                        exitFod(reason);
                    }
                }
            });
            Log.e(TAG, "Hooked " + className + "." + methodName);
        } catch (Throwable t) {
            Log.e(TAG, "Skip hook " + className + "." + methodName + ": " + t);
        }
    }

    private static void enterFod(String source) {
        synchronized (FOD_LOCK) {
            if (sFodActive) {
                return;
            }
            sFodActive = true;
            Log.e(TAG, "enterFod from " + source);

            Handler h = getTimeoutHandler();
            h.removeCallbacks(sTimeoutRunnable);
            h.postDelayed(sTimeoutRunnable, FOD_TIMEOUT_MS);

            sendTranFpCommand(CMD_UPDATE_UI_READY_STATUS, 1);
            injectFodKey(FOD_KEY_CODE, 1);
            writeSysfs(HBM_NODE, "1");

            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {}

            sendTranFpCommand(CMD_UPDATE_UI_READY, 1);
        }
    }

    private static void exitFod(String source) {
        synchronized (FOD_LOCK) {
            if (!sFodActive) {
                return;
            }
            sFodActive = false;
            Log.e(TAG, "exitFod from " + source);

            getTimeoutHandler().removeCallbacks(sTimeoutRunnable);

            writeSysfs(HBM_NODE, "0");
            injectFodKey(FOD_KEY_CODE, 0);
            sendTranFpCommand(CMD_UPDATE_UI_READY, 0);
            sendTranFpCommand(CMD_UPDATE_UI_READY_STATUS, 0);
        }
    }

    private static void sendTranFpCommand(int cmdId, int param) {
        Object request = null;
        Object reply = null;
        try {
            Class<?> hwBinderClass = Class.forName("android.os.HwBinder");
            Class<?> hwParcelClass = Class.forName("android.os.HwParcel");
            Class<?> iHwBinderClass = Class.forName("android.os.IHwBinder");

            Method getService = hwBinderClass.getMethod("getService", String.class, String.class);
            Object binder = getService.invoke(null, TRAN_FP_IFACE, "default");
            if (binder == null) {
                Log.e(TAG, "TranFP service is null");
                return;
            }

            Constructor<?> parcelCtor = hwParcelClass.getConstructor();
            request = parcelCtor.newInstance();
            reply = parcelCtor.newInstance();

            hwParcelClass.getMethod("writeInterfaceToken", String.class)
                    .invoke(request, TRAN_FP_IFACE);
            Method writeInt32 = hwParcelClass.getMethod("writeInt32", int.class);
            writeInt32.invoke(request, cmdId);
            writeInt32.invoke(request, param);

            Method transact = iHwBinderClass.getMethod(
                    "transact", int.class, hwParcelClass, hwParcelClass, int.class);
            transact.invoke(binder, TRAN_FP_TX_SEND_COMMAND, request, reply, 0);

            hwParcelClass.getMethod("verifySuccess").invoke(reply);
            Log.e(TAG, "TranFP sendCommand(" + cmdId + ", " + param + ") -> OK");
        } catch (Throwable t) {
            Log.e(TAG, "TranFP sendCommand(" + cmdId + ", " + param + ") -> FAIL: " + t);
        } finally {
            releaseHwParcel(request);
            releaseHwParcel(reply);
        }
    }

    private static void releaseHwParcel(Object parcel) {
        if (parcel == null) return;
        try {
            parcel.getClass().getMethod("release").invoke(parcel);
        } catch (Throwable ignored) {}
    }

    // Writes 24-byte aarch64 struct input_event (EV_KEY) + 24-byte EV_SYN to /dev/input/event4
    private static void injectFodKey(int keyCode, int value) {
        try (FileOutputStream fos = new FileOutputStream(TOUCH_DEV)) {
            long nowMs = System.currentTimeMillis();
            long sec = nowMs / 1000L;
            long usec = (nowMs % 1000L) * 1000L;

            ByteBuffer buf = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN);
            // Event 1: EV_KEY (type=1), code=keyCode, value=value
            buf.putLong(sec);
            buf.putLong(usec);
            buf.putShort((short) 1);
            buf.putShort((short) keyCode);
            buf.putInt(value);

            // Event 2: EV_SYN (type=0), SYN_REPORT (code=0), value=0
            buf.putLong(sec);
            buf.putLong(usec);
            buf.putShort((short) 0);
            buf.putShort((short) 0);
            buf.putInt(0);

            fos.write(buf.array());
            fos.flush();
            Log.e(TAG, "injectFodKey(" + keyCode + ", " + value + ") -> OK");
        } catch (Throwable t) {
            Log.e(TAG, "injectFodKey(" + keyCode + ", " + value + ") -> FAIL: " + t);
        }
    }

    private static void writeSysfs(String path, String value) {
        try (FileOutputStream fos = new FileOutputStream(path)) {
            fos.write(value.getBytes());
            fos.flush();
            Log.e(TAG, "lcm_hbm_state -> " + value + " OK");
        } catch (Throwable t) {
            Log.e(TAG, "lcm_hbm_state -> " + value + " FAIL: " + t);
        }
    }
}
