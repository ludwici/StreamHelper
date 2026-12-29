package dev.ludwici.streamhelper;

import android.annotation.SuppressLint;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.*;
import android.os.*;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;

final class CameraStream implements AutoCloseable {
    private final StreamService owner;
    private final Handler handler;
    private MediaCodec encoder;
    private Surface input;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private boolean closed;
    private byte[] config;
    private boolean skip = true;

    CameraStream(StreamService owner, Handler handler) {
        this.owner = owner;
        this.handler = handler;
    }

    @SuppressLint("MissingPermission")
    void start(int mode) throws Exception {
        CameraManager manager = owner.getSystemService(CameraManager.class);
        int lens = mode % 2 == 0 ? CameraCharacteristics.LENS_FACING_BACK : CameraCharacteristics.LENS_FACING_FRONT;
        int w = new int[]{640, 1280, 1920}[mode / 6];
        int h = new int[]{480, 720, 1080}[mode / 6];
        int fps = new int[]{15, 30, 60}[mode / 2 % 3];
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            if (!Objects.equals(c.get(CameraCharacteristics.LENS_FACING), lens)) {
                continue;
            }
            StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size size = new Size(w, h);
            if (map == null || !Arrays.asList(map.getOutputSizes(MediaCodec.class)).contains(size)) {
                continue;
            }
            if (map.getOutputMinFrameDuration(MediaCodec.class, size) * fps > 1_030_000_000L) {
                continue;
            }
            Range<Integer> best = null;
            for (Range<Integer> r : c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)) {
                if (r.getUpper() == fps && (best == null || r.getLower() > best.getLower())) {
                    best = r;
                }
            }
            if (best == null && fps == 15) {
                for (Range<Integer> r : c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)) {
                    if (r.contains(fps) && (best == null || r.getUpper() < best.getUpper())) {
                        best = r;
                    }
                }
            }
            if (best == null) {
                continue;
            }
            Range<Integer> range = best;
            configure(w, h, fps);
            manager.openCamera(id, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice device) {
                    if (closed) {
                        device.close();
                        return;
                    }
                    camera = device;
                    try {
                        CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        request.addTarget(input);
                        request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range);
                        device.createCaptureSession(Collections.singletonList(input), new CameraCaptureSession.StateCallback() {
                            public void onConfigured(CameraCaptureSession s) {
                                if (closed) {
                                    s.close();
                                    return;
                                }
                                session = s;
                                try {
                                    owner.ready(mode, w + " × " + h + "   •   до " + fps + " FPS");
                                    s.setRepeatingRequest(request.build(), null, handler);
                                } catch (Exception e) {
                                    fail(e);
                                }
                            }

                            public void onConfigureFailed(CameraCaptureSession s) {
                                fail(new IOException("Режим недоступен"));
                            }
                        }, handler);
                    } catch (Exception e) {
                        fail(e);
                    }
                }

                public void onDisconnected(CameraDevice device) {
                    device.close();
                    fail(new IOException("Камера отключена"));
                }

                public void onError(CameraDevice device, int error) {
                    device.close();
                    fail(new IOException("Ошибка камеры " + error));
                }
            }, handler);
            return;
        }
        throw new IOException("Режим недоступен. Попробуй 720p / 30 FPS");
    }

    private void fail(Exception e) {
        if (!closed) {
            owner.fail(e);
        }
    }

    private void configure(int w, int h, int fps) throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(900000, w * h * fps / 7));
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        for (MediaCodecInfo codec : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (codec.isEncoder() && codec.isHardwareAccelerated() && Arrays.asList(codec.getSupportedTypes()).contains("video/avc")
                    && codec.getCapabilitiesForType("video/avc").getVideoCapabilities().areSizeAndRateSupported(w, h, fps)) {
                encoder = MediaCodec.createByCodecName(codec.getName());
                break;
            }
        }
        if (encoder == null) {
            throw new IOException("Нет аппаратного H.264 для этого режима");
        }
        encoder.setCallback(new MediaCodec.Callback() {
            public void onInputBufferAvailable(MediaCodec codec, int index) {}
            public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                fail(e);
            }

            public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                if (closed) {
                    return;
                }
                java.io.ByteArrayOutputStream data = new java.io.ByteArrayOutputStream();
                for (String key : new String[]{"csd-0", "csd-1"}) {
                    ByteBuffer bytes = format.getByteBuffer(key);
                    if (bytes != null) {
                        byte[] part = new byte[bytes.remaining()];
                        bytes.get(part);
                        data.write(part, 0, part.length);
                    }
                }
                config = data.toByteArray();
            }

            public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                if (closed) {
                    return;
                }
                try {
                    if (info.size == 0) {
                        return;
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        if (config == null || config.length == 0) {
                            config = new byte[info.size];
                            codec.getOutputBuffer(index).get(config);
                        }
                        return;
                    }
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (skip && !key) {
                        return;
                    }
                    int prefix = key && config != null ? config.length : 0;
                    byte[] packet = new byte[prefix + info.size];
                    if (prefix > 0) {
                        System.arraycopy(config, 0, packet, 0, prefix);
                    }
                    codec.getOutputBuffer(index).get(packet, prefix, info.size);
                    skip = !owner.send(packet);
                    if (skip) {
                        sync();
                    }
                } catch (Exception e) {
                    fail(e);
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
            }
        }, handler);
        encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        input = encoder.createInputSurface();
        encoder.start();
    }

    void sync() {
        if (closed || encoder == null) {
            return;
        }
        skip = true;
        Bundle options = new Bundle();
        options.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        try {
            encoder.setParameters(options);
        } catch (IllegalStateException ignored) {
        }
    }

    @Override
    public void close() {
        closed = true;
        if (session != null) {
            session.close();
        }
        if (camera != null) {
            camera.close();
        }
        if (encoder != null) {
            encoder.release();
        }
        if (input != null) {
            input.release();
        }
    }
}
