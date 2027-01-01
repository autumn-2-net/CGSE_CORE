// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

/** An idle price probe may yield its equations, never a checked result or another worker's storage. */
public final class SupplyWorkspaceTest {
    private static final long ROOM = 8L << 20;

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static GraphRecipe<String> recipe(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private static PlanningBudget budget(PlanningMemory shared, AtomicBoolean stop) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, ROOM, stop::get,
                System::nanoTime).memory(shared);
    }

    private static CountSupplySearch<String> trial(PlanningBudget b, long stock) {
        var compiler = new GraphCompiler<>(List.of(recipe("a", "raw", "x"), recipe("b", "x", "y")));
        return new CountSupplySearch<>(compiler, "y", 3, Map.of("raw", stock), Set.of("unused"), true, b, 0);
    }

    private static void funded(boolean globallyLimited) throws Exception {
        var shared = new PlanningMemory(ROOM + 1024);
        var sibling = shared.account();
        long held = globallyLimited ? ROOM / 2 : 0;
        check(sibling.reserve(held), "sibling");
        var b = budget(shared, new AtomicBoolean());
        try (var probe = trial(b, 3)) {
            while (!probe.preferBalance()) check(!probe.step(), "no handoff");
            long work = b.nodes(), live = b.reservedBytes(), need = b.availableBytes() + 1;
            var previous = b.parked(probe);
            try {
                check(!b.tryReserve(ROOM + 1) && live == b.reservedBytes(), "futile eviction");
                var peer = new FutureTask<>(() -> b.tryReserve(need));
                Thread thread = new Thread(peer);
                thread.start();
                thread.join();
                check(!peer.get() && live == b.reservedBytes(), "sibling called the owner's eviction");
                check(b.tryReserve(need), "workspace not recovered");
                b.release(need);
                check(b.reservedBytes() < live && !probe.preferBalance(), "borrower retained equations");
            } finally {
                b.parked(previous);
            }
            while (!probe.preferBalance()) check(!probe.step(), "rebuild");
            check(b.nodes() > work && b.reservedBytes() == live, "uncharged rebuild or duplicate hold");
            check(!b.tryReserve(need), "lease survived worker slice");
            check(!probe.step() && !probe.releaseFor(1), "evicted after proposal work started");
        } finally {
            check(b.reservedBytes() == 0 && shared.used() == held, "leak");
            b.closeMemory();
            sibling.close();
            check(shared.used() == 0, "residual balance");
        }
    }

    private static void blocked() {
        var shared = new PlanningMemory(ROOM);
        var b = budget(shared, new AtomicBoolean());
        try (var probe = trial(b, 2)) {
            boolean done = false;
            while (!done && !probe.blocked()) done = probe.step();
            long live = b.reservedBytes();
            check(probe.blocked() && !probe.releaseFor(1) && live == b.reservedBytes(), "discarded deficit");
            while (!done) done = probe.step();
            var plan = probe.result();
            check(plan != null && !plan.status().executable() && plan.missingExact().equals(Map.of("raw", BigInteger.ONE)),
                    "expected exact one-unit debit");
            check(!probe.releaseFor(1) && probe.result() == plan && probe.blocked(), "lost bill or proof");
        } finally {
            check(b.reservedBytes() == 0 && shared.used() == 0, "blocked leak");
            b.closeMemory();
        }
    }

    private static void stripSeparator() {
        for (int stock : new int[]{0, 1}) {
            var shared = new PlanningMemory(ROOM);
            var b = budget(shared, new AtomicBoolean());
            var rows = List.of(
                    new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate()), BigInteger.ONE.negate()),
                    new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.valueOf(stock)));
            try (var floors = new CountSupplyBounds(1, rows, b)) {
                while (!floors.step()) {}
                check(!floors.hasMix() && floors.blocked() == (stock == 0), "wrong status before compaction");
                long live = b.reservedBytes();
                floors.discardSupport();
                long after = b.reservedBytes();
                floors.discardSupport();
                check(after == b.reservedBytes(), "released the separator twice");
                check(floors.required(0) && floors.start(0).equals(BigInteger.ONE), "lost a mandatory lot");
                check(floors.shortage(1).longValueExact() == 1 - stock, "lost a terminal bound");
                if (stock == 0) check(after < live && floors.support() == null, "dead separator retained");
                else check(after == live && floors.support() != null, "live separator discarded");
            } finally {
                check(b.reservedBytes() == 0 && shared.used() == 0, "separator leak");
                b.closeMemory();
            }
        }
    }

    private static void cancelled() {
        var shared = new PlanningMemory(ROOM);
        var stop = new AtomicBoolean();
        var b = budget(shared, stop);
        b.reserve(ROOM);
        var outer = b.parked(shortage -> {
            b.release(shortage);
            stop.set(true);
            return true;
        });
        try {
            b.tryReserve(1);
            throw new AssertionError("cancellation hidden");
        } catch (CancellationException expected) {
            check(b.reservedBytes() == ROOM - 1, "post-cancel admission");
        } finally {
            b.parked(outer);
            b.release(b.reservedBytes());
            b.closeMemory();
            check(shared.used() == 0, "cancel leak");
        }
    }

    public static void main(String[] args) throws Exception {
        funded(false);
        funded(true);
        blocked();
        stripSeparator();
        cancelled();
        System.out.println("Supply workspace checks passed");
    }
}
