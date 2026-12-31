// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Contrast material-wise joins with an independent big-integer debit/credit fold. */
public final class CountMacroLinkTest {
    private static void check(boolean test, Object message) {
        if (!test) throw new AssertionError(message);
    }

    private static GraphRecipe<String> row(String name, Map<String, Long> left, Map<String, Long> right) {
        return new GraphRecipe<>(name, name, left.entrySet().stream()
                .map(x -> new GraphRecipe.Slot<>(x.getKey(), x.getValue())).toList(), right);
    }

    private static long quantity(Random r) {
        return switch (r.nextInt(8)) {
            case 0 -> Long.MAX_VALUE;
            case 1 -> Long.MAX_VALUE - r.nextInt(30);
            default -> 1 + r.nextInt(16);
        };
    }

    private static BigInteger amount(Map<String, Long> items, String key) {
        return BigInteger.valueOf(items.getOrDefault(key, 0L));
    }

    private static boolean checkPair(GraphRecipe<String> a, GraphRecipe<String> b) {
        var budget = new PlanningBudget(0, 1000000, () -> false);
        var link = new CountMacroLink<>(a, b, "bridge", "combined");
        var made = amount(a.outputs(), "bridge");
        var used = amount(b.inputs(), "bridge");
        var gcd = made.gcd(used);
        var copies = List.of(used.divide(gcd), made.divide(gcd));
        check(copies.equals(List.of(BigInteger.valueOf(link.starts), BigInteger.valueOf(link.finishes))), copies);

        var keys = new LinkedHashSet<String>();
        for (var operation : List.of(a, b)) {
            keys.addAll(operation.inputs().keySet());
            keys.addAll(operation.outputs().keySet());
        }
        var needs = new LinkedHashMap<String, Long>();
        var returns = new LinkedHashMap<String, Long>();
        boolean fits = true;
        for (var key : keys) {
            BigInteger net = BigInteger.ZERO, low = BigInteger.ZERO;
            for (int i = 0; i < 2; i++) {
                var recipe = i == 0 ? a : b;
                var in = amount(recipe.inputs(), key);
                var delta = amount(recipe.outputs(), key).subtract(in);
                var first = net.subtract(in);
                var last = first.add(delta.multiply(copies.get(i).subtract(BigInteger.ONE)));
                low = low.min(first).min(last);
                net = net.add(delta.multiply(copies.get(i)));
            }
            var input = low.negate();
            var output = net.subtract(low);
            if (input.bitLength() > 63 || output.bitLength() > 63) { fits = false; break; }
            if (input.signum() > 0) needs.put(key, input.longValueExact());
            if (output.signum() > 0) returns.put(key, output.longValueExact());
        }
        while (!link.step(budget)) {}
        long finished = budget.serviceTicks();
        check(link.step(budget) && finished == budget.serviceTicks(), "Repeated completed join");
        if (!fits || returns.isEmpty()) {
            check(link.product() == null, "Non-representable join");
            return false;
        }
        var result = link.product();
        var expected = row("combined", needs, returns);
        check(expected.equals(result) && expected.hasInputReturns() == result.hasInputReturns() &&
                expected.productiveReturn() == result.productiveReturn() &&
                new ArrayList<>(result.outputs().keySet()).equals(new ArrayList<>(returns.keySet())), needs);
        return true;
    }

    private static void wide() {
        var inputs = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 4096; i++) inputs.put("key" + i, (long) i + 1);
        var source = row("a", inputs, Map.of("bridge", 1L));
        var consumer = row("b", Map.of("bridge", 1L), Map.of("product", 1L));
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1000000, stop::get);
        for (boolean cancel : List.of(false, true)) {
            var link = new CountMacroLink<>(source, consumer, "bridge", "call");
            int visits = 0;
            try {
                while (true) {
                    long start = budget.serviceTicks();
                    boolean done = CountFrontierChecks.visit(budget, 1, () -> link.step(budget));
                    check(budget.serviceTicks() - start < 2 * PlanningBudget.WORK_SCALE, "Unbounded column visit");
                    if (done) break;
                    check(link.product() == null, "Partial binding escaped");
                    if (cancel) stop.set(true);
                    check(++visits < 2 * inputs.size(), "Restarted join");
                }
                check(!cancel && visits >= inputs.size() && link.product().inputs().equals(inputs), visits);
            } catch (CancellationException exit) {
                check(cancel && link.product() == null, "Unexpected partial product");
            }
        }
    }

    public static void main(String[] args) {
        var random = new Random(98983);
        int accepted = 0;
        for (int trial = 0; trial < 2048; trial++) {
            var a = new LinkedHashMap<String, Long>();
            var b = new LinkedHashMap<String, Long>();
            var c = new LinkedHashMap<String, Long>();
            var d = new LinkedHashMap<String, Long>();
            b.put("bridge", quantity(random));
            c.put("bridge", quantity(random));
            d.put("finish", quantity(random));
            for (int i = 0, n = random.nextInt(12); i < n; i++)
                for (var side : List.of(a, b, c, d)) if (random.nextBoolean()) side.put("m" + i, quantity(random));
            if (checkPair(row("first", a, b), row("last", c, d))) accepted++;
        }
        // A temporary inventory above long is legal when both endpoints fit.
        check(checkPair(row("s", Map.of(), Map.of("bridge", Long.MAX_VALUE, "pulse", Long.MAX_VALUE)),
                row("e", Map.of("bridge", Long.MAX_VALUE - 1, "pulse", Long.MAX_VALUE - 1), Map.of("end", 1L))),
                "Rejected wide pulse with representable endpoints");
        check(accepted > 0 && accepted < 2048, accepted);
        wide();
        System.out.println("Macro joins: " + accepted + " exact, " + (2048 - accepted) + " declined, wide pulse and cancellation");
    }
}
