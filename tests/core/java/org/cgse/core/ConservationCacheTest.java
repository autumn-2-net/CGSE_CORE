// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;
import java.util.concurrent.CancellationException;

/** The cache records an already checked nonnegative conservation ray.
 * Its optional write must not be a prerequisite to delivering the proof.
 */
public final class ConservationCacheTest {
    /** Learn the last paid search point before transfer on a clean run.
     * No lock callbacks, thread names or private phase numbers are needed. */
    private static final class Gate {
        final GraphCompiler<String> compiler;
        final String mode;
        final long cut;
        PlanningBudget budget;
        long last = -1;
        int calls;

        Gate(GraphCompiler<String> compiler, String mode, long cut) {
            this.compiler = compiler;
            this.mode = mode;
            this.cut = cut;
        }

        boolean stop() {
            if (budget == null || calls != 0 || budget.cachePreparationWork() == 0 ||
                    compiler.quantityReceipts.present()) return false;
            last = budget.searchTicks();
            if (last != cut) return false;
            calls++;
            if (mode.contains("cancel")) throw new CancellationException("cancel on cache insertion");
            if (mode.contains("error")) throw new LinkageError("fatal cache insertion");
            if (mode.contains("limit")) throw new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT);
            if (mode.contains("fault")) throw new IllegalStateException("cache insert fault");
            return false;
        }
    }

    private static GraphRecipe<String> arc(String id, String in, long a, String out, long b) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, a)), Map.of(out, b));
    }

    private static long run(String mode, long cut) {
        var t = "T";
        var stock = Map.of("A", 1L);
        var c = new GraphCompiler<>(List.of(arc("split", "A", 1, "B", 2), arc("join", "B", 2, "A", 1),
                arc("make", "B", 1, t, 1)));
        var gate = new Gate(c, mode, cut);
        boolean disabled = mode.contains("disabled");
        var budget = new PlanningBudget(0, 2_000_000, 2_000_000, disabled ? 0 : 2_000_000,
                64L << 20, gate::stop, System::nanoTime);
        gate.budget = budget;
        boolean signal = false;
        try {
            if (mode.startsWith("natural")) {
                var work = new GraphPlanningWork<>(c, t, 3, stock, Set.of(), Map.of(), false, true, budget).missingPreview(false);
                try {
                    while (!work.step()) {}
                    if (work.result().status().proof() != PlanningStatus.Proof.INFEASIBLE || !work.originalProofComplete())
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
        if (gate.calls != (disabled || cut == -1 ? 0 : 1)) throw new AssertionError(mode + ": cache gate " + gate.calls);
        if (signal != (mode.contains("cancel") || mode.contains("error"))) throw new AssertionError("signal lost");
        if (budget.reservedBytes() != 0) throw new AssertionError("retained=" + budget.reservedBytes());
        long retained = c.cacheMetrics().caches().get("quantity_certificate").entries();
        if (retained != (mode.contains("control") ? 1 : 0)) throw new AssertionError(mode + ": retained " + retained);
        return gate.last;
    }

    private static void run(String mode) {
        var control = mode.startsWith("natural") ? "naturalcontrol" : "control";
        long cut = run(control, -1);
        if (cut < 0) throw new AssertionError("no charged proof transfer");
        run(mode, cut);
    }

    public static void main(String[] args) {
        var modes = args.length == 0 ? List.of("disabled", "control", "limit", "fault", "cancel", "error") : List.of(args);
        for (var mode : modes) {
            run(mode);
            if (args.length == 0) run("natural" + mode);
        }
    }
}
