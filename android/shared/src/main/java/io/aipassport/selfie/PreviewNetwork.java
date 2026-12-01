package io.aipassport.selfie;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SuppressLint("MissingPermission")
final class PreviewNetwork {
    interface Listener {
        void onReady();
        void onShutter(int token);
        void onFailure(String detail);
        default void onReconnecting() {}
    }

    private static final String TAG = "PreviewNetwork";
    private static final int RECONNECT_MS = 40_000;
    private static final int FRAME_ACK_MS = 18_000;
    private static final int HEARTBEAT_MS = 2_000;
    private static final int WIFI_RETRY_MS = 2_500;
    private static final int SOCKET_RETRY_MS = 900;

    private final ConnectivityManager connectivity;
    private final byte[] key;
    private final SecureRandom random = new SecureRandom();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    private final ExecutorService writer = Executors.newSingleThreadExecutor();

    // Session transitions run on the main thread. Each socket owns its record counters and streams.
    private Listener listener;
    private ConnectivityManager.NetworkCallback callback;
    private NetworkRequest request;
    private Network selected;
    private SocketAttempt attempt;
    private boolean closing;
    private boolean released;
    private volatile boolean ready;
    private volatile boolean framePending;
    private boolean reconnecting;
    private boolean canResume;
    private int frameId;
    private int capabilities = -1;

    private static final class SocketAttempt {
        final Network network;
        final boolean resume;
        volatile boolean cancelled;
        private Socket socket;
        DataOutputStream output;
        SecureRecords records;

        SocketAttempt(Network network, boolean resume) {
            this.network = network;
            this.resume = resume;
        }

        synchronized boolean attach(Socket peer) {
            if (cancelled) return false;
            socket = peer;
            return true;
        }

        synchronized void close() {
            cancelled = true;
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // The socket is already being released.
                }
            }
        }
    }

    private final Runnable frameTimeout = () -> linkInterrupted("胸牌长时间未确认取景画面。");
    private final Runnable reconnectTimeout = () -> fail("重连超时，请按胸牌确定键后重新连接。");
    private final Runnable retrySocket = this::openSocket;
    private final Runnable refreshWifi = () -> {
        if (closing || selected != null || !reconnecting) return;
        unregisterNetwork();
        requestWifi(12_000);
    };
    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (!ready) return;
            ping();
            main.postDelayed(this, HEARTBEAT_MS);
        }
    };

    PreviewNetwork(Context context, byte[] key, Listener listener) {
        connectivity = context.getSystemService(ConnectivityManager.class);
        this.key = key;
        this.listener = listener;
    }

    void connect(String ssid, String password) {
        try {
            WifiNetworkSpecifier specifier = new WifiNetworkSpecifier.Builder().setSsid(ssid)
                    .setWpa2Passphrase(password).build();
            request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier).build();
            requestWifi(30_000);
        } catch (IllegalArgumentException e) {
            fail("胸牌 Wi-Fi 配置无效，请重新连接。");
        }
    }

    private void requestWifi(int timeoutMs) {
        ConnectivityManager.NetworkCallback current = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                if (callback != this || closing || network.equals(selected)) return;
                selected = network;
                main.removeCallbacks(refreshWifi);
                main.removeCallbacks(retrySocket);
                if (attempt != null) linkInterrupted("胸牌 Wi-Fi 已重新分配。");
                else openSocket();
            }

            @Override public void onUnavailable() {
                if (callback != this || closing) return;
                callback = null;
                if (reconnecting) main.postDelayed(refreshWifi, WIFI_RETRY_MS);
                else fail("未连上胸牌的 Wi-Fi。请开启 Wi-Fi 并允许连接。");
            }

            @Override public void onLost(Network network) {
                if (callback != this || closing || !network.equals(selected)) return;
                selected = null;
                linkInterrupted("胸牌 Wi-Fi 暂时不可用。");
            }
        };
        callback = current;
        try {
            connectivity.requestNetwork(request, current, main, timeoutMs);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException e) {
            callback = null;
            Log.w(TAG, "Cannot request camera Wi-Fi", e);
            if (reconnecting) main.postDelayed(refreshWifi, WIFI_RETRY_MS);
            else fail("无法请求胸牌的 Wi-Fi，请检查 Wi-Fi 和附近设备权限。");
        }
    }

    private void openSocket() {
        if (closing || selected == null || attempt != null) return;
        SocketAttempt next = new SocketAttempt(selected, reconnecting);
        attempt = next;
        reader.execute(() -> runSocket(next));
    }

    private void runSocket(SocketAttempt next) {
        try (Socket peer = next.network.getSocketFactory().createSocket()) {
            if (!next.attach(peer)) return;
            peer.connect(new InetSocketAddress("192.168.4.1", Wire.PORT), 3500);
            peer.setTcpNoDelay(true);
            peer.setSoTimeout(6500);
            DataInputStream input = new DataInputStream(new BufferedInputStream(peer.getInputStream()));
            next.output = new DataOutputStream(new BufferedOutputStream(peer.getOutputStream()));
            byte[] socketKey = key;
            if (next.resume) {
                byte[] clientNonce = new byte[16];
                byte[] serverNonce = new byte[16];
                random.nextBytes(clientNonce);
                next.output.write(clientNonce);
                next.output.flush();
                input.readFully(serverNonce);
                socketKey = SecureRecords.resumeKey(key, clientNonce, serverNonce);
            }
            next.records = new SecureRecords(socketKey);
            next.records.write(next.output, new byte[] {(byte) Wire.HELLO, (byte) Wire.VERSION});
            byte[] hello = next.records.read(input);
            if (hello.length != 2 || (hello[0] & 0xff) != Wire.READY || hello[1] != Wire.VERSION) {
                throw new IOException("Device handshake failed");
            }
            peer.setSoTimeout(22_000);
            main.post(() -> socketReady(next));
            while (!next.cancelled) {
                byte[] message = next.records.read(input);
                if (message.length != 2) throw new IOException("Invalid device message");
                main.post(() -> {
                    if (isCurrent(next)) receive(message[0] & 0xff, message[1] & 0xff);
                });
            }
        } catch (IOException | GeneralSecurityException | SecurityException e) {
            main.post(() -> {
                if (!isCurrent(next)) return;
                Log.d(TAG, "Socket interrupted", e);
                linkInterrupted("胸牌取景连接中断。");
            });
        }
    }

    private void socketReady(SocketAttempt next) {
        if (!isCurrent(next)) return;
        ready = true;
        reconnecting = false;
        main.removeCallbacks(reconnectTimeout);
        main.removeCallbacks(refreshWifi);
        heartbeat.run();
        listener.onReady();
    }

    private boolean isCurrent(SocketAttempt next) {
        return !closing && attempt == next;
    }

    private void ping() {
        if (capabilities >= 0 && (capabilities & Wire.CAP_RECONNECT) != 0) {
            send(new byte[] {(byte) Wire.KEEPALIVE, (byte) Wire.CAP_RECONNECT});
        } else {
            send(new byte[] {(byte) Wire.KEEPALIVE});
        }
    }

    private void receive(int operation, int value) {
        if (!ready) return;
        if (operation == Wire.SHUTTER) {
            listener.onShutter(value);
        } else if (operation == Wire.FRAME_DONE) {
            if (framePending && value == frameId) {
                main.removeCallbacks(frameTimeout);
                framePending = false;
            }
        } else if (operation == Wire.KEEPALIVE) {
            boolean wasOffered = capabilities >= 0 && (capabilities & Wire.CAP_RECONNECT) != 0;
            capabilities = value;
            canResume = (value & Wire.CAP_RECONNECT_ACTIVE) != 0;
            if (!wasOffered && (value & Wire.CAP_RECONNECT) != 0) ping();
        } else if (operation == Wire.END) {
            fail("胸牌已结束取景。");
        } else {
            fail("收到无法识别的设备消息，请确认两端版本一致。");
        }
    }

    private void linkInterrupted(String reason) {
        if (closing) return;
        if (!canResume) {
            fail(reason + "请重新连接。");
            return;
        }
        dropAttempt();
        if (!reconnecting) {
            reconnecting = true;
            main.postDelayed(reconnectTimeout, RECONNECT_MS);
            listener.onReconnecting();
        }
        main.removeCallbacks(retrySocket);
        main.removeCallbacks(refreshWifi);
        if (selected == null) main.postDelayed(refreshWifi, WIFI_RETRY_MS);
        else main.postDelayed(retrySocket, SOCKET_RETRY_MS);
    }

    boolean isReady() {
        return ready;
    }

    boolean wantsFrame() {
        return ready && !framePending;
    }

    int capabilities() {
        return capabilities;
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    void offerFrame(byte[] jpeg) {
        if (!wantsFrame() || jpeg.length == 0 || jpeg.length > Wire.MAX_JPEG) return;
        framePending = true;
        frameId = (frameId + 1) & 0xff;
        byte[] packet = new byte[jpeg.length + 2];
        packet[0] = (byte) Wire.FRAME;
        packet[1] = (byte) frameId;
        System.arraycopy(jpeg, 0, packet, 2, jpeg.length);
        main.postDelayed(frameTimeout, FRAME_ACK_MS);
        send(packet);
    }

    void replyToShutter(int token, boolean saved) {
        sendCaptureResult(token, saved ? Wire.CAPTURE_SAVED : Wire.CAPTURE_FAILED);
    }

    void replyToStockShutter(int token, boolean triggered) {
        sendCaptureResult(token, triggered ? Wire.CAPTURE_TRIGGERED : Wire.CAPTURE_FAILED);
    }

    private void sendCaptureResult(int token, int result) {
        if (ready) send(new byte[] {(byte) Wire.CAPTURE_RESULT, (byte) token, (byte) result});
    }

    private void send(byte[] message) {
        SocketAttempt current = attempt;
        if (!ready || current == null) return;
        writer.execute(() -> {
            if (current.cancelled) return;
            try {
                current.records.write(current.output, message);
            } catch (IOException | GeneralSecurityException e) {
                main.post(() -> {
                    if (isCurrent(current)) linkInterrupted("取景消息传输中断。");
                });
            }
        });
    }

    private void fail(String detail) {
        if (closing) return;
        closing = true;
        releaseResources();
        listener.onFailure(detail);
    }

    void close() {
        if (closing) return;
        boolean notifyPeer = ready && canResume && attempt != null;
        closing = true;
        ready = false;
        if (notifyPeer) {
            SocketAttempt current = attempt;
            writer.execute(() -> {
                try {
                    if (!current.cancelled) {
                        current.records.write(current.output, new byte[] {(byte) Wire.GOODBYE});
                    }
                } catch (IOException | GeneralSecurityException ignored) {
                    // Closing the local socket still ends this client's connection.
                }
                main.post(this::releaseResources);
            });
            main.postDelayed(this::releaseResources, 450);
        } else {
            releaseResources();
        }
    }

    private void dropAttempt() {
        ready = false;
        framePending = false;
        main.removeCallbacks(heartbeat);
        main.removeCallbacks(frameTimeout);
        SocketAttempt previous = attempt;
        attempt = null;
        if (previous != null) previous.close();
    }

    private void unregisterNetwork() {
        ConnectivityManager.NetworkCallback previous = callback;
        callback = null;
        if (previous == null) return;
        try {
            connectivity.unregisterNetworkCallback(previous);
        } catch (IllegalArgumentException ignored) {
            // Android has already released the request.
        }
    }

    private void releaseResources() {
        if (released) return;
        released = true;
        dropAttempt();
        main.removeCallbacksAndMessages(null);
        unregisterNetwork();
        reader.shutdownNow();
        writer.shutdownNow();
    }
}
