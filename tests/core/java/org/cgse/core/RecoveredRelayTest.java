// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static org.cgse.core.CapturedRecipe.*;

/** Compare the paid state bill with the live capture before spending optional source visits. */
public final class RecoveredRelayTest {
    enum At { RETRY, PAID, LABELS, STARTUP, COMPLETE }

    private record Wear() implements StateFamily<String> {
        public String id() { return "finite-tool"; }
        public boolean accepts(String k) { return k.startsWith("tool:"); }
        public long capacity(String k) { return accepts(k) ? Long.parseLong(k.substring(5)) : 0; }
        public String nominalAfterOne(String k) { return capacity(k) <= 1 ? null : "tool:" + (capacity(k) - 1); }
    }

    static Object field(Object o, String key) throws Exception {
        if (o == null) return null;
        var f = o.getClass().getDeclaredField(key);
        f.setAccessible(true);
        return f.get(o);
    }

    static Input<String> item(String key, long amount) {
        return new Input<>(amount, List.of(new Candidate<>(new Amount<>(key, 1), null, false)));
    }
    static CapturedCatalog.Entry<String> entry(String id, List<Input<String>> ports, String output) {
        return new CapturedCatalog.Entry<>(id, id,
                new CapturedRecipe<>(ports, List.of(new Amount<>(output, 1)), false, false));
    }

    static void require(boolean b, String text) { if (!b) throw new AssertionError(text); }
    static void replay(GraphPlan<String> p, Map<String,Long> stock) {
        require(p != null && !p.feasible() && p.target().equals("book") && p.amount() == 1, "invalid order");
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
        var summary = SequenceSummary.of(p.steps(), p.recipes());
        require(summary.delta("book").equals(BigInteger.ONE), "not a manufactured book");
        var gaps = new HashMap<String,BigInteger>();
        p.initialExact().forEach((k,n) -> {
            var d = n.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
            if (d.signum() > 0) gaps.put(k, d);
        });
        require(gaps.equals(p.missingExact()), "bill belongs to the retry inventory");
    }
    static String desc(GraphPlan<String> p) {
        return p == null ? "none" : p.result() + " keys=" + p.missingExact().size() + " tool=" + p.missing().get("tool:3");
    }

    @SuppressWarnings("unchecked")
    static void run(At at, boolean next, boolean split, boolean request) throws Exception {
        boolean preserve = at == At.STARTUP;
        var tool = new Input<>(1, List.of(new Candidate<>(new Amount<>("tool:3", 1), "tool:2",
                false, false, new Wear())), InputMode.INDIVISIBLE);
        var ring = entry("ring", List.of(item("raw", 2), tool), "ring");
        var ports = new ArrayList<Input<String>>();
        ports.add(item("ring", 3));
        ports.add(item("other", 4));
        var expected = new LinkedHashMap<String,Long>();
        expected.put("raw", 2L); expected.put("other", 1L);
        for (int i = 0; i < 68; i++) {
            ports.add(item("raw" + i, 1));
            expected.put("raw" + i, 1L);
        }
        var stock = new LinkedHashMap<String,Long>();
        stock.put("raw", 4L); stock.put("other", 3L); stock.put("tool:3", 1L);
        if (split) {
            stock.put("spare", 1L);
            ports.add(new Input<>(1, List.of(new Candidate<>(new Amount<>("spare", 1), null, false),
                    new Candidate<>(new Amount<>("unused", 1), null, false)), InputMode.INDIVISIBLE));
        }
        var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime, next);
        var catalog = new CapturedCatalog<>(List.of(ring, entry("bundle", ports, "book")));
        RequestPlanningWork<String> q = request ? new RequestPlanningWork<>(null, catalog, "book", 1, stock,
                Set.of(), null, preserve, false, "DEFAULT", CatalystPolicy.STOCK, false, false, b, () -> false,
                ignored -> { throw new AssertionError("unexpected fallback"); }) : null;
        CapturedCatalog<String>.Work w = request ? null : catalog.begin("book", 1, stock, preserve, true, b).conditionalPreviews(true);
        String label = at + " next=" + next + " split=" + split + " request=" + request;
        try {
            for (int i = 0; i < 200_000; i++) {
                boolean done = request ? q.advance(null) : w.step();
                if (request && w == null) {
                    var adapter = field(q, "current");
                    if (adapter != null) for (var f : adapter.getClass().getDeclaredFields()) {
                        if (!CapturedCatalog.Work.class.isAssignableFrom(f.getType())) continue;
                        f.setAccessible(true);
                        w = (CapturedCatalog<String>.Work) f.get(adapter);
                    }
                }
                if (done) {
                    require(at == At.COMPLETE, "edge not reached " + label);
                    var p = request ? q.result() : w.result().plan();
                    replay(p, stock);
                    require(p.conditionalPreview() && p.missing().equals(expected), "unexpected control " + desc(p));
                    System.out.println(label + " complete " + desc(p));
                    return;
                }
                var retry = (CapturedRefillRecovery<String>) field(w, "refillRecovery");
                if (retry == null || at == At.COMPLETE) continue;
                var old = (GraphPlan<String>) field(w, "refillCandidate");
                var paid = retry.result();
                if (at == At.RETRY && paid != null) continue;
                if (at != At.RETRY && paid == null) continue;
                if (at == At.LABELS && ((Map<?,?>) field(field(retry, "sources"), "labels")).isEmpty()) continue;
                if (split && next) require(field(w, "symbolic") != null, "not symbolic");
                replay(old, stock);
                if (paid != null) {
                    replay(paid, stock);
                    require(paid.missing().equals(expected), "unexpected normalized bill " + desc(paid));
                }
                var snap = request ? q.latest() : w.latest();
                var live = snap.plan();
                if (live != null) replay(live, stock);
                long before = b.nodes(), visits = b.refillDiagnosticWork();
                var stop = new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT);
                GraphPlan<String> terminal = null;
                try { terminal = request ? q.limited(stop) : w.limited(stop).plan(); }
                catch (PlanningBudget.Exhausted ex) { if (!preserve || ex.limit() != stop.limit()) throw ex; }
                System.out.println(label + " old=" + desc(old) + " paid=" + desc(paid) +
                        " live=" + desc(live) + " terminal=" + desc(terminal) + " revision=" + snap.revision());
                require(b.nodes() == before && visits == b.refillDiagnosticWork(), "late validation or labeling");
                require(!snap.originalInfeasible(), "restricted proof");
                if (preserve) {
                    require(live == null && !PlanRetention.usable(terminal), "unpaid startup guard");
                    return;
                }
                replay(terminal, stock);
                var due = paid == null ? old : paid;
                require(terminal.conditionalPreview() && PlanRetention.sameWitness(terminal, due), "terminal differs from paid word");
                require(live != null && live.conditionalPreview() && PlanRetention.sameWitness(live, due),
                        "latest lagged a payable word already available to limited()");
                return;
            }
            throw new AssertionError("nontermination " + label);
        } finally {
            if (request) q.close(); else w.close();
            require(b.reservedBytes() == 0, "retained bytes " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        for (String config : List.of(
                "PAID true false false",
                "LABELS true false true",
                "STARTUP true false false",
                "COMPLETE true false false",
                "PAID false false false",
                "RETRY true true false",
                "PAID true true false",
                "COMPLETE true true false")) {
            attempt(config.split(" "));
        }
    }

    private static void attempt(String[] args) throws Exception {
        run(At.valueOf(args[0]), Boolean.parseBoolean(args[1]), Boolean.parseBoolean(args[2]), Boolean.parseBoolean(args[3]));
    }
}
