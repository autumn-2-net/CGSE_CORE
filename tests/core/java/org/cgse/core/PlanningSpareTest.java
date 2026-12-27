// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.concurrent.*;

public final class PlanningSpareTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    // A competitor consumes exactly the space seen by the earlier probe.
    // Exercise both a single request and distinct accounts on a shared cap.
    private static void compete(boolean shared, ExecutorService worker) throws Exception {
        var memory = new PlanningMemory(96);
        var b = new PlanningBudget(0, 128, 96, () -> false, System::nanoTime).memory(memory);
        var other = shared ? new PlanningBudget(0, 128, 96, () -> false, System::nanoTime).memory(memory) : b;
        int[] retired = {0};
        check(b.tryReserveSpare(64));
        b.parked(shortage -> {
            check(shortage == 32 && retired[0] == 0);
            b.release(shortage);
            retired[0]++;
            return true;
        });
        try {
            check(b.availableBytes() == 32);
            check(worker.submit(() -> other.tryReserveSpare(32)).get());
            check(!b.tryReserveSpare(32));
            check(retired[0] == 0 && memory.used() == 96 && b.reservedBytes() == (shared ? 64 : 96));
            check(b.tryReserve(32) && retired[0] == 1 && memory.used() == 96);
            worker.submit(() -> other.release(32)).get();
            b.release(64);
            check(b.reservedBytes() == 0 && memory.used() == 0 && b.searchWork() == 0);
            b.cancel();
            try {
                b.tryReserveSpare(32);
                throw new AssertionError();
            } catch (CancellationException expected) {
                check(retired[0] == 1 && b.reservedBytes() == 0 && memory.used() == 0);
            }
        } finally {
            b.parked(null);
            b.closeMemory();
            if (shared) other.closeMemory();
        }
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            compete(false, worker);
            compete(true, worker);
        } finally {
            worker.shutdownNow();
        }
    }
}
