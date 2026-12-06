package com.engine.gateway.admission;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Minimum over the last {@code size} observations, computed with a monotonic deque so
 * each update is amortised O(1). Used to estimate the no-queueing latency of a route:
 * the lowest median latency seen over the recent past, as BBR does for minimum RTT.
 */
public final class WindowedMin {

    private record Entry(long index, double value) { }

    private final int size;
    private final Deque<Entry> deque = new ArrayDeque<>();
    private long index;

    public WindowedMin(int size) {
        if (size < 1) {
            throw new IllegalArgumentException("size must be >= 1");
        }
        this.size = size;
    }

    public void offer(double value) {
        while (!deque.isEmpty() && deque.peekLast().value() >= value) {
            deque.pollLast();
        }
        deque.addLast(new Entry(index, value));
        while (deque.peekFirst().index() <= index - size) {
            deque.pollFirst();
        }
        index++;
    }

    /** Current minimum, or NaN if nothing has been observed. */
    public double min() {
        return deque.isEmpty() ? Double.NaN : deque.peekFirst().value();
    }

    public boolean isEmpty() {
        return deque.isEmpty();
    }

    public void reset() {
        deque.clear();
        index = 0;
    }
}
