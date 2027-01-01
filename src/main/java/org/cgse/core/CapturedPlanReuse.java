// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Replay a single finite-capture proposal against the current domain. */
final class CapturedPlanReuse<K> implements AutoCloseable {

    private record Source(String id, BigInteger total, boolean complete, List<BigInteger> ordinals) {}
    private record Selection<K>(GraphRecipe<K> expected, BigInteger ordinal, CapturedCatalog.Entry<K> original,
                                List<Integer> alternatives, Decoded<K> fixed) {}
    private record Decoded<K>(String source, BigInteger ordinal, BigInteger total, boolean complete,
                              RecipeContract<K> contract) {}

    private final GraphPlan<K> previous;
    private final CapturedCatalog<K> catalog;
    private final List<CapturedCatalog.Entry<K>> entries;
    private final Map<K, List<Integer>> producers;
    private final CapturedBounds.Order<K> order;
    private final boolean preserve;
    private final PlanningBudget budget;
    private final long started;
    private final boolean allowRebind;
    private final Map<String, Source> sources = new LinkedHashMap<>();
    private final PlanningTelemetry.Observation observation;

    private final List<Selection<K>> selected = new ArrayList<>();
    private CapturedDeclarations declarations;
    private PlanReuseVerification.Funding<K> funding;
    private Iterator<Map.Entry<String, GraphRecipe<K>>> recipes;
    private List<Integer> bucket;
    private Iterator<Integer> providers, repair;
    private GraphRecipe<K> expected;
    private Iterator<Selection<K>> pending;
    private Selection<K> selection;
    private Decoded<K> decoded;
    private CapturedRecipeDomain<K> fixedDomain;
    private CapturedRecipeDomain<K>.FixedBinding assembling;
    private String fixedSource;
    private long fixedMark;
    private long pendingBytes;
    private final Map<String, GraphRecipe<K>> bindings = new LinkedHashMap<>();
    private final Map<String, String> renamed = new LinkedHashMap<>();
    private PlanRewrite.Cursor rewrite;
    private String source;
    private BigInteger ordinal;
    private GraphPlan<K> word, result;
    private PlanVerification<K> verification;
    private ForceCraftProof<K> production;
    private CapturedStartupVerification<K> startup;
    private long memory, decodes;
    private int phase;

    CapturedPlanReuse(GraphPlan<K> previous, List<CapturedCatalog.Entry<K>> entries, Map<K, List<Integer>> producers,
                      CapturedBounds.Order<K> order, boolean preserve, PlanningBudget budget, long started,
                      boolean allowRebind, CapturedDeclarations declarations, CapturedCatalog<K> catalog) {
        this.catalog = catalog;
        this.allowRebind = allowRebind;
        this.declarations = declarations;
        this.previous = previous;
        this.entries = entries;
        this.producers = producers;
        this.order = order;
        this.preserve = preserve;
        this.budget = budget;
        this.started = started;
        observation = budget.observeCandidate(PlanningBudget.CandidateOrigin.PLAN_REUSE);
    }

    boolean expanded() {
        return rewrite != null || decodes > previous.recipes().size() || verification != null && verification.expanded();
    }

    // Look up the complete set of static bindings before charging current
    // funding or expanding any domain. Explicit repairs may use other providers.
    private boolean lookup() {
        if (decoded != null) {
            var comparison = decoded.contract().match(budget);
            if (comparison == RecipeContract.Result.MORE) return false;
            if (comparison != RecipeContract.Result.MATCH) return decline("recipe_semantics", false);
            decoded = null;
            return false;
        }
        budget.cacheScan();
        try {
            if (recipes == null) {
                if (!previous.status().executable() || !previous.missingExact().isEmpty() || previous.steps() == null ||
                        !RecipeContract.indexKey(previous.target()).equals(order.target()) || order.amount() != previous.amount() ||
                        preserve != previous.preserveSeeds()) return decline("request_semantics", false);
                long keys = previous.initialExact().size() + (long) previous.seeds().size();
                long bytes = 2048L + 640L * previous.recipes().size() + 192L * keys;
                if (!budget.tryReserveSpare(bytes)) return decline("memory_admission", true);
                memory = bytes;
                recipes = previous.recipes().entrySet().iterator();
            } else if (declarations != null && declarations.pending()) {
                if (!declarations.step()) return decline("recipe_semantics", false);
            } else if (providers != null) {
                CapturedCatalog.Entry<K> entry = null;
                if (providers.hasNext()) {
                    int index = providers.next();
                    entry = entries.get(index);
                    if (!source.equals(entry.id())) return false;
                    if (!expected.binding().equals(entry.binding())) {
                        if (!allowRebind) return decline("recipe_binding", false);
                        entry = null;
                    } else if (allowRebind && ordinal.signum() != 0 && entry.recipe().size() == 1) {
                        // The original ordinal is absent. A singleton may
                        // still supply #0 in normal replacement order.
                        entry = null;
                    } else {
                        // A fixed catalog entry can reject a stale public
                        // proposal before any current inventory is priced.
                        if (!allowRebind) decoded = fixed(entry, expected);
                        if (decoded != null && ordinal.signum() != 0) return decline("recipe_semantics", false);
                        if (decoded == null && declarations != null && !declarations.select(index, entry, budget))
                            return decline("memory_admission", true);
                    }
                } else if (!allowRebind || bucket.isEmpty()) return decline("recipe_removed", false);
                selected.add(new Selection<>(expected, ordinal, entry, bucket, decoded));
                providers = null;
            } else if (recipes.hasNext()) {
                var next = recipes.next();
                String id = next.getKey();
                expected = next.getValue();
                if (expected == null || !expected.id().equals(id)) return decline("recipe_id", false);
                int split = id.lastIndexOf('#');
                if (split < 0 || id.length() - split > 1025) return decline("recipe_id", false);
                source = id.substring(0, split);
                try { ordinal = new BigInteger(id.substring(split + 1)); }
                catch (NumberFormatException malformed) { return decline("recipe_id", false); }
                if (ordinal.signum() < 0 || !id.equals(source + "#" + ordinal)) return decline("recipe_id", false);
                K product = expected.executionOutputs().keySet().iterator().next();
                bucket = producers.getOrDefault(product, List.of());
                providers = bucket.iterator();
            } else if (declarations != null && declarations.reordered()) {
                if (!declarations.step()) return decline("recipe_semantics", false);
            } else {
                clearDeclarations();
                pending = selected.iterator();
                funding = new PlanReuseVerification.Funding<>(previous, order.required());
                phase = 1;
            }
            return false;
        } catch (RuntimeException failure) {
            budget.failedLookup("plan_reuse", failure);
            return decline("stale_binding", false);
        }
    }

    boolean step() {
        long work = observation == null ? 0 : budget.threadTicks();
        long nanos = observation == null ? 0 : System.nanoTime();
        try (var costs = budget.trace(PlanningCostTrace.Origin.PLAN_REUSE, PlanningCostTrace.Stage.VERIFY)) {
            budget.phase(PlanningBudget.Phase.VERIFY);
            if (phase == 0) return lookup();
            if (phase == 1) {
                if (!funding.step(order.stock(), order.external(), budget)) return false;
                if (funding.rejection() != null) return decline(funding.rejection(), false);
                phase = 2;
                return false;
            }
            if (decoded != null) return compare();
            if (assembling != null) return assemble();
            if (repair != null) {
                budget.cacheScan();
                if (!repair.hasNext()) return decline("recipe_removed", false);
                var entry = entries.get(repair.next());
                // The same ordinal in the same immutable domain cannot
                // repair a contract we just rejected.
                if (entry == selection.original()) return false;
                return decode(entry);
            }
            if (phase == 2 && pending.hasNext()) {
                selection = pending.next();
                if (selection.fixed() != null) return install(selection.fixed());
                if (selection.original() == null) {
                    budget.cacheScan();
                    return retry();
                }
                return decode(selection.original());
            }
            // A resumed child pays its own operations. Only construction
            // and consumption of its result belong to this owner.
            if (phase != 2 || !renamed.isEmpty()) budget.relay();
            switch (phase) {
                case 2 -> {
                    // Drop old proof flags, counts, alternative plans and execution caches.
                    var steps = previous.steps();
                    if (!renamed.isEmpty()) {
                        if (rewrite == null) rewrite = ReplanProposal.rename(steps, renamed, budget);
                        if (!rewrite.step()) return false;
                        steps = rewrite.take(bytes -> memory += bytes);
                    }
                    budget.charge(1);
                    word = new GraphPlan<>(order.target(), order.amount(), preserve, steps, bindings,
                            previous.initialExact(), previous.seeds(), Map.of(),
                            PlanningStatus.funded(), 0, 0);
                    verification = PlanVerification.delivery(word, budget, order.force());
                    phase = 3;
                }
                case 3 -> {
                    if (!verification.step()) return false;
                    budget.checkpoint();
                    if (order.force()) {
                        production = new ForceCraftProof<>(word, verification, order.required(), budget);
                        phase = 4;
                    } else return checkStartup();
                }
                case 4 -> {
                    if (!production.step()) return false;
                    budget.checkpoint();
                    if (!production.proved()) return decline("force_craft_" + production.outcome(),
                            production.feedback() == CandidateFeedback.INCONCLUSIVE);
                    return checkStartup();
                }
                case 5 -> {
                    if (!startup.step()) return false;
                    budget.checkpoint();
                    if (!startup.accepted()) return decline("seed_startup_" + startup.reason(), true);
                    return accept();
                }
                default -> throw new IllegalStateException("Invalid captured reuse phase");
            }
            return false;
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            PlanRetention.checkStop(invalid);
            return decline("invalid_witness", false);
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() == PlanningStatus.Stop.MEMORY_LIMIT) return decline("memory_limit", true);
            throw limit;
        } finally {
            if (observation != null) observation.visit(work, nanos);
        }
    }

    private boolean retry() {
        if (!allowRebind) return decline("recipe_semantics", false);
        if (repair == null) repair = selection.alternatives().iterator();
        return false;
    }

    private Decoded<K> fixed(CapturedCatalog.Entry<K> entry, GraphRecipe<K> proposed) {
        var fixed = catalog == null ? null : catalog.cachedBinding(entry, budget);
        return fixed == null ? null : new Decoded<>(entry.id(), BigInteger.ZERO, BigInteger.ONE,
                !entry.recipe().captureBounded(), new RecipeContract<>(proposed, fixed));
    }

    private boolean decode(CapturedCatalog.Entry<K> entry) {
        if (allowRebind) {
            decoded = fixed(entry, selection.expected());
            if (decoded != null) return false;
        }
        decodes++;
        if (entry.recipe().size() == 1) {
            if (repair == null && selection.ordinal().signum() != 0) return retry();
            fixedSource = entry.id();
            fixedDomain = CapturedRecipeDomain.singleton(entry.recipe(), budget);
            fixedMark = fixedDomain.markResolved();
            assembling = fixedDomain.new FixedBinding(entry.id() + "#0", entry.binding());
            return false;
        }
        try (var domain = entry.recipe().domain(budget)) {
            // Never enumerate a Cartesian domain to find a new ordinal.
            var choice = selection.ordinal();
            if (choice.compareTo(domain.size()) >= 0) return retry();
            long mark = domain.markResolved();
            var current = domain.bind(choice, entry.id() + "#" + choice, entry.binding());
            // The domain may retire before the first port comparison. Keep
            // the whole resolved binding charged until discarded or delivered.
            pendingBytes = domain.transferResolved(mark);
            long digits = (choice.bitLength() + 7L) / 8;
            if (!sources.containsKey(entry.id())) digits += (domain.size().bitLength() + 7L) / 8;
            if (digits > 128) {
                if (!budget.tryReserveSpare(digits)) return decline("memory_admission", true);
                pendingBytes += digits;
            }
            decoded = new Decoded<>(entry.id(), choice, domain.size(), domain.captureComplete(),
                    new RecipeContract<>(selection.expected(), current));
        }
        return false;
    }

    private boolean assemble() {
        var current = assembling.step();
        if (current == null) return false;
        pendingBytes = fixedDomain.transferResolved(fixedMark);
        decoded = new Decoded<>(fixedSource, BigInteger.ZERO, BigInteger.ONE, fixedDomain.captureComplete(),
                new RecipeContract<>(selection.expected(), current));
        fixedDomain.close();
        fixedDomain = null;
        assembling = null;
        return false;
    }

    private boolean compare() {
        var result = decoded.contract().match(budget);
        if (result == RecipeContract.Result.MORE) return false;
        var candidate = decoded;
        decoded = null;
        if (result != RecipeContract.Result.MATCH) {
            budget.release(pendingBytes);
            pendingBytes = 0;
            return result == RecipeContract.Result.STALE ? decline("stale_binding", false) : retry();
        }
        return install(candidate);
    }

    private boolean install(Decoded<K> candidate) {
        // The current order constructs its own binding and coverage tables.
        budget.charge(1);
        var current = candidate.contract().current();
        String prior = selection.expected().id();
        if (!current.id().equals(prior)) renamed.put(prior, current.id());
        if (bindings.putIfAbsent(current.id(), current) == null) {
            memory += pendingBytes;
            pendingBytes = 0;
            sources.computeIfAbsent(candidate.source(), key -> new Source(key, candidate.total(),
                    candidate.complete(), new ArrayList<>())).ordinals().add(candidate.ordinal());
        } else {
            budget.release(pendingBytes);
            pendingBytes = 0;
        }
        repair = null;
        return false;
    }

    private boolean checkStartup() {
        if (!preserve) return accept();
        startup = new CapturedStartupVerification<>(entries, producers, word, order.stock(), order.external(), budget, false);
        phase = 5;
        return false;
    }

    private boolean accept() {
        result = word.replayed(verification, budget.nodes(), System.nanoTime() - started);
        budget.note("plan_reuse", "accepted; captured_recipes=" + result.recipes().size());
        if (observation != null) observation.finish(PlanningBudget.CandidateOutcome.ACCEPTED);
        return true;
    }

    private boolean decline(String reason, boolean limited) {
        budget.note("plan_reuse", "declined; reason=" + reason + "; captured=true");
        if (observation != null) observation.finish(limited ? PlanningBudget.CandidateOutcome.INCONCLUSIVE :
                PlanningBudget.CandidateOutcome.REJECTED);
        return true;
    }

    GraphPlan<K> result() { return result; }

    List<CapturedCatalog.DomainCoverage> domains() {
        return sources.values().stream().map(s -> new CapturedCatalog.DomainCoverage(
                s.id(), BigInteger.ZERO, s.total(), s.ordinals(), s.complete())).toList();
    }

    private void clearDeclarations() {
        if (declarations != null) declarations.release(budget);
        declarations = null;
    }

    @Override public void close() {
        clearDeclarations();
        if (observation != null) observation.finish(PlanningBudget.CandidateOutcome.ABANDONED);
        if (rewrite != null) rewrite.close();
        if (startup != null) startup.close();
        if (production != null) production.close();
        if (verification != null) verification.close();
        if (fixedDomain != null) fixedDomain.close();
        assembling = null;
        budget.release(memory + pendingBytes);
        memory = pendingBytes = 0;
        decoded = null;
    }
}
