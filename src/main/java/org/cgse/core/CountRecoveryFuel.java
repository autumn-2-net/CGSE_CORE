// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongConsumer;

/** Optional recovery/burn allocation over verified, raw-fed programs. Witness only. */
final class CountRecoveryFuel<K> {
    private static final String GREEDY = "count_burn_greedy", FIXED = "count_burn_fixed";
    private static final String COUNTS = "count_burn_counts", ROUNDING = "count_burn_rounding";

    private record Route<K>(String id, GraphRecipe<K> returned, GraphRecipe<K> burned,
                            K catalyst, long catalystUnits, K fuel, long fuelUnits) {}

    private final RecipeCountModel<K> original;
    private final PlanningBudget budget;
    private Map<K, Long> stock;
    private final List<Route<K>> routes = new ArrayList<>();
    private final Map<String, GraphRecipe<K>> recipes = new LinkedHashMap<>();

    private CountRecoveryFuel(RecipeCountModel<K> original, PlanningBudget budget) {
        this.original = original;
        this.budget = budget;
        stock = original.stock;
    }

    static <K> CountRecoveryFuel<K> compile(RecipeCountModel<K> model, Collection<GraphRecipe<K>> programs, PlanningBudget budget) {
        var view = new CountRecoveryFuel<>(model, budget);
        return view.prepare(programs) ? view : null;
    }

    private boolean prepare(Collection<GraphRecipe<K>> programs) {
        Set<K> produced = new HashSet<>();
        Map<Map<K, Long>, List<GraphRecipe<K>>> byInputs = new HashMap<>();
        for (var recipe : programs) {
            budget.check();
            recipes.put(recipe.id(), recipe);
            produced.addAll(recipe.outputs().keySet());
            if (ordinary(recipe)) byInputs.computeIfAbsent(recipe.inputs(), unused -> new ArrayList<>()).add(recipe);
        }
        Set<String> taken = new HashSet<>();
        Set<K> catalysts = new HashSet<>(), fuels = new HashSet<>();
        for (var returned : programs) {
            budget.check();
            if (!ordinary(returned) || taken.contains(returned.id()) ||
                    Collections.disjoint(returned.inputs().keySet(), returned.outputs().keySet())) continue;
            for (K cost : returned.inputs().keySet()) {
                budget.check();
                if (produced.contains(cost) || original.external.contains(cost)) continue;
                Map<K, Long> inputs = new LinkedHashMap<>(returned.inputs());
                long costUnits = inputs.remove(cost);
                for (var burned : byInputs.getOrDefault(inputs, List.of())) {
                    budget.check();
                    if (taken.contains(burned.id())) continue;
                    Map<K, Long> difference = new LinkedHashMap<>(returned.outputs());
                    if (burned.outputs().entrySet().stream().anyMatch(e -> !e.getValue().equals(difference.remove(e.getKey()))) || difference.size() != 1) continue;
                    K cat = difference.keySet().iterator().next();
                    long catUnits = difference.get(cat);
                    if (cat.equals(cost) || inputs.getOrDefault(cat, 0L) != catUnits || original.external.contains(cat) ||
                            inputs.keySet().stream().anyMatch(key -> !key.equals(cat) && produced.contains(key)))
                        continue;
                    String id = "@recovery_fuel/" + routes.size();
                    while (recipes.containsKey(id)) id += "/";
                    recipes.put(id, new GraphRecipe<>(id, id, burned.slots(), returned.outputs()));
                    taken.add(returned.id());
                    taken.add(burned.id());
                    recipes.remove(returned.id());
                    recipes.remove(burned.id());
                    catalysts.add(cat);
                    fuels.add(cost);
                    routes.add(new Route<>(id, returned, burned, cat, catUnits, cost, costUnits));
                    break;
                }
                if (taken.contains(returned.id())) break;
            }
        }
        if (routes.isEmpty() || !Collections.disjoint(catalysts, fuels)) return false;
        // Account resources are isolated from all remaining programs. No future
        // catalyst/fuel production is used to fund the recovered schedule.
        Set<K> accounts = new HashSet<>(catalysts);
        accounts.addAll(fuels);
        for (var route : routes) {
            budget.check();
            if (sharesAccount(route.burned, accounts, route.catalyst)) return false;
        }
        for (var recipe : programs) if (!taken.contains(recipe.id())) {
            budget.check();
            if (sharesAccount(recipe, accounts, null)) return false;
        }
        budget.note("count_recovery_fuel", "routes=" + routes.size() + "; accounts=" + accounts.size() +
                "; recipes=" + programs.size() + "->" + recipes.size());
        return true;
    }

    private boolean sharesAccount(GraphRecipe<K> recipe, Set<K> accounts, K allowed) {
        for (var ports : List.of(recipe.inputs(), recipe.outputs())) for (var key : ports.keySet()) {
            budget.check();
            if (!key.equals(allowed) && accounts.contains(key)) return true;
        }
        return false;
    }

    private static boolean ordinary(GraphRecipe<?> recipe) {
        return recipe.configurationInputs().isEmpty() && recipe.reusableInputs().isEmpty();
    }

    Collection<GraphRecipe<K>> recipes() {
        return recipes.values();
    }

    // Owned and reserved by the retained entry program; never cached across requests.
    void initialStock(Map<K, Long> stock) { this.stock = stock; }

    Collection<GraphRecipe<K>> pricedRecipes() {
        Map<String, GraphRecipe<K>> priced = new LinkedHashMap<>(recipes);
        for (var route : routes) {
            budget.check();
            priced.put(route.id, new GraphRecipe<>(route.id, route.id, route.returned.slots(), route.returned.outputs()));
        }
        budget.note("count_recovery_fuel", "priced_candidate; bounded_burn_credit; original_accounts_verified_on_lift");
        return priced.values();
    }

    /** Optimistic fuel credit preserves the small source model while guiding it away from expensive choices. */
    Map<K, Long> pricedStock() {
        Map<K, Map<K, Route<K>>> rates = new LinkedHashMap<>();
        for (var route : routes) {
            budget.check();
            rates.computeIfAbsent(route.fuel, unused -> new LinkedHashMap<>()).merge(route.catalyst, route, (a, b) -> BigInteger.valueOf(a.fuelUnits).multiply(BigInteger.valueOf(b.catalystUnits)).compareTo(
                    BigInteger.valueOf(b.fuelUnits).multiply(BigInteger.valueOf(a.catalystUnits))) >= 0 ? a : b);
        }
        Map<K, BigInteger> stock = new LinkedHashMap<>(PlanningInventory.exactAmounts(this.stock));
        rates.forEach((fuel, sources) -> {
            BigInteger credit = BigInteger.ZERO;
            for (var route : sources.values()) {
                budget.check();
                credit = credit.add(available(route.catalyst).max(BigInteger.ZERO).multiply(BigInteger.valueOf(route.fuelUnits))
                        .divide(BigInteger.valueOf(route.catalystUnits)));
            }
            // The stock API is long. A capped candidate is still witness-only,
            // and cannot disprove the full model or the unpriced candidate.
            stock.put(fuel, stock.getOrDefault(fuel, BigInteger.ZERO).add(credit));
        });
        return PlanningInventory.exactSnapshot(stock);
    }

    Allocation fixed(GraphPlan<K> plan, LongConsumer retain) {
        return new Allocation(plan, false, retain);
    }

    Allocation repair(GraphPlan<K> plan, LongConsumer retain) {
        return new Allocation(plan, true, retain);
    }

    private BigInteger available(K key) {
        return PlanningInventory.exactAmount(stock, key).subtract(original.goal(key));
    }

    private boolean seeded(Route<K> route) {
        return stock.getOrDefault(route.catalyst, 0L) >= route.catalystUnits;
    }

    /** Fixed program counts or a joint program/burn repair. Neither local
     * infeasibility nor an interrupted allocation constrains the parent. */
    final class Allocation implements AutoCloseable {
        private final GraphPlan<K> plan;
        private final boolean joint;
        private final LongConsumer retain;
        private Map<String, BigInteger> counts;
        private PlanCountComputation counting;
        private long indexBytes;
        private List<ExactLinearProgram.Constraint> rows;
        private BigInteger[] lower, upper;
        private CountQuickSolve fixed;
        private CountLcg coupled, rounding;
        private AnytimeQueue orders;
        private AnytimeQueue.Ticket ordinary;
        private BigInteger[] proposed;
        private List<PlanStep> prefix;
        private Set<String> removed;
        private PlanRewrite.Cursor rewrite;
        private String liftDetail;
        private PlanStep result;
        private long memory;
        private boolean started, done;

        private Allocation(GraphPlan<K> plan, boolean joint, LongConsumer retain) {
            this.plan = plan;
            this.joint = joint;
            this.retain = retain;
            done = !budget.algorithmEnabled(joint ? COUNTS : GREEDY) && !budget.algorithmEnabled(joint ? ROUNDING : FIXED);
            if (!done) counts = plan.knownPatternTimes();
        }

        boolean step() {
            if (done) return true;
            boolean paused = false;
            try {
                budget.checkpoint();
                paused = !advance();
                return !paused;
            } finally {
                if (!paused) close();
            }
        }

        private boolean advance() {
            if (prefix != null) return rewriteStep();
            if (proposed != null) {
                accept(proposed);
                proposed = null;
                return settled();
            }
            if (!started) {
                // A verified plan normally owns the immutable counts already.
                // A missing index is local work, never a synchronous plan scan.
                if (counts == null) {
                    if (counting == null) counting = new PlanCountComputation(plan.steps());
                    long needed = counting.nextIndexBytes();
                    if (needed > indexBytes && !budget.tryReserveSpare(needed - indexBytes)) return true;
                    indexBytes = Math.max(indexBytes, needed);
                    budget.check();
                    if (counting.step(null)) {
                        counts = counting.result();
                        counting = null;
                    }
                    return false;
                }
                started = true;
                if (joint) prepareRepair();
                else prepareFixed();
                return settled();
            }
            if (!joint) {
                try (var service = budget.algorithm(FIXED)) {
                    if (fixed.advance() != TaskState.FINISHED) return false;
                    proposed = fixed.counts();
                    fixed.close();
                    fixed = null;
                }
                return settled();
            }
            // The same bounded burn equations admit opposite useful dives.
            // Share one service slot. A stalled dive keeps its deductions
            // without preventing the other from reaching a physical lift.
            var ticket = orders.select();
            var solver = ticket == ordinary ? coupled : rounding;
            try (var turn = ticket.begin()) {
                // The ticket owns its setup, including its optional LP. A
                // sibling that never runs must never reserve a second trail.
                if (solver == null) {
                    solver = CountLcg.proposal(rows, lower, upper, budget, false).integerRelaxation();
                    if (ticket == ordinary) coupled = solver;
                    else rounding = solver.lockBranching();
                    if (budget.yieldRequested()) return false;
                }
                if (!solver.step()) return false;
                proposed = solver.counts();
                CountCursor.produced(proposed, budget, ticket);
            }
            ticket.finish();
            solver.close();
            if (ticket == ordinary) coupled = null;
            else rounding = null;
            return settled();
        }

        private boolean settled() {
            return prefix == null && proposed == null && fixed == null && (orders == null || orders.readyPeers() == 0);
        }

        private void accept(BigInteger[] values) {
            if (values != null && valid(values)) {
                var burns = new HashMap<String, BigInteger>();
                var repaired = joint ? new HashMap<String, BigInteger>() : counts;
                int n = routes.size();
                for (int i = 0; i < n; i++) {
                    budget.check();
                    var id = routes.get(i).id;
                    if (joint) repaired.put(id, values[i]);
                    burns.put(id, values[joint ? n + i : i]);
                }
                budget.note("count_recovery_fuel", (joint ? "joint_account_repair" : "exact_account_allocation")
                        + "; variables=" + values.length);
                prepareLift(repaired, burns);
                if (prefix != null) budget.inherit(prefix, values);
            }
        }

        private void prepareLift(Map<String, BigInteger> runs, Map<String, BigInteger> burns) {
            List<PlanStep> first = new ArrayList<>(), last = new ArrayList<>();
            Set<String> replaced = new HashSet<>();
            BigInteger total = BigInteger.ZERO, burned = BigInteger.ZERO;
            for (var route : routes) {
                budget.check();
                replaced.add(route.id);
                BigInteger n = runs.getOrDefault(route.id, BigInteger.ZERO);
                BigInteger burn = burns.getOrDefault(route.id, BigInteger.ZERO), recover = n.subtract(burn);
                // A rejected seed owns no result charge. The other joint
                // search can still offer a different choice of programs.
                if (recover.signum() > 0 && !seeded(route)) return;
                if (recover.signum() > 0) first.add(PlanStep.repeat(new PlanStep.Batch(route.returned.id(), 1), recover));
                if (burn.signum() > 0) last.add(PlanStep.repeat(new PlanStep.Batch(route.burned.id(), 1), burn));
                total = total.add(n);
                burned = burned.add(burn);
            }
            first.addAll(last);
            prefix = first;
            removed = replaced;
            liftDetail = "lifted; runs=" + total + "; burns=" + burned;
        }

        private boolean rewriteStep() {
            try {
                if (rewrite == null) {
                    // The existing allocation includes the route lists. Keep
                    // only those lists while rewriting the shared program.
                    releaseSearch();
                    long bytes = 256L + 512L * routes.size();
                    budget.release(memory - bytes);
                    memory = bytes;
                    var empty = new PlanStep.Sequence(List.of());
                    rewrite = new PlanRewrite.Cursor(plan.steps(), budget, step ->
                            step instanceof PlanStep.Batch batch && removed.contains(batch.recipe()) ? empty : step);
                }
                if (!rewrite.step()) return false;
            } catch (PlanningBudget.Exhausted exhausted) {
                if (exhausted.limit() == PlanningBudget.Limit.MEMORY_LIMIT &&
                        exhausted.site() == PlanningBudget.LimitSite.OTHER) return true;
                throw exhausted;
            }
            prefix.add(rewrite.take(bytes -> memory += bytes));
            var word = new PlanStep.Sequence(prefix);
            budget.inherit(word, prefix);
            budget.note("count_recovery_fuel", liftDetail);
            retain.accept(memory);
            memory = 0;
            result = word;
            return true;
        }

        PlanStep result() { return result; }
        boolean isRepair() { return joint; }

        // The temporary topological index is gone. The model reservation
        // includes the completed input map for the columns it consumes.
        private boolean reserveModel(long bytes) {
            if (bytes > indexBytes && !budget.tryReserve(bytes - indexBytes)) return false;
            if (bytes < indexBytes) budget.release(indexBytes - bytes);
            memory = bytes;
            indexBytes = 0;
            return true;
        }

        private boolean valid(BigInteger[] values) {
            if (values.length != upper.length) return false;
            for (int i = 0; i < values.length; i++) {
                budget.check();
                if (values[i].signum() < 0 || values[i].compareTo(upper[i]) > 0) return false;
            }
            for (var row : rows) {
                BigInteger total = BigInteger.ZERO;
                for (var term : row.terms().entrySet()) {
                    budget.check();
                    total = total.add(term.getValue().multiply(values[term.getKey()]));
                }
                if (total.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }

        /** Only burn choices are variables. Try one linear pass by best
         * avoided fuel per catalyst, then let exact allocation choose jointly. */
        private void prepareFixed() {
            if (indexBytes > 0 && counts.size() > routes.size()) {
                var used = new HashMap<String, BigInteger>();
                for (var route : routes) {
                    budget.check();
                    var count = counts.get(route.id);
                    if (count != null) used.put(route.id, count);
                }
                counts = used;
            }
            if (!reserveModel(2048L + 1536L * routes.size())) return;
            Map<K, BigInteger> fuelNeed = new LinkedHashMap<>(), catAvailable = new LinkedHashMap<>();
            for (var route : routes) {
                budget.check();
                BigInteger n = counts.getOrDefault(route.id, BigInteger.ZERO);
                fuelNeed.merge(route.fuel, n.multiply(BigInteger.valueOf(route.fuelUnits)), BigInteger::add);
                catAvailable.put(route.catalyst, available(route.catalyst));
            }
            if (catAvailable.values().stream().anyMatch(value -> value.signum() < 0)) return;
            for (var entry : fuelNeed.entrySet()) {
                BigInteger available = available(entry.getKey());
                if (available.signum() < 0) return;
                entry.setValue(entry.getValue().subtract(available).max(BigInteger.ZERO));
            }
            if (budget.algorithmEnabled(GREEDY)) {
                try (var service = budget.algorithm(GREEDY)) {
                    var burns = greedy(counts, fuelNeed, catAvailable);
                    if (burns != null) {
                        prepareLift(counts, burns);
                        if (prefix != null) budget.produced(prefix, null);
                        return;
                    }
                }
            }
            if (!budget.algorithmEnabled(FIXED)) return;
            try (var service = budget.algorithm(FIXED)) {
                prepareExact(fuelNeed, catAvailable);
            }
        }

        private void prepareExact(Map<K, BigInteger> fuelNeed, Map<K, BigInteger> catAvailable) {
            BigInteger[] lower = new BigInteger[routes.size()];
            upper = new BigInteger[routes.size()];
            Arrays.fill(lower, BigInteger.ZERO);
            Map<K, Map<Integer, BigInteger>> catalysts = new LinkedHashMap<>(), fuels = new LinkedHashMap<>();
            for (int i = 0; i < routes.size(); i++) {
                budget.check();
                var route = routes.get(i);
                upper[i] = counts.getOrDefault(route.id, BigInteger.ZERO).min(catAvailable.get(route.catalyst).divide(BigInteger.valueOf(route.catalystUnits)));
                catalysts.computeIfAbsent(route.catalyst, unused -> new LinkedHashMap<>()).put(i, BigInteger.valueOf(route.catalystUnits));
                fuels.computeIfAbsent(route.fuel, unused -> new LinkedHashMap<>()).put(i, BigInteger.valueOf(route.fuelUnits).negate());
            }
            rows = new ArrayList<>();
            catalysts.forEach((key, terms) -> rows.add(new ExactLinearProgram.Constraint(terms, catAvailable.get(key))));
            fuels.forEach((key, terms) -> rows.add(new ExactLinearProgram.Constraint(terms, fuelNeed.get(key).negate())));
            fixed = new CountQuickSolve(rows, lower, upper, budget, false, false);
        }

        /** Changing program counts as well requires the material balances. */
        private void prepareRepair() {
            int n = routes.size();
            if (n > (Integer.MAX_VALUE - 8) / 2) return;
            long bytes = 4096L + 2048L * n + 128L * original.keys.size() + 512L * recipes.values().stream()
                    .mapToLong(r -> (long) r.inputs().size() + r.outputs().size()).sum();
            if (!reserveModel(bytes)) return;
            Set<String> variable = new HashSet<>();
            routes.forEach(r -> variable.add(r.id));
            Map<K, BigInteger> available = new LinkedHashMap<>();
            for (K key : original.keys) {
                budget.check();
                available.put(key, available(key));
            }
            Map<K, Map<Integer, BigInteger>> materials = new LinkedHashMap<>();
            lower = new BigInteger[2 * n];
            upper = new BigInteger[2 * n];
            Arrays.fill(lower, BigInteger.ZERO);
            for (var recipe : recipes.values()) if (!variable.contains(recipe.id())) {
                var times = counts.getOrDefault(recipe.id(), BigInteger.ZERO);
                var summary = SequenceSummary.recipe(recipe);
                for (var term : summary.delta().entrySet()) {
                    budget.check();
                    available.compute(term.getKey(), (key, value) -> (value == null ? available(key) : value).add(term.getValue().multiply(times)));
                }
            }
            counts = null;
            rows = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                var route = routes.get(i);
                // Only this isolated projection has no other way to supply
                // the catalyst. A return preserves it, a burn consumes it.
                // Retain the material rows even for an unusable route.
                BigInteger bound = seeded(route) ? null : BigInteger.ZERO;
                for (var input : route.burned.inputs().entrySet()) {
                    budget.check();
                    if (input.getKey().equals(route.catalyst) || original.external.contains(input.getKey())) continue;
                    // prepare() established that these inputs have no producer.
                    var capacity = PlanningInventory.exactAmount(stock, input.getKey()).divide(BigInteger.valueOf(input.getValue()));
                    bound = bound == null ? capacity : bound.min(capacity);
                }
                if (bound == null) return; // No invented finite domain.
                upper[i] = bound;
                upper[n + i] = available(route.catalyst).max(BigInteger.ZERO).divide(BigInteger.valueOf(route.catalystUnits)).min(bound);
                var summary = SequenceSummary.recipe(route.returned);
                for (var term : summary.delta().entrySet()) {
                    budget.check();
                    if (!original.external.contains(term.getKey())) materials.computeIfAbsent(term.getKey(), unused -> new LinkedHashMap<>())
                            .put(i, term.getValue().negate());
                }
                materials.computeIfAbsent(route.fuel, unused -> new LinkedHashMap<>()).put(n + i, BigInteger.valueOf(route.fuelUnits).negate());
                materials.computeIfAbsent(route.catalyst, unused -> new LinkedHashMap<>()).put(n + i, BigInteger.valueOf(route.catalystUnits));
                rows.add(new ExactLinearProgram.Constraint(Map.of(n + i, BigInteger.ONE, i, BigInteger.ONE.negate()), BigInteger.ZERO));
            }
            materials.forEach((key, terms) -> rows.add(new ExactLinearProgram.Constraint(terms, available.getOrDefault(key, available(key)))));
            orders = AnytimeQueue.variants(budget);
            ordinary = orders.optional("joint burn counts", COUNTS);
            orders.optional("joint burn rounding", ROUNDING);
        }

        private void releaseSearch() {
            if (orders != null) orders.finish();
            orders = null;
            ordinary = null;
            if (fixed != null) { fixed.close(); fixed = null; }
            if (coupled != null) { coupled.close(); coupled = null; }
            if (rounding != null) { rounding.close(); rounding = null; }
            rows = null;
            lower = upper = proposed = null;
            counting = null;
            counts = null;
            budget.release(indexBytes);
            indexBytes = 0;
        }

        @Override public void close() {
            releaseSearch();
            if (rewrite != null) rewrite.close();
            rewrite = null;
            prefix = null;
            removed = null;
            liftDetail = null;
            budget.release(memory);
            memory = 0;
            done = true;
        }
    }

    private Map<String, BigInteger> greedy(Map<String, BigInteger> counts, Map<K, BigInteger> need,
                                          Map<K, BigInteger> available) {
        var ordered = new ArrayList<>(routes);
        ordered.sort((a, b) -> {
            budget.check();
            return BigInteger.valueOf(b.fuelUnits).multiply(BigInteger.valueOf(a.catalystUnits))
                    .compareTo(BigInteger.valueOf(a.fuelUnits).multiply(BigInteger.valueOf(b.catalystUnits)));
        });
        var remaining = new HashMap<>(available);
        var gaps = new HashMap<>(need);
        var burns = new HashMap<String, BigInteger>();
        for (var route : ordered) {
            budget.check();
            var deficit = gaps.get(route.fuel);
            if (deficit.signum() <= 0) continue;
            var cost = BigInteger.valueOf(route.fuelUnits);
            var cat = BigInteger.valueOf(route.catalystUnits);
            var capacity = remaining.get(route.catalyst).divide(cat).min(counts.getOrDefault(route.id, BigInteger.ZERO));
            var burn = capacity.min(CheckedAmounts.ceilDiv(deficit, cost));
            if (burn.signum() == 0) continue;
            burns.put(route.id, burn);
            remaining.put(route.catalyst, remaining.get(route.catalyst).subtract(cat.multiply(burn)));
            gaps.put(route.fuel, deficit.subtract(cost.multiply(burn)));
        }
        return gaps.values().stream().anyMatch(gap -> gap.signum() > 0) ? null : burns;
    }
}
