// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.*;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;

/** Full historical graph corpus, with independent primitive-prefix witness checks. */
public final class CorpusRegression {
    private static final boolean REPORT_CLOCKS = Boolean.getBoolean("cgse.test.reportClocks");

    private static void report(String name, String status, Object result, PlanningBudget b, String extra) {
        String clocks = REPORT_CLOCKS ? "\tsearch=" + b.searchWork() + "\tcompile=" + b.compilationWork() +
                "\tpeak=" + b.peakBytes() + "\tretained=" + b.reservedBytes() : "";
        System.out.println(name + "\t" + status + "\t" + result + "\twork=" + b.nodes() + clocks + extra);
    }

    // With a shortage at the goal, a successful execution needs a first
    // payable firing and some firing with positive net goal output. Dropping
    // configuration debits and seed/force obligations only relaxes the test.
    static String negativeEvidence(String target, long amount, Map<String, Long> stock, Set<String> external,
                                   Collection<GraphRecipe<String>> primitives) {
        if (external.contains(target) || stock.getOrDefault(target, 0L) >= amount) return "pending";
        boolean starts = false, grows = false;
        for (var recipe : primitives) {
            long paid = recipe.inputs().getOrDefault(target, 0L) - recipe.configurationInputs().getOrDefault(target, 0L);
            grows |= recipe.outputs().getOrDefault(target, 0L) > paid;
            if (!starts) starts = recipe.slots().stream().allMatch(s -> s.configuration() || external.contains(s.key()) ||
                    stock.getOrDefault(s.key(), 0L) >= s.amount());
            if (starts && grows) return "pending";
        }
        return starts ? "no_target_gain" : "no_first_firing";
    }

    public static void main(String[] args) throws Exception {
        int solved = 0, unresolved = 0, failed = 0;
        int workers = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        boolean expanded = args.length > 4 && Boolean.parseBoolean(args[4]);
        if (workers < 0) throw new IllegalArgumentException("Negative worker count");
        long maximumWork = workers == 0 ? Long.parseLong(args[2]) :
                PlanningBudget.parallelWorkLimit(Long.parseLong(args[2]), workers, expanded);
        try (var input = new DataInputStream(new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))) {
            int size = input.readInt();
            for (int index = 0; index < size; index++) {
                String name = GraphFixtureRegression.string(input), target = GraphFixtureRegression.string(input);
                long amount = input.readLong();
                String expected = GraphFixtureRegression.string(input);
                Map<String, Long> stock = GraphFixtureRegression.amounts(input);
                var external = new LinkedHashSet<String>();
                for (int left = input.readInt(); left > 0; left--) external.add(GraphFixtureRegression.string(input));
                boolean preserve = input.readBoolean(), force = input.readBoolean();
                var primitives = new LinkedHashMap<String, GraphRecipe<String>>();
                for (int left = input.readInt(); left > 0; left--) {
                    String id = GraphFixtureRegression.string(input);
                    String binding = GraphFixtureRegression.string(input);
                    var slots = new ArrayList<GraphRecipe.Slot<String>>();
                    for (int remaining = input.readInt(); remaining > 0; remaining--)
                        slots.add(new GraphRecipe.Slot<>(GraphFixtureRegression.string(input), input.readLong(), input.readInt(), input.readBoolean(), input.readBoolean()));
                    var outputs = GraphFixtureRegression.amounts(input);
                    if (primitives.put(id, new GraphRecipe<>(id, binding, slots, outputs)) != null)
                        throw new IOException("Duplicate primitive " + id);
                }
                var budget = GraphFixtureRegression.budget(Long.parseLong(args[1]), maximumWork);
                if (workers > 0) budget.enableMetrics();
                GraphPlan<String> plan = null;
                try {
                    var work = new GraphPlanner<>(new GraphCompiler<>(new ArrayList<>(primitives.values())))
                            .begin(target, amount, stock, external, preserve, force, budget);
                    try {
                        if (workers == 0) {
                            while (!work.step()) {}
                            plan = work.result();
                        } else try (var scheduler = new PlanningScheduler(workers, 16, 4096, 2_000_000L)) {
                            plan = scheduler.submit(work, budget).get();
                        }
                    } finally { work.close(); }
                    if (budget.reservedBytes() != 0)
                        throw new AssertionError("Request retained memory " + budget.reservedBytes());
                    if (!Set.of("SAT", "UNSAT", "UNKNOWN").contains(expected))
                        throw new AssertionError("Invalid oracle " + expected);
                    boolean conclusion = switch (plan.result()) {
                        case FEASIBLE, FEASIBLE_NOT_PROVEN_OPTIMAL, MISSING_INPUT, MISSING_SEED, INFEASIBLE -> true;
                        default -> false;
                    };
                    // A conditional bill has a paid physical witness but
                    // settles neither feasibility nor infeasibility of the order.
                    if (plan.feasible() || !plan.missingExact().isEmpty())
                        checkWitness(plan, target, amount, preserve, force, stock, external, primitives);
                    for (var option : plan.alternatives())
                        checkWitness(option, target, amount, preserve, force, stock, external, primitives);
                    String evidence = conclusion && !plan.feasible() && expected.equals("UNKNOWN")
                            ? negativeEvidence(target, amount, stock, external, primitives.values()) : "";
                    String extra = evidence.isEmpty() ? "" : "\tnegative=" + evidence;
                    if (!conclusion || evidence.equals("pending")) {
                        unresolved++;
                        report(name, "UNRESOLVED", plan.result(), budget, extra);
                        continue;
                    }
                    if (expected.equals("SAT") && !plan.feasible() || expected.equals("UNSAT") && plan.feasible())
                        throw new AssertionError("Expected " + expected + ", obtained " + plan.result());
                    solved++;
                    report(name, "PASS", plan.result(), budget, extra);
                } catch (PlanningBudget.Exhausted limit) {
                    unresolved++;
                    report(name, "UNRESOLVED", limit.limit(), budget, "\t" + limit);
                } catch (Throwable failure) {
                    failed++;
                    report(name, "FAIL", plan == null ? failure.getClass().getSimpleName() : plan.result(),
                            budget, "\t" + failure);
                    failure.printStackTrace(System.err);
                }
            }
            if (input.read() != -1) throw new AssertionError("Trailing corpus bytes");
        }
        System.out.println("SUMMARY solved=" + solved + " unresolved=" + unresolved + " failed=" + failed);
        if (failed != 0) System.exit(1);
        if (unresolved != 0) System.exit(2);
    }
    private static void checkWitness(GraphPlan<String> plan, String target, long amount, boolean preserve,
                                     boolean force, Map<String, Long> stock, Set<String> external,
                                     Map<String, GraphRecipe<String>> primitives) {
        if (!target.equals(plan.target()) || plan.amount() != amount || plan.preserveSeeds() != preserve)
            throw new AssertionError("Witness belongs to a different request");
        if (plan.feasible() != plan.missingExact().isEmpty())
            throw new AssertionError("Incorrect scope of funded result " + plan.result());
        if (!plan.feasible() && !plan.conditionalPreview() && plan.result() != GraphPlan.Result.MISSING_INPUT &&
                plan.result() != GraphPlan.Result.MISSING_SEED)
            throw new AssertionError("Unverified shortage status " + plan.result());
        for (var e : plan.recipes().entrySet())
            if (!e.getValue().equals(primitives.get(e.getKey())))
                throw new AssertionError("Changed binding " + e.getKey());
        var summary = GraphFixtureRegression.summary(plan.steps(), primitives, new IdentityHashMap<>());
        var reservation = plan.initialExact();
        var deficit = new HashMap<String, BigInteger>();
        for (var e : reservation.entrySet()) {
            if (external.contains(e.getKey())) continue;
            var shortfall = e.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(e.getKey(), 0L)));
            if (shortfall.signum() > 0) deficit.put(e.getKey(), shortfall);
        }
        if (!deficit.equals(plan.missingExact())) throw new AssertionError("Wrong bill, expected " + deficit);
        for (var e : summary.need().entrySet())
            if (reservation.getOrDefault(e.getKey(), BigInteger.ZERO).compareTo(e.getValue()) < 0)
                throw new AssertionError("Reservation below primitive prefix " + e);
        var goals = new HashMap<String, BigInteger>();
        plan.seeds().forEach((key, value) -> goals.put(key, BigInteger.valueOf(value)));
        goals.merge(target, BigInteger.valueOf(amount), BigInteger::add);
        for (var e : goals.entrySet())
            if (reservation.getOrDefault(e.getKey(), BigInteger.ZERO)
                    .add(summary.delta().getOrDefault(e.getKey(), BigInteger.ZERO)).compareTo(e.getValue()) < 0)
                throw new AssertionError("Insufficient final inventory for delivery plus reserves " + e);
        boolean rawEmission = external.contains(target) && primitives.values().stream()
                .noneMatch(recipe -> recipe.executionOutputs().containsKey(target));
        if (force && !rawEmission && (summary.delta().getOrDefault(target, BigInteger.ZERO).signum() <= 0 ||
                GraphFixtureRegression.production(plan.steps(), target, primitives, new IdentityHashMap<>())
                        .compareTo(BigInteger.valueOf(amount)) < 0))
            throw new AssertionError("Order reused existing target inventory");
    }
}
