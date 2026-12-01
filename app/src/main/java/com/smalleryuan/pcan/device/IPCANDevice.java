package com.smalleryuan.pcan.device;

import android.hardware.usb.UsbDevice;

import java.util.List;
import com.smalleryuan.pcan.device.IPCANDevice;
import com.smalleryuan.pcan.device.CANFrame;

/**
 * PCAN 设备标准接口。
 *
 * 定义了访问 PCAN-CAN 适配器所需的全部操作。
 * 当前实现支持 PCAN-USB (classic)，通过 USB Bulk Transfer 协议通信。
 * 后续可实现 PCAN-USB Pro、PCI、CAN-FD 等。
 */
public interface IPCANDevice {

    // ============ 设备发现 ============

    /**
     * 检查设备是否为支持的 PCAN 设备。
     */
    boolean isSupported(UsbDevice dev);

    /**
     * 列出所有已连接的 PCAN 设备。
     */
    List<UsbDevice> listDevices();

    /**
     * 检查是否有 USB 权限。
     */
    boolean hasPermission(UsbDevice dev);

    /**
     * 请求 USB 权限（阻塞等待）。
     * @return true 如果授权成功
     */
    boolean requestPermission(UsbDevice dev);

    // ============ 连接管理 ============

    /**
     * 打开并初始化 CAN 控制器。
     * @param dev   USB 设备
     * @param bitrateCode BTR0BTR1 波特率代码（如 0x001C = 500K）
     * @return 0 成功，-1 失败
     */
    int open(UsbDevice dev, int bitrateCode);

    /**
     * 关闭连接，释放资源。
     * @return 0 成功
     */
    int close();

    /**
     * 检查是否已连接。
     */
    boolean isOpened();

    // ============ CAN 发送/接收 ============

    /**
     * 发送一帧 CAN 数据。
     * @param frame CAN 帧
     * @return 0 成功，-1 失败
     */
    int write(CANFrame frame);

    /**
     * 接收一帧 CAN 数据（阻塞等待）。
     * @param outFrame 接收到的帧
     * @param timeoutMs 超时（毫秒）
     * @return 0 成功，-1 超时/无数据
     */
    int read(CANFrame outFrame, int timeoutMs);

    /**
     * 获取当前波特率代码。
     */
    int getBitrateCode();
}
