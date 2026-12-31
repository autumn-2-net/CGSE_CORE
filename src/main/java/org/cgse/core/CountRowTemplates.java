// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A paid material consequence and its exact proof. A different numeric
 * premise can reuse the rule only through a fresh derivation. */
final class CountRowTemplates {

    private static final int MAX_PARENTS = 16, MAX_TERMS = 128, MAX_BITS = 1024;
    private static final long SNAPSHOT_BYTES = 1024;
    private static final long RESIDENT_BYTES = 2L << 20, PREPARATION_BYTES = 3L << 20;
    private record Parent(Object key, Map<String, BigInteger> supply, BigInteger divisor, BigInteger weight) {}
    private record Scope(int variables, GraphMode mode, List<BigInteger> upper,
                         Map<Integer, String> columns) {}
    private record Template(List<Parent> parents, BigInteger divisor, Scope scope,
                            Consequence result, CountProof.Derivation proof, long bytes, long fixedTicks) {}
    private record Snapshot(List<Template> templates, long bytes, long revision) {}
    private record Placement(long revision, Template replace) {}
    private record Binding(int row, BigInteger divisor, BigInteger weight) {}
    /** Both paths deliver an already normalized and sized row. */
    static final class Consequence {
        private final ExactLinearProgram.Constraint row, normalized;
        private final long bytes;
        private final boolean singleParent;

        private Consequence(ExactLinearProgram.Constraint row, ExactLinearProgram.Constraint normalized,
                            long bytes, int parents) {
            this.row = row;
            this.normalized = normalized;
            this.bytes = bytes;
            singleParent = parents == 1;
        }

        ExactLinearProgram.Constraint row() { return row; }
        ExactLinearProgram.Constraint normalized() { return normalized; }
        long bytes() { return bytes; }
        boolean singleParent() { return singleParent; }
    }
    private final Deque<Template> templates = new ArrayDeque<>();
    private long hits, misses, evictions, memory, revision, preparationMemory;

    private static final class Stop extends RuntimeException {
        Stop() { super(null, null, false, false); }
    }

    private static void save(PlanningBudget budget) {
        if (!budget.tryCacheScan(1)) throw new Stop();
    }

    synchronized GraphCompiler.CacheEntry cacheMetrics() {
        return new GraphCompiler.CacheEntry(templates.size(), memory / 256, memory + preparationMemory, hits, misses, evictions);
    }

    /** Only accept a cut already checked by CountViewCuts, with a known
     * unconditional source for each parent. Saving copies signatures and
     * renumbers proof references. It never calculates a coefficient or bound. */
    void remember(RecipeCountModel<?> model, CountModelViews owner, CountViewCuts.Certified certified,
                  PlanningBudget budget) {
        var cut = certified.cut;
        if (!owner.sharesCuts(certified.view) || certified.view.inverse() != null ||
                certified.view.substitution() != null || cut.parents().isEmpty() ||
                cut.parents().size() > MAX_PARENTS || cut.divisor().signum() <= 0 ||
                cut.divisor().bitLength() > MAX_BITS || cut.row().terms().size() > MAX_TERMS ||
                model.recipes.size() > CountProof.MAX_VARIABLES || cut.row().upper().bitLength() > 2 * MAX_BITS) return;
        var source = certified.view.rows();
        long scratch = 262144 + SNAPSHOT_BYTES;
        for (int id : cut.parents().keySet()) {
            if (source.get(id).terms().size() > MAX_TERMS) return;
            scratch += 1024L * source.get(id).terms().size();
        }
        if (!reservePreparation(scratch)) return;
        try {
            List<Parent> parents = new ArrayList<>();
            List<Integer> rows = new ArrayList<>();
            List<BigInteger> upper = new ArrayList<>();
            Map<Integer, String> columns = new TreeMap<>();
            long bytes = 1024L + 768L * cut.parents().size() + 768L * cut.row().terms().size();
            for (var term : cut.parents().entrySet()) {
                save(budget);
                if (term.getValue().signum() <= 0 || term.getValue().bitLength() > MAX_BITS) return;
                var origin = owner.materialRow(model, certified, term.getKey());
                if (origin == null || origin.divisor().bitLength() > MAX_BITS) return;
                int id = origin.slot();
                var row = model.constraints.get(id);
                if (row.upper().bitLength() > MAX_BITS) return;
                var supply = signature(model, row, columns, budget);
                if (supply == null) return;
                parents.add(new Parent(model.rowKeys.get(id), supply, origin.divisor(), term.getValue()));
                rows.add(id);
                upper.add(row.upper());
                for (var name : supply.keySet()) bytes += 896L + 2L * name.length();
                if (bytes > 262144) return;
            }
            var scope = new Scope(model.recipes.size(), model.graphMode, List.copyOf(upper),
                    Collections.unmodifiableMap(columns));
            var placement = placement(parents, cut.divisor(), scope, budget);
            if (placement == null) return;

            List<CountProof.Row> axioms = new ArrayList<>();
            List<CountProof.Combination> steps = new ArrayList<>();
            Map<Integer, BigInteger> localParents = new TreeMap<>();
            for (int parentId : cut.parents().keySet()) {
                int premise = axioms.size();
                var parent = parents.get(premise);
                axioms.add(copy(model.constraints.get(rows.get(premise)), budget));
                if (!parent.divisor.equals(BigInteger.ONE)) {
                    steps.add(new CountProof.Combination(Map.of(premise, BigInteger.ONE), parent.divisor,
                            copy(source.get(parentId), budget)));
                    premise = parents.size() + steps.size() - 1;
                }
                localParents.put(premise, parent.weight);
            }
            steps.add(new CountProof.Combination(localParents, cut.divisor(), copy(cut.row(), budget)));
            var proof = new CountProof.Derivation("current_inventory_template", scope.variables, axioms, steps);
            long normalizedBytes = CountConflictPool.rowBytes(certified.normalized, () -> save(budget));
            if (certified.normalized != cut.row()) bytes += 128L + normalizedBytes;
            if (bytes > 262144) return;
            var result = new Consequence(cut.row(), certified.normalized, normalizedBytes, parents.size());
            long fixedTicks = fixedTicks(proof, scope.columns.size(), budget);
            var candidate = new Template(List.copyOf(parents), cut.divisor(), scope, result, proof, bytes, fixedTicks);
            if (publish(candidate, placement, budget)) budget.note("count_row_template", "retained; parents=" + parents.size() +
                    "; material_derivation_steps=" + steps.size());
        } catch (Stop ignored) {
            // Optional storage cannot veto the already verified fact.
        } catch (RuntimeException failure) {
            budget.failedPreparation("count_row_template", failure);
        } finally { releasePreparation(scratch); }
    }

    private static CountProof.Row copy(ExactLinearProgram.Constraint row, PlanningBudget budget) {
        if (!budget.tryCacheScan(1 + row.terms().size())) throw new Stop();
        return CountProof.row(row);
    }

    private static long arithmetic(int bits, BigInteger factor) {
        return PlanningBudget.WORK_SCALE + PlanningBudget.operationTicks(PlanningBudget.Operation.INTEGER,
                Math.max(bits, factor.bitLength()));
    }

    /** Estimate visits from the recorded proof, without recomputing any
     * product. CountProof inspects each axiom and consequence, then visits
     * each cited parent, its coefficients and the union of its columns. */
    private static long fixedTicks(CountProof.Derivation proof, int columns, PlanningBudget budget) {
        long checks = proof.axioms().size() + proof.steps().size();
        long ticks = 0;
        int n = proof.axioms().size();
        var combination = proof.steps().get(proof.steps().size() - 1);
        for (var step : proof.steps()) {
            boolean last = step == combination;
            for (var term : step.parents().entrySet()) {
                int id = term.getKey();
                var cited = id < n ? proof.axioms().get(id) : proof.steps().get(id - n).consequence();
                checks += 1 + cited.terms().size();
                if (!last) checks += cited.terms().size();
                for (var value : cited.terms().values()) {
                    save(budget);
                    ticks += arithmetic(value.bitLength(), last ? term.getValue() : step.divisor());
                }
            }
        }
        for (var value : combination.consequence().terms().values()) {
            save(budget);
            ticks += arithmetic(productBits(value.bitLength(), combination.divisor()), combination.divisor());
        }
        // The proof fixes the vector's support. Freshly normalizing the
        // result for the pool costs a row visit and one per coefficient.
        return ticks + (checks + columns + 1 + combination.consequence().terms().size()) * PlanningBudget.WORK_SCALE;
    }

    private static int productBits(int bits, BigInteger factor) {
        return factor.equals(BigInteger.ONE) ? bits : bits + factor.bitLength();
    }

    /** Changed RHS work is optional. Do not lose previously matched rows
     * to an unfunded reconstruction. This check debits no solver work. */
    private static boolean funded(RecipeCountModel<?> model, List<Binding> parents, BigInteger divisor, long ticks,
                                  PlanningBudget budget) {
        int largest = 0;
        for (var parent : parents) {
            budget.cacheScan();
            int bits = model.constraints.get(parent.row).upper().bitLength();
            if (!parent.divisor.equals(BigInteger.ONE)) ticks += arithmetic(bits, parent.divisor);
            ticks += arithmetic(bits, parent.weight);
            largest = Math.max(largest, productBits(bits, parent.weight));
        }
        int growth = Integer.SIZE - Integer.numberOfLeadingZeros(parents.size() - 1);
        ticks += arithmetic(largest + growth, divisor);
        return budget.remainingWork() >= (ticks + PlanningBudget.WORK_SCALE - 1) / PlanningBudget.WORK_SCALE;
    }

    private synchronized boolean reservePreparation(long bytes) {
        if (bytes > PREPARATION_BYTES - preparationMemory) return false;
        preparationMemory += bytes;
        return true;
    }

    private synchronized void releasePreparation(long bytes) { preparationMemory -= bytes; }

    private synchronized Snapshot snapshot() {
        return new Snapshot(List.copyOf(templates), memory, revision);
    }

    private synchronized Snapshot retentionSnapshot() {
        if (!reservePreparation(memory)) return null;
        return snapshot();
    }

    private Placement placement(List<Parent> parents, BigInteger divisor, Scope scope, PlanningBudget budget) {
        var snapshot = retentionSnapshot();
        if (snapshot == null) throw new Stop();
        try {
            candidate:
            for (var old : snapshot.templates) {
                budget.cacheScan();
                if (!old.divisor.equals(divisor) || old.parents.size() != parents.size()) continue;
                for (int i = 0; i < parents.size(); i++) {
                    budget.cacheScan();
                    var stored = old.parents.get(i);
                    var parent = parents.get(i);
                    if (!stored.key.equals(parent.key) || !stored.weight.equals(parent.weight) ||
                            !stored.divisor.equals(parent.divisor) ||
                            !sameSupply(stored.supply, parent.supply, budget)) continue candidate;
                }
                return sameScope(old.scope, scope, budget) ? null : new Placement(snapshot.revision, old);
            }
            return new Placement(snapshot.revision, null);
        } finally { releasePreparation(snapshot.bytes); }
    }

    private static boolean sameScope(Scope previous, Scope current, PlanningBudget budget) {
        if (previous.mode != current.mode ||
                previous.columns.size() != current.columns.size()) return false;
        for (int i = 0; i < current.upper.size(); i++) {
            budget.cacheScan();
            if (!previous.upper.get(i).equals(current.upper.get(i))) return false;
        }
        for (var entry : previous.columns.entrySet()) {
            budget.cacheScan();
            if (!entry.getValue().equals(current.columns.get(entry.getKey()))) return false;
        }
        return true;
    }

    private static boolean sameSupply(Map<String, BigInteger> expected, Map<String, BigInteger> current,
                                      PlanningBudget budget) {
        if (expected.size() != current.size()) return false;
        for (var term : expected.entrySet()) {
            budget.cacheScan();
            if (!term.getValue().equals(current.get(term.getKey()))) return false;
        }
        return true;
    }

    /** Only a newly certified publication may refresh an existing rule.
     * Read-only replay cannot resurrect a concurrently evicted template. */
    private boolean publish(Template candidate, Placement placement, PlanningBudget budget) {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt != 0) {
                placement = placement(candidate.parents, candidate.divisor, candidate.scope, budget);
                if (placement == null) return false;
            }
            save(budget);
            synchronized (this) {
                if (revision != placement.revision) continue;
                var prior = placement.replace;
                if (prior != null) {
                    templates.removeIf(item -> item == prior);
                    memory -= prior.bytes;
                }
                while (!templates.isEmpty() && (templates.size() >= 32 || memory + candidate.bytes > RESIDENT_BYTES)) {
                    memory -= templates.removeLast().bytes;
                    evictions++;
                }
                templates.addFirst(candidate);
                memory += candidate.bytes;
                revision++;
                return true;
            }
        }
        return false;
    }

    /** A matched rule does not yet prove a cut for the current rows.
     * Keep only the paid rule's multipliers and current parent ordinals.
     * No snapshot or earlier inventory needs to stay pinned. */
    final class Replay {
        private final RecipeCountModel<?> model;
        private final List<Binding> parents;
        private final BigInteger divisor;
        private final long ticks, workspace;

        private Replay(RecipeCountModel<?> model, Template template, List<Binding> parents) {
            this.model = model;
            this.parents = parents;
            divisor = template.divisor;
            ticks = template.fixedTicks;
            long terms = 0;
            for (var parent : parents) terms += model.constraints.get(parent.row).terms().size();
            workspace = 262144L + 1024L * terms + 512L * Math.min(MAX_TERMS, terms);
        }

        long bytes() { return 512L + 512L * parents.size(); }
        boolean singleParent() { return parents.size() == 1; }

        Consequence derive(PlanningBudget budget) {
            Consequence cut = null;
            try {
                if (!funded(model, parents, divisor, ticks, budget) ||
                        !budget.tryReserveSpare(workspace)) return null;
                try {
                    cut = rebuild(model, parents, divisor, budget);
                    return cut;
                } catch (Stop ignored) {
                    return null;
                } finally {
                    budget.release(workspace);
                }
            } finally {
                synchronized (CountRowTemplates.this) {
                    if (cut == null) misses++; else hits++;
                }
            }
        }
    }

    List<Consequence> reuse(RecipeCountModel<?> model, PlanningBudget budget,
                            java.util.function.Consumer<Replay> defer) {
        budget.cacheScan();
        if (model.recipes.size() > CountProof.MAX_VARIABLES || !budget.tryReserveSpare(SNAPSHOT_BYTES)) return List.of();
        long scratch = SNAPSHOT_BYTES, localHits = 0, localMisses = 0;
        var matching = new Matching(model, budget);
        List<Consequence> result = new ArrayList<>();
        try {
            var snapshot = snapshot();
            if (snapshot.templates.isEmpty()) return List.of();
            // Concurrent eviction may leave this request as the sole owner.
            long workspace = snapshot.bytes;
            for (var template : snapshot.templates) {
                budget.cacheScan();
                long terms = 0;
                for (var parent : template.parents) {
                    budget.cacheScan();
                    terms += parent.supply.size();
                }
                workspace += 256L + 224L * terms;
            }
            if (!budget.tryReserveSpare(workspace)) return List.of();
            scratch += workspace;
            for (var template : snapshot.templates) {
                List<Binding> parents;
                boolean exact;
                try {
                    parents = matching.bind(template);
                    exact = parents != null && matching.exact(template, parents);
                } catch (RuntimeException failure) {
                    budget.failedLookup("count_row_template", failure);
                    parents = null;
                    exact = false;
                }
                if (parents == null) { localMisses++; continue; }
                if (!exact) {
                    defer.accept(new Replay(model, template, parents));
                    continue;
                }
                budget.exportProof(sink -> {
                    var proof = template.proof;
                    int width = model.recipes.size();
                    sink.add(proof.variables() == width ? proof :
                            new CountProof.Derivation(proof.scope(), width, proof.axioms(), proof.steps()));
                });
                result.add(template.result);
                localHits++;
            }
        } finally {
            synchronized (this) { hits += localHits; misses += localMisses; }
            budget.release(scratch + matching.indexBytes);
        }
        if (!result.isEmpty()) budget.note("count_row_template", "replayed=" + result.size() + "; current_rhs; complete_supply_match");
        return List.copyOf(result);
    }

    /** Only match immutable premises here. Rebuilding and checking the
     * consequence is a separate operation on the current request. */
    private static final class Matching {
        private final RecipeCountModel<?> model;
        private final PlanningBudget budget;
        private final Map<Integer, Map<String, BigInteger>> signatures = new HashMap<>();
        private Map<Object, Integer> positions;
        private long signatureBytes, indexBytes;

        Matching(RecipeCountModel<?> model, PlanningBudget budget) {
            this.model = model;
            this.budget = budget;
        }

        private Integer position(Object key) {
            budget.cacheScan();
            Integer id = model.ids.get(key);
            if (id == null || model.external.contains(key)) return null;
            if (id < model.rowKeys.size() && key.equals(model.rowKeys.get(id))) return id;
            // Supplied materials can leave holes in the physical key table.
            if (positions == null) {
                if (indexBytes == 0) {
                    long bytes = 96L * model.rowKeys.size();
                    if (!budget.tryReserveSpare(bytes)) return null;
                    indexBytes = bytes;
                }
                var rows = new HashMap<Object, Integer>();
                for (int i = 0; i < model.rowKeys.size(); i++) {
                    budget.cacheScan();
                    rows.put(model.rowKeys.get(i), i);
                }
                positions = rows;
            }
            return positions.get(key);
        }

        boolean exact(Template template, List<Binding> parents) {
            var scope = template.scope;
            // bind() already checked each supplier by recipe id. Derivations
            // cite local axioms. Neither a catalog row move nor a permutation
            // of equal coefficients changes a proof in these coordinates.
            if (scope.mode != model.graphMode) return false;
            for (int i = 0; i < parents.size(); i++) {
                budget.cacheScan();
                var current = model.constraints.get(parents.get(i).row);
                var axiom = template.proof.axioms().get(i);
                if (!axiom.upper().equals(current.upper())) return false;
                budget.cacheScans(current.terms().size());
                if (!axiom.terms().equals(current.terms())) return false;
            }
            return true;
        }

        List<Binding> bind(Template template) {
            List<Binding> parents = new ArrayList<>();
            for (var parent : template.parents) {
                Integer id = position(parent.key);
                if (id == null || model.constraints.get(id).upper().bitLength() > MAX_BITS) return null;
                var supply = signatures.get(id);
                if (supply == null) {
                    supply = signature(model, model.constraints.get(id), null, budget);
                    if (supply == null) return null;
                    long bytes = 256L + 192L * supply.size();
                    if (signatureBytes + bytes <= 65536) {
                        signatures.put(id, supply);
                        signatureBytes += bytes;
                    }
                }
                // A new producer changes the complete material signature.
                if (!sameSupply(parent.supply, supply, budget)) return null;
                parents.add(new Binding(id, parent.divisor, parent.weight));
            }
            return parents;
        }
    }

    private static Map<String, BigInteger> signature(RecipeCountModel<?> model, ExactLinearProgram.Constraint row,
                                                     Map<Integer, String> columns, PlanningBudget budget) {
        if (row.terms().size() > MAX_TERMS) return null;
        Map<String, BigInteger> result = new TreeMap<>();
        for (var term : row.terms().entrySet()) {
            if (columns == null) budget.cacheScan();
            else save(budget);
            if (term.getValue().signum() == 0 || term.getValue().bitLength() > MAX_BITS ||
                    term.getKey() < 0 || term.getKey() >= model.recipes.size()) return null;
            String id = model.recipes.get(term.getKey()).id();
            if (result.put(id, term.getValue()) != null) return null;
            if (columns != null) columns.put(term.getKey(), id);
        }
        return Map.copyOf(result);
    }

    private static BigInteger product(BigInteger a, BigInteger b, PlanningBudget budget) {
        budget.check();
        if (a.bitLength() + b.bitLength() > 2 * MAX_BITS) throw new Stop();
        budget.operation(PlanningBudget.Operation.INTEGER, Math.max(a.bitLength(), b.bitLength()));
        return a.multiply(b);
    }

    /** Recompute RHS and independently verify the same exact integer derivation on current axioms. */
    private static Consequence rebuild(RecipeCountModel<?> model, List<Binding> parents,
                                       BigInteger divisor, PlanningBudget budget) {
        Map<Integer, BigInteger> sum = new TreeMap<>(), localParents = new TreeMap<>();
        List<CountProof.Row> axioms = new ArrayList<>();
        List<CountProof.Combination> steps = new ArrayList<>();
        BigInteger upper = BigInteger.ZERO;
        for (var parent : parents) {
            var row = model.constraints.get(parent.row);
            if (row.upper().bitLength() > MAX_BITS) return null;
            int premise = axioms.size();
            axioms.add(CountProof.row(row));
            if (!parent.divisor.equals(BigInteger.ONE)) {
                row = divide(row.terms(), row.upper(), parent.divisor, budget);
                if (row == null) return null;
                steps.add(new CountProof.Combination(Map.of(premise, BigInteger.ONE), parent.divisor, CountProof.row(row)));
                premise = parents.size() + steps.size() - 1;
            }
            localParents.put(premise, parent.weight);
            upper = upper.add(product(row.upper(), parent.weight, budget));
            for (var term : row.terms().entrySet()) {
                var value = sum.getOrDefault(term.getKey(), BigInteger.ZERO).add(product(term.getValue(), parent.weight, budget));
                if (value.signum() == 0) sum.remove(term.getKey());
                else sum.put(term.getKey(), value);
                if (sum.size() > MAX_TERMS || value.bitLength() > 2 * MAX_BITS) return null;
            }
            if (upper.bitLength() > 2 * MAX_BITS) return null;
        }
        var row = divide(sum, upper, divisor, budget);
        if (row == null) return null;
        steps.add(new CountProof.Combination(localParents, divisor, CountProof.row(row)));
        var proof = new CountProof.Derivation("current_inventory_template", model.recipes.size(), axioms, steps);
        if (CountProof.replay(proof, budget, CountProof::verify) != CountProof.Verdict.VERIFIED) return null;
        budget.charge(1L + row.terms().size());
        var normalized = CountReduction.normalize(row);
        long bytes = CountConflictPool.rowBytes(normalized, budget::cacheScan);
        budget.exportProof(sink -> sink.add(proof));
        return new Consequence(row, normalized, bytes, parents.size());
    }

    private static ExactLinearProgram.Constraint divide(Map<Integer, BigInteger> terms, BigInteger upper,
                                                        BigInteger divisor, PlanningBudget budget) {
        Map<Integer, BigInteger> divided = new TreeMap<>();
        for (var term : terms.entrySet()) {
            budget.check();
            budget.operation(PlanningBudget.Operation.INTEGER, Math.max(term.getValue().bitLength(), divisor.bitLength()));
            var qr = term.getValue().divideAndRemainder(divisor);
            if (qr[1].signum() != 0) return null;
            divided.put(term.getKey(), qr[0]);
        }
        return new ExactLinearProgram.Constraint(divided, floor(upper, divisor, budget));
    }

    private static BigInteger floor(BigInteger upper, BigInteger divisor, PlanningBudget budget) {
        budget.check();
        budget.operation(PlanningBudget.Operation.INTEGER, Math.max(upper.bitLength(), divisor.bitLength()));
        return IntegerBounds.floor(upper, divisor);
    }
}
