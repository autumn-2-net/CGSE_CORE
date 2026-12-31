// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongConsumer;

/** Optional recovery/burn allocation over verified, raw-fed programs. Witness only. */
final class CountRecoveryFuel<K> implements AutoCloseable {
    static final String GREEDY = "count_burn_greedy", FIXED = "count_burn_fixed";
    private static final String COUNTS = "count_burn_counts", ROUNDING = "count_burn_rounding";

    record Route<K>(String id, GraphRecipe<K> returned, GraphRecipe<K> burned,
                    K catalyst, long catalystUnits, K fuel, long fuelUnits) {}

    private final RecipeCountModel<K> original;
    private final PlanningBudget budget;
    private Map<K, Long> stock;
    private final List<Route<K>> routes;
    private final List<GraphRecipe<K>> recipes;
    private long retained;
    private final long ports;

    CountRecoveryFuel(RecipeCountModel<K> original, PlanningBudget budget, List<Route<K>> routes,
                      List<GraphRecipe<K>> recipes, long retained, long ports) {
        this.original = original;
        this.budget = budget;
        this.stock = original.stock;
        this.routes = routes;
        this.recipes = recipes;
        this.retained = retained;
        this.ports = ports;
    }

    static boolean enabled(PlanningBudget budget) {
        return budget.algorithmEnabled(GREEDY) || budget.algorithmEnabled(FIXED) ||
                budget.algorithmEnabled(COUNTS) || budget.algorithmEnabled(ROUNDING);
    }

    /** A projected row retains the exact slot order and binding of the chosen side. */
    static final class Program<K> {
        private final String id;
        private final GraphRecipe.Assembly<K> row;
        private final Iterator<GraphRecipe.Slot<K>> inputs;
        private final Iterator<Map.Entry<K, Long>> outputs;

        Program(Route<K> route, boolean priced) {
            id = route.id;
            var slots = (priced ? route.returned : route.burned).slots();
            row = new GraphRecipe.Assembly<>(slots.size());
            inputs = slots.iterator();
            outputs = route.returned.outputs().entrySet().iterator();
        }

        static long bytes(Route<?> route, boolean priced) {
            var input = priced ? route.returned : route.burned;
            return 384L + 8L * input.slots().size() + 96L * (input.inputs().size() + (long) route.returned.outputs().size());
        }

        GraphRecipe<K> advance(PlanningBudget budget) {
            do {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (inputs.hasNext()) row.input(inputs.next());
                else {
                    var term = outputs.next();
                    row.output(term.getKey(), term.getValue());
                    if (!outputs.hasNext()) return row.finish(id, id);
                }
            } while (budget.continueTurn());
            return null;
        }
    }

    List<GraphRecipe<K>> recipes() { return recipes; }

    // Owned and reserved by the retained entry program; never cached across requests.
    void initialStock(Map<K, Long> stock) { this.stock = stock; }

    @Override public void close() {
        budget.release(retained);
        retained = 0;
    }

    Pricing pricing() { return new Pricing(); }

    /** Optimistic credits guide a separate positive-only attempt. Its columns and
     * exact stock are owned until that child ends, including across suspension. */
    final class Pricing implements AutoCloseable {
        private final Map<K, Long> opening = stock;
        private final List<GraphRecipe<K>> rows = new ArrayList<>();
        private final Map<K, Map<K, Route<K>>> rates = new LinkedHashMap<>();
        private final Map<K, BigInteger> credits = new LinkedHashMap<>();
        private final PlanningInventory.ExactBuilder<K> priced = new PlanningInventory.ExactBuilder<>();
        private Iterator<Map.Entry<K, Map<K, Route<K>>>> groups;
        private Iterator<Route<K>> sources;
        private Iterator<Map.Entry<K, Long>> inventory;
        private Iterator<Map.Entry<K, BigInteger>> extra;
        private Program<K> program;
        private K fuel;
        private BigInteger credit;
        private int index;
        private long bytes;
        private List<GraphRecipe<K>> result;
        private Map<K, Long> amounts;
        private boolean done;

        boolean step() {
            if (done) return true;
            try {
                if (bytes == 0 && !reserve(1024L + 16L * recipes.size() + 512L * routes.size() + 176L * opening.size()))
                    return done = true;
                int fixed = recipes.size() - routes.size();
                do {
                    if (index < fixed) {
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        rows.add(recipes.get(index++));
                    } else if (index < recipes.size()) {
                        if (program == null) {
                            var route = routes.get(index - fixed);
                            if (!reserve(Program.bytes(route, true))) return done = true;
                            budget.check();
                            rates.computeIfAbsent(route.fuel, unused -> new LinkedHashMap<>())
                                    .merge(route.catalyst, route, (a, b) -> compareRates(a, b) >= 0 ? a : b);
                            program = new Program<>(route, true);
                        } else {
                            var value = program.advance(budget);
                            if (value == null) return false;
                            rows.add(value);
                            program = null;
                            index++;
                        }
                    } else if (groups == null) {
                        groups = rates.entrySet().iterator();
                        inventory = opening.entrySet().iterator();
                    } else if (sources != null || groups.hasNext()) {
                        if (sources == null) {
                            var group = groups.next();
                            fuel = group.getKey();
                            sources = group.getValue().values().iterator();
                            credit = BigInteger.ZERO;
                        }
                        budget.check();
                        var route = sources.next();
                        credit = credit.add(available(opening, route.catalyst).max(BigInteger.ZERO)
                                .multiply(BigInteger.valueOf(route.fuelUnits)).divide(BigInteger.valueOf(route.catalystUnits)));
                        if (!sources.hasNext()) {
                            credits.put(fuel, credit);
                            sources = null;
                        }
                    } else if (inventory.hasNext()) {
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        var entry = inventory.next();
                        CheckedAmounts.nonNegative(entry.getValue());
                        K key = entry.getKey();
                        var amount = PlanningInventory.exactAmount(opening, key);
                        var bonus = credits.remove(key);
                        priced.add(key, bonus == null ? amount : amount.add(bonus));
                    } else if (extra == null) {
                        extra = credits.entrySet().iterator();
                    } else if (extra.hasNext()) {
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        var term = extra.next();
                        priced.add(term.getKey(), term.getValue());
                    } else {
                        budget.checkpoint();
                        amounts = priced.freeze();
                        result = FrozenRecipes.owned(rows);
                        budget.note("count_recovery_fuel", "priced_candidate; bounded_burn_credit; original_accounts_verified_on_lift");
                        return done = true;
                    }
                } while (budget.continueTurn());
                return false;
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        List<GraphRecipe<K>> recipes() { return result; }
        Map<K, Long> stock() { return amounts; }

        private boolean reserve(long amount) {
            if (!budget.tryReserveSpare(amount)) return false;
            bytes += amount;
            return true;
        }

        @Override public void close() {
            budget.release(bytes);
            bytes = 0;
            done = true;
        }
    }

    static int compareRates(Route<?> a, Route<?> b) {
        return BigInteger.valueOf(a.fuelUnits).multiply(BigInteger.valueOf(b.catalystUnits))
                .compareTo(BigInteger.valueOf(b.fuelUnits).multiply(BigInteger.valueOf(a.catalystUnits)));
    }

    private BigInteger available(Map<K, Long> opening, K key) {
        return PlanningInventory.exactAmount(opening, key).subtract(original.goal(key));
    }

    Allocation fixed(GraphPlan<K> plan, LongConsumer retain) {
        return new Allocation(plan, false, retain);
    }

    Allocation repair(GraphPlan<K> plan, LongConsumer retain) {
        return new Allocation(plan, true, retain);
    }

    /** Fixed program counts or a joint program/burn repair. Neither local
     * infeasibility nor an interrupted allocation constrains the parent. */
    final class Allocation implements AutoCloseable {
        private final GraphPlan<K> plan;
        private final boolean joint;
        private final LongConsumer retain;
        private Map<String, BigInteger> counts;
        private PlanCountComputation counting;
        private long indexBytes, modelBytes, modelTerms;
        private final Map<K, Long> opening = stock;
        private CountFuelRows<K> building;
        private BigInteger[] runs;
        private List<ExactLinearProgram.Constraint> rows;
        private BigInteger[] lower, upper;
        private CountQuickSolve fixed;
        private CountLcg coupled, rounding;
        private AnytimeQueue orders;
        private AnytimeQueue.Ticket ordinary;
        private Lift lifting;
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
            if (lifting != null) {
                if (!lifting.step()) return false;
                lifting = null;
                return settled();
            }
            if (!started) {
                // A verified plan normally owns the immutable counts already.
                // A missing index is local work, never a synchronous plan scan.
                if (counts == null && building == null) {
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
                if (building == null) {
                    int n = routes.size();
                    if (joint && n > (Integer.MAX_VALUE - 8) / 2) return true;
                    modelBytes = joint ? 4096L + 2048L * n + 128L * original.keys.size() + 512L * ports
                            : 2048L + 1536L * n;
                    // Retain a locally built count index until its last read.
                    // Its allowance can be transferred to the forming rows.
                    if (modelBytes > indexBytes && !budget.tryReserveSpare(modelBytes - indexBytes)) return true;
                    memory = Math.max(indexBytes, modelBytes);
                    indexBytes = 0;
                    building = new CountFuelRows<>(original, routes, recipes, opening, counts, joint, budget);
                    counts = null;
                }
                if (!building.step()) return false;
                if (!building.ready()) return true;
                budget.release(memory - modelBytes);
                memory = modelBytes;
                runs = building.runs;
                rows = building.rows;
                modelTerms = building.terms;
                lower = building.lower;
                upper = building.upper;
                if (building.burns != null) lifting = new Lift(building.burns, true);
                else if (joint) {
                    orders = AnytimeQueue.variants(budget);
                    ordinary = orders.optional("joint burn counts", COUNTS);
                    orders.optional("joint burn rounding", ROUNDING);
                } else {
                    try (var service = budget.algorithm(FIXED)) {
                        fixed = new CountQuickSolve(rows, lower, upper, budget, false, false);
                    }
                }
                building = null;
                started = true;
                return false;
            }
            if (!joint) {
                try (var service = budget.algorithm(FIXED)) {
                    if (fixed.advance() != TaskState.FINISHED) return false;
                    if (fixed.counts() != null) lifting = new Lift(fixed.counts(), false);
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
                    solver = CountLcg.proposal(rows, lower, upper, budget, false, modelTerms).integerRelaxation();
                    if (ticket == ordinary) coupled = solver;
                    else rounding = solver.lockBranching();
                    if (budget.yieldRequested()) return false;
                }
                if (!solver.step()) return false;
                var values = solver.counts();
                CountCursor.produced(values, budget, ticket);
                if (values != null) lifting = new Lift(values, false);
            }
            ticket.finish();
            solver.close();
            if (ticket == ordinary) coupled = null;
            else rounding = null;
            return settled();
        }

        private boolean settled() {
            return prefix == null && lifting == null && fixed == null && (orders == null || orders.readyPeers() == 0);
        }

        /** Validate every proposed coordinate and row before constructing the
         * physical prefix. Returns precede burns, in stable recipe order. */
        private final class Lift {
            private final BigInteger[] values;
            private final boolean greedy;
            private final List<PlanStep> first = new ArrayList<>(), last = new ArrayList<>();
            private final Set<String> replaced = new HashSet<>();
            private int variable, row, route, tail;
            private Iterator<Map.Entry<Integer, BigInteger>> terms;
            private BigInteger sum, total = BigInteger.ZERO, burned = BigInteger.ZERO;

            Lift(BigInteger[] values, boolean greedy) {
                this.values = values;
                this.greedy = greedy;
            }

            boolean step() {
                if (values.length != upper.length) return true;
                if (!greedy) return advance();
                try (var service = budget.algorithm(GREEDY)) { return advance(); }
            }

            private boolean advance() {
                int n = routes.size();
                do {
                    if (!greedy && variable < values.length) {
                        budget.check();
                        var value = values[variable];
                        if (value.signum() < 0 || value.compareTo(upper[variable++]) > 0) return true;
                    } else if (!greedy && row < rows.size()) {
                        var constraint = rows.get(row);
                        if (terms == null) {
                            terms = constraint.terms().entrySet().iterator();
                            sum = BigInteger.ZERO;
                        }
                        budget.check();
                        if (terms.hasNext()) {
                            var term = terms.next();
                            sum = sum.add(term.getValue().multiply(values[term.getKey()]));
                            if (terms.hasNext()) continue;
                        }
                        if (sum.compareTo(constraint.upper()) > 0) return true;
                        terms = null;
                        row++;
                    } else if (route < n) {
                        budget.check();
                        var current = routes.get(route);
                        BigInteger count = joint ? values[route] : runs[route];
                        BigInteger burn = values[joint ? n + route : route];
                        if (greedy && burn == null) burn = BigInteger.ZERO;
                        BigInteger recover = count.subtract(burn);
                        if (recover.signum() > 0 && opening.getOrDefault(current.catalyst, 0L) < current.catalystUnits)
                            return true;
                        replaced.add(current.id);
                        if (recover.signum() > 0)
                            first.add(PlanStep.repeat(new PlanStep.Batch(current.returned.id(), 1), recover));
                        if (burn.signum() > 0)
                            last.add(PlanStep.repeat(new PlanStep.Batch(current.burned.id(), 1), burn));
                        total = total.add(count);
                        burned = burned.add(burn);
                        route++;
                    } else if (tail < last.size()) {
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        first.add(last.get(tail++));
                    } else {
                        prefix = first;
                        removed = replaced;
                        liftDetail = "lifted; runs=" + total + "; burns=" + burned;
                        if (greedy) budget.produced(prefix, null);
                        else {
                            budget.inherit(prefix, values);
                            budget.note("count_recovery_fuel", (joint ? "joint_account_repair" : "exact_account_allocation")
                                    + "; variables=" + values.length);
                        }
                        return true;
                    }
                } while (budget.continueTurn());
                return false;
            }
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
            var word = FrozenPlanSteps.owned(prefix);
            budget.inherit(word, prefix);
            budget.note("count_recovery_fuel", liftDetail);
            retain.accept(memory);
            memory = 0;
            result = word;
            return true;
        }

        PlanStep result() { return result; }
        boolean isRepair() { return joint; }

        private void releaseSearch() {
            if (orders != null) orders.finish();
            orders = null;
            ordinary = null;
            if (fixed != null) { fixed.close(); fixed = null; }
            if (coupled != null) { coupled.close(); coupled = null; }
            if (rounding != null) { rounding.close(); rounding = null; }
            rows = null;
            lower = upper = runs = null;
            lifting = null;
            building = null;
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
}
