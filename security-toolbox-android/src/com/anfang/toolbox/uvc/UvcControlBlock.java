package com.anfang.toolbox.uvc;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;

/**
 * 原生 UVC 通道用的设备句柄。
 *
 * 对应 saki4510t/UVCCamera 里的 USBMonitor.UsbControlBlock：只保留 native 需要的
 * VID/PID、文件描述符、总线号、设备号和 USBFS 路径，避免把整套 USBMonitor 搬进来。
 */
public class UvcControlBlock implements Cloneable {

    private final UsbDevice device;
    private final UsbDeviceConnection connection;
    private final int fileDescriptor;
    private boolean closed;

    public UvcControlBlock(final UsbDevice device, final UsbDeviceConnection connection, final int fileDescriptor) {
        this.device = device;
        this.connection = connection;
        this.fileDescriptor = fileDescriptor;
    }

    public UsbDevice getDevice() {
        return device;
    }

    public int getVenderId() {
        return device != null ? device.getVendorId() : 0;
    }

    public int getProductId() {
        return device != null ? device.getProductId() : 0;
    }

    public int getFileDescriptor() {
        return fileDescriptor;
    }

    public int getBusNum() {
        return device != null ? device.getDeviceId() >> 8 : 0;
    }

    public int getDevNum() {
        return device != null ? device.getDeviceId() & 0xff : 0;
    }

    public String getDeviceName() {
        return device != null ? device.getDeviceName() : "";
    }

    @Override
    public UvcControlBlock clone() {
        return new UvcControlBlock(device, connection, fileDescriptor);
    }

    /** 关闭底层 UsbDeviceConnection（只在真正退出预览时调用）。 */
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            if (connection != null) connection.close();
        } catch (Exception ignored) {
            // 设备已拔出时 close 会抛异常，忽略即可
        }
    }
}
