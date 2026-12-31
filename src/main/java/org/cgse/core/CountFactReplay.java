// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;

/** Optional fresh proofs for an order with competing branches. The count
 * owner's queue schedules each proof family, one consequence per visit. */
final class CountFactReplay implements AutoCloseable, PlanningBudget.Reclaimable {
    static final String SESSION = "count_session_replay";
    static final String MATERIAL = "count_material_replay";

    private final PlanningBudget budget;
    private CountSessions.Replay session;
    private final List<CountRowTemplates.Replay> rows = new ArrayList<>();
    private int next;
    private long reserved;
    private AnytimeQueue.Ticket guard, material;

    CountFactReplay(PlanningBudget budget) { this.budget = budget; }

    void session(CountSessions.Replay proposed) { session = proposed; }
    void material(CountRowTemplates.Replay proposed) { rows.add(proposed); }

    /** Only spare workspace after admission of the actual root and every
     * direct receipt may hold optional reconstruction operands. */
    boolean retain() {
        long bytes = session == null ? 0 : session.bytes();
        for (var row : rows) bytes += row.bytes();
        if (!budget.tryReserveSpare(bytes)) return false;
        reserved = bytes;
        return true;
    }

    void activate(AnytimeQueue queue) {
        if (session != null && guard == null) guard = queue.add(SESSION, SESSION);
        if (next < rows.size() && material == null) material = queue.add(MATERIAL, MATERIAL);
    }

    boolean empty() { return session == null && next == rows.size(); }
    boolean owns(AnytimeQueue.Ticket ticket) { return ticket == guard || ticket == material; }

    /** True only for a newly checked unconditional contradiction. */
    boolean step(AnytimeQueue.Ticket ticket, CountConflictPool choices, CountCutPool materials) {
        if (ticket == guard) {
            var result = session.derive(budget);
            long bytes = session.bytes();
            session = null;
            guard.finish();
            guard = null;
            release(bytes);
            for (var clause : result) if (clause.assumptions().isEmpty()) return true;
            choices.transfer(result);
        } else {
            var rule = rows.get(next);
            var result = rule.derive(budget);
            rows.set(next++, null);
            if (next == rows.size()) {
                material.finish();
                material = null;
            }
            release(rule.bytes());
            if (result != null) materials.offer(result);
        }
        return false;
    }

    private void release(long bytes) {
        reserved -= bytes;
        budget.release(bytes);
    }

    @Override public void trim(long request, PlanningBudget.Pressure level) {
        if (level == PlanningBudget.Pressure.CACHE && reserved != 0 && budget.shortage(request) > 0) close();
    }

    @Override public void close() {
        if (guard != null) guard.finish();
        if (material != null) material.finish();
        guard = material = null;
        rows.clear();
        next = 0;
        session = null;
        if (reserved != 0) release(reserved);
    }
}
