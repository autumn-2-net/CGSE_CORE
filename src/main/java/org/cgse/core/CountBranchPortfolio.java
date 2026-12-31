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
    enum Outcome { CONTINUE, CANDIDATE, CONTRADICTION }

    private static final CountAlgorithm[] KINDS = CountAlgorithm.values();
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
            // Primary-only operations run inside the primary ticket.
            // Additional separators are registered only for fractional LPs.
            if (kind == CountAlgorithm.DOMAINS || kind == CountAlgorithm.NETWORK ||
                    kind == CountAlgorithm.DIAGRAM || kind == CountAlgorithm.EXACT ||
                    CountSeparation.SERVICES.contains(kind)) continue;
            var ticket = kind == CountAlgorithm.PRIMARY ? queue.add(kind) : queue.add(kind, kind.id);
            tickets[kind.ordinal()] = ticket;
            ticket.ready(false);
        }
    }

    private void ready(CountAlgorithm kind, boolean value) {
        var ticket = tickets[kind.ordinal()];
        if (ticket == null) {
            if (value) tickets[kind.ordinal()] = queue.add(kind, kind.id);
        } else ticket.ready(value);
    }

    void separators(CountSeparation round) {
        for (var kind : CountSeparation.SERVICES) ready(kind, round != null && round.ready(kind));
    }

    private CountCursor cursor(CountAlgorithm kind) {
        var task = tasks[kind.ordinal()];
        return task == null ? null : task.cursor();
    }

    private void register(CountAlgorithm kind, CountCursor.Binding task) {
        if (tasks[kind.ordinal()] != null) {
            task.close();
            throw new IllegalStateException("Duplicate count cursor " + kind);
        }
        tasks[kind.ordinal()] = task;
        ready(kind, true);
    }

    private void reduced(CountAlgorithm kind, CountCursor cursor) {
        register(kind, CountCursor.Binding.reduced(cursor, branch.reduction));
    }

    private void detach(CountAlgorithm kind) {
        tasks[kind.ordinal()] = null;
        ready(kind, false);
    }

    void originalBoolean(CountBoolean search) {
        register(CountAlgorithm.BOOLEAN, CountCursor.Binding.original(search));
    }

    boolean hasOriginalBoolean() {
        var task = tasks[CountAlgorithm.BOOLEAN.ordinal()];
        return task != null && task.original();
    }

    void startBoolean() {
        var r = branch.reduction;
        if (!hasOriginalBoolean() && CountAlgorithm.BOOLEAN.enabled(budget))
            reduced(CountAlgorithm.BOOLEAN, new CountBoolean(r.rows(), r.lower(), r.upper(), budget));
        if (CountAlgorithm.PARTITION.enabled(budget))
            reduced(CountAlgorithm.PARTITION, new CountPartition(r.rows(), r.lower(), r.upper(), budget));
    }

    void startMatching() {
        if (matchingTried) return;
        matchingTried = true;
        var r = branch.reduction;
        if (CountAlgorithm.JOIN.enabled(budget) && CountMeetInMiddle.supports(r.rows(), r.lower(), r.upper(), budget))
            reduced(CountAlgorithm.JOIN, new CountMeetInMiddle(r.rows(), r.lower(), r.upper(), budget));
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
        if (choices.cardinality() != null && CountAlgorithm.CARDINALITY.enabled(budget))
            reduced(CountAlgorithm.CARDINALITY, choices.cardinality());
        if (choices.packing() != null && CountAlgorithm.BINS.enabled(budget))
            reduced(CountAlgorithm.BINS, choices.packing());
        if (budget.proofJournal() == null && CountAlgorithm.STRUCTURE_REPAIR.enabled(budget))
            reduced(CountAlgorithm.STRUCTURE_REPAIR, CountStructureSearch.repair(r.rows(), low, high, budget));
        if (!CountAlgorithm.LP.enabled(budget)) return;
        var lp = CountLpSearch.create(r, branch.model.recipes.size(), budget);
        if (lp != null) {
            register(CountAlgorithm.LP, CountCursor.Binding.original(lp));
            if (branch.modelViews != null) lp.shareRows();
        }
    }

    void startDecomposition() {
        var r = branch.reduction;
        if (CountAlgorithm.COMPONENTS.enabled(budget))
            reduced(CountAlgorithm.COMPONENTS, new CountComponents(r.rows(), r.lower(), r.upper(), budget));
        if (!CountAlgorithm.SEPARATOR.enabled(budget)) return;
        var separator = new CountSeparator(r.rows(), r.lower(), r.upper(), budget);
        // Own the cursor even if preparing the recipient view is interrupted.
        reduced(CountAlgorithm.SEPARATOR, separator);
        if (branch.viewSearch != null && branch.viewSearch.adopt(r, separator)) detach(CountAlgorithm.SEPARATOR);
    }

    void startFaces() {
        var r = branch.reduction;
        if (CountAlgorithm.FACES.enabled(budget))
            reduced(CountAlgorithm.FACES, new CountQuickSolve.SourceFaces(r.rows(), r.lower(), r.upper(), budget));
        if (CountAlgorithm.PACKING.enabled(budget))
            reduced(CountAlgorithm.PACKING, new CountPacking(r.rows(), r.lower(), r.upper(), budget));
        startJump();
    }

    void startJump() {
        if (jumpStarted || !CountAlgorithm.JUMP.enabled(budget)) return;
        jumpStarted = true;
        var r = branch.reduction;
        if (branch.viewSearch != null && branch.viewSearch.ownsJump(r)) return;
        reduced(CountAlgorithm.JUMP, new CountJump(r.rows(), r.lower(), r.upper(), budget, null));
    }

    void startScale() {
        var r = branch.reduction;
        if (CountAlgorithm.SCALE.enabled(budget))
            reduced(CountAlgorithm.SCALE, new CountScale(r.rows(), r.lower(), r.upper(), budget));
    }

    void startRepair(ExactRational[] point, ExactRational[] alternative) {
        var r = branch.reduction;
        if (CountAlgorithm.ROUNDING.enabled(budget))
            reduced(CountAlgorithm.ROUNDING, new CountRepairPortfolio(r.rows(), r.lower(), r.upper(), point, alternative, budget));
    }

    CountRepairPortfolio repair() { return (CountRepairPortfolio) cursor(CountAlgorithm.ROUNDING); }

    void startCapacities(CountCongruence proof) {
        if (!CountAlgorithm.CAPACITIES.enabled(budget)) {
            proof.close();
            return;
        }
        capacityProof = proof;
        ready(CountAlgorithm.CAPACITIES, true);
    }

    void startEquation() {
        var r = branch.reduction;
        if (CountAlgorithm.EQUATION.enabled(budget))
            reduced(CountAlgorithm.EQUATION, new CountDiophantine(r.rows(), r.lower(), r.upper(), budget));
        equationPending = true;
    }

    boolean finiteProbing() {
        return cursor(CountAlgorithm.JOIN) instanceof CountMeetInMiddle join && join.probing() ||
                cursor(CountAlgorithm.SCALE) instanceof CountScale scale && scale.finiteProbing();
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
        boolean projecting = equationPending && cursor(CountAlgorithm.EQUATION) instanceof CountDiophantine equation &&
                !equation.enumerating() && (views || cursor(CountAlgorithm.LP) != null ||
                cursor(CountAlgorithm.CARDINALITY) != null || cursor(CountAlgorithm.BINS) != null ||
                cursor(CountAlgorithm.STRUCTURE_REPAIR) != null || cursor(CountAlgorithm.JOIN) != null);
        ready(CountAlgorithm.PRIMARY, !branch.companionsOnly && branch.separation == null && !projecting);
        ready(CountAlgorithm.VIEWS, views);
        ready(CountAlgorithm.RECOVERY, recovering);
        ready(CountAlgorithm.FAILURE, branch.failureNeighborhood != null && !branch.failureProposal());
        return queue.select();
    }

    Outcome step(CountAlgorithm kind, AnytimeQueue.Turn turn) {
        if (kind == CountAlgorithm.CAPACITIES) {
            turn.focus();
            if (!capacityProof.step()) return Outcome.CONTINUE;
            boolean impossible = capacityProof.infeasible();
            capacityProof.close();
            capacityProof = null;
            ready(kind, false);
            if (impossible) budget.algorithmEvent(AlgorithmEvent.PROOF);
            return impossible ? Outcome.CONTRADICTION : Outcome.CONTINUE;
        }
        var task = tasks[kind.ordinal()];
        var solver = task.cursor();
        if (equationPending && solver instanceof CountDiophantine equation && equation.initialProjection())
            turn.focus(branch.reduction.lower().length);
        if (task.advance(budget) != TaskState.FINISHED) {
            if (solver instanceof CountLpSearch lp) lp.publishCuts(branch.modelViews, branch.reduction);
            return Outcome.CONTINUE;
        }
        BigInteger[] point = task.counts();
        boolean impossible = task.infeasible();
        if (point == null && !impossible) {
            var source = task.reducedConflicts();
            if (source != null && !branch.importReducedConflicts(source, source::learnedConflicts))
                return Outcome.CONTINUE;
            if (solver instanceof CountComponents parts && (branch.network != null || branch.networkProposal()))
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
