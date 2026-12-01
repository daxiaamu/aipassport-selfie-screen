package io.aipassport.selfie;

final class CastBridge {
    static final int READY = 1;
    static final int STATUS = 2;
    static final int CONNECTED = 3;
    static final int RECONNECTING = 4;
    static final int HOTSPOT_UNAVAILABLE = 5;
    static final int RETRY_HOTSPOT = 6;
    static final int FINISHED = 7;
    static final int FIRMWARE = 8;
    static final int STOP = 9;

    static final String CLIENT = "client";

    private CastBridge() {}
}
