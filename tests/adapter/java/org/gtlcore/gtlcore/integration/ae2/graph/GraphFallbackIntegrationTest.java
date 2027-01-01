package org.gtlcore.gtlcore.integration.ae2.graph;

import org.gtlcore.gtlcore.config.ConfigHolder;
import org.cgse.core.*;

import appeng.api.stacks.AEKey;
import appeng.crafting.pattern.AEProcessingPattern;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Exercise retry policy with a real AE processing pattern, router handoff and independent stock replay. */
public final class GraphFallbackIntegrationTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private enum Stop { NONE, AFTER_CAPTURE, BEFORE_CAPTURE, CANCELLED, UNSUPPORTED }

    private record Scenario(AEKey input, AEKey target, AEProcessingPattern binding) {
        private AeGraphPlan solve(boolean bounded, Stop stop, PlanningStatus.Stop limit) throws Exception {
            var memory = new PlanningMemory(64L << 20);
            var budget = new PlanningBudget(0, 10_000, 10_000, 8192, 64L << 20, () -> false, System::nanoTime)
                    .memory(memory);
            var capture = RoutedRequest.capture(binding, Map.of(input, 5L, target, 100L), bounded, budget);
            if (stop == Stop.UNSUPPORTED) capture = capture.thenApply(snapshot -> {
                StateReturn.<AEKey>unknown("unavailable_return_contract").requireExact();
                return snapshot;
            });
            long retained = budget.reservedBytes();
            var work = new RoutedRequest(capture, target, 7, budget) {
                boolean delivered, refused;

                @Override public boolean advance(PlanningScheduler.Slice slice) {
                    if (stop == Stop.NONE || stop == Stop.UNSUPPORTED ||
                            stop != Stop.BEFORE_CAPTURE && request.dependencies().isEmpty())
                        return super.advance(slice);
                    check(!delivered && (stop == Stop.BEFORE_CAPTURE || request.dependencies().contains(input)),
                            "Expected a single failure at the captured dependency boundary");
                    delivered = true;
                    if (stop == Stop.CANCELLED) request.cancel(false);
                    var failure = new PlanningBudget.Exhausted(limit);
                    try {
                        super.limited(failure);
                    } catch (PlanningBudget.Exhausted rejected) {
                        refused = rejected.limit() == limit;
                        throw rejected;
                    }
                    return true;
                }
            };
            try (var scheduler = new PlanningScheduler(1, 2, 1, 2_000_000)) {
                return (AeGraphPlan) scheduler.submit(work, budget).get(10, TimeUnit.SECONDS);
            } finally {
                if (stop == Stop.CANCELLED) check(work.refused, "The cancelled job re-entered planning");
                check(work.delivered == (limit != null), "Fault did not reach the router");
                check(budget.reservedBytes() == retained && memory.used() == 0,
                        "Unreleased request resources " + budget.reservedBytes() + "/" + retained + " global=" + memory.used());
            }
        }

        // A forced production request with no source is genuinely undecided.
        // Neither an empty projection nor the restricted ACYCLIC retry can turn
        // target stock into evidence of production or impossibility.
        private void unavailable(boolean bounded) throws Exception {
            var budget = new PlanningBudget(0, 10_000, () -> false);
            var structure = new GtlPatternCatalog.Structure(new CapturedPatternCatalog(List.of(), 0),
                    Set.of(target), Set.of(), Set.of(), bounded, Map.of(), 0);
            var snapshot = new GtlPatternCatalog.Snapshot(structure, Map.of(target, 100L), Set.of(), 0, false);
            var routed = new RoutedRequest(CompletableFuture.completedFuture(snapshot), target, 7, budget) {
                boolean retried;

                @Override public boolean advance(PlanningScheduler.Slice slice) {
                    boolean done = super.advance(slice);
                    retried |= activeBudget() != budget;
                    return done;
                }
            };
            try (var scheduler = new PlanningScheduler(1, 2, 1, 2_000_000)) {
                scheduler.submit(routed, budget).get(10, TimeUnit.SECONDS);
                throw new AssertionError("Absent pattern produced an order");
            } catch (ExecutionException failure) {
                var expected = bounded ? PlanningStatus.unresolved(PlanningStatus.Model.INCOMPLETE) : PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE);
                check(routed.retried && expected.equals(PlanningFailure.status(failure)),
                        "Lost primary classification or no retry " + bounded + "/" + routed.retried + "/" + failure);
            }
        }

        private void rejected(Stop stop, PlanningStatus.Stop limit) throws Exception {
            try {
                solve(false, stop, limit);
                throw new AssertionError("Fallback bypassed " + stop + " " + limit);
            } catch (CancellationException cancelled) {
                check(stop == Stop.CANCELLED, "Unexpected cancellation");
            } catch (ExecutionException failure) {
                check(PlanningFailure.status(failure).stop() == limit,
                        "Wrong router failure " + failure);
            }
        }

        private void preview(boolean bounded, PlanningStatus.Stop limit) throws Exception {
            var answer = solve(bounded, limit == null ? Stop.NONE : Stop.AFTER_CAPTURE, limit);
            check(answer.fallback() == (limit != null), "Unexpected retry status " + bounded + "/" + limit);
            check(answer.simulation() && answer.missingItems().get(input) == 1, "Wrong routed supply preview");
            check(answer.patternTimes().size() == 1 && answer.patternTimes().get(binding) == 3,
                    "Preview escaped captured source binding");
            check(answer.useJit(), "Routing changed the selected executor");
            var plan = answer.graph();
            check(plan.seeds().isEmpty(), "Invented a seed");
            check(plan.status().conditionalPreview() == (bounded || limit != null), "Wrong proof scope");
            PlanVerifier.verify(new GraphPlan<>(plan.target(), plan.amount(), plan.preserveSeeds(), plan.steps(),
                    plan.recipes(), plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0));
            check(SequenceSummary.of(plan.steps(), plan.recipes()).delta(target).compareTo(BigInteger.valueOf(7)) >= 0,
                    "Target stock replaced actual manufacturing");
            var keys = new HashSet<>(plan.initialExact().keySet());
            keys.addAll(plan.missingExact().keySet());
            for (AEKey key : keys) {
                long stock = key.equals(input) ? 5 : key.equals(target) ? 100 : 0;
                var expected = plan.initialExact().getOrDefault(key, BigInteger.ZERO)
                        .subtract(BigInteger.valueOf(stock)).max(BigInteger.ZERO);
                check(plan.missingExact().getOrDefault(key, BigInteger.ZERO).equals(expected),
                        "Declared AE bill disagrees with real stock");
            }
            for (var actual : plan.recipes().values())
                check(actual.binding().equals(PatternFingerprint.of(binding)), "Recipe lost the captured fingerprint");
        }
    }

    private static void unitFlow(boolean expected) {
        var budget = CraftingEngineRouter.planningBudget(1);
        try { check(budget.acyclicUnitFlow() == expected, "Unit transfer setting changed with the executor"); }
        finally { budget.closeMemory(); }
    }

    public static void run(AEKey input, AEKey target) throws Exception {
        var prior = ConfigHolder.INSTANCE;
        try {
            ConfigHolder.INSTANCE = new ConfigHolder();
            var ae = ConfigHolder.INSTANCE.ae;
            check(ae.ae2GraphFallback && ae.ae2CgseNextUnitFlow, "Fallback or transfer defaults changed");
            unitFlow(true);
            ae.ae2CgseNextUnitFlow = false;
            unitFlow(false);
            ae.ae2CgseNextUnitFlow = true;
            ae.ae2JitGraph = false;
            unitFlow(true);
            ae.ae2JitGraph = true;
            var order = new Scenario(input, target, RoutedRequest.pattern(input, 2, target, 3));
            for (var limit : List.of(PlanningStatus.Stop.SEARCH_LIMIT, PlanningStatus.Stop.TIMEOUT,
                    PlanningStatus.Stop.MEMORY_LIMIT, PlanningStatus.Stop.GRAPH_LIMIT))
                order.preview(false, limit);
            order.preview(false, null);
            order.preview(true, null);
            order.preview(true, PlanningStatus.Stop.SEARCH_LIMIT);
            order.unavailable(false);
            order.unavailable(true);
            ae.ae2GraphFallback = false;
            order.rejected(Stop.AFTER_CAPTURE, PlanningStatus.Stop.SEARCH_LIMIT);
            ae.ae2GraphFallback = true;
            order.rejected(Stop.CANCELLED, PlanningStatus.Stop.SEARCH_LIMIT);
            order.rejected(Stop.BEFORE_CAPTURE, PlanningStatus.Stop.MEMORY_LIMIT);
            order.rejected(Stop.AFTER_CAPTURE, PlanningStatus.Stop.QUEUE_LIMIT);
            try {
                order.solve(false, Stop.UNSUPPORTED, null);
                throw new AssertionError("Unsupported semantics bypassed");
            } catch (ExecutionException failure) {
                check(PlanningFailure.status(failure).stop() == PlanningStatus.Stop.UNSUPPORTED_PATTERN_SEMANTICS,
                        "Wrong unsupported failure");
                check("gtlcore.ae.graph.failure.unsupported_pattern_semantics".equals(GraphPlanningFailure.messageKey(failure)),
                        "Host failure translation changed");
            }
            var yaml = new dev.toma.configuration.config.format.YamlFormat();
            yaml.writeBoolean("ae2GraphFallback", false);
            var file = new java.io.File("graph-fallback-config.yml");
            yaml.writeFile(file);
            var read = new dev.toma.configuration.config.format.YamlFormat();
            read.readFile(file);
            check(!read.readBoolean("ae2GraphFallback"), "Disabled setting did not round-trip");
            System.out.println("Graph fallback routing and bounded preview scope passed");
        } finally { ConfigHolder.INSTANCE = prior; }
    }
}
