// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Each available source borrows the same read tool. A projection may
 * inspect all of them but must not consume its siblings' turns. */
public final class CountProjectionAdmissionTest {
    private static final int N = 96;
    private static final Map<String, Long> STOCK = Map.of("p1", 1L, "tool", 1L);
    private enum Mode { DEMAND, SUPPLY, CYCLE }

    public static void main(String[] args) {
        for (var mode : Mode.values()) for (int i = 0; i < (mode == Mode.SUPPLY ? 3 : 4); i++)
            run(mode, i);
        omitted();
    }

    private static GraphCompiler<String> graph(int preheat) {
        var rules = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < N; i++)
            rules.add(new GraphRecipe<>("r"+i, "r"+i, List.of(new GraphRecipe.Slot<>("p"+i, 1),
                    new GraphRecipe.Slot<>("tool", 1)), Map.of("T", 1L, "tool", 1L)));
        var compiler = new GraphCompiler<>(rules);
        for (int i = 0; i < preheat; i++) {
            var b = new PlanningBudget(0, 100_000, () -> false);
            try (var model = root(compiler, b)) { check(model != null, "No preheat"); }
            check(b.reservedBytes() == 0, "Leaked preheat");
        }
        return compiler;
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 0, 32L << 20, () -> false, System::nanoTime);
    }

    private static RecipeCountModel<String> root(GraphCompiler<String> compiler, PlanningBudget b) {
        return RecipeCountModel.create(compiler, "T", 1, STOCK, Map.of(), Set.of(), Set.of(), true, b);
    }

    private static void run(Mode mode, int warm) {
        boolean borrow = warm == 3;
        var compiler = graph(borrow ? 0 : warm);
        var b = budget();
        try (var parent = borrow ? root(compiler, b) : null;
             var demand = new CountDemandSearch<>(compiler, "T", 1, STOCK, Set.of(), Map.of(), Set.of(), false, true, b, 0);
             var supply = new CountSupplySearch<>(compiler, "T", 1, STOCK, Set.of(), false, b, 0);
             var cycle = new CountCyclicStockSearch<>(compiler, "T", 1, STOCK, Set.of(), Map.of(), Set.of(), false, true, b, 0)) {
            if (borrow) {
                demand.shareRows(parent);
                cycle.borrow(parent);
            }
            java.util.function.BooleanSupplier step = switch (mode) {
                case DEMAND -> demand::step;
                case SUPPLY -> supply::step;
                case CYCLE -> cycle::step;
            };
            long start = b.searchTicks();
            // The model pays for 3 distinct ports per recipe and a gross
            // production obligation. A hit pays only the RHS and production,
            // a private overlay pays once per row. Demand then scans rows,
            // sources (including the read tool), terms and initial deficits.
            long setup = borrow ? N+3 : warm == 2 ? 2L*N+2 : 4L*N;
            long units = setup + (mode == Mode.DEMAND ? 8L*N+6 : 0);
            int visits = 0;
            while (b.searchTicks() - start < units * PlanningBudget.WORK_SCALE) {
                long before = b.serviceTicks();
                check(!CountFrontierChecks.visit(b, 1, step), "Premature disposition");
                long used = b.serviceTicks() - before;
                check(used > 0 && used < 2L * PlanningBudget.WORK_SCALE, "Unsplit " + mode + " visit " + used);
                check(++visits < 100_000, "Admission did not finish");
            }
            check(b.searchTicks() - start == units * PlanningBudget.WORK_SCALE && b.cachePreparationWork() == 0,
                    "Incorrect model ledger");
            check(demand.result() == null && supply.result() == null && cycle.result() == null,
                    "Published an unchecked proposal");
            if (mode == Mode.DEMAND && warm != 1) {
                while (!demand.step()) {}
                check(demand.result() != null && demand.result().status().executable(), "Lost executable demand");
                PlanVerifier.verify(demand.result());
            } else {
                b.cancel();
                try {
                    step.getAsBoolean();
                    throw new AssertionError("Cancelled projection continued");
                } catch (CancellationException expected) { check(!supply.blocked(), "Cancelled proof"); }
            }
        }
        check(b.reservedBytes() == 0, "Projection leak");
    }

    private static void omitted() {
        var compiler = graph(0);
        var b = budget();
        try (var parent = root(compiler, b);
             var overlay = parent.new TerminalView(Set.of("p1"))) {
            check(!CountFrontierChecks.visit(b, 1, overlay::step), "Overlay did not pause");
            CountFrontierChecks.finish(b, 1, overlay::step);
            try (var view = overlay.take();
                 var index = new CountDemandIndex<>(compiler, view, "T", true, true, "r1")) {
                int visits = CountFrontierChecks.finish(b, 1, index::step);
                check(visits >= N && index.ready() && index.omittedColumn == 1, "Missing omitted column");
                for (var row : view.constraints) check(!row.terms().containsKey(1), "Stale nonzero column");
                check(parent.constraints.get(0).terms().containsKey(1) && parent.rowKeys.contains("p1") &&
                        !view.rowKeys.contains("p1") && view.sourceCatalog == null, "Overlay changed its source");
            }
        }
        check(b.reservedBytes() == 0, "Omitted column leaked");
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
