/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import io.camunda.application.commons.pt.PerTenantSchemaInitialization.Deferral;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.dynamic.config.state.Mode;
import io.camunda.zeebe.util.VisibleForTesting;
import java.time.Duration;
import java.util.function.Predicate;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Whether a physical tenant's schema must be left alone because the tenant is being recovered.
 * Applying it mid-recovery is not merely redundant: an Elasticsearch/OpenSearch snapshot cannot be
 * restored into indices that already exist, so a node that creates them breaks the restore it came
 * up into.
 *
 * <p>Most of the answer belongs to {@link BrokerTopologyManager#isRecoveringOrUnknown(String)},
 * which already holds off on a tenant whose mode is not known yet wherever an answer is coming -
 * brokers of the tenant are visible in the cluster membership, so one of them will gossip the
 * configuration that carries it. This class adds the one thing a stateless check cannot: a bounded
 * wait for the case where that does not hold.
 *
 * <p>That case is a node that has discovered no broker of the tenant, and it is ambiguous exactly
 * once, at startup: either there genuinely is no cluster - nothing is recovering, and something has
 * to create the schema - or discovery simply has not completed yet, in which case answering now
 * races a restore. Discovery is network I/O that normally lands in well under a second, so a short
 * wait resolves the ambiguity almost always, and expires into today's behaviour when it does not.
 *
 * <p>The wait is bounded rather than open-ended because a node that can see no cluster is not one
 * that should park: on a gateway, broker visibility is a liveness concern ({@code
 * livenessGatewayClusterAwareness}), so such a node is restarted by its orchestrator rather than
 * left waiting. An unbounded wait would only add a second, redundant signal on the readiness probe
 * - and would never get to lift.
 *
 * <p>A broker is covered by the same wait rather than by a guarantee of its own. It loads its
 * cluster configuration early in the gated part of its startup, so the grace is ample; the residual
 * case is a broker so wedged that it has not read a local file within the grace, which is a node in
 * trouble for reasons this check cannot repair.
 *
 * <p>A broker that refused to start, because its binary misses a capability that the cluster has
 * enabled, never runs the gated part, so it never learns whether a tenant is recovering. When every
 * broker refused, none of them publishes its partitions either, and the wait above would run out
 * into creating the indices of a tenant that is being restored. Such a broker runs no partitions,
 * so it has nothing to gain from the schema: it holds back every tenant until it is restarted with
 * a binary that supports the cluster, and reports the refusal, not a recovery, as the reason. The
 * refusal is known at the end of the core part of its startup, before the point where it would load
 * the configuration, so the same grace covers it.
 *
 * <p>A node without a broker has no such answer. When every broker refused, it sees neither a
 * configuration nor a broker, and after the grace it creates the schema, as for a cluster that does
 * not exist.
 */
@NullMarked
public final class SchemaInitializationRecoveryCheck implements Predicate<String> {

  /**
   * Comfortably longer than cluster membership discovery, and comfortably shorter than the grace
   * the gateway's liveness indicators allow before a restart - a wait that outlasts those would be
   * decided by the orchestrator rather than by this check.
   */
  @VisibleForTesting static final Duration DEFAULT_DISCOVERY_GRACE = Duration.ofSeconds(5);

  private final BrokerTopologyManager topologyManager;
  private final @Nullable SpringBrokerBridge brokerBridge;
  private final long graceExpiresAtNanos;

  /**
   * @param brokerBridge the bridge to the local broker, or {@code null} on a node without a broker
   */
  public SchemaInitializationRecoveryCheck(
      final BrokerTopologyManager topologyManager,
      final @Nullable SpringBrokerBridge brokerBridge) {
    this(topologyManager, brokerBridge, DEFAULT_DISCOVERY_GRACE);
  }

  @VisibleForTesting
  SchemaInitializationRecoveryCheck(
      final BrokerTopologyManager topologyManager,
      final @Nullable SpringBrokerBridge brokerBridge,
      final Duration discoveryGrace) {
    this.topologyManager = topologyManager;
    this.brokerBridge = brokerBridge;
    graceExpiresAtNanos = System.nanoTime() + discoveryGrace.toNanos();
  }

  @Override
  public boolean test(final String physicalTenantId) {
    return shouldDefer(physicalTenantId) != Deferral.NONE;
  }

  /** Returns whether initialization should proceed, be deferred, or wait for discovery. */
  public Deferral shouldDefer(final String physicalTenantId) {
    if (isLocalBrokerRefused()) {
      return Deferral.BROKER_REFUSED;
    }

    final var partitionGroup =
        topologyManager.getClusterConfiguration().partitionGroup(physicalTenantId);
    final boolean recovering =
        partitionGroup == null
            || partitionGroup.members().isEmpty()
            || partitionGroup.members().values().stream()
                .anyMatch(member -> member.mode() == Mode.RECOVERING);
    if (!recovering) {
      return Deferral.NONE;
    }

    final boolean knownConfiguration =
        partitionGroup != null && !partitionGroup.members().isEmpty();
    final boolean brokersAvailable =
        !topologyManager.getTopology(physicalTenantId).getBrokers().isEmpty();
    if (knownConfiguration || brokersAvailable) {
      return Deferral.DEFERRED;
    }
    return withinDiscoveryGrace() ? Deferral.PENDING : Deferral.NONE;
  }

  private boolean isLocalBrokerRefused() {
    return brokerBridge != null
        && brokerBridge
            .getBrokerHealthCheckService()
            .filter(BrokerHealthCheckService::isRefused)
            .isPresent();
  }

  private boolean withinDiscoveryGrace() {
    return System.nanoTime() - graceExpiresAtNanos < 0;
  }
}
