// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Real numeric frontiers plus controlled scheduler observations, never synthetic proofs. */
public final class CountProgressSchedulingTest {
    public static void main(String[] args) throws Exception {
        eliminationEvidence();
        lpContinuation();
        largeCeilings();
        numericSelection();
        packingSampling();
        System.out.println("Progress scheduling: exact/redundant/fixed/trial elimination, LP continuation/plateau, " +
                "mandatory visits, work ceilings, proof eligibility, cancellation and cleanup passed");
    }

    private static void eliminationEvidence() {
        var independent = new ArrayList<ExactLinearProgram.Constraint>();
        equation(independent, 5, 2, 3, 0, 0);
        equation(independent, 7, 0, 2, 5, 0);
        checkLattice(independent, filled(4, 0), filled(4, 2), true);

        // Two syntactically different weighted rows, but only one rank gain.
        var duplicate = new ArrayList<ExactLinearProgram.Constraint>();
        equation(duplicate, 5, 2, 3, 0, 0);
        equation(duplicate, 10, 4, 6, 0, 0);
        checkLattice(duplicate, filled(4, 0), filled(4, 2), false);

        // Independent in ambient coordinates, dependent in the actual free box.
        var fixed = new ArrayList<ExactLinearProgram.Constraint>();
        equation(fixed, 10, 2, 3, 5, 0);
        equation(fixed, 17, 4, 6, 7, 0);
        var low = filled(4, 0);
        var high = filled(4, 2);
        low[2] = high[2] = BigInteger.ONE;
        low[3] = high[3] = BigInteger.ONE;
        checkLattice(fixed, low, high, false);

        // Exact rank is one. Trial faces may reduce the basis, but are not
        // evidence of a second exact balance and must not earn this preference.
        var trial = new ArrayList<ExactLinearProgram.Constraint>();
        equation(trial, 2, 1, 1, 0, 0);
        equation(trial, 3, 1, 1, 0, 1);
        trial.add(row(-2, -2, 0, -3, 0));
        trial.add(row(-3, 0, -3, -2, 0));
        low = filled(4, 0);
        high = filled(4, 2);
        low[3] = high[3] = BigInteger.ONE;
        checkLattice(trial, low, high, false);
    }

    private static void checkLattice(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                                     boolean expectedEvidence) {
        // Exhaust the tiny original box independently, before running the tool.
        boolean satisfiable = false;
        for (int encoded = 0; encoded < 81; encoded++) {
            var point = new BigInteger[4];
            int value = encoded;
            for (int i = 0; i < 4; i++, value /= 3) point[i] = BigInteger.valueOf(value % 3);
            satisfiable |= valid(rows, low, high, point);
        }
        check(satisfiable, "Bad planted rank fixture");
        var budget = budget(2_000_000);
        boolean observed = false;
        try (var search = new CountAffineLattice(rows, low, high, budget, 1024).retained()) {
            while (true) {
                boolean done = search.step();
                observed |= search.hasCoupledElimination();
                if (!expectedEvidence) check(!observed, "Redundant/fixed/trial rows earned exact-rank preference");
                if (!done) continue;
                if (!search.paused()) break;
                search.resume(17);
            }
            check(observed == expectedEvidence, "Lost real exact elimination");
            if (search.counts() != null) check(valid(rows, low, high, search.counts()), "Invalid lattice witness");
        }
        check(budget.reservedBytes() == 0, "Lattice evidence leaked");
    }

    private static void lpContinuation() throws Exception {
        var rows = weighted();
        var low = filled(32, 0);
        var high = filled(32, 1);
        var budget = budget(20_000_000);
        try (var reduction = new CountReduction(rows, low, high, budget)) {
            while (!reduction.step()) {}
            try (var search = CountLpSearch.create(reduction, 32, budget)) {
                check(search != null, "Missing weighted LP");
                long ceiling = number(search, "progressLimit");
                while (!search.step()) {}
                check(search.retained(), "Fixture needs an undecided retained LP");
                check(search.sliceWork() == number(search, "work") && search.sliceWork() > 0,
                        "Initial LP sample did not report its actual owned effort");
                long completed = search.sliceWork();
                budget.charge(12345);
                check(search.sliceWork() == completed, "Unrelated work changed the LP sample cost");
                var lcg = (CountLcg) get(search, "search");
                check(lcg.cutProgress() > 0, "Fixture did not produce certified cuts");
                check(search.continueOnCuts(), "Certified cuts lost their continuation");
                check(search.sliceWork() == 0, "Resumed LP sample included a previous batch");
                long before = budget.nodes(), ownedBefore = number(search, "work"), chargedBefore = budget.threadWork();
                while (!search.step()) {}
                check(budget.nodes() > before, "LP continuation did no charged work");
                check(number(search, "work") - ownedBefore == budget.threadWork() - chargedBefore,
                        "Separating local allowances changed global work ownership");
                check(search.sliceWork() == budget.threadWork() - chargedBefore,
                        "LP handoff did not report the completed batch including step overshoot");
                if (search.counts() != null) check(valid(rows, low, high, search.counts()), "Invalid LP witness");
                check(search.retained(), "Fixture completed before plateau test");

                // Controlled completed-sample observation: no new cuts across
                // the last four samples. No row, certificate or domain is changed.
                set(search, "lastCuts", lcg.cutProgress());
                set(search, "idleProgressTurns", 3);
                check(!search.continueOnCuts() && search.retained(), "Plateau discarded or monopolized the frontier");
                search.resume(4096);
                while (!search.step()) {}
                check(!search.continueOnCuts(), "Ordinary resume renewed the spent preference");
                check(number(search, "progressLimit") == ceiling, "Parent resume replenished the work ceiling");

                // Isolate the cumulative ceiling independently of cut progress.
                set(search, "progressFinished", false);
                set(search, "lastCuts", 0L);
                long scoutWork = number(search, "proximityWork");
                check(scoutWork > 0 && scoutWork < 200000, "Fixture did not charge one bounded scout");
                // The global owner includes both tools. Only the productive LP
                // portion consumes this separate, nonrenewable ceiling.
                set(search, "work", ceiling + scoutWork - 1);
                check(search.continueOnCuts(), "Scout work consumed the productive LP ceiling twice");
                set(search, "work", ceiling + scoutWork);
                check(!search.continueOnCuts(), "Productive cuts bypassed the fixed ceiling");
            }
        }
        check(budget.reservedBytes() == 0, "LP preference leaked");
    }

    private static void numericSelection() throws Exception {
        var rows = weighted();
        var low = filled(32, 0);
        var high = filled(32, 1);
        var budget = budget(20_000_000);
        try (var reduction = new CountReduction(rows, low, high, budget);
             var models = CountModelViews.create(rows, low, high, budget)) {
            while (!reduction.step()) {}
            check(models != null, "No model views");
            models.compileLight();
            try (var numeric = new CountDiophantine(reduction.rows(), reduction.lower(), reduction.upper(), budget, 2048).retained();
                 var search = new CountViewSearch(models, budget)) {
                do {
                    while (!numeric.step()) {}
                    check(numeric.paused(), "Numeric fixture finished before the retained checkpoint");
                    if (numeric.hasCoupledElimination()) break;
                    numeric.resume(512);
                } while (true);
                check(search.retain(reduction, numeric), "Failed to adopt the actual numeric frontier");
                search.resume(32768);
                var policy = (CountPortfolioPolicy) get(search, "policy");
                var arms = (List<?>) get(search, "searches");
                var numericArm = arms.stream().filter(a -> uncheckedGet(a, "specialist") == numeric).findFirst().orElseThrow();
                check(select(search) != numericArm, "Numeric preference suppressed mandatory first visits");
                for (Object arm : arms) {
                    var scheduling = (CountPortfolioPolicy.Arm) get(arm, "scheduling");
                    if (scheduling.eligible && policy.selections(scheduling) == 0) policy.selected(scheduling);
                }
                check(select(search) == numericArm, "Coupled exact elimination got no bounded continuation");
                long ceiling = number(numericArm, "continuationLimit");
                long checkpoint = number(numericArm, "continuationCheckpoint");
                var other = arms.stream().filter(a -> a != numericArm).findFirst().orElseThrow();
                ((CountPortfolioPolicy.Arm) get(other, "scheduling")).waiting = Integer.MAX_VALUE;
                // Inject accounting observations only, not algorithm state.
                set(numericArm, "work", checkpoint + 262144);
                check(select(search) == other, "Charged-work stagnation did not return to ordinary selection");
                set(numericArm, "progress", number(numericArm, "progress") + 1);
                check(select(search) == numericArm, "Real progress could not end the dry interval");
                set(numericArm, "work", ceiling);
                set(numericArm, "progress", number(numericArm, "progress") + 1);
                check(select(search) == other && number(numericArm, "continuationLimit") == ceiling,
                        "Numeric progress replenished its one-time ceiling");
                search.mode(CountPortfolioPolicy.Mode.PROOF);
                check(select(search) != numericArm, "Candidate-only numeric tool selected as a proof engine");
                budget.cancel();
                boolean cancelled = false;
                try { while (!search.step()) {} } catch (CancellationException expected) { cancelled = true; }
                check(cancelled, "Retained view ignored cancellation");
            }
        }
        check(budget.reservedBytes() == 0, "Numeric preference leaked");
    }

    private static void largeCeilings() throws Exception {
        for (long cap : new long[] { Integer.MAX_VALUE, Long.MAX_VALUE }) {
            var budget = budget(cap);
            try (var reduction = new CountReduction(weighted(), filled(32, 0), filled(32, 1), budget)) {
                while (!reduction.step()) {}
                try (var search = CountLpSearch.create(reduction, 32, budget)) {
                    check(search != null, "Large work cap disabled LP");
                    long ceiling = number(search, "progressLimit");
                    check(ceiling > 0 && ceiling <= cap / 2, "LP ceiling overflowed or grew its reserved share");
                    search.resume(Long.MAX_VALUE);
                    check(number(search, "progressLimit") == ceiling && number(search, "until") > 0,
                            "Large parent resume overflowed/replenished the grant");
                }
            }
            check(budget.reservedBytes() == 0, "Large-cap LP leaked");
        }
    }

    private static List<ExactLinearProgram.Constraint> packingRows(int n, boolean tight) {
        var random = new Random(4917);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int r = 0; r < 11; r++) {
            var terms = new TreeMap<Integer, BigInteger>();
            long bound = 0;
            for (int i = 0; i < n; i++) {
                int a = 1 + random.nextInt(100);
                if (r == 10) {
                    if (tight) {
                        // The last lower bound forces every preceding capacity to be tight.
                        // Both systems still admit the even columns as a witness.
                        a = 0;
                        for (var row : rows) a -= row.terms().get(i).intValueExact();
                    } else a = -a;
                }
                terms.put(i, BigInteger.valueOf(a));
                if (i % 2 == 0) bound += a;
            }
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(bound)));
        }
        return rows;
    }

    // The original loose model can now finish before the packing handoff.
    // Validate the counts without assuming which portfolio member found them.
    private static void packingWitness(long cap, int n) {
        var rows = packingRows(n, false);
        var budget = budget(cap);
        try (var models = CountModelViews.create(rows, filled(n, 0), filled(n, 1), budget);
             var search = new CountViewSearch(models, budget)) {
            check(search.packingContinuationQuantum() == 0 &&
                    search.packingContinuationQuantum(Long.MAX_VALUE) == 0, "Premature scout");
            models.compileLight();
            for (int turns = 0; turns < 128 && search.counts() == null; turns++) {
                search.resume(4096);
                while (!search.step()) {}
                check(!search.infeasible(), "Rejected feasible packing");
            }
            var counts = search.counts();
            check(counts != null && counts.length == n, "Packing witness missing");
            for (var v : counts) check(BigInteger.ZERO.equals(v) || BigInteger.ONE.equals(v), "Non-binary count");
            for (var row : rows) {
                var sum = BigInteger.ZERO;
                for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(counts[term.getKey()]));
                check(sum.compareTo(row.upper()) <= 0, "Packing witness violates capacity");
            }
            search.packingContinuationQuantum();
            check(Arrays.equals(counts, search.counts()), "Observation changed candidate");
        }
        check(budget.reservedBytes() == 0, "Completed packing leaked");
    }

    private static void packingSampling() throws Exception {
        for (long cap : new long[] {40_000_000, Integer.MAX_VALUE, Long.MAX_VALUE}) {
            var budget = budget(cap);
            int n = 100;
            packingWitness(cap, n);
            var rows = packingRows(n, true);
            try (var models = CountModelViews.create(rows, filled(n, 0), filled(n, 1), budget);
                 var search = new CountViewSearch(models, budget)) {
                check(search.packingContinuationQuantum() == 0, "An observation created a packing scout");
                check(search.packingContinuationQuantum(Long.MAX_VALUE) == 0,
                        "Waiting compensation constructed a fresh candidate scout");
                models.compileLight();
                long quantum = 0;
                for (int turns = 0; turns < 128 && quantum == 0; turns++) {
                    search.resume(4096);
                    while (!search.step()) {}
                    check(search.counts() == null && !search.infeasible(), "Fixture closed before the retained observation");
                    quantum = search.packingContinuationQuantum();
                }
                check(quantum > 0 && quantum <= CountPortfolioPolicy.MAX_QUANTUM,
                        "Packing handoff bypassed the policy sample size");
                check(search.allocationCompletionQuantum() == 0,
                        "Packing repair bypassed its interleaved LP service using an allocation preference");
                long bytes = budget.reservedBytes(), work = budget.threadWork();
                check(search.packingContinuationQuantum() == quantum && budget.reservedBytes() == bytes &&
                        budget.threadWork() == work, "Repeated observation recreated a candidate frontier");
                check(search.packingContinuationQuantum(1) == quantum, "Tiny competing turn bypassed normal policy");
                check(search.packingContinuationQuantum(262144) == CountPortfolioPolicy.MAX_QUANTUM &&
                        search.packingContinuationQuantum(Long.MAX_VALUE) == CountPortfolioPolicy.MAX_QUANTUM,
                        "Long competing turns received too little service or exceeded one bounded policy batch");
                check(budget.reservedBytes() == bytes && budget.threadWork() == work,
                        "Measuring waiting work rebuilt a candidate frontier");
                var arms = (List<?>) get(search, "searches");
                var packing = arms.stream().map(a -> uncheckedGet(a, "specialist"))
                        .filter(a -> a instanceof CountPackingCore).map(a -> (CountPackingCore) a).findFirst().orElseThrow();
                long spent = number(packing, "work"), ceiling = number(packing, "maximumWork");
                set(packing, "work", ceiling - 7);
                check(search.packingContinuationQuantum(Long.MAX_VALUE) <= 7, "Handoff replenished the core's local cap");
                set(packing, "work", ceiling);
                check(search.packingContinuationQuantum(Long.MAX_VALUE) == 0, "Exhausted core received a new handoff");
                set(packing, "work", spent);
                packingPhases(search, budget);
                search.mode(CountPortfolioPolicy.Mode.PROOF);
                check(search.packingContinuationQuantum() == 0, "Candidate-only work entered a proof task");
                check(search.packingContinuationQuantum(Long.MAX_VALUE) == 0, "Waiting bypassed proof-mode eligibility");
                search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
                check(search.packingContinuationQuantum() > 0, "Goal change discarded retained packing work");
                // The budget deliberately rejects a single tick conversion
                // larger than long. Exercise a real tail on representable
                // charges; the Long.MAX_VALUE configuration still checks the
                // policy's small, positive grant above.
                if (cap <= Integer.MAX_VALUE) {
                    budget.charge(budget.remainingWork() - 7);
                    check(search.packingContinuationQuantum() <= 7, "Shared-budget tail was replenished");
                    check(search.packingContinuationQuantum(Long.MAX_VALUE) <= 7, "Waiting replenished the shared tail");
                }
            }
            check(budget.reservedBytes() == 0, "Packing continuation ownership leaked");
        }
    }

    private static void packingPhases(CountViewSearch search, PlanningBudget budget) throws Exception {
        var arms = (List<?>) get(search, "searches");
        var packing = arms.stream().filter(a -> uncheckedGet(a, "specialist") instanceof CountPackingCore).findFirst().orElseThrow();
        var core = (CountPackingCore) get(packing, "specialist");
        var policy = (CountPortfolioPolicy) get(search, "policy");
        long fixed = number(core, "maximumWork"), originalWork = number(packing, "work");
        // Scheduler observations only: the mathematical rows, domains and
        // retained engines are not advanced or given manufactured proofs.
        set(core, "phase", CountPackingCore.Phase.CONFLICT_REPAIR);
        var mandatory = arms.stream().filter(a -> a != packing).findFirst().orElseThrow();
        var mandatoryState = (CountPortfolioPolicy.Arm) get(mandatory, "scheduling");
        // Existing first-visit coverage is checked by numericSelection; here
        // finish sampling before examining the bounded repair preference.
        for (Object arm : arms) {
            var state = (CountPortfolioPolicy.Arm) get(arm, "scheduling");
            if (state.eligible && policy.selections(state) == 0) policy.selected(state);
        }
        for (int event = 0; event < 3; event++) {
            var phase = event < 2 ? CountPackingCore.Phase.CONFLICT_REPAIR : CountPackingCore.Phase.DISTANCE_REPAIR;
            set(core, "phase", phase);
            // The middle event restores an existing PB frontier. It must be
            // visible once even though its mathematical phase did not change.
            if (event == 1) set(core, "wideScoutWork", 262144L);
            set(packing, "continuationLimit", number(packing, "work"));
            check(select(search) == packing, "A new retained repair phase received no continuation");
            long ceiling = number(packing, "continuationLimit");
            check(ceiling > number(packing, "work") && ceiling - number(packing, "work") <= core.remainingAllowance(),
                    "Repair observation bypassed the owned cap");
            set(packing, "work", ceiling);
            mandatoryState.waiting = Integer.MAX_VALUE;
            select(search); select(search);
            check(number(packing, "continuationLimit") == ceiling, "Repeated phase observation renewed the grant");
            check(number(core, "maximumWork") == fixed, "Scheduler enlarged the fixed repair cap");
        }
        set(packing, "work", originalWork);
        set(core, "phase", CountPackingCore.Phase.ENUMERATION);
        set(core, "wideScoutWork", 0L);
        long charged = budget.threadWork(), bytes = budget.reservedBytes();
        search.packingContinuationQuantum(); search.packingContinuationQuantum();
        check(charged == budget.threadWork() && bytes == budget.reservedBytes(), "Phase observation rebuilt an analyzer");
    }

    private static List<ExactLinearProgram.Constraint> weighted() {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var random = new Random(17);
        for (int d = 0; d < 2; d++) {
            int[] coefficients = new int[32];
            int rhs = 0;
            for (int i = 0; i < coefficients.length; i++) {
                coefficients[i] = 1 + random.nextInt(1000);
                if (i % 3 == 0) rhs += coefficients[i];
            }
            equation(rows, rhs, coefficients);
        }
        return rows;
    }

    private static ExactLinearProgram.Constraint row(long bound, int... coefficients) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < coefficients.length; i++) if (coefficients[i] != 0) terms.put(i, BigInteger.valueOf(coefficients[i]));
        return new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(bound));
    }
    private static void equation(List<ExactLinearProgram.Constraint> rows, int bound, int... coefficients) {
        rows.add(row(bound, coefficients));
        rows.add(row(-bound, Arrays.stream(coefficients).map(v -> -v).toArray()));
    }
    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high, BigInteger[] point) {
        for (int i = 0; i < point.length; i++) if (point[i].compareTo(low[i]) < 0 || point[i].compareTo(high[i]) > 0) return false;
        for (var row : rows) {
            var sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }
    private static Object select(CountViewSearch search) throws Exception {
        var method = CountViewSearch.class.getDeclaredMethod("select");
        method.setAccessible(true);
        return method.invoke(search);
    }
    private static Field field(Object object, String name) throws Exception { var field = object.getClass().getDeclaredField(name); field.setAccessible(true); return field; }
    private static Object get(Object object, String name) throws Exception { return field(object, name).get(object); }
    private static Object uncheckedGet(Object object, String name) { try { return get(object, name); } catch (Exception failure) { throw new AssertionError(failure); } }
    private static void set(Object object, String name, Object value) throws Exception { field(object, name).set(object, value); }
    private static long number(Object object, String name) throws Exception { return ((Number) get(object, name)).longValue(); }
    private static PlanningBudget budget(long work) { return new PlanningBudget(0, work, 64L << 20, () -> false, System::nanoTime); }
    private static BigInteger[] filled(int n, int value) { var result = new BigInteger[n]; Arrays.fill(result, BigInteger.valueOf(value)); return result; }
    private static void check(boolean valid, String message) { if (!valid) throw new AssertionError(message); }
}
