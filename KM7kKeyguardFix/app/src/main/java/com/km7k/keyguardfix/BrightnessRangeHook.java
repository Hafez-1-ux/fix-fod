package com.km7k.keyguardfix;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class BrightnessRangeHook implements IXposedHookLoadPackage {

    private static final String BACKLIGHT_PATH = "/sys/class/leds/lcd-backlight/brightness";
    private static final String HBM_STATE_PATH = "/sys/kernel/tran_display/lcm_hbm_state";

    private static final float IN_MIN = 0.035433f;
    private static final float IN_MAX = 0.99f;
    private static final int HW_MIN = 20;
    private static final int HW_MAX = 5119;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) {
            return;
        }

        try {
            Class<?> adapterClass = XposedHelpers.findClass(
                    "com.android.server.display.LocalDisplayAdapter$BacklightAdapter",
                    lpparam.classLoader);

            XposedBridge.hookAllMethods(adapterClass, "setBacklight", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length == 0) {
                        return;
                    }
                    float bl = Float.NaN;
                    if (param.args.length >= 3 && param.args[2] instanceof Float) {
                        bl = (Float) param.args[2];
                    } else if (param.args[0] instanceof Float) {
                        bl = (Float) param.args[0];
                    }

                    // Let screen-off / invalid states pass untouched
                    if (Float.isNaN(bl) || bl <= 0.0f) {
                        return;
                    }

                    // Do not interfere while Goodix FOD HBM is active
                    if (isFodHbmActive()) {
                        return;
                    }

                    float norm = (bl - IN_MIN) / (IN_MAX - IN_MIN);
                    if (norm < 0.0f) norm = 0.0f;
                    if (norm > 1.0f) norm = 1.0f;

                    int hw = HW_MIN + Math.round(norm * (HW_MAX - HW_MIN));
                    writeSysfs(BACKLIGHT_PATH, String.valueOf(hw));
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static boolean isFodHbmActive() {
        try (BufferedReader br = new BufferedReader(new FileReader(HBM_STATE_PATH))) {
            String line = br.readLine();
            return line != null && line.trim().startsWith("1");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void writeSysfs(String path, String value) {
        try (FileOutputStream fos = new FileOutputStream(path)) {
            fos.write(value.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }
}
