package io.aipassport.selfie;

import android.os.Handler;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class PhoneLink {
    interface Listener {
        void onConnected();
        void onLost();
        void onCamera();
        void onShutter(int request);
        void onFrameAcknowledged();
        void onEnded();
    }

    private static final String TAG = "PassportModuleLink";
    private final Handler control;
    private final Listener listener;
    private final ServerSocket server;
    private final byte[] key;
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closing;
    private volatile boolean ready;
    private volatile boolean framePending;
    private Socket accepted;
    private Peer current;
    private int frameId;
    private int shutterRequest;
    private int shutterToken = -1;

    private record Peer(Socket socket, DataOutputStream output, SecureRecords records) {}

    PhoneLink(Handler control, byte[] key, Listener listener) throws IOException {
        this.control = control;
        this.key = key.clone();
        this.listener = listener;
        server = new ServerSocket(0, 1);
    }

    int port() { return server.getLocalPort(); }

    boolean wantsFrame() { return ready && !framePending; }

    void start() { reader.execute(this::acceptPeers); }

    synchronized void disconnectPeer() {
        if (accepted != null) closeSocket(accepted);
    }

    private void acceptPeers() {
        while (!closing) {
            Peer peer = null;
            try (Socket socket = server.accept()) {
                synchronized (this) {
                    if (closing) return;
                    accepted = socket;
                }
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(6500);
                var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                byte[] board = new byte[16];
                byte[] phone = new byte[16];
                in.readFully(board);
                random.nextBytes(phone);
                out.write(phone);
                out.flush();
                byte[] connectionKey = SecureRecords.resumeKey(key, phone, board);
                SecureRecords records = new SecureRecords(connectionKey);
                Arrays.fill(connectionKey, (byte) 0);
                records.write(out, new byte[] {(byte) Wire.HELLO, (byte) Wire.VERSION});
                byte[] hello = records.read(in);
                if (hello.length != 2 || (hello[0] & 255) != Wire.READY || hello[1] != Wire.VERSION) continue;
                socket.setSoTimeout(22_000);
                peer = new Peer(socket, out, records);
                Peer live = peer;
                control.post(() -> connected(live));
                while (!closing && !socket.isClosed()) {
                    byte[] message = records.read(in);
                    if (message.length != 2) break;
                    int operation = message[0] & 255;
                    control.post(() -> receive(live, operation, message[1] & 255));
                }
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                if (!closing) Log.d(TAG, "Peer ended", e);
            } finally {
                if (peer != null) {
                    Peer ended = peer;
                    control.post(() -> disconnected(ended));
                }
            }
        }
    }

    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (!ready) return;
            send(new byte[] {(byte) Wire.KEEPALIVE, (byte) Wire.CAP_RECONNECT});
            control.postDelayed(this, 2000);
        }
    };
    private final Runnable frameTimeout = () -> {
        if (current != null) closeSocket(current.socket());
    };

    private void connected(Peer peer) {
        if (closing) return;
        current = peer;
        ready = true;
        heartbeat.run();
        listener.onConnected();
    }

    private void disconnected(Peer peer) {
        if (current != peer || closing) return;
        resetPeer();
        listener.onLost();
    }

    private void receive(Peer peer, int operation, int value) {
        if (current != peer || closing) return;
        switch (operation) {
            case Wire.FRAME_DONE -> {
                if (framePending && value == frameId) {
                    control.removeCallbacks(frameTimeout);
                    framePending = false;
                    listener.onFrameAcknowledged();
                }
            }
            case Wire.OPEN_CAMERA -> listener.onCamera();
            case Wire.SHUTTER -> {
                shutterToken = value;
                listener.onShutter(++shutterRequest);
            }
            case Wire.END -> {
                if (value != 0) {
                    closeSocket(peer.socket());
                    return;
                }
                close();
                listener.onEnded();
            }
            case Wire.KEEPALIVE -> {
                if ((value & Wire.CAP_SCREEN_MODULE) == 0) closeSocket(peer.socket());
            }
            default -> closeSocket(peer.socket());
        }
    }

    void reportShutter(int request, boolean triggered) {
        if (request != shutterRequest || shutterToken < 0) return;
        send(new byte[] {(byte) Wire.CAPTURE_RESULT, (byte) shutterToken,
                (byte) (triggered ? Wire.CAPTURE_TRIGGERED : Wire.CAPTURE_FAILED)});
        shutterToken = -1;
    }

    void offerFrame(byte[] jpeg) {
        if (!wantsFrame() || jpeg.length == 0 || jpeg.length > Wire.MAX_JPEG) return;
        framePending = true;
        frameId = (frameId + 1) & 255;
        byte[] packet = new byte[jpeg.length + 2];
        packet[0] = (byte) Wire.FRAME;
        packet[1] = (byte) frameId;
        System.arraycopy(jpeg, 0, packet, 2, jpeg.length);
        control.postDelayed(frameTimeout, 18_000);
        send(packet);
    }

    private void send(byte[] message) {
        Peer peer = current;
        if (peer == null || closing) return;
        writer.execute(() -> write(peer, message));
    }

    private static void write(Peer peer, byte[] message) {
        if (peer.socket().isClosed()) return;
        try {
            peer.records().write(peer.output(), message);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            closeSocket(peer.socket());
        }
    }

    void close() {
        if (closing) return;
        closing = true;
        try { server.close(); } catch (IOException ignored) {}
        Peer peer = current;
        resetPeer();
        if (peer != null) {
            writer.execute(() -> {
                write(peer, new byte[] {(byte) Wire.GOODBYE});
                control.post(this::release);
            });
            control.postDelayed(this::release, 450);
        } else {
            release();
        }
    }

    private void resetPeer() {
        ready = false;
        framePending = false;
        shutterToken = -1;
        current = null;
        control.removeCallbacks(heartbeat);
        control.removeCallbacks(frameTimeout);
    }

    private synchronized void release() {
        if (accepted != null) closeSocket(accepted);
        reader.shutdownNow();
        writer.shutdownNow();
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }
}
