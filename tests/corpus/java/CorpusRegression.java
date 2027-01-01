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
                    String evidence = GraphFixtureRegression.review(plan, work.latest(), expected, target, amount, preserve, force,
                            stock, external, primitives);
                    var state = work.latest().status();
                    String extra = "\trun=" + state.run() + "\tstop=" + state.stop() + "\tplan=" + state.plan() +
                            "\tmodel=" + state.model() + GraphFixtureRegression.detail(evidence);
                    if (GraphFixtureRegression.unresolved(evidence)) {
                        unresolved++;
                        report(name, "UNRESOLVED", state.proof(), budget, extra);
                        continue;
                    }
                    solved++;
                    report(name, "PASS", state.proof(), budget, extra);
                } catch (PlanningBudget.Exhausted limit) {
                    unresolved++;
                    report(name, "UNRESOLVED", PlanningStatus.Proof.OPEN, budget, "\tstop=" + limit.limit() + "\t" + limit);
                } catch (Throwable failure) {
                    failed++;
                    report(name, "FAIL", plan == null ? failure.getClass().getSimpleName() : plan.status(),
                            budget, "\t" + failure);
                    failure.printStackTrace(System.err);
                } finally {
                    if (budget.reservedBytes() != 0)
                        throw new AssertionError(name + " retained memory " + budget.reservedBytes());
                }
            }
            if (input.read() != -1) throw new AssertionError("Trailing corpus bytes");
        }
        System.out.println("SUMMARY solved=" + solved + " unresolved=" + unresolved + " failed=" + failed);
        if (failed != 0) System.exit(1);
        if (unresolved != 0) System.exit(2);
    }
}
