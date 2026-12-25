package com.km7k.keyguardfix;

import android.os.Build;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class NothingAppSpoofHook implements IXposedHookLoadPackage {

    private static final Map<String, String> SPOOF_PROPS = new HashMap<>();

    static {
        SPOOF_PROPS.put("ro.product.brand", "Nothing");
        SPOOF_PROPS.put("ro.product.system.brand", "Nothing");
        SPOOF_PROPS.put("ro.product.vendor.brand", "Nothing");
        SPOOF_PROPS.put("ro.product.odm.brand", "Nothing");
        SPOOF_PROPS.put("ro.product.product.brand", "Nothing");
        SPOOF_PROPS.put("ro.product.system_ext.brand", "Nothing");

        SPOOF_PROPS.put("ro.product.manufacturer", "Nothing");
        SPOOF_PROPS.put("ro.product.system.manufacturer", "Nothing");
        SPOOF_PROPS.put("ro.product.vendor.manufacturer", "Nothing");
        SPOOF_PROPS.put("ro.product.odm.manufacturer", "Nothing");
        SPOOF_PROPS.put("ro.product.product.manufacturer", "Nothing");
        SPOOF_PROPS.put("ro.product.system_ext.manufacturer", "Nothing");

        SPOOF_PROPS.put("ro.product.device", "PacmanPro");
        SPOOF_PROPS.put("ro.product.system.device", "PacmanPro");
        SPOOF_PROPS.put("ro.product.vendor.device", "PacmanPro");
        SPOOF_PROPS.put("ro.product.odm.device", "PacmanPro");
        SPOOF_PROPS.put("ro.product.product.device", "PacmanPro");
        SPOOF_PROPS.put("ro.product.system_ext.device", "PacmanPro");

        SPOOF_PROPS.put("ro.product.name", "PacmanPro");
        SPOOF_PROPS.put("ro.product.system.name", "PacmanPro");
        SPOOF_PROPS.put("ro.product.vendor.name", "PacmanPro");
        SPOOF_PROPS.put("ro.product.odm.name", "PacmanPro");
        SPOOF_PROPS.put("ro.product.product.name", "PacmanPro");
        SPOOF_PROPS.put("ro.product.system_ext.name", "PacmanPro");
        SPOOF_PROPS.put("ro.build.product", "PacmanPro");

        SPOOF_PROPS.put("ro.product.model", "A142P");
        SPOOF_PROPS.put("ro.product.system.model", "A142P");
        SPOOF_PROPS.put("ro.product.vendor.model", "A142P");
        SPOOF_PROPS.put("ro.product.odm.model", "A142P");
        SPOOF_PROPS.put("ro.product.product.model", "A142P");
        SPOOF_PROPS.put("ro.product.system_ext.model", "A142P");

        SPOOF_PROPS.put("ro.product.marketname", "Nothing Phone (2a) Plus");
        SPOOF_PROPS.put("ro.product.system.marketname", "Nothing Phone (2a) Plus");
        SPOOF_PROPS.put("ro.product.vendor.marketname", "Nothing Phone (2a) Plus");
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        boolean isCamera = "com.nothing.camera".equals(lpparam.packageName);
        boolean isGallery = "com.nothing.gallery".equals(lpparam.packageName);
        if (!isCamera && !isGallery) {
            return;
        }

        try {
            XposedHelpers.setStaticObjectField(Build.class, "BRAND", "Nothing");
            XposedHelpers.setStaticObjectField(Build.class, "MANUFACTURER", "Nothing");
            XposedHelpers.setStaticObjectField(Build.class, "DEVICE", "PacmanPro");
            XposedHelpers.setStaticObjectField(Build.class, "PRODUCT", "PacmanPro");
            XposedHelpers.setStaticObjectField(Build.class, "MODEL", "A142P");
        } catch (Throwable ignored) {
        }

        try {
            Class<?> spClass = XposedHelpers.findClass("android.os.SystemProperties", lpparam.classLoader);
            XC_MethodHook propHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    String key = (String) param.args[0];
                    if (key != null && SPOOF_PROPS.containsKey(key)) {
                        param.setResult(SPOOF_PROPS.get(key));
                    }
                }
            };
            XposedHelpers.findAndHookMethod(spClass, "get", String.class, propHook);
            XposedHelpers.findAndHookMethod(spClass, "get", String.class, String.class, propHook);
        } catch (Throwable ignored) {
        }

        if (isCamera) {
            hookCameraOperationMode(lpparam.classLoader);
            hookMissingStMobileRater(lpparam.classLoader);
        }
    }

    private void hookCameraOperationMode(ClassLoader classLoader) {
        try {
            Class<?> sessionCfg = XposedHelpers.findClass(
                    "android.hardware.camera2.params.SessionConfiguration", classLoader);
            XposedBridge.hookAllConstructors(sessionCfg, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof Integer) {
                        int mode = (Integer) param.args[0];
                        if (mode >= 0x8000) {
                            param.args[0] = 0; // SESSION_REGULAR
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
        }

        try {
            Class<?> camDevImpl = XposedHelpers.findClass(
                    "android.hardware.camera2.impl.CameraDeviceImpl", classLoader);
            XC_MethodHook opModeHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length >= 3 && param.args[2] instanceof Integer) {
                        int mode = (Integer) param.args[2];
                        if (mode >= 0x8000) {
                            param.args[2] = 0; // SESSION_REGULAR
                        }
                    }
                }
            };
            XposedBridge.hookAllMethods(camDevImpl, "createCustomCaptureSession", opModeHook);
            XposedBridge.hookAllMethods(camDevImpl, "configureStreamsChecked", opModeHook);
        } catch (Throwable ignored) {
        }
    }

    private void hookMissingStMobileRater(ClassLoader classLoader) {
        try {
            XposedHelpers.findAndHookMethod(System.class, "loadLibrary", String.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable() && param.getThrowable() instanceof UnsatisfiedLinkError) {
                        String lib = (String) param.args[0];
                        if (lib != null && lib.startsWith("stmobile")) {
                            param.setResult(null);
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
        }

        try {
            Class<?> stmClass = Class.forName(
                    "com.nothing.camera.mode.strater.STMRaterImpl", false, classLoader);
            for (Method m : stmClass.getDeclaredMethods()) {
                if (Modifier.isNative(m.getModifiers())) {
                    final Object fallback = defaultValueFor(m.getReturnType());
                    XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                        @Override
                        protected Object replaceHookedMethod(MethodHookParam param) {
                            return fallback;
                        }
                    });
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object defaultValueFor(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        if (type == char.class) return '\0';
        return null;
    }
}
