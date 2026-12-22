package com.km7k.keyguardfix;

import android.util.Log;
import java.util.ArrayList;
import java.util.Collections;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {
    private static final String TAG = "KM7kKeyguardFix";
    private static final String GOODIX_IFACE =
            "vendor.goodix.hardware.biometrics.fingerprint@2.1::IGoodixFingerprintDaemon";
    private static final int UDFPS_X = 541;
    private static final int UDFPS_Y = 2179;
    private static final int UDFPS_R = 85;
    private static final int TYPE_UDFPS_OPTICAL = 3;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("android".equals(lpparam.packageName)) {
            hookFrameworkUdfps(lpparam.classLoader);
            hookHidlSessionGoodix(lpparam.classLoader);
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
                        Log.i(TAG, "Forced sensor 0 -> TYPE_UDFPS_OPTICAL at (" + UDFPS_X + "," + UDFPS_Y + "," + UDFPS_R + ")");
                    } catch (Throwable t) {
                        Log.e(TAG, "UDFPS patch error: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook framework UDFPS: " + t);
        }
    }

    private void hookHidlSessionGoodix(final ClassLoader cl) {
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
            Log.e(TAG, "HidlToAidlSessionAdapter class not found");
            return;
        }
        Log.i(TAG, "Hooking Goodix bridge on " + adapterCls.getName());

        XC_MethodHook downHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sendGoodixCmd(cl, 200001);
            }
        };
        XC_MethodHook uiReadyHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sendGoodixCmd(cl, 200002);
            }
        };
        XC_MethodHook upHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sendGoodixCmd(cl, 200003);
            }
        };

        try { XposedBridge.hookAllMethods(adapterCls, "onPointerDown", downHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(adapterCls, "onPointerDownWithContext", downHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(adapterCls, "onUiReady", uiReadyHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(adapterCls, "onPointerUp", upHook); } catch (Throwable ignored) {}
        try { XposedBridge.hookAllMethods(adapterCls, "onPointerUpWithContext", upHook); } catch (Throwable ignored) {}
    }

    private void sendGoodixCmd(ClassLoader cl, int cmdId) {
        try {
            Class<?> hwBinderCls = XposedHelpers.findClass("android.os.HwBinder", cl);
            Class<?> hwParcelCls = XposedHelpers.findClass("android.os.HwParcel", cl);
            Object binder = XposedHelpers.callStaticMethod(
                    hwBinderCls, "getService", GOODIX_IFACE, "default");
            if (binder == null) {
                Log.e(TAG, "Goodix binder is null");
                return;
            }
            Object req = XposedHelpers.newInstance(hwParcelCls);
            Object reply = XposedHelpers.newInstance(hwParcelCls);
            try {
                XposedHelpers.callMethod(req, "writeInterfaceToken", GOODIX_IFACE);
                XposedHelpers.callMethod(req, "writeInt32", cmdId);
                XposedHelpers.callMethod(req, "writeInt8Vector", new ArrayList<Byte>());
                XposedHelpers.callMethod(binder, "transact", 1, req, reply, 0);
                XposedHelpers.callMethod(reply, "verifySuccess");
                int ret = (Integer) XposedHelpers.callMethod(reply, "readInt32");
                Log.i(TAG, "Goodix sendCommand(" + cmdId + ") -> ret=" + ret);
            } finally {
                try { XposedHelpers.callMethod(reply, "release"); } catch (Throwable ignored) {}
                try { XposedHelpers.callMethod(req, "release"); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            Log.e(TAG, "Goodix sendCommand(" + cmdId + ") failed: " + t);
        }
    }

    private void hookSystemUiKeyguard(ClassLoader cl) {
        try {
            Class<?> pinCtrl = XposedHelpers.findClass(
                    "com.android.keyguard.KeyguardPinViewController", cl);
            XposedBridge.hookAllMethods(pinCtrl, "updateEmergencyButtonPos",
                    XC_MethodReplacement.DO_NOTHING);
            XposedBridge.log(TAG + ": Hooked KeyguardPinViewController.updateEmergencyButtonPos");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": Failed to hook updateEmergencyButtonPos: " + t);
        }
    }
}
