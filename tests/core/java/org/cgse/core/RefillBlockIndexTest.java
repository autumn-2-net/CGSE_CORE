// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Compare occurrence links against independent literal tandem enumeration. */
public final class RefillBlockIndexTest {
    private static int checks;
    private record Run(PlanStep word, long work, long peak) {}

    public static void main(String[] args) {
        exactGrouping(); generated(); opaque(); cutoffs();
        System.out.println("RefillBlockIndexTest: assertions=" + checks);
    }
    private static void exactGrouping() {
        var random = new Random(2026101907L);
        for (int test = 0; test < 800; test++) {
            var word = new ArrayList<PlanStep>();
            int size = random.nextInt(350);
            for (int i = 0; i < size; i++) word.add(new PlanStep.Batch(
                    i % 7 == 0 ? "FB" : i % 7 == 1 ? "Ea" : "r" + random.nextInt(35), random.nextInt(4)));
            if ((test & 1) == 0) {
                int period = 2 + random.nextInt(20), copies = 2 + random.nextInt(8);
                var body = new ArrayList<PlanStep>();
                for (int i = 0; i < period; i++) body.add(new PlanStep.Batch("p" + random.nextInt(9), random.nextInt(4)));
                for (int i = 0; i < copies; i++) word.addAll(body);
            }
            if ((test & 2) != 0) Collections.reverse(word);
            compare(word);
        }
        for (int prefix = 0; prefix < 65; prefix++) for (int period = 2; period <= 17; period++) {
            var word = new ArrayList<PlanStep>();
            for (int i = 0; i < prefix; i++) word.add(new PlanStep.Batch("prefix" + i, 1));
            for (int c = 0; c < 4; c++) for (int i = 0; i < period; i++)
                word.add(new PlanStep.Batch(i == 0 ? "FB" : i == 1 ? "Ea" : "body" + i, i == 2 ? Long.MAX_VALUE : i & 1));
            compare(word);
        }
        var longWord = new ArrayList<PlanStep>();
        for (int round = 0; round < 8; round++) {
            for (int i = 0; i < 32; i++) longWord.add(new PlanStep.Batch("r" + i, 1));
            for (int i = 0; i < 6; i++) longWord.add(new PlanStep.Batch("inner" + i % 2, 1));
        }
        compare(longWord);
        // The nearest equal atom can fail even when a more distant copy is exact.
        var hidden = List.<PlanStep>of(b("a", 1), b("b", 1), b("a", 1), b("c", 1), b("a", 1), b("b", 1), b("a", 1), b("c", 1));
        compare(hidden);
        check(run(hidden, 64L << 20, 100000).word != null, "Skipped non-nearest copy");
    }
    private static PlanStep b(String id, long count) { return new PlanStep.Batch(id, count); }
    private static void generated() {
        var random = new Random(2026101904L);
        for (int test = 0; test < 600; test++) {
            var word = new ArrayList<PlanStep>();
            for (int i = 0, n = random.nextInt(80); i < n; i++) word.add(b("r" + random.nextInt(40), random.nextInt(4)));
            if (test % 2 == 0) {
                var body = new ArrayList<PlanStep>();
                for (int i = 0, n = 2 + random.nextInt(15); i < n; i++) body.add(b("p" + i, random.nextInt(4)));
                word.addAll(body); word.addAll(body);
            }
            compare(word);
            Collections.reverse(word); compare(word);
        }
    }
    private static PlanStep literal(List<PlanStep> word) {
        var groups = new ArrayList<PlanStep>();
        boolean matched = false;
        for (int start = 0; start < word.size();) {
            int end = start + 1;
            for (int width = 2; width <= (word.size() - start) / 2; width++) {
                var first = word.subList(start, start + width);
                int boundary = start + width;
                while (boundary <= word.size() - width && first.equals(word.subList(boundary, boundary + width)))
                    boundary += width;
                if (boundary == start + width) continue;
                var body = new ArrayList<>(first);
                Collections.reverse(body);
                groups.add(new PlanStep.Repeat(new PlanStep.Sequence(body), (boundary - start) / width));
                matched = true; end = boundary; break;
            }
            if (end == start + 1) groups.add(word.get(start));
            start = end;
        }
        Collections.reverse(groups);
        return matched ? new PlanStep.Sequence(groups) : null;
    }
    private static void compare(List<PlanStep> word) {
        Run fast = run(word, 64L << 20, 100000);
        check(Objects.equals(literal(word), fast.word), "Changed exact period/copy/position selection");
        if (fast.word != null) {
            var expected = new ArrayList<>(word); Collections.reverse(expected);
            check(trace(fast.word, Set.of()).equals(expected), "Changed original batch trace");
        }
    }
    private static void opaque() {
        PlanStep shared = new PlanStep.Batch("deep", 1);
        for (int i = 0; i < 20000; i++) shared = new PlanStep.Repeat(shared, Long.MAX_VALUE);
        var distinct = new PlanStep.Repeat(shared, 1);
        var atoms = Collections.newSetFromMap(new IdentityHashMap<PlanStep, Boolean>());
        atoms.add(shared); atoms.add(distinct);
        var word = new ArrayList<PlanStep>();
        for (int i = 0; i < 20; i++) word.addAll(List.of(shared, new PlanStep.Batch("a", i & 1), distinct, new PlanStep.Batch("b", 0)));
        var result = run(word, 64L << 20, 100000).word;
        check(result != null, "Lost opaque-identity repetition");
        Collections.reverse(word);
        var actual = trace(result, atoms);
        check(actual.size() == word.size(), "Lost opaque occurrences");
        for (int i = 0; i < word.size(); i++) {
            var a = actual.get(i); var b = word.get(i);
            check(a == b || a instanceof PlanStep.Batch && a.equals(b), "Changed opaque identity/count");
        }
    }
    private static List<PlanStep> trace(PlanStep root, Set<PlanStep> opaque) {
        var out = new ArrayList<PlanStep>(); var todo = new ArrayDeque<PlanStep>(); todo.push(root);
        while (!todo.isEmpty()) {
            var step = todo.pop();
            if (step instanceof PlanStep.Batch || opaque.contains(step)) out.add(step);
            else if (step instanceof PlanStep.Sequence s) for (int i = s.children().size() - 1; i >= 0; i--) todo.push(s.children().get(i));
            else {
                var repeat = (PlanStep.Repeat) step; check(repeat.times() < 1000, "Expanded opaque repeat");
                for (int i = 0; i < repeat.times(); i++) todo.push(repeat.body());
            }
        }
        return out;
    }
    private static List<PlanStep> sample() {
        var word = new ArrayList<PlanStep>();
        for (int i = 0; i < 300; i++) word.add(new PlanStep.Batch("r" + i % 11, i % 3));
        return word;
    }
    private static void cutoffs() {
        var word = sample();
        var full = run(word, 64L << 20, 100000);
        check(full.word != null, "Missing pressure control");
        var exact = run(word, full.peak, full.work);
        check(Objects.equals(full.word, exact.word), "Changed result at exact request limit");
        check(run(word, full.peak - 1, full.work).word == null, "Unpaid index allocation");
        check(run(word, full.peak, full.work - 1).word == null, "Unpaid final grouping");
        for (String mode : List.of("work", "time", "cancel")) {
            var clock = new AtomicLong(); var cancelled = new AtomicBoolean();
            var b = new PlanningBudget(1, 100000, 64L << 20, cancelled::get, clock::get);
            try (var work = new RefillWordBlocks(sample(), b, 2)) {
                check(!work.step(), "Unexpected early completion");
                switch (mode) { case "work" -> b.charge(b.remainingWork()); case "time" -> clock.set(2000000); case "cancel" -> cancelled.set(true); }
                try { while (!work.step()) {} throw new AssertionError("Ignored cutoff"); }
                catch (PlanningBudget.Exhausted expected) { check(!mode.equals("cancel"), "Swallowed cancellation"); }
                catch (CancellationException expected) { check(mode.equals("cancel"), "Unexpected cancellation"); }
                check(work.result() == null, "Published partial regrouping");
            }
            check(b.reservedBytes() == 0, "Interrupted index leak");
        }
    }
    private static Run run(List<PlanStep> word, long bytes, long limit) {
        var b = new PlanningBudget(0, limit, bytes, () -> false, System::nanoTime); PlanStep result;
        try (var work = new RefillWordBlocks(word, b, 2)) {
            try { while (!work.step()) {} }
            catch (PlanningBudget.Exhausted e) {
                check(e.limit() == PlanningBudget.Limit.MEMORY_LIMIT || e.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Unexpected failure");
                check(work.result() == null, "Partial index publication");
            }
            result = work.result();
        }
        check(b.reservedBytes() == 0 && b.cachePreparationWork() == 0, "Index budget/lease leak");
        return new Run(result, b.nodes(), b.peakBytes());
    }
    private static void check(boolean condition, String reason) { checks++; if (!condition) throw new AssertionError(reason); }
}
