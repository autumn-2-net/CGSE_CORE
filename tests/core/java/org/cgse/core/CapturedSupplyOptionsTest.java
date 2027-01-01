// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CapturedRecipeDomainTest.check;

/** A paid price for one support must not suppress other raw-material endpoints. */
public final class CapturedSupplyOptionsTest {
    private static final long WORK = 2_000_000, MEMORY = 64L << 20;

    private static Input<String> slot(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k ->
                new Candidate<>(new Amount<>(k, 1), null, false)).toList(), InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<String> entry(String id, String key, List<Input<String>> inputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                List.of(new Amount<>(key, 1)), true, false));
    }

    static Set<Map<String, BigInteger>> bills(GraphPlan<String> plan) {
        var seen = new HashSet<Map<String, BigInteger>>();
        if (plan != null && !plan.missingExact().isEmpty()) {
            seen.add(plan.missingExact());
            for (var other : plan.alternatives()) seen.add(other.missingExact());
        }
        return seen;
    }

    /** Coverage is the union of the released invoices, not the support
     * of the primary alone. Every word must still fit the sparse bound. */
    static void verifyArchive(CapturedCatalog.Result<String> result, Map<String, Long> stock, int maxBindings) {
        var words = new ArrayList<GraphPlan<String>>();
        words.add(result.plan());
        words.addAll(result.plan().alternatives());
        var scope = new HashMap<String, CapturedCatalog.DomainCoverage>();
        for (var domain : result.coverage().domains()) {
            check(domain.expanded().compareTo(BigInteger.ONE) <= 0 &&
                    domain.additional().size() <= (long) maxBindings * words.size(), "non-sparse " + domain);
            scope.put(domain.id(), domain);
        }
        for (var word : words) {
            var counts = new HashMap<String, Integer>();
            for (String id : word.patternTimesExact().keySet()) {
                int split = id.lastIndexOf('#');
                String source = id.substring(0, split);
                var ordinal = new BigInteger(id.substring(split + 1));
                var domain = scope.get(source);
                check(domain != null && ordinal.signum() >= 0 && ordinal.compareTo(domain.total()) < 0 &&
                        (ordinal.compareTo(domain.expanded()) < 0 || domain.additional().contains(ordinal)),
                        "unrecorded binding " + id);
                check(counts.merge(source, 1, Integer::sum) <= maxBindings, "non-sparse assignment " + source);
            }
            verifyWord(word, stock);
        }
    }

    private static void verifyWord(GraphPlan<String> word, Map<String, Long> stock) {
        var funded = word.status().executable() ? word : word.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        var deficit = new HashMap<String, BigInteger>();
        word.initialExact().forEach((key, need) -> {
            var due = need.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)));
            if (due.signum() > 0) deficit.put(key, due);
        });
        check(word.missingExact().equals(deficit), "wrong original-stock price");
    }

    private static void run(List<CapturedCatalog.Entry<String>> patterns, int amount,
                            Map<String, Long> stock, boolean preserve, int cut, String[] keys, int price) {
        run(patterns, amount, stock, preserve, cut,
                Arrays.stream(keys).map(key -> Map.of(key, BigInteger.valueOf(price))).toList());
    }

    private static void run(List<CapturedCatalog.Entry<String>> patterns, int amount,
                            Map<String, Long> stock, boolean preserve, int cut,
                            List<Map<String, BigInteger>> expected) {
        var budget = new PlanningBudget(0, WORK, MEMORY, () -> false, System::nanoTime);
        try (var work = new CapturedCatalog<>(patterns).begin("T", amount, stock, preserve, true, budget)
                .conditionalPreviews(true)) {
            Set<Map<String, BigInteger>> paid = Set.of();
            boolean stopped = false, original = false;
            while (!work.step()) {
                var head = work.latest();
                if (head.plan() == null) continue;
                var next = bills(head.plan());
                if (cut > 0) check(next.containsAll(paid), "lost an incomparable endpoint while publishing");
                paid = next;
                original |= head.status().originalInfeasible();
                if (cut > 0 && paid.size() >= cut) {
                    work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                    stopped = true;
                    break;
                }
            }
            var result = work.result();
            var plan = result.plan();
            var all = bills(plan);
            if (cut > 0) {
                check(plan.alternativesLimited(), "partial endpoints marked complete");
                check(stopped && original && all.containsAll(paid), "lost a paid receipt at the handoff");
            } else check(all.containsAll(expected), "missing endpoint of " + expected + " in " + all);

            var words = new ArrayList<GraphPlan<String>>();
            words.add(plan);
            words.addAll(plan.alternatives());
            for (var word : words) {
                verifyWord(word, stock);
                if (word != plan) check(word.refillOptimality() == null, "local bound escaped");
            }
            // The proof covers the original stock, independently of sparse binding coverage.
            var replay = CapturedProof.verifyAgainst(work.certificate(WORK, MEMORY), work.proofTarget(WORK, MEMORY),
                    WORK, MEMORY);
            check(!result.coverage().complete() && replay.anchored() &&
                    replay.conditional() == CountProof.Verdict.VERIFIED &&
                    replay.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE) &&
                    work.originalProofComplete(), "unverified original shortage " + replay);
        }
        check(budget.reservedBytes() == 0, "retained support memory");
    }

    /** Independent enumeration of a one-stack deficit with fractional
     * leftovers. Supplying a key must allow a simultaneous assignment of
     * every row. A directly occupied intermediate may have to move first. */
    private static boolean payable(List<Input<String>> rows, int slot, Map<String, Long> available) {
        if (slot == rows.size()) return true;
        for (var candidate : rows.get(slot).candidates()) {
            var key = candidate.stack().what();
            long have = available.getOrDefault(key, 0L);
            if (have < candidate.stack().amount()) continue;
            available.put(key, have - candidate.stack().amount());
            boolean success = payable(rows, slot + 1, available);
            available.put(key, have);
            if (success) return true;
        }
        return false;
    }

    private static void assignmentOracle() {
        var random = new Random(518237);
        for (int sample = 0; sample < 128; sample++) {
            var rows = new ArrayList<Input<String>>();
            var stock = new LinkedHashMap<String, Long>();
            long width = 1 + random.nextInt(4);
            int n = 2 + random.nextInt(5);
            for (int i = 0; i < 5; i++) stock.put("k" + i, random.nextLong(width));
            var keys = new ArrayList<>(stock.keySet());
            for (int i = 0; i < n; i++) {
                Collections.shuffle(keys, random);
                int count = 2 + random.nextInt(4);
                if (i != 0) stock.merge(keys.get(random.nextInt(count)), width, Long::sum);
                rows.add(new Input<>(1, keys.subList(0, count).stream().map(key ->
                        new Candidate<>(new Amount<>(key, width), null, false)).toList(), InputMode.INDIVISIBLE));
            }
            Collections.shuffle(rows, random);
            var expected = new HashSet<Map<String, BigInteger>>();
            for (var key : keys) {
                var funded = new HashMap<>(stock);
                long extra = width - stock.get(key) % width;
                funded.merge(key, extra, Long::sum);
                if (payable(rows, 0, funded)) expected.add(Map.of(key, BigInteger.valueOf(extra)));
            }
            check(!expected.isEmpty() && !payable(rows, 0, new HashMap<>(stock)), "invalid witness");
            var budget = new PlanningBudget(0, WORK, MEMORY, () -> false, System::nanoTime);
            var patterns = List.of(entry("row", "T", rows));
            try (var work = new CapturedCatalog<>(patterns).begin("T", 1, stock, false, true, budget)
                    .conditionalPreviews(true)) {
                while (!work.step()) {}
                var actual = bills(work.result().plan());
                check(actual.equals(expected), sample + " " + expected + " != " + actual);
                verifyArchive(work.result(), stock, 1);
                NextBindingSessionTest.evidence(work, GraphMode.FULL, true, true);
            }
            check(budget.reservedBytes() == 0, "oracle workspace leaked");
        }
    }

    public static void main(String[] args) {
        assignmentOracle();
        for (var keys : List.of(new String[]{"A", "B", "C"}, new String[]{"C", "B", "A"})) {
            var choice = slot(keys);
            var raw = List.of(entry("raw", "T", List.of(choice)));
            for (boolean preserve : new boolean[]{false, true}) {
                run(raw, 3, Map.of(), preserve, 0, keys, 3);
                run(raw, 3, Map.of(), preserve, 2, keys, 3);
            }
            var repeated = List.of(entry("shared", "T", Collections.nCopies(6, choice)));
            run(repeated, 1, Map.of(keys[0], 1L), false, 0, keys, 5);
            run(List.of(entry("final", "T", List.of(slot("part"))),
                    entry("one", "part", List.of(slot(keys[0]))),
                    entry("two", "part", List.of(slot(keys[1], keys[2])))),
                    5, Map.of(), false, 0, keys, 5);
            // The virtual domain has more assignments than a signed long can index.
            var mixed = new Input<>(2, choice.candidates(), InputMode.MIXED);
            run(List.of(entry("mixed", "T", Collections.nCopies(30, mixed))), 1, Map.of(),
                    false, 0, keys, 60);
        }
        // Only a transfer through the occupied B slots can expose C.
        var linked = List.of(entry("links", "T", List.of(slot("B", "C"), slot("A", "B"))));
        run(linked, 2, Map.of("B", 2L), false, 0, new String[]{"A", "B", "C"}, 2);
        var overlap = List.of(entry("links", "T", List.of(slot("A", "B"), slot("B", "C"), slot("C"))));
        run(overlap, 1, Map.of("B", 1L), false, 0, List.of(Map.of("C", BigInteger.TWO),
                Map.of("A", BigInteger.ONE, "C", BigInteger.ONE), Map.of("B", BigInteger.ONE, "C", BigInteger.ONE)));
        var transfer = List.of(entry("links", "T", List.of(slot("A", "C"), slot("C"))));
        run(transfer, 2, Map.of(), false, 0, List.of(Map.of("A", BigInteger.TWO, "C", BigInteger.TWO),
                Map.of("C", BigInteger.valueOf(4))));
        // Independent shortages still require joint allocation.
        var joint = List.of(entry("joint", "T", List.of(slot("A"), slot("B"))),
                entry("left", "A", List.of(slot("C", "D"))),
                entry("right", "B", List.of(slot("E", "F"))));
        var one = BigInteger.ONE;
        run(joint, 1, Map.of(), false, 0, List.of(Map.of("C", one, "E", one), Map.of("C", one, "F", one),
                Map.of("D", one, "E", one), Map.of("D", one, "F", one)));

        // Two B slots overflow one per-key physical input, while every
        // declared option alone and both A-only and C-only words are legal.
        var row = new Input<>(1, List.of(new Candidate<>(new Amount<>("A", 1), null, false),
                new Candidate<>(new Amount<>("B", Long.MAX_VALUE), null, false),
                new Candidate<>(new Amount<>("C", 1), null, false)), InputMode.INDIVISIBLE);
        run(List.of(entry("large", "T", List.of(row, row))), 5, Map.of(), false, 0,
                new String[]{"A", "C"}, 10);
        System.out.println("CapturedSupplyOptionsTest passed");
    }
}
