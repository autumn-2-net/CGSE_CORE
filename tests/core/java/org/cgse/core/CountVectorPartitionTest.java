// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exact multidimensional allocations, scope boundaries and retained child handoffs. */
public final class CountVectorPartitionTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                         BigInteger[] witness) {}
    private record Result(BigInteger[] counts, long work, int pauses, String diagnostics) {}

    public static void main(String[] args) throws Exception {
        int solved = 0;
        for (int seed = 0; seed < 12; seed++) {
            var model = model(seed, seed % 3 == 0);
            check(valid(model, model.witness), "Constructive oracle");
            var whole = solve(model, 262144, null);
            var sliced = solve(model, seed == 0 ? 1 : 113, null);
            check(Arrays.equals(whole.counts, sliced.counts), "Handoffs changed the candidate");
            check(sliced.pauses > 0, "Retained path not reached");
            if (whole.counts != null) solved++;
            var changed = permute(model, 71877 + seed);
            solve(changed, 97, null);
        }
        check(solved >= 8, "Small vector allocations lost: " + solved);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var model = model(1, false);
            check(Arrays.equals(solve(model, 127, null).counts, solve(model, 127, pool).counts), "Worker handoff changed the candidate");
        } finally { pool.shutdownNow(); }
        compiledAdmission();
        repeatedSuppliers();
        sparseAdmission();
        residualMatching();
        reusedCandidates();
        firstBinEnumeration();
        boundedMatchingRecovery();
        deferredCandidates();
        pricedDeferredCandidate();
        capacityProjection();
        boundaries();
        System.out.println("Vector partition: 12 whole/sliced pairs, 12 permutations, worker handoff and scope/limit controls; solved=" + solved);
    }

    private static Model withAlias(Model source) {
        int alias = source.low.length;
        var low = Arrays.copyOf(source.low, alias + 1);
        var high = Arrays.copyOf(source.high, alias + 1);
        var witness = Arrays.copyOf(source.witness, alias + 1);
        low[alias] = witness[alias] = BigInteger.valueOf(7);
        high[alias] = low[alias].add(high[0].subtract(low[0]));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (var row : source.rows) {
            var terms = new TreeMap<>(row.terms());
            if (terms.containsKey(0)) terms.put(alias, terms.get(0));
            rows.add(new ExactLinearProgram.Constraint(terms, activity(terms, witness)));
        }
        return new Model(rows, low, high, witness);
    }

    private static void repeatedSuppliers() throws Exception {
        var model = withAlias(model(2, true));
        int alias = model.low.length - 1;
        var rows = model.rows;
        var witness = model.witness;
        check(valid(model, witness), "Shifted duplicate oracle");
        check(solve(model, 1, null).counts != null, "Duplicate supplier blocked an allocation");
        check(solve(permute(model, 8403), 113, null).counts != null, "Alias depended on column order");
        // Equal membership alone cannot merge two different suppliers.
        var port = rows.stream().filter(r -> r.terms().getOrDefault(alias, BigInteger.ZERO).signum() < 0)
                .findFirst().orElseThrow();
        var terms = new TreeMap<>(port.terms());
        terms.put(alias, terms.get(alias).subtract(BigInteger.ONE));
        rows.set(rows.indexOf(port), new ExactLinearProgram.Constraint(terms, activity(terms, witness)));
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
        try (var search = CountVectorPartition.create(rows, model.low, model.high, budget, 4096)) {
            check(search == null, "Different contributions were combined");
        }
        check(budget.reservedBytes() == 0, "Rejected alias retained memory");
    }

    private static void sparseAdmission() throws Exception {
        // The owner can pay for every bin, even though a standalone affine
        // trial would decline its own small fraction of this same request.
        var compact = model(3, false, 6, 3, 2, 23);
        var sliced = solve(compact, 17, null, 24576);
        check(sliced.counts != null && sliced.pauses > 0, "Lost retained residual under parent budget");
        check(Arrays.equals(sliced.counts, solve(compact, 4096, null, 24576).counts),
                "Owner handoffs changed a low-budget allocation");

        // A second supplier for the same bin has the same normalized
        // coefficient. Only a scalar table is needed after translation.
        var single = withAlias(model(5, false, 6, 3, 1, 13));
        var budget = new PlanningBudget(0, 128000, 16L << 20, () -> false, System::nanoTime);
        for (int pass = 0; pass < 2; pass++) {
            if (pass != 0) {
                // Force a contradiction through singleton side conditions,
                // which the tentative allocation deliberately ignores.
                single.rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), single.low[0]));
                single.rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate()),
                        single.low[0].add(BigInteger.ONE).negate()));
            }
            var input = CountAllocationLayout.inspect(single.rows, single.low, single.high, budget, 113, true);
            try (var owner = CountAllocationLayout.offer(input, budget, 113, true, true).search()) {
                check(owner instanceof CountGroupedPartition, "A scalar alias declined both decompositions");
                while (true) {
                    if (!owner.step()) continue;
                    if (!owner.paused()) break;
                    owner.resume(113);
                }
                if (pass == 0) check(owner.counts() != null && valid(single, owner.counts()), "Bad scalar alias");
                else check(owner.counts() == null, "Alias projection bypassed the original row check");
            }
            check(budget.reservedBytes() == 0, "Retained shared layout");
        }
    }

    private static void compiledAdmission() {
        for (int seed = 0; seed < 12; seed++) {
            var original = model(seed, seed % 3 == 0);
            for (int scope = 0; scope < 3; scope++) {
                int extra = original.low.length;
                var low = Arrays.copyOf(original.low, extra + 1);
                var high = Arrays.copyOf(original.high, extra + 1);
                var witness = Arrays.copyOf(original.witness, extra + 1);
                low[extra] = witness[extra] = BigInteger.valueOf(3);
                high[extra] = BigInteger.valueOf(scope == 0 ? 3 : 4);
                var rows = new ArrayList<ExactLinearProgram.Constraint>();
                for (var row : original.rows) {
                    var terms = new TreeMap<>(row.terms());
                    // The raw row mixes signs, but a fixed coordinate belongs
                    // in its RHS and cannot disqualify the allocation kernel.
                    var a = BigInteger.valueOf(-7L * terms.firstEntry().getValue().signum());
                    terms.put(extra, a);
                    rows.add(new ExactLinearProgram.Constraint(terms, row.upper().add(a.multiply(low[extra]))));
                }
                if (scope == 2) rows.add(new ExactLinearProgram.Constraint(Map.of(extra, BigInteger.ONE), low[extra]));
                var changed = permute(new Model(rows, low, high, witness), 9103 + seed);
                var budget = new PlanningBudget(0, 16_000_000, 64L << 20, () -> false, System::nanoTime);
                try (var views = CountModelViews.create(changed.rows, changed.low, changed.high, budget);
                     var search = new CountViewSearch(views, budget)) {
                    var view = views.available().get(0);
                    if (scope == 2) {
                        // The compiler's old-domain shape is deliberately stale.
                        // Feed independently valid singleton consequences before
                        // the portfolio's first admission, as another engine can.
                        var fixed = changed.high.clone();
                        int id = changed.rows.stream().filter(row -> row.terms().size() == 1)
                                .findFirst().orElseThrow().terms().keySet().iterator().next();
                        fixed[id] = changed.low[id];
                        views.publishBounds(view, changed.low, fixed);
                    }
                    search.resume(16384);
                    check(search.hasGroupedPartition() == (scope != 1), "Allocation admission ignored fixed/shared domains");
                    if (scope != 1) check(budget.diagnostics().contains("count_vector_partition"), "Vector arm was replaced or omitted");
                    while (true) {
                        if (!search.step()) continue;
                        if (search.counts() != null || !search.retained()) break;
                        search.resume(16384);
                    }
                    check(search.counts() != null && valid(changed, search.counts()), "Original-domain witness lost");
                    check(!search.infeasible(), "Admission refusal became an impossibility proof");
                }
                check(budget.reservedBytes() == 0, "Compiled admission retained workspace");
            }
        }
        System.out.println("Compiled vector admission: 36 shuffled fixed, mixed-sign and shared-domain requests passed");
    }

    private static Model model(int seed, boolean shifted) {
        int groups = 6 + seed % 4, bins = 2 + seed % 2, dimensions = 2 + seed % 2;
        return model(seed, shifted, groups, bins, dimensions, 31);
    }

    private static Model model(int seed, boolean shifted, int groups, int bins, int dimensions, int weights) {
        var random = new Random(920137L + seed);
        int n = groups * bins;
        var low = new BigInteger[n]; var high = new BigInteger[n]; var witness = new BigInteger[n];
        var capacity = new int[groups]; var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int g = 0; g < groups; g++) {
            capacity[g] = 1 + random.nextInt(3); int left = capacity[g];
            var terms = new TreeMap<Integer, BigInteger>();
            for (int b = 0; b < bins; b++) {
                int id = g * bins + b;
                low[id] = BigInteger.valueOf((g + b) % 5 - 2);
                if (shifted) low[id] = low[id].add(BigInteger.ONE.shiftLeft(70).multiply(BigInteger.valueOf((id & 1) == 0 ? 1 : -1)));
                high[id] = low[id].add(BigInteger.valueOf(capacity[g]));
                int amount = b == bins - 1 ? left : random.nextInt(left + 1); left -= amount;
                witness[id] = low[id].add(BigInteger.valueOf(amount));
                terms.put(id, BigInteger.ONE);
            }
            rows.add(new ExactLinearProgram.Constraint(terms, activity(terms, witness)));
        }
        // Two or three independent weight vectors shared by all destinations.
        for (int d = 0; d < dimensions; d++) {
            int[] weight = new int[groups]; for (int g = 0; g < groups; g++) weight[g] = 1 + random.nextInt(weights);
            for (int b = 0; b < bins; b++) {
                var terms = new TreeMap<Integer, BigInteger>();
                for (int g = 0; g < groups; g++) terms.put(g * bins + b, BigInteger.valueOf(-weight[g]));
                rows.add(new ExactLinearProgram.Constraint(terms, activity(terms, witness)));
            }
        }
        return new Model(rows, low, high, witness);
    }

    private static void residualMatching() throws Exception {
        for (int seed : new int[] { 0, 1, 6, 32 }) {
            var model = model(seed, seed == 6, 18 + seed % 7, 3, 2, 997);
            check(valid(model, model.witness), "Residual constructive oracle");
            var whole = solve(model, 262144, null);
            var sliced = solve(model, seed == 0 ? 1 : 113, null);
            check(whole.counts != null && sliced.counts != null, "Residual decomposition lost a known witness: " + seed);
            check(whole.diagnostics.contains("count_match_admission"), "Residual domain not reconsidered");
            check(whole.diagnostics.contains("proven_infeasible=true"), "Partial-allocation conflict not exercised");
            // Several chosen first bins have no completion, even though the
            // original model is feasible. Their exact exhaustion must retry the
            // decomposition without publishing a global negative conclusion.
        }
        var model = model(1, false, 19, 3, 2, 997);
        var pool = Executors.newSingleThreadExecutor();
        try {
            check(Arrays.equals(solve(model, 127, null).counts, solve(model, 127, pool).counts),
                    "Residual table was lost across workers");
        } finally { pool.shutdownNow(); }
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 16_000_000, 64L << 20, cancel::get, System::nanoTime);
        try (var search = CountVectorPartition.create(model.rows, model.low, model.high, budget, 4096)) {
            check(search != null, "Residual cancellation admission");
            while (!budget.diagnostics().contains("count_match_admission")) {
                if (!search.step()) continue;
                check(search.paused(), "Residual table not reached before cancellation"); search.resume(4096);
            }
            check(budget.reservedBytes() > 0, "Missing owned residual frontier");
            cancel.set(true);
            boolean stopped = false;
            try { search.step(); } catch (CancellationException expected) { stopped = true; }
            check(stopped, "Residual matcher ignored cancellation");
        }
        check(budget.reservedBytes() == 0, "Residual matcher or retained lattice leaked");
        System.out.println("Residual matching: 4 conflicted decompositions, sliced/shifted domains, worker handoff and cancellation");
    }

    private static Model permute(Model model, int seed) {
        var random = new Random(seed); var ids = new ArrayList<Integer>();
        for (int i = 0; i < model.low.length; i++) ids.add(i); Collections.shuffle(ids, random);
        var low = model.low.clone(); var high = model.high.clone(); var witness = model.witness.clone();
        int[] map = new int[low.length];
        for (int i = 0; i < map.length; i++) { map[ids.get(i)] = i; low[i] = model.low[ids.get(i)]; high[i] = model.high[ids.get(i)]; witness[i] = model.witness[ids.get(i)]; }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (var row : model.rows) {
            var terms = new LinkedHashMap<Integer, BigInteger>(); var entries = new ArrayList<>(row.terms().entrySet());
            Collections.shuffle(entries, random); for (var term : entries) terms.put(map[term.getKey()], term.getValue());
            rows.add(new ExactLinearProgram.Constraint(terms, row.upper()));
        }
        Collections.shuffle(rows, random); return new Model(rows, low, high, witness);
    }

    private static void reusedCandidates() throws Exception {
        var model = model(29, false, 19, 3, 2, 997);
        check(valid(model, model.witness), "Reused-candidate constructive oracle");
        var whole = solve(model, 262144, null);
        var sliced = solve(model, 1, null);
        check(whole.counts != null && Arrays.equals(whole.counts, sliced.counts), "Partial allocation rejection lost a reusable basis");
        check(whole.diagnostics.contains("count_affine_alternative"), "Alternate candidate path not exercised");
        check(whole.work < 100000, "Rejected first allocation restarted elimination");
        // A formerly cheap decomposition must not spend the whole 131K trial
        // quota that the unpriced prototype used before its ordinary retry.
        for (int seed : new int[] {0, 25}) {
            var cheap = solve(model(seed, false, 18 + seed % 7, 3, 2, 997), 127, null);
            check(cheap.counts != null && cheap.work < (seed == 0 ? 175000 : 150000), "Alternative scout displaced a cheap decomposition");
        }
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 16_000_000, 64L << 20, cancel::get, System::nanoTime);
        try (var search = CountVectorPartition.create(model.rows, model.low, model.high, budget, 4096)) {
            check(search != null, "Alternative cancellation admission");
            while (!budget.diagnostics().contains("count_affine_alternative")) {
                if (!search.step()) continue;
                check(search.paused(), "Reuse not reached before cancellation"); search.resume(4096);
            }
            cancel.set(true);
            boolean stopped = false;
            try { search.step(); } catch (CancellationException expected) { stopped = true; }
            check(stopped, "Rejected allocation ignored cancellation");
        }
        check(budget.reservedBytes() == 0, "Rejected allocation retained child memory");
        System.out.println("Reusable vector candidate: original-row witness, one-unit continuation, cheap controls and cancellation passed");
    }

    private static Result solve(Model model, long quantum, ExecutorService worker) throws Exception {
        return solve(model, quantum, worker, 16_000_000);
    }

    private static Result solve(Model model, long quantum, ExecutorService worker, long cap) throws Exception {
        var budget = new PlanningBudget(0, cap, 64L << 20, () -> false, System::nanoTime);
        int pauses = 0; BigInteger[] counts;
        try (var search = CountVectorPartition.create(model.rows, model.low, model.high, budget, quantum)) {
            check(search != null, "Expected vector structure");
            for (int visits = 0; ; visits++) {
                check(visits < 1_000_000, "Continuation did not advance");
                boolean done = worker == null ? search.step() : worker.submit(search::step).get(30, TimeUnit.SECONDS);
                if (!done) continue;
                if (!search.paused()) break;
                pauses++; search.resume(quantum);
            }
            counts = search.counts(); if (counts != null) check(valid(model, counts), "Invalid original-domain witness");
            check(search.matches(model.rows, model.low, model.high), "Own scope mismatch");
            var changed = model.high.clone(); changed[0] = changed[0].add(BigInteger.ONE);
            check(!search.matches(model.rows, model.low, changed), "Foreign domains reused");
        }
        check(budget.reservedBytes() == 0, "Leaked vector/affine memory");
        return new Result(counts, budget.nodes(), pauses, budget.diagnostics());
    }

    private static void firstBinEnumeration() throws Exception {
        for (int seed : new int[] {2, 5, 12, 17, 24, 36, 42, 43, 44}) {
            var model = model(seed, false, 18 + seed % 7, 3, 2, 997);
            check(valid(model, model.witness), "First-bin constructive oracle");
            var whole = solve(model, 262144, null);
            var sliced = solve(model, seed == 2 ? 1 : 113, null);
            check(whole.counts != null && Arrays.equals(whole.counts, sliced.counts), "First-bin witness lost: " + seed);
            check(whole.work < 1_500_000, "First-bin search lost bounded improvement: " + seed);
            check(whole.diagnostics.contains("count_affine_enum"), "First-bin scout not exercised");
            mainAllocation(model);
            var shifted = model(seed, true, 18 + seed % 7, 3, 2, 997);
            check(solve(shifted, 127, null).counts != null, "Large signed offsets changed the allocation");
            mainAllocation(shifted);
            var changed = permute(model, 71877 + seed);
            var reordered = solve(changed, 127, null);
            check(reordered.counts != null, "First-bin ordering lost witness: " + seed);
            mainAllocation(changed);
        }
        var model = model(2, false, 20, 3, 2, 997);
        var worker = Executors.newSingleThreadExecutor();
        try {
            check(Arrays.equals(solve(model, 127, null).counts, solve(model, 127, worker).counts), "First-bin worker handoff changed witness");
        } finally { worker.shutdownNow(); }
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 16_000_000, 64L << 20, cancel::get, System::nanoTime);
        try (var search = CountVectorPartition.create(model.rows, model.low, model.high, budget, 4096)) {
            check(search != null, "First-bin cancellation admission");
            while (!budget.diagnostics().contains("count_affine_enum")) {
                if (!search.step()) continue;
                check(search.paused(), "First-bin scout not reached"); search.resume(4096);
            }
            cancel.set(true); boolean stopped = false;
            try { search.step(); } catch (CancellationException expected) { stopped = true; }
            check(stopped, "First-bin scout ignored cancellation");
        }
        check(budget.reservedBytes() == 0, "First-bin cancellation leaked memory");
        System.out.println("First-bin enumeration: 27 original/shifted/permuted witnesses through direct and main-count searches, tiny grants, worker handoff and cancellation controls passed");
    }

    private static void boundedMatchingRecovery() throws Exception {
        var rejected = permute(model(5, false, 23, 3, 2, 997), 71882);
        var whole = solve(rejected, 262144, null);
        var sliced = solve(rejected, 1, null);
        check(whole.counts != null && Arrays.equals(whole.counts, sliced.counts), "Bounded matcher lost its retained handoff");
        check(whole.work < 2_000_000 && whole.diagnostics.contains("count_vector_matching"), "Bounded matcher recovery route regressed");
        check(whole.diagnostics.contains("proven_infeasible=true"), "Rejected residual was not checked exactly");
        // A second formerly unresolved allocation exercises a positive exact
        // match. Neither an estimate nor failed numeric search is a proof.
        var other = model(27, false, 24, 3, 2, 997);
        var result = solve(other, 113, null);
        check(result.counts != null && result.work < 2_000_000, "Positive bounded match lost");
        mainAllocation(other);
        var worker = Executors.newSingleThreadExecutor();
        try {
            check(Arrays.equals(solve(rejected, 127, null).counts, solve(rejected, 127, worker).counts), "Matching handoff lost a frontier");
        } finally { worker.shutdownNow(); }
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 16_000_000, 64L << 20, cancel::get, System::nanoTime);
        try (var search = CountVectorPartition.create(rejected.rows, rejected.low, rejected.high, budget, 4096)) {
            check(search != null, "Bounded matching cancellation admission");
            while (!budget.diagnostics().contains("count_vector_matching")) {
                if (!search.step()) continue;
                check(search.paused(), "Bounded matching not reached"); search.resume(4096);
            }
            cancel.set(true); boolean stopped = false;
            try { search.step(); } catch (CancellationException expected) { stopped = true; }
            check(stopped, "Bounded matching ignored cancellation");
        }
        check(budget.reservedBytes() == 0, "Bounded matching or ordinary frontier leaked");
        System.out.println("Bounded exact matcher: rejected residual, positive repair, one-unit grants, worker handoff and cancellation passed");
    }

    private static void mainAllocation(Model model) {
        mainAllocation(model, 3_000_000);
    }

    private static void mainAllocation(Model model, long maximumObservedWork) {
        var budget = new PlanningBudget(0, 40_000_000, 256L << 20, () -> false, System::nanoTime);
        try {
            // This entry embeds the exact model in recipes, runs the actual
            // integer-count portfolio and independently checks primitive
            // execution prefixes before restoring the original coordinates.
            var result = CountModelReplay.solve("main-counts", model.rows, model.low, model.high, budget, 40_000_000);
            check(result.counts() != null && !result.infeasible() && valid(model, result.counts()), "Main count portfolio missed first-bin witness");
            check(budget.nodes() < maximumObservedWork, "Main count work regressed: " + budget.nodes());
        } finally { check(budget.reservedBytes() == 0, "Main first-bin search leaked workspace"); }
    }

    private static void pricedDeferredCandidate() throws Exception {
        var model = model(31, false, 21, 3, 2, 997);
        check(valid(model, model.witness), "Invalid deferred-pricing fixture");
        // The final residual table has a large unpruned price but a short target-pruned path.
        check(solve(model, 262144, null, 9_600_000).counts != null, "Deferred match priced out");
    }

    private static void deferredCandidates() throws Exception {
        int solved = 0;
        for (int seed = 0; seed < 48; seed++) {
            var input = model(seed, false, 18 + seed % 7, 3, 2, 997);
            check(valid(input, input.witness), "Hard allocation constructive oracle");
            var result = solve(input, 262144, null);
            if (result.counts != null) solved++;
            // Keep the old saturation and rejection controls even if the wider run succeeds.
            if (seed != 31) check(result.counts != null, "Historical allocation lost: " + seed);
            else {
                check(result.work < 2_400_000, "Deferred quota renewed across branches");
                if (result.counts == null) check(result.diagnostics.contains("exact_conflict_reused"),
                        "Repeated exact residual rejection was not reused");
            }
        }
        var input = model(39, false, 22, 3, 2, 997);
        var whole = solve(input, 262144, null);
        var sliced = solve(input, 1, null);
        check(whole.counts != null && Arrays.equals(whole.counts, sliced.counts),
                "Deferred basis or allowance changed across one-unit handoffs");
        check(whole.diagnostics.contains("count_vector_deferred"), "Deferred repair not exercised");
        // Tiny visits include the same already-charged parent checks as the
        // ordinary search; their administrative work need not be identical.
        check(whole.work < 2_000_000 && sliced.work < 2_000_000, "Deferred repair rebuilt earlier decompositions");
        var shifted = model(39, true, 22, 3, 2, 997);
        var reordered = permute(input, 71916);
        for (var variant : List.of(input, shifted, reordered)) {
            check(solve(variant, 113, null).counts != null, "Deferred scope lost translated/reordered witness");
            mainAllocation(variant, 10_000_000);
        }
        var worker = Executors.newSingleThreadExecutor();
        try {
            check(Arrays.equals(whole.counts, solve(input, 127, worker).counts), "Deferred basis lost across workers");
        } finally { worker.shutdownNow(); }
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 16_000_000, 64L << 20, cancel::get, System::nanoTime);
        try (var search = CountVectorPartition.create(input.rows, input.low, input.high, budget, 4096)) {
            check(search != null, "Deferred cancellation admission");
            while (!budget.diagnostics().contains("count_vector_deferred")) {
                if (!search.step()) continue;
                check(search.paused(), "Deferred repair not reached"); search.resume(4096);
            }
            cancel.set(true); boolean stopped = false;
            try { search.step(); } catch (CancellationException expected) { stopped = true; }
            check(stopped, "Deferred basis ignored cancellation");
        }
        check(budget.reservedBytes() == 0, "Deferred basis or conflict table leaked");
        var guarded = new PlanningBudget(0, 16_000_000, 64L << 20, () -> false, System::nanoTime);
        long held = 48L << 20;
        check(guarded.tryReserve(held), "Memory guard");
        try (var search = CountVectorPartition.create(input.rows, input.low, input.high, guarded, 4096)) {
            check(search != null, "Ordinary allocation lost under memory pressure");
            while (true) {
                if (!search.step()) continue;
                if (!search.paused()) break;
                search.resume(4096);
            }
            if (search.counts() != null) check(valid(input, search.counts()), "Memory guard invented a witness");
            check(!guarded.diagnostics().contains("count_vector_deferred"), "Deferred bases ignored memory headroom");
        } finally {
            check(guarded.reservedBytes() == held, "Memory refusal retained a basis"); guarded.release(held);
        }
        System.out.println("Deferred allocations: " + solved + "/48 planted witnesses; original/shifted/permuted main-count replay, tiny grants, worker handoff, cancellation and memory headroom passed");
    }

    private static void capacityProjection() {
        var model = model(2, false);
        int n = CountVectorPartition.MAX_ACTIVE_COLUMNS + 1;
        var low = Arrays.copyOf(model.low, n);
        var high = Arrays.copyOf(model.high, n);
        var witness = Arrays.copyOf(model.witness, n);
        var terms = new TreeMap<Integer, BigInteger>();
        for (int i = model.low.length; i < n; i++) {
            low[i] = high[i] = witness[i] = BigInteger.valueOf(i % 7 - 3);
            terms.put(i, BigInteger.valueOf(i % 5 + 1));
        }
        // Leave one coordinate live until another engine publishes its
        // singleton consequence. The initial mixed row cannot be grouped.
        int late = n - 1;
        high[late] = low[late].add(BigInteger.ONE);
        var rows = new ArrayList<>(model.rows);
        terms.put(0, BigInteger.ONE.negate());
        rows.add(new ExactLinearProgram.Constraint(terms, activity(terms, witness)));
        rows.add(new ExactLinearProgram.Constraint(Map.of(late, BigInteger.ONE), low[late]));
        var original = new Model(rows, low, high, witness);
        var budget = new PlanningBudget(0, 500_000, 64L << 20, () -> false, System::nanoTime);
        try (var views = CountModelViews.create(rows, low, high, budget);
             var search = new CountViewSearch(views, budget)) {
            search.resume(1);
            check(!search.hasGroupedPartition(), "Ignored a live mixed-sign column");
            while (!search.step()) {}
            var fixed = high.clone(); fixed[late] = low[late];
            views.publishBounds(views.available().get(0), low, fixed);
            search.resume(16384);
            check(search.hasGroupedPartition() && budget.diagnostics().contains("count_vector_partition"),
                    "Fixed padding suppressed a newly eligible vector allocation");
            do {
                while (!search.step()) {}
                if (search.counts() != null || !search.retained()) break;
                search.resume(16384);
            } while (true);
            check(!search.infeasible() && search.counts() != null && valid(original, search.counts()),
                    "Shared-domain witness violated the original problem");
        }
        check(budget.reservedBytes() == 0, "Leaked projected vector workspace");
    }

    private static void boundaries() throws Exception {
        var model = model(2, false); var rows = new ArrayList<>(model.rows);
        // Singleton side conditions are checked in the original coordinates,
        // even though decomposition ignores them. These two cannot both hold.
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), model.low[0]));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate()), model.low[0].add(BigInteger.ONE).negate()));
        check(solve(new Model(rows, model.low, model.high, model.witness), 4096, null).counts == null, "Failed face became a witness");
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 16_000_000, 64L << 20, cancel::get, System::nanoTime);
        long held = budget.availableBytes(); check(budget.tryReserve(held), "Reserve test guard");
        check(CountVectorPartition.create(model.rows, model.low, model.high, budget, 4096) == null, "Memory refusal ignored");
        budget.release(held);
        var high = model.high.clone(); high[0] = null;
        high[1] = high[1].add(BigInteger.ONE.shiftLeft(77));
        // In shifted coordinates a*sum(x) <= a*capacity + a-1 still
        // implies the original finite member widths, even after rounding.
        var scaled = new ArrayList<>(model.rows);
        var row = scaled.get(0);
        var terms = new TreeMap<Integer, BigInteger>();
        row.terms().forEach((id, a) -> terms.put(id, a.multiply(BigInteger.TEN)));
        scaled.set(0, new ExactLinearProgram.Constraint(terms, row.upper().multiply(BigInteger.TEN).add(BigInteger.valueOf(9))));
        try (var search = CountVectorPartition.create(scaled, model.low, high, budget, 97)) {
            check(search != null, "Missed a provable capacity row");
            check(search.matches(scaled, model.low, high) && !search.matches(scaled, model.low, model.high),
                    "Declared and effective widths confused");
            while (true) {
                if (!search.step()) continue;
                if (!search.paused()) break;
                search.resume(97);
            }
            check(search.counts() != null && valid(model, search.counts()), "Implied-bound witness violated original rows");
        }
        check(high[0] == null, "Input domain mutated");
        var unbounded = scaled.subList(1, scaled.size());
        check(CountVectorPartition.create(unbounded, model.low, high, budget, 4096) == null, "Invented finite endpoint");
        high[1] = model.high[1].subtract(BigInteger.ONE);
        check(CountVectorPartition.create(scaled, model.low, high, budget, 4096) == null, "Overrode a tighter endpoint");
        try (var search = CountVectorPartition.create(model.rows, model.low, model.high, budget, 4096)) {
            check(search != null, "Cancellation admission"); search.step(); cancel.set(true);
            boolean stopped = false;
            try { search.step(); } catch (CancellationException expected) { stopped = true; }
            check(stopped, "Cancellation ignored");
        }
        check(budget.reservedBytes() == 0, "Cancellation/refusal memory leak");
        var lowBudget = new PlanningBudget(0, 8192, 64L << 20, () -> false, System::nanoTime);
        check(CountVectorPartition.create(model.rows, model.low, model.high, lowBudget, 4096) == null, "Small request displaced");
        var enough = new PlanningBudget(0, 262144, 64L << 20, () -> false, System::nanoTime);
        try (var search = CountVectorPartition.create(model.rows, model.low, model.high, enough, 4096)) {
            check(search != null, "Charged the admission scan twice at the resource boundary");
        }
        check(enough.reservedBytes() == 0, "Admission boundary leaked workspace");
    }
    private static boolean valid(Model model, BigInteger[] p) {
        for (int i = 0; i < p.length; i++) if (p[i].compareTo(model.low[i]) < 0 || p[i].compareTo(model.high[i]) > 0) return false;
        for (var row : model.rows) if (activity(row.terms(), p).compareTo(row.upper()) > 0) return false;
        return true;
    }
    private static BigInteger activity(Map<Integer, BigInteger> terms, BigInteger[] p) {
        var sum = BigInteger.ZERO; for (var term : terms.entrySet()) sum = sum.add(term.getValue().multiply(p[term.getKey()])); return sum;
    }
    private static void check(boolean condition, String detail) { if (!condition) throw new AssertionError(detail); }
}
