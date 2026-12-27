// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;

/** Independent prefix enumeration and adversarial replay of first-use cuts. */
public final class FirstProductionTest {
    private static final String T = "T", R = "R", C = "C", D = "D";

    private static GraphRecipe<String> row(String id, String key, long units, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, units)), out);
    }

    private static List<GraphRecipe<String>> chain(boolean catalyst) {
        return List.of(row("press", R, 3, Map.of(T, 1L)),
                row("cut", C, 1, Map.of(R, 2L)),
                row("return", T, 1, catalyst ? Map.of(T, 1L, C, 3L) : Map.of(C, 3L)));
    }

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static boolean blocked(GraphCompiler<String> compiler, Map<String, Long> stock, boolean closureOnly) {
        var budget = new PlanningBudget(0, 65536, () -> false);
        try (var check = new MissingStockAnalysis<>(compiler, T, stock, Set.of(), Set.of(), Set.of(), true, budget)) {
            while (!(closureOnly ? check.stepReachability() : check.step())) { }
            return check.blocked();
        } finally {
            require(budget.reservedBytes() == 0);
        }
    }

    private static boolean replay(List<GraphRecipe<String>> rows, Map<String, Long> stock, Set<String> external,
                                  String... keys) {
        var budget = new PlanningBudget(0, 65536, () -> false);
        try (var check = new FirstProduction.Replay<>(rows, T, stock, external, budget)) {
            for (var key : keys) check.append(key);
            while (!check.step()) { }
            var result = check.rejectedOriginal();
            require(check.step() && check.rejectedOriginal() == result);
            return result;
        } finally {
            require(budget.reservedBytes() == 0);
        }
    }

    private static void reinvest(boolean catalyst) {
        var rows = chain(catalyst);
        var compiler = new GraphCompiler<>(rows);
        var low = Map.of(C, 1L);
        var enough = Map.of(C, 2L);
        require(!blocked(compiler, low, true));
        require(blocked(compiler, low, false));
        require(replay(rows, low, Set.of(), T, R, C));
        require(!replay(rows, enough, Set.of(), T, R, C));
        require(!blocked(compiler, enough, false));

        // Only one press can start directly. The first T then unlocks all five cycles.
        var push = new PlanStep.Sequence(List.of(new PlanStep.Batch("cut", 2), new PlanStep.Batch("press", 1)));
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("return", 1),
                new PlanStep.Batch("cut", 3), new PlanStep.Batch("press", 2)));
        var word = new PlanStep.Sequence(List.of(push, new PlanStep.Repeat(body, 5)));
        var table = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var row : rows) table.put(row.id(), row);
        var plan = new GraphPlan<>(T, 5, true, word, table, enough, Map.of(T, 1L), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
    }

    private static void scope() {
        var rows = chain(false);
        var low = Map.of(C, 1L);
        require(!replay(rows, Map.of(T, 1L, C, 1L), Set.of(), T, R, C));
        require(!replay(rows, low, Set.of(T), T, R, C));
        require(!replay(rows, low, Set.of(R), T, R, C));
        require(!replay(rows, low, Set.of(C), T, R, C));
        require(!replay(rows, low, Set.of(), T, R));             // omitted last key
        require(!replay(rows, low, Set.of(), T, R, R, C));       // repeated key
        require(!replay(rows, low, Set.of(), R, C));             // wrong target
        require(!replay(rows, low, Set.of(), T, C));             // disconnected edge
        require(!replay(rows, low, Set.of(), T, R, D));          // unrelated key
        require(!replay(rows, PlanningInventory.exactSnapshot(Map.of(C, BigInteger.ONE.shiftLeft(91))),
                Set.of(), T, R, C));
        require(!replay(rows, Map.of(C, Long.MAX_VALUE - 10), Set.of(), T, R, C));
        require(!replay(List.of(rows.get(0), row("loss", C, 1, Map.of(C, 1L, R, 2L)), rows.get(2)),
                low, Set.of(), T, R, C));
        for (var extra : List.of(row("side", D, 1, Map.of("side", 1L, C, 3L)),
                row("spare", D, 1, Map.of(T, 1L)), row("feed", D, 1, Map.of(R, 1L)))) {
            var full = new ArrayList<>(rows);
            full.add(extra);
            var stock = Map.of(C, 1L, D, 1L);
            // Deliberately incomplete producer map. The verifier still sees the physical row.
            var omitted = new GraphCompiler<>(full, Map.of(T, List.of(rows.get(0)), R, List.of(rows.get(1)),
                    C, List.of(rows.get(2))));
            require(!blocked(omitted, stock, false));
            require(!replay(full, stock, Set.of(), T, R, C));
            require(oracle(full, stock));
        }
        var budget = new PlanningBudget(0, 100, () -> false);
        require(FirstProduction.begin(new GraphCompiler<>(rows, GraphMode.ACYCLIC, rows), T, low, Set.of(),
                Set.of(), budget) == null);
        require(FirstProduction.begin(new GraphCompiler<>(rows), T, low, Set.of(), Set.of("cut"), budget) == null);
        require(FirstProduction.begin(new GraphCompiler<>(rows, GraphMode.FULL, rows), T, low, Set.of(),
                Set.of(), budget) == null);
    }

    private static long failure(boolean cancel, long limit, long memory, boolean migrate) throws Exception {
        var rows = new ArrayList<>(chain(false));
        for (int i = 0; i < 100; i++) rows.add(row("x" + i, D, 1, Map.of("y" + i, 2L)));
        var pool = new PlanningMemory(memory);
        var budget = new PlanningBudget(0, limit, () -> false).memory(pool);
        var worker = migrate ? Executors.newSingleThreadExecutor() : null;
        try (var cut = new FirstProduction.Replay<>(rows, T, Map.of(C, 1L), Set.of(), budget)) {
            cut.append(T);
            cut.append(R);
            cut.append(C);
            if (memory < 1000) {
                require(cut.step() && !cut.rejectedOriginal());
                return 0;
            }
            try {
                int turns = 0;
                while (!(worker != null && (turns & 1) == 1 ? worker.submit(cut::step).get() : cut.step())) {
                    if (cancel) budget.cancel();
                    turns++;
                }
                require(cut.rejectedOriginal());
                return budget.nodes();
            } catch (CancellationException | PlanningBudget.Exhausted stop) {
                require(!cut.rejectedOriginal() && cut.step() && !cut.rejectedOriginal());
                return -1;
            }
        } finally {
            if (worker != null) worker.shutdownNow();
            try { require(budget.reservedBytes() == 0 && pool.used() == 0); }
            finally { budget.closeMemory(); }
        }
    }

    // All non-T actions below consume an acyclic upstream resource. Enumerate
    // the exact finite prefix language including all competing uses and returns.
    private static boolean oracle(List<GraphRecipe<String>> rows, Map<String, Long> stock) {
        var seen = new HashSet<Map<String, Long>>();
        var todo = new ArrayDeque<Map<String, Long>>();
        todo.add(stock);
        while (!todo.isEmpty()) {
            var have = todo.remove();
            if (have.getOrDefault(T, 0L) > 0) return true;
            if (!seen.add(have)) continue;
            next: for (var row : rows) {
                for (var e : row.inputs().entrySet())
                    if (have.getOrDefault(e.getKey(), 0L) < e.getValue()) continue next;
                var after = new LinkedHashMap<>(have);
                row.inputs().forEach((k, v) -> after.merge(k, -v, Math::addExact));
                row.outputs().forEach((k, v) -> after.merge(k, v, Math::addExact));
                todo.add(after);
            }
        }
        return false;
    }

    // An entire upstream run covers the shortage, but it needs the
    // target itself. Test the proposed cut without the easier reachability
    // closure, including an independent bypass and input returned in part.
    private static void singleLot() {
        for (long initial = 1; initial <= 3; initial++) {
            for (long catalyst = 0; catalyst <= 2; catalyst++) {
                for (boolean externalSource : List.of(false, true)) {
                    var rows = new ArrayList<>(List.of(
                            row("p", R, 3, Map.of(T, 4L)),
                            row("s", C, 2, Map.of(R, 3L, C, 1L)),
                            row("cycle", T, 1, Map.of(C, 2L))));
                    if (externalSource) rows.add(row("bypass", D, 1, Map.of(C, 2L)));
                    var stock = Map.of(R, initial, C, catalyst, D, 1L);
                    boolean possible = oracle(rows, stock);
                    for (int turn = 0; turn < 2; turn++) {
                        var budget = new PlanningBudget(0, 65536, () -> false);
                        try (var bound = FirstProduction.begin(new GraphCompiler<>(rows), T, stock,
                                Set.of(), Set.of(), budget)) {
                            require(bound != null);
                            while (!bound.step()) { }
                            require(bound.blocked() != possible);
                        }
                        require(budget.reservedBytes() == 0);
                        Collections.reverse(rows);
                    }
                }
            }
        }
    }

    private static void differential() {
        var random = new Random(812937);
        int hits = 0, reachable = 0, missed = 0;
        for (int sample = 0; sample < 640; sample++) {
            var rows = new ArrayList<GraphRecipe<String>>();
            long use = random.nextInt(3) + 1L;
            var outputs = new LinkedHashMap<String, Long>();
            outputs.put(R, 1L + random.nextInt(3));
            if (use > 1 && random.nextBoolean()) outputs.put(C, use - 1);
            rows.add(row("p", R, 1L + random.nextInt(11), Map.of(T, 1L)));
            rows.add(row("u", C, use, outputs));
            rows.add(row("back", T, 1, random.nextBoolean() ? Map.of(T, 1L, D, 1L) : Map.of(D, 1L)));
            rows.add(row("v", D, 1, Map.of(C, 1L + random.nextInt(2))));
            if (random.nextInt(4) == 0) rows.add(row("split", D, 1, Map.of(R, 1L, C, 1L)));
            if (random.nextInt(5) == 0) rows.add(row("other", R, 2, Map.of(T, 2L)));
            Collections.shuffle(rows, random);
            var stock = Map.of(C, (long) random.nextInt(4), R, (long) random.nextInt(3), D, (long) random.nextInt(3));
            boolean possible = oracle(rows, stock);
            boolean old = blocked(new GraphCompiler<>(rows), stock, true);
            boolean now = blocked(new GraphCompiler<>(rows), stock, false);
            require(!now || !possible);
            require(!old || now);
            if (possible) reachable++;
            else if (now && !old) hits++;
            else if (!now) missed++;
            Collections.reverse(rows);
            require(now == blocked(new GraphCompiler<>(rows), stock, false));
        }
        require(hits > 0 && reachable > 0 && missed > 0);
        System.out.println("first_use=640 reachable=" + reachable + " added=" + hits + " unknown=" + missed);
    }

    public static void main(String[] args) throws Exception {
        reinvest(false);
        reinvest(true);
        scope();
        long work = failure(false, 10000, 1 << 18, false);
        require(work > 0 && work == failure(false, 10000, 1 << 18, true));
        require(failure(false, work / 2, 1 << 18, false) == -1);
        require(failure(true, 10000, 1 << 18, false) == -1);
        require(failure(false, 10000, 900, false) == 0);
        singleLot();
        differential();
    }
}
