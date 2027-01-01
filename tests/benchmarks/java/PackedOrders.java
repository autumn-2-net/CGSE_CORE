// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.*;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ExecutionException;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.PrimitivePlanOracle.*;

/** Blind v2 replay. Only the model and limit reach this process. */
public final class PackedOrders {
    /** Write service and adoption rows only after the last worker has left.
     * An ordinal separates repeated orders in a single cold/warm comparison. */
    private record Profile(BufferedWriter orders, BufferedWriter services, BufferedWriter changes,
                           BufferedWriter management) {
        private static BufferedWriter table(Path dir, String file) throws IOException {
            return dir == null ? null : Files.newBufferedWriter(dir.resolve(file), StandardOpenOption.CREATE_NEW);
        }

        private static void row(BufferedWriter writer, Object... values) throws IOException {
            for (int i = 0; i < values.length; i++) {
                if (i != 0) writer.write('\t');
                writer.write(String.valueOf(values[i]));
            }
            writer.newLine();
        }

        void headers() throws IOException {
            row(management, "ordinal", "id", "visits", "admissions", "resumes", "control_resumes",
                    "idle_resumes", "repeated_control_resumes", "longest_control_run", "dispatch_units",
                    "relays", "leaf_turns", "empty_leaf_turns", "service_overruns", "max_excess_ticks",
                    "deadline_overruns", "max_lateness_ns");
            row(orders, "ordinal", "id", "search_ticks", "compile_ticks", "other_search_ticks",
                    "other_compile_ticks", "ticks_per_work", "selections", "selection_ns", "peak_workers",
                    "peak_bytes", "elapsed_ns", "admitted_search_ticks", "admitted_compile_ticks",
                    "refused_search_ticks", "refused_compile_ticks", "channel",
                    "cache_access_work", "cache_preparation_work", "cache_management_work");
            row(services, "ordinal", "id", "algorithm", "instance", "search_ticks", "compile_ticks",
                    "aux_ticks", "relay_ticks", "service_ticks", "cpu_ns", "active_ns", "queued_ns",
                    "waiting_ns", "dispatches", "peak_visit_bytes", "peak_request_bytes", "first_verified_search",
                    "first_verified_compile", "first_verified_ns", "candidates", "constraints", "conflicts",
                    "proofs", "improvements",
                    "admitted_search_ticks", "admitted_compile_ticks", "refused_search_ticks", "refused_compile_ticks");
            row(changes, "ordinal", "id", "revision", "algorithm", "instance", "elapsed_ns", "search",
                    "compile", "amount", "deliverable", "original_infeasible", "result",
                    "channel", "improved", "new_original_proof");
        }

        void write(int ordinal, String name, PlanningBudget budget, long elapsed, long channel) throws IOException {
            var trace = budget.algorithmMetrics();
            var cache = budget.cacheWork();
            var m = budget.managementMetrics();
            row(management, ordinal, name, m.visits(), m.admissions(), m.resumes(), m.controlResumes(),
                    m.idleResumes(), m.repeatedControlResumes(), m.longestControlRun(), m.dispatchUnits(),
                    m.relays(), m.leafTurns(), m.emptyLeafTurns(), m.serviceOverruns(), m.maxExcessTicks(),
                    m.deadlineOverruns(), m.maxLatenessNanos());
            row(orders, ordinal, name, trace.searchTicks(), trace.compilationTicks(),
                    trace.unassignedSearchTicks(), trace.unassignedCompilationTicks(), AlgorithmMetrics.TICKS_PER_WORK,
                    trace.selections(), trace.selectionNanos(), budget.metrics().peakActiveWorkers(),
                    budget.peakBytes(), elapsed, trace.admittedSearchTicks(), trace.admittedCompilationTicks(),
                    trace.refusedSearchTicks(), trace.refusedCompilationTicks(), channel,
                    cache.accessWork(), cache.preparationWork(), cache.managementWork());
            for (var instance : trace.instances()) {
                var use = instance.usage();
                var events = use.events();
                row(services, ordinal, name, instance.algorithm(), instance.id(), use.searchTicks(),
                        use.compilationTicks(), use.auxiliaryTicks(), use.relayTicks(), use.serviceTicks(),
                        use.cpuNanos(), use.activeNanos(), use.queuedNanos(), use.waitingNanos(), use.dispatches(),
                        use.peakVisitBytes(), use.peakRequestBytes(), use.firstVerifiedSearchWork(),
                        use.firstVerifiedCompilationWork(), use.firstVerifiedNanos(),
                        events.getOrDefault(AlgorithmEvent.CANDIDATE, 0L), events.getOrDefault(AlgorithmEvent.CONSTRAINT, 0L),
                        events.getOrDefault(AlgorithmEvent.CONFLICT, 0L), events.getOrDefault(AlgorithmEvent.PROOF, 0L),
                        events.getOrDefault(AlgorithmEvent.IMPROVEMENT, 0L),
                        use.admittedSearchTicks(), use.admittedCompilationTicks(),
                        use.refusedSearchTicks(), use.refusedCompilationTicks());
            }
            for (var change : trace.changes()) {
                row(changes, ordinal, name, change.revision(), change.algorithm(), change.instance(), change.elapsedNanos(),
                        change.searchWork(), change.compilationWork(), change.amount(), change.status().executable(),
                        change.status().originalInfeasible(), change.status(), change.channelId(), change.improved(),
                        change.newOriginalProof());
            }
        }
    }

    // A winning search can terminate before the pricing task reaches its
    // last projection. Exercise that task in isolation with its own ledger.
    private static boolean pricingExcludes(String target, long amount, Map<String, Long> stock, Set<String> external,
                                           List<GraphRecipe<String>> recipes, long limit, long bytes) {
        var budget = new PlanningBudget(0, limit, bytes, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.forBounds(new GraphCompiler<>(recipes), target, amount, stock,
                Map.of(), external, Set.of(), budget)) {
            if (model == null || !QuantityPotential.applicable(model, target))
                throw new AssertionError("No pricing projection for " + target);
            try (var prices = new QuantityPotential<>(model, target, recipes, budget)) {
                while (!prices.step()) {}
                return !prices.certificate().isEmpty();
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Pricing retained " + budget.reservedBytes());
            budget.closeMemory();
        }
    }

    private static void solve(DataInputStream in, long limit, long millis, long bytes, PlanningScheduler scheduler,
                              int ordinal, boolean metrics, Profile profile, Set<String> disabled,
                              boolean checkPricing) throws Exception {
        String name = string(in), target = string(in);
        long amount = in.readLong();
        var exact = new LinkedHashMap<String, BigInteger>();
        for (int n = in.readInt(); n > 0; n--)
            exact.put(string(in), new BigInteger(string(in)));
        var stock = PlanningInventory.exactSnapshot(exact);
        if (!PlanningInventory.exactAmounts(stock).equals(exact)) throw new AssertionError(name + " changed stock");
        var external = new LinkedHashSet<String>();
        for (int n = in.readInt(); n > 0; n--) external.add(string(in));
        int total = in.readInt();
        var entries = new ArrayList<CapturedCatalog.Entry<String>>(total);
        var primitives = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < total; i++) {
            String id = "r" + i;
            var slots = new ArrayList<GraphRecipe.Slot<String>>();
            var inputs = new ArrayList<Input<String>>();
            amounts(in).forEach((key, n) -> {
                slots.add(new GraphRecipe.Slot<>(key, n, slots.size()));
                inputs.add(new Input<>(1L, List.of(new Candidate<>(new Amount<>(key, n), null, false, false))));
            });
            var outputs = amounts(in);
            var items = new ArrayList<Amount<String>>();
            outputs.forEach((key, n) -> items.add(new Amount<>(key, n)));
            entries.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, items, true, false)));
            primitives.put(id + "#0", new GraphRecipe<>(id + "#0", id, slots, outputs));
        }
        var budget = new PlanningBudget(millis, limit, bytes, () -> false, System::nanoTime);
        if (!disabled.isEmpty()) budget.disableAlgorithms(disabled);
        if (metrics) budget.enableMetrics();
        if (profile != null) budget.enableAlgorithmMetrics();
        String status;
        GraphPlan<String> plan = null;
        PlanningSnapshot<String> snapshot;
        long channel;
        var catalog = new CapturedCatalog<>(entries);
        try (var work = catalog.begin(target, amount, stock, external, Map.of(), false, true, budget)) {
            try {
                if (scheduler == null) {
                    while (!work.step()) {}
                    plan = work.result().plan();
                } else {
                    try {
                        plan = scheduler.submit(work, budget).get().plan();
                    } catch (ExecutionException ex) {
                        if (ex.getCause() instanceof PlanningBudget.Exhausted stopped) throw stopped;
                        throw ex;
                    }
                }
                status = plan == null ? "EMPTY" : plan.status().toString();
            } catch (PlanningBudget.Exhausted ex) {
                status = ex.limit().name();
            }
            snapshot = work.latest();
            channel = work.updates().channelId();
        }
        long elapsed = budget.elapsedNanos();
        if (budget.reservedBytes() != 0) throw new AssertionError(name + " retained " + budget.reservedBytes());
        if (scheduler == null) budget.closeMemory();
        if (profile != null) profile.write(ordinal, name, budget, elapsed, channel);
        if (plan == null && snapshot != null) plan = snapshot.plan();
        boolean proof = snapshot != null && snapshot.status().originalInfeasible();
        String bill = "-";
        String decision = proof ? "UNSAT" : "UNKNOWN";
        if (plan != null) {
            String evidence = GraphFixtureRegression.review(plan, snapshot, "UNKNOWN", target, amount,
                    false, true, stock, external, primitives);
            if (plan.status().executable() && !GraphFixtureRegression.unresolved(evidence)) decision = "SAT";
            if (!plan.missingExact().isEmpty()) bill = new TreeMap<>(plan.missingExact()).toString();
        }
        String pricing = "";
        if (checkPricing) {
            boolean excluded = pricingExcludes(target, amount, stock, external, List.copyOf(primitives.values()), limit, bytes);
            if (excluded && decision.equals("SAT")) throw new AssertionError("Pricing rejected a replayed plan " + name);
            pricing = "\t" + excluded;
        }
        System.out.printf("%s\t%s\t%s\t%d\t%d\t%d\t%d\t%d\t%d\t%s%s%n", name, decision, status,
                budget.searchWork(), budget.compilationWork(), budget.peakBytes(),
                metrics ? budget.nextMetrics().firstVerifiedElapsedNanos() : -1L, elapsed, total, bill, pricing);
    }

    public static void main(String[] args) throws Exception {
        boolean checkPricing = args[0].equals("--check-pricing");
        if (checkPricing) args = Arrays.copyOfRange(args, 1, args.length);
        boolean scale = args[0].equals("--scale-work");
        if (scale) args = Arrays.copyOfRange(args, 1, args.length);
        long millis = 0;
        if (args[0].equals("--time-ms")) {
            millis = Long.parseLong(args[1]);
            args = Arrays.copyOfRange(args, 2, args.length);
        }
        long memory = Long.parseLong(args[1]);
        int workers = Integer.parseInt(args[2]);
        long work = PlanningBudget.parallelWorkLimit(Long.parseLong(args[0]), Math.max(1, workers), scale);
        System.err.printf("workers=%d work=%d time_ms=%d bytes=%d%n", workers, work, millis, memory);
        boolean metrics = args.length < 4 || Boolean.parseBoolean(args[3]);
        Path dir = args.length < 5 || args[4].isEmpty() ? null : Files.createDirectory(Path.of(args[4]));
        var disabled = args.length > 5 ? Set.copyOf(Arrays.asList(args).subList(5, args.length)) : Set.<String>of();
        try (var orders = Profile.table(dir, "orders.tsv");
             var services = Profile.table(dir, "services.tsv");
             var changes = Profile.table(dir, "changes.tsv");
             var management = Profile.table(dir, "management.tsv");
             var input = new DataInputStream(new BufferedInputStream(System.in));
             var scheduler = workers > 0 ? new PlanningScheduler(workers, 16, 4096, 2_000_000L) : null) {
            System.out.println("id\tdecision\tstatus\tsearch\tcompile\tpeak_bytes\tfirst_verified_ns\telapsed_ns\trows\tbill" +
                    (checkPricing ? "\tpricing_excludes" : ""));
            Profile profile = dir == null ? null : new Profile(orders, services, changes, management);
            if (profile != null) profile.headers();
            int n = input.readInt();
            if (n <= 0) throw new IOException("Missing orders");
            for (int i = 0; i < n; i++) solve(input, work, millis, memory, scheduler, i + 1, metrics, profile, disabled, checkPricing);
            if (scheduler != null)
                System.err.printf("active_ns=%d peak_workers=%d visits=%d%n", scheduler.activeNanos(),
                        scheduler.peakActive(), scheduler.slices());
            if (input.read() != -1) throw new IOException("Trailing input");
        }
    }
}
