// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.*;

/** Zero exits after the original arc replay are decisive even if no next turn is funded. */
public final class CountSupportStopTest {
    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"cold", "finite", "open", "funded", "unknown"} : args)
            run(mode);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        boolean finite = mode.equals("finite"), open = mode.equals("open"), unknown = mode.equals("unknown");
        boolean cold = mode.equals("cold"), closed = cold || finite;
        var recipes = new ArrayList<GraphRecipe<String>>();
        var a = new GraphRecipe.Slot<>("a", 1);
        var ore = new GraphRecipe.Slot<>("ore", 1);
        recipes.add(new GraphRecipe<>("start", "start", finite ? List.of(a, ore) : List.of(a), Map.of("b", 1L)));
        recipes.add(new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("b", 1)), Map.of("a", 1L, "part", 1L)));
        if (open) recipes.add(new GraphRecipe<>("seed", "seed", List.of(ore), Map.of("a", 1L)));
        Map<String, Long> stock = cold ? Map.of() : finite ? Map.of("a", 1L, "ore", 1L)
                : open ? Map.of("ore", 1L) : Map.of("a", 1L);
        var compiler = new GraphCompiler<>(recipes);
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        try (var s = new IntegerCountSearch<>(compiler, "part", unknown ? 8192 : finite ? 2 : 1, stock,
                Map.of(), Set.of(), Set.of(), false, true, b, System.nanoTime())) {
            Field field = IntegerCountSearch.class.getDeclaredField("pending");
            field.setAccessible(true);
            var pending = (Deque<IntegerCountBranch<String>>) field.get(s);
            // Select the normal optional repair arm early, before another arm
            // can confirm this tiny model. All proof construction is original.
            var prepare = IntegerCountSearch.class.getDeclaredMethod("enqueueRepair");
            prepare.setAccessible(true);
            prepare.invoke(s);
            var br = pending.getFirst();
            if (unknown) {
                if (br.supportSearch != null || pending.size() != 1 || s.infeasible())
                    throw new AssertionError("Unsupported production depth cannot close the order");
            } else {
                if (br.supportSearch == null) throw new AssertionError("Repair was not admitted");
                if (open) {
                    // Deliberately consider only the dead support. The original
                    // stock can still start via the omitted seed recipe.
                    br.supportSearch.close();
                    var support = br.model.recipes.stream().map(r -> r.id().equals("seed") ? BigInteger.ZERO : BigInteger.ONE)
                            .toArray(BigInteger[]::new);
                    br.supportSearch = new CountSupportSearch<>(br.model, support, b);
                }
                var arm = br.supportSearch;
                s.step();
                boolean boundary = arm.result() == CountSupportSearch.Result.CLOSED;
                if (boundary != (closed || open) || (boundary && arm.cut().terms().isEmpty() != closed))
                    throw new AssertionError("Unexpected certificate " + b.diagnostics());
                if (closed) b.charge(b.remainingWork());
                System.out.println(mode + " support=" + arm.result() + " proof=" + s.infeasible() +
                        " cut=" + arm.cut() + " " + b.diagnostics());
                if (s.infeasible() != closed)
                    throw new AssertionError("Wrong closure before another owner turn");
                if (!closed) {
                    while (!s.step()) {}
                    if (s.result() == null || s.infeasible()) throw new AssertionError("Valid startup lost " + b.diagnostics());
                    PlanVerifier.verify(s.result());
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Support leak " + b.reservedBytes());
    }
}
