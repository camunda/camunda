/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import static io.camunda.zeebe.dynamic.config.impl.placement.PlacementSupport.*;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PartitionId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * Incremental zone-local placement strategy: retains existing replicas, places missing replicas,
 * repairs capacity overloads (changed tenants first, then unrestricted from the original state),
 * and improves balance after broker changes with positive squared-load gain moves under a
 * deterministic candidate-evaluation budget.
 *
 * <p>A <em>repair move</em> relocates one replica from an over-capacity host to a destination that
 * can absorb its share, reducing the peak load. A <em>balance move</em> relocates one replica to
 * improve load balance after capacity is already satisfied.
 */
final class IncrementalPlacementStrategy {

  static final long DEFAULT_MAX_CANDIDATE_EVALUATIONS = 500_000L;

  static final Tolerance PEAK_TOLERANCE = new Tolerance(2.0, 0.05);
  static final Tolerance VARIANCE_TOLERANCE = new Tolerance(2.0, 0.50);

  private final long maxCandidateEvaluations;
  private final Tolerance peakTolerance;
  private final Tolerance varianceTolerance;

  IncrementalPlacementStrategy() {
    this(DEFAULT_MAX_CANDIDATE_EVALUATIONS);
  }

  IncrementalPlacementStrategy(final long maxCandidateEvaluations) {
    this(maxCandidateEvaluations, PEAK_TOLERANCE, VARIANCE_TOLERANCE);
  }

  IncrementalPlacementStrategy(
      final long maxCandidateEvaluations,
      final Tolerance peakTolerance,
      final Tolerance varianceTolerance) {
    this.peakTolerance = peakTolerance;
    this.varianceTolerance = varianceTolerance;
    if (maxCandidateEvaluations < 0L) {
      throw new IllegalArgumentException(
          "maxCandidateEvaluations must be >= 0, but was " + maxCandidateEvaluations);
    }
    this.maxCandidateEvaluations = maxCandidateEvaluations;
  }

  ZonePlacement planFromScratch(final DesiredZone desired) {
    return fromScratch(desired, CapacityPolicy.ENFORCE).toPlacement();
  }

  private WorkingState fromScratch(final DesiredZone desired, final CapacityPolicy policy) {
    validateFeasibilityLowerBounds(desired);
    final var empty = ZoneState.empty();
    final var state = WorkingState.retainExisting(empty, desired);
    new ZonePlanner(empty, desired).placeMissingReplicas(state, policy);
    return state;
  }

  ZonePlacement plan(final ZoneState current, final DesiredZone desired) {
    return planWithStats(current, desired).placement();
  }

  PlanResult planWithStats(final ZoneState current, final DesiredZone desired) {
    if (desired.partitions().isEmpty()) {
      return new PlanResult(ZonePlacement.empty(), 0L, false, PlanSource.INCREMENTAL);
    }
    return new ZonePlanner(current, desired).plan();
  }

  private static Set<String> computeIncreasedShareTenants(
      final ZoneState current, final DesiredZone desired) {
    final var increased = new HashSet<String>();
    current
        .tenantShares()
        .forEach(
            (tenant, share) -> {
              if (desired.tenantShares().getOrDefault(tenant, 0.0) > share) {
                increased.add(tenant);
              }
            });
    return increased;
  }

  private static @Nullable MemberId findFirstNonHost(
      final List<MemberId> rankedDestinations, final Set<MemberId> hosts) {
    for (final var broker : rankedDestinations) {
      if (!hosts.contains(broker)) {
        return broker;
      }
    }
    return null;
  }

  /**
   * Returns half the reduction in the sum of squared broker loads when moving {@code share} from a
   * broker at {@code sourceLoad} to one at {@code destinationLoad}. Since the total load is fixed,
   * this is proportional to the reduction in load variance.
   *
   * <p>Variance is defined through squared loads, but a move changes only the source and
   * destination loads while keeping their sum constant. Expanding the squares therefore reduces to
   * this expression, so no separate squared-load calculation is needed.
   *
   * <p>The score is {@code old - new} (a reduction), not {@code new - old} (a delta), because the
   * search maximizes a benefit: a positive gain means the move improves balance, and a non-positive
   * gain is skipped. Using {@code new - old} would make improving moves negative and require
   * inverting every comparison.
   *
   * <p>See the <a
   * href="../../../../../../../../../../../docs/share-aware-placement.md#balance-gain-and-variance">balance
   * gain derivation</a>.
   */
  private static double balanceGain(
      final double sourceLoad, final double destinationLoad, final double share) {
    return share * (sourceLoad - share - destinationLoad);
  }

  private static boolean isBetterRepairScore(
      final double sourceLoad,
      final double relief,
      final double gain,
      final double bestSourceLoad,
      final double bestRelief,
      final double bestGain) {
    if (Double.compare(sourceLoad, bestSourceLoad) != 0) {
      return sourceLoad > bestSourceLoad;
    }
    if (Double.compare(relief, bestRelief) != 0) {
      return relief > bestRelief;
    }
    return Double.compare(gain, bestGain) > 0;
  }

  /** A single replica relocation, used for both repair and balance moves. */
  private record Move(PartitionId partition, MemberId source, MemberId destination, double share) {}

  private record BalanceGoal(
      double capacity, int requiredPopulated, double maxPeakPct, double maxVariancePctSq) {
    boolean hasCoverage(final WorkingState state) {
      return state.nonEmptyBrokerCount() >= requiredPopulated;
    }

    boolean isSatisfiedBy(final WorkingState state) {
      return state.peakUtilizationPct(capacity) <= maxPeakPct
          && state.utilizationVariancePctSq(capacity) <= maxVariancePctSq
          && hasCoverage(state);
    }
  }

  record Tolerance(double absolute, double relative) {
    double upperBound(final double reference) {
      return reference + Math.max(absolute, relative * reference);
    }
  }

  /**
   * Whether intermediate placement may exceed broker capacity. {@link #ENFORCE} rejects any replica
   * placement that would overflow a broker. {@link #ALLOW_OVERLOAD} permits temporary overloads for
   * bounded repair and for the greedy balance reference, never in a returned target.
   */
  private enum CapacityPolicy {
    ENFORCE,
    ALLOW_OVERLOAD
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
    // Re-ranked by destination preference in sortDestinations before findFirstNonHost uses it.
    private final List<MemberId> rankedDestinations;
    private long candidateEvaluations;
    private boolean budgetExhausted;

    private ZonePlanner(final ZoneState current, final DesiredZone desired) {
      this.current = current;
      this.desired = desired;
      hasBrokerChanges = !desired.brokers().equals(current.brokers());
      increasedShareTenants = computeIncreasedShareTenants(current, desired);
      rankedDestinations = new ArrayList<>(desired.brokers());
    }

    private PlanResult plan() {
      validateFeasibilityLowerBounds(desired);
      final var retained = WorkingState.retainExisting(current, desired);
      final var addsTenant =
          !current.tenantShares().keySet().containsAll(desired.tenantShares().keySet());
      final var canRepair =
          hasBrokerChanges
              || addsTenant
              || !increasedShareTenants.isEmpty()
              || exceedsCapacity(retained.maxLoad(), desired.brokerCapacity());
      placeMissingReplicas(
          retained, canRepair ? CapacityPolicy.ALLOW_OVERLOAD : CapacityPolicy.ENFORCE);

      // First try to repair the overload using only replicas of tenants whose share increased.
      // If that gets stuck, restart from the retained layout and allow moves from any tenant.
      boolean repairOnlyIncreasedTenants =
          !increasedShareTenants.isEmpty()
              && exceedsCapacity(retained.maxLoad(), desired.brokerCapacity());
      // Work on a copy so the retained layout stays available for a tenant-only rollback.
      var state = retained.copy();
      var candidates =
          repairOnlyIncreasedTenants ? partitionsOfIncreasedTenants() : desired.partitions();

      while (exceedsCapacity(state.maxLoad(), desired.brokerCapacity())) {
        final var move = findBestRepairMove(state, candidates);
        if (move != null) {
          state.apply(move);
        } else if (repairOnlyIncreasedTenants && !budgetExhausted) {
          // Discard partial increased-tenant repairs before allowing moves from other tenants.
          // No further rollback is needed, so reuse the retained layout directly.
          repairOnlyIncreasedTenants = false;
          state = retained;
          candidates = desired.partitions();
        } else {
          return handleRepairFailure();
        }
      }

      if (hasBrokerChanges) {
        final var goal = balanceGoal();
        while (!goal.isSatisfiedBy(state)) {
          final var move = findBestBalanceMove(state);
          if (move == null) {
            break;
          }
          state.apply(move);
        }
        if (!goal.hasCoverage(state)) {
          return fallbackToFullGreedyOrThrow(
              "could not achieve mandatory broker coverage after broker change");
        }
      }

      final var target = state.toPlacement();
      verifyTargetInvariants(target, desired);
      return finish(target);
    }

    private void placeMissingReplicas(
        final WorkingState state, final CapacityPolicy capacityPolicy) {
      final var rf = desired.replicationFactor();
      final var missing =
          desired.partitions().stream()
              .filter(partition -> state.hostsOf(partition).size() < rf)
              .toList();

      final var byLoad = destinationOrder(state);
      for (final var partition : sortPartitionsByShareDescending(missing, desired)) {
        final var share = desired.shareOf(partition);
        final var selected =
            GreedyReplicaSelector.select(desired.brokers(), state.hostsOf(partition), rf, byLoad);
        for (final var broker : selected) {
          if (capacityPolicy == CapacityPolicy.ENFORCE
              && exceedsCapacity(state.loadOf(broker) + share, desired.brokerCapacity())) {
            throw InfeasiblePlacementException.noPlanFound(
                "could not place partition "
                    + partition
                    + " without moving existing replicas or exceeding broker capacity "
                    + desired.brokerCapacity());
          }
          state.addReplica(partition, broker, share);
        }
      }
      if (capacityPolicy == CapacityPolicy.ENFORCE) {
        verifyTargetInvariants(state.toPlacement(), desired);
      }
    }

    private SortedSet<PartitionId> partitionsOfIncreasedTenants() {
      final var partitions = new TreeSet<PartitionId>();
      for (final var partition : desired.partitions()) {
        if (increasedShareTenants.contains(partition.group())) {
          partitions.add(partition);
        }
      }
      return partitions;
    }

    /**
     * Finds the best single relocation from an over-capacity source broker to the least-loaded
     * non-host destination, provided the destination can absorb the share without exceeding
     * capacity. Candidates are ranked by highest source load, then largest overload relief, then
     * largest balance gain; ties keep the first partition in candidate order. Returns {@code null}
     * when no move is possible or the evaluation budget is exhausted.
     */
    private @Nullable Move findBestRepairMove(
        final WorkingState state, final SortedSet<PartitionId> candidatePartitions) {
      sortDestinations(state);
      final var capacity = desired.brokerCapacity();
      Move best = null;
      double bestSourceLoad = 0.0;
      double bestRelief = 0.0;
      double bestGain = 0.0;

      for (final var partitionId : candidatePartitions) {
        if (!consumeEvaluation()) {
          return null;
        }
        final var hosts = state.hostsOf(partitionId);
        final var source = state.heaviestHost(hosts);
        final var sourceLoad = state.loadOf(source);
        if (!exceedsCapacity(sourceLoad, capacity)) {
          continue;
        }
        final var destination = findFirstNonHost(rankedDestinations, hosts);
        if (destination == null) {
          continue;
        }
        final var share = desired.shareOf(partitionId);
        final var destinationLoad = state.loadOf(destination);
        if (exceedsCapacity(destinationLoad + share, capacity)) {
          continue;
        }
        final var relief = Math.min(sourceLoad - capacity, share);
        final var gain = balanceGain(sourceLoad, destinationLoad, share);
        // Candidate partitions are ordered by PartitionId, so equal scores keep the first one.
        if (best == null
            || isBetterRepairScore(
                sourceLoad, relief, gain, bestSourceLoad, bestRelief, bestGain)) {
          best = new Move(partitionId, source, destination, share);
          bestSourceLoad = sourceLoad;
          bestRelief = relief;
          bestGain = gain;
        }
      }

      return best;
    }

    private PlanResult handleRepairFailure() {
      final var detail = repairFailureDetail();
      if (hasBrokerChanges) {
        return fallbackToFullGreedyOrThrow(detail);
      }
      if (budgetExhausted) {
        throw InfeasiblePlacementException.searchExhausted(
            detail + " within " + maxCandidateEvaluations + " candidate evaluations");
      }
      throw InfeasiblePlacementException.noPlanFound("single-move repair " + detail);
    }

    private String repairFailureDetail() {
      final var base =
          "could not reduce peak broker load to broker capacity " + desired.brokerCapacity();
      final var addedPartitions =
          desired.partitions().stream()
              .filter(partition -> !current.placement().assignments().containsKey(partition))
              .sorted()
              .toList();
      if (addedPartitions.isEmpty()) {
        return base;
      }
      final var described =
          String.join(
              ", ",
              addedPartitions.stream()
                  .map(partition -> partition + " (share " + desired.shareOf(partition) + ")")
                  .toList());
      return base + "; added partitions: " + described;
    }

    private BalanceGoal balanceGoal() {
      final var capacity = desired.brokerCapacity();
      final var reference = fromScratch(desired, CapacityPolicy.ALLOW_OVERLOAD);
      final var maxPeakPct = peakTolerance.upperBound(reference.peakUtilizationPct(capacity));
      final var maxVariancePctSq =
          varianceTolerance.upperBound(reference.utilizationVariancePctSq(capacity));

      return new BalanceGoal(
          capacity, requiredPopulatedBrokers(desired), maxPeakPct, maxVariancePctSq);
    }

    /**
     * Finds the single relocation with the largest positive balance gain, moving a replica from its
     * heaviest host to the least-loaded non-host destination. Equal gains prefer the better
     * destination tie-break; equal gains and destinations keep the first partition in ID order.
     * Returns {@code null} when no move improves balance or the evaluation budget is exhausted.
     */
    private @Nullable Move findBestBalanceMove(final WorkingState state) {
      sortDestinations(state);
      Move best = null;
      double bestGain = 0.0;

      for (final var partitionId : desired.partitions()) {
        if (!consumeEvaluation()) {
          return null;
        }
        final var hosts = state.hostsOf(partitionId);
        final var destination = findFirstNonHost(rankedDestinations, hosts);
        if (destination == null) {
          continue;
        }
        final var source = state.heaviestHost(hosts);
        final var share = desired.shareOf(partitionId);
        final var gain = balanceGain(state.loadOf(source), state.loadOf(destination), share);
        if (gain <= 0.0) {
          continue;
        }
        // Partitions are scanned in ID order, so equal gain and destination keeps the first one.
        if (best == null
            || gain > bestGain
            || (gain == bestGain
                && compareDestinationTie(destination, best.destination(), state) < 0)) {
          best = new Move(partitionId, source, destination, share);
          bestGain = gain;
        }
      }

      return best;
    }

    private void sortDestinations(final WorkingState state) {
      rankedDestinations.sort(destinationOrder(state));
    }

    private Comparator<MemberId> destinationOrder(final WorkingState state) {
      return (left, right) -> compareDestinations(left, right, state);
    }

    private int compareDestinations(
        final MemberId left, final MemberId right, final WorkingState state) {
      final var leftLoad = state.loadOf(left);
      final var rightLoad = state.loadOf(right);
      if (leftLoad != rightLoad) {
        return Double.compare(leftLoad, rightLoad);
      }
      return compareDestinationTie(left, right, state);
    }

    private int compareDestinationTie(
        final MemberId left, final MemberId right, final WorkingState state) {
      final var leftEmptyNew = isNewEmptyBroker(left, state);
      final var rightEmptyNew = isNewEmptyBroker(right, state);
      if (leftEmptyNew != rightEmptyNew) {
        return leftEmptyNew ? -1 : 1;
      }
      return MemberId.ID_COMPARATOR.compare(left, right);
    }

    private boolean isNewEmptyBroker(final MemberId broker, final WorkingState state) {
      return state.loadOf(broker) == 0.0 && !current.brokers().contains(broker);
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
        final var fallbackTarget = planFromScratch(desired);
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
    private final Map<MemberId, Double> loads;

    private WorkingState(
        final Map<PartitionId, Set<MemberId>> layout, final Map<MemberId, Double> loads) {
      this.layout = layout;
      this.loads = loads;
    }

    /**
     * Builds the starting working state for a plan: for each desired partition, keeps only replicas
     * already placed on brokers in the desired zone, trims any excess replicas above the desired
     * replication factor (dropping the heaviest host first), and accounts loads using the desired
     * tenant shares.
     */
    private static WorkingState retainExisting(final ZoneState current, final DesiredZone desired) {
      final var layout = new HashMap<PartitionId, Set<MemberId>>(desired.partitions().size());
      for (final var partition : desired.partitions()) {
        final var retained = new HashSet<>(current.placement().hostsOf(partition));
        retained.retainAll(desired.brokers());
        layout.put(partition, retained);
      }
      final var state =
          new WorkingState(layout, computeLoads(desired.brokers(), layout, desired.tenantShares()));
      state.trimExcessReplicas(desired);
      return state;
    }

    private void trimExcessReplicas(final DesiredZone desired) {
      final var rf = desired.replicationFactor();
      for (final var partitionId : desired.partitions()) {
        final var hosts = hostsOf(partitionId);
        final var share = desired.shareOf(partitionId);
        while (hosts.size() > rf) {
          final var heaviest = heaviestHost(hosts, HIGHEST_ID_FIRST);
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
      double bestLoad = -1.0;
      for (final var host : hosts) {
        final var load = loadOf(host);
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
      final var layoutCopy = new HashMap<PartitionId, Set<MemberId>>(layout.size());
      for (final var entry : layout.entrySet()) {
        layoutCopy.put(entry.getKey(), new HashSet<>(entry.getValue()));
      }
      return new WorkingState(layoutCopy, new LinkedHashMap<>(loads));
    }

    private Set<MemberId> hostsOf(final PartitionId partitionId) {
      return Objects.requireNonNull(layout.get(partitionId), "Missing partition layout");
    }

    private double loadOf(final MemberId broker) {
      return PlacementSupport.loadOf(loads, broker);
    }

    private void addReplica(
        final PartitionId partitionId, final MemberId broker, final double share) {
      hostsOf(partitionId).add(broker);
      loads.put(broker, loadOf(broker) + share);
    }

    private void apply(final Move move) {
      hostsOf(move.partition()).remove(move.source());
      loads.put(move.source(), loadOf(move.source()) - move.share());
      addReplica(move.partition(), move.destination(), move.share());
    }

    private double maxLoad() {
      return PlacementSupport.maxLoad(loads);
    }

    private long nonEmptyBrokerCount() {
      return layout.values().stream().flatMap(Set::stream).distinct().count();
    }

    private double peakUtilizationPct(final double brokerCapacity) {
      return PlacementSupport.peakUtilizationPct(loads, brokerCapacity);
    }

    private double utilizationVariancePctSq(final double brokerCapacity) {
      return PlacementSupport.utilizationVariancePctSq(loads, brokerCapacity);
    }

    private ZonePlacement toPlacement() {
      return new ZonePlacement(layout);
    }
  }
}
