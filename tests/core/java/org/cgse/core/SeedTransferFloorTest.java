// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Exact two-place reachability before the first productive join. */
public final class SeedTransferFloorTest {
    static final GraphRecipe<String> MAKE = row("make", 1, 0, "T", 1);

    static GraphRecipe<String> row(String id, long a, long b, String out, long n) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        if (a > 0) slots.add(new GraphRecipe.Slot<>("A", a));
        if (b > 0) slots.add(new GraphRecipe.Slot<>("B", b));
        return new GraphRecipe<>(id, id, slots, Map.of(out, n));
    }

    static void check(String mode, long take, long emit, long keep, long feed, long rate, long credit,
                      long expect, boolean reverse) {
        var catalog = new ArrayList<>(List.of(MAKE, row("transfer", take, 0, "B", emit),
                row("grow", keep, feed, "A", keep + feed * take + 1)));
        if (rate > 0) catalog.add(row("alt", rate, 0, "B", emit));
        if (mode.equals("bypass")) catalog.add(row("input", 0, 0, "A", 1));
        if (mode.equals("independent")) catalog.add(row("input", 0, 0, "B", 1));
        if (mode.equals("coform")) catalog.add(row("return", 0, 1, "A", 1));
        if (reverse) Collections.reverse(catalog);
        for (long a = Math.max(0L, expect-1); a <= expect+1; a++) {
            var stock = new HashMap<String,Long>();
            stock.put("A", a+1);
            if (credit!=0) stock.put("B", credit);
            // The spent A was delivered to T. Prior to the first growth the
            // only way to add B costs take A (or the cheaper alternative).
            if (!Set.of("bypass","independent","coform").contains(mode)) {
                long debit = rate > 0 ? Math.min(rate, take) : take;
                long best = Long.MAX_VALUE;
                for (int runs = 0; runs <= feed; runs++)
                    if (credit + emit * runs >= feed) best = Math.min(best, keep + debit*runs);
                if (best != expect) throw new AssertionError("Incorrect oracle "+mode);
            }
            var b = new PlanningBudget(0, 1_000_000, ()->false);
            try (var guard = new SeedStartupGuard<>(catalog, SequenceSummary.recipe(MAKE), stock, Map.of(),
                    Set.of(), "T", 1, b)) {
                while (!guard.step()) {}
                var want = a < expect ? Map.of("A",expect) : Map.of();
                if (!guard.lost().equals(want))
                    throw new AssertionError(mode+" A="+a+" B="+credit+" held="+guard.lost()+" want="+want);
            }
            if (b.reservedBytes()!=0) throw new AssertionError("Leaked startup state");
        }
    }

    public static void main(String[] args) {
        for (var mode : args.length==0 ? "unit scaled fractional priced coform extra bypass independent allDebit order".split(" ") : args)
            for (boolean reverse : new boolean[]{false,true}) switch(mode) {
                case "unit" -> check(mode,1,1,1,1,0,0,2,reverse);
                case "scaled" -> check(mode,3,1,2,2,0,1,5,reverse);
                case "fractional" -> check(mode,3,2,2,1,0,0,5,reverse);
                case "priced" -> check(mode,4,1,2,2,1,1,3,reverse);
                case "coform" -> check(mode,1,1,2,1,0,1,2,reverse);
                case "extra" -> check(mode,1,1,2,1,0,5,2,reverse);
                case "bypass" -> check(mode,1,1,1,1,0,0,0,reverse);
                case "independent" -> check(mode,1,1,1,1,0,0,1,reverse);
                case "allDebit" -> check(mode,3,4,2,9,0,1,8,reverse);
                case "order" -> check(mode,5,3,1,7,2,0,7,reverse);
                default -> throw new AssertionError(mode);
            }
    }
}
