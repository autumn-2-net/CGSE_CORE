// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** The last sector can take stock from either neighbor. Neither neighbor
 * can use its surplus. A global sum therefore misses both shortages. */
public final class CountSupplyTransportTest {
    private static final long MEMORY = 128L << 20;
    private static int orders, checks;

    public static void main(String[] args) {
        for (int width : new int[]{4, 41}) {
            for (boolean convert : new boolean[]{false, true}) {
                for (long quantity : new long[]{621, 1_404_571_301_911L, Long.MAX_VALUE / 512, Long.MAX_VALUE}) {
                    var sample = new Sample(width, convert, quantity);
                    for (int permutation = 0; permutation < 3; permutation++) {
                        var compiler = new GraphCompiler<>(sample.recipes);
                        for (int missing = 0; missing < 3; missing++) sample.solve(compiler, missing);
                        Collections.shuffle(sample.recipes, sample.random);
                    }
                }
            }
        }
        new Sample(28, true, 42_500_000L).interruptions();
        System.out.println("CountSupplyTransportTest orders=" + orders + " checks=" + checks);
    }

    private static final class Sample {
        final Random random = new Random(872351);
        final int width;
        final long quantity;
        final List<GraphRecipe<String>> recipes = new ArrayList<>();
        final BigInteger[] counts;
        final int price;

        Sample(int width, boolean convert, long quantity) {
            this.width = width;
            this.quantity = quantity;
            price = convert ? 3 : 5;
            counts = new BigInteger[3 * width];
            Arrays.fill(counts, ZERO);
            var parts = new ArrayList<GraphRecipe.Slot<String>>();
            for (int i = 0; i < counts.length; i++) {
                if (convert) recipes.add(single("feed" + i, "T" + i, price, "U" + i, 11));
                int sector = i / width;
                int base = sector * width;
                int units = 1 + i % 5;
                var sources = new LinkedHashSet<Integer>();
                sources.add(i);
                sources.add(base + (i + 1) % width);
                if (convert) for (int j = 0; j < 3; j++) sources.add(base + random.nextInt(width));
                long left = quantity;
                int n = sources.size();
                for (int v : sources) {
                    long take = --n == 0 ? left : random.nextLong(left);
                    counts[v] = counts[v].add(valueOf(take));
                    left -= take;
                }
                if (sector == 2 && (convert || i % width < 2)) sources.add(random.nextInt(2 * width));
                for (int v : sources) {
                    recipes.add(single("make" + i + "_" + v, (convert ? "U" : "T") + v,
                            convert ? 11 : price, "M" + i, units));
                }
                parts.add(new GraphRecipe.Slot<>("M" + i, units));
            }
            recipes.add(new GraphRecipe<>("finish", "finish", parts, Map.of("G", 1L)));
        }

        Map<String, Long> stock(int missing) {
            Map<String, BigInteger> values = new LinkedHashMap<>();
            var lot = valueOf(price);
            for (int i = 0; i < counts.length; i++)
                values.put("T" + i, counts[i].multiply(lot).add(lot.subtract(ONE)));
            // Restore one unit to the chosen terminal and the hidden
            // assignment above can execute. Conversely each affected
            // sector lacks one whole usable lot, so at least one of
            // its own raw units must be bought, irrespective of routing.
            for (int sector = 0; sector < missing; sector++) {
                int best = sector * width;
                for (int j = best + 1; j < (sector + 1) * width; j++)
                    if (counts[j].compareTo(counts[best]) > 0) best = j;
                values.merge("T" + best, lot.negate(), BigInteger::add);
            }
            values.merge("T" + (2 * width), lot.multiply(valueOf(missing + 1L)), BigInteger::add);
            return PlanningInventory.exactSnapshot(values);
        }

        void solve(GraphCompiler<String> compiler, int missing) {
            var budget = budget(new AtomicBoolean(), MEMORY);
            var stock = stock(missing);
            var plan = new GraphPlanner<>(compiler).plan("G", quantity, stock, false, true, budget);
            check(budget.reservedBytes() == 0, "Workspace retained");
            check(missing == 0 ? plan.status().executable() : plan.status().plan() == PlanningStatus.Plan.REFILL,
                    "Lost physical solution " + width + "/" + price + "/" + quantity + "/" + missing +
                            " " + plan.status() + " " + budget.diagnostics());
            boolean[] charged = new boolean[3];
            for (var e : plan.missingExact().entrySet()) {
                check(e.getKey().startsWith("T") && e.getValue().equals(ONE), "Overbought " + plan.missingExact());
                charged[Integer.parseInt(e.getKey().substring(1)) / width] = true;
            }
            check(plan.missingExact().size() == missing, "Split purchase " + plan.missingExact());
            for (int i = 0; i < 3; i++) check(charged[i] == (i < missing), "Charged the wrong region");
            var required = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "G", quantity, plan.seeds());
            var invoice = new HashMap<String, BigInteger>();
            required.forEach((key, amount) -> {
                var gap = amount.subtract(PlanningInventory.exactAmount(stock, key));
                if (gap.signum() > 0) invoice.put(key, gap);
            });
            check(invoice.equals(plan.missingExact()), "Incorrect physical invoice");
            var paid = plan.fundedForVerification();
            PlanVerifier.verify(paid);
            if (quantity == Long.MAX_VALUE) {
                // At least price * quantity per product, spread over as
                // many terminal keys as products. At least one reservation
                // cannot fit AE's long inventory even with perfect routing.
                check(required.values().stream().anyMatch(n -> n.bitLength() > 63), "Truncated exact reservation");
                try {
                    PlanVerifier.verifyRuntimeInventory(paid);
                    throw new AssertionError("AE accepted an unrepresentable reservation");
                } catch (ArithmeticException expected) {
                    check(paid.initialExact().equals(required), "Wrong wide terminal bill");
                }
            } else {
                PlanVerifier.verifyRuntimeInventory(paid);
            }
            orders++;
        }

        void interruptions() {
            var stock = stock(2);
            for (long memory : new long[]{2048, 530_000, MEMORY}) {
                boolean done = false;
                for (int slice = 1; !done && slice <= 1_000_000; slice *= 2) {
                    var stop = new AtomicBoolean();
                    var budget = budget(stop, memory);
                    var compiler = new GraphCompiler<>(recipes);
                    try (var search = new CountSupplySearch<>(compiler, "G", quantity, stock,
                            Set.of(), false, budget, System.nanoTime())) {
                        for (int i = 0; i < slice && !done; i++) done = search.step();
                        if (!done) {
                            stop.set(true);
                            try {
                                while (!search.step()) {}
                                throw new AssertionError("Lost cancellation at slice " + slice + " memory=" + memory);
                            } catch (CancellationException expected) {
                                check(search.result() == null, "Premature publication");
                            }
                        } else {
                            if (memory == MEMORY) check(search.tightTransfer(), "Expected a joint lower bound");
                            if (search.result() != null) budget.release(search.takeCharge());
                        }
                    }
                    check(budget.reservedBytes() == 0, "Leak at slice " + slice);
                }
                check(done, "Did not complete within the test sweep memory=" + memory);
            }
        }
    }

    private static GraphRecipe<String> single(String id, String in, int take, String out, int give) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, take)), Map.of(out, (long) give));
    }

    private static PlanningBudget budget(AtomicBoolean cancelled, long memory) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, memory, cancelled::get, System::nanoTime);
    }

    private static void check(boolean condition, String why) {
        if (!condition) throw new AssertionError(why);
        checks++;
    }
}
