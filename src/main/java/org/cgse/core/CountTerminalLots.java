// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/**
 * Count minimal lots for a consumer-first DAG with one product per action.
 * After all consumers have been decided, none of an output in excess of its
 * residual demand can help. For each producer try at most ceil(need / lot)
 * batches. The last producer just fills the remainder. Trimming extra batches
 * cannot increase a raw deficit. No production order or input cartesian
 * product is materialized.
 */
final class CountTerminalLots<K> {
    private record Debit(int index, BigInteger quantity) {}
    private final List<BalancedFlow.Material<K>> materials;
    private final PlanningBudget budget;
    private final BigInteger[] ordinary, lot, selected, limit, volume;
    private BigInteger[] need;
    private final int[] product, order;
    private final int[] rank;
    private final boolean[] terminal;
    private final List<List<Debit>> inputs;
    private final BigInteger[] initial;
    private final BigInteger lower;
    private final BigInteger[] prices, loss;
    private BigInteger bound;
    private BigInteger[] best;
    private BigInteger bill = ZERO, ceiling;
    private int row, index, last, sorted = 1, position = 1;
    private boolean search, back, skipped;
    private long paths = 1;
    private final BigInteger[] stride;
    private final BigInteger[] suffixUnit, increment, capacity;
    private final BigInteger[] rawPrice;
    private boolean exact;
    private TightOrder tight;
    private int depth;
    private int raw, build = -1;
    private long window;
    private List<List<Cut>> cuts;
    private List<List<Floor>> floors;
    private Map<Integer, Rate> suffix = Map.of();

    CountTerminalLots(List<BalancedFlow.Material<K>> materials, BigInteger amount,
                      int columns, CountTerminalPrices physical, CountTerminalPrices rates, PlanningBudget budget) {
        this.materials = materials;
        initial = physical.demand;
        this.budget = budget;
        prices = physical.price;
        loss = physical.loss;
        bound = physical.value();
        lower = rates.bill().max(bound).max(ZERO);
        // A tight transfer price permits no unpriced purchases, no
        // positive-value surplus, and no loss on any selected column.
        exact = rates.transfer();
        rawPrice = rates.price;
        suffixUnit = exact ? new BigInteger[columns] : null;
        increment = exact ? new BigInteger[columns] : null;
        capacity = exact ? new BigInteger[columns] : null;
        stride = new BigInteger[materials.size()];
        Arrays.fill(stride, ZERO);
        volume = new BigInteger[materials.size()];
        Arrays.fill(volume, ZERO);
        volume[0] = amount;
        ordinary = need = volume.clone();
        if (exact) tight = new TightOrder(need.length, columns, amount);
        lot = new BigInteger[columns];
        selected = new BigInteger[columns];
        limit = new BigInteger[columns];
        product = new int[columns];
        order = new int[columns];
        rank = new int[materials.size()];
        terminal = new boolean[materials.size()];
        inputs = new ArrayList<>(columns);
        for (int j = 0; j < columns; j++) inputs.add(new ArrayList<>());
    }

    private static BigInteger ceil(BigInteger n, BigInteger k) {
        return n.signum() <= 0 ? ZERO : n.subtract(ONE).divide(k).add(ONE);
    }

    // Stable in-place ordering. The two cursors retain even a partly
    // inserted column across a worker handoff.
    private boolean reorder() {
        while (sorted < last) {
            budget.charge(1);
            if (position > 0 && owner(position) == owner(position - 1)
                    && later(order[position - 1], order[position])) {
                int x = order[position];
                order[position] = order[position - 1];
                order[--position] = x;
            } else position = ++sorted;
            if (budget.yieldRequested()) return false;
        }
        return true;
    }

    private boolean later(int a, int b) {
        if (exact) {
            var x = capacity[a];
            var y = capacity[b];
            if (x == null && y != null) return true;
            if (x != null && y == null) return false;
            if (x != null && !x.equals(y)) return x.compareTo(y) > 0;
            return lot[a].compareTo(lot[b]) < 0;
        }
        return loss[a].compareTo(loss[b]) < 0;
    }

    // On the no-surplus face a common debit of one input per output
    // fixes the entire upstream demand, regardless of the selected lots.
    // Only permute whole equations when ALL intermediate debits factor
    // this way. Raw inputs still compete, and physical order never changes.
    private static final class TightOrder {
        final BigInteger[] required;
        final int[] offers, seen, offsets, positions;
        int open, prefix, assigned;

        TightOrder(int keys, int columns, BigInteger amount) {
            required = new BigInteger[keys];
            required[0] = amount;
            offers = new int[keys];
            seen = new int[keys];
            positions = new int[columns];
            offsets = new int[columns + 1];
        }

        void debit(int consumer, int key) {
            if (seen[consumer]++ == 0) open++;
            if (seen[consumer] == offers[consumer]) {
                open--;
                seen[consumer] = 0;
                required[key] = required[key].add(required[consumer]);
            }
        }
    }

    private boolean load() {
        var m = materials.get(row);
        rank[m.index] = row++;
        terminal[m.index] = m.raw;
        budget.charge(m.terms.size());
        if (tight != null && m.index != 0) tight.required[m.index] = initial[m.index];
        BigInteger min = null;
        int choices = 0;
        int consumer = -1;
        BigInteger needed = ZERO;
        for (var item : m.terms.entrySet()) {
            int j = item.getKey();
            var v = item.getValue();
            if (v.signum() < 0) {
                if (lot[j] == null) return skipped = true;
                inputs.get(j).add(new Debit(m.index, v.negate()));
                if (m.raw && exact) {
                    var units = (rawPrice[m.index].signum() > 0 ? lower : ZERO).subtract(initial[m.index]);
                    var cap = units.divide(v.negate());
                    capacity[j] = capacity[j] == null ? cap : capacity[j].min(cap);
                }
                // The columns of a downstream product share one demand.
                // In any minimal cover it consumes at most that many
                // minimum-sized lots times the largest debit for this key.
                if (!m.raw) {
                    if (tight != null) {
                        if (!lot[j].equals(v.negate())) tight = null;
                        else tight.debit(product[j], m.index);
                    }
                    if (product[j] != consumer) {
                        consumer = product[j];
                        needed = ZERO;
                    }
                    if (v.negate().compareTo(needed) > 0) {
                        volume[m.index] = volume[m.index].add(v.negate().subtract(needed).multiply(volume[consumer]));
                        needed = v.negate();
                    }
                }
            } else if (v.signum() > 0) {
                if (lot[j] != null || m.raw) return skipped = true;
                order[last++] = j;
                product[j] = m.index;
                lot[j] = v;
                min = min == null ? v : min.min(v);
                choices++;
            }
        }
        if (m.index != 0) {
            need[m.index] = initial[m.index];
            volume[m.index] = volume[m.index].add(need[m.index]).max(ZERO);
        }
        if (!m.raw && choices == 0) return skipped = true;
        if (tight != null) {
            if (tight.open != 0 || !m.raw && tight.required[m.index].signum() < 0) tight = null;
            else {
                tight.offers[m.index] = choices;
                tight.offsets[choices] += choices;
            }
        }
        if (min != null) volume[m.index] = ceil(volume[m.index], min);
        if (m.raw) raw++;
        if (!exact && choices > 1) {
            // Estimate only whether the suffix table saves work. Saturate at
            // the number of columns rather than rejecting a large search.
            for (int i = 1; paths <= lot.length && i < choices; i++) {
                var combinations = volume[m.index].add(valueOf(i)).multiply(valueOf(paths)).divide(valueOf(i));
                paths = combinations.min(valueOf(lot.length + 1L)).longValueExact();
            }
        }
        if (row == materials.size()) {
            if (last != lot.length) return skipped = true;
            search = true;
            if (exact || paths > lot.length) {
                cuts = lists(lot.length);
                floors = lists(need.length);
                build = lot.length;
                window = raw;
                ceiling = lower.add(exact ? ONE : valueOf(window + 1L));
            }
        }
        return false;
    }

    // Stable counting sort by the number of competing columns. Constrain
    // the scarce stages before branching on high-multiplicity stages.
    private boolean permute() {
        while (tight.prefix < last) {
            budget.charge(1);
            int i = ++tight.prefix;
            tight.offsets[i] += tight.offsets[i - 1];
            if (budget.yieldRequested()) return false;
        }
        while (tight.assigned < last) {
            budget.charge(1);
            int i = tight.assigned++;
            tight.positions[tight.offsets[tight.offers[owner(i)] - 1]++] = i;
            if (budget.yieldRequested()) return false;
        }
        need = tight.required;
        index = tight.positions[0];
        return true;
    }

    private int owner(int pos) { return product[order[pos]]; }

    private void change(BigInteger n) {
        if (n.signum() == 0) return;
        var p = owner(index);
        var old = need[p];
        need[p] = old.subtract(lot[order[index]].multiply(n));
        bound = bound.add(loss[order[index]].multiply(n)).add(old.min(ZERO).subtract(need[p].min(ZERO)).multiply(prices[p]));
        budget.charge(inputs.get(order[index]).size());
        for (var d : inputs.get(order[index])) {
            if (tight != null && !terminal[d.index]) continue;
            var before = need[d.index];
            var after = before.add(d.quantity.multiply(n));
            need[d.index] = after;
            if (terminal[d.index]) bill = bill.add(after.max(ZERO).subtract(before.max(ZERO)));
        }
    }

    private record Rate(BigInteger cost, BigInteger size) {
        Rate min(Rate other) {
            return cost.multiply(other.size).compareTo(other.cost.multiply(size)) < 0 ? this : other;
        }
    }
    private record Cut(int key, BigInteger slope, Rate tail) {}
    private record Floor(int owner, Rate rate) {}
    private static final Rate FREE = new Rate(ZERO, ONE);

    private static <V> List<List<V>> lists(int size) {
        var result = new ArrayList<List<V>>(size);
        for (int i = 0; i < size; ++i) result.add(new ArrayList<>());
        return result;
    }

    // Scan a product's offers backwards. A key absent in even one offer
    // has minimum cost zero. Each raw incidence enters at most two cuts.
    private void coefficients() {
        int i = --build, j = order[i];
        boolean tail = i + 1 < order.length && owner(i) == owner(i + 1);
        if (exact) suffixUnit[i] = tail ? suffixUnit[i + 1].gcd(
                ZERO.equals(capacity[order[i + 1]]) ? ZERO : lot[order[i + 1]]) : ZERO;
        stride[owner(i)] = stride[owner(i)].gcd(lot[j]);
        var next = new HashMap<Integer, Rate>();
        budget.charge(1 + inputs.get(j).size() + suffix.size());
        for (var d : inputs.get(j)) if (terminal[d.index]) {
            stride[d.index] = stride[d.index].gcd(d.quantity);
            var r = new Rate(d.quantity, lot[j]);
            var old = tail ? suffix.remove(d.index) : null;
            if (!tail) next.put(d.index, r);
            else {
                if (old != null) next.put(d.index, r.min(old));
                else old = FREE;
                cuts.get(i).add(new Cut(d.index, r.cost.multiply(old.size).subtract(old.cost.multiply(r.size)), old));
            }
        }
        if (tail) for (var entry : suffix.entrySet()) {
            var old = entry.getValue();
            cuts.get(i).add(new Cut(entry.getKey(), old.cost.multiply(lot[j]).negate(), old));
        }
        if (i == 0 || owner(i - 1) != owner(i)) {
            next.forEach((k, r) -> floors.get(k).add(new Floor(owner(i), r)));
            next.clear();
        }
        suffix = next;
    }

    private BigInteger round(int owner, BigInteger n) {
        var g = stride[owner];
        return g.equals(ONE) ? n : ceil(n, g).multiply(g);
    }

    // With n remaining outputs and x firings (yield y, debit q), a raw
    // input must cover q*x + (n-y*x)*minTailRate, even if the final firing
    // overshoots n. Also reserve the raw minima of the other open demands.
    // Demand rounds up to producible units. Purchasing power rounds
    // down to full usable input lots. These residues are order-independent.
    private BigInteger lowerLimit(BigInteger n) {
        n = round(owner(index), n);
        var remaining = ceiling.subtract(ONE).subtract(bill);
        BigInteger lo = ZERO, hi = limit[index];
        for (var cut : cuts.get(index)) {
            var space = (exact && rawPrice[cut.key].signum() == 0 ? ZERO : remaining)
                    .subtract(need[cut.key].min(ZERO));
            var size = stride[cut.key];
            if (!size.equals(ONE)) space = space.divide(size).multiply(size);
            budget.charge(1);
            for (var f : floors.get(cut.key)) {
                if (tight == null && rank[f.owner] <= rank[owner(index)]) break;
                if (f.owner == owner(index)) continue;
                budget.charge(1);
                if (need[f.owner].signum() > 0)
                    space = space.subtract(ceil(round(f.owner, need[f.owner]).multiply(f.rate.cost), f.rate.size));
            }
            var slack = space.multiply(cut.tail.size).subtract(n.multiply(cut.tail.cost));
            if (cut.slope.signum() > 0) {
                if (slack.signum() < 0) return null;
                hi = hi.min(slack.divide(cut.slope));
            } else if (slack.signum() < 0) {
                if (cut.slope.signum() == 0) return null;
                lo = lo.max(ceil(slack.negate(), cut.slope.negate()));
            }
            if (lo.compareTo(hi) > 0) return null;
        }
        limit[index] = hi;
        return lo;
    }

    // A small trial asks whether the bill fits within one unit per
    // raw beyond the floor. Widen only after exhausting that subproblem.
    // Once an incumbent is present, everything pruned costs at least as
    // much. An exhausted trial without a witness has no external verdict.
    private boolean retreat() {
        if (depth > 0) {
            --depth;
            index = tight == null ? depth : tight.positions[depth];
            return false;
        }
        if (best != null || window == 0) return true;
        if (exact) {
            exact = false;
            tight = null;
            need = ordinary;
            ceiling = lower.add(valueOf(window + 1L));
            index = 0;
            back = false;
            return false;
        }
        if (window == raw && raw > 1) {
            window *= raw;
            ceiling = lower.add(valueOf(window + 1L));
        } else {
            window = 0;
            ceiling = null;
        }
        index = 0;
        back = false;
        return false;
    }

    // On the tight face no positively priced output can be discarded.
    // With output y and suffix gcd g, y*x must equal n modulo g.
    // Try the first admissible residue and increment by g/gcd(g,y).
    // These restrictions expire when retreat() opens the wider window.
    private boolean restrict(BigInteger n, int j) {
        if (n.signum() < 0) return false;
        var suffix = suffixUnit[index];
        var size = lot[j];
        increment[index] = ONE;
        if (capacity[j] != null) limit[index] = limit[index].min(capacity[j]);
        if (suffix.signum() == 0) {
            var qr = n.divideAndRemainder(size);
            if (qr[1].signum() != 0 || qr[0].compareTo(selected[j]) < 0 || qr[0].compareTo(limit[index]) > 0)
                return false;
            selected[j] = qr[0];
            return true;
        }
        limit[index] = limit[index].min(n.divide(size));
        if (suffix.equals(ONE)) return selected[j].compareTo(limit[index]) <= 0;
        budget.charge(1);
        var common = suffix.gcd(size);
        var qr = n.subtract(selected[j].multiply(size)).divideAndRemainder(common);
        if (qr[1].signum() != 0) return false;
        var step = increment[index] = suffix.divide(common);
        if (!step.equals(ONE))
            selected[j] = selected[j].add(CountResiduePresolve.coprimeResidue(size.divide(common), qr[0], step));
        return selected[j].compareTo(limit[index]) <= 0;
    }

    boolean step() {
        if (!search) return load();
        if (sorted < last && !reorder()) return false;
        if (tight != null && need == ordinary && !permute()) return false;
        if (build > 0) { coefficients(); return false; }
        budget.charge(1);
        if (!back) {
            int owner = owner(index);
            var max = limit[index] = ceil(need[owner], lot[order[index]]);
            selected[order[index]] = index + 1 == lot.length || owner(index + 1) != owner ? max : ZERO;
            if (ceiling != null && cuts != null && max.signum() > 0 && index + 1 < lot.length && owner(index + 1) == owner) {
                var x = lowerLimit(need[owner]);
                if (x == null) {
                    back = true;
                    return retreat();
                }
                selected[order[index]] = x;
            }
            if (exact && !restrict(need[owner], order[index])) {
                back = true;
                return retreat();
            }
            change(selected[order[index]]);
        } else if (selected[order[index]].compareTo(limit[index]) >= 0 || ceiling != null && bill.max(bound).compareTo(ceiling) >= 0) {
            change(selected[order[index]].negate());
            return retreat();
        } else {
            var next = exact ? increment[index] : ONE;
            var count = selected[order[index]].add(next);
            if (!next.equals(ONE) && count.compareTo(limit[index]) > 0) {
                change(selected[order[index]].negate());
                return retreat();
            }
            selected[order[index]] = count;
            change(next);
        }
        if (ceiling != null && bill.max(bound).compareTo(ceiling) >= 0) back = true;
        else if (depth + 1 == lot.length) {
            budget.charge(selected.length);
            best = selected.clone();
            ceiling = bill;
            assert bill.compareTo(bound) >= 0;
            if (ceiling.compareTo(lower) <= 0) return true;
            back = true;
        } else {
            back = false;
            depth++;
            index = tight == null ? depth : tight.positions[depth];
        }
        return false;
    }

    boolean branching() { return search && back; }

    boolean skipped() { return skipped; }
    BigInteger[] counts() { return best; }
    BigInteger cost() { return ceiling; }
}
