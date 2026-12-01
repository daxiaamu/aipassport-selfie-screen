package io.aipassport.selfie;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

final class HotspotCredentials {
    private HotspotCredentials() {}

    static byte[] encode(String name, String password, int port, byte[] key) {
        byte[] ssid = name.getBytes(StandardCharsets.UTF_8);
        byte[] pass = password.getBytes(StandardCharsets.UTF_8);
        if (ssid.length < 1 || ssid.length > 32 || pass.length < 8 || pass.length > 63
                || port < 1024 || port > 65535 || key.length != 16
                || name.indexOf(0) >= 0 || password.indexOf(0) >= 0) {
            throw new IllegalArgumentException("Invalid phone hotspot parameters");
        }
        return ByteBuffer.allocate(5 + key.length + ssid.length + pass.length).put((byte) Wire.VERSION)
                .put((byte) ssid.length).put((byte) pass.length).putShort((short) port)
                .put(key).put(ssid).put(pass).array();
    }
}
