package com.km7k.keyguardfix;

import android.app.Activity;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class FaceEnrollCameraHelper implements IXposedHookLoadPackage {
    private static final String TAG = "KM7kFaceCam";
    private static final String ENROLL_YUV_PATH = "/data/vendor_de/0/facedata/faceIdEnroll.yuv";
    private static final int WIDTH = 640;
    private static final int HEIGHT = 480;

    private static final Object LOCK = new Object();
    private static final Set<String> hookedCallbacks = new HashSet<>();

    private static volatile boolean isHooked = false;
    private static HandlerThread cameraThread;
    private static Handler cameraHandler;
    private static CameraDevice cameraDevice;
    private static CameraCaptureSession captureSession;
    private static ImageReader imageReader;
    private static Surface activeSurface;
    private static volatile boolean isRunning = false;
    private static volatile long cameraStartMs = 0;
    private static volatile long lastWriteMs = 0;
    private static volatile int writtenFrames = 0;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("com.android.settings".equals(lpparam.packageName)) {
            hook(lpparam.classLoader);
        }
    }

    public static void hook(ClassLoader cl) {
        if (isHooked) return;
        isHooked = true;
        try {
            Class<?> faceManagerClass = XposedHelpers.findClass(
                    "android.hardware.face.FaceManager", cl);

            XposedBridge.hookAllMethods(faceManagerClass, "enroll", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Surface previewSurface = null;
                        Object callback = null;
                        for (Object arg : param.args) {
                            if (arg instanceof Surface && previewSurface == null) {
                                previewSurface = (Surface) arg;
                            } else if (arg != null && arg.getClass().getName().contains("EnrollmentCallback")) {
                                callback = arg;
                            }
                        }
                        Log.e(TAG, "FaceManager.enroll called, previewSurface=" + previewSurface);
                        if (previewSurface == null || !previewSurface.isValid()) {
                            return;
                        }
                        if (callback != null) {
                            hookEnrollmentCallback(callback.getClass());
                        }
                        Context ctx = (Context) XposedHelpers.getObjectField(param.thisObject, "mContext");
                        if (ctx != null) {
                            startCamera(ctx.getApplicationContext(), previewSurface);
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "enroll hook error", t);
                    }
                }
            });

            XposedBridge.hookAllMethods(faceManagerClass, "cancelEnrollment", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Log.e(TAG, "cancelEnrollment -> stopCamera");
                    stopCamera();
                }
            });

            XposedBridge.hookAllMethods(Activity.class, "onStop", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    String name = param.thisObject.getClass().getName();
                    if (name.contains("FaceEnrollEnrolling")) {
                        Log.e(TAG, "FaceEnrollEnrolling.onStop -> stopCamera");
                        stopCamera();
                    }
                }
            });

            Log.e(TAG, "FaceEnrollCameraHelper hooked in com.android.settings");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook FaceEnrollCameraHelper", t);
        }
    }

    private static void hookEnrollmentCallback(Class<?> cbClass) {
        synchronized (hookedCallbacks) {
            if (!hookedCallbacks.add(cbClass.getName())) return;
        }
        try {
            XposedBridge.hookAllMethods(cbClass, "onEnrollmentProgress", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length > 0 && param.args[0] instanceof Integer) {
                        int remaining = (Integer) param.args[0];
                        Log.e(TAG, "onEnrollmentProgress remaining=" + remaining);
                        if (remaining == 0) {
                            stopCamera();
                        }
                    }
                }
            });
            XposedBridge.hookAllMethods(cbClass, "onEnrollmentError", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Log.e(TAG, "onEnrollmentError -> stopCamera");
                    stopCamera();
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "hookEnrollmentCallback error", t);
        }
    }

    private static void startCamera(Context ctx, Surface previewSurface) {
        synchronized (LOCK) {
            if (isRunning && activeSurface == previewSurface) {
                return;
            }
            stopCameraLocked();
            isRunning = true;
            activeSurface = previewSurface;
            cameraStartMs = System.currentTimeMillis();
            lastWriteMs = 0;
            writtenFrames = 0;

            cameraThread = new HandlerThread("KM7kFaceCamThread");
            cameraThread.start();
            cameraHandler = new Handler(cameraThread.getLooper());

            try {
                CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
                String frontId = findFrontCameraId(cm);
                if (frontId == null) {
                    Log.e(TAG, "No front camera found");
                    stopCameraLocked();
                    return;
                }
                Log.e(TAG, "Opening front cameraId=" + frontId);

                imageReader = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.YUV_420_888, 2);
                imageReader.setOnImageAvailableListener(reader -> {
                    Image img = null;
                    try {
                        img = reader.acquireLatestImage();
                        if (img == null || !isRunning) return;

                        long now = System.currentTimeMillis();
                        if (now - cameraStartMs < 700) return;
                        if (now - lastWriteMs < 400) return;

                        File f = new File(ENROLL_YUV_PATH);
                        if (f.exists() && f.length() > 0 && (now - lastWriteMs < 2000)) {
                            return;
                        }

                        boolean flip180 = (writtenFrames >= 4) && ((writtenFrames % 2) == 1);
                        byte[] nv21 = yuv420ToNv21(img, flip180);
                        try (FileOutputStream fos = new FileOutputStream(f, false)) {
                            fos.write(nv21);
                            fos.flush();
                        }
                        lastWriteMs = now;
                        writtenFrames++;
                        Log.e(TAG, "Wrote NV21 frame #" + writtenFrames + " flip180=" + flip180);
                    } catch (Throwable t) {
                        Log.e(TAG, "Frame write error: " + t.getMessage());
                    } finally {
                        if (img != null) img.close();
                    }
                }, cameraHandler);

                cm.openCamera(frontId, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        synchronized (LOCK) {
                            if (!isRunning) {
                                camera.close();
                                return;
                            }
                            cameraDevice = camera;
                            createSessionLocked(previewSurface);
                        }
                    }

                    @Override
                    public void onDisconnected(CameraDevice camera) {
                        Log.e(TAG, "Camera disconnected");
                        stopCamera();
                    }

                    @Override
                    public void onError(CameraDevice camera, int error) {
                        Log.e(TAG, "Camera open error=" + error);
                        stopCamera();
                    }
                }, cameraHandler);
            } catch (Throwable t) {
                Log.e(TAG, "startCamera exception", t);
                stopCameraLocked();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static void createSessionLocked(Surface previewSurface) {
        try {
            if (cameraDevice == null || imageReader == null) return;
            List<Surface> targets = new ArrayList<>();
            if (previewSurface != null && previewSurface.isValid()) {
                targets.add(previewSurface);
            }
            targets.add(imageReader.getSurface());

            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            for (Surface s : targets) {
                builder.addTarget(s);
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);

            cameraDevice.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession session) {
                    synchronized (LOCK) {
                        if (!isRunning || cameraDevice == null) {
                            session.close();
                            return;
                        }
                        captureSession = session;
                        cameraStartMs = System.currentTimeMillis();
                        try {
                            session.setRepeatingRequest(builder.build(), null, cameraHandler);
                            Log.e(TAG, "Camera preview + NV21 capture started");
                        } catch (Throwable t) {
                            Log.e(TAG, "setRepeatingRequest failed", t);
                        }
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession session) {
                    Log.e(TAG, "CaptureSession configure failed");
                    stopCamera();
                }
            }, cameraHandler);
        } catch (Throwable t) {
            Log.e(TAG, "createSessionLocked error", t);
            stopCameraLocked();
        }
    }

    private static String findFrontCameraId(CameraManager cm) throws Exception {
        for (String id : cm.getCameraIdList()) {
            Integer facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                return id;
            }
        }
        return null;
    }

    public static void stopCamera() {
        synchronized (LOCK) {
            stopCameraLocked();
        }
    }

    private static void stopCameraLocked() {
        isRunning = false;
        activeSurface = null;
        try { if (captureSession != null) captureSession.close(); } catch (Throwable ignored) {}
        captureSession = null;
        try { if (cameraDevice != null) cameraDevice.close(); } catch (Throwable ignored) {}
        cameraDevice = null;
        try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) {}
        imageReader = null;
        try { if (cameraThread != null) cameraThread.quitSafely(); } catch (Throwable ignored) {}
        cameraThread = null;
        cameraHandler = null;
    }

    private static byte[] yuv420ToNv21(Image image, boolean flip180) {
        int width = image.getWidth();
        int height = image.getHeight();
        byte[] nv21 = new byte[width * height * 3 / 2];

        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();

        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();
        int pos = 0;
        for (int row = 0; row < height; row++) {
            int srcRow = flip180 ? (height - 1 - row) : row;
            int rowStart = srcRow * yRowStride;
            for (int col = 0; col < width; col++) {
                int srcCol = flip180 ? (width - 1 - col) : col;
                nv21[pos++] = yBuf.get(rowStart + srcCol * yPixelStride);
            }
        }

        int uvHeight = height / 2;
        int uvWidth = width / 2;
        int uRowStride = planes[1].getRowStride();
        int uPixelStride = planes[1].getPixelStride();
        int vRowStride = planes[2].getRowStride();
        int vPixelStride = planes[2].getPixelStride();

        for (int row = 0; row < uvHeight; row++) {
            int srcRow = flip180 ? (uvHeight - 1 - row) : row;
            int uRowStart = srcRow * uRowStride;
            int vRowStart = srcRow * vRowStride;
            for (int col = 0; col < uvWidth; col++) {
                int srcCol = flip180 ? (uvWidth - 1 - col) : col;
                nv21[pos++] = vBuf.get(vRowStart + srcCol * vPixelStride);
                nv21[pos++] = uBuf.get(uRowStart + srcCol * uPixelStride);
            }
        }
        return nv21;
    }
}
