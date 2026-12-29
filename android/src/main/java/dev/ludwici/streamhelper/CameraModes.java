package dev.ludwici.streamhelper;

import android.content.Context;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.*;
import android.util.Range;
import android.util.Size;
import java.util.*;

final class CameraModes {
    static final int BASE_COUNT = 18;
    static final int ALL = (1 << BASE_COUNT) - 1;
    final Profile[] profiles = new Profile[BASE_COUNT];

    static final class Profile {
        final String camera, encoder;
        final Range<Integer> range;
        final CameraCharacteristics characteristics;
        Profile(String camera, String encoder, Range<Integer> range, CameraCharacteristics characteristics) {
            this.camera = camera;
            this.encoder = encoder;
            this.range = range;
            this.characteristics = characteristics;
        }
    }

    static int base(int mode) { return mode % BASE_COUNT; }
    static int width(int mode) { return new int[]{640, 1280, 1920}[base(mode) / 6]; }
    static int height(int mode) { return new int[]{480, 720, 1080}[base(mode) / 6]; }
    static int fps(int mode) { return new int[]{15, 30, 60}[base(mode) / 2 % 3]; }

    int mask() {
        int result = 0;
        for (int i = 0; i < profiles.length; i++) {
            if (profiles[i] != null) {
                result |= 1 << i;
            }
        }
        return result;
    }

    static boolean supported(int mask, int mode) {
        return mode >= 0 && mode < 36 && (mask & (1 << base(mode))) != 0;
    }

    static int nearest(int mask, int target) {
        int best = -1, score = Integer.MAX_VALUE;
        for (int i = 0; i < BASE_COUNT; i++) {
            if (!supported(mask, i)) {
                continue;
            }
            int d = (i % 2 != target % 2 ? 100 : 0)
                    + Math.abs(i / 6 - base(target) / 6) * 10
                    + Math.abs(i / 2 % 3 - base(target) / 2 % 3) * 2
                    + (fps(i) > fps(target) ? 1 : 0);
            if (d < score) {
                score = d;
                best = i;
            }
        }
        return best < 0 ? -1 : best + (target >= 18 ? 18 : 0);
    }

    static CameraModes discover(Context context) throws CameraAccessException {
        CameraModes result = new CameraModes();
        CameraManager manager = context.getSystemService(CameraManager.class);
        MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics c = manager.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            if (!Objects.equals(facing, CameraCharacteristics.LENS_FACING_FRONT) && !Objects.equals(facing, CameraCharacteristics.LENS_FACING_BACK)) {
                continue;
            }
            int lens = facing == CameraCharacteristics.LENS_FACING_FRONT ? 1 : 0;
            StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Range<Integer>[] ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            Size[] sizes = map == null ? null : map.getOutputSizes(MediaCodec.class);
            if (sizes == null || ranges == null) {
                continue;
            }
            for (int mode = lens; mode < BASE_COUNT; mode += 2) {
                if (result.profiles[mode] != null) {
                    continue;
                }
                int w = width(mode), h = height(mode), fps = fps(mode);
                Size size = new Size(w, h);
                if (!Arrays.asList(sizes).contains(size) || map.getOutputMinFrameDuration(MediaCodec.class, size) * fps > 1_030_000_000L) {
                    continue;
                }
                Range<Integer> range = null;
                for (Range<Integer> r : ranges) {
                    if (r.getUpper() >= fps && (range == null || r.getUpper() < range.getUpper()
                            || (r.getUpper().equals(range.getUpper()) && r.getLower() < range.getLower()))) {
                        range = r;
                    }
                }
                if (range == null) {
                    continue;
                }
                for (MediaCodecInfo codec : codecs) {
                    if (!codec.isEncoder() || !codec.isHardwareAccelerated() || !Arrays.asList(codec.getSupportedTypes()).contains("video/avc")) {
                        continue;
                    }
                    try {
                        MediaCodecInfo.CodecCapabilities caps = codec.getCapabilitiesForType("video/avc");
                        if (Arrays.stream(caps.colorFormats).anyMatch(f -> f == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                                && caps.getVideoCapabilities().areSizeAndRateSupported(w, h, fps)) {
                            result.profiles[mode] = new Profile(id, codec.getName(), range, c);
                            break;
                        }
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        }
        return result;
    }
}
