// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** An early release that lost a physical slot leaves one chance at its own deadline. */
public final class JitRetryHandoffTest {
    private final Object pool = new Object();
    private final JitRetryQueue timers = new JitRetryQueue();

    public static void main(String[] args) {
        new JitRetryHandoffTest().miss();
        new JitRetryHandoffTest().renewal();
        new JitRetryHandoffTest().used();
        new JitRetryHandoffTest().ineligible(false);
        new JitRetryHandoffTest().ineligible(true);
    }

    private void prepare(boolean borrowed, Object rebound) {
        int[] scores = {100, 90, 2, 70, 60};
        for (int i = 0; i < scores.length; i++) timers.schedule(i, 0, 5, 0, pool, scores[i]);
        expect(timers.poolReturned(1, pool), 0);
        paid(0, 1);
        expect(timers.due(5), 1);
        deny(1, 5, pool, 1);
        // Timer order now points to 2. A different task won a real release,
        // but by the time we checked the machine, another CPU had the slot.
        expect(timers.poolReturned(2, pool, borrowed), 3);
        deny(3, 7, rebound, 1);
        expect(timers.due(9), -1);
    }

    private void miss() {
        prepare(false, pool);
        expect(timers.due(10), 4);
        deny(4, 10, pool, 60);
        expect(timers.due(15), 2);
        deny(2, 15, pool, 2);
        // Neither failed check charged a service turn. The next paid
        // choice uses priority once more, then must visit the oldest.
        expect(timers.poolReturned(3, pool), 4);
        paid(4, 16);
        expect(timers.poolReturned(4, pool), 1);
    }

    private void renewal() {
        prepare(false, pool);
        timers.schedule(5, 8, 13, 0, pool, 100);
        expect(timers.due(10), -1);
        expect(timers.due(13), 2);
    }

    private void used() {
        prepare(false, pool);
        timers.accepted(pool, 8);
        expect(timers.due(10), 2);
    }

    private void ineligible(boolean borrowed) {
        prepare(borrowed, borrowed ? pool : new Object());
        // The independent cooldown and the original pool are both due.
        expect(timers.due(10), 3);
        timers.selected(3, 10);
        timers.clear(3, false);
        expect(timers.due(10), 2);
    }

    private void deny(int node, long now, Object token, long score) {
        timers.selected(node, now);
        timers.schedule(node, now, now + 5, 0, token, score);
        timers.clear(node, false);
    }

    private void paid(int node, long now) {
        timers.selected(node, now);
        timers.clear(node, true);
        timers.accepted(pool, now);
    }

    private static void expect(int actual, int expected) {
        if (actual != expected) throw new AssertionError("expected " + expected + ", got " + actual);
    }
}
