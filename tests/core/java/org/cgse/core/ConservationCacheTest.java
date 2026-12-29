// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;
import java.util.concurrent.CancellationException;

/** The cache records an already checked nonnegative conservation ray.
 * Its optional write must not be a prerequisite to delivering the proof.
 */
public final class ConservationCacheTest {
    private static final class Gate {
        GraphCompiler<Key> compiler;
        final String mode;
        int calls;

        Gate(String mode) { this.mode = mode; }

        // Fail only while key A participates in a compiler transaction
        // following a cold certificate lookup. Constructing or hashing a recipe
        // outside the optional publication must keep working normally.
        void write() {
            if (compiler == null || calls != 0 || !Thread.holdsLock(compiler)) return;
            var cache = compiler.cacheMetrics().caches().get("quantity_certificate");
            if (cache.misses() == 0 || cache.entries() != 0) return;
            calls++;
            if (mode.contains("cancel")) throw new CancellationException("cancel on cache insertion");
            if (mode.contains("error")) throw new LinkageError("fatal cache insertion");
            if (mode.contains("limit")) throw new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT);
            if (mode.contains("fault")) throw new IllegalStateException("cache insert fault");
        }
    }

    private record Key(String name, Gate gate) {
        @Override public int hashCode() {
            if (gate != null) gate.write();
            return name.hashCode();
        }
    }

    private static GraphRecipe<Key> arc(String id, Key in, long a, Key out, long b) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, a)), Map.of(out, b));
    }

    private static void run(String mode) {
        var gate = new Gate(mode);
        var a = new Key("A", gate);
        var b = new Key("B", null);
        var t = new Key("T", null);
        var stock = Map.of(a, 1L);
        var c = new GraphCompiler<>(List.of(arc("split", a, 1, b, 2), arc("join", b, 2, a, 1), arc("make", b, 1, t, 1)));
        gate.compiler = c;
        boolean disabled = mode.contains("disabled");
        var budget = new PlanningBudget(0, 2_000_000, 2_000_000, disabled ? 0 : 2_000_000,
                64L << 20, () -> false, System::nanoTime);
        boolean signal = false;
        try {
            if (mode.startsWith("natural")) {
                var work = new GraphPlanningWork<>(c, t, 3, stock, Set.of(), Map.of(), false, true, budget).missingPreview(false);
                try {
                    while (!work.step()) {}
                    if (work.result().result() != GraphPlan.Result.INFEASIBLE || !work.originalProofComplete())
                        throw new AssertionError("lost certificate on optional insertion");
                } finally { work.close(); }
            } else {
                var q = new QuantityAnalysis<>(c, t, 3, stock, Set.of(), Map.of(), Set.of(), budget, true);
                try {
                    while (!q.step()) {}
                    if (!q.blocked()) throw new AssertionError("lost original deficit");
                } finally { q.discard(); }
            }
        } catch (CancellationException ex) {
            if (!mode.contains("cancel")) throw ex;
            signal = true;
        } catch (LinkageError ex) {
            if (!mode.contains("error")) throw ex;
            signal = true;
        }
        if (gate.calls != (disabled ? 0 : 1)) throw new AssertionError(mode + ": cache gate " + gate.calls);
        if (signal != (mode.contains("cancel") || mode.contains("error"))) throw new AssertionError("signal lost");
        if (budget.reservedBytes() != 0) throw new AssertionError("retained=" + budget.reservedBytes());
        long retained = c.cacheMetrics().caches().get("quantity_certificate").entries();
        if (retained != (mode.contains("control") ? 1 : 0)) throw new AssertionError(mode + ": retained " + retained);
    }

    public static void main(String[] args) {
        var modes = args.length == 0 ? List.of("disabled", "control", "limit", "fault", "cancel", "error") : List.of(args);
        for (var mode : modes) {
            run(mode);
            if (args.length == 0) run("natural" + mode);
        }
    }
}
