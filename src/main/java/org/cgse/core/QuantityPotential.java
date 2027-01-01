// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Incremental resource-weight pricing. Only an exact full-catalog check publishes a certificate. */
final class QuantityPotential<K> implements AutoCloseable {
    private final RecipeCountModel<K> model;
    private final List<GraphRecipe<K>> recipes;
    private final PlanningBudget budget;
    private final int targetRow;
    private final BitSet selected = new BitSet();
    private final BitSet expanded = new BitSet();
    private int[] forced;
    private int queued;
    private final CountNumericRelaxation.Session numerical = new CountNumericRelaxation.Session();
    private CountNumericRelaxation.Projection projection;
    private List<Map<Integer, BigInteger>> full;
    private BigInteger[] objective, costs;
    private List<ExactLinearProgram.Constraint> rows;
    private List<Integer> rowIds;
    private int[] columns, inverse;
    private CountNumericRelaxation.Result candidate;
    private Map<K, BigInteger> proposed, certificate = Map.of();
    private int phase, index, rounds, precision;
    private final ResourceProof.Query<K> query;
    private ResourceProof<K> original;
    private long memory, terms, limbs;

    static <K> boolean applicable(RecipeCountModel<K> model, K target) {
        return model.rowKeys.size() == model.constraints.size() && model.ids.containsKey(target) &&
                !model.external.contains(target) && model.goal(target).compareTo(PlanningInventory.exactAmount(model.stock, target)) > 0;
    }

    private static long workspace(RecipeCountModel<?> model, long entries) {
        return 4096L + 384L * (entries + model.constraints.size() + model.recipes.size());
    }

    // Choose the first probe by the cost of the full tableau versus
    // material pricing, including its transposed matrix and retained basis.
    // A decline in either direction leaves the other algorithm available.
    static boolean prefer(RecipeCountModel<?> model) {
        int n = model.recipes.size(), m = model.constraints.size();
        long full = ExactLinearProgram.denseBytes(n, m);
        return full == Long.MAX_VALUE || full - workspace(model, model.incidences)
                > CountNumericRelaxation.retainedBytes(m, n + 2, model.incidences + 2);
    }

    QuantityPotential(RecipeCountModel<K> model, K target, List<GraphRecipe<K>> recipes, PlanningBudget budget) {
        this(model, target, recipes, budget, new ResourceProof.Query<>(model.stock, model.external, model::goal,
                Set.of(), null));
    }

    QuantityPotential(RecipeCountModel<K> model, K target, List<GraphRecipe<K>> recipes, PlanningBudget budget,
                      ResourceProof.Query<K> query) {
        this.query = query;
        this.model = model;
        this.recipes = recipes;
        this.budget = budget;
        budget.operations(PlanningBudget.Operation.SCAN, 0, model.rowKeys.size());
        targetRow = model.rowKeys.indexOf(target);
        if (targetRow < 0 || !applicable(model, target)) phase = 6;
    }

    boolean step() {
        if (phase == 6) return true;
        try {
            // Resuming the forced-support walk or LP continues a paid
            // operation. The LP visit may use only cache service.
            if (original != null || phase == 2 || phase == 0 && forced != null) budget.checkpoint();
            else budget.check();
            return advance();
        } catch (ExactRational.PrecisionLimit limit) {
            return finish();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private boolean advance() {
        if (phase == 0 && forced == null) {
            if (full == null) {
                long terms = 0;
                for (var row : model.constraints) { budget.check(); terms += row.terms().size(); }
                // Original transpose, one projected matrix, pricing vectors and
                // bounded integer proposals. The numeric session owns its bases.
                long bytes = workspace(model, terms);
                if (!budget.tryReserve(bytes)) return finish();
                memory = bytes;
                full = new ArrayList<>();
                for (var recipe : model.recipes) { budget.check(); full.add(new LinkedHashMap<>()); }
                objective = new BigInteger[model.constraints.size()];
            }
            for (int end = Math.min(model.constraints.size(), index + 32); index < end; index++) {
                budget.check();
                objective[index] = PlanningInventory.exactAmount(model.stock, model.rowKeys.get(index)).negate();
                for (var term : model.constraints.get(index).terms().entrySet()) {
                    budget.check();
                    if (term.getValue().signum() != 0) full.get(term.getKey()).put(index, term.getValue().negate());
                }
            }
            if (index < model.constraints.size()) return false;
            // Normalizing the target avoids a tiny numerical point when stock
            // and demand are long-sized. The objective only proposes weights;
            // all current delivery and seed goals enter exact validation below.
            full.add(Map.of(targetRow, BigInteger.ONE.negate()));
            full.add(Map.of(targetRow, BigInteger.ONE));
            selected.set(targetRow);
            forced = new int[objective.length];
            forced[queued++] = targetRow;
            index = 0;
        }
        if (phase == 0) {
            // In any normalized nonnegative price vector, producing a
            // positive-price material must consume some positive-price
            // material. If the recipe has just one net debit, include it
            // immediately instead of discovering a chain one LP at a time.
            while (index < queued) {
                int material = forced[index++];
                for (var arc : model.constraints.get(material).terms().entrySet()) {
                    budget.check();
                    int recipe = arc.getKey();
                    if (arc.getValue().signum() >= 0 || expanded.get(recipe)) continue;
                    expanded.set(recipe);
                    int input = -1;
                    for (var term : full.get(recipe).entrySet()) {
                        budget.check();
                        if (term.getValue().signum() >= 0) continue;
                        if (input >= 0) { input = -2; break; }
                        input = term.getKey();
                    }
                    if (input == -1) return finish(); // no such price, no conclusion on the order
                    if (input >= 0 && !selected.get(input)) {
                        selected.set(input);
                        forced[queued++] = input;
                    }
                }
                if (budget.yieldRequested()) return false;
            }
            forced = null;
            phase = 1;
            index = 0;
        }
        if (phase == 1) {
            if (rows == null) {
                inverse = new int[objective.length];
                budget.operations(PlanningBudget.Operation.SCAN, 0, inverse.length);
                Arrays.fill(inverse, -1);
                // Keep the last completed support in original material coordinates
                // until the dense session has consumed its one possible lift.
                costs = new BigInteger[selected.cardinality()];
                int next = 0;
                for (int row = selected.nextSetBit(0); row >= 0; row = selected.nextSetBit(row + 1)) {
                    budget.check();
                    inverse[row] = next;
                    costs[next++] = objective[row];
                }
                rows = new ArrayList<>();
                rowIds = new ArrayList<>();
                rounds++;
                terms = 0;
            }
            for (int end = Math.min(full.size(), index + 32); index < end; index++) {
                budget.check();
                Map<Integer, BigInteger> projected = new LinkedHashMap<>();
                for (var term : full.get(index).entrySet()) {
                    budget.check();
                    if (inverse[term.getKey()] >= 0) projected.put(inverse[term.getKey()], term.getValue());
                }
                if (projected.isEmpty()) continue;
                rowIds.add(index);
                rows.add(new ExactLinearProgram.Constraint(projected, index == full.size() - 2 ? BigInteger.ONE.negate() :
                        index == full.size() - 1 ? BigInteger.ONE : BigInteger.ZERO));
                terms += projected.size();
            }
            if (index < full.size()) return false;
            rows = List.copyOf(rows);
            phase = 2;
        }
        if (phase == 2) {
            if (projection == null && !numerical.pending() &&
                    CountNumericRelaxation.preferSparse(costs.length, rows.size(), terms, budget)) {
                numerical.close();
                projection = new CountNumericRelaxation.Projection(budget, false);
            }
            if (projection == null) {
                candidate = numerical.pending() ? numerical.resume() : numerical.begin(rows, costs, budget, basisLift());
                if (candidate == null) return numerical.pending() ? false : finish();
            } else {
                candidate = projection.solve(rows, costs, terms);
                if (candidate == null) return projection.pending() ? false : finish();
                projection.close();
                projection = null;
            }
            columns = selected.stream().toArray();
            precision = 0;
            phase = candidate.phaseOneInfeasible() ? 4 : 3;
            return false;
        }
        if (phase == 3) {
            if (precision == 3) { phase = 4; return false; }
            proposed = weights(new double[]{1e-8, 1e-10, 1e-12}[precision++]);
            if (proposed != null && !proposed.isEmpty()) {
                original = new ResourceProof<>(query, recipes, proposed, budget);
                phase = 5;
            }
            return false;
        }
        if (phase == 4) {
            double[] prices = new double[objective.length];
            for (int i = 0; i < rowIds.size(); i++) {
                budget.check();
                double weight = candidate.dual()[i];
                if (!Double.isFinite(weight) || weight < -1e-8) return finish();
                if (weight <= 0) continue;
                for (var term : full.get(rowIds.get(i)).entrySet()) {
                    budget.check();
                    prices[term.getKey()] += weight * term.getValue().doubleValue();
                }
            }
            var improving = new ArrayList<Integer>();
            for (int i = 0; i < prices.length; i++) {
                budget.check();
                if (!candidate.phaseOneInfeasible()) prices[i] -= objective[i].doubleValue();
                if (!selected.get(i) && Double.isFinite(prices[i]) && prices[i] < -1e-10) improving.add(i);
            }
            improving.sort((a, b) -> {
                budget.check();
                int compared = Double.compare(prices[a], prices[b]);
                return compared != 0 ? compared : Integer.compare(a, b);
            });
            if (improving.isEmpty()) return finish();
            // Every round grows the finite support. Bound the next matrix
            // by doubling it, rather than limiting rounds or the final shape.
            for (int i : improving.subList(0, Math.min(columns.length, improving.size()))) selected.set(i);
            if (candidate.phaseOneInfeasible()) numerical.close();
            candidate = null;
            rows = null;
            rowIds = null;
            proposed = null;
            phase = 1;
            index = 0;
            return false;
        }
        if (phase == 5) {
            if (!original.step()) return false;
            boolean valid = original.valid();
            original = null;
            if (!valid) { phase = 3; return false; }
            certificate = Collections.unmodifiableMap(proposed);
            return finish();
        }
        return phase == 6;
    }

    private int[] basisLift() {
        // Sparse projections (including a dense retry inside one) own no
        // reusable session basis. A suspended match owns its map until resume.
        if (!numerical.canLift(costs.length, rows.size())) {
            // A growing support never returns to a narrower or shorter projection.
            numerical.close();
            return null;
        }
        int[] lift = new int[columns.length];
        for (int i = 0; i < columns.length; i++) {
            // Look up retained material identities only. The new rows, costs
            // and any actual tableau extension are separately charged work.
            budget.cacheScan();
            lift[i] = inverse[columns[i]];
        }
        return lift;
    }

    private Map<K, BigInteger> weights(double tolerance) {
        var fractions = new LinkedHashMap<K, long[]>();
        BigInteger denominator = BigInteger.ONE;
        for (int i = 0; i < columns.length; i++) {
            budget.check();
            double value = candidate.point()[i];
            if (!Double.isFinite(value) || value < -1e-8 || value >= 0x1p63) return null;
            // Clamping numerical noise is only part of the proposal. All rows
            // and the stock deficit are checked again with exact integers.
            long[] fraction = fraction(Math.max(0, value), tolerance);
            if (fraction == null) return null;
            if (fraction[0] == 0) continue;
            fractions.put(model.rowKeys.get(columns[i]), fraction);
            BigInteger next = BigInteger.valueOf(fraction[1]);
            denominator = denominator.divide(denominator.gcd(next)).multiply(next);
            // Single-word weights are included in the base allocation.
            long words = (denominator.bitLength() - 1L) / Long.SIZE;
            if (words != 0) budget.charge(words);
            long extra = 8L * words * (fractions.size() + 4L);
            if (extra > limbs) {
                if (!budget.tryReserve(extra - limbs)) return null;
                memory += extra - limbs;
                limbs = extra;
            }
        }
        var result = new LinkedHashMap<K, BigInteger>();
        BigInteger gcd = BigInteger.ZERO;
        for (var entry : fractions.entrySet()) {
            budget.check();
            long[] fraction = entry.getValue();
            if (denominator.bitLength() > Long.SIZE) budget.charge((denominator.bitLength() - 1L) / Long.SIZE);
            BigInteger value = denominator.divide(BigInteger.valueOf(fraction[1])).multiply(BigInteger.valueOf(fraction[0]));
            result.put(entry.getKey(), value);
            gcd = gcd.gcd(value);
        }
        if (gcd.signum() > 0) for (var entry : result.entrySet()) { budget.check(); entry.setValue(entry.getValue().divide(gcd)); }
        return result;
    }

    private long[] fraction(double value, double tolerance) {
        double remainder = value;
        long p0 = 0, p1 = 1, q0 = 1, q1 = 0;
        while (true) {
            budget.check();
            double whole = Math.floor(remainder);
            if (!Double.isFinite(whole) || whole >= 0x1p63) return null;
            long part = (long) whole;
            if (part != 0 && (q1 > (Long.MAX_VALUE - q0) / part || p1 > (Long.MAX_VALUE - p0) / part)) return null;
            long p = part * p1 + p0, q = part * q1 + q0;
            if (Math.abs(value - (double) p / q) <= tolerance * Math.max(1, value)) return new long[]{p, q};
            p0 = p1; p1 = p; q0 = q1; q1 = q;
            remainder = 1 / (remainder - whole);
        }
    }

    private boolean finish() {
        budget.note("quantity_potential", "certified=" + !certificate.isEmpty() + "; materials=" + certificate.size() +
                "; selected=" + selected.cardinality() + "; rounds=" + rounds + "; resumes=" + numerical.resumed());
        close();
        return true;
    }

    Map<K, BigInteger> certificate() { return certificate; }

    @Override
    public void close() {
        if (projection != null) { projection.close(); projection = null; }
        numerical.close();
        full = null;
        rows = null;
        rowIds = null;
        objective = costs = null;
        forced = columns = inverse = null;
        candidate = null;
        if (original != null) original.close();
        original = null;
        proposed = null;
        budget.release(memory);
        memory = 0;
        phase = 6;
    }
}
