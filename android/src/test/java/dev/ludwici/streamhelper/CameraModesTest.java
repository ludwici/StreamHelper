package dev.ludwici.streamhelper;

import static org.junit.Assert.*;
import org.junit.Test;

public class CameraModesTest {
    @Test
    public void validatesSavedVideoMode() {
        for (int mode = 0; mode < 36; mode++) {
            assertEquals(mode, VideoPreferences.validMode(mode));
        }
        assertEquals(VideoPreferences.DEFAULT_MODE, VideoPreferences.validMode(-1));
        assertEquals(VideoPreferences.DEFAULT_MODE, VideoPreferences.validMode(36));
        assertEquals(VideoPreferences.DEFAULT_MODE, VideoPreferences.validMode(Integer.MAX_VALUE));
    }

    @Test
    public void preservesOrientationAndSelectsSupportedMode() {
        int mask = (1 << 9) | (1 << 15);
        assertEquals(27, CameraModes.nearest(mask, 29));
        assertEquals(33, CameraModes.nearest(mask, 35));
        assertFalse(CameraModes.supported(mask, 29));
        assertTrue(CameraModes.supported(mask, 27));
        assertEquals(1280, CameraModes.width(27));
        assertEquals(30, CameraModes.fps(27));
        assertEquals(-1, CameraModes.nearest(0, 8));
    }
}
