package pcan;

import java.util.Arrays;

/**
 * 一条解码后的事件：CAN 帧、内部状态记录或同步记录。
 * 对应驱动 pcan_usb.c 的 pcan_updateTimeStampFromWord / pcan_usb_decode_msgs 产出。
 */
public final class PcanFrame {

    public enum Kind {
        CAN,          // 数据帧 / 远程帧（RX 或回显）
        CALIB,        // Function=4 同步记录
        STATUS,       // Function=1 状态，无置位
        STATUS_BITS,  // Function=1 状态，有置位
        BUSLOAD,      // Function=3 总线负载
        ERROR,        // Function=5 错误帧
        ANALOG,       // Function=2 模拟量
        UNKNOWN       // 未知 Function（驱动会判失步丢整包）
    }

    public static final int FLAG_SLF = 1;   // 自接收/回显帧
    public static final int FLAG_SS  = 2;   // 单次发送

    public final Kind kind;
    public final int channel;
    public final long tsUs;        // 绝对时间（µs）；-1 = 尚无同步基准
    public final int tick16;       // 原始 16 位 tick；-1 = 无
    public final int canId;
    public final boolean extended;
    public final boolean rtr;
    public final int dlc;
    public final byte[] data;      // 最多 8 字节
    public final int echoId;       // -1 = 无回显 ID
    public final int flags;
    public final String detail;    // 状态记录的位名或错误码说明

    PcanFrame(Kind kind, int channel, long tsUs, int tick16, int canId,
              boolean extended, boolean rtr, int dlc, byte[] data,
              int echoId, int flags, String detail) {
        this.kind = kind;
        this.channel = channel;
        this.tsUs = tsUs;
        this.tick16 = tick16;
        this.canId = canId;
        this.extended = extended;
        this.rtr = rtr;
        this.dlc = dlc;
        this.data = data == null ? new byte[0] : data;
        this.echoId = echoId;
        this.flags = flags;
        this.detail = detail;
    }

    public boolean isCan() {
        return kind == Kind.CAN;
    }

    public boolean hasTimestamp() {
        return tsUs >= 0;
    }

    public byte[] getData() {
        return Arrays.copyOf(data, data.length);
    }

    /** 便于日志/UI 的固定格式输出 */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(kind.name()).append(" ch").append(channel);
        sb.append(" ts=").append(hasTimestamp() ? String.format("%dµs", tsUs) : "?");
        if (kind == Kind.CAN) {
            sb.append(String.format(" ID=0x%X", canId));
            sb.append(extended ? " EXT" : " STD");
            if (rtr) sb.append(" RTR");
            sb.append(" DLC=").append(dlc).append(" ");
            for (int i = 0; i < dlc; i++) {
                sb.append(String.format("%02X ", i < data.length ? data[i] : 0));
            }
            if (echoId >= 0) sb.append(" echoId=").append(echoId);
            if ((flags & FLAG_SLF) != 0) sb.append(" [SLF]");
            if ((flags & FLAG_SS) != 0) sb.append(" [SS]");
        } else if (detail != null) {
            sb.append(" ").append(detail);
        }
        return sb.toString();
    }
}
