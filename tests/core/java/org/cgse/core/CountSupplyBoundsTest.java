// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Independent full enumeration checks distinguishing a cost floor from a schedule. */
public final class CountSupplyBoundsTest {
    private static final long MEMORY = 32L << 20;
    private static int checks;

    public static void main(String[] args) {
        equivalentSources();
        separation();
        feedbackAlternatives();
        closedPath();
        enumerateAlternatives();
        integerPivots();
        atomicSplits();
        sharedPrices();
        priceSupport();
        exhaustSmall();
        wideFeedback();
        coupledFeedback();
        replayMixedBounds();
        limits();
        System.out.println("CountSupplyBoundsTest PASS checks=" + checks);
    }

    private static void closedPath() {
        // x >= y+1, y >= a*x-b. At x=1 the smallest feasible b is a.
        // If b<a then increasing x cannot help, even with arbitrarily many firings.
        for (int a : new int[]{1, 2, 19}) for (int spare : new int[]{-1, 0, 1}) {
            var rows = new ArrayList<>(List.of(row(-1, -1, 1), row(a + spare, a, -1)));
            for (int order = 0; order < 2; order++) {
                Collections.reverse(rows);
                var budget = new PlanningBudget(0, 4096, MEMORY, () -> false, System::nanoTime);
                try (var bounds = new CountSupplyBounds(2, rows, budget)) {
                    while (!bounds.step()) {}
                    check(bounds.blocked() == (spare < 0), "Closed path " + a + "/" + spare);
                    if (spare >= 0) check(valid(rows, new BigInteger[]{ONE, ZERO}), "Invalid control");
                }
                check(budget.reservedBytes() == 0, "Closed path leak");
            }
        }
        var productive = List.of(row(-1, -1, 1), row(0, 1, -2));
        check(valid(productive, new BigInteger[]{TWO, ONE}) && !proof(2, productive, true),
                "A productive feedback loop was excluded");
    }

    private static void equivalentSources() {
        // At least two batches (x+y) even though neither individual supplier is mandatory.
        var request = row(-11, -6, -6, 0);
        var transfer = row(1, 7, 7, -2);
        var paid = List.of(request, transfer, row(21, 0, 0, 3));
        var shortOne = List.of(request, transfer, row(20, 0, 0, 3));
        check(!proof(3, paid, true), "Paid inputs were charged twice");
        check(proof(3, shortOne, true), "Rounding across the shared source was lost");
        for (var extra : List.of(row(0, 0, -1, 0), row(0, 1, 0, 0))) {
            // Binding-specific conditions must keep the columns separate.
            var distinct = new ArrayList<>(shortOne);
            distinct.add(extra);
            var b = budget(MEMORY, new AtomicBoolean());
            try (var bound = new CountSupplyBounds(3, distinct, b)) {
                while (!bound.step()) {}
                check(bound.start(0).equals(ZERO) && bound.start(1).equals(ZERO),
                        "Grouped columns with a different final condition");
                // Even with distinct columns, both routes spend 7 per 6,
                // so two firings force 14 units and 7 lots of the precursor.
                check(bound.start(2).equals(valueOf(7)) && bound.shortage(2).equals(ONE) && bound.blocked(),
                        "Lost the common cost while separating distinct bindings");
            }
            check(b.reservedBytes() == 0, "Leaked two-source proof");
        }
        var rawSwap = List.of(request, row(1, 7, 5, -2), row(20, 0, 0, 3));
        check(!proof(3, rawSwap, true) && !proof(3, rawSwap, false),
                "Disregarded the cheaper interchangeable source");
        var budget = budget(MEMORY, new AtomicBoolean());
        try (var bound = new CountSupplyBounds(3, shortOne, budget)) {
            while (!bound.step()) {}
            check(bound.shortage(0).signum() == 0 && bound.shortage(2).equals(ONE), "Wrong raw lower bound");
        }
        check(budget.reservedBytes() == 0, "Column groups retained");
    }

    private static void separation() {
        // 3x+y <= 13 and x+3y <= 14 cannot supply x+y >= 7.
        var order = row(-7, -1, -1);
        var a = row(13, 3, 1);
        var b = row(14, 1, 3);
        for (int i = 0; i < 3; i++) {
            var input = new ArrayList<>(List.of(order, a, b));
            Collections.rotate(input, i);
            check(!proof(2, input, true), "An alternative was silently selected");
            check(proof(2, input, false), "Missing multi-resource conflict");
        }
        check(!proof(2, List.of(order, a, row(15, 1, 3)), false), "Rejected x=3, y=4");
        check(proof(2, List.of(row(-3, -2, -2), row(1, 1, 1)), false), "Negative RHS not rounded down");
        var huge = ONE.shiftLeft(135);
        check(proof(2, List.of(new Constraint(Map.of(0, huge.negate(), 1, huge.negate()), huge.negate().subtract(ONE)),
                row(1, 1, 1)), false), "Wide reciprocal scaling was truncated");
        check(proof(2, List.of(row(-1, 0, 0)), false), "Impossible empty row");
        check(!proof(2, List.of(row(1, 0, 0)), false), "Satisfied empty row");
    }

    private static void feedbackAlternatives() {
        // Each 90 units made via the first route consumes 100 A. The
        // reverse process consumes 100 of the product and returns 90 A.
        // A fractional firing would suffice, but no whole lot can help.
        var target = row(-2, -90, 100, -1);
        var raw = row(0, 0, 0, 1);
        var cycle = List.of(target, row(80, 100, -90, 0), raw);
        check(!proof(3, cycle, false), "Expected a fractional solution");
        check(shortage(3, cycle) == 2, "Unpaid loop was treated as a usable alternative");
        check(shortage(3, List.of(target, row(100, 100, -90, 0), raw)) == 0, "Spent the initial lot twice");
        check(shortage(3, List.of(row(-2, -90, 80, -1), row(80, 100, -90, 0), raw)) == 0,
                "Ignored a productive feedback route");
        // Already required counts may fill a co-product pool. Only the
        // residual beyond those floors is owed, even for duplicate sources.
        var pool = List.of(row(-11, -1, -1, 1, 0), row(0, 1, 0, 0, -1),
                row(22, 0, 0, -1, 4), row(0, 0, 1, 0, 0));
        check(shortage(4, pool) == 6, "Failed to credit the five full lots from the pool");
        check(shortage(4, List.of(row(-2, -90, -90, 100, -1), row(80, 100, 100, -90, 0),
                row(0, 0, 0, 0, 1))) == 2, "Identical columns changed the feedback bound");
        var three = List.of(row(-1, -1, -1, -1, 1), row(0, 1, 0, 0, -1),
                row(0, 0, 1, 0, -1), row(0, 0, 0, 1, 0));
        check(shortage(4, three) == 0, "Charged the same feedback lot to two routes");
        // An existing producer floor supplies 7 units and consumes 1
        // of the target. With the opening 2, that allows three free lots.
        var coproduct = List.of(row(-7, -1, -1, 1), row(2, 3, 0, -7), row(-1, 0, 0, -1), row(0, 0, 1, 0));
        check(shortage(3, coproduct) == 0, "Lost the producer's net gain");
    }

    private static long shortage(int columns, List<Constraint> rows) {
        var budget = budget(MEMORY, new AtomicBoolean());
        try (var bounds = new CountSupplyBounds(columns, rows, budget)) {
            while (!bounds.step()) {}
            var shortage = bounds.shortage(rows.size() - 1);
            check(bounds.blocked() == (shortage.signum() > 0), "Incorrect terminal proof");
            return shortage.longValueExact();
        } finally {
            check(budget.reservedBytes() == 0, "Feedback index retained");
        }
    }

    private static void enumerateAlternatives() {
        // Generate independent count witnesses under a purchasable terminal.
        // Includes fractional lot ratios, reversal of source order, and
        // pre-existing counts on either side of a path of length two.
        var rng = new Random(0x64ca5318L);
        int proved = 0;
        for (int t = 0; t < 600; t++) {
            int demand = 1 + rng.nextInt(21), stock = rng.nextInt(16);
            int a = 1 + rng.nextInt(6), b = 1 + rng.nextInt(6), c = 1 + rng.nextInt(6);
            int d = 1 + rng.nextInt(6), e = 1 + rng.nextInt(6), f = 1 + rng.nextInt(6);
            int g = 1 + rng.nextInt(6), supply = rng.nextInt(11);
            var rows = new ArrayList<>(List.of(row(-demand, -a, -b, c, 0),
                    row(stock, d, 0, 0, -e), row(supply, 0, 0, -f, g),
                    row(-rng.nextInt(4), -1, 0, 0, 0), row(-rng.nextInt(4), 0, 0, -1, 0)));
            Collections.shuffle(rows, rng);
            rows.add(row(0, 0, 1, 0, 0));
            long lower = shortage(4, rows);
            if (lower > 0) proved++;
            int best = Integer.MAX_VALUE;
            for (int x = 0; x <= 12; x++) for (int z = 0; z <= 12; z++) for (int w = 0; w <= 12; w++) {
                if (d*x - e*w > stock || g*w - f*z > supply) continue;
                int y = Math.max(0, (demand - a*x + c*z + b - 1) / b);
                if (y < best && valid(rows.subList(0, rows.size() - 1),
                        new BigInteger[]{valueOf(x), valueOf(y), valueOf(z), valueOf(w)})) best = y;
            }
            check(lower <= best, "Extra demand in two-source model " + t + ": " + lower + " > " + best);
        }
        check(proved > 50, "No feedback deductions exercised");
    }

    private static void integerPivots() {
        // All variants demand 68 net R. Feed back one R for each
        // extra M. The batch number t is integral. Enumerate t, including
        // cases where it is better to finish one partially funded batch.
        for (int opening = 0; opening < 20; opening++) {
            for (int batch = 2; batch <= 7; batch++) {
                for (int cheap = 1; cheap < 9; cheap++) {
                    int minimum = 68 * 9;
                    for (int t = 0; t <= 24; t++) {
                        int gross = 68 + Math.max(0, 7 * t - opening);
                        int x = Math.min(gross, batch * t);
                        minimum = Math.min(minimum, cheap * x + 9 * (gross - x));
                    }
                    var root = row(-68, -1, -1, 0, 1);
                    var material = row(0, 1, 0, -batch, 0);
                    var pool = row(opening, 0, 0, 7, -1);
                    var raw = row(0, cheap, 9, 0, 0);
                    check(shortage(4, List.of(root, material, pool, raw)) == minimum,
                            "Incorrect shared price at a partial batch");
                }
            }
        }
        // Independently pay each arc in order, without composing ratios.
        // Every such choice must obey the learned gain AND price bounds.
        var random = new Random(0x362b1739L);
        int compared = 0;
        for (int t = 0; t < 4000; t++) {
            var path = CountSupplyPath.START;
            int[][] arc = new int[1 + random.nextInt(7)][3];
            for (int[] step : arc) {
                step[0] = 1 + random.nextInt(9);
                step[1] = 1 + random.nextInt(8);
                step[2] = random.nextInt(31);
                path = path.then(valueOf(step[0]), valueOf(step[1]), valueOf(step[2]));
            }
            int g = 1 + random.nextInt(12), c = 1 + random.nextInt(12);
            var feedback = path.feedback(valueOf(g), valueOf(c));
            if (feedback == null) continue;
            int b = 1 + random.nextInt(15), gain = 1 + random.nextInt(g * b);
            var saving = feedback.savings(valueOf(gain), valueOf(b));
            for (int x = 0; x < 96; x++) {
                long w = x;
                for (int[] step : arc)
                    w = Math.max(0, (w * step[0] - step[2] + step[1] - 1) / step[1]);
                check(feedback.capacity().bound().compareTo(valueOf(g*x - w*c)) >= 0, "Excluded a valid count");
                check(saving.bound().compareTo(valueOf(gain*x - w*c*b)) >= 0, "Excluded a cheaper split");
            }
            compared++;
        }
        check(compared > 1000, "Insufficient priced returns");
    }

    private static void atomicSplits() {
        // x from cheap route, y from direct route, t batches of 5 for
        // 8, w R paid back into that route. At most 3 net R from x.
        var root = row(-100, -1, -1, 0, 1);
        var pool = row(0, 1, 0, -5, 0);
        var feed = row(6, 0, 0, 8, -1);
        var tied = row(0, 1, 1, 0, 0);
        var cheap = row(0, 1, 100, 0, 0);
        var direct = row(0, 6, 9, 0, 0);
        for (var prices : List.of(List.of(tied, cheap), List.of(cheap, tied),
                List.of(cheap, direct), List.of(direct, cheap), List.of(direct))) {
            var rows = new ArrayList<>(List.of(root, pool, feed));
            rows.addAll(prices);
            var budget = budget(MEMORY, new AtomicBoolean());
            try (var bounds = new CountSupplyBounds(4, rows, budget)) {
                while (!bounds.step()) {}
                int x = bounds.proposal(0).intValueExact(), y = bounds.proposal(1).intValueExact();
                check(bounds.hasMix(), "No split after pricing the return");
                check(x == 5 && y == 97 || x == 0 && y == 100, "Retained halves of different splits");
                if (prices.contains(tied)) check(x == 5, "A tie overrode a strict price");
                if (prices.size() == 1) check(x == 0, "Overpaid to complete the last lot");
                if (prices.contains(cheap))
                    check(bounds.shortage(rows.indexOf(cheap)).equals(valueOf(9705)), "Lost a strict price");
                if (prices.contains(direct))
                    check(bounds.shortage(rows.indexOf(direct)).equals(valueOf(900)), "Spent the credit twice");
            }
            check(budget.reservedBytes() == 0, "Split lifetime");
        }
    }

    private static void sharedPrices() {
        var a = row(-3, -1, -1, 0, 0);
        var b = row(-4, 0, 0, -2, -2);
        var orders = new ArrayList<>(List.of(a, b, row(-1, -1, 0, 0, 0)));
        for (int i = 0; i < 3; i++) {
            Collections.rotate(orders, 1);
            // One of three A runs is already a floor. The remaining two
            // cost 4 and the two B lots cost 10. Minimum including A is 16.
            var direct = new ArrayList<>(orders);
            direct.add(row(15, 2, 3, 5, 7));
            check(shortage(4, direct) == 1, "Independent residuals were not added");
            var upstream = new ArrayList<>(orders);
            upstream.add(row(0, 2, 3, 5, 7, -3));
            upstream.add(row(5, 0, 0, 0, 0, 1));
            check(shortage(5, upstream) == 1, "Shared batch rounding was applied too soon");
        }
        // The middle source also makes the other product. Four runs alone
        // cost exactly 12, so adding both row prices would be unsound.
        var left = row(-3, -1, -1, 0);
        var right = row(-4, 0, -1, -1);
        for (boolean reverse : new boolean[]{false, true}) {
            var first = reverse ? left : right;
            var second = reverse ? right : left;
            check(shortage(3, List.of(first, second, row(12, 2, 3, 4))) == 0,
                    "Double charged a shared co-product");
            check(shortage(3, List.of(first, second, row(11, 2, 3, 4))) == 1,
                    "Lost strongest individual price");
        }
        // Two physically different producers with equal material columns
        // still count as one aggregate source across both demands.
        check(shortage(4, List.of(row(-3, -1, -1, 0, -1), row(-4, 0, -1, -1, -1),
                row(12, 2, 3, 4, 3))) == 0, "Double counted equivalent columns");
    }

    private static void priceSupport() {
        // First and last routes compete for a common finished good. Buying A
        // appears sufficient, but only a joint A+B proof covers both routes.
        var a = row(4, 2, 0, 0, 0);
        var b = row(3, 0, 3, 0, 0);
        var transfer = row(0, -1, -1, 1, 0);
        var order = row(-4, 0, 0, -1, 0);
        var unrelated = row(5, 0, 0, 0, 1);
        var rows = new ArrayList<>(List.of(order, unrelated, b, transfer, a));
        for (int i = 0; i < rows.size(); i++) {
            Collections.rotate(rows, 1);
            var budget = budget(MEMORY, new AtomicBoolean());
            try (var bounds = new CountSupplyBounds(4, rows, budget)) {
                while (!bounds.step()) {}
                for (int n = 1; n <= 2; n++) {
                    var selected = bounds.support();
                    selected.include(rows.indexOf(a));
                    if (n == 2) selected.include(rows.indexOf(b));
                    while (!selected.step()) {}
                    check(selected.rows().size() == n + 2, "Downstream rows lost or duplicated");
                    for (int j = 0; j < rows.size(); j++) {
                        int at = selected.position(j);
                        var row = rows.get(j);
                        if (row == unrelated || n == 1 && row == b) check(at < 0, "Unrelated import priced");
                        else check(at >= 0 && selected.rows().get(at) == row, "Price mapped to another constraint");
                    }
                    try (var dual = new CountFarkasProof(4, selected.rows(), budget)) {
                        while (!dual.step()) {}
                        check(dual.blocked() == (n == 2), "Dropped producer or failed to certify both imports");
                        if (!dual.blocked()) continue;
                        var pa = dual.price(selected.position(rows.indexOf(a)));
                        var pb = dual.price(selected.position(rows.indexOf(b)));
                        check(pa != null && pb != null && pa.credit(ONE).signum() == 0
                                && pa.credit(TWO).equals(pb.credit(valueOf(3))), "Raw lot pricing lost its gcd");
                    }
                }
            }
            check(budget.reservedBytes() == 0, "Projection retained memory");
        }
    }

    private static boolean proof(int size, List<Constraint> rows, boolean singleSource) {
        var budget = budget(MEMORY, new AtomicBoolean());
        boolean blocked;
        if (singleSource) {
            try (var work = new CountSupplyBounds(size, rows, budget)) {
                try { while (!work.step()) {} }
                catch (PlanningBudget.Exhausted stop) {
                    throw new AssertionError("Propagation failed to complete for " + rows + ", blocked=" + work.blocked(), stop);
                }
                blocked = work.blocked();
            }
        } else {
            try (var work = new CountFarkasProof(size, rows, budget)) {
                while (!work.step()) {}
                blocked = work.blocked();
            }
        }
        check(budget.reservedBytes() == 0, "Proof retained memory");
        return blocked;
    }

    private static void exhaustSmall() {
        var rng = new Random(0x354d16a9L);
        int tight = 0;
        int yes = 0, no = 0, contradictions = 0;
        for (int t = 0; t < 320; t++) {
            var rows = new ArrayList<>(List.of(row(4, 1, 0, 0), row(4, 0, 1, 0), row(4, 0, 0, 1)));
            for (int i = 0; i < 5; i++) {
                long factor = 1L + rng.nextInt(5);
                rows.add(row(rng.nextInt(19) - 8, factor * (rng.nextInt(7) - 3),
                        factor * (rng.nextInt(7) - 3), factor * (rng.nextInt(7) - 3)));
            }
            Collections.shuffle(rows, rng);
            var points = new ArrayList<BigInteger[]>();
            for (int x = 0; x <= 4; x++) for (int y = 0; y <= 4; y++) for (int z = 0; z <= 4; z++) {
                var point = new BigInteger[]{valueOf(x), valueOf(y), valueOf(z)};
                if (valid(rows, point)) points.add(point);
            }
            boolean propagated = proof(3, rows, true);
            boolean separated = proof(3, rows, false);
            if (points.isEmpty()) {
                no++;
                if (propagated || separated) contradictions++;
            } else {
                yes++;
                check(!propagated && !separated, "An enumerated witness was excluded at " + t);
                var b = budget(MEMORY, new AtomicBoolean());
                try (var bounds = new CountSupplyBounds(3, rows, b)) {
                    boolean complete;
                    do {
                        complete = bounds.step();
                        for (int i = 0; i < rows.size(); i++) if (bounds.usedUp(i)) {
                            tight++;
                            var row = rows.get(i);
                            var cheaper = List.of(new Constraint(row.terms(), row.upper().subtract(ONE)));
                            for (var x : points) check(!valid(cheaper, x),
                                    "Tightened opening still has a witness at " + t + "/" + i);
                        }
                    } while (!complete);
                }
                check(b.reservedBytes() == 0, "Coordinate bound leaked");
                var point = points.get(points.size() - 1);
                var result = trim(rows, point, 4096, MEMORY);
                for (int v = 0; v < 3; v++) if (result[v].signum() > 0) {
                    var less = result.clone(); less[v] = less[v].subtract(ONE);
                    check(!valid(rows, less), "Coordinate decrease was missed at " + t);
                }
            }
        }
        check(yes > 50 && no > 50 && contradictions > 50, "Expected both witness and conflict coverage");
        check(tight > 0, "No opening was certified tight");
    }

    private static void wideFeedback() {
        // Dependent decreases in a feedback cycle. Do not walk a huge
        // near-unity loop without charging, and never mutate the owner's point.
        var large = ONE.shiftLeft(180);
        var values = new BigInteger[]{large, large};
        var rows = List.of(row(1, 1, -1), row(1, -1, 1), row(-2, -1, -1));
        for (int cap = 1; cap < 112; cap++) trim(rows, values, cap, MEMORY);
        var cascade = List.of(row(0, 1, -1), row(-1, -1, 0));
        check(Arrays.equals(trim(cascade, values, 4096, MEMORY), new BigInteger[]{ONE, ONE}),
                "A wide cascade was truncated");
    }

    // The chain of transfers implies y >= x. With q*x >= (q-1)*y + d
    // its least simultaneous value is exactly x=y=d. Each tier consumes
    // all the previous tier's outputs. No iterative solver supplies this oracle.
    private static void coupledFeedback() {
        var random = new Random(955364);
        for (int width : new int[]{1, 8, 30}) for (int length : new int[]{2, 7, 31}) {
            var q = ONE.shiftLeft(84).subtract(valueOf(13));
            var rows = new ArrayList<Constraint>();
            int variables = 0;
            Map<Integer, BigInteger> previous = Map.of();
            var required = q;
            for (int tier = 0; tier < 4; tier++) {
                var heads = new LinkedHashMap<Integer, BigInteger>();
                for (int j = 0; j < width; j++) {
                    int x = variables++, y = x;
                    for (int i = 1; i < length; i++) {
                        rows.add(new Constraint(Map.of(y, ONE, variables, ONE.negate()), ZERO));
                        y = variables++;
                    }
                    var terms = new LinkedHashMap<>(previous);
                    terms.put(x, q.negate());
                    terms.put(y, q.subtract(ONE));
                    rows.add(new Constraint(terms, tier == 0 ? q.negate() : ZERO));
                    heads.put(x, ONE);
                }
                previous = heads;
                required = required.multiply(valueOf(width));
            }
            var raw = new Constraint(previous, ZERO);
            rows.add(raw);
            for (int pass = 0; pass < 3; pass++) {
                Collections.shuffle(rows, random);
                var b = budget(MEMORY, new AtomicBoolean());
                try (var bounds = new CountSupplyBounds(variables, rows, b)) {
                    while (!bounds.step()) {}
                    check(bounds.blocked() && required.equals(bounds.shortage(rows.indexOf(raw))),
                            "Lost a feedback tier: " + width + "/" + length + "/" + pass);
                }
                check(b.reservedBytes() == 0, "Feedback ordering leaked");
            }
        }
    }

    // Plant arbitrary nonnegative counts before generating constraints.
    // Every intermediate floor must also respect this witness. Include
    // additional producers, rounded credits and parallel feedback arcs.
    private static void replayMixedBounds() {
        var random = new Random(22763493);
        for (int run = 0; run < 400; run++) {
            int n = 3 + random.nextInt(24);
            var x = new BigInteger[n];
            for (int j = 0; j < n; j++) x[j] = new BigInteger(35, random);
            var rows = new ArrayList<Constraint>();
            for (int j = 0; j < n; j++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                int k = (j + 1) % n;
                int y = 2 + random.nextInt(5000);
                terms.put(j, valueOf(-y));
                terms.put(k, valueOf(y - 1));
                if (j % 2 == 0) terms.put((j + 2) % n, valueOf(1 + random.nextInt(6)));
                if (j == 1 && run % 3 == 0) terms.put((j + 2) % n, ONE.negate());
                var upper = valueOf(random.nextInt(6));
                for (var e : terms.entrySet()) upper = upper.add(x[e.getKey()].multiply(e.getValue()));
                rows.add(new Constraint(terms, upper));
                rows.add(new Constraint(Map.of(j, ONE), ZERO));
            }
            // Each private raw input can be supplied by buying exactly x[j].
            Collections.shuffle(rows, random);
            var b = budget(MEMORY, new AtomicBoolean());
            try (var bounds = new CountSupplyBounds(n, rows, b)) {
                while (!bounds.step()) {}
                for (int v = 0; v < n; v++) check(bounds.start(v).compareTo(x[v]) <= 0,
                        "Lower bound exceeded known witness at " + run + "/" + v);
            }
            check(b.reservedBytes() == 0, "Mixed feedback leak");
        }
    }

    private static BigInteger[] trim(List<Constraint> rows, BigInteger[] point, long cap, long bytes) {
        var budget = new PlanningBudget(0, cap, bytes, () -> false, System::nanoTime);
        var saved = point.clone();
        BigInteger[] result;
        try (var work = new CountDemandTrim(rows, point, budget)) {
            try { while (!work.step()) {} }
            catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
            result = work.result();
        }
        check(Arrays.equals(point, saved), "Modified original multiset");
        check(budget.reservedBytes() == 0, "Interrupted reduction leaked memory");
        check(valid(rows, result), "Stopped between dependent moves with infeasible counts");
        for (int i = 0; i < point.length; i++)
            check(result[i].signum() >= 0 && result[i].compareTo(point[i]) <= 0, "New firing introduced");
        return result;
    }

    private static void limits() {
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < 80; i++) rows.add(row(0, 1, -1));
        var cancel = new AtomicBoolean();
        for (long bytes : new long[]{1, 4096, 32768, 80_000, MEMORY}) {
            var budget = budget(bytes, cancel);
            trim(rows, new BigInteger[]{ONE, ONE}, 2048, bytes);
            try (var a = new CountFarkasProof(2, rows, budget);
                 var b = new CountSupplyBounds(2, rows, budget)) {
                while (!a.step()) {}
                while (!b.step()) {}
                check(!a.blocked() && !b.blocked(), "Resource refusal published as a proof");
            }
            check(budget.peakBytes() <= bytes && budget.reservedBytes() == 0, "Leaked partial proof");
        }
        var budget = budget(MEMORY, cancel);
        try (var a = new CountFarkasProof(2, rows, budget);
             var b = new CountSupplyBounds(2, rows, budget);
             var c = new CountDemandTrim(rows, new BigInteger[]{ONE, ONE}, budget)) {
            for (Runnable step : List.<Runnable>of(a::step, b::step, c::step)) {
                cancel.set(false);
                step.run();
                cancel.set(true);
                try {
                    step.run();
                    throw new AssertionError("Cancellation lost");
                } catch (CancellationException expected) {}
            }
        }
        check(budget.reservedBytes() == 0, "Leaked cancelled scope");
    }

    private static boolean valid(List<Constraint> rows, BigInteger[] x) {
        for (var row : rows) {
            BigInteger lhs = ZERO;
            for (var term : row.terms().entrySet()) lhs = lhs.add(term.getValue().multiply(x[term.getKey()]));
            if (lhs.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static Constraint row(long limit, long... coefficients) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < coefficients.length; i++) if (coefficients[i] != 0) terms.put(i, valueOf(coefficients[i]));
        return new Constraint(terms, valueOf(limit));
    }

    private static PlanningBudget budget(long bytes, AtomicBoolean stop) {
        return new PlanningBudget(0, 1_000_000, bytes, stop::get, System::nanoTime);
    }

    private static void check(boolean okay, String reason) {
        if (!okay) throw new AssertionError(reason);
        checks++;
    }
}
