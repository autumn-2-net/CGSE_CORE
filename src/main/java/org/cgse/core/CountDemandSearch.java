// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongConsumer;

/** Sparse deficit propagation proposes counts; only a checked execution is returned.
 * A failed producer choice, open cycle or local limit is never an infeasibility proof. */
final class CountDemandSearch<K> implements AutoCloseable {
    private enum Phase { PREPARE, RESET, SEARCH }

    private final GraphCompiler<K> compiler;
    private final K target;
    private final long amount, started;
    private final Map<K, Long> stock, seeds;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean preserve, force;
    private final PlanningBudget budget;
    private RecipeCountModel.Preparation<K> preparing;
    private CountDemandIndex<K> index;
    private Iterator<CountDemandIndex.Incidence> applying;
    private BigInteger runs;
    private final ArrayDeque<Integer> pending = new ArrayDeque<>();
    private final BitSet queued = new BitSet();
    private final CountDemandOrbit orbit;
    private RecipeCountModel<K> model;
    private BigInteger[] counts, deficits;
    private CountSchedule<K> schedule;
    private AllocationSearch.Candidate<K> candidate;
    private CountDemandAllocation allocation;
    private Set<K> physicalSupply;
    private CountDemandTrim trimming;
    private CountSplitRepair<K> split;
    private boolean triedSplit;
    private BigInteger[] untrimmed;
    private CountBounds exactLower;
    private boolean validatingLower, tryingLower, validatingProposal;
    private int lowerRow;
    private Iterator<Map.Entry<Integer, BigInteger>> lowerTerms;
    private BigInteger lowerTotal;
    private final PlanningBudget.Meter service = new PlanningBudget.Meter();
    private CountRefinedProjection<K> projection;
    private CountReverseSchedule<K> reverse;
    private CountScheduleTopology<K> topology;
    private boolean structuredSchedule;
    private boolean projectedCounts, reverseTried, structuralOnly, projectionPending;
    private boolean refinementTried, rejectInitial, scheduledCounts;
    private GraphPlan<K> result;
    private long work;
    private int attempt, resetRow;
    private Phase phase = Phase.PREPARE;
    private boolean done;
    private Map<K, Long> startupSeeds;
    private final Map<K, BigInteger> oldStartupGoals = new LinkedHashMap<>();
    private final Map<Integer, ExactLinearProgram.Constraint> oldStartupRows = new LinkedHashMap<>();
    private long startupMemory;
    private CountDemandAllocation startupAllocation;
    private CountDemandProjection startupRepair;
    private CountRefinedProjection<K> startupProjection;
    private BigInteger[] startupCounts;
    private boolean startupStructured, startupProjected, startupReverse;
    private boolean startupProjectionPending, startupRefinementTried, startupRejectInitial;

    CountDemandSearch(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
            Set<K> external, Map<K, Long> seeds, Set<String> excluded, boolean preserve, boolean force,
            PlanningBudget budget, long started) {
        this.compiler = compiler; this.target = target; this.amount = amount; this.stock = stock;
        this.external = external; this.seeds = seeds; this.excluded = excluded;
        this.preserve = preserve; this.force = force; this.budget = budget; this.started = started;
        orbit = new CountDemandOrbit(budget);
    }

    CountDemandSearch<K> structuralOnly() {
        if (phase != Phase.PREPARE || preparing != null || index != null) throw new IllegalStateException("Search already started");
        structuralOnly = true;
        return this;
    }

    /** The proposal may purchase only the additional supplied ports.
     * Physical assembly still uses the original stock, bindings and emitters. */
    CountDemandSearch<K> terminalBoundary(Set<K> physicalSupply) {
        structuralOnly();
        this.physicalSupply = Objects.requireNonNull(physicalSupply);
        return this;
    }

    boolean step() { return step(null); }

    boolean step(LongConsumer await) {
        if (done) return true;
        String previous = budget.failureDetail();
        try (var turn = service.enter(budget)) {
            budget.checkpoint();
            if (phase == Phase.PREPARE) return prepare(await);
            if (phase == Phase.RESET) return resetDeficits();
            if (split != null) {
                if (!split.step()) return false;
                boolean proposed = split.solved();
                split.close(); split = null;
                budget.note("count_demand_split", "found=" + proposed);
                if (!proposed) { counts = null; return beginProjection(); }
                lowerRow = 0; lowerTerms = null; validatingLower = true;
                return false;
            }
            if (exactLower != null || validatingLower || validatingProposal) return stepExactLower();
            if (candidate != null) {
                if (!candidate.step()) return false;
                if (candidate.plan != null && (candidate.plan.status().executable() || physicalSupply != null)) {
                    result = candidate.plan;
                    return finish();
                }
                if (!tryingLower && completeStartup()) return false;
                return nextAttempt();
            }
            if (startupRepair != null) {
                if (!startupRepair.step()) return false;
                var adjusted = startupRepair.result();
                startupRepair.close();
                startupRepair = null;
                if (adjusted == null) return nextAttempt();
                counts = adjusted;
                scheduleVerifiedCounts();
                return false;
            }
            if (trimming != null) {
                if (!trimming.step()) return false;
                var reduced = trimming.result();
                if (reduced != counts) {
                    untrimmed = counts;
                    counts = reduced;
                }
                trimming.close(); trimming = null;
                if (existingBill != null && !canSave()) return finish();
                scheduleVerifiedCounts();
                return false;
            }
            if (projection != null && projectionPending) {
                if (!projection.step()) return false;
                if (rejectInitial) {
                    rejectInitial = false;
                    // This is the same vector whose original execution orders
                    // already failed. Start evidence separation, not a repeat
                    // of the original scheduling pass.
                    if (projection.reject()) return false;
                    projection.close(); projection = null;
                    projectionPending = false;
                    return nextAttempt();
                }
                projectionPending = false;
                BigInteger[] proposed = projection.result();
                if (proposed == null) {
                    projection.close(); projection = null;
                    return structuralOnly ? finish() : nextAttempt();
                }
                counts = proposed;
                projectedCounts |= projection.refined();
                if (physicalSupply != null) {
                    trimming = new CountDemandTrim(model.constraints, counts, budget);
                } else scheduleVerifiedCounts();
                return false;
            }
            if (reverse != null) {
                if (!reverse.step()) return false;
                var fold = reverse.fold();
                reverse.close(); reverse = null;
                if (fold == null) return nextAttempt();
                candidate = assemble(fold.word()).fromSchedule(fold);
                return false;
            }
            if (schedule != null) {
                if (!schedule.step()) return false;
                if (schedule.witness() == null) return nextAttempt();
                candidate = assemble(schedule.witness());
                return false;
            }
            if (topology != null) {
                if (!topology.step()) return false;
                structuredSchedule = topology.available();
                if (physicalSupply != null && structuredSchedule && topology.largestGroup() > 1 &&
                        projection != null && (counts == projection.result() || untrimmed == projection.result()) &&
                        projection.refineClosed(topology, counts)) {
                    topology.close(); topology = null;
                    structuredSchedule = false;
                    untrimmed = null;
                    projectionPending = true;
                    return false;
                }
                schedule = structuredSchedule ? CountSchedule.componentOrdered(model, counts, topology, budget) :
                        new CountSchedule<>(model, counts, budget, true);
                topology.close();
                topology = null;
                return false;
            }
            if (allocation != null) {
                if (!allocation.step()) return false;
                counts = allocation.result();
                if (counts == null) return finish();
                scheduleCounts();
                return false;
            }
            return sweep();
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
            if (exactLower != null || validatingLower) {
                if (exactLower != null) exactLower.close(); exactLower = null;
                validatingLower = false; lowerTerms = null; counts = null;
                budget.failureDetail(previous);
                budget.note("count_demand_lower", "memory_declined; resume_original_projection");
                return beginProjection();
            }
            close(); budget.failureDetail(previous);
            return finish();
        } finally { work = service.work(); }
    }

    private AllocationSearch.Candidate<K> assemble(PlanStep word) {
        return new AllocationSearch.Candidate<>(word, model.closure.bindings(), target, amount, stock, activeSeeds(),
                physicalSupply == null ? external : physicalSupply, preserve, force, physicalSupply != null,
                budget, started, compiler.mode()).countContract(compiler, excluded, seeds, external);
    }

    AllocationSearch.Candidate<K> assembly() { return candidate; }

    private String omittedConversion;

    /** Restrict this count proposal only. Seed recovery and the final
     * physical check both keep the original recipe domain. */
    void avoidConversion(GraphRecipe<K> conversion) {
        if (phase != Phase.PREPARE || preparing != null || index != null || physicalSupply == null || !excluded.isEmpty() || omittedConversion != null)
            throw new IllegalStateException("Expected a fresh terminal proposal");
        omittedConversion = conversion.id();
    }

    private boolean prepare(LongConsumer await) {
        if (model == null) {
            if (preparing == null) {
                var source = sharedRows != null ? sharedRows : parent;
                preparing = source != null ? source.new TerminalView(external, await) :
                        new CountModelCompilation<>(compiler, target, amount, stock, seeds, external, excluded,
                                force, physicalSupply != null, budget);
            }
            if (!preparing.step()) return false;
            model = preparing.take();
            preparing.close();
            preparing = null;
            if (model == null) return finish();
            index = new CountDemandIndex<>(compiler, model, target, force, structuralOnly, omittedConversion);
            if (budget.yieldRequested()) return false;
        }
        if (!index.step(await)) return false;
        if (!index.ready()) return finish();
        if (structuralOnly) {
            phase = Phase.SEARCH;
            return beginExactLower();
        }
        counts = new BigInteger[model.recipes.size()];
        deficits = new BigInteger[model.constraints.size()];
        return reset();
    }

    private boolean reset() {
        scheduledCounts = false;
        refinementTried = false;
        pending.clear();
        queued.clear();
        Arrays.fill(counts, BigInteger.ZERO);
        resetRow = 0;
        phase = Phase.RESET;
        if (!budget.yieldRequested()) resetDeficits();
        return false;
    }

    private boolean resetDeficits() {
        while (resetRow < deficits.length) {
            budget.charge(1);
            int row = resetRow++;
            deficits[row] = model.constraints.get(row).upper().negate();
            if (deficits[row].signum() > 0) { queued.set(row); pending.addLast(row); }
            if (budget.yieldRequested()) return false;
        }
        phase = Phase.SEARCH;
        return false;
    }

    private boolean sweep() {
        do {
            if (applying == null) {
                if (pending.isEmpty()) {
                    scheduleCounts();
                    return false;
                }
                budget.charge(1);
                int row = pending.removeFirst();
                queued.clear(row);
                if (deficits[row].signum() <= 0) continue;
                int[] choices = index.producers.get(row);
                if (choices.length == 0 || orbit.repeats(row, deficits, pending, queued)) return nextAttempt();
                // Passive returns can increase the deficit. Prefer net
                // producers for gross output only in these greedy sweeps.
                if (row == model.rowKeys.size() && index.netSources != null) choices = index.netSources;
                int recipe = choices[attempt == 0 ? choices.length - 1 : 0];
                var gain = model.constraints.get(row).terms().get(recipe).negate();
                runs = CheckedAmounts.ceilDiv(deficits[row], gain);
                var next = counts[recipe].add(runs);
                // This bounds optional workspace, not the supported quantity.
                if (next.bitLength() > 1024) return nextAttempt();
                counts[recipe] = next;
                applying = index.columns.get(recipe).iterator();
                if (budget.yieldRequested()) return false;
            }
            while (applying.hasNext()) {
                var incidence = applying.next();
                budget.charge(1 + (runs.bitLength() + incidence.coefficient().bitLength()) / 64);
                int id = incidence.row();
                deficits[id] = deficits[id].add(incidence.coefficient().multiply(runs));
                if (deficits[id].bitLength() > 2048) {
                    applying = null;
                    return nextAttempt();
                }
                if (deficits[id].signum() > 0 && !queued.get(id)) { queued.set(id); pending.addLast(id); }
                if (budget.yieldRequested()) return false;
            }
            applying = null;
        } while (budget.continueTurn());
        return false;
    }

    private boolean nextAttempt() {
        orbit.close();
        if (candidate != null) candidate.close(); candidate = null;
        if (schedule != null) schedule.close(); schedule = null;
        // The retained untrimmed alternative belongs to the original goals.
        restoreStartup();
        if (untrimmed != null) {
            // A tight balance often loses forward ordering slack. Try the
            // final marking first, then restore the original counts before
            // separating any failed projection or learning a startup guard.
            if (!reverseTried) {
                reverseTried = true;
                reverse = new CountReverseSchedule<>(model, counts, budget);
            } else {
                counts = untrimmed; untrimmed = null;
                scheduleVerifiedCounts();
            }
            return false;
        }
        if (tryingLower) {
            tryingLower = false;
            budget.note("count_demand_lower", "physical_candidate_rejected; resume_original_projection");
            return beginProjection();
        }
        if (projectedCounts && !reverseTried) {
            reverseTried = true;
            reverse = new CountReverseSchedule<>(model, counts, budget);
            return false;
        }
        if (structuredSchedule) {
            structuredSchedule = false;
            schedule = new CountSchedule<>(model, counts, budget, true);
            return false;
        }
        if (projection != null && projection.reject()) {
            projectionPending = true; reverseTried = false;
            return false;
        }
        if (projection != null) projection.close(); projection = null;
        if (!refinementTried && scheduledCounts) {
            refinementTried = true; rejectInitial = true; projectionPending = true;
            projection = new CountRefinedProjection<>(model, budget, false, counts).omit(index.omittedColumn);
            return false;
        }
        if (projectedCounts) {
            projectedCounts = false;
            // A refined candidate may have originated in this reversible
            // allocator. Its untried original frontier still owns the next
            // turn; replacing it would both lose choices and leak its lease.
            if (allocation != null) return allocation.reject() ? false : finish();
            return structuralOnly ? finish() : beginAllocation();
        }
        if (allocation != null) return allocation.reject() ? false : finish();
        if (++attempt == 2) {
            return beginAllocation();
        }
        return reset();
    }

    private Map<K, Long> activeSeeds() { return startupSeeds == null ? seeds : startupSeeds; }

    /** A discovered startup loan belongs to this word, not to all source
     * choices. Tighten only this local proposal and continue its exact count
     * propagation; a failed repair restores the original model and portfolio. */
    private boolean completeStartup() {
        if (compiler.mode() != GraphMode.FULL || startupSeeds != null || candidate.startupLoans.isEmpty() ||
                (structuralOnly && (physicalSupply == null || existingBill != null)))
            return false;
        long bytes = 256L + 16L * counts.length + 192L * (seeds.size() + candidate.startupLoans.size());
        if (structuralOnly ? !budget.tryReserveSpare(bytes) : !budget.tryReserve(bytes)) return false;
        startupMemory = bytes;
        startupSeeds = new LinkedHashMap<>(seeds);
        for (var loan : candidate.startupLoans.entrySet()) {
            budget.charge(1);
            int row = -1;
            for (int i = 0; i < model.rowKeys.size(); i++) {
                budget.charge(1); if (model.rowKeys.get(i).equals(loan.getKey())) { row = i; break; }
            }
            if (row < 0) { restoreStartup(); return false; }
            long value = Math.max(startupSeeds.getOrDefault(loan.getKey(), 0L), loan.getValue());
            BigInteger goal = BigInteger.valueOf(value);
            if (target.equals(loan.getKey())) goal = goal.add(BigInteger.valueOf(amount));
            BigInteger previous = model.goal(loan.getKey());
            if (goal.compareTo(previous) <= 0) continue;
            startupSeeds.put(loan.getKey(), value);
            oldStartupGoals.put(loan.getKey(), model.goals.get(loan.getKey()));
            model.goals.put(loan.getKey(), goal);
            var original = model.constraints.get(row);
            oldStartupRows.put(row, original);
            model.constraints.set(row, new ExactLinearProgram.Constraint(original.terms(),
                    original.upper().subtract(goal.subtract(previous))));
        }
        if (oldStartupRows.isEmpty()) { restoreStartup(); return false; }
        // Keep the original refiner and its untried alternatives separate
        // from these temporary startup goals, just like the allocator below.
        startupProjection = projection; projection = null;
        startupProjectionPending = projectionPending;
        startupRefinementTried = refinementTried; startupRejectInitial = rejectInitial;
        projectionPending = refinementTried = rejectInitial = false;
        candidate.close(); candidate = null;
        if (schedule != null) { schedule.close(); schedule = null; }
        startupAllocation = allocation; allocation = null;
        startupCounts = counts;
        startupStructured = structuredSchedule; startupProjected = projectedCounts; startupReverse = reverseTried;
        structuredSchedule = projectedCounts = reverseTried = false;
        if (structuralOnly) {
            // A terminal proposal has no incidence allocator. Increase the
            // checked point under its own goals, never weaken physical debits.
        startupRepair = new CountDemandProjection(counts.length, model.constraints, budget).repairFrom(counts);
            budget.note("count_startup", "terminal_counts; loans=" + oldStartupRows.size());
            return true;
        }
        counts = counts.clone();
        pending.clear(); queued.clear();
        for (int i = 0; i < model.constraints.size(); i++) {
            var row = model.constraints.get(i);
            BigInteger deficit = row.upper().negate();
            for (var term : row.terms().entrySet()) {
                budget.charge(1); deficit = deficit.add(term.getValue().multiply(counts[term.getKey()]));
            }
            deficits[i] = deficit;
            if (deficit.signum() > 0) { pending.addLast(i); queued.set(i); }
        }
        budget.note("count_startup", "complete_existing_counts; loans=" + oldStartupRows.size());
        return true;
    }

    private void restoreStartup() {
        if (startupSeeds == null) return;
        if (startupRepair != null) startupRepair.close();
        startupRepair = null;
        oldStartupRows.forEach((row, constraint) -> model.constraints.set(row, constraint));
        oldStartupGoals.forEach((key, goal) -> {
            if (goal == null) model.goals.remove(key); else model.goals.put(key, goal);
        });
        if (startupCounts != null) {
            if (projection != null) projection.close();
            projection = startupProjection; startupProjection = null;
            projectionPending = startupProjectionPending;
            refinementTried = startupRefinementTried; rejectInitial = startupRejectInitial;
            counts = startupCounts; startupCounts = null;
            allocation = startupAllocation; startupAllocation = null;
            structuredSchedule = startupStructured; projectedCounts = startupProjected; reverseTried = startupReverse;
        }
        startupSeeds = null; oldStartupRows.clear(); oldStartupGoals.clear();
        budget.release(startupMemory); startupMemory = 0;
    }

    /** Exact bounds are already integer candidates. Prefer a fully checked
     * lower vector before passing huge quantities through double proposals.
     * A material balance is not an execution: rejection resumes the unchanged
     * numerical projection, with only this attempt's real work spent. */
    private boolean beginExactLower() {
        validatingLower = true; // Also covers a constructor refused before assignment.
        exactLower = CountBounds.propagationOnly(model.recipes.size(), model.constraints, budget);
        return false;
    }

    private boolean stepExactLower() {
        if (exactLower != null) {
            if (!exactLower.step()) return false;
            boolean blocked = exactLower.blocked();
            counts = blocked ? null : exactLower.lowerBounds();
            exactLower.close(); exactLower = null;
            if (counts == null) return beginProjection();
            lowerRow = 0; lowerTerms = null; validatingLower = true;
        }
        // Validate original rows even if optional propagation stopped early.
        do {
            if (lowerRow == model.constraints.size()) {
                if (validatingProposal) validatingProposal = false;
                else {
                    validatingLower = false;
                    tryingLower = true;
                    budget.note("count_demand_lower", "original_rows_verified; physical_check_pending");
                }
                scheduleCheckedCounts();
                return false;
            }
            budget.charge(1);
            var row = model.constraints.get(lowerRow);
            if (lowerTerms == null) {
                lowerTerms = row.terms().entrySet().iterator();
                lowerTotal = BigInteger.ZERO;
            }
            if (lowerTerms.hasNext()) {
                var term = lowerTerms.next();
                lowerTotal = lowerTotal.add(term.getValue().multiply(counts[term.getKey()]));
            } else {
                if (lowerTotal.compareTo(row.upper()) > 0) {
                    if (validatingProposal) throw new IllegalStateException("Invalid deficit closure");
                    validatingLower = false; lowerTerms = null;
                    if (parent != null && !triedSplit && !keepCorner && existingBill == null) {
                        triedSplit = true;
                        split = CountSplitRepair.propose(parent, model, external, counts, budget);
                        if (split != null) return false;
                    }
                    counts = null;
                    budget.note("count_demand_lower", "original_rows_not_satisfied; resume_original_projection");
                    return beginProjection();
                }
                lowerRow++; lowerTerms = null;
            }
        } while (budget.continueTurn());
        return false;
    }

    private RecipeCountModel<K> parent, sharedRows;

    void shareRows(RecipeCountModel<K> rows) { sharedRows = rows; }
    private boolean keepCorner;

    void borrow(RecipeCountModel<K> proof) { parent = proof; }

    void keepCorner() { keepCorner = true; }

    private Map<K, BigInteger> existingBill;

    boolean compareFloor(Map<K, BigInteger> bill) {
        if (!keepCorner || projection == null || result == null ||
                !projection.compareFloor()) return false;
        candidate.close();
        candidate = null;
        if (schedule != null) schedule.close();
        schedule = null;
        counts = untrimmed = null;
        result = null;
        existingBill = bill;
        structuredSchedule = reverseTried = scheduledCounts = done = false;
        projectionPending = true;
        return true;
    }

    // If the net debits alone require every unit of the first bill,
    // no physical ordering of these counts can strictly improve it.
    // Only the previously bought terminals matter for this test.
    private boolean canSave() {
        if (parent == null) return true;
        int paid = 0;
        for (int i = 0; i < parent.rowKeys.size(); i++) {
            budget.charge(1);
            var needed = existingBill.get(parent.rowKeys.get(i));
            if (needed == null) continue;
            var row = parent.constraints.get(i);
            var amount = row.upper().negate();
            for (var entry : row.terms().entrySet()) {
                budget.charge(1);
                amount = CountBounds.addProduct(amount, entry.getValue(), counts[entry.getKey()]);
            }
            if (amount.compareTo(needed) > 0) return false;
            if (amount.equals(needed)) paid++;
        }
        return paid < existingBill.size();
    }

    private boolean beginProjection() {
        // The projection takes ownership of the candidate cursor.
        validatingLower = false;
        lowerTerms = null;
        projection = new CountRefinedProjection<>(model, budget, physicalSupply != null)
                .omit(index.omittedColumn);
        if (keepCorner) projection.keepCorner();
        projectionPending = true; projectedCounts = true; refinementTried = true;
        return false;
    }

    private boolean beginAllocation() {
        allocation = new CountDemandAllocation(model.recipes.size(), model.constraints, index.producers, budget);
        return false;
    }

    private void scheduleCounts() {
        orbit.close();
        // Original counters get their ordinary executable attempts without
        // requiring optional refinement workspace .
        if (projection != null) projection.close(); projection = null;
        projectionPending = refinementTried = rejectInitial = false;
        scheduleVerifiedCounts();
    }

    private void scheduleVerifiedCounts() {
        // Every proposer must pass the same original-row cursor, even
        // when an optional trim removed only a single count.
        lowerRow = 0;
        lowerTerms = null;
        validatingProposal = true;
    }

    private void scheduleCheckedCounts() {
        // The omitted coordinate has no incidence in any checked row.
        // Even a proposal from an auxiliary refinement must restore it as
        // zero before scheduling, which satisfies the original equations.
        if (index.omittedColumn >= 0) counts[index.omittedColumn] = BigInteger.ZERO;
        reverseTried = false;
        scheduledCounts = true;
        if (allocation == null && !projectedCounts) {
            schedule = new CountSchedule<>(model, counts, budget, true);
            if (tryingLower) schedule.preferComponents();
        } else topology = new CountScheduleTopology<>(model, counts, budget, physicalSupply != null).forOrdering();
    }

    private boolean finish() {
        done = true;
        budget.note("count_demand", "witness=" + (result != null) + "; attempts=" + (attempt + 1) + "; work=" + work);
        return true;
    }

    boolean reordering() {
        return candidate == null && result == null && schedule != null && schedule.reconsiderOrder()
                && !schedule.deliveringOrder();
    }

    GraphPlan<K> result() { return result; }

    @Override public void close() {
        orbit.close();
        if (split != null) split.close(); split = null;
        if (trimming != null) trimming.close(); trimming = null;
        restoreStartup();
        if (exactLower != null) exactLower.close(); exactLower = null;
        lowerTerms = null; validatingLower = false;
        if (candidate != null) candidate.close(); candidate = null;
        if (schedule != null) schedule.close(); schedule = null;
        if (allocation != null) allocation.close(); allocation = null;
        if (projection != null) projection.close(); projection = null;
        if (reverse != null) reverse.close(); reverse = null;
        if (topology != null) topology.close(); topology = null;
        applying = null;
        if (preparing != null) preparing.close(); preparing = null;
        if (index != null) index.close(); index = null;
        if (model != null) model.close(); model = null;
        parent = sharedRows = null;
    }
}
