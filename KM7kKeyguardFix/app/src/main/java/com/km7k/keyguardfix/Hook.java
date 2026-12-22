package com.km7k.keyguardfix;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.android.systemui".equals(lpparam.packageName)) return;

        String[] targets = {
            "com.android.keyguard.KeyguardPinViewController",
            "com.android.keyguard.KeyguardPatternViewController",
            "com.android.keyguard.KeyguardPasswordViewController",
            "com.android.keyguard.KeyguardPinBasedInputViewController",
            "com.android.keyguard.KeyguardAbsKeyInputViewController"
        };

        for (String cls : targets) {
            try {
                XposedHelpers.findAndHookMethod(
                    cls,
                    lpparam.classLoader,
                    "updateEmergencyButtonPos",
                    XC_MethodReplacement.DO_NOTHING
                );
                XposedBridge.log("KM7kKeyguardFix: hooked " + cls + ".updateEmergencyButtonPos");
            } catch (Throwable t) {
                XposedBridge.log("KM7kKeyguardFix: skipped " + cls + " (" + t.getMessage() + ")");
            }
        }
    }
}
