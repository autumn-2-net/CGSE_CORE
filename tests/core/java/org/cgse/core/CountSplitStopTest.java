// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.concurrent.CompletableFuture;

/** A two-way complete split remains complete after its last two certificates arrive. */
public final class CountSplitStopTest {
    private static Field field(String name) throws Exception {
        Field f = IntegerCountSearch.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"normal", "local", "global", "joined", "funded", "memory"} : args)
            run(mode);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        boolean memory = mode.equals("memory"), funded = mode.equals("funded") || memory;
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 2)), Map.of("part", 2L));
        Map<String, Long> stock = Map.of("raw", funded ? 2L : 1L);
        var compiler = new GraphCompiler<>(List.of(make));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        try (var search = new IntegerCountSearch<>(compiler, "part", 1, stock, Map.of(), Set.of(), Set.of(),
                false, true, b, System.nanoTime())) {
            var pending = (Deque<IntegerCountBranch<String>>) field("pending").get(search);
            // x=1/2 is a valid fractional point. Use the real split before
            // propagation, which would otherwise close this miniature root.
            var root = pending.getFirst();
            var split = IntegerCountBranch.class.getDeclaredMethod("splitPoint", ExactRational[].class, int.class);
            split.setAccessible(true);
            split.invoke(root, new ExactRational[]{new ExactRational(BigInteger.ONE, BigInteger.TWO)}, 0);
            if (mode.equals("local")) search.scout(1);
            if (search.step() || pending.size() != 2 || search.infeasible())
                throw new AssertionError("Missing complementary integer children");
            if (mode.equals("joined")) {
                // Intercept a completed barrier. No task result or proof is
                // forged. The same workers execute both branch runs directly.
                var wave = List.copyOf(pending);
                pending.clear();
                field("dispatched").set(search, wave);
                for (var child : wave) {
                    child.run(4096, List.of(), List.of(), List.of(), null, () -> false);
                    if (child.state != IntegerCountBranch.State.DEAD || child.proofContradiction)
                        throw new AssertionError("Each outcome must be a local guarded contradiction");
                }
                field("running").set(search, CompletableFuture.completedFuture(wave));
                b.charge(b.remainingWork());
            } else {
                if (search.step() || pending.size() != 1 || search.infeasible())
                    throw new AssertionError("One leaf cannot close its sibling");
                if (mode.equals("local")) {
                    if (!search.step() || !search.paused()) throw new AssertionError("First grant did not yield");
                    search.resumeBounded(1);
                }
                long keep = memory ? b.availableBytes() - (1L << 20) : 0;
                if (memory) b.reserve(keep);
                try {
                    search.step();
                    if (!mode.equals("global")) {
                        while (!search.step()) {}
                        if (search.paused()) throw new AssertionError("Unexpected open work after split: " + b.diagnostics());
                    } else b.charge(b.remainingWork());
                } finally { if (memory) b.release(keep); }
            }
            var plan = search.result();
            boolean closed = search.infeasible();
            System.out.println(mode + " proof=" + closed + " witness=" + (plan != null) + " " + b.diagnostics());
            if (closed == funded || (plan != null) != (funded && !memory))
                throw new AssertionError("Lost proof or wrong coverage at partition handoff");
            if (plan != null) PlanVerifier.verify(plan);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Partition leaked " + b.reservedBytes());
    }
}
