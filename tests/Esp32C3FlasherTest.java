package io.aipassport.selfie;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HexFormat;

public final class Esp32C3FlasherTest {
    private static final int APP = 0x10000;
    private static final int NVS = 0x9000;
    private static final int NVS_SIZE = 0x6000;

    private static final class Rom implements Esp32C3Flasher.Serial {
        final byte[] flash = new byte[0x20000];
        final ArrayDeque<Byte> responses = new ArrayDeque<>();
        int writes;
        int start;
        int blocks;
        int written;
        int flags;
        int lastLines;
        boolean corrupt;

        @Override public void lines(int value) { lastLines = value; }

        @Override public int read(byte[] buffer, int timeout) {
            int length = Math.min(11, responses.size());
            for (int i = 0; i < length; i++) buffer[i] = responses.removeFirst();
            return length;
        }

        @Override public void write(byte[] packet) {
            var raw = new ByteArrayOutputStream();
            check((packet[0] & 255) == 0xc0 && (packet[packet.length - 1] & 255) == 0xc0);
            for (int i = 1; i < packet.length - 1; i++) {
                int value = packet[i] & 255;
                if (value == 0xdb) value = (packet[++i] & 255) == 0xdc ? 0xc0 : 0xdb;
                raw.write(value);
            }
            var command = ByteBuffer.wrap(raw.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
            check(command.get() == 0);
            int opcode = command.get() & 255;
            int payload = command.getShort() & 65535;
            int checksum = command.getInt();
            check(command.remaining() == payload);
            byte[] body = new byte[0];
            int value = 0;
            switch (opcode) {
                case 0x08 -> check(command.getInt() == 0x20120707);
                case 0x14 -> body = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(flags).putInt(12, 5).array();
                case 0x0a -> {
                    if (command.getInt() == 0x60002058) value = 0x1740ef;
                }
                case 0x09, 0x0b, 0x0d -> { }
                case 0x02 -> {
                    int length = command.getInt();
                    blocks = command.getInt();
                    check(command.getInt() == 1024 && blocks == (length + 1023) / 1024);
                    start = command.getInt();
                    check(command.getInt() == 0 && (start == 0 || start == APP));
                    Arrays.fill(flash, start, start + blocks * 1024, (byte) 0xff);
                    writes++;
                }
                case 0x03 -> {
                    check(command.getInt() == 1024 && command.getInt() == written && written < blocks);
                    check(command.getInt() == 0 && command.getInt() == 0);
                    int expected = 0xef;
                    int address = start + written++ * 1024;
                    for (int i = 0; i < 1024; i++) {
                        byte b = command.get();
                        expected ^= b & 255;
                        flash[address + i] = b;
                    }
                    check(expected == checksum);
                    if (corrupt) flash[address + 25] ^= 1;
                }
                case 0x13 -> {
                    int offset = command.getInt();
                    int length = command.getInt();
                    body = hash(Arrays.copyOfRange(flash, offset, offset + length)).getBytes(StandardCharsets.US_ASCII);
                }
                default -> throw new AssertionError("Unexpected command " + opcode);
            }
            byte[] response = ByteBuffer.allocate(10 + body.length).order(ByteOrder.LITTLE_ENDIAN)
                    .put((byte) 1).put((byte) opcode).putShort((short) (body.length + 2)).putInt(value).put(body).array();
            enqueue(response);
            if (opcode == 0x08) enqueue(response);
        }

        private void enqueue(byte[] response) {
            responses.add((byte) 0xc0);
            for (byte b : response) {
                int value = b & 255;
                if (value == 0xc0 || value == 0xdb) {
                    responses.add((byte) 0xdb);
                    responses.add((byte) (value == 0xc0 ? 0xdc : 0xdd));
                } else responses.add(b);
            }
            responses.add((byte) 0xc0);
        }
    }

    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes)); }
        catch (Exception error) { throw new AssertionError(error); }
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static void reject(Rom rom, byte[] image, byte[] table, String detail, int writes) throws Exception {
        try {
            new Esp32C3Flasher(rom).flash(image, table, false, ignored -> {});
            throw new AssertionError("Expected flash failure");
        } catch (IOException expected) {
            check(expected.getMessage().contains(detail) && rom.writes == writes);
        }
    }

    public static void main(String[] args) throws Exception {
        byte[] image = new byte[1453];
        image[0] = (byte) 0xe9;
        image[12] = 5;
        image[21] = (byte) 0xc0;
        image[40] = (byte) 0xdb;
        byte[] table = new byte[] {(byte) 0xaa, 0x50, 12};
        Rom rom = new Rom();
        int partitions = 0x8000;
        System.arraycopy(table, 0, rom.flash, partitions, table.length);
        Arrays.fill(rom.flash, NVS, NVS + NVS_SIZE, (byte) 0x5c);
        String nvs = hash(Arrays.copyOfRange(rom.flash, NVS, NVS + NVS_SIZE));
        check(new Esp32C3Flasher(rom).flash(image, table, false, ignored -> {}));
        check(rom.writes == 1 && rom.start == APP && rom.written == 2 && rom.lastLines == 0);
        check(Arrays.equals(image, Arrays.copyOfRange(rom.flash, APP, APP + image.length)));
        check(nvs.equals(hash(Arrays.copyOfRange(rom.flash, NVS, NVS + NVS_SIZE))));

        reject(new Rom(), image, table, "分区", 0);
        Rom secure = new Rom();
        secure.flags = 1;
        reject(secure, image, table, "安全启动", 0);
        Rom corrupt = new Rom();
        System.arraycopy(table, 0, corrupt.flash, partitions, table.length);
        corrupt.corrupt = true;
        reject(corrupt, image, table, "校验失败", 1);

        Rom firstInstall = new Rom();
        check(new Esp32C3Flasher(firstInstall).flash(image, table, true, ignored -> {}));
        check(firstInstall.writes == 1 && firstInstall.start == 0);
        System.out.println("PASS: USB ROM framing, writes, verification, protected settings, and full install");
    }
}
