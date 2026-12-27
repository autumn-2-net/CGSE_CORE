// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.concurrent.*;
import static org.cgse.core.CapturedRecipe.*;

/** A secondary option's source diagnostics must not erase the checked primary. */
public final class CapturedOptionDeadlineTest {
    static class Probe extends IllegalStateException {}
    static class Fatal extends Error {}
    // The primary and each option pass through the same nonrecursive
    // check. Many checkpoints can belong to a single bill. The option
    // loop checkpoints between calls, before entering the next bill.
    static final class BillVisits {
        private final StackWalker walker = StackWalker.getInstance();
        private boolean inside;
        int count;

        boolean entered(int cut) {
            boolean paying = walker.walk(frames -> frames.anyMatch(f ->
                    f.getMethodName().equals("checkedBill") && f.getClassName().contains("CapturedCatalog$")));
            boolean start = paying && !inside;
            inside = paying;
            return start && ++count == cut;
        }
    }

    static class Clock implements LongSupplier {
        final int cut;
        final BillVisits bills = new BillVisits();
        PlanningBudget budget;
        boolean fired;
        final String mode;
        Clock(String mode) {
            this.mode = mode;
            cut = mode.equals("control") ? Integer.MAX_VALUE : mode.startsWith("unpaid") ? 1 : 2;
        }
        public long getAsLong() {
            if (!fired && budget != null && budget.searchWork() > 0 && budget.diagnostics().contains("missing_preview@")) {
                fired = bills.entered(cut);
                if (fired) switch (mode) {
                    case "cut", "guard", "unpaid" -> { return 1_000_001L; }
                    case "wrapped" -> throw new CompletionException(new Probe());
                    case "wrappedLimit" -> throw new CompletionException(new PlanningBudget.Exhausted());
                    case "cancel" -> throw new CompletionException(new CancellationException("option"));
                    case "fatal" -> throw new CompletionException(new Fatal());
                    default -> throw new Probe();
                }
            }
            return fired ? 1_000_001L : 1L;
        }
    }

    private static Candidate<String> item(String key, long count) {
        return new Candidate<>(new Amount<>(key, count), null, false);
    }
    private static Input<String> fixed(String key, long count) {
        return new Input<>(1, List.of(item(key, count)), InputMode.INDIVISIBLE);
    }
    @SafeVarargs
    private static CapturedCatalog.Entry<String> recipe(String id, String output, Input<String>... inputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(List.of(inputs),
                List.of(new Amount<>(output, 1)), false, false));
    }

    static void run(String id) {
        boolean preserve = id.startsWith("guard");
        var clock = new Clock(id);
        var b = new PlanningBudget(1, 24_000, 4_000_000, 8192, 64L << 20, () -> false, clock, true);
        clock.budget = b;
        var candidates = new ArrayList<Candidate<String>>();
        var stock = new LinkedHashMap<String,Long>();
        stock.put("B",5L); stock.put("C",3L);
        for(int i=0;i<2048;i++) {
            String key = "token:" + i;
            candidates.add(item(key,1)); stock.put(key,1L);
        }
        var goal = recipe("goal", "P", fixed("A", 4), fixed("B", 3), fixed("C", 2),
                new Input<>(1, candidates, InputMode.INDIVISIBLE));
        var rows = List.of(goal, recipe("b2a", "A", fixed("B",1)), recipe("c2a", "A", fixed("C",1)));
        var catalog = new CapturedCatalog<>(rows);
        try (var work = catalog.begin("P", 1, stock, preserve, true, b).conditionalPreviews(true)) {
            GraphPlan<String> plan;
            try {
                while (!work.step()) {}
                plan = work.result().plan();
            } catch (PlanningBudget.Exhausted stop) {
                if (!clock.fired || stop.limit() != PlanningBudget.Limit.TIMEOUT) throw stop;
                plan = work.limited(stop).plan();
            } catch (RuntimeException | Fatal error) {
                Throwable cause = error;
                while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
                if (clock.fired && (preserve || id.startsWith("unpaid")) && cause instanceof Probe) return;
                if (clock.fired && id.equals("cancel") && cause instanceof CancellationException) return;
                if (clock.fired && id.equals("fatal") && cause instanceof Fatal) return;
                throw error;
            }
            if (clock.bills.count < Math.min(clock.cut, 2)) throw new AssertionError("did not visit requested support step");
            if (id.equals("cancel") || id.equals("fatal")) throw new AssertionError("Hard signal suppressed");
            if (plan.feasible()) throw new AssertionError("insufficient B+C");
            if (preserve || id.startsWith("unpaid")) {
                if (!plan.missingExact().isEmpty()) throw new AssertionError("escaped before validation");
                return;
            }
            if (!plan.conditionalPreview() || !plan.missingExact().values().stream().reduce(BigInteger.ZERO,BigInteger::add).equals(BigInteger.ONE))
                throw new AssertionError("lost one-unit supplied witness");
            if (plan.alternatives().size() != (id.equals("control") ? 1 : 0))
                throw new AssertionError("unexpected option frontier");
            PlanVerifier.verify(plan.fundedForVerification());
            if (work.originalProofComplete()) throw new AssertionError("Support proof escaped");
            if (work.limited(new PlanningBudget.Exhausted()).plan() != plan || !work.step() || work.result().plan() != plan)
                throw new AssertionError("Changed receipt after result");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("unreleased support bytes");
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = "control fault wrapped wrappedLimit guard unpaid cancel fatal cut guardFault unpaidFault".split(" ");
        for (String id : args) run(id);
    }
}
