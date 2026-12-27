// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.ONE;

/** An unbounded emitter can finance the first batch, not a gratuitous turnover.
 * The same count word can have a higher gain per output when a charged
 * configuration input is paid once per push. Compare to two fixed controls. */
public final class EmitterChargeTest {
    private static void check(String mode) {
        boolean reused = mode.equals("reusable");
        boolean charged = mode.equals("charged");
        boolean config = charged || reused;
        long runs = mode.equals("single") ? 1L : 3L;
        long units = runs * 3;
        var slot = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(0, 2), null, config, reused);
        var row = new CapturedProof.Pattern("grow", "root", List.of(new CapturedRecipe.Input<>(1, List.of(slot))),
                List.of(new CapturedRecipe.Amount<>(0, 3)), true, true);
        var snapshot = new CapturedProof.Snapshot(1, List.of(row), true);
        var coverage = new CapturedCatalog.Coverage(1, List.of(
                new CapturedCatalog.DomainCoverage(row.id(), ONE, ONE, List.of(), true)), true);
        var request = new CapturedProof.Request(0, units, Map.of(), Set.of(0), Map.of(), false, true);
        var binding = new GraphRecipe<>("grow#0", "root", List.of(new GraphRecipe.Slot<>(0,2,0,config,reused)),
                Map.of(0, reused ? 5L:3L));
        var program = List.of(new CapturedProof.Instruction(CapturedProof.Kind.BATCH, "grow#0", List.of(), runs));
        var initial = Map.of(0,BigInteger.valueOf(reused ? 2L:2L * runs));
        var witness = new CapturedProof.Witness(Map.of(binding.id(),binding),program,initial,Map.of());
        var cert = new CapturedProof.Certificate(snapshot, request, coverage, witness);
        var answer = CapturedProof.verify(cert, 1_000_000, 8L<<20);
        long gross = binding.dispatchOutputs(2L).get(0);
        long paid = binding.dispatchInputs(2L).getOrDefault(0,0L);
        long gain = runs * (binding.dispatchOutputs(1L).get(0) - binding.dispatchInputs(1L).getOrDefault(0,0L));
        // A funded two-run subword can preserve the original gain using
        // fewer manufactured outputs in the charged case only.
        boolean removable = gross < units && paid <= initial.get(0).longValueExact() && gross-paid >= gain;
        if (charged!=removable) throw new AssertionError("oracle");
        if (answer.coverage()!=CountProof.Verdict.VERIFIED || !answer.witnessPresent() ||
                (answer.execution()==CountProof.Verdict.VERIFIED)==removable) throw new AssertionError(mode+" "+answer);
    }
    public static void main(String[] args) {
        for (var mode : args.length==0 ? "single ordinary reusable charged".split(" ") : args) check(mode);
    }
}
