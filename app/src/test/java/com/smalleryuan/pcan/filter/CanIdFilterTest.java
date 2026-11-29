package com.smalleryuan.pcan.filter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class CanIdFilterTest {

    @Test
    public void emptyFilterPassesAll() {
        CanIdFilter f = new CanIdFilter();
        assertTrue(f.matches(0x123));
        assertTrue(f.matches(0x1FFFFFFF));
        f.parse("");
        assertTrue(f.matches(0x456));
        assertFalse(f.isActive());
        assertEquals(0, f.ruleCount());
    }

    @Test
    public void exactId() {
        CanIdFilter f = new CanIdFilter();
        f.parse("123, 456");
        assertTrue(f.isActive());
        assertEquals(2, f.ruleCount());
        assertTrue(f.matches(0x123));
        assertTrue(f.matches(0x456));
        assertFalse(f.matches(0x124));
        assertFalse(f.matches(0x455));
    }

    @Test
    public void rangeInclusive() {
        CanIdFilter f = new CanIdFilter();
        f.parse("100-1FF");
        assertTrue(f.matches(0x100));
        assertTrue(f.matches(0x1FF));
        assertTrue(f.matches(0x150));
        assertFalse(f.matches(0x0FF));
        assertFalse(f.matches(0x200));
    }

    @Test
    public void rangeReversed() {
        CanIdFilter f = new CanIdFilter();
        f.parse("1FF-100");
        assertTrue(f.matches(0x150));
        assertFalse(f.matches(0x50));
    }

    @Test
    public void maskMatch() {
        CanIdFilter f = new CanIdFilter();
        f.parse("300:7F0");
        // (id & 0x7F0) == (0x300 & 0x7F0) == 0x300
        assertTrue(f.matches(0x300));
        assertTrue(f.matches(0x30F));
        assertFalse(f.matches(0x3FF));
        assertFalse(f.matches(0x400));
        assertFalse(f.matches(0x2FF));
    }

    @Test
    public void mixedRules() {
        CanIdFilter f = new CanIdFilter();
        f.parse("123, 100-1FF, 300:7F0");
        assertEquals(3, f.ruleCount());
        assertTrue(f.matches(0x123));
        assertTrue(f.matches(0x180));
        assertTrue(f.matches(0x30F));
        assertFalse(f.matches(0x200));
        assertFalse(f.matches(0x999));
    }

    @Test
    public void invalidEntriesReported() {
        CanIdFilter f = new CanIdFilter();
        List<String> invalid = f.parse("123, xx, 1-2-3, -5, 300::7F0");
        assertEquals(4, invalid.size());
        assertTrue(invalid.contains("xx"));
        assertTrue(invalid.contains("1-2-3"));
        assertTrue(invalid.contains("-5"));
        assertTrue(invalid.contains("300::7F0"));
        // 有效部分仍生效
        assertTrue(f.matches(0x123));
        assertFalse(f.matches(0x124));
    }

    @Test
    public void reparsedReplacesRules() {
        CanIdFilter f = new CanIdFilter();
        f.parse("123");
        assertTrue(f.matches(0x123));
        f.parse("456");
        assertFalse(f.matches(0x123));
        assertTrue(f.matches(0x456));
        assertEquals("456", f.text());
    }

    @Test
    public void legacyHexCsvCompatible() {
        CanIdFilter f = new CanIdFilter();
        // 旧版本持久化格式为 %03X 逗号分隔
        f.parse("00A,0BC");
        assertTrue(f.matches(0x00A));
        assertTrue(f.matches(0x0BC));
        assertFalse(f.matches(0x00B));
    }
}
