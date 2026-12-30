package org.gtlcore.test;

import org.gtlcore.gtlcore.common.machine.multiblock.part.ae.MEExtendedAsyncOutputPartMachine;
import org.gtlcore.gtlcore.api.recipe.ingredient.LongIngredient;
import org.gtlcore.gtlcore.integration.ae2.AEUtils;
import org.gtlcore.gtlcore.integration.ae2.async.AEAccumulator;
import org.gtlcore.gtlcore.integration.ae2.async.AEWriteService;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.Level;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;

/** Hold the writer to make saving accepted-but-not-yet-processed output deterministic. */
public final class AsyncOutputProbe {
    public static void benchmark(Level level, BlockPos pos, Ingredient product, AEItemKey key) {
        var machine=(MEExtendedAsyncOutputPartMachine)MetaMachine.getMachine(level,pos);
        for (int sample = 0; sample < 4; sample++) {
            machine.saveCustomPersistedData(new CompoundTag(), false);
            long before = machine.getBuffer().getLong(key), start = System.nanoTime();
            for (int i = 0; i < 10000; i++) machine.getItemOutputHandler().meHandleRecipeOutput(List.of(product), false);
            long receipt = System.nanoTime() - start;
            machine.saveCustomPersistedData(new CompoundTag(), false);
            long accepted = machine.getBuffer().getLong(key) - before;
            if (accepted != 1000000) throw new AssertionError("Output benchmark lost material: " + accepted);
            System.out.println("[Async Output] benchmark sample=" + sample + " submissions=10000 units=" + accepted +
                    " receipt_ms=" + receipt / 1e6 + " saved_ms=" + (System.nanoTime() - start) / 1e6);
        }
    }

    public static void save(Level level, BlockPos pos, Ingredient product, AEItemKey key, boolean drop) throws Exception {
        var machine = (MEExtendedAsyncOutputPartMachine) MetaMachine.getMachine(level, pos);
        if (!key.equals(AEItemKey.of(product.m_43908_()[0]))) throw new AssertionError("Fixture ingredient lost its NBT before submission");
        long expected = Math.addExact(machine.getBuffer().getLong(key), ((LongIngredient) product).getActualAmount());
        // Stall an independent drain at its real delivery boundary. Do not touch
        // the server's shared executor, timeout or the output machine's own state.
        var other = new AEAccumulator();
        other.add(key, 1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var requested = new AtomicBoolean(true);
        var delayed = new ConcurrentLinkedQueue<Object2LongOpenHashMap<AEKey>>() {
            @Override public boolean add(Object2LongOpenHashMap<AEKey> batch) {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) return false;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                return super.add(batch);
            }
        };
        try {
            AEWriteService.INSTANCE.prepareDrainedData(new WeakReference<>(other), delayed, requested);
            if (!entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("Writer fixture failed to enter");
            var left = machine.getItemOutputHandler().meHandleRecipeOutput(List.of(product), false);
            var saved = new CompoundTag();
            long start = System.nanoTime();
            machine.saveCustomPersistedData(saved, drop);
            long elapsed = System.nanoTime() - start;
            if (!requested.get() || !delayed.isEmpty()) throw new AssertionError("Save waited for an unrelated writer");
            var restored = new Object2LongOpenHashMap<AEKey>();
            AEUtils.loadInventory(saved.m_128437_("buffer", 10), AEKey::fromTagGeneric, restored);
            long savedCount = machine.getBuffer().getLong(key);
            if (!left.isEmpty() || savedCount != expected || restored.getLong(key) != expected)
                throw new AssertionError("Accepted output changed before or during save: " + savedCount + " / " + restored);
            System.out.println("[Async Output] save drop=" + drop + " left=" + left.size() + " saved=" + savedCount +
                    " save_ms=" + elapsed / 1e6 + " keys=" + machine.getBuffer());
        } finally {
            release.countDown();
            Reference.reachabilityFence(other);
        }
    }
}
