// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

public final class NextStartupFeedbackTest {
    private static final long WORK = 60_000_000, MEMORY = 128L << 20;

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
    }

    private static void check(boolean ok, Object reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static Input<String> input(int amount, String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(key ->
                new Candidate<>(new Amount<>(key, amount), null, false)).toList());
    }

    @SafeVarargs
    private static CapturedCatalog.Entry<String> recipe(String id, List<Input<String>> inputs, Amount<String>... out) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, List.of(out), false, false));
    }

    private static Amount<String> output(String key, long n) { return new Amount<>(key, n); }

    private static GraphPlan<String> funded(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock,
                                 int amount, boolean previews) {
        return funded(entries, stock, amount, previews, WORK);
    }

    private static GraphPlan<String> funded(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock,
                                 int amount, boolean previews, long work) {
        var b = new PlanningBudget(0, work, work, 8192, MEMORY, () -> false, System::nanoTime);
        try (var session = new CapturedCatalog<>(entries).begin("T", amount, stock, false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(previews)) {
            while (!session.step()) {}
            var plan = session.result().plan();
            check(plan.status().executable() && plan.missingExact().isEmpty() && plan.amount() == amount, b.diagnostics());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            plan.initialExact().forEach((key, n) ->
                    check(n.compareTo(valueOf(stock.getOrDefault(key, 0L))) <= 0, key));
            var proof = CapturedProof.verify(session.certificate(work, MEMORY), work, MEMORY);
            check(proof.execution() == CountProof.Verdict.VERIFIED &&
                    proof.coverage() == CountProof.Verdict.VERIFIED, proof);
            return plan;
        } finally { check(b.reservedBytes() == 0, b.reservedBytes()); }
    }

    // Neither growth cycle can fund its own first firing. Both must start.
    private static void twoStarts() {
        var entries = List.of(
                recipe("deliver", List.of(input(1, "A"), input(1, "G"), input(1, "D", "E")), output("T", 1)),
                recipe("P", List.of(input(5, "A")), output("B", 5)),
                recipe("Q", List.of(input(5, "B")), output("A", 6)),
                recipe("feed", List.of(input(1, "R")), output("A", 1)),
                recipe("right", List.of(input(5, "G")), output("H", 5)),
                recipe("left", List.of(input(5, "H")), output("G", 6)),
                recipe("extra", List.of(input(1, "U")), output("G", 1)),
                recipe("makeE", List.of(input(1, "raw")), output("E", 1)));
        var stock = Map.of("A", 1L, "G", 1L, "D", 1L, "raw", 11L, "R", 4L, "U", 4L);
        for (boolean preview : List.of(true, false)) {
            var plan = funded(entries, stock, 12, preview);
            check(plan.initial().equals(stock), "both cycles must be started " + plan.initial());
        }
        // New stock makes the original unseeded count choice executable.
        funded(entries, Map.of("A", 5L, "G", 5L, "D", 1L, "raw", 11L), 12, true);
    }

    // Non-unique source of b0. A first-use bound cannot reject the current
    // marginals. The binding (a0,a1) -> (c0,b1) -> (b0,c1) realizes them.
    private static void pairByArrival() {
        var entries = List.of(
                recipe("P", List.of(input(1, "a0", "b0", "c0"), input(1, "a1", "b1", "c1")),
                        output("T", 1), output("U", 1)),
                recipe("decoy", List.of(input(1, "S")), output("b0", 1)),
                recipe("Q", List.of(input(1, "U"), input(1, "S")), output("c0", 1), output("b1", 1), output("V", 1)),
                recipe("R", List.of(input(1, "U"), input(1, "V")), output("b0", 1), output("c1", 1)));
        var plan = funded(entries, Map.of("a0", 1L, "a1", 1L, "S", 1L), 3, true);
        check(plan.initial().equals(Map.of("a0", 1L, "a1", 1L, "S", 1L)), plan.initial());
    }

    // The selected alternatives return different containers. A credit
    // for a container may be used only after the corresponding firing.
    private static void returns() {
        var options = new Input<>(1, List.of(new Candidate<>(output("A", 5), "ra", false),
                new Candidate<>(output("C", 5), "rc", false)));
        var entries = List.of(
                recipe("Z", List.of(input(1, "ra"), input(1, "rc"), input(1, "D", "E")), output("T", 1)),
                recipe("P", List.of(options), output("B", 1)),
                recipe("Q", List.of(input(1, "B")), output("A", 5), output("C", 5)),
                recipe("feed", List.of(input(1, "R")), output("A", 1)),
                recipe("bad", List.of(input(1, "A")), output("ra", 1)),
                recipe("makeE", List.of(input(1, "raw")), output("E", 1)));
        funded(entries, Map.of("A", 1L, "D", 1L, "raw", 2L, "R", 4L), 3, true);
    }

    // Every auxiliary column is monotonically useful and upper bounded by
    // earlier columns. Extending in creation order maximizes all of them.
    private static boolean allowed(CapturedStartupFeedback<String> pass, PlanningBudget b, long... columns) {
        var point = new BigInteger[pass.columns];
        for (int i = 0; i < columns.length; i++) point[i] = valueOf(columns[i]);
        int next = columns.length;
        for (var row : pass.rows) {
            BigInteger available = row.upper();
            for (var term : row.terms().entrySet()) {
                if (term.getKey() != next)
                    available = available.subtract(term.getValue().multiply(point[term.getKey()]));
            }
            point[next] = available.divide(row.terms().get(next));
            next++;
        }
        for (var conflict : pass.guards) if (conflict.impliedBy(point, point, b)) return false;
        return true;
    }

    // Exact order enumeration independent of the planner and its cuts.
    private static boolean schedule(int k, int a, int b, int p, int q) {
        return p + q == 0 || p > 0 && a >= k && schedule(k, a - k, b + k, p - 1, q) ||
                q > 0 && b >= k && schedule(k, a + k + 1, b - k, p, q - 1);
    }

    private static void separationOracle() {
        var budget = budget();
        int checked = 0;
        for (int k = 2; k <= 5; k++) {
            var p = recipe("P", List.of(input(k, "A")), output("B", k)).recipe();
            var q = recipe("Q", List.of(input(k, "B")), output("A", k + 1)).recipe();
            var rows = Map.of("A", Map.of(0, valueOf(k), 1, valueOf(-k - 1), 2, valueOf(-1), 3, valueOf(-2)),
                    "B", Map.of(0, valueOf(-k), 1, valueOf(k), 4, valueOf(-1)));
            for (int a = 0; a < k; a++) for (int b = 0; b < k; b++) {
                var pass = new CapturedStartupFeedback<>(Map.of("A", (long) a, "B", (long) b), Set.of(),
                        new BigInteger[]{ONE, ONE, ZERO, ZERO, ZERO}, rows, budget);
                pass.add(0, p, List.of(Map.of(0, 0)), Set.of());
                pass.add(1, q, List.of(Map.of(0, 1)), Set.of());
                pass.separate();
                check(!allowed(pass, budget, 1, 1, 0, 0, 0), "accepted closed cycle");
                for (int r = 0; r <= k; r++) for (int s = 0; s <= k; s++) for (int t = 0; t <= k; t++)
                    for (int i = 0; i <= 2; i++) for (int j = 0; j <= 2; j++) {
                        if (!schedule(k, a + r + 2 * s, b + t, i, j)) continue;
                        check(allowed(pass, budget, i, j, r, s, t), "pruned an executable order");
                        checked++;
                    }
            }
        }
        System.out.println("Executable count vectors retained = " + checked);
    }

    private static void substitutions() {
        var b = budget();
        var option = input(1, "A", "C", "D");
        var rows = Map.of("A", Map.of(0, valueOf(-1), 1, ONE),
                "C", Map.of(0, valueOf(-2), 2, ONE), "D", Map.of(3, ONE));
        var slots = List.of(Map.of(0, 1, 1, 2, 2, 3));
        var on = new BigInteger[]{ONE, ONE, ONE, ZERO};
        for (var mode : List.of(InputMode.MIXED, InputMode.INDIVISIBLE)) {
            var recipe = recipe("loop", List.of(new Input<>(2, option.candidates(), mode)),
                    output("A", 1), output("C", 2)).recipe();
            boolean mixed = mode == InputMode.MIXED;
            var weights = mixed ? rows : Map.of("A", Map.of(0, valueOf(-1), 1, TWO),
                    "C", Map.of(0, valueOf(-2), 2, TWO), "D", Map.of(3, TWO));
            var pass = new CapturedStartupFeedback<>(Map.of("A", 1L, "C", 1L, "D", 2L),
                    Set.of(), mixed ? on : new BigInteger[]{TWO, ONE, ONE, ZERO}, weights, b);
            pass.add(0, recipe, slots, Set.of());
            pass.separate();
            check(allowed(pass, b, mixed ? 1 : 2, 1, 1, 0) == mixed, mode);
            check(allowed(pass, b, 1, 0, 0, mixed ? 2 : 1), "zero marginal must be an escape");
        }
    }

    // Each firing replenishes both alternatives. After the outside feed,
    // a payable first split is necessary and sufficient for two firings.
    private static void mixedOracle() {
        var b = budget();
        int checked = 0;
        for (int k = 3; k <= 7; k++) for (int a = 1; a <= 4; a++) for (int c = 1; c <= 4; c++) {
            var input = new Input<>(k, List.of(new Candidate<>(output("A", a), null, false),
                    new Candidate<>(output("C", c), null, false)), InputMode.MIXED);
            var p = recipe("P", List.of(input), output("A", a * k), output("C", c * k)).recipe();
            var rows = Map.of("A", Map.of(0, valueOf(-a * k), 1, valueOf(a), 3, valueOf(-a)),
                    "C", Map.of(0, valueOf(-c * k), 2, valueOf(c), 4, valueOf(-c)));
            // The feed increases A after its assigned count has already
            // been reached. This point must be separated on the copy bound.
            var pass = new CapturedStartupFeedback<>(Map.of("A", (long) a, "C", (long) c), Set.of(),
                    new BigInteger[]{TWO, ONE, valueOf(2 * k - 1), valueOf(k - 2), ZERO}, rows, b);
            pass.add(0, p, List.of(Map.of(0, 1, 1, 2)), Set.of());
            pass.add(3, recipe("feed", List.of(), output("A", a)).recipe(), List.of(), Set.of());
            pass.separate();
            check(!allowed(pass, b, 2, 1, 2 * k - 1, k - 2, 0), "redundant mixed cut");
            for (int r = 0; r <= k; r++) for (int s = 0; s <= k; s++) for (int n = 0; n <= 2 * k; n++) {
                if (Math.min(1 + r, n) + Math.min(1 + s, 2 * k - n) < k) continue;
                check(allowed(pass, b, 2, n, 2 * k - n, r, s), "pruned a payable first split");
                checked++;
            }
        }
        System.out.println("Executable mixed allocations retained = " + checked);
    }

    private static void mixedGrowth() {
        var mixed = new Input<>(17, input(1, "A", "C").candidates(), InputMode.MIXED);
        var entries = new ArrayList<>(List.of(
                recipe("Z", List.of(input(1, "D", "E"), input(1, "A", "C")), output("T", 1)),
                recipe("makeE", List.of(input(1, "raw")), output("E", 1)),
                recipe("makeC", List.of(input(1, "R")), output("C", 1)),
                recipe("P", List.of(mixed), output("B", 17)),
                recipe("Q", List.of(input(17, "B")), output("A", 18)),
                recipe("mirror", List.of(input(17, "B")), output("C", 18))));
        var stock = Map.of("A", 1L, "C", 1L, "R", 15L, "D", 1L, "raw", 23L);
        funded(entries, stock, 24, true);
        entries.add(5, recipe("start", List.of(input(1, "R")), output("A", 1)));
        funded(entries, stock, 24, true);
    }

    private static void splitFirstBatch() {
        // Total copies are exactly 5 of each. Neither homogeneous batch
        // can start. Split (2,3) now and (3,2) after the return.
        var mixed = new Input<>(5, input(1, "A", "C").candidates(), InputMode.MIXED);
        var entries = List.of(
                recipe("Z", List.of(input(5, "B"), input(1, "Y")), output("T", 1)),
                recipe("P", List.of(mixed), output("B", 5)),
                recipe("Q", List.of(input(5, "B")), output("A", 3), output("C", 2), output("Y", 1)));
        var plan = funded(entries, Map.of("A", 2L, "C", 3L), 1, true);
        check(plan.initial().equals(Map.of("A", 2L, "C", 3L)), "wrong opening mixture " + plan.initial());
    }

    private static void largeWeights() {
        var b = budget();
        long n = Long.MAX_VALUE;
        var mixed = new Input<>(n, List.of(new Candidate<>(output("A", n), null, false),
                new Candidate<>(output("C", 1), null, false)), InputMode.MIXED);
        var p = recipe("P", List.of(mixed), output("A", n), output("C", n)).recipe();
        var rows = Map.of("A", Map.of(0, valueOf(-n), 1, valueOf(n)),
                "C", Map.of(0, valueOf(-n), 2, ONE, 3, ONE.negate()));
        var pass = new CapturedStartupFeedback<>(Map.of("A", n, "C", n - 2), Set.of(),
                new BigInteger[]{ONE, ONE, valueOf(n - 1), ZERO}, rows, b);
        pass.add(0, p, List.of(Map.of(0, 1, 1, 2)), Set.of());
        pass.separate();
        check(!allowed(pass, b, 1, 1, n - 1, 0), "missing one copy");
        check(allowed(pass, b, 1, 1, n - 1, 1), "last copy funded");
    }

    private static void smallBudget() {
        var entries = List.of(
                recipe("Z", List.of(input(1, "A"), input(1, "D", "E")), output("T", 1)),
                recipe("P", List.of(input(5, "A")), output("B", 5)),
                recipe("Q", List.of(input(5, "B")), output("A", 6)),
                recipe("feed", List.of(input(1, "R")), output("A", 1)),
                recipe("makeE", List.of(input(1, "raw")), output("E", 1)));
        for (long r : List.of(3L, 4L)) {
            var stock = Map.of("A", 1L, "D", 1L, "R", r, "raw", 11L);
            var b = new PlanningBudget(0, 8000, 8000, 8192, MEMORY, () -> false, System::nanoTime);
            try (var session = new CapturedCatalog<>(entries).begin("T", 12, stock, false, true, b)
                    .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
                while (!session.step()) {}
                var plan = session.result().plan();
                if (r == 4) PlanVerifier.verifyRuntimeInventory(plan);
                else check(plan.missingExact().equals(Map.of("R", ONE)), b.diagnostics());
                NextBindingSessionTest.evidence(session, GraphMode.FULL, r == 3, r == 3);
            } finally { check(b.reservedBytes() == 0, b.reservedBytes()); }
        }
    }

    private static void sharedStart() {
        for (boolean feed : List.of(false, true)) for (int width : new int[] {2, 12}) {
            int m = width == 2 ? 3 : 11;
            long unit = width == 2 ? 1 : 3;
            var slots = new ArrayList<Input<String>>();
            var returns = new ArrayList<Amount<String>>();
            var stock = new LinkedHashMap<String, Long>();
            var entries = new ArrayList<CapturedCatalog.Entry<String>>();
            stock.put("S", 1L);
            stock.put("A", (m - 1) * unit * (feed ? 1 : width));
            returns.add(output("Y", 1));
            returns.add(output("A", (feed ? m : 1) * unit * width));
            for (int i = 0; i < width; i++) {
                var key = "b" + i;
                stock.put(key, unit);
                slots.add(new Input<>(m, input((int) unit, "A", key).candidates(), InputMode.MIXED));
                returns.add(output(key, (m - 1) * unit));
            }
            entries.add(recipe("Z", List.of(input(1, "U"), input(1, "Y")), output("T", 1)));
            entries.add(recipe("P", slots, output("U", 1)));
            if (feed) {
                stock.put("R", (long) (m - 1) * (width - 1));
                entries.add(recipe("feed", List.of(input(1, "R")), output("A", unit)));
            }
            entries.add(new CapturedCatalog.Entry<>("Q", "Q", new CapturedRecipe<>(
                    List.of(input(1, "U"), input(1, "S")), returns, false, false)));
            // First P pays m-1 copies of A and one b_i per slot. Q pays
            // for the complementary second firing only after it receives U.
            for (boolean preview : List.of(true, false)) funded(entries, stock, 1, preview, 140_000);
        }
    }

    private static void jointOracle() {
        var b = budget();
        int checked = 0;
        for (int m = 1; m <= 4; m++) for (int unit = 1; unit <= 3; unit++) {
            var a = new Candidate<>(output("A", unit), null, false);
            var left = new Input<>(m, List.of(a, new Candidate<>(output("B", 2), null, false)), InputMode.MIXED);
            var right = new Input<>(m, List.of(a, new Candidate<>(output("C", 3), null, false)), InputMode.MIXED);
            var recipe = recipe("P", List.of(input(1, "A"), left, right),
                    output("A", 100), output("B", 100), output("C", 100)).recipe();
            var rows = Map.of("A", Map.of(0, valueOf(-99), 1, valueOf(unit), 3, valueOf(unit), 5, ONE.negate()),
                    "B", Map.of(0, valueOf(-100), 2, TWO, 6, ONE.negate()),
                    "C", Map.of(0, valueOf(-100), 4, valueOf(3), 7, ONE.negate()));
            for (int initial : new int[] {0, m}) {
                var stock = Map.of("A", 2L * m * unit, "B", 1L, "C", 2L);
                var pass = new CapturedStartupFeedback<>(stock, Set.of(), new BigInteger[] {
                        TWO, valueOf(2 * m - initial), valueOf(initial), valueOf(m), valueOf(m), ZERO, ZERO, ZERO}, rows, b);
                pass.add(0, recipe, List.of(Map.of(0, 0), Map.of(0, 1, 1, 2), Map.of(0, 3, 1, 4)), Set.of());
                pass.separate();
                check(!allowed(pass, b, 2, 2 * m - initial, initial, m, m, 0, 0, 0), "pooled fractional copies");
                // Enumerate two firings independently. Each i,j is the
                // number of B,C copies in the first firing. The second can
                // use any remainder after the first returns all three keys.
                for (int nb = 0; nb <= 2 * m; nb++) for (int nc = 0; nc <= 2 * m; nc++)
                    for (int addA = 0; addA <= 1; addA++) for (int addB = 0; addB <= 1; addB++)
                        for (int addC = 0; addC <= 1; addC++) {
                            boolean payable = false;
                            for (int i = Math.max(0, nb - m); i <= Math.min(nb, m); i++)
                                for (int j = Math.max(0, nc - m); j <= Math.min(nc, m); j++)
                                    payable |= 1 + unit * (2 * m - i - j) <= stock.get("A") + addA &&
                                            2 * i <= stock.get("B") + addB && 3 * j <= stock.get("C") + addC;
                            if (!payable) continue;
                            check(allowed(pass, b, 2, 2 * m - nb, nb, 2 * m - nc, nc, addA, addB, addC),
                                    "lost a funded allocation");
                            checked++;
                        }
            }
        }
        System.out.println("Executable joint allocations retained = " + checked);
    }

    private static void augmentingPath() {
        var b = budget();
        var n = valueOf(Long.MAX_VALUE);
        var match = new CapturedFiringMatch<String>(b);
        match.slot(n);
        match.edge("A", TWO, 0, n);
        match.edge("B", TWO, 1, n);
        match.slot(n);
        match.edge("B", TWO, 2, n);
        match.edge("C", TWO, 3, n);
        match.slot(n);
        match.edge("A", TWO, 4, n);
        var cut = match.match(key -> key.equals("C") ? n.multiply(TWO).subtract(ONE) : n.multiply(TWO));
        check(cut != null && cut.demand().equals(n.multiply(valueOf(3))), "lost residual path");
        check(match.match(key -> n.multiply(TWO)) == null, "new grant ignored");
        var batch = new HashMap<Integer, Long>();
        match.writeBatch(batch);
        check(batch.equals(Map.of(1, Long.MAX_VALUE, 3, Long.MAX_VALUE, 4, Long.MAX_VALUE)), batch);
        check(b.nodes() < 1000, "enumerated copies");
    }

    private static void wholeStacks() {
        var b = budget();
        var x = new Input<>(7, input(1, "A", "B").candidates(), InputMode.INDIVISIBLE);
        var y = new Input<>(7, input(1, "A", "C").candidates(), InputMode.INDIVISIBLE);
        var p = recipe("P", List.of(x, y), output("U", 1)).recipe();
        var slots = List.of(Map.of(0, 1, 1, 2), Map.of(0, 3, 1, 4));
        var pass = new CapturedStartupFeedback<>(Map.of("A", 7L, "B", 7L), Set.of(),
                new BigInteger[]{TWO, ONE, ONE, ONE, ONE}, Map.of(), b);
        pass.add(0, p, slots, Set.of());
        pass.separate();
        check(pass.firstCopies.equals(Map.of(2, 1L, 3, 1L)), pass.firstCopies);
        try (var domain = new CapturedRecipeDomain<>(p, b);
             var recovery = new CapturedAllocationRecovery<>(p, domain, TWO,
                     List.of(Map.of(0, ONE, 1, ONE), Map.of(0, ONE, 1, ONE)), b)) {
            recovery.firstBatch(slots, pass.firstCopies);
            while (!recovery.step()) {}
            var first = domain.ordinal(List.of(Map.of(1, 7L), Map.of(0, 7L)));
            var second = domain.ordinal(List.of(Map.of(0, 7L), Map.of(1, 7L)));
            check(recovery.results().equals(List.of(first, second)), recovery.results());
        }
        check(b.reservedBytes() == 0, "stack recovery leaked");
    }

    public static void main(String[] args) {
        sharedStart();
        jointOracle();
        augmentingPath();
        wholeStacks();
        separationOracle();
        substitutions();
        mixedOracle();
        mixedGrowth();
        splitFirstBatch();
        largeWeights();
        smallBudget();
        twoStarts();
        pairByArrival();
        returns();
    }
}
