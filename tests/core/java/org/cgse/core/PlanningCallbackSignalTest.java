// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static org.cgse.core.CapturedRecipe.*;

/** A host exception may resemble malformed input or arithmetic failure.
 * Exercise every poll on a successful path before injecting the same failure once. */
public final class PlanningCallbackSignalTest {
    private enum Path { REUSE, CAPTURED_REUSE, DELIVERY, REPLAN, GRAPH, CAPTURED }

    private static final Map<String, Long> STOCK = Map.of("raw", 1L);
    private static final CapturedCatalog.Entry<String> SOURCE = new CapturedCatalog.Entry<>("mix", "mix",
            new CapturedRecipe<>(List.of(new Input<>(1,
                    List.of(new Candidate<>(new Amount<>("raw", 1), null, false)))),
                    List.of(new Amount<>("P", 1)), false, false));
    private static final GraphRecipe<String> ROW;

    static {
        var budget = budget(() -> false, () -> 0L);
        try (var domain = SOURCE.recipe().domain(budget)) {
            ROW = domain.bind(BigInteger.ZERO, "mix#0", SOURCE.binding());
        }
    }

    private static PlanningBudget budget(BooleanSupplier cancel, LongSupplier clock) {
        return new PlanningBudget(20, 100_000, 100_000, 0, 4L << 20, cancel, clock);
    }

    private static GraphPlan<String> plan(Path path, PlanningBudget b) {
        var compiler = new GraphCompiler<>(List.of(ROW));
        var previous = new GraphPlan<>("P", 1, false, new PlanStep.Batch(ROW.id(), 1), Map.of(ROW.id(), ROW),
                STOCK, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        return switch (path) {
            case GRAPH, REUSE -> {
                var work = new GraphPlanningWork<>(compiler, "P", 1, STOCK, false, true, b);
                if (path == Path.REUSE) work.reuseCandidate(previous);
                yield PlanRetention.solve(work, b);
            }
            case CAPTURED, CAPTURED_REUSE -> {
                var work = new CapturedCatalog<>(List.of(SOURCE)).begin("P", 1, STOCK, false, true, b);
                if (path == Path.CAPTURED_REUSE) work.reuseCandidate(previous);
                yield PlanRetention.solve(work, b).plan();
            }
            case DELIVERY -> {
                var check = new RefillWitnessCheck<>(compiler, STOCK, Set.of(), Map.of(), Set.of(), true, b);
                try (var review = new GraphDeliveryReview<>(previous, false, "P", 1, false, b, check)) {
                    while (review.advance() != TaskState.FINISHED) {}
                    yield review.prefix();
                }
            }
            case REPLAN -> {
                var job = new GraphJobRuntime<>(previous, STOCK, Map.of(), Map.of(), GraphJobRuntime.Backend.GRAPH);
                var work = new RequestPlanningWork<>(compiler, "P", 1, Map.of(), Set.of(), job.beginReplan(),
                        false, false, "REPLAN", CatalystPolicy.MINIMAL, true, false, b, () -> false, ignored -> {});
                yield PlanRetention.solve(work, b);
            }
        };
    }

    private static final class Callback implements BooleanSupplier, LongSupplier {
        final int trip;
        final RuntimeException failure;
        int calls;

        Callback(int trip, RuntimeException failure) {
            this.trip = trip;
            this.failure = failure;
        }

        private void visit() {
            if (++calls == trip) throw failure;
        }

        @Override public boolean getAsBoolean() { visit(); return false; }
        @Override public long getAsLong() { visit(); return 0L; }
    }

    private static int run(Path path, boolean clock, int trip, RuntimeException wrapper, Throwable signal) {
        var callback = new Callback(trip, wrapper);
        PlanningBudget b = null;
        try {
            b = clock ? budget(() -> false, callback) : budget(callback, () -> 0L);
            var p = plan(path, b);
            if (trip != 0) throw new AssertionError(path + " clock=" + clock + " poll=" + trip +
                    " returned " + (p == null ? "no receipt" : p.status()) + " after " + signal);
            if (p == null || !p.status().executable()) throw new AssertionError("missing control " + path);
            PlanVerifier.verifyRuntimeInventory(p);
        } catch (RuntimeException | Error failure) {
            if (failure != signal) throw failure;
        } finally {
            if (b != null && b.reservedBytes() != 0)
                throw new AssertionError("leaked " + b.reservedBytes() + " at " + path + " clock=" + clock +
                        " poll=" + trip + " signal=" + signal);
        }
        return callback.calls;
    }

    private static void controls() {
        var ordinary = new IllegalArgumentException("host fault");
        var b = budget(() -> { throw ordinary; }, () -> 0L);
        try {
            b.checkCancellation();
            throw new AssertionError("ordinary failure suppressed");
        } catch (IllegalArgumentException expected) {
            if (expected != ordinary) throw expected;
        }
        var signal = new CancellationException();
        var async = new CompletionException(signal);
        try {
            budget(() -> false, () -> { throw async; });
            throw new AssertionError("suppressed clock failure");
        } catch (CompletionException expected) {
            if (expected != async) throw expected;
        }
        var owner = budget(() -> false, () -> 0L);
        BooleanSupplier extra = () -> { throw new IllegalArgumentException(signal); };
        try {
            owner.requestCancelled(extra);
            throw new AssertionError("suppressed request cancellation");
        } catch (CancellationException expected) {
            if (expected != signal) throw expected;
        }
        var child = owner.reviewAttempt(extra);
        try {
            child.checkCancellation();
            throw new AssertionError("suppressed attempt cancellation");
        } catch (CancellationException expected) {
            if (expected != signal) throw expected;
        } finally {
            child.closeMemory();
        }
    }

    public static void main(String[] args) {
        int checked = 0;
        for (var path : Path.values()) for (boolean clock : List.of(false, true)) {
            int polls = run(path, clock, 0, null, null);
            for (var signal : List.of(new CancellationException(), new PlanChannel.Conflict(), new LinkageError())) {
                var cause = new CompletionException(signal);
                for (var failure : List.of(new IllegalArgumentException(cause),
                        (ArithmeticException) new ArithmeticException().initCause(cause)))
                    for (int i = 1; i <= polls; i++) {
                        run(path, clock, i, failure, signal);
                        checked++;
                    }
            }
        }
        controls();
        System.out.println("Verified " + checked + " wrapped callbacks");
    }
}
