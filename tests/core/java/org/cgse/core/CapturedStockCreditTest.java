// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.cgse.core.CapturedRecipe.*;

/** A verified stock word takes precedence over a raw-material proposal. */
public final class CapturedStockCreditTest {
    private static void check(boolean value, Object what) {
        if (!value) throw new AssertionError(what);
    }

    private static PlanningBudget budget(int work) {
        return new PlanningBudget(0, work, work, 8192, 32L << 20, () -> false, System::nanoTime, true);
    }

    private static Candidate<String> option(String key, long n) {
        return new Candidate<>(new Amount<>(key, n), null, false);
    }

    private static CapturedCatalog.Entry<String> entry(String name, List<Input<String>> inputs,
                                                        List<Amount<String>> outputs) {
        return new CapturedCatalog.Entry<>(name, name, new CapturedRecipe<>(inputs, outputs, false, false));
    }

    private static Map<String, Long> counts(String s) {
        var result = new LinkedHashMap<String, Long>();
        for (String key : s.split("")) result.merge(key, 1L, Long::sum);
        return result;
    }

    // First word = outputs, then one word per slot. Repeated letters
    // denote quantity and different letters are alternatives.
    private static List<CapturedCatalog.Entry<String>> rules(String... specs) {
        var result = new ArrayList<CapturedCatalog.Entry<String>>();
        for (String spec : specs) {
            String[] words = spec.split(" ");
            var outputs = new ArrayList<Amount<String>>();
            counts(words[0]).forEach((key, count) -> outputs.add(new Amount<>(key, count)));
            var inputs = new ArrayList<Input<String>>();
            for (int i = 1; i < words.length; i++) {
                var choices = new ArrayList<Candidate<String>>();
                counts(words[i]).forEach((key, count) -> choices.add(option(key, count)));
                inputs.add(new Input<>(1, choices));
            }
            result.add(entry("p" + result.size(), inputs, outputs));
        }
        return result;
    }

    private static void preview(String stock, int n, int limit, String... specs) {
        var catalog = new CapturedCatalog<>(rules(specs));
        for (boolean supplied : new boolean[]{false, true}) {
            var held = counts(supplied ? stock + "U" : stock);
            var budget = budget(limit);
            try (var work = catalog.begin("T", n, held, false, true, budget)
                    .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
                while (!work.step()) {}
                var plan = work.result().plan();
                check(plan.feasible() == supplied, plan.result());
                check(plan.conditionalPreview() != supplied, plan.result());
                check(plan.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add)
                        .equals(supplied ? BigInteger.ZERO : BigInteger.ONE), plan.missingExact());
                // The preview is conditional. Replay it with exactly its
                // reported supplement and compare against the real stock.
                var bill = new LinkedHashMap<String, BigInteger>();
                plan.initialExact().forEach((key, count) -> {
                    var need = count.subtract(BigInteger.valueOf(held.getOrDefault(key, 0L)));
                    if (need.signum() > 0) bill.put(key, need);
                });
                check(bill.equals(plan.missingExact()), bill);
                PlanVerifier.verifyRuntimeInventory(supplied ? plan : plan.fundedForVerification());
            }
            check(budget.reservedBytes() == 0, "preview workspace");
        }
    }

    private static void exchange() {
        // Three choices consume one of each pair. Only B,D,F lets the
        // next recipe pay A,C,E. The alternate K source cannot start.
        var catalog = rules("I AB CD EF", "K A C E", "K B D F Z", "Z Z", "T I K");
        var keys = counts("ABCDEFIKZT").keySet();
        var policy = new CapturedStockFrontier.Funding<>(Set.of("T", "I", "K", "Z"), Map.of(), true, true);
        var budget = budget(65_536);
        try (var walk = CapturedStockFrontier.begin(catalog, catalog.size(), i -> i, keys, Map.of(),
                "T", 1, counts("ABCDEF"), policy, Set.of(), Map.of(), true, budget, 65_536)) {
            while (!walk.step()) {}
            check(!walk.stockExhausted() && walk.refill().isEmpty(), "charged before exchange");
            check(walk.path().size() == 3 && walk.path().stream().anyMatch(s ->
                    s.entry() == 0 && s.ordinal().equals(BigInteger.valueOf(7))), walk.path());
        }
        check(budget.reservedBytes() == 0, "exchange workspace");
    }

    private static void competingSlots() {
        // Reserving all A for the consumer leaves exactly one useful binding.
        // Stocked X needs two bits even though there are over 32 keys.
        int size = 18;
        var stock = new LinkedHashMap<String, Long>();
        var box = new ArrayList<Input<String>>();
        var finish = new ArrayList<Input<String>>();
        for (int i = 0; i < size; i++) {
            var a = option("A" + i, 1);
            var b = option("B" + i, 1);
            stock.put(a.stack().what(), 1L);
            stock.put(b.stack().what(), 1L);
            box.add(new Input<>(1, List.of(a, b)));
            finish.add(new Input<>(1, List.of(a)));
        }
        stock.put("X", 3L);
        finish.add(new Input<>(1, List.of(option("I", 1))));
        finish.add(new Input<>(1, List.of(option("X", 3))));
        var keys = new LinkedHashSet<>(stock.keySet());
        keys.add("I");
        keys.add("T");
        var entries = List.of(entry("pack", box, List.of(new Amount<>("I", 1))),
                entry("deliver", finish, List.of(new Amount<>("T", 1))));
        for (int gap : new int[]{-1, 0, 1}) {
            var budget = budget(20_000);
            if (gap > 0) stock.remove("B0");
            var policy = new CapturedStockFrontier.Funding<String>(
                    Set.of("I", "T"), gap < 0 ? null : Map.of(), gap >= 0, true);
            try (var walk = CapturedStockFrontier.begin(entries, entries.size(), i -> i, keys, Map.of(),
                    "T", 1, stock, policy, Set.of(), Map.of(), true, budget, 20_000)) {
                check(walk != null, "nonuniform lanes");
                while (!walk.step()) {}
                check(walk.path().size() == 2, "gap=" + gap + " " + budget.diagnostics());
                check(walk.stockExhausted() == (gap > 0), "premature stock closure");
                check(walk.refill().size() == Math.max(0, gap), walk.refill());
                if (gap <= 0) check(walk.path().get(0).ordinal().equals(BigInteger.ONE.shiftLeft(size)
                        .subtract(BigInteger.ONE)), walk.path());
            }
            check(budget.reservedBytes() == 0, "slot workspace");
        }
    }

    private static void lookahead() {
        // The two mandatory items I and J may come from the SAME
        // firing. A blocked recipe and a more expensive source must
        // not raise the minimum charge for either item.
        for (var catalog : List.of(
                rules("IJ R", "I R R", "J S", "T I J"),
                rules("J S", "I R R", "JI R", "T I J"),
                rules("I R", "J X", "T I J", "T R"))) {
            for (var held : List.of(counts("R"), Map.<String, Long>of())) {
                var budget = budget(20_000);
                var policy = new CapturedStockFrontier.Funding<>(Set.of("I", "J", "T"), Map.of(), true, true);
                try (var walk = CapturedStockFrontier.begin(catalog, catalog.size(), i -> i, counts("RIJSXT").keySet(),
                        Map.of(), "T", 1, held, policy, Set.of(), Map.of(), true, budget, 20_000)) {
                    while (!walk.step()) {}
                    check(!walk.path().isEmpty(), "co-production lost");
                    check(walk.stockExhausted() == !held.containsKey("R"), "double charged shared inputs");
                    check(walk.refill().equals(held.containsKey("R") ? Map.of() : Map.of("R", BigInteger.ONE)),
                            walk.refill());
                }
                check(budget.reservedBytes() == 0, "lookahead workspace");
            }
        }
    }

    private static void incomplete() {
        // If an output would wrap a field, the packed stock tier is
        // not exhaustive. It cannot authorize spending virtual inputs.
        var catalog = rules("X X", "AA A", "T B", "T X");
        var held = counts("AAA");
        var keys = new LinkedHashSet<>(counts("ABTX").keySet());
        // Equal two-bit fields. The second firing overflows A.
        for (int i = 0; i < 27; i++) keys.add("K" + i);
        var policy = new CapturedStockFrontier.Funding<>(Set.of("A", "X", "T"), Map.of(), true, true);
        var budget = budget(30_000);
        try (var walk = CapturedStockFrontier.begin(catalog, catalog.size(), i -> i, keys, Map.of(),
                "T", 1, held, policy, Set.of(), Map.of(), true, budget, 30_000)) {
            while (!walk.step()) {}
            check(!walk.stockExhausted() && walk.path().isEmpty(), "incomplete projection");
        }
        check(budget.reservedBytes() == 0, "overflow workspace");
    }

    private static void boundaries() {
        long unit = 5_000_000_003L;
        var pay = option("R", unit);
        var omitted = option("X", 1);
        var configuration = new Candidate<>(omitted.stack(), null, true);
        var returned = new Candidate<>(omitted.stack(), "X", false);
        var reusable = new Candidate<>(omitted.stack(), null, false, true);
        for (var alt : List.of(omitted, configuration, returned, reusable)) {
            var entries = List.of(entry("buy", List.of(new Input<>(1, List.of(alt, pay))),
                    List.of(new Amount<>("T", 1))));
            for (long held : new long[]{0, 1}) {
                var stock = Map.of("R", unit - 1, "X", held);
                var budget = budget(20_000);
                var policy = new CapturedStockFrontier.Funding<>(Set.of("T"), Map.of("R", BigInteger.ONE), true, true);
                try (var walk = CapturedStockFrontier.begin(entries, 1, i -> i, Set.of("R", "T"), Map.of("R", unit),
                        "T", 1, stock, policy, Set.of(), Map.of(), true, budget, 20_000)) {
                    while (!walk.step()) {}
                    if (held == 0 && alt == omitted) {
                        check(walk.stockExhausted() && walk.path().size() == 1, "stock-only cover");
                        check(walk.refill().equals(Map.of("R", BigInteger.ONE)), walk.refill());
                    } else check(!walk.stockExhausted() && walk.path().isEmpty(), "omitted alternative");
                }
                check(budget.reservedBytes() == 0, "omitted workspace");
            }
        }
    }

    private static void spendBeforeAccumulating() {
        // Eight A are needed in total. A supplier can spend A itself.
        // The stock walk must be able to deliver pairs before all eight
        // are available at once, even after a failed balance proposal.
        var recipes = rules("T A A", "DE U B", "A U", "BE B CD", "BC D EU", "D D", "DE E CA",
                "CD D UD", "AC C C", "D E", "CD A A", "D A", "CE A C");
        var b = budget(26_123);
        try (var work = new CapturedCatalog<>(recipes).begin("T", 4, counts("AABEEEUUUU"), false, true, b)
                .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            check(plan.feasible() && plan.missingExact().isEmpty(), plan.result());
            PlanVerifier.verifyRuntimeInventory(plan);
        }
        check(b.reservedBytes() == 0, "stock workspace");
        // Exhaustive replay from ABCCCDDE reaches 687 states and no
        // fourth T. With one U, pay AA three times and UE once.
        preview("ABCCCDDE", 4, 26_123, "BE U UC", "B D", "BC C C", "T A A", "A U", "CD B E",
                "A D", "A E", "BE B CD", "BD D AB", "BC D EU", "T U ED");
    }

    public static void main(String[] args) {
        spendBeforeAccumulating();
        lookahead();
        incomplete();
        exchange();
        competingSlots();
        boundaries();
        // With one U, U -> A, V+B -> BB, A+BB -> TBD.
        preview("DVVB", 1, 65_536, "DC U U", "D DU B D", "TBD A BB", "DDB D AV C",
                "CC U C", "BB V B", "A U", "AC CC", "CD V D", "DD A D", "CD CC", "BC CC", "D D C CV");
        // Add one U. Twice U -> A, V -> B, C+V+B -> EEC,
        // three E -> three A, then six A -> three T.
        for (int work : new int[]{32_768, 40_000, 42_001})
            preview("VVECUA", 3, work, "A U", "EEC CA BV B", "C BV", "B VA", "TD DD A",
                    "A ED", "EAC EA E EV", "DDC D A U", "BE D C", "EB C B", "D D", "T AA", "DEA D EA C");
    }
}
