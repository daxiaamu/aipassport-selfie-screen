package io.aipassport.selfie;

import java.util.UUID;

final class Wire {
    static final UUID SERVICE = uuid("a601");
    static final UUID CONFIG = uuid("a602");
    static final UUID PHONE_CONFIG = uuid("a603");
    static final UUID CANCEL_DATA = uuid("a604");
    static final UUID FIRMWARE = uuid("a605");

    static final int VERSION = 2;
    static final int WIDTH = 180;
    static final int HEIGHT = 240;
    static final int MAX_JPEG = 16 * 1024;
    static final int PORT = 31893;
    static final int CAP_STOCK_SHUTTER = 1;
    static final int CAP_RECONNECT = 2;
    static final int CAP_RECONNECT_ACTIVE = 4;
    static final int CAP_SCREEN_MODULE = 8;
    static final int CAPTURE_FAILED = 0;
    static final int CAPTURE_SAVED = 1;
    static final int CAPTURE_TRIGGERED = 2;

    static final int HELLO = 1;
    static final int FRAME = 2;
    static final int CAPTURE_RESULT = 4;
    static final int KEEPALIVE = 5;
    static final int GOODBYE = 6;

    static final int READY = 0x80;
    static final int FRAME_DONE = 0x81;
    static final int SHUTTER = 0x82;
    static final int END = 0x83;
    static final int OPEN_CAMERA = 0x84;

    private Wire() {}

    private static UUID uuid(String endpoint) {
        return UUID.fromString("257e" + endpoint + "-6bc2-41b5-9b19-944f5e0a0801");
    }
}
