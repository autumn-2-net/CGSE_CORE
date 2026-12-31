// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

/**
 * Immutable diagnostics for one solve account. Tick counts are exclusive of
 * synchronous children, and reconcile after the last worker leaves. A live
 * snapshot can still have unreported calls. Compilation and search include
 * rejected debits, just like the corresponding request clocks. Use admitted
 * ticks for budget utilization. A rejected primitive batch does no work.
 */
public record AlgorithmMetrics(long searchTicks, long compilationTicks, long refusedSearchTicks,
                               long refusedCompilationTicks, long selections, long selectionNanos,
                               Map<String, Usage> algorithms, List<Instance> instances, List<Adoption> changes) {
    public static final int TICKS_PER_WORK = PlanningBudget.WORK_SCALE;

    /** Zero identifies the aggregate of synchronous calls with no independent ticket. */
    public record Instance(String algorithm, long id, Usage usage) {}

    /**
     * serviceTicks is virtual credit on this queue, never additional work.
     * auxiliaryTicks covers metered preparation and presentation, relayTicks the
     * expense of traversing wrappers. CPU time is -1 if unavailable. The visit
     * peak is additional workspace reserved while this instance ran. The
     * overlapping request peak includes shared, retained and concurrent state.
     * Neither peak is additive. First verified fields are -1 until an accepted
     * physical word, including a conditional one, is attributed to the producer.
     */
    public record Usage(long searchTicks, long compilationTicks, long refusedSearchTicks, long refusedCompilationTicks,
                        long auxiliaryTicks, long relayTicks,
                        double serviceTicks, long cpuNanos, long activeNanos, long queuedNanos, long waitingNanos,
                        long dispatches, long peakVisitBytes, long peakRequestBytes,
                        long firstVerifiedSearchWork, long firstVerifiedCompilationWork, long firstVerifiedNanos,
                        Map<AlgorithmEvent, Long> events) {
        public long admittedSearchTicks() { return searchTicks - refusedSearchTicks; }
        public long admittedCompilationTicks() { return compilationTicks - refusedCompilationTicks; }
    }

    /** Evidence about an adopted plan. Holds no plan, inventory or worker references. */
    public record Adoption(long revision, String algorithm, long instance, long elapsedNanos,
                           long searchWork, long compilationWork, long amount,
                           boolean deliverable, boolean originalInfeasible, GraphPlan.Result result) {}

    public long unassignedSearchTicks() {
        return searchTicks - algorithms.values().stream().mapToLong(Usage::searchTicks).sum();
    }

    public long unassignedCompilationTicks() {
        return compilationTicks - algorithms.values().stream().mapToLong(Usage::compilationTicks).sum();
    }

    public long admittedSearchTicks() { return searchTicks - refusedSearchTicks; }
    public long admittedCompilationTicks() { return compilationTicks - refusedCompilationTicks; }

    static AlgorithmMetrics capture(WorkLedger search, WorkLedger compilation, long selections, long nanos,
                                    Map<String, Usage> totals, List<Instance> services, List<Adoption> changes) {
        long s = search.ticks(), c = compilation.ticks();
        return new AlgorithmMetrics(s, c, search.refusedAt(s), compilation.refusedAt(c),
                selections, nanos, totals, services, changes);
    }
}
