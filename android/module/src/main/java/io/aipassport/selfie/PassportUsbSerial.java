package io.aipassport.selfie;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;

final class PassportUsbSerial implements Esp32C3Flasher.Serial, AutoCloseable {
    private final UsbDeviceConnection connection;
    private final UsbInterface control;
    private final UsbInterface data;
    private final UsbEndpoint input;
    private final UsbEndpoint output;

    static boolean matches(UsbDevice device) {
        return device.getVendorId() == 0x303a && device.getProductId() == 0x1001;
    }

    PassportUsbSerial(UsbManager manager, UsbDevice device) throws IOException {
        if (!matches(device)) throw new IOException("请连接 AI Passport 的 USB Serial/JTAG 接口。");
        UsbInterface controlInterface = null;
        UsbInterface dataInterface = null;
        UsbEndpoint readEndpoint = null;
        UsbEndpoint writeEndpoint = null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface candidate = device.getInterface(i);
            if (candidate.getInterfaceClass() == UsbConstants.USB_CLASS_COMM) controlInterface = candidate;
            if (candidate.getInterfaceClass() != UsbConstants.USB_CLASS_CDC_DATA) continue;
            dataInterface = candidate;
            for (int j = 0; j < candidate.getEndpointCount(); j++) {
                UsbEndpoint endpoint = candidate.getEndpoint(j);
                if (endpoint.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (endpoint.getDirection() == UsbConstants.USB_DIR_IN) readEndpoint = endpoint;
                else writeEndpoint = endpoint;
            }
        }
        if (controlInterface == null || dataInterface == null || readEndpoint == null || writeEndpoint == null) {
            throw new IOException("USB 设备没有可用的胸牌串口。");
        }
        control = controlInterface;
        data = dataInterface;
        input = readEndpoint;
        output = writeEndpoint;
        connection = manager.openDevice(device);
        if (connection == null) throw new IOException("无法打开胸牌 USB 接口。");
        if (!connection.claimInterface(control, true) || !connection.claimInterface(data, true)) {
            connection.close();
            throw new IOException("无法占用胸牌 USB 串口。请关闭其他刷机工具后重试。");
        }
    }

    @Override public void lines(int value) throws IOException {
        if (connection.controlTransfer(0x21, 0x22, value, control.getId(), null, 0, 1500) < 0) {
            throw new IOException("胸牌 USB 控制连接中断。");
        }
    }

    @Override public void write(byte[] packet) throws IOException {
        for (int offset = 0; offset < packet.length;) {
            int sent = connection.bulkTransfer(output, packet, offset, packet.length - offset, 2500);
            if (sent <= 0) throw new IOException("向胸牌写入 USB 数据超时。");
            offset += sent;
        }
    }

    @Override public int read(byte[] buffer, int timeoutMs) {
        return Math.max(0, connection.bulkTransfer(input, buffer, buffer.length, timeoutMs));
    }

    @Override public void close() {
        connection.releaseInterface(data);
        connection.releaseInterface(control);
        connection.close();
    }
}
