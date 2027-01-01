// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;

/** Solve only the suffix boundary, then restore a program over original recipe IDs. */
final class CountShellSearch<K> implements CountShellCompilation.Proposal {

    private final RecipeCountModel<K> original;
    private final CountShellCompilation<K> compilation;
    private final PlanningBudget budget;
    private RecipeCountModel<K> residual;
    private RecipeCountModel.Shell<K> building;
    private AlgorithmRequests.Handle<BigInteger[]> search;
    private CountSchedule<K> scheduling;
    private BigInteger[] candidate, counts;
    private PlanStep witness;
    private boolean complete;

    CountShellSearch(RecipeCountModel<K> original, CountShellCompilation<K> compilation) {
        this.original = original;
        this.compilation = compilation;
        budget = original.budget;
    }

    private boolean compile() {
        if (building == null) building = new RecipeCountModel.Shell<>(original, compilation);
        if (!building.step()) return false;
        residual = building.take();
        building.close();
        building = null;
        if (residual == null) return finish();
        residual.verificationRecipes = original.verificationRecipes;
        residual.graphMode = original.graphMode;
        residual.verificationExcluded = original.verificationExcluded;
        budget.note("count_shell_kernel", "variables=" + original.recipes.size() + "->" + residual.recipes.size() +
                "; rows=" + original.constraints.size() + "->" + residual.constraints.size());
        BigInteger[] lower = new BigInteger[residual.recipes.size()];
        Arrays.fill(lower, BigInteger.ZERO);
        search = budget.requests.request(CountRequests.quick(residual.constraints, lower,
                new BigInteger[lower.length], budget));
        return false;
    }

    @Override public boolean step() {
        if (complete) return true;
        try {
            return advance();
        } catch (ExactRational.PrecisionLimit limit) {
            // This is only a candidate view. A local arithmetic limit must
            // leave the original search available, just like a missing witness.
            counts = null;
            witness = null;
            return finish();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private boolean advance() {
        if (residual == null) return compile();
        budget.charge(1);
        if (search != null) {
            if (!search.step()) return false;
            candidate = search.result();
            search.close();
            search = null;
            if (candidate == null) return finish();
            if (budget.yieldRequested()) return false;
        }
        if (candidate != null) {
            if (counts == null) {
                counts = compilation.restoreAndCheck(original, candidate);
                if (counts == null) return finish();
                if (budget.yieldRequested()) return false;
            }
            if (candidate.length == 0) {
                witness = compilation.lift(original, new PlanStep.Sequence(List.of()), counts);
                return finish();
            }
            scheduling = new CountSchedule<>(residual, candidate, budget);
            candidate = null;
            return false;
        }
        if (scheduling.result() == null) {
            if (!scheduling.step()) return false;
            if (scheduling.result() == CountSchedule.Result.WITNESS && budget.yieldRequested()) return false;
        }
        if (scheduling.result() == CountSchedule.Result.WITNESS)
            witness = compilation.lift(original, scheduling.witness(), counts);
        return finish();
    }

    private boolean finish() {
        // The checked full vector and word belong to the shell owner. Its
        // next branch needs neither the residual model nor the search arena.
        close();
        return true;
    }

    @Override public BigInteger[] counts() {
        return witness == null ? null : counts;
    }

    @Override public PlanStep witness() {
        return witness;
    }

    @Override
    public void close() {
        complete = true;
        if (building != null) building.close();
        building = null;
        candidate = null;
        if (witness == null) counts = null;
        if (search != null) search.close();
        search = null;
        if (scheduling != null) scheduling.close();
        scheduling = null;
        if (residual != null) residual.close();
        residual = null;
    }
}
