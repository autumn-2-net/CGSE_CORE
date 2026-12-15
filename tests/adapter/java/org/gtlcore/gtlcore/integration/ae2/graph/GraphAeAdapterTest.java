package org.gtlcore.gtlcore.integration.ae2.graph;

import org.gtlcore.gtlcore.api.crafting.IAutoExpandSettings;
import org.gtlcore.gtlcore.integration.ae2.crafting.IMaxFastCraftingProviderVersion;
import org.gtlcore.gtlcore.integration.ae2.crafting.IPatternProviderAutoExpand;
import org.cgse.core.*;

import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.material.Fluids;

import appeng.api.config.Actionable;
import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.crafting.ICraftingProvider;
import appeng.api.networking.energy.IEnergyService;
import appeng.api.networking.storage.IStorageService;
import appeng.api.stacks.*;
import appeng.crafting.pattern.AEProcessingPattern;
import appeng.helpers.patternprovider.PatternProviderTarget;
import appeng.me.service.CraftingService;

import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.List;
import java.util.Map;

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
        check(adapter.capacity(recipe, 100) == 0 && adapter.reason().equals("WAIT_ENERGY"), "insufficient energy blocks");
        energyLimit[0] = Double.MAX_VALUE;
        provider.reject = true;
        check(adapter.capacity(recipe, 100) == 5, "energy recovery wakes capacity");
        check(adapter.push(recipe, 5, Map.of(water, 5000L)) == GraphJobRuntime.Outcome.REJECTED, "unmodified false is refundable");
        provider.mutateOnReject = true;
        check(adapter.capacity(recipe, 100) == 5, "prepare mutation fault");
        check(adapter.push(recipe, 5, Map.of(water, 5000L)) == GraphJobRuntime.Outcome.IN_DOUBT, "mutated false must never clone escrow");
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
        bindingProfileAndRetry(host, service, energy, energyLimit, recipe);
        System.out.println("Actual AE/GTL adapter: batch, slots, fluid units, energy, preflight and rejection tests passed");
    }

    private static void bindingProfileAndRetry(GraphCpuHost host, TestService service, IEnergyService energy,
                                               double[] energyLimit, GraphRecipe<AEKey> recipe) throws Exception {
        String property = "gtlcore.cgse.profileBindings";
        String previous = System.setProperty(property, "true");
        GtlExecutionAdapter adapter;
        try {
            adapter = new GtlExecutionAdapter(host, null);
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
        var field = GtlExecutionAdapter.class.getDeclaredField("profile");
        field.setAccessible(true);
        var profile = (BindingProfile) field.get(adapter);
        check(profile.toString().contains("probes={count=3, fingerprints=3, resolve_ns=") &&
                profile.toString().contains("accepted={count=1, fingerprints=1, resolve_ns=") &&
                profile.toString().contains("per_accepted={fingerprints=1.0") &&
                profile.toString().contains("resolve_bytes="), "profile separates capacity probes and accepted pushes");

        var equivalent = new GraphRecipe<AEKey>("other", "alternate-encoding", recipe.slots(), recipe.outputs());
        check(adapter.capacity(equivalent, 1) == 0 && adapter.providerPool() == slot && adapter.retryOnOutput(),
                "a busy direct provider shares slots across distinct bindings");

        provider.busy = false;
        provider.reject = true;
        check(adapter.capacity(recipe, 1) == 1 && adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.REJECTED &&
                profile.toString().contains("accepted={count=1,"), "a rejected push never counts as accepted");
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
        check(profile.toString().contains("generation_evictions=2"), "refresh evicts both registered bindings");
        provider.busy = false;
        check(adapter.capacity(recipe, 1) == 1 && adapter.push(recipe, 1, recipe.inputs()) == GraphJobRuntime.Outcome.ACCEPTED,
                "provider accepts again after refresh");
        check(adapter.providerPool() != null && adapter.providerPool() != slot, "stale provider epoch");
        service.other = new TestProvider(provider.pattern);
        provider.busy = service.other.busy = true;
        check(adapter.capacity(recipe, 1) == 0 && adapter.providerPool() == null && !adapter.retryOnOutput(),
                "ambiguous multi-provider return");
        service.other = null;
        var saved = provider.pattern.getOutputs()[0];
        provider.pattern.getOutputs()[0] = new GenericStack(saved.what(), saved.amount() - 1);
        try {
            check(adapter.capacity(recipe, 1) == 0 && !adapter.retryOnOutput() &&
                    profile.toString().contains("REMAINDER_OR_OUTPUT_CHANGED=1"), "unannounced mutation counted and rejected");
        } finally {
            provider.pattern.getOutputs()[0] = saved;
        }
        System.out.println("AE binding profile and provider retry checks passed " + profile);
    }

    private static final class TestService extends CraftingService implements IMaxFastCraftingProviderVersion, GraphRequestTracker {

        final TestProvider provider;
        TestProvider other;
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
            return List.of(provider.pattern);
        }

        @Override
        public long gtlcore$graphProviderGeneration() {
            return generation;
        }

        @Override
        public Iterable<ICraftingProvider> getProviders(IPatternDetails pattern) {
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
