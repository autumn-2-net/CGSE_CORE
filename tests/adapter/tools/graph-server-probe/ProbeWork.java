package org.gtlcore.test;

import org.gtlcore.gtlcore.config.ConfigHolder;

/** Keep the search and compilation ceilings fixed as the worker count varies. */
final class ProbeWork implements AutoCloseable {
    private final ConfigHolder.AEOptions options = ConfigHolder.INSTANCE.ae;
    private final boolean parallel = options.ae2GraphPlannerParallelWorkBudget;
    private final int search = options.ae2GraphPlannerMaxSteps;
    private final int compilation = options.ae2GraphCompilerMaxSteps;

    void limit(int total) {
        options.ae2GraphPlannerParallelWorkBudget = false;
        options.ae2GraphPlannerMaxSteps = total;
        options.ae2GraphCompilerMaxSteps = total;
    }

    @Override public void close() {
        options.ae2GraphPlannerParallelWorkBudget = parallel;
        options.ae2GraphPlannerMaxSteps = search;
        options.ae2GraphCompilerMaxSteps = compilation;
    }
}
