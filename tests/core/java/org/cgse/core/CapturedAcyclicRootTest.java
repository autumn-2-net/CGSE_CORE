// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import static java.math.BigInteger.ONE;

public final class CapturedAcyclicRootTest {
    public static void main(String[] args) {
        var unit = new CapturedRecipe.Amount<>(0, 1);
        var candidate = new CapturedRecipe.Candidate<>(unit, null, false);
        var pattern = new CapturedProof.Pattern("P", "P", List.of(new CapturedRecipe.Input<>(1, List.of(candidate))),
                List.of(new CapturedRecipe.Amount<>(0, 2)), false, true);
        var expected = new CapturedProof.Snapshot(1, List.of(pattern), true);
        var request = new CapturedProof.Request(0, 2, Map.of(0, 1L), Set.of(), Map.of(), false, false);
        var coverage = new CapturedCatalog.Coverage(1,
                List.of(new CapturedCatalog.DomainCoverage("P", ONE, ONE, List.of(), true)), true);
        var p = new GraphRecipe<>("P#0", "P", List.of(new GraphRecipe.Slot<>(0, 1, 0)), Map.of(0, 2L));
        var batch = new CapturedProof.Instruction(CapturedProof.Kind.BATCH, "P#0", List.of(), 1);
        var witness = new CapturedProof.Witness(Map.of("P#0", p), List.of(batch), Map.of(0, ONE), Map.of());
        for (var mode : List.of(GraphMode.FULL, GraphMode.ACYCLIC)) {
            var extra = new CapturedProof.Evidence(mode, null, Map.of(), Set.of(), List.of());
            var proof = new CapturedProof.Certificate(expected, request, coverage, witness, extra);
            var result = CapturedProof.verifyAgainst(proof, new CapturedProof.Target(expected, request, mode), 100000, 1L << 20);
            // Physical A -> 2 A is a valid FULL witness. No strict ACYCLIC order admits A < A.
            if ((mode == GraphMode.FULL) != (result.anchored() && result.execution() == CountProof.Verdict.VERIFIED))
                throw new AssertionError(mode + " " + result);
        }
    }
}
