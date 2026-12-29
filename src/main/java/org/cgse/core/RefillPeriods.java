// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * A backward batch expansion can debit a circulating material for an entire
 * order before the first refund. Within each affected component, divide its
 * firing vector by its gcd and put the export last in each period. External
 * suppliers and downstream consumers have independent lot sizes. For a prefix
 * which breaks the gcd, try just the whole runs per export.
 *
 * Neither the count transformation nor the rotation establishes a valid
 * opening. Assemble a new word with only the request's explicit reserves and
 * independently check the resulting invoice before changing the archive.
 */
final class RefillPeriods<K> implements AutoCloseable {
    private final GraphCompiler<K> compiler;
    private final RefillProducerOrder<K> order;
    private final GraphPlan<K> original;
    private final Map<K, Long> stock, mandatory;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean force;
    private final PlanningBudget budget;
    private final Iterator<K> gaps;
    private final Map<Integer, Block> blocks = new LinkedHashMap<>();
    private final List<PlanStep> word = new ArrayList<>();
    private long bytes;
    private PlanCountComputation counting;
    private Map<String, BigInteger> counts;
    private Iterator<Map.Entry<String, BigInteger>> runs;
    private Iterator<Map.Entry<K, Long>> outputs;
    private GraphRecipe<K> current;
    private Block member;
    private boolean exports;
    private Iterator<Block> packing;
    private AllocationSearch.Candidate<K> assembly;
    private RefillWitnessCheck<K> check;
    private RefillFrontier<K> ranking;
    private GraphPlan<K> result;

    RefillPeriods(GraphCompiler<K> compiler, RefillProducerOrder<K> order, GraphPlan<K> original,
                  Map<K, Long> stock, Map<K, Long> mandatory, Set<K> external, Set<String> excluded,
                  boolean force, PlanningBudget budget) {
        this.compiler = compiler;
        this.order = order;
        result = this.original = original;
        this.stock = stock;
        this.mandatory = mandatory;
        this.external = external;
        this.excluded = excluded;
        this.force = force;
        this.budget = budget;
        gaps = original.missingExact().keySet().iterator();
    }

    boolean step() {
        if (assembly == null) return build();
        if (check == null) {
            if (!assembly.step()) return false;
            if (assembly.plan == null) return true;
            check = new RefillWitnessCheck<>(compiler, stock, external, mandatory, excluded, force, budget);
            check.fromAssembly(assembly);
        }
        var offer = assembly.plan;
        if (!check.step(offer)) return false;
        if (!check.accepted()) return true;
        if (offer.feasible()) { result = offer; return true; }
        if (ranking == null) {
            // The proof status of the original inventory is request-wide.
            // No price or seed optimum follows a change of opening form.
            offer = offer.reportedInDomain(original.result(), budget.nodes(), offer.planningNanos());
            // A checked improvement must survive a yield in the full archive comparison.
            result = PlanRetention.interruptedRefill(original, offer, budget);
            if (returnedOpening(offer)) {
                // An existing one-unit bill already attains the discrete
                // lower bound on its support. Only a form already stocked
                // breaks this tie; preserve the other witness and its proof.
                var key = offer.missingExact().keySet().iterator().next();
                boolean prefer = !PlanRetention.unitBill(original) || PlanningInventory.exactAmount(stock, key).signum() > 0;
                ranking = RefillFrontier.trade(original, offer, prefer, budget);
            } else ranking = RefillFrontier.reduction(original, offer, budget);
        }
        if (!ranking.step()) return false;
        result = ranking.result();
        return true;
    }

    // Alternative cuts of a closed loop have incomparable prices. Prefer
    // starting from a returned form over buying an absent input to delivery.
    // Keep both receipts. Never compare raw counts of different materials.
    private boolean returnedOpening(GraphPlan<K> offer) {
        if (original.missingExact().size() != 1 || offer.missingExact().size() != 1) return false;
        K old = original.missingExact().keySet().iterator().next();
        K key = offer.missingExact().keySet().iterator().next();
        var a = order.get(old);
        var b = order.get(key);
        if (key.equals(old) || a == null || b == null || !a.cycle || a.componentId != b.componentId) return false;
        var block = blocks.get(a.componentId);
        return block != null && block.export != null &&
                block.export.inputs().containsKey(old) && block.export.outputs().containsKey(key) &&
                PlanningInventory.exactAmount(stock, old).signum() == 0 &&
                assembly.summary.delta(key).signum() >= 0;
    }

    private final class Block {
        private final List<String> ids = new ArrayList<>();
        private final List<PlanStep> body = new ArrayList<>();
        private BigInteger factor = BigInteger.ZERO;
        private GraphRecipe<K> export;
        private int position, cursor;

        void add(GraphRecipe<K> recipe, boolean exports) {
            if (ids.isEmpty()) {
                position = word.size();
                word.add(null);
            }
            ids.add(recipe.id());
            factor = factor.gcd(counts.get(recipe.id()));
            if (exports && (export == null || recipe.outputs().containsKey(original.target()))) export = recipe;
        }

        boolean emit() {
            if (export == null || ids.size() < 2) return false;
            if (cursor == 0 && factor.equals(BigInteger.ONE)) factor = counts.get(export.id());
            if (cursor < ids.size()) {
                var id = ids.get(cursor++);
                if (id.equals(export.id())) return true;
                var n = counts.get(id).divide(factor);
                if (n.signum() == 0) return false;
                body.add(PlanStep.batch(id, n));
            } else {
                body.add(PlanStep.batch(export.id(), counts.get(export.id()).divide(factor)));
                PlanStep unit = FrozenPlanSteps.owned(body);
                word.set(position, factor.equals(BigInteger.ONE) ? unit : PlanStep.repeat(unit, factor));
                member = null;
            }
            return true;
        }
    }

    private boolean build() {
        for (int i = 0; i < 32 && gaps.hasNext(); i++) {
            budget.check();
            var node = order.get(gaps.next());
            if (node != null && node.cycle && !blocks.containsKey(node.componentId)) {
                if (!reserve(bytes + 256)) return true;
                blocks.put(node.componentId, new Block());
            }
        }
        if (gaps.hasNext()) return false;
        if (blocks.isEmpty()) return true;
        if (counts == null) {
            counts = original.knownPatternTimes();
            if (counts == null) {
                if (counting == null) counting = new PlanCountComputation(original.steps());
                if (!reserve(counting.indexBytes() + 32L * 144)) return true;
                if (!counting.step(budget)) return false;
                counts = counting.result();
            }
            if (counts.size() < 2 || !reserve(bytes + 384L * counts.size())) return true;
            runs = counts.entrySet().iterator();
        }
        for (int i = 0; i < 32; i++) {
            budget.check();
            if (packing != null) {
                if (member != null) {
                    if (!member.emit()) return true;
                } else if (packing.hasNext()) member = packing.next();
                else {
                    assembly = new AllocationSearch.Candidate<>(FrozenPlanSteps.owned(word),
                            original.recipes(), original.target(), original.amount(), stock, mandatory,
                            external, original.preserveSeeds(), force, true, budget, System.nanoTime())
                            .startupCatalog(compiler.verificationCatalog(), excluded);
                    return false;
                }
            } else if (outputs == null) {
                if (!runs.hasNext()) { packing = blocks.values().iterator(); continue; }
                current = original.recipes().get(runs.next().getKey());
                outputs = current.outputs().entrySet().iterator();
                exports = false;
            } else if (outputs.hasNext()) {
                var port = outputs.next();
                if (port.getValue() <= current.inputs().getOrDefault(port.getKey(), 0L)) continue;
                var node = order.get(port.getKey());
                var block = node == null ? null : blocks.get(node.componentId);
                if (block == null) exports = true;
                else if (member == null) member = block;
                else if (member != block) return true; // coupled blocks cannot be split independently
            } else {
                if (member == null) word.add(PlanStep.batch(current.id(), counts.get(current.id())));
                else member.add(current, exports);
                member = null;
                outputs = null;
            }
        }
        return false;
    }

    private boolean reserve(long needed) {
        if (bytes >= needed) return true;
        if (!budget.tryReserveSpare(needed - bytes)) return false;
        bytes = needed;
        return true;
    }

    GraphPlan<K> result() { return result; }

    @Override public void close() {
        if (check != null) check.reset();
        if (assembly != null) assembly.close();
        budget.release(bytes);
        bytes = 0;
    }
}
