package org.cgse.core;

/** Drive the actual account operations used by the host, including widths beyond int. */
public final class HostBudgetChecks {
    private HostBudgetChecks() {}

    public static void exhaust(PlanningBudget budget, long search, long compilation, long cache) {
        if (budget.metrics().workLimitPerAccount() != search)
            throw new AssertionError("Wrong configured search limit");
        if (compilation != 0) budget.compilationCharge(compilation);
        if (search != 0) budget.charge(search);
        if (budget.compilationWork() != compilation || budget.searchWork() != search)
            throw new AssertionError("Search or compilation limit overflow");
        if ((cache > 0 && !budget.tryCacheCharge(cache)) || budget.tryCacheCharge(1) ||
                budget.cachePreparationWork() != cache || budget.searchWork() != search)
            throw new AssertionError("Cache preparation borrowed or multiplied search work");
        rejected(() -> budget.compilationCharge(1), "compilation_work", compilation);
        rejected(() -> budget.charge(1), "search_work", search);
    }

    public static void refuseSearch(PlanningBudget budget) {
        try {
            budget.charge(budget.remainingWork() + 1);
            throw new AssertionError("Primary account did not refuse search");
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT || !budget.workRejected())
                throw new AssertionError("Wrong primary limit", stop);
        }
    }

    public static void assertLimits(PlanningBudget budget, long search, long compilation, long memory) {
        if (budget.metrics().workLimitPerAccount() != search || budget.memoryLimitBytes() != memory ||
                budget.remainingCompilationWork() + budget.compilationWork() != compilation)
            throw new AssertionError("Recovery changed the configured work or memory limits");
    }

    private static void rejected(Runnable action, String name, long limit) {
        try {
            action.run();
            throw new AssertionError("Missing " + name + " cap");
        } catch (PlanningBudget.Exhausted failure) {
            if (failure.limit() != PlanningStatus.Stop.SEARCH_LIMIT ||
                    !failure.getMessage().contains(name + "=" + (limit + 1) + "/" + limit))
                throw new AssertionError("Incorrect refused work for " + name, failure);
        }
    }
}
