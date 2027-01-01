// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

/** Physical orders are the oracle. No test infers feasibility from a balance row. */
public final class NextPoolBoundsTest {
    private static void check(boolean ok, Object reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, work, 8192, 64L << 20, () -> false, System::nanoTime);
    }

    private static Input<String> slot(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k ->
                new Candidate<>(new Amount<>(k, 1), null, false)).toList());
    }

    private static CapturedCatalog.Entry<String> rule(String id, List<Input<String>> in, String... keys) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(in,
                Arrays.stream(keys).map(k -> new Amount<>(k, 1)).toList(), false, false));
    }

    private static List<CapturedCatalog.Entry<String>> branches() {
        var rules = new ArrayList<CapturedCatalog.Entry<String>>();
        var branches = new ArrayList<Input<String>>();
        for (int i = 0; i < 8; i++) {
            branches.add(slot("part" + i));
            rules.add(rule("make" + i, List.of(slot("left", "right")), "part" + i));
        }
        rules.add(rule("deliver", branches, "target"));
        return rules;
    }

    private static void run(List<CapturedCatalog.Entry<String>> rules, Map<String, Long> stock,
                            boolean preview, Map<String, BigInteger> expected) {
        var b = budget(100_000);
        try (var w = new CapturedCatalog<>(rules).begin("target", 10, stock, false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(preview)) {
            while (!w.step()) {}
            var p = w.result().plan();
            check(p.status().executable() == expected.isEmpty() && p.missingExact().equals(expected), b.diagnostics());
            // A missing catalyst has no first producer. In the other negative
            // order 8 * 10 parts cost 80 units of left/right. Only 79 are
            // stocked, and the two competing feeders both charge one bulk.
            // Require the global cut and the payable witness to replay.
            boolean blocked = !expected.isEmpty();
            NextBindingSessionTest.evidence(w, GraphMode.FULL, blocked, blocked);
            if (expected.isEmpty()) {
                PlanVerifier.verify(p);
                PlanVerifier.verifyRuntimeInventory(p);
            } else {
                check(p.status().conditionalPreview() != blocked && w.originalProofComplete() == blocked, b.diagnostics());
                PlanVerifier.verifyRuntimeInventory(new GraphPlan<>("target", 10, false, p.steps(), p.recipes(),
                        p.initialExact(), p.seeds(), Map.of(), PlanningStatus.funded(), 0, 0));
            }
            var paid = PlanVerifier.initialExact(p.steps(), p.recipes(), "target", 10, p.seeds());
            check(paid.equals(p.initialExact()), paid);
            paid.forEach((k, n) -> check(n.subtract(valueOf(stock.getOrDefault(k, 0L))).max(ZERO)
                    .equals(expected.getOrDefault(k, ZERO)), k));
        } finally { check(b.reservedBytes() == 0, b.reservedBytes()); }
    }

    private static void stockFirst() {
        var rules = branches();
        rules.add(rule("feedLeft", List.of(slot("bulk")), "left"));
        rules.add(rule("feedRight", List.of(slot("bulk")), "right"));
        rules.add(rule("prepare", List.of(slot("extra")), "intermediate"));
        rules.add(rule("finish", List.of(slot("intermediate")), "right"));
        for (boolean preview : new boolean[]{true, false})
            run(rules, Map.of("left", 40L, "right", 39L, "extra", 1L), preview, Map.of());
        run(rules, Map.of("left", 40L, "right", 39L), true, Map.of("bulk", ONE));
        Collections.reverse(rules);
        run(rules, Map.of("left", 40L, "right", 39L, "extra", 1L), true, Map.of());
    }

    private static void circulatingInput() {
        var rules = branches();
        for (String product : List.of("left", "right"))
            rules.add(rule(product, List.of(slot("catalyst"), slot("bulk")), product, "used"));
        rules.add(rule("restore", List.of(slot("used")), "catalyst"));
        rules.add(rule("prepare", List.of(slot("extra")), "intermediate"));
        rules.add(rule("start", List.of(slot("intermediate")), "used"));
        run(rules, Map.of("bulk", 80L, "extra", 1L), true, Map.of());
        rules.subList(rules.size() - 2, rules.size()).clear();
        run(rules, Map.of("bulk", 80L), true, Map.of("catalyst", ONE));
        rules.remove(rules.size() - 1);
        for (int length : new int[]{1, 2, 12}) {
            var chain = new ArrayList<>(rules);
            String from = "used";
            for (int i = 1; i < length; i++) {
                String next = "wash" + i;
                chain.add(rule(next, List.of(slot(from)), next));
                from = next;
            }
            chain.add(rule("restore", List.of(slot(from), slot("water")), "catalyst"));
            run(chain, Map.of("bulk", 80L, "water", 80L), true, Map.of("catalyst", ONE));
            run(chain, Map.of("bulk", 80L, "water", 79L), true, Map.of("catalyst", ONE));
            run(chain, Map.of("bulk", 80L, "water", 80L, "catalyst", 1L), false, Map.of());
        }
    }

    private static Input<String> options(int left, int right) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>("left", left), null, false),
                new Candidate<>(new Amount<>("right", right), null, false)));
    }

    // A zero left-hand side with negative capacity rules out this stock
    // model. Such a row says nothing about the optimal bill or other models.
    private static void boundary(List<CapturedCatalog.Entry<String>> rules, Map<String, Long> stock) {
        var b = budget(100_000);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        try (var bounds = new CapturedPoolBounds<>(rules.size(), i -> rules.get(i).recipe(), i -> i, "target",
                k -> valueOf(k.equals("target") ? -10 : stock.getOrDefault(k, 0L)), Set.of(), Map.of(), Map.of(),
                b)) {
            while (!bounds.step()) {}
            check(bounds.fits(rules.size(), 0, 0), "unavailable model");
            long bytes = bounds.admit(rows);
            check(rows.stream().anyMatch(r -> r.terms().isEmpty() && r.upper().signum() < 0), rows);
            b.release(bytes);
        }
        check(b.reservedBytes() == 0, b.reservedBytes());
    }

    private static void discreteBounds() {
        var forward = rule("forward", List.of(slot("left")), "right");
        var back = rule("back", List.of(slot("right")), "left");
        // Fractional production would yield 10.5. Only three whole batches fit.
        boundary(List.of(rule("deliver", List.of(options(1, 1)), "target"), forward, back,
                rule("batch", List.of(new Input<>(1, List.of(new Candidate<>(new Amount<>("ore", 2), null, false)))),
                        "left", "left", "left")), Map.of("ore", 7L));
        // A final scrap (or its equivalent) must remain in circulation.
        boundary(List.of(rule("deliver", List.of(options(3, 3)), "target", "scrap"), forward, back,
                rule("recover", List.of(slot("scrap")), "left")), Map.of("left", 20L));
        boundary(List.of(rule("deliver", List.of(options(9, 3)), "target"),
                rule("pack", List.of(slot("left"), slot("left"), slot("left")), "right"),
                rule("split", List.of(slot("right")), "left", "left", "left")), Map.of("left", 44L, "right", 15L));
    }

    private static void wideSchedule() {
        var b = budget(1_000_000);
        var recipes = new ArrayList<GraphRecipe<String>>();
        int size = 160;
        for (int i = 0; i < size; i++) {
            String id = "source" + i;
            recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("in" + i, 1)),
                    Map.of("out" + i, 1L)));
        }
        recipes.add(new GraphRecipe<>("return", "return", List.of(new GraphRecipe.Slot<>("used", 1)), Map.of("tool", 1L)));
        recipes.add(new GraphRecipe<>("move", "move", List.of(new GraphRecipe.Slot<>("before", 1)), Map.of("used", 1L)));
        recipes.add(new GraphRecipe<>("work", "work", List.of(new GraphRecipe.Slot<>("tool", 1)),
                Map.of("before", 1L, "out", 1L)));
        var counts = new BigInteger[recipes.size()];
        Arrays.fill(counts, ZERO);
        var amount = valueOf(1_000_000);
        counts[size] = counts[size + 1] = counts[size + 2] = amount;
        try (var model = RecipeCountModel.forShell(recipes, Map.of("out", amount), Map.of("tool", 1L), Set.of(), b);
             var schedule = new CountSchedule<>(model, counts, b)) {
            while (!schedule.step()) {}
            check(schedule.result() == CountSchedule.Result.WITNESS && schedule.witness() != null, b.diagnostics());
            var ids = new LinkedHashMap<String, GraphRecipe<String>>();
            recipes.forEach(r -> ids.put(r.id(), r));
            var plan = new GraphPlan<>("out", 1_000_000, false, schedule.witness(), ids,
                    Map.of("tool", ONE), Map.of("tool", 1L), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verifyRuntimeInventory(plan);
            check(plan.patternTimesExact().equals(Map.of("return", amount, "move", amount, "work", amount)),
                    "changed counts or ran an inactive source");
            var replay = HistoricalFixtures.summary(plan.steps(), ids);
            // Each visit needs the single circulating tool. A flat program
            // would need at least one separate work action per output.
            check(replay.nodes() < plan.amount() && ONE.equals(replay.need().get("tool"))
                    && ZERO.equals(replay.delta().get("tool")) && amount.equals(replay.delta().get("out")),
                    "uncompressed or unfunded cycle");
        }
        check(b.reservedBytes() == 0, b.reservedBytes());
    }

    private static long vectors, projections;

    // Exhaust the bounded firing orders of small independent random graphs.
    // Mixed copies are enumerated here, independently of the flow encoder.
    private static void enumerate(List<CapturedRecipe<Integer>> rules, int[] held, int[] goals, int[] vector,
                                  List<ExactLinearProgram.Constraint> rows, int depth) {
        boolean met = true;
        for (int k = 0; k < held.length; k++) met &= held[k] >= goals[k];
        if (met) {
            vectors++;
            for (var row : rows) {
                BigInteger lhs = ZERO;
                for (var term : row.terms().entrySet())
                    lhs = lhs.add(term.getValue().multiply(valueOf(vector[term.getKey()])));
                check(lhs.compareTo(row.upper()) <= 0, row);
                projections++;
            }
        }
        if (depth == 0) return;
        for (int i = 0; i < rules.size(); i++) {
            var recipe = rules.get(i);
            var input = recipe.inputs().get(0);
            var first = input.candidates().get(0).stack();
            var other = input.candidates().get(1).stack();
            int size = (int) input.multiplier();
            for (int n = 0; n <= size; n += recipe.mixed(input) ? 1 : size) {
                int[] next = held.clone();
                next[first.what()] -= n * first.amount();
                next[other.what()] -= (size - n) * other.amount();
                if (next[first.what()] < 0 || next[other.what()] < 0) continue;
                for (var out : recipe.outputs()) next[out.what()] += out.amount();
                vector[i]++;
                enumerate(rules, next, goals, vector, rows, depth - 1);
                vector[i]--;
            }
        }
    }

    private static void oracle(int samples, boolean unlimited) {
        var random = new Random(42);
        for (int sample = 0; sample < samples; sample++) {
            var rules = new ArrayList<CapturedRecipe<Integer>>();
            for (int r = 0; r < 4; r++) {
                var options = new ArrayList<Candidate<Integer>>();
                for (int c = 0; c < 2; c++)
                    options.add(new Candidate<>(new Amount<>(random.nextInt(4), 1 + random.nextInt(2)), null, false));
                var out = new ArrayList<Amount<Integer>>();
                out.add(new Amount<>(r, 1 + random.nextInt(2)));
                if (random.nextBoolean()) out.add(new Amount<>(random.nextInt(4), 1));
                var slot = new Input<>(1 + random.nextInt(2), options,
                        random.nextBoolean() ? InputMode.MIXED : InputMode.INDIVISIBLE);
                rules.add(new CapturedRecipe<>(List.of(slot), out, false, false));
            }
            var stock = new int[]{0, random.nextInt(4), random.nextInt(4), random.nextInt(4)};
            var goals = new int[]{1, 0, 0, random.nextInt(2)};
            var vector = new int[]{0, 0, 0, 0, random.nextInt(3)};
            var b = budget(100_000);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            var external = unlimited ? Set.of(1) : Set.<Integer>of();
            try (var bounds = new CapturedPoolBounds<>(4, rules::get, i -> i, 0,
                    k -> valueOf(stock[k] - goals[k]), external, Map.of(3, (long) goals[3]),
                    Map.of(2, 4), b)) {
                while (!bounds.step()) {}
                long bytes = bounds.admit(rows);
                stock[2] += vector[4];
                var entries = new ArrayList<CapturedCatalog.Entry<Integer>>();
                var providers = new HashMap<Integer, List<Integer>>();
                for (int i = 0; i < rules.size(); i++) {
                    String id = "p" + i;
                    entries.add(new CapturedCatalog.Entry<>(id, id, rules.get(i)));
                    for (var out : rules.get(i).outputs())
                        providers.computeIfAbsent(out.what(), k -> new ArrayList<>()).add(i);
                }
                var funded = Map.of(1, (long) stock[1], 2, (long) stock[2], 3, (long) stock[3]);
                try (var support = new CapturedFlowSupport<>(entries, providers, funded, external, b, true)) {
                    support.root(0);
                    while (!support.step()) {}
                    for (int i = 0; i < rules.size(); i++) if (support.requiredFor(i, 0))
                        rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE.negate()), ONE.negate()));
                }
                // Four firings each use at most four units from the unlimited key.
                if (unlimited) stock[1] = 16;
                enumerate(rules, stock, goals, vector, rows, 4);
                b.release(bytes);
            }
            check(b.reservedBytes() == 0, b.reservedBytes());
        }
        check(vectors > 0 && projections > 0, "empty oracle");
    }

    private static void limits() {
        var cancelled = new AtomicBoolean();
        var rules = branches();
        for (int mode = 0; mode < 4; mode++) {
            var b = new PlanningBudget(0, 100_000, mode == 0 ? 6 : 100_000, 0, mode == 1 ? 512 : 1L << 20,
                    cancelled::get, System::nanoTime);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            try (var bounds = new CapturedPoolBounds<>(rules.size(), i -> rules.get(i).recipe(), i -> i,
                    "target", k -> ONE, mode == 2 ? Set.of("target") : Set.of(), Map.of(), Map.of(), b)) {
                if (mode == 3) {
                    check(!bounds.step(), "wide model must yield");
                    cancelled.set(true);
                }
                while (!bounds.step()) {}
                check((mode == 1 || mode == 2) && bounds.admit(rows) == 0 && rows.isEmpty(), rows);
            } catch (PlanningBudget.Exhausted stop) {
                check(mode == 0 && stop.limit() == PlanningStatus.Stop.SEARCH_LIMIT &&
                        b.remainingCompilationWork() == 0 && b.searchWork() == 0 && rows.isEmpty(), stop);
            } catch (CancellationException stop) {
                check(mode == 3, stop);
            }
            check(b.reservedBytes() == 0, b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        stockFirst();
        circulatingInput();
        discreteBounds();
        wideSchedule();
        limits();
        int samples = args.length > 0 ? Integer.parseInt(args[0]) : 200;
        oracle(samples, false);
        oracle(samples, true);
        System.out.println("Verified " + vectors + " physical prefixes and " + projections + " inequalities");
    }
}
