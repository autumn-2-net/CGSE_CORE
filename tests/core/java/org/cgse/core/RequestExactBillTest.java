// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** The public request owns a verified bill before deciding whether to try a smaller quantity. */
public final class RequestExactBillTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"fixed", "full", "bounded", "acyclic",
                "fallback", "less", "capture"} : args) {
            run(mode, 1);
            run(mode, Long.MAX_VALUE);
        }
    }

    private static void run(String mode, long unit) {
          var raw = "raw";
          var goal = "goal";
          var r = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(raw, unit)), Map.of(goal, 1L));
        var compiler = new GraphCompiler<>(List.of(r));
        boolean fallback = mode.equals("fallback"), less = mode.equals("less");
        boolean bounded = mode.equals("bounded") || mode.equals("fixed") || less;
        boolean acyclic = mode.equals("acyclic");
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false,
                System::nanoTime);
        Map<String, Long> stock = less ? Map.of(raw, unit) : Map.of();
        var request = new RequestPlanningWork<>(compiler, goal, 2, stock, Set.of(), null, false,
                !mode.equals("fixed"), "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, fallback, bounded,
                b, () -> false, ignored -> {});
        try {
            if (acyclic) request.graphMode(GraphMode.ACYCLIC);
            if (mode.equals("capture")) {
                var item = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(raw, unit), null, false);
                var recipe = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(item))),
                        List.of(new CapturedRecipe.Amount<>(goal, 1L)), false, false);
                request.capturedCatalog(new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe))));
            }
            try {
                if (fallback) request.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                else while (!request.advance(null)) {}
            } finally {
            }
            var answer = request.result();
            if (answer == null || !goal.equals(answer.target()) || request.fallbackMode() != fallback)
                throw new AssertionError("missing request result");
            if (less) {
                if (!answer.status().executable() || answer.amount() != 1 || answer.status().plan() != PlanningStatus.Plan.FUNDED)
                    throw new AssertionError("wrong smaller order");
            } else {
                if (answer.amount() != 2 || !answer.missingExact().equals(Map.of(raw, BigInteger.valueOf(unit).shiftLeft(1))))
                    throw new AssertionError("lost exact bill");
                  long presented = unit == Long.MAX_VALUE ? Long.MAX_VALUE : 2;
                  if (!answer.missing().equals(Map.of(raw, presented)))
                      throw new AssertionError("wrong bounded view " + answer.missing());
                if ((bounded || acyclic || fallback) && !answer.status().conditionalPreview())
                    throw new AssertionError("restricted bill was promoted to a global proof");
            }
            var retained = request.latest().plan();
              if (retained == null || retained.amount() != answer.amount() ||
                      !retained.missingExact().equals(answer.missingExact()))
                  throw new AssertionError("published request lost the exact amount");
              var funded = answer.status().executable() ? answer : answer.fundedForVerification();
            PlanVerifier.verify(funded);
            if (unit == Long.MAX_VALUE && !answer.status().executable()) {
                  try {
                      PlanVerifier.verifyRuntimeInventory(funded);
                      throw new AssertionError("wide stock was silently narrowed");
                  } catch (ArithmeticException expected) {
                      // The finite runtime inventory cannot represent the full exact bill.
                  }
              } else PlanVerifier.verifyRuntimeInventory(funded);
            if (request.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT)) != answer)
                throw new AssertionError("result replaced after publication");
        } finally {
            request.close();
            if (b.reservedBytes() != 0) throw new AssertionError("budget leak");
        }
    }
}
