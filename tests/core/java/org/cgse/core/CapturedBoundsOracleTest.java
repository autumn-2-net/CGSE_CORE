// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.CapturedBounds.Order;
import org.cgse.core.CapturedBounds.Price;
import org.cgse.core.CapturedBounds.Rule;
import org.cgse.core.CapturedRecipe.Amount;
import org.cgse.core.CapturedRecipe.Candidate;
import org.cgse.core.CapturedRecipe.Input;
import org.cgse.core.CapturedRecipe.InputMode;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.InputMode.*;

/**
 * Small finite domains only. Generate actual bindings by assigning individual copies.
 * No graph construction, variant numbering, planning, LP, or production domain iterator.
 * A bounded word can refute a negative claim. Failure to find one proves nothing.
 */
public final class CapturedBoundsOracleTest {
    private static final int T = 0, A = 1, B = 2, C = 3, N = 4;
    private static final long SEED = 0x1106_70a1L;
    private static int sample = -1, bindings, prices, separators, paid, checkedSeeds;

    public static void main(String[] args) {
        directed();
        finiteReturn();
        lotBoundaries();
        simultaneousFeedback();
        wide();
        var random = new Random(SEED);
        for (sample = 0; sample < 128; sample++) {
            var rules = new ArrayList<Rule<Integer>>();
            int count = 1 + random.nextInt(3);
            for (int i = 0; i < count; i++) rules.add(randomRule(random, i == 0));
            var stock = new LinkedHashMap<Integer, Long>();
            var required = new LinkedHashMap<Integer, Long>();
            var external = new HashSet<Integer>();
            var bill = new LinkedHashMap<Integer, BigInteger>();
            for (int k = 0; k < N; k++) {
                int n = random.nextInt(5);
                if (n > 0) stock.put(k, (long) n);
                if (random.nextInt(6) == 0) required.put(k, 1L + random.nextInt(2));
                if (random.nextInt(7) == 0) external.add(k);
                else if (k != T && random.nextBoolean()) bill.put(k, valueOf(1 + random.nextInt(2)));
            }
            var q = new Order<>(T, 1 + random.nextInt(3), stock, external, required, sample % 4 != 0);
            try {
                exercise(rules, q, bill);
            } catch (AssertionError error) {
                throw new AssertionError("seed=" + SEED + " sample=" + sample + " " + q + " bill=" + bill +
                        " rules=" + rules, error);
            }
        }
        check(bindings > 0 && prices > 0 && separators > 0 && paid > 0 && checkedSeeds > 0, "empty oracle");
        System.out.println("CapturedBoundsOracleTest samples=" + sample + " bindings=" + bindings +
                " prices=" + prices + " separators=" + separators + " funded=" + paid + " seedChecks=" + checkedSeeds);
    }

    // A single billed unit changes nothing. A larger payment may cross
    // a stack boundary and enable a recipe or satisfy a final reserve.
    private static void lotBoundaries() {
        for (int per = 1; per <= 6; per++) {
            var row = new Rule<Integer>(List.of(new Input<>(1, List.of(item(A, per, null)), LEGACY)),
                    List.of(new Amount<>(T, 1)), false);
            for (long n = 0; n < per; n++) for (int bill = 1; bill <= per + 1; bill++) {
                var model = kernel(List.of(row), new Order<>(T, 1, Map.of(A, n), Set.of(), Map.of(), true));
                var paid = Map.of(A, valueOf(bill));
                boolean oneLess = n + bill - 1 < per;
                var joint = model.stockBound(paid);
                check(joint != CapturedBounds.ClosureResult.OPEN, "original inventory");
                check((joint == CapturedBounds.ClosureResult.TIGHT) == oneLess, "lot change");
                check(model.blocked(paid, A, null) == oneLess, "replay paid bound");
            }
        }
        var feed = new Rule<Integer>(List.of(new Input<>(1, List.of(item(B, 1, null)), LEGACY)),
                List.of(new Amount<>(A, 1)), false);
        var finish = new Rule<Integer>(List.of(new Input<>(1, List.of(item(A, 2, null)), LEGACY)),
                List.of(new Amount<>(T, 1)), false);
        var late = kernel(List.of(finish, feed), new Order<>(T, 1, Map.of(B, 1L), Set.of(), Map.of(), true));
        var two = Map.of(A, valueOf(2));
        check(late.stockBound(two) == CapturedBounds.ClosureResult.BLOCKED &&
                !late.blocked(two, A, null), "extra unit crosses the boundary after feed");
        var reserve = kernel(List.of(), new Order<>(T, 1, Map.of(T, 1L), Set.of(), Map.of(A, 1L), false));
        check(reserve.stockBound(two) == CapturedBounds.ClosureResult.BLOCKED &&
                !reserve.blocked(two, A, null), "final reserve is an independent obligation");
    }

    // One physical unit of C gives two outputs (one container). Even
    // freely supplying the configuration cannot make it produce three.
    private static void finiteReturn() {
        var rule = new Rule<>(List.of(new Input<>(1, List.of(item(C, 1, T)), LEGACY),
                new Input<>(3, List.of(new Candidate<>(new Amount<>(B, 1), null, true)), INDIVISIBLE)),
                List.of(new Amount<>(T, 1)), false);
        for (int c = 1; c <= 2; c++) {
            var order = new Order<>(T, 3, Map.of(T, 3L, C, (long) c), Set.<Integer>of(), Map.<Integer, Long>of(), true);
            var stock = new int[]{3, 0, 0, c};
            check(kernel(List.of(rule), order).blocked(Map.of(), null, C) == (c == 1), "finite closure");
            check(possible(order, enumerate(rule), stock, Set.of(A, B), false) == (c == 2), "finite returns");
        }
    }

    // With four A, the returned C permits at most one 3A+C -> 2B+C.
    // Even with competition relaxed, b <= floor((4+2+b)/3) settles at
    // b=2. Reading a partial sum used to widen to infinity in one order.
    private static void simultaneousFeedback() {
        var a = item(A, 1, null);
        var b = item(B, 1, null);
        var c = item(C, 1, C);
        var finish = makes(new Input<>(6, List.of(b), INDIVISIBLE), T, 1);
        var cycle = makes(new Input<>(3, List.of(a, b), MIXED), B, 1);
        var feed = new Rule<>(List.of(new Input<>(3, List.of(a), MIXED), new Input<>(1, List.of(c), MIXED)),
                List.of(new Amount<>(B, 2)), false);
        for (var rules : List.of(List.of(finish, cycle, feed), List.of(feed, cycle, finish))) {
            var order = new Order<>(T, 1, Map.of(A, 4L, C, 1L), Set.<Integer>of(), Map.<Integer, Long>of(), true);
            var model = kernel(rules, order);
            check(model.blocked(Map.of(), null, null), "read partial feedback wave");
            check(!model.blocked(Map.of(A, valueOf(5)), null, null), "three feeds then finish");
        }
    }

    private static Rule<Integer> randomRule(Random random, boolean target) {
        var inputs = new ArrayList<Input<Integer>>();
        int rows = random.nextInt(3);
        for (int row = 0; row < rows; row++) {
            var choices = new ArrayList<Candidate<Integer>>();
            int width = random.nextInt(12) == 0 ? 0 : 1 + random.nextInt(2);
            for (int i = 0; i < width; i++) {
                int k = random.nextInt(N), kind = random.nextInt(5);
                Integer after = random.nextBoolean() ? null : random.nextInt(N);
                choices.add(new Candidate<>(new Amount<>(k, 1 + random.nextInt(2)), after, kind <= 1, kind == 0));
            }
            inputs.add(new Input<>(1 + random.nextInt(3), choices, InputMode.values()[random.nextInt(3)]));
        }
        var outputs = new ArrayList<Amount<Integer>>();
        outputs.add(new Amount<>(target ? T : random.nextInt(N), 1 + random.nextInt(2)));
        if (random.nextBoolean()) outputs.add(new Amount<>(random.nextInt(N), random.nextInt(3)));
        return new Rule<>(inputs, outputs, random.nextBoolean());
    }

    /** Fixed costs are paid once per push. Read arcs must be present alongside all debits. */
    private static final class Push {
        final int[] ordinary = new int[N], fixed = new int[N], read = new int[N], out = new int[N];

        Push() {}
        Push(Push source, Candidate<Integer> item) {
            for (int k = 0; k < N; k++) {
                ordinary[k] = source.ordinary[k]; fixed[k] = source.fixed[k];
                read[k] = source.read[k]; out[k] = source.out[k];
            }
            int[] port = item.reusable() ? read : item.configuration() ? fixed : ordinary;
            port[item.stack().what()] += Math.toIntExact(item.stack().amount());
            if (item.remaining() != null) out[item.remaining()]++;
        }

        int need(int k, int n) { return n * ordinary[k] + fixed[k] + read[k]; }
        int gain(int k, int n) { return n * out[k] + read[k] - need(k, n); }
    }

    private static List<Push> enumerate(Rule<Integer> rule) {
        var result = new ArrayList<Push>();
        var base = new Push();
        for (var yield : rule.outputs()) base.out[yield.what()] += Math.toIntExact(yield.amount());
        assign(rule, 0, 0, 0, base, result);
        bindings += result.size();
        return result;
    }

    private static void assign(Rule<Integer> rule, int row, int copy, int first, Push p, List<Push> all) {
        if (row == rule.inputs().size()) { all.add(p); return; }
        var slot = rule.inputs().get(row);
        if (copy == slot.multiplier()) {
            assign(rule, row + 1, 0, 0, p, all);
            return;
        }
        boolean split = slot.mode() == MIXED || slot.mode() == LEGACY && !rule.external() && slot.multiplier() < 10;
        // Enumerate unordered copy selections. A non-splittable row repeats its first choice.
        int end = !split && copy > 0 ? first + 1 : slot.candidates().size();
        for (int i = first; i < end; i++)
            assign(rule, row, copy + 1, i, new Push(p, slot.candidates().get(i)), all);
    }

    private static CapturedBounds<Integer> kernel(List<Rule<Integer>> rules, Order<Integer> q) {
        return new CapturedBounds<>(rules, q, () -> {}, ignored -> {});
    }

    private static List<Rule<Integer>> reversed(List<Rule<Integer>> rules) {
        var result = new ArrayList<Rule<Integer>>();
        for (var rule : rules) {
            var rows = new ArrayList<Input<Integer>>();
            for (var row : rule.inputs()) {
                var options = new ArrayList<>(row.candidates());
                Collections.reverse(options);
                rows.add(new Input<>(row.multiplier(), options, row.mode()));
            }
            Collections.reverse(rows);
            var outputs = new ArrayList<>(rule.outputs());
            Collections.reverse(outputs);
            result.add(new Rule<>(rows, outputs, rule.external()));
        }
        Collections.reverse(result);
        return result;
    }

    private static void exercise(List<Rule<Integer>> rules, Order<Integer> q, Map<Integer, BigInteger> bill) {
        var reverse = reversed(rules);
        var kernel = kernel(rules, q);
        var other = kernel(reverse, q);
        var columns = rules.stream().map(CapturedBoundsOracleTest::enumerate).toList();
        var all = columns.stream().flatMap(Collection::stream).toList();
        var protectedKeys = kernel.catalysts();
        check(protectedKeys.equals(other.catalysts()), "ordering changed protected keys");
        for (int k : protectedKeys) {
            check(k != T && !q.external().contains(k), "target or emitter counted as seed");
            for (var p : all)
                check(p.fixed[k] == 0 && p.read[k] == 0 && p.gain(k, 1) >= 0, "spendable key protected");
        }

        var caps = new LinkedHashMap<Integer, Long>();
        for (int k : protectedKeys) {
            long amount = q.stock().getOrDefault(k, 0L) + bill.getOrDefault(k, ZERO).longValueExact();
            if (amount > 0) caps.put(k, amount);
        }
        support(kernel, other, q, all, protectedKeys, caps, null, null);
        for (int k : protectedKeys) {
            support(kernel, other, q, all, protectedKeys, Map.of(), null, k);
            if (caps.containsKey(k)) {
                support(kernel, other, q, all, protectedKeys, caps, k, null);
                support(kernel, other, q, all, protectedKeys, caps, k, k);
            }
        }

        smallerSupport(kernel, other, q, all, protectedKeys, caps);
        var projection = new CapturedCountProjection<>(q, ignored -> {});
        rules.forEach(projection::add);
        projection.seal();
        projection.index();
        boolean[] reduced = new boolean[N];
        boolean stockWord = purchase(kernel, other, projection, q, all, Map.of(), null, null);
        boolean fundedWord = purchase(kernel, other, projection, q, all, bill, null, null);
        for (int k : bill.keySet()) {
            reduced[k] = purchase(kernel, other, projection, q, all, bill, k, null);
            purchase(kernel, other, projection, q, all, bill, k, k);
            purchase(kernel, other, projection, q, all, Map.of(), null, k);
        }

        var units = kernel.new Units();
        int minimum = units.distinctRawDeficits();
        // Every nonnegative price vector with coordinates in {0,1,2}, including gross production.
        for (int code = 0; code < 243; code++) {
            int v = code;
            var weights = new HashMap<Integer, BigInteger>();
            int[] unit = new int[N];
            boolean legal = true;
            for (int k = 0; k < N; k++, v /= 3) {
                unit[k] = v % 3;
                if (unit[k] == 0) continue;
                if (q.external().contains(k)) legal = false;
                weights.put(k, valueOf(unit[k]));
            }
            int gross = v;
            if (!legal || gross > 0 && !q.force()) continue;
            var price = new Price<>(weights, valueOf(gross));
            long gap = gross * q.amount(), credit = 0;
            for (int k = 0; k < N; k++) {
                long before = q.stock().getOrDefault(k, 0L);
                long after = q.required().getOrDefault(k, 0L) + (k == T ? q.amount() : 0);
                if (k == T && q.force()) after = Math.max(after, before + 1);
                gap += (after - before) * unit[k];
                credit += bill.getOrDefault(k, ZERO).longValueExact() * unit[k];
            }
            check(kernel.deficit(price).equals(valueOf(gap)), "wrong initial or final balance");
            check(kernel.slack(price, valueOf(gap), bill).equals(valueOf(credit - gap)), "wrong bill slack");
            for (int k : bill.keySet()) if (kernel.forces(price, k)) {
                check(unit[k] > 0, "unpriced purchase declared unavoidable");
                for (int j = 0; j < N; j++) if (j != T && j != k)
                    check(unit[j] == 0, "another purchasable key can pay the inequality");
            }
            boolean valid = true;
            for (int i = 0; i < rules.size(); i++) {
                boolean admitted = kernel.admits(price, rules.get(i));
                boolean projected = true;
                for (var p : columns.get(i)) {
                    // Project a complete physical push. The slope omits the once-per-push
                    // debit. The historical relaxation additionally credits logical target reads.
                    long slope = (long) gross * (p.out[T] + p.read[T]);
                    for (int k = 0; k < N; k++) slope += (long) unit[k] * (p.gain(k, 2) - p.gain(k, 1));
                    projected &= slope <= 0;
                    if (admitted) for (int n : new int[]{1, 3}) {
                        long gain = (long) gross * n * p.out[T];
                        for (int k = 0; k < N; k++) gain += (long) unit[k] * p.gain(k, n);
                        check(gain <= 0, "admitted physical push creates value");
                    }
                }
                check(admitted == projected, "slot projection differs from explicit bindings");
                check(admitted == other.admits(price, reverse.get(rules.size() - i - 1)), "order changed inequality");
                valid &= admitted;
            }
            prices++;
            if (valid && units.gap(price).signum() > 0) minimum = Math.max(minimum, units.supportFloor(price));
            if (valid && gap > 0) {
                separators++;
                check(!stockWord, "price rejects a feasible stock word");
                check(!fundedWord || credit >= gap, "price rejects an executable bill");
                for (int k : bill.keySet())
                    check(!reduced[k] || credit - unit[k] >= gap, "price rejects a smaller executable bill");
            }
        }
        // Independently grant every smaller set of paid keys unlimited
        // supply, including intermediate purchases the solver did not try.
        if (minimum > 0) for (int mask = 0; mask < 1 << N; mask++) {
            if ((mask & 1 << T) != 0 || Integer.bitCount(mask) >= minimum) continue;
            var supplied = new HashSet<>(q.external());
            int[] available = new int[N];
            for (int k = 0; k < N; k++) {
                available[k] = Math.toIntExact(q.stock().getOrDefault(k, 0L));
                if ((mask & 1 << k) != 0) supplied.add(k);
            }
            var probe = new Order<>(T, q.amount(), q.stock(), supplied, q.required(), q.force());
            check(!executable(probe, all, available, available[T], 2), "smaller bill support " + mask + "/" + minimum);
        }
    }

    private static boolean purchase(CapturedBounds<Integer> kernel, CapturedBounds<Integer> other,
                                    CapturedCountProjection<Integer> projection, Order<Integer> q,
                                    List<Push> all, Map<Integer, BigInteger> bill, Integer lower, Integer only) {
        var free = new HashSet<>(q.external());
        int[] stock = new int[N];
        for (int k = 0; k < N; k++) {
            if (only != null && k != only && k != T) free.add(k);
            stock[k] = Math.toIntExact(q.stock().getOrDefault(k, 0L)) + bill.getOrDefault(k, ZERO).intValueExact();
            if (Objects.equals(lower, k)) stock[k]--;
        }
        boolean blocked = kernel.blocked(bill, lower, only);
        if (only == null && lower != null && bill.size() == 1 && bill.containsKey(lower)) {
            var proof = kernel.stockBound(bill);
            boolean raw = other.blocked(Map.of(), null, null);
            check(raw == (proof != CapturedBounds.ClosureResult.OPEN), "stock proof changed");
            if (proof == CapturedBounds.ClosureResult.TIGHT)
                check(blocked, "paid challenge did not replay independently");
        }
        check(blocked == other.blocked(bill, lower, only), "order changed stock closure");
        if (blocked) check(!possible(q, all, stock, free, false), "refuted by an enabled concrete binding");
        var instance = new Order<>(T, q.amount(), q.stock(), free, q.required(), q.force());
        boolean solved = executable(instance, all, stock, stock[T], 2);
        var trace = new ArrayList<Integer>();
        var test = projection.new Check(bill, lower, only);
        while (!test.step()) if (test.tightening) trace.add(test.rowIndex);
        if (test.blocked) {
            check(!solved, "integer refutation contradicts an executable word");
            trace.add(test.rowIndex);
            check(projection.new Check(bill, lower, only).verifies(trace), "integer trace not replayable");
        }
        if (only != null) return false;
        if (solved) {
            paid++;
            check(!blocked, "an executable word was declared unreachable");
        }
        return solved;
    }

    private static void support(CapturedBounds<Integer> kernel, CapturedBounds<Integer> other, Order<Integer> q,
                                List<Push> all, Set<Integer> keys, Map<Integer, Long> caps, Integer lower, Integer only) {
        int[] allowed = new int[N];
        var free = new HashSet<Integer>();
        for (int k = 0; k < N; k++) {
            if (!keys.contains(k) || only != null && k != only) free.add(k);
            allowed[k] = Math.toIntExact(caps.getOrDefault(k, 0L));
            if (Objects.equals(lower, k)) allowed[k]--;
        }
        boolean needs = kernel.needsSeed(keys, caps, lower, only);
        check(needs == other.needsSeed(keys, caps, lower, only), "order changed seed closure");
        if (needs) check(!possible(q, all, allowed, free, true), "seed proof contradicted by a startup");
        checkedSeeds++;
    }

    private static void smallerSupport(CapturedBounds<Integer> kernel, CapturedBounds<Integer> other,
                                       Order<Integer> q, List<Push> all, Set<Integer> keys, Map<Integer, Long> caps) {
        var seeds = new LinkedHashMap<>(q.required());
        var initial = new HashMap<Integer, BigInteger>();
        for (var e : caps.entrySet()) {
            seeds.merge(e.getKey(), e.getValue(), Math::max);
            initial.put(e.getKey(), valueOf(e.getValue()));
        }
        check(kernel.coversSeeds(keys, seeds, initial), "fully accounted startup rejected");
        for (int k : seeds.keySet()) {
            var shortByOne = new HashMap<>(seeds);
            shortByOne.put(k, seeds.get(k) - 1);
            check(!kernel.coversSeeds(keys, shortByOne, initial), "seed obligation disappeared");
        }
        boolean proven = kernel.smallerSupportBlocked(keys, seeds);
        check(proven == other.smallerSupportBlocked(keys, seeds), "order changed support lower bound");
        if (!proven) return;
        // Try every strictly smaller alternative, including keys absent from the proposed support.
        // Existing mandatory types can grow arbitrarily without increasing cardinality.
        for (int subset = 0; subset < (1 << N); subset++) {
            var granted = new HashSet<>(q.required().keySet());
            for (int k = 0; k < N; k++) if ((subset & (1 << k)) != 0) granted.add(k);
            if (granted.size() >= seeds.size()) continue;
            for (int k = 0; k < N; k++) if (!keys.contains(k)) granted.add(k);
            check(!possible(q, all, new int[N], granted, true), "smaller seed subset permits startup");
        }
    }

    // Saturate by whole concrete bindings. This checks simultaneous debits and only
    // releases actual returns of the chosen candidates. The slot kernel is more optimistic.
    private static boolean possible(Order<Integer> q, List<Push> all, int[] stock, Set<Integer> free, boolean seeds) {
        boolean[] produced = new boolean[N];
        boolean changed;
        do {
            changed = false;
            next: for (var p : all) {
                for (int k = 0; k < N; k++)
                    if (!free.contains(k) && !produced[k] && p.need(k, 1) > stock[k]) continue next;
                for (int k = 0; k < N; k++) if (p.out[k] > 0 && !produced[k]) {
                    changed = true;
                    produced[k] = true;
                }
            }
        } while (changed);
        // Emission may fund an input but it never fires a producer. The
        // independent word enumerator below also requires physical gain.
        if (q.force() && !produced[T]) return false;
        if (!seeds) for (int k = 0; k < N; k++)
            if (!produced[k] && !free.contains(k) &&
                    stock[k] < q.required().getOrDefault(k, 0L) + (k == T ? q.amount() : 0)) return false;
        // Enabling one firing does not imply an unlimited output. Refine
        // this necessary condition by exact backwards coverability in a
        // relaxation independent of the slot closure. A counted push can
        // be unrolled into unit firings if its once-only settings are
        // treated as read arcs. They are held throughout the push. Keeping
        // them afterwards gives the oracle extra resources, never fewer.
        int[] goal = new int[N + 1], initial = Arrays.copyOf(stock, N + 1);
        if (q.force()) goal[N] = Math.toIntExact(q.amount());
        if (!seeds) for (int k = 0; k < N; k++) if (!free.contains(k))
            goal[k] = Math.toIntExact(q.required().getOrDefault(k, 0L) + (k == T ? q.amount() : 0));
        var minimal = new ArrayList<int[]>();
        var todo = new ArrayDeque<int[]>();
        minimal.add(goal);
        todo.add(goal);
        while (!todo.isEmpty()) {
            var need = todo.removeFirst();
            if (covers(initial, need)) return true;
            next: for (var p : all) {
                int[] before = new int[N + 1];
                before[N] = Math.max(0, need[N] - p.out[T]);
                for (int k = 0; k < N; k++) if (!free.contains(k)) {
                    int out = p.out[k] + p.fixed[k] + p.read[k];
                    before[k] = Math.addExact(p.need(k, 1), Math.max(0, need[k] - out));
                }
                for (var old : minimal) if (covers(before, old)) continue next;
                minimal.removeIf(old -> covers(old, before));
                minimal.add(before);
                todo.addLast(before);
            }
        }
        return false;
    }

    private static boolean covers(int[] available, int[] demand) {
        for (int k = 0; k < demand.length; k++) if (available[k] < demand[k]) return false;
        return true;
    }

    // Enumerate words up to two pushes, with one or two runs per push. All debits precede returns.
    private static boolean executable(Order<Integer> q, List<Push> all, int[] stock, int targetBefore, int depth) {
        boolean done = !q.force() || stock[T] - targetBefore >= q.amount();
        for (int k = 0; k < N; k++)
            if (!q.external().contains(k) && stock[k] < q.required().getOrDefault(k, 0L) + (k == T ? q.amount() : 0))
                done = false;
        if (done || depth == 0) return done;
        for (var p : all) {
            next: for (int n = 1; n <= 2; n++) {
                for (int k = 0; k < N; k++)
                    if (!q.external().contains(k) && p.need(k, n) > stock[k]) continue next;
                int[] after = stock.clone();
                for (int k = 0; k < N; k++) after[k] += p.gain(k, n);
                if (executable(q, all, after, targetBefore, depth - 1)) return true;
            }
        }
        return false;
    }

    private static Candidate<Integer> item(int key, int amount, Integer after) {
        return new Candidate<>(new Amount<>(key, amount), after, false, false);
    }

    private static Rule<Integer> makes(Input<Integer> row, int key, int n) {
        return new Rule<>(List.of(row), List.of(new Amount<>(key, n)), false);
    }

    private static void directed() {
        var both = List.of(item(A, 1, A), item(B, 1, B));
        var mixed = makes(new Input<>(2, both, MIXED), T, 1);
        var indivisible = makes(new Input<>(2, both, INDIVISIBLE), T, 1);
        var stock = Map.of(A, 1L, B, 1L);
        var q = new Order<>(T, 1, stock, Set.of(), Map.of(), true);
        var kernel = kernel(List.of(mixed), q);
        check(enumerate(mixed).size() == 3 && enumerate(indivisible).size() == 2, "copy assignment");
        check(!kernel.blocked(Map.of(), null, null), "two different tools can fill a mixed slot");
        check(kernel(List.of(indivisible), q).blocked(Map.of(), null, null), "indivisible stock was pooled");
        check(kernel.catalysts().equals(Set.of(A, B)), "one physical return per copy");
        check(!kernel.needsSeed(Set.of(A, B), stock, null, null), "mixed startup rejected");
        check(kernel.needsSeed(Set.of(A, B), stock, A, null), "one startup copy short");
        check(!kernel.needsSeed(Set.of(A, B), stock, A, A), "B alone can replace both A copies");
        check(!kernel.smallerSupportBlocked(Set.of(A, B), stock), "two A copies replace A plus B");
        var mandatoryA = new Order<>(T, 1, stock, Set.of(), Map.of(A, 1L), true);
        check(!kernel(List.of(mixed), mandatoryA).smallerSupportBlocked(Set.of(A, B), stock),
                "an extra copy of mandatory A costs no new type");
        var pair = new Rule<>(List.of(new Input<>(1, List.of(both.get(0))), new Input<>(1, List.of(both.get(1)))),
                List.of(new Amount<>(T, 1)), false);
        check(kernel(List.of(pair), q).smallerSupportBlocked(Set.of(A, B), stock), "two distinct loans required");
        exercise(List.of(mixed), q, Map.of(A, ONE));
        exercise(List.of(pair), q, Map.of());

        // A competing consumer removes A from the global monotone set. The
        // chosen physical word still borrows it, so its seed upper bound must
        // be checked independently from the global lower-bound relaxation.
        var borrow = makes(new Input<>(1, List.of(item(A, 1, A))), T, 1);
        var unrelated = makes(new Input<>(1, List.of(item(A, 1, null))), B, 1);
        var bothRules = List.of(borrow, unrelated);
        var one = new Order<>(T, 1, Map.of(A, 1L), Set.of(), Map.of(), true);
        var original = kernel(bothRules, one);
        var selected = enumerate(borrow).get(0);
        check(selected.need(A, 1) == 1 && selected.gain(A, 1) == 0, "unrecorded prefix loan");
        check(!original.catalysts().contains(A), "unselected consumer was lost");
        check(!original.coversSeeds(Set.of(A), Map.of(), Map.of(A, ONE)), "selected loan omitted");
        check(original.coversSeeds(Set.of(A), Map.of(A, 1L), Map.of(A, ONE)), "selected loan rejected");
        exercise(bothRules, one, Map.of());

        for (int n : new int[]{9, 10}) for (boolean external : new boolean[]{false, true}) {
            var recipe = new Rule<>(List.of(new Input<>(n, both, LEGACY)), List.of(new Amount<>(T, 1)), external);
            var legacy = new Order<>(T, 1, Map.of(A, 5L, B, 5L), Set.of(), Map.of(), true);
            check(kernel(List.of(recipe), legacy).blocked(Map.of(), null, null) == (external || n == 10),
                    "legacy split threshold");
            exercise(List.of(recipe), legacy, Map.of());
        }

        // Both slots compete for the same stock. A returned C and a reusable B are
        // different resources. A config C in the second binding is paid per push.
        var first = new Input<>(2, List.of(item(A, 1, C), item(B, 2, A), item(B, 1, B)), MIXED);
        var second = new Input<>(1, List.of(new Candidate<>(new Amount<>(B, 1), null, true, true),
                new Candidate<>(new Amount<>(C, 1), null, true, false)), INDIVISIBLE);
        var multi = new Rule<>(List.of(first, second), List.of(new Amount<>(T, 1), new Amount<>(C, 1)), true);
        var funded = new Order<>(T, 2, Map.of(A, 4L, C, 1L), Set.of(), Map.of(C, 2L), true);
        exercise(List.of(multi), funded, Map.of(B, ONE));
        var debit = makes(new Input<>(1, List.of(new Candidate<>(new Amount<>(C, 1), null, true, false))), T, 1);
        var batch = new Order<>(T, 2, Map.of(C, 1L), Set.of(), Map.of(), true);
        check(executable(batch, enumerate(debit), new int[]{0, 0, 0, 1}, 0, 1), "one config must fund a grouped push");
        check(!kernel(List.of(debit), batch).admits(new Price<>(Map.of(C, ONE, T, ONE), ZERO), debit),
                "configuration was priced per run");
        exercise(List.of(debit), batch, Map.of());

        var back = makes(new Input<>(1, List.of(item(A, 2, T))), C, 1);
        var targetRead = makes(new Input<>(1, List.of(new Candidate<>(new Amount<>(T, 1), null, true, true))), C, 1);
        var emitted = new Order<>(T, 1, Map.of(), Set.of(A), Map.of(C, 1L), true);
        check(!kernel(List.of(back), emitted).blocked(Map.of(), null, null), "physical return omitted");
        check(kernel(List.of(targetRead), q).blocked(Map.of(), null, null), "a read cannot manufacture a target");
        reject(() -> kernel(List.of(back), emitted).deficit(new Price<>(Map.of(A, ONE), ZERO)));
        reject(() -> kernel.deficit(new Price<>(Map.of(A, ZERO), ZERO)));
        reject(() -> kernel.deficit(new Price<>(Map.of(), ONE.negate())));
        var noForce = new Order<>(T, 1, Map.of(T, 1L), Set.of(), Map.of(T, 1L), false);
        check(kernel(List.of(), noForce).blocked(Map.of(), null, null), "delivery must coexist with the final seed");
        reject(() -> kernel(List.of(), noForce).deficit(new Price<>(Map.of(), ONE)));
        exercise(List.of(back, targetRead), emitted, Map.of());

        // A watcher must wake only once for its row even when both alternatives become available.
        var wait = new Rule<>(List.of(new Input<>(1, List.of(item(A, 1, null), item(B, 1, null))),
                new Input<>(1, List.of(item(C, 1, null)))), List.of(new Amount<>(T, 1)), false);
        var offer = new Rule<Integer>(List.of(), List.of(new Amount<>(A, 1), new Amount<>(B, 1)), false);
        var empty = new Order<>(T, 1, Map.of(), Set.of(), Map.of(), true);
        check(kernel(List.of(wait, offer), empty).blocked(Map.of(), null, null), "two wakeups skipped an unpaid slot");
        exercise(List.of(wait, offer), empty, Map.of(C, ONE));
        var alt = makes(new Input<>(1, List.of(item(A, 1, null))), T, 1);
        var grow = makes(new Input<>(1, List.of(item(T, 1, null))), T, 2);
        var any = List.of(alt, grow);
        check(kernel(any, empty).blocked(Map.of(A, ONE), A, A), "support assumes a fixed target supply");
        var fundedSeed = new Order<>(T, 1, Map.of(T, 1L), Set.of(), Map.of(T, 1L), true);
        check(!kernel(any, fundedSeed).blocked(Map.of(), null, A), "target startup changes the support scope");
        exercise(any, fundedSeed, Map.of());
    }

    private static void wide() {
        BigInteger max = valueOf(Long.MAX_VALUE);
        var stock = PlanningInventory.exactSnapshot(Map.of(A, max.shiftLeft(1)));
        var q = new Order<>(T, 2, stock, Set.of(), Map.of(), true);
        var huge = makes(new Input<>(Long.MAX_VALUE, List.of(item(A, 1, null)), MIXED), T, 1);
        var bounds = kernel(List.of(huge), q);
        var tight = new Price<>(Map.of(T, max, A, ONE), ZERO);
        check(!bounds.blocked(Map.of(), null, null) && bounds.admits(tight, huge) &&
                bounds.deficit(tight).signum() == 0, "exact stock or cardinality was narrowed");
        check(!bounds.admits(new Price<>(Map.of(T, max.add(ONE), A, ONE), ZERO), huge), "wide unit gap");
        var mixed = makes(new Input<>(Long.MAX_VALUE, List.of(item(A, 1, null), item(B, 1, null)), MIXED), T, 1);
        var near = new Order<>(T, 1, Map.of(A, Long.MAX_VALUE - 1, B, 1L), Set.of(), Map.of(), true);
        check(!kernel(List.of(mixed), near).blocked(Map.of(), null, null), "last mixed copy lost");
        var growing = new Order<>(T, Long.MAX_VALUE, Map.of(T, Long.MAX_VALUE), Set.of(), Map.of(T, Long.MAX_VALUE), true);
        check(kernel(List.of(), growing).deficit(new Price<>(Map.of(T, ONE), ONE)).equals(max.shiftLeft(1)),
                "target delivery plus final reserve overflow");

        // 2^48 bindings. Only the production slot kernel is called here.
        var slots = Collections.nCopies(48, new Input<>(1, List.of(item(A, 1, A), item(B, 1, B)), INDIVISIBLE));
        var hugeDomain = new Rule<>(slots, List.of(new Amount<>(T, 1)), false);
        int[] ticks = {0};
        var linear = new CapturedBounds<>(List.of(hugeDomain), q,
                () -> check(++ticks[0] < 5000, "unexpected binding expansion"), ignored -> {});
        check(linear.admits(new Price<>(Map.of(A, ONE, B, ONE), ZERO), hugeDomain), "neutral returns");
        check(!linear.blocked(Map.of(), null, null), "stocked large domain");
        var protectedKeys = linear.catalysts();
        check(protectedKeys.equals(Set.of(A, B)) && linear.needsSeed(protectedKeys, Map.of(), null, null),
                "unfunded startup on a large domain");
        check(ticks[0] > 0, "missing bound accounting");
    }

    private static void reject(Runnable check) {
        try { check.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("invalid price accepted");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message + " sample=" + sample);
    }
}
