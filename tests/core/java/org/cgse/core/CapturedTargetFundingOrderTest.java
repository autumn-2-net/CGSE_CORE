// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Vary production, prefix and final reserves independently. A positive
 * conditional verdict applies only to the displayed invoice. */
public final class CapturedTargetFundingOrderTest {
    private static final long WORK = 100_000, MEMORY = 16L << 20;
    private static final int T = 0, R = 1, A = 2;
    private static final GraphRecipe<Integer> GROW = row("grow", T, Map.of(T, 2L));
    private static final GraphRecipe<Integer> READ = row("read", T, Map.of(T, 1L, A, 1L));
    private static final GraphRecipe<Integer> SPEND = row("spend", T, Map.of(A, 1L));
    private static final GraphRecipe<Integer> MAKE = row("make", R, Map.of(T, 1L));

    private static GraphRecipe<Integer> row(String id, int key, Map<Integer, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, 1)), outputs);
    }

    private static Pattern capture(GraphRecipe<Integer> r) {
        var s = r.slots().get(0);
        var c = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(s.key(), 1), null, false);
        var input = new CapturedRecipe.Input<>(1, List.of(c), CapturedRecipe.InputMode.INDIVISIBLE);
        var outputs = r.outputs().entrySet().stream()
                .map(e -> new CapturedRecipe.Amount<>(e.getKey(), e.getValue())).toList();
        return new Pattern(r.id(), r.binding(), List.of(input), outputs, true, true, List.of(-1));
    }

    private static void check(boolean pass, Object detail) {
        if (!pass) throw new AssertionError(detail);
    }

    private static void trial(GraphRecipe<Integer> op, boolean growth, boolean force, boolean preserve,
                              int reserved, long targetLoan, CountProof.Verdict expected) {
        var rules = new ArrayList<Pattern>();
        if (op != null) rules.add(capture(op));
        if (growth) rules.add(capture(GROW));
        var snapshot = new Snapshot(3, rules, true);
        var goals = new TreeMap<Integer, Long>();
        if (reserved > 0) goals.put(T, (long) reserved);
        if (op == READ || op == SPEND) goals.put(A, 1L);
        var req = new Request(T, 1, Map.of(R, 1L), Set.of(), goals, preserve, force);
        var target = new Target(snapshot, req, GraphMode.FULL);
        var initial = new TreeMap<Integer, BigInteger>();
        initial.put(T, valueOf(targetLoan));
        if (op == MAKE) initial.put(R, ONE);
        var step = op == null ? new Instruction(Kind.SEQUENCE, null, List.of(), 1) :
                new Instruction(Kind.BATCH, op.id(), List.of(), 1);
        var word = new Witness(op == null ? Map.of() : Map.of(op.id(), op), List.of(step), initial, goals);
        var cover = new CapturedCatalog.Coverage(0, List.of(), false);
        var extra = new Evidence(GraphMode.FULL, word, Map.of(T, valueOf(targetLoan)), Set.of(), List.of());
        var paid = new Certificate(snapshot, req, cover, null, extra);
        var replay = verifyAgainst(paid, target, WORK, MEMORY);
        check(replay.anchored() && replay.coverage() == VERIFIED && replay.execution() == INCOMPLETE &&
                replay.conditional() == expected && replay.evidence() == expected && replay.checked().isEmpty(),
                List.of(replay, paid));
        var unpaid = new Certificate(snapshot, req, cover, word);
        check(verifyAgainst(unpaid, target, WORK, MEMORY).execution() == INVALID, "Free delivery");
        if (expected != VERIFIED) return;
        // An accepted loan authorizes an original-stock question only.
        // Admission must fit the exact independent replay allowance even
        // with preservation enabled and a nonempty instruction trace.
        long lower = 0, upper = WORK;
        while (upper - lower > 1) {
            long mid = lower + (upper - lower) / 2;
            if (verifyAgainst(paid, target, mid, MEMORY).evidence() == VERIFIED) upper = mid;
            else lower = mid;
        }
        var input = admit(target, paid, new Guard(upper, MEMORY));
        check(!input.accounted(), "target loan activated seed optimization");
        try {
            admit(target, paid, new Guard(lower, MEMORY));
            throw new AssertionError("accepted unfinished replay");
        } catch (Limit expectedStop) {
            check(verifyAgainst(paid, target, upper, MEMORY).equals(replay), "changed evidence on limit");
        }
        var account = new PlanningBudget(0, WORK, MEMORY, () -> false, System::nanoTime);
        try (var task = new CapturedProofWork(target, paid, account, WORK, MEMORY)) {
            do {
                var version = task.latest();
                check(version.witness() == null && version.evidence().conditional().equals(word) &&
                        version.evidence().bill().equals(extra.bill()) &&
                        Set.of(ORIGINAL_INFEASIBLE).containsAll(version.evidence().claims()), version);
            } while (!task.step());
            var r = verifyAgainst(task.latest(), target, WORK, MEMORY);
            check(r.conditional() == VERIFIED && r.execution() == INCOMPLETE && r.evidence() == VERIFIED &&
                    r.checked().equals(Set.of(ORIGINAL_INFEASIBLE)), r);
        }
        check(account.reservedBytes() == 0, "Reservation leaked");
    }

    public static void main(String[] args) {
        for (boolean force : new boolean[]{false, true}) {
            var ordinary = force ? INVALID : VERIFIED;
            // No instructions, a zero-gain returned target and a net target debit.
            trial(null, false, force, false, 0, 1, ordinary);
            trial(READ, false, force, false, 0, 1, ordinary);
            trial(SPEND, false, force, false, 0, 2, ordinary);
            // R -> T pays for every delivered unit. The loan only funds the final reserve.
            trial(MAKE, false, force, true, 2, 2, VERIFIED);
            trial(MAKE, false, force, true, 2, 1, INVALID);
            trial(MAKE, false, force, true, 2, 3, INVALID);
            // A borrowed target may start a real productive cycle.
            trial(GROW, false, force, true, 1, 1, VERIFIED);
        }
        // Without a remaining key, T -> 2T cannot restart after delivery.
        trial(null, true, false, true, 0, 1, INCOMPLETE);
        trial(SPEND, true, false, true, 0, 2, INCOMPLETE);
        trial(SPEND, true, false, true, 1, 3, VERIFIED);
    }
}
