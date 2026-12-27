// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;

import static java.math.BigInteger.ONE;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** The last startup objective is a zero-charge transition. A stopped account
 * must preserve the checked prefix and cannot publish another conclusion. */
public final class CapturedProofStopTest {
    private static final long WORK = 100_000, MEMORY = 32L << 20;
    private static final GraphRecipe<Integer> RAW = new GraphRecipe<>("make", "make",
            List.of(new GraphRecipe.Slot<>(1, 1)), Map.of(0, 1L));

    private static void check(boolean ok, Object issue) {
        if (!ok) throw new AssertionError(issue);
    }

    private static Certificate base() {
        var raw = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(1, 1), null, false);
        var slot = new CapturedRecipe.Input<>(1, List.of(raw), CapturedRecipe.InputMode.INDIVISIBLE);
        var row = new Pattern("make", "make", List.of(slot), List.of(new CapturedRecipe.Amount<>(0, 1)),
                true, true, List.of(-1));
        var req = new Request(0, 1, Map.of(1, 1L), Set.of(), Map.of(), true, true);
        var word = new Witness(Map.of("make", RAW), List.of(new Instruction(Kind.BATCH, "make", List.of(), 1)),
                Map.of(1, ONE), Map.of());
        return new Certificate(new Snapshot(2, List.of(row), true), req,
                new CapturedCatalog.Coverage(0, List.of(), false), word,
                new Evidence(GraphMode.FULL, null, Map.of(), Set.of(), List.of()));
    }

    private enum Stop { CANCEL, TIMEOUT, CANCEL_DURING_HANDOFF, NONE }

    private static void tryStop(Stop stop) {
        var clock = new AtomicLong(1);
        var b = new PlanningBudget(1, WORK, MEMORY, () -> false, clock::get);
        var initial = base();
        var target = new Target(initial.snapshot(), initial.request(), GraphMode.FULL);
        var work = new CapturedProofWork(target, initial, b, WORK, MEMORY);
        try (work) {
            while (!work.latest().evidence().claims().contains(SEED_TYPES))
                check(!work.step(), "No intermediate seed claim");
            var prefix = work.latest();
            check(prefix.evidence().claims().equals(Set.of(SEED_TYPES)), prefix);
            var charged = b.searchWork();
            if (stop == Stop.TIMEOUT) clock.addAndGet(1_000_000);
            else if (stop != Stop.NONE) b.cancel();
            try {
                if (stop == Stop.CANCEL_DURING_HANDOFF)
                    work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                else check(work.step(), "Last transition");
                check(stop == Stop.NONE, "Ignored " + stop + " and returned " + work.latest().evidence().claims());
            } catch (CancellationException cancelled) {
                check(stop == Stop.CANCEL || stop == Stop.CANCEL_DURING_HANDOFF, cancelled);
            } catch (PlanningBudget.Exhausted timeout) {
                check(stop == Stop.TIMEOUT && timeout.limit() == PlanningBudget.Limit.TIMEOUT, timeout);
                check(work.limited(timeout) == prefix, "Time handoff lost proof");
            }
            check(b.searchWork() == charged && b.reservedBytes() == 0, "Account changed or still held");
            if (stop == Stop.NONE) check(work.latest().evidence().claims().equals(Set.of(SEED_TYPES, SEED_PARETO)), "No progress");
            else check(work.latest() == prefix, "New evidence after stop");
        }
        var replay = verifyAgainst(work.latest(), target, WORK, MEMORY);
        check(replay.anchored() && replay.execution() == VERIFIED && replay.evidence() == VERIFIED &&
                replay.checked().equals(work.latest().evidence().claims()), replay);
    }

    public static void main(String[] args) {
        if (args.length > 0) for (String arg : args) tryStop(Stop.valueOf(arg));
        else for (Stop stop : Stop.values()) tryStop(stop);
    }
}
