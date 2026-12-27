// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Removing coverage rows cannot make a lost startup seed renewable. */
public final class CapturedSparseStartupTest {
    private static final long WORK = 5_000_000, MEMORY = 64L << 20;
    private static final int A = 0, T = 1, D = 2;
    private static Input<Integer> item(int k) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(k, 1), null, false)));
    }

    private static void run(boolean sparse, boolean reserve, boolean replenish, boolean preserve) {
        var rows = replenish ? List.of(item(A), item(D)) : List.of(item(A));
        var p = new Pattern("P", "P", rows, List.of(new Amount<>(T, 1)), false, true);
        var g = new Pattern("G", "G", List.of(item(A)), List.of(new Amount<>(A, 2)), false, true);
        var snapshot = new Snapshot(3, List.of(p, g), true);
        var request = new Request(T, 1, Map.of(A, reserve ? 2L : 1L), Set.of(), Map.of(), preserve, true);
        var target = new Target(snapshot, request, GraphMode.FULL);
        var receipt = new CapturedCatalog.DomainCoverage("P", sparse ? ZERO : ONE, ONE,
                sparse ? List.of(ZERO) : List.of(), true);
        var grow = new CapturedCatalog.DomainCoverage("G", ONE, ONE, List.of(), true);
        var coverage = new CapturedCatalog.Coverage(1, sparse ? List.of(receipt) : List.of(receipt, grow), !sparse);
        var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
        slots.add(new GraphRecipe.Slot<>(A, 1, 0));
        if (replenish) slots.add(new GraphRecipe.Slot<>(D, 1, 1));
        var recipe = new GraphRecipe<>("P#0", "P", slots, Map.of(T, 1L));
        var initial = replenish ? Map.of(A, ONE, D, ONE) : Map.of(A, ONE);
        var word = new Witness(Map.of(recipe.id(), recipe), List.of(new Instruction(Kind.BATCH,
                recipe.id(), List.of(), 1)), initial, Map.of());
        var ext = new Evidence(GraphMode.FULL, replenish ? word : null, replenish ? Map.of(D, ONE) : Map.of(),
                Set.of(), List.of());
        var archive = new Certificate(snapshot, request, coverage, replenish ? null : word, ext);
        var result = CapturedProof.verifyAgainst(archive, target, WORK, MEMORY);
        var execution = replenish ? result.conditional() : result.execution();
        // G needs one A to grow. After P only a pre-existing second A can start G.
        boolean payable = !preserve || reserve;
        if (!result.anchored() || result.coverage() != VERIFIED || (execution == VERIFIED) != payable ||
                payable && result.evidence() != VERIFIED || !payable && result.evidence() == VERIFIED)
            throw new AssertionError("sparse=" + sparse + " reserve=" + reserve + " replenish=" + replenish +
                    " preserve=" + preserve + " " + result);
        if (!replenish) {
            var legacy = new Certificate(snapshot, request, coverage, word);
            var original = CapturedProof.verifyAgainst(legacy, target, WORK, MEMORY);
            if (!original.anchored() || original.coverage() != VERIFIED || (original.execution() == VERIFIED) != payable)
                throw new AssertionError("legacy startup " + original);
        }
    }

    public static void main(String[] args) {
        for (boolean sparse : List.of(false, true))
            for (boolean preserve : List.of(false, true))
                for (boolean reserve : List.of(true, false))
                    for (boolean replenish : List.of(false, true)) run(sparse, reserve, replenish, preserve);
    }
}
