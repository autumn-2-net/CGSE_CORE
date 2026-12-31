// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Compare exactly the same fatal signal before/after crossing standard future wrappers. */
public final class JitWrappedExitTest {
    private final Throwable fatal;
    private final String mode;
    private int faults;

    private JitWrappedExitTest(String mode) {
        this.mode = mode;
        fatal = mode.contains("Cancel") ? new java.util.concurrent.CancellationException() :
                mode.contains("Conflict") ? new PlanChannel.Conflict() : new LinkageError("service unloaded");
    }
    private boolean fail() {
        faults++;
        if (mode.endsWith("Reject")) throw new RejectedExecutionException(new CompletionException(fatal));
        if (mode.endsWith("Wrap")) throw new CompletionException(new ExecutionException(fatal));
        if (fatal instanceof Error error) throw error;
        throw (RuntimeException) fatal;
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GraphRecipe<String> recipe(String name, String input, String output) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }

    private void template() {
        var bindings = new HashMap<String, GraphRecipe<String>>() {
            @Override public GraphRecipe<String> get(Object key) {
                if (mode.startsWith("body")) fail();
                return super.get(key);
            }
        };
        bindings.put("a", recipe("a", "x", "y"));
        bindings.put("b", recipe("b", "y", "x"));
        boolean wide = mode.startsWith("next");
        var body = new ArrayList<PlanStep>();
        // As in JitRetirementAndFaultTest, force more than one 2048-operation factorization slice.
        for (int i = 0; i < (wide ? 2048 : 1); i++) {
            body.add(new PlanStep.Batch("a", 1));
            body.add(new PlanStep.Batch("b", 1));
        }
        var tasks = new ArrayDeque<Runnable>();
        var opt = new JitOptimizer<>(bindings);
        var slot = opt.register(new PlanStep.Sequence(body), wide ? 4 : 0);
        Executor executor = mode.startsWith("submit") ? task -> fail() : tasks::addLast;
        try {
            opt.request(executor, 0, true, true, task -> fail());
            if (!tasks.isEmpty()) tasks.removeFirst().run();
        } finally {
            try {
                opt.onPoll();
                var bytes = opt.diagnostics().residentBytes();
                System.out.println(mode + " failures=" + opt.metrics().failed() + " resident=" + bytes);
                check(bytes == 0 && opt.metrics().failed() == 1, "stranded or retried a fatal template");
            } finally {
                opt.retire(slot);
            }
        }
    }

    private void shadow() {
        var r = new JitShadowPlanner.Route(new int[0], 0, new int[0], 0, 3L, false);
        var planner = new JitShadowPlanner(new JitShadowPlanner.Network(new JitShadowPlanner.Route[]{r}, 0, false));
        try {
            planner.pump(Runnable::run, null, 0, false);
            check(planner.observe(0, 4, 3, 0, 0), "initial sample");
            planner.pump(task -> fail(), null, 1, true);
        } finally {
            try {
                System.out.println(mode + " failures=" + planner.failures + " resident=" + planner.residentBytes());
                check(planner.residentBytes() == 0 && planner.failures == 1, "shadow retained failed state");
            } finally {
                planner.disable();
            }
        }
    }

    private void run() {
        Throwable seen = null;
        try {
            if (mode.startsWith("shadow")) shadow();
            else template();
        } catch (RuntimeException | Error failure) {
            seen = failure;
            while ((seen instanceof CompletionException || seen instanceof ExecutionException) && seen.getCause() != null)
                seen = seen.getCause();
        }
        if (faults != 1 || seen != fatal) throw new AssertionError(mode + " lost hard signal, fired=" + faults, seen);
    }

    public static void main(String[] args) {
        if (args.length > 0) {
            for (String mode : args) new JitWrappedExitTest(mode).run();
            return;
        }
        for (var point : List.of("submit", "body", "next", "shadow"))
            for (var signal : List.of("", "Cancel", "Conflict"))
                for (var wrapper : List.of("", "Wrap", "Reject"))
                    new JitWrappedExitTest(point + signal + wrapper).run();
    }
}
