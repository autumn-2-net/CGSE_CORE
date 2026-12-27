package org.gtlcore.gtlcore.integration.ae2.graph;

import org.gtlcore.gtlcore.config.ConfigHolder;
import org.cgse.core.*;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.crafting.pattern.AEProcessingPattern;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.item.Items;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Real host RequestWork, current binding maps and emitted/used accounting. */
final class GraphPlanReuseIntegrationTest {
    private static Method candidate;
    private static Class<?> requestType;
    private record Run(AeGraphPlan plan, PlanningBudget budget) {}

    static void run(AEKey input, AEKey output) throws Exception {
        // The portable regression tree also supports older host checkouts.
        // Detect the actual new API; don't make the old-host compile depend on it.
        try { candidate = AeGraphPlan.class.getMethod("reuseCandidate"); }
        catch (NoSuchMethodException olderHost) {
            System.out.println("GraphPlanReuseIntegrationTest: SKIP (host predates explicit plan reuse)");
            return;
        }
        requestType = Class.forName(CraftingEngineRouter.class.getName() + "$RequestWork");
        var priorConfig = ConfigHolder.INSTANCE;
        try {
            ConfigHolder.INSTANCE = new ConfigHolder();
            ConfigHolder.INSTANCE.diagnostics.ae2GraphDiagnosticLogging = false;
            ConfigHolder.INSTANCE.ae.ae2GraphFallback = false;
            var firstBinding = pattern(input, output);
            var currentBinding = pattern(input, output);
            check(firstBinding != currentBinding && PatternFingerprint.of(firstBinding).equals(PatternFingerprint.of(currentBinding)),
                    "fresh equivalent binding setup");
            var first = solve(input, output, firstBinding, 10, Set.of(input), 3, CalculationStrategy.REPORT_MISSING_ITEMS, null);
            check(!first.plan.simulation() && candidate.invoke(first.plan) != null, "full initial request must export handle");
            check(first.plan.usedItems().get(input) == 6 && first.plan.emittedItems().get(input) == 0, "initial extraction setup");
            Object handle = candidate.invoke(first.plan);
            var current = solve(input, output, currentBinding, 4, Set.of(input), 3, CalculationStrategy.REPORT_MISSING_ITEMS, handle);
            check(reused(current), "new RequestWork must actually pass the opaque candidate to CGSE");
            check(current.plan.graph().steps() == first.plan.graph().steps(), "same immutable execution program");
            check(current.plan.bindings().get(PatternFingerprint.of(currentBinding)) == currentBinding,
                    "assembly must bind current prepared snapshot, not old pattern objects");
            check(current.plan.usedItems().get(input) == 4 && current.plan.emittedItems().get(input) == 2,
                    "emission must be recalculated from current stock");
            check(current.plan.patternTimes().get(currentBinding) == 3, "pattern counts use current binding");
            var removedEmission = solve(input, output, currentBinding, 4, Set.of(), 3,
                    CalculationStrategy.REPORT_MISSING_ITEMS, handle);
            check(!reused(removedEmission) && removedEmission.plan.simulation() && candidate.invoke(removedEmission.plan) == null,
                    "removed external supply must not retain previous emitted funding or handle");
            var reduced = solve(input, output, currentBinding, 4, Set.of(), 3, CalculationStrategy.CRAFT_LESS, handle);
            check(!reused(reduced) && !reduced.plan.simulation() && reduced.plan.finalOutput().amount() == 2 &&
                    candidate.invoke(reduced.plan) == null, "craft-less quantity cannot export original full request handle");
            var changedAmount = solve(input, output, currentBinding, 10, Set.of(input), 4,
                    CalculationStrategy.REPORT_MISSING_ITEMS, handle);
            check(!reused(changedAmount) && changedAmount.plan.finalOutput().amount() == 4, "new requested amount must search its own plan");
            var refresh = CraftingEngineRouter.class.getMethod("submissionRefresh",
                    appeng.api.networking.security.IActionSource.class, AeGraphPlan.class).invoke(null, null, current.plan);
            var handed = refresh.getClass().getDeclaredMethod("candidate");
            handed.setAccessible(true);
            check(handed.invoke(refresh) == candidate.invoke(current.plan), "confirmation refresh carries exactly this plan's handle");
            changedBeforePublication(input, output, currentBinding);
            alternateStockBeforePublication(input, output, currentBinding);
            System.out.println("GraphPlanReuseIntegrationTest: PASS");
        } finally { ConfigHolder.INSTANCE = priorConfig; }
    }

    @SuppressWarnings("unchecked")
    private static Run solve(AEKey input, AEKey output, IPatternDetails binding, long stock, Set<AEKey> external,
                             long amount, CalculationStrategy strategy, Object handle) throws Exception {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20, () -> false, System::nanoTime, true);
        budget.enableMetrics();
        String id = PatternFingerprint.of(binding);
        var recipe = new GraphRecipe<AEKey>("make", id, List.of(new GraphRecipe.Slot<>(input, 2, 0)), Map.of(output, 1L));
        var compiler = new GraphCompiler<>(List.of(recipe));
        var catalog = new CapturedPatternCatalog(List.of(), 1);
        var prepared = CapturedPatternCatalog.class.getDeclaredField("prepared");
        prepared.setAccessible(true);
        prepared.set(catalog, new CapturedPatternCatalog.Prepared(compiler, Map.of(id, binding), null));
        var structure = new GtlPatternCatalog.Structure(catalog, Set.of(input, output), Set.of(), Set.of(), false, Map.of(), 0);
        var snapshot = new GtlPatternCatalog.Snapshot(structure, Map.of(input, stock), external, 0, false);
        var constructor = requestType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var parameters = constructor.getParameterTypes();
        check(parameters.length == 10 && parameters[9] == candidate.getReturnType(), "unexpected candidate constructor signature");
        var request = new GraphPlanningRequest(budget);
        var work = (PlanningScheduler.Work<ICraftingPlan>) constructor.newInstance(null,
                CompletableFuture.completedFuture(snapshot), output, amount, strategy, budget, null, true, request, handle);
        try (var scheduler = new PlanningScheduler(2, 4, 128, 2_000_000)) {
            var result = (AeGraphPlan) scheduler.submit(work, budget).get(10, TimeUnit.SECONDS);
            check(budget.reservedBytes() == 0, "adapter request leaked memory");
            if (!result.simulation()) PlanVerifier.verify(result.graph());
            return new Run(result, budget);
        }
    }

    /** An initially absent ingredient arrives while a negative result is being computed. */
    @SuppressWarnings("unchecked")
    private static void changedBeforePublication(AEKey input, AEKey output, IPatternDetails binding) throws Exception {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20, () -> false, System::nanoTime, true);
        var id = PatternFingerprint.of(binding);
        var recipe = new GraphRecipe<AEKey>("make", id, List.of(new GraphRecipe.Slot<>(input, 2, 0)), Map.of(output, 1L));
        var compiler = new GraphCompiler<>(List.of(recipe));
        var catalog = new CapturedPatternCatalog(List.of(), 1);
        var prepared = CapturedPatternCatalog.class.getDeclaredField("prepared");
        prepared.setAccessible(true);
        prepared.set(catalog, new CapturedPatternCatalog.Prepared(compiler, Map.of(id, binding), null));
        var structure = new GtlPatternCatalog.Structure(catalog, Set.of(input, output), Set.of(), Set.of(), false, Map.of(), 0);
        var initial = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 1L), Set.of(), 0, false);
        var updated = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 6L), Set.of(), 0, true);
        var constructor = requestType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var work = (PlanningScheduler.Work<ICraftingPlan>) constructor.newInstance(null,
                CompletableFuture.completedFuture(initial), output, 3L, CalculationStrategy.REPORT_MISSING_ITEMS, budget,
                null, true, new GraphPlanningRequest(budget), null);
        var review = requestType.getDeclaredField("publicationCheck");
        review.setAccessible(true);
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.BiConsumer<GtlPatternCatalog.Snapshot, CompletableFuture<GtlPatternCatalog.Snapshot>> refresh =
                (basis, reply) -> {
                    check(basis == initial && checks.incrementAndGet() == 1, "Unexpected duplicate publication check");
                    reply.complete(updated);
                };
        review.set(work, refresh);
        try (var scheduler = new PlanningScheduler(1, 4, 128, 2_000_000)) {
            var plan = (AeGraphPlan) scheduler.submit(work, budget).get(10, TimeUnit.SECONDS);
            check(checks.get() == 1 && !plan.simulation() && plan.usedItems().get(input) == 6,
                    "Stale shortage published after stock arrived");
            check(plan.useJit() && budget.reservedBytes() == 0, "Lost executor selection or leaked request memory");
            PlanVerifier.verify(plan.graph());
        }
    }

    /** The previous preview used two ingots. Three logs can fund the same output independently. */
    @SuppressWarnings("unchecked")
    private static void alternateStockBeforePublication(AEKey input, AEKey output, IPatternDetails binding) throws Exception {
        AEKey log = AEItemKey.of(Items.OAK_LOG), unrelated = AEItemKey.of(Items.STICK);
        var second = pattern(log, 3, output);
        var firstId = PatternFingerprint.of(binding);
        var secondId = PatternFingerprint.of(second);
        var compiler = new GraphCompiler<>(List.of(
                new GraphRecipe<>("first", firstId, List.of(new GraphRecipe.Slot<>(input, 2, 0)), Map.of(output, 1L)),
                new GraphRecipe<>("second", secondId, List.of(new GraphRecipe.Slot<>(log, 3, 0)), Map.of(output, 1L))));
        var catalog = new CapturedPatternCatalog(List.of(), 2);
        var prepared = CapturedPatternCatalog.class.getDeclaredField("prepared");
        prepared.setAccessible(true);
        prepared.set(catalog, new CapturedPatternCatalog.Prepared(compiler, Map.of(firstId, binding, secondId, second), null));
        var structure = new GtlPatternCatalog.Structure(catalog, Set.of(input, log, output), Set.of(), Set.of(), false, Map.of(), 0);
        var initial = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 1L, log, 1L), Set.of(), 0, false);
        var enough = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 1L, log, 3L), Set.of(), 0, true);
        var partial = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 1L, log, 2L), Set.of(), 0, true);
        var noise = new GtlPatternCatalog.Snapshot(structure, Map.of(input, 1L, log, 1L, unrelated, 9L), Set.of(), 0, true);
        var preview = new GraphPlan<>(output, 1, true, new PlanStep.Sequence(List.of()), Map.of(),
                Map.of(input, 2L), Map.of(), Map.of(input, 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        check(initial.sameSources(enough) && initial.affectsPreview(enough, preview), "existing alternative grew from 1 to 3");
        check(!enough.affectsPreview(initial, preview) && !initial.affectsPreview(noise, preview), "unselected shrink or noise");
        var shared = new GraphPlan<>(output, 1, true, new PlanStep.Sequence(List.of()), Map.of(),
                Map.of(input, 2L, log, 1L), Map.of(), Map.of(input, 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        check(initial.affectsPreview(enough, shared) && !enough.affectsPreview(initial, shared),
                "the second route needs more of the same already-funded input");
        var max = BigInteger.valueOf(Long.MAX_VALUE);
        var wide = new GtlPatternCatalog.Snapshot(structure, PlanningInventory.exactSnapshot(
                Map.of(input, BigInteger.ONE, log, max.add(BigInteger.ONE))), Set.of(), 0, true);
        var wider = new GtlPatternCatalog.Snapshot(structure, PlanningInventory.exactSnapshot(
                Map.of(input, BigInteger.ONE, log, max.add(BigInteger.TWO))), Set.of(), 0, true);
        check(wide.stock().equals(wider.stock()) && wide.affectsPreview(wider, preview) &&
                !wider.affectsPreview(wide, preview), "saturated long views hid the exact stock change");

        var constructor = requestType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var review = requestType.getDeclaredField("publicationCheck");
        review.setAccessible(true);
        var retries = requestType.getDeclaredField("publicationRetries");
        retries.setAccessible(true);
        try (var scheduler = new PlanningScheduler(1, 4, 128, 2_000_000)) {
            for (var update : List.of(enough, noise, partial)) {
                var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20, () -> false, System::nanoTime, true);
                var work = (PlanningScheduler.Work<ICraftingPlan>) constructor.newInstance(null,
                        CompletableFuture.completedFuture(initial), output, 1L, CalculationStrategy.REPORT_MISSING_ITEMS, budget,
                        null, true, new GraphPlanningRequest(budget), null);
                var checks = new java.util.concurrent.atomic.AtomicInteger();
                java.util.function.BiConsumer<GtlPatternCatalog.Snapshot, CompletableFuture<GtlPatternCatalog.Snapshot>> refresh =
                        (basis, reply) -> {
                            int pass = checks.incrementAndGet();
                            check(work.activeBudget() == budget, "stock refresh replaced the FULL budget");
                            check(pass == 1 ? basis == initial : pass == 2 && update == partial && basis == partial,
                                    "publication review waited for inventory to settle");
                            reply.complete(pass == 1 ? update : enough);
                        };
                review.set(work, refresh);
                var plan = (AeGraphPlan) scheduler.submit(work, budget).get(10, TimeUnit.SECONDS);
                check(!plan.fallback() && budget.reservedBytes() == 0, "unexpected fallback or memory leak");
                check(retries.getInt(work) == (update == noise ? 0 : 1) && checks.get() == (update == partial ? 2 : 1),
                        "stock must trigger at most one retry and unrelated changes none");
                if (update == enough) {
                    check(!plan.simulation() && plan.usedItems().get(log) == 3 && plan.usedItems().get(input) == 0,
                            "old bill survived a funded alternative");
                    PlanVerifier.verify(plan.graph());
                } else {
                    check(plan.simulation() && plan.graph().missingExact().size() == 1 &&
                            plan.graph().missingExact().containsValue(BigInteger.ONE), "lost the one-item shortage");
                    if (update == noise) check(plan.missingItems().get(input) == 1, "initial bill must miss an ingot");
                }
            }
        }
        System.out.println("NEXT preview stock passed, alternate=1->3, unrelated=0 retries, churn=1 retry, exact wide amounts");
    }

    private static IPatternDetails pattern(AEKey input, AEKey output) {
        return pattern(input, 2, output);
    }

    private static IPatternDetails pattern(AEKey input, long count, AEKey output) {
        var nbt = new CompoundTag();
        var inputs = new ListTag();
        var outputs = new ListTag();
        inputs.add(GenericStack.writeTag(new GenericStack(input, count)));
        outputs.add(GenericStack.writeTag(new GenericStack(output, 1)));
        nbt.put("in", inputs);
        nbt.put("out", outputs);
        return new AEProcessingPattern(AEItemKey.of(Items.PAPER, nbt));
    }

    private static boolean reused(Run run) { return run.budget.diagnostics().matches(".*plan_reuse@[0-9]+: accepted;.*"); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
