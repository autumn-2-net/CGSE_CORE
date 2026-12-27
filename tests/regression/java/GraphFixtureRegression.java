package org.cgse.core;

import java.io.*;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;

/** Independent primitive-arc prefix checker; deliberately does not call SequenceSummary. */
public final class GraphFixtureRegression {
    static PlanningBudget budget(long milliseconds, long work) {
        return new PlanningBudget(milliseconds, work, work, PlanningBudget.CACHE_PREPARATION_WORK,
                256L << 20, () -> false, System::nanoTime);
    }

    static PrimitivePlanOracle.Summary summary(PlanStep step, Map<String, GraphRecipe<String>> recipes,
                                               Map<PlanStep, PrimitivePlanOracle.Summary> memo) {
        return PrimitivePlanOracle.summary(step, recipes, memo);
    }

    private static BigInteger output(GraphRecipe<String> recipe, String target) {
        BigInteger produced = BigInteger.valueOf(recipe.outputs().getOrDefault(target, 0L));
        // Returning a read-arc token does not manufacture a requested item.
        for (var slot : recipe.slots()) if (slot.reusable() && slot.key().equals(target))
            produced = produced.subtract(BigInteger.valueOf(slot.amount()));
        return produced;
    }

    /** Gross output is distinct from net change when the target is also a seed/input. */
    static BigInteger production(PlanStep step, String target, Map<String, GraphRecipe<String>> recipes,
                                 Map<PlanStep, BigInteger> memo) {
        BigInteger cached = memo.get(step);
        if (cached != null) return cached;
        BigInteger produced;
        if (step instanceof PlanStep.Batch batch) {
            var recipe = Objects.requireNonNull(recipes.get(batch.recipe()));
            produced = output(recipe, target).multiply(BigInteger.valueOf(batch.runs()));
        } else if (step instanceof PlanStep.Repeat repeat) {
            produced = production(repeat.body(), target, recipes, memo).multiply(BigInteger.valueOf(repeat.times()));
        } else {
            produced = BigInteger.ZERO;
            for (PlanStep child : ((PlanStep.Sequence) step).children())
                produced = produced.add(production(child, target, recipes, memo));
        }
        memo.put(step, produced);
        return produced;
    }

    static String string(DataInputStream input) throws IOException { return PrimitivePlanOracle.string(input); }

    static Map<String, Long> amounts(DataInputStream input) throws IOException {
        return PrimitivePlanOracle.amounts(input);
    }

    // With a shortage at the goal, a successful execution needs a first
    // payable firing and some firing with positive net goal output. Dropping
    // configuration debits and seed/force obligations only relaxes the test.
    static String negativeEvidence(String target, long amount, Map<String, Long> stock, Set<String> external,
                                   Collection<GraphRecipe<String>> primitives) {
        if (external.contains(target) || stock.getOrDefault(target, 0L) >= amount) return "pending";
        boolean starts = false, grows = false;
        for (var recipe : primitives) {
            long paid = recipe.inputs().getOrDefault(target, 0L) - recipe.configurationInputs().getOrDefault(target, 0L);
            grows |= output(recipe, target).compareTo(BigInteger.valueOf(paid)) > 0;
            if (!starts) starts = recipe.inputs().entrySet().stream().allMatch(e -> external.contains(e.getKey()) ||
                    stock.getOrDefault(e.getKey(), 0L) >= e.getValue() - recipe.configurationInputs().getOrDefault(e.getKey(), 0L));
            if (starts && grows) return "pending";
        }
        return starts ? "no_target_gain" : "no_first_firing";
    }

    /** A validated preview need not settle the original request. */
    static String review(GraphPlan<String> plan, String expected, String target, long amount,
                         boolean preserve, boolean force, Map<String, Long> stock,
                         Set<String> external, Map<String, GraphRecipe<String>> primitives) {
        return review(plan, null, expected, target, amount, preserve, force, stock, external, primitives);
    }

    /** A refill is a word for augmented stock. Only a separate, in-scope
     * publication can establish impossibility from the original inventory. */
    static String review(GraphPlan<String> plan, PlanningSnapshot<String> receipt,
                         String expected, String target, long amount, boolean preserve, boolean force,
                         Map<String, Long> stock, Set<String> external, Map<String, GraphRecipe<String>> primitives) {
        if (receipt != null) {
            if (receipt.requestedAmount() != amount)
                throw new AssertionError("Wrong publication scope");
            if (receipt.plan() != null && receipt.plan() != plan)
                throw new AssertionError("Returned a different plan from the final publication");
            if (receipt.plan() == null && (plan.feasible() || !plan.missingExact().isEmpty()))
                throw new AssertionError("Lost the verified witness publication");
            if (plan.result() == GraphPlan.Result.INFEASIBLE && !receipt.originalInfeasible())
                throw new AssertionError("Lost the original proof publication");
        }
        boolean blocked = plan.result() == GraphPlan.Result.INFEASIBLE ||
                receipt != null && receipt.originalInfeasible();
        if (blocked && (plan.feasible() || expected.equals("SAT")))
            throw new AssertionError("Contradictory original proof " + plan.result());
        if (!Set.of("SAT", "UNSAT", "UNKNOWN").contains(expected))
            throw new AssertionError("Invalid oracle " + expected);
        if (!target.equals(plan.target()) || plan.amount() != amount || plan.preserveSeeds() != preserve)
            throw new AssertionError("Result belongs to a different request");
        boolean manufactured = true;
        if (plan.feasible() || !plan.missingExact().isEmpty() ||
                plan.result() == GraphPlan.Result.MISSING_INPUT || plan.result() == GraphPlan.Result.MISSING_SEED)
            manufactured = checkWitness(plan, target, amount, force, stock, external, primitives);
        for (var option : plan.alternatives()) {
            if (!target.equals(option.target()) || option.amount() != amount || option.preserveSeeds() != preserve)
                throw new AssertionError("Alternative belongs to a different request");
            if (!option.alternatives().isEmpty()) throw new AssertionError("Recursive choice");
            manufactured &= checkWitness(option, target, amount, force, stock, external, primitives);
            if (option.feasible() && !plan.feasible()) throw new AssertionError("Lost funded alternative");
        }
        if (plan.feasible() && expected.equals("UNSAT")) throw new AssertionError("Unexpected original witness");
        if (!manufactured) return "force_pending";
        if (plan.feasible()) return "";
        if (!blocked) return "open";
        return expected.equals("UNKNOWN") ? negativeEvidence(target, amount, stock, external, primitives.values()) : "";
    }

    static boolean unresolved(String evidence) {
        return evidence.equals("open") || evidence.equals("pending") || evidence.equals("force_pending");
    }

    static String detail(String evidence) {
        return switch (evidence) {
            case "open", "" -> "";
            case "force_pending" -> "\tmanufacture=pending";
            default -> "\tnegative=" + evidence;
        };
    }

    private static boolean checkWitness(GraphPlan<String> plan, String target, long amount, boolean force,
                                     Map<String, Long> stock, Set<String> external,
                                     Map<String, GraphRecipe<String>> primitives) {
        if (plan.feasible() != plan.missingExact().isEmpty())
            throw new AssertionError("Incorrect scope of funded result " + plan.result());
        if (!plan.feasible() && !plan.conditionalPreview() && plan.result() != GraphPlan.Result.MISSING_INPUT &&
                plan.result() != GraphPlan.Result.MISSING_SEED)
            throw new AssertionError("Unverified shortage status " + plan.result());
        for (var e : plan.recipes().entrySet())
            if (!e.getValue().equals(primitives.get(e.getKey())))
                throw new AssertionError("Changed binding " + e.getKey());
        // Use only bindings actually issued with the plan. Each was
        // independently matched to the captured primitive above.
        var summary = summary(plan.steps(), plan.recipes(), new IdentityHashMap<>());
        var reservation = plan.initialExact();
        var deficit = new HashMap<String, BigInteger>();
        for (var e : reservation.entrySet()) {
            if (external.contains(e.getKey())) continue;
            var shortfall = e.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(e.getKey(), 0L)));
            if (shortfall.signum() > 0) deficit.put(e.getKey(), shortfall);
        }
        if (!deficit.equals(plan.missingExact())) throw new AssertionError("Wrong bill, expected " + deficit);
        for (var e : summary.need().entrySet())
            if (reservation.getOrDefault(e.getKey(), BigInteger.ZERO).compareTo(e.getValue()) < 0)
                throw new AssertionError("Reservation below primitive prefix " + e);
        var goals = new HashMap<String, BigInteger>();
        plan.seeds().forEach((key, value) -> goals.put(key, BigInteger.valueOf(value)));
        goals.merge(target, BigInteger.valueOf(amount), BigInteger::add);
        for (var e : goals.entrySet())
            if (reservation.getOrDefault(e.getKey(), BigInteger.ZERO)
                    .add(summary.delta().getOrDefault(e.getKey(), BigInteger.ZERO)).compareTo(e.getValue()) < 0)
                throw new AssertionError("Insufficient final inventory for delivery plus reserves " + e);
        boolean rawEmission = external.contains(target) && primitives.values().stream()
                .noneMatch(recipe -> recipe.executionOutputs().containsKey(target));
        if (!force || rawEmission) return true;
        BigInteger gain = summary.delta().getOrDefault(target, BigInteger.ZERO);
        BigInteger goal = BigInteger.valueOf(amount);
        if (gain.compareTo(goal) >= 0) return true;
        if (gain.signum() <= 0 || production(plan.steps(), target, plan.recipes(), new IdentityHashMap<>())
                .compareTo(goal) < 0)
            throw new AssertionError("Order reused existing target inventory");
        return necessaryOutput(plan, gain, goal);
    }

    // A positive net change plus a large gross output is not enough. Check that
    // no cheaper subword can deliver the same net gain with fewer gross outputs.
    private static boolean necessaryOutput(GraphPlan<String> plan, BigInteger gain, BigInteger goal) {
        var target = plan.target();
        var cap = goal.subtract(BigInteger.ONE);
        // Relax per-push configuration costs. If each affordable firing gains
        // less than gain/cap per unit of physical output, every mixture does too.
        boolean sufficient = true;
        for (var recipe : plan.recipes().values()) {
            BigInteger output = output(recipe, target);
            if (output.signum() == 0 || output.compareTo(cap) > 0) continue;
            BigInteger best = output;
            for (var slot : recipe.slots())
                if (!slot.configuration() && slot.key().equals(target))
                    best = best.subtract(BigInteger.valueOf(slot.amount()));
            if (best.multiply(cap).compareTo(output.multiply(gain)) >= 0) {
                sufficient = false;
                break;
            }
        }
        if (sufficient) return true;
        // A count vector uniquely determines inventory for fixed unit debits.
        // Only small finite boxes are enumerated here. Larger or batch-sensitive
        // boxes stay inconclusive when the ratio bound did not suffice.
        var counts = new LinkedHashMap<String, Integer>();
        if (!collect(plan.steps(), 1, counts, new int[]{MAX_CHECK_STATES})) return false;
        int cells = 1;
        for (var entry : counts.entrySet()) {
            if (plan.recipes().get(entry.getKey()).batchSensitiveInputs() ||
                    cells > MAX_CHECK_STATES / (entry.getValue() + 1)) return false;
            cells *= entry.getValue() + 1;
        }
        boolean[] reachable = new boolean[cells];
        reachable[0] = true;
        boolean pending = false;
        var start = plan.initialExact();
        BigInteger required = start.getOrDefault(target, BigInteger.ZERO).add(gain);
        for (int index = 0; index < cells; index++) if (reachable[index]) {
            var stock = new HashMap<>(start);
            BigInteger produced = BigInteger.ZERO;
            int place = 1;
            for (var e : counts.entrySet()) {
                var recipe = plan.recipes().get(e.getKey());
                int radix = e.getValue() + 1;
                BigInteger times = BigInteger.valueOf(index / place % radix);
                recipe.inputs().forEach((k, v) -> stock.merge(k, times.multiply(BigInteger.valueOf(v)).negate(), BigInteger::add));
                recipe.outputs().forEach((k, v) -> stock.merge(k, times.multiply(BigInteger.valueOf(v)), BigInteger::add));
                produced = produced.add(times.multiply(output(recipe, target)));
                place *= radix;
            }
            if (produced.compareTo(cap) > 0) continue;
            if (stock.getOrDefault(target, BigInteger.ZERO).compareTo(required) >= 0) {
                stock.merge(target, goal.negate(), BigInteger::add);
                if (plan.seeds().entrySet().stream().allMatch(e -> stock.getOrDefault(e.getKey(), BigInteger.ZERO)
                        .compareTo(BigInteger.valueOf(e.getValue())) >= 0))
                    throw new AssertionError("Redundant target turnover");
                pending = true; // Whether the extra restoration was mandatory is unknown.
                stock.merge(target, goal, BigInteger::add);
            }
            place = 1;
            for (var e : counts.entrySet()) {
                int radix = e.getValue() + 1;
                if (index / place % radix < e.getValue() && plan.recipes().get(e.getKey()).inputs().entrySet().stream()
                        .allMatch(x -> stock.getOrDefault(x.getKey(), BigInteger.ZERO).compareTo(BigInteger.valueOf(x.getValue())) >= 0))
                    reachable[index + place] = true;
                place *= radix;
            }
        }
        return !pending;
    }

    // Only the test oracle stops here. A cutoff must never be counted as a pass.
    private static final int MAX_CHECK_STATES = 1 << 14;

    private static boolean collect(PlanStep step, int copies, Map<String, Integer> counts, int[] visits) {
        if (--visits[0] < 0) return false;
        if (step instanceof PlanStep.Batch batch) {
            if (batch.runs() == 0) return true;
            if (batch.runs() > MAX_CHECK_STATES / copies) return false;
            return counts.merge(batch.recipe(), copies * (int) batch.runs(), Integer::sum) < MAX_CHECK_STATES;
        }
        if (step instanceof PlanStep.Repeat repeat)
            return repeat.times() == 0 || repeat.times() <= MAX_CHECK_STATES / copies &&
                    collect(repeat.body(), copies * (int) repeat.times(), counts, visits);
        for (var child : ((PlanStep.Sequence) step).children()) if (!collect(child, copies, counts, visits)) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        int passed = 0, unresolved = 0, incompleteArchives = 0;
        try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))) {
            int cases = input.readInt();
            for (int index = 0; index < cases; index++) {
                String name = string(input), target = string(input);
                long amount = input.readLong();
                String truth = string(input);
                Map<String, Long> stock = amounts(input);
                List<GraphRecipe<String>> recipes = new ArrayList<>();
                Map<String, GraphRecipe<String>> primitives = new LinkedHashMap<>();
                for (int remaining = input.readInt(); remaining > 0; remaining--) {
                    String id = string(input);
                    Map<String, Long> in = amounts(input), out = amounts(input);
                    var recipe = new GraphRecipe<>(id, id, in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
                    recipes.add(recipe);
                    if (primitives.put(id, recipe) != null) throw new AssertionError(name + ": duplicate primitive " + id);
                }
                PlanningBudget budget = budget(Long.parseLong(args[1]), Long.parseLong(args[2]));
                CountProof.Journal journal = args.length > 3 ? new CountProof.Journal(16L << 20) : null;
                if (journal != null) budget.proofJournal(journal);
                long start = System.nanoTime();
                var work = new GraphPlanner<>(new GraphCompiler<>(recipes)).begin(target, amount, stock, false, true, budget);
                GraphPlan<String> plan = PlanRetention.solve(work, budget);
                if (budget.reservedBytes() != 0) throw new AssertionError(name + " retained memory");
                String evidence = review(plan, work.latest(), truth, target, amount, false, true, stock, Set.of(), primitives);
                if (journal != null) {
                    var file = Path.of(args[3]).resolve(name.replaceAll("[^A-Za-z0-9_-]", "_") + ".cgp");
                    journal.write(file);
                    var checks = CountProof.checkEntries(CountProof.read(file), 20_000_000, null);
                    System.out.println("LOCAL " + name + " " + checks);
                    if (checks.invalid() > 0) throw new AssertionError(name + " invalid proof");
                    if (checks.incomplete() > 0 || checks.truncated()) incompleteArchives++;
                }
                if (unresolved(evidence)) {
                    unresolved++;
                    System.out.println(name + "\tUNRESOLVED\t" + plan.result() + "\twork=" + budget.nodes() +
                            detail(evidence));
                    continue;
                }
                passed++;
                System.out.println(name + "\t" + plan.result() + "\tms=" + (System.nanoTime() - start) / 1e6 + "\twork=" + budget.nodes() +
                        detail(evidence));
            }
            if (input.read() != -1) throw new AssertionError("Trailing fixture bytes");
        }
        System.out.println("SUMMARY validated=" + passed + " unresolved=" + unresolved);
        if (incompleteArchives != 0) System.out.println("INCOMPLETE_ARCHIVES " + incompleteArchives);
        if (unresolved != 0 || incompleteArchives != 0) System.exit(2);
    }
}
