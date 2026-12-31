// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** StartupCutProbe and StartupFamilyProbe, with a self-contained finite-net oracle. */
public final class HistoricalStartupBoxTest {
    private static final Set<String> CYCLE = Set.of("ab", "ba", "finish");

    public static void main(String[] args) throws Exception {
        fixed();
        thresholds();
        finite();
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 128L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    private static GraphRecipe<String> arc(String id, String from, long take, String to, long give) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, take)), Map.of(to, give));
    }

    private static int id(RecipeCountModel<String> model, String name) {
        for (int i = 0; i < model.recipes.size(); i++) if (model.recipes.get(i).id().equals(name)) return i;
        throw new AssertionError(name);
    }

    private static BigInteger[] vector(RecipeCountModel<String> m, Set<String> support) {
        return m.recipes.stream().map(r -> support.contains(r.id()) ? ONE : ZERO).toArray(BigInteger[]::new);
    }

    private static RecipeCountModel<String> model(GraphCompiler<String> c, Map<String, Long> stock,
                                                   Set<String> external, PlanningBudget b) {
        return Objects.requireNonNull(RecipeCountModel.create(c, "T", 1, stock, Map.of(), external, Set.of(), true, b));
    }

    private static CountStartup.Cut separate(RecipeCountModel<String> model, BigInteger[] counts, PlanningBudget b) {
        long held = b.reservedBytes();
        try (var task = new CountStartup<>(model, counts, b)) {
            while (!task.step()) {}
            return task.cut();
        } finally {
            check(b.reservedBytes() == held, "separator leak");
        }
    }

    private static void verifyDomain(RecipeCountModel<String> m, CountConflict conflict, PlanningBudget b) {
        var lo = new BigInteger[m.recipes.size()];
        Arrays.fill(lo, ZERO);
        var hi = new BigInteger[lo.length];
        hi[id(m, "X")] = hi[id(m, "Y")] = ZERO;
        var restricted = conflict.propagate(lo, hi, b);
        check(restricted != null && restricted.row() != null && restricted.row().upper().signum() == 0, "no propagation");
        check(restricted.row().terms().equals(Map.of(id(m, "ab"), ONE, id(m, "ba"), ONE, id(m, "finish"), ONE)),
                "wrong coordinate mapping");
        hi[id(m, "X")] = null;
        check(conflict.propagate(lo, hi, b) == null, "lost exit");
    }

    private static void fixed() throws Exception {
        var recipes = new ArrayList<>(List.of(arc("ab", "A", 2, "B", 1), arc("ba", "B", 1, "A", 3),
                arc("finish", "A", 3, "T", 1), arc("X", "X", 1, "A", 1), arc("Y", "Y", 1, "B", 1)));
        var compiler = new GraphCompiler<>(recipes);
        var b = budget(1_000_000);
        var journal = new CountProof.Journal(1L << 20);
        b.proofJournal(journal);
        try (var m = model(compiler, Map.of("A", 1L, "X", 1L, "Y", 1L), Set.of(), b)) {
            var selected = vector(m, CYCLE);
            var cut = Objects.requireNonNull(separate(m, selected, b));
            check(cut.guard().required().terms().keySet().equals(Set.of(id(m, "X"), id(m, "Y"))), "missing exits");
            verifyDomain(m, cut.conflict(), b);
            compiler.countSessions.remember(m, CountSessionBudgetTest.evidence(m, cut.conflict()), b);
            check(CountReceiptChecks.replay(compiler.countSessions, m, b).isEmpty(), "startup cut escaped into arithmetic cache");
            check(separate(m, vector(m, Set.of("ab", "ba", "finish", "X")), b) == null, "active exit blocked");
            try (var shared = new OrderProofs<>(m, b)) {
                shared.publish(m, List.of(cut.conflict()));
                Collections.reverse(recipes);
                try (var other = model(new GraphCompiler<>(recipes), m.stock, Set.of(), b)) {
                    var imported = shared.forModel(other);
                    check(imported.size() == 1, "order-local evidence lost");
                    verifyDomain(other, imported.get(0), b);
                }
                for (var external : List.of(Set.<String>of(), Set.of("A"))) {
                    try (var other = model(compiler, Map.of("A", external.isEmpty() ? 2L : 1L), external, b)) {
                        check(shared.forModel(other).isEmpty(), "stock scope");
                        check(separate(other, vector(other, CYCLE), b) == null, "new stock ignored");
                    }
                }
            }
            var limited = budget(1000);
            check(cut.equals(separate(m, selected, limited)), "low-work evidence");
            var tiny = budget(1);
            try {
                separate(m, selected, tiny);
                throw new AssertionError("search limit swallowed");
            } catch (PlanningBudget.Exhausted expected) {
                check(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong work boundary");
            }
            var pressure = budget(1000);
            pressure.reserve(pressure.availableBytes() - 1500);
            try {
                check(separate(m, selected, pressure) == null, "published partial result");
            } finally {
                pressure.release(pressure.reservedBytes());
            }
            try (var task = new CountStartup<>(m, selected, limited)) {
                check(!task.step() && task.cut() == null, "premature cut");
                limited.cancel();
                task.step();
                throw new AssertionError("swallowed cancellation");
            } catch (CancellationException expected) {
                check(limited.reservedBytes() == 0, "cancel leak");
            }
        }
        check(b.reservedBytes() == 0, "model leak");
        var file = Files.createTempFile("startup", ".cgp");
        try {
            journal.write(file);
            var archive = CountProof.read(file);
            check(archive.executions().size() == 3, "incomplete archived family");
            for (var proof : archive.executions()) {
                check(ExecutionProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "archive");
                // A previously excluded exit is now enabled at the initial marking.
                var in = new ArrayList<>(proof.inputs());
                var out = new ArrayList<>(proof.outputs());
                in.add(Collections.nCopies(proof.initial().size(), ZERO));
                out.add(Collections.nCopies(proof.initial().size(), ONE));
                var bad = new ExecutionProof.Certificate(proof.scope(), proof.kind(), proof.initial(), proof.goal(),
                        in, out, List.of(), proof.marked());
                check(ExecutionProof.verify(bad, 1_000_000) == CountProof.Verdict.INVALID, "missing exit accepted");
            }
        } finally {
            Files.deleteIfExists(file);
        }
        for (int j = 0; j < 80; j++) recipes.add(arc("peer" + j, "B", 1, "A", 3));
        try (var m = model(new GraphCompiler<>(recipes), Map.of("A", 1L, "X", 1L, "Y", 1L), Set.of(), b)) {
            var cut = Objects.requireNonNull(separate(m, vector(m, CYCLE), b));
            check(cut.idle().terms().size() == 83 && cut.active().terms().size() == 83, "truncated family");
        }
        check(b.reservedBytes() == 0, "large family leak");
    }

    private static void thresholds() {
        var b = budget(1_000_000);
        for (boolean reusable : new boolean[]{true, false}) {
            var change = new GraphRecipe<>("change", "change",
                    List.of(new GraphRecipe.Slot<>("A", 1, 0, true, reusable)), Map.of("A", 1L, "B", 1L));
            var compiler = new GraphCompiler<>(List.of(change, arc("finish", "A", 2, "T", 1)));
            try (var m = model(compiler, Map.of("A", 1L), Set.of(), b)) {
                var cut = separate(m, vector(m, Set.of("change", "finish")), b);
                check((cut != null) == reusable, "reusable return counted as growth");
            }
        }
        check(b.reservedBytes() == 0, "configuration leak");
    }

    private static void finite() {
        var rng = new Random(7331);
        int cuts = 0, states = 0;
        for (int trial = 0; trial < 256; trial++) {
            int n = 3 + rng.nextInt(4);
            var rs = new ArrayList<GraphRecipe<String>>();
            for (int i = 0; i < 3 * n; i++) {
                int from = i < n ? i : rng.nextInt(n);
                int to = i < n ? (i + 1) % n : (from + 1 + rng.nextInt(n - 1)) % n;
                int take = rng.nextInt(2) + 1;
                rs.add(arc("edge" + i, "k" + from, take, "k" + to, 1 + rng.nextInt(take)));
            }
            rs.add(arc("goal", "k0", 2, "T", 1));
            var stock = Map.of("k" + rng.nextInt(n), 1L + rng.nextInt(3));
            var b = budget(1_000_000);
            try (var m = model(new GraphCompiler<>(rs), stock, Set.of(), b)) {
                for (int j = 0; j < 8; j++) {
                    var counts = new BigInteger[m.recipes.size()];
                    Arrays.setAll(counts, i -> rng.nextBoolean() ? ONE : ZERO);
                    var cut = separate(m, counts, b);
                    if (cut == null) continue;
                    cuts++;
                    check(cut.conflict().impliedBy(counts, counts, b), "cut failed to separate");
                    states += bfs(m, cut);
                }
            }
            check(b.reservedBytes() == 0, "finite leak");
        }
        check(cuts > 0 && states > cuts, "empty coverage");
        System.out.println("PASS startup supports=2048 cuts=" + cuts + " states=" + states);
    }

    // Inputs and outputs are raw, non-expanding physical arcs. No solver
    // classification or numerical relaxation participates in this check.
    private static int bfs(RecipeCountModel<String> m, CountStartup.Cut cut) {
        var seen = new HashSet<List<Long>>();
        var q = new ArrayDeque<List<Long>>();
        var start = m.keys.stream().map(k -> m.stock.getOrDefault(k, 0L)).toList();
        seen.add(start);
        q.add(start);
        while (!q.isEmpty()) {
            var state = q.removeFirst();
            for (int i = 0; i < m.recipes.size(); i++) {
                var r = m.recipes.get(i);
                var next = new ArrayList<>(state);
                boolean enabled = true;
                for (var e : r.inputs().entrySet()) {
                    int k = m.ids.get(e.getKey());
                    if (next.set(k, next.get(k) - e.getValue()) < e.getValue()) enabled = false;
                }
                if (!enabled) continue;
                check(!cut.idle().terms().containsKey(i), "blocked recipe reachable before exit");
                if (cut.guard().required().terms().containsKey(i)) continue;
                r.outputs().forEach((key, amount) -> {
                    int k = m.ids.get(key);
                    next.set(k, next.get(k) + amount);
                });
                if (seen.add(next)) q.add(next);
            }
        }
        return seen.size();
    }
}
