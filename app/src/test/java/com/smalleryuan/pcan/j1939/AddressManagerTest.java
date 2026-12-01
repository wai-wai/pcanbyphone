package com.smalleryuan.pcan.j1939;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.smalleryuan.pcan.device.CANFrame;
import com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable;

import org.junit.Test;

import java.util.List;

/**
 * J1939-81 简化网络管理测试：Request 应答、地址冲突让位（NAME 无符号比较）、
 * 换地址重声明（避开已声明地址）、NAME 组装/解码回环。
 */
public class AddressManagerTest {

    private final AddressClaimTable table = new AddressClaimTable();

    @Test
    public void handleRequestIgnoresNonClaimAndNonTarget() {
        AddressManager am = new AddressManager(0x50, AddressManager.DEFAULT_MY_NAME, table);
        // 被请求 PGN 不是 Address Claimed
        assertNull(am.handleRequest(0x50, 0xFEEC));
        // 目标地址既不是本机也不是广播
        assertNull(am.handleRequest(0x51, 0xEE00));
        assertNull(am.handleRequest(0x00, 0xEE00));
    }

    @Test
    public void handleRequestRespondsClaimToSelfAndGlobal() {
        AddressManager am = new AddressManager(0x50, AddressManager.DEFAULT_MY_NAME, table);

        // 点对点：DA = 本机 SA
        List<CANFrame> f1 = am.handleRequest(0x50, 0xEE00);
        assertNotNull(f1);
        assertEquals(1, f1.size());
        // P=6, PF=0xEE, DA=0xFF(广播), SA=0x50 → 0x18EEFF50
        assertEquals(0x18EEFF50, f1.get(0).id);
        assertTrue(f1.get(0).isExtended);

        // 全网广播：DA = 0xFF
        List<CANFrame> f2 = am.handleRequest(0xFF, 0xEE00);
        assertNotNull(f2);
        assertEquals(1, f2.size());
        assertEquals(0x18EEFF50, f2.get(0).id);

        // 数据 = 8 字节 NAME 小端，解码回环等于本机 NAME
        J1939Decoder.AddressClaimedInfo claim =
                J1939Decoder.decodeAddressClaimed(f1.get(0).data, 8);
        assertNotNull(claim);
        assertEquals(AddressManager.DEFAULT_MY_NAME, claim.name);
    }

    @Test
    public void handleClaimConflictLosesAddressAndReclaims() {
        // 本机 NAME 数值大（优先级低），对端抢占本机 SA → 让位换 128~247 空闲地址
        long myName = AddressManager.composeName(0x12345, 0x238, 0, 0, false, true, 0, 0, 0, 0x80);
        long peerName = AddressManager.composeName(0x11111, 0x238, 0, 0, false, true, 0, 0, 0, 0x80);
        assertTrue(AddressManager.nameUnsignedLessThan(peerName, myName));

        // 占用 128 段第一个地址，验证换地址时跳过已声明地址
        table.put(128, 0x01L, 1000);

        AddressManager am = new AddressManager(0x50, myName, table);
        List<CANFrame> frames = am.handleClaim(0x50, peerName, 2000);
        assertNotNull(frames);
        assertEquals(1, frames.size());
        assertEquals(129, am.getMySa());
        // 新声明帧 SA=129，NAME 不变
        assertEquals(0x18EEFF81, frames.get(0).id);
        J1939Decoder.AddressClaimedInfo claim =
                J1939Decoder.decodeAddressClaimed(frames.get(0).data, 8);
        assertNotNull(claim);
        assertEquals(myName, claim.name);
    }

    @Test
    public void handleClaimPeerLowerPriorityKeepsAddress() {
        long myName = AddressManager.composeName(0x11111, 0x238, 0, 0, false, true, 0, 0, 0, 0x80);
        long peerName = AddressManager.composeName(0x99999, 0x238, 0, 0, false, true, 0, 0, 0, 0x80);
        assertTrue(AddressManager.nameUnsignedLessThan(myName, peerName));

        AddressManager am = new AddressManager(0x50, myName, table);
        // 对端 NAME 数值更大（优先级低）→ 本机保留地址，应返回 null
        assertNull(am.handleClaim(0x50, peerName, 1000));
        assertEquals(0x50, am.getMySa());
    }

    @Test
    public void handleClaimOwnEchoAndForeignSaIgnored() {
        AddressManager am = new AddressManager(0x50, AddressManager.DEFAULT_MY_NAME, table);
        // 本机声明回显（NAME 相同）
        assertNull(am.handleClaim(0x50, AddressManager.DEFAULT_MY_NAME, 1000));
        // 其他 SA 的声明与本机无关
        assertNull(am.handleClaim(0x17, AddressManager.DEFAULT_MY_NAME + 1, 1000));
        assertEquals(0x50, am.getMySa());
    }

    @Test
    public void nameUnsignedCompareBoundary() {
        // 0x7FFF...（有符号为正）无符号小于 0x8000...01（有符号为负）
        assertTrue(AddressManager.nameUnsignedLessThan(
                0x7FFFFFFFFFFFFFFFL, 0x8000000000000001L));
        assertTrue(AddressManager.nameUnsignedLessThan(0, -1L));
        // 相同值不小于
        assertTrue(!AddressManager.nameUnsignedLessThan(-1L, -1L));
    }

    @Test
    public void composeNameRoundtrip() {
        long name = AddressManager.composeName(
                0x12345, 0x238, 2, 5, false, true, 3, 0x40, 9, 0x80);
        J1939Decoder.AddressClaimedInfo info = J1939Decoder.fromNameValue(name);
        assertEquals(0x12345, info.identity);
        assertEquals(0x238, info.manufacturer);
        assertEquals(2, info.funcInstance);
        assertEquals(5, info.ecuInstance);
        assertTrue(!info.reserved);
        assertTrue(info.aac);
        assertEquals(3, info.industryGroup);
        assertEquals(0x40, info.vehicleSystem);
        assertEquals(9, info.vehicleSystemInstance);
        assertEquals(0x80, info.function);

        // 8 字节小端编码后经 decodeAddressClaimed 解码一致
        byte[] bytes = AddressManager.nameToBytes(name);
        assertEquals(8, bytes.length);
        J1939Decoder.AddressClaimedInfo decoded =
                J1939Decoder.decodeAddressClaimed(bytes, 8);
        assertNotNull(decoded);
        assertEquals(name, decoded.name);
    }

    @Test
    public void handleClaimNoFreeAddressReturnsNull() {
        // 占满 128~247 全部地址
        for (int addr = AddressManager.ARBITRARY_ADDR_MIN;
             addr <= AddressManager.ARBITRARY_ADDR_MAX; addr++) {
            table.put(addr, 0x02L, 1000);
        }
        long myName = AddressManager.DEFAULT_MY_NAME;
        long peerName = 0x01L; // 数值更小，本机应让位但无空闲地址
        AddressManager am = new AddressManager(0x50, myName, table);
        assertNull(am.handleClaim(0x50, peerName, 2000));
        assertEquals(0x50, am.getMySa());
    }
}
