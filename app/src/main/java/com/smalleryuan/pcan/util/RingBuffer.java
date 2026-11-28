package com.smalleryuan.pcan.util;

import java.util.ArrayList;
import java.util.List;

/**
 * 线程安全的环形缓冲：固定容量，O(1) 写入
 * 使用数组 + head/tail 指针实现真正的环形缓冲
 */
public class RingBuffer<T> {
    private final Object[] buffer;
    private final int capacity;
    private int head = 0;  // 指向最老的元素
    private int tail = 0;  // 指向下一个空槽
    private int size = 0;  // 当前元素数量
    private long version = 0;  // 内容变更计数，UI 侧据此跳过无变化刷新

    public RingBuffer(int capacity) {
        this.capacity = capacity;
        this.buffer = new Object[capacity];
    }

    public synchronized void add(T item) {
        buffer[tail] = item;
        tail = (tail + 1) % capacity;

        if (size < capacity) {
            size++;
        } else {
            // 缓冲区已满，移动 head 移除最老的元素
            head = (head + 1) % capacity;
        }
        version++;
    }

    public synchronized void clear() {
        head = 0;
        tail = 0;
        size = 0;
        version++;
        // 清除引用，帮助 GC
        for (int i = 0; i < capacity; i++) {
            buffer[i] = null;
        }
    }

    /** 内容版本号：add/clear 都会递增 */
    public synchronized long version() {
        return version;
    }

    public synchronized int size() {
        return size;
    }

    public synchronized List<T> snapshot() {
        List<T> result = new ArrayList<>(size);
        if (size == 0) {
            return result;
        }
        int current = head;
        for (int i = 0; i < size; i++) {
            result.add((T) buffer[current]);
            current = (current + 1) % capacity;
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    public synchronized T get(int index) {
        if (index < 0 || index >= size) return null;
        int actualIndex = (head + index) % capacity;
        return (T) buffer[actualIndex];
    }
}
