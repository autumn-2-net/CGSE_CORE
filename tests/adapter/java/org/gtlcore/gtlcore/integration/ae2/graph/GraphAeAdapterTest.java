package org.gtlcore.gtlcore.integration.ae2.graph;

import org.gtlcore.gtlcore.GTLCore;
import org.gtlcore.gtlcore.api.crafting.IAutoExpandSettings;
import org.gtlcore.gtlcore.integration.ae2.crafting.IMaxFastCraftingProviderVersion;
import org.gtlcore.gtlcore.integration.ae2.crafting.IPatternProviderAutoExpand;
import org.cgse.core.*;

import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.material.Fluids;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingCPU;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.crafting.CraftingLink;
import appeng.crafting.execution.CraftingCpuHelper;
import appeng.api.networking.energy.IEnergyService;
import appeng.api.networking.storage.IStorageService;
import appeng.api.stacks.*;
import appeng.crafting.pattern.AEProcessingPattern;
import appeng.helpers.patternprovider.PatternProviderTarget;
import appeng.me.service.CraftingService;

import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Real AE patterns/services and GTL adapter; provider/energy edges are controlled fault doubles. */
final class GraphAeAdapterTest {

    static void run() throws Exception {
        AEKey water = AEFluidKey.of(Fluids.WATER), lava = AEFluidKey.of(Fluids.LAVA);
        CompoundTag data = new CompoundTag();
        ListTag in = new ListTag(), out = new ListTag();
        in.add(GenericStack.writeTag(new GenericStack(water, 1000)));
        out.add(GenericStack.writeTag(new GenericStack(lava, 1000)));
        data.put("in", in);
        data.put("out", out);
        ItemStack encoded = new ItemStack(Items.PAPER);
        encoded.setTag(data);
        IPatternDetails pattern = new AEProcessingPattern(AEItemKey.of(encoded));
        GraphProviderRequirementsTest.run(pattern);
        var recipe = new GraphRecipe<AEKey>("fluid", PatternFingerprint.of(pattern),
                List.of(new GraphRecipe.Slot<>(water, 1000, 0)), Map.of(lava, 1000L));
        TestProvider provider = new TestProvider(pattern);
        double[] consumed = { 0 }, energyLimit = { Double.MAX_VALUE };
        IEnergyService energy = (IEnergyService) Proxy.newProxyInstance(IEnergyService.class.getClassLoader(),
                new Class<?>[] { IEnergyService.class }, (p, method, args) -> {
                    if (method.getName().equals("extractAEPower")) {
                        double amount = Math.min((double) args[0], energyLimit[0]);
                        if (args[1] == Actionable.MODULATE) consumed[0] += amount;
                        return amount;
                    }
                    return null;
                });
        IStorageService storage = (IStorageService) Proxy.newProxyInstance(IStorageService.class.getClassLoader(),
                new Class<?>[] { IStorageService.class }, (p, method, args) -> null);
        GraphCpuHost host = (GraphCpuHost) Proxy.newProxyInstance(GraphCpuHost.class.getClassLoader(),
                new Class<?>[] { GraphCpuHost.class }, (p, method, args) -> null);
        TestService service = new TestService(storage, energy, provider);
        intakeCallbacks(service, energy, recipe, pattern, water, lava);
        var adapter = new GtlExecutionAdapter(host, null);
        adapter.services(service, energy);
        check(adapter.resolve(recipe) == pattern && adapter.bindingFailure().isEmpty(), "initial binding resolves");
        var savedOutput = pattern.getOutputs()[0];
        pattern.getOutputs()[0] = new GenericStack(lava, 999);
        check(adapter.resolve(recipe) == null, "unannounced effective-pattern mutation rejects even a cached binding");
        check(adapter.bindingFailure().equals("REMAINDER_OR_OUTPUT_CHANGED"),
                "processing-pattern equivalence rejects a changed effective output with its specific reason");
        check(adapter.bindingDetail().contains("current="), "failure records current fingerprint");
        pattern.getOutputs()[0] = savedOutput;
        check(adapter.resolve(recipe) == pattern && adapter.bindingFailure().isEmpty() && adapter.bindingDetail().isEmpty(),
                "restored binding resolves and clears stale diagnostic");
        var wrongSlot = new GraphRecipe<AEKey>("wrong-slot", recipe.binding(),
                List.of(new GraphRecipe.Slot<>(water, 1000, 1)), recipe.outputs());
        check(adapter.resolve(wrongSlot) == null && adapter.bindingFailure().equals("INPUT_SLOT_CHANGED"),
                "slot mismatch is distinguished from fingerprint drift");
        check(adapter.capacity(recipe, 100) == 5, "actual adapter respects provider operation capacity");
        check(recipe.inputs().equals(provider.preflightInputs), "preflight sees the exact selected input states");
        provider.expanded = false;
        check(adapter.capacity(recipe, 100) == 1, "disabled provider keeps one-pattern semantics");
        provider.expanded = true;
        check(adapter.capacity(recipe, 100) == 5, "re-enabled provider renegotiates its batch");
        check(consumed[0] == 0, "energy simulation is read-only");
        check(adapter.push(recipe, 5, Map.of(water, 5000L)) == GraphJobRuntime.Outcome.ACCEPTED, "actual adapter accepted");
        check(provider.received[0].get(water) == 5000, "exact fluid amount and input slot");
        check(consumed[0] == 1000.0 / water.getAmountPerOperation(), "GTL expanded energy rule charges one pattern, using AE's fluid operation unit");
        check(service.requested, "expected output advertised before push");
        provider.toolsPresent = false;
        check(adapter.capacity(recipe, 100) == 0 && adapter.reason().equals("PROVIDER_REJECTED"), "generic preflight failure is not mislabeled as a missing shared tool");
        check(provider.calls == 1, "missing tools cannot reach true/refund path");
        check(GraphProviderRequirements.missing(pattern, List.of(provider)) == null, "generic rejection is not a missing-equipment warning");
        provider.missingTool = true;
        check(adapter.capacity(recipe, 100) == 0 && adapter.reason().equals("MISSING_TOOL"), "specific shared-tool failure remains visible");
        check(GraphProviderRequirements.missing(pattern, List.of(provider)) != null, "confirmation explains an actual missing tool");
        var alternative = new TestProvider(pattern);
        check(GraphProviderRequirements.missing(pattern, List.of(provider, alternative)) == null, "an equipped alternative provider clears the warning");
        provider.missingTool = false;
        provider.toolsPresent = true;
        energyLimit[0] = 0;
        double paid = consumed[0];
        check(adapter.capacity(recipe, 100) == 0 && adapter.reason().equals("WAIT_ENERGY"), "insufficient energy blocks");
        double quote = adapter.retryPower();
        check(quote > 0 && !adapter.canSupplyPower(quote) && consumed[0] == paid, "denial lost unpaid quote");
        energyLimit[0] = Double.MAX_VALUE;
        provider.reject = true;
        check(adapter.canSupplyPower(quote) && consumed[0] == paid, "early check spent power");
        check(adapter.capacity(recipe, 100) == 5 && adapter.retryPower() == 0, "energy recovery wakes capacity");
        check(adapter.push(recipe, 5, Map.of(water, 5000L)) == GraphJobRuntime.Outcome.REJECTED, "unmodified false is refundable");
        KeyCounter[] rejected = provider.received;
        provider.mutateOnReject = true;
        check(adapter.capacity(recipe, 100) == 5, "prepare mutation fault");
        check(adapter.push(recipe, 5, Map.of(water, 5000L)) == GraphJobRuntime.Outcome.IN_DOUBT, "mutated false must never clone escrow");
        check(rejected != provider.received && rejected[0] != provider.received[0] &&
                rejected[0].get(water) == 5000, "reissued an exposed input");
        provider.mutateOnReject = false;
        provider.extra = lava;
        check(adapter.capacity(recipe, 100) == 5 &&
                adapter.push(recipe, 5, Map.of(water, 5000L)) == GraphJobRuntime.Outcome.IN_DOUBT,
                "additional slot contents also make ownership uncertain");
        provider.extra = null;
        check(consumed[0] == paid, "rejection spent energy");
        provider.room = 2999;
        check(adapter.capacity(recipe, 100) == 2, "provider buffer headroom further limits negotiated batch");
        provider.reject = provider.mutateOnReject = false;
        provider.room = Long.MAX_VALUE;
        provider.maxOperations = 3_000_000;
        check(adapter.capacity(recipe, Long.MAX_VALUE) == 3_000_000, "expanded capacity remains long and provider-bounded");
        var big = new GraphPlan<AEKey>(lava, 3_000_000_000L, false, new PlanStep.Sequence(List.of(new PlanStep.Batch(recipe.id(), 3_000_000))),
                Map.of(recipe.id(), recipe), Map.of(water, 3_000_000_000L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var runtime = new GraphJobRuntime<>(big, big.initial(), Map.of());
        runtime.tick(adapter, 0, 1);
        check(provider.received[0].get(water) == 3_000_000_000L, "expanded real slot counter does not truncate above int");
        check(runtime.waiting(lava) == 3_000_000_000L && runtime.state() == GraphJobRuntime.State.RUNNING,
                "provider acceptance is not output completion");
        check(runtime.accept(lava, 1_000_000_000L, false) == 1_000_000_000L && runtime.waiting(lava) == 2_000_000_000L,
                "partial long fluid return discharges only actual production");
        var repeated = new GraphPlan<AEKey>(lava, 3_000_000_000L, false,
                new PlanStep.Repeat(new PlanStep.Batch(recipe.id(), 1), 3_000_000),
                big.recipes(), big.initial(), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        int beforeCalls = provider.calls;
        var repeatedRuntime = new GraphJobRuntime<>(repeated, repeated.initial(), Map.of());
        repeatedRuntime.tick(adapter, 0, 1);
        check(provider.calls == beforeCalls + 1 && provider.received[0].get(water) == 3_000_000_000L,
                "saved repeated-single plans expand into one negotiated fluid batch");
        repeatedRuntime = new GraphJobRuntime<>(repeatedRuntime.snapshot());
        repeatedRuntime.tick(adapter, 1, 1);
        check(provider.calls == beforeCalls + 1, "reload cannot dispatch the accepted repeated batch twice");
        var context = new PatternFingerprint.Context();
        String fingerprint = context.of(pattern);
        check(fingerprint.equals(PatternFingerprint.of(pattern)), "request-local key memoization preserves canonical signature");
        pattern.getOutputs()[0] = new GenericStack(lava, 2000);
        check(!context.of(pattern).equals(fingerprint), "same context still observes effective FOA-style output changes");
        check(adapter.resolve(recipe) == null, "effective multiplier changes cannot reuse the prior execution binding");
        pattern.getOutputs()[0] = savedOutput;
        rotatingProviders(host, service, energy, recipe);
        refusalPriority(host, service, energy, recipe);
        liveRotation(host, service, energy, recipe, energyLimit);
        bindingProfileAndRetry(host, service, energy, energyLimit, recipe);
        submissionBinding(host, new TestService(storage, energy, provider), energy, recipe);
        nestedContext(host, recipe);
        mixedInputsAndReturns(host, storage, energy, false);
        mixedInputsAndReturns(host, storage, energy, true);
        System.out.println("Actual AE/GTL adapter: batch, slots, fluid units, energy, preflight and rejection tests passed");
    }

    private static void mixedInputsAndReturns(GraphCpuHost host, IStorageService storage, IEnergyService energy,
                                              boolean external) {
        AEKey oak = AEItemKey.of(Items.OAK_PLANKS), birch = AEItemKey.of(Items.BIRCH_PLANKS);
        AEKey bucket = AEItemKey.of(Items.BUCKET), bottle = AEItemKey.of(Items.GLASS_BOTTLE);
        // Controlled custom-pattern fixture using the real AE input API: one
        // condensed slot needs four equivalent units, with choice-dependent returns.
        IPatternDetails pattern = new IPatternDetails() {

            @Override
            public boolean supportsPushInputsToExternalInventory() {
                return external;
            }

            @Override
            public AEItemKey getDefinition() {
                return AEItemKey.of(Items.PAPER);
            }

            @Override
            public GenericStack[] getOutputs() {
                return new GenericStack[] { new GenericStack(AEItemKey.of(Items.CRAFTING_TABLE), 1) };
            }

            @Override
            public IInput[] getInputs() {
                return new IInput[] { new IInput() {

                    @Override
                    public GenericStack[] getPossibleInputs() {
                        return new GenericStack[] { new GenericStack(oak, 1), new GenericStack(birch, 1) };
                    }

                    @Override
                    public long getMultiplier() {
                        return 4;
                    }

                    @Override
                    public boolean isValid(AEKey key, Level level) {
                        return key.equals(oak) || key.equals(birch);
                    }

                    @Override
                    public AEKey getRemainingKey(AEKey key) {
                        return key.equals(oak) ? bucket : bottle;
                    }
                } };
            }
        };
        var variants = CapturedPatternCatalogTest.normalize(pattern, PatternFingerprint.of(pattern), new KeyCounter(), null);
        var mixed = variants.stream().filter(recipe -> recipe.inputs().equals(Map.of(oak, 2L, birch, 2L))).findFirst().orElseThrow();
        if (mixed.slots().stream().anyMatch(slot -> slot.inputSlot() != 0)) throw new AssertionError("Condensed slot routing changed");
        check(mixed.outputs().get(bucket) == 2 && mixed.outputs().get(bottle) == 2,
                "Returns not bound to selected inputs");
        var provider = new TestProvider(pattern);
        var service = new TestService(storage, energy, provider);
        var adapter = new GtlExecutionAdapter(host, null);
        adapter.services(service, energy);
        long batch = external ? 3 : 1;
        for (int done = 0; done < 3; done += batch) {
            check(adapter.capacity(mixed, 3) == batch, "Wrong provider capacity " + adapter.bindingFailure());
            var inputs = Map.of(oak, 2 * batch, birch, 2 * batch);
            check(adapter.push(mixed, batch, inputs) == GraphJobRuntime.Outcome.ACCEPTED,
                    "Provider refused mixed input");
            var dispatched = provider.received;
            check(dispatched.length == 1 && dispatched[0].get(oak) == 2 * batch &&
                    dispatched[0].get(birch) == 2 * batch, "Mixed input batch incorrectly routed");
        }
        check(provider.calls == 3 / batch, "Provider received duplicate dispatches");
    }

    private static void liveRotation(GraphCpuHost host, TestService service, IEnergyService energy,
                                     GraphRecipe<AEKey> recipe, double[] energyLimit) {
        var adapter = new GtlExecutionAdapter(host, null);
        var a = new TestProvider(service.provider.pattern);
        var b = new TestProvider(service.provider.pattern);
        var c = new TestProvider(service.provider.pattern);
        var d = new TestProvider(service.provider.pattern);
        List<List<TestProvider>> changes = List.of(List.of(a, b, c), List.of(c, a, b), List.of(b, c),
                List.of(b, c, a), List.of(c, b, a), List.of(a, c, d), List.of(d), List.of(d, c),
                List.of(c, c, a), List.of(a, b, c, d), List.of(b, c, d, a), List.of(b, c, d));
        service.generation++;
        service.routes = new ArrayList<>();
        adapter.services(service, energy, true);
        // The same collection and generation expose rotations, a short
        // prefix, extra members, arbitrary reorder, aliases and removals.
        for (var live : changes) {
            service.routes.clear();
            service.routes.addAll(live);
            // Departed slots deliberately look idle. A stale list would
            // allow a grant despite every current machine being busy.
            for (var provider : List.of(a, b, c, d)) provider.busy = live.contains(provider);
            check(adapter.capacity(recipe, 1) == 0, "stale or incomplete rotation offered capacity");
            var last = live.get(live.size() - 1);
            last.busy = false;
            int before = last.calls;
            check(adapter.capacity(recipe, 1) == 1 &&
                    adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED &&
                    last.calls == before + 1, "live provider missing from changed rotation");
        }
        service.routes.clear();
        check(adapter.capacity(recipe, 1) == 0, "removed all providers");
        service.routes.add(a);
        a.busy = false;
        var key = recipe.slots().get(0).key();
        var retained = a.received;
        for (int count : new int[]{3, 3, 1, 4}) {
            energyLimit[0] = 0;
            check(adapter.capacity(recipe, 3) == 0 && adapter.capacity(recipe, 3) == 0, "unpaid handoff");
            energyLimit[0] = Double.MAX_VALUE;
            check(adapter.capacity(recipe, count) == count && adapter.push(recipe, count, recipe.dispatchInputs(count)) ==
                    GraphJobRuntime.Outcome.ACCEPTED, "funded quote stayed stale");
            check(a.received != retained && a.received[0] != retained[0] && a.received[0].get(key) == 1000L * count,
                    "shared machine counters or stale quantity");
            retained = a.received;
            retained[0].clear();
        }
        service.routes = null;
        service.generation++;
    }

    private static void refusalPriority(GraphCpuHost host, TestService service, IEnergyService energy,
                                        GraphRecipe<AEKey> recipe) {
        var pattern = service.provider.pattern;
        for (int trial = 0; trial < 5; trial++) {
            var adapter = new GtlExecutionAdapter(host, null);
            var first = new TestProvider(pattern);
            var second = new TestProvider(pattern);
            service.generation++;
            adapter.services(service, energy, trial != 1);
            service.routes = List.of(first, second);
            first.reject = true;
            check(adapter.capacity(recipe, 1) == 1 &&
                    adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.REJECTED, "missing initial refusal");
            service.routes = List.of(second, first);
            check(adapter.capacity(recipe, 1) == 1 &&
                    adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED,
                    "refusal prevented the next independent grant");

            first.reject = false;
            if (trial == 2) second.busy = true;
            if (trial == 3) {
                service.generation++;
                adapter.services(service, energy, true);
            }
            var next = trial == 4 ? new GraphRecipe<>(recipe.id() + ".alternate", recipe.binding(), recipe.slots(),
                    recipe.outputs()) : recipe;
            check(adapter.capacity(next, 1) == 1 &&
                    adapter.push(next, 1, next.inputs()) == GraphJobRuntime.Outcome.ACCEPTED, "recovery lost the sole grant");
            check(first.calls == (trial == 0 ? 1 : 2) && second.calls == (trial == 0 ? 2 : 1),
                    "a refusal affected a different recipe, disabled mode, busy peer or new generation");
            if (trial == 0) {
                check(adapter.capacity(recipe, 1) == 1 &&
                        adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED &&
                        first.calls == 2, "recovered provider did not get a new turn");
            }
        }
        var adapter = new GtlExecutionAdapter(host, null);
        List<ICraftingProvider> seats = new ArrayList<>();
        for (int i = 0; i < 63; i++) {
            var busy = new TestProvider(pattern);
            busy.busy = true;
            seats.add(busy);
        }
        var last = new TestProvider(pattern);
        seats.add(last);
        service.routes = seats;
        service.generation++;
        adapter.services(service, energy, true);
        last.reject = true;
        check(adapter.capacity(recipe, 1) == 1 &&
                adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.REJECTED, "last slot did not refuse");
        last.reject = false;
        check(adapter.capacity(recipe, 1) == 1 &&
                adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED &&
                last.calls == 2, "last deferred bit missed its fallback check");
        service.routes = null;
        service.generation++;
    }

    private static void rotatingProviders(GraphCpuHost host, TestService service, IEnergyService energy,
                                          GraphRecipe<AEKey> recipe) {
        var adapter = new GtlExecutionAdapter(host, null);
        var pattern = service.provider.pattern;
        // Another CPU consumes one more entry from a two-provider cursor
        // between retries. The first machine advertises but always refuses.
        var good = new TestProvider(pattern);
        var bad = new TestProvider(pattern);
        bad.reject = true;
        service.generation++;
        adapter.services(service, energy);
        service.routes = List.of(bad, good);
        check(adapter.capacity(recipe, 1) == 1 &&
                adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.REJECTED, "expected refusal");
        service.routes = List.of(good, bad);
        check(adapter.capacity(recipe, 1) == 1 &&
                adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED,
                "another consumer cancelled local provider rotation");
        check(good.calls == 1 && bad.calls == 1, "rotation duplicated a handoff");

        // A busy network can change its generation on every attempt.
        // Recheck membership every time, but retain the fair turn.
        for (int i = 0; i < 4; i++) {
            service.routes = i == 1 ? List.of(good, bad) : List.of(bad, good);
            service.generation++;
            adapter.services(service, energy);
            check(adapter.capacity(recipe, 1) == 1, "missing live provider on generation change");
            var outcome = adapter.push(recipe, 1, recipe.inputs());
            check(outcome == GraphJobRuntime.Outcome.ACCEPTED ||
                    outcome == GraphJobRuntime.Outcome.REJECTED, "ambiguous transfer");
        }
        check(good.calls == 3 && bad.calls == 3, "registration reset a live provider turn");
        // Fresh membership with the same service revision still wins.
        var fresh = new TestProvider(pattern);
        service.routes = List.of(fresh);
        check(adapter.capacity(recipe, 1) == 1 &&
                adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED &&
                fresh.calls == 1 && good.calls == 3 && bad.calls == 3, "old cursor authorized a stale machine");

        // A full probe window can also be cancelled by another consumer.
        // No exact pool token may be inferred from this partial inspection.
        List<ICraftingProvider> line = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            var busy = new TestProvider(pattern);
            busy.busy = true;
            line.add(busy);
        }
        line.add(good);
        service.generation++;
        adapter.services(service, energy);
        service.routes = line;
        check(adapter.capacity(recipe, 1) == 0 && adapter.providerPool() == null, "partial probe inferred a pool");
        Collections.rotate(line, 1);
        check(adapter.capacity(recipe, 1) == 1 && adapter.providerPool() == null &&
                adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED,
                "partial probe lost its continuation");
        check(good.calls == 4, "lost the only live machine");
        service.routes = null;
        service.generation++;
    }

    /** Read the public diagnostic line emitted by the actual dispatch adapter. */
    private static String profileReport(GtlExecutionAdapter adapter) throws Exception {
        var logger = (Logger) GTLCore.LOGGER;
        var report = new java.util.concurrent.CompletableFuture<String>();
        var sink = new AbstractAppender("cgse-binding-test", null, null, true, Property.EMPTY_ARRAY) {
            @Override public void append(LogEvent event) {
                var line = event.getMessage().getFormattedMessage();
                if (line.startsWith("[CGSE-BINDING]")) report.complete(line);
            }
        };
        var level = logger.getLevel();
        boolean enableInfo = !logger.isInfoEnabled();
        sink.start();
        logger.addAppender(sink);
        try {
            if (enableInfo) logger.setLevel(org.apache.logging.log4j.Level.INFO);
            adapter.logBindingProfile();
            return report.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            logger.removeAppender(sink);
            if (enableInfo) logger.setLevel(level);
            sink.stop();
        }
    }

    private static void bindingProfileAndRetry(GraphCpuHost host, TestService service, IEnergyService energy,
                                               double[] energyLimit, GraphRecipe<AEKey> recipe) throws Exception {
        String property = "gtlcore.cgse.profileBindings";
        String previous = System.setProperty(property, "true");
        GtlExecutionAdapter adapter;
        try {
            var cpu = edge(ICraftingCPU.class, (p, method, args) -> null);
            var link = new CraftingLink(CraftingCpuHelper.generateLinkData(java.util.UUID.randomUUID(), true, false), cpu);
            adapter = new GtlExecutionAdapter(host, link);
        } finally {
            if (previous == null) System.clearProperty(property);
            else System.setProperty(property, previous);
        }
        adapter.services(service, energy);
        TestProvider provider = service.provider;
        provider.busy = true;
        check(adapter.capacity(recipe, 1) == 0 && !adapter.retryOnOutput(), "initial outage cannot depend on output");
        provider.busy = false;
        check(adapter.capacity(recipe, 1) == 1 && adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED,
                "profiled dispatch succeeds");
        Object slot = adapter.providerPool();
        check(slot != null && slot != provider, "opaque single provider identity");
        provider.busy = true;
        check(adapter.capacity(recipe, 1) == 0 && adapter.retryOnOutput(), "same single provider busy permits early recheck");
        var profile = profileReport(adapter);
        check(profile.contains("probes={count=3, fingerprints=1, resolve_ns=") &&
                profile.contains("accepted={count=1, fingerprints=0, resolve_ns=") &&
                profile.contains("per_accepted={fingerprints=0.0") &&
                profile.contains("resolve_bytes="), "profile separates capacity probes and accepted pushes");

        var equivalent = new GraphRecipe<AEKey>("other", "alternate-encoding", recipe.slots(), recipe.outputs());
        check(adapter.capacity(equivalent, 1) == 0 && adapter.providerPool() == slot && adapter.retryOnOutput(),
                "a busy direct provider shares slots across distinct bindings");

        provider.busy = false;
        provider.reject = true;
        check(adapter.capacity(recipe, 1) == 1 && adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.REJECTED &&
                profileReport(adapter).contains("accepted={count=1,"), "a rejected push never counts as accepted");
        provider.reject = false;
        energyLimit[0] = 0;
        check(adapter.capacity(recipe, 1) == 0 && adapter.providerPool() == null && !adapter.retryOnOutput(),
                "energy denial clears previous hint");
        energyLimit[0] = Double.MAX_VALUE;
        provider.room = 0;
        check(adapter.capacity(recipe, 1) == 0 && adapter.providerPool() == null && !adapter.retryOnOutput(),
                "ambiguous zero capacity cannot imply busy");
        provider.room = Long.MAX_VALUE;
        provider.busy = true;
        service.generation++;
        adapter.services(service, energy);
        check(adapter.capacity(recipe, 1) == 0 && !adapter.retryOnOutput(), "provider refresh forgets accepted identity");
        check(profileReport(adapter).contains("generation_evictions=2"), "refresh evicts both registered bindings");
        provider.busy = false;
        check(adapter.capacity(recipe, 1) == 1 && adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED,
                "provider accepts again after refresh");
        check(adapter.providerPool() != null && adapter.providerPool() != slot, "stale provider epoch");
        service.other = new TestProvider(provider.pattern);
        provider.busy = service.other.busy = true;
        check(adapter.capacity(recipe, 1) == 0 && adapter.providerPool() == null && !adapter.retryOnOutput(),
                "ambiguous multi-provider return");
        // A full return is only a reason to re-probe an unchanged, fully busy route.
        // It cannot identify which provider is available, let alone grant capacity.
        service.other.busy = false;
        check(adapter.capacity(recipe, 1) == 1 && adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED,
                "second provider accepts");
        service.other.busy = true;
        check(adapter.capacity(recipe, 1) == 0 && adapter.providerPool() == null && adapter.retryOnOutput(),
                "completed batch may wake stable busy routes");
        provider.busy = false;
        energyLimit[0] = 0;
        check(adapter.capacity(recipe, 1) == 0 && !adapter.retryOnOutput(), "mixed busy and energy denial");
        energyLimit[0] = Double.MAX_VALUE;
        provider.room = 0;
        check(adapter.capacity(recipe, 1) == 0 && !adapter.retryOnOutput(), "mixed busy and zero capacity");
        provider.room = Long.MAX_VALUE;
        provider.busy = true;
        var oldOther = service.other;
        service.other = new TestProvider(provider.pattern);
        service.other.busy = true;
        check(adapter.capacity(recipe, 1) == 0 && !adapter.retryOnOutput(), "provider replaced without generation change");
        service.other = oldOther;
        check(adapter.capacity(recipe, 1) == 0 && !adapter.retryOnOutput(), "stale acceptance must not revive");
        service.other = null;
        var saved = provider.pattern.getOutputs()[0];
        provider.pattern.getOutputs()[0] = new GenericStack(saved.what(), saved.amount() - 1);
        try {
            check(adapter.capacity(recipe, 1) == 0 && !adapter.retryOnOutput() &&
                    profileReport(adapter).contains("REMAINDER_OR_OUTPUT_CHANGED=1"), "unannounced mutation counted and rejected");
        } finally {
            provider.pattern.getOutputs()[0] = saved;
        }
        // A provider list is a rotating cursor. Its order changes whenever
        // another consumer asks for capacity, without changing the network.
        service.generation++;
        adapter.services(service, energy);
        service.routes = List.of(provider, oldOther);
        provider.busy = false;
        check(adapter.capacity(recipe, 1) == 1, "grant in a two-provider pool");
        var pool = adapter.providerPool();
        check(pool != null && pool != slot &&
                adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED, "accepted in pool");
        provider.busy = true;
        service.routes = List.of(oldOther, provider);
        check(adapter.capacity(recipe, 1) == 0 && adapter.providerPool() == null && adapter.retryOnOutput(),
                "rotating the same providers lost the busy receipt");
        check(adapter.capacity(equivalent, 1) == 0 && adapter.providerPool() == pool && adapter.retryOnOutput(),
                "two bindings sharing the exact pool must share its release token");
        var substitute = new TestProvider(provider.pattern);
        substitute.busy = true;
        for (var second : List.of(substitute, provider)) {
            service.routes = List.of(provider, second);
            check(adapter.capacity(equivalent, 1) == 0 && adapter.providerPool() == null && !adapter.retryOnOutput(),
                    "a partial overlap or duplicate identity inherited a pool release");
        }
        service.routes = List.of(oldOther, provider);
        service.generation++;
        adapter.services(service, energy);
        check(adapter.capacity(recipe, 1) == 0 && adapter.providerPool() == null && !adapter.retryOnOutput(),
                "new epoch inherited acceptance");
        oldOther.busy = false;
        check(adapter.capacity(recipe, 1) == 1 && adapter.providerPool() != null && adapter.providerPool() != pool,
                "provider token reused after renewal");
        System.out.println("AE binding profile and provider retry checks passed");
    }

    private static void submissionBinding(GraphCpuHost host, TestService service, IEnergyService energy,
                                          GraphRecipe<AEKey> recipe) throws Exception {
        var original = service.provider.pattern;
        var profile = new BindingProfile();
        var checker = new GraphSubmitCheck(profile);
        var adapter = new GtlExecutionAdapter(host, null);
        adapter.services(service, energy);
        check(adapter.resolve(recipe, original) == original &&
                checker.live(service, host.level(), recipe, original) == original && profile.fingerprints == 0,
                "the sole registered processing handle needs only the live execution contract");

        // A cosmetic alias has the same processing contract but must not
        // displace an exact registration when several providers compete.
        var encoded = new ItemStack(Items.PAPER);
        encoded.setTag(original.getDefinition().getTag().copy());
        encoded.getOrCreateTag().putInt("cosmetic", 123);
        var alias = new AEProcessingPattern(AEItemKey.of(encoded));
        multiBinding(host, service, energy, recipe, original);
        check(!PatternFingerprint.of(alias).equals(recipe.binding()), "alias did not change encoding");
        service.registered = List.of(alias, original);
        service.generation++;
        adapter.services(service, energy);
        check(adapter.resolve(recipe, alias) == original, "alias displaced exact registration");
        service.registered = List.of(alias);
        service.generation++;
        adapter.services(service, energy);
        check(adapter.resolve(recipe, original) == original,
                "a live provider must keep the exact handle during an index refresh");

        service.routes = List.of(new TestProvider(alias));
        service.generation++;
        adapter.services(service, energy);
        var previous = profile.fingerprints;
        check(adapter.resolve(recipe, original) == alias &&
                checker.live(service, host.level(), recipe, original) == alias && profile.fingerprints > previous,
                "a stale handle bypassed binding reconciliation");

        var output = original.getOutputs()[0];
        service.registered = List.of(original);
        service.routes = null;
        service.generation++;
        adapter.services(service, energy);
        try {
            original.getOutputs()[0] = new GenericStack(output.what(), output.amount() - 1);
            check(adapter.resolve(recipe, original) == null, "same handle concealed changed output");
        } finally {
            original.getOutputs()[0] = output;
        }
        var slot = recipe.slots().get(0);
        var changed = new GraphRecipe<AEKey>("changed", recipe.binding(),
                List.of(new GraphRecipe.Slot<>(slot.key(), slot.amount() - 1, 0)), recipe.outputs());
        check(adapter.resolve(changed, original) == null, "same handle concealed changed input");
        check(adapter.resolve(recipe, original) == original, "restored contract was rejected");
    }

    private static <T> T edge(Class<T> type, java.lang.reflect.InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler));
    }

    // No world or live grid is needed. Enter the CPU while an AE storage
    // provider is still returning its withdrawal. Even the native entry
    // must see the CPU as occupied throughout this interval.
    private static void intakeCallbacks(TestService service, IEnergyService energy, GraphRecipe<AEKey> recipe,
                                        IPatternDetails pattern, AEKey input, AEKey output) {
        var stock = Map.of(input, 1000L);
        var plan = new GraphPlanner<>(new GraphCompiler<>(List.of(recipe)))
                .plan(output, 1000, stock, true, true, new PlanningBudget(0, 10000, () -> false));
        var full = new AeGraphPlan(plan, Map.of(recipe.binding(), pattern), Set.of(), stock);
        var cpu = edge(appeng.api.networking.crafting.ICraftingCPU.class, (p, m, args) -> switch (m.getName()) {
            case "getAvailableStorage" -> Long.MAX_VALUE;
            default -> throw new AssertionError(m);
        });
        for (boolean broken : List.of(false, true)) {
            var orphan = new appeng.crafting.inv.ListCraftingInventory(key -> {});
            long[] removed = { 0 }, dropped = { 0 };
            Runnable[] callback = { null };
            var inventory = edge(appeng.api.storage.MEStorage.class, (p, m, args) -> {
                check(m.getName().equals("extract") && args[0].equals(input), "unexpected intake operation");
                if (args[2] == Actionable.MODULATE) {
                    removed[0] += (long) args[1];
                    callback[0].run();
                }
                return args[1];
            });
            var storage = edge(IStorageService.class, (p, m, args) -> inventory);
            var grid = edge(appeng.api.networking.IGrid.class, (p, m, args) -> switch (m.getName()) {
                case "getStorageService" -> storage;
                case "getCraftingService" -> service;
                case "getEnergyService" -> energy;
                default -> throw new AssertionError(m);
            });
            var host = edge(GraphCpuHost.class, (p, m, args) -> switch (m.getName()) {
                case "cpu" -> cpu;
                case "grid" -> grid;
                case "active" -> true;
                case "unboundedJobStorage" -> false;
                case "orphanInventory" -> orphan;
                case "captureBreakReceiver" -> (java.util.function.BiConsumer<AEKey, Long>) (key, count) -> {
                    check(input.equals(key), "wrong drop");
                    dropped[0] += count;
                };
                case "dirty", "requesting", "level" -> null;
                default -> throw new AssertionError(m);
            });
            var owner = new GraphCpuController(host);
            callback[0] = () -> {
                check(owner.ownsTask() && !owner.submit(grid, full, null, null).successful(), "nested submission");
                owner.cancel();
                if (broken) owner.handoffCancelledInventory();
            };
            check(!owner.submit(grid, full, null, null).successful() && !owner.ownsTask(), "aborted intake retained");
            check(removed[0] == 1000 && dropped[0] == (broken ? 1000 : 0) &&
                    orphan.list.get(input) + dropped[0] == removed[0], "withdrawal not accounted exactly once");
            if (!broken) continue;

            // Replay a durable journal larger than normal admission capacity.
            for (var backend : GraphJobRuntime.Backend.values()) {
                var job = new GraphJobRuntime<>(plan, Map.of(), stock, Map.of(), backend);
                var image = GraphJobCodec.write(job.snapshot());
                image.put("link", appeng.crafting.execution.CraftingCpuHelper.generateLinkData(java.util.UUID.randomUUID(), true, false));
                var parent = new CompoundTag();
                parent.put(GraphJobCodec.NBT_KEY, image);
                var controller = new GraphCpuController(host);
                controller.read(parent);
                for (int i = 0; i < 1024; i++) {
                    check(controller.acceptOrDeferVirtualBridgeReturn(null, output, 1), "deferred ticket rejected early");
                }
                check(!controller.canAcceptVirtualBridgeReturn(input, 1001) &&
                        !controller.acceptOrDeferVirtualBridgeReturn(null, input, 1001) &&
                        controller.stored(input) == 0 && controller.waiting(input) == 1000, "rejected receipt consumed a prefix");
                check(controller.forceAcceptOrDeferVirtualBridgeReturn(null, output, 1), "post-seal receipt lost");
                var saved = new CompoundTag();
                controller.write(saved);
                var restored = new GraphCpuController(host);
                restored.read(saved);
                var again = new CompoundTag();
                restored.write(again);
                var tickets = again.getCompound(GraphJobCodec.NBT_KEY).getList("deferredVirtualReturns", 10);
                check(tickets.size() == 1025 && tickets.equals(saved.getCompound(GraphJobCodec.NBT_KEY)
                        .getList("deferredVirtualReturns", 10)), "load lost a committed virtual ticket");
            }
        }
    }

    private static void nestedContext(GraphCpuHost host, GraphRecipe<AEKey> recipe) {
        check(!GraphDispatchContext.active(), "dispatch left a relay active");
        var owner = new GraphCpuController(host);
        var first = recipe.inputs();
        var interruption = new RuntimeException("preflight");
        GraphDispatchContext.call(() -> {
            check(GraphDispatchContext.active() && GraphDispatchContext.selectedInputs() == null &&
                    GraphDispatchContext.operations() == 1 && GraphDispatchContext.controller() == null,
                    "relay activated with a spurious batch");
            GraphDispatchContext.call(owner, first, 9, () -> {
                try {
                    GraphDispatchContext.call(() -> GraphDispatchContext.call(Map.of(), 3, () -> {
                        check(GraphDispatchContext.selectedInputs().isEmpty() &&
                                GraphDispatchContext.operations() == 3 && GraphDispatchContext.controller() == owner,
                                "selected empty batch lost its source CPU");
                        throw interruption;
                    }));
                    throw new AssertionError("preflight failure swallowed");
                } catch (RuntimeException expected) {
                    if (expected != interruption) throw expected;
                }
                check(GraphDispatchContext.active() && GraphDispatchContext.selectedInputs() == first &&
                        GraphDispatchContext.operations() == 9 && GraphDispatchContext.controller() == owner,
                        "relay failed to restore the outer selection");
                return true;
            });
            check(GraphDispatchContext.active() && GraphDispatchContext.selectedInputs() == null &&
                    GraphDispatchContext.controller() == null, "relay retained the inner selection");
            return true;
        });
        check(!GraphDispatchContext.active() && GraphDispatchContext.selectedInputs() == null &&
                GraphDispatchContext.controller() == null, "relay context survived the call");
    }

    private static void multiBinding(GraphCpuHost host, TestService service, IEnergyService energy,
                                     GraphRecipe<AEKey> single, IPatternDetails pattern) throws Exception {
        var encoded = new ItemStack(Items.PAPER);
        var data = pattern.getDefinition().getTag().copy();
        var first = pattern.getOutputs()[0];
        AEKey side = AEItemKey.of(new ItemStack(Items.COAL));
        var byproduct = new GenericStack(side, 2);
        var items = new ListTag();
        items.add(GenericStack.writeTag(first));
        items.add(GenericStack.writeTag(byproduct));
        data.put("out", items);
        encoded.setTag(data);
        var live = new AEProcessingPattern(AEItemKey.of(encoded));
        var recipe = new GraphRecipe<AEKey>("multi", PatternFingerprint.of(live), single.slots(),
                Map.of(first.what(), first.amount(), side, 2L));
        var adapter = new GtlExecutionAdapter(host, null);
        var profile = new BindingProfile();
        var checker = new GraphSubmitCheck(profile);
        service.registered = List.of(live);
        try {
            service.additional = Map.of(side, List.of());
            adapter.services(service, energy);
            check(adapter.resolve(recipe, live) == live &&
                    checker.live(service, host.level(), recipe, live) == live && profile.fingerprints == 0,
                    "multi-output cold path");
            var outputs = live.getOutputs();
            var previous = outputs[1];
            try {
                outputs[1] = new GenericStack(previous.what(), previous.amount() + 1);
                check(adapter.resolve(recipe, live) == null, "accepted an altered byproduct");
            } finally {
                outputs[1] = previous;
            }

            // The first index may contain only an alias. The other one
            // must still have a chance to supply the exact registration.
            var copy = new ItemStack(Items.PAPER);
            copy.setTag(data.copy());
            copy.getOrCreateTag().putInt("cosmetic", 17);
            var alias = new AEProcessingPattern(AEItemKey.of(copy));
            var order = recipe.executionOutputs().keySet().iterator();
            AEKey primary = order.next(), secondary = order.next();
            service.additional = Map.of(primary, List.of(alias), secondary, List.of(live));
            service.generation++;
            adapter.services(service, energy);
            check(adapter.resolve(recipe, alias) == live, "first sole index hid the exact pattern");
        } finally {
            service.registered = null;
            service.additional = Map.of();
        }
    }

    private static final class TestService extends CraftingService implements IMaxFastCraftingProviderVersion, GraphRequestTracker {

        final TestProvider provider;
        TestProvider other;
        List<ICraftingProvider> routes;
        List<IPatternDetails> registered;
        Map<AEKey, List<IPatternDetails>> additional = Map.of();
        long generation;
        boolean requested;

        TestService(IStorageService storage, IEnergyService energy, TestProvider provider) {
            super(null, storage, energy);
            this.provider = provider;
        }

        @Override
        public long gtlcore$getMaxFastCraftingProviderVersionTick() {
            return 1;
        }

        @Override
        public void gtlcore$expectGraphOutput(AEKey key) {
            requested = true;
        }

        @Override
        public Collection<IPatternDetails> getCraftingFor(AEKey key) {
            return additional.getOrDefault(key, registered == null ? List.of(provider.pattern) : registered);
        }

        @Override
        public long gtlcore$graphProviderGeneration() {
            return generation;
        }

        @Override
        public Iterable<ICraftingProvider> getProviders(IPatternDetails pattern) {
            if (routes != null) return routes;
            return other == null ? List.of(provider) : List.of(provider, other);
        }
    }

    private static final class TestProvider implements ICraftingProvider, IAutoExpandSettings, IPatternProviderAutoExpand, GraphDispatchPreflight {

        final IPatternDetails pattern;
        boolean busy;
        boolean toolsPresent = true, expanded = true, reject, mutateOnReject, missingTool;
        Map<AEKey, Long> preflightInputs;
        int calls;
        long room = Long.MAX_VALUE;
        long maxOperations = 5;
        KeyCounter[] received;
        AEKey extra;

        TestProvider(IPatternDetails pattern) {
            this.pattern = pattern;
        }

        @Override
        public List<IPatternDetails> getAvailablePatterns() {
            return List.of(pattern);
        }

        @Override
        public boolean isBusy() {
            return busy;
        }

        @Override
        public boolean pushPattern(IPatternDetails actual, KeyCounter[] inputs) {
            check(actual == pattern, "registered effective pattern identity retained");
            calls++;
            received = inputs;
            if (mutateOnReject) inputs[0].clear();
            if (extra != null) inputs[0].add(extra, 1);
            return !reject;
        }

        @Override
        public boolean gtlcore$canProduceGraphPattern(IPatternDetails pattern) {
            preflightInputs = GraphDispatchContext.selectedInputs();
            return toolsPresent;
        }

        @Override
        public String gtlcore$graphBlockReason(IPatternDetails pattern) {
            return missingTool ? "MISSING_TOOL" : "PROVIDER_REJECTED";
        }

        @Override
        public net.minecraft.network.chat.Component gtlcore$graphSharedToolProblem(IPatternDetails pattern) {
            return !toolsPresent && missingTool ? net.minecraft.network.chat.Component.literal("missing tool") : null;
        }

        @Override
        public long gtlcore$graphCapacity(IPatternDetails pattern, Map<AEKey, Long> inputPerRun, long requested) {
            for (long perRun : inputPerRun.values()) requested = Math.min(requested, room / perRun);
            return requested;
        }

        @Override
        public boolean isPatternAutoExpand() {
            return expanded;
        }

        @Override
        public void setPatternAutoExpand(boolean enabled) {}

        @Override
        public long gtlcore$getMaxPatternOperations(IPatternDetails pattern, long requested) {
            return Math.min(maxOperations, requested);
        }

        @Override
        public long gtlcore$findMaxOperationsForTarget(PatternProviderTarget target, BlockEntity be, Direction side, KeyCounter inputs, long requested) {
            return Math.min(5, requested);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
