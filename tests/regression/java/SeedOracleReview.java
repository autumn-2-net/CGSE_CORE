package org.cgse.core;

import java.util.*;
import java.math.BigInteger;
import static org.cgse.core.GeneralSearchReview.*;

public class SeedOracleReview {
    private static final List<String> KEYS = List.of("c0", "c1", "c2");

    // Only for the control. Each token is always returned unchanged, and a boot
    // can only increase its quantity. Thus a larger allowance never hurts.
    static boolean returnedWord(List<GraphRecipe<String>> rows, long fuel, Map<String,Long> caps) {
        var start = exact(caps);
        start.put("f", z(fuel));
        var goal = exact(caps);
        goal.put("p", z(3));
        return bfs(rows, start, goal);
    }

    static int returnedMinimum(List<GraphRecipe<String>> rows, Map<String,Long> stock) {
        int best = 4;
        for (int mask = 0; mask < 8; mask++) {
            var selected = new HashMap<String,Long>();
            for (int i = 0; i < 3; i++) if ((mask & (1 << i)) != 0)
                selected.put(KEYS.get(i), stock.get(KEYS.get(i)));
            if (returnedWord(rows, stock.get("f"), selected)) best = Math.min(best, Integer.bitCount(mask));
        }
        check(best <= 3, "unfunded incumbent");
        return best;
    }

    // In the original ring all three materials are real inventory. The open
    // chain has no selected return edge. It spends one lot of c0 and c1, with
    // two extra lots of c2 left after delivery. No explicit loan is necessary.
    static int ringMinimum(Map<String,GraphRecipe<String>> rows, Map<String,Long> stock) {
        var bag = exact(stock);
        for (String id : List.of("r0", "r1", "r1")) {
            bag = fire(bag, rows.get(id));
            check(bag != null, "ring witness borrowed from the future");
        }
        check(z(3).equals(bag.remove("p")), "ring witness delivery");
        // Separate recovery after delivery. Only terminal fuel is replenished.
        bag.merge("f", z(3), BigInteger::add);
        for (String id : List.of("r2", "r2", "r0")) {
            bag = fire(bag, rows.get(id));
            check(bag != null, "ring restart");
        }
        bag.remove("p");
        bag.remove("f");
        var expected = exact(stock);
        expected.remove("f");
        check(bag.equals(expected), "ring failed to recover initial materials");
        return 0;
    }

    static PrimitivePlanOracle.Summary verifyWord(GraphPlan<String> got, Map<String,GraphRecipe<String>> rows,
                                                     Map<String,Long> stock, long amount) {
        check(got.status().executable() && got.preserveSeeds() && got.missingExact().isEmpty()
                && got.target().equals("p") && got.amount() == amount, "unfunded result");
        PlanVerifier.verify(got);
        PlanVerifier.verifyRuntimeInventory(got);
        for (String key : got.patternTimesExact().keySet())
            check(rows.containsKey(key) && rows.get(key).equals(got.recipes().get(key)), "binding drift");
        var summary = PrimitivePlanOracle.summary(got.steps(), rows, new IdentityHashMap<>());
        check(covers(exact(stock), got.initialExact()) && covers(got.initialExact(), summary.need()), "prefix overdraw");
        var ending = new HashMap<>(got.initialExact());
        summary.delta().forEach((key, delta) -> ending.merge(key, delta, BigInteger::add));
        check(summary.delta().getOrDefault("p", z(0)).compareTo(z(amount)) >= 0, "manufactured quantity");
        ending.merge("p", z(-amount), BigInteger::add);
        check(covers(ending, exact(got.seeds())), "loan not repaid");
        return summary;
    }

    static void randomCase(Random rng, int test, int[] proven, int[] amounts, int[] improved) {
        int[] unit = {1 + rng.nextInt(3), 1 + rng.nextInt(3), 1 + rng.nextInt(3)};
        var ring = new ArrayList<GraphRecipe<String>>();
        var control = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String,Long>();
        var loans = new LinkedHashMap<String,Long>();
        for (int i = 0; i < 3; i++) {
            stock.put("c"+i, (long)(unit[i] + rng.nextInt(3)));
            loans.put("c"+i, stock.get("c"+i));
            int j = (i+1)%3;
            var input = Map.of("c"+i, (long)unit[i], "f", 1L);
            ring.add(r("r"+i, input, Map.of("c"+j, (long)unit[j], "p", 1L)));
            control.add(r("r"+i, input, Map.of("c"+i, (long)unit[i], "p", 1L)));
        }
        stock.put("f", 3L + rng.nextInt(4));
        for (int i = 0; i < 3; i++) if (rng.nextBoolean()) {
            var boot = r("boot"+i, Map.of("f", 1L + rng.nextInt(3)), Map.of("c"+i, (long)unit[i]));
            ring.add(boot);
            control.add(boot);
        }
        if (rng.nextBoolean()) {
            var both = r("both", Map.of("c0", (long)unit[0], "c1", (long)unit[1], "f", 1L),
                    Map.of("c0", (long)unit[0], "c1", (long)unit[1], "p", 2L));
            ring.add(both);
            control.add(both);
        }
        for (int kind = 0; kind < 2; kind++) {
            boolean returned = kind == 1;
            var rows = returned ? control : ring;
            var by = new LinkedHashMap<String,GraphRecipe<String>>();
            rows.forEach(r -> by.put(r.id(), r));
            var inc = plan(rows, List.of("r0", "r1", "r2"), loans, stock, 3);
            int ref = returned ? returnedMinimum(rows, stock) : ringMinimum(by, stock);
            var b = budget();
            String label = (returned ? "returned " : "ring ") + test;
            try (var opt = new SeedOptimization<>(new GraphCompiler<>(rows), inc, stock, Map.of(), Set.of(), Set.of(), true, b)) {
                while (!opt.step()) {}
                var got = opt.result();
                var word = verifyWord(got, by, stock, 3);
                // All rows consume finite fuel. Replay the chosen word directly as
                // well as checking its exact summary and support-specific loans.
                var bag = exact(stock);
                replay(got.steps(), by, bag);
                check(bag.remove("p").compareTo(z(3)) >= 0 && covers(bag, exact(got.seeds())), label);
                var used = got.patternTimesExact().keySet();
                boolean cycle = used.containsAll(List.of("r0", "r1", "r2"));
                for (int i = 0; i < 3; i++) {
                    String key = KEYS.get(i);
                    if ((returned || cycle || i < 2 && used.contains("both"))
                            && word.delta().getOrDefault(key, z(0)).signum() >= 0)
                        check(z(got.seeds().getOrDefault(key, 0L)).compareTo(word.need().getOrDefault(key, z(0))) >= 0,
                                "undeclared circulation " + label);
                }
                check(got.seeds().size() >= ref, "false seed objective " + label);
                if (got.seedOptimality() != null)
                    check(got.seedOptimality().lowerTypeBound() <= ref, "invalid support bound " + label);
                if (opt.cardinalityProven()) {
                    proven[kind]++;
                    check(got.seeds().size() == ref, "FALSE minimum " + label + " ref=" + ref + " got=" + got.seeds() + " " + b.diagnostics());
                }
                if (got.seeds().size() < 3) improved[kind]++;
                if (opt.amountsProven()) {
                    amounts[kind]++;
                    if (!returned) check(got.seeds().isEmpty(), "zero vector dominates " + label);
                    else for (var e : got.seeds().entrySet()) {
                        var smaller = new LinkedHashMap<>(got.seeds());
                        smaller.put(e.getKey(), e.getValue() - 1);
                        check(!returnedWord(rows, stock.get("f"), smaller), "FALSE quantity minimum " + label + " " + got.seeds());
                    }
                }
            }
            check(b.reservedBytes() == 0, "seed oracle memory");
        }
    }

    static List<GraphRecipe<String>> longRows(boolean selfReturn) {
        if (selfReturn) return List.of(
                r("out", Map.of("a",1L,"f",1L), Map.of("a",1L,"x",1L)),
                r("back", Map.of("x",1L), Map.of("p",1L)));
        return List.of(r("out", Map.of("a",1L,"f",1L), Map.of("b",1L,"p",1L)),
                r("back", Map.of("b",1L), Map.of("a",1L)));
    }

    static PlanStep pair() {
        return new PlanStep.Sequence(List.of(new PlanStep.Batch("out",1), new PlanStep.Batch("back",1)));
    }

    static SeedOptimization<String> longSearch(long n, boolean selfReturn, PlanningBudget budget) {
        var rows = longRows(selfReturn);
        var by = new LinkedHashMap<String,GraphRecipe<String>>();
        rows.forEach(r -> by.put(r.id(), r));
        var stock = Map.of("a",1L,"b",1L,"f",n);
        var inc = new GraphPlan<>("p", n, true, PlanStep.repeat(pair(),z(n)), by,
                stock, Map.of("a",1L,"b",1L), Map.of(), PlanningStatus.funded(), 0, 0);
        PlanVerifier.verify(inc);
        return new SeedOptimization<>(new GraphCompiler<>(rows), inc, stock, Map.of(), Set.of(), Set.of(), true, budget);
    }

    static void checkLong(GraphPlan<String> got, long n, boolean selfReturn, boolean optimized) {
        var rows = longRows(selfReturn);
        var by = Map.of("out", rows.get(0), "back", rows.get(1));
        var stock = Map.of("a",1L,"b",1L,"f",n);
        var word = verifyWord(got, by, stock, n);
        check(got.patternTimesExact().get("out").equals(z(n)), "long compressed work");
        var proof = got.seedOptimality();
        if (optimized) check(proof != null, "lost seed evidence on handoff");
        if (proof != null) check(proof.types() == got.seeds().size(), "wrong seed count in proof");
        if (selfReturn) {
            // No source for a. Every x requires one a to be borrowed and returned.
            check(got.seeds().equals(Map.of("a",1L)) && z(n).equals(got.patternTimesExact().get("back")),
                    "mandatory long return");
            if (optimized) check(proof.lowerTypeBound() == 1 && proof.cardinalityProven()
                    && proof.quantitiesParetoProven(), "lost one-loan proof");
            return;
        }
        // Original ring. Ending one step earlier spends a and leaves b to
        // restart it after delivery. This witness is never sent to the search.
        var open = new PlanStep.Sequence(List.of(PlanStep.repeat(pair(),z(n-1)), new PlanStep.Batch("out",1)));
        var witness = PrimitivePlanOracle.summary(open, by, new IdentityHashMap<>());
        check(covers(exact(stock), witness.need()) && witness.delta().get("p").equals(z(n))
                && witness.delta().get("a").equals(z(-1)) && witness.need().get("b").signum() == 0
                && witness.delta().get("b").equals(z(1)), "invalid independent long witness");
        for (var key : List.of("a","b")) {
            if (word.delta().getOrDefault(key, z(0)).signum() >= 0)
                check(z(got.seeds().getOrDefault(key, 0L)).compareTo(word.need().getOrDefault(key, z(0))) >= 0,
                        "unreported long return");
        }
        check(word.delta().get("a").add(word.delta().get("b")).signum() == 0, "lost startup stock");
        if (proof != null) {
            check(proof.lowerTypeBound() == 0, "zero support excluded");
            if (proof.cardinalityProven() || proof.quantitiesParetoProven())
                check(got.seeds().isEmpty(), "positive support dominated by open witness");
        }
    }

    static void longSeeds() {
        for (long n : new long[]{Long.MAX_VALUE, 123456789L}) {
            for (boolean selfReturn : new boolean[]{false, true}) {
                var b = budget();
                try (var opt = longSearch(n, selfReturn, b)) {
                    while (!opt.step()) {}
                    var got = opt.result();
                    checkLong(got, n, selfReturn, true);
                    check(opt.cardinalityProven() == got.seedOptimality().cardinalityProven()
                            && opt.amountsProven() == got.seedOptimality().quantitiesParetoProven(), "lost seed evidence");
                    System.out.println("LONG_SEEDS n="+n+" selfReturn="+selfReturn+" seeds="+got.seeds()
                            +" optimum="+(selfReturn ? 1 : 0)+" proven="+opt.cardinalityProven()+" work="+b.nodes());
                }
                check(b.reservedBytes() == 0, "long seed memory");
            }
            // Also enforce the one-loan quality target on the original planner input.
            var b = budget();
            var plan = new GraphPlanner<>(new GraphCompiler<>(longRows(false))).plan("p", n,
                    Map.of("a",1L,"b",1L,"f",n), true, true, b);
            checkLong(plan, n, false, false);
            check(plan.seeds().size() <= 1, "excess startup loan in long order");
            check(b.reservedBytes() == 0, "long planner memory");
        }
    }

    public static void main(String[] args) {
        var rng = new Random(261426);
        int[] proven = new int[2], amounts = new int[2], improved = new int[2];
        for (int test=0; test<400; test++) randomCase(rng, test, proven, amounts, improved);
        for (int i=0; i<2; i++) System.out.println("SEED_ORACLE cases=400 improved=" + improved[i] +
                " cardinality_proven=" + proven[i] + " amounts_proven=" + amounts[i] +
                " wrong_proofs=0 selfReturn=" + (i==1));
        longSeeds();
    }
}
