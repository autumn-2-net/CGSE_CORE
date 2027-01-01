// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.cgse.core.PlanningBudget.CandidateOrigin;
import org.cgse.core.PlanningBudget.CandidateOutcome;

/** A slow host clock cannot stall the second worker or hide the first receipt. */
public final class PlanningTelemetryTest {
    public static void main(String[] args) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pause = new AtomicBoolean();
        var b = new PlanningBudget(0, 100, 1024, () -> false, () -> {
            if (!pause.getAndSet(false)) return 0L;
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("clock held the accounting lock");
            } catch (InterruptedException e) { throw new AssertionError(e); }
            return 250L;
        });
        b.start();
        if (b.metricsEnabled() || !b.candidates().origins().isEmpty() || b.metrics().peakActiveWorkers() != 0)
            throw new AssertionError("reading a disabled account enabled collection");
        b.enableMetrics();
        var origin = CandidateOrigin.INTEGER_COUNTS;
        var first = b.observeCandidate(origin);
        var second = b.observeCandidate(origin);
        var slow = new FutureTask<Void>(() -> {
            try (var scope = b.work(PlanningBudget.Phase.VERIFY)) {
                long work = b.threadTicks(), time = System.nanoTime();
                b.charge(1);
                pause.set(true);
                first.finish(CandidateOutcome.ACCEPTED);
                b.charge(1);
                first.visit(work, time);
            }
            return null;
        });
        new Thread(slow).start();
        try {
            if (!entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("missing acceptance report");
            if (b.candidates().firstVerifiedSearchWork() != 1) throw new AssertionError("late first acceptance");
            try (var scope = b.work(PlanningBudget.Phase.VERIFY)) {
                b.charge(1);
                second.finish(CandidateOutcome.ACCEPTED);
                second.finish(CandidateOutcome.ABANDONED);
            }
        } finally { release.countDown(); }
        slow.get(5, TimeUnit.SECONDS);
        var snapshot = b.candidates();
        var counts = snapshot.origins().get(origin);
        if (snapshot.firstVerifiedSearchWork() != 1 || snapshot.firstVerifiedElapsedNanos() != 250 ||
                counts.accepted() != 2 || counts.abandoned() != 0 || counts.validationWork() != 1 ||
                b.searchWork() != 3 || b.metrics().peakActiveWorkers() != 2)
            throw new AssertionError(snapshot);
    }
}
