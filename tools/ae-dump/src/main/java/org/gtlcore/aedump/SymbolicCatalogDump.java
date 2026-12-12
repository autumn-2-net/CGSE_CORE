// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.gtlcore.aedump;

import appeng.api.stacks.AEKey;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.cgse.core.CapturedCatalog;
import org.cgse.core.CapturedRecipe;

import java.util.List;
import java.util.Objects;

/** A diagnostic projection of frozen domains, in planner order. Never expand or solve while exporting. */
final class SymbolicCatalogDump {
    private final Data.Keys keys;
    private final long limit;
    private long bytes;
    private boolean stateFamilies;

    SymbolicCatalogDump(Data.Keys keys, long limit) {
        this.keys = keys;
        this.limit = limit;
    }

    long estimatedBytes() { return bytes; }

    JsonObject capture(Object catalog) {
        var result = Data.object("schema", "cgse-symbolic-catalog-v1", "replayable", false, "truncated", true);
        var entries = new JsonArray();
        result.add("entries", entries);
        try {
            List<CapturedCatalog.Entry<AEKey>> source = Objects.requireNonNull(Reflect.get(catalog, "entries"));
            result.addProperty("entry_count", source.size());
            result.addProperty("capture_complete", (Boolean) Reflect.get(catalog, "captureComplete"));
            for (var entry : source) {
                // Charge the frozen references before allocating the entry's JSON.
                // Only entire entries are retained when the section hits its cap.
                long cost = 1024L * entry.recipe().structuralSize();
                if (cost > limit - bytes - keys.estimatedBytes) {
                    result.addProperty("error", "capture_limit");
                    return result;
                }
                var item = describe(entry);
                if (cost > limit - bytes - keys.estimatedBytes) {
                    result.addProperty("error", "capture_limit");
                    return result;
                }
                entries.add(item);
                bytes += cost;
            }
            result.addProperty("truncated", false);
            result.addProperty("state_family_ids_only", stateFamilies);
        } catch (RuntimeException | LinkageError failure) {
            result.addProperty("error", failure.getClass().getName());
        }
        return result;
    }

    private JsonObject describe(CapturedCatalog.Entry<AEKey> entry) {
        var recipe = entry.recipe();
        List<CapturedRecipe.Input<AEKey>> inputs = Reflect.get(recipe, "inputs");
        List<CapturedRecipe.Amount<AEKey>> outputs = Reflect.get(recipe, "outputs");
        Boolean external = Objects.requireNonNull(Reflect.get(recipe, "external"));
        var item = Data.object("id", entry.id(), "binding", entry.binding(), "external", external,
                "capture_bounded", recipe.captureBounded());
        var products = new JsonArray();
        for (var output : outputs)
            products.add(Data.object("key", keys.id(output.what()), "amount", Long.toString(output.amount())));
        item.add("outputs", products);
        var slots = new JsonArray();
        for (var input : inputs) {
            var slot = Data.object("input_slot", slots.size(), "mode", input.mode().name(),
                    "multiplier", Long.toString(input.multiplier()));
            var choices = new JsonArray();
            for (var candidate : input.candidates()) {
                var stack = candidate.stack();
                var family = candidate.family();
                stateFamilies |= family != null;
                choices.add(Data.object("key", keys.id(stack.what()), "amount", Long.toString(stack.amount()),
                        "remaining", keys.id(candidate.remaining()), "configuration", candidate.configuration(),
                        "reusable", candidate.reusable(), "state_family", family == null ? null : family.id()));
            }
            slot.add("candidates", choices);
            slots.add(slot);
        }
        item.add("slots", slots);
        return item;
    }
}
