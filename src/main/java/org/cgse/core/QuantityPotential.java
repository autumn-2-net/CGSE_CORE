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
    private int[] columns, inverse, support, lift;
    private int measured, filled, supportCursor, lifted;
    private int singleInput;
    private boolean continuing;
    private Map<Integer, BigInteger> row;
    private Iterator<Map.Entry<Integer, BigInteger>> arc, debit;
    private Weights weights;
    private Pricing pricing;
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
            if (continuing || original != null || phase == 2 || phase == 0 && forced != null) budget.checkpoint();
            else budget.charge(1);
            continuing = false;
            return advance();
        } catch (ExactRational.PrecisionLimit limit) {
            return finish();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private boolean suspend() {
        continuing = true;
        return false;
    }

    private boolean advance() {
        if (phase == 0 && forced == null) {
            if (full == null) {
                while (measured < model.constraints.size()) {
                    budget.charge(1);
                    terms += model.constraints.get(measured++).terms().size();
                    if (budget.yieldRequested()) return suspend();
                }
                // Original transpose, one projected matrix, pricing vectors and
                // bounded integer proposals. The numeric session owns its bases.
                long bytes = workspace(model, terms);
                if (!budget.tryReserve(bytes)) return finish();
                memory = bytes;
                full = new ArrayList<>();
                objective = new BigInteger[model.constraints.size()];
            }
            while (full.size() < model.recipes.size()) {
                budget.charge(1);
                full.add(new LinkedHashMap<>());
                if (budget.yieldRequested()) return suspend();
            }
            while (index < model.constraints.size()) {
                if (arc == null) {
                    budget.charge(1);
                    objective[index] = PlanningInventory.exactAmount(model.stock, model.rowKeys.get(index)).negate();
                    arc = model.constraints.get(index).terms().entrySet().iterator();
                }
                while (arc.hasNext()) {
                    budget.charge(1);
                    var term = arc.next();
                    if (term.getValue().signum() != 0) full.get(term.getKey()).put(index, term.getValue().negate());
                    if (budget.yieldRequested()) return suspend();
                }
                arc = null;
                index++;
                if (budget.yieldRequested()) return suspend();
            }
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
                if (arc == null) arc = model.constraints.get(forced[index]).terms().entrySet().iterator();
                while (debit != null || arc.hasNext()) {
                    if (debit == null) {
                        budget.charge(1);
                        var edge = arc.next();
                        int recipe = edge.getKey();
                        if (edge.getValue().signum() < 0 && !expanded.get(recipe)) {
                            expanded.set(recipe);
                            singleInput = -1;
                            debit = full.get(recipe).entrySet().iterator();
                        }
                        if (budget.yieldRequested()) return suspend();
                        if (debit == null) continue;
                    }
                    while (debit.hasNext()) {
                        budget.charge(1);
                        var term = debit.next();
                        if (term.getValue().signum() < 0) {
                            if (singleInput >= 0) { singleInput = -2; break; }
                            singleInput = term.getKey();
                        }
                        if (budget.yieldRequested()) return suspend();
                    }
                    if (singleInput == -1) return finish();
                    if (singleInput >= 0 && !selected.get(singleInput)) {
                        selected.set(singleInput);
                        forced[queued++] = singleInput;
                    }
                    debit = null;
                    if (budget.yieldRequested()) return suspend();
                }
                index++;
                arc = null;
            }
            forced = null;
            phase = 1;
            index = 0;
        }
        if (phase == 1) {
            if (rows == null) {
                inverse = new int[objective.length];
                costs = new BigInteger[selected.cardinality()];
                support = new int[costs.length];
                filled = lifted = 0;
                supportCursor = selected.nextSetBit(0);
                rows = new ArrayList<>();
                rowIds = new ArrayList<>();
                rounds++;
                terms = 0;
            }
            // Rebuild inverse from scratch. Old columns remain in original
            // material coordinates until the previous basis has been consumed.
            while (filled < inverse.length) {
                int n = budget.scanBatch(inverse.length - filled);
                budget.wordOperations(0, n);
                Arrays.fill(inverse, filled, filled + n, -1);
                filled += n;
                if (budget.yieldRequested()) return suspend();
            }
            while (supportCursor >= 0) {
                budget.charge(1);
                int col = index++;
                support[col] = supportCursor;
                inverse[supportCursor] = col;
                costs[col] = objective[supportCursor];
                supportCursor = selected.nextSetBit(supportCursor + 1);
                if (supportCursor < 0) index = 0;
                if (budget.yieldRequested()) return suspend();
            }
            while (index < full.size()) {
                if (arc == null) {
                    budget.charge(1);
                    row = new LinkedHashMap<>();
                    arc = full.get(index).entrySet().iterator();
                }
                while (arc.hasNext()) {
                    budget.charge(1);
                    var term = arc.next();
                    int col = inverse[term.getKey()];
                    if (col >= 0) row.put(col, term.getValue());
                    if (budget.yieldRequested()) return suspend();
                }
                if (!row.isEmpty()) {
                    rowIds.add(index);
                    rows.add(new ExactLinearProgram.Constraint(row, index == full.size() - 2 ? BigInteger.ONE.negate() :
                            index == full.size() - 1 ? BigInteger.ONE : BigInteger.ZERO));
                    terms += row.size();
                }
                arc = null;
                row = null;
                index++;
                if (budget.yieldRequested()) return suspend();
            }
            rows = Collections.unmodifiableList(rows);
            phase = 2;
        }
        if (phase == 2) {
            if (projection == null && !numerical.pending() &&
                    CountNumericRelaxation.preferSparse(costs.length, rows.size(), terms, budget)) {
                numerical.close();
                projection = new CountNumericRelaxation.Projection(budget, false);
            }
            if (projection == null) {
                if (!numerical.pending() && !basisLift()) return false;
                candidate = numerical.pending() ? numerical.resume() : numerical.begin(rows, costs, budget, lift);
                lift = null;
                if (candidate == null) return numerical.pending() ? false : finish();
            } else {
                candidate = projection.solve(rows, costs, terms);
                if (candidate == null) return projection.pending() ? false : finish();
                projection.close();
                projection = null;
            }
            columns = support;
            support = null;
            precision = 0;
            phase = candidate.phaseOneInfeasible() ? 4 : 3;
            return false;
        }
        if (phase == 3) {
            if (precision == 3) { phase = 4; return false; }
            if (weights == null) weights = new Weights();
            if (!weights.step()) return suspend();
            proposed = weights.result;
            weights = null;
            precision++;
            if (proposed != null && !proposed.isEmpty()) {
                original = new ResourceProof<>(query, recipes, proposed, budget);
                phase = 5;
            }
            return false;
        }
        if (phase == 4) {
            if (pricing == null) pricing = new Pricing();
            if (!pricing.step()) return suspend();
            if (pricing.added == 0) return finish();
            pricing = null;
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

    private boolean basisLift() {
        // Sparse projections (including a dense retry inside one) own no
        // reusable session basis. A suspended match owns its map until resume.
        if (!numerical.canLift(costs.length, rows.size())) {
            // A growing support never returns to a narrower or shorter projection.
            numerical.close();
            return true;
        }
        if (lift == null) lift = new int[columns.length];
        while (lifted < columns.length) {
            // Look up retained material identities only. The new rows, costs
            // and any actual tableau extension are separately charged work.
            budget.cacheScan();
            lift[lifted] = inverse[columns[lifted]];
            lifted++;
            if (budget.yieldRequested()) return false;
        }
        return true;
    }

    private final class Pricing {
        private final double[] prices = new double[objective.length];
        private int source, variable, added;
        private double weight;
        private final PriorityQueue<Integer> improving = new PriorityQueue<>((a, b) -> {
            budget.charge(1);
            int compared = Double.compare(prices[a], prices[b]);
            return compared != 0 ? compared : Integer.compare(a, b);
        });

        boolean step() {
            while (source < rowIds.size()) {
                if (arc == null) {
                    budget.charge(1);
                    weight = candidate.dual()[source];
                    if (!Double.isFinite(weight) || weight < -1e-8) return true;
                    if (weight <= 0) {
                        source++;
                        if (budget.yieldRequested()) return false;
                        continue;
                    }
                    arc = full.get(rowIds.get(source)).entrySet().iterator();
                }
                while (arc.hasNext()) {
                    budget.charge(1);
                    var term = arc.next();
                    prices[term.getKey()] += weight * term.getValue().doubleValue();
                    if (budget.yieldRequested()) return false;
                }
                arc = null;
                source++;
            }
            while (variable < prices.length) {
                budget.charge(1);
                int i = variable++;
                if (!candidate.phaseOneInfeasible()) prices[i] -= objective[i].doubleValue();
                if (!selected.get(i) && Double.isFinite(prices[i]) && prices[i] < -1e-10) improving.add(i);
                if (budget.yieldRequested()) return false;
            }
            while (added < columns.length && !improving.isEmpty()) {
                selected.set(improving.remove());
                added++;
                if (budget.yieldRequested()) return false;
            }
            return true;
        }
    }

    private final class Weights {
        private final double tolerance = switch (precision) { case 0 -> 1e-8; case 1 -> 1e-10; default -> 1e-12; };
        private final Map<K, long[]> fractions = new LinkedHashMap<>();
        private BigInteger denominator = BigInteger.ONE, gcd = BigInteger.ZERO;
        private int column;
        private Iterator<Map.Entry<K, long[]>> entries;
        private Iterator<Map.Entry<K, BigInteger>> normalizing;
        private Map<K, BigInteger> result;

        boolean step() {
            while (column < columns.length) {
                budget.charge(1);
                int i = column++;
                double value = candidate.point()[i];
                if (!Double.isFinite(value) || value < -1e-8 || value >= 0x1p63) return true;
                long[] fraction = fraction(Math.max(0, value), tolerance);
                if (fraction == null) return true;
                if (fraction[0] != 0) {
                    fractions.put(model.rowKeys.get(columns[i]), fraction);
                    BigInteger next = BigInteger.valueOf(fraction[1]);
                    denominator = denominator.divide(denominator.gcd(next)).multiply(next);
                    long words = (denominator.bitLength() - 1L) / Long.SIZE;
                    if (words != 0) budget.charge(words);
                    long extra = 8L * words * (fractions.size() + 4L);
                    if (extra > limbs) {
                        if (!budget.tryReserve(extra - limbs)) return true;
                        memory += extra - limbs;
                        limbs = extra;
                    }
                }
                if (budget.yieldRequested()) return false;
            }
            if (entries == null) {
                result = new LinkedHashMap<>();
                entries = fractions.entrySet().iterator();
            }
            while (entries.hasNext()) {
                budget.charge(1);
                var entry = entries.next();
                var fraction = entry.getValue();
                if (denominator.bitLength() > Long.SIZE) budget.charge((denominator.bitLength() - 1L) / Long.SIZE);
                var value = denominator.divide(BigInteger.valueOf(fraction[1])).multiply(BigInteger.valueOf(fraction[0]));
                result.put(entry.getKey(), value);
                gcd = gcd.gcd(value);
                if (budget.yieldRequested()) return false;
            }
            if (normalizing == null) normalizing = result.entrySet().iterator();
            while (gcd.signum() > 0 && normalizing.hasNext()) {
                budget.charge(1);
                var entry = normalizing.next();
                entry.setValue(entry.getValue().divide(gcd));
                if (budget.yieldRequested()) return false;
            }
            return true;
        }
    }

    private long[] fraction(double value, double tolerance) {
        double remainder = value;
        long p0 = 0, p1 = 1, q0 = 1, q1 = 0;
        while (true) {
            budget.charge(1);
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
        forced = columns = inverse = lift = support = null;
        pricing = null;
        weights = null;
        row = null;
        arc = debit = null;
        candidate = null;
        if (original != null) original.close();
        original = null;
        proposed = null;
        budget.release(memory);
        memory = 0;
        phase = 6;
    }
}
