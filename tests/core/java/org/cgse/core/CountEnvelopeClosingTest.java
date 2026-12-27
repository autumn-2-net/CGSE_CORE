// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.util.*;
import java.util.function.LongSupplier;

/** Interrupt tariff correction only after the fractional lower bound excludes current stock. */
public final class CountEnvelopeClosingTest {
    private static Field field(Class<?> type, String name) throws Exception {
        var f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static final class Clock implements LongSupplier {
        final Field tariffs = field(CountSupplyBounds.class, "tariffs");
        final Field envelope = field(tariffs.getType(), "envelope");
        final Field exchange = field(CountSupplyBounds.class, "exchange");
        CountSupplyBounds floor;
        boolean fault, fired;
        Clock() throws Exception {}
        @Override public long getAsLong() {
            try {
                if (fault && floor != null && tariffs.get(floor) != null && exchange.get(floor) == null) {
                    var active = (CountSupplyEnvelope) envelope.get(tariffs.get(floor));
                    if (active.blocked()) fired = true;
                }
                return fired ? 2_000_001L : 1L;
            } catch (IllegalAccessException e) { throw new AssertionError(e); }
        }
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"fraction", "reverse", "control", "funded"} : args)
            run(mode);
    }

    private static void run(String mode) throws Exception {
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("a", 10)), Map.of("P", 1L)));
        recipes.add(new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("b", 10)), Map.of("P", 1L)));
        recipes.add(new GraphRecipe<>("mixed", "mixed", List.of(new GraphRecipe.Slot<>("a", 7),
                new GraphRecipe.Slot<>("b", 7)), Map.of("P", 1L)));
        recipes.add(new GraphRecipe<>("ship", "ship", List.of(new GraphRecipe.Slot<>("P", 1)), Map.of("goal", 1L)));
        if (mode.equals("reverse")) Collections.reverse(recipes);
        var clock = new Clock();
        clock.fault = !mode.equals("control");
        boolean funded = mode.equals("funded");
        var stock = Map.of("a", funded ? 10L : 4L, "b", 4L);
        var b = new PlanningBudget(1, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, clock, true);
        var compiler = new GraphCompiler<>(recipes);
        var floors = field(CountSupplySearch.class, "floors");
        try (var s = new CountSupplySearch<>(compiler, "goal", 1, stock, Set.of(), false, b, 1L)) {
            boolean interrupted = false;
            try {
                while (!s.step()) {
                    var floor = (CountSupplyBounds) floors.get(s);
                    if (floor != null) clock.floor = floor;
                }
            } catch (PlanningBudget.Exhausted limit) {
                if (!clock.fired || limit.limit() != PlanningBudget.Limit.TIMEOUT) throw limit;
                interrupted = true;
            }
            System.out.println(mode + " proof=" + s.blocked() + " child=" + clock.floor.blocked() +
                    " stopped=" + interrupted + " work=" + b.nodes() + " " + b.diagnostics());
            // Every P costs at least ten total units. Only eight are present.
            // With ten a the first recipe and the final assembly are available.
            if (interrupted != (clock.fault && !funded)) throw new AssertionError("Missing interruption point");
            if (s.blocked() == funded || clock.floor.blocked() == funded)
                throw new AssertionError("Lost tariff proof or excluded the funded model");
            if (interrupted && (s.result() != null || clock.floor.tightPurchases() != 0))
                throw new AssertionError("Unfinished exchange was used as an exact supply plan");
            if (s.result() != null && s.result().feasible()) PlanVerifier.verify(s.result());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
    }
}
