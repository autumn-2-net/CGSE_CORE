// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;

/**
 * The independent count cursors for one branch domain. The branch retains
 * physical scheduling, split coverage and the right to close a domain.
 * A reduction change retires these cursors together with their inverse maps.
 */
final class CountBranchPortfolio {
    enum Kind {
        FAILURE("count_failure_repair"), PRIMARY("branch"), CARDINALITY("count_structure"),
        BINS("count_structure"), STRUCTURE_REPAIR("count_structure"),
        LP("count_lp"), VIEWS("count_views"), SCALE("count_scale"), RECOVERY("count_recovery"),
        EQUATION("count_diophantine"), JUMP("count_heuristics"), JOIN("count_mitm"),
        ROUNDING("count_heuristics"), BOOLEAN("count_boolean"), PARTITION("count_dp"),
        COMPONENTS("count_decompose"), SEPARATOR("count_separator"), FACES("count_source_face"),
        PACKING("count_dp");

        final String metric;

        Kind(String metric) { this.metric = metric; }
    }

    enum Outcome { CONTINUE, CANDIDATE, CONTRADICTION }

    private static final Kind[] KINDS = Kind.values();
    private final IntegerCountBranch<?> branch;
    private final PlanningBudget budget;
    private final AnytimeQueue queue;
    private final AnytimeQueue.Ticket[] tickets = new AnytimeQueue.Ticket[KINDS.length];
    private final CountCursor.Binding[] tasks = new CountCursor.Binding[KINDS.length];
    private CountCongruence capacityProof;
    private boolean matchingTried, compiled, jumpStarted;
    boolean equationPending;

    CountBranchPortfolio(IntegerCountBranch<?> branch) {
        this.branch = branch;
        budget = branch.budget;
        queue = new AnytimeQueue(budget);
        for (var kind : KINDS) {
            var ticket = queue.add(kind);
            tickets[kind.ordinal()] = ticket;
            ticket.ready(false);
        }
    }

    private void ready(Kind kind, boolean value) { tickets[kind.ordinal()].ready(value); }

    private CountCursor cursor(Kind kind) {
        var task = tasks[kind.ordinal()];
        return task == null ? null : task.cursor();
    }

    private void register(Kind kind, CountCursor.Binding task) {
        if (tasks[kind.ordinal()] != null) {
            task.close();
            throw new IllegalStateException("Duplicate count cursor " + kind);
        }
        tasks[kind.ordinal()] = task;
        ready(kind, true);
    }

    private void reduced(Kind kind, CountCursor cursor) {
        register(kind, CountCursor.Binding.reduced(cursor, branch.reduction));
    }

    private void detach(Kind kind) {
        tasks[kind.ordinal()] = null;
        ready(kind, false);
    }

    void originalBoolean(CountBoolean search) {
        register(Kind.BOOLEAN, CountCursor.Binding.original(search));
    }

    boolean hasOriginalBoolean() {
        var task = tasks[Kind.BOOLEAN.ordinal()];
        return task != null && task.inverse() == null;
    }

    void startBoolean() {
        var r = branch.reduction;
        if (!hasOriginalBoolean()) reduced(Kind.BOOLEAN, new CountBoolean(r.rows(), r.lower(), r.upper(), budget));
        reduced(Kind.PARTITION, new CountPartition(r.rows(), r.lower(), r.upper(), budget));
    }

    void startMatching() {
        if (matchingTried) return;
        matchingTried = true;
        var r = branch.reduction;
        if (CountMeetInMiddle.supports(r.rows(), r.lower(), r.upper(), budget))
            reduced(Kind.JOIN, new CountMeetInMiddle(r.rows(), r.lower(), r.upper(), budget));
    }

    void startCompiled() {
        if (compiled) return;
        compiled = true;
        startMatching();
        var r = branch.reduction;
        // All three structural cursors read the same immutable box.
        var low = r.lower();
        var high = r.upper();
        var choices = CountStructureSearch.choices(r.rows(), low, high, budget);
        if (choices.cardinality() != null) reduced(Kind.CARDINALITY, choices.cardinality());
        if (choices.packing() != null) reduced(Kind.BINS, choices.packing());
        if (budget.proofJournal() == null)
            reduced(Kind.STRUCTURE_REPAIR, CountStructureSearch.repair(r.rows(), low, high, budget));
        var lp = CountLpSearch.create(r, branch.model.recipes.size(), budget);
        if (lp != null) {
            register(Kind.LP, CountCursor.Binding.original(lp));
            if (branch.modelViews != null) lp.shareRows();
        }
    }

    void startDecomposition() {
        var r = branch.reduction;
        reduced(Kind.COMPONENTS, new CountComponents(r.rows(), r.lower(), r.upper(), budget));
        var separator = new CountSeparator(r.rows(), r.lower(), r.upper(), budget);
        // Own the cursor even if preparing the recipient view is interrupted.
        reduced(Kind.SEPARATOR, separator);
        if (branch.viewSearch != null && branch.viewSearch.adopt(r, separator)) detach(Kind.SEPARATOR);
    }

    void startFaces() {
        var r = branch.reduction;
        reduced(Kind.FACES, new CountQuickSolve.SourceFaces(r.rows(), r.lower(), r.upper(), budget));
        reduced(Kind.PACKING, new CountPacking(r.rows(), r.lower(), r.upper(), budget));
        startJump();
    }

    void startJump() {
        if (jumpStarted) return;
        jumpStarted = true;
        var r = branch.reduction;
        if (branch.viewSearch != null && branch.viewSearch.ownsJump(r)) return;
        reduced(Kind.JUMP, new CountJump(r.rows(), r.lower(), r.upper(), budget, null));
    }

    void startScale() {
        var r = branch.reduction;
        reduced(Kind.SCALE, new CountScale(r.rows(), r.lower(), r.upper(), budget));
    }

    void startRepair(ExactRational[] point, ExactRational[] alternative) {
        var r = branch.reduction;
        reduced(Kind.ROUNDING, new CountRepairPortfolio(r.rows(), r.lower(), r.upper(), point, alternative, budget));
    }

    CountRepairPortfolio repair() { return (CountRepairPortfolio) cursor(Kind.ROUNDING); }

    void startCapacities(CountCongruence proof) {
        capacityProof = proof;
        ready(Kind.EQUATION, true);
    }

    void startEquation() {
        var r = branch.reduction;
        reduced(Kind.EQUATION, new CountDiophantine(r.rows(), r.lower(), r.upper(), budget));
        equationPending = true;
    }

    boolean finiteProbing() {
        return cursor(Kind.JOIN) instanceof CountMeetInMiddle join && join.probing() ||
                cursor(Kind.SCALE) instanceof CountScale scale && scale.finiteProbing();
    }

    boolean active() {
        if (capacityProof != null) return true;
        for (var task : tasks) if (task != null) return true;
        return false;
    }

    AnytimeQueue.Ticket select(boolean recovering) {
        boolean views = branch.viewSearch != null && branch.viewSearch.resumable();
        // Let the direct equation project before creating restricted
        // duplicates, while a separate search can use the same domain.
        boolean projecting = equationPending && cursor(Kind.EQUATION) instanceof CountDiophantine equation &&
                !equation.enumerating() && (views || cursor(Kind.LP) != null ||
                cursor(Kind.CARDINALITY) != null || cursor(Kind.BINS) != null ||
                cursor(Kind.STRUCTURE_REPAIR) != null || cursor(Kind.JOIN) != null);
        ready(Kind.PRIMARY, !branch.companionsOnly && !projecting);
        ready(Kind.VIEWS, views);
        ready(Kind.RECOVERY, recovering);
        ready(Kind.FAILURE, branch.failureNeighborhood != null && !branch.failureCandidate);
        return queue.select();
    }

    String metric(Kind kind) {
        return kind == Kind.EQUATION && capacityProof != null ? "count_congruence" : kind.metric;
    }

    Outcome step(Kind kind, AnytimeQueue.Turn turn) {
        if (kind == Kind.EQUATION && capacityProof != null) {
            turn.focus();
            if (!capacityProof.step()) return Outcome.CONTINUE;
            boolean impossible = capacityProof.infeasible();
            capacityProof.close();
            capacityProof = null;
            ready(kind, cursor(kind) != null);
            return impossible ? Outcome.CONTRADICTION : Outcome.CONTINUE;
        }
        var task = tasks[kind.ordinal()];
        var solver = task.cursor();
        if (equationPending && solver instanceof CountDiophantine equation && equation.initialProjection())
            turn.focus(branch.reduction.lower().length);
        if (!solver.step()) {
            if (solver instanceof CountLpSearch lp) lp.publishCuts(branch.modelViews, branch.reduction);
            return Outcome.CONTINUE;
        }
        BigInteger[] point = task.counts();
        boolean impossible = task.infeasible();
        if (point == null && !impossible) {
            var source = task.reducedConflicts();
            if (source != null && !branch.importReducedConflicts(source, source::learnedConflicts))
                return Outcome.CONTINUE;
            if (solver instanceof CountComponents parts && (branch.network != null || branch.networkCandidate))
                branch.componentPartial = parts.partial();
        }
        task.close();
        detach(kind);
        if (point == null) return impossible ? Outcome.CONTRADICTION : Outcome.CONTINUE;
        branch.counts = point;
        return Outcome.CANDIDATE;
    }

    void retire(CountMapping.Archive transfers) {
        for (var task : tasks) if (task != null) {
            if (transfers != null && task.reducedConflicts() != null) transfers.abandon(task.cursor());
            task.close();
        }
        if (capacityProof != null) capacityProof.close();
    }
}
