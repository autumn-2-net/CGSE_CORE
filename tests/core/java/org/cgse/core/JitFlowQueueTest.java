// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/** Differential check against arrival-order scans, including shared-slot fairness. */
public final class JitFlowQueueTest {
    private final JitFlowQueue queue = new JitFlowQueue();
    private final Map<Integer, Long> arrived = new LinkedHashMap<>();
    private int skipped;
    private boolean fair;

    public static void main(String[] args) {
        var test = new JitFlowQueueTest();
        var random = new Random(0x297ab219L);
        for (int width : new int[]{1, 2, 3, 7, 16, 37, 128, 257, 4096, 5}) {
            for (int rank : new int[]{0, 1, 11}) {
                for (int i = 0; i < width * 4; i++) {
                    // Sparse ids, equal ranks, wrap-around in the hash, duplicate promotions.
                    int key = random.nextInt(width);
                    int node = switch (i % 3) {
                        case 0 -> key;
                        case 1 -> Integer.MAX_VALUE - key;
                        default -> key << 16;
                    };
                    long score = rank == 0 ? 0 : rank == 1 ? Long.MAX_VALUE : random.nextInt(rank);
                    test.add(node, score);
                    if (random.nextBoolean()) test.add(node, Long.MAX_VALUE - score);
                    if (random.nextInt(5) > 0) test.poll(random.nextInt(3));
                }
                while (!test.arrived.isEmpty()) test.poll(random.nextInt(3));
                test.checkEmpty();
            }
        }
        System.out.println("JitFlowQueueTest PASS");
    }

    private void checkEmpty() {
        if (!queue.isEmpty() || queue.fanOut() || queue.peek(true) != -1 || queue.peek(false) != -1)
            throw new AssertionError("stale subscriber");
    }

    private void add(int node, long score) {
        arrived.putIfAbsent(node, score);
        queue.add(node, score);
        if (queue.isEmpty() || queue.fanOut() != (arrived.size() > 1)) throw new AssertionError("fan out");
    }

    private void poll(int policy) {
        int first = arrived.keySet().iterator().next();
        long high = 0;
        int best = first;
        if (!fair) {
            for (var entry : arrived.entrySet()) {
                if (entry.getValue() > high) {
                    high = entry.getValue();
                    best = entry.getKey();
                }
            }
        }
        if (queue.peek(true) != best || queue.peek(false) != first || queue.peek(true) != best)
            throw new AssertionError("peek changed selection");
        int expected = policy == 0 ? first : best;
        int actual = policy == 2 ? queue.pollProvider() : queue.poll(policy != 0);
        if (actual != expected) throw new AssertionError("expected " + expected + ", got " + actual);
        if (actual == first) {
            skipped = 0;
            fair = false;
        } else {
            skipped++;
            fair = policy != 2 || (long) skipped * skipped >= arrived.size();
        }
        arrived.remove(actual);
        if (queue.isEmpty() != arrived.isEmpty() || queue.fanOut() != (arrived.size() > 1))
            throw new AssertionError("poll accounting");
    }
}
