package org.gtlcore.localsubmit;

import appeng.api.crafting.PatternDetailsHelper;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.GenericStack;
import appeng.crafting.pattern.AEProcessingPattern;
import com.gregtechceu.gtceu.api.machine.MetaMachine;
import com.gregtechceu.gtceu.common.item.IntCircuitBehaviour;
import com.lowdragmc.lowdraglib.gui.util.ClickData;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.registries.ForgeRegistries;
import org.gtlcore.gtlcore.common.machine.multiblock.part.ae.MEPatternBufferPartMachine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Opt-in isolated Forge fixture. Compile against the remapped host and real AE2, GTCEu and LDLib jars. */
@Mod("gtlsubmissionprobe")
public final class CircuitNbtProbe {
    public CircuitNbtProbe() {
        MinecraftForge.EVENT_BUS.addListener(this::register);
    }

    void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.m_82127_("circuitnbt").requires(s -> s.m_6761_(4)).executes(ctx -> {
            try {
                run(ctx.getSource().m_81372_());
                return 1;
            } catch (Throwable failure) {
                System.out.println("[CircuitNBT] FAIL " + failure);
                failure.printStackTrace();
                return 0;
            }
        }));
    }

    private static GenericStack variant(String kind, long amount) {
        var tag = new CompoundTag();
        tag.m_128359_("audit:variant", kind);
        var paper = Objects.requireNonNull(ForgeRegistries.ITEMS.getValue(new ResourceLocation("minecraft:paper")));
        return new GenericStack(AEItemKey.of(paper, tag), amount);
    }

    private static List<GenericStack> inputs(int number) {
        var inputs = new ArrayList<GenericStack>();
        if (number > 0) inputs.add(GenericStack.fromItemStack(IntCircuitBehaviour.stack(number)));
        inputs.add(variant("raw", 2));
        inputs.add(variant("other", 17));
        return inputs;
    }

    private static List<GenericStack> outputs() {
        return List.of(variant("product", 3), variant("byproduct", 5));
    }

    private static ItemStack encoded(int circuit) {
        var stack = PatternDetailsHelper.encodeProcessingPattern(
                inputs(circuit).toArray(GenericStack[]::new), outputs().toArray(GenericStack[]::new));
        stack.m_41714_(Component.m_237113_("Circuit edit fixture"));
        var marker = new CompoundTag();
        marker.m_128359_("id", "preserve-me");
        stack.m_41784_().m_128365_("audit:marker", marker);
        return stack;
    }

    private static boolean matches(ItemStack stack, int number, ServerLevel level) {
        if (!(PatternDetailsHelper.decodePattern(stack, level) instanceof AEProcessingPattern pattern)) return false;
        return inputs(number).equals(Arrays.stream(pattern.getSparseInputs()).filter(Objects::nonNull).toList())
                && outputs().equals(Arrays.stream(pattern.getSparseOutputs()).filter(Objects::nonNull).toList());
    }

    private record Edit(String name, int initial, int target, boolean replace, int expected) {}

    private static void run(ServerLevel level) throws Exception {
        var pos = new BlockPos(29, 180, 29);
        if (!level.m_46859_(pos)) throw new AssertionError("Probe position occupied");
        var block = Objects.requireNonNull(ForgeRegistries.BLOCKS.getValue(new ResourceLocation("gtceu:me_final_pattern_buffer")));
        if (!level.m_7731_(pos, block.m_49966_(), 3)) throw new AssertionError("Cannot place pattern buffer");
        try {
            var machine = (MEPatternBufferPartMachine) MetaMachine.getMachine(level, pos);
            var inventory = machine.getTerminalPatternInventory();
            var embed = MEPatternBufferPartMachine.class.getDeclaredMethod("embedCircuitToPatterns", int.class, boolean.class);
            var remove = MEPatternBufferPartMachine.class.getDeclaredMethod("removeAllPatternCircuits", ClickData.class);
            var click = ClickData.class.getDeclaredConstructor(int.class, boolean.class, boolean.class, boolean.class);
            embed.setAccessible(true);
            remove.setAccessible(true);
            click.setAccessible(true);
            var serverClick = click.newInstance(0, false, false, false);
            if (serverClick.isRemote) throw new AssertionError("Expected a server-side click");
            for (var edit : List.of(new Edit("add", -1, 3, false, 3), new Edit("replace", 3, 7, true, 7),
                    new Edit("remove", 7, -1, true, -1), new Edit("skip", 3, 7, false, 3),
                    new Edit("absent", -1, -1, true, -1))) {
                inventory.setItemDirect(0, encoded(edit.initial));
                var before = inventory.getStackInSlot(0);
                var original = before.m_41783_().m_6426_();
                if (!matches(before, edit.initial, level)) throw new AssertionError("Invalid test input " + edit.name);
                if (edit.target < 0) remove.invoke(machine, serverClick);
                else embed.invoke(machine, edit.target, edit.replace);
                var after = inventory.getStackInSlot(0);
                boolean decoded = matches(after, edit.expected, level);
                boolean unchanged = original.equals(before.m_41783_());
                boolean identity = (edit.initial == edit.expected) == (before == after);
                var data = after.m_41783_();
                boolean display = original.m_128469_("display").equals(data.m_128469_("display"));
                boolean marker = original.m_128469_("audit:marker").equals(data.m_128469_("audit:marker"));
                // A shared nested compound would make the old stack mutable via the edited one.
                if (edit.initial != edit.expected) data.m_128469_("audit:marker").m_128359_("id", "changed");
                boolean detached = original.equals(before.m_41783_());
                System.out.println("[CircuitNBT] RESULT " + edit.name + " display=" + display + " marker=" + marker
                        + " decoded=" + decoded + " original=" + unchanged + " identity=" + identity + " detached=" + detached);
            }
            inventory.setItemDirect(0, ItemStack.f_41583_);
        } finally {
            level.m_7471_(pos, false);
        }
        System.out.println("[CircuitNBT] DONE");
    }
}
