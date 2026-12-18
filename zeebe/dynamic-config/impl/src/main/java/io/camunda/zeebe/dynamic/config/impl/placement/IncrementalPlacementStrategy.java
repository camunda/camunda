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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Incremental zone-local placement strategy: keeps existing replicas, places missing replicas,
 * repairs capacity overloads (local-first on share increases, then unrestricted from the original
 * state), and balances on scale-out with positive squared-load gain moves under a deterministic
 * candidate-evaluation budget.
 */
final class IncrementalPlacementStrategy implements PlacementStrategy {

  static final long DEFAULT_MAX_CANDIDATE_EVALUATIONS = 500_000L;

  private static final double PEAK_ABSOLUTE_TOLERANCE_PP = 2.0;
  private static final double PEAK_RELATIVE_TOLERANCE = 0.05;
  private static final double VARIANCE_ABSOLUTE_TOLERANCE_PP_SQ = 2.0;
  private static final double VARIANCE_RELATIVE_TOLERANCE = 0.50;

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
    Objects.requireNonNull(current, "current must not be null");
    Objects.requireNonNull(desired, "desired must not be null");
    if (desired.partitions().isEmpty()) {
      return new PlanResult(ZonePlacement.empty(), 0L, false, false);
    }
    PlacementSupport.validateFeasibilityLowerBounds(desired);

    final List<MemberId> brokers = PlacementSupport.sortedBrokers(desired.brokers());
    final Set<MemberId> addedBrokers = computeAddedBrokers(current, desired);
    final boolean hasBrokerChanges = !desired.brokers().equals(current.brokers());
    final Set<String> increasedShareTenants = computeIncreasedShareTenants(current, desired);

    // Phase 1: keep existing replicas still present in desired brokers.
    WorkingState state = WorkingState.fromKept(current, desired, brokers);

    // Phase 2: place missing replicas (new partitions or replicas displaced by broker removal).
    final boolean isPureTenantAdd =
        !hasBrokerChanges
            && increasedShareTenants.isEmpty()
            && state.maxLoad() <= desired.brokerCapacity();
    placeMissing(state, brokers, addedBrokers, desired, isPureTenantAdd);

    final var budget = new SearchBudget(maxCandidateEvaluations);

    // Phase 3: repair capacity overloads (changed tenants alone first, else unrestricted from
    // original).
    if (state.maxLoad() > desired.brokerCapacity()) {
      final RepairOutcome repairOutcome =
          repairOverloads(state, brokers, addedBrokers, desired, increasedShareTenants, budget);
      if (!repairOutcome.succeeded()) {
        return handleRepairFailure(current, desired, hasBrokerChanges, budget, repairOutcome);
      }
      state = Objects.requireNonNull(repairOutcome.state());
    }

    // Phase 4: stop as soon as the remaining imbalance is within tolerance.
    if (hasBrokerChanges) {
      final BalanceOutcome balanceOutcome =
          balanceAfterBrokerChange(state, brokers, addedBrokers, desired, budget);
      if (balanceOutcome.needsFallback()) {
        return fallbackToFullGreedyOrThrow(
            current,
            desired,
            budget,
            balanceOutcome.exhausted(),
            "could not achieve mandatory broker coverage after broker change");
      }
    }

    final ZonePlacement target = state.toPlacement();
    PlacementSupport.verifyTargetInvariants(target, desired);
    return new PlanResult(target, budget.evaluations(), budget.isExhausted(), false);
  }

  private static Set<MemberId> computeAddedBrokers(
      final ZoneState current, final DesiredZone desired) {
    final var added = new LinkedHashSet<MemberId>();
    for (final MemberId broker : desired.brokers()) {
      if (!current.brokers().contains(broker)) {
        added.add(broker);
      }
    }
    return added;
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

  private static void placeMissing(
      final WorkingState state,
      final List<MemberId> brokers,
      final Set<MemberId> addedBrokers,
      final DesiredZone desired,
      final boolean isPureTenantAdd) {
    final int rf = desired.replicationFactor();
    final long capacity = desired.brokerCapacity();
    final var missing = new ArrayList<PartitionId>();
    for (final PartitionId partitionId : desired.partitions()) {
      if (state.hostsOf(partitionId).size() < rf) {
        missing.add(partitionId);
      }
    }
    if (missing.isEmpty()) {
      return;
    }

    final List<PartitionId> orderedMissing =
        PlacementSupport.sortPartitionsByShareDescending(missing, desired);
    final var sortedBrokers = new ArrayList<>(brokers);
    final Comparator<MemberId> destinationOrder = destinationComparator(state, addedBrokers);

    for (final PartitionId partitionId : orderedMissing) {
      final long share = desired.shareOf(partitionId);
      final Set<MemberId> hosts = state.hostsOf(partitionId);
      while (hosts.size() < rf) {
        sortedBrokers.sort(destinationOrder);
        final MemberId chosen =
            selectPlacementBroker(
                sortedBrokers, hosts, state, partitionId, share, capacity, isPureTenantAdd);
        state.addReplica(partitionId, chosen, share);
      }
    }
  }

  private static MemberId selectPlacementBroker(
      final List<MemberId> brokersAscending,
      final Set<MemberId> hosts,
      final WorkingState state,
      final PartitionId partitionId,
      final long share,
      final long capacity,
      final boolean isPureTenantAdd) {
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
    if (isPureTenantAdd) {
      throw InfeasiblePlacementException.noPlanFound(
          "could not place partition "
              + partitionId
              + " without moving existing replicas or exceeding broker capacity "
              + capacity);
    }
    return Objects.requireNonNull(
        fallbackLowest, "No eligible broker left for partition " + partitionId);
  }

  private static RepairOutcome repairOverloads(
      final WorkingState initialState,
      final List<MemberId> brokers,
      final Set<MemberId> addedBrokers,
      final DesiredZone desired,
      final Set<String> increasedShareTenants,
      final SearchBudget budget) {
    final WorkingState original = initialState.copy();

    if (!increasedShareTenants.isEmpty()) {
      final List<PartitionId> localPartitions =
          filterPartitionsByTenants(desired.partitions(), increasedShareTenants);
      final RepairOutcome localOutcome =
          runRepairLoop(original.copy(), brokers, addedBrokers, desired, localPartitions, budget);
      if (localOutcome.succeeded() || localOutcome.exhausted()) {
        return localOutcome;
      }
    }

    final List<PartitionId> allPartitions = List.copyOf(desired.partitions());
    return runRepairLoop(original.copy(), brokers, addedBrokers, desired, allPartitions, budget);
  }

  private static List<PartitionId> filterPartitionsByTenants(
      final Set<PartitionId> partitions, final Set<String> allowedTenants) {
    final var filtered = new ArrayList<PartitionId>();
    for (final PartitionId partitionId : partitions) {
      if (allowedTenants.contains(partitionId.group())) {
        filtered.add(partitionId);
      }
    }
    return filtered;
  }

  private static RepairOutcome runRepairLoop(
      final WorkingState state,
      final List<MemberId> brokers,
      final Set<MemberId> addedBrokers,
      final DesiredZone desired,
      final List<PartitionId> candidatePartitions,
      final SearchBudget budget) {
    final long capacity = desired.brokerCapacity();
    final var brokersAscending = new ArrayList<>(brokers);
    final Comparator<MemberId> destinationOrder = destinationComparator(state, addedBrokers);

    while (state.maxLoad() > capacity) {
      brokersAscending.sort(destinationOrder);
      final RepairMoveSearch moveSearch =
          findBestRepairMove(
              state, brokersAscending, addedBrokers, desired, candidatePartitions, budget);
      if (moveSearch.exhausted()) {
        return RepairOutcome.exhaustedOutcome();
      }
      final RepairCandidate best = moveSearch.candidate();
      if (best == null) {
        return RepairOutcome.failedOutcome();
      }
      state.moveReplica(best.partitionId(), best.source(), best.destination(), best.share());
    }
    return RepairOutcome.succeededOutcome(state);
  }

  private static RepairMoveSearch findBestRepairMove(
      final WorkingState state,
      final List<MemberId> brokersAscending,
      final Set<MemberId> addedBrokers,
      final DesiredZone desired,
      final List<PartitionId> candidatePartitions,
      final SearchBudget budget) {
    final long capacity = desired.brokerCapacity();
    RepairCandidate best = null;

    for (final PartitionId partitionId : candidatePartitions) {
      if (!budget.tryConsume()) {
        return RepairMoveSearch.exhaustedSearch();
      }
      final RepairCandidate candidate =
          evaluateRepairCandidate(state, brokersAscending, desired, partitionId, capacity);
      if (candidate != null && isBetterRepairCandidate(candidate, best, state, addedBrokers)) {
        best = candidate;
      }
    }
    return RepairMoveSearch.completed(best);
  }

  private static @Nullable RepairCandidate evaluateRepairCandidate(
      final WorkingState state,
      final List<MemberId> brokersAscending,
      final DesiredZone desired,
      final PartitionId partitionId,
      final long capacity) {
    final Set<MemberId> hosts = state.hostsOf(partitionId);
    final MemberId source = findHighestOverloadedHost(hosts, state, capacity);
    if (source == null) {
      return null;
    }
    final MemberId destination = findFirstNonHost(brokersAscending, hosts);
    final long share = desired.shareOf(partitionId);
    if (destination == null || state.loadOf(destination) > capacity - share) {
      return null;
    }
    final long sourceLoad = state.loadOf(source);
    final long destinationLoad = state.loadOf(destination);
    final long relief = Math.min(sourceLoad - capacity, share);
    final double gain = (double) share * (sourceLoad - share - destinationLoad);
    return new RepairCandidate(partitionId, source, destination, share, sourceLoad, relief, gain);
  }

  private static @Nullable MemberId findHighestOverloadedHost(
      final Set<MemberId> hosts, final WorkingState state, final long capacity) {
    MemberId best = null;
    long bestLoad = capacity;
    for (final MemberId host : hosts) {
      final long load = state.loadOf(host);
      if (load <= capacity) {
        continue;
      }
      if (best == null
          || load > bestLoad
          || (load == bestLoad && MemberId.ID_COMPARATOR.compare(host, best) < 0)) {
        best = host;
        bestLoad = load;
      }
    }
    return best;
  }

  private static boolean isBetterRepairCandidate(
      final RepairCandidate candidate,
      final @Nullable RepairCandidate currentBest,
      final WorkingState state,
      final Set<MemberId> addedBrokers) {
    if (currentBest == null) {
      return true;
    }
    if (candidate.sourceLoad() != currentBest.sourceLoad()) {
      return candidate.sourceLoad() > currentBest.sourceLoad();
    }
    if (candidate.relief() != currentBest.relief()) {
      return candidate.relief() > currentBest.relief();
    }
    final int gainCompare = Double.compare(candidate.gain(), currentBest.gain());
    if (gainCompare != 0) {
      return gainCompare > 0;
    }
    final int partitionCompare = candidate.partitionId().compareTo(currentBest.partitionId());
    if (partitionCompare != 0) {
      return partitionCompare < 0;
    }
    final int sourceCompare =
        MemberId.ID_COMPARATOR.compare(candidate.source(), currentBest.source());
    if (sourceCompare != 0) {
      return sourceCompare < 0;
    }
    return compareDestinationTie(
            candidate.destination(), currentBest.destination(), state, addedBrokers)
        < 0;
  }

  private PlanResult handleRepairFailure(
      final ZoneState current,
      final DesiredZone desired,
      final boolean hasBrokerChanges,
      final SearchBudget budget,
      final RepairOutcome repairOutcome) {
    final String detail =
        "could not reduce peak broker load to broker capacity " + desired.brokerCapacity();
    if (hasBrokerChanges) {
      return fallbackToFullGreedyOrThrow(
          current, desired, budget, repairOutcome.exhausted(), detail);
    }
    if (repairOutcome.exhausted()) {
      throw InfeasiblePlacementException.searchExhausted(
          detail + " within " + maxCandidateEvaluations + " candidate evaluations");
    }
    throw InfeasiblePlacementException.noPlanFound("single-move repair " + detail);
  }

  private BalanceOutcome balanceAfterBrokerChange(
      final WorkingState state,
      final List<MemberId> brokers,
      final Set<MemberId> addedBrokers,
      final DesiredZone desired,
      final SearchBudget budget) {
    final long capacity = desired.brokerCapacity();
    final var referenceLayout = PlacementSupport.greedyDescendingShareLayout(desired, false);
    final var referenceLoads = PlacementSupport.computeLoads(brokers, referenceLayout, desired);
    final double refPeakPct = PlacementSupport.peakUtilizationPct(referenceLoads, capacity);
    final double refVariancePctSq =
        PlacementSupport.utilizationVariancePctSq(referenceLoads, capacity);

    final int requiredPopulated = PlacementSupport.requiredPopulatedBrokers(desired);
    final List<PartitionId> orderedPartitions = List.copyOf(desired.partitions());
    final var brokersAscending = new ArrayList<>(brokers);
    final Comparator<MemberId> destinationOrder = destinationComparator(state, addedBrokers);

    while (true) {
      final boolean hasCoverage = state.nonEmptyBrokerCount() >= requiredPopulated;
      final boolean peakGoodEnough =
          closeEnough(
              state.peakUtilizationPct(capacity),
              refPeakPct,
              PEAK_ABSOLUTE_TOLERANCE_PP,
              PEAK_RELATIVE_TOLERANCE);
      final boolean spreadGoodEnough =
          closeEnough(
              state.utilizationVariancePctSq(capacity),
              refVariancePctSq,
              VARIANCE_ABSOLUTE_TOLERANCE_PP_SQ,
              VARIANCE_RELATIVE_TOLERANCE);
      if (hasCoverage && peakGoodEnough && spreadGoodEnough) {
        return BalanceOutcome.completed();
      }

      brokersAscending.sort(destinationOrder);
      final BalanceMoveSearch moveSearch =
          findBestBalanceMove(
              state, brokersAscending, addedBrokers, desired, orderedPartitions, budget);
      if (moveSearch.exhausted()) {
        return hasCoverage ? BalanceOutcome.completed() : BalanceOutcome.needsFallbackOutcome(true);
      }
      final BalanceCandidate best = moveSearch.candidate();
      if (best == null) {
        return hasCoverage
            ? BalanceOutcome.completed()
            : BalanceOutcome.needsFallbackOutcome(false);
      }
      state.moveReplica(best.partitionId(), best.source(), best.destination(), best.share());
    }
  }

  private static BalanceMoveSearch findBestBalanceMove(
      final WorkingState state,
      final List<MemberId> brokersAscending,
      final Set<MemberId> addedBrokers,
      final DesiredZone desired,
      final List<PartitionId> orderedPartitions,
      final SearchBudget budget) {
    BalanceCandidate best = null;
    for (final PartitionId partitionId : orderedPartitions) {
      if (!budget.tryConsume()) {
        return BalanceMoveSearch.exhaustedSearch();
      }
      final var hosts = state.hostsOf(partitionId);
      final var source = findHighestLoadedHost(hosts, state);
      final var destination = findFirstNonHost(brokersAscending, hosts);
      if (destination == null) {
        continue;
      }
      final long share = desired.shareOf(partitionId);
      final long difference = state.loadOf(source) - share - state.loadOf(destination);
      if (difference <= 0) {
        continue;
      }
      final double gain = (double) share * difference;
      // Partitions are scanned in ID order, so keep the first otherwise equal candidate.
      if (best == null
          || gain > best.gain()
          || (gain == best.gain()
              && compareDestinationTie(destination, best.destination(), state, addedBrokers) < 0)) {
        best = new BalanceCandidate(partitionId, source, destination, share, gain);
      }
    }
    return BalanceMoveSearch.completed(best);
  }

  private static MemberId findHighestLoadedHost(
      final Set<MemberId> hosts, final WorkingState state) {
    MemberId best = null;
    long bestLoad = -1L;
    for (final MemberId host : hosts) {
      final long load = state.loadOf(host);
      if (best == null
          || load > bestLoad
          || (load == bestLoad && MemberId.ID_COMPARATOR.compare(host, best) < 0)) {
        best = host;
        bestLoad = load;
      }
    }
    return Objects.requireNonNull(best, "Partition must have at least one host");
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

  private static Comparator<MemberId> destinationComparator(
      final WorkingState state, final Set<MemberId> addedBrokers) {
    return (left, right) -> {
      final long leftLoad = state.loadOf(left);
      final long rightLoad = state.loadOf(right);
      if (leftLoad != rightLoad) {
        return Long.compare(leftLoad, rightLoad);
      }
      return compareDestinationTie(left, right, state, addedBrokers);
    };
  }

  private static int compareDestinationTie(
      final MemberId left,
      final MemberId right,
      final WorkingState state,
      final Set<MemberId> addedBrokers) {
    final boolean leftEmptyNew = state.loadOf(left) == 0L && addedBrokers.contains(left);
    final boolean rightEmptyNew = state.loadOf(right) == 0L && addedBrokers.contains(right);
    if (leftEmptyNew != rightEmptyNew) {
      return leftEmptyNew ? -1 : 1;
    }
    return MemberId.ID_COMPARATOR.compare(left, right);
  }

  private static boolean closeEnough(
      final double value,
      final double reference,
      final double absoluteTolerance,
      final double relativeTolerance) {
    return value <= reference + Math.max(absoluteTolerance, relativeTolerance * reference);
  }

  private PlanResult fallbackToFullGreedyOrThrow(
      final ZoneState current,
      final DesiredZone desired,
      final SearchBudget budget,
      final boolean exhausted,
      final String detail) {
    try {
      final ZonePlacement fallbackTarget = fullGreedy.plan(current, desired);
      return new PlanResult(fallbackTarget, budget.evaluations(), exhausted, true);
    } catch (final InfeasiblePlacementException fallbackFailure) {
      if (exhausted) {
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

  record PlanResult(
      ZonePlacement placement,
      long candidateEvaluations,
      boolean budgetExhausted,
      boolean usedFullFallback) {}

  private static final class SearchBudget {

    private final long maxEvaluations;
    private long evaluations;
    private boolean exhausted;

    private SearchBudget(final long maxEvaluations) {
      this.maxEvaluations = maxEvaluations;
    }

    private boolean tryConsume() {
      if (evaluations >= maxEvaluations) {
        exhausted = true;
        return false;
      }
      evaluations++;
      return true;
    }

    private long evaluations() {
      return evaluations;
    }

    private boolean isExhausted() {
      return exhausted;
    }
  }

  private static final class WorkingState {

    private final Map<PartitionId, Set<MemberId>> layout;
    private final Map<MemberId, Long> loads;

    private WorkingState(
        final Map<PartitionId, Set<MemberId>> layout, final Map<MemberId, Long> loads) {
      this.layout = layout;
      this.loads = loads;
    }

    private static WorkingState fromKept(
        final ZoneState current, final DesiredZone desired, final List<MemberId> brokers) {
      final var loads = new LinkedHashMap<MemberId, Long>(brokers.size());
      for (final MemberId broker : brokers) {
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
          final MemberId heaviest = findHostToTrim(hosts);
          hosts.remove(heaviest);
          loads.put(heaviest, loadOf(heaviest) - share);
        }
      }
    }

    private MemberId findHostToTrim(final Set<MemberId> hosts) {
      MemberId best = null;
      long bestLoad = -1L;
      for (final MemberId host : hosts) {
        final long load = loadOf(host);
        if (best == null
            || load > bestLoad
            || (load == bestLoad && MemberId.ID_COMPARATOR.compare(host, best) > 0)) {
          best = host;
          bestLoad = load;
        }
      }
      return Objects.requireNonNull(best, "Hosts set must not be empty");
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

  private record RepairCandidate(
      PartitionId partitionId,
      MemberId source,
      MemberId destination,
      long share,
      long sourceLoad,
      long relief,
      double gain) {}

  private record RepairMoveSearch(@Nullable RepairCandidate candidate, boolean exhausted) {

    private static RepairMoveSearch completed(final @Nullable RepairCandidate candidate) {
      return new RepairMoveSearch(candidate, false);
    }

    private static RepairMoveSearch exhaustedSearch() {
      return new RepairMoveSearch(null, true);
    }
  }

  private record RepairOutcome(@Nullable WorkingState state, boolean exhausted) {

    private static RepairOutcome succeededOutcome(final WorkingState state) {
      return new RepairOutcome(state, false);
    }

    private static RepairOutcome failedOutcome() {
      return new RepairOutcome(null, false);
    }

    private static RepairOutcome exhaustedOutcome() {
      return new RepairOutcome(null, true);
    }

    private boolean succeeded() {
      return state != null;
    }
  }

  private record BalanceCandidate(
      PartitionId partitionId, MemberId source, MemberId destination, long share, double gain) {}

  private record BalanceMoveSearch(@Nullable BalanceCandidate candidate, boolean exhausted) {

    private static BalanceMoveSearch completed(final @Nullable BalanceCandidate candidate) {
      return new BalanceMoveSearch(candidate, false);
    }

    private static BalanceMoveSearch exhaustedSearch() {
      return new BalanceMoveSearch(null, true);
    }
  }

  private record BalanceOutcome(boolean needsFallback, boolean exhausted) {

    private static BalanceOutcome completed() {
      return new BalanceOutcome(false, false);
    }

    private static BalanceOutcome needsFallbackOutcome(final boolean exhausted) {
      return new BalanceOutcome(true, exhausted);
    }
  }
}
