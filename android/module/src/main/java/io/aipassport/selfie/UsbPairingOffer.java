package io.aipassport.selfie;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

record UsbPairingOffer(String address, String passkey) {
    private static final Pattern REPLY = Pattern.compile(
            "PASSPORT-PAIR ([0-9a-f]{32}) ((?:[0-9A-F]{2}:){5}[0-9A-F]{2}) ([0-9]{6})");

    static UsbPairingOffer read(Esp32C3Flasher.Serial serial) throws IOException {
        byte[] challenge = new byte[16];
        new SecureRandom().nextBytes(challenge);
        String nonce = HexFormat.of().formatHex(challenge);
        byte[] request = ("\nPASSPORT-PAIR " + nonce + "\n").getBytes(StandardCharsets.US_ASCII);
        long nextRequest = 0;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        var line = new ByteArrayOutputStream(96);
        boolean overflow = false;
        byte[] buffer = new byte[64];
        while (System.nanoTime() < deadline) {
            long now = System.nanoTime();
            if (now >= nextRequest) {
                serial.write(request);
                nextRequest = now + TimeUnit.MILLISECONDS.toNanos(750);
            }
            int size = serial.read(buffer, 250);
            for (int i = 0; i < size; i++) {
                int value = buffer[i] & 255;
                if (value == '\n') {
                    if (!overflow) {
                        UsbPairingOffer offer = parse(line.toString(StandardCharsets.US_ASCII), nonce);
                        if (offer != null) return offer;
                    }
                    line.reset();
                    overflow = false;
                } else if (value != '\r') {
                    if (line.size() < 96) line.write(value);
                    else overflow = true;
                }
            }
        }
        throw new IOException("胸牌未返回 USB 配对信息。请等胸牌启动后再试。");
    }

    private static UsbPairingOffer parse(String line, String nonce) {
        var reply = REPLY.matcher(line);
        if (!reply.matches() || !nonce.equals(reply.group(1))) return null;
        return new UsbPairingOffer(reply.group(2), reply.group(3));
    }
}
