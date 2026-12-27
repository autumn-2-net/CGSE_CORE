// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/** The spent intermediate may depend on an absent reusable tool. The
 * supplier graph, including unbound choices, decides whether it can feed
 * back into its own startup. Coverage lists only the actual delivery. */
public final class CapturedFeedbackReplayTest {
    private static final int T = 0, A = 1, K = 2, L = 3, X = 4, B = 5;
    private static final long WORK = 1_000_000, MEMORY = 2L << 20;

    private static Input<Integer> port(boolean read, int... choices) {
        return new Input<>(1, Arrays.stream(choices).mapToObj(k ->
                new Candidate<>(new Amount<>(k, 1), read ? k : null, false)).toList(), InputMode.MIXED);
    }

    private static Pattern row(String id, List<Input<Integer>> in, int key, long n) {
        return new Pattern(id, id, in, List.of(new Amount<>(key, n)), true, true);
    }

    private static Certificate model(boolean spare, List<Pattern> upstream) {
        var rules = new ArrayList<>(upstream);
        rules.add(row("make", List.of(port(false, A)), T, 1));
        var stock = Map.of(A, spare ? 2L : 1L, L, 1L);
        var request = new Request(T, 1, stock, Set.of(), Map.of(), true, true);
        var id = "make#0";
        var debit = new GraphRecipe.Slot<>(A, 1L, 0);
        var recipe = new GraphRecipe<>(id, "make", List.of(debit), Map.of(T, 1L));
        var word = new Witness(Map.of(id, recipe), List.of(new Instruction(Kind.BATCH, id, List.of(), 1)),
                Map.of(A, BigInteger.ONE), Map.of());
        var binding = new CapturedCatalog.DomainCoverage("make", BigInteger.ONE, BigInteger.ONE, List.of(), true);
        return new Certificate(new Snapshot(6, rules, true), request, new CapturedCatalog.Coverage(
                1, List.of(binding), false), word);
    }

    private static Target anchor(Certificate proof) {
        return new Target(proof.snapshot(), proof.request(), GraphMode.FULL);
    }

    private static void check(Certificate proof, boolean safe) {
        var outcome = verifyAgainst(proof, anchor(proof), WORK, MEMORY);
        if (!outcome.anchored() || outcome.coverage() != VERIFIED ||
                outcome.execution() != (safe ? VERIFIED : INCOMPLETE)) throw new AssertionError(outcome);
    }

    public static void main(String[] args) {
        var renew = row("return", List.of(port(false, A), port(true, K, L)), A, 2);
        check(model(true, List.of(renew)), true);
        check(model(false, List.of(renew)), false);

        // K is returned unchanged and cannot be made from A. Its absence
        // blocks an ordinary supplier, not a production cycle for A.
        var stalled = row("stalled", List.of(port(true, K)), A, 1);
        var shadow = row("read", List.of(port(false, A), port(true, K)), B, 1);
        var safe = model(false, List.of(stalled, shadow));
        check(safe, true);

        // A second rule can open K, but only through a path from the lost
        // stock. The A debit is hidden behind a choice in an unbound rule.
        var gain = row("key", List.of(port(false, B)), K, 1);
        var locked = row("hidden", List.of(port(false, X, A), port(true, K)), B, 1);
        var cycle = model(false, List.of(stalled, gain, locked));
        check(cycle, false);
        if (verifyAgainst(safe, anchor(cycle), WORK, MEMORY).coverage() != INVALID)
            throw new AssertionError("omitted producer was accepted");

        // A return that changes identity can also close that path.
        var change = new Input<>(1, List.of(new Candidate<>(new Amount<>(A, 1), K, false)));
        check(model(false, List.of(stalled, row("convert", List.of(change), B, 1))), false);
    }
}
