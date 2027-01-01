package org.gtlcore.test;

import org.gtlcore.gtlcore.integration.ae2.graph.*;
import org.cgse.core.*;

import net.minecraft.world.level.Level;

import appeng.api.crafting.IPatternDetails;
import appeng.api.networking.IGrid;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.me.service.CraftingService;
import com.google.gson.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Local snapshot fixture exporter. It is never included in the production mod. */
public final class GraphFixtureDump {

    private static CompletableFuture<List<GraphRecipe<AEKey>>> pending;
    private static PlanningScheduler scheduler;
    private static final Path OUTPUT = Path.of("../ae-dumps/sky2-all.json").toAbsolutePath().normalize();
    private static final Map<AEKey, String> ids = new LinkedHashMap<>();
    private static JsonObject root;
    private static long started;
    private static JsonArray keys;

    private static String key(AEKey key) {
        return ids.computeIfAbsent(key, k -> {
            String id = "k" + ids.size();
            JsonObject row = new JsonObject();
            row.addProperty("key", id);
            row.addProperty("label", k.toString());
            row.addProperty("snbt", k.toTagGeneric().toString());
            keys.add(row);
            return id;
        });
    }

    private static JsonObject amounts(Map<AEKey, Long> amounts) {
        JsonObject result = new JsonObject();
        amounts.forEach((k, n) -> result.addProperty(key(k), Long.toString(n)));
        return result;
    }

    // Historical dumps and addon assertions consume a bounded concrete window. Keep this
    // conversion in the probe. The production catalog keeps flexible inputs symbolic.
    static List<GraphRecipe<AEKey>> probeRecipes(IPatternDetails pattern, String binding, Level level) throws Exception {
        var budget = new PlanningBudget(0, 200_000, () -> false);
        try {
            var type = Class.forName(GtlPatternCatalog.class.getName() + "$CandidateCapture");
            var constructor = type.getDeclaredConstructor(IPatternDetails.class, PatternFingerprint.Values.class,
                    KeyCounter.class, Level.class, PlanningBudget.class);
            constructor.setAccessible(true);
            var capture = constructor.newInstance(pattern, PatternFingerprint.capture(pattern), new KeyCounter(), level, budget);
            var step = type.getDeclaredMethod("step");
            var result = type.getDeclaredMethod("result");
            step.setAccessible(true);
            result.setAccessible(true);
            while (!(boolean) step.invoke(capture)) {}
            return expand((CapturedPattern) result.invoke(capture), binding, new PatternFingerprint.Context(), budget);
        } finally { budget.closeMemory(); }
    }

    @SuppressWarnings("unchecked")
    private static List<GraphRecipe<AEKey>> expand(CapturedPattern pattern, String binding,
                                                   PatternFingerprint.Context fingerprints, PlanningBudget budget) {
        try {
            var encode = CapturedPatternCatalog.Recipe.class.getDeclaredMethod("encode", String.class, PatternFingerprint.Context.class);
            encode.setAccessible(true);
            var variants = new ArrayList<GraphRecipe<AEKey>>();
            var input = pattern.expand(budget);
            while (input.hasNext()) variants.add((GraphRecipe<AEKey>) encode.invoke(input.next(), binding, fingerprints));
            return variants;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot encode a captured probe recipe", failure);
        }
    }

    public static void start(IGrid grid, Level level, IActionSource source) throws Exception {
        if (pending != null) throw new IllegalStateException("Dump already running");
        if (Files.exists(OUTPUT)) throw new FileAlreadyExistsException(OUTPUT.toString());
        var budget = new PlanningBudget(0, 32_000_000, 1L << 30, () -> false, System::nanoTime);
        try {
            captureNetwork(grid, level, source, budget);
        } catch (Exception | Error failure) {
            // Only a submitted task hands budget ownership to the scheduler.
            if (pending == null) budget.closeMemory();
            clear();
            throw failure;
        }
    }

    private static void captureNetwork(IGrid grid, Level level, IActionSource source, PlanningBudget budget) throws Exception {
        started = System.nanoTime();
        ids.clear();
        root = new JsonObject();
        keys = new JsonArray();
        root.addProperty("schema", 1);
        root.addProperty("quantityEncoding", "decimal strings");
        root.addProperty("source", System.getProperty("cgse.probe.snapshotSource", "Unspecified isolated Forge network"));
        var service = (CraftingService) grid.getCraftingService();
        var targets = new LinkedHashSet<>(service.getCraftables(k -> true));
        if (targets.isEmpty()) throw new IllegalStateException("No craftable targets");
        var capture = new GtlPatternCatalog().begin(grid, service, level, source, targets.iterator().next(), targets, budget);
        GtlPatternCatalog.Snapshot snapshot;
        try {
            while (!capture.step()) {}
            snapshot = capture.result();
        } finally {
            if ((Object) capture instanceof AutoCloseable task) task.close();
        }
        root.addProperty("providerEpoch", Long.toString(snapshot.epoch()));
        JsonObject allStock = new JsonObject();
        for (var entry : grid.getStorageService().getCachedInventory())
            allStock.addProperty(key(entry.getKey()), Long.toString(entry.getLongValue()));
        root.add("networkStock", allStock);
        root.add("planningStock", amounts(snapshot.stock()));
        JsonArray emit = new JsonArray();
        snapshot.emitable().forEach(k -> emit.add(key(k)));
        root.add("external", emit);
        JsonArray ts = new JsonArray();
        targets.forEach(k -> ts.add(key(k)));
        root.add("targets", ts);
        JsonArray raw = new JsonArray();
        var fingerprints = new PatternFingerprint.Context();
        JsonObject discovery = new JsonObject();
        snapshot.structure().dependencies().forEach((k, sources) -> {
            JsonArray bindings = new JsonArray();
            sources.forEach(s -> bindings.add(fingerprints.of(s.values())));
            discovery.add(key(k), bindings);
        });
        root.add("discovery", discovery);
        // The public compiled catalog retains resolved identities, not all of the
        // captured alternatives. Export them in the original order before compilation.
        var field = CapturedPatternCatalog.class.getDeclaredField("entries");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var entries = (List<CapturedPatternCatalog.Entry>) field.get(snapshot.structure().catalog());
        for (var entry : entries) {
            JsonObject p = new JsonObject();
            p.addProperty("priority", entry.priority());
            p.addProperty("binding", fingerprints.of(entry.values()));
            LinkedHashSet<AEKey> dependencies = new LinkedHashSet<>();
            entry.values().inputs().forEach(i -> i.choices().forEach(c -> dependencies.add(c.stack().what())));
            entry.pattern().dependencies().forEachRemaining(dependencies::add);
            JsonArray deps = new JsonArray();
            dependencies.forEach(k -> deps.add(key(k)));
            p.add("dependencies", deps);
            p.addProperty("definition", entry.handle().getDefinition().toTagGeneric().toString());
            p.addProperty("boundedAlternatives", entry.pattern().bounded());
            JsonArray providers = new JsonArray();
            for (var provider : service.getProviders(entry.handle()))
                providers.add(provider.getClass().getName() + (provider instanceof com.gregtechceu.gtceu.api.machine.MetaMachine m ? "@" + m.getPos() : ""));
            p.add("providers", providers);
            raw.add(p);
        }
        root.add("patterns", raw);
        // A truncated diagnostic window cannot claim complete capture of the symbolic domain.
        root.addProperty("boundedAlternatives", snapshot.structure().boundedAlternatives() ||
                entries.stream().anyMatch(entry -> entry.pattern().bounded()));
        scheduler = new PlanningScheduler(4, 4, 4096, 2_000_000L);
        // Compilation and optional enumeration share one account and a single
        // scheduler owner. A second job must not reopen a completed job's budget.
        var build = snapshot.structure().catalog().build(budget);
        pending = scheduler.submit(new PlanningScheduler.Work<List<GraphRecipe<AEKey>>>() {
            final Map<String, GraphRecipe<AEKey>> recipes = new LinkedHashMap<>();
            final PatternFingerprint.Context context = new PatternFingerprint.Context();
            boolean compiled;
            int index;
            public boolean advance(PlanningScheduler.Slice slice) {
                if (!compiled) {
                    if (!build.advance(slice)) return false;
                    compiled = true;
                    if (build.result().compiler() != null) return true;
                }
                while (index < entries.size() && slice.nextUncharged()) {
                    budget.compilationCharge(1);
                    var entry = entries.get(index++);
                    String binding = context.of(entry.values());
                    for (var recipe : expand(entry.pattern(), binding, context, budget)) recipes.putIfAbsent(recipe.id(), recipe);
                }
                return index == entries.size();
            }
            public List<GraphRecipe<AEKey>> result() {
                var compiler = build.result().compiler();
                return compiler != null ? compiler.catalog() : List.copyOf(recipes.values());
            }
            @Override public void close() { build.close(); }
        }, budget);
        System.out.println("[AE Dump] captured targets=" + targets.size() + " patterns=" + raw.size() + " stock=" + snapshot.stock().size() + " bounded=" + root.get("boundedAlternatives"));
    }

    public static void poll() throws Exception {
        if (pending == null || !pending.isDone()) return;
        try {
            var compiled = pending.get();
            JsonArray recipes = new JsonArray();
            for (var recipe : compiled) {
                JsonObject r = new JsonObject();
                r.addProperty("id", recipe.id());
                r.addProperty("binding", recipe.binding());
                JsonArray slots = new JsonArray();
                for (var slot : recipe.slots()) {
                    JsonObject s = new JsonObject();
                    s.addProperty("key", key(slot.key()));
                    s.addProperty("amount", Long.toString(slot.amount()));
                    s.addProperty("slot", slot.inputSlot());
                    s.addProperty("configuration", slot.configuration());
                    s.addProperty("reusable", slot.reusable());
                    slots.add(s);
                }
                r.add("slots", slots);
                r.add("outputs", amounts(recipe.outputs()));
                r.add("executionOutputs", amounts(recipe.executionOutputs()));
                recipes.add(r);
            }
            root.add("recipes", recipes);
            root.add("keys", keys);
            root.addProperty("wallMs", (System.nanoTime() - started) / 1_000_000.0);
            Files.createDirectories(OUTPUT.getParent());
            Files.writeString(OUTPUT, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            System.out.println("[AE Dump] saved=" + OUTPUT + " recipes=" + recipes.size() + " keys=" + keys.size());
        } finally { clear(); }
    }

    private static void clear() {
        try {
            if (scheduler != null) scheduler.close();
        } finally {
            pending = null;
            scheduler = null;
            keys = null;
            root = null;
            ids.clear();
        }
    }
}
