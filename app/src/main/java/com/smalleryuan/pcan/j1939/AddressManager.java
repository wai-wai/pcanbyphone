package com.smalleryuan.pcan.j1939;

import com.smalleryuan.pcan.device.CANFrame;

import java.util.List;
import java.util.Map;
import com.smalleryuan.pcan.ui.MainActivity;

/**
 * SAE J1939-81 简化网络管理：本机身份（SA + 64 位 NAME）、地址请求应答、地址冲突处理。
 *
 * 规则（简化合规）：
 *  - 收到 Request(0xEA00) 且被请求 PGN = Address Claimed(0xEE00)，目标为本机或全网广播
 *    → 本机在随机 0~150ms 延时后广播 Address Claimed（延时由调用方实现）。
 *  - 收到 Address Claimed 且 SA 与本机相同、NAME 不同 → 地址冲突：
 *    按 J1939-81 NAME 数值比较（无符号，数值小者优先级高）：
 *      对端 NAME 小 → 本机让位，换 128~247 段下一个空闲地址并重新声明；
 *      对端 NAME 大 → 本机保留地址（对端应让位）。
 *  - 本机自身声明的回显（NAME 相同）忽略。
 *
 * 纯 Java 逻辑，单例；本机身份持久化由调用方（MainActivity）负责。
 */
public final class AddressManager {

    /** 声明帧优先级（J1939 网络管理报文常用 P=6） */
    public static final int CLAIM_PRIORITY = 6;
    /** 响应 Request 的随机延时上限（J1939-21 要求 0~150ms），延时由调用方实现 */
    public static final int RESPONSE_DELAY_MAX_MS = 150;
    /** 冲突让位后可用的自配置地址段 */
    public static final int ARBITRARY_ADDR_MIN = 128;
    public static final int ARBITRARY_ADDR_MAX = 247;

    public static final int DEFAULT_MY_SA = 0x50;
    /** 默认 NAME：ID=74565 MFG=568 AAC=1 Func=0x80（合法 64 位值） */
    public static final long DEFAULT_MY_NAME =
            composeName(0x12345, 0x238, 0, 0, false, true, 0, 0, 0, 0x80);

    private static final AddressManager INSTANCE = new AddressManager(
            DEFAULT_MY_SA, DEFAULT_MY_NAME, J1939Decoder.AddressClaimTable.getInstance());

    public static AddressManager getInstance() {
        return INSTANCE;
    }

    private int mySa;
    private long myName;
    private final J1939Decoder.AddressClaimTable claimTable;

    AddressManager(int initialSa, long initialName, J1939Decoder.AddressClaimTable claimTable) {
        this.mySa = initialSa & 0xFF;
        this.myName = initialName;
        this.claimTable = claimTable;
    }

    public synchronized int getMySa() {
        return mySa;
    }

    public synchronized long getMyName() {
        return myName;
    }

    public synchronized void setIdentity(int sa, long name) {
        this.mySa = sa & 0xFF;
        this.myName = name;
    }

    /** 生成本机 Address Claimed 广播帧（DA=0xFF，数据 = 8 字节 NAME 小端） */
    public synchronized List<CANFrame> buildClaimFrames() {
        return J1939Encoder.buildAddressClaimed(CLAIM_PRIORITY, mySa, nameToBytes(myName));
    }

    /**
     * 收到 Request(0xEA00)：目标为本机或全网广播且请求 Address Claimed → 返回应答声明帧。
     * 其他情况返回 null。调用方需加 0~{@link #RESPONSE_DELAY_MAX_MS} 随机延时后写出。
     */
    public synchronized List<CANFrame> handleRequest(int da, int requestedPgn) {
        if (requestedPgn != J1939Encoder.PGN_ADDRESS_CLAIMED) return null;
        if (da != mySa && da != 0xFF) return null;
        return buildClaimFrames();
    }

    /**
     * 收到 Address Claimed（PGN 0xEE00）：地址冲突处理。
     * @return 地址变更时的新声明帧（调用方需写出）；无冲突/本机保留/无空闲地址返回 null
     */
    public synchronized List<CANFrame> handleClaim(int sa, long name, long nowMs) {
        if (name == myName) return null;      // 本机声明回显或同名设备
        if ((sa & 0xFF) != mySa) return null; // 与本机地址无关
        // NAME 数值比较（无符号）：对端数值小 = 优先级高，本机让位
        if (!nameUnsignedLessThan(name, myName)) return null;
        int newSa = pickNextFreeAddress();
        if (newSa < 0) return null;
        mySa = newSa;
        return buildClaimFrames();
    }

    /** 在 128~247 段找下一个未被声明的空闲地址；无空闲返回 -1 */
    private int pickNextFreeAddress() {
        Map<Integer, J1939Decoder.AddressClaimTable.Entry> claims = claimTable.getClaims();
        for (int addr = ARBITRARY_ADDR_MIN; addr <= ARBITRARY_ADDR_MAX; addr++) {
            if (addr == mySa) continue;
            if (claims.containsKey(addr)) continue;
            return addr;
        }
        return -1;
    }

    /** 无符号 64 位 NAME 比较：a < b 时返回 true（数值小者优先级高） */
    public static boolean nameUnsignedLessThan(long a, long b) {
        return (a ^ Long.MIN_VALUE) < (b ^ Long.MIN_VALUE);
    }

    /**
     * 组装 J1939 NAME 64 位值。字段布局（高位 → 低位）：
     * func(8) | vehSysInst(4) | vehSys(7) | indGroup(3) | aac(1) | res(1)
     * | ecuInst(3) | funcInst(3) | mfg(11) | identity(21)
     */
    public static long composeName(int identity, int manufacturer, int funcInstance,
                                   int ecuInstance, boolean reserved, boolean aac,
                                   int industryGroup, int vehicleSystem,
                                   int vehicleSystemInstance, int function) {
        long v = 0;
        v |= (long) (identity & 0x1FFFFF);
        v |= (long) (manufacturer & 0x7FF) << 21;
        v |= (long) (funcInstance & 0x7) << 32;
        v |= (long) (ecuInstance & 0x7) << 35;
        if (reserved) v |= 1L << 38;
        if (aac) v |= 1L << 39;
        v |= (long) (industryGroup & 0x7) << 40;
        v |= (long) (vehicleSystem & 0x7F) << 43;
        v |= (long) (vehicleSystemInstance & 0xF) << 50;
        v |= (long) (function & 0xFF) << 56;
        return v;
    }

    /** NAME 64 位值 → 8 字节小端 */
    public static byte[] nameToBytes(long name) {
        byte[] out = new byte[8];
        for (int i = 0; i < 8; i++) {
            out[i] = (byte) ((name >>> (i * 8)) & 0xFF);
        }
        return out;
    }
}
