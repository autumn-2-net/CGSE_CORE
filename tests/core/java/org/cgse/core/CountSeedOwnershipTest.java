// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** A parent's optional propagation must never narrow a different model,
 * displace an affordable child, or release memory inside a sibling copy. */
public final class CountSeedOwnershipTest {
    private static final List<ExactLinearProgram.Constraint> ROWS =
            List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), TEN));
    private static final long LIMIT = 1 << 20;

    public static void main(String[] args) throws Exception {
        coldAndWarm();
        disabledPreparation();
        eviction();
        interruptedReader();
    }

    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 100_000, bytes, () -> false, System::nanoTime);
    }

    private static void verify(CountBounds bounds) {
        while (!bounds.step()) {}
        if (bounds.declined() || bounds.blocked() || !TEN.equals(bounds.upperBounds()[0]))
            throw new AssertionError("lost x <= 10");
    }

    private static CountBounds.Seed snapshot(PlanningBudget b, CountBounds.Checkpoints cache) {
        try (var parent = new CountBounds(1, ROWS, b, 1)) {
            verify(parent);
            long before = b.threadTicks();
            var seed = parent.snapshot(cache);
            if (seed == null) throw new AssertionError("no checkpoint");
            if (b.threadTicks() != before || b.cachePreparationWork() == 0) throw new AssertionError("unmetered snapshot");
            return seed;
        }
    }

    private static void coldAndWarm() {
        var b = budget(LIMIT);
        long need;
        try (var cold = new CountBounds(1, ROWS, b, 1)) {
            need = b.reservedBytes();
            verify(cold);
        }
        var tight = budget(need);
        try (var seed = snapshot(b, new CountBounds.Checkpoints());
             var warm = new CountBounds(1, ROWS, tight, 1, seed);
             var wider = new CountBounds(2, ROWS, b, 1, seed)) {
            if (tight.searchWork() != 0 || tight.cacheAccessWork() == 0) throw new AssertionError("lookup used search");
            verify(warm);
            verify(wider);
            if (wider.upperBounds()[1] != null) throw new AssertionError("invented bound");
        }
        if (b.reservedBytes() != 0 || tight.reservedBytes() != 0) throw new AssertionError("copy leak");
    }

    private static void disabledPreparation() {
        var b = new PlanningBudget(0, 100_000, 100_000, 0, LIMIT, () -> false, System::nanoTime);
        try (var parent = new CountBounds(1, ROWS, b, 1)) {
            verify(parent);
            long held = b.reservedBytes();
            if (parent.snapshot() != null || b.cachePreparationWork() != 0 || b.reservedBytes() != held)
                throw new AssertionError("A refused checkpoint persisted");
            verify(parent);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("refusal leaked");
    }

    private static void eviction() {
        var b = budget(LIMIT);
        var cache = new CountBounds.Checkpoints();
        try (var pressure = b.retained(cache);
             var first = snapshot(b, cache);
             var next = snapshot(b, cache)) {
            long pair = b.reservedBytes();
            try (var sibling = first.retain()) {
                if (sibling == null || b.reservedBytes() != pair) throw new AssertionError("duplicate charge");
                long need = b.availableBytes() + 1;
                if (b.tryReserveSpare(need)) throw new AssertionError("overcommitted");
                b.reserve(need);
                b.release(need);
                try (var evicted = sibling.retain(); var live = next.retain()) {
                    if (evicted != null || live == null || b.reservedBytes() * 2 != pair)
                        throw new AssertionError("wrong reclamation granularity");
                }
                try (var child = new CountBounds(1, ROWS, b, 1, sibling)) { verify(child); }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("stale alias");
    }

    private static void interruptedReader() throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var arm = new AtomicBoolean();
        var b = new PlanningBudget(0, 100_000, LIMIT, () -> {
            if (!arm.compareAndSet(true, false)) return false;
            entered.countDown();
            try {
                if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("blocked pressure");
            } catch (InterruptedException failure) { throw new AssertionError(failure); }
            return true;
        }, System::nanoTime);
        var worker = Executors.newSingleThreadExecutor();
        var cache = new CountBounds.Checkpoints();
        try (var pressure = b.retained(cache); var seed = snapshot(b, cache)) {
            var task = worker.submit(() -> {
                arm.set(true);
                try (var child = new CountBounds(1, ROWS, b, 1, seed)) {
                    throw new AssertionError("ignored cancellation");
                } catch (CancellationException expected) {}
            });
            try {
                if (!entered.await(10, TimeUnit.SECONDS)) throw new AssertionError("no copy");
                if (b.tryReserve(LIMIT)) throw new AssertionError("released a live reader");
            } finally {
                resume.countDown();
            }
            task.get(10, TimeUnit.SECONDS);
            b.reserve(LIMIT);
            b.release(LIMIT);
        } finally {
            worker.shutdownNow();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("cancelled reader leaked");
    }
}
