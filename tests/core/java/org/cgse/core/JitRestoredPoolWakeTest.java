// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A pipeline need not drain its product queue between a reload and the last batch. */
public final class JitRestoredPoolWakeTest {
    private static final class Notices implements OutputObligations.ReturnObserver<String> {
        int definite, tentative;
        Object token;
        long last, returned;

        @Override public void returned(long id, String key, long amount) { returned += amount; }
        @Override public void completed(long id, Object pool) { definite++; }
        @Override public void possible(long id, Object pool) {
            tentative++;
            token = pool;
            last = id;
        }
    }

    public static void main(String[] args) {
        for (int reload : new int[]{-1, 1, 2}) checkLine(reload);
        for (var mode : Mode.values()) provenance(mode);
    }

    private static void checkLine(int reload) {
        int count = 12;
        var raw = List.of(new GraphRecipe.Slot<>("raw", 1));
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        for (String id : List.of("a", "b"))
            rules.put(id, new GraphRecipe<>(id, id, raw, Map.of("x", 1L)));
        rules.put("end", new GraphRecipe<>("end", "end",
                List.of(new GraphRecipe.Slot<>("x", 2L * count)), Map.of("out", 1L)));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", count), new PlanStep.Batch("b", count),
                new PlanStep.Batch("end", 1)));
        var plan = new GraphPlan<>("out", 1, false, word, rules, Map.of("raw", 2L * count),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);

        var pool = new JitMachineSimulation.Provider("pool", 2, 1, n -> n == 1 ? 7 : 12, 0);
        var last = new JitMachineSimulation.Provider("pool", 2, 1, n -> 1, 0);
        var sim = new JitMachineSimulation(plan, GraphJobRuntime.Backend.JIT_GRAPH,
                Map.of("a", pool, "b", pool, "end", last));
        var result = sim.run(16, 512, reload, false, JitMachineSimulation.Costs.ZERO,
                JitMachineSimulation.Pump.OFF, 0);
        check(result.dispatches() == 2 * count + 1 && result.receipts() == result.dispatches() &&
                result.refunds().isEmpty(), "wrong payment or material balance");
        // One 7-tick head and 2*count-1 12-tick jobs need at least count*12 ticks
        // on two slots. The one-tick sink starts only after all those receipts.
        // Losing transient identities on reload can cost an initial retry period.
        int earliest = count * 12 + 1;
        check(result.ticks() >= earliest && result.ticks() <= earliest + GraphJobRuntime.PROVIDER_RETRY_TICKS,
                "shared queue stopped tracking live returns at reload " + reload + ", ticks " + result.ticks());
    }

    private enum Mode { LIVE, EXTERNAL, PARTIAL, UNBOUND, RESTORE_AGAIN, AMBIGUOUS }

    private static void provenance(Mode mode) {
        var previous = new OutputObligations.Flight<>(3L, "a", 1, Map.of("x", 1L), mode == Mode.AMBIGUOUS);
        var state = new OutputObligations.Snapshot<>(Map.of(), List.of(previous), 8);
        var book = new OutputObligations<>(state);
        var events = new Notices();
        var token = new Object();
        if (mode == Mode.EXTERNAL) book.addExternal(Map.of("x", 1L));
        if (mode == Mode.UNBOUND) book.confirm(book.dispatch("a", 1, Map.of("x", 1L), false, List.of()));
        long live = book.dispatch("b", 1, Map.of("x", 2L), false, List.of());
        book.confirm(live, token);
        if (mode == Mode.RESTORE_AGAIN) book = new OutputObligations<>(book.snapshot());
        if (mode == Mode.EXTERNAL) book.receive("x", 1, 0, events);
        book.receive("x", 1, 0, events);
        if (mode == Mode.UNBOUND) book.receive("x", 1, 0, events);
        if (mode == Mode.PARTIAL) book.receive("x", 1, 0, events);
        check(events.tentative == 0 && events.definite == 0, "restored or partial return woke a provider");
        book.receive("x", mode == Mode.PARTIAL ? 1 : 2, 0, events);
        check(!book.hasFlights() && book.receivable("x") == 0 && events.returned == (mode == Mode.UNBOUND ? 4 : 3),
                "incorrect physical debt");
        check(events.definite == 0, "inferred a free slot from a mixed queue");
        if (mode == Mode.LIVE)
            check(events.tentative == 1 && events.token == token && events.last == live, "lost live suffix");
        else check(events.tentative == 0, "ineligible probe " + mode);
        long clean = book.dispatch("b", 1, Map.of("x", 1L), false, List.of());
        book.confirm(clean, token);
        book.receive("x", 1, 0, events);
        check(events.definite == 1, "empty queue retained stale uncertainty");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
