package dev.ludwici.streamhelper;

import android.annotation.SuppressLint;
import android.hardware.camera2.*;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.graphics.Rect;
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
    void start(int mode, CameraModes.Profile profile) throws Exception {
        int w = CameraModes.width(mode), h = CameraModes.height(mode), fps = CameraModes.fps(mode);
        CameraManager manager = owner.getSystemService(CameraManager.class);
        configure(w, h, fps, profile.encoder);
        manager.openCamera(profile.camera, new CameraDevice.StateCallback() {
            public void onOpened(CameraDevice device) {
                if (closed) {
                    device.close();
                    return;
                }
                camera = device;
                try {
                    CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                    request.addTarget(input);
                    request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                    request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, profile.range);
                    Integer regions = profile.characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
                    Rect sensor = profile.characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                    if (regions != null && regions > 0 && sensor != null) {
                        Rect center = new Rect(sensor);
                        center.inset(sensor.width() / 5, sensor.height() / 5);
                        request.set(CaptureRequest.CONTROL_AE_REGIONS, new MeteringRectangle[]{
                                new MeteringRectangle(center, MeteringRectangle.METERING_WEIGHT_MAX)});
                    }
                    SessionConfiguration configuration = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                            Collections.singletonList(new OutputConfiguration(input)), task -> handler.post(task),
                            new CameraCaptureSession.StateCallback() {
                        public void onConfigured(CameraCaptureSession s) {
                            if (closed) {
                                s.close();
                                return;
                            }
                            session = s;
                            try {
                                s.setRepeatingRequest(request.build(), null, handler);
                                Integer orientation = profile.characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
                                owner.ready(mode, orientation == null ? 90 : orientation, w + " × " + h + "   •   до " + fps + " FPS");
                            } catch (Exception e) {
                                fail(e);
                            }
                        }

                        public void onConfigureFailed(CameraCaptureSession s) {
                            s.close();
                            fail(new IOException("Камера отклонила режим"));
                        }
                    });
                    configuration.setSessionParameters(request.build());
                    device.createCaptureSession(configuration);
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
    }

    private void fail(Exception e) {
        if (!closed) {
            owner.captureFailed(this, e);
        }
    }

    private void configure(int w, int h, int fps, String codecName) throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        encoder = MediaCodec.createByCodecName(codecName);
        MediaCodecInfo.CodecCapabilities caps = encoder.getCodecInfo().getCapabilitiesForType("video/avc");
        Range<Integer> bitrates = caps.getVideoCapabilities().getBitrateRange();
        int targetBitrate = Math.max(1_200_000, w * h * fps / 4);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrates.clamp(targetBitrate));
        if (caps.getEncoderCapabilities().isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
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
