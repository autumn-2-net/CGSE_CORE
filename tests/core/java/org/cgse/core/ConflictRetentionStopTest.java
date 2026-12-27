// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** A partial conflict copy never transfers its workspace until retain returns. */
public final class ConflictRetentionStopTest {
    public static void main(String[] args) {
        var first = new CountConflict(List.of());
        var data = Collections.nCopies(4, first);
        for (int i = 1; i <= 4; i++) {
            int at = i;
            var pool = new PlanningMemory(2048);
            var checks = new AtomicInteger();
            var b = new PlanningBudget(0, 1024, () -> checks.incrementAndGet() >= at).memory(pool);
            var dest = new ArrayList<>(List.of(first));
            b.reserve(8);
            try {
                CountMapping.retain(dest, data, b);
                throw new AssertionError("cancel swallowed");
            } catch (CancellationException ok) {
                if (!dest.equals(List.of(first)) || b.reservedBytes() != 8 || pool.used() != 8)
                    throw new AssertionError("stopped at " + at + " size=" + dest.size() + " held=" + pool.used());
            } finally {
                b.release(8);
                b.closeMemory();
            }
        }
        var b = new PlanningBudget(0, 1024, 260, () -> false, System::nanoTime);
        var dest = new ArrayList<CountConflict>();
        long held = CountMapping.retain(dest, data, b);
        if (dest.size() != 2 || held != 256 || held != b.reservedBytes())
            throw new AssertionError("normal admission refusal lost its prefix");
        b.release(held);
    }
}
