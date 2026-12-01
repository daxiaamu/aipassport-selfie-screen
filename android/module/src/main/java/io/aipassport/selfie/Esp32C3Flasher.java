package io.aipassport.selfie;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class Esp32C3Flasher {
    interface Serial {
        void lines(int value) throws IOException;
        void write(byte[] packet) throws IOException;
        int read(byte[] buffer, int timeoutMs) throws IOException;
    }

    private static final int FLASH_SIZE = 8 * 1024 * 1024;
    private static final int BLOCK = 1024;
    private static final int APP = 0x10000;
    private static final int PARTITIONS = 0x8000;
    private static final int NVS = 0x9000;
    private static final int NVS_SIZE = 0x6000;
    private static final int CHIP_ID = 5;
    private static final int SECURE_BOOT = 1;
    private static final int SECURE_DOWNLOAD = 1 << 2;
    private static final int FLASH_BEGIN = 0x02;
    private static final int FLASH_DATA = 0x03;
    private static final int SYNC = 0x08;
    private static final int WRITE_REG = 0x09;
    private static final int READ_REG = 0x0a;
    private static final int SPI_PARAMS = 0x0b;
    private static final int SPI_ATTACH = 0x0d;
    private static final int FLASH_MD5 = 0x13;
    private static final int SECURITY_INFO = 0x14;
    private static final int END = 0xc0;
    private static final int ESC = 0xdb;
    private static final int SPI = 0x60002000;

    private final Serial serial;
    private final byte[] transfer = new byte[64];
    private int transferPosition;
    private int transferLength;

    Esp32C3Flasher(Serial serial) {
        this.serial = serial;
    }

    boolean flash(byte[] image, byte[] partitions, boolean full, Consumer<String> progress)
            throws IOException, InterruptedException {
        int offset = full ? 0 : APP;
        if (image.length <= 24 || image.length > FLASH_SIZE - offset || (image[0] & 255) != 0xe9
                || image[12] != CHIP_ID || image[13] != 0 || partitions.length == 0 || partitions.length > 0x1000) {
            throw new IOException("内置固件格式无效。");
        }

        progress.accept("正在连接 ESP32-C3 下载模式…");
        boolean erasing = false;
        try {
            sync();
            ByteBuffer security = command(SECURITY_INFO, new byte[0], 0, 20, 3000).body();
            int flags = security.getInt();
            int cryptCount = security.get(4) & 255;
            if (security.getInt(12) != CHIP_ID) throw new IOException("USB 设备的芯片型号不是 ESP32-C3。");
            if ((flags & (SECURE_BOOT | SECURE_DOWNLOAD)) != 0 || (Integer.bitCount(cryptCount) & 1) != 0) {
                throw new IOException("胸牌启用了安全启动、Flash 加密或受限下载。");
            }
            command(SPI_ATTACH, words(0, 0), 0, 0, 3000);
            checkFlashSize();
            command(SPI_PARAMS, words(0, FLASH_SIZE, 65536, 4096, 256, 65535), 0, 0, 3000);
            String nvs = null;
            if (!full) {
                if (!digest(PARTITIONS, partitions.length).equals(md5(partitions))) {
                    throw new IOException("胸牌分区与自拍屏固件不一致。首次刷入请选择「完整安装」。");
                }
                nvs = digest(NVS, NVS_SIZE);
            }

            int blocks = (image.length + BLOCK - 1) / BLOCK;
            progress.accept("正在擦除目标分区…");
            erasing = true;
            command(FLASH_BEGIN, words(image.length, blocks, BLOCK, offset, 0), 0, 0, 45000);
            byte[] payload = new byte[16 + BLOCK];
            var header = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(BLOCK);
            int shown = -1;
            for (int i = 0; i < blocks; i++) {
                int start = i * BLOCK;
                int length = Math.min(BLOCK, image.length - start);
                header.putInt(4, i);
                System.arraycopy(image, start, payload, 16, length);
                Arrays.fill(payload, 16 + length, payload.length, (byte) 0xff);
                int checksum = 0xef;
                for (int p = 16; p < payload.length; p++) checksum ^= payload[p] & 255;
                command(FLASH_DATA, payload, checksum, 0, 5000);
                int percent = 100 * (i + 1) / blocks;
                if (shown != percent) {
                    progress.accept("正在写入固件 " + percent + "%");
                    shown = percent;
                }
            }
            progress.accept("正在校验胸牌上的固件…");
            if (!digest(offset, image.length).equals(md5(image))) throw new IOException("固件校验失败，请重试刷入。");
            if (nvs != null && !nvs.equals(digest(NVS, NVS_SIZE))) throw new IOException("绑定数据区的校验值发生变化。");
        } catch (IOException error) {
            if (!erasing) {
                try { restart(); } catch (IOException ignored) { }
            }
            throw error;
        }
        try {
            restart();
            return true;
        } catch (IOException detached) {
            return false;
        }
    }

    private void sync() throws IOException, InterruptedException {
        byte[] message = new byte[36];
        ByteBuffer.wrap(message).putInt(0x07071220);
        Arrays.fill(message, 4, message.length, (byte) 0x55);
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt == 1) {
                // Espressif USB Serial/JTAG download reset: idle, DTR, both, RTS, idle.
                serial.lines(0);
                Thread.sleep(100);
                serial.lines(1);
                Thread.sleep(100);
                serial.lines(3);
                serial.lines(2);
                Thread.sleep(100);
                serial.lines(0);
            }
            try {
                command(SYNC, message, 0, 0, 1200);
                return;
            } catch (IOException unavailable) {
                if (attempt == 2) throw new IOException("无法进入胸牌下载模式。请检查数据线，重新插入后重试。", unavailable);
            }
        }
    }

    private void restart() throws IOException, InterruptedException {
        serial.lines(2);
        Thread.sleep(200);
        serial.lines(0);
    }

    private void checkFlashSize() throws IOException {
        int user = readReg(SPI + 0x18);
        int command = readReg(SPI + 0x20);
        int bits = readReg(SPI + 0x28);
        int data;
        try {
            writeReg(SPI + 0x18, (1 << 31) | (1 << 28));
            writeReg(SPI + 0x20, (7 << 28) | 0x9f); // JEDEC ID
            writeReg(SPI + 0x28, 23);
            writeReg(SPI + 0x58, 0);
            writeReg(SPI, 1 << 18);
            int polls = 0;
            while ((readReg(SPI) & (1 << 18)) != 0) {
                if (++polls >= 10) throw new IOException("无法读取胸牌的 Flash 容量。");
            }
            data = readReg(SPI + 0x58);
        } finally {
            writeReg(SPI + 0x18, user);
            writeReg(SPI + 0x20, command);
            writeReg(SPI + 0x28, bits);
        }
        if ((data >>> 16 & 255) != 0x17 || (data & 255) == 0 || (data & 255) == 255) {
            throw new IOException("此固件需要 8 MB Flash 的胸牌。");
        }
    }

    private int readReg(int address) throws IOException {
        return command(READ_REG, words(address), 0, 0, 3000).value();
    }

    private void writeReg(int address, int value) throws IOException {
        command(WRITE_REG, words(address, value, -1, 0), 0, 0, 3000);
    }

    private String digest(int offset, int length) throws IOException {
        var response = command(FLASH_MD5, words(offset, length, 0, 0), 0, 32, 15000).body();
        return StandardCharsets.US_ASCII.decode(response).toString().toLowerCase(java.util.Locale.ROOT);
    }

    private static String md5(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(data));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static byte[] words(int... values) {
        var buffer = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int value : values) buffer.putInt(value);
        return buffer.array();
    }

    private record Reply(int value, ByteBuffer body) {}

    private Reply command(int op, byte[] payload, int checksum, int bodyLength, int timeout) throws IOException {
        byte[] request = ByteBuffer.allocate(8 + payload.length).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 0).put((byte) op).putShort((short) payload.length).putInt(checksum).put(payload).array();
        var encoded = new ByteArrayOutputStream(request.length + 2);
        encoded.write(END);
        for (byte value : request) {
            int unsigned = value & 255;
            if (unsigned == END || unsigned == ESC) {
                encoded.write(ESC);
                encoded.write(unsigned == END ? 0xdc : 0xdd);
            } else encoded.write(unsigned);
        }
        encoded.write(END);
        serial.write(encoded.toByteArray());

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        var packet = new ByteArrayOutputStream(64);
        boolean inside = false;
        boolean escaped = false;
        while (System.nanoTime() < deadline) {
            if (transferPosition == transferLength) {
                int wait = (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                transferLength = serial.read(transfer, Math.min(wait, 250));
                transferPosition = 0;
                if (transferLength == 0) continue;
            }
            int value = transfer[transferPosition++] & 255;
            if (value == END) {
                byte[] reply = packet.toByteArray();
                if (inside && !escaped && reply.length >= 8 && reply[0] == 1 && (reply[1] & 255) == op) {
                    var data = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
                    if ((data.getShort(2) & 65535) != reply.length - 8 || reply.length < 10 + bodyLength) {
                        throw new IOException("胸牌返回了不完整的刷机响应。");
                    }
                    if (reply[8 + bodyLength] != 0) {
                        throw new IOException(String.format("胸牌拒绝了刷机命令 %02x（%02x）。",
                                op, reply[9 + bodyLength] & 255));
                    }
                    return new Reply(data.getInt(4), data.slice(8, bodyLength).order(ByteOrder.LITTLE_ENDIAN));
                }
                packet.reset();
                inside = true;
                escaped = false;
            } else if (inside) {
                if (escaped && value != 0xdc && value != 0xdd || packet.size() >= 128) {
                    inside = false;
                    packet.reset();
                } else if (escaped) {
                    packet.write(value == 0xdc ? END : ESC);
                    escaped = false;
                } else if (value == ESC) {
                    escaped = true;
                } else packet.write(value);
            }
        }
        throw new IOException(String.format("胸牌刷机命令 %02x 等待响应超时。", op));
    }
}
