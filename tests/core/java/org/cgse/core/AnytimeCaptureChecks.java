// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static org.cgse.core.CapturedRecipe.*;

final class AnytimeCaptureChecks {
    private AnytimeCaptureChecks() {}
    static final long MIB = 1L << 20;
    static final int GUARD = 100_000;

    static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    static PlanningBudget budget(long search) {
        return budget(search, 4_000_000);
    }

    static PlanningBudget budget(long search, long compilation) {
        return new PlanningBudget(0, search, compilation, 8192, 64 * MIB,
                () -> false, System::nanoTime);
    }

    static Input<String> slot(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(key -> new Candidate<>(
                new Amount<>(key, 1), null, false)).toList(), InputMode.INDIVISIBLE);
    }

    @SafeVarargs
    static CapturedCatalog.Entry<String> row(String id, String output, Input<String>... ports) {
        return new CapturedCatalog.Entry<>(id, "binding-" + id,
                new CapturedRecipe<>(List.of(ports), List.of(new Amount<>(output, 1)), false, false));
    }

    static List<CapturedCatalog.Entry<String>> chain(boolean reverse) {
        return List.of(row("make", "P", slot("raw"), reverse ? slot("spare", "bad") : slot("bad", "spare")),
                row("finish", "G", slot("P")));
    }

    private static Input<String> substitution(String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k, 1), null, false)).toList());
    }
    private static CapturedCatalog.Entry<String> entry(String id, List<Input<String>> inputs, String output) {
        return new CapturedCatalog.Entry<>(id, id,
                new CapturedRecipe<>(inputs, List.of(new Amount<>(output, 2)), false, false));
    }
    // P makes two T while consuming one circulating T. The direct case
    // can publish a funded result immediately, before Q offers a bill.
    static List<CapturedCatalog.Entry<String>> turnover(boolean tail) {
        var d = new Input<>(1, List.of(new Candidate<>(new Amount<>("D", 1), null, true, false)));
        var rows = new ArrayList<CapturedCatalog.Entry<String>>();
        rows.add(entry("P", List.of(substitution("A", "B"), d, substitution("T")), "T"));
        rows.add(entry("Q", List.of(substitution("Z", "Y")), "T"));
        if (tail) rows.add(entry("R", List.of(substitution("T")), "out"));
        return rows;
    }

    // Leave the two-unit request, the catalyst and the alternative bill
    // unchanged. Recovering A via the feeder lets Q post its verified
    // conditional receipt before the stock path completes.
    static List<CapturedCatalog.Entry<String>> linkedTurnover() {
        var rows = new ArrayList<>(turnover(false));
        rows.add(row("feed", "A", slot("raw")));
        return rows;
    }

    static Map<String, Long> linkedStock() {
        return Map.of("raw", 1L, "D", 1L, "T", 2L);
    }

    static void replay(GraphPlan<String> p, Map<String, Long> stock) {
        replay(p, stock, "G");
    }

    static void replay(GraphPlan<String> p, Map<String, Long> stock, String target) {
        replay(p, stock, target, 1);
    }

    static void replay(GraphPlan<String> p, Map<String, Long> stock, String target, long amount) {
        require(p != null && p.target().equals(target) && p.amount() == amount, "wrong order");
        require(p.status().executable() || p.status().conditionalPreview() ||
                (!p.missingExact().isEmpty() && (p.status().plan() == PlanningStatus.Plan.REFILL ||
                p.status().plan() == PlanningStatus.Plan.SEED_REFILL)), "not a usable word " + p.status());
        require(p.status().executable() == p.missingExact().isEmpty(), "unfunded execution");
        var funded = p.status().executable() ? p : p.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        var opening = PlanVerifier.initialExact(p.steps(), p.recipes(), p.target(), p.amount(), p.seeds());
        require(opening.equals(p.initialExact()), "unexpected funding " + p.initialExact() + " / " + opening);
        var gaps = new LinkedHashMap<String, BigInteger>();
        opening.forEach((k, n) -> {
            var debt = n.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
            if (debt.signum() > 0) gaps.put(k, debt);
        });
        require(gaps.equals(p.missingExact()), "loan escaped " + p.missingExact() + " / " + gaps);
        require(SequenceSummary.of(p.steps(), p.recipes()).delta(target).compareTo(BigInteger.ONE) >= 0,
                "opening target stock counted as manufacture");
    }

    static void chainPlan(GraphPlan<String> p, Map<String, Long> stock, boolean reverse) {
        replay(p, stock);
        String id = reverse ? "make#0" : "make#1";
        require(p.patternTimes().equals(Map.of(id, 1L, "finish#0", 1L)), "wrong bindings " + p.patternTimes());
        var make = p.recipes().get(id);
        require(make.binding().equals("binding-make") &&
                make.inputs().equals(Map.of("raw", 1L, "spare", 1L)) &&
                make.outputs().equals(Map.of("P", 1L)), "foreign slot or binding");
        require(p.status().executable() == stock.containsKey("raw"), "wrong stock scope");
        if (!p.status().executable()) require(p.status().conditionalPreview() && p.missing().equals(Map.of("raw", 1L)),
                "unjustified original inventory proof");
        require(p.seedOptimality() == null, "restricted seed evidence");
    }

    record Cost(long search, long compilation, long cache, long diagnostics, long reserved, long peak) {
        static Cost of(PlanningBudget b) {
            return new Cost(b.searchWork(), b.compilationWork(), b.cachePreparationWork(),
                    b.refillDiagnosticWork(), b.reservedBytes(), b.peakBytes());
        }
    }

    static PlanningBudget.Exhausted searchCut(PlanningBudget b) {
        try { b.charge(b.remainingWork() + 1); }
        catch (PlanningBudget.Exhausted stopped) {
            require(stopped.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "wrong stop");
            return stopped;
        }
        throw new AssertionError("search stop did not fire");
    }

    static void clean(PlanningBudget b) {
        require(b.reservedBytes() == 0, "workspace leak " + b.reservedBytes());
    }

    record View(PlanningSnapshot<String> snapshot, long revision, GraphPlan<String> plan, boolean proof) {
        static View inspect(PlanningSnapshot<String> snapshot) {
            return inspect(snapshot, 1);
        }

        static View inspect(PlanningSnapshot<String> snapshot, long expected) {
            require(snapshot.requestedAmount() == expected, "wrong original quantity");
            return new View(snapshot, snapshot.revision(), snapshot.plan(), snapshot.status().originalInfeasible());
        }

        void unchanged() {
            var now = inspect(snapshot, snapshot.requestedAmount());
            require(revision == now.revision && proof == now.proof && plan == now.plan, "old snapshot mutated");
        }
    }

    static final class Tracker {
        final PlanningSnapshot.Source<String> owner;
        final PlanningBudget account;
        final View opening;
        View previous;

        Tracker(PlanningSnapshot.Source<String> owner, PlanningBudget budget) {
            this(owner, budget, 1);
        }

        final long amount;

        Tracker(PlanningSnapshot.Source<String> owner, PlanningBudget budget, long amount) {
            this.amount = amount;
            this.owner = owner;
            this.account = budget;
            opening = sample();
            require(opening.revision == 0 && opening.plan == null && !opening.proof, "nonempty new owner");
        }

        View sample() {
            var before = Cost.of(account);
            var view = View.inspect(owner.latest(), amount);
            var again = View.inspect(owner.latest(), amount);
            require(view.snapshot == again.snapshot && view.revision == again.revision &&
                    view.proof == again.proof && view.plan == again.plan,
                    "read alone changed receipt");
            require(view.revision >= 0 && (view.revision > 0 || view.plan == null && !view.proof), "revision zero carried evidence");
            if (previous != null) {
                previous.unchanged();
                require(view.revision >= previous.revision, "revision moved backwards");
                require(!previous.proof || view.proof, "proof lost");
                require(previous.plan == null || view.plan != null, "word lost");
                if (previous.plan != null && previous.plan.status().executable())
                    require(view.plan.status().executable() && view.plan.amount() >= previous.plan.amount(), "funded word downgraded");
                if (view.proof != previous.proof || previous.plan == null && view.plan != null)
                    require(view.revision > previous.revision, "new evidence without revision");
            }
            require(before.equals(Cost.of(account)), "polling charged work or storage");
            previous = view;
            return view;
        }

        void restricted() {
            var now = sample();
            require(!now.proof, "transferred restricted proof");
        }

        void stable() {
            opening.unchanged();
            previous.unchanged();
        }
    }
}
