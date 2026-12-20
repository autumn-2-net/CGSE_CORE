// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Independent unit replay of the saved witness after each partial physical dispatch. */
public final class JitMaterialFrontierTest {
    public static void main(String[] args) {
        directed();
        long first = args.length == 0 ? 20261215L : Long.parseLong(args[0]);
        int count = args.length < 2 ? 48 : Integer.parseInt(args[1]);
        int pushes = 0, partial = 0;
        for (int i = 0; i < count; i++) {
            long seed = first + i;
            try {
                var h = random(seed);
                h.run();
                pushes += h.order.size();
                partial += h.partial;
            } catch (AssertionError | RuntimeException failure) {
                throw new AssertionError("Replay JitMaterialFrontierTest " + seed + " 1", failure);
            }
        }
        check(count > 0 && (count < 8 || partial > 0), "missing variable grants");
        System.out.printf("JitMaterialFrontierTest PASS seed=%d cases=%d pushes=%d partial=%d%n",
                first, count, pushes, partial);
    }

    private static void directed() {
        // An early drain would spend the only token that can start this cycle.
        // The independent supplier of the other input is in the same component.
        var cycle = Map.of(
                "start", recipe("start", "token", Map.of("part", 1L)),
                "feed", recipe("feed", "raw", Map.of("aux", 1L)),
                "loop", new GraphRecipe<>("loop", "loop", List.of(new GraphRecipe.Slot<>("part", 1),
                        new GraphRecipe.Slot<>("aux", 1)), Map.of("token", 1L, "out", 1L)),
                "drain", recipe("drain", "token", Map.of("out", 1L)));
        var h = new Host(cycle, sequence("start", "feed", "loop", "drain"), Map.of("token", 1L, "raw", 1L), "start", 0);
        h.run();
        check(h.first == 0 && h.overlap && h.order.equals(List.of("feed", "start", "loop", "drain")),
                "lost parallelism " + h.order);

        // Keep the last available output slot for the writer that enables the consumer.
        var writers = Map.of(
                "a", recipe("a", "x", Map.of("bin", 1L, "seal", 1L)),
                "b", recipe("b", "y", Map.of("bin", 1L)),
                "open", new GraphRecipe<>("open", "open", List.of(new GraphRecipe.Slot<>("seal", 1),
                        new GraphRecipe.Slot<>("bin", 1)), Map.of("out", 1L)));
        h = new Host(writers, sequence("a", "open", "b"), Map.of("x", 1L, "y", 1L, "bin", Long.MAX_VALUE - 1), "a", 0);
        h.run();
        check(h.order.equals(List.of("a", "open", "b")), "output headroom " + h.order);

        // Releasing space must also wake writers waiting on one another,
        // even when the consumer returns a different key. Exercise both
        // the small and tree-backed queues without a reload before the wake.
        releasedHeadroom(1);
        releasedHeadroom(9);

        // Two different debits of a circulating input. With five units,
        // the blocked first machine need not keep the second one idle.
        var split = Map.of(
                "first", new GraphRecipe<>("first", "first", List.of(new GraphRecipe.Slot<>("x", 2)),
                        Map.of("a", 1L, "x", 1L)),
                "later", new GraphRecipe<>("later", "later", List.of(new GraphRecipe.Slot<>("x", 3)),
                        Map.of("b", 1L)),
                "join", new GraphRecipe<>("join", "join",
                        List.of(new GraphRecipe.Slot<>("a", 1), new GraphRecipe.Slot<>("b", 1)),
                        Map.of("x", 4L, "out", 1L)));
        var turns = new PlanStep.Repeat(sequence("first", "later", "join"), 7);
        h = new Host(split, turns, Map.of("x", 5L), "first", 0);
        h.run();
        check(h.first == 0 && h.order.get(0).equals("later"), "funded sibling stalled " + h.order);

        // With four, "later" is affordable in isolation but would remove
        // the sole way to get the fifth unit. Check every residual after a
        // partial grant and across a reload with the first output in flight.
        h = new Host(split, turns, Map.of("x", 4L), "first", 0);
        h.run();
        check(h.first >= 4 && h.order.get(0).equals("first"), "spent an unpaid prefix " + h.order);

        var read = new GraphRecipe<>("read", "read", List.of(new GraphRecipe.Slot<>("raw", 1, 0),
                new GraphRecipe.Slot<>("tool", 1, 1, true, true)), Map.of("tool", 1L, "out", 1L));
        var mixed = Map.of("read", read, "consume", recipe("consume", "tool", Map.of("out", 1L)));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("read", 5), new PlanStep.Batch("consume", 1)));
        h = new Host(mixed, word, Map.of("raw", 5L, "tool", 1L), "read", 0);
        h.run();
        check(h.partial > 0 && h.order.get(h.order.size() - 1).equals("consume"), "read token was spent early");
    }

    private static void releasedHeadroom(int peers) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var stock = new LinkedHashMap<>(Map.of("token", 1L, "bin", Long.MAX_VALUE - 9));
        var steps = new ArrayList<PlanStep>();
        recipes.put("first", recipe("first", "token", Map.of("part", 1L, "bin", 9L)));
        recipes.put("drain", new GraphRecipe<>("drain", "drain",
                List.of(new GraphRecipe.Slot<>("bin", 2L * peers)), Map.of("out", 1L)));
        steps.add(new PlanStep.Batch("first", 1));
        steps.add(new PlanStep.Batch("drain", 1));
        stock.put("part", (long) peers);
        for (int i = 0; i < peers; i++) {
            String id = "peer" + i;
            recipes.put(id, recipe(id, "part", Map.of("bin", 2L, "token", 1L)));
            steps.add(new PlanStep.Batch(id, 1));
        }
        var host = new Host(recipes, new PlanStep.Sequence(steps), stock, "first", 0);
        host.run(2);
        check(host.order.get(0).equals("drain") && host.order.get(1).startsWith("peer"),
                "freed output space did not unblock competing writers " + host.order);

        var refused = new Host(recipes, new PlanStep.Sequence(steps), stock, "first", 0);
        refused.rejectOnce = "drain";
        refused.run(2);
        check(refused.rejectOnce == null && !refused.order.get(0).startsWith("peer"),
                "a rejected debit freed output space " + refused.order);
    }

    private static GraphRecipe<String> recipe(String id, String input, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), outputs);
    }

    private static PlanStep sequence(String... names) {
        var parts = new ArrayList<PlanStep>();
        for (var name : names) parts.add(new PlanStep.Batch(name, 1));
        return new PlanStep.Sequence(parts);
    }

    private static Host random(long seed) {
        var random = new Random(seed);
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var parts = new ArrayList<PlanStep>();
        boolean full = (seed & 1) == 0;
        // Two overlapping feedback loops, then extra edges of arbitrary stoichiometry.
        int size = 5 + random.nextInt(4);
        for (int i = 0; i < size; i++) {
            String id = "r" + i;
            int from = i < 4 ? (i % 2 == 0 ? 0 : i / 2 + 1) : random.nextInt(3);
            int to = i < 4 ? (i % 2 == 0 ? i / 2 + 1 : 0) : random.nextInt(3);
            var inputs = new ArrayList<GraphRecipe.Slot<String>>();
            inputs.add(new GraphRecipe.Slot<>("k" + from, 1 + random.nextInt(3), 0));
            var outputs = new LinkedHashMap<String, Long>();
            outputs.put("k" + to, 1L + random.nextInt(3));
            outputs.put("out", 1L);
            if (full && i < 4) {
                if (i % 2 == 0) outputs.put("tank", 1L);
                else inputs.add(new GraphRecipe.Slot<>("tank", 1, 1));
            }
            if (i >= 4) {
                String tool = "k" + (from + 1) % 3;
                boolean read = random.nextBoolean();
                inputs.add(new GraphRecipe.Slot<>(tool, 1, 1, read, read));
                if (read) outputs.merge(tool, 1L, Long::sum);
            }
            recipes.put(id, new GraphRecipe<>(id, id, inputs, outputs));
            parts.add(new PlanStep.Batch(id, 1 + random.nextInt(3)));
        }
        Collections.shuffle(parts, random);
        var shared = new PlanStep.Sequence(parts);
        Collections.shuffle(parts, random);
        var middle = new PlanStep.Repeat(new PlanStep.Sequence(parts), 1 + random.nextInt(3));
        var word = new PlanStep.Sequence(List.of(shared, middle, shared));
        PlanStep witness = random.nextBoolean() ? word : new PlanStep.Repeat(word, 2);
        // Add exactly the shortfalls encountered in the concrete serial order.
        var initial = new LinkedHashMap<String, Long>();
        var stock = new LinkedHashMap<String, Long>();
        long level = 0, peak = 0;
        for (var id : units(witness)) {
            var recipe = recipes.get(id);
            for (var slot : recipe.slots()) {
                if (slot.key().equals("tank")) level -= slot.amount();
                long missing = slot.amount() - stock.getOrDefault(slot.key(), 0L);
                if (missing > 0) {
                    initial.merge(slot.key(), missing, Long::sum);
                    stock.merge(slot.key(), missing, Long::sum);
                }
                debit(stock, slot.key(), slot.amount());
            }
            credit(stock, recipe.outputs());
            level += recipe.outputs().getOrDefault("tank", 0L);
            peak = Math.max(peak, level);
        }
        // In half of the cases the witness reaches the exact storage ceiling.
        if (full) initial.put("tank", Long.MAX_VALUE - peak);
        return new Host(recipes, witness, initial, null, seed);
    }

    private static List<String> units(PlanStep step) {
        var ids = new ArrayList<String>();
        if (step instanceof PlanStep.Batch batch) {
            for (int i = 0; i < batch.runs(); i++) ids.add(batch.recipe());
        } else if (step instanceof PlanStep.Repeat repeat) {
            var body = units(repeat.body());
            for (int i = 0; i < repeat.times(); i++) ids.addAll(body);
        } else for (var child : ((PlanStep.Sequence) step).children()) ids.addAll(units(child));
        return ids;
    }

    private static void debit(Map<String, Long> stock, String key, long amount) {
        long left = stock.getOrDefault(key, 0L) - amount;
        if (left < 0) throw new AssertionError("missing " + key + " x" + amount + " in " + stock);
        if (left == 0) stock.remove(key);
        else stock.put(key, left);
    }

    private static void credit(Map<String, Long> stock, Map<String, Long> amounts) {
        amounts.forEach((key, amount) -> stock.merge(key, amount, Math::addExact));
    }

    private record Flight(int due, Map<String, Long> products) {}

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        final Map<String, GraphRecipe<String>> recipes;
        final Map<String, Long> stock, end, bill = new LinkedHashMap<>(), paid = new LinkedHashMap<>(),
                settled = new LinkedHashMap<>();
        final List<Flight> flights = new ArrayList<>();
        final List<String> order = new ArrayList<>();
        final String blocked;
        String rejectOnce;
        final Random random;
        GraphJobRuntime<String> job;
        int now, first = -1, partial;
        boolean overlap;
        long grant, delivered;

        Host(Map<String, GraphRecipe<String>> recipes, PlanStep witness, Map<String, Long> initial,
             String blocked, long seed) {
            this.recipes = recipes;
            this.blocked = blocked;
            random = new Random(seed);
            stock = new LinkedHashMap<>(initial);
            end = new LinkedHashMap<>(stock);
            replay(witness, end, bill);
            var plan = new GraphPlan<>("out", end.get("out"), false, witness, recipes, initial,
                    Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            job = new GraphJobRuntime<>(plan, initial, Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
            check(job.jitPeriodMetrics().reason().equals("MATERIAL_FLOW"), "wrong scheduler " + job.jitPeriodMetrics());
        }

        void replay(PlanStep steps, Map<String, Long> forecast, Map<String, Long> counts) {
            for (var id : units(steps)) {
                var recipe = recipes.get(id);
                for (var slot : recipe.slots()) debit(forecast, slot.key(), slot.amount());
                credit(forecast, recipe.outputs());
                counts.merge(id, 1L, Long::sum);
            }
        }

        GraphJobRuntime.Snapshot<String> audit() {
            var saved = job.snapshot();
            var expected = new LinkedHashMap<String, Long>();
            for (var flight : flights) credit(expected, flight.products);
            check(saved.owned().equals(stock) && saved.expected().equals(expected), "physical ledger");
            check(job.committedRuns().equals(paid), "paid ledger");
            var forecast = new LinkedHashMap<>(stock);
            credit(forecast, expected);
            check(forecast.equals(job.forecastInventory()), "forecast");
            var counts = new LinkedHashMap<>(paid);
            replay(saved.pendingSteps(), forecast, counts);
            check(counts.equals(bill) && forecast.equals(end), "residual bill or balance");
            return saved;
        }

        void run() {
            run(blocked == null ? 1 + random.nextInt(recipes.size()) : 1);
        }

        void run(int restoreAfter) {
            audit();
            boolean restored = false;
            for (; now < 2000 && !job.finished(); now++) {
                flights.removeIf(flight -> {
                    if (flight.due != now) return false;
                    flight.products.forEach((key, n) -> check(job.accept(key, n, false) == n, "receipt"));
                    credit(stock, flight.products);
                    return true;
                });
                // One dispatch per tick makes every accepted prefix observable.
                int before = order.size();
                int sent = job.tick(this, now, 1, () -> 0L);
                check(sent == order.size() - before && sent <= 1, "budget");
                if (sent == 0) continue;
                var saved = audit();
                if (!restored && order.size() == restoreAfter) {
                    check(!flights.isEmpty(), "empty restore");
                    job = new GraphJobRuntime<>(saved);
                    audit();
                    restored = true;
                }
            }
            check(restored && job.state() == GraphJobRuntime.State.COMPLETED, "stalled " + job.reason() + " " + paid);
            check(paid.equals(bill) && flights.isEmpty() && stock.isEmpty() && delivered == job.plan().amount() &&
                    settled.equals(end), "settlement");
        }

        public long capacity(GraphRecipe<String> recipe, long requested) {
            grant = 0;
            if (blocked == null ? random.nextInt(8) == 0 : now < 4 && blocked.equals(recipe.id())) return 0;
            grant = Math.min(requested, 1 + random.nextInt(3));
            if (grant < requested) partial++;
            return grant;
        }

        public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
            check(runs > 0 && runs <= grant, "grant");
            if (recipe.id().equals(rejectOnce)) {
                rejectOnce = null;
                return GraphJobRuntime.Outcome.REJECTED;
            }
            var payment = new LinkedHashMap<String, Long>();
            var products = new LinkedHashMap<>(recipe.outputs());
            for (var slot : recipe.slots()) {
                if (slot.reusable()) {
                    check(stock.getOrDefault(slot.key(), 0L) >= slot.amount(), "missing read token");
                    debit(products, slot.key(), slot.amount());
                } else payment.merge(slot.key(), slot.amount() * runs, Long::sum);
            }
            check(payment.equals(inputs), "payment");
            payment.forEach((key, n) -> debit(stock, key, n));
            products.replaceAll((key, n) -> n * runs);
            overlap |= !flights.isEmpty();
            int delay = recipe.id().equals("feed") ? 9 : 1 + random.nextInt(4);
            flights.add(new Flight(now + delay, products));
            paid.merge(recipe.id(), runs, Long::sum);
            order.add(recipe.id());
            if (first < 0) first = now;
            return GraphJobRuntime.Outcome.ACCEPTED;
        }

        public long deliver(String key, long amount) {
            check(key.equals("out"), "target");
            delivered += amount;
            return refund(key, amount);
        }

        public long refund(String key, long amount) {
            debit(stock, key, amount);
            settled.merge(key, amount, Math::addExact);
            return amount;
        }
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
