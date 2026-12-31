// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static org.cgse.core.PlanningBudget.combinedUnits;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

import org.cgse.core.PlanningBudget.CandidateCounts;
import org.cgse.core.PlanningBudget.CandidateMetrics;
import org.cgse.core.PlanningBudget.CandidateOrigin;
import org.cgse.core.PlanningBudget.CandidateOutcome;
import org.cgse.core.PlanningBudget.Metrics;
import org.cgse.core.PlanningBudget.Phase;
import org.cgse.core.PlanningBudget.StrategyMetrics;

/** Opt-in aggregates. No search states, plan keys or worker references escape a visit. */
final class PlanningTelemetry {
    private static final ThreadMXBean CPU_CLOCK = ManagementFactory.getThreadMXBean();
    private final AtomicLongArray phaseNanos = new AtomicLongArray(Phase.values().length);
    private final AtomicLongArray phaseCpuNanos = new AtomicLongArray(Phase.values().length);
    private final AtomicLong activeWorkers = new AtomicLong(), peakWorkers = new AtomicLong(), maxSlice = new AtomicLong();
    private final Map<String, long[]> strategyTotals = new LinkedHashMap<>();
    private final Map<CandidateOrigin, long[]> candidateTotals = new EnumMap<>(CandidateOrigin.class);
    private long firstVerifiedSearch = -1, firstVerifiedCompilation = -1;
    private volatile long firstVerifiedNanos = -1;

    static long cpuNow() {
        return CPU_CLOCK.isCurrentThreadCpuTimeSupported() && CPU_CLOCK.isThreadCpuTimeEnabled()
                ? CPU_CLOCK.getCurrentThreadCpuTime() : -1;
    }

    long firstVerifiedNanos() { return firstVerifiedNanos; }

    boolean enter() {
        long active = activeWorkers.incrementAndGet();
        peakWorkers.accumulateAndGet(active, Math::max);
        return active == 1;
    }

    void record(Phase phase, long wall, long cpu) {
        phaseNanos.addAndGet(phase.ordinal(), wall);
        if (cpu >= 0) phaseCpuNanos.addAndGet(phase.ordinal(), cpu);
    }

    void leave(long duration) {
        activeWorkers.decrementAndGet();
        maxSlice.accumulateAndGet(duration, Math::max);
    }

    static Metrics snapshot(PlanningTelemetry stats, PlanningBudget budget, long limit) {
        Map<Phase, Long> wall = new EnumMap<>(Phase.class), cpu = new EnumMap<>(Phase.class);
        boolean supported = CPU_CLOCK.isCurrentThreadCpuTimeSupported() && CPU_CLOCK.isThreadCpuTimeEnabled();
        for (Phase value : Phase.values()) {
            wall.put(value, stats == null ? 0L : stats.phaseNanos.get(value.ordinal()));
            cpu.put(value, !supported ? -1L : stats == null ? 0L : stats.phaseCpuNanos.get(value.ordinal()));
        }
        return new Metrics(Map.copyOf(wall), Map.copyOf(cpu), stats == null ? 0 : stats.peakWorkers.get(),
                stats == null ? 0 : stats.maxSlice.get(), budget.peakBytes(), stats == null ? Map.of() : stats.strategies(),
                budget.searchWork(), budget.compilationWork(), limit);
    }

    /** Worker-local charged work, not changes to another concurrent branch's counter. */
    synchronized void strategyTicks(String name, long ticks, long nanos) {
        long[] totals = strategyTotals.computeIfAbsent(name, ignored -> new long[3]);
        totals[0] += ticks;
        totals[1] = saturatedAdd(totals[1], nanos);
        totals[2]++;
    }

    private synchronized Map<String, StrategyMetrics> strategies() {
        Map<String, StrategyMetrics> result = new LinkedHashMap<>();
        strategyTotals.forEach((name, totals) -> result.put(name, new StrategyMetrics(combinedUnits(totals[0], 0), totals[1], totals[2])));
        return Map.copyOf(result);
    }

    synchronized CandidateMetrics candidates() {
        Map<CandidateOrigin, CandidateCounts> result = new EnumMap<>(CandidateOrigin.class);
        candidateTotals.forEach((origin, a) -> result.put(origin,
                new CandidateCounts(a[0], a[1], a[2], a[3], a[4], a[5], combinedUnits(a[6], 0), a[7])));
        return new CandidateMetrics(Map.copyOf(result), firstVerifiedSearch, firstVerifiedCompilation, firstVerifiedNanos);
    }

    synchronized Observation observe(PlanningBudget budget, CandidateOrigin origin) {
        candidateTotals.computeIfAbsent(origin, ignored -> new long[8])[0]++;
        return new Observation(budget, origin);
    }

    final class Observation {
        private final PlanningBudget budget;
        private final CandidateOrigin origin;
        private boolean finished;
        private long finishedTicks, finishedNanos;

        private Observation(PlanningBudget budget, CandidateOrigin origin) {
            this.budget = budget;
            this.origin = origin;
        }

        void visit(long beforeTicks, long beforeNanos) {
            synchronized (PlanningTelemetry.this) {
                long ticks = (finished ? finishedTicks : budget.threadTicks()) - beforeTicks;
                long nanos = (finished ? finishedNanos : System.nanoTime()) - beforeNanos;
                long[] totals = candidateTotals.get(origin);
                totals[6] += ticks;
                totals[7] = saturatedAdd(totals[7], nanos);
            }
        }

        void finish(CandidateOutcome outcome) {
            synchronized (PlanningTelemetry.this) {
                if (finished) return;
                finishedTicks = budget.threadTicks();
                finishedNanos = System.nanoTime();
                finished = true;
                candidateTotals.get(origin)[1 + outcome.ordinal()]++;
                if (outcome != CandidateOutcome.ACCEPTED || firstVerifiedSearch >= 0
                        || budget.measuredWorker().projections != 0) return;
                firstVerifiedSearch = budget.searchWork();
                firstVerifiedCompilation = budget.compilationWork();
            }
            // A host-supplied clock can block, fail or read these very metrics.
            // Publish the acceptance first. Only its owner may fill the time.
            firstVerifiedNanos = PlanRetention.reportedElapsed(budget, budget);
        }
    }

    private static long saturatedAdd(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }
}
