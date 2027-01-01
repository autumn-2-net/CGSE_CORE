// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.CapturedRecipe.*;

/** A prior captured solution must independently pass today's physical and scope checks. */
public final class CapturedPlanReuseTest {

    private static final long WORK = 1_000_000, MEMORY = 64L << 20;

    public static void main(String[] args) {
        refresh();
        retryPreview();
        mixed();
        bindingChanges();
        fundingAndDelivery();
        startup();
        limits();
        System.out.println("CapturedPlanReuseTest passed");
    }

    private static void retryPreview() {
        var source = entry("make", List.of(new Input<>(2, List.of(candidate("ore"))),
                new Input<>(1, List.of(candidate("flux")))), "out", 1);
        var fixed = new GraphCompiler<>(List.of(bind(source, 0)));
        var was = Map.of("ore", 1L, "flux", 1L);
        var now = Map.of("ore", 2L, "flux", 1L);
        for (int mode = 0; mode < 3; mode++) {
            var capture = mode == 0 ? null : new CapturedCatalog<>(List.of(source), mode == 1);
            var account = budget();
            var old = new RequestPlanningWork<>(fixed, capture, "out", 1, was, Set.of(), null, false, false,
                    "DEFAULT", CatalystPolicy.MINIMAL, false, false, account, () -> false, ignored -> {});
            check(old.retryCandidate(now) == null, "unfinished retry");
            var preview = PlanRetention.solve(old, account);
            check(preview.missingExact().equals(Map.of("ore", BigInteger.ONE)) && old.reuseCandidate() == null &&
                    (mode != 2 || preview.status().conditionalPreview()), "unfunded handoff " + mode + " " + preview.status());
            check(old.retryCandidate(was) == null && old.retryCandidate(Map.of("ore", 2L)) == null,
                    "must also cover previously available inputs");
            var retry = old.retryCandidate(now);
            check(retry != null && !preview.status().executable() && old.reuseCandidate() == null, "preview was promoted in place");
            var next = new RequestPlanningWork<>(fixed, capture, "out", 1, now, Set.of(), null, false, false,
                    "DEFAULT", CatalystPolicy.MINIMAL, false, false, account, () -> false, ignored -> {}).reuseCandidate(retry);
            var verified = PlanRetention.solve(next, account);
            check(verified.status().executable() && accepted(account) && !next.latest().status().originalInfeasible() &&
                    next.latest().originalReceipt() == null && next.retryCandidate(now) == null &&
                    next.reuseCandidate() != null, "retry failed " + mode + " " + account.diagnostics());
            check(!account.failureDetail().startsWith("PROVEN_INFEASIBLE"), "stale diagnosis " + mode + " " + account.failureDetail());
            check(account.reservedBytes() == 0 && !preview.status().executable() && !preview.missingExact().isEmpty(), "retry ownership");

            // Reusing a proposal is optional. Its removal must not skip
            // validation of a fresh order or keep a replay cursor alive.
            var disabled = budget().disableAlgorithms(Set.of("graph.replay"));
            disabled.enableAlgorithmMetrics();
            var fresh = new RequestPlanningWork<>(fixed, capture, "out", 1, now, Set.of(), null, false, false,
                    "DEFAULT", CatalystPolicy.MINIMAL, false, false, disabled, () -> false, ignored -> {}).reuseCandidate(retry);
            var direct = PlanRetention.solve(fresh, disabled);
            check(direct.status().executable() && !accepted(disabled) && !fresh.latest().status().originalInfeasible() &&
                    !disabled.algorithmMetrics().algorithms().containsKey("graph.replay") && disabled.reservedBytes() == 0,
                    "Replay consumed disabled service " + mode);
            PlanVerifier.verify(direct);
            PlanVerifier.verifyRuntimeInventory(direct);

            // A proposed retry can go stale before submission.
            var lost = budget();
            var stale = new RequestPlanningWork<>(fixed, capture, "out", 1, was, Set.of(), null, false, false,
                    "DEFAULT", CatalystPolicy.MINIMAL, false, false, lost, () -> false, ignored -> {}).reuseCandidate(retry);
            var blocked = PlanRetention.solve(stale, lost);
            check(!blocked.status().executable() && !accepted(lost) && lost.reservedBytes() == 0, "retry skipped fresh funding");
        }
    }

    private static void refresh() {
        var choices = new ArrayList<Candidate<String>>();
        for (int i = 0; i < 300; i++) choices.add(candidate("ore" + i));
        var entry = entry("source#nested", List.of(new Input<>(1, choices)), "out", 1);
        var catalog = new CapturedCatalog<>(List.of(entry));
        var first = budget();
        var original = request(catalog, Map.of("ore299", 1L), Set.of(), first);
        var plan = PlanRetention.solve(original, first);
        check(plan.status().executable() && plan.recipes().containsKey("source#nested#299"), "late witness");
        var handle = original.reuseCandidate();
        check(handle != null && first.reservedBytes() == 0, "first ownership");
        for (long stock : List.of(1L, 2L, 3L)) {
            var budget = budget();
            var current = Map.of("ore299", stock);
            var refresh = request(catalog, current, Set.of(), budget).reuseCandidate(handle);
            var result = PlanRetention.solve(refresh, budget);
            check(result.status().plan() == PlanningStatus.Plan.FUNDED && result.steps() == plan.steps() &&
                    accepted(budget) && !refresh.latest().status().originalInfeasible(), "current funding " + budget.diagnostics());
            var receipt = refresh.latest().receipt();
            check(receipt != null && receipt.claims().isEmpty(), "stale claim");
            try (var anchor = catalog.begin("out", 1, current, false, true, budget())) {
                var replay = CapturedProof.verifyAgainst(receipt.certificate(WORK, MEMORY), anchor.proofTarget(WORK, MEMORY), WORK, MEMORY);
                check(replay.anchored() && replay.execution() == CountProof.Verdict.VERIFIED && replay.checked().isEmpty(),
                        "fresh stock receipt " + replay);
            }
            check(budget.reservedBytes() == 0, "refresh leaked");
            handle = refresh.reuseCandidate();
        }

        // Losing the old input must leave domain discovery free to choose a different ordinal.
        var changed = budget();
        var other = request(catalog, Map.of("ore0", 1L), Set.of(), changed).reuseCandidate(handle);
        var replacement = PlanRetention.solve(other, changed);
        check(!accepted(changed) && replacement.status().executable() && replacement.recipes().containsKey("source#nested#0") &&
                !other.latest().status().originalInfeasible() && changed.reservedBytes() == 0, "stale proposal narrowed discovery");

        var policy = budget();
        var external = request(catalog, Map.of("ore299", 1L), Set.of("ore299"), policy).reuseCandidate(handle);
        check(PlanRetention.solve(external, policy).status().executable() && !accepted(policy) &&
                !policy.candidates().origins().containsKey(PlanningBudget.CandidateOrigin.PLAN_REUSE), "policy mismatch");

        var emitted = new CapturedCatalog<String>(List.of());
        var directBudget = budget();
        var direct = request(emitted, Map.of(), Set.of("out"), directBudget);
        check(PlanRetention.solve(direct, directBudget).status().executable() && direct.reuseCandidate() != null, "direct emission");
        var replaced = budget();
        var nowForced = request(emitted, Map.of("ore299", 1L), Set.of("out"), replaced)
                .reuseCandidate(direct.reuseCandidate()).capturedCatalog(catalog);
        check(replaced.diagnostics().contains("request_configuration") && PlanRetention.solve(nowForced, replaced).status().executable()
                && !accepted(replaced), "catalog reattachment bypassed force");
    }

    private static void mixed() {
        var item = new Input<>(2, List.of(candidate("a"), candidate("b")), InputMode.MIXED);
        var source = entry("mix", List.of(item), "out", 1);
        var a = bind(source, 0);
        var pair = bind(source, 2);
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.put(a.id(), a);
        recipes.put(pair.id(), pair);
        var stock = Map.of("a", 3L, "b", 1L);
        var sequence = new PlanStep.Sequence(List.of(new PlanStep.Batch(pair.id(), 1), new PlanStep.Batch(a.id(), 1)));
        var base = new GraphPlan<>("out", 2, false, sequence, recipes, stock, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        var old = base.withSeedOptimality(new GraphPlan.SeedOptimality(0, 0, true, true, false)).withAlternatives(List.of(base));
        var budget = budget();
        var work = new CapturedCatalog<>(List.of(source), false).begin("out", 2, stock, false, true, budget).reuseCandidate(old);
        var result = PlanRetention.solve(work, budget);
        check(accepted(budget) && !result.coverage().complete() && result.coverage().domains().size() == 1 &&
                result.coverage().domains().get(0).additional().equals(List.of(BigInteger.ZERO, BigInteger.TWO)), "sparse coverage");
        check(result.plan().alternatives().isEmpty() && result.plan().seedOptimality() == null &&
                result.plan().status().plan() == PlanningStatus.Plan.FUNDED, "stale alternatives or optimum");
        var replay = CapturedProof.verifyAgainst(work.certificate(WORK, MEMORY), work.proofTarget(WORK, MEMORY), WORK, MEMORY);
        check(replay.anchored() && replay.execution() == CountProof.Verdict.VERIFIED &&
                replay.coverage() == CountProof.Verdict.VERIFIED && replay.checked().isEmpty(), "mixed ordinal receipt " + replay);
        check(budget.reservedBytes() == 0, "mixed ownership");
    }

    private static void bindingChanges() {
        var ore = new Candidate<>(new Amount<>("ore", 1), "container", false);
        var tool = new Candidate<>(new Amount<>("tool", 1), null, true, true);
        var slot = new Input<>(1, List.of(ore, candidate("other")));
        var configuration = new Input<>(1, List.of(tool));
        var entry = entry("make", List.of(slot, configuration), "out", 1);
        var stock = Map.of("ore", 1L, "tool", 1L);
        var recipe = bind(entry, 0);
        var proposal = word(recipe, stock, false);
        probe(proposal, List.of(entry), stock, "accepted");
        probe(proposal, List.of(new CapturedCatalog.Entry<>("make", "other", entry.recipe())), stock, "recipe_binding");
        probe(proposal, List.of(new CapturedCatalog.Entry<>("renamed", entry.binding(), entry.recipe())), stock, "recipe_removed");
        for (var inputs : List.of(List.of(configuration, slot),
                List.of(new Input<>(1, List.of(candidate("other"), ore)), configuration),
                List.of(new Input<>(1, List.of(candidate("ore"))), configuration),
                List.of(new Input<>(2, List.of(ore)), configuration),
                List.of(slot, new Input<>(1, List.of(new Candidate<>(tool.stack(), null, true)))),
                List.of(slot, new Input<>(1, List.of(candidate("tool")))))) {
            probe(proposal, List.of(entry("make", inputs, "out", 1)), stock, "recipe_semantics");
        }
        probe(proposal, List.of(entry("make", List.of(slot, configuration), "out", 2)), stock, "recipe_semantics");
        for (String id : List.of("make#00", "make#+0", "make#-1", "make#2", "make")) {
            var invalid = new GraphRecipe<>(id, recipe.binding(), recipe.slots(), recipe.outputs());
            probe(word(invalid, stock, false), List.of(entry), stock, id.equals("make#2") ? "recipe_semantics" : "recipe_id");
        }
        // The same key and amount are insufficient if a different source supplied the return.
        var changed = new Candidate<>(ore.stack(), "bucket", false);
        var replacement = entry("make", List.of(new Input<>(1, List.of(changed)), configuration), "out", 1);
        probe(proposal, List.of(replacement), stock, "recipe_semantics");
        var wrongMap = new GraphPlan<>("out", 1, false, proposal.steps(), Map.of("alias", recipe), stock,
                Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        probe(wrongMap, List.of(entry), stock, "recipe_id");
    }

    private static void fundingAndDelivery() {
        var make = simple("make", "ore", "out");
        var stock = Map.of("ore", 1L);
        var proposal = word(bind(make, 0), stock, false);
        probe(proposal, List.of(make), Map.of(), "stock");
        probe(proposal, List.of(make), Map.of(), Set.of("ore"), Map.of(), true, "accepted");
        var total = BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.TWO);
        var wide = new GraphPlan<>("out", Long.MAX_VALUE, false, new PlanStep.Repeat(
                new PlanStep.Batch("make#0", Long.MAX_VALUE), 2), proposal.recipes(), Map.of("ore", total),
                Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        probe(wide, List.of(make), PlanningInventory.exactSnapshot(Map.of("ore", total)), "accepted");
        probe(wide, List.of(make), PlanningInventory.exactSnapshot(Map.of("ore", total.subtract(BigInteger.ONE))), "stock");
        probe(wide, List.of(make), Map.of(), Set.of("ore"), Map.of(), true, "accepted");
        probe(proposal, List.of(make), stock, Set.of(), Map.of("ore", 1L), true, "required_seeds");
        var shortSeed = new GraphPlan<>("out", 1, false, proposal.steps(), proposal.recipes(), stock,
                Map.of("ore", 1L), Map.of(), PlanningStatus.funded(), 0, 0);
        probe(shortSeed, List.of(make), stock, Set.of(), Map.of("ore", 1L), true, "invalid_witness");
        var held = Map.of("out", 1L);
        var empty = new GraphPlan<>("out", 1, false, new PlanStep.Sequence(List.of()), Map.of(), held,
                Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        probe(empty, List.of(make), held, Set.of(), Map.of(), false, "accepted");
        probe(empty, List.of(make), held, "force_craft_NON_PRODUCTIVE");
        var grow = entry("grow", List.of(new Input<>(1, List.of(candidate("out")))), "out", 2);
        var batch = bind(grow, 0);
        var gross = new GraphPlan<>("out", 2, false, new PlanStep.Batch(batch.id(), 1), Map.of(batch.id(), batch),
                held, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        probe(gross, List.of(grow), held, "accepted");
        var smelt = simple("smelt", "raw", "ore");
        var reversed = new GraphPlan<>("out", 1, false, new PlanStep.Sequence(List.of(new PlanStep.Batch("make#0", 1),
                new PlanStep.Batch("smelt#0", 1))), Map.of("make#0", bind(make, 0), "smelt#0", bind(smelt, 0)),
                Map.of("raw", 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        probe(reversed, List.of(smelt, make), Map.of("raw", 1L), "invalid_witness");
        probe(new GraphPlan<>("out", 1, false, reversed.steps(), proposal.recipes(), stock, Map.of(), Map.of(),
                PlanningStatus.funded(), 0, 0), List.of(make), stock, "invalid_witness");
    }

    private static void startup() {
        var make = simple("make", "starter", "out");
        var stock = Map.of("starter", 1L);
        var previous = word(bind(make, 0), stock, true);
        probe(previous, List.of(make), stock, "accepted");
        var renew = entry("renew", List.of(new Input<>(1, List.of(candidate("starter")))), "starter", 2);
        probe(previous, List.of(make, renew), stock, "seed_startup");
        probe(previous, List.of(renew, make), Map.of("starter", 2L), "accepted");
    }

    private static void limits() {
        var entry = simple("make", "ore", "out");
        var catalog = new CapturedCatalog<>(List.of(entry));
        var stock = Map.of("ore", 1L);
        var proposal = word(bind(entry, 0), stock, false);
        for (long limit : List.of(1L, 150L)) {
            var tiny = new PlanningBudget(0, limit, MEMORY, () -> false, System::nanoTime);
            var task = catalog.begin("out", 1, stock, false, true, tiny).reuseCandidate(proposal);
            var answer = PlanRetention.solve(task, tiny).plan();
            if (limit == 1) {
                check(tiny.workRejected() && !answer.status().executable() && task.latest().plan() == null &&
                        !task.latest().status().originalInfeasible(), "unverified reuse verdict " + answer.status());
            } else {
                check(answer.status().executable() && answer.initialExact().equals(proposal.initialExact()) &&
                        tiny.searchWork() > 0 && !tiny.workRejected(), "unfunded reuse " + answer.status());
                PlanVerifier.verifyRuntimeInventory(answer);
            }
            check(tiny.reservedBytes() == 0, "tiny ownership");
        }
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, WORK, MEMORY, cancelled::get, System::nanoTime);
        try (var work = catalog.begin("out", 1, stock, false, true, budget).reuseCandidate(proposal)) {
            while (budget.searchWork() < 6) check(!work.step(), "early answer");
            cancelled.set(true);
            try { work.step(); throw new AssertionError("cancellation ignored"); }
            catch (CancellationException expected) { check(work.latest().plan() == null, "cancelled proposal published"); }
        }
        check(budget.reservedBytes() == 0, "cancellation leaked");
        var restricted = budget();
        try (var work = catalog.begin("out", 1, stock, false, true, restricted)
                .reuseCandidate(proposal).graphMode(GraphMode.ACYCLIC)) {
            while (!restricted.diagnostics().contains("captured_scope")) check(!work.step(), "restricted acceptance");
            check(!accepted(restricted), "ACYCLIC scope transfer");
        }
        StateFamily<String> tool = new StateFamily<>() {
            public String id() { return "tool"; }
            public boolean accepts(String value) { return "tool".equals(value); }
            public long capacity(String value) { return accepts(value) ? 1 : 0; }
            public String nominalAfterOne(String value) { return null; }
        };
        var transientSlot = new Candidate<>(new Amount<>("tool", 1), null, false, false, tool);
        var dynamic = new CapturedCatalog<>(List.of(entry, entry("dynamic",
                List.of(new Input<>(1, List.of(transientSlot))), "other", 1)));
        var states = budget();
        try (var work = dynamic.begin("out", 1, stock, false, true, states).reuseCandidate(proposal)) {
            while (!states.diagnostics().contains("captured_scope")) check(!work.step(), "state acceptance");
            check(!accepted(states), "dynamic state replay");
        }
        check(states.reservedBytes() == 0, "state scope leaked");
        var lowMemory = new PlanningBudget(0, WORK, 2304, () -> false, System::nanoTime);
        try (var work = catalog.begin("out", 1, stock, false, true, lowMemory).reuseCandidate(proposal)) {
            while (!lowMemory.diagnostics().contains("plan_reuse")) check(!work.step(), "early answer");
            check(lowMemory.diagnostics().contains("memory_admission") && work.latest().plan() == null &&
                    !work.latest().status().originalInfeasible(), "memory denial broadened scope");
        }
        check(lowMemory.reservedBytes() == 0, "memory denial leaked");
        var repeated = new GraphPlan<>("out", 1, false, new PlanStep.Sequence(
                Collections.nCopies(1000, new PlanStep.Batch("make#0", 1))), proposal.recipes(), Map.of("ore", 1000L),
                Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        var shortBudget = new PlanningBudget(0, 512, MEMORY, () -> false, System::nanoTime);
        shortBudget.enableMetrics();
        var trial = catalog.begin("out", 1, Map.of("ore", 1000L), false, true, shortBudget).reuseCandidate(repeated);
        var solved = PlanRetention.solve(trial, shortBudget).plan();
        check(!accepted(shortBudget) && solved.status().executable() && solved.initialExact().equals(Map.of("ore", BigInteger.ONE)) &&
                shortBudget.reservedBytes() == 0,
                "optional replay consumed normal solve " + shortBudget.diagnostics());
    }

    private static void probe(GraphPlan<String> proposal, List<CapturedCatalog.Entry<String>> entries,
                              Map<String, Long> stock, String expected) {
        probe(proposal, entries, stock, Set.of(), Map.of(), true, expected);
    }

    private static void probe(GraphPlan<String> proposal, List<CapturedCatalog.Entry<String>> entries,
                              Map<String, Long> stock, Set<String> external, Map<String, Long> seeds,
                              boolean force, String expected) {
        var budget = budget();
        try (var work = new CapturedCatalog<>(entries).begin("out", proposal.amount(), stock, external, seeds,
                proposal.preserveSeeds(), force, budget).reuseCandidate(proposal)) {
            boolean done = false;
            while (!done && !budget.diagnostics().contains("plan_reuse")) {
                check(work.latest().plan() == null, "unchecked proposal escaped");
                done = work.step();
            }
            boolean success = expected.equals("accepted");
            check(done == success && accepted(budget) == success && budget.diagnostics().contains(expected) &&
                    (work.latest().plan() != null) == success && !work.latest().status().originalInfeasible(),
                    "expected " + expected + " got " + budget.diagnostics());
        }
        check(budget.reservedBytes() == 0, "probe ownership");
    }

    private static Candidate<String> candidate(String key) { return new Candidate<>(new Amount<>(key, 1), null, false); }

    private static CapturedCatalog.Entry<String> simple(String id, String input, String output) {
        return entry(id, List.of(new Input<>(1, List.of(candidate(input)))), output, 1);
    }

    private static CapturedCatalog.Entry<String> entry(String id, List<Input<String>> slots, String output, long amount) {
        return new CapturedCatalog.Entry<>(id, "binding", new CapturedRecipe<>(slots,
                List.of(new Amount<>(output, amount)), false, false));
    }

    private static GraphRecipe<String> bind(CapturedCatalog.Entry<String> source, int ordinal) {
        try (var domain = source.recipe().domain(budget())) {
            return domain.bind(BigInteger.valueOf(ordinal), source.id() + "#" + ordinal, source.binding());
        }
    }

    private static GraphPlan<String> word(GraphRecipe<String> recipe, Map<String, Long> stock, boolean preserve) {
        return new GraphPlan<>("out", 1, preserve, new PlanStep.Batch(recipe.id(), 1), Map.of(recipe.id(), recipe),
                stock, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
    }

    private static RequestPlanningWork<String> request(CapturedCatalog<String> catalog, Map<String, Long> stock,
                                                        Set<String> external, PlanningBudget budget) {
        return new RequestPlanningWork<>(null, catalog, "out", 1, stock, external, null, false, false,
                "DEFAULT", CatalystPolicy.MINIMAL, false, false, budget, () -> false, ignored -> {});
    }

    private static PlanningBudget budget() {
        var budget = new PlanningBudget(0, WORK, MEMORY, () -> false, System::nanoTime);
        budget.enableMetrics();
        return budget;
    }

    private static boolean accepted(PlanningBudget budget) {
        var counts = budget.candidates().origins().get(PlanningBudget.CandidateOrigin.PLAN_REUSE);
        return counts != null && counts.proposed() == 1 && counts.accepted() == 1;
    }

    private static void check(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
