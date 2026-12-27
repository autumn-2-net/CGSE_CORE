// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.GraphJobRuntime.Outcome;
import org.cgse.core.GraphJobRuntime.State;

/** A release notification permits one fresh capacity probe. It never pays for a batch. */
public final class JitAvailabilityTest {
    private static final int DUE = GraphJobRuntime.PROVIDER_RETRY_TICKS;
    private static void check(boolean pass, String reason) { if (!pass) throw new AssertionError(reason); }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        GraphJobRuntime<String> job;
        int probes, quotes, checks, issued, delivered, now;
        double demand = 7;
        boolean available, signal, fault, suspend;
        Object pool;
        Outcome reply = Outcome.ACCEPTED;

        Host(int count) {
            var recipe = new GraphRecipe<>("P", "P", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("out", 1L));
            var plan = new GraphPlan<>("out", count, false, new PlanStep.Batch("P", count), Map.of("P", recipe),
                    Map.of("raw", (long) count), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(plan);
            job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), Backend.JIT_GRAPH);
        }

        int tick(int time, int credit) {
            now = time;
            return job.tick(this, time, credit, () -> 0L);
        }

        @Override public long capacity(GraphRecipe<String> recipe, long requested) {
            probes++;
            return available ? 1 : 0;
        }

        @Override public Object providerPool() { return pool; }
        @Override public boolean retryOnOutput() { return false; }
        @Override public double retryPower() { quotes++; return demand; }
        @Override public boolean canSupplyPower(double requested) {
            checks++;
            check(requested == 7 && job.held("raw") > 0, "wrong quote or early debit");
            check(tick(now, 1) == 0, "nested wake");
            if (fault) throw new IllegalStateException("service offline");
            if (suspend) job.suspend(true);
            return signal;
        }
        @Override public Outcome push(GraphRecipe<String> recipe, long count, Map<String, Long> inputs) {
            check(available && count == 1 && inputs.equals(Map.of("raw", 1L)), "unauthorized handoff");
            if (reply == Outcome.ACCEPTED) issued++;
            return reply;
        }
        @Override public long refund(String key, long n) { throw new AssertionError("unexpected refund"); }
        @Override public long deliver(String key, long n) { check(key.equals("out"), "target"); delivered += n; return n; }

        void settle(int later, int count) {
            check(job.accept("out", 1, false) == 1 && tick(later, 1) == 0, "lost receipt");
            check(job.state() == State.COMPLETED && issued == count && delivered == count &&
                    job.owned().isEmpty() && job.expected().isEmpty(), "material conservation");
        }
    }

    private static void power() {
        var h = new Host(1);
        check(h.tick(0, 1) == 0 && h.quotes == 1, "missing quote");
        h.signal = h.available = true;
        check(h.job.skipIdleTicks(0, 9) == 0, "skipped a possible transition");
        check(h.tick(0, 1) == 0 && h.tick(1, 0) == 0 && h.checks == 0, "read without service");
        check(h.tick(1, 1) == 1 && h.checks == 1 && h.probes == 2, "missed restored power");
        h.settle(2, 1);

        h = new Host(1);
        h.signal = true;
        for (int i = 0; i < DUE; i++) {
            check(h.tick(i, 1) == 0 && h.tick(i, 1) == 0, "signal granted power");
            check(h.job.held("raw") == 1 && h.job.expected().isEmpty(), "probe created a debit");
        }
        check(h.probes == 2 && h.checks == 1, "false signal caused spinning");
        h.available = true;
        check(h.tick(DUE, 1) == 1, "early failure moved the deadline");
        h.settle(DUE + 1, 1);
    }

    private static void unavailable() {
        for (double quote : new double[]{-1, 0, Double.NaN, Double.POSITIVE_INFINITY, 7}) {
            var h = new Host(1);
            h.demand = quote;
            h.signal = h.fault = true;
            check(h.tick(0, 1) == 0, "unexpected capacity");
            h.available = true;
            for (int i = 1; i < DUE; i++) check(h.tick(i, 1) == 0 && h.tick(i, 1) == 0, "failed probe authorized");
            check(h.checks == (quote == 7 ? DUE - 1 : 0) && h.probes == 1, "invalid or duplicate signal");
            check(h.tick(DUE, 1) == 1, "regular retry lost");
            h.settle(DUE + 1, 1);
        }
        var h = new Host(1);
        h.signal = true;
        check(h.tick(0, 1) == 0, "initially payable");
        h.suspend = h.available = true;
        check(h.tick(1, 1) == 0 && h.probes == 1 && h.job.held("raw") == 1, "stale signal after suspension");
        h.job.suspend(false);
        h.job.intelligentScheduling(false);
        check(h.tick(DUE, 1) == 1 && h.checks == 1, "timer lost on policy change");
        h.settle(DUE + 1, 1);
    }

    private static void reject(boolean callback, boolean token, Outcome reply) {
        var h = new Host(2);
        h.available = true;
        h.pool = token ? new Object() : null;
        check(h.tick(0, 1) == 1 && h.quotes == 0, "first slot");
        h.reply = reply;
        check(h.tick(0, 1) == 0 && h.probes == 2 && h.job.held("raw") == 1 && h.job.waiting("out") == 1,
                "lost refundable inputs");
        h.reply = Outcome.ACCEPTED;
        check(h.job.accept("out", 1, true) == 1 && h.tick(1, 1) == 0, "simulation woke a slot");
        if (!callback) h.job = new GraphJobRuntime<>(h.job.snapshot());
        check(h.job.accept("out", 1, false) == 1, "older flight missing");
        if (callback && token && reply == Outcome.REJECTED) {
            check(h.tick(2, 1) == 1 && h.job.jitRetryMetrics().early() == 1, "free peer waited for timer");
        } else if (callback) {
            check(h.tick(2, 1) == 0 && h.tick(DUE, 1) == 1, "unrelated early wake");
        } else check(h.tick(DUE, 1) == 1, "lost reload");
        h.settle(DUE + 1, 2);
    }

    private static void chooseLowest() {
        var retries = new JitRetryQueue();
        retries.waitPower(1, 8, 13, 100);
        retries.waitPower(2, 8, 13, 6);
        retries.waitPower(3, 8, 13, 50);
        retries.schedule(4, 8, 9, 0);
        check(retries.retryPower(8) == 0 && retries.retryPower(9) == 6 && retries.retryPower(9) == 0,
                "not one minimum per turn");
        retries.powerAvailable(9);
        check(retries.due(9) == 4 && retries.due(9) == 2 && retries.due(9) < 0, "displaced elapsed alarm");
        retries.clear(2, true);
        check(retries.due(13) == 1 && retries.due(13) == 3 && retries.due(13) < 0, "lost other waiters");
    }

    private static void expiry() {
        var retries = new JitRetryQueue();
        retries.waitPower(2, 0, 5, 1);
        check(retries.retryPower(1) == 1, "missing quote");
        retries.powerAvailable(1);
        check(retries.due(1) == 2, "missed early check");
        retries.selected(2, 1);
        retries.waitPower(2, 1, 6, 1);
        check(retries.retryPower(2) == 0 && retries.due(4) < 0 && retries.due(5) == 2,
                "failed probe moved the ordinary deadline");
        retries.waitPower(2, 5, 10, 1);
        check(retries.retryPower(8) == 0 && retries.due(10) == 2, "lost cooldown");
        retries.waitPower(2, 10, 15, 2);
        check(retries.retryPower(14) == 2 && retries.due(15) == 2, "missing normal retry");
        retries.powerAvailable(15);
        check(!retries.needsPower() && retries.due(16) < 0, "expired quote became another dispatch");
    }

    private static void releaseThenPower(boolean shared, boolean tentative) {
        var retries = new JitRetryQueue();
        if (shared) {
            Object pool = new Object();
            retries.schedulePool(0, 0, DUE, pool, 1, false, false);
            check(retries.poolReturned(88, pool, tentative) == 0, "missed shared release");
        } else {
            retries.schedule(0, 0, DUE, 88);
            check(retries.returned(88) == 0, "missed individual receipt");
        }
        retries.selected(0, 1);
        retries.waitPower(0, 1, DUE + 1, 5);
        if (tentative) {
            check(retries.retryPower(2) == 0 && retries.due(DUE) == 0, "speculative cooldown disappeared");
        } else {
            check(retries.retryPower(2) == 5 && retries.retryPower(2) == 0, "actual release suppressed power");
            retries.powerAvailable(2);
            check(retries.due(2) == 0 && retries.due(2) < 0, "restored power lost or duplicated");
            retries.selected(0, 2);
            retries.waitPower(0, 2, DUE + 2, 5);
            check(retries.retryPower(3) == 0 && retries.due(DUE - 1) < 0 && retries.due(DUE) == 0,
                    "false power signal moved original deadline");
        }
        check(retries.due(DUE + 2) < 0 && !retries.needsPower(), "stale power nomination");
    }

    public static void main(String[] args) {
        releaseThenPower(false, false);
        releaseThenPower(true, false);
        releaseThenPower(true, true);
        expiry();
        power();
        unavailable();
        chooseLowest();
        reject(true, true, Outcome.REJECTED);
        reject(true, false, Outcome.REJECTED);
        reject(true, true, Outcome.BLOCKED);
        reject(false, true, Outcome.REJECTED);
    }
}
