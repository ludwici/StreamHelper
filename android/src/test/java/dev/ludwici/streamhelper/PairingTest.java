package dev.ludwici.streamhelper;

import static org.junit.Assert.*;
import org.junit.Test;

public class PairingTest {
    @Test
    public void acceptsLocalQrOnly() {
        String key = ":" + "A".repeat(64) + ":" + "B".repeat(32);
        assertEquals(2, new Pairing("SH2:10.0.0.2,192.168.1.5" + key).hosts.length);
        for (String bad : new String[]{"", "https://example.com", "SH2:127.0.0.1", "SH2:10.0.0.256", "SH2:172.32.0.1", "SH2:10.0.0.1,8.8.8.8"}) {
            assertThrows(IllegalArgumentException.class, () -> new Pairing(bad + key));
        }
    }
}
