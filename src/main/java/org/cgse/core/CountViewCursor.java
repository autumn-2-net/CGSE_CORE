// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * One resumable algorithm on one immutable coordinate system. Only the
 * originating cursor consumes its own bound, conflict and cut revisions.
 * The caller owns ticket lifetime, candidate restoration and proof scope.
 */
class CountViewCursor {

    enum Engine {
        LCG,
        RESOURCE_FLOW,
        TRANSPORT,
        INTEGER_LP,
        INTEGER_LP_HINT,
        PB,
        LOCKS,
        JUMP,
        FINITE,
        MITM,
        GROUPED_PARTITION,
        RATIO_PARAMETERS,
        PRICED_TABLE,
        TIGHT_FACE,
        RELAXATION_NEIGHBORHOOD,
        PACKING_CORE("count_packing_core"),
        POPULATION("count_packing_population"),
        EQUALITY_SUPPORT,
        EQUALITY_DOMAINS,
        EQUALITY_MESSAGE;

        final String id;

        Engine() { id = "count_view_" + name().toLowerCase(Locale.ROOT); }
        Engine(String id) { this.id = id; }

        boolean enabled(PlanningBudget budget) { return budget.algorithmEnabled(id); }

        boolean provesInfeasibility() {
            return this == LCG || this == INTEGER_LP || this == PB || this == LOCKS || this == RESOURCE_FLOW ||
                    this == FINITE || this == MITM;
        }
    }

    final CountModelViews.View view;
    final Engine engine;
    private CountCursor cursor;
    int lpFocus = -1;
    boolean covering;
    LpPoint proposal;
    CountIntegerLpLearning probe;
    CountModelViews.Domains probeDomains;
    private long publishedRoots;
    private long deliveredRoots, readingRoots;
    private CountFactCursor liveBounds;
    private CountModelViews.BoundCursor importedBounds;
    private final CountFactCursor publishedConflicts = new CountFactCursor(), importedConflicts = new CountFactCursor();
    private final CountFactCursor importedCuts = new CountFactCursor(), publishedCuts = new CountFactCursor();
    private CountModelViews.Domains scope;

    boolean integerJump;

    CountViewCursor(CountModelViews.View view, Engine engine) {
        this.view = view;
        this.engine = engine;
    }

    void trimLocks(long bytes, PlanningBudget.Pressure level) {
        if (engine == Engine.LOCKS && cursor instanceof CountLcg solver) solver.trimLockScores(bytes, level);
    }

    CountCursor cursor() { return cursor; }

    void attach(CountContinuation continuation) {
        if (cursor != null) throw new IllegalStateException("View already has a search");
        cursor = continuation;
    }

    /** Yield only after a productive setup or delivery used the grant.
     * A parked reader must leave the solver free to run on its current facts. */
    TaskState resume(CountModelViews models, PlanningBudget budget, BigInteger[] initial) {
        if (proposal != null || probe != null || cursor instanceof CountContinuation) return TaskState.RUNNABLE;
        long start = budget.threadTicks();
        var domains = cursor == null ? models.domains(view) : null;
        if (domains != null && domains.version() > 0)
            budget.note("count_view_facts", "destination=" + view.name() + "; engine=" + engine + "; imported_version=" + domains.version());
        if (engine == Engine.TRANSPORT) {
            cursor = new CountTransit(view.rows(), domains.lower(), domains.upper(), view.shape().terms(), budget);
        } else if (engine == Engine.RESOURCE_FLOW) {
            covering = true; // An infeasible relaxation excludes the view.
            cursor = new CountNetwork(view.rows(), domains.lower(), domains.upper(), budget,
                    view.shape().resourceRow());
        } else if (engine == Engine.FINITE) {
            covering = true;
            cursor = new CountSeparator(view.rows(), domains.lower(), domains.upper(), budget);
        } else if (engine == Engine.MITM) {
            covering = true;
            cursor = new CountMeetInMiddle(view.rows(), domains.lower(), domains.upper(), budget);
        } else if (engine == Engine.PB) {
            var cdcl = (CountCdcl) cursor;
            if (cdcl == null) {
                cdcl = new CountCdcl(view.rows(), domains.lower(), domains.upper(), budget,
                        CountCdcl.Branching.ACTIVITY, models.source(view));
                cursor = cdcl;
                scope = domains.version() == 0 ? domains : cdcl.conflictScope(domains.version());
                if (spent(budget, start)) return TaskState.YIELDED;
            }
            int imported = models.importConflicts(view, importedConflicts, this, cdcl);
            if (imported > 0) budget.note("count_view_conflicts", "destination=" + view.name() + "; engine=" + engine + "; imported=" + imported);
        } else if (engine == Engine.JUMP) {
            if (cursor == null) cursor = new CountJump(view.rows(), domains.lower(), domains.upper(), budget, initial);
            else if (cursor instanceof CountJump jump && jump.paused()) jump.resume();
        } else {
            var solver = (CountLcg) cursor;
            if (solver == null) {
                solver = new CountLcg(view, domains, budget, models.source(view),
                        engine == Engine.LCG && view == models.original());
                cursor = solver;
                scope = domains.version() == 0 ? domains : solver.conflictScope(domains.version());
                deliveredRoots = domains.version();
                if (models.sharesCuts(view)) solver.shareRows();
                if (engine == Engine.LOCKS) solver.lockBranching();
                if (engine == Engine.INTEGER_LP) solver.integerRelaxation(lpFocus);
                if (spent(budget, start)) return TaskState.YIELDED;
            }
            if (budget.proofJournal() != null) {
                if (importedBounds == null) {
                    importedBounds = new CountModelViews.BoundCursor();
                    importedBounds.bind(models, view, solver, false);
                }
                int bounds = models.importProofBounds(view, importedBounds, solver);
                if (bounds > 0) budget.note("count_view_facts", "destination=" + view.name() + "; engine=" + engine + "; certified_bounds=" + bounds);
                if (spent(budget, start)) return TaskState.YIELDED;
            }
            int imported = models.importConflicts(view, importedConflicts, this, solver);
            if (imported > 0) budget.note("count_view_conflicts", "destination=" + view.name() + "; engine=" + engine + "; imported=" + imported);
            if (spent(budget, start)) return TaskState.YIELDED;
            int linear = models.importCuts(view, importedCuts, this, solver);
            if (linear > 0) budget.note("count_view_cuts", "destination=" + view.name() + "; engine=" + engine + "; imported=" + linear);
            if (deliveredRoots < models.boundVersion() && solver.acceptsLiveBounds()) {
                if (spent(budget, start)) return TaskState.YIELDED;
                int bounds = transferRootBounds(budget, models, solver);
                if (bounds > 0) budget.note("count_view_facts", "destination=" + view.name() + "; engine=" + engine + "; live_bounds=" + bounds);
            }
        }
        return spent(budget, start) ? TaskState.YIELDED : TaskState.RUNNABLE;
    }

    private static boolean spent(PlanningBudget budget, long start) {
        return budget.yieldRequested() && budget.threadTicks() != start;
    }

    void publish(CountModelViews models) {
        long priorRoots = models.boundVersion();
        if (cursor instanceof CountLcg solver && !infeasible() &&
                solver.rootVersion() > publishedRoots &&
                solver.publishRoots(models, view, publishedRoots)) {
            publishedRoots = solver.rootVersion();
            if (deliveredRoots == priorRoots) deliveredRoots = models.boundVersion();
            if (importedBounds != null) importedBounds.published(priorRoots, models.boundVersion());
        }
        if (cursor instanceof CountNetwork flow) flow.publishBounds(models, view);
        if (scope != null && cursor instanceof CountCursor.Learning source) {
            var learned = source.learnedConflicts();
            if (!learned.isEmpty()) models.publishConflicts(view, scope, learned, publishedConflicts, this);
        }
        if (cursor instanceof CountLcg solver) models.publishCuts(view, solver.sharedRows(), publishedCuts, this);
        else if (cursor instanceof CountPackingCore core) models.publishCuts(view, core.sharedRows(), publishedCuts, this);
    }

    /** Only this retained solver can consume the owning view's roots.
     * A partial scan never acknowledges a publication that came later. */
    private int transferRootBounds(PlanningBudget budget, CountModelViews models, CountLcg solver) {
        if (deliveredRoots >= models.boundVersion() || budget.proofJournal() != null || !models.sharesBounds(view)) return 0;
        int sides = 2 * models.original().lower().length;
        if (liveBounds == null) liveBounds = new CountFactCursor();
        liveBounds.bind(models, view, solver, false);
        if (!liveBounds.ready(sides, budget)) return 0;
        if (liveBounds.next == 0) readingRoots = models.boundVersion();
        int count = 0;
        int first = liveBounds.next;
        for (; liveBounds.next < sides; liveBounds.advance()) {
            // One complete side survives even a tiny turn. A publication
            // concurrent with this pass keeps its own pending version.
            if (!solver.acceptsLiveBounds() || liveBounds.next != first && budget.yieldRequested()) return count;
            int side = models.nextBoundSide(liveBounds.next);
            if (side < 0) break;
            liveBounds.next = side;
            budget.charge(1);
            var endpoint = models.changedBound(view, side);
            if (endpoint == null) continue;
            if (solver.learnBound(endpoint, liveBounds)) count++;
            if (liveBounds.waiting()) return count;
        }
        deliveredRoots = readingRoots;
        liveBounds.next = 0;
        return count;
    }

    /** A point on exactly one owning view. A partial point may seed a jump.
     * Even a point satisfying all its rows must be restored and checked. */
    record LpPoint(CountModelViews.View view, BigInteger[] point, long bytes, boolean satisfiesRows) {}

    LpPoint assessPoint(BigInteger[] suggested, PlanningBudget budget, boolean allowHint) {
        var domains = probeDomains;
        if (suggested == null || suggested.length != domains.size()) return null;
        long bytes = 256L + 8L * suggested.length;
        for (int i = 0; i < suggested.length; i++) {
            budget.charge(1);
            var value = suggested[i] == null ? domains.lower(i) : suggested[i];
            bytes += 48L + (value.bitLength() + 7L) / 8;
        }
        if (!budget.tryReserve(bytes)) return null;
        try {
            var point = suggested.clone();
            boolean moved = false;
            for (int i = 0; i < point.length; i++) {
                budget.charge(1);
                if (point[i] == null) point[i] = domains.lower(i);
                else moved |= !point[i].equals(domains.lower(i));
                if (point[i].compareTo(domains.lower(i)) < 0 ||
                        domains.upper(i) != null && point[i].compareTo(domains.upper(i)) > 0) return null;
            }
            boolean feasible = satisfiesRows(point, budget);
            if (!feasible && (!allowHint || !moved || view.semantics() != CountModelViews.Semantics.EQUIVALENT))
                return null;
            var retained = new LpPoint(view, point, bytes, feasible);
            bytes = 0;
            return retained;
        } finally { budget.release(bytes); }
    }

    private boolean satisfiesRows(BigInteger[] point, PlanningBudget budget) {
        for (var row : view.rows()) {
            budget.charge(1);
            var total = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) {
                budget.charge(1);
                var value = point[term.getKey()];
                budget.operation(PlanningBudget.Operation.INTEGER, Math.max(value.bitLength(), term.getValue().bitLength()));
                total = total.add(value.multiply(term.getValue()));
            }
            if (total.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    void release(PlanningBudget budget) {
        if (probe != null) probe.close();
        probe = null;
        probeDomains = null;
        if (cursor != null) cursor.close();
        cursor = null;
        if (proposal != null) budget.release(proposal.bytes());
        proposal = null;
        liveBounds = null;
        importedBounds = null;
        scope = null;
        covering = false;
    }

    boolean step() { return proposal != null || cursor.step(); }

    long progress() { return cursor == null ? 0 : cursor.progress(); }

    BigInteger[] counts() {
        if (proposal != null) return proposal.point();
        return cursor == null ? null : cursor.counts();
    }

    boolean infeasible() {
        // An adopted continuation has to cover the selected view. A
        // proposal on a restricted face cannot close that view.
        if (cursor instanceof CountContinuation)
            return covering && cursor instanceof CountContinuation.WithProof proof && proof.infeasible();
        return cursor instanceof CountCursor.Proving proof && proof.infeasible();
    }
}
