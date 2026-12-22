package com.km7k.keyguardfix;

import java.util.Collections;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {
    private static final String TAG = "KM7kKeyguardFix: ";
    private static final int UDFPS_X = 541;
    private static final int UDFPS_Y = 2179;
    private static final int UDFPS_R = 85;
    private static final int TYPE_UDFPS_OPTICAL = 3;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("android".equals(lpparam.packageName)) {
            hookFrameworkUdfps(lpparam.classLoader);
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
                        XposedBridge.log(TAG + "Forced sensor 0 -> TYPE_UDFPS_OPTICAL at (" + UDFPS_X + "," + UDFPS_Y + "," + UDFPS_R + ")");
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "UDFPS patch error: " + t);
                    }
                }
            });
            XposedBridge.log(TAG + "Hooked FingerprintSensorPropertiesInternal in android");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed to hook framework UDFPS: " + t);
        }
    }

    private void hookSystemUiKeyguard(ClassLoader cl) {
        try {
            Class<?> pinCtrl = XposedHelpers.findClass(
                    "com.android.keyguard.KeyguardPinViewController", cl);
            XposedBridge.hookAllMethods(pinCtrl, "updateEmergencyButtonPos",
                    XC_MethodReplacement.DO_NOTHING);
            XposedBridge.log(TAG + "Hooked KeyguardPinViewController.updateEmergencyButtonPos");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Failed to hook updateEmergencyButtonPos: " + t);
        }
    }
}
