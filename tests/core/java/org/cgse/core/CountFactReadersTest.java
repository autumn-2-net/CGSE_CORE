// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Independent destinations still check a fact when its affine proof has already been exported. */
public final class CountFactReadersTest {
    private enum Stream { BOUNDS, CUTS, CONFLICTS }

    public static void main(String[] args) {
        for (boolean save : List.of(false, true)) {
            for (var stream : Stream.values()) readers(stream, save);
            for (boolean late : List.of(false, true)) stronger(late, save);
        }
        for (boolean evict : List.of(false, true)) atLimit(evict);
        for (boolean grow : List.of(false, true)) refusedReceipt(grow);
        System.out.println("Shared fact proofs, scoped revisions, archive replacement and cache retirement passed");
    }

    private static void refusedReceipt(boolean grow) {
        var b = budget(false);
        var journal = new CountProof.Journal(8L << 10);
        var pool = new CountFactCursor.Receipts();
        try (var models = model(b, valueOf(3))) {
            var view = models.original();
            var writer = new CountFactCursor();
            writer.bind(pool, view, models, false);
            writer.recordedAt(journal, 1);
            if (grow) {
                writer.share(b, journal, pool, 1);
                writer.advance();
                writer.recordedAt(journal, 2);
            }
            long held = b.availableBytes();
            b.reserve(held);
            try {
                long before = b.serviceTicks();
                writer.share(b, journal, pool, 1 << 16);
                long spent = b.serviceTicks() - before;
                // The lookup happened. No new table or copy existed.
                if (spent != PlanningBudget.Operation.SCAN.ticks || b.availableBytes() != 0)
                    throw new AssertionError("charged refused receipt table " + spent + " grow=" + grow);
                if (grow) {
                    var first = new CountFactCursor();
                    first.bind(pool, view, new Object(), false);
                    if (!first.recorded(b, journal, pool, 1)) throw new AssertionError("lost old slot");
                }
            } finally {
                b.release(held);
            }
            long before = b.serviceTicks();
            long work = b.threadTicks();
            writer.share(b, journal, pool, 1 << 16);
            if (b.serviceTicks() - before <= PlanningBudget.Operation.SCAN.ticks ||
                    b.threadTicks() != work || b.cachePreparationWork() != 0)
                throw new AssertionError("successful receipt transfer used the wrong account");
            var reader = new CountFactCursor(writer.next);
            reader.bind(pool, view, new Object(), false);
            if (!reader.recorded(b, journal, pool, grow ? 2 : 1)) throw new AssertionError("lost retry");
        } finally {
            pool.clear(b);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("receipt table leaked");
    }

    private static void atLimit(boolean evict) {
        var b = budget(false);
        b.proofJournal(new CountProof.Journal(8L << 10));
        try (var m = model(b, valueOf(3)); var cuts = CountViewCuts.create(b, m.original())) {
            var view = m.original();
            cuts.publish(view, List.of(new CountLpLearning.Cut(row(ONE, ONE), Map.of(0, ONE), TWO)), 0, m);
            long before = b.threadTicks();
            if (cuts.transfer(view, 0, new Object(), item -> true) != 1 ||
                    b.threadTicks() - before <= PlanningBudget.WORK_SCALE) throw new AssertionError("Unpaid first proof");
            if (evict) cuts.receipts.clear(b);
            b.charge(b.remainingWork() - 1);
            before = b.threadTicks();
            long service = b.serviceTicks();
            try {
                int count = cuts.transfer(view, 0, new Object(), item -> true);
                if (evict || count != 1 || b.threadTicks() - before != PlanningBudget.WORK_SCALE ||
                        b.serviceTicks() - service <= PlanningBudget.WORK_SCALE)
                    throw new AssertionError("One delivery unit must cover only an existing certificate");
            } catch (PlanningBudget.Exhausted expected) {
                if (!evict || expected.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw expected;
            }
            verify(b.proofJournal(), 1);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Delivery at limit leaked");
    }

    private static PlanningBudget budget(boolean save) {
        return new PlanningBudget(0, 2_000_000, 2_000_000, save ? 256 : 0, 16L << 20, () -> false, System::nanoTime);
    }

    private static Constraint row(BigInteger a, BigInteger upper) {
        return new Constraint(Map.of(0, a), upper);
    }

    private static CountModelViews model(PlanningBudget budget, BigInteger rhs) {
        return CountModelViews.create(List.of(row(TWO, rhs)), new BigInteger[]{ZERO}, new BigInteger[]{TWO}, budget);
    }

    private static void verify(CountProof.Journal journal, int expected) {
        if (journal.affine().size() + journal.affineConflicts().size() != expected || journal.truncated())
            throw new AssertionError("missing, duplicate or truncated export");
        for (var proof : journal.affine())
            if (CountAffineProof.verify(proof, 2_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("invalid affine cut");
        for (var proof : journal.affineConflicts())
            if (CountAffineConflictProof.verify(proof, 2_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("invalid affine conflict");
    }

    private static void receive(CountModelViews models, Stream stream, PlanningBudget budget, int variant) {
        var view = models.original();
        try (var solver = new CountLcg(view, models.domains(view), budget, models.source(view), variant == 0)) {
            if (variant == 1) solver.lockBranching();
            if (variant == 2) solver.integerRelaxation();
            int added = switch (stream) {
                case BOUNDS -> models.importProofBounds(view, new CountModelViews.BoundCursor(), solver);
                case CUTS -> models.importCuts(view, new CountFactCursor(), solver, solver);
                case CONFLICTS -> models.importConflicts(view, new CountFactCursor(), solver, solver);
            };
            if (added != 1) throw new AssertionError("missed " + stream + " reader " + variant);
        }
    }

    private static void readers(Stream stream, boolean save) {
        var b = budget(save);
        // The archive can store the one implication 2x <= 3 implies x <= 1.
        b.proofJournal(new CountProof.Journal(8L << 10));
        try (var m = model(b, valueOf(3)); var search = new CountViewSearch(m, b)) {
            var v = m.original();
            switch (stream) {
                case BOUNDS -> m.publishBounds(v, v.lower(), new BigInteger[]{ONE});
                case CUTS -> m.publishCuts(v, List.of(new CountLpLearning.Cut(row(ONE, ONE), Map.of(0, ONE), TWO)), 0, m);
                case CONFLICTS -> m.publishConflicts(v, m.domains(v),
                        List.of(new CountConflict(List.of(row(ONE.negate(), TWO.negate())))), 0, m);
            }
            long base = b.reservedBytes();
            receive(m, stream, b, 0);
            long work = b.threadTicks(), written = b.cachePreparationWork();
            for (int i = 1; i < 3; i++) receive(m, stream, b, i);
            if (b.cacheAccessWork() == 0 || written != b.cachePreparationWork() ||
                    b.threadTicks() <= work) throw new AssertionError("Receipt, replay or import charged to wrong account");
            verify(b.proofJournal(), 1);

            // The same view and solver input have no receipt in a replacement archive.
            b.proofJournal(new CountProof.Journal(1L << 20));
            receive(m, stream, b, 0);
            verify(b.proofJournal(), 1);
            long request = b.availableBytes() + b.reservedBytes() - base;
            try (var retained = b.retained(search)) {
                if (!b.tryReserveAfterCache(request)) throw new AssertionError("index prevented reclamation");
                b.release(request);
            }
            if (b.reservedBytes() != base) throw new AssertionError("retained receipt after pressure");
            receive(m, stream, b, 2);
            verify(b.proofJournal(), 2);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("reader leak");
    }

    private static void stronger(boolean late, boolean save) {
        var b = budget(save);
        var j = new CountProof.Journal(1L << 20);
        if (!late) b.proofJournal(j);
        try (var m = model(b, ONE); var other = model(b, ONE)) {
            var view = m.original();
            m.publishBounds(view, view.lower(), new BigInteger[]{ONE});
            if (late) b.proofJournal(j);
            receive(m, Stream.BOUNDS, b, 0);
            m.publishBounds(view, view.lower(), new BigInteger[]{ZERO});
            receive(m, Stream.BOUNDS, b, 1);
            receive(m, Stream.BOUNDS, b, 2);
            verify(j, 2);
            other.publishBounds(other.original(), other.original().lower(), new BigInteger[]{ZERO});
            receive(other, Stream.BOUNDS, b, 0);
            verify(j, 3);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("bound revision leaked");
    }
}
