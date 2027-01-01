// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/**
 * Stock-funded orders from the physical generator. The test checks the
 * construction by debiting every slot before any outputs. The planner gets
 * only the shuffled rules and stock, never the witness or the expected bill.
 */
public final class CapturedStockHandoffTest {
    private static Map<String, Long> amounts(String text) {
        var result = new LinkedHashMap<String, Long>();
        for (String entry : text.split(",")) {
            int separator = entry.indexOf('=');
            result.put(entry.substring(0, separator), Long.parseLong(entry.substring(separator + 1)));
        }
        return result;
    }

    private static void check(String initial, String rules, int[] period, int repeats, int amount,
                              List<Map<String, Long>> gaps) {
        var stock = amounts(initial);
        var rows = rules.lines().map(row -> Arrays.stream(row.split(";"))
                .map(CapturedStockHandoffTest::amounts).toList()).toList();
        var inventory = new HashMap<>(stock);
        for (int copy = 0; copy < repeats; copy++) {
            for (int index : period) {
                var row = rows.get(index);
                for (var slot : row.subList(1, row.size())) {
                    // The witness uses the last alternative of each slot.
                    var key = new ArrayList<>(slot.keySet()).get(slot.size() - 1);
                    if (inventory.merge(key, -slot.get(key), Long::sum) < 0)
                        throw new AssertionError("witness overdraw " + key);
                }
                row.get(0).forEach((key, n) -> inventory.merge(key, n, Long::sum));
            }
        }
        if (inventory.get("T") != amount) throw new AssertionError("bad witness");

        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        for (var row : rows) {
            var inputs = row.subList(1, row.size()).stream().map(slot -> new Input<>(1, slot.entrySet().stream()
                    .map(e -> new Candidate<>(new Amount<>(e.getKey(), e.getValue()), null, false))
                    .toList(), InputMode.INDIVISIBLE)).toList();
            var outputs = row.get(0).entrySet().stream().map(e -> new Amount<>(e.getKey(), e.getValue())).toList();
            String id = "r" + entries.size();
            entries.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, outputs, true, false)));
        }
        for (long limit : new long[]{100_000, 500_000}) for (var gap : gaps) {
            var available = new LinkedHashMap<>(stock);
            gap.forEach((k, n) -> available.merge(k, -n, Long::sum));
            var budget = new PlanningBudget(0, limit, limit, 8192, 256L << 20, () -> false, System::nanoTime);
            try (var work = new CapturedCatalog<>(entries).begin("T", amount, available, false, true, budget)
                    .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
                while (!work.step()) {}
                var plan = work.result().plan();
                if (plan.status().executable() != gap.isEmpty() || !gap.equals(plan.missing()) ||
                        !gap.isEmpty() && !plan.status().conditionalPreview() && plan.status().plan() != PlanningStatus.Plan.REFILL)
                    throw new AssertionError(limit + " expected " + gap + " got " + plan.status() + plan.missing());
                var evidence = NextBindingSessionTest.replay(work, GraphMode.FULL);
                boolean proven = evidence.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE);
                if (proven != work.originalProofComplete() || proven != (plan.status().plan() == PlanningStatus.Plan.REFILL))
                    throw new AssertionError("unverified shortage " + evidence);
                verify(plan, available);
                for (var other : plan.alternatives()) verify(other, available);
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("leaked reservation");
        }
    }

    private static void verify(GraphPlan<String> offer, Map<String, Long> available) {
        var funded = offer.status().executable() ? offer : offer.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        funded.initialExact().forEach((key, amount) -> {
            var stock = java.math.BigInteger.valueOf(available.getOrDefault(key, 0L));
            var debit = offer.missingExact().getOrDefault(key, java.math.BigInteger.ZERO);
            if (amount.compareTo(stock.add(debit)) > 0) throw new AssertionError("overdraw " + key);
        });
    }

    public static void main(String[] args) {
        // A resumed balance tableau once spent the entire stock window.
        // The two raw resources are tight at prices (3,6) per delivered T.
        check("m3=5,m16=1,m10=18,m13=10,m22=5,m18=1,m4=5,m5=4,m14=1,m17=46,m19=34,m0=3,m36=20,m40=151," +
                "m29=30,m38=30,m34=6,m39=48,m33=20,m32=13,m37=1,m30=180,m31=15", """
                m15=1,m9=1,m36=4,m38=6;m16=1;m26=1;m28=1;m40=3
                m12=1,m16=1,m32=3;m15=1;m21=1;m31=3
                m24=1,m29=6,m40=3;m22=1;m12=1;m28=2;m40=1
                m25=9,m1=6,m35=2,m40=2;m19=6;m17=9;m34=2;m39=6
                m27=1;m8=66;m23=1
                m23=1,m20=66,m34=3,m40=5;m4=1;m13=1;m10=2;m33=5;m39=6
                m8=9,m35=1,m39=3;m20=9;m30=15;m40=15
                m2=4,m1=4,m25=5,m30=10,m38=2;m5=4;m17=5;m19=4;m29=15;m38=15
                m5=4,m14=1,m17=46,m19=35,m28=10,m38=36;m18=1;m10=3;m32=12;m37=5
                T=1,m30=36;m7=1;m10=1;m35=24
                m26=1,m36=10,m39=6;m6=1;m13=1;m35=12;m38=4
                m7=1,m33=4,m40=1;m24=1;m11=1;m32=3;m40=8
                m18=1,m4=1;m13=1
                m11=1,m31=3,m37=1;m0=1;m22=1,m3=1;m30=4;m37=4
                m6=1,m32=4;m4=1;m10=2;m35=12
                m0=1,m34=12,m40=2;m25=46;m14=1;m2=4;m1=34;m33=4;m39=3
                m8=13,m35=10,m39=2;m20=13;m34=2;m38=3
                m26=1,m32=3,m40=10;m27=1;m32=1;m40=3
                m25=8,m1=6,m33=2,m37=5;m19=6;m17=7;m36=5;m40=1
                m21=1,m28=1,m40=36;m13=1;m9=1;m36=2;m40=4
                """,
                new int[]{18, 18, 7, 3, 3, 3, 15, 8, 18, 18, 7, 3, 3, 3, 15, 5, 16, 16, 16, 6, 6, 6, 4,
                        5, 16, 16, 16, 6, 6, 6, 4, 5, 16, 16, 16, 6, 6, 6, 4, 5, 16, 16, 16, 6, 6, 6,
                        4, 17, 17, 17, 17, 14, 10, 0, 19, 1, 0, 19, 1, 0, 19, 1, 0, 19, 1, 0, 19, 1, 13,
                        13, 13, 13, 13, 2, 2, 2, 2, 2, 11, 11, 11, 11, 11, 9, 9, 9, 9, 9},
                1, 5, List.of(Map.of(), Map.of("m13", 5L), Map.of("m13", 5L, "m10", 9L)));
        // Integral batch residues. The selected region cannot close its
        // balance just by permuting recipes, but a different selection works.
        check("m3=30,m4=36,m2=3278,m1=3,m0=2648,m6=18,m7=18922", """
                T=1,m7=3000;m3=1;m5=1;m6=6
                m2=2528,m1=1,m6=8;m4=1;m4=3;m3=2;m7=8000
                m0=168;m2=160
                m0=315,m6=12;m2=352;m7=2000
                m0=420,m7=3000;m2=544;m6=9
                m1=2;m4=8;m3=6
                m5=1;m1=1;m0=1596
                """,
                new int[]{4, 4, 6, 1, 2, 2, 2, 2, 3, 3, 4, 4, 6, 1, 2, 2, 2, 2, 3, 3, 4, 4, 6,
                        1, 2, 2, 2, 2, 3, 3, 4, 4, 6, 0, 0, 0, 0},
                3, 12, List.of(Map.of()));
        // A live integer witness must get its next turn while a recursive
        // seed search is working on a different, unfunded candidate.
        check("m1=6,m8=14,m14=364,m18=33,m3=274,m9=2882,m17=211,m6=1,m16=27000069," +
                "m5=17,m0=83,m12=4957,m15=2025,m7=34831,m10=34,m4=1641,m11=39,m19=864038," +
                "m13=2112348,m2=1,m24=347,m22=28,m25=56,m26=1756,m21=202,m20=58,m23=442", """
                m10=4,m12=504,m7=2048,m4=315,m11=6,m24=64;m16=7000000;m17=10;m9=1152;m0=15;m3=72;m26=288
                m13=512000,m11=6,m19=288000,m25=54;m9=1152;m5=8;m14=28;m24=144
                m15=1008,m7=5120,m13=128000,m19=648000,m4=126,m20=18,m26=216;m18=9;m17=25;m0=6;m14=63;m5=2;m22=6;m24=16
                m14=448,m18=51,m3=882,m9=10368,m17=395,m6=1,m16=95000000,m5=50,m0=159,m24=64;m1=1;m1=1;m8=3;m26=288
                m12=648,m13=64000,m15=224,m4=441,m7=9216,m10=5,m19=504000,m11=3,m25=27;m0=21;m9=576;m5=1;m3=90;m17=45;m14=49;m16=9000000;m18=2;m24=48
                m19=288000,m13=320000,m11=9,m12=504,m4=189,m24=64;m9=1344;m14=28;m5=5;m16=7000000;m0=9;m26=288
                m7=2048,m12=216,m10=1,m21=48,m24=48;m17=10;m3=18;m16=3000000;m20=18;m24=16
                m12=72,m15=560,m7=8192,m10=1,m22=6,m24=32;m18=5;m16=1000000;m17=40;m3=18;m21=96;m25=36
                m4=63,m15=448,m12=432,m10=8,m7=2048,m13=576000,m22=12,m26=432;m0=3;m5=9;m17=10;m16=6000000;m18=4;m3=144;m23=288;m24=96
                T=1;m2=1;m8=1
                m2=1,m23=432,m26=216;m13=3200000;m19=4608000;m12=6840;m15=5712;m6=1;m10=49;m7=77824;m11=54;m4=3339;m22=9;m25=81
                """,
                new int[]{1, 4, 4, 4, 2, 2, 2, 10, 3, 7, 7, 0, 0, 0, 6, 6, 6, 6, 5, 5, 5, 8,
                        8, 1, 4, 4, 4, 2, 2, 2, 10, 3, 7, 7, 0, 0, 0, 6, 6, 6, 6, 5, 5, 5,
                        8, 8, 1, 4, 4, 4, 2, 2, 2, 10, 3, 7, 7, 0, 0, 0, 6, 6, 6, 6, 5, 5,
                        5, 8, 8, 1, 4, 4, 4, 2, 2, 2, 10, 9, 9, 9, 9, 9},
                1, 5, List.of(Map.of()));
    }
}
