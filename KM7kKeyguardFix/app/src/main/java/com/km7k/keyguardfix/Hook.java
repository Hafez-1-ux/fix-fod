package com.km7k.keyguardfix;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.provider.Settings;
import android.util.Log;
import android.view.WindowManager;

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
    private static final long UNLOCK_HBM_OFF_DELAY_MS = 80L;
    private static final long UNLOCK_RR_RESTORE_DELAY_MS = 160L;

    // SurfaceFlinger mode 0 = 120Hz on KM7k, -1 = restore user/system refresh rate (60/90/120/144)
    private static final int SF_MODE_120HZ = 0;
    private static final int SF_MODE_AUTO = -1;

    private static final Object FOD_LOCK = new Object();
    private static volatile boolean sFodActive = false;
    private static volatile boolean sRrLocked = false;
    private static Handler sWorkerHandler;

    private static final Runnable sTimeoutRunnable = () -> exitFod("timeout", false);
    private static final Runnable sDelayedHbmOffRunnable = () -> {
        synchronized (FOD_LOCK) {
            if (!sFodActive) {
                writeSysfs(HBM_NODE, "0");
            }
        }
    };
    private static final Runnable sUnlockRrRunnable = () -> {
        synchronized (FOD_LOCK) {
            if (!sFodActive && sRrLocked) {
                sRrLocked = false;
                setSfRefreshMode(SF_MODE_AUTO);
            }
        }
    };

    private static Handler getWorkerHandler() {
        if (sWorkerHandler == null) {
            synchronized (FOD_LOCK) {
                if (sWorkerHandler == null) {
                    HandlerThread ht = new HandlerThread("KM7kFodWorker");
                    ht.start();
                    sWorkerHandler = new Handler(ht.getLooper());
                }
            }
        }
        return sWorkerHandler;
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

    // 1. Fix NothingOS 3.0 Keyguard PIN/Password crash + block NTFingerprintDimLayer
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

        // Block NothingOS NTFingerprintDimLayer so screen brightness never dims during FOD
        try {
            Class<?> txClass = XposedHelpers.findClass(
                    "android.view.SurfaceControl$Transaction", cl);

            XposedBridge.hookAllMethods(txClass, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length > 0 && isNtFpDimLayer(param.args[0])) {
                        param.setResult(param.thisObject);
                    }
                }
            });

            XposedBridge.hookAllMethods(txClass, "setAlpha", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length >= 2 && isNtFpDimLayer(param.args[0])) {
                        param.args[1] = 0f;
                    }
                }
            });

            Log.e(TAG, "Hooked SurfaceControl.Transaction to block NTFingerprintDimLayer");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking SurfaceControl.Transaction: " + t);
        }

        try {
            Class<?> overlayCls = XposedHelpers.findClassIfExists(
                    "com.android.systemui.biometrics.UdfpsControllerOverlay", cl);
            if (overlayCls != null) {
                XposedBridge.hookAllMethods(overlayCls, "updateDimensions", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        clearDimAmount(param.getResult());
                    }
                });
                XposedBridge.hookAllConstructors(overlayCls, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object lp = XposedHelpers.getObjectField(param.thisObject, "coreLayoutParams");
                            clearDimAmount(lp);
                        } catch (Throwable ignored) {}
                    }
                });
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isNtFpDimLayer(Object sc) {
        if (sc == null) return false;
        try {
            Object name = XposedHelpers.getObjectField(sc, "mName");
            return name != null && name.toString().contains("NTFingerprintDimLayer");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void clearDimAmount(Object maybeLp) {
        if (maybeLp instanceof WindowManager.LayoutParams) {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) maybeLp;
            lp.dimAmount = 0f;
            lp.flags &= ~WindowManager.LayoutParams.FLAG_DIM_BEHIND;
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
            XposedBridge.hookAllMethods(adcClass, "alwaysOnEnabled", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Context ctx = (Context) XposedHelpers.getObjectField(param.thisObject, "mContext");
                        int val = Settings.Secure.getInt(ctx.getContentResolver(), "doze_always_on", 1);
                        param.setResult(val != 0);
                    } catch (Throwable ignored) {
                        param.setResult(true);
                    }
                }
            });
            Log.e(TAG, "Hooked AmbientDisplayConfiguration (AOD + ScreenOffUdfps)");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking AmbientDisplayConfiguration: " + t);
        }
    }

    // 3. Fix KM7k Optical UDFPS + Auto 120Hz + Safe Native HIDL 1.0 Face Unlock
    private void hookFramework(ClassLoader cl) {
        // 3a. Register KM7k HIDL 1.0 Face HAL safely via addHidlSensors
        hookFaceHidl(cl);

        // 3b. Force Sensor 0 -> TYPE_UDFPS_OPTICAL (3) with exact KM7k coordinates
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

        // 3c. Hook HidlToAidlSessionAdapter for auto 120Hz + enterFod / exitFod
        try {
            Class<?> adapterClass = XposedHelpers.findClass(
                    "com.android.server.biometrics.sensors.fingerprint.hidl.HidlToAidlSessionAdapter",
                    cl);

            XC_MethodHook lockRrHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    lock120Hz();
                }
            };
            XposedBridge.hookAllMethods(adapterClass, "authenticate", lockRrHook);
            XposedBridge.hookAllMethods(adapterClass, "enroll", lockRrHook);

            XposedBridge.hookAllMethods(adapterClass, "onUiReady", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    enterFod("onUiReady");
                }
            });

            XposedBridge.hookAllMethods(adapterClass, "onPointerUp", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    exitFod("onPointerUp", false);
                }
            });

            XposedBridge.hookAllMethods(adapterClass, "cancel", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    exitFod("cancel", false);
                    scheduleUnlock120Hz();
                }
            });

            Log.e(TAG, "Hooked HidlToAidlSessionAdapter (authenticate, enroll, onUiReady, onPointerUp, cancel)");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking HidlToAidlSessionAdapter: " + t);
        }

        // 3d. Smooth HBM off + restore refresh rate when authentication succeeds or ends
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.hidl.HidlToAidlCallbackConverter",
                "onAuthenticated", "hidlAuth", true);
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.hidl.HidlToAidlCallbackConverter",
                "onError", "hidlError", false);
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.aidl.FingerprintAuthenticationClient",
                "onAuthenticated", "aidlAuth", true);
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.aidl.FingerprintAuthenticationClient",
                "stopHalOperation", "aidlStop", false);
        hookExitMethod(cl,
                "com.android.server.biometrics.sensors.fingerprint.hidl.FingerprintAuthenticationClient",
                "onAuthenticated", "hidlClientAuth", true);
    }

    private void hookFaceHidl(ClassLoader cl) {
        // 1) Add HIDL Face sensor config "1:8:4095" to AuthService
        try {
            Class<?> injCls = XposedHelpers.findClassIfExists(
                    "com.android.server.biometrics.AuthService$Injector", cl);
            if (injCls != null) {
                XposedBridge.hookAllMethods(injCls, "getConfiguration", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object res = param.getResult();
                            if (!(res instanceof String[])) return;
                            String[] orig = (String[]) res;
                            for (String s : orig) {
                                if (s != null && s.contains(":8:")) return;
                            }
                            String[] updated = new String[orig.length + 1];
                            System.arraycopy(orig, 0, updated, 0, orig.length);
                            updated[orig.length] = "1:8:4095";
                            param.setResult(updated);
                            Log.e(TAG, "Injected Face HIDL config 1:8:4095");
                        } catch (Throwable t) {
                            Log.e(TAG, "Error injecting Face config: " + t);
                        }
                    }
                });
            }
        } catch (Throwable t) {
            Log.e(TAG, "Skip AuthService$Injector hook: " + t);
        }

        // 2) Force FaceProvider.initSensors to take addHidlSensors (HidlToAidlSensorAdapter) path
        try {
            Class<?> fpCls = XposedHelpers.findClassIfExists(
                    "com.android.server.biometrics.sensors.face.aidl.FaceProvider", cl);
            if (fpCls != null) {
                XposedBridge.hookAllMethods(fpCls, "initSensors", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        for (int i = 0; i < param.args.length; i++) {
                            if (param.args[i] instanceof Boolean) {
                                param.args[i] = Boolean.TRUE;
                                Log.e(TAG, "Forced FaceProvider.initSensors HIDL path");
                            }
                        }
                    }
                });
            }
        } catch (Throwable t) {
            Log.e(TAG, "Skip FaceProvider.initSensors hook: " + t);
        }

        // 3) Anti-crash safety net: never allow FaceStartUserClient NPE to crash system_server
        try {
            Class<?> fsuCls = XposedHelpers.findClassIfExists(
                    "com.android.server.biometrics.sensors.face.aidl.FaceStartUserClient", cl);
            if (fsuCls != null) {
                XposedBridge.hookAllMethods(fsuCls, "startHalOperation", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object hal = XposedHelpers.callMethod(param.thisObject, "getFreshDaemon");
                            if (hal == null) {
                                Log.e(TAG, "Blocked FaceStartUserClient NPE (hal is null)");
                                param.setResult(null);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            }
        } catch (Throwable ignored) {}
    }

    private void hookExitMethod(ClassLoader cl, String className, String methodName,
                                String reason, boolean smoothUnlock) {
        try {
            Class<?> cls = XposedHelpers.findClassIfExists(className, cl);
            if (cls == null) return;
            XposedBridge.hookAllMethods(cls, methodName, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sFodActive) {
                        exitFod(reason, smoothUnlock);
                    }
                    scheduleUnlock120Hz();
                }
            });
            Log.e(TAG, "Hooked " + className + "." + methodName);
        } catch (Throwable t) {
            Log.e(TAG, "Skip hook " + className + "." + methodName + ": " + t);
        }
    }

    private static void lock120Hz() {
        synchronized (FOD_LOCK) {
            Handler h = getWorkerHandler();
            h.removeCallbacks(sUnlockRrRunnable);
            if (!sRrLocked) {
                sRrLocked = true;
                setSfRefreshMode(SF_MODE_120HZ);
            }
        }
    }

    private static void scheduleUnlock120Hz() {
        Handler h = getWorkerHandler();
        h.removeCallbacks(sUnlockRrRunnable);
        h.postDelayed(sUnlockRrRunnable, UNLOCK_RR_RESTORE_DELAY_MS);
    }

    private static void enterFod(String source) {
        synchronized (FOD_LOCK) {
            Handler h = getWorkerHandler();
            h.removeCallbacks(sDelayedHbmOffRunnable);
            h.removeCallbacks(sUnlockRrRunnable);

            if (!sRrLocked) {
                sRrLocked = true;
                setSfRefreshMode(SF_MODE_120HZ);
            }

            if (sFodActive) {
                return;
            }
            sFodActive = true;
            Log.e(TAG, "enterFod from " + source);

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

    private static void exitFod(String source, boolean delayHbmOff) {
        synchronized (FOD_LOCK) {
            if (!sFodActive) {
                return;
            }
            sFodActive = false;
            Log.e(TAG, "exitFod from " + source + " (delayHbm=" + delayHbmOff + ")");

            Handler h = getWorkerHandler();
            h.removeCallbacks(sTimeoutRunnable);
            h.removeCallbacks(sDelayedHbmOffRunnable);

            if (delayHbmOff) {
                h.postDelayed(sDelayedHbmOffRunnable, UNLOCK_HBM_OFF_DELAY_MS);
            } else {
                writeSysfs(HBM_NODE, "0");
            }

            injectFodKey(FOD_KEY_CODE, 0);
            sendTranFpCommand(CMD_UPDATE_UI_READY, 0);
            sendTranFpCommand(CMD_UPDATE_UI_READY_STATUS, 0);
        }
    }

    private static void setSfRefreshMode(int modeId) {
        Parcel data = null;
        try {
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method getService = smClass.getMethod("getService", String.class);
            IBinder sf = (IBinder) getService.invoke(null, "SurfaceFlinger");
            if (sf == null) return;
            data = Parcel.obtain();
            data.writeInterfaceToken("android.ui.ISurfaceComposer");
            data.writeInt(modeId);
            sf.transact(1035, data, null, 0);
            Log.e(TAG, "SurfaceFlinger mode -> " + modeId + " OK");
        } catch (Throwable t) {
            Log.e(TAG, "SurfaceFlinger mode -> " + modeId + " FAIL: " + t);
        } finally {
            if (data != null) data.recycle();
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
