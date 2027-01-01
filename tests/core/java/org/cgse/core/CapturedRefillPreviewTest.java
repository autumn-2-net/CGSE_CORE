// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** A dynamic tool must not discard a verified ordinary-material refill plan. */
public final class CapturedRefillPreviewTest {
    private static int checks;

    private record Hammer() implements StateFamily<String> {
        public String id() { return "indestructible-hammer"; }
        public boolean accepts(String key) { return key.equals("hammer"); }
        public long capacity(String key) { return accepts(key) ? Long.MAX_VALUE : 0; }
        public String nominalAfterOne(String key) { return key; }
    }

    public static void main(String[] args) throws Exception {
        for (boolean reverse : List.of(false, true)) {
            var entries = entries();
            if (reverse) java.util.Collections.reverse(entries);
            var catalog = new CapturedCatalog<>(entries);
            for (boolean enabled : List.of(false, true)) {
                var b = budget();
                try (var work = catalog.begin("book", 1, stock(false), false, true, b).conditionalPreviews(enabled)) {
                    while (!work.step()) {}
                    var p = work.result().plan();
                    check(!work.coverage().complete(), "Opaque tool became a complete proof");
                    check(!p.status().executable(), "Unfunded plan became executable");
                    if (enabled) verify(p, stock(false));
                    else check(p.status().unresolved() && p.missingExact().isEmpty(), "Internal view exported a refill");
                }
                check(b.reservedBytes() == 0, "Refill work leaked workspace");
            }
            for (int workers : new int[]{1, 4}) for (boolean supplied : List.of(false, true, false)) {
                var b = budget();
                try (var scheduler = new PlanningScheduler(workers, 1, 64, 2_000_000)) {
                    var request = request(catalog, stock(supplied), false, b);
                    var p = scheduler.submit(request, b).get(30, TimeUnit.SECONDS);
                    check(!request.fallbackMode(), "Conditional preview entered ordinary fallback");
                    check(p.status().executable() == supplied, "Request cached stale missing stock");
                    check(request.reuseCandidate() != null == supplied, "Unfunded preview became a reusable feasible plan");
                    if (!supplied) verify(p, stock(false));
                    else PlanVerifier.verify(p);
                }
                check(b.reservedBytes() == 0, "Request leaked workspace");
            }
        }
        laterCandidate(); limitHandoff(); durabilityRefills(); interruptedRecovery();
        recoveredSources(); rejectedSources(); recoveryArchive();
        System.out.println("CapturedRefillPreviewTest: assertions=" + checks);
    }

    private static void recoveredSources() {
        var tool = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>("tool:3", 1), "tool:2", false, false, new Worn())));
        var entries = List.of(entry("idle", List.of(tool), "unrelated"),
                entry("finish", List.of(input("A", 2)), "book"),
                entry("make", List.of(input("B", 1)), "A"),
                entry("back", List.of(input("A", 1)), "B"));
        for (var mode : GraphMode.values()) for (long amount : new long[]{1, Long.MAX_VALUE}) {
            var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
            try (var work = new CapturedCatalog<>(entries).begin("book", amount, Map.of("tool:3", 1L), true, true, b)
                    .graphMode(mode).conditionalPreviews(true)) {
                while (!work.step()) {}
                var p = work.result().plan();
                var view = new PlanRingView<>(p, p.patternTimesExact().keySet());
                var references = view.rows().stream().filter(r -> r.kind() == PlanRingView.Kind.RECIPE &&
                        r.count().signum() == 0).map(PlanRingView.Row::id).toList();
                if (mode == GraphMode.ACYCLIC) {
                    check(references.isEmpty() && p.refillCycles().isEmpty() && !work.latest().status().originalInfeasible(), "Restored ACYCLIC sources");
                    continue;
                }
                check(p.status().conditionalPreview(), "Lost the supported physical preview");
                verifyFunded(p, Map.of("tool:3", 1L));
                check(p.missingExact().equals(Map.of("B", BigInteger.valueOf(amount).multiply(BigInteger.TWO))) &&
                        p.missingBoundary("B").source() == GraphPlan.MissingSource.CYCLE_BOUNDARY, "Lost physical refill boundary");
                check(references.equals(List.of("back#0")) && p.refillCycles().size() == 1,
                        "A renamed execution appeared as a second source " + references);
                check(PlanVerifier.initialExact(p.steps(), p.recipes(), "book", amount, p.seeds()).equals(p.initialExact()),
                        "Reference changed the physical word");
            }
            check(b.reservedBytes() == 0, "Recovered source workspace leak");
        }
    }

    private static void rejectedSources() {
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 1L));
        var back = new GraphRecipe<>("back", "back", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("B", 1L));
        var original = new GraphPlan<>("A", 1, false, new PlanStep.Batch("make", 1), Map.of("make", make),
                make.inputs(), Map.of(), make.inputs(), PlanningStatus.refill(false), 0, 0)
                .withMissingSources(GraphPlan.MissingSource.CYCLE_BOUNDARY, Map.of()).withRefillCycles(List.of(List.of(make, back)));
        for (String reason : List.of("key", "amount", "slot", "output", "collision", "traceMemory", "memory")) {
            long bytes = reason.equals("memory") ? 192L : reason.equals("traceMemory") ? 416L : 64L << 20;
            var b = new PlanningBudget(0, 4_000_000, bytes, () -> false, System::nanoTime);
            String id = reason.equals("collision") ? "back" : "renamed";
            var replacement = new GraphRecipe<>(id, "make", List.of(new GraphRecipe.Slot<>(reason.equals("key") ? "ore" : "B",
                    reason.equals("amount") ? 2 : 1, reason.equals("slot") ? 3 : -1)), Map.of("A", reason.equals("output") ? 2L : 1L));
            var retry = new GraphPlan<>("A", 1, false, new PlanStep.Batch(id, 1), Map.of(id, replacement), replacement.inputs(),
                    Map.of(), replacement.inputs(), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
            try (var sources = new CapturedRefillSources<>(original, retry, b)) {
                while (!sources.step()) {}
                check(sources.result() == retry && retry.refillCycles().isEmpty(), "Invalid remap " + reason);
            }
            check(b.reservedBytes() == 0 && b.searchWork() == 0 && b.compilationWork() == 0, "Metadata spent solver quota");
        }
    }

    private static void laterCandidate() {
        var choices = new ArrayList<CapturedRecipe.Candidate<String>>();
        for (int i = 0; i < 300; i++) choices.add(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("raw" + i, 1), null, false));
        var recipe = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, choices)), List.of(new CapturedRecipe.Amount<>("book", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe)));
        var b = budget();
        try (var work = catalog.begin("book", 1, Map.of("raw299", 1L), false, true, b).conditionalPreviews(true)) {
            while (!work.step()) {}
            check(work.result().plan().status().executable(), "Refill preview preempted a funded later candidate");
            check(work.result().plan().missingExact().isEmpty(), "Omitted candidate was charged as missing");
            PlanVerifier.verify(work.result().plan());
        }
        check(b.reservedBytes() == 0, "Later candidate leaked");
    }

    private static void limitHandoff() {
        var b = budget();
        long first;
        try (var work = new CapturedCatalog<>(entries()).begin("book", 1, stock(false), false, true, b).conditionalPreviews(true)) {
            while (work.latest().plan() == null) check(!work.step(), "Preview never published");
            verify(work.latest().plan(), stock(false));
            first = b.searchWork();
        }
        check(b.reservedBytes() == 0 && first > 1, "Calibration did not cover a live delivery");
        for (long cap : new long[]{first - 1, first, first + 1}) {
            var limited = new PlanningBudget(0, cap, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
            try (var work = new CapturedCatalog<>(entries()).begin("book", 1, stock(false), false, true, limited)
                    .conditionalPreviews(true)) {
                CapturedCatalog.Result<String> answer;
                try {
                    while (!work.step()) {}
                    answer = work.result();
                } catch (PlanningBudget.Exhausted stop) {
                    check(stop.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "Unexpected resource limit");
                    answer = work.limited(stop);
                }
                check(!answer.coverage().complete() && !work.latest().status().originalInfeasible(), "Limit promoted a partial proof");
                var plan = answer.plan();
                if (cap >= first || plan.status().conditionalPreview()) verify(plan, stock(false));
                else check(!plan.status().executable() && plan.missingExact().isEmpty() && plan.status().proof() != PlanningStatus.Proof.INFEASIBLE,
                        "Unpaid preview escaped before the handoff");
                check(limited.workRejected() && limited.remainingWork() == 0, "Missed the hard search boundary");
            }
            check(limited.reservedBytes() == 0, "Handoff leaked");
        }
    }

    private static RequestPlanningWork<String> request(CapturedCatalog<String> catalog, Map<String, Long> stock, boolean craftLess, PlanningBudget b) {
        return new RequestPlanningWork<>(new GraphCompiler<String>(List.of()), "book", 1, stock, Set.of(), null,
                false, craftLess, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, false, true, b, () -> false,
                report -> { throw new AssertionError("Unexpected fallback"); }).capturedCatalog(catalog);
    }

    private static void verify(GraphPlan<String> p, Map<String, Long> stock) {
        check(p.status().conditionalPreview() && p.status().proof() == PlanningStatus.Proof.OPEN, "Lost conditional scope: " + p.status());
        check(p.missing().equals(Map.of("raw", 2L, "other", 1L)), "Changed refill quantities: " + p.missing());
        verifyFunded(p, stock);
    }

    private static void verifyFunded(GraphPlan<String> p, Map<String, Long> stock) {
        check(p.status().conditionalPreview() && p.seedOptimality() == null && p.refillOptimality() == null,
                "Exported unsupported optimality");
        for (var other : p.alternatives()) {
            check(other.alternatives().isEmpty() && other.target().equals(p.target()) && other.amount() == p.amount()
                    && other.preserveSeeds() == p.preserveSeeds(), "Foreign or nested tool option");
            verifyFunded(other, stock);
        }
        var gaps = new java.util.HashMap<String, BigInteger>();
        for (var e : p.initialExact().entrySet()) {
            var deficit = e.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(e.getKey(), 0L)));
            if (deficit.signum() > 0) gaps.put(e.getKey(), deficit);
        }
        check(gaps.equals(p.missingExact()), "Unaccounted initial stock");
        var funded = new GraphPlan<>(p.target(), p.amount(), p.preserveSeeds(), p.steps(), p.recipes(), p.initialExact(),
                p.seeds(), Map.of(), PlanningStatus.funded(), p.searchNodes(), p.planningNanos());
        PlanVerifier.verify(funded);
        if (funded.initialExact().values().stream().anyMatch(n -> n.bitLength() > 63)) {
            try { PlanVerifier.verifyRuntimeInventory(funded); throw new AssertionError("Truncated wide first payment"); }
            catch (ArithmeticException expected) { checks++; }
        } else PlanVerifier.verifyRuntimeInventory(funded);
    }

    private record Worn() implements StateFamily<String> {
        public String id() { return "finite-tool"; }
        public boolean accepts(String key) { return key.startsWith("tool:"); }
        public long capacity(String key) { return accepts(key) ? Long.parseLong(key.substring(5)) : 0; }
        public String nominalAfterOne(String key) { return capacity(key) <= 1 ? null : "tool:" + (capacity(key) - 1); }
    }

    private static void durabilityRefills() throws Exception {
        for (int scenario = 0; scenario < 5; scenario++) for (boolean reverse : List.of(false, true)) {
            var rule = new Worn();
            var tool = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("tool:3", 1), "tool:2", false, false, rule)));
            var inputs = new ArrayList<>(List.of(input("raw", 2), tool));
            if (scenario == 1) inputs.add(tool); // Two simultaneous tools, with distinct durability.
            var entries = new ArrayList<>(List.of(entry("ring", inputs, "ring"),
                    entry("bundle", List.of(input("ring", 3), input("other", 4)), "book")));
            var stock = new java.util.LinkedHashMap<>(Map.of("raw", 4L, "other", 3L));
            if (scenario == 0) stock.put("tool:3", 1L);
            if (scenario == 1) { stock.put("tool:4", 1L); stock.put("tool:3", 1L); }
            if (scenario == 2) { stock.put("tool:1", 1L); entries.add(entry("forge", List.of(input("metal", 2)), "tool:3")); }
            if (scenario == 3) { /* Truly absent tool: retain a verified physical-tool refill. */ }
            if (scenario == 4) stock.put("tool:1", 3L); // Multiple short-lived physical entities.
            if (reverse) java.util.Collections.reverse(entries);
            var b = budget(); var catalog = new CapturedCatalog<>(entries);
            try (var scheduler = new PlanningScheduler(1, 1, 32, 2_000_000)) {
                var request = request(catalog, stock, false, b);
                var plan = scheduler.submit(request, b).get(30, TimeUnit.SECONDS);
                check(plan.status().conditionalPreview() && !request.fallbackMode(), "Tool refill lost its scope");
                verifyFunded(plan, stock);
                if (scenario != 3) check(plan.missing().keySet().stream().noneMatch(rule::accepts), "Counted tool uses as missing entities: " + scenario + "/" + plan.missing());
                if (scenario == 2) check(plan.missing().getOrDefault("metal", 0L) == 2, "Failed to manufacture exactly one replacement tool: " + plan.missing());
                if (scenario == 3) check(plan.missing().keySet().stream().anyMatch(rule::accepts), "Invented an absent tool");
                var supplied = new java.util.LinkedHashMap<>(stock);
                plan.missing().forEach((key, count) -> supplied.merge(key, count, Math::addExact));
                var retryBudget = budget();
                var retried = scheduler.submit(request(catalog, supplied, false, retryBudget), retryBudget).get(30, TimeUnit.SECONDS);
                check(retried.status().executable(), "The advertised refill did not solve on a fresh request");
                PlanVerifier.verify(retried);
                check(retryBudget.reservedBytes() == 0, "Funded request leaked");
            }
            check(b.reservedBytes() == 0, "Tool refill recovery leaked");
        }
    }

    /** Four A can consume B or C. Reserving three B and two C for final
     * assembly leaves only three inputs, so both one-unit loans are tight.
     * Recovering the tool once must not lose the other material choice. */
    private static void recoveryArchive() {
        var tokens = new ArrayList<CapturedRecipe.Candidate<String>>();
        var held = new java.util.LinkedHashMap<String, Long>();
        held.put("B", 5L); held.put("C", 3L); held.put("tool:3", 1L);
        for (int i = 0; i < 257; i++) {
            String key = "part" + i;
            tokens.add(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1), null, false));
            held.put(key, 1L);
        }
        var tool = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>("tool:3", 1), "tool:2", false, false, new Worn())));
        var rows = List.of(entry("finish", List.of(input("A", 4), input("B", 3), input("C", 2),
                        new CapturedRecipe.Input<>(1, tokens, CapturedRecipe.InputMode.INDIVISIBLE), tool), "book"),
                entry("b2a", List.of(input("B", 1)), "A"), entry("c2a", List.of(input("C", 1)), "A"));
        for (boolean preserve : List.of(false, true)) for (boolean stop : List.of(false, true)) {
            var b = budget();
            try (var work = new CapturedCatalog<>(rows).begin("book", 1, held, preserve, true, b)
                    .conditionalPreviews(true)) {
                boolean cut = false;
                while (!work.step()) {
                    var published = work.latest().plan();
                    if (stop && published != null && bothLoans(published)) {
                        verifyFunded(published, held);
                        work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                        cut = true;
                        break;
                    }
                }
                var plan = work.result().plan();
                check(cut == stop && bothLoans(plan), "Tool recovery dropped a verified raw-material loan");
                verifyFunded(plan, held);
            }
            check(b.reservedBytes() == 0, "Leaked recovered tool options");
        }
    }

    private static boolean bothLoans(GraphPlan<String> plan) {
        var debts = new java.util.HashSet<Map<String, BigInteger>>();
        debts.add(plan.missingExact());
        for (var other : plan.alternatives()) debts.add(other.missingExact());
        return debts.contains(Map.of("B", BigInteger.ONE)) && debts.contains(Map.of("C", BigInteger.ONE));
    }

    private static void interruptedRecovery() {
        for (var limit : List.of(PlanningStatus.Stop.SEARCH_LIMIT, PlanningStatus.Stop.MEMORY_LIMIT, PlanningStatus.Stop.TIMEOUT)) {
            var clock = new AtomicLong();
            var b = new PlanningBudget(1, 4_000_000, 64L << 20, () -> false, clock::get);
            try (var work = new CapturedCatalog<>(entries()).begin("book", 1, stock(false), false, true, b).conditionalPreviews(true)) {
                while (work.latest().plan() == null || !work.latest().plan().status().conditionalPreview())
                    check(!work.step(), "No published preview before completion");
                var stop = SupportRetentionTest.exhaust(b, clock, limit);
                long spent = b.nodes();
                var result = work.limited(stop);
                check(b.nodes() == spent, "Recovery restarted after receipt publication");
                verify(result.plan(), stock(false));
                check(!result.coverage().complete(), "Interrupted recovery gained a global proof");
            }
            check(b.reservedBytes() == 0, "Interrupted recovery leaked");
        }
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var b = new PlanningBudget(0, 4_000_000, 64L << 20, cancelled::get, System::nanoTime);
        try (var work = new CapturedCatalog<>(entries()).begin("book", 1, stock(false), false, true, b).conditionalPreviews(true)) {
            while (work.latest().plan() == null || !work.latest().plan().status().conditionalPreview())
                check(!work.step(), "No cancellation boundary");
            cancelled.set(true);
            try { work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT)); throw new AssertionError("Cancellation returned a refill"); }
            catch (java.util.concurrent.CancellationException expected) { checks++; }
        }
        check(b.reservedBytes() == 0, "Cancelled refill leaked");
    }

    private static List<CapturedCatalog.Entry<String>> entries() {
        var tool = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("hammer", 1), "hammer", false, false, new Hammer())));
        return new ArrayList<>(List.of(entry("ring", List.of(input("raw", 2), tool), "ring"),
                entry("bundle", List.of(input("ring", 3), input("other", 4)), "book")));
    }
    private static CapturedRecipe.Input<String> input(String key, long amount) {
        return new CapturedRecipe.Input<>(amount, List.of(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1), null, false)));
    }
    private static CapturedCatalog.Entry<String> entry(String id, List<CapturedRecipe.Input<String>> inputs, String output) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, List.of(new CapturedRecipe.Amount<>(output, 1)), false, false));
    }
    private static Map<String, Long> stock(boolean supplied) { return Map.of("raw", supplied ? 6L : 4L, "other", supplied ? 4L : 3L, "hammer", 1L); }
    private static PlanningBudget budget() { return new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime); }
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
}
