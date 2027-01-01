// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/**
 * Snapshot of control activity, never deducted from either work ledger. Live
 * snapshots are approximate. Totals reconcile after all workers drain.
 *
 * A visit is one FIFO activation (also counts partitions). Admissions include
 * implicit runnable steps. Resumes count scheduler calls to the root cursor.
 * A control resume returned runnable or yielded without admitted computation
 * on any attached account. It can still have advanced state. An idle resume
 * also had no service, including cache or dispatch work. Repeats are control
 * resumes immediately following another, across slices but not across waits.
 *
 * A visit spanning accounts belongs to its starting account. Leaf turns,
 * dispatch units and relays belong to their local account. Service overrun is
 * measured in ticks beyond the actual grant, including auxiliary service.
 */
public record ManagementMetrics(long visits, long admissions, long resumes, long controlResumes,
                                long idleResumes, long repeatedControlResumes, long longestControlRun,
                                long dispatchUnits, long relays, long leafTurns, long emptyLeafTurns,
                                long serviceOverruns, long maxExcessTicks, long deadlineOverruns,
                                long maxLatenessNanos) {
    /** Single writer per worker. Never retain a task or a scheduler in the diagnostics. */
    static final class Counter {
        volatile long visits, admissions, resumes, control, idle, repeated, longest;
        volatile long dispatch, relays, leaves, empty;
        volatile long serviceOverruns, excess, deadlineOverruns, lateness;

        void visit(long admitted, long over, long late) {
            admissions += admitted;
            if (over > 0) {
                serviceOverruns++;
                excess = Math.max(excess, over);
            }
            if (late > 0) {
                deadlineOverruns++;
                lateness = Math.max(lateness, late);
            }
            visits++;
        }
    }

    static ManagementMetrics snapshot(Iterable<WorkerWork> workers) {
        long visits = 0, admissions = 0, resumes = 0, control = 0, idle = 0, repeats = 0, longest = 0;
        long dispatch = 0, relays = 0, leaves = 0, empty = 0, service = 0, excess = 0, wall = 0, late = 0;
        for (var worker : workers) {
            var c = worker.management;
            visits += c.visits;
            admissions += c.admissions;
            resumes += c.resumes;
            control += c.control;
            idle += c.idle;
            repeats += c.repeated;
            longest = Math.max(longest, c.longest);
            dispatch += c.dispatch;
            relays += c.relays;
            leaves += c.leaves;
            empty += c.empty;
            service += c.serviceOverruns;
            excess = Math.max(excess, c.excess);
            wall += c.deadlineOverruns;
            late = Math.max(late, c.lateness);
        }
        return new ManagementMetrics(visits, admissions, resumes, control, idle, repeats, longest,
                dispatch, relays, leaves, empty, service, excess, wall, late);
    }
}
