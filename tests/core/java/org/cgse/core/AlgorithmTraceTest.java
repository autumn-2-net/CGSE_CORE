// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Provenance follows each instance, even when two algorithms agree. */
public final class AlgorithmTraceTest {
    public static void main(String[] arguments) throws Exception {
        instances();
        for (boolean own : new boolean[]{false, true}) {
            double before = terminalService(own, true);
            double after = terminalService(own, false);
            if (before != after) throw new AssertionError("retirement changed last receipt " + before + "/" + after);
        }
        dormant();
        retirement();
        divisions();
        provenance();
        publication();
    }

    private static void instances() {
        var b = new PlanningBudget(0, 1000, () -> false);
        b.enableAlgorithmMetrics();
        var q = new AnytimeQueue(b);
        var first = q.add("A", "branch");
        var second = q.add("B", "branch");
        var intermediate = new long[]{1, 2, 3};
        try (var turn = q.select().begin()) { b.charge(1); }
        try (var turn = q.select().begin()) {
            b.charge(2);
            b.attribute(intermediate);
        }
        var approval = intermediate.clone();
        b.inherit(approval, intermediate);
        var lifted = new Object();
        b.attribute(lifted, second);
        if (!b.hasSource(approval) || !b.hasSource(lifted)) throw new AssertionError("Missing producer");
        try (var turn = q.select().begin()) {
            b.attribute(approval, b.currentAlgorithmName());
            var recipe = new GraphRecipe<>("P", "P", java.util.List.of(new GraphRecipe.Slot<>(0, 1)),
                    Map.of(1, 1L));
            for (var from : java.util.List.of(approval, lifted)) {
                var plan = new GraphPlan<>(1, 1, false, new PlanStep.Batch("P", 1), Map.of("P", recipe),
                        Map.of(0, 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
                b.inherit(plan, from);
                new PlanChannel<Integer>(1, b).select(plan);
            }
        }
        first.finish();
        second.finish();
        var stats = b.algorithmMetrics();
        long owner = stats.instances().stream().filter(i -> i.usage().searchTicks() == 2L * AlgorithmMetrics.TICKS_PER_WORK)
                .findFirst().orElseThrow().id();
        if (owner == 0 || stats.changes().size() != 2 || stats.changes().stream().anyMatch(a -> a.instance() != owner))
            throw new AssertionError("Attribution changed during handoff " + stats.changes());
        if (stats.changes().stream().map(AlgorithmMetrics.Adoption::channelId).distinct().count() != 2 ||
                stats.changes().stream().anyMatch(a -> a.channelId() == 0 || a.revision() != 1 ||
                        !a.improved() || a.newOriginalProof()))
            throw new AssertionError("Confused two first revisions from one producer " + stats.changes());
    }

    private static double terminalService(boolean retireSelf, boolean closeInside) {
        var b = new PlanningBudget(0, 100, () -> false);
        b.enableAlgorithmMetrics();
        var group = new AnytimeQueue(b);
        group.add("parent", "family");
        var leaves = new AnytimeQueue(b);
        var first = leaves.add("one", "one");
        leaves.add("two", "two");
        try (var owner = group.select().begin()) {
            try (var step = leaves.select().begin()) {
                b.charge(5);
                if (retireSelf) first.finish();
                if (closeInside) {
                    leaves.finish();
                    if (leaves.readyPeers() != 0 || leaves.select() != null) throw new AssertionError("still open");
                }
            }
            if (!closeInside) leaves.finish();
        }
        if (b.searchWork() != 5) throw new AssertionError("changed actual work");
        return b.algorithmMetrics().algorithms().get("family").serviceTicks();
    }

    private static void dormant() {
        var b = new PlanningBudget(0, 1000, () -> false).disableAlgorithms(Set.of("off"));
        b.enableAlgorithmMetrics();
        var q = new AnytimeQueue(b);
        var a = q.dormant("A", "alpha");
        var c = q.dormant("C", "gamma");
        q.dormant("D", "unused");
        var required = q.dormant("driver", null);
        if (q.dormant("off", "off") != null || q.select() != null || !b.algorithmMetrics().instances().isEmpty())
            throw new AssertionError("armed an unavailable algorithm");
        required.ready(true);
        c.ready(true);
        a.ready(true);
        var first = q.select();
        if (first != a) throw new AssertionError("discovery changed declaration order");
        try (var turn = first.begin()) { b.charge(1); }
        a.ready(false);
        a.ready(true);
        q.finish();
        var stats = b.algorithmMetrics();
        if (stats.instances().size() != 2 || !stats.algorithms().keySet().equals(Set.of("alpha", "gamma")))
            throw new AssertionError("phantom waits or duplicated instance " + stats.instances());
    }

    private static void retirement() throws Exception {
        var b = new PlanningBudget(0, 1000, () -> false);
        b.enableAlgorithmMetrics();
        var q = new AnytimeQueue(b);
        var first = q.add("run", "run", 2L * AlgorithmMetrics.TICKS_PER_WORK, 0);
        var other = q.add("blocked", "blocked");
        other.ready(false);
        var next = new AnytimeQueue(b);
        next.add("one", "one", 1000, 0);
        next.add("two", "two", 1000, 0);
        AnytimeQueue.Route route;
        try (var a = q.select().begin(); var active = next.select().begin()) {
            b.charge(1);
            route = active.route();
            next.finish();
            q.finish();
        }
        q.finish();
        first.ready(true);
        other.ready(true);
        if (q.select() != null || next.select() != null) throw new AssertionError("retired cursor reopened");
        var donation = new FutureTask<>(() -> {
            try (var receipt = route.enter(1000)) {
                if (receipt.yielded()) throw new AssertionError("missing donated visit");
                b.charge(1);
                if (!receipt.yielded()) throw new AssertionError("lost ancestor on another worker");
            }
            return true;
        });
        new Thread(donation).start();
        donation.get(5, TimeUnit.SECONDS);
        var after = b.algorithmMetrics().instances();
        b.charge(1);
        if (!after.equals(b.algorithmMetrics().instances()) || b.searchWork() != 3)
            throw new AssertionError("retired or delayed receipt still accrues wait time");
    }

    private static void provenance() {
        var budget = new PlanningBudget(0, 1000, () -> false).disableAlgorithms(Set.of("disabled"));
        if (budget.algorithmEnabled("disabled") || !budget.algorithmEnabled("active")) throw new AssertionError();
        if (budget.algorithm("active") != null) throw new AssertionError("tracing must be opt-in");
        budget.enableAlgorithmMetrics();
        var q = new AnytimeQueue(budget);
        if (q.optional("ignored", "disabled") != null || q.select() != null)
            throw new AssertionError("disabled task registered");
        q.optional("x", "outer");
        var one = new String("same");
        var two = new String("same");
        var copy = new Object();
        try (var outer = q.select().begin()) {
            budget.attribute(one, budget.currentAlgorithmName());
            try (var inner = budget.algorithm("inner")) {
                budget.attribute(two, budget.currentAlgorithmName());
                budget.algorithmEvent(AlgorithmEvent.CANDIDATE);
            }
            if (!"outer".equals(budget.currentAlgorithmName())) throw new AssertionError();
        }
        budget.inherit(copy, two);
        if (!"inner".equals(budget.sourceOf(copy)) || !"outer".equals(budget.sourceOf(one))
                || budget.currentAlgorithmName() != null) throw new AssertionError("wrong candidate owner");
        var metrics = budget.algorithmMetrics();
        if (metrics.instances().size() != 2 || metrics.algorithms().get("inner").events()
                .get(AlgorithmEvent.CANDIDATE) != 1) throw new AssertionError(metrics);
    }

    private static void divisions() throws Exception {
        var b = new PlanningBudget(0, 10, () -> false);
        b.enableAlgorithmMetrics();
        var q = new AnytimeQueue(b);
        var first = q.add("a", "tree");
        var second = q.add("b", "tree");
        second.ready(false);
        final AnytimeQueue.Route route;
        final long scale = AlgorithmMetrics.TICKS_PER_WORK;
        int fraction;
        try (var timing = b.work(PlanningBudget.Phase.SOLVE); var turn = q.select().begin()) {
            b.charge(2);
            b.reserve(100);
            try (var child = b.algorithm("propagate")) {
                b.reserve(40);
                b.release(40);
                fraction = b.compilationScan();
                b.charge(3);
                b.algorithmEvent(AlgorithmEvent.CONSTRAINT);
                b.relay();
            }
            b.refillVisit();
            if (!b.tryCacheCharge(2)) throw new AssertionError("auxiliary work");
            route = b.route();
            b.release(100);
            b.charge(1);
        }
        first.finish();
        second.ready(true);
        var future = new FutureTask<Void>(() -> {
            try (var timing = b.work(PlanningBudget.Phase.SOLVE); var turn = q.select().begin()) {
                b.compilationCharge(1);
                // The remote work is nested in another instance of the
                // same strategy, after the first local ticket retired.
                try (var donated = route.enter(2 * scale)) {
                    b.charge(2);
                    b.algorithmEvent(AlgorithmEvent.CONFLICT);
                }
                b.charge(1);
            }
            return null;
        });
        new Thread(future).start();
        future.get(10, TimeUnit.SECONDS);
        try (var turn = q.select().begin()) {
            b.charge(2);
            throw new AssertionError("missing budget refusal");
        } catch (PlanningBudget.Exhausted ex) {
            if (ex.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw ex;
        }
        second.finish();
        q.add("unused", "dependency").ready(false);
        b.closeMemory();
        var result = b.algorithmMetrics();
        if (!result.equals(b.algorithmMetrics())) throw new AssertionError("Wait advanced after retirement");
        var tree = result.algorithms().get("tree");
        var child = result.algorithms().get("propagate");
        var tickets = result.instances().stream().filter(row -> row.algorithm().equals("tree")).toList();
        if (result.unassignedSearchTicks() != 0 || result.unassignedCompilationTicks() != 0 ||
                result.searchTicks() != 11 * scale || result.compilationTicks() != scale + fraction ||
                tree.searchTicks() != 8 * scale || tree.compilationTicks() != scale ||
                child.searchTicks() != 3 * scale || child.compilationTicks() != fraction ||
                child.relayTicks() != scale || tree.auxiliaryTicks() != 3 * scale ||
                tree.peakVisitBytes() != 100 || child.peakVisitBytes() != 40 || child.peakRequestBytes() != 140 ||
                tree.queuedNanos() < 0 || tree.waitingNanos() <= 0 || tree.serviceTicks() <= 0 ||
                result.selections() != 3 || tickets.size() != 2 || tickets.get(0).id() == tickets.get(1).id() ||
                tickets.get(0).usage().searchTicks() != 5 * scale ||
                tickets.get(0).usage().events().get(AlgorithmEvent.CONFLICT) != 1 ||
                tickets.get(1).usage().searchTicks() != 3 * scale ||
                b.reservedBytes() != 0) throw new AssertionError(result);
    }

    private static void publication() {
        var budget = AnytimeCaptureChecks.budget(100_000);
        budget.enableAlgorithmMetrics();
        if (new PlanChannel<>(1).channelId() != 0) throw new AssertionError("trace on by default");
        var local = new PlanChannel<String>(1, budget);
        local.proveOriginal();
        local.proveOriginal();
        var first = budget.algorithmMetrics().changes();
        if (first.size() != 1 || first.get(0).channelId() != local.channelId() ||
                !first.get(0).newOriginalProof() || first.get(0).improved() || first.get(0).status().executable())
            throw new AssertionError("A local contradiction became a plan " + first);
        long owner;
        var catalog = new CapturedCatalog<>(AnytimeCaptureChecks.chain(false));
        try (var outer = budget.algorithm("case");
             var work = catalog.begin("G", 1, Map.of("raw", 1L, "spare", 1L), false, true, budget)) {
            owner = work.updates().channelId();
            if (owner == 0 || owner == local.channelId()) throw new AssertionError("ambiguous channel");
            while (!work.step()) {}
            if (!work.result().plan().status().executable()) throw new AssertionError();
        }
        var stats = budget.algorithmMetrics();
        if (stats.changes().isEmpty() || stats.unassignedSearchTicks() != 0 || stats.unassignedCompilationTicks() != 0)
            throw new AssertionError(stats);
        var delivery = stats.changes().get(stats.changes().size() - 1);
        if (!delivery.status().executable() || !delivery.improved() || delivery.channelId() != owner ||
                delivery.status().originalInfeasible() || stats.instances().stream().noneMatch(row ->
                row.id() == delivery.instance() && delivery.algorithm().equals(row.algorithm()) &&
                        row.usage().firstVerifiedNanos() >= 0)) throw new AssertionError(stats.changes());
    }
}
