/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Standalone seeded simulation comparing {@link IncrementalPlacementStrategy} against {@link
 * FullGreedyPlacementStrategy} across realistic tenant counts, single and mixed-RF multi-zone
 * topologies, scale changes, share increases, and tenant additions.
 */
public final class PlacementSimulationMain {

  private static final int[] TENANT_COUNTS = {10, 20, 50, 100};
  private static final List<TopologySpec> TOPOLOGIES =
      List.of(
          new TopologySpec("single-9x3", List.of(new ZoneSpec("zone-a", 9, 3))),
          new TopologySpec("single-24x3", List.of(new ZoneSpec("zone-a", 24, 3))),
          new TopologySpec(
              "mixed-16x2+8x1",
              List.of(new ZoneSpec("zone-a", 16, 2), new ZoneSpec("zone-b", 8, 1))),
          new TopologySpec(
              "mixed-15x2+9x1",
              List.of(new ZoneSpec("zone-a", 15, 2), new ZoneSpec("zone-b", 9, 1))));

  private final FullGreedyPlacementStrategy fullGreedy = new FullGreedyPlacementStrategy();
  private final IncrementalPlacementStrategy incremental = new IncrementalPlacementStrategy();

  private PlacementSimulationMain() {}

  public static void main(final String[] args) {
    long baseSeed = 42L;
    int trials = 50;
    for (final String arg : args) {
      if (arg.startsWith("--seed=")) {
        baseSeed = Long.parseLong(arg.substring("--seed=".length()));
      } else if (arg.startsWith("--trials=")) {
        trials = Integer.parseInt(arg.substring("--trials=".length()));
      }
    }
    final var simulation = new PlacementSimulationMain();
    if (List.of(args).contains("--profile")) {
      for (final int tenants : new int[] {50, 100, 500}) {
        simulation.profile(baseSeed, trials, tenants, 10);
        simulation.profile(baseSeed, trials, tenants, 8);
      }
    } else {
      simulation.runAll(baseSeed, trials);
    }
  }

  private void profile(final long seed, final int trials, final int tenants, final int target) {
    final var bean =
        java.lang.management.ManagementFactory.getPlatformMXBean(
            com.sun.management.ThreadMXBean.class);
    final var workload = PlacementWorkload.generate(new Random(seed), tenants);
    final var initial =
        buildSequentialInitialZones(TOPOLOGIES.getFirst(), workload, 0.80).getFirst();
    final var desired =
        new DesiredZone(
            zonedBrokers("zone-a", target),
            initial.capacity(),
            3,
            workload.shares(),
            workload.partitions());
    final long[] times = new long[trials];
    long bytes = 0;
    final var result = incremental.planWithStats(initial.state(), desired);
    for (int i = -10; i < trials; i++) {
      final long before = bean.getCurrentThreadAllocatedBytes();
      final long start = System.nanoTime();
      final var plan = incremental.planWithStats(initial.state(), desired);
      final long elapsed = System.nanoTime() - start;
      final long allocated = bean.getCurrentThreadAllocatedBytes() - before;
      if (i >= 0) {
        times[i] = elapsed;
        bytes += allocated;
      }
      if (!result.equals(plan)) {
        throw new IllegalStateException("Non-deterministic placement");
      }
    }
    java.util.Arrays.sort(times);
    System.out.printf(
        Locale.ROOT,
        "%d tenants 9->%d: eval=%d capped=%b copies=%d median=%.3fms p95=%.3fms allocated=%.2f MiB%n",
        tenants,
        target,
        result.candidateEvaluations(),
        result.budgetExhausted(),
        result.placement().copiedReplicasFrom(initial.state().placement()),
        times[trials / 2] / 1e6,
        times[(int) Math.ceil(0.95 * trials) - 1] / 1e6,
        bytes / (1048576.0 * trials));
  }

  private void runAll(final long baseSeed, final int trials) {
    System.out.printf(
        Locale.ROOT,
        "Placement Simulation (baseSeed=%d, trials=%d, candidateBudget=%d)%n%n",
        baseSeed,
        trials,
        IncrementalPlacementStrategy.DEFAULT_MAX_CANDIDATE_EVALUATIONS);

    printHeader("SCALE-OUT (+1 broker/zone, ~90% util)");
    runForAllConfigs(
        baseSeed,
        trials,
        (topology, tenants, rng, acc) -> runScaleOutTrial(topology, tenants, 1, 0.90, rng, acc));

    printHeader("MULTI-BROKER SCALE-OUT (+3 brokers/zone, low ~3% util)");
    runForAllConfigs(
        baseSeed + 10_000L,
        trials,
        (topology, tenants, rng, acc) -> runScaleOutTrial(topology, tenants, 3, 0.03, rng, acc));

    printHeader("BROKER REMOVAL (-1 broker/zone, ~80% util)");
    runForAllConfigs(
        baseSeed + 20_000L,
        trials,
        (topology, tenants, rng, acc) ->
            runBrokerRemovalTrial(topology, tenants, 1, 0.80, rng, acc));

    printHeader("SHARE CHANGE (2x share on random tenant, overloaded trials at ~90% util)");
    runForAllConfigs(
        baseSeed + 30_000L,
        trials,
        (topology, tenants, rng, acc) -> runShareChangeTrial(topology, tenants, 0.90, rng, acc));

    printHeader("TENANT ADD (+1 tenant at ~85% util)");
    runForAllConfigs(
        baseSeed + 40_000L,
        trials,
        (topology, tenants, rng, acc) -> runTenantAddTrial(topology, tenants, 0.85, rng, acc));
  }

  private void runForAllConfigs(final long seedOffset, final int trials, final TrialRunner runner) {
    for (final int tenants : TENANT_COUNTS) {
      for (final TopologySpec topology : TOPOLOGIES) {
        final var stats = runSuite(seedOffset, trials, topology, tenants, runner);
        printRow(topology.name(), tenants, stats);
      }
    }
    System.out.println();
  }

  private SuiteStats runSuite(
      final long seedOffset,
      final int trials,
      final TopologySpec topology,
      final int tenants,
      final TrialRunner runner) {
    final var acc = new StatsAccumulator();
    for (int i = 0; i < trials; i++) {
      final var rng =
          new Random(seedOffset + i * 31L + tenants * 997L + topology.name().hashCode());
      runner.run(topology, tenants, rng, acc);
    }
    return acc.finish();
  }

  private void runScaleOutTrial(
      final TopologySpec topology,
      final int tenants,
      final int addedPerZone,
      final double targetUtil,
      final Random rng,
      final StatsAccumulator acc) {
    final var workload = PlacementWorkload.generate(rng, tenants);
    final var initialZones = buildSequentialInitialZones(topology, workload, targetUtil);
    final var desiredZones = new ArrayList<DesiredZone>(topology.zones().size());
    for (int i = 0; i < topology.zones().size(); i++) {
      final ZoneSpec spec = topology.zones().get(i);
      final ZoneInstance initial = initialZones.get(i);
      desiredZones.add(
          new DesiredZone(
              zonedBrokers(spec.name(), spec.brokers() + addedPerZone),
              initial.capacity(),
              spec.rf(),
              workload.shares(),
              workload.partitions()));
    }
    evaluateMultiZoneTransition(initialZones, desiredZones, null, acc);
  }

  private void runBrokerRemovalTrial(
      final TopologySpec topology,
      final int tenants,
      final int removedPerZone,
      final double targetUtil,
      final Random rng,
      final StatsAccumulator acc) {
    final var workload = PlacementWorkload.generate(rng, tenants);
    final var initialZones = buildSequentialInitialZones(topology, workload, targetUtil);
    final var desiredZones = new ArrayList<DesiredZone>(topology.zones().size());
    for (int i = 0; i < topology.zones().size(); i++) {
      final ZoneSpec spec = topology.zones().get(i);
      final ZoneInstance initial = initialZones.get(i);
      desiredZones.add(
          new DesiredZone(
              zonedBrokers(spec.name(), spec.brokers() - removedPerZone),
              initial.capacity(),
              spec.rf(),
              workload.shares(),
              workload.partitions()));
    }
    evaluateMultiZoneTransition(initialZones, desiredZones, null, acc);
  }

  private void runShareChangeTrial(
      final TopologySpec topology,
      final int tenants,
      final double targetUtil,
      final Random rng,
      final StatsAccumulator acc) {
    final var workload = PlacementWorkload.generate(rng, tenants);
    final var initialZones = buildSequentialInitialZones(topology, workload, targetUtil);
    final String changedTenant = "t" + rng.nextInt(tenants);
    final var updatedShares = workload.doubledShare(changedTenant);

    boolean overloaded = false;
    final var desiredZones = new ArrayList<DesiredZone>(topology.zones().size());
    for (int i = 0; i < topology.zones().size(); i++) {
      final ZoneSpec spec = topology.zones().get(i);
      final ZoneInstance initial = initialZones.get(i);
      final var desired =
          new DesiredZone(
              initial.state().brokers(),
              initial.capacity(),
              spec.rf(),
              updatedShares,
              workload.partitions());
      final var loadsAfterChange =
          PlacementSupport.computeLoads(
              desired.brokers(), initial.state().placement().assignments(), desired);
      if (PlacementSupport.maxLoad(loadsAfterChange) > initial.capacity()) {
        overloaded = true;
      }
      desiredZones.add(desired);
    }
    if (!overloaded) {
      return;
    }
    evaluateMultiZoneTransition(initialZones, desiredZones, changedTenant, acc);
  }

  private void runTenantAddTrial(
      final TopologySpec topology,
      final int tenants,
      final double targetUtil,
      final Random rng,
      final StatsAccumulator acc) {
    final var workload = PlacementWorkload.generate(rng, tenants);
    final var initialZones = buildSequentialInitialZones(topology, workload, targetUtil);
    final String newTenant = "t" + tenants;
    final var updated = workload.addTenants(rng, 1);
    final var desiredZones = new ArrayList<DesiredZone>(topology.zones().size());
    for (int i = 0; i < topology.zones().size(); i++) {
      final ZoneSpec spec = topology.zones().get(i);
      final ZoneInstance initial = initialZones.get(i);
      desiredZones.add(
          new DesiredZone(
              initial.state().brokers(),
              initial.capacity(),
              spec.rf(),
              updated.shares(),
              updated.partitions()));
    }
    evaluateMultiZoneTransition(initialZones, desiredZones, newTenant, acc);
  }

  private void evaluateMultiZoneTransition(
      final List<ZoneInstance> initialZones,
      final List<DesiredZone> desiredZones,
      final @Nullable String focusTenant,
      final StatsAccumulator acc) {
    acc.trials++;
    final var incOutcomes = new ArrayList<IncrementalPlacementStrategy.PlanResult>();
    final var fullTargets = new ArrayList<ZonePlacement>();

    boolean incFailed = false;
    for (int i = 0; i < initialZones.size(); i++) {
      try {
        final var result =
            incremental.planWithStats(initialZones.get(i).state(), desiredZones.get(i));
        PlacementSupport.verifyTargetInvariants(result.placement(), desiredZones.get(i));
        incOutcomes.add(result);
      } catch (final InfeasiblePlacementException e) {
        incFailed = true;
        if (e.reason() == InfeasiblePlacementException.Reason.SEARCH_EXHAUSTED) {
          acc.budgetHits++;
        }
        break;
      }
    }

    boolean fullFailed = false;
    for (int i = 0; i < initialZones.size(); i++) {
      try {
        final var target = fullGreedy.plan(initialZones.get(i).state(), desiredZones.get(i));
        PlacementSupport.verifyTargetInvariants(target, desiredZones.get(i));
        fullTargets.add(target);
      } catch (final InfeasiblePlacementException e) {
        fullFailed = true;
        break;
      }
    }

    if (incFailed) {
      acc.incFailures++;
    } else {
      recordIncrementalMetrics(initialZones, desiredZones, incOutcomes, focusTenant, acc);
    }
    if (fullFailed) {
      acc.fullFailures++;
    } else {
      recordFullMetrics(initialZones, desiredZones, fullTargets, acc);
    }
  }

  private static void recordIncrementalMetrics(
      final List<ZoneInstance> initialZones,
      final List<DesiredZone> desiredZones,
      final List<IncrementalPlacementStrategy.PlanResult> results,
      final @Nullable String focusTenant,
      final StatsAccumulator acc) {
    acc.incSuccesses++;
    int copies = 0;
    int unrelatedCopies = 0;
    final var unrelatedTenants = new LinkedHashSet<String>();
    double maxPeakPct = 0.0;
    double maxSpreadSd = 0.0;
    long evals = 0L;
    boolean exhausted = false;
    boolean fallback = false;
    boolean uncovered = false;

    for (int i = 0; i < results.size(); i++) {
      final ZonePlacement oldPlacement = initialZones.get(i).state().placement();
      final DesiredZone desired = desiredZones.get(i);
      final var result = results.get(i);
      final ZonePlacement target = result.placement();
      evals += result.candidateEvaluations();
      exhausted |= result.budgetExhausted();
      fallback |= result.usedFullFallback();

      final var copyStats = countCopies(oldPlacement, target, focusTenant);
      copies += copyStats.totalCopies();
      unrelatedCopies += copyStats.unrelatedCopies();
      unrelatedTenants.addAll(copyStats.unrelatedTenants());

      final var loads =
          PlacementSupport.computeLoads(desired.brokers(), target.assignments(), desired);
      maxPeakPct =
          Math.max(
              maxPeakPct, PlacementSupport.peakUtilizationPct(loads, desired.brokerCapacity()));
      maxSpreadSd =
          Math.max(
              maxSpreadSd, PlacementSupport.utilizationStdDevPct(loads, desired.brokerCapacity()));
      if (PlacementSupport.nonEmptyBrokerCount(loads)
          < PlacementSupport.requiredPopulatedBrokers(desired)) {
        uncovered = true;
      }
    }

    acc.incCopiesSum += copies;
    acc.unrelatedCopiesSum += unrelatedCopies;
    acc.unrelatedTenantsSum += unrelatedTenants.size();
    acc.incPeakSum += maxPeakPct;
    acc.incSpreadSum += maxSpreadSd;
    acc.evalsSum += evals;
    if (exhausted) {
      acc.budgetHits++;
    }
    if (fallback) {
      acc.fullFallbacks++;
    }
    if (uncovered) {
      acc.uncoveredTrials++;
    }
  }

  private static void recordFullMetrics(
      final List<ZoneInstance> initialZones,
      final List<DesiredZone> desiredZones,
      final List<ZonePlacement> targets,
      final StatsAccumulator acc) {
    acc.fullSuccesses++;
    int copies = 0;
    double maxPeakPct = 0.0;
    double maxSpreadSd = 0.0;
    for (int i = 0; i < targets.size(); i++) {
      final ZonePlacement oldPlacement = initialZones.get(i).state().placement();
      final DesiredZone desired = desiredZones.get(i);
      final ZonePlacement target = targets.get(i);
      copies += target.copiedReplicasFrom(oldPlacement);
      final var loads =
          PlacementSupport.computeLoads(desired.brokers(), target.assignments(), desired);
      maxPeakPct =
          Math.max(
              maxPeakPct, PlacementSupport.peakUtilizationPct(loads, desired.brokerCapacity()));
      maxSpreadSd =
          Math.max(
              maxSpreadSd, PlacementSupport.utilizationStdDevPct(loads, desired.brokerCapacity()));
    }
    acc.fullCopiesSum += copies;
    acc.fullPeakSum += maxPeakPct;
    acc.fullSpreadSum += maxSpreadSd;
  }

  private static CopyStats countCopies(
      final ZonePlacement previous,
      final ZonePlacement target,
      final @Nullable String focusTenant) {
    int total = 0;
    int unrelated = 0;
    final var unrelatedTenants = new LinkedHashSet<String>();
    for (final var entry : target.assignments().entrySet()) {
      final PartitionId partitionId = entry.getKey();
      final Set<MemberId> oldHosts = previous.hostsOf(partitionId);
      final int added = countAddedHosts(oldHosts, entry.getValue());
      total += added;
      if (added > 0 && focusTenant != null && !focusTenant.equals(partitionId.group())) {
        unrelated += added;
        unrelatedTenants.add(partitionId.group());
      }
    }
    return new CopyStats(total, unrelated, unrelatedTenants);
  }

  private static int countAddedHosts(final Set<MemberId> oldHosts, final Set<MemberId> newHosts) {
    int count = 0;
    for (final MemberId host : newHosts) {
      if (!oldHosts.contains(host)) {
        count++;
      }
    }
    return count;
  }

  private List<ZoneInstance> buildSequentialInitialZones(
      final TopologySpec topology, final PlacementWorkload workload, final double targetUtil) {
    // Build initial zones via sequential tenant adds (realistic drifted baseline, as in the
    // Python simulations), then set capacity uniformly across zones to hit targetUtil.
    final var placements = new ArrayList<ZonePlacement>(topology.zones().size());
    final var brokerSets = new ArrayList<Set<MemberId>>(topology.zones().size());
    long capacity = 1L;

    for (final ZoneSpec spec : topology.zones()) {
      final Set<MemberId> brokers = zonedBrokers(spec.name(), spec.brokers());
      final ZonePlacement placement = workload.placeSequentially(incremental, brokers, spec.rf());
      final var desiredUnbounded =
          new DesiredZone(
              brokers, Long.MAX_VALUE / 4L, spec.rf(), workload.shares(), workload.partitions());
      final var loads =
          PlacementSupport.computeLoads(brokers, placement.assignments(), desiredUnbounded);
      final long peak = PlacementSupport.maxLoad(loads);
      final long totalLoad = loads.values().stream().mapToLong(Long::longValue).sum();
      final long utilCap = (long) Math.ceil(totalLoad / (targetUtil * spec.brokers()));
      capacity = Math.max(capacity, Math.max(peak, utilCap));
      placements.add(placement);
      brokerSets.add(brokers);
    }

    final var instances = new ArrayList<ZoneInstance>(topology.zones().size());
    for (int i = 0; i < topology.zones().size(); i++) {
      final var state = new ZoneState(brokerSets.get(i), workload.shares(), placements.get(i));
      instances.add(new ZoneInstance(state, capacity));
    }
    return instances;
  }

  private static Set<MemberId> zonedBrokers(final String zone, final int count) {
    final var set = new LinkedHashSet<MemberId>(count);
    for (int i = 0; i < count; i++) {
      set.add(MemberId.from(zone, i));
    }
    return set;
  }

  private static void printHeader(final String title) {
    System.out.println("=== " + title + " ===");
    System.out.printf(
        Locale.ROOT,
        "%-15s %4s %5s | %8s %8s | %7s %7s | %6s %6s | %6s %6s | %5s %5s %5s | %7s %4s %4s%n",
        "topology",
        "tnts",
        "runs",
        "incCpy",
        "fullCpy",
        "unrCpy",
        "unrTnt",
        "incPk%",
        "fulPk%",
        "incSD",
        "fulSD",
        "uncov",
        "incFl",
        "fulFl",
        "avgEval",
        "cap",
        "fbk");
  }

  private static void printRow(final String topology, final int tenants, final SuiteStats stats) {
    System.out.printf(
        Locale.ROOT,
        "%-15s %4d %5d | %8.2f %8.2f | %7.2f %7.2f | %6.2f %6.2f | %6.2f %6.2f"
            + " | %5d %5d %5d | %7.0f %4d %4d%n",
        topology,
        tenants,
        stats.trials(),
        stats.meanIncCopies(),
        stats.meanFullCopies(),
        stats.meanUnrelatedCopies(),
        stats.meanUnrelatedTenants(),
        stats.meanIncPeakPct(),
        stats.meanFullPeakPct(),
        stats.meanIncSpreadSd(),
        stats.meanFullSpreadSd(),
        stats.uncoveredTrials(),
        stats.incFailures(),
        stats.fullFailures(),
        stats.meanEvals(),
        stats.budgetHits(),
        stats.fullFallbacks());
  }

  @FunctionalInterface
  private interface TrialRunner {
    void run(TopologySpec topology, int tenants, Random rng, StatsAccumulator acc);
  }

  private record ZoneSpec(String name, int brokers, int rf) {}

  private record TopologySpec(String name, List<ZoneSpec> zones) {}

  private record ZoneInstance(ZoneState state, long capacity) {}

  private record CopyStats(int totalCopies, int unrelatedCopies, Set<String> unrelatedTenants) {}

  private record SuiteStats(
      int trials,
      double meanIncCopies,
      double meanFullCopies,
      double meanUnrelatedCopies,
      double meanUnrelatedTenants,
      double meanIncPeakPct,
      double meanFullPeakPct,
      double meanIncSpreadSd,
      double meanFullSpreadSd,
      int uncoveredTrials,
      int incFailures,
      int fullFailures,
      double meanEvals,
      int budgetHits,
      int fullFallbacks) {}

  private static final class StatsAccumulator {

    private int trials;
    private int incSuccesses;
    private int fullSuccesses;
    private int incFailures;
    private int fullFailures;
    private int uncoveredTrials;
    private int budgetHits;
    private int fullFallbacks;
    private double incCopiesSum;
    private double fullCopiesSum;
    private double unrelatedCopiesSum;
    private double unrelatedTenantsSum;
    private double incPeakSum;
    private double fullPeakSum;
    private double incSpreadSum;
    private double fullSpreadSum;
    private double evalsSum;

    private SuiteStats finish() {
      return new SuiteStats(
          trials,
          avg(incCopiesSum, incSuccesses),
          avg(fullCopiesSum, fullSuccesses),
          avg(unrelatedCopiesSum, incSuccesses),
          avg(unrelatedTenantsSum, incSuccesses),
          avg(incPeakSum, incSuccesses),
          avg(fullPeakSum, fullSuccesses),
          avg(incSpreadSum, incSuccesses),
          avg(fullSpreadSum, fullSuccesses),
          uncoveredTrials,
          incFailures,
          fullFailures,
          avg(evalsSum, incSuccesses),
          budgetHits,
          fullFallbacks);
    }

    private static double avg(final double sum, final int count) {
      return count == 0 ? 0.0 : sum / count;
    }
  }
}
