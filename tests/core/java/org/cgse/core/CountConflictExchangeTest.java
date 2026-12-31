// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

public final class CountConflictExchangeTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    // A successful order needs at least one of the two sources. All
    // coefficients are positive, hence every conjunction below is forbidden.
    private static CountConflict clause(int boost) {
        return new CountConflict(List.of(new ExactLinearProgram.Constraint(
                Map.of(0, BigInteger.ONE, 1, BigInteger.valueOf(boost)), BigInteger.ZERO)));
    }

    private static RecipeCountModel<String> model(PlanningBudget b, String goal) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 2; i++) recipes.add(new GraphRecipe<>("p" + i, "p" + i,
                List.of(new GraphRecipe.Slot<>("R", 1)), Map.of(goal, 1L)));
        return Objects.requireNonNull(RecipeCountModel.forProofs(new GraphCompiler<>(recipes), goal, 1,
                Map.of("R",1L), Map.of(), Set.of(), Set.of(), true, b));
    }

    private static void exchange(boolean publishing) {
        var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        try (var shared = new OrderProofs<>(model(b, "T"), b);
             var local = model(b, "T"); var pool = new CountConflictPool(b);
             var foreign = model(b, "U")) {
            var exchange = shared.connect(local, pool);
            Runnable within = publishing ? exchange::publish : exchange::receive;
            var a = clause(1);
            if (publishing) pool.add(List.of(a));
            else shared.publish(shared.model, List.of(a));
            var tiny = b.availableBytes();
            b.reserve(tiny);
            try {
                within.run();
                check((publishing ? shared.forModel(local) : pool.snapshot()).isEmpty(), "ignored pressure");
                var work = b.nodes();
                within.run();
                check(work == b.nodes(), "pressure without release repeated translation");
            } finally { b.release(tiny); }
            within.run();
            check((publishing ? shared.forModel(local) : pool.snapshot()).equals(List.of(a)), "missed retry");
            var work = b.nodes();
            for (int i = 0; i < 200; i++) within.run();
            check(work == b.nodes(), "unchanged receiver replayed the stream");
            check(shared.forModel(foreign).isEmpty(), "unrelated catalog");
            local.graphMode = GraphMode.ACYCLIC;
            check(shared.forModel(local).isEmpty(), "reduced graph proof");
            local.graphMode = GraphMode.FULL;

            for (int id = 2; id <= 130; id++) {
                if (publishing) shared.publish(shared.model, List.of(clause(id)));
                else pool.add(List.of(clause(id)));
            }
            check((publishing ? shared.forModel(local) : pool.snapshot()).contains(a), "spurious eviction");
            long request = b.availableBytes() + 1;
            try (var pressure = b.retained(publishing ? shared : pool)) {
                b.reserve(request);
            }
            check(!(publishing ? shared.forModel(local) : pool.snapshot()).contains(a), "fixture did not evict");
            try {
                within.run();
                work = b.nodes();
                within.run();
                check(work == b.nodes(), "eviction retried despite unchanged shortage");
            } finally { b.release(request); }
            within.run();
            check((publishing ? shared.forModel(local) : pool.snapshot()).contains(a), "lost eviction invalidation");
        }
        check(b.reservedBytes() == 0, "leaked handoff memory");
    }

    private enum Scope { COPY, REVERSE, EXCLUDED, INVENTORY, GOAL, AMOUNT, FORCE, EXTERNAL,
                         BINDING, SLOT, OUTPUT, TERMINAL, CANCEL }

    private static GraphRecipe<String> recipe(int i, Scope change) {
        String id = "r" + i;
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.add(new GraphRecipe.Slot<>("ore", 1));
        if (i == 63) {
            for (int j = 0; j < 128; j++)
                inputs.add(new GraphRecipe.Slot<>("ore", 1, change == Scope.SLOT && j == 127 ? 128 : j));
        }
        return new GraphRecipe<>(id, change == Scope.BINDING && i == 63 ? "other" : id,
                inputs, Map.of("plate", change == Scope.OUTPUT && i == 63 ? 2L : 1L));
    }

    private static CountConflict twice(int i) {
        return new CountConflict(List.of(CountConflict.bound(i, BigInteger.TWO, true)));
    }

    // Identical recipe ids and capped inventory views cannot certify the
    // scope. All 64 original columns spend at least one of the single ore.
    private static void scope(Scope change) {
        var b = new PlanningBudget(0, 100_000, 100_000, 0, 16L << 20, () -> false, System::nanoTime);
        var first = new ArrayList<GraphRecipe<String>>();
        var second = new ArrayList<GraphRecipe<String>>();
        var amounts = new LinkedHashMap<String, BigInteger>();
        amounts.put("ore", BigInteger.ONE);
        for (int i = 0; i < 64; i++) {
            first.add(recipe(i, Scope.COPY));
            second.add(recipe(i, change));
            amounts.put("k" + i, BigInteger.ONE);
        }
        if (change == Scope.REVERSE) Collections.reverse(second);
        var wide = BigInteger.ONE.shiftLeft(80);
        amounts.put("last", wide);
        var stock = PlanningInventory.exactSnapshot(amounts);
        if (change == Scope.INVENTORY) amounts.put("last", wide.add(BigInteger.ONE));
        var copy = PlanningInventory.exactSnapshot(amounts);
        var goals = Map.of("k0", 1L);
        var external = Set.of("supply");
        var excluded = Set.of("disabled");
        var owner = RecipeCountModel.forProofs(new GraphCompiler<>(first), "plate", 1, stock, goals,
                external, excluded, true, b);
        var other = new GraphCompiler<>(second);
        try (var shared = new OrderProofs<>(owner, b); var pool = new CountConflictPool(b);
             var local = change == Scope.TERMINAL
                     ? RecipeCountModel.terminalProposal(other, "plate", 1, copy, goals, external, excluded, true, b)
                     : RecipeCountModel.forProofs(other, "plate", change == Scope.AMOUNT ? 2 : 1, copy,
                             change == Scope.GOAL ? Map.of("k0", 2L) : goals,
                             change == Scope.EXTERNAL ? Set.of("other") : external,
                             change == Scope.EXCLUDED ? Set.of("inactive") : excluded, change != Scope.FORCE, b)) {
            var fact = twice(0);
            shared.publish(owner, List.of(fact));
            var exchange = shared.connect(local, pool);
            boolean permuted = change == Scope.REVERSE;
            if (!permuted) b.charge(b.remainingWork());
            b.compilationCharge(b.remainingCompilationWork());
            long start = b.threadTicks();
            int turns = 0;
            do {
                long before = b.serviceTicks();
                boolean done = CountFrontierChecks.visit(b, 1, exchange::ready);
                check(b.serviceTicks() - before <= PlanningBudget.WORK_SCALE, "unsplit comparison " + change);
                check(pool.isEmpty() && b.threadTicks() == start, "partial import or paid scope check");
                if (done) break;
                check(++turns < 512, "no matching progress");
                if (change == Scope.CANCEL && turns == 20) {
                    b.cancel();
                    try { exchange.ready(); throw new AssertionError("ignored cancellation"); }
                    catch (CancellationException expected) { check(pool.isEmpty(), "partial export"); }
                    return;
                }
            } while (true);
            exchange.receive();
            if (change != Scope.COPY && !permuted) {
                check(pool.isEmpty() && !b.workRejected(), "foreign fact admitted " + change);
                long done = b.serviceTicks();
                exchange.receive();
                check(b.serviceTicks() == done, "rechecked a rejected frozen scope");
                return;
            }
            check(turns > 64, "wide scope was not split");
            var received = pool.snapshot();
            if (permuted) {
                check(received.equals(List.of(twice(63))) && b.threadTicks() > start, "free or wrong remapping");
            } else {
                check(received.size() == 1 && received.get(0) == fact && start == b.threadTicks() &&
                        !b.workRejected(), "rebuilt an aligned fact");
            }
            long paid = b.threadTicks();
            exchange.publish();
            check(paid == b.threadTicks(), "immediate reverse translation");
        } finally {
            check(b.reservedBytes() == 0, "scope leak " + change);
        }
    }

    private static void simultaneous() {
        var b = new PlanningBudget(0, 100_000, () -> false);
        try (var shared = new OrderProofs<>(model(b, "T"), b);
             var local = model(b, "T"); var pool = new CountConflictPool(b)) {
            var exchange = shared.connect(local, pool);
            shared.publish(shared.model, List.of(twice(0)));
            pool.add(List.of(twice(1)));
            exchange.receive();
            exchange.publish();
            var both = List.of(twice(0), twice(1));
            check(pool.snapshot().containsAll(both) && shared.forModel(local).containsAll(both),
                    "skipped an independent pending publication");
        }
        check(b.reservedBytes() == 0, "bidirectional exchange leak");
    }

    private static void incremental() {
        var b = new PlanningBudget(0, 100_000, () -> false);
        try (var shared = new OrderProofs<>(model(b, "T"), b);
             var local = model(b, "T"); var pool = new CountConflictPool(b)) {
            var exchange = shared.connect(local, pool);
            long previous = -1;
            for (int i = 1; i <= 128; i++) {
                shared.publish(shared.model, List.of(clause(i)));
                long paid = b.threadTicks(), service = b.serviceTicks();
                exchange.receive();
                exchange.publish();
                long delta = b.serviceTicks() - service;
                check(paid == b.threadTicks() && delta > 0, "recharged a settled proof");
                if (i > 2) check(previous == delta, "single append rescanned the pool");
                previous = delta;
            }
            check(pool.snapshot().size() == 128, "incomplete differential");
        }
        check(b.reservedBytes() == 0, "incremental exchange leak");
    }

    public static void main(String[] args) {
        exchange(false);
        exchange(true);
        simultaneous();
        incremental();
        for (var change : Scope.values()) scope(change);
    }
}
