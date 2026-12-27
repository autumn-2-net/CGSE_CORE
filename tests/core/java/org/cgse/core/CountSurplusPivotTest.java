// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Random;

import static java.math.BigInteger.*;

/** Local count proposals. An abandoned face does not prove infeasibility. */
public final class CountSurplusPivotTest {
    private static final PlanningBudget budget =
            new PlanningBudget(0, 2000000, 8L << 20, () -> false, System::nanoTime);

    private static void unit(CountBalance b, int column, BigInteger a, BigInteger rhs, boolean excess) {
        if (!b.begin(false, rhs, excess) || !b.add(column, a)) throw new AssertionError("reservation");
        b.end();
    }

    private static BigInteger[] finish(CountBalance b) {
        for (int i = 0; i < 8192; i++) if (b.step(1)) return b.point();
        throw new AssertionError("revisited an unchanged row");
    }

    private static void bounds() {
        for (boolean retry : new boolean[]{false, true}) {
            try (var b = new CountBalance(1, budget)) {
                if (retry) b.preferFloors(false);
                unit(b, 0, ONE.negate(), valueOf(-6), true);
                unit(b, 0, ONE, valueOf(4), true);
                var point = finish(b);
                if (point == null || !valueOf(retry ? 4 : 6).equals(point[0]))
                    throw new AssertionError("stock face order");
            }
        }
    }

    private static void repair() {
        // y <= 6, y >= 4, z >= y, y + z >= 12. Picking y = 4 and
        // z = 4 leaves a positive residual. Original order carries 6.
        for (boolean demands : new boolean[]{true, false}) {
            try (var b = new CountBalance(2, budget)) {
                if (demands) b.preferFloors(false);
                unit(b, 0, ONE.negate(), valueOf(-6), true);
                unit(b, 0, ONE, valueOf(4), true);
                if (!b.begin(false, ZERO, true) || !b.add(0, ONE.negate()) || !b.add(1, ONE))
                    throw new AssertionError("flow row");
                b.end();
                if (!b.begin(false, valueOf(12), true) || !b.add(0, ONE) || !b.add(1, ONE))
                    throw new AssertionError("demand row");
                b.end();
                var point = finish(b);
                if (b.demandConflict() != demands) throw new AssertionError("demand feedback");
                if (demands ? point != null : !Arrays.equals(point, new BigInteger[]{valueOf(6), valueOf(6)}))
                    throw new AssertionError("sparse repair");
            }
        }
    }

    private static void fractional() {
        // Manufacture the amounts first. Non-divisibility contradicts an
        // equality, yet the original amounts pay the one-sided demands.
        var r = new Random(837194);
        for (int n = 1; n <= 32; n++) {
            var amounts = new BigInteger[n];
            var lots = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                amounts[i] = new BigInteger(6 * n, r).add(ONE);
                lots[i] = valueOf(2 + r.nextInt(83));
            }
            for (int variant = 0; variant < 3; variant++) {
                try (var b = new CountBalance(n, budget)) {
                    for (int i = 0; i < n; i++)
                        unit(b, i, lots[i], amounts[i].multiply(lots[i]).subtract(ONE), variant != 1);
                    for (int i = n - 1; i >= 0; i--)
                        unit(b, i, ONE, i == 0 && variant == 2 ? amounts[i].subtract(ONE) : amounts[i], false);
                    var point = finish(b);
                    if (variant == 0) {
                        if (!Arrays.equals(amounts, point)) throw new AssertionError("lost surplus");
                    } else if (point != null) throw new AssertionError("dropped a binding row");
                }
            }
        }
    }

    private static void debit() {
        // Pay 2 now. The two remaining debits must jointly consume 19.
        try (var b = new CountBalance(3, budget)) {
            if (!b.begin(true, ZERO, true, valueOf(21)) || !b.add(0, valueOf(-3)) ||
                    !b.add(1, valueOf(-13)) || !b.add(2, ONE.negate())) throw new AssertionError("reservation");
            b.end();
            unit(b, 2, ONE, TWO, false);
            var point = finish(b);
            if (!b.usedReserve() || point == null ||
                    !TWO.equals(point[0]) || !ONE.equals(point[1]) || !TWO.equals(point[2]))
                throw new AssertionError("prepaid split");
        }
    }

    private static void widening() {
        // 2x >= y, y >= x. Both boundaries tight would force x = y = 0.
        // An equal pair pays the demand while retaining a positive surplus.
        var r = new Random(411777);
        for (int n = 1; n <= 32; n++) {
            var amount = new BigInteger(n * 8, r).add(ONE);
            var factor = new BigInteger(n * 4, r).add(TWO);
            for (boolean strict : new boolean[]{false, true}) {
                try (var b = new CountBalance(2, budget)) {
                    b.preferFloors(true);
                    if (!b.begin(false, ZERO, !strict) || !b.add(0, factor) || !b.add(1, ONE.negate()))
                        throw new AssertionError("production");
                    b.end();
                    if (!b.begin(false, ZERO, !strict) || !b.add(0, ONE.negate()) || !b.add(1, ONE))
                        throw new AssertionError("return");
                    b.end();
                    if (!b.begin(false, amount.shiftLeft(1)) || !b.add(0, ONE) || !b.add(1, ONE))
                        throw new AssertionError("demand");
                    b.end();
                    var point = finish(b);
                    if (strict ? point != null : !Arrays.equals(point, new BigInteger[]{amount, amount}))
                        throw new AssertionError("homogeneous bounds");
                }
            }
        }
    }

    private static void stockSignal() {
        // A and B share four units of raw stock. Only one unit per
        // consumer can be used. Neither optional stock nor a failed
        // equality proposal is an infeasibility proof.
        for (boolean raw : new boolean[]{false, true}) {
            try (var b = new CountBalance(4, budget)) {
                for (int i = 0; i < 2; i++) {
                    if (!b.begin(false, ONE) || !b.add(i, ONE) || !b.add(i + 2, ONE))
                        throw new AssertionError("token");
                    b.end();
                }
                if (!b.begin(raw, valueOf(-4)) || !b.add(0, ONE.negate()) || !b.add(1, ONE.negate()))
                    throw new AssertionError("split");
                b.end();
                if (finish(b) != null || b.unspentStock() != raw)
                    throw new AssertionError("unspent");
            }
        }
    }

    // x + 3y = 6 is the preferred raw split. The request for x
    // could be covered entirely by stock. Retaining a full buffer
    // would force x = 9 (overdraw) or x = 5 (fractional y).
    private static void prepaid() {
        for (int bits : new int[]{0, 63, 191}) {
            var scale = ONE.shiftLeft(bits);
            for (int n : new int[]{9, 5, 3}) {
                for (int x = 0; x < 2; x++) {
                    int y = 1 - x;
                    try (var b = new CountBalance(2, budget)) {
                        var target = scale.multiply(valueOf(n));
                        if (!b.begin(true, target, true, target) || !b.add(x, scale))
                            throw new AssertionError("opening");
                        b.end();
                        if (!b.begin(true, TWO, true, ONE) || !b.add(y, ONE))
                            throw new AssertionError("second");
                        b.end();
                        if (!b.begin(true, scale.multiply(valueOf(-6))) ||
                                !b.add(0, scale.multiply(valueOf(x == 0 ? -1 : -3))) ||
                                !b.add(1, scale.multiply(valueOf(x == 1 ? -1 : -3))))
                            throw new AssertionError("raw");
                        b.end();
                        var p = finish(b);
                        if (p == null || !p[x].equals(n == 3 ? valueOf(3) : ZERO) ||
                                !p[y].equals(n == 3 ? ONE : TWO))
                            throw new AssertionError("prepaid " + n + " " + x + " " + Arrays.toString(p));
                    }
                }
            }
        }
    }

    private static void fullyAllocatedRaw() {
        try (var b = new CountBalance(2, budget)) {
            if (!b.begin(true, TWO, true, TWO) || !b.add(0, ONE))
                throw new AssertionError("buffer");
            b.end();
            if (!b.begin(true, ZERO) || !b.add(0, ONE.negate()) || !b.add(1, ONE.negate()))
                throw new AssertionError("raw already committed");
            b.end();
            if (!Arrays.equals(finish(b), new BigInteger[]{ZERO, ZERO}))
                throw new AssertionError("spent the same raw stock twice");
        }
    }

    public static void main(String[] args) {
        bounds();
        repair();
        fractional();
        debit();
        stockSignal();
        prepaid();
        fullyAllocatedRaw();
        widening();
        if (budget.reservedBytes() != 0) throw new AssertionError("retained balance");
    }
}
