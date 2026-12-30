package dev.ludwici.streamhelper;

import java.util.Arrays;

final class Pairing {
    final String[] hosts;
    final String fingerprint;
    final String secret;
    final boolean remembered;

    Pairing(String value) {
        if (value == null || value.length() > 512) {
            throw new IllegalArgumentException();
        }
        String[] fields = value.split(":", -1);
        if (fields.length != 4 || !("SH4".equals(fields[0]) || "SHR".equals(fields[0])) || !fields[2].matches("[0-9A-F]{64}") || !fields[3].matches("[0-9A-F]{32}")) {
            throw new IllegalArgumentException();
        }
        remembered = "SHR".equals(fields[0]);
        hosts = fields[1].split(",", -1);
        if (hosts.length > 16) {
            throw new IllegalArgumentException();
        }
        for (String host : hosts) {
            String[] parts = host.split("[.]", -1);
            if (parts.length != 4 || !Arrays.stream(parts).allMatch(p -> p.matches("0|[1-9][0-9]{0,2}") && Integer.parseInt(p) < 256)) {
                throw new IllegalArgumentException();
            }
            int second = Integer.parseInt(parts[1]);
            if (!("10".equals(parts[0]) || ("192".equals(parts[0]) && second == 168) || ("172".equals(parts[0]) && second >= 16 && second <= 31))) {
                throw new IllegalArgumentException();
            }
        }
        fingerprint = fields[2];
        secret = fields[3];
    }

    String remember(String host, String token) {
        // Only the address actually authenticated by TLS is used as the last known address.
        return "SHR:" + host + ":" + fingerprint + ":" + token;
    }
}
