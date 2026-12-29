// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

public final class WorkerMemoryTest {
    static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void credits() throws Exception {
        var p = new PlanningWorkspaces(128, 4, 32);
        check(p.available() == 256 && p.acquire(0, 160) && p.borrowed() == 0, "Worker and shared credit");
        check(p.acquire(0, 96) && p.borrowed() == 96 && !p.acquire(1, 1), "Idle workers cannot be double spent");
        p.release(3, 128);
        check(p.acquire(1, 32) && p.acquire(2, 32) && p.borrowed() == 0, "Foreign release");
        p.release(-1, 192);
        check(p.available() == 256 && p.borrowed() == 0, "Credit retained");

        // Interleave a real pending owner request with a loan. Reentering the
        // monitor removes any dependency on which waiting thread the VM picks.
        var owner = new FutureTask<>(() -> p.acquire(3, 32));
        Thread thread = new Thread(owner);
        synchronized (p) {
            thread.start();
            long start = System.nanoTime();
            while (thread.getState() != Thread.State.BLOCKED && System.nanoTime() - start < 5_000_000_000L)
                Thread.yield();
            check(thread.getState() == Thread.State.BLOCKED, "Owner did not post a request");
            check(!p.acquire(1, 225) && p.acquire(1, 224), "Borrower took a pending owner's credit");
        }
        check(owner.get(5, TimeUnit.SECONDS) && p.available() == 0, "Pending owner lost credit");
        p.release(2, 256);

        long expected = 0;
        var random = new Random(61229);
        for (int i = 0; i < 20000; i++) {
            int worker = random.nextInt(5) - 1;
            int n = random.nextInt(65);
            if (n <= expected && random.nextBoolean()) {
                p.release(worker, n);
                expected -= n;
            } else {
                boolean fits = expected + n <= 256;
                check(p.acquire(worker, n) == fits, "Changed aggregate cap");
                if (fits) expected += n;
            }
            check(p.available() == 256 - expected && p.borrowed() >= 0 && p.borrowed() <= 128,
                    "Transferred credits lost");
        }
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1000, 128, () -> false, System::nanoTime);
    }

    private static void shared() {
        var pool = new PlanningMemory(184);
        var a = budget().parallelMemory(4, 32).memory(pool);
        var b = a.independentSolve(() -> false);
        check(pool.used() == 0 && a.memoryLimitBytes() == 256 && b.memoryLimitBytes() == 256, "Eager allocation");
        a.reserve(160);
        check(b.availableBytes() == 24 && !b.tryReserve(25) && b.peakBytes() == 0, "Ignored global rejection");
        b.reserve(24);
        pool.limit(400);
        check(b.availableBytes() == 72 && !a.tryReserve(73), "Two attempts doubled live memory");
        b.reserve(72);
        check(a.shortage(3) == 3 && a.availableBytes() == 0, "Wrong local shortage");
        a.release(160);
        b.release(96);
        check(a.availableBytes() == 256 && pool.used() == 0, "Reservation leaked");
        a.closeMemory();
        var off = budget();
        check(!off.tryReserve(129) && off.memoryLimitBytes() == 128, "Opt out changed");
        check(budget().parallelMemory(Integer.MAX_VALUE, 1).memoryLimitBytes() == 128L + Integer.MAX_VALUE,
                "Theoretical width allocated credits before use");
        try {
            budget().parallelMemory(3, Long.MAX_VALUE);
            throw new AssertionError("Overflow");
        } catch (ArithmeticException expected) {}
    }

    private static void scheduled() throws Exception {
        var global = new PlanningMemory(256);
        var b = budget().parallelMemory(4, 32).memory(global);
        var barrier = new CyclicBarrier(4);
        try (var s = new PlanningScheduler(4, 1, 100, 1_000_000)) {
            var outcome = s.submit(new PlanningScheduler.Work<Integer>() {
                CompletableFuture<List<Integer>> batch;

                @Override public boolean advance(PlanningScheduler.Slice slice) {
                    if (batch != null) {
                        check(new HashSet<>(batch.join()).size() == 4, "Missing worker");
                        check(b.reservedBytes() == 256 && !b.tryReserveSpare(1), "Budget overrun");
                        b.release(256);
                        return true;
                    }
                    var tasks = new ArrayList<Supplier<Integer>>();
                    for (int i = 0; i < 4; ++i) tasks.add(() -> {
                        int lane = PlanningScheduler.workerIndex();
                        b.reserve(32);
                        try { barrier.await(5, TimeUnit.SECONDS); }
                        catch (Exception e) { throw new AssertionError(e); }
                        b.reserve(32);
                        return lane;
                    });
                    batch = slice.fork(tasks);
                    return false;
                }
                public CompletableFuture<?> waitingFor() { return batch; }
                public Integer result() { return Math.toIntExact(b.peakBytes()); }
            }, b);
            check(outcome.get(10, TimeUnit.SECONDS) == 256, "Wrong peak");
        }
        check(b.reservedBytes() == 0 && global.used() == 0, "Parallel release");
    }

    public static void main(String[] args) throws Exception {
        credits();
        shared();
        scheduled();
    }
}
