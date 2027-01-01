// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static org.cgse.core.CapturedRecipe.*;

public final class NextAllocationFeedbackTest {
    private static final long WORK = 60_000_000;
    private static PlanningBudget budget() {
        var budget = new PlanningBudget(0, WORK, WORK, 8192, 128L << 20, () -> false, System::nanoTime);
        budget.enableMetrics();
        return budget;
    }

    private static Input<String> fixed(String key, long amount) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(key, amount), null, false)));
    }

    private static Input<String> one(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(key ->
                new Candidate<>(new Amount<>(key, 1), null, false)).toList(), InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<String> entry(String name, List<Input<String>> inputs, Map<String, Long> outputs) {
        var products = outputs.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new Amount<>(e.getKey(), e.getValue())).toList();
        return new CapturedCatalog.Entry<>(name, name, new CapturedRecipe<>(inputs, products, true, false));
    }

    private static void check(boolean ok, Object reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static GraphPlan<String> funded(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock,
                                            String target, long n, PlanningBudget budget) {
        var work = new CapturedCatalog<>(entries).begin(target, n, stock, false, true, budget);
        var plan = PlanRetention.solve(work, budget).plan();
        NextBindingSessionTest.evidence(work, GraphMode.FULL, false, false);
        check(budget.reservedBytes() == 0, "reservation leak");
        check(plan.status().executable() && plan.missingExact().isEmpty(), budget.diagnostics());
        PlanVerifier.verifyRuntimeInventory(plan);
        plan.initialExact().forEach((key, amount) ->
                check(amount.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))) <= 0, "overdraw " + key));
        PlanVerifier.verify(plan);
        return plan;
    }

    // Each delivery spends one A and one of C or D. Initial stock and fills must
    // supply at least min(k,n) A in total. With k A growth can run indefinitely.
    // Without growth the n deliveries must be funded from those sources alone.
    // The f missing A must be filled using B or C. One raw becomes exactly one C.
    // Hall's three cuts are therefore f <= B+C+raw, n <= C+D+raw and
    // f+n <= B+C+D+raw. They suffice by spending exclusive B and D first.
    // The same physical oracle applies in both registration orders.
    private static int combined(int seed, int size, long limit, long memory, boolean shuffle) {
        int positive = 0;
        AssertionError failures = null;
        var random = new Random(seed);
        for (int i = 0; i < size; i++) {
            int a = random.nextInt(6), b = random.nextInt(5), c = random.nextInt(5), d = random.nextInt(5);
            int raw = random.nextInt(7), k = 2 + random.nextInt(4), n = 1 + random.nextInt(7);
            int f = Math.max(0, Math.min(n, k) - a);
            var stock = Map.of("A", (long) a, "B", (long) b, "C", (long) c, "D", (long) d, "raw", (long) raw);
            var entries = new ArrayList<>(List.of(
                    entry("grow", List.of(fixed("A", k)), Map.of("A", k + 1L)),
                    entry("fill", List.of(one("B", "C")), Map.of("A", 1L)),
                    entry("deliver", List.of(one("A"), one("C", "D")), Map.of("P", 1L)),
                    entry("upstream", List.of(one("raw")), Map.of("C", 1L))));
            if ((i & 1) != 0) Collections.reverse(entries);
            if (shuffle) Collections.shuffle(entries, new Random(seed - i));
            var budget = new PlanningBudget(0, limit, limit, 8192, memory, () -> false, System::nanoTime);
            if (limit < WORK && i % 3 != 0) budget.proofJournal(new CountProof.Journal(i % 3 == 1 ? 1 : 8L << 20));
            if (b + c + raw >= f && c + d + raw >= n && b + c + d + raw >= f + n) {
                funded(entries, stock, "P", n, budget);
                positive++;
            } else {
                var work = new CapturedCatalog<>(entries).begin("P", n, stock, false, true, budget);
                var plan = PlanRetention.solve(work, budget).plan();
                check(!plan.status().executable() && !plan.missingExact().isEmpty(), "unfunded " + i);
                // Always check the submitted word and the proof in its own
                // scope, even when a stronger bill should have been found.
                PlanVerifier.initialExact(plan.steps(), plan.recipes(), "P", n, plan.seeds()).forEach((key, amount) ->
                        check(amount.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))
                                .add(plan.missingExact().getOrDefault(key, BigInteger.ZERO))) <= 0, "incomplete refill"));
                check(budget.reservedBytes() == 0, "preview leak");
                int startup = f - (b + c + raw);
                int delivery = n - (c + d + raw);
                int joint = f + n - (b + c + d + raw);
                // Each extra unit can close at most one unit of each cut. Buying
                // this many raw satisfies all three. Keep the per-key oracle below.
                int minimum = Math.max(joint, Math.max(startup, delivery));
                var total = plan.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add);

                // A shared startup deficit is just as conclusive as
                // either single-slot cut. Require the independent replay.
                boolean upstreamFirst = (i & 1) != 0;
                boolean proven = delivery > 0 || startup > 0 || joint > 0;
                if (plan.status().conditionalPreview() == proven || work.originalProofComplete() != proven ||
                        work.latest().status().originalInfeasible() != proven) {
                    String reason = delivery > 0 ? "delivery" : startup <= 0 ? "joint only" :
                            "finite startup";
                    throw new AssertionError("sample=" + i + " class=" + reason + " upstreamFirst=" + upstreamFirst +
                            " stock=" + stock + " k=" + k + " n=" + n + " fill=" + f + " startup=" + startup +
                            " delivery=" + delivery + " joint=" + joint + " expectedProof=" + proven +
                            " result=" + plan.status() + " bill=" + plan.missingExact() + " replay=" +
                            NextBindingSessionTest.replay(work, GraphMode.FULL) + " " + budget.diagnostics());
                }
                NextBindingSessionTest.evidence(work, GraphMode.FULL, true, false);
                var proof = plan.refillOptimality();
                if (minimum <= 0 || !total.equals(BigInteger.valueOf(minimum)) || proof == null ||
                        !proof.quantitiesParetoProven() || !proof.cardinalityProven() || plan.missingExact().size() != 1) {
                    var miss = new AssertionError("sample=" + i + " expected one key, size=" + minimum +
                            " with types and Pareto evidence, got " + plan.missingExact() + " " + proof);
                    if (failures == null) failures = miss;
                    else failures.addSuppressed(miss);
                }
                check(budget.peakBytes() < 8L << 20, "unexpected inventory search " + i);
                check(Set.of("B", "D", "raw").containsAll(plan.missingExact().keySet()), plan.missingExact());
                // Each key must be necessary given the others. Do not price
                // unlike materials or ask the planner for a second solution.
                for (String key : plan.missingExact().keySet()) {
                    var paid = new HashMap<>(stock);
                    plan.missingExact().forEach((item, q) -> paid.merge(item, q.longValueExact(), Long::sum));
                    paid.merge(key, -1L, Long::sum);
                    long fillOnly = paid.get("B"), deliveryOnly = paid.get("D"), shared = c + paid.get("raw");
                    if (fillOnly + shared >= f && deliveryOnly + shared >= n &&
                            fillOnly + deliveryOnly + shared >= f + n) {
                        check(proof == null || !proof.quantitiesParetoProven(), "false Pareto proof at " + i);
                        var excess = new AssertionError("removable " + key + " at " + i);
                        if (failures == null) failures = excess;
                        else failures.addSuppressed(excess);
                    }
                }
            }
        }
        if (failures != null) throw failures;
        return positive;
    }

    private static void startup() {
        // Two producers must jointly qualify the first firing. Both fixed A
        // slots contribute to its cost. Growth is optional on a small order.
        var entries = List.of(
                entry("grow", List.of(one("A"), fixed("A", 2)), Map.of("A", 4L)),
                entry("useB", List.of(one("B")), Map.of("A", 1L)),
                entry("useC", List.of(one("C")), Map.of("A", 1L)),
                entry("finish", List.of(one("A"), one("D", "E")), Map.of("P", 1L)));
        var stock = Map.of("A", 1L, "B", 1L, "C", 1L, "D", 20L);
        var accounting = budget();
        var plan = funded(entries, stock, "P", 20, accounting);
        check(plan.initial().equals(stock), plan.initial());
        var small = funded(entries, Map.of("A", 1L, "D", 1L), "P", 1, budget());
        check(small.patternTimesExact().size() == 1, small.patternTimesExact());
    }

    private static void jointFeedback() {
        // The growth guard needs two fills. There is plenty of D for
        // delivery, but B alone cannot pay for the two B|C slots.
        var fill = new ArrayList<>(List.of("B", "C"));
        var delivery = new ArrayList<>(List.of("C", "D"));
        for (int i = 0; i < 64; i++) {
            fill.add("absent.f" + i);
            delivery.add("absent.d" + i);
        }
        var entries = List.of(
                entry("grow", List.of(fixed("A", 3)), Map.of("A", 4L)),
                entry("fill", List.of(one(fill.toArray(String[]::new))), Map.of("A", 1L)),
                entry("deliver", List.of(one("A"), one(delivery.toArray(String[]::new))), Map.of("P", 1L)),
                entry("upstream", List.of(one("raw")), Map.of("C", 1L)));
        var b = budget();
        var plan = funded(entries, Map.of("A", 1L, "B", 1L, "D", 10L, "raw", 1L), "P", 4, b);
        check(plan.initial().equals(Map.of("A", 1L, "B", 1L, "D", 4L, "raw", 1L)), plan.initial());
    }

    private static void refillBindings() {
        // A first firing that is impossible on current stock can still be
        // relevant after a refill. Retain the original physical binding.
        var entries = List.of(
                entry("upstream", List.of(one("raw")), Map.of("C", 1L)),
                entry("deliver", List.of(one("A"), one("C", "D")), Map.of("P", 1L)),
                entry("fill", List.of(one("B", "C")), Map.of("A", 1L)),
                entry("grow", List.of(fixed("A", 5)), Map.of("A", 6L)));
        var b = budget();
        var stock = Map.of("A", 1L, "B", 2L, "C", 1L, "D", 1L, "raw", 4L);
        var completed = new CapturedCatalog<>(entries).begin("P", 6, stock, false, true, b);
        var bill = PlanRetention.solve(completed, b).plan();
        NextBindingSessionTest.evidence(completed, GraphMode.FULL, true, true);
        check(!bill.status().executable() && !bill.missingExact().isEmpty(), "unfunded order accepted");
        // At least four fills plus six deliveries compete for 2B, 1C,
        // 1D and 4 raw. The old verified bill used 5D. Either two D or
        // two raw attain the independent two-unit lower bound.
        check(bill.status().plan() == PlanningStatus.Plan.REFILL && (bill.missingExact().equals(Map.of("D", BigInteger.TWO)) ||
                bill.missingExact().equals(Map.of("raw", BigInteger.TWO))), bill.missingExact());
        PlanVerifier.verifyRuntimeInventory(bill.fundedForVerification());
        check(b.candidates().firstVerifiedElapsedNanos() < 0, "refill reported as stock-funded");
        PlanVerifier.initialExact(bill.steps(), bill.recipes(), "P", 6, bill.seeds()).forEach((key, amount) ->
                check(amount.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))
                        .add(bill.missingExact().getOrDefault(key, BigInteger.ZERO))) <= 0, "unfunded prefix"));
        check(b.reservedBytes() == 0, "binding trial leak");
        var interrupted = budget();
        try (var work = new CapturedCatalog<>(entries).begin("P", 6, stock, false, true, interrupted)) {
            while (work.latest().plan() == null || !work.latest().status().originalInfeasible())
                check(!work.step(), "no verified handoff");
            var issued = work.latest().plan();
            PlanVerifier.verifyRuntimeInventory(issued.fundedForVerification());
            var retained = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT)).plan();
            NextBindingSessionTest.evidence(work, GraphMode.FULL, true, false);
            check(retained.status().equals(bill.status()) && retained.missingExact().equals(issued.missingExact()),
                    "interruption lost the originally verified supply bill");
        }
        check(interrupted.reservedBytes() == 0, "interrupted trial leak");
    }

    private static void terminalCaps() {
        // One raw supplies one C. Activating growth takes seven additional
        // A while thirteen outputs need thirteen more C or D. Only 18 are
        // available for those 20 uses. The prior half-size trial retained 8D.
        var recipes = List.of(
                entry("upstream", List.of(one("raw")), Map.of("C", 1L)),
                entry("deliver", List.of(one("A"), one("C", "D")), Map.of("P", 1L)),
                entry("fill", List.of(one("B", "C")), Map.of("A", 1L)),
                entry("grow", List.of(fixed("A", 8)), Map.of("A", 9L)));
        var stock = Map.of("A", 1L, "B", 1L, "C", 5L, "D", 5L, "raw", 7L);
        var b = budget();
        var completed = new CapturedCatalog<>(recipes).begin("P", 13, stock, false, true, b);
        var plan = PlanRetention.solve(completed, b).plan();
        NextBindingSessionTest.evidence(completed, GraphMode.FULL, true, true);
        check(plan.status().plan() == PlanningStatus.Plan.REFILL && (plan.missingExact().equals(Map.of("D", BigInteger.TWO)) ||
                plan.missingExact().equals(Map.of("raw", BigInteger.TWO))), plan.missingExact());
        check(b.candidates().firstVerifiedElapsedNanos() < 0, b.diagnostics());
        check(b.reservedBytes() == 0, "period trial leak");

        // Cut every exposed receipt and the following turns, including
        // while a different producer owns the dispatch ticket. Later
        // progress is allowed to reduce the price of the first offer.
        var mix = new ArrayList<>(recipes);
        mix.set(3, entry("grow", List.of(fixed("A", 3)), Map.of("A", 4L)));
        Collections.reverse(mix);
        var sparse = Map.of("B", 2L, "C", 1L, "D", 1L);
        b = budget();
        var cuts = new TreeSet<Integer>();
        GraphPlan<String> less;
        try (var full = new CapturedCatalog<>(mix).begin("P", 3, sparse, false, true, b)) {
            long revision = -1;
            int step = 0;
            while (!full.step()) {
                step++;
                var snapshot = full.latest();
                if (snapshot.plan() == null || !snapshot.status().originalInfeasible() || snapshot.revision() == revision) continue;
                revision = snapshot.revision();
                cuts.add(step);
                cuts.add(step + 1);
            }
            check(!cuts.isEmpty(), "no published prefixes");
            cuts.add(step);
            less = full.result().plan();
            NextBindingSessionTest.evidence(full, GraphMode.FULL, true, false);
        }
        check(b.reservedBytes() == 0, "multi-key trial leak");
        boolean retainedFinal = false;
        for (int cut : cuts) {
            b = budget();
            try (var work = new CapturedCatalog<>(mix).begin("P", 3, sparse, false, true, b)) {
                for (int i = 0; i < cut; i++) if (work.step()) break;
                var current = work.latest().plan();
                check(current != null && work.latest().status().originalInfeasible(), "missing paid order at " + cut);
                var saved = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT)).plan();
                check(saved.status().plan() == PlanningStatus.Plan.REFILL, saved.status());
                NextBindingSessionTest.evidence(work, GraphMode.FULL, true, false);
                check(saved.missingExact().equals(current.missingExact()) && saved.initialExact().equals(current.initialExact()),
                        "interrupted publication changed the bill at " + cut);
                check(saved.alternatives().size() >= current.alternatives().size() || saved.alternativesLimited(),
                        "silently dropped a verified receipt");
                retainedFinal |= saved.missingExact().equals(less.missingExact()) && saved.initialExact().equals(less.initialExact());
            }
            check(b.reservedBytes() == 0, "interrupted multi-key trial leak");
        }
        check(retainedFinal, "no interruption preserved the final bill");
        // Either choice strictly reduces the old bill. Neither dominates the other.
        check(less.missingExact().equals(Map.of("raw", BigInteger.TWO)) ||
                less.missingExact().equals(Map.of("B", BigInteger.ONE, "raw", BigInteger.ONE)), less.missingExact());

        // A declined search owns no variable arrays. Priority setup must
        // leave that outcome inconclusive and release all memory.
        b = new PlanningBudget(0, 16384, 512, () -> false, System::nanoTime);
        try (var declined = new CountLcg(List.of(), new BigInteger[]{BigInteger.ZERO},
                new BigInteger[]{BigInteger.ONE}, b).lowFirstRange(0, 1)) {
            check(declined.step() && declined.counts() == null && !declined.infeasible(), "declined search");
        }
        check(b.reservedBytes() == 0, "declined search leak");

        // An upstream terminal bill can change category. A real first-firing
        // shortage with no alternative supplier must keep its seed category.
        var loop = List.of(CountPeriodPipelineTest.recipe("double", Map.of("A", 2L), Map.of("A", 3L)),
                CountPeriodPipelineTest.recipe("finish", Map.of("A", 1L), Map.of("P", 1L)));
        for (boolean preserve : List.of(false, true)) {
            b = budget();
            var seed = new GraphPlanner<>(new GraphCompiler<>(loop)).plan("P", 5, Map.of("A", 1L), preserve, true, b);
            check(seed.status().plan() == PlanningStatus.Plan.SEED_REFILL &&
                    seed.missingExact().equals(Map.of("A", BigInteger.ONE)), seed.status());
            check(b.reservedBytes() == 0, "seed check leak");
        }
    }

    private static void pairing() {
        for (int kind = 0; kind < 3; kind++) {
            boolean reserve = kind == 2, upstream = kind == 1;
            var stock = reserve ? Map.of("A", 1L, "D", 1L, "F", 1L, "C", 1L) :
                    upstream ? Map.of("S", 1L, "F", 1L) : Map.of("A", 1L, "D", 1L, "F", 1L);
            for (int i = 0; i < 2; i++) for (int j = 0; j < 2; j++) for (int k = 0; k < 6; k++) {
                var inputs = List.of(i == 0 ? one("A", "B") : one("B", "A"), j == 0 ? one("C", "D") : one("D", "C"));
                var methods = new ArrayList<>(List.of(
                        entry("mix", inputs, Map.of("P", 1L)),
                        entry("split", reserve ? List.of(one("P"), one("F"), one("C")) : List.of(one("P"), one("F")),
                                Map.of("B", 1L, "C", reserve ? 2L : 1L, "Q", 1L)),
                        entry("finish", reserve ? List.of(one("P"), one("Q"), one("C")) :
                                List.of(one("P"), one("Q")), Map.of("T", 1L))));
                if (k >= 3) Collections.swap(methods, 1, 2);
                Collections.rotate(methods, k % 3);
                if (upstream) methods.add(entry("makeAD", List.of(one("S")), Map.of("A", 1L, "D", 1L)));
                var plan = funded(methods, stock, "T", 1, budget());
                var pairs = new HashSet<String>();
                for (var id : plan.patternTimesExact().keySet()) {
                    var recipe = plan.recipes().get(id);
                    if (recipe.binding().equals("mix"))
                        pairs.add(recipe.slots().get(0).key() + recipe.slots().get(1).key());
                    check(plan.patternTimesExact().get(id).equals(BigInteger.ONE), "unexpected extra firing");
                }
                check(plan.initial().equals(stock) && pairs.equals(Set.of("AD", "BC")), pairs);
            }
        }
    }

    // The first three hidden slots compete for two available units. An
    // upstream source currently at zero is the only way to pay for them.
    private static void slots(int groups, int n, boolean hidden, boolean reverse) {
        var stock = new LinkedHashMap<String, Long>();
        var methods = new ArrayList<CapturedCatalog.Entry<String>>();
        var inputs = new ArrayList<Input<String>>();
        int[][] masks = {{0, 1}, {0, 2}, {1, 2}, {1, 3, 4}, {0, 3, 5}};
        stock.put("raw", (long) groups);
        for (int t = 0; t < groups; t++) {
            String prefix = "m" + t + ".";
            int missing = hidden ? 2 : n - 1;
            for (int i = 0; i <= n; i++)
                if (i != missing && (hidden || i != n)) stock.put(prefix + i, 1L);
            for (int i = 0; i < n; i++) {
                var keys = new ArrayList<String>();
                if (hidden) {
                    for (int j : masks[i]) keys.add(prefix + j);
                } else for (int j = 0; j <= n; j++) if (j != i) keys.add(prefix + j);
                if (reverse) Collections.reverse(keys);
                inputs.add(one(keys.toArray(String[]::new)));
            }
            for (int key : new int[]{missing, n}) methods.add(entry("make" + prefix + key,
                    List.of(one("raw")), Map.of(prefix + key, 1L)));
        }
        methods.add(entry("finish", inputs, Map.of("P", 1L)));
        if (reverse) Collections.reverse(methods);
        var account = budget();
        var plan = funded(methods, stock, "P", 1, account);
        check(plan.initial().get("raw") == groups, plan.initial());
        for (int group = 0; group < groups; group++) {
            String source = "makem" + group + ".";
            long used = plan.patternTimes().entrySet().stream()
                    .filter(row -> plan.recipes().get(row.getKey()).binding().startsWith(source))
                    .mapToLong(Map.Entry::getValue).sum();
            check(used == 1, "wrong payment for " + source + ": " + used);
        }
        if (n == 96) check(account.peakBytes() < (16L << 20), account.peakBytes());
    }

    private static void scope() {
        var slots = Collections.nCopies(12, one("a", "b", "c", "d", "e", "f"));
        var methods = List.of(entry("finish", slots, Map.of("P", 1L)));
        var producers = Map.of("P", List.of(0));
        // The same stock must not fund two different slots, including
        // assignments repaired with a new terminal purchase.
        for (long held : List.of(22L, 23L)) {
            var b = budget();
            var work = new CapturedCatalog<>(methods).begin("P", 2, Map.of("b", held), false, true, b);
            var plan = PlanRetention.solve(work, b).plan();
            check(!plan.status().executable() && plan.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add)
                    .equals(BigInteger.valueOf(24 - held)), "wrong shared slot payment " + plan.missingExact());
            for (var row : plan.initialExact().entrySet()) {
                var have = "b".equals(row.getKey()) ? BigInteger.valueOf(held) : BigInteger.ZERO;
                check(row.getValue().compareTo(have.add(plan.missingExact().getOrDefault(row.getKey(), BigInteger.ZERO))) <= 0,
                        "shared slot credited twice " + row);
            }
            PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
            check(b.reservedBytes() == 0, "shared slot loan leak");
        }
        for (boolean enough : List.of(false, true)) {
            var stock = Map.of("a", 10L, "b", enough ? 16L : 15L);
            var b = budget();
            try (var flow = new CapturedFlowAllocation<>(GraphMode.FULL, methods, producers, "P", 2, stock,
                    Set.of(), Map.of("b", 2L), true, b)) {
                while (!flow.step()) {}
                check(!flow.results().isEmpty() == enough, "counted a final reserve as free stock");
            }
            check(b.reservedBytes() == 0, "separated leak");
        }
        var cancel = new java.util.concurrent.atomic.AtomicBoolean();
        var account = new PlanningBudget(0, WORK, WORK, 8192, 128L << 20, cancel::get, System::nanoTime);
        try (var flow = new CapturedFlowAllocation<>(GraphMode.FULL, methods, producers, "P", 1, Map.of("a", 12L),
                Set.of(), Map.of(), true, account)) {
            while (account.searchWork() == 0) check(!flow.step(), "never reached count");
            cancel.set(true);
            try { flow.step(); throw new AssertionError("cancellation ignored"); }
            catch (CancellationException expected) { check(flow.results().isEmpty(), "partial allocation"); }
        }
        check(account.reservedBytes() == 0, "cancellation leak");
        check(!CapturedSlotMatching.ordinary(one("a", "b"), Set.of("a"), budget()), "external");
        check(!CapturedSlotMatching.ordinary(one("a", "b"), Set.of(), budget().unitCompatibility((a,b) -> false)), "units");
        check(!CapturedSlotMatching.ordinary(new Input<>(2, one("a", "b").candidates(), InputMode.INDIVISIBLE),
                Set.of(), budget()), "whole slot");
        check(!CapturedSlotMatching.ordinary(new Input<>(1, List.of(
                new Candidate<>(new Amount<>("a", 1), "empty", false),
                new Candidate<>(new Amount<>("b", 1), null, false))), Set.of(), budget()), "return");
    }

    public static void main(String[] args) {
        startup();
        jointFeedback();
        refillBindings();
        terminalCaps();
        pairing();
        for (boolean reverse : List.of(false, true)) {
            slots(12, 5, true, reverse);
            slots(12, 8, false, reverse);
            slots(2, 96, false, reverse);
        }
        scope();
        check(combined(781234, 1200, WORK, 128L << 20, false) == 933, "stock oracle");
        check(combined(781234, 1200, 8000, 128L << 20, false) == 933, "stock oracle");
        check(combined(366669, 1600, 12000, 64L << 20, true) == 1239, "stock oracle");
        System.out.println("First use, 72 pairings, slot cuts, 4000 joint orders and cancellation passed");
    }
}
