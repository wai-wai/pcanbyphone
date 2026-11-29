package com.smalleryuan.pcan.filter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CAN ID 过滤器（十六进制表达式）：
 *  - 精确ID：123
 *  - 范围：100-1FF（含端点）
 *  - 掩码：300:7F0，即 (id & 7F0) == (300 & 7F0)
 * 多个规则用逗号/空格分隔，命中任一规则即通过。
 * parse() 与 matches() 可跨线程：内部规则集为不可变快照，热路径无锁。
 */
public class CanIdFilter {

    private static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(Collections.emptySet(),
                Collections.emptyList(), Collections.emptyList(), false, "");
        final Set<Integer> exact;
        final List<int[]> ranges; // [lo, hi]
        final List<int[]> masks;  // [value, mask]
        final boolean active;
        final String text;

        Snapshot(Set<Integer> exact, List<int[]> ranges, List<int[]> masks, boolean active, String text) {
            this.exact = exact;
            this.ranges = ranges;
            this.masks = masks;
            this.active = active;
            this.text = text;
        }
    }

    private volatile Snapshot snapshot = Snapshot.EMPTY;

    /** 解析过滤表达式并整体替换规则，返回无法解析的条目 */
    public List<String> parse(String text) {
        if (text == null || text.trim().isEmpty()) {
            snapshot = Snapshot.EMPTY;
            return Collections.emptyList();
        }
        Set<Integer> exact = ConcurrentHashMap.newKeySet();
        List<int[]> ranges = new ArrayList<>();
        List<int[]> masks = new ArrayList<>();
        List<String> invalid = new ArrayList<>();

        for (String part : text.trim().split("[,，\\s]+")) {
            if (part.isEmpty()) continue;
            int dash = part.indexOf('-');
            int colon = part.indexOf(':');
            try {
                if (dash > 0 && part.indexOf('-', dash + 1) < 0) {
                    int lo = Integer.parseInt(part.substring(0, dash).trim(), 16);
                    int hi = Integer.parseInt(part.substring(dash + 1).trim(), 16);
                    if (lo > hi) { int t = lo; lo = hi; hi = t; }
                    ranges.add(new int[]{lo, hi});
                } else if (colon > 0 && part.indexOf(':', colon + 1) < 0) {
                    int value = Integer.parseInt(part.substring(0, colon).trim(), 16);
                    int mask = Integer.parseInt(part.substring(colon + 1).trim(), 16);
                    if (value < 0 || mask < 0) { invalid.add(part); continue; }
                    masks.add(new int[]{value, mask});
                } else {
                    int id = Integer.parseInt(part, 16);
                    if (id < 0) { invalid.add(part); continue; }
                    exact.add(id);
                }
            } catch (NumberFormatException e) {
                invalid.add(part);
            }
        }
        boolean active = !(exact.isEmpty() && ranges.isEmpty() && masks.isEmpty());
        snapshot = new Snapshot(exact, Collections.unmodifiableList(ranges),
                Collections.unmodifiableList(masks), active, text);
        return invalid;
    }

    public boolean matches(int id) {
        Snapshot s = snapshot;
        if (!s.active) return true;
        if (s.exact.contains(id)) return true;
        for (int[] r : s.ranges) {
            if (id >= r[0] && id <= r[1]) return true;
        }
        for (int[] m : s.masks) {
            if ((id & m[1]) == (m[0] & m[1])) return true;
        }
        return false;
    }

    public boolean isActive() {
        return snapshot.active;
    }

    /** 当前规则总数（精确 + 范围 + 掩码） */
    public int ruleCount() {
        Snapshot s = snapshot;
        return s.exact.size() + s.ranges.size() + s.masks.size();
    }

    /** 当前生效的表达式原文 */
    public String text() {
        return snapshot.text;
    }
}
