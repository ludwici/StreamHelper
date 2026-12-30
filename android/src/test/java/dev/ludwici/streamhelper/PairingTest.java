package dev.ludwici.streamhelper;

import static org.junit.Assert.*;
import org.junit.Test;

public class PairingTest {
    @Test
    public void decodesDesktopMatrix() throws Exception {
        String bits = System.getenv("STREAMHELPER_QR_FIXTURE");
        org.junit.Assume.assumeNotNull(bits);
        int size = (int) Math.sqrt(bits.length());
        com.google.zxing.common.BitMatrix matrix = new com.google.zxing.common.BitMatrix(size);
        for (int i = 0; i < bits.length(); i++) {
            if (bits.charAt(i) == '1') {
                matrix.set(i % size, i / size);
            }
        }
        String text = new com.google.zxing.qrcode.decoder.Decoder().decode(matrix).getText();
        Pairing pairing = new Pairing(text);
        assertArrayEquals(new String[]{"192.168.1.2", "10.0.0.1"}, pairing.hosts);
        assertEquals("A".repeat(64), pairing.fingerprint);
        assertEquals("B".repeat(32), pairing.secret);
        assertFalse(pairing.remembered);
        Pairing saved = new Pairing(pairing.remember("192.168.1.3", "C".repeat(32)));
        assertTrue(saved.remembered);
        assertArrayEquals(new String[]{"192.168.1.3"}, saved.hosts);
        assertEquals("C".repeat(32), saved.secret);
    }

    @Test
    public void acceptsLocalQrOnly() {
        String key = ":" + "A".repeat(64) + ":" + "B".repeat(32);
        assertEquals(2, new Pairing("SH4:10.0.0.2,192.168.1.5" + key).hosts.length);
        for (String bad : new String[]{"", "https://example.com", "SH4:127.0.0.1", "SH4:10.0.0.256", "SH4:172.32.0.1", "SH4:10.0.0.1,8.8.8.8"}) {
            assertThrows(IllegalArgumentException.class, () -> new Pairing(bad + key));
        }
    }
}
