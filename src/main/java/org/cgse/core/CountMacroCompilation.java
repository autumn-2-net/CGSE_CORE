// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Compiles a positive-only view. Each accepted contraction removes one producer,
 * replaces all its exits and records how to expand the resulting columns.
 * No column omission in this view can exclude an original count or order.
 * The fallback view adds calls alongside the primitive interface, on demand.
 */
final class CountMacroCompilation<K> implements AutoCloseable {
    private record Signature<K>(Map<K, Long> inputs, Map<K, Long> outputs) {}
    // A non-representable join is a fact about these two columns only.
    private record Refusal(String source, String exit) {}
    private record Macro<K>(GraphRecipe<K> recipe, PlanStep body) {}

    private final RecipeCountModel<K> model;
    private final PlanningBudget budget;
    private long memory;
    private CountRecoveryTemplates.Template<K> template;
    private CountRecoveryTemplates<K>.Match matching;
    private CountRecoveryTemplates<K>.Preparation writing;
    private Map<String, PlanStep> bodies = new LinkedHashMap<>();
    private List<GraphRecipe<K>> recipes, preferred;
    enum View { BUILDING, UNAVAILABLE, UNCHANGED, CONTRACTED, EXTENDED }
    private View view = View.BUILDING;
    private boolean reusable = true;
    private boolean mayReturnInputs;
    private Pass pass;
    private Preference preference;

    CountMacroCompilation(RecipeCountModel<K> model, PlanningBudget budget) {
        this.model = model;
        this.budget = budget;
    }

    Map<String, PlanStep> bodies() { return bodies; }
    List<GraphRecipe<K>> recipes() { return recipes; }
    List<GraphRecipe<K>> preferred() { return preferred; }
    boolean mayReturnInputs() { return template == null ? mayReturnInputs : template.mayReturnInputs; }
    View view() { return view; }

    CountDerivedCompiler<K> compiler(Collection<GraphRecipe<K>> view) {
        return new CountDerivedCompiler<>(model, view, template);
    }

    private boolean allocatePass() {
        // The closure already counted every port in the immutable model.
        return reserve(2048L + 512L * model.recipes.size() + 384L * model.incidences);
    }

    boolean openInterfaces() {
        if (view != View.CONTRACTED) return false;
        if (memory == 0 && !allocatePass()) return false;
        view = View.BUILDING;
        pass = new Pass(true);
        return true;
    }

    boolean step() {
        if (view != View.BUILDING) return true;
        if (writing != null) {
            if (!writing.step()) return false;
            template = writing.result();
            writing = null;
            return finish(View.CONTRACTED);
        }
        if (preference != null) return advancePreference();
        if (pass == null) {
            if (model.recoveryTemplates != null) {
                if (matching == null) matching = model.recoveryTemplates.match(model);
                if (!matching.step()) return false;
                template = matching.result();
            }
            if (template != null) {
                budget.note("count_recovery_cache", "reused; recipes=" + template.recipes.size() +
                        "; macros=" + template.bodies.size() + "; structural_only");
                return finish(View.CONTRACTED);
            }
            // Preserve the completed miss if its lookup used up this turn.
            if (budget.yieldRequested()) return false;
            matching = null;
            if (!allocatePass()) return finish(View.UNAVAILABLE);
            pass = new Pass(false);
        }
        if (!pass.step()) return false;
        if (pass.opening) {
            int calls = pass.compiled.size() - recipes.size();
            recipes = calls == 0 ? null : FrozenRecipes.owned(pass.order);
            if (calls > 0) budget.note("count_recovery_interfaces", "optional_calls=" + calls + "; primitive_phases_retained");
            template = null;
            return finish(calls > 0 ? View.EXTENDED : View.UNAVAILABLE);
        }
        recipes = FrozenRecipes.owned(pass.order);
        if (bodies.isEmpty() && pass.aliases == 0) return finish(View.UNCHANGED);
        budget.note("count_recovery", "recipes=" + model.recipes.size() + "->" + recipes.size() +
                "; macros=" + bodies.size() + "; aliases=" + pass.aliases);
        pass = null;
        preference = new Preference();
        return false;
    }

    private boolean advancePreference() {
        if (!preference.step()) return false;
        preferred = preference.preferred();
        preference = null;
        if (!reusable || model.recoveryTemplates == null) return finish(View.CONTRACTED);
        writing = model.recoveryTemplates.prepare(model, recipes, preferred, bodies);
        return false;
    }

    private boolean finish(View result) {
        if (template != null) {
            recipes = template.recipes;
            preferred = template.retained;
            bodies = template.bodies;
            releaseTo(0);
        }
        pass = null;
        matching = null;
        preference = null;
        view = result;
        return true;
    }

    private final class Pass {
        private final Map<String, GraphRecipe<K>> compiled = new LinkedHashMap<>();
        private List<GraphRecipe<K>> order = new ArrayList<>();
        private final Map<K, Integer> producers = new HashMap<>();
        private final Map<K, List<GraphRecipe<K>>> consumers = new HashMap<>();
        private final Map<Integer, List<GraphRecipe<K>>> ordered = new TreeMap<>();
        private final boolean opening;
        private final Set<String> originalIds = new HashSet<>();
        private final Map<K, Refusal> refusals = new HashMap<>();
        private Set<Signature<K>> unique;
        private Iterator<GraphRecipe<K>> input;
        private Iterator<List<GraphRecipe<K>>> groups;
        private Iterator<GraphRecipe<K>> sources = Collections.emptyIterator();
        private int initialSize, stages;
        private int aliases;
        private Links links;

        Pass(boolean opening) {
            this.opening = opening;
            if (!opening) unique = new HashSet<>();
            input = (opening ? recipes : model.recipes).iterator();
        }

        // Deduplication, indexing and fan-out restoration yield inside a
        // single pass. A paused pass owns its index and any uncommitted exits.
        boolean step() {
            do {
                if (input != null) {
                    if (input.hasNext()) {
                        budget.check();
                        var recipe = input.next();
                        if (unique != null) {
                            if (recipe.id().startsWith("@recovery/")) originalIds.add(recipe.id());
                            if (ordinary(recipe) && !unique.add(new Signature<>(recipe.inputs(), recipe.outputs())))
                                aliases++;
                            else compiled.put(recipe.id(), recipe);
                        } else index(recipe);
                    } else if (unique != null) {
                        unique = null;
                        input = compiled.values().iterator();
                    } else {
                        input = null;
                        initialSize = compiled.size();
                        groups = ordered.values().iterator();
                    }
                } else if (links != null) {
                    if (links.step()) links = null;
                } else if (sources.hasNext()) {
                    budget.check();
                    var first = sources.next();
                    if (ordinary(first) && compiled.containsKey(first.id())) links = new Links(first);
                } else if (groups.hasNext()) {
                    sources = groups.next().iterator();
                } else if (!opening && compiled.size() < initialSize) {
                    // Stale incidences are retried only in a strictly smaller graph.
                    order = new ArrayList<>(compiled.size());
                    mayReturnInputs = false;
                    producers.clear();
                    consumers.clear();
                    ordered.clear();
                    input = compiled.values().iterator();
                } else return true;
            } while (budget.continueTurn());
            return false;
        }

        private void index(GraphRecipe<K> recipe) {
            order.add(recipe);
            mayReturnInputs |= recipe.hasInputReturns();
            if (opening) compiled.put(recipe.id(), recipe);
            recipe.inputs().keySet().forEach(key -> consumers.computeIfAbsent(key, unused -> new ArrayList<>()).add(recipe));
            if (!opening) recipe.outputs().keySet().forEach(key -> producers.merge(key, 1, Integer::sum));
            // Stable output-arity buckets keep internal stages before returning exits.
            int rank = opening ? 0 : recipe.outputs().size();
            ordered.computeIfAbsent(rank, unused -> new ArrayList<>()).add(recipe);
        }

        private final class Links {
            private final GraphRecipe<K> first;
            private final Iterator<K> ports;
            private final Set<String> seen = opening ? new HashSet<>() : null;
            private final List<Macro<K>> calls = new ArrayList<>();
            private K seam;
            private List<GraphRecipe<K>> exits;
            private int next, inspected, installed;
            private long start, extra, copy;
            private CountMacroLink<K> joining;

            Links(GraphRecipe<K> first) {
                this.first = first;
                ports = first.outputs().keySet().iterator();
            }

            boolean step() {
                if (joining != null) return join();
                if (exits == null) {
                    if (!ports.hasNext()) return true;
                    seam = ports.next();
                    if (!opening) budget.check();
                    if (first.inputs().containsKey(seam)) return false;
                    var consumersHere = consumers.get(seam);
                    if (consumersHere == null) return false;
                    if (opening) {
                        if (model.stock.getOrDefault(seam, 0L) == 0 && model.goal(seam).signum() == 0 &&
                                consumersHere.size() < 2) return false;
                    } else {
                        if (model.goal(seam).signum() != 0 || model.external.contains(seam) || producers.get(seam) != 1)
                            return false;
                        var refused = refusals.get(seam);
                        if (refused != null && first.id().equals(refused.source()) && compiled.containsKey(refused.exit()))
                            return false;
                    }
                    exits = consumersHere;
                    inspected = next = 0;
                    start = memory;
                    extra = -ports(first);
                    return false;
                }
                // A prior contraction may have removed a later exit in this
                // sweep. Do not build any body until the entire fan is live.
                if (!opening && inspected < exits.size()) {
                    budget.check();
                    var last = exits.get(inspected++);
                    if (!compiled.containsKey(last.id())) exits = null;
                    else if (!ordinary(last) || last.outputs().containsKey(seam)) refuse(last);
                    return false;
                }
                if (next == exits.size()) return install();
                var last = exits.get(next++);
                if (opening) {
                    budget.check();
                    if (!ordinary(last) || last.outputs().containsKey(seam) ||
                            Collections.disjoint(last.outputs().keySet(), first.inputs().keySet()) || !seen.add(last.id())) {
                        if (next == exits.size()) exits = null;
                        return false;
                    }
                    start = memory;
                }
                // Detach shared expansion entries only when installing a real extension.
                copy = opening && template != null && bodies == template.bodies ? 96L * bodies.size() : 0;
                if (!reserve(copy + 1536L + 768L * (ports(first) + ports(last)))) {
                    // Memory pressure says nothing about the join itself.
                    reusable = false;
                    discard();
                    return false;
                }
                String id = opening ? "@recovery/interface/" + stages++ : "@recovery/" + stages + "/" + calls.size();
                while (originalIds.contains(id) || compiled.containsKey(id)) id += "/";
                joining = new CountMacroLink<>(first, last, seam, id);
                return false;
            }

            private boolean join() {
                if (!joining.step(budget)) return false;
                var last = exits.get(next - 1);
                var row = joining.product();
                if (row == null) {
                    joining = null;
                    refuse(last);
                    return false;
                }
                if (opening && !writable()) return false;
                var call = new Macro<>(row, new PlanStep.Sequence(List.of(
                        invoke(first.id(), joining.starts), invoke(last.id(), joining.finishes))));
                joining = null;
                if (opening) {
                    add(call);
                    order.add(row);
                    mayReturnInputs |= row.hasInputReturns();
                    releaseTo(start + copy + 896L + 384L * ports(row));
                    if (next == exits.size()) exits = null;
                } else {
                    calls.add(call);
                    extra += ports(row) - ports(last);
                }
                return false;
            }

            private void refuse(GraphRecipe<K> last) {
                if (!opening) refusals.put(seam, new Refusal(first.id(), last.id()));
                discard();
            }

            private void discard() {
                releaseTo(start);
                calls.clear();
                if (!opening || next == exits.size()) exits = null;
            }

            // The index remains private until all replacements have landed.
            private boolean install() {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (installed == 0) compiled.remove(first.id());
                compiled.remove(exits.get(installed).id());
                add(calls.get(installed++));
                if (installed < calls.size()) return false;
                stages++;
                releaseTo(start + 384L * (calls.size() + Math.max(0, extra)));
                return true;
            }
        }

        private Iterator<Map.Entry<String, PlanStep>> copying;
        private Map<String, PlanStep> detached;

        private boolean writable() {
            // A hit without an extension shares the immutable body table.
            if (template == null || bodies != template.bodies) return true;
            if (copying == null) {
                copying = bodies.entrySet().iterator();
                detached = new LinkedHashMap<>();
            }
            while (copying.hasNext()) {
                budget.cacheScan();
                var entry = copying.next();
                detached.put(entry.getKey(), entry.getValue());
                if (!budget.continueTurn()) return false;
            }
            bodies = detached;
            copying = null;
            detached = null;
            return true;
        }

        private void add(Macro<K> call) {
            compiled.put(call.recipe().id(), call.recipe());
            bodies.put(call.recipe().id(), call.body());
        }

        private PlanStep invoke(String id, long times) {
            var body = bodies.get(id);
            return body == null ? new PlanStep.Batch(id, times) :
                    times == 1 ? body : PlanStep.repeat(body, BigInteger.valueOf(times));
        }
    }

    // A cheaper ordering hint, never a negative proof. Retain the complete
    // graph too, so a less productive exit can still be chosen in the next view.
    private final class Preference {
        private final Map<Map<K, Long>, Map<K, List<GraphRecipe<K>>>> groups = new HashMap<>();
        private final Set<String> omitted = new HashSet<>();
        private int position;
        private boolean indexed;
        private GraphRecipe<K> first;
        private Iterator<GraphRecipe<K>> peers;

        private List<GraphRecipe<K>> filtered;

        boolean step() {
            do {
                if (filtered != null) {
                    if (position == recipes.size()) return true;
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    var row = recipes.get(position++);
                    if (!omitted.contains(row.id())) filtered.add(row);
                } else if (peers != null && peers.hasNext()) {
                    budget.check();
                    var other = peers.next();
                    if (first == other || omitted.contains(other.id()) || first.outputs().equals(other.outputs())) continue;
                    if (first.outputs().entrySet().stream().allMatch(e -> other.outputs().getOrDefault(e.getKey(), 0L) >= e.getValue())) {
                        omitted.add(first.id());
                        peers = null;
                    }
                } else if (position == recipes.size()) {
                    if (indexed) {
                        if (omitted.isEmpty()) return true;
                        filtered = new ArrayList<>(recipes.size() - omitted.size());
                    }
                    indexed = true;
                    position = 0;
                } else {
                    var recipe = recipes.get(position++);
                    if (!ordinary(recipe)) continue;
                    budget.check();
                    if (!indexed) {
                        var rows = groups.computeIfAbsent(recipe.inputs(), unused -> new HashMap<>());
                        recipe.outputs().keySet().forEach(key -> rows.computeIfAbsent(key, unused -> new ArrayList<>()).add(recipe));
                    } else {
                        first = recipe;
                        var rows = groups.get(first.inputs());
                        List<GraphRecipe<K>> matches = null;
                        for (K key : first.outputs().keySet()) {
                            var list = rows.get(key);
                            if (matches == null || list.size() < matches.size()) matches = list;
                        }
                        peers = matches == null ? null : matches.iterator();
                    }
                }
            } while (budget.continueTurn());
            return false;
        }

        List<GraphRecipe<K>> preferred() {
            if (omitted.isEmpty()) return recipes;
            budget.note("count_recovery", "returning_candidate; optional_exits_deferred=" + omitted.size());
            return FrozenRecipes.owned(filtered);
        }
    }

    private static long ports(GraphRecipe<?> recipe) {
        return (long) recipe.inputs().size() + recipe.outputs().size();
    }

    private boolean reserve(long bytes) {
        if (!budget.tryReserveSpare(bytes)) return false;
        memory += bytes;
        return true;
    }

    private void releaseTo(long retained) {
        budget.release(memory - retained);
        memory = retained;
    }

    private static boolean ordinary(GraphRecipe<?> recipe) {
        return recipe.configurationInputs().isEmpty() && recipe.reusableInputs().isEmpty();
    }

    @Override public void close() {
        if (writing != null) { writing.close(); writing = null; }
        pass = null;
        matching = null;
        preference = null;
        bodies = Map.of();
        recipes = preferred = null;
        template = null;
        releaseTo(0);
    }
}
