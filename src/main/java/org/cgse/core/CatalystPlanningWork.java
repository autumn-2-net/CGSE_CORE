// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** Optional acceleration is bounded by stock and materials, never a requirement to fill the cap. */
public final class CatalystPlanningWork<K> implements PlanningScheduler.Work<GraphPlan<K>> {

    private final CatalystPolicy policy;
    private final Function<CatalystPolicy, GraphPlanningWork<K>> factory;
    private final PlanningBudget budget;
    private final long started = System.nanoTime();
    private GraphPlanningWork<K> current;
    private GraphPlan<K> best, result, preview, pending;
    private RefillPreviewSelection<K> previewSelection;
    private RefillPublication<K> publication;
    private RefillBoundaryDiagnostics.Pending<K> previewView;
    private RefillBoundaryDiagnostics<K> display;
    private int extra, low, high, attempts = 1;
    private boolean first = true, baseline, minimum, inventoryProof;

    public CatalystPlanningWork(CatalystPolicy policy, PlanningBudget budget, Function<CatalystPolicy, GraphPlanningWork<K>> factory) {
        this.policy = policy;
        this.budget = budget;
        this.factory = factory;
        extra = policy.maxExtraCopies();
        current = trial(policy);
    }

    private GraphPlanningWork<K> trial(CatalystPolicy selected) {
        var work = factory.apply(selected);
        return policy.parallelism() == 1 ? work : work.deferRefillView();
    }

    @Override
    public boolean advance(PlanningScheduler.Slice slice) {
        if (display != null) return stepDisplay();
        return result != null || (pending != null || current.advance(slice)) && consume();
    }

    public boolean step() {
        if (display != null) return stepDisplay();
        return result != null || (pending != null || current.step()) && consume();
    }

    private boolean consume() {
        if (pending == null) {
            pending = current.result();
            inventoryProof |= current.originalProofComplete();
            budget.note("catalysts", "attempt=" + attempts + "; extra=" + extra + "; minimum=" + minimum + "; result=" + pending.result());
            if (PlanRetention.preview(pending)) {
                if (preview == null) preview = pending;
                else previewSelection = new RefillPreviewSelection<>(preview, pending, budget);
            }
        }
        if (previewSelection != null) {
            if (!previewSelection.step()) return false;
            // These are completed jobs for the same request. The catalyst
            // policy orders incomparable choices but cannot discard an
            // alternative merely because it needs more stock on one key.
            var previous = preview;
            // Both primary words are fully checked. Commit the per-key
            // comparison before merging alternatives, which may yield.
            preview = previewSelection.result();
            publication = new RefillPublication<>(preview, preview == previous ? pending : previous, budget);
            previewSelection = null;
        }
        if (publication != null) {
            if (!publication.step()) return false;
            preview = publication.result();
            publication.close();
            publication = null;
        }
        GraphPlan<K> candidate = pending;
        pending = null;
        // Publication may copy a bill to attach alternatives. Its immutable
        // execution word still identifies the trial whose sources it uses.
        if (preview != null && preview.steps() == candidate.steps()) {
            if (previewView != null) previewView.close();
            previewView = current.takeRefillView();
        }
        if (switch (candidate.result()) {
            case TIMEOUT, SEARCH_LIMIT, MEMORY_LIMIT, GRAPH_LIMIT, QUEUE_LIMIT -> true;
            default -> false;
        }) {
            if (best == null) return finish(withPreview(candidate));
            publish(best, true);
            return true;
        }
        // A hard stop during an optional bill cannot undo a completed
        // inventory proof. Do not start a new trial on the exhausted account.
        if (candidate.result() == GraphPlan.Result.INFEASIBLE && current.requestStop() != null &&
                current.originalProofComplete()) return finish(withPreview(candidate));
        if (minimum) return finish(withPreview(candidate));
        if (first) {
            first = false;
            if (candidate.feasible() || policy.parallelism() == 1) return finish(candidate);
            if (PlanRetention.preview(candidate) && current.independentSupply()) {
                budget.note("catalysts", "policy_independent_supply");
                return finish(candidate);
            }
            high = extra - 1;
            if (extra > 0) {
                baseline = true;
                next(0);
            } else minimum();
            return false;
        }
        if (baseline) {
            baseline = false;
            if (!candidate.feasible()) {
                minimum();
                return false;
            }
            best = candidate;
            low = 0;
        } else if (candidate.feasible()) {
            best = candidate;
            low = extra;
        } else high = extra - 1;
        if (low >= high) return finish(best);
        // At most 12 bounded refinements. All trials share the original request
        // budget and preserve the last independently verified feasible plan.
        next(low + (high - low + 1) / 2);
        return false;
    }

    PlanningBudget.Limit requestStop() { return current.requestStop(); }
    boolean originalProofComplete() { return inventoryProof && result != null && !result.feasible(); }

    private GraphPlan<K> withPreview(GraphPlan<K> plan) {
        if (plan.feasible() || preview == null) return plan;
        if (plan != preview) budget.note("catalysts", "retained_refill; missing_keys=" + preview.missingExact().size());
        return preview;
    }

    private void next(int limit) {
        current.close();
        extra = limit;
        attempts++;
        current = trial(new CatalystPolicy(policy.parallelism(), limit));
    }

    private void minimum() {
        current.close();
        minimum = true;
        attempts++;
        current = trial(CatalystPolicy.MINIMAL);
    }

    private boolean finish(GraphPlan<K> plan) {
        publish(plan, false);
        if (previewView == null || !PlanRetention.preview(plan)) return true;
        display = previewView.select(result);
        return false;
    }

    private boolean stepDisplay() {
        if (!display.step()) return false;
        result = display.result();
        closeDisplay();
        return true;
    }

    private void closeDisplay() {
        if (display != null) { display.close(); display = null; }
        if (previewView != null) { previewView.close(); previewView = null; }
    }

    private void publish(GraphPlan<K> plan, boolean interruptedAcceleration) {
        if (attempts == 1 && !interruptedAcceleration) { result = plan; return; }
        // Only the chosen trial owns these seed bounds. The separate policy
        // search may still be open even when its physical plan is certified.
        var reason = interruptedAcceleration ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : plan.result();
        result = plan.reported(reason, budget.nodes(), System.nanoTime() - started)
                .withSeedOptimality(plan.seedOptimality()).withAlternatives(plan.alternatives());
    }

    @Override
    public GraphPlan<K> limited(PlanningBudget.Exhausted limit) {
        if (display != null) result = display.result();
        closeDisplay();
        if (result != null) return result;
        if (budget.requestCancelled()) throw new CancellationException("Graph planning cancelled");
        // The previous affordable policy remains available until the current
        // higher policy independently certifies its own execution word.
        var candidate = pending == null ? current.limited(limit) : pending;
        inventoryProof |= current.originalProofComplete();
        if (budget.requestCancelled()) throw new CancellationException("Graph planning cancelled");
        if (best == null) publish(withPreview(candidate), false);
        else {
            boolean stronger = extra > low && candidate.feasible() && candidate.amount() == best.amount()
                    && candidate.target().equals(best.target()) && candidate.preserveSeeds() == best.preserveSeeds();
            publish(stronger ? candidate : best, true);
        }
        return result;
    }

    @Override
    public CompletableFuture<?> waitingFor() {
        return result == null ? current.waitingFor() : null;
    }

    @Override
    public void close() {
        closeDisplay();
        current.close();
        pending = null;
        previewSelection = null;
        if (publication != null) publication.close();
        publication = null;
        preview = null;
    }

    @Override
    public GraphPlan<K> result() {
        if (result == null || display != null) throw new IllegalStateException("Catalyst search is incomplete");
        return result;
    }
}
