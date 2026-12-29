// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.*;
import java.math.BigInteger;
import java.util.*;

/** Exact primitive propagation against the existing BigInteger path and finite enumeration. */
public final class CountLcgFiniteTest {
    private static final BigInteger MIN = BigInteger.valueOf(Long.MIN_VALUE), MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final Method ACTIVITY = method("activity", int.class), PROPAGATE = method("propagate", int.class);
    private static final Field ACTIVITIES = field(CountLcg.class, "rowActivity"), LOW = field(CountLcg.class, "low"),
            HIGH = field(CountLcg.class, "high"), TRAIL = field(CountLcg.class, "trail");
    private static int boundaries, models, fast, slow, resumptions;

    public static void main(String[] args) throws Exception {
        boundaries();
        openEndpoints();
        trajectories();
        require(fast > 100 && slow > 100 && resumptions > 0,
                "missing path coverage: fast=" + fast + ", slow=" + slow + ", resumptions=" + resumptions);
        System.out.println("Finite LCG: " + boundaries + " exact row boundaries, " + models +
                " exhaustive paired trajectories; primitive=" + fast + ", arbitrary=" + slow +
                ", resumptions=" + resumptions + "; identical work, reasons and certificates");
    }

    private static void boundaries() throws Exception {
        BigInteger[][] boxes = {
                {BigInteger.valueOf(-7), BigInteger.valueOf(9)}, {MIN, MIN.add(BigInteger.valueOf(5))},
                {MAX.subtract(BigInteger.valueOf(5)), MAX}, {MIN, BigInteger.ONE.negate()},
                {BigInteger.ONE.negate(), MAX.subtract(BigInteger.ONE)}, {MIN, BigInteger.ZERO},
                {MAX, MAX.add(BigInteger.TWO)}, {BigInteger.ONE.shiftLeft(130).negate(), BigInteger.ZERO},
                {BigInteger.TWO, BigInteger.TWO}, {MIN, MAX},
                {MIN, MIN.add(BigInteger.valueOf(64))}, {BigInteger.ZERO, BigInteger.ONE}
        };
        BigInteger[] coefficients = {BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE.negate(), BigInteger.TWO,
                BigInteger.TWO.negate(), MAX, MAX.negate(), MIN, MAX.add(BigInteger.ONE), BigInteger.ONE.shiftLeft(129),
                BigInteger.ONE.shiftLeft(129).negate()};
        BigInteger[] residuals = {BigInteger.ZERO, BigInteger.ONE, BigInteger.TWO, MAX.subtract(BigInteger.ONE),
                MAX, MAX.add(BigInteger.ONE), BigInteger.ONE.shiftLeft(131),
                // For |a| = 2^129 and width 64, one unit below the
                // boundary still tightens. MIN..MAX uses an unsigned width.
                BigInteger.ONE.shiftLeft(135).subtract(BigInteger.ONE), BigInteger.ONE.shiftLeft(135),
                BigInteger.ONE.shiftLeft(193)};
        for (int box = 0; box < boxes.length; box++) for (BigInteger a : coefficients) for (BigInteger residual : residuals) {
            var low = new BigInteger[3];
            var high = new BigInteger[3];
            var terms = new LinkedHashMap<Integer, BigInteger>();
            BigInteger minimum = BigInteger.ZERO;
            for (int i = 0; i < 3; i++) {
                low[i] = boxes[(box + i) % boxes.length][0];
                high[i] = boxes[(box + i) % boxes.length][1];
                BigInteger coefficient = i == 0 ? a : i == 1 ? a.negate() : BigInteger.valueOf(3);
                terms.put(i, coefficient);
                minimum = minimum.add(coefficient.multiply(coefficient.signum() >= 0 ? low[i] : high[i]));
            }
            var row = new ExactLinearProgram.Constraint(terms, minimum.add(residual));
            BigInteger[] expectedLow = low.clone(), expectedHigh = high.clone();
            for (var term : terms.entrySet()) {
                int i = term.getKey();
                if (term.getValue().signum() > 0)
                    expectedHigh[i] = expectedHigh[i].min(low[i].add(residual.divide(term.getValue())));
                else if (term.getValue().signum() < 0)
                    expectedLow[i] = expectedLow[i].max(high[i].subtract(residual.divide(term.getValue().negate())));
            }
            PlanningBudget left = budget(), right = budget();
            try (var exact = new CountLcg(List.of(row), low, high, left);
                 var reference = new CountLcg(List.of(row), low, high, right)) {
                require(exact.index() && reference.index(), "initial index");
                prepare(exact, 1, false);
                prepare(reference, 1, true);
                PROPAGATE.invoke(exact, 0);
                PROPAGATE.invoke(reference, 0);
                same(exact, reference, left, right);
                require(Arrays.equals((BigInteger[]) LOW.get(exact), expectedLow), "independent lower bound");
                require(Arrays.equals((BigInteger[]) HIGH.get(exact), expectedHigh), "independent upper bound");
            }
            require(left.reservedBytes() == 0 && right.reservedBytes() == 0, "row reservation");
            boundaries++;
        }
    }

    // x starts without a ceiling. Its coefficient makes the minimum
    // finite anyway. Tighten x, then reuse both endpoints in the reverse
    // direction. Check the unsigned width MAX - MIN and the promotion of
    // MAX + 1 without using the solver's primitive arithmetic.
    private static void openEndpoints() throws Exception {
        for (BigInteger start : List.of(MIN, MAX, BigInteger.ZERO, MAX.add(BigInteger.ONE)))
            for (BigInteger cost : List.of(BigInteger.ONE, BigInteger.TWO, MAX, MAX.add(BigInteger.ONE)))
                for (BigInteger slack : List.of(BigInteger.ZERO, BigInteger.ONE, MAX, MAX.add(BigInteger.ONE))) {
                    var low = new BigInteger[] {start, MIN, MIN};
                    var high = new BigInteger[] {null, MAX, MAX};
                    var price = new ExactLinearProgram.Constraint(
                            Map.of(0, cost, 1, BigInteger.ONE.negate(), 2, BigInteger.TWO),
                            start.multiply(cost).subtract(MAX).add(MIN.shiftLeft(1)).add(slack));
                    var reverse = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate()), start.negate());
                    var b = budget();
                    try (var search = new CountLcg(List.of(price, reverse), low, high, b)) {
                        require(search.index(), "initial index");
                        ACTIVITY.invoke(search, 1);
                        PROPAGATE.invoke(search, 0);
                        BigInteger cap = start.add(slack.divide(cost));
                        require(Arrays.equals((BigInteger[]) HIGH.get(search),
                                new BigInteger[] {cap, MAX, MIN.add(slack.divide(BigInteger.TWO))}), "open upper");
                        require(Arrays.equals((BigInteger[]) LOW.get(search),
                                new BigInteger[] {start, MAX.subtract(slack), MIN}), "open lower");
                        int preceding = ((List<?>) TRAIL.get(search)).size();
                        PROPAGATE.invoke(search, 1);
                        require(((BigInteger[]) LOW.get(search))[0].equals(start), "reverse");
                        require(((List<?>) TRAIL.get(search)).size() == preceding, "redundant implication");
                        var activity = ACTIVITY.invoke(search, 1);
                        Method minimum = activity.getClass().getDeclaredMethod("minimum");
                        minimum.setAccessible(true);
                        require(minimum.invoke(activity).equals(cap.negate()), "open row became bounded");
                    }
                    require(b.reservedBytes() == 0, "open row reservation");
                }
    }

    private static void trajectories() throws Exception {
        Random random = new Random(20261010);
        for (int test = 0; test < 256; test++) {
            int n = 8, width = 3;
            BigInteger offset = switch (test % 4) {
                case 1 -> MIN;
                case 2 -> MAX.subtract(BigInteger.TWO);
                case 3 -> BigInteger.valueOf(-5);
                default -> BigInteger.ZERO;
            };
            BigInteger[] low = new BigInteger[n], high = new BigInteger[n], planted = new BigInteger[n];
            Arrays.fill(low, offset);
            Arrays.fill(high, offset.add(BigInteger.TWO));
            for (int i = 0; i < n; i++) planted[i] = offset.add(BigInteger.valueOf(random.nextInt(width)));
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < 8; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                BigInteger rhs = BigInteger.ZERO;
                for (int i = 0; i < n; i++) {
                    BigInteger a = BigInteger.valueOf(random.nextInt(15) - 7);
                    if (a.signum() == 0) continue;
                    terms.put(i, a);
                    rhs = rhs.add(a.multiply(planted[i]));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, rhs.add(BigInteger.valueOf(test % 2 == 0 ? 0 : random.nextInt(11) - 8))));
            }
            boolean possible = false;
            for (int code = 0; code < 6561; code++) {
                var point = low.clone();
                for (int i = 0, k = code; i < n; i++, k /= width) point[i] = point[i].add(BigInteger.valueOf(k % width));
                if (valid(rows, point)) possible = true;
            }
            PlanningBudget left = budget(), right = budget();
            try (var exact = new CountLcg(rows, low, high, left, true);
                 var reference = new CountLcg(rows, low, high, right, true)) {
                require(exact.index() && reference.index(), "initial index");
                prepare(exact, rows.size(), false);
                prepare(reference, rows.size(), true);
                var peers = new AnytimeQueue(left);
                var control = new AnytimeQueue(right);
                peers.add(exact, 17L * PlanningBudget.WORK_SCALE, 0);
                control.add(reference, 17L * PlanningBudget.WORK_SCALE, 0);
                boolean end = false;
                while (!end) {
                    try (var turn = peers.select().begin(); var check = control.select().begin()) {
                        do {
                            disable(reference);
                            end = exact.step();
                            require(reference.step() == end, "different yield");
                            same(exact, reference, left, right);
                            require(turn.yielded() == check.yielded(), "unequal handoff");
                        } while (!end && !turn.yielded());
                    }
                    if (!end) resumptions++;
                }
                require((exact.counts() != null) == possible && exact.infeasible() != possible, "finite oracle");
                require(Arrays.equals(exact.counts(), reference.counts()), "different witness");
                require(Objects.equals(exact.certificate(), reference.certificate()), "different proof");
                require(CountProof.verify(exact.certificate(), 2000000) == CountProof.Verdict.VERIFIED, "proof replay");
                if (exact.counts() != null) require(valid(rows, exact.counts()), "original rows");
            }
            require(left.reservedBytes() == 0 && right.reservedBytes() == 0, "trajectory reservation");
            models++;
        }
    }

    private static void prepare(CountLcg search, int rows, boolean disable) throws Exception {
        for (int i = 0; i < rows; i++) {
            Object activity = ACTIVITY.invoke(search, i);
            Field flag = field(activity.getClass(), "finiteLong");
            if (!disable) { if (flag.getBoolean(activity)) fast++; else slow++; }
            else flag.setBoolean(activity, false);
        }
    }

    private static void disable(CountLcg search) throws Exception {
        for (Object activity : (Object[]) ACTIVITIES.get(search))
            if (activity != null) field(activity.getClass(), "finiteLong").setBoolean(activity, false);
    }

    private static void same(CountLcg first, CountLcg second, PlanningBudget left, PlanningBudget right) throws Exception {
        require(Arrays.equals((BigInteger[]) LOW.get(first), (BigInteger[]) LOW.get(second)), "lower mismatch");
        require(Arrays.equals((BigInteger[]) HIGH.get(first), (BigInteger[]) HIGH.get(second)), "upper mismatch");
        require(left.nodes() == right.nodes(), "work mismatch");
        List<?> a = (List<?>) TRAIL.get(first), b = (List<?>) TRAIL.get(second);
        require(a.size() == b.size(), "trail mismatch");
        for (int i = 0; i < a.size(); i++) for (String name : List.of("literal", "linear")) {
            Field field = field(a.get(i).getClass(), name);
            require(Objects.equals(field.get(a.get(i)), field.get(b.get(i))), "reason mismatch");
        }
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 20000000, 64L << 20, () -> false, System::nanoTime); }
    private static Field field(Class<?> type, String name) {
        try { var result = type.getDeclaredField(name); result.setAccessible(true); return result; }
        catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }
    private static Method method(String name, Class<?>... parameters) {
        try { var result = CountLcg.class.getDeclaredMethod(name, parameters); result.setAccessible(true); return result; }
        catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }
    private static void require(boolean condition, String detail) { if (!condition) throw new AssertionError(detail); }
}
