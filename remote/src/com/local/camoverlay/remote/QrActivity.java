package com.local.camoverlay.remote;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.Camera;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.Toast;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@SuppressWarnings("deprecation")
public final class QrActivity extends Activity implements SurfaceHolder.Callback {
    static final String RESULT = "pair_qr";
    private final ExecutorService scanner = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean();
    private SurfaceHolder surface;
    private Camera camera;
    private int generation;

    @Override public void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        SurfaceView preview = new SurfaceView(this);
        preview.getHolder().addCallback(this);
        setContentView(preview);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != 1) return;
        if (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED) finish();
        else startCamera();
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surface = holder;
        startCamera();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surface = null;
        release();
    }

    @Override protected void onResume() {
        super.onResume();
        startCamera();
    }

    @Override protected void onPause() {
        release();
        super.onPause();
    }

    @Override protected void onDestroy() {
        scanner.shutdownNow();
        super.onDestroy();
    }

    private void startCamera() {
        if (camera != null || surface == null ||
                checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            camera = Camera.open();
            camera.setDisplayOrientation(90);
            Camera.Parameters parameters = camera.getParameters();
            Camera.Size preferred = parameters.getPreviewSize();
            for (Camera.Size supported : parameters.getSupportedPreviewSizes()) {
                if (supported.width >= 640 && supported.width <= 1280 && supported.height <= 960) {
                    preferred = supported;
                    break;
                }
            }
            parameters.setPreviewSize(preferred.width, preferred.height);
            if (parameters.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                parameters.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(parameters);
            camera.setPreviewDisplay(surface);
            final int width = preferred.width;
            final int height = preferred.height;
            final int current = ++generation;
            camera.setPreviewCallback((data, ignored) -> {
                if (data == null || !busy.compareAndSet(false, true)) return;
                scanner.execute(() -> decodeFrame(data, width, height, current));
            });
            camera.startPreview();
            Toast toast = Toast.makeText(this, "Наведите камеру на QR-код телевизора", Toast.LENGTH_SHORT);
            toast.setGravity(Gravity.BOTTOM, 0, 100);
            toast.show();
        } catch (RuntimeException | IOException failure) {
            Toast.makeText(this, "Камера недоступна", Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    private void release() {
        generation++;
        if (camera != null) {
            camera.setPreviewCallback(null);
            camera.release();
            camera = null;
        }
    }

    private void decodeFrame(byte[] data, int width, int height, int current) {
        try {
            PlanarYUVLuminanceSource frame = new PlanarYUVLuminanceSource(
                    data, width, height, 0, 0, width, height, false);
            String content = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(frame))).getText();
            BrokerProfile.parsePair(content);
            runOnUiThread(() -> {
                if (!isFinishing() && current == generation) {
                    setResult(RESULT_OK, new Intent().putExtra(RESULT, content));
                    finish();
                }
            });
        } catch (Exception unreadable) {
            // Wait for the next frame.
        } finally {
            busy.set(false);
        }
    }

    static String decodeImage(InputStream sizeStream, InputStream imageStream) throws Exception {
        BitmapFactory.Options size = new BitmapFactory.Options();
        size.inJustDecodeBounds = true;
        BitmapFactory.decodeStream(sizeStream, null, size);
        if (size.outWidth <= 0 || size.outHeight <= 0) throw new IOException("Изображение недоступно");
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (Math.max(size.outWidth, size.outHeight) / options.inSampleSize > 2048) options.inSampleSize *= 2;
        Bitmap bitmap = BitmapFactory.decodeStream(imageStream, null, options);
        if (bitmap == null) throw new IOException("Изображение недоступно");
        try {
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            int[] pixels = new int[width * height];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                    new RGBLuminanceSource(width, height, pixels)))).getText();
        } finally {
            bitmap.recycle();
        }
    }
}
