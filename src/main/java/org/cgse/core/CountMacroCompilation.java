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
    private CountMacroPreference<K> preference;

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
            recipes = calls == 0 ? null : FrozenRecipes.owned(pass.index.order);
            if (calls > 0) budget.note("count_recovery_interfaces", "optional_calls=" + calls + "; primitive_phases_retained");
            template = null;
            return finish(calls > 0 ? View.EXTENDED : View.UNAVAILABLE);
        }
        recipes = pass.finishedOrder();
        if (bodies.isEmpty() && pass.aliases == 0) return finish(View.UNCHANGED);
        budget.note("count_recovery", "recipes=" + model.recipes.size() + "->" + recipes.size() +
                "; macros=" + bodies.size() + "; aliases=" + pass.aliases);
        pass = null;
        preference = new CountMacroPreference<>(recipes);
        return false;
    }

    private boolean advancePreference() {
        if (!preference.step(budget)) return false;
        preferred = preference.preferred(budget);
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
        private CountMacroIndex<K> index;
        private final boolean opening;
        private final Set<String> originalIds = new HashSet<>();
        private final Map<K, Refusal> refusals = new HashMap<>();
        private Iterator<List<GraphRecipe<K>>> groups;
        private Iterator<GraphRecipe<K>> sources = Collections.emptyIterator();
        private int initialSize, stages;
        private int aliases;

        // A contraction needs two distinct rows. The last surviving row
        // needs neither an incidence rebuild nor a scan of all its outputs.
        private List<GraphRecipe<K>> finishedOrder() {
            if (compiled.size() != 1) return FrozenRecipes.owned(index.order);
            var last = compiled.values().iterator().next();
            mayReturnInputs = last.hasInputReturns();
            return List.of(last);
        }
        private Links links;

        Pass(boolean opening) {
            this.opening = opening;
            index = new CountMacroIndex<>(opening ? recipes : model.recipes, compiled, originalIds, opening);
        }

        boolean step() {
            do {
                if (groups == null) {
                    if (!index.step(budget)) return false;
                    aliases += index.aliases;
                    initialSize = compiled.size();
                    if (!opening && initialSize < 2) return true;
                    groups = index.ordered.values().iterator();
                    mayReturnInputs = index.mayReturnInputs;
                } else if (links != null) {
                    if (links.step()) links = null;
                } else if (sources.hasNext()) {
                    budget.charge(1);
                    var first = sources.next();
                    if (first.isOrdinary() && compiled.containsKey(first.id())) links = new Links(first);
                } else if (groups.hasNext()) {
                    sources = groups.next().iterator();
                } else if (!opening && compiled.size() > 1 && compiled.size() < initialSize) {
                    // Stale incidences are retried only in a strictly smaller graph.
                    groups = null;
                    index = new CountMacroIndex<>(compiled.values(), null, originalIds, false);
                } else return true;
            } while (budget.continueTurn());
            return false;
        }

        private final class Links {
            private final GraphRecipe<K> first;
            private final Iterator<K> ports;
            private final Set<String> seen = opening ? new HashSet<>() : null;
            private List<Macro<K>> calls = new ArrayList<>();
            private K seam;
            private List<GraphRecipe<K>> exits;
            private int next, inspected, installed;
            private long start, extra, copy;
            private CountMacroLink<K> joining;
            private Iterator<K> returning;
            private Set<K> opposite;

            Links(GraphRecipe<K> first) {
                this.first = first;
                ports = first.outputs().keySet().iterator();
            }

            boolean step() {
                if (joining != null) return join();
                if (exits == null) {
                    if (!ports.hasNext()) return true;
                    seam = ports.next();
                    if (opening) budget.operation(PlanningBudget.Operation.SCAN, 0);
                    else budget.charge(1);
                    if (first.inputs().containsKey(seam)) return false;
                    var consumersHere = index.consumers.get(seam);
                    if (consumersHere == null) return false;
                    if (opening) {
                        if (model.stock.getOrDefault(seam, 0L) == 0 && model.goal(seam).signum() == 0 &&
                                consumersHere.size() < 2) return false;
                    } else {
                        if (model.goal(seam).signum() != 0 || model.external.contains(seam) || index.producers.get(seam) != 1)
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
                    budget.charge(1);
                    var last = exits.get(inspected++);
                    if (!compiled.containsKey(last.id())) exits = null;
                    else if (!last.isOrdinary() || last.outputs().containsKey(seam)) refuse(last);
                    return false;
                }
                if (next == exits.size()) return install();
                var last = exits.get(next);
                if (opening) {
                    if (returning == null) {
                        budget.charge(1);
                        if (!last.isOrdinary() || last.outputs().containsKey(seam) || seen.contains(last.id()))
                            return skip();
                        var out = last.outputs().keySet();
                        var in = first.inputs().keySet();
                        returning = (out.size() < in.size() ? out : in).iterator();
                        opposite = out.size() < in.size() ? in : out;
                        return false;
                    }
                    if (!returning.hasNext()) return skip();
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    if (!opposite.contains(returning.next())) return false;
                    returning = null;
                    opposite = null;
                    seen.add(last.id());
                    start = memory;
                }
                next++;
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

            private boolean skip() {
                returning = null;
                opposite = null;
                if (++next == exits.size()) exits = null;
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
                    index.order.add(row);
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
                if (!calls.isEmpty()) calls = new ArrayList<>();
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
