// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** Orders with MANY legal substitutions but only one physical firing per source. */
public final class NextSubstitutionTest {
    private static int orders;

    public static void main(String[] args) {
        shared();
        overlaps();
        competingProducer();
        System.out.println("Checked " + orders + " substitution orders");
    }

    private static Input<String> input(List<String> keys, int copies) {
        return new Input<>(copies, keys.stream().map(k ->
                new Candidate<>(new Amount<>(k, 1), null, false)).toList(), InputMode.MIXED);
    }

    private static CapturedCatalog.Entry<String> make(String key, List<Input<String>> inputs) {
        return new CapturedCatalog.Entry<>(key, key, new CapturedRecipe<>(inputs,
                List.of(new Amount<>(key, 1)), false, false));
    }

    private static void shared() {
        var keys = new ArrayList<String>();
        for (int i = 0; i < 128; i++) keys.add("ore" + i);
        for (boolean mixed : List.of(true, false)) {
            var entries = new ArrayList<CapturedCatalog.Entry<String>>();
            var join = new ArrayList<Input<String>>();
            for (int leaf = 0; leaf < 32; leaf++) {
                var inputs = new ArrayList<Input<String>>();
                for (int i = 0; i < (mixed ? 1 : 9); i++) {
                    Collections.rotate(keys, 1);
                    inputs.add(input(keys, mixed ? 9 : 1));
                }
                entries.add(make("leaf" + leaf, inputs));
                join.add(input(List.of("leaf" + leaf), 1));
            }
            join.add(input(List.of("bolt"), 2));
            entries.add(make("T", join));
            for (boolean reversed : List.of(false, true)) {
                if (reversed) Collections.reverse(entries);
                var catalog = new CapturedCatalog<>(entries);
                for (int missing : new int[]{1, 0, 2, 0}) {
                    var stock = new HashMap<String, Long>();
                    stock.put("bolt", missing == 2 ? 1L : 2L);
                    for (int i = 0; i < 288 - Math.min(1, missing); i++)
                        stock.merge("ore" + (i % 128), 1L, Long::sum);
                    // One absent bolt blocks the sole join. The one-ore deficit alone
                    // still has all rows individually enabled in this wide capture.
                    // One price on every ore and nine on every leaf cuts 287 < 288.
                    check(catalog, stock, missing, reversed, missing != 0, missing != 0, "shared mixed=" + mixed);
                }
            }
        }
    }

    // Exhaustively inspect all subsets of slots as an independent Hall oracle.
    // It detects shortages hidden by a sufficient total across unrelated keys.
    private static void overlaps() {
        var random = new Random(97651);
        for (int sample = 0; sample < 128; sample++) {
            var inputs = new ArrayList<Input<String>>();
            var choices = new ArrayList<String>();
            var stock = new HashMap<String, Long>();
            for (int k = 0; k < 8; k++) {
                choices.add("k" + k);
                stock.put("k" + k, (long) random.nextInt(4));
            }
            for (int i = 0; i < 9; i++) {
                Collections.shuffle(choices, random);
                inputs.add(input(choices.subList(0, 2 + random.nextInt(5)), 1 + random.nextInt(2)));
            }
            int deficit = 0;
            for (int subset = 1; subset < (1 << inputs.size()); subset++) {
                var keys = new HashSet<String>();
                int demand = 0;
                for (int i = 0; i < inputs.size(); i++) if ((subset & (1 << i)) != 0) {
                    var slot = inputs.get(i);
                    demand += (int) slot.multiplier();
                    for (var choice : slot.candidates()) keys.add(choice.stack().what());
                }
                for (var key : keys) demand -= stock.get(key).intValue();
                deficit = Math.max(deficit, demand);
            }
            check(new CapturedCatalog<>(List.of(make("T", inputs))), stock, deficit, sample % 2 == 0,
                    deficit > 0, deficit > 0, "Hall sample=" + sample);
        }
    }

    private static void competingProducer() {
        var options = new ArrayList<String>();
        for (int i = 0; i < 64; i++) options.add("ore" + i);
        var target = make("T", Collections.nCopies(9, input(options, 1)));
        var source = make("ore63", List.of(input(List.of("raw"), 1)));
        // A candidate with an upstream producer must stay in the count model.
        check(new CapturedCatalog<>(List.of(target, source)), Map.of("raw", 9L), 0, false, false, false, "competing");
    }

    private static void check(CapturedCatalog<String> catalog, Map<String, Long> stock, int deficit,
                              boolean tagged, boolean proven, boolean pareto, String label) {
        var b = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime);
        if (tagged) b.unitCompatibility((left, right) -> false);
        try (var work = catalog.begin("T", 1, stock, true, true, b).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            String detail = label + " deficit=" + deficit + " tagged=" + tagged + " peak=" + b.peakBytes();
            if (plan.status().executable() != (deficit == 0) || plan.status().conditionalPreview() != (deficit > 0 && !proven) ||
                    work.originalProofComplete() != proven || work.coverage().complete())
                throw new AssertionError(detail + " " + b.diagnostics());
            NextBindingSessionTest.evidence(work, GraphMode.FULL, proven, pareto);
            if (plan.status().executable()) PlanVerifier.verify(plan);
            var cost = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", 1, plan.seeds());
            var actual = new HashMap<String, BigInteger>();
            cost.forEach((k, value) -> {
                var gap = value.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
                if (gap.signum() > 0) actual.put(k, gap);
            });
            if (!actual.equals(plan.missingExact()) ||
                    !actual.values().stream().reduce(BigInteger.ZERO, BigInteger::add).equals(BigInteger.valueOf(deficit)))
                throw new AssertionError("Expected " + deficit + ", got " + actual + " / " + plan.missingExact());
            CapturedSupplyOptionsTest.verifyArchive(work.result(), stock, 1);
            if (b.peakBytes() > 8L << 20) throw new AssertionError("Excessive reservation " + detail + " " + b.diagnostics());
            if (label.startsWith("shared")) {
                if (deficit > 0 && (plan.refillOptimality() == null || !plan.refillOptimality().cardinalityProven()))
                    throw new AssertionError("unproved support of disjoint shortages " + detail);
                if (deficit > 0) {
                    var options = CapturedSupplyOptionsTest.bills(plan);
                    for (int i = 0; i < 128; i++) {
                        var key = "ore" + i;
                        var expected = deficit == 1 ? Map.of(key, BigInteger.ONE) :
                                Map.of(key, BigInteger.ONE, "bolt", BigInteger.ONE);
                        if (!options.contains(expected)) throw new AssertionError("Missing endpoint " + expected);
                    }
                }
                System.out.println(detail);
            }
            orders++;
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Reservation leak " + b.reservedBytes());
    }
}
