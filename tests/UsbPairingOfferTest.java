package io.aipassport.selfie;

import java.nio.charset.StandardCharsets;

public final class UsbPairingOfferTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Unexpected USB pairing data");
    }

    public static void main(String[] args) throws Exception {
        var serial = new Esp32C3Flasher.Serial() {
            private byte[] response;
            private int position;

            @Override public void lines(int value) { throw new AssertionError("Pairing should not reset the board"); }

            @Override public void write(byte[] packet) {
                String command = new String(packet, StandardCharsets.US_ASCII);
                check(command.matches("\\nPASSPORT-PAIR [0-9a-f]{32}\\n"));
                String nonce = command.substring("\nPASSPORT-PAIR ".length(), command.length() - 1);
                response = ("boot log\r\n" + "x".repeat(140) + "\n"
                        + "PASSPORT-PAIR " + "f".repeat(32) + " 02:00:00:00:00:01 123456\n"
                        + "PASSPORT-PAIR " + nonce + " 02:00:00:00:00:02 012345\r\n")
                        .getBytes(StandardCharsets.US_ASCII);
                position = 0;
            }

            @Override public int read(byte[] buffer, int timeout) {
                int count = Math.min(7, response.length - position);
                System.arraycopy(response, position, buffer, 0, count);
                position += count;
                return count;
            }
        };
        UsbPairingOffer offer = UsbPairingOffer.read(serial);
        check(offer.address().equals("02:00:00:00:00:02"));
        check(offer.passkey().equals("012345"));
        System.out.println("PASS: USB pairing rejects stale replies and accepts a fragmented current response");
    }
}
