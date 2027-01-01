/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import com.sun.management.ThreadMXBean;
import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.dynamic.config.impl.placement.IncrementalPlacementStrategy.Tolerance;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Standalone seeded simulation comparing {@link IncrementalPlacementStrategy} against its
 * from-scratch placement across realistic tenant counts, single and mixed-RF multi-zone topologies,
 * scale changes, share increases, and tenant additions.
 */
public final class PlacementSimulationMain {

  private static final int[] TENANT_COUNTS = {10, 20, 50, 100};
  private static final List<TopologySpec> TOPOLOGIES =
      List.of(
          new TopologySpec("single-3x3", List.of(new ZoneSpec("zone-a", 3, 3))),
          new TopologySpec("single-6x3", List.of(new ZoneSpec("zone-a", 6, 3))),
          new TopologySpec("single-9x3", List.of(new ZoneSpec("zone-a", 9, 3))),
          new TopologySpec("single-24x3", List.of(new ZoneSpec("zone-a", 24, 3))),
          new TopologySpec(
              "mixed-4x2+2x1", List.of(new ZoneSpec("zone-a", 4, 2), new ZoneSpec("zone-b", 2, 1))),
          new TopologySpec(
              "mixed-4x2+4x2+2x1",
              List.of(
                  new ZoneSpec("zone-a", 4, 2),
                  new ZoneSpec("zone-b", 4, 2),
                  new ZoneSpec("zone-c", 2, 1))),
          new TopologySpec(
              "mixed-16x2+8x1",
              List.of(new ZoneSpec("zone-a", 16, 2), new ZoneSpec("zone-b", 8, 1))),
          new TopologySpec(
              "mixed-15x2+9x1",
              List.of(new ZoneSpec("zone-a", 15, 2), new ZoneSpec("zone-b", 9, 1))));

  private final IncrementalPlacementStrategy incremental;

  private PlacementSimulationMain(final IncrementalPlacementStrategy incremental) {
    this.incremental = incremental;
  }

  private static PlacementWorkload generate(final Random rng, final int tenants) {
    final var specs = new ArrayList<PlacementWorkload.TenantSpec>(tenants);
    for (int i = 0; i < tenants; i++) {
      specs.add(randomTenant(rng));
    }
    return PlacementWorkload.fromSpecs(specs);
  }

  private static PlacementWorkload.TenantSpec randomTenant(final Random rng) {
    final var shares = List.of(1, 2, 4, 8);
    final var counts = List.of(1, 3, 6, 12);
    return new PlacementWorkload.TenantSpec(
        shares.get(rng.nextInt(shares.size())), counts.get(rng.nextInt(counts.size())));
  }

  private static void ablation(final long seed, final int trials) {
    final var peak = IncrementalPlacementStrategy.PEAK_TOLERANCE;
    final var variance = IncrementalPlacementStrategy.VARIANCE_TOLERANCE;
    final var disabled = new Tolerance(Double.POSITIVE_INFINITY, 0);
    final var current = new PlacementSimulationMain(new IncrementalPlacementStrategy());
    final var policies = new LinkedHashMap<String, PlacementSimulationMain>();
    policies.put("current", current);
    policies.put("variance", withTolerances(disabled, variance));
    policies.put("peak", withTolerances(peak, disabled));
    policies.put("coverage", withTolerances(disabled, disabled));
    final var topologies = new ArrayList<>(TOPOLOGIES);
    for (final int brokers : List.of(50, 100)) {
      topologies.add(
          new TopologySpec(
              "single-" + brokers + "x3", List.of(new ZoneSpec("zone-a", brokers, 3))));
    }
    System.out.println(
        "topology,tenants,trial,policy,changed,copies,peak,spread,budgetHits,fallbacks");
    for (final var topology : topologies) {
      for (final int tenants : TENANT_COUNTS) {
        current.comparePolicies(seed, trials, topology, tenants, policies);
      }
    }
  }

  private void comparePolicies(
      final long seed,
      final int trials,
      final TopologySpec topology,
      final int tenants,
      final Map<String, PlacementSimulationMain> policies) {
    for (int i = 0; i < trials; i++) {
      final var rng = new Random(seed + i * 31L + tenants * 997L + topology.name().hashCode());
      final var transition = buildBrokerChange(topology, tenants, 1, 0.90, rng);
      if (transition == null) {
        throw new IllegalStateException("Invalid scale-out");
      }
      List<ZonePlacement> reference = null;
      for (final var policy : policies.entrySet()) {
        final var metrics = new SuiteMetrics();
        final var targets = policy.getValue().evaluateIncremental(transition, metrics);
        if (targets.isEmpty() || metrics.uncoveredTrials != 0) {
          throw new IllegalStateException("Scale-out failed for " + topology.name());
        }
        if (reference == null) {
          reference = targets;
        }
        final var stats = metrics.incremental;
        System.out.printf(
            Locale.ROOT,
            "%s,%d,%d,%s,%b,%.0f,%.8f,%.8f,%d,%d%n",
            topology.name(),
            tenants,
            i,
            policy.getKey(),
            !reference.equals(targets),
            stats.meanCopies(),
            stats.meanPeakPct(),
            stats.meanSpreadSd(),
            metrics.budgetHits,
            metrics.fullFallbacks);
      }
    }
  }

  private static PlacementSimulationMain withTolerances(
      final Tolerance peak, final Tolerance variance) {
    return new PlacementSimulationMain(
        new IncrementalPlacementStrategy(
            IncrementalPlacementStrategy.DEFAULT_MAX_CANDIDATE_EVALUATIONS, peak, variance));
  }

  private static void sweep(final long seed, final int trials) {
    final var peak = IncrementalPlacementStrategy.PEAK_TOLERANCE;
    final var variance = IncrementalPlacementStrategy.VARIANCE_TOLERANCE;
    final var topology =
        TOPOLOGIES.stream()
            .filter(t -> t.name().equals("mixed-4x2+4x2+2x1"))
            .findFirst()
            .orElseThrow();
    for (final double peakPercent : new double[] {0, 3, 4, 5, 6, 8}) {
      printHeader(
          "Peak relative tolerance: " + peakPercent + "%, variance absolute tolerance in pp²");
      for (int variancePoints = 0; variancePoints <= 8; variancePoints++) {
        final var simulation =
            new PlacementSimulationMain(
                new IncrementalPlacementStrategy(
                    IncrementalPlacementStrategy.DEFAULT_MAX_CANDIDATE_EVALUATIONS,
                    new Tolerance(peak.absolute(), peakPercent / 100),
                    new Tolerance(variancePoints, variance.relative())));
        printRow(
            "variance=" + variancePoints,
            50,
            simulation.runSuite(seed, trials, topology, 50, simulation.scaleOut().builder()));
      }
    }
  }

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
    if (List.of(args).contains("--ablation")) {
      ablation(baseSeed, trials);
      return;
    }
    if (List.of(args).contains("--sweep")) {
      sweep(baseSeed, trials);
      return;
    }
    final var simulation = new PlacementSimulationMain(new IncrementalPlacementStrategy());
    if (List.of(args).contains("--leadership")) {
      simulation.compareLeadership(baseSeed, trials, 9);
      simulation.compareLeadership(baseSeed, trials, 10);
    } else if (List.of(args).contains("--profile")) {
      for (final int tenants : new int[] {50, 100, 500}) {
        simulation.profile(baseSeed, trials, tenants, 10);
        simulation.profile(baseSeed, trials, tenants, 8);
      }
    } else {
      simulation.runAll(baseSeed, trials);
    }
  }

  private void compareLeadership(final long seed, final int trials, final int brokers) {
    final var topology = new TopologySpec("single", List.of(new ZoneSpec("zone-a", brokers, 3)));
    System.out.println(brokers + " brokers, RF 3: mean peak estimated load / mean load (1 = even)");
    System.out.println("tenants actual-overhead count shares planned-at-30%");
    for (final int tenants : TENANT_COUNTS) {
      final var totals = new LinkedHashMap<Integer, double[]>();
      for (int i = 0; i < trials; i++) {
        final var workload = generate(new Random(seed + i), tenants);
        final var baseline = buildBaseline(topology, workload, 0.80);
        final var zone = baseline.states().getFirst();
        final var layout = zone.placement();
        final var desired =
            new DesiredZone(
                zone.brokers(), baseline.capacity(), 3, workload.shares(), workload.partitions());
        final var estimate = new LinkedHashMap<PartitionId, MemberId>();
        PreferredLeaderAssignment.assign(layout, desired, List.of(), Map.of())
            .forEach((id, metadata) -> estimate.put(id, metadata.getPrimary().orElseThrow()));
        final var plans =
            List.of(
                PreferredLeaderAssignment.selectPrimaries(
                    layout, Map.of(), Map.of(), Map.of(), id -> 1L),
                PreferredLeaderAssignment.selectPrimaries(
                    layout, Map.of(), Map.of(), Map.of(), desired::shareOf),
                estimate);
        recordPeakRatios(layout, desired, plans, totals);
      }
      totals.forEach(
          (actual, peaks) ->
              System.out.printf(
                  Locale.ROOT,
                  "%d %d%% %.4f %.4f %.4f%n",
                  tenants,
                  actual,
                  peaks[0] / trials,
                  peaks[1] / trials,
                  peaks[2] / trials));
    }
  }

  private static void recordPeakRatios(
      final ZonePlacement layout,
      final DesiredZone desired,
      final List<Map<PartitionId, MemberId>> plans,
      final Map<Integer, double[]> totals) {
    for (final int actual : new int[] {30, 40, 50}) {
      final var peaks = totals.computeIfAbsent(actual, ignored -> new double[plans.size()]);
      for (int p = 0; p < plans.size(); p++) {
        peaks[p] += peakRatio(layout, desired, actual, plans.get(p));
      }
    }
  }

  private static double peakRatio(
      final ZonePlacement layout,
      final DesiredZone desired,
      final int overhead,
      final Map<PartitionId, MemberId> primary) {
    final var loads =
        PlacementSupport.computeLoads(
            desired.brokers(), layout.assignments(), desired.tenantShares());
    loads.replaceAll((broker, load) -> 100 * load);
    primary.forEach(
        (id, broker) -> loads.merge(broker, overhead * desired.shareOf(id), Double::sum));
    final var stats = loads.values().stream().mapToDouble(Double::doubleValue).summaryStatistics();
    return stats.getMax() / stats.getAverage();
  }

  private void profile(final long seed, final int trials, final int tenants, final int target) {
    final var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
    final var workload = generate(new Random(seed), tenants);
    final var baseline = buildBaseline(TOPOLOGIES.getFirst(), workload, 0.80);
    final var initialState = baseline.states().getFirst();
    final var desired =
        new DesiredZone(
            zonedBrokers("zone-a", target),
            baseline.capacity(),
            3,
            workload.shares(),
            workload.partitions());
    final long[] times = new long[trials];
    long bytes = 0L;
    final var result = incremental.planWithStats(initialState, desired);
    for (int i = -10; i < trials; i++) {
      final long before = bean.getCurrentThreadAllocatedBytes();
      final long start = System.nanoTime();
      final var plan = incremental.planWithStats(initialState, desired);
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
    Arrays.sort(times);
    System.out.printf(
        Locale.ROOT,
        "%d tenants 9->%d: eval=%d capped=%b copies=%d median=%.3fms p95=%.3fms allocated=%.2f MiB%n",
        tenants,
        target,
        result.candidateEvaluations(),
        result.budgetExhausted(),
        result.placement().copiedReplicasFrom(initialState.placement()),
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

    final var scenarios =
        List.of(
            scaleOut(),
            new Scenario(
                "MULTI-BROKER SCALE-OUT (+3 brokers/zone, low ~3% util)",
                10_000L,
                (topology, tenants, rng) -> buildBrokerChange(topology, tenants, 3, 0.03, rng)),
            new Scenario(
                "BROKER REMOVAL (-1 broker/zone, ~80% util)",
                20_000L,
                (topology, tenants, rng) -> buildBrokerChange(topology, tenants, -1, 0.80, rng)),
            new Scenario(
                "SHARE CHANGE (2x share on random tenant, overloaded trials at ~90% util)",
                30_000L,
                (topology, tenants, rng) -> buildShareChange(topology, tenants, 0.90, rng)),
            new Scenario(
                "TENANT ADD (+1 tenant at ~85% util)",
                40_000L, (topology, tenants, rng) -> buildTenantAdd(topology, tenants, 0.85, rng)));

    for (final Scenario scenario : scenarios) {
      runScenario(baseSeed, trials, scenario);
    }
  }

  private Scenario scaleOut() {
    return new Scenario(
        "SCALE-OUT (+1 broker/zone, ~90% util)",
        0L, (topology, tenants, rng) -> buildBrokerChange(topology, tenants, 1, 0.90, rng));
  }

  private void runScenario(final long baseSeed, final int trials, final Scenario scenario) {
    printHeader(scenario.title());
    for (final int tenants : TENANT_COUNTS) {
      for (final TopologySpec topology : TOPOLOGIES) {
        final var metrics =
            runSuite(
                baseSeed + scenario.seedOffset(), trials, topology, tenants, scenario.builder());
        printRow(topology.name(), tenants, metrics);
      }
    }
    System.out.println();
  }

  private SuiteMetrics runSuite(
      final long seedOffset,
      final int trials,
      final TopologySpec topology,
      final int tenants,
      final TransitionBuilder builder) {
    final var metrics = new SuiteMetrics();
    for (int i = 0; i < trials; i++) {
      final var rng =
          new Random(seedOffset + i * 31L + tenants * 997L + topology.name().hashCode());
      final Transition transition = builder.build(topology, tenants, rng);
      if (transition != null) {
        evaluateTransition(transition, metrics);
      }
    }
    return metrics;
  }

  @Nullable
  private Transition buildBrokerChange(
      final TopologySpec topology,
      final int tenants,
      final int brokerDelta,
      final double targetUtil,
      final Random rng) {
    if (topology.zones().stream().anyMatch(zone -> zone.brokers() + brokerDelta < zone.rf())) {
      // Skip impossible trials (e.g. 3 brokers to 2 at RF 3) rather than count a placement failure.
      return null;
    }
    final var workload = generate(rng, tenants);
    final var baseline = buildBaseline(topology, workload, targetUtil);
    final var desiredZones = new ArrayList<DesiredZone>(topology.zones().size());
    for (final ZoneSpec spec : topology.zones()) {
      desiredZones.add(
          new DesiredZone(
              zonedBrokers(spec.name(), spec.brokers() + brokerDelta),
              baseline.capacity(),
              spec.rf(),
              workload.shares(),
              workload.partitions()));
    }
    return new Transition(baseline.states(), desiredZones, null);
  }

  private @Nullable Transition buildShareChange(
      final TopologySpec topology, final int tenants, final double targetUtil, final Random rng) {
    final var workload = generate(rng, tenants);
    final var baseline = buildBaseline(topology, workload, targetUtil);
    final String changedTenant = "t" + rng.nextInt(tenants);
    final var desiredZones =
        desiredZonesWithSameBrokers(
            topology,
            baseline,
            workload.withDoubledShare(changedTenant).shares(),
            workload.partitions());
    for (int i = 0; i < desiredZones.size(); i++) {
      final var desired = desiredZones.get(i);
      final var loads =
          PlacementSupport.computeLoads(
              desired.brokers(),
              baseline.states().get(i).placement().assignments(),
              desired.tenantShares());
      if (PlacementSupport.maxLoad(loads) > baseline.capacity()) {
        return new Transition(baseline.states(), desiredZones, changedTenant);
      }
    }
    return null;
  }

  private Transition buildTenantAdd(
      final TopologySpec topology, final int tenants, final double targetUtil, final Random rng) {
    final var workload = generate(rng, tenants);
    final var baseline = buildBaseline(topology, workload, targetUtil);
    final var updated = workload.addTenants(List.of(randomTenant(rng)));
    final var desiredZones =
        desiredZonesWithSameBrokers(topology, baseline, updated.shares(), updated.partitions());
    return new Transition(baseline.states(), desiredZones, "t" + tenants);
  }

  private static List<DesiredZone> desiredZonesWithSameBrokers(
      final TopologySpec topology,
      final Baseline baseline,
      final Map<String, Double> shares,
      final Set<PartitionId> partitions) {
    final var desiredZones = new ArrayList<DesiredZone>(topology.zones().size());
    for (int i = 0; i < topology.zones().size(); i++) {
      desiredZones.add(
          new DesiredZone(
              baseline.states().get(i).brokers(),
              baseline.capacity(),
              topology.zones().get(i).rf(),
              shares,
              partitions));
    }
    return desiredZones;
  }

  private void evaluateTransition(final Transition transition, final SuiteMetrics metrics) {
    metrics.trials++;
    evaluateIncremental(transition, metrics);
    evaluateFullGreedy(transition, metrics);
  }

  private List<ZonePlacement> evaluateIncremental(
      final Transition transition, final SuiteMetrics metrics) {
    final int zoneCount = transition.initialZones().size();
    final var targets = new ArrayList<ZonePlacement>(zoneCount);
    long evals = 0L;
    boolean exhausted = false;
    boolean fallback = false;
    for (int i = 0; i < zoneCount; i++) {
      try {
        final var result =
            incremental.planWithStats(
                transition.initialZones().get(i), transition.desiredZones().get(i));
        PlacementSupport.verifyTargetInvariants(
            result.placement(), transition.desiredZones().get(i));
        targets.add(result.placement());
        evals += result.candidateEvaluations();
        exhausted |= result.budgetExhausted();
        fallback |= result.usedFullFallback();
      } catch (final InfeasiblePlacementException e) {
        metrics.incremental.failures++;
        if (e.reason() == InfeasiblePlacementException.Reason.SEARCH_EXHAUSTED) {
          metrics.budgetHits++;
        }
        return List.of();
      }
    }

    if (metrics.incremental.recordSuccess(transition, targets)) {
      metrics.uncoveredTrials++;
    }
    metrics.evalsSum += evals;
    if (exhausted) {
      metrics.budgetHits++;
    }
    if (fallback) {
      metrics.fullFallbacks++;
    }
    if (transition.focusTenant() != null) {
      recordUnrelatedCopies(transition.initialZones(), targets, transition.focusTenant(), metrics);
    }
    return targets;
  }

  private void evaluateFullGreedy(final Transition transition, final SuiteMetrics metrics) {
    final int zoneCount = transition.initialZones().size();
    final var targets = new ArrayList<ZonePlacement>(zoneCount);
    for (int i = 0; i < zoneCount; i++) {
      try {
        final var target = incremental.planFromScratch(transition.desiredZones().get(i));
        PlacementSupport.verifyTargetInvariants(target, transition.desiredZones().get(i));
        targets.add(target);
      } catch (final InfeasiblePlacementException e) {
        metrics.fullGreedy.failures++;
        return;
      }
    }
    metrics.fullGreedy.recordSuccess(transition, targets);
  }

  private static void recordUnrelatedCopies(
      final List<ZoneState> initialZones,
      final List<ZonePlacement> targets,
      final String focusTenant,
      final SuiteMetrics metrics) {
    int unrelatedCopies = 0;
    final var unrelatedTenants = new LinkedHashSet<String>();
    for (int i = 0; i < targets.size(); i++) {
      final ZonePlacement previous = initialZones.get(i).placement();
      for (final var entry : targets.get(i).assignments().entrySet()) {
        final PartitionId partitionId = entry.getKey();
        if (focusTenant.equals(partitionId.group())) {
          continue;
        }
        final Set<MemberId> oldHosts = previous.hostsOf(partitionId);
        int added = 0;
        for (final MemberId host : entry.getValue()) {
          if (!oldHosts.contains(host)) {
            added++;
          }
        }
        if (added > 0) {
          unrelatedCopies += added;
          unrelatedTenants.add(partitionId.group());
        }
      }
    }
    metrics.unrelatedCopiesSum += unrelatedCopies;
    metrics.unrelatedTenantsSum += unrelatedTenants.size();
  }

  private Baseline buildBaseline(
      final TopologySpec topology, final PlacementWorkload workload, final double targetUtil) {
    // Build initial zones via sequential tenant adds for a realistic drifted baseline, then set a
    // uniform broker capacity across zones to hit targetUtil.
    final var states = new ArrayList<ZoneState>(topology.zones().size());
    double capacity = 1.0;
    for (final ZoneSpec spec : topology.zones()) {
      final Set<MemberId> brokers = zonedBrokers(spec.name(), spec.brokers());
      final var state = workload.placeSequentially(incremental, brokers, spec.rf());
      states.add(state);
      final var utilCap = Math.ceil(workload.totalLoad(spec.rf()) / (targetUtil * spec.brokers()));
      capacity = Math.max(capacity, Math.max(workload.peakLoadOn(state), utilCap));
    }
    return new Baseline(states, capacity);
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
    System.out.println(
        "topology        tnts  runs |   incCpy  fullCpy |  unrCpy  unrTnt | incPk% fulPk% |  incSD  fulSD | uncov incFl fulFl | avgEval  cap  fbk");
  }

  private static void printRow(
      final String topology, final int tenants, final SuiteMetrics metrics) {
    System.out.printf(
        Locale.ROOT,
        "%-15s %4d %5d | %8.2f %8.2f | %7.2f %7.2f | %6.2f %6.2f | %6.2f %6.2f"
            + " | %5d %5d %5d | %7.0f %4d %4d%n",
        topology,
        tenants,
        metrics.trials,
        metrics.incremental.meanCopies(),
        metrics.fullGreedy.meanCopies(),
        avg(metrics.unrelatedCopiesSum, metrics.incremental.successes),
        avg(metrics.unrelatedTenantsSum, metrics.incremental.successes),
        metrics.incremental.meanPeakPct(),
        metrics.fullGreedy.meanPeakPct(),
        metrics.incremental.meanSpreadSd(),
        metrics.fullGreedy.meanSpreadSd(),
        metrics.uncoveredTrials,
        metrics.incremental.failures,
        metrics.fullGreedy.failures,
        avg(metrics.evalsSum, metrics.incremental.successes),
        metrics.budgetHits,
        metrics.fullFallbacks);
  }

  private static double avg(final double sum, final int count) {
    return count == 0 ? 0.0 : sum / count;
  }

  @FunctionalInterface
  private interface TransitionBuilder {
    @Nullable Transition build(TopologySpec topology, int tenants, Random rng);
  }

  private record Scenario(String title, long seedOffset, TransitionBuilder builder) {}

  private record ZoneSpec(String name, int brokers, int rf) {}

  private record TopologySpec(String name, List<ZoneSpec> zones) {}

  private record Baseline(List<ZoneState> states, double capacity) {}

  private record Transition(
      List<ZoneState> initialZones, List<DesiredZone> desiredZones, @Nullable String focusTenant) {}

  private static final class StrategyStats {

    private int successes;
    private int failures;
    private double copiesSum;
    private double peakSum;
    private double spreadSum;

    private boolean recordSuccess(final Transition transition, final List<ZonePlacement> targets) {
      int copies = 0;
      double maxPeakPct = 0.0;
      double maxSpreadSd = 0.0;
      boolean uncovered = false;
      for (int i = 0; i < targets.size(); i++) {
        final ZonePlacement previous = transition.initialZones().get(i).placement();
        final DesiredZone desired = transition.desiredZones().get(i);
        final ZonePlacement target = targets.get(i);
        copies += target.copiedReplicasFrom(previous);
        final var loads =
            PlacementSupport.computeLoads(
                desired.brokers(), target.assignments(), desired.tenantShares());
        final double capacity = desired.brokerCapacity();
        maxPeakPct = Math.max(maxPeakPct, PlacementSupport.peakUtilizationPct(loads, capacity));
        maxSpreadSd = Math.max(maxSpreadSd, PlacementSupport.utilizationStdDevPct(loads, capacity));
        if (loads.values().stream().filter(load -> load > 0).count()
            < PlacementSupport.requiredPopulatedBrokers(desired)) {
          uncovered = true;
        }
      }
      successes++;
      copiesSum += copies;
      peakSum += maxPeakPct;
      spreadSum += maxSpreadSd;
      return uncovered;
    }

    private double meanCopies() {
      return avg(copiesSum, successes);
    }

    private double meanPeakPct() {
      return avg(peakSum, successes);
    }

    private double meanSpreadSd() {
      return avg(spreadSum, successes);
    }
  }

  private static final class SuiteMetrics {

    private final StrategyStats incremental = new StrategyStats();
    private final StrategyStats fullGreedy = new StrategyStats();
    private int trials;
    private double unrelatedCopiesSum;
    private double unrelatedTenantsSum;
    private double evalsSum;
    private int uncoveredTrials;
    private int budgetHits;
    private int fullFallbacks;
  }
}
