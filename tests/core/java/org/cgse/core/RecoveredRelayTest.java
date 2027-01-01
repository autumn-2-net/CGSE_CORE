// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static org.cgse.core.CapturedRecipe.*;

/** Compare the paid state bill with the live capture before spending optional source visits. */
public final class RecoveredRelayTest {
    enum At { RETRY, PAID, LABELS, STARTUP, SECOND, COMPLETE }
    enum Slot { FIXED, STOCKED, EMPTY }

    private record Wear() implements StateFamily<String> {
        public String id() { return "finite-tool"; }
        public boolean accepts(String k) { return k.startsWith("tool:"); }
        public long capacity(String k) { return accepts(k) ? Long.parseLong(k.substring(5)) : 0; }
        public String nominalAfterOne(String k) { return capacity(k) <= 1 ? null : "tool:" + (capacity(k) - 1); }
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
        require(p != null && !p.status().executable() && p.target().equals("book") && p.amount() == 1, "invalid order");
        PlanVerifier.verify(p.fundedForVerification());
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
        return p == null ? "none" : p.status() + " keys=" + p.missingExact().size() + " tool=" + p.missing().get("tool:3");
    }

    private static boolean covers(GraphPlan<String> plan, Set<Map<String, Long>> bills) {
        if (plan == null) return false;
        var seen = new HashSet<Map<String, Long>>();
        seen.add(plan.missing());
        for (var option : plan.alternatives()) seen.add(option.missing());
        return seen.containsAll(bills);
    }

    static int run(At at, Slot slot, boolean request, boolean preserve, boolean memory, int cut) {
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
        var bills = new HashSet<Map<String, Long>>();
        if (slot == Slot.EMPTY) {
            for (var key : List.of("spare", "unused")) {
                var bill = new HashMap<>(expected);
                bill.put(key, 1L);
                bills.add(bill);
            }
        } else bills.add(expected);
        if (slot != Slot.FIXED) {
            if (slot == Slot.STOCKED) stock.put("spare", 1L);
            ports.add(new Input<>(1, List.of(new Candidate<>(new Amount<>("spare", 1), null, false),
                    new Candidate<>(new Amount<>("unused", 1), null, false)), InputMode.INDIVISIBLE));
        }
        var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        b.enableMetrics();
        var catalog = new CapturedCatalog<>(List.of(ring, entry("bundle", ports, "book")));
        RequestPlanningWork<String> q = request ? new RequestPlanningWork<>(null, catalog, "book", 1, stock,
                Set.of(), null, preserve, false, "DEFAULT", CatalystPolicy.STOCK, false, false, b, () -> false,
                ignored -> { throw new AssertionError("unexpected fallback"); }) : null;
        CapturedCatalog<String>.Work w = request ? null : catalog.begin("book", 1, stock, preserve, true, b).conditionalPreviews(true);
        String label = at + " slot=" + slot + " request=" + request;
        try {
            int first = -1;
            long rev = -1, paidAt = -1;
            for (int i = 1; ; i++) {
                boolean done = request ? q.advance(null) : w.step();
                var snap = request ? q.latest() : w.latest();
                var live = snap.plan();
                require(!snap.status().originalInfeasible(), "restricted stock proof");
                if (live != null && rev != snap.revision()) {
                    rev = snap.revision();
                    if (first < 0) first = i;
                    replay(live, stock);
                    for (var option : live.alternatives()) replay(option, stock);
                    if (bills.contains(live.missing())) {
                        if (paidAt < 0) paidAt = b.refillDiagnosticWork();
                    } else {
                        require(paidAt < 0, "retry displaced the paid tool chain " + label + " " + desc(live));
                    }
                }
                if (done) {
                    require(at == At.COMPLETE, "unreached interruption " + label);
                    var p = request ? q.result() : w.result().plan();
                    replay(p, stock);
                    require(p.status().conditionalPreview() && bills.contains(p.missing()) && covers(p, bills) && first > 1,
                            "unexpected control " + desc(p));
                    return first;
                }
                boolean stop = switch (at) {
                    case RETRY -> live != null && live.missing().getOrDefault("tool:3", 0L) == 2;
                    case PAID -> paidAt >= 0;
                    case LABELS -> paidAt >= 0 && b.refillDiagnosticWork() > paidAt;
                    case SECOND -> covers(live, bills);
                    case STARTUP -> i == cut;
                    case COMPLETE -> false;
                };
                if (!stop) continue;
                var limit = TerminalBillHandoffTest.exhaust(b, memory);
                long before = b.nodes(), visits = b.refillDiagnosticWork();
                GraphPlan<String> terminal = null;
                try { terminal = request ? q.limited(limit) : w.limited(limit).plan(); }
                catch (PlanningBudget.Exhausted ex) { if (!preserve || ex.limit() != limit.limit()) throw ex; }
                require(b.nodes() == before && visits == b.refillDiagnosticWork(), "late validation or labeling");
                if (at == At.STARTUP) {
                    require(live == null && !PlanRetention.usable(terminal), "unpaid startup guard");
                } else {
                    replay(terminal, stock);
                    for (var option : terminal.alternatives()) replay(option, stock);
                    if (at == At.SECOND) require(covers(terminal, bills), "Lost an incomparable paid retry");
                    require(live.status().conditionalPreview() && terminal.status().conditionalPreview() &&
                            PlanRetention.sameWitness(live, terminal), "terminal differs from live receipt " + label);
                    if (at == At.LABELS) {
                        var archive = terminal;
                        long marked = archive.missing().keySet().stream().filter(key ->
                                archive.missingBoundary(key).source() != GraphPlan.MissingSource.UNASSESSED).count();
                        require(marked > 0 && marked < expected.size(), "lost the partial annotations " + marked);
                    }
                }
                return first;
            }
        } finally {
            if (request) q.close(); else w.close();
            require(b.reservedBytes() == 0, "retained bytes " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        int guarded = run(At.COMPLETE, Slot.FIXED, false, true, false, 0);
        for (boolean memory : List.of(false, true)) {
            // Repeat exactly the prefix before the first approved startup receipt.
            run(At.STARTUP, Slot.FIXED, false, true, memory, guarded - 1);
            run(At.RETRY, Slot.STOCKED, false, false, memory, 0);
            run(At.LABELS, Slot.FIXED, true, false, memory, 0);
            for (var slot : Slot.values()) run(At.PAID, slot, false, false, memory, 0);
            run(At.SECOND, Slot.EMPTY, true, false, memory, 0);
        }
        for (var slot : Slot.values()) for (boolean request : List.of(false, true))
            run(At.COMPLETE, slot, request, false, false, 0);
    }
}
