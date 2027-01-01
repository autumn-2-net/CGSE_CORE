// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;
import static org.cgse.core.CapturedRecipe.*;

/** Real forward witness outside the canonical first window. */
public final class ForwardEventTest {
    enum At { VERIFIED, ROW, END }
    static void check(boolean b, String message) { if (!b) throw new AssertionError(message); }
    static Candidate<String> item(String key) {
        return new Candidate<>(new Amount<>(key, 1), null, false);
    }
    static CapturedCatalog.Entry<String> row(String id, List<Candidate<String>> inputs, String output) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(
                List.of(new Input<>(1, inputs, InputMode.INDIVISIBLE)), List.of(new Amount<>(output, 1)), false, false));
    }
    static void replay(GraphPlan<String> p, Map<String,Long> stock) {
        check(p.status().executable() && p.amount() == 1 && p.target().equals("T") && p.missingExact().isEmpty(), "wrong order");
        check(p.initial().equals(stock), "wrong initial balance " + p.initial());
        check(BigInteger.ONE.equals(p.patternTimesExact().get("P#" + CapturedRecipe.MAX_VARIANTS)), "wrong ordinal");
        PlanVerifier.verifyRuntimeInventory(p);
    }
    private static void run(String[] args) throws Exception {
        At at = At.valueOf(args[0]);
        boolean upstream = Boolean.parseBoolean(args[1]), preserve = Boolean.parseBoolean(args[2]);
        var choices = new ArrayList<Candidate<String>>();
        for (int i = 0; i < CapturedRecipe.MAX_VARIANTS; i++) choices.add(item("missing:" + i));
        choices.add(item("last"));
        var p = row("P", choices, "T");
        var stock = Map.of(upstream ? "raw" : "last", 1L);
        var catalog = new CapturedCatalog<>(upstream ? List.of(p, row("supply", List.of(item("raw")), "last")) : List.of(p));
        var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        String name = at + " upstream=" + upstream + " preserve=" + preserve;
        try (var w = catalog.begin("T", 1, stock, preserve, false, b).conditionalPreviews(false)) {
            PlanningSnapshot<String> first = null;
            for (int i = 0; i < 200_000; i++) {
                boolean done = w.step();
                if (done && at != At.END) throw new AssertionError("missed forward transfer " + name);
                if (at == At.END && !done) continue;
                var snapshot = w.latest();
                var live = snapshot.plan();
                if (!done && live == null) continue;
                boolean observed = first != null;
                if (!observed) first = snapshot;
                if (at == At.ROW && !observed) continue;
                if (live != null) replay(live, stock);
                long before = b.nodes();
                var result = done ? w.result() : w.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                check(before == b.nodes(), "post-cut work");
                System.out.println(name + " visible=" + (live == null ? "-" : live.status()) +
                        " terminal=" + result.plan().status() + " revision=" + snapshot.revision());
                check(!snapshot.status().originalInfeasible(), "restricted negative");
                replay(result.plan(), stock);
                var cert = CapturedProof.verifyAgainst(snapshot.receipt().certificate(1_000_000, 16L << 20),
                        w.proofTarget(1_000_000, 16L << 20), 1_000_000, 16L << 20);
                check(cert.anchored() && cert.coverage() == CountProof.Verdict.VERIFIED && cert.execution() == CountProof.Verdict.VERIFIED,
                        "binding proof failed");
                check(live != null && PlanRetention.sameWitness(live, result.plan()), "paid forward word hidden by coverage recording");
                replay(live, stock);
                return;
            }
            throw new AssertionError("stalled " + name);
        } finally {
            check(b.reservedBytes() == 0, "residual " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) { run(args); return; }
        for (var sample : List.of(
                "VERIFIED false false",
                "ROW false false",
                "VERIFIED true false",
                "ROW true false",
                "VERIFIED false true",
                "END true false",
                "END false true")) run(sample.split(" "));
    }
}
