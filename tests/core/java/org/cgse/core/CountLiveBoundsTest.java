// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Exact transport of root bounds. A branch decision is never a root fact. */
public final class CountLiveBoundsTest {
    private static BigInteger[] bound(int v) {
        return new BigInteger[]{valueOf(v)};
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    public static void main(String[] args) {
        var b = new PlanningBudget(0, 1_000_000, 8L << 20, () -> false, System::nanoTime);
        b.start();
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), valueOf(22)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), valueOf(-14)));
        try (var models = CountModelViews.create(rows, bound(0), bound(50), b)) {
            var original = models.original();
            require(models.changedBound(original, 0) == null, "Unchanged lower bound was published");
            require(models.publishBounds(original, bound(14), bound(22)), "Missing verified root bounds");
            for (int a = -9; a <= 9; a++) {
                if (a == 0) continue;
                for (int c = -10; c <= 40; c++) {
                    var map = new CountMapping(List.of(new CountMapping.Expression(Map.of(0, valueOf(a)), valueOf(c))));
                    var view = new CountModelViews.View("affine", List.of(), bound(-64), bound(64),
                            original.shape(), null, CountModelViews.Semantics.EQUIVALENT, map);
                    for (int side = 0; side < 2; side++) {
                        var end = models.changedBound(view, side);
                        int v = end.value().intValueExact();
                        for (int j = -64; j <= 64; j++) {
                            int x = a * j + c;
                            boolean expected = side == 0 ? x >= 14 : x <= 22;
                            require(expected == (end.minimum() ? j >= v : j <= v), "Incorrect signed division");
                        }
                    }
                }
            }
            try (var receiver = new CountLcg(rows, bound(0), bound(50), b, 4096)) {
                var endpoint = models.changedBound(original, 1);
                b.proofJournal(new CountProof.Journal(1L << 20));
                require(!receiver.learnBound(endpoint, new CountFactCursor()), "Proof session imported an unlogged fact");
                try (var proof = new CountLcg(rows, bound(0), bound(50), b, 4096, true)) {
                    b.proofJournal(null);
                    require(!proof.acceptsLiveBounds() && !proof.learnBound(endpoint, new CountFactCursor()),
                            "Detaching journal let in unrecorded facts");
                }
                var cursor = new CountFactCursor();
                cursor.bind(models, original, receiver, false);
                require(receiver.learnBound(endpoint, cursor), "Retained receiver missed a strictly better bound");
                require(!receiver.learnBound(endpoint, cursor), "Repeated bound created a second import");
                while (!receiver.step()) {}
                var counts = receiver.counts();
                require(counts != null && counts[0].intValueExact() >= 14 && counts[0].intValueExact() <= 22,
                        "Root handoff displaced all valid counts");
            } finally {
                b.proofJournal(null);
            }
        }
        require(b.reservedBytes() == 0, "Retained bounds leaked memory");
    }
}
