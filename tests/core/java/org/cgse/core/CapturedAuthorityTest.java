// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.math.BigInteger.ONE;

/** Standalone finite certificate replay, no planner. T=0, A=1.
 * Registered patterns make(A)->T and grow(A)->2A, in that order. */
public final class CapturedAuthorityTest {
    static CapturedProof.Pattern pattern(String id, int out, long n) {
        var a = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(1, 1), null, false);
        return new CapturedProof.Pattern(id, id, List.of(new CapturedRecipe.Input<>(1, List.of(a))),
                List.of(new CapturedRecipe.Amount<>(out, n)), true, true);
    }
    static CapturedProof.Certificate certificate(String mode) {
        var patterns = List.of(pattern("make", 0, 1), pattern("grow", 1, 2));
        var snapshot = new CapturedProof.Snapshot(2, patterns, true);
        var coverage = new CapturedCatalog.Coverage(1, patterns.stream().map(p ->
                new CapturedCatalog.DomainCoverage(p.id(), ONE, ONE, List.of(), true)).toList(), true);
        var emitted = mode.startsWith("emit");
        var hold = mode.startsWith("hold");
        var explicit = mode.equals("required");
        var direct = mode.equals("emit-direct");
        var attached = mode.equals("emit-paid");
        var request = new CapturedProof.Request(0, 1, Map.of(1, 1L), emitted ? Set.of(0) : Set.of(),
                explicit ? Map.of(1, 1L) : Map.of(), hold, !direct);
        CapturedProof.Witness witness;
        if (emitted && !attached) {
            witness = new CapturedProof.Witness(Map.of(), List.of(
                    new CapturedProof.Instruction(CapturedProof.Kind.SEQUENCE, null, List.of(), 1)),
                    Map.of(0, ONE), Map.of());
        } else {
            var slots = List.of(new GraphRecipe.Slot<>(1, 1, 0, false, false));
            var make = new GraphRecipe<>("make#0", "make", slots, Map.of(0, 1L));
            var grow = new GraphRecipe<>("grow#0", "grow", slots, Map.of(1, 2L));
            var action = new CapturedProof.Instruction(CapturedProof.Kind.BATCH, "make#0", List.of(), 1);
            if (mode.equals("hold-paid")) {
                witness = new CapturedProof.Witness(Map.of("make#0", make, "grow#0", grow), List.of(
                        new CapturedProof.Instruction(CapturedProof.Kind.BATCH, "grow#0", List.of(), 1),
                        action, new CapturedProof.Instruction(CapturedProof.Kind.SEQUENCE, null, List.of(0, 1), 1)),
                        Map.of(1, ONE), Map.of(1, 1L));
            } else witness = new CapturedProof.Witness(Map.of("make#0", make), List.of(action), Map.of(1, ONE), Map.of());
        }
        return new CapturedProof.Certificate(snapshot, request, coverage, witness);
    }
    public static void main(String[] args) {
        int bad = 0;
        for (var mode : args.length == 0 ? "emit emit-direct emit-paid hold hold-paid spend required".split(" ") : args) {
            var checked = CapturedProof.verify(certificate(mode), 1_000_000, 8L << 20);
            boolean ok = switch(mode) {
                case "emit", "hold", "required" -> false;
                default -> true;
            };
            if (checked.coverage() != CountProof.Verdict.VERIFIED || !checked.witnessPresent() ||
                    (checked.execution() == CountProof.Verdict.VERIFIED) != ok) bad++;
        }
        if (bad != 0) throw new AssertionError("wrong independent verdict(s): " + bad);
    }
}
