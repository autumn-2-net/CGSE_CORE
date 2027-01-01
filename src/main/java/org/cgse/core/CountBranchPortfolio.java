// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;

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
    private int openCursors;
    private CountParameterSearch parameters;
    private AnytimeQueue.Ticket parameterTicket;
    private CountCongruence capacityProof;
    private boolean compiled, jumpStarted, domainPending;
    boolean equationPending;

    CountBranchPortfolio(IntegerCountBranch<?> branch) {
        this.branch = branch;
        budget = branch.budget;
        queue = new AnytimeQueue(budget);
        // Preserve the first-tie declaration order without counting potential
        // algorithms as jobs. The primary slot only routes to the active leaf.
        for (var kind : KINDS) {
            if (kind == CountAlgorithm.EXACT || CountSeparation.SERVICES.contains(kind)) continue;
            tickets[kind.ordinal()] = queue.dormant(kind, kind == CountAlgorithm.PRIMARY ? null : kind.id);
        }
    }

    // Register only admitted cursors. A temporarily blocked cursor keeps
    // its instance; permanent withdrawal ends both its lease and wait clock.
    private void ready(CountAlgorithm kind, boolean value) {
        var ticket = tickets[kind.ordinal()];
        if (ticket != null) ticket.ready(value);
        else if (value) tickets[kind.ordinal()] = queue.add(kind, kind.id);
    }

    void finish(CountAlgorithm kind) {
        var ticket = tickets[kind.ordinal()];
        if (ticket != null) ticket.finish();
        tickets[kind.ordinal()] = null;
    }

    void separators(CountSeparation round) {
        for (var kind : CountSeparation.SERVICES) {
            if (round != null && round.ready(kind)) ready(kind, true);
            else finish(kind);
        }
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
        openCursors++;
        ready(kind, true);
    }

    private void reduced(CountAlgorithm kind, CountCursor cursor) {
        register(kind, CountCursor.Binding.reduced(cursor, branch.reduction));
    }

    private void offer(CountAlgorithm kind, CountCursor.Factory factory) {
        if (kind.enabled(budget)) register(kind, CountCursor.Binding.deferred(branch.reduction, factory));
    }

    private void detach(CountAlgorithm kind) {
        tasks[kind.ordinal()] = null;
        openCursors--;
        finish(kind);
    }

    void originalBoolean(CountBoolean search) {
        register(CountAlgorithm.BOOLEAN, CountCursor.Binding.original(search));
    }

    // Original coordinates are available before a reduction, even when
    // propagation cannot establish an upper bound on every recipe. Keep
    // the same ticket when the other views join this branch later.
    void parameters(CountParameterSearch next) {
        var engine = CountViewCursor.Engine.RATIO_PARAMETERS;
        if (parameters != null) throw new IllegalStateException("Duplicate ratio projection");
        if (!CountAlgorithm.VIEWS.enabled(budget) || !engine.enabled(budget)) {
            next.close();
            return;
        }
        parameterTicket = queue.add(engine, engine.id);
        if (!branch.seeksWitness()) parameterTicket.ready(false);
        parameters = next;
    }

    CountRatioForest.Proposal advanceParameters() {
        if (!parameters.checkedStep(branch.linearConstraints)) return null;
        var result = parameters.result();
        if (result != null) CountCursor.produced(result.counts(), budget, parameterTicket);
        parameters.close();
        parameters = null;
        parameterTicket.finish();
        parameterTicket = null;
        return result;
    }

    boolean hasOriginalBoolean() {
        var task = tasks[CountAlgorithm.BOOLEAN.ordinal()];
        return task != null && task.original();
    }

    void startBoolean() {
        if (!hasOriginalBoolean()) offer(CountAlgorithm.BOOLEAN, CountBoolean::new);
        offer(CountAlgorithm.PARTITION, CountPartition::new);
        if (branch.current.isEmpty()) {
            domainPending = CountAlgorithm.DOMAINS.enabled(budget);
            offerDomain();
            offer(CountAlgorithm.DIAGRAM, CountDecisionDiagram::new);
        }
    }

    // A live search on an equivalent domain can return a point, a proof or
    // neither. In the last case keep the order encoding available. An
    // unrelated proposal or a deferred allocation cannot stand in for it.
    private void offerDomain() {
        if (!domainPending || branch.viewSearch != null && branch.viewSearch.ownsDomainSearch()) return;
        domainPending = false;
        offer(CountAlgorithm.DOMAINS, CountDomainSearch::new);
    }

    boolean startCompiled() {
        if (compiled) return true;
        var r = branch.reduction;
        // Shape and matching admission consume the same immutable rows.
        // Register peers only after the final endpoint and row are known.
        boolean join = CountAlgorithm.JOIN.enabled(budget);
        var scan = branch.modelViews != null || join ? r.scanShape(join) : null;
        if (scan != null) {
            long started = budget.threadTicks();
            boolean done = scan.step(budget, true);
            if (branch.viewSearch != null) branch.viewSearch.commonSince(started);
            if (!done) return false;
        }
        compiled = true;
        var low = r.lower();
        var high = r.upper();
        if (scan != null && scan.matching())
            reduced(CountAlgorithm.JOIN, new CountMeetInMiddle(r.rows(), low, high, budget));
        var choices = CountStructureSearch.choices(r.rows(), low, high, budget);
        if (choices.cardinality() != null && CountAlgorithm.CARDINALITY.enabled(budget))
            reduced(CountAlgorithm.CARDINALITY, choices.cardinality());
        if (choices.packing() != null && CountAlgorithm.BINS.enabled(budget))
            reduced(CountAlgorithm.BINS, choices.packing());
        var repair = choices.repair();
        if (budget.proofJournal() == null && repair != null && repair.enabled(budget))
            reduced(repair, CountStructureSearch.repair(repair, r.rows(), low, high, budget));
        if (!CountAlgorithm.LP.enabled(budget) || scan != null && !scan.mayUseWeightedLp()) return !budget.yieldRequested();
        var lp = CountLpSearch.create(r, branch.model.recipes.size(), budget);
        if (lp != null) {
            register(CountAlgorithm.LP, CountCursor.Binding.original(lp));
            if (branch.modelViews != null) lp.shareRows();
        }
        return !budget.yieldRequested();
    }

    void startStructural() {
        var r = branch.reduction;
        offer(CountAlgorithm.SCALE, CountScale::new);
        offer(CountAlgorithm.GROUPS, CountGroups::new);
        offer(CountAlgorithm.NETWORK, (rows, low, high, budget) -> new CountNetwork(rows, low, high, budget)
                .minimize(Arrays.stream(r.objective(branch.model.objective(true)))
                        .map(BigInteger::negate).toArray(BigInteger[]::new)));
        if (CountAlgorithm.COMPONENTS.enabled(budget))
            register(CountAlgorithm.COMPONENTS, CountCursor.Binding.deferred(r, CountComponents::new));
        else startConditioning(null);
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

    // The partial vector is optional guidance for conditioning only.
    // A restricted-box miss never excludes a point in the parent domain.
    private void startConditioning(CountComponents source) {
        if (!CountAlgorithm.CONDITIONING.enabled(budget)) return;
        var partial = source == null ? null : source.partial();
        register(CountAlgorithm.CONDITIONING, CountCursor.Binding.deferred(branch.reduction,
                (rows, lower, upper, budget) -> new CountConditioning(rows, lower, upper, partial, budget)));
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
        return domainPending || capacityProof != null || openCursors != 0 ||
                parameters != null && branch.seeksWitness();
    }

    AnytimeQueue.Ticket select(boolean recovering) {
        if (parameterTicket != null) parameterTicket.ready(branch.seeksWitness());
        if (domainPending) offerDomain();
        boolean views = branch.viewSearch != null && branch.viewSearch.resumable();
        // Expanding faces during symbolic projection duplicates the same
        // reduced domain. Defer expansion only while another independent
        // search is live, and release it before enumeration starts.
        boolean projecting = equationPending && (views || openCursors > 1) &&
                cursor(CountAlgorithm.EQUATION) instanceof CountDiophantine equation && !equation.enumerating();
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
            finish(kind);
            if (impossible) budget.algorithmEvent(AlgorithmEvent.PROOF);
            return impossible ? Outcome.CONTRADICTION : Outcome.CONTINUE;
        }
        var task = tasks[kind.ordinal()];
        if (equationPending && task.cursor() instanceof CountDiophantine equation && equation.initialProjection())
            turn.focus(branch.reduction.variables());
        var state = task.advance(budget);
        var solver = task.cursor();
        if (state != TaskState.FINISHED) {
            task.report(turn, true);
            if (solver instanceof CountLpSearch lp) lp.publishCuts(branch.modelViews, branch.reduction);
            return Outcome.CONTINUE;
        }
        BigInteger[] point = task.counts();
        boolean impossible = task.infeasible();
        if (point == null && !impossible) {
            var source = task.reducedConflicts();
            if (source != null && !branch.importReducedConflicts(source, source::learnedConflicts))
                return Outcome.CONTINUE;
            if (solver instanceof CountComponents parts) startConditioning(parts);
        }
        task.close();
        detach(kind);
        if (point == null) return impossible ? Outcome.CONTRADICTION : Outcome.CONTINUE;
        branch.counts = point;
        return Outcome.CANDIDATE;
    }

    void retire(CountMapping.Archive transfers) {
        queue.finish();
        if (parameters != null) parameters.close();
        for (var task : tasks) if (task != null) {
            if (transfers != null && task.reducedConflicts() != null) transfers.abandon(task.cursor());
            task.close();
        }
        if (capacityProof != null) capacityProof.close();
    }
}
