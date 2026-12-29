// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;

import org.cgse.core.ExactLinearProgram.Constraint;

/** Historical LatticeReuse and Interval probes checked in original coordinates. */
public final class CountLatticeJoinTest {
    private static int witnesses, complete;

    public static void main(String[] args) {
        generated();
        intervals();
        oracle();
        boundaries();
        pressure();
        System.out.println("Checked 2800 historical lattice models, " + witnesses +
                " candidates, " + complete + " complete rank-two comparisons and pressure boundaries");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    // Same draw order as the two LatticeReuse probes. A row can reappear
    // with a weaker limit, and either orientation can arrive first.
    private static List<Constraint> rows(Random random, int[] witness, boolean interval) {
        var rows = new ArrayList<Constraint>();
        for (int k = 0; k < 2 + random.nextInt(6); k++) {
            var coefficients = new LinkedHashMap<Integer, BigInteger>();
            BigInteger rhs = ZERO;
            for (int i = 0; i < witness.length; i++) {
                int a = random.nextInt(9) - 4;
                if (a != 0) {
                    coefficients.put(i, valueOf(a));
                    rhs = rhs.add(valueOf((long) a * witness[i]));
                }
            }
            var low = rhs;
            var high = rhs;
            if (interval && k % 3 != 0) {
                low = low.subtract(valueOf(random.nextInt(4)));
                high = high.add(valueOf(random.nextInt(4)));
            }
            pair(rows, coefficients, low, high);
            if (random.nextBoolean()) rows.add(new Constraint(coefficients, high.add(valueOf(random.nextInt(4)))));
        }
        Collections.shuffle(rows, random);
        return rows;
    }

    private static void pair(List<Constraint> rows, Map<Integer, BigInteger> a, BigInteger low, BigInteger high) {
        rows.add(new Constraint(a, high));
        var opposite = new LinkedHashMap<Integer, BigInteger>();
        a.forEach((i, v) -> opposite.put(i, v.negate()));
        rows.add(new Constraint(opposite, low.negate()));
    }

    private static void generated() {
        var random = new Random(420031);
        for (int sample = 0; sample < 1200; sample++) {
            int n = 2 + random.nextInt(5);
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            var point = new ExactRational[n];
            int[] witness = new int[n];
            for (int i = 0; i < n; i++) {
                low[i] = ZERO;
                high[i] = valueOf(2 + random.nextInt(4));
                witness[i] = random.nextInt(high[i].intValue() + 1);
                point[i] = new ExactRational(valueOf(random.nextInt(high[i].intValue() * 3 + 1)), valueOf(3));
            }
            check(rows(random, witness, (sample & 1) == 0), low, high, point, 50_000_000);
        }
        random = new Random(319421);
        for (int sample = 0; sample < 100; sample++) {
            var shift = ONE.shiftLeft(100 + 2 * sample);
            var scale = ONE.shiftLeft(80 + sample);
            var original = rows(random, new int[]{1, 2, 3}, true);
            var rows = new ArrayList<Constraint>();
            for (var row : original) {
                var a = new LinkedHashMap<Integer, BigInteger>();
                var upper = row.upper().multiply(scale);
                for (var cell : row.terms().entrySet()) {
                    var value = cell.getValue().multiply(scale);
                    a.put(cell.getKey(), value);
                    upper = upper.add(value.multiply(shift));
                }
                rows.add(new Constraint(a, upper));
            }
            var low = new BigInteger[]{shift, shift, shift};
            var high = new BigInteger[3];
            Arrays.fill(high, shift.add(valueOf(5)));
            var point = new ExactRational[3];
            for (int i = 0; i < 3; i++)
                point[i] = new ExactRational(shift.shiftLeft(1).add(valueOf(3 + 2 * i)), TWO);
            check(rows, low, high, point, 50_000_000);
        }
    }

    private static void intervals() {
        var random = new Random(262009);
        for (int test = 0; test < 1500; test++) {
            int n = 3 + random.nextInt(5);
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            var planted = new BigInteger[n];
            var point = new ExactRational[n];
            for (int i = 0; i < n; i++) {
                low[i] = (test % 9 == 0 ? valueOf(Long.MAX_VALUE) : ZERO).add(valueOf(random.nextInt(3)));
                int width = 1 + random.nextInt(4);
                high[i] = low[i].add(valueOf(width));
                planted[i] = low[i].add(valueOf(random.nextInt(width + 1)));
                point[i] = new ExactRational(low[i].shiftLeft(1).add(valueOf(width)), TWO);
            }
            var rows = new ArrayList<Constraint>();
            for (int r = 0; r < 4; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    int v = random.nextInt(19) - 9;
                    if (v != 0) terms.put(i, valueOf(v));
                }
                var rhs = evaluate(terms, planted);
                if (r < 2) {
                    var highLimit = rhs.add(valueOf(random.nextInt(6)));
                    pair(rows, terms, rhs.subtract(valueOf(random.nextInt(6))), highLimit);
                } else rows.add(new Constraint(terms, rhs.add(valueOf(random.nextInt(5) - (test % 3 == 0 ? 3 : 0)))));
            }
            check(rows, low, high, point, 20_000_000);
        }
    }

    private static BigInteger evaluate(Map<Integer, BigInteger> terms, BigInteger[] values) {
        var sum = ZERO;
        for (var t : terms.entrySet()) sum = sum.add(values[t.getKey()].multiply(t.getValue()));
        return sum;
    }

    private static boolean valid(List<Constraint> rows, BigInteger[] low, BigInteger[] high, BigInteger[] x) {
        if (x.length != low.length) return false;
        for (int i = 0; i < x.length; i++)
            if (x[i].compareTo(low[i]) < 0 || x[i].compareTo(high[i]) > 0) return false;
        for (var row : rows) if (evaluate(row.terms(), x).compareTo(row.upper()) > 0) return false;
        return true;
    }

    private static void check(List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                              ExactRational[] point, long work) {
        var b = budget(work, 256L << 20);
        try (var structure = CountLatticeStructure.create(rows, b)) {
            require(structure != null, "missing reusable structure");
            long memory = b.reservedBytes();
            for (var face : CountLatticeStructure.Face.values()) {
                try (var search = new CountLatticeRepair(rows, low, high, point, face, b, structure)) {
                    while (!search.step()) { }
                    var x = search.counts();
                    var cold = budget(10_000_000, 256L << 20);
                    try (var again = CountLatticeStructure.create(rows, cold);
                         var independent = new CountLatticeRepair(rows, low, high, point, face, cold, again)) {
                        while (!independent.step()) { }
                        var y = independent.counts();
                        require((x == null) == (y == null), "shared row table changed reachability");
                        if (y != null) require(valid(rows, low, high, y), "invalid cold candidate");
                    }
                    require(cold.reservedBytes() == 0, "cold proposal leak");
                    if (x != null) {
                        require(valid(rows, low, high, x), "domain, band or original row");
                        witnesses++;
                    }
                }
                require(memory == b.reservedBytes(), "face retained working memory");
            }
        }
        require(b.reservedBytes() == 0, "structure leak");
    }

    private static PlanningBudget budget(long work, long memory) {
        return new PlanningBudget(0, work, memory, () -> false, System::nanoTime);
    }

    private static boolean enumerate(List<Constraint> rows, BigInteger[] low, BigInteger[] high, BigInteger[] x, int at) {
        if (at == x.length) return valid(rows, low, high, x);
        for (var v = low[at]; v.compareTo(high[at]) <= 0; v = v.add(ONE)) {
            x[at] = v;
            if (enumerate(rows, low, high, x, at + 1)) return true;
        }
        return false;
    }

    private static void oracle() {
        var random = new Random(343347);
        for (int test = 0; test < 240; test++) {
            int n = 3 + test % 5;
            var x = new BigInteger[n];
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            var point = new ExactRational[n];
            var rows = new ArrayList<Constraint>();
            for (int i = 0; i < n; i++) {
                low[i] = valueOf(random.nextInt(8) - 4);
                high[i] = low[i].add(valueOf(1 + random.nextInt(3)));
                x[i] = low[i].add(valueOf(random.nextInt(high[i].subtract(low[i]).intValue() + 1)));
                point[i] = new ExactRational(low[i].add(high[i]), TWO);
            }
            for (int r = 0; r < 2; r++) {
                var row = new LinkedHashMap<Integer, BigInteger>();
                row.put(0, valueOf(r == 0 ? 1 : -3));
                row.put(1, valueOf(r == 0 ? 2 : 1));
                for (int i = 2; i < n; i++) row.put(i, valueOf(1 + random.nextInt(7)));
                var rhs = evaluate(row, x);
                if (r == 1 && test % 2 == 1) rhs = rhs.add(ONE);
                pair(rows, row, rhs, rhs);
            }
            Collections.shuffle(rows, random);
            boolean expected = enumerate(rows, low, high, new BigInteger[n], 0);
            var b = budget(1_000_000, 1L << 20);
            try (var structure = CountLatticeStructure.create(rows, b);
                 var search = new CountLatticeRepair(rows, low, high, point, CountLatticeStructure.Face.RELAXATION,
                         b, structure)) {
                CountFrontierChecks.finish(b, test % 2 == 0 ? 1 : 128, search::step);
                var actual = search.counts();
                require((actual != null) == expected, "rank-two enumeration mismatch");
                if (actual != null) require(valid(rows, low, high, actual), "invalid rank-two point");
                complete++;
            }
            require(b.reservedBytes() == 0, "enumeration leak");
        }
    }

    private static void boundaries() {
        var rows = new ArrayList<Constraint>();
        for (int k = 1; k <= 80; k++) {
            pair(rows, Map.of(0, valueOf(k), 1, valueOf(k)), valueOf(k), valueOf(k));
            pair(rows, Map.of(0, valueOf(k), 1, valueOf(-k)), ZERO, ZERO);
        }
        var low = new BigInteger[]{ZERO, ZERO};
        var high = new BigInteger[]{valueOf(3), valueOf(3)};
        var half = new ExactRational(ONE, TWO);
        var point = new ExactRational[]{half, half};
        for (var stop : new int[]{1, 10, 300, 1400, 2100, 2800, 3600, 5000, 20000}) {
            var calls = new AtomicInteger();
            var cancelled = new PlanningBudget(0, 1_000_000, 1L << 20,
                    () -> calls.incrementAndGet() >= stop, System::nanoTime);
            try {
                repeat(rows, low, high, point, cancelled, true);
            } catch (CancellationException expected) {
                require(calls.get() >= stop, "unexpected cancellation");
            }
            var limited = budget(stop, 1L << 20);
            try {
                repeat(rows, low, high, point, limited, true);
            } catch (PlanningBudget.Exhausted expected) {
                require(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "unexpected stop");
            }
        }
        for (int bytes : new int[]{1, 256, 2048, 8192, 65536, 262144})
            repeat(rows, low, high, point, budget(1_000_000, bytes), false);
        var b = budget(1_000_000, 1L << 20);
        try (var structure = CountLatticeStructure.create(rows, b)) {
            try (var ignored = new CountLatticeRepair(new ArrayList<>(rows), low, high, point,
                    CountLatticeStructure.Face.LOWER, b, structure)) {
                throw new AssertionError("foreign rows admitted");
            } catch (IllegalArgumentException expected) {
                require(structure.matches(rows, b), "foreign trial broke source");
            }
        }
        require(b.reservedBytes() == 0, "foreign trial leak");
        for (int stop : new int[]{1, 100, 1000, 10000}) {
            var calls = new AtomicInteger();
            var owner = new PlanningBudget(0, 1_000_000, 1L << 20,
                    () -> calls.incrementAndGet() >= stop, System::nanoTime);
            try (var portfolio = new CountRepairPortfolio(rows, low, high, point,
                    new ExactRational[]{ExactRational.ZERO, ExactRational.ONE}, owner)) {
                while (!portfolio.step()) { }
                require(portfolio.counts() == null, "parity portfolio returned witness");
            } catch (CancellationException expected) {
                require(calls.get() >= stop, "unexpected interruption");
            }
            require(owner.reservedBytes() == 0, "portfolio cancellation leaked");
        }
        long warm = repeat(rows, low, high, point, budget(10_000_000, 64L << 20), true);
        long cold = repeat(rows, low, high, point, budget(10_000_000, 64L << 20), false);
        require(warm < cold / 3, "shared face index lost amortization");
    }

    private static long repeat(List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                               ExactRational[] point, PlanningBudget b, boolean warm) {
        try (var common = warm ? CountLatticeStructure.create(rows, b) : null) {
            for (int i = 0; i < 8; i++) {
                try (var own = warm ? null : CountLatticeStructure.create(rows, b)) {
                    var source = warm ? common : own;
                    if (source == null) continue;
                    var face = CountLatticeStructure.Face.values()[i % CountLatticeStructure.Face.values().length];
                    try (var search = new CountLatticeRepair(rows, low, high, point, face, b, source)) {
                        while (!search.step()) { }
                        require(search.counts() == null, "parity witness");
                    }
                }
            }
        } finally {
            require(b.reservedBytes() == 0, "lattice boundary leak");
        }
        return b.searchWork();
    }

    private static void pressure() {
        var low = new BigInteger[]{ZERO, ZERO, ZERO, ZERO};
        var high = new BigInteger[]{TWO, TWO, ONE.shiftLeft(110), ONE.shiftLeft(120)};
        var point = new ExactRational[]{ExactRational.ZERO, ExactRational.ZERO, ExactRational.ZERO, ExactRational.ZERO};
        var rows = new ArrayList<Constraint>();
        pair(rows, Map.of(0, TWO, 2, valueOf(6)), ONE, ONE);
        pair(rows, Map.of(1, TWO, 3, valueOf(6)), ONE, ONE);
        var b = budget(128_000, 256L << 10);
        try (var structure = CountLatticeStructure.create(rows, b);
             var repair = new CountLatticeRepair(rows, low, high, point,
                     CountLatticeStructure.Face.RELAXATION, b, structure)) {
            require(repair.step() && repair.counts() == null, "impossible residue was not eliminated");
        }
        require(b.reservedBytes() == 0, "residue test leaked");
        rows.clear();
        pair(rows, Map.of(0, valueOf(1009), 2, ONE), valueOf(233), valueOf(233));
        pair(rows, Map.of(1, valueOf(1009), 3, ONE), valueOf(251), valueOf(251));
        point[0] = new ExactRational(valueOf(233), valueOf(1009));
        point[1] = new ExactRational(valueOf(251), valueOf(1009));
        try (var structure = CountLatticeStructure.create(rows, b);
             var repair = new CountLatticeRepair(rows, low, high, point,
                     CountLatticeStructure.Face.RELAXATION, b, structure)) {
            for (int i = 0; i < 20; i++) require(!repair.step(), "premature wide cutoff");
            long actual = b.reservedBytes();
            long request = b.availableBytes() + 1;
            repair.trim(request);
            require(b.reservedBytes() < actual && b.shortage(request) == 0, "residue table ignored pressure");
            while (!repair.step()) { }
            require(repair.counts() != null && valid(rows, low, high, repair.counts()),
                    "could not continue after cache eviction");
        }
        require(b.reservedBytes() == 0, "dropped table leaked");
    }
}
