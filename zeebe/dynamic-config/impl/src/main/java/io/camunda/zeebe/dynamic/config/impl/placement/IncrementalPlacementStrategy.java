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
import io.camunda.zeebe.dynamic.config.impl.placement.PlacementSupport.CapacityPolicy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Incremental zone-local placement strategy: retains existing replicas, places missing replicas,
 * repairs capacity overloads (changed tenants first, then unrestricted from the original state),
 * and improves balance after broker changes with positive squared-load gain moves under a
 * deterministic candidate-evaluation budget.
 */
final class IncrementalPlacementStrategy implements PlacementStrategy {

  static final long DEFAULT_MAX_CANDIDATE_EVALUATIONS = 500_000L;

  private static final Tolerance PEAK_TOLERANCE = new Tolerance(2.0, 0.05);
  private static final Tolerance VARIANCE_TOLERANCE = new Tolerance(2.0, 0.50);

  private final FullGreedyPlacementStrategy fullGreedy = new FullGreedyPlacementStrategy();
  private final long maxCandidateEvaluations;

  IncrementalPlacementStrategy() {
    this(DEFAULT_MAX_CANDIDATE_EVALUATIONS);
  }

  IncrementalPlacementStrategy(final long maxCandidateEvaluations) {
    if (maxCandidateEvaluations < 0L) {
      throw new IllegalArgumentException(
          "maxCandidateEvaluations must be >= 0, but was " + maxCandidateEvaluations);
    }
    this.maxCandidateEvaluations = maxCandidateEvaluations;
  }

  @Override
  public ZonePlacement plan(final ZoneState current, final DesiredZone desired) {
    return planWithStats(current, desired).placement();
  }

  PlanResult planWithStats(final ZoneState current, final DesiredZone desired) {
    if (desired.partitions().isEmpty()) {
      return new PlanResult(ZonePlacement.empty(), 0L, false, PlanSource.INCREMENTAL);
    }
    PlacementSupport.validateFeasibilityLowerBounds(desired);

    final var planner = new ZonePlanner(current, desired);

    WorkingState state = WorkingState.retainExisting(current, desired);
    planner.placeMissingReplicas(state);

    if (state.maxLoad() > desired.brokerCapacity()) {
      final WorkingState repaired = planner.repairOverloads(state);
      if (repaired == null) {
        return planner.handleRepairFailure();
      }
      state = repaired;
    }

    if (planner.hasBrokerChanges && !planner.improveAfterBrokerChange(state)) {
      return planner.fallbackToFullGreedyOrThrow(
          "could not achieve mandatory broker coverage after broker change");
    }

    final ZonePlacement target = state.toPlacement();
    PlacementSupport.verifyTargetInvariants(target, desired);
    return planner.finish(target);
  }

  private static Set<String> computeIncreasedShareTenants(
      final ZoneState current, final DesiredZone desired) {
    final var increased = new LinkedHashSet<String>();
    for (final var entry : desired.tenantShares().entrySet()) {
      final Long previousShare = current.tenantShares().get(entry.getKey());
      if (previousShare != null && entry.getValue() > previousShare) {
        increased.add(entry.getKey());
      }
    }
    return increased;
  }

  private static @Nullable MemberId findFirstNonHost(
      final List<MemberId> brokersAscending, final Set<MemberId> hosts) {
    for (final MemberId broker : brokersAscending) {
      if (!hosts.contains(broker)) {
        return broker;
      }
    }
    return null;
  }

  private static boolean isBetterRepairScore(
      final long sourceLoad,
      final long relief,
      final double gain,
      final long bestSourceLoad,
      final long bestRelief,
      final double bestGain) {
    if (sourceLoad != bestSourceLoad) {
      return sourceLoad > bestSourceLoad;
    }
    if (relief != bestRelief) {
      return relief > bestRelief;
    }
    return Double.compare(gain, bestGain) > 0;
  }

  private record Tolerance(double absolute, double relative) {
    double upperBound(final double reference) {
      return reference + Math.max(absolute, relative * reference);
    }
  }

  private enum PlanSource {
    INCREMENTAL,
    FULL_GREEDY_FALLBACK
  }

  record PlanResult(
      ZonePlacement placement,
      long candidateEvaluations,
      boolean budgetExhausted,
      PlanSource source) {
    boolean usedFullFallback() {
      return source == PlanSource.FULL_GREEDY_FALLBACK;
    }
  }

  private final class ZonePlanner {

    private final ZoneState current;
    private final DesiredZone desired;
    private final boolean hasBrokerChanges;
    private final Set<String> increasedShareTenants;
    private final List<MemberId> brokersAscending;
    private long candidateEvaluations;
    private boolean budgetExhausted;

    private ZonePlanner(final ZoneState current, final DesiredZone desired) {
      this.current = current;
      this.desired = desired;
      hasBrokerChanges = !desired.brokers().equals(current.brokers());
      increasedShareTenants = computeIncreasedShareTenants(current, desired);
      brokersAscending = new ArrayList<>(desired.brokers());
    }

    private void placeMissingReplicas(final WorkingState state) {
      final int rf = desired.replicationFactor();
      final var missing = new ArrayList<PartitionId>();
      for (final PartitionId partitionId : desired.partitions()) {
        if (state.hostsOf(partitionId).size() < rf) {
          missing.add(partitionId);
        }
      }
      if (missing.isEmpty()) {
        return;
      }

      // Pure tenant additions must fit without moving existing replicas or exceeding capacity.
      final CapacityPolicy capacityPolicy =
          !hasBrokerChanges
                  && increasedShareTenants.isEmpty()
                  && state.maxLoad() <= desired.brokerCapacity()
              ? CapacityPolicy.ENFORCE
              : CapacityPolicy.ALLOW_OVERLOAD;
      final List<PartitionId> orderedMissing =
          PlacementSupport.sortPartitionsByShareDescending(missing, desired);

      for (final PartitionId partitionId : orderedMissing) {
        final long share = desired.shareOf(partitionId);
        final Set<MemberId> hosts = state.hostsOf(partitionId);
        while (hosts.size() < rf) {
          sortDestinations(state);
          final MemberId chosen =
              selectPlacementBroker(hosts, state, partitionId, share, capacityPolicy);
          state.addReplica(partitionId, chosen, share);
        }
      }
    }

    private MemberId selectPlacementBroker(
        final Set<MemberId> hosts,
        final WorkingState state,
        final PartitionId partitionId,
        final long share,
        final CapacityPolicy capacityPolicy) {
      final long capacity = desired.brokerCapacity();
      MemberId fallbackLowest = null;
      for (final MemberId broker : brokersAscending) {
        if (hosts.contains(broker)) {
          continue;
        }
        if (fallbackLowest == null) {
          fallbackLowest = broker;
        }
        if (state.loadOf(broker) <= capacity - share) {
          return broker;
        }
      }
      if (capacityPolicy == CapacityPolicy.ENFORCE) {
        throw InfeasiblePlacementException.noPlanFound(
            "could not place partition "
                + partitionId
                + " without moving existing replicas or exceeding broker capacity "
                + capacity);
      }
      return Objects.requireNonNull(
          fallbackLowest, "No eligible broker left for partition " + partitionId);
    }

    private @Nullable WorkingState repairOverloads(final WorkingState original) {
      if (!increasedShareTenants.isEmpty()) {
        final var tenantPartitions = new ArrayList<PartitionId>();
        for (final PartitionId partitionId : desired.partitions()) {
          if (increasedShareTenants.contains(partitionId.group())) {
            tenantPartitions.add(partitionId);
          }
        }
        final WorkingState tenantOnly = original.copy();
        if (repairWithPartitions(tenantOnly, tenantPartitions)) {
          return tenantOnly;
        }
        if (budgetExhausted) {
          return null;
        }
      }

      final List<PartitionId> allPartitions = List.copyOf(desired.partitions());
      return repairWithPartitions(original, allPartitions) ? original : null;
    }

    private boolean repairWithPartitions(
        final WorkingState state, final List<PartitionId> candidatePartitions) {
      final long capacity = desired.brokerCapacity();
      while (state.maxLoad() > capacity) {
        sortDestinations(state);
        if (!applyBestRepairMove(state, candidatePartitions, capacity)) {
          return false;
        }
      }
      return true;
    }

    private boolean applyBestRepairMove(
        final WorkingState state,
        final List<PartitionId> candidatePartitions,
        final long capacity) {
      PartitionId bestPartition = null;
      MemberId bestSource = null;
      MemberId bestDestination = null;
      long bestShare = 0L;
      long bestSourceLoad = 0L;
      long bestRelief = 0L;
      double bestGain = 0.0;

      for (final PartitionId partitionId : candidatePartitions) {
        if (!consumeEvaluation()) {
          return false;
        }
        final Set<MemberId> hosts = state.hostsOf(partitionId);
        final MemberId source = state.heaviestHost(hosts);
        final long sourceLoad = state.loadOf(source);
        if (sourceLoad <= capacity) {
          continue;
        }
        final MemberId destination = findFirstNonHost(brokersAscending, hosts);
        if (destination == null) {
          continue;
        }
        final long share = desired.shareOf(partitionId);
        final long destinationLoad = state.loadOf(destination);
        if (destinationLoad > capacity - share) {
          continue;
        }
        final long relief = Math.min(sourceLoad - capacity, share);
        final double gain = (double) share * (sourceLoad - share - destinationLoad);

        // Candidate partitions are ordered by PartitionId, so equal scores keep the first one.
        if (bestPartition == null
            || isBetterRepairScore(
                sourceLoad, relief, gain, bestSourceLoad, bestRelief, bestGain)) {
          bestPartition = partitionId;
          bestSource = source;
          bestDestination = destination;
          bestShare = share;
          bestSourceLoad = sourceLoad;
          bestRelief = relief;
          bestGain = gain;
        }
      }

      if (bestPartition == null || bestSource == null || bestDestination == null) {
        return false;
      }
      state.moveReplica(bestPartition, bestSource, bestDestination, bestShare);
      return true;
    }

    private PlanResult handleRepairFailure() {
      final String detail =
          "could not reduce peak broker load to broker capacity " + desired.brokerCapacity();
      if (hasBrokerChanges) {
        return fallbackToFullGreedyOrThrow(detail);
      }
      if (budgetExhausted) {
        throw InfeasiblePlacementException.searchExhausted(
            detail + " within " + maxCandidateEvaluations + " candidate evaluations");
      }
      throw InfeasiblePlacementException.noPlanFound("single-move repair " + detail);
    }

    private boolean improveAfterBrokerChange(final WorkingState state) {
      final long capacity = desired.brokerCapacity();
      final var referenceLayout =
          PlacementSupport.greedyDescendingShareLayout(desired, CapacityPolicy.ALLOW_OVERLOAD);
      final var referenceLoads =
          PlacementSupport.computeLoads(desired.brokers(), referenceLayout, desired);
      final double maxPeakPct =
          PEAK_TOLERANCE.upperBound(PlacementSupport.peakUtilizationPct(referenceLoads, capacity));
      final double maxVariancePctSq =
          VARIANCE_TOLERANCE.upperBound(
              PlacementSupport.utilizationVariancePctSq(referenceLoads, capacity));

      final int requiredPopulated = PlacementSupport.requiredPopulatedBrokers(desired);
      final List<PartitionId> orderedPartitions = List.copyOf(desired.partitions());

      while (true) {
        final boolean hasCoverage = state.nonEmptyBrokerCount() >= requiredPopulated;
        if (hasCoverage
            && state.peakUtilizationPct(capacity) <= maxPeakPct
            && state.utilizationVariancePctSq(capacity) <= maxVariancePctSq) {
          return true;
        }

        sortDestinations(state);
        if (!applyBestBalanceMove(state, orderedPartitions)) {
          return hasCoverage;
        }
      }
    }

    private boolean applyBestBalanceMove(
        final WorkingState state, final List<PartitionId> orderedPartitions) {
      PartitionId bestPartition = null;
      MemberId bestSource = null;
      MemberId bestDestination = null;
      long bestShare = 0L;
      double bestGain = 0.0;

      for (final PartitionId partitionId : orderedPartitions) {
        if (!consumeEvaluation()) {
          return false;
        }
        final Set<MemberId> hosts = state.hostsOf(partitionId);
        final MemberId destination = findFirstNonHost(brokersAscending, hosts);
        if (destination == null) {
          continue;
        }
        final MemberId source = state.heaviestHost(hosts);
        final long share = desired.shareOf(partitionId);
        final long difference = state.loadOf(source) - share - state.loadOf(destination);
        if (difference <= 0L) {
          continue;
        }
        final double gain = (double) share * difference;

        // Partitions are scanned in ID order, so equal gain and destination keeps the first one.
        if (bestDestination == null
            || gain > bestGain
            || (gain == bestGain
                && compareDestinationTie(destination, bestDestination, state) < 0)) {
          bestPartition = partitionId;
          bestSource = source;
          bestDestination = destination;
          bestShare = share;
          bestGain = gain;
        }
      }

      if (bestPartition == null || bestSource == null || bestDestination == null) {
        return false;
      }
      state.moveReplica(bestPartition, bestSource, bestDestination, bestShare);
      return true;
    }

    private void sortDestinations(final WorkingState state) {
      brokersAscending.sort((left, right) -> compareDestinations(left, right, state));
    }

    private int compareDestinations(
        final MemberId left, final MemberId right, final WorkingState state) {
      final long leftLoad = state.loadOf(left);
      final long rightLoad = state.loadOf(right);
      if (leftLoad != rightLoad) {
        return Long.compare(leftLoad, rightLoad);
      }
      return compareDestinationTie(left, right, state);
    }

    private int compareDestinationTie(
        final MemberId left, final MemberId right, final WorkingState state) {
      final boolean leftEmptyNew = isNewEmptyBroker(left, state);
      final boolean rightEmptyNew = isNewEmptyBroker(right, state);
      if (leftEmptyNew != rightEmptyNew) {
        return leftEmptyNew ? -1 : 1;
      }
      return MemberId.ID_COMPARATOR.compare(left, right);
    }

    private boolean isNewEmptyBroker(final MemberId broker, final WorkingState state) {
      return state.loadOf(broker) == 0L && !current.brokers().contains(broker);
    }

    private boolean consumeEvaluation() {
      if (candidateEvaluations >= maxCandidateEvaluations) {
        budgetExhausted = true;
        return false;
      }
      candidateEvaluations++;
      return true;
    }

    private PlanResult fallbackToFullGreedyOrThrow(final String detail) {
      try {
        final ZonePlacement fallbackTarget = fullGreedy.plan(current, desired);
        return new PlanResult(
            fallbackTarget, candidateEvaluations, budgetExhausted, PlanSource.FULL_GREEDY_FALLBACK);
      } catch (final InfeasiblePlacementException fallbackFailure) {
        if (budgetExhausted) {
          throw InfeasiblePlacementException.searchExhausted(
              detail
                  + " within "
                  + maxCandidateEvaluations
                  + " candidate evaluations; full greedy fallback also found no valid plan");
        }
        throw InfeasiblePlacementException.noPlanFound(
            detail + "; full greedy fallback also found no valid plan");
      }
    }

    private PlanResult finish(final ZonePlacement target) {
      return new PlanResult(target, candidateEvaluations, budgetExhausted, PlanSource.INCREMENTAL);
    }
  }

  private static final class WorkingState {

    private static final Comparator<MemberId> HIGHEST_ID_FIRST = MemberId.ID_COMPARATOR.reversed();

    private final Map<PartitionId, Set<MemberId>> layout;
    private final Map<MemberId, Long> loads;

    private WorkingState(
        final Map<PartitionId, Set<MemberId>> layout, final Map<MemberId, Long> loads) {
      this.layout = layout;
      this.loads = loads;
    }

    private static WorkingState retainExisting(final ZoneState current, final DesiredZone desired) {
      final var loads = new LinkedHashMap<MemberId, Long>(desired.brokers().size());
      for (final MemberId broker : desired.brokers()) {
        loads.put(broker, 0L);
      }

      final var layout = new LinkedHashMap<PartitionId, Set<MemberId>>(desired.partitions().size());
      for (final PartitionId partitionId : desired.partitions()) {
        final long share = desired.shareOf(partitionId);
        final var keptHosts = new LinkedHashSet<MemberId>();
        for (final MemberId host : current.placement().hostsOf(partitionId)) {
          if (desired.brokers().contains(host)) {
            keptHosts.add(host);
            loads.put(host, Math.addExact(PlacementSupport.loadOf(loads, host), share));
          }
        }
        layout.put(partitionId, keptHosts);
      }

      final var state = new WorkingState(layout, loads);
      state.trimExcessReplicas(desired);
      return state;
    }

    private void trimExcessReplicas(final DesiredZone desired) {
      final int rf = desired.replicationFactor();
      for (final PartitionId partitionId : desired.partitions()) {
        final Set<MemberId> hosts = hostsOf(partitionId);
        final long share = desired.shareOf(partitionId);
        while (hosts.size() > rf) {
          final MemberId heaviest = heaviestHost(hosts, HIGHEST_ID_FIRST);
          hosts.remove(heaviest);
          loads.put(heaviest, loadOf(heaviest) - share);
        }
      }
    }

    private MemberId heaviestHost(final Set<MemberId> hosts) {
      return heaviestHost(hosts, MemberId.ID_COMPARATOR);
    }

    private MemberId heaviestHost(
        final Set<MemberId> hosts, final Comparator<MemberId> tieBreaker) {
      MemberId best = null;
      long bestLoad = -1L;
      for (final MemberId host : hosts) {
        final long load = loadOf(host);
        if (best == null
            || load > bestLoad
            || (load == bestLoad && tieBreaker.compare(host, best) < 0)) {
          best = host;
          bestLoad = load;
        }
      }
      return Objects.requireNonNull(best, "Partition must have at least one host");
    }

    private WorkingState copy() {
      final var layoutCopy = new LinkedHashMap<PartitionId, Set<MemberId>>(layout.size());
      for (final var entry : layout.entrySet()) {
        layoutCopy.put(entry.getKey(), new LinkedHashSet<>(entry.getValue()));
      }
      return new WorkingState(layoutCopy, new LinkedHashMap<>(loads));
    }

    private Set<MemberId> hostsOf(final PartitionId partitionId) {
      return Objects.requireNonNull(layout.get(partitionId), "Missing partition layout");
    }

    private long loadOf(final MemberId broker) {
      return PlacementSupport.loadOf(loads, broker);
    }

    private void addReplica(
        final PartitionId partitionId, final MemberId broker, final long share) {
      hostsOf(partitionId).add(broker);
      loads.put(broker, Math.addExact(loadOf(broker), share));
    }

    private void moveReplica(
        final PartitionId partitionId,
        final MemberId source,
        final MemberId destination,
        final long share) {
      final Set<MemberId> hosts = hostsOf(partitionId);
      hosts.remove(source);
      hosts.add(destination);
      loads.put(source, loadOf(source) - share);
      loads.put(destination, Math.addExact(loadOf(destination), share));
    }

    private long maxLoad() {
      return PlacementSupport.maxLoad(loads);
    }

    private int nonEmptyBrokerCount() {
      return PlacementSupport.nonEmptyBrokerCount(loads);
    }

    private double peakUtilizationPct(final long brokerCapacity) {
      return PlacementSupport.peakUtilizationPct(loads, brokerCapacity);
    }

    private double utilizationVariancePctSq(final long brokerCapacity) {
      return PlacementSupport.utilizationVariancePctSq(loads, brokerCapacity);
    }

    private ZonePlacement toPlacement() {
      return new ZonePlacement(layout);
    }
  }
}
