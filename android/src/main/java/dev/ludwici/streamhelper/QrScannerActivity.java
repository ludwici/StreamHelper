package dev.ludwici.streamhelper;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.*;
import android.util.Log;
import android.util.Size;
import android.view.*;
import android.widget.*;

import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class QrScannerActivity extends Activity {
    static final String RESULT = "qr";
    private ImageView preview;
    private TextView hint;
    private Scanner scanner;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(0xff101822);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(padding + insets.getSystemWindowInsetLeft(), padding + insets.getSystemWindowInsetTop(),
                    padding + insets.getSystemWindowInsetRight(), padding + insets.getSystemWindowInsetBottom());
            return insets;
        });
        hint = new TextView(this);
        hint.setText("Наведи камеру на QR-код StreamHelper");
        hint.setTextSize(18);
        hint.setTextColor(0xffedf4fb);
        layout.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setContentDescription("Предпросмотр QR-сканера");
        preview.setBackgroundColor(0xff000000);
        layout.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));
        Button cancel = new Button(this);
        cancel.setText("Отмена");
        cancel.setOnClickListener(v -> finish());
        layout.addView(cancel, new LinearLayout.LayoutParams(-1, -2));
        setContentView(layout);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            hint.setText("Нет разрешения на камеру");
            return;
        }
        scanner = new Scanner();
        scanner.handler.post(scanner::open);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (scanner != null) {
            scanner.stop(null);
            scanner = null;
        }
    }

    private final class Scanner {
        private final HandlerThread thread = new HandlerThread("QR camera");
        private final Handler handler;
        private final AtomicBoolean stopping = new AtomicBoolean();
        private final MultiFormatReader decoder = new MultiFormatReader();
        private CameraDevice camera;
        private CameraCaptureSession session;
        private ImageReader reader;
        private boolean opening;
        private String result;
        private int rotation;
        private long lastFrame;
        private byte[] luminance;
        private int[] pixels;

        Scanner() {
            thread.start();
            handler = new Handler(thread.getLooper());
            Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
            hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
            hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
            decoder.setHints(hints);
        }

        @SuppressLint("MissingPermission")
        private void open() {
            if (stopping.get()) {
                return;
            }
            try {
                CameraManager manager = getSystemService(CameraManager.class);
                String chosen = null;
                Size size = null;
                for (String id : manager.getCameraIdList()) {
                    CameraCharacteristics c = manager.getCameraCharacteristics(id);
                    StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
                    if (sizes == null || sizes.length == 0) {
                        continue;
                    }
                    boolean rear = Objects.equals(c.get(CameraCharacteristics.LENS_FACING), CameraCharacteristics.LENS_FACING_BACK);
                    if (chosen != null && !rear) {
                        continue;
                    }
                    chosen = id;
                    Integer orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    rotation = orientation == null ? 90 : orientation;
                    size = Arrays.stream(sizes).min(Comparator.comparingLong(s ->
                            Math.abs((long) s.getWidth() * s.getHeight() - 1280L * 720))).get();
                    if (rear) {
                        break;
                    }
                }
                if (chosen == null || size == null) {
                    throw new IllegalStateException("Нет доступной камеры");
                }
                reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
                reader.setOnImageAvailableListener(this::frame, handler);
                opening = true;
                manager.openCamera(chosen, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice device) {
                        opening = false;
                        camera = device;
                        if (stopping.get()) {
                            device.close();
                            return;
                        }
                        try {
                            CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                            request.addTarget(reader.getSurface());
                            device.createCaptureSession(Collections.singletonList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                                @Override
                                public void onConfigured(CameraCaptureSession configured) {
                                    if (stopping.get()) {
                                        configured.close();
                                        return;
                                    }
                                    session = configured;
                                    try {
                                        configured.setRepeatingRequest(request.build(), null, handler);
                                    } catch (Exception e) {
                                        fail(e);
                                    }
                                }

                                @Override
                                public void onConfigureFailed(CameraCaptureSession configured) {
                                    configured.close();
                                    fail(new IllegalStateException("Камера не поддерживает режим сканирования"));
                                }
                            }, handler);
                        } catch (Exception e) {
                            fail(e);
                        }
                    }

                    @Override
                    public void onDisconnected(CameraDevice device) {
                        opening = false;
                        camera = device;
                        fail(new IllegalStateException("Камера отключена"));
                        device.close();
                    }

                    @Override
                    public void onError(CameraDevice device, int error) {
                        opening = false;
                        camera = device;
                        fail(new IllegalStateException("Ошибка камеры " + error));
                        device.close();
                    }

                    @Override
                    public void onClosed(CameraDevice device) {
                        camera = null;
                        finishClose();
                    }
                }, handler);
            } catch (Exception e) {
                opening = false;
                fail(e);
            }
        }

        private void frame(ImageReader source) {
            try (Image image = source.acquireLatestImage()) {
                if (image == null || stopping.get() || SystemClock.elapsedRealtime() - lastFrame < 120) {
                    return;
                }
                lastFrame = SystemClock.elapsedRealtime();
                int w = image.getWidth();
                int h = image.getHeight();
                if (luminance == null || luminance.length != w * h) {
                    luminance = new byte[w * h];
                    pixels = new int[w * h];
                }
                Image.Plane plane = image.getPlanes()[0];
                copyLuma(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride(), w, h, luminance);
                try {
                    Result decoded = decoder.decodeWithState(new BinaryBitmap(new HybridBinarizer(
                            new PlanarYUVLuminanceSource(luminance, w, h, 0, 0, w, h, false))));
                    String value = decoded.getText();
                    if (new Pairing(value).remembered) {
                        throw new IllegalArgumentException();
                    }
                    stop(value);
                    return;
                } catch (NotFoundException ignored) {
                } catch (IllegalArgumentException invalid) {
                    runOnUiThread(() -> {
                        if (scanner == this) {
                            hint.setText("Этот QR-код не относится к StreamHelper");
                        }
                    });
                } finally {
                    decoder.reset();
                }
                for (int i = 0; i < luminance.length; i++) {
                    int gray = luminance[i] & 255;
                    pixels[i] = 0xff000000 | gray * 0x010101;
                }
                Bitmap raw = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
                Matrix matrix = new Matrix();
                matrix.postRotate(rotation);
                Bitmap bitmap = Bitmap.createBitmap(raw, 0, 0, w, h, matrix, true);
                if (bitmap != raw) {
                    raw.recycle();
                }
                runOnUiThread(() -> {
                    if (scanner != this || stopping.get()) {
                        bitmap.recycle();
                        return;
                    }
                    preview.setImageBitmap(bitmap);
                    preview.setContentDescription("Камера QR-сканера активна");
                });
            } catch (Exception e) {
                if (!stopping.get()) {
                    fail(e);
                }
            }
        }

        private void fail(Exception e) {
            Log.e("StreamHelper", "QR scanner", e);
            runOnUiThread(() -> {
                if (scanner == this) {
                    hint.setText("Не удалось открыть камеру: " + e.getMessage());
                }
            });
            stop(null);
        }

        private void stop(String value) {
            if (!stopping.compareAndSet(false, true)) {
                return;
            }
            result = value;
            handler.post(() -> {
                if (session != null) {
                    session.close();
                    session = null;
                }
                if (camera != null) {
                    camera.close();
                } else if (!opening) {
                    finishClose();
                }
            });
        }

        private void finishClose() {
            if (reader != null) {
                reader.close();
                reader = null;
            }
            if (result != null) {
                runOnUiThread(() -> {
                    if (scanner == this && !isFinishing()) {
                        setResult(RESULT_OK, new Intent().putExtra(RESULT, result));
                        finish();
                    }
                });
            }
            thread.quitSafely();
        }
    }

    static void copyLuma(ByteBuffer src, int rowStride, int pixelStride, int width, int height, byte[] dst) {
        int base = src.position();
        for (int y = 0; y < height; y++) {
            int row = base + y * rowStride;
            if (pixelStride == 1) {
                src.position(row);
                src.get(dst, y * width, width);
            } else {
                for (int x = 0; x < width; x++) {
                    dst[y * width + x] = src.get(row + x * pixelStride);
                }
            }
        }
    }
}
