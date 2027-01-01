// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Search siblings for an already funded, published execution word. Each owns
 * a resumable transform, assembly and physical check. Only the coordinator
 * replaces the current parent. A worker can publish a checked improvement
 * before a sibling hits the order limit.
 */
final class ProgramPortfolio<K> implements AutoCloseable {
    private enum Move {
        FACTOR("graph.program.factor"), TRIM("graph.program.trim"), ORDER("graph.program.order");
        final String id;
        Move(String id) { this.id = id; }
    }
    private final PlanningBudget budget;
    private final GraphCompiler<K> compiler;
    private final PlanChannel<K> outcomes;
    private final Map<K, Long> stock, mandatory;
    private final Set<K> external;
    private final boolean force;
    private final long started;
    private final CatalystPolicy policy;
    private final AnytimeQueue queue;
    private final AnytimeQueue.Ticket primary;
    private final EnumMap<Move, Trial> trials = new EnumMap<>(Move.class);
    private final EnumSet<Move> enabled = EnumSet.noneOf(Move.class);
    private final EnumSet<Move> pending = EnumSet.noneOf(Move.class);
    private GraphPlan<K> root, parent;
    private volatile GraphPlan<K> best;
    private ReceiptOptions<K> options, lastOptions;
    private RefillPublication<K> reconciliation;
    private boolean sealed;
    private boolean limited;
    private Move winner;
    private ProgramIndex<K> index;
    private AnytimeQueue.Ticket indexing;
    private long size;
    private PlanningWave wave;
    private volatile boolean retired;
    private long retained;

    ProgramPortfolio(PlanningBudget budget, GraphCompiler<K> compiler, PlanChannel<K> outcomes,
                     Map<K, Long> stock, Set<K> external, Map<K, Long> mandatory,
                     boolean force, CatalystPolicy policy, long started) {
        this.budget = budget;
        this.compiler = compiler;
        this.outcomes = outcomes;
        this.stock = stock;
        this.external = external;
        this.mandatory = mandatory;
        this.force = force;
        this.policy = policy;
        this.started = started;
        queue = new AnytimeQueue(budget);
        primary = queue.add(this, "graph.search");
        for (var move : Move.values()) {
            if (move == Move.ORDER && compiler.mode() != GraphMode.FULL) continue;
            if (budget.algorithmEnabled(move.id)) enabled.add(move);
        }
    }

    static boolean applicable(GraphPlan<?> plan) {
        if (!PlanRetention.usable(plan)) return false;
        // With each output first written exactly once before every use,
        // reverse flow already requires every firing, the word cannot repeat
        // a recipe and there is no feedback edge for a new order.
        if (plan.executionShape() != null && plan.executionShape().ordered()) return false;
        return !(plan.steps() instanceof PlanStep.Batch);
    }

    PlanningWave pendingWave() { return wave; }
    CompletableFuture<?> waitingFor() { return PlanningWave.observe(wave); }

    /** A proof of an objective on an old word must not move to a new one. */
    private static boolean certified(GraphPlan<?> plan) {
        return plan.seedOptimality() != null || plan.refillOptimality() != null;
    }

    // The comparison and physical replay paid for exactly this replacement.
    // A different plan, even one with a similar bill, needs its own comparison.
    boolean superseded(GraphPlan<K> plan) {
        return plan != null && best != root && !PlanRetention.sameWitness(plan, best) && !certified(plan) &&
                (PlanRetention.sameWitness(plan, root) || PlanRetention.sameWitness(plan, parent));
    }

    GraphPlan<K> retained(GraphPlan<K> plan) {
        if (sealed || reconciliation != null || best == null || best == root || plan == null) return plan;
        boolean incumbent = PlanRetention.sameWitness(plan, best);
        boolean predecessor = superseded(plan);
        if (incumbent || predecessor) remember(plan);
        if (incumbent) return withOptions(plan);
        if (best.status().executable() && !plan.status().executable()) return withOptions(best);
        return predecessor ? decorate(best, plan) : plan;
    }

    // Live notifications can be partial or interrupted. At the barrier
    // all sibling words have been checked, but their provisional union
    // may contain overlapping snapshots. Use the ordinary metered frontier
    // once. Never feed the completed archive back into the live union.
    GraphPlan<K> deliver(GraphPlan<K> owner) {
        if (sealed) return owner;
        if (!idle()) throw new IllegalStateException("Program edits still active");
        if (reconciliation == null) {
            var proposal = retained(owner);
            if (proposal == owner || !PlanRetention.preview(proposal) || proposal.alternativesCompared()) {
                sealed = true;
                return proposal;
            }
            reconciliation = RefillPublication.reconcile(proposal, budget);
        }
        try (var comparison = budget.algorithm("graph.program.archive")) {
            if (!reconciliation.step()) return null;
        }
        var paid = reconciliation.result();
        if (limited) paid = paid.withLimitedAlternatives();
        if (PlanRetention.sameWitness(paid, best)) budget.inherit(paid, best);
        reconciliation.close();
        reconciliation = null;
        sealed = true;
        return paid;
    }

    GraphPlan<K> pendingArchive() {
        return reconciliation == null ? null : reconciliation.result();
    }

    // An owner may publish more verified siblings without changing the word.
    // Merge only within this lineage. A pressure-trimmed revision supersedes
    // the old list, so we never resurrect an intentionally evicted payload.
    private void remember(GraphPlan<K> revision) {
        if (revision == best || revision == root || revision == parent) return;
        var incoming = ReceiptOptions.copy(revision.alternatives());
        if (incoming != lastOptions && incoming != options) {
            options = revision.alternativesLimited() ? incoming : incoming.overlay(options, budget);
            lastOptions = incoming;
        }
        limited |= revision.alternativesLimited();
    }

    private GraphPlan<K> withOptions(GraphPlan<K> plan) {
        var siblings = plan.status().executable() ? options.deliveries() : options;
        var kept = siblings == plan.alternatives() ? plan : plan.withAlternatives(siblings);
        if (limited) kept = kept.withLimitedAlternatives();
        if (kept != plan) budget.inherit(kept, plan);
        return kept;
    }

    private GraphPlan<K> decorate(GraphPlan<K> plan, GraphPlan<K> source) {
        if (plan.status().executable()) return withOptions(plan);
        var generated = plan;
        if (plan.missingExact().size() == source.missingExact().size()) plan = plan.withMissingSourcesFrom(source);
        if (!source.status().conditionalPreview() && outcomes.latest().status().originalInfeasible())
            plan = plan.reportedInDomain(source.status(), plan.searchNodes(), plan.planningNanos());
        if (generated != plan) budget.inherit(plan, generated);
        return withOptions(plan);
    }

    /** Only call on a coordinator turn, after joining a previous wave. */
    void observe(GraphPlan<K> plan) {
        if (retired) throw new IllegalStateException("Closed program portfolio");
        if (plan == null || plan == parent || plan == best) return;
        if (PlanRetention.sameWitness(best, plan) || superseded(plan)) {
            remember(plan);
            return;
        }
        retireTrials();
        budget.release(retained);
        retained = 0;
        pending.clear();
        pending.addAll(enabled);
        root = best = plan;
        options = lastOptions = ReceiptOptions.copy(plan.alternatives());
        limited = plan.alternativesLimited();
        beginGeneration();
    }

    private void beginGeneration() {
        parent = best;
        winner = null;
        if (pending.isEmpty() || !applicable(parent) || certified(parent)) return;
        index = new ProgramIndex<>(parent, budget);
        indexing = queue.add(index, "graph.program.index", PlanningBudget.WORK_SCALE, 0);
    }

    private void generate() {
        try (var turn = indexing.begin()) {
            if (index.step()) {
                size = index.size();
                if (index.trim()) add(Move.TRIM);
                if (index.factor()) add(Move.FACTOR);
                if (index.order()) add(Move.ORDER);
            } else if (!index.stopped()) return;
        }
        releaseIndex();
    }

    private void add(Move move) {
        if (pending.contains(move)) trials.put(move, new Trial(move));
    }

    private void releaseIndex() {
        if (index == null) return;
        indexing.finish();
        index.close();
        index = null;
        indexing = null;
    }

    private void retireTrials() {
        releaseIndex();
        for (var trial : trials.values()) trial.close();
        trials.clear();
    }

    private void harvested() {
        trials.values().removeIf(trial -> trial.done);
        if (best != parent && trials.isEmpty()) {
            // A strict improvement supplies the next set of independent
            // siblings. Never cycle through inverse rewrites of one lineage.
            pending.remove(winner);
            beginGeneration();
        }
    }

    /** Select one owner. Search borrows the same worker and fork
     * accounting as the order trials. Idle observation costs no turn. */
    boolean primary(PlanningScheduler.Slice slice, boolean searching) {
        if (retired) throw new IllegalStateException("Closed program portfolio");
        if (wave != null) {
            if (!wave.isDone()) return false;
            var pending = wave;
            wave = null;
            pending.join();
            harvested();
        }
        if (idle()) return true;
        primary.ready(searching);
        var next = queue.select();
        if (next == primary) return true;
        if (next == null) return false;
        if (next == indexing) {
            generate();
            return false;
        }
        var first = trials.get((Move) next.key());
        int width = slice == null ? 1 : slice.searchWidth(trials.size());
        if (width > 1) {
            primary.ready(false);
            var jobs = new ArrayList<Supplier<Boolean>>();
            jobs.add(first::visit);
            while (jobs.size() < width) {
                var ticket = queue.select();
                if (ticket == null) break;
                jobs.add(trials.get((Move) ticket.key())::visit);
            }
            if (jobs.size() > 1) {
                synchronized (this) {
                    if (retired) throw new IllegalStateException("Closed program portfolio");
                    wave = new PlanningWave(slice, PlanningBudget.Phase.SOLVE, jobs);
                }
                return false;
            }
        }
        first.visit();
        harvested();
        return false;
    }

    AnytimeQueue.Turn searchTurn() { return idle() ? null : primary.begin(); }

    boolean idle() { return index == null && trials.isEmpty() && wave == null; }

    private final class Trial implements AutoCloseable {
        private final Move move;
        private final AnytimeQueue.Ticket ticket;
        private final PlanTransform transform;
        private PlanAssembly<K> assembly;
        private GraphPlan<K> proposal, compared;
        private Iterator<Map.Entry<K, Long>> startup;
        private RefillFrontier.Comparison<K> comparison;
        private ProgramIndex<K> candidateIndex;
        private RefillWitnessCheck<K> check;
        private boolean done;
        private long memory;

        Trial(Move move) {
            this.move = move;
            var root = parent.steps();
            var recipes = parent.recipes();
            transform = switch (move) {
                case TRIM -> new PlanFlowPruning<>(root, recipes, budget);
                case FACTOR -> new PlanFactor(root, budget);
                case ORDER -> new PlanSourceCycles<>(root, recipes, budget, parent.target(), parent.amount(),
                        parent.seeds(), parent.preserveSeeds(), parent.knownPatternTimes(),
                        parent.status().executable() ? size : Long.MAX_VALUE);
            };
            ticket = queue.add(move, move.id, Math.max(PlanningBudget.WORK_SCALE, size), 0);
        }

        boolean visit() {
            if (retired) return false;
            try (var turn = ticket.begin()) {
                do {
                    if (advance()) {
                        if (check != null && check.accepted()) turn.progress();
                        close();
                        return true;
                    }
                } while (!retired && budget.continueTurn());
                return false;
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw stop;
                close();
                return true;
            }
        }

        private boolean advance() {
            if (assembly == null) {
                if (!transform.step()) return false;
                var word = transform.result();
                if (word == parent.steps()) return true;
                memory = transform.takeCharge();
                transform.close();
                var recipes = parent.recipes();
                var graph = new GraphCompiler.Compiled<>(recipes, Map.of(), List.of());
                assembly = new PlanAssembly<>(parent.target(), parent.amount(), parent.preserveSeeds(), word, recipes,
                        parent.seeds(), stock, external, graph, budget, started, policy, compiler.mode());
                assembly.startupCatalog(compiler.verificationCatalog(), Set.of());
                return false;
            }
            if (proposal == null) {
                if (!assembly.step()) return false;
                proposal = assembly.result();
                if (move == Move.ORDER && policy.parallelism() > 1 && parent.status().executable() &&
                        parent.preserveSeeds() && !parent.seeds().isEmpty())
                    startup = parent.seeds().entrySet().iterator();
                return false;
            }
            if (startup != null && startup.hasNext()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                var seed = startup.next();
                var before = parent.initialExact().get(seed.getKey());
                var after = proposal.initialExact().get(seed.getKey());
                // Reordering the same runs can serialize a paid wave by using
                // future returns for all but its first slot. Protect only the
                // working portion of a retained seed still needed at startup.
                return before != null && after != null && after.compareTo(before) < 0 &&
                        after.compareTo(BigInteger.valueOf(seed.getValue())) < 0;
            }
            var current = best;
            if (compared != current) {
                compared = current;
                comparison = new RefillFrontier.Comparison<>(proposal, compared, budget);
            }
            if (!comparison.step()) return false;
            if (!comparison.leftDominates()) return true;
            if (compared != parent && comparison.rightDominates() && move != Move.TRIM) return true;
            if (check == null) {
                if (move != Move.TRIM && comparison.rightDominates()) {
                    if (candidateIndex == null) candidateIndex = new ProgramIndex<>(proposal, budget);
                    if (!candidateIndex.step()) return candidateIndex.stopped();
                    if (candidateIndex.size() >= size) return true;
                }
                check = new RefillWitnessCheck<>(compiler, stock, external, mandatory, Set.of(), force, budget);
                var fold = assembly.completedSummary();
                long bytes = PlanVerification.Fold.bytesOf(fold);
                if (!budget.tryReserveSpare(bytes)) return true;
                check.fromAssembly(proposal, new PlanVerification.Fold<>(proposal.steps(), proposal.recipes(), fold, bytes));
                return false;
            }
            if (!check.step(proposal)) return false;
            return !check.accepted() || accept(this);
        }

        @Override public void close() {
            if (done) return;
            done = true;
            ticket.finish();
            transform.close();
            if (assembly != null) assembly.close();
            if (candidateIndex != null) candidateIndex.close();
            if (check != null) check.reset();
            budget.release(memory);
            memory = 0;
        }
    }

    private synchronized boolean accept(Trial trial) {
        // Another worker may have published while replay was in progress.
        // Keep the paid replay. Resume just the ordering comparison.
        if (retired) return true;
        if (best != trial.compared) return false;
        var plan = trial.proposal;
        var status = outcomes.latest().status().originalInfeasible() ? plan.status() : plan.status().conditional();
        plan = plan.reportedInDomain(status, budget.nodes(), System.nanoTime() - started);
        plan = decorate(plan, parent);
        budget.attribute(plan, trial.ticket);
        outcomes.selectArchive(plan, compiler.mode() == GraphMode.FULL);
        best = plan;
        retained += trial.memory;
        trial.memory = 0;
        winner = trial.move;
        return true;
    }

    @Override public void close() {
        PlanningWave pending;
        synchronized (this) {
            if (retired) return;
            retired = true;
            pending = wave;
        }
        // A graph owner can abandon a branch before the whole job closes.
        // Workers still own their ticket, transform, fold and verifier.
        PlanningWave.releaseAfter(pending, this::release);
    }

    private void release() {
        wave = null;
        if (reconciliation != null) reconciliation.close();
        reconciliation = null;
        retireTrials();
        queue.finish();
        budget.release(retained);
        retained = 0;
    }
}
