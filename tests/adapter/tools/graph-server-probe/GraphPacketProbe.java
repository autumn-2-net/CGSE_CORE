package org.gtlcore.test;

import org.gtlcore.gtlcore.integration.ae2.crafting.ICraftingPlanSummaryEntry;
import org.gtlcore.gtlcore.integration.ae2.graph.GtlPatternCatalog;
import org.gtlcore.gtlcore.integration.ae2.graph.PatternFingerprint;
import org.gtlcore.gtlcore.integration.ae2.graph.GraphRequestTracker;
import org.gtlcore.gtlcore.integration.ae2.graph.GraphPlanSummaryView;
import org.gtlcore.gtlcore.integration.ae2.graph.GraphRingView;
import org.gtlcore.gtlcore.integration.ae2.graph.GraphSummaryContext;
import org.gtlcore.gtlcore.integration.ae2.graph.AeGraphPlan;
import org.cgse.core.*;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraftforge.fml.common.Mod;

import appeng.api.stacks.AEKey;
import appeng.api.stacks.GenericStack;
import appeng.api.stacks.KeyCounter;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionSource;
import appeng.me.service.CraftingService;
import appeng.menu.me.crafting.CraftingPlanSummary;
import appeng.menu.me.crafting.CraftingPlanSummaryEntry;
import com.electronwill.nightconfig.core.CommentedConfig;
import com.neuvillette.ae2ct.Config;
import com.neuvillette.ae2ct.api.CraftingTreeHelper;
import com.neuvillette.ae2ct.api.ICraftingPlanSummary;
import com.neuvillette.ae2ct.api.RecipeHelper;
import io.netty.buffer.Unpooled;

import java.util.ArrayDeque;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import com.gregtechceu.gtceu.api.data.tag.TagPrefix;
import com.gregtechceu.gtceu.common.data.GTMaterials;
import org.leodreamer.wildcard_pattern.gui.GenericGTTag;
import org.leodreamer.wildcard_pattern.wildcard.WildcardPatternLogic;
import org.leodreamer.wildcard_pattern.wildcard.impl.TagIOComponent;
import org.leodreamer.wildcard_pattern.wildcard.impl.SimpleIOComponent;
import org.leodreamer.wildcard_pattern.wildcard.WildcardPatternData;

/** Opt-in test mod for an isolated production Forge server. Never included in Core. */
@Mod("gtlgraphprobe")
public final class GraphPacketProbe {

    public GraphPacketProbe() {
        System.out.println("[Graph Probe] Core code_source=" + AeGraphPlan.class.getProtectionDomain().getCodeSource().getLocation());
        System.out.println("[Graph Probe] node_fee_class=" + PlanNodeCost.class.getProtectionDomain().getCodeSource().getLocation());
    }

    public static void inspectBindings(IGrid grid, Level level, appeng.api.networking.crafting.ICraftingPlan supplied) {
        var plan = (AeGraphPlan) supplied;
        var host = (org.gtlcore.gtlcore.integration.ae2.graph.GraphCpuHost) java.lang.reflect.Proxy.newProxyInstance(
                GraphPacketProbe.class.getClassLoader(), new Class<?>[]{org.gtlcore.gtlcore.integration.ae2.graph.GraphCpuHost.class},
                (proxy, method, args) -> method.getName().equals("level") ? level : null);
        var adapter = new org.gtlcore.gtlcore.integration.ae2.graph.GtlExecutionAdapter(host, null);
        adapter.services((CraftingService) grid.getCraftingService(), grid.getEnergyService());
        for (var entry : plan.graph().patternTimes().entrySet()) {
            var recipe = plan.graph().recipes().get(entry.getKey());
            var resolved = adapter.resolve(recipe);
            System.out.println("[Graph Reuse] binding=" + recipe.binding() + " runs=" + entry.getValue() + " resolved=" + (resolved != null) + " slots=" + recipe.slots() + " outputs=" + recipe.outputs());
            if (resolved == null) for (var output : recipe.outputs().keySet()) for (var pattern : grid.getCraftingService().getCraftingFor(output)) {
                System.out.println("[Graph Reuse] candidate=" + PatternFingerprint.of(pattern) + " definition=" + pattern.getDefinition());
                for (int i = 0; i < pattern.getInputs().length; i++) {
                    var input = pattern.getInputs()[i];
                    System.out.println("[Graph Reuse] input=" + i + " multiplier=" + input.getMultiplier() + " possible=" + java.util.Arrays.toString(input.getPossibleInputs()));
                }
            }
        }
    }

    /** Fault injection: an addon changes effective data without posting a provider revision. */
    public static void rejectStaleBinding(IGrid grid, Level level, IActionSource source,
            appeng.api.networking.crafting.ICraftingCPU cpu, appeng.api.networking.crafting.ICraftingPlan supplied) throws Exception {
        var plan = (AeGraphPlan) supplied;
        check(!plan.simulation() && !cpu.isBusy(), "Fault test requires a feasible plan and idle CPU");
        var service = (CraftingService) grid.getCraftingService();
        var stock = new KeyCounter(); grid.getStorageService().getInventory().getAvailableStacks(stock);
        var tracker = (GraphRequestTracker) service;
        long version = tracker.gtlcore$graphProviderGeneration();
        var recipe = plan.graph().recipes().get(plan.graph().patternTimes().keySet().iterator().next());
        var pattern = plan.bindings().get(recipe.binding());
        var outputs = pattern.getOutputs();
        var original = outputs[0];
        try {
            outputs[0] = new GenericStack(original.what(), original.amount() + 1);
            var rejected = service.submitJob(plan, null, cpu, false, source);
            check(rejected.errorCode() == appeng.api.networking.crafting.CraftingSubmitErrorCode.INCOMPLETE_PLAN,
                    "Changed pattern was not rejected");
            check(!cpu.isBusy(), "Rejected plan took ownership of CPU");
        } finally { outputs[0] = original; }
        check(tracker.gtlcore$graphProviderGeneration() == version, "Fault unexpectedly posted provider event");
        var after = new KeyCounter(); grid.getStorageService().getInventory().getAvailableStacks(after);
        check(countersEqual(stock, after), "Rejected preflight transferred inventory");
        // Submission invalidates the live service's catalog. It has no AE service accessor.
        java.lang.reflect.Field catalogField = null;
        for (var field : service.getClass().getDeclaredFields()) if (field.getType() == GtlPatternCatalog.class) catalogField = field;
        check(catalogField != null, "Missing service catalog"); catalogField.setAccessible(true);
        var catalog = (GtlPatternCatalog) catalogField.get(service);
        var target = plan.graph().target();
        var retry = snapshot(catalog, grid, service, level, source, target);
        check(!retry.cacheHit(), "Rejected binding still reused by next calculation");
        var budget = new PlanningBudget(0, 1_000_000, () -> false);
        try {
            var pending = catalog.begin(grid, service, level, source, target, budget);
            try {
                catalog.invalidateBinding(recipe.binding());
                while (!pending.step()) {}
                // In-flight readers may finish on their immutable input; only the next capture tests reuse.
                check(pending.result().structure().resources().equals(retry.structure().resources()),
                        "In-flight reader lost its recipe dependencies");
            } catch (IllegalStateException failure) {
                // Before immutable snapshots, the published host rejected the in-flight reader.
                if ((Object) pending instanceof AutoCloseable ||
                        !"GRAPH_BINDING_INVALIDATED_DURING_SNAPSHOT".equals(failure.getMessage())) throw failure;
            } finally {
                if ((Object) pending instanceof AutoCloseable task) task.close();
            }
        } finally { budget.closeMemory(); }
        var fresh = snapshot(catalog, grid, service, level, source, target);
        check(!fresh.cacheHit() && fresh.structure().catalog() != retry.structure().catalog(),
                "Invalidated in-progress snapshot republished stale catalog");
        var warm = snapshot(catalog, grid, service, level, source, target);
        check(warm.cacheHit() && warm.structure().catalog() == fresh.structure().catalog(),
                "Replacement catalog was not reusable");
        System.out.println("[Graph Reuse] PASS: unannounced pattern mutation rejected, no inventory transfer, retry evicts catalog, pending snapshot cannot republish it");
    }

    public static java.util.concurrent.CompletableFuture<String> benchmark(IGrid grid, Level level, IActionSource source,
            AEKey target, long amount) {
        long start = System.nanoTime();
        var old = new appeng.crafting.CraftingCalculation(level, grid, () -> source, new GenericStack(target, amount),
                appeng.api.networking.crafting.CalculationStrategy.REPORT_MISSING_ITEMS);
        long setup = System.nanoTime() - start;
        long graphStart = System.nanoTime();
        var graph = (java.util.concurrent.CompletableFuture<appeng.api.networking.crafting.ICraftingPlan>) grid.getCraftingService()
                .beginCraftingCalculation(level, () -> source, target, amount,
                        appeng.api.networking.crafting.CalculationStrategy.REPORT_MISSING_ITEMS);
        var graphTime = graph.thenApply(after -> new Object[]{after, System.nanoTime() - graphStart});
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            long run = System.nanoTime();
            var before = old.run();
            long nanos = System.nanoTime() - run;
            return graphTime.thenApply(timed -> {
                var after = (appeng.api.networking.crafting.ICraftingPlan) timed[0];
                check(before.simulation() == after.simulation(), "A/B feasibility differs");
                check(before.finalOutput().equals(after.finalOutput()), "A/B target differs");
                check(countersEqual(before.usedItems(), after.usedItems()), "A/B physical input differs");
                check(countersEqual(before.missingItems(), after.missingItems()), "A/B missing input differs");
                check(before.patternTimes().equals(after.patternTimes()), "A/B recipe counts differ");
                check(before.bytes() == after.bytes(), "A/B CPU capacity differs: " + before.bytes() + " / " + after.bytes());
                return "[Graph A/B] amount=" + amount + " baseline_setup_ms=" + setup / 1e6 + " max_fast_ms=" + nanos / 1e6 +
                        " graph_wall_ms=" + (Long) timed[1] / 1e6 + " graph_solver_ms=" + ((AeGraphPlan) after).graph().planningNanos() / 1e6 +
                        " baseline_bytes=" + before.bytes() + " graph_bytes=" + after.bytes() + " physical_inputs_and_recipe_counts=equal";
            });
        }).thenCompose(result -> result);
    }

    private static boolean countersEqual(KeyCounter a, KeyCounter b) {
        for (var entry : a) if (b.get(entry.getKey()) != entry.getLongValue()) return false;
        for (var entry : b) if (a.get(entry.getKey()) != entry.getLongValue()) return false;
        return true;
    }

    private static TagIOComponent tag(TagPrefix prefix, long count) {
        return new TagIOComponent(new GenericGTTag(prefix, null), count);
    }

    private static WildcardPatternData dustToIngot(AEKey fuel, int output) {
        return new WildcardPatternData(List.of(tag(TagPrefix.dust, 1), new SimpleIOComponent(fuel, 1)),
                List.of(tag(TagPrefix.ingot, output)), java.util.Set.of());
    }

    private static IPatternDetails ironPattern(WildcardPatternLogic logic, Level level) {
        var data = logic.getData();
        var excluded = logic.getMaterialPatterns(false).stream()
                .map(pattern -> pattern.material()).filter(material -> !material.equals(GTMaterials.Iron))
                .collect(java.util.stream.Collectors.toSet());
        logic.setData(new WildcardPatternData(data.inputs(), data.outputs(), excluded));
        var iron = logic.generateAllPatterns(level).toList();
        check(iron.size() == 1, "Expected exactly one iron wildcard pattern");
        return iron.get(0);
    }

    public static void installWildcard(org.gtlcore.gtlcore.integration.wildcard.MEWildcardPatternBufferPartMachine machine,
            ItemStack stack, AEKey fuel, int output) {
        var logic = WildcardPatternLogic.on(stack);
        logic.setData(dustToIngot(fuel, output));
        machine.getTerminalPatternInventory().setItemDirect(0, stack);
        check(machine.getAvailablePatterns().size() > 10, "Real buffer did not expand wildcard");
        System.out.println("[Graph Probe] real wildcard buffer expanded=" + machine.getAvailablePatterns().size() + " output_each=" + output);
    }

    public static void wildcardSlots(org.gtlcore.gtlcore.integration.wildcard.MEWildcardPatternBufferPartMachine machine,
            IPatternDetails expected, long runs) throws Exception {
        var field = machine.getClass().getDeclaredField("internalSlots"); field.setAccessible(true);
        var slots = (List<?>) field.get(machine);
        int index = machine.getAvailablePatterns().indexOf(expected);
        check(index > 0, "Fixture must target an expanded slot beyond physical slot zero");
        for (int i = 0; i < slots.size(); i++) {
            var slot = slots.get(i);
            var method = slot.getClass().getMethod("getItemInventory"); method.setAccessible(true);
            var inventory = (it.unimi.dsi.fastutil.objects.Object2LongMap<?>) method.invoke(slot);
            if (i != index || runs == 0) check(inventory.isEmpty(), "Inputs entered wrong expanded slot");
            else for (var input : expected.getInputs()) {
                var possible = input.getPossibleInputs()[0];
                check(inventory.getLong(possible.what()) == possible.amount() * input.getMultiplier() * runs, "Expanded slot quantity mismatch");
            }
        }
        System.out.println("[Graph Probe] PASS: actual wildcard buffer expanded slot=" + index + " runs=" + runs + " physical_pattern_slots=1");
    }

    public static void tunnelOutput(appeng.parts.p2p.P2PTunnelPart<?> part, boolean output) throws Exception {
        var method = appeng.parts.p2p.P2PTunnelPart.class.getDeclaredMethod("setOutput", boolean.class);
        method.setAccessible(true); method.invoke(part, output);
    }

    public static void catalog(IGrid grid, Level level, IActionSource source, IGridNode provider, AEKey target) throws Exception {
        var service = (CraftingService) grid.getCraftingService();
        var catalog = new GtlPatternCatalog();
        var first = snapshot(catalog, grid, service, level, source, target);
        var originalResources = new java.util.LinkedHashSet<>(first.structure().resources());
        var originalDependencies = new HashMap<>(first.structure().dependencies());
        var originalStock = new HashMap<>(first.stock());
        var warm = snapshot(catalog, grid, service, level, source, target);
        check(warm.cacheHit() && first.structure().catalog() == warm.structure().catalog(), "Warm structure was not shared");
        var tracker = (GraphRequestTracker) service;
        long revision = tracker.gtlcore$graphProviderGeneration();
        service.refreshNodeCraftingProvider(provider);
        check(tracker.gtlcore$graphProviderGeneration() == revision + 2, "Two same-tick provider edits lost a revision");
        var after = snapshot(catalog, grid, service, level, source, target);
        check(after.cacheHit() && after.structure().catalog() == first.structure().catalog(), "Unchanged dependencies discarded compiled graph");
        check(first.stock().equals(after.stock()), "Structure reuse changed stock snapshot");
        check(originalResources.equals(first.structure().resources()) && originalResources.equals(after.structure().resources()) &&
                originalDependencies.equals(first.structure().dependencies()) && originalStock.equals(first.stock()),
                "Published capture resources changed during reuse");
        try {
            first.structure().resources().clear();
            throw new AssertionError("Published resource snapshot is mutable");
        } catch (UnsupportedOperationException expected) {}
        try {
            first.structure().dependencies().clear();
            throw new AssertionError("Published dependency snapshot is mutable");
        } catch (UnsupportedOperationException expected) {}
        try {
            first.stock().clear();
            throw new AssertionError("Published stock snapshot is mutable");
        } catch (UnsupportedOperationException expected) {}
        System.out.println("[Graph Probe] PASS: actual provider remove/add in one tick advances twice; dependency-identical structure cache retained");
    }

    private static GtlPatternCatalog.Snapshot snapshot(GtlPatternCatalog catalog, IGrid grid,
                                                       CraftingService service, Level level, IActionSource source, AEKey target) {
        var budget = new PlanningBudget(0, 1_000_000, () -> false);
        try { return catalog.capture(grid, service, level, source, target, budget); }
        finally { budget.closeMemory(); }
    }

    /** Real addon expansion, not a hand-written replacement for wildcard semantics. */
    public static void wildcards(Level level, ItemStack wildcard, AEKey fuel, AEKey product) throws Exception {
        var logic = WildcardPatternLogic.on(wildcard);
        logic.setData(dustToIngot(fuel, 1));
        var outward = logic.generateAllPatterns(level).toList();
        check(outward.size() > 10, "Wildcard did not expand registered materials");
        var fingerprints = new HashMap<String, PatternFingerprint.Values>();
        int duplicates = 0;
        var recipes = new ArrayList<GraphRecipe<AEKey>>();
        for (var pattern : outward) {
            String id = PatternFingerprint.of(pattern);
            var captured = PatternFingerprint.capture(pattern);
            check(id.equals(new PatternFingerprint.Context().of(captured)), "Captured wildcard fingerprint differs");
            var previous = fingerprints.putIfAbsent(id, captured);
            if (previous != null) {
                // Addon material aliases can expand to the very same concrete
                // pattern. Accept only identical values, never a hash collision.
                check(previous.equals(captured), "Different wildcard semantics collapsed into one identity: " +
                        previous + " vs " + captured);
                if (++duplicates <= 3) System.out.println("[Graph Probe] identical wildcard expansion: inputs=" +
                        captured.inputs() + " outputs=" + captured.outputs());
                continue;
            }
            var variants = GraphFixtureDump.probeRecipes(pattern, id, level);
            check(variants.size() == 1, "Concrete wildcard processing pattern was not normalized");
            recipes.addAll(variants);
        }
        var ironForward = ironPattern(logic, level);
        AEKey dust = ironForward.getInputs()[0].getPossibleInputs()[0].what();
        // Input condensation need not preserve slot order: find the material input.
        for (var input : ironForward.getInputs()) for (var possible : input.getPossibleInputs())
            if (!possible.what().equals(fuel)) dust = possible.what();
        AEKey ingot = ironForward.getOutputs()[0].what();
        logic.setData(new WildcardPatternData(List.of(tag(TagPrefix.ingot, 1)),
                List.of(tag(TagPrefix.dust, 1), new SimpleIOComponent(product, 1)), java.util.Set.of()));
        var back = ironPattern(logic, level);
        String oldBinding = PatternFingerprint.of(back);
        var returning = GraphFixtureDump.probeRecipes(back, oldBinding, level);
        recipes.addAll(returning);
        var compiler = new GraphCompiler<>(recipes);
        var graph = compiler.compile(product, Map.of(), java.util.Set.of(), new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime));
        check(graph.regions().stream().anyMatch(region -> region.cyclic() && region.recipes().size() == 2), "Expanded wildcard back-edge was lost");
        var planner = new GraphPlanner<>(compiler);
        var plan = planner.plan(product, 100, Map.of(dust, 1L, fuel, 100L), true, true, new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime));
        check(plan.status().executable(), "Productive wildcard recovery loop rejected: " + plan.status());
        PlanVerifier.verify(plan);
        check(plan.initial().get(dust) == 1 && plan.initial().get(fuel) == 100, "Wildcard initial inventory changed");
        check(plan.seeds().get(dust) == 1, "Wildcard catalyst was not preserved");
        var unseeded = planner.plan(product, 100, Map.of(fuel, 100L), true, true, new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime));
        check(!unseeded.status().executable(), "Wildcard cycle created a seed from future output");
        logic.setData(new WildcardPatternData(logic.getData().inputs(), List.of(tag(TagPrefix.dust, 2)), java.util.Set.of()));
        var changed = ironPattern(logic, level);
        check(!oldBinding.equals(PatternFingerprint.of(changed)), "Changing wildcard output reused stale binding");
        System.out.println("[Graph Probe] PASS: real wildcard expansion (" + outward.size() + " entries, " +
                fingerprints.size() + " distinct patterns, " + duplicates + " identical aliases), distinct semantic fingerprints, " +
                "two-recipe recovery SCC, exact seed/fuel, no-seed rejection and changed-output identity; ingot=" + ingot);
    }

    public static CraftingPlanSummary roundTrip(CraftingPlanSummary source) {
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            source.write(buffer);
            var copy = CraftingPlanSummary.read(buffer);
            check(buffer.readableBytes() == 0, "Unread summary bytes");
            check(source.getUsedBytes() == copy.getUsedBytes(), "CPU bytes changed");
            check(source.isSimulation() == copy.isSimulation(), "Simulation flag changed");
            check(source.getEntries().size() == copy.getEntries().size(), "Entry count changed");
            check(java.util.Objects.equals(((GraphPlanSummaryView) source).gtlcore$graphPlanId(),
                    ((GraphPlanSummaryView) copy).gtlcore$graphPlanId()), "Graph plan identity changed");
            for (int i = 0; i < source.getEntries().size(); i++) {
                var a = source.getEntries().get(i);
                var b = copy.getEntries().get(i);
                check(a.getWhat().equals(b.getWhat()), "Entry key changed");
                check(a.getMissingAmount() == b.getMissingAmount(), "Missing amount changed");
                check(a.getStoredAmount() == b.getStoredAmount(), "Stored amount changed");
                check(a.getCraftAmount() == b.getCraftAmount(), "Craft amount changed");
                var ga = (ICraftingPlanSummaryEntry) a;
                var gb = (ICraftingPlanSummaryEntry) b;
                check(ga.gtlcore$getGraphSeed() == gb.gtlcore$getGraphSeed(), "Seed changed");
                check(ga.gtlcore$isMissingGraphSeed() == gb.gtlcore$isMissingGraphSeed(), "Missing seed changed");
                check(ga.gtlcore$getCraftTimes() == gb.gtlcore$getCraftTimes(), "Runs changed");
                check(ga.gtlcore$getGroupedToolStates() == gb.gtlcore$getGroupedToolStates(), "Grouped tool states changed");
                check(ga.gtlcore$getMissingKeys().equals(gb.gtlcore$getMissingKeys()), "Exact missing keys changed");
            }
            var originalTree = ((ICraftingPlanSummary) source).getJob();
            var copiedTree = ((ICraftingPlanSummary) copy).getJob();
            check(originalTree != null && copiedTree != null, "Addon tree data absent");
            check(originalTree.output.equals(copiedTree.output), "Addon target changed");
            check(originalTree.recipes.equals(copiedTree.recipes), "Addon recipes changed");
            if (((GraphPlanSummaryView) source).gtlcore$graphPlanId() != null)
                check(originalTree.recipes.isEmpty(), "Graph summary constructed a redundant tree");
            System.out.println("[Graph Probe] PASS: AE2CT + Core summary packet round trip, simulation=" + copy.isSimulation());
            return copy;
        } finally {
            buffer.release();
        }
    }

    public static void trees(AEKey a, AEKey b, AEKey c, AEKey d) {
        IPatternDetails expensive = (IPatternDetails) java.lang.reflect.Proxy.newProxyInstance(
                IPatternDetails.class.getClassLoader(), new Class<?>[] { IPatternDetails.class },
                (proxy, method, args) -> { throw new AssertionError("Obsolete tree read pattern: " + method); });
        for (long quantity : new long[] { 1, Integer.MAX_VALUE, Long.MAX_VALUE }) {
            var oldPlan = new appeng.crafting.CraftingPlan(stack(a, quantity), 0, false, false,
                    new KeyCounter(), new KeyCounter(), new KeyCounter(), Map.of(expensive, quantity));
            var stub = GraphSummaryContext.withGraphPlan(oldPlan, () -> {
                check(GraphSummaryContext.isGraphPlan(oldPlan), "Scope absent");
                check(!java.util.concurrent.CompletableFuture.supplyAsync(() -> GraphSummaryContext.isGraphPlan(oldPlan)).join(), "Scope leaked to other thread");
                return RecipeHelper.fromCraftingPlan(oldPlan);
            });
            check(!GraphSummaryContext.isGraphPlan(oldPlan), "Scope survived graph summary");
            check(stub.output.equals(stack(a, quantity)) && stub.recipes.isEmpty(), "Old tree still enumerated recipes");
            FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer());
            try {
                stub.write(buffer);
                var copy = RecipeHelper.read(buffer);
                check(copy.output.equals(stub.output) && copy.recipes.isEmpty() && buffer.readableBytes() == 0,
                        "Empty addon envelope lost packet alignment");
            } finally { buffer.release(); }
        }
        var legacy = new appeng.crafting.CraftingPlan(stack(a, 1), 0, false, false,
                new KeyCounter(), new KeyCounter(), new KeyCounter(), Map.of(expensive, 1L));
        var graphView = new appeng.crafting.CraftingPlan(stack(a, 1), 0, false, false,
                new KeyCounter(), new KeyCounter(), new KeyCounter(), Map.of(expensive, 1L));
        try {
            GraphSummaryContext.withGraphPlan(graphView, () -> RecipeHelper.fromCraftingPlan(legacy));
            throw new IllegalStateException("Legacy call was incorrectly skipped");
        } catch (AssertionError expected) {
            check(expected.getMessage().startsWith("Obsolete tree read pattern:"), "Wrong legacy exception");
        }
        check(!GraphSummaryContext.isGraphPlan(graphView), "Exception leaked graph scope");
        GraphSummaryContext.withGraphPlan(graphView, () -> {
            GraphSummaryContext.withGraphPlan(legacy, () -> {
                check(!GraphSummaryContext.isGraphPlan(graphView) && GraphSummaryContext.isGraphPlan(legacy), "Nested scope wrong");
                return null;
            });
            check(GraphSummaryContext.isGraphPlan(graphView), "Nested scope did not restore parent");
            return null;
        });
        System.out.println("[Graph Probe] PASS: GRAPH-only AE2CT bypass for 1/int/long, LEGACY passthrough, nested/exception/thread scope, wire envelope intact");
    }

    public static void ring(AeGraphPlan plan) {
        var view = plan.display();
        check(view == plan.display(), "Read-only display was rebuilt");
        int next = 0, total = view.page(0).total();
        long bytes = 0;
        do {
            var page = view.page(next);
            var buffer = new FriendlyByteBuf(Unpooled.buffer());
            try {
                GraphRingView.write(page, buffer);
                bytes += buffer.readableBytes();
                check(page.equals(GraphRingView.read(buffer)), "Crafting Ring page changed in packet");
                check(buffer.readableBytes() == 0, "Ring unread bytes");
            } finally { buffer.release(); }
            next += page.rows().size();
        } while (next < total);
        check(next == total, "Graph rows lost");
        System.out.println("[Graph Probe] PASS: Crafting Ring selected plan pages and cached view, rows=" + total + " bytes=" + bytes);
    }

    private static CraftingPlanSummaryEntry entry(AEKey key) {
        return new CraftingPlanSummaryEntry(key, 0, 0, 1_000_000_000_000L);
    }

    private static GenericStack stack(AEKey key, long amount) {
        return new GenericStack(key, amount);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new IllegalStateException("Probe assertion failed: " + message);
    }
}
