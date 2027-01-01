// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Independent rounding and face proposals over the same reduced coordinates. */
final class CountRepairPortfolio implements CountCursor, PlanningBudget.Reclaimable {
    private static final String FACE = "count_lattice_face";

    private static final class View {
        final ExactRational[] point;
        final CountLatticeStructure.Face face;
        CountLatticeRepair repair;

        View(ExactRational[] point, CountLatticeStructure.Face face) {
            this.point = point;
            this.face = face;
        }
    }

    private final List<ExactLinearProgram.Constraint> rows;
    private final BigInteger[] lower, upper;
    private final PlanningBudget budget;
    private final ExactRational[] primary;
    private ExactRational[] alternative;
    private final AnytimeQueue queue;
    private AnytimeQueue variants;
    private final List<View> views = new ArrayList<>();
    private CountDiving diving;
    private CountLatticeStructure lattice;
    private BigInteger[] counts;
    private long memory;
    private boolean complete;
    private String producer;

    @Override public String candidateOrigin() { return producer; }

    CountRepairPortfolio(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                         ExactRational[] primary, ExactRational[] alternative, PlanningBudget budget) {
        this.rows = rows;
        this.lower = lower;
        this.upper = upper;
        this.budget = budget;
        this.primary = primary;
        long bytes = 256L + 64L * lower.length;
        queue = new AnytimeQueue(budget);
        queue.optional(CountDiving.class, "count_diving");
        if (!budget.algorithmEnabled(FACE) ||
                queue.optional(CountLatticeStructure.class, "count_lattice_repair") == null) return;
        if (alternative != null && !Arrays.equals(primary, alternative) && budget.tryReserveSpare(bytes)) {
            memory = bytes;
            this.alternative = alternative;
        }
    }

    @Override public boolean step() {
        if (complete) return true;
        var ticket = queue.select();
        if (ticket == null) return complete = true;
        try (var turn = ticket.begin()) {
            if (ticket.key() == CountDiving.class) {
                if (diving == null) diving = new CountDiving(rows, lower, upper, primary, budget);
                if (!diving.step()) return false;
                counts = diving.counts();
                diving.close();
                diving = null;
            } else {
                if (!advanceLattice()) return false;
                closeLattice();
            }
            ticket.finish();
            complete = counts != null;
            if (complete) {
                CountCursor.produced(counts, budget, ticket);
                producer = budget.sourceOf(counts);
            }
            return complete;
        }
    }

    // The whole lattice method competes with diving once. Extra points and
    // faces can change its traversal order, never its share of outer service.
    private boolean advanceLattice() {
        if (variants == null) {
            return prepare() && views.isEmpty();
        }
        var ticket = variants.select();
        try (var turn = ticket.begin()) {
            var view = (View) ticket.key();
            if (view.repair == null) {
                if (covered(view)) {
                    views.remove(view);
                    ticket.finish();
                    return false;
                }
                view.repair = new CountLatticeRepair(rows, lower, upper, view.point, view.face, budget, lattice);
            }
            if (!view.repair.step()) return false;
            counts = view.repair.counts();
            CountCursor.produced(counts, budget, ticket);
            view.repair.close();
            views.remove(view);
            ticket.finish();
            return counts != null || views.isEmpty();
        }
    }

    private boolean covered(View view) {
        for (var active : views)
            if (active.repair != null && active.repair.coversStart(view.point, view.face)) return true;
        return false;
    }

    private int endpoint;
    private CountLatticeStructure.Build building;

    private boolean prepare() {
        while (endpoint < upper.length) {
            budget.charge(1);
            if (upper[endpoint++] == null) return true;
            if (budget.yieldRequested()) return false;
        }
        if (building == null) building = new CountLatticeStructure.Build(rows, budget);
        if (!building.step()) return false;
        lattice = building.take();
        building = null;
        if (lattice == null || !lattice.usable()) return true;
        variants = AnytimeQueue.variants(budget);
        for (var face : lattice.faces()) {
            add(primary, face);
            if (alternative != null) add(alternative, face);
        }
        return true;
    }

    private void add(ExactRational[] point, CountLatticeStructure.Face face) {
        View view = new View(point, face);
        views.add(view);
        variants.add(view, FACE);
    }

    @Override public void trim(long request, PlanningBudget.Pressure level) {
        if (level != PlanningBudget.Pressure.CACHE) return;
        while (budget.shortage(request) > 0) {
            CountLatticeRepair largest = null;
            for (var view : views) {
                var active = view.repair;
                if (active != null && active.cachedBytes() > 0 &&
                        (largest == null || active.cachedBytes() > largest.cachedBytes())) largest = active;
            }
            if (largest == null) return;
            largest.trim(request);
        }
    }

    @Override public BigInteger[] counts() {
        return counts;
    }

    private void closeLattice() {
        for (var view : views) if (view.repair != null) view.repair.close();
        views.clear();
        if (variants != null) variants.finish();
        variants = null;
        alternative = null;
        if (building != null) building.close();
        building = null;
        if (lattice != null) lattice.close();
        lattice = null;
        budget.release(memory);
        memory = 0;
    }

    @Override public void close() {
        queue.finish();
        if (diving != null) diving.close();
        diving = null;
        closeLattice();
        complete = true;
    }
}
