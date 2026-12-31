// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Closed support can cross an order boundary without rebuilding any rows. */
public final class CountTransferTurnsTest {
    private enum Mode { EXACT, REVERSED, REORDERED_GOALS, REBOUND, FILTERED, CANCELLED }
    private static final int WIDTH = 96;
    private static final Map<String, Long> STOCK = PlanningInventory.snapshot(Map.of("p1", 1L, "tool", 1L));
    private static final Map<String, Long> EMPTY = PlanningInventory.snapshot(Map.of());

    public static void main(String[] args) {
        for (var mode : Mode.values()) run(mode);
        for (boolean reverse : List.of(false, true)) adopted(reverse);
        for (var resource : Resource.values()) {
            compare(resource, false);
            compare(resource, true);
        }
    }

    private enum Resource { INVENTORY, GOALS, EXTERNAL }

    /** A copied scope is a cache comparison, including exact wide values.
     * Neither the match nor a last-key mismatch may transfer a checked prefix. */
    private static void compare(Resource kind, boolean change) {
        var compiler = new GraphCompiler<>(List.of(source(1)));
        var values = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < WIDTH; i++) values.put("m" + i, BigInteger.ONE);
        var last = "m" + (WIDTH - 1);
        if (kind == Resource.INVENTORY) values.put(last, BigInteger.ONE.shiftLeft(72));
        var inventory = kind == Resource.INVENTORY ? PlanningInventory.exactSnapshot(values) : STOCK;
        var goals = kind == Resource.GOALS ? PlanningInventory.exactSnapshot(values) : EMPTY;
        var external = kind == Resource.EXTERNAL ? Set.copyOf(values.keySet()) : Set.<String>of();
        if (change) {
            if (kind == Resource.EXTERNAL) {
                values.remove(last);
                values.put("other", BigInteger.ONE);
            } else values.put(last, values.get(last).add(BigInteger.ONE));
        }
        var copiedInventory = kind == Resource.INVENTORY ? PlanningInventory.exactSnapshot(values) : inventory;
        var copiedGoals = kind == Resource.GOALS ? PlanningInventory.exactSnapshot(values) : goals;
        var copiedExternal = kind == Resource.EXTERNAL
                ? Collections.unmodifiableSet(new LinkedHashSet<>(values.keySet())) : external;
        var b = new PlanningBudget(0, 100_000, 100_000, 0, 1L << 20, () -> false, System::nanoTime);
        try (var search = new IntegerCountSearch<>(compiler, "T", 1, inventory, goals, external, Set.of(),
                     false, true, b, 0); var proofs = new OrderProofs<String>(null, b)) {
            check(search.prepare() && search.admitted(), "Missing scout");
            b.compilationCharge(b.remainingCompilationWork());
            b.charge(b.remainingWork());
            long start = b.threadTicks();
            var result = new IntegerCountSearch.Handoff[1];
            for (int i = 0; ; i++) {
                long before = b.serviceTicks();
                boolean done = CountFrontierChecks.visit(b, 1, () -> {
                    result[0] = search.joinFullSearch(compiler, "T", 1, copiedInventory, copiedGoals, copiedExternal,
                            Set.of(), false, true, b, 0, proofs);
                    return result[0] != IntegerCountSearch.Handoff.PENDING;
                });
                check(b.serviceTicks() - before <= 2L * PlanningBudget.WORK_SCALE, "Unsplit " + kind);
                check(start == b.threadTicks() && !b.workRejected(), "Paid comparison on " + kind);
                if (done) break;
                check(proofs.model == null && i <= 2 * WIDTH, "Premature adoption or repeated comparison");
            }
            check(result[0] == (change ? IntegerCountSearch.Handoff.DECLINED : IntegerCountSearch.Handoff.TRANSFERRED),
                    "Incorrect scope for " + kind);
            check((proofs.model == null) == change && b.cacheAccessWork() > 0, "Invalid proof exchange");
        }
        check(b.reservedBytes() == 0, "Retained " + kind);
    }

    private static GraphRecipe<String> source(int i) {
        return new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>("p" + i, 1), new GraphRecipe.Slot<>("tool", 1)),
                Map.of("T", 1L, "tool", 1L));
    }

    // A third frontier already owns the order clauses. Once the destination
    // takes this scout it must finish that comparison on its own visits.
    private static void adopted(boolean reverse) {
        var rows = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < WIDTH; i++) rows.add(source(i));
        var owner = new GraphCompiler<>(rows);
        var origin = new GraphCompiler<>(rows);
        if (reverse) Collections.reverse(rows);
        var destination = new GraphCompiler<>(rows);
        var b = new PlanningBudget(0, 100_000, 100_000, 0, 4L << 20, () -> false, System::nanoTime);
        var model = RecipeCountModel.forProofs(owner, "T", 1, EMPTY, EMPTY, Set.of(), Set.of(), true, b);
        try (var proofs = new OrderProofs<>(model, b);
             var search = new IntegerCountSearch<>(origin, "T", 1, EMPTY, EMPTY, Set.of(), Set.of(),
                     false, true, b, 0)) {
            // Every recipe requires an unavailable p_i.
            proofs.publish(model, List.of(new CountConflict(List.of())));
            check(search.prepare() && search.admitted(), "no frontier");
            b.charge(b.remainingWork());
            b.compilationCharge(b.remainingCompilationWork());
            long paid = b.threadTicks();
            var result = new IntegerCountSearch.Handoff[1];
            CountFrontierChecks.finish(b, 1, () -> {
                result[0] = search.joinFullSearch(destination, "T", 1, EMPTY, EMPTY, Set.of(), Set.of(),
                        false, true, b, 0, proofs);
                return result[0] != IntegerCountSearch.Handoff.PENDING;
            });
            check(result[0] == (reverse ? IntegerCountSearch.Handoff.SHARED : IntegerCountSearch.Handoff.TRANSFERRED),
                    "abandoned retained owner");
            check(!search.infeasible() && proofs.model == model, "adopted an unfinished comparison");
            int turns = CountFrontierChecks.finish(b, 1, search::step);
            check(turns > WIDTH / 8 && search.infeasible() && !b.workRejected() && b.threadTicks() == paid,
                    "did not resume the adopted exchange");
        }
        check(b.reservedBytes() == 0, "adoption leak");
    }

    private static Map<String, Long> goals(String a, String b) {
        var order = new LinkedHashMap<String, Long>();
        order.put(a, 1L);
        order.put(b, 1L);
        return PlanningInventory.snapshot(order);
    }

    private static void run(Mode mode) {
        var rows = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < WIDTH; i++) rows.add(source(i));
        var origin = new GraphCompiler<>(rows);
        if (mode == Mode.REVERSED) Collections.reverse(rows);
        if (mode == Mode.REBOUND) rows.set(WIDTH - 1, source(WIDTH - 1));
        // Seeing all ids via tool is insufficient when no producer of T
        // remains in the index. The destination cannot even reach tool.
        var destination = mode == Mode.FILTERED
                ? new GraphCompiler<>(rows, Map.of("tool", List.copyOf(rows))) : new GraphCompiler<>(rows);
        var oldGoals = mode == Mode.REORDERED_GOALS ? goals("tool", "extra") : EMPTY;
        var newGoals = mode == Mode.REORDERED_GOALS ? goals("extra", "tool") : EMPTY;
        var b = new PlanningBudget(0, 100_000, 100_000, 0, 1L << 20, () -> false, System::nanoTime);
        try (var search = new IntegerCountSearch<>(origin, "T", 1, STOCK, oldGoals, Set.of(), Set.of(),
                    false, true, b, 0); var proofs = new OrderProofs<String>(null, b)) {
            check(search.prepare() && search.admitted(), "No scout");
            b.compilationCharge(b.remainingCompilationWork());
            long start = b.threadTicks();
            IntegerCountSearch.Handoff[] result = new IntegerCountSearch.Handoff[1];
            java.util.function.BooleanSupplier transfer = () -> {
                result[0] = search.joinFullSearch(destination, "T", 1, STOCK, newGoals,
                        Set.of(), Set.of(), false, true, b, 0, proofs);
                return result[0] != IntegerCountSearch.Handoff.PENDING;
            };
            for (int i = 0; ; i++) {
                long before = b.serviceTicks();
                boolean done = CountFrontierChecks.visit(b, 1, transfer);
                check(b.serviceTicks() - before <= 2L * PlanningBudget.WORK_SCALE, "Unsplit transfer");
                check(start == b.threadTicks() && b.cachePreparationWork() == 0, "Recompiled destination");
                if (done) break;
                check(proofs.model == null && i < 1_000, "Premature or stalled adoption");
                if (mode == Mode.CANCELLED) {
                    b.cancel();
                    try { transfer.getAsBoolean(); throw new AssertionError("Cancelled transfer resumed"); }
                    catch (CancellationException expected) { check(proofs.model == null, "Cancelled proof"); }
                    break;
                }
            }
            var expected = switch (mode) {
                case EXACT -> IntegerCountSearch.Handoff.TRANSFERRED;
                case REVERSED, REORDERED_GOALS -> IntegerCountSearch.Handoff.SHARED;
                case REBOUND, FILTERED -> IntegerCountSearch.Handoff.DECLINED;
                case CANCELLED -> IntegerCountSearch.Handoff.PENDING;
            };
            check(expected == result[0], mode + " returned " + result[0]);
            check((proofs.model != null) == (mode == Mode.EXACT || mode == Mode.REVERSED || mode == Mode.REORDERED_GOALS),
                    "Wrong proof owner");
            if (proofs.model != null) check(proofs.model.recipes.get(0).id().equals("r0"), "Renumbered live branch");
        }
        check(b.reservedBytes() == 0, "Retained source match");
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
