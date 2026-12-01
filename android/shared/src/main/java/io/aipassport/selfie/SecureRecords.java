package io.aipassport.selfie;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class SecureRecords {
    private static final int TAG_BYTES = 16;
    private static final byte[] RESUME_DOMAIN = "AI Passport reconnect v1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CANCEL_DOMAIN = "AI Passport cancel v1".getBytes(StandardCharsets.US_ASCII);
    private final SecretKeySpec key;
    private long received;
    private long sent;

    SecureRecords(byte[] key) {
        this.key = new SecretKeySpec(key, "AES");
    }

    static byte[] resumeKey(byte[] key, byte[] clientNonce, byte[] serverNonce) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        mac.update(RESUME_DOMAIN);
        mac.update(clientNonce);
        return Arrays.copyOf(mac.doFinal(serverNonce), 16);
    }

    static byte[] cancelToken(byte[] key) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return Arrays.copyOf(mac.doFinal(CANCEL_DOMAIN), 12);
    }

    byte[] read(DataInputStream input) throws IOException, GeneralSecurityException {
        int length = input.readInt();
        if (length <= TAG_BYTES || length > TAG_BYTES + 3) {
            throw new IOException("Invalid device record length");
        }
        byte[] encrypted = new byte[length];
        input.readFully(encrypted);
        return cipher(Cipher.DECRYPT_MODE, 2, received++, length).doFinal(encrypted);
    }

    void write(DataOutputStream output, byte[] message) throws IOException, GeneralSecurityException {
        int length = message.length + TAG_BYTES;
        byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, 1, sent++, length).doFinal(message);
        output.writeInt(length);
        output.write(encrypted);
        output.flush();
    }

    private Cipher cipher(int mode, int direction, long sequence, int length) throws GeneralSecurityException {
        byte[] nonce = ByteBuffer.allocate(12).putInt(direction).putLong(sequence).array();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
        cipher.updateAAD(ByteBuffer.allocate(4).putInt(length).array());
        return cipher;
    }
}
