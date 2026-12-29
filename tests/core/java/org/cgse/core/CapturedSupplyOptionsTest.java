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

    private static Set<Map<String, BigInteger>> bills(GraphPlan<String> plan) {
        var seen = new HashSet<Map<String, BigInteger>>();
        if (plan != null && !plan.missingExact().isEmpty()) {
            seen.add(plan.missingExact());
            for (var other : plan.alternatives()) seen.add(other.missingExact());
        }
        return seen;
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
                original |= head.originalInfeasible();
                if (cut > 0 && paid.size() >= cut) {
                    work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                    stopped = true;
                    break;
                }
            }
            var result = work.result();
            var plan = result.plan();
            var all = bills(plan);
            if (cut > 0) {
                check(stopped && original && all.containsAll(paid), "lost a paid receipt at the handoff");
            } else check(all.containsAll(expected), "missing endpoint of " + expected + " in " + all);

            var words = new ArrayList<GraphPlan<String>>();
            words.add(plan);
            words.addAll(plan.alternatives());
            for (var word : words) {
                var funded = word.fundedForVerification();
                PlanVerifier.verify(funded);
                PlanVerifier.verifyRuntimeInventory(funded);
                var deficit = new LinkedHashMap<String, BigInteger>();
                word.initialExact().forEach((key, need) -> {
                    var due = need.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)));
                    if (due.signum() > 0) deficit.put(key, due);
                });
                check(word.missingExact().equals(deficit), "wrong original-stock price");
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

    public static void main(String[] args) {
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
        // Two B slots overflow one per-key physical input, while every
        // declared option alone and both A-only and C-only words are legal.
        // Both intermediate recipes can change source. A global inventory
        // proof must still leave the independent supply choices available.
        var joint = List.of(entry("joint", "T", List.of(slot("A"), slot("B"))),
                entry("left", "A", List.of(slot("C", "D"))),
                entry("right", "B", List.of(slot("E", "F"))));
        var one = BigInteger.ONE;
        run(joint, 1, Map.of(), false, 0, List.of(Map.of("C", one, "E", one), Map.of("C", one, "F", one),
                Map.of("D", one, "E", one), Map.of("D", one, "F", one)));

        var row = new Input<>(1, List.of(new Candidate<>(new Amount<>("A", 1), null, false),
                new Candidate<>(new Amount<>("B", Long.MAX_VALUE), null, false),
                new Candidate<>(new Amount<>("C", 1), null, false)), InputMode.INDIVISIBLE);
        run(List.of(entry("large", "T", List.of(row, row))), 5, Map.of(), false, 0,
                new String[]{"A", "C"}, 10);
        System.out.println("CapturedSupplyOptionsTest passed");
    }
}
