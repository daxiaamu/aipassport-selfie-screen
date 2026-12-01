package io.aipassport.selfie;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;

public final class SecureRecordsTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] KEY = HEX.parseHex("000102030405060708090a0b0c0d0e0f");

    // Generated independently with Python cryptography AESGCM using the firmware wire format.
    private static final String PHONE_HELLO = "000000126280c9f28845ef8e53c05158c06ecb52ecbc";
    private static final String PHONE_FRAME = "00000016364a422ffc3b48e2e3657ff088592c9aae0b97a528d8";
    private static final String DEVICE_READY = "0000001290d8ce4c68a8546d6b5a3cf550d4f57d8635";
    private static final String DEVICE_SHUTTER = "00000012b6b1bc48962981c1a298c04c77cb7bad352f";

    private static DataInputStream source(String records) {
        return new DataInputStream(new ByteArrayInputStream(HEX.parseHex(records)));
    }

    private static void expect(byte[] actual, String expected) {
        if (!Arrays.equals(actual, HEX.parseHex(expected))) throw new AssertionError(HEX.formatHex(actual));
    }

    private static void reject(SecureRecords records, String message) throws Exception {
        try {
            records.read(source(message));
            throw new AssertionError("Unauthenticated message was accepted");
        } catch (GeneralSecurityException expected) {
            // Invalid authentication or sequence.
        }
    }

    public static void main(String[] args) throws Exception {
        SecureRecords records = new SecureRecords(KEY);
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(raw);
        records.write(output, HEX.parseHex("0101"));
        records.write(output, HEX.parseHex("022affd8ffd9"));
        expect(raw.toByteArray(), PHONE_HELLO + PHONE_FRAME);

        DataInputStream input = source(DEVICE_READY + DEVICE_SHUTTER);
        expect(records.read(input), "8001");
        expect(records.read(input), "8207");
        reject(records, DEVICE_SHUTTER);
        reject(new SecureRecords(KEY), DEVICE_READY.substring(0, DEVICE_READY.length() - 2) + "00");
        reject(new SecureRecords(KEY), PHONE_HELLO);

        byte[] client = HEX.parseHex("101112131415161718191a1b1c1d1e1f");
        byte[] serverFirst = HEX.parseHex("202122232425262728292a2b2c2d2e2f");
        byte[] serverNext = HEX.parseHex("303132333435363738393a3b3c3d3e3f");
        byte[] firstKey = SecureRecords.resumeKey(KEY, client, serverFirst);
        byte[] nextKey = SecureRecords.resumeKey(KEY, client, serverNext);
        expect(firstKey, "39dd07b773f95531a66661ae0fceb4a7");
        expect(nextKey, "885ffa7ab31a65962a8632def62335bc");
        expect(SecureRecords.resumeKey(KEY, serverNext, serverFirst), "80e1a9338eea9846ef6d0bb10b410589");
        String firstResumedPong = "0000001233a0d95b95ac22c077270f98724a85ab9a96";
        String nextResumedPong = "00000012e1ada62dad8459c2d7c654ea402a4e49f06d";
        expect(new SecureRecords(firstKey).read(source(firstResumedPong)), "0507");
        expect(new SecureRecords(nextKey).read(source(nextResumedPong)), "0507");
        reject(new SecureRecords(nextKey), firstResumedPong);
        reject(new SecureRecords(KEY), firstResumedPong);

        byte[] cancellation = SecureRecords.cancelToken(KEY);
        expect(cancellation, "c8216877a51207ac5d8f7def");
        if (Arrays.equals(cancellation, SecureRecords.cancelToken(nextKey))) {
            throw new AssertionError("Cancellation token was reused across sessions");
        }

        try {
            new SecureRecords(KEY).read(source("00000014"));
            throw new AssertionError("Oversized device record was accepted");
        } catch (IOException expected) {
            if (!"Invalid device record length".equals(expected.getMessage())) throw expected;
        }
        System.out.println("PASS: encrypted control records, size limits, replay rejection, and cancellation");
    }
}
