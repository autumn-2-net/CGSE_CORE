// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** A nomination is a one-turn preference. The actual alarm and receipt survive. */
public final class JitRetrySignalTest {
    public static void main(String[] args) {
        Object a = new String("line"), b = new String("line");
        var q = waiting(a);
        int first = q.poolReturned(1, a), second = q.poolReturned(2, a);
        q.selected(first, 1);
        q.clear(first, true);
        q.accepted(a, 1);
        check(q.pendingRelease(second, a) && !q.pendingRelease(second, b), "owner identity");
        q.accepted(a, 1);
        check(!q.pendingRelease(second, a), "spent release");
        q = waiting(a);
        int probe = q.poolReturned(3, a, true);
        q.poolReturned(4, a);
        check(!q.pendingRelease(probe, a), "tentative release");
        q = waiting(a);
        first = q.poolReturned(5, a);
        q.schedule(8, 2, 7, 0, a, 3);
        check(!q.pendingRelease(first, a) && q.nextDue() == 7, "stale alarm");

        for (int mode = 0; mode < 4; mode++) {
            q = waiting(a);
            first = q.poolReturned(6, a);
            q.selected(first, 1);
            q.clear(first, true);
            q.accepted(a, 1);
            int due = q.due(5, true);
            check(due >= 0, "lost first deadline");
            q.selected(mode == 3 ? due : 8, 5);
            int next = q.due(mode == 1 ? 6 : 5, mode != 2);
            if (mode == 0) {
                check(next < 0 && q.nextDue() == 5, "lost deferred deadline");
                next = q.due(5, true);
            }
            check(next >= 0 && next != due, "did not serve next deadline");
        }
        System.out.println("JitRetrySignalTest PASS");
    }

    private static JitRetryQueue waiting(Object token) {
        var queue = new JitRetryQueue();
        for (int i = 0; i < 5; i++) queue.schedule(i, 0, 5, 0, token, 1);
        return queue;
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
