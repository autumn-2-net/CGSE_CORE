// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.*;

/** Capacity and round-trip checks for the ten original journal sections. */
public final class ProofJournalCapacityTest {
    private static final int MAX = 2_000_000;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    // Find the public acceptance boundary independently of the estimator.
    private static int threshold(Consumer<Journal> add) {
        int low = 1, high = MAX;
        while (low < high) {
            int mid = (low + high) >>> 1;
            var trial = new Journal(mid);
            add.accept(trial);
            if (trial.truncated()) low = mid + 1;
            else high = mid;
        }
        check(low > 1 && low < MAX, "missing finite boundary");
        return low;
    }

    private record Sample(Consumer<Journal> add, Function<Journal, Integer> size, Predicate<Journal> valid) {}

    private static <T> Sample sample(T proof, BiConsumer<Journal, T> add, Function<Journal, List<T>> read,
                                     BiFunction<T, Long, Verdict> verify) {
        return new Sample(j -> add.accept(j, proof), j -> read.apply(j).size(), j -> {
            var values = read.apply(j);
            return values.equals(List.of(proof)) && verify.apply(values.get(0), 1_000_000L) == Verdict.VERIFIED;
        });
    }

    private static Row row(long a, long rhs) {
        return new Row(Map.of(0, valueOf(a)), valueOf(rhs));
    }

    private static Derivation derivation(String name, Row row, BigInteger m) {
        return new Derivation(name, 1, List.of(row), List.of(new Combination(Map.of(0, m), m, row)));
    }

    private static CountInduction.Proof induction() {
        var loop = new GraphRecipe<>("loop", "loop", List.of(new GraphRecipe.Slot<>("x", 1L)), Map.of("x", 1L));
        var budget = new PlanningBudget(0, 100_000, () -> false);
        try (var work = new CountInduction<>(List.of(loop), List.of("x"), List.of(ZERO), List.of(ONE), budget)) {
            while (!work.step()) {}
            return Objects.requireNonNull(work.proof());
        } finally { check(budget.reservedBytes() == 0, "proof generation leaked"); }
    }

    private static List<Sample> samples() {
        var one = List.of(ONE);
        var zero = List.of(ZERO);
        var low = List.of(ZERO, ZERO);
        var high = List.of(ONE, ONE);
        var bounds = List.of(row(-1, 0), new Row(Map.of(1, ONE.negate()), ZERO),
                row(1, 1), new Row(Map.of(1, ONE), ONE), new Row(Map.of(0, ONE, 1, ONE), ONE));
        return List.of(
                sample(new Certificate("closed", 1, List.of(row(1, -1)), List.of(), List.of(), true),
                        Journal::add, Journal::entries, CountProof::verify),
                sample(derivation("derived", row(1, 1), ONE), Journal::add, Journal::derivations, CountProof::verify),
                sample(new Divisibility("parity", 1, List.of(row(2, 1), row(-2, -1)), List.of(ONE, ZERO)),
                        Journal::add, Journal::divisibility, CountProof::verify),
                sample(new Rounding("round", 1, List.of(row(2, 3), row(-1, 0)), List.of(ONE, ZERO), TWO, zero, row(1, 1)),
                        Journal::add, Journal::rounding, CountProof::verify),
                sample(new Clique("clique", 2, bounds, low, high, List.of(1, 3), List.of(4), bounds.get(4)),
                        Journal::add, Journal::cliques, CountProof::verify),
                sample(new Knapsack("cover", 2, new Row(Map.of(0, TWO, 1, TWO), valueOf(3)), low, high, bounds.get(4)),
                        Journal::add, Journal::knapsacks, CountProof::verify),
                sample(new Diagram("diagram", 1, List.of(row(1, -1)), zero, one, List.of(0),
                        List.of(List.of(List.of(ONE.negate())), List.of())), Journal::add, Journal::diagrams, CountProof::verify),
                sample(new Symmetry("symmetry", 2, bounds.subList(0, 4), List.of(List.of(1, 0)),
                        List.of(new Row(Map.of(0, ONE, 1, ONE.negate()), ZERO))),
                        Journal::add, Journal::symmetries, CountProof::verify),
                sample(new ExecutionProof.Certificate("execution", ExecutionProof.Kind.FORWARD_BOUNDARY,
                        zero, one, List.of(), List.of(), List.of(zero), Set.of()),
                        Journal::add, Journal::executions, ExecutionProof::verify),
                sample(induction(), Journal::add, Journal::inductions, (proof, work) ->
                        CountInduction.verify(proof, work, ignored -> {})));
    }

    private static void boundaries(Path file) throws IOException {
        var all = samples();
        var combined = new Journal(MAX);
        for (var item : all) {
            int bytes = threshold(item.add());
            var shortJournal = new Journal(bytes - 1L);
            item.add().accept(shortJournal);
            check(shortJournal.truncated() && item.size().apply(shortJournal) == 0, "partial entry visible");
            var exact = new Journal(bytes);
            item.add().accept(exact);
            check(!exact.truncated() && item.valid().test(exact), "valid entry declined");
            item.add().accept(exact);
            exact.write(file);
            var copy = CountProof.read(file);
            check(copy.truncated() && item.valid().test(copy), "lost first entry or truncation marker");
            try (var writer = FileChannel.open(file, StandardOpenOption.WRITE); var lock = writer.tryLock()) {
                check(lock != null, "journal handle still owns the file");
            }
            item.add().accept(combined);
        }
        combined.write(file);
        var decoded = CountProof.read(file);
        check(!decoded.truncated() && all.stream().allMatch(item -> item.valid().test(decoded)), "mixed journal");
    }

    private static void payloads() {
        var m = ONE.shiftLeft(524_000);
        var proof = derivation("large", row(1, 1), m);
        check(CountProof.verify(proof, 1_000_000) == Verdict.VERIFIED, "wrong large sample");
        check(threshold(j -> j.add(proof)) > 2 * (m.bitLength() / 8), "lost multiplier or divisor");
        List<Consumer<Journal>> cases = List.of(
                j -> j.add(proof),
                j -> j.add(new Certificate("S".repeat(20_000), 0, List.of(), List.of(), List.of(), false)),
                j -> j.add(new Certificate("fraction", 1, List.of(row(1, 1)), List.of(), List.of(new Fraction(m, m)), false)),
                j -> j.add(new Rounding("divisor", 1, List.of(row(1, 1)), List.of(ONE), m, List.of(ZERO), row(1, 1))),
                j -> j.add(new Knapsack("bounds", 1, row(1, 1), List.of(m), List.of(m), row(1, 1))),
                j -> j.add(new Diagram("state", 1, List.of(row(1, 1)), List.of(ZERO), List.of(ONE),
                        List.of(0), List.of(List.of(List.of(m))))),
                j -> j.add(new ExecutionProof.Certificate("state", ExecutionProof.Kind.FORWARD_BOUNDARY,
                        List.of(ZERO), List.of(ONE), List.of(), List.of(), List.of(List.of(m)), Set.of())),
                j -> j.add(new Clique("bounds", 1, List.of(), List.of(m), List.of(m), List.of(0, 1), List.of(0), row(1, 1))),
                j -> j.add(new Divisibility("coefficient", 1, List.of(row(1, 1)), List.of(m))));
        for (var add : cases) {
            var j = new Journal(8192);
            add.accept(j);
            check(j.truncated(), "large payload undercounted");
        }
        check(ArchiveSize.add(Long.MAX_VALUE - 4, 5) == Long.MAX_VALUE &&
                ArchiveSize.multiply(Long.MAX_VALUE, 2) == Long.MAX_VALUE &&
                ArchiveSize.multiply(65_536, 65_536) == 1L << 32, "overflow in archival size");
    }

    private static void randomized(Path file) throws IOException {
        var rng = new Random(610037);
        for (int trial = 0; trial < 500; trial++) {
            int bits = 1 + rng.nextInt(8192);
            var m = new BigInteger(bits, rng).setBit(bits - 1);
            var row = row(1 + rng.nextInt(32), rng.nextInt(512));
            var proof = derivation("X".repeat(rng.nextInt(1000)), row, m);
            check(CountProof.verify(proof, 1_000_000) == Verdict.VERIFIED, "invalid sample");
            int bytes = threshold(j -> j.add(proof));
            check(bytes >= 2 * ((bits + 7) / 8), "integer payload missing");
            int cap = 1 + rng.nextInt(bytes * 5);
            var j = new Journal(cap);
            for (int copies = 1; copies <= 8; copies++) {
                j.add(proof);
                check(j.truncated() == (copies > cap / bytes) &&
                        j.derivations().equals(Collections.nCopies(Math.min(copies, cap / bytes), proof)),
                        "incorrectly retained prefix at trial " + trial);
            }
            if (trial % 25 == 0) {
                j.write(file);
                var copy = CountProof.read(file);
                check(copy.truncated() == j.truncated() && copy.derivations().equals(j.derivations()), "archive mismatch");
            }
        }
    }

    public static void main(String[] args) throws IOException {
        var file = Files.createTempFile("count-journal-", ".bin");
        try {
            boundaries(file);
            payloads();
            randomized(file);
        } finally { Files.deleteIfExists(file); }
    }
}
