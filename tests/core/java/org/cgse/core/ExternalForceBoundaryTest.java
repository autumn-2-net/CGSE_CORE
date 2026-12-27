// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A forced root with registered producers cannot be satisfied by emitting its target.
 * Cases with no way to increase T may simply return no published word. */
public final class ExternalForceBoundaryTest {
    static GraphRecipe<String> row(String id, String inputs, String outputs) {
        var out = new LinkedHashMap<String,Long>();
        for (var k : outputs.split("")) out.merge(k, 1L, Long::sum);
        return new GraphRecipe<>(id, id, Arrays.stream(inputs.split("")).map(k -> new GraphRecipe.Slot<>(k, 1L)).toList(), out);
    }
    static void inspect(String label, GraphPlan<String> p, boolean force) {
        if (!(p.feasible() || !p.missingExact().isEmpty())) return;
        var net = java.math.BigInteger.ZERO;
        for (var e : p.patternTimes().entrySet()) {
            var r = p.recipes().get(e.getKey());
            long delta = r.outputs().getOrDefault("T", 0L) - r.inputs().getOrDefault("T", 0L);
            net = net.add(java.math.BigInteger.valueOf(delta).multiply(java.math.BigInteger.valueOf(e.getValue())));
        }
        if (force && net.signum() <= 0) {
            throw new AssertionError(label + " " + p.result() + " missing=" + p.missingExact() +
                    " initial=" + p.initialExact() + " steps=" + p.patternTimes() + " net=" + net);
        }
        for (var q : p.alternatives()) inspect(label + " alt", q, force);
    }
    static void run(String branch, boolean force, boolean next, boolean seed) {
        var c = new GraphCompiler<>(switch(branch) {
            case "loop" -> List.of(row("m", "T", "T"));
            case "co" -> List.of(row("m", "T", "TZ"));
            case "forward" -> List.of(row("m", "A", "T"), row("u", "T", "A"));
            case "raw" -> List.of(row("m", "R", "T"));
            case "paid" -> List.of(row("m", "R", "T"));
            case "grow" -> List.of(row("m", "TR", "TT"));
            case "foreign" -> List.of(row("m", "T", "TZ"), row("u", "R", "T"));
            case "scc" -> List.of(row("m", "A", "BT"), row("u", "B", "A"));
            default -> throw new AssertionError(branch);
        });
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L<<20, ()->false, System::nanoTime, next);
        var w = new GraphPlanningWork<>(c, "T", 2, branch.equals("paid") ? Map.of("R", 2L) : Map.of(),
                Set.of("T"), seed ? Map.of("S", 1L) : Map.of(), false, force, b);
        String label = branch+" force="+force+" next="+next+" seed="+seed;
        try {
            while (!w.step()) {}
            var p = w.result();
            if (branch.equals("paid") && !seed && !p.feasible()) throw new AssertionError(label + " paid");
            if (!force && !seed && !p.feasible()) throw new AssertionError(label + " direct");
            if (p.feasible() || !p.missingExact().isEmpty()) {
                PlanVerifier.verify(p.feasible() ? p : p.fundedForVerification());
                if (force) {
                    long made = 0;
                    for (var e : p.patternTimes().entrySet())
                        made += p.recipes().get(e.getKey()).executionOutputs().getOrDefault("T", 0L) * e.getValue();
                    if (made < p.amount()) throw new AssertionError(label + " gross");
                }
            }
            inspect(label, p, force);
        } finally {
            w.close();
            if (b.reservedBytes() != 0) throw new AssertionError(label + " leak");
        }
    }
    public static void main(String[] args) {
        for (var branch : args.length == 0 ? "loop co forward foreign scc raw grow paid".split(" ") : args)
            for (boolean force : new boolean[]{true, false})
                for (boolean next : new boolean[]{true,false})
                    for (boolean seed : new boolean[]{true,false}) run(branch, force, next, seed);
    }
}
