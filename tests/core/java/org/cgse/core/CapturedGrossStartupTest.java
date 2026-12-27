// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/** The forced-production ratio can be sharp while delivery consumes the final starter. */
public final class CapturedGrossStartupTest {
    private static final long WORK = 1_000_000, MEMORY = 16L << 20;
    private static final int A = 0;

    public static void main(String[] args) {
        var row = new Input<>(1, List.of(new Candidate<>(new Amount<>(A, 1), null, false)));
        var pattern = new Pattern("G", "G", List.of(row), List.of(new Amount<>(A, 2)), false, true);
        var snapshot = new Snapshot(1, List.of(pattern), true);
        var recipe = new GraphRecipe<>("G#0", "G", List.of(new GraphRecipe.Slot<>(A, 1, 0)), Map.of(A, 2L));
        var execution = new Witness(Map.of(recipe.id(), recipe),
                List.of(new Instruction(Kind.BATCH, recipe.id(), List.of(), 1)), Map.of(A, ONE), Map.of());
        var evidence = new Evidence(GraphMode.FULL, null, Map.of(), Set.of(), List.of());
        var domain = new CapturedCatalog.DomainCoverage("G", ONE, ONE, List.of(), true);
        for (long count : new long[] {2, 1}) {
            for (boolean preserve : List.of(false, true)) {
                var request = new Request(A, 2, Map.of(A, count), Set.of(), Map.of(), preserve, true);
                var order = new Target(snapshot, request, GraphMode.FULL);
                for (boolean complete : List.of(true, false)) {
                    // Flip a single coverage bit. The disclosed ordinals and the trusted request are unchanged.
                    var coverage = new CapturedCatalog.Coverage(1, List.of(domain), complete);
                    var receipt = new Certificate(snapshot, request, coverage, execution, evidence);
                    var replay = CapturedProof.verifyAgainst(receipt, order, WORK, MEMORY);
                    // A -> 2A gains exactly one per two outputs. Delivering both
                    // leaves count - 1 A in the network. Restart needs at least one.
                    if (!replay.anchored() || replay.coverage() != VERIFIED ||
                            (replay.execution() == VERIFIED) != (!preserve || count >= 2))
                        throw new AssertionError("stock=" + count + " preserve=" + preserve +
                                " complete=" + complete + " " + replay);
                }
            }
        }
    }
}
