// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

import static org.cgse.core.CapturedRecipe.*;

/** An optional physical word may not spend the cold solve's work on absent source names. */
public final class ReplayBindingBudgetTest {
    private static final long WORK = 1_000_000;
    private enum Path { FIXED, CAPTURE, SUFFIX }

    private static final class Key {
        final int id;
        int reads;
        RuntimeException fault;
        boolean hashOnly;
        Key(int id) { this.id = id; }
        private void read() { reads++; if (fault != null) throw fault; }
        @Override public int hashCode() { read(); return id; }
        @Override public boolean equals(Object obj) { if (!hashOnly) read(); return obj instanceof Key key && key.id == id; }
    }

    private static final Key RAW = new Key(1), PRODUCT = new Key(2);

    private static PlanningBudget budget(long search, long compile) {
        return new PlanningBudget(0, search, compile, 0, 32L << 20, () -> false, () -> 0L);
    }

    private static void check(boolean ok, Object msg) { if (!ok) throw new AssertionError(msg); }

    private static final class Fixture {
        final Key raw = new Key(1), middle = new Key(1), last = new Key(1), output = new Key(2);
        final Key target = new Key(2), seed = new Key(1);
        final Map<Key, Long> stock;
        final GraphPlan<Key> previous;
        final GraphJobRuntime.ReplanCheckpoint<Key> checkpoint;
        final List<GraphRecipe<Key>> rows = new ArrayList<>();
        final List<CapturedCatalog.Entry<Key>> entries = new ArrayList<>();
        final Path path;
        boolean observed, repair;

        Fixture(Path path, int width, String original, String binding, List<String> providers) {
            this(path, width, original, binding, providers, 0, false);
        }

        Fixture(Path path, int width, String original, String binding, List<String> providers,
                int ordinal, boolean reserve) {
            this.path = path;
            long available = reserve ? width + 1L : width;
            stock = Map.of(RAW, available);
            String id = path == Path.CAPTURE ? original + "#" + ordinal : original;
            var prior = new ArrayList<GraphRecipe.Slot<Key>>();
            var current = new ArrayList<GraphRecipe.Slot<Key>>();
            for (int i = 0; i < width; i++) {
                prior.add(new GraphRecipe.Slot<>(i == width - 1 ? last : i == width / 2 ? middle : raw, 1, i));
                current.add(new GraphRecipe.Slot<>(RAW, 1, i));
            }
            var recipe = new GraphRecipe<>(id, binding, prior, Map.of(output, 1L));
            previous = new GraphPlan<>(target, 1, false, new PlanStep.Batch(id, 1), Map.of(id, recipe),
                    Map.of(raw, available), reserve ? Map.of(seed, 1L) : Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verifyRuntimeInventory(previous);
            checkpoint = path == Path.SUFFIX ? new GraphJobRuntime<>(previous, stock, Map.of()).beginReplan() : null;
            var input = new Input<>(1, List.of(new Candidate<>(new Amount<>(RAW, 1), null, false)));
            for (String name : providers) {
                rows.add(new GraphRecipe<>(name, "binding", current, Map.of(PRODUCT, 1L)));
                entries.add(new CapturedCatalog.Entry<>(name, "binding", new CapturedRecipe<>(
                        Collections.nCopies(width, input), List.of(new Amount<>(PRODUCT, 1)), false, false)));
            }
            middle.reads = last.reads = 0;
        }

        void solve(PlanningBudget b, boolean refresh, boolean accepted) {
            var saved = refresh ? previous : null;
            try {
                var result = path == Path.CAPTURE ?
                        PlanRetention.solve(new CapturedCatalog<>(entries).begin(PRODUCT, 1, stock, false, true, b)
                                .reuseCandidate(saved), b).plan() :
                        PlanRetention.solve(new GraphPlanningWork<>(new GraphCompiler<>(rows), PRODUCT, 1, stock,
                                false, true, b).reuseCandidate(saved), b);
                check(result.status().executable() && (result.steps() == previous.steps()) == accepted, path + " " + result.status());
                PlanVerifier.verify(result);
                PlanVerifier.verifyRuntimeInventory(result);
            } finally { check(b.reservedBytes() == 0, "order leaked"); }
        }

        private void observe(PlanningBudget b, boolean cut) {
            if (!observed && middle.reads > 0 && last.reads == 0) {
                observed = true;
                if (path == Path.CAPTURE) {
                    try (var domain = entries.get(0).recipe().domain(budget(WORK, WORK))) {
                        check(b.reservedBytes() >= domain.resolvedBytes(), "decoded binding lost its reservation");
                    }
                }
                if (cut) b.cancel();
            }
        }

        GraphPlan<Key> replay(PlanningBudget b, boolean cut, Map<Key, Long> available) {
            try {
                switch (path) {
                    case FIXED -> {
                        try (var r = new PlanReuseVerification<>(previous, new GraphCompiler<>(rows), PRODUCT, 1,
                                available, Set.of(), Map.of(), false, true, b, 0)) {
                            while (!r.step()) observe(b, cut);
                            return r.result();
                        }
                    }
                    case CAPTURE -> {
                        var indices = new ArrayList<Integer>();
                        for (int i = 0; i < entries.size(); i++) indices.add(i);
                        var order = new CapturedBounds.Order<>(PRODUCT, 1, available, Set.of(), Map.of(), true);
                        try (var r = new CapturedPlanReuse<>(previous, entries, Map.of(PRODUCT, indices), order,
                                false, b, 0, repair, null, null)) {
                            while (!r.step()) observe(b, cut);
                            return r.result();
                        }
                    }
                    case SUFFIX -> {
                        try (var r = new ReplanProposal<>(checkpoint, new GraphCompiler<>(rows), available, Set.of(),
                                CatalystPolicy.MINIMAL, b)) {
                            while (!r.step()) observe(b, cut);
                            return r.result();
                        }
                    }
                }
                throw new AssertionError();
            } finally { check(b.reservedBytes() == 0, "replay leaked"); }
        }
    }

    private static void coldBudget(Path path) {
        for (int count : List.of(1, 16)) {
            var providers = new ArrayList<String>();
            for (int i = 0; i < count; i++) providers.add("make" + i);
            for (boolean absent : List.of(true, false)) {
                var f = new Fixture(path, 1, absent ? "gone" : "make0", absent ? "binding" : "old", providers);
                var cold = budget(WORK, WORK);
                f.solve(cold, false, false);
                var refresh = budget(cold.searchWork(), cold.compilationWork());
                f.solve(refresh, true, false);
                check(refresh.searchWork() == cold.searchWork() && refresh.compilationWork() == cold.compilationWork()
                        && !refresh.workRejected(), "miss spent the cold order's work");
                var probe = budget(1, 1);
                check(f.replay(probe, false, f.stock) == null && probe.cacheAccessWork() > 0 &&
                        probe.searchWork() == 0 && probe.compilationWork() == 0, probe.diagnostics());
            }
        }
        // Even a free lookup can launch a second search if static probes
        // accidentally trip the race for genuinely expanded replay.
        var many = new ArrayList<String>();
        for (int i = 0; i < 128; i++) many.add("make" + i);
        var first = budget(WORK, WORK);
        new Fixture(path, 1, "make0", "binding", many).solve(first, true, true);
        Collections.reverse(many);
        var last = budget(first.searchWork(), Math.max(1, first.compilationWork()));
        new Fixture(path, 1, "make0", "binding", many).solve(last, true, true);
        check(first.searchWork() == last.searchWork() && first.compilationWork() == last.compilationWork()
                && last.cacheAccessWork() > first.cacheAccessWork(), last.diagnostics());

        var hit = new Fixture(path, 1, "make", "binding", List.of("make"));
        var denied = budget(WORK, WORK);
        check(hit.replay(denied, false, Map.of()) == null && denied.searchWork() > 0 &&
                denied.compilationWork() == 0 && denied.diagnostics().contains("reason=stock"), denied.diagnostics());
    }

    private static void signals(Path path) {
        for (int at = 0; at < 5; at++) {
            if (path == Path.SUFFIX && (at == 0 || at > 2)) continue; // No old funding or goal in provider lookup.
            var f = new Fixture(path, 3, "make", "binding", List.of("make"), 0, at == 4);
            var key = List.of(f.raw, f.output, f.last, f.target, f.seed).get(at);
            key.fault = new IllegalStateException("expired");
            key.hashOnly = true; // Singletons and slots may compare equal without hashing.
            var b = budget(WORK, WORK);
            if (path == Path.SUFFIX) check(f.replay(b, false, f.stock) == null, "stale suffix");
            else f.solve(b, true, false);
            check(b.diagnostics().contains("declined_cache_read"), b.diagnostics());
        }
        for (var cause : List.of(new CancellationException(), new PlanChannel.Conflict(), new AssertionError(),
                new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT),
                new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT))) {
            var f = new Fixture(path, 3, "make", "binding", List.of("make"));
            f.last.fault = cause instanceof PlanningBudget.Exhausted limit && limit.limit() == PlanningStatus.Stop.TIMEOUT ?
                    new CompletionException(cause) : new IllegalArgumentException(cause);
            var b = budget(WORK, WORK);
            try { f.replay(b, false, f.stock); }
            catch (RuntimeException | Error failure) { check(failure == cause, failure); continue; }
            throw new AssertionError("lost terminal signal " + cause);
        }
    }

    private static void wide(Path path) {
        int width = 4096;
        for (boolean cut : List.of(false, true)) {
            var f = new Fixture(path, width, "make", "binding", List.of("make"));
            var b = budget(WORK, WORK);
            long before = b.serviceTicks();
            try {
                var checked = f.replay(b, cut, f.stock);
                check(!cut && checked != null && checked.status().executable(), "uninterruptible comparison");
                long comparison = (width + 1L) * PlanningBudget.Operation.SCAN.ticks;
                check(b.serviceTicks() - before - b.threadTicks() >= comparison, path + " unmetered static ports");
                if (path != Path.SUFFIX) {
                    var physical = budget(WORK, WORK);
                    try (var verify = PlanVerification.delivery(checked, physical, true)) {
                        while (!verify.step()) {}
                    }
                    check(physical.searchTicks() > 0 && b.searchTicks() >= physical.searchTicks(),
                            "physical validation hidden in lookup");
                }
                if (path == Path.CAPTURE)
                    check(b.admittedTicks(true) >= comparison, "unpaid captured domain decoding");
                if (path == Path.SUFFIX)
                    check(b.compilationWork() >= 2, "unpaid binding construction or suffix handoff");
                check((b.compilationWork() > 0) == (path != Path.FIXED) && b.searchWork() > 0, "unpaid work");
                PlanVerifier.verifyRuntimeInventory(checked);
            } catch (CancellationException expected) {
                check(cut && f.middle.reads > 0 && f.last.reads == 0, "read past cancellation");
            }
        }
    }

    private static void changedLastPort(Path path) {
        int width = 4096;
        var f = new Fixture(path, width, "make", "binding", List.of("make"));
        var ports = new ArrayList<>(f.rows.get(0).slots());
        ports.set(width - 1, new GraphRecipe.Slot<>(new Key(3), 1, width - 1));
        f.rows.set(0, new GraphRecipe<>("make", "binding", ports, Map.of(PRODUCT, 1L)));
        var b = budget(1, 1);
        b.charge(1);
        b.compilationCharge(1);
        long paid = b.threadTicks(), before = b.serviceTicks();
        check(f.replay(b, false, f.stock) == null && f.last.reads > 0, "accepted changed input");
        check((path == Path.SUFFIX || b.diagnostics().contains("reason=recipe_semantics")) &&
                        b.threadTicks() == paid && !b.workRejected(),
                "late mismatch spent solve work");
        check(b.serviceTicks() - before >= (long) width * PlanningBudget.Operation.SCAN.ticks, "miss skipped ports");
    }

    private static void preference() {
        var first = new ArrayList<String>();
        for (int i = 0; i < 128; i++) first.add("alternate" + i);
        var last = new ArrayList<>(first);
        first.add(0, "make");
        last.add("make");
        long compile = WORK;
        for (var providers : List.of(first, last)) {
            var f = new Fixture(Path.SUFFIX, 8, "make", "binding", providers);
            var b = budget(WORK, compile);
            check(f.replay(b, false, f.stock).patternTimes().equals(Map.of("make", 1L)), "lost exact binding");
            if (compile != WORK) check(b.compilationWork() == compile, "charged for earlier IDs");
            compile = b.compilationWork();
        }
        for (var providers : List.of(List.of("one", "two"), List.of("two", "one"))) {
            var f = new Fixture(Path.SUFFIX, 8, "gone", "binding", providers);
            var b = budget(WORK, WORK);
            check(f.replay(b, false, f.stock).patternTimes().equals(Map.of(providers.get(0), 1L)) &&
                    b.compilationWork() > 0, "lost first matching replacement");
        }
    }

    private static void changedCapture() {
        int width = 4096;
        var old = new Fixture(Path.CAPTURE, width, "make", "binding", List.of("other", "make"));
        var original = old.entries.get(1);
        var inputs = new ArrayList<>(original.recipe().inputs());
        inputs.set(width - 1, new Input<>(1, List.of(new Candidate<>(new Amount<>(new Key(3), 1), null, false))));
        var changed = new CapturedCatalog.Entry<>("make", "binding", new CapturedRecipe<>(
                inputs, original.recipe().outputs(), false, false));
        var order = new CapturedBounds.Order<>(PRODUCT, 1, old.stock, Set.of(), Map.of(), true);
        var tight = new PlanningBudget(0, 1, 1, 0, 2880, () -> false, () -> 0L);
        try (var replay = new CapturedPlanReuse<>(old.previous, List.of(changed, old.entries.get(0)),
                Map.of(PRODUCT, List.of(0, 1)), order, false, tight, 0, false, new CapturedDeclarations(old.entries), null)) {
            while (!replay.step()) {}
            check(replay.result() == null && tight.diagnostics().contains("memory_admission") &&
                    tight.peakBytes() > 0 && tight.nodes() == 0, "overcommitted optional name index");
        }
        check(tight.reservedBytes() == 0, "retained a partial name index");
        for (boolean cancel : List.of(true, false)) {
            var b = budget(1, 1);
            b.charge(1);
            b.compilationCharge(1);
            long start = b.serviceTicks(), paid = b.threadTicks();
            try (var replay = new CapturedPlanReuse<>(old.previous, List.of(changed, old.entries.get(0)),
                    Map.of(PRODUCT, List.of(0, 1)), order, false, b, 0, false, new CapturedDeclarations(old.entries), null)) {
                try {
                    while (!replay.step()) {
                        if (cancel && b.serviceTicks() - start > width * PlanningBudget.Operation.SCAN.ticks)
                            b.cancel();
                    }
                    check(!cancel && replay.result() == null && b.diagnostics().contains("reason=recipe_semantics") &&
                            b.serviceTicks() - start >= 2L * width * PlanningBudget.Operation.SCAN.ticks,
                            "skipped final candidate in a reordered capture");
                } catch (CancellationException stop) {
                    check(cancel && replay.result() == null, "published cancelled capture");
                }
            }
            check(b.reservedBytes() == 0 && b.threadTicks() == paid && !b.workRejected(),
                    "captured mismatch decoded a domain or leaked lookup storage");
        }
    }

    private static void symbolicKeys() {
        for (boolean output : List.of(false, true)) {
            var f = new Fixture(Path.SUFFIX, 3, "make#0", "binding", List.of("make"));
            (output ? f.output : f.raw).fault = new IllegalStateException("expired");
            var b = budget(WORK, WORK);
            try (var r = new ReplanProposal<>(f.checkpoint, null, f.stock, Set.of(), CatalystPolicy.MINIMAL, b)) {
                while (!r.step()) {}
                check(r.result() == null && b.cacheAccessWork() > 0 && b.compilationWork() == 0 &&
                        b.searchWork() == 0 && b.diagnostics().contains("declined_cache_read"), b.diagnostics());
            }
            check(b.reservedBytes() == 0, "stale symbolic binding leaked");
        }
    }

    private static void capturedRepair() {
        long compile = WORK;
        for (var names : List.of(List.of("alt", "make"), List.of("make", "alt"))) {
            var f = new Fixture(Path.CAPTURE, 32, "make", "binding", names);
            var changed = new Fixture(Path.CAPTURE, 33, "make", "binding", List.of("make"));
            f.entries.set(names.indexOf("make"), changed.entries.get(0));
            f.repair = true;
            var b = budget(WORK, compile);
            var answer = f.replay(b, false, f.stock);
            check(answer.patternTimes().equals(Map.of("alt#0", 1L)), "wrong repaired source");
            PlanVerifier.verifyRuntimeInventory(answer);
            if (compile != WORK) check(b.compilationWork() == compile, "decoded rejected binding twice");
            compile = b.compilationWork();

            var singleton = new Fixture(Path.CAPTURE, 2, "make", "binding", names, 1, false);
            singleton.repair = true;
            var recovered = singleton.replay(budget(WORK, WORK), false, singleton.stock);
            check(recovered.patternTimes().equals(Map.of(names.get(0) + "#0", 1L)), "singleton repair order");
            PlanVerifier.verifyRuntimeInventory(recovered);
        }
    }

    public static void main(String[] args) {
        changedLastPort(Path.FIXED);
        changedLastPort(Path.SUFFIX);
        changedCapture();
        for (var path : Path.values()) {
            if (path != Path.SUFFIX) coldBudget(path);
            signals(path);
            wide(path);
        }
        preference();
        capturedRepair();
        symbolicKeys();
    }
}
