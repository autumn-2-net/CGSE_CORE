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
        for (var stream : Stream.values()) readers(stream);
        for (boolean late : List.of(false, true)) stronger(late);
        System.out.println("Shared fact proofs, scoped revisions, archive replacement and cache retirement passed");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 2_000_000, 0, 16L << 20, () -> false, System::nanoTime);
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

    private static void readers(Stream stream) {
        var b = budget();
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
            for (int i = 0; i < 3; i++) receive(m, stream, b, i);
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

    private static void stronger(boolean late) {
        var b = budget();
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
