/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.configuration;

import io.atomix.cluster.ClusterConfig;
import io.atomix.cluster.MemberId;
import io.camunda.application.commons.actor.ActorSchedulerConfiguration.SchedulerConfiguration;
import io.camunda.application.commons.actor.ActorSchedulerConfiguration.SchedulerIdentity;
import io.camunda.application.commons.broker.client.BrokerClientConfiguration.BrokerClientCfg;
import io.camunda.application.commons.condition.ConditionalOnAnyHttpGatewayEnabled;
import io.camunda.application.commons.configuration.WorkingDirectoryConfiguration.WorkingDirectory;
import io.camunda.application.commons.job.HttpJobHandlerConfiguration.ActivateJobHandlerConfiguration;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.beans.BrokerBasedProperties;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.configuration.system.CpuAllocation.CpuAllocationMode;
import io.camunda.zeebe.broker.ResolvedDataDirectory;
import io.camunda.zeebe.broker.clustering.ClusterConfigFactory;
import io.camunda.zeebe.dynamic.nodeid.NodeIdProvider;
import io.camunda.zeebe.gateway.RestApiCompositeFilter;
import io.camunda.zeebe.gateway.impl.configuration.FilterCfg;
import io.camunda.zeebe.gateway.rest.impl.filters.FilterRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.Filter;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile(value = {"broker", "restore"})
public class BrokerBasedConfiguration {
  private static final Logger LOG = LoggerFactory.getLogger(BrokerBasedConfiguration.class);

  private final WorkingDirectory workingDirectory;
  private final BrokerBasedProperties properties;
  private final LifecycleProperties lifecycle;
  private final PhysicalTenantResolver physicalTenantResolver;

  @Autowired
  public BrokerBasedConfiguration(
      final WorkingDirectory workingDirectory,
      final NodeIdProvider nodeIdProvider,
      final BrokerBasedProperties properties,
      final LifecycleProperties lifecycle,
      final PhysicalTenantResolver physicalTenantResolver) {
    this.workingDirectory = workingDirectory;
    this.properties = properties;
    this.lifecycle = lifecycle;
    this.physicalTenantResolver = physicalTenantResolver;

    final var cluster = properties.getCluster();
    final var currentInstance = nodeIdProvider.currentNodeInstance();
    cluster.setNodeId(currentInstance.id());
    cluster.setNodeVersion(currentInstance.version().version());
    properties.init(workingDirectory.path().toAbsolutePath().toString());
  }

  public BrokerBasedProperties config() {
    return properties;
  }

  /**
   * Adds a {@code broker-id} common tag to all broker metrics, set to the broker's member id
   * ({@code $zone_$nodeId}, or the bare {@code $nodeId} when no zone is configured).
   */
  @Bean
  public MeterRegistryCustomizer<MeterRegistry> brokerIdMeterRegistryCustomizer() {
    final var cluster = properties.getCluster();
    final var brokerId = MemberId.memberIdString(cluster.getZone(), cluster.getNodeId());
    return registry -> registry.config().commonTags("broker-id", brokerId);
  }

  public WorkingDirectory workingDirectory() {
    return workingDirectory;
  }

  /** The configured partition count of each physical tenant, as the cluster would bootstrap. */
  private Map<String, Integer> partitionCountPerTenant() {
    return physicalTenantResolver.getAll().entrySet().stream()
        .collect(
            Collectors.toMap(
                Map.Entry::getKey, tenant -> tenant.getValue().getCluster().getPartitionCount()));
  }

  @Bean
  public BrokerClientCfg brokerClientConfig() {
    return new BrokerClientCfg(properties.getGateway().getCluster().getRequestTimeout());
  }

  @Bean
  public ActorPoolSizing actorPoolSizing(final ResolvedDataDirectory resolvedDataDirectory) {
    return new ActorPoolSizing(properties, resolvedDataDirectory, partitionCountPerTenant());
  }

  @Bean
  public SchedulerIdentity schedulerIdentity() {
    return new SchedulerIdentity("Broker", properties.getCluster().getMemberId().id());
  }

  @Bean
  public SchedulerConfiguration schedulerConfiguration(final ActorPoolSizing actorPoolSizing) {
    final var threadCfg = properties.getThreads();
    final var threadCounts = actorPoolSizing.sharedCounts();
    final var metricsEnabled = properties.getExperimental().getFeatures().isEnableActorMetrics();
    final var identity = schedulerIdentity();
    // with the gateway next to the broker, the gateway side gets its own actor threads, so that
    // it does not compete with the partitions for the broker threads
    final var gatewayCpuThreads =
        properties.getGateway().isEnable()
            ? properties.getGateway().getThreads().getManagementThreads()
            : 0;
    final var cpuAllocationFixed =
        physicalTenantResolver
                .forPhysicalTenant(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
                .getSystem()
                .getCpuAllocation()
                .getMode()
            == CpuAllocationMode.FIXED;
    final var tenantGatewayActorPoolEnabled =
        gatewayCpuThreads > 0 && threadCfg.isPhysicalTenantActorPoolEnabled() && cpuAllocationFixed;
    return new SchedulerConfiguration(
        threadCounts.cpu(),
        threadCounts.io(),
        gatewayCpuThreads,
        metricsEnabled,
        identity.prefix(),
        identity.nodeId(),
        threadCfg.isPhysicalTenantActorPoolEnabled(),
        tenantGatewayActorPoolEnabled);
  }

  /**
   * Registers the user-defined REST API filters configured under {@code
   * zeebe.broker.gateway.filters}.
   *
   * <p>Returned as a {@link FilterRegistrationBean} rather than a bare {@link
   * org.springframework.web.filter.CompositeFilter} bean so the registration can be switched off.
   * Spring Boot maps every {@link Filter}-typed bean onto {@code /*}, and configuring no filters is
   * the common case, so the registration is disabled unless at least one filter was loaded.
   *
   * <p>An empty composite filter is not inert, so this is a behaviour change for deployments with
   * no filters configured. {@link RestApiCompositeFilter} wraps the rest of the chain in a {@code
   * catch (Exception)} that renders a {@code 500} {@code application/problem+json} body titled
   * "Filter issue"; with an empty filter list {@code CompositeFilter} invokes the original chain
   * directly, so that catch-all still applied to everything downstream — including the {@code
   * DispatcherServlet}, since the registration has the lowest precedence and is therefore the
   * innermost filter. Once the registration is disabled those exceptions take the container's error
   * dispatch to {@code /error}, where {@code GlobalErrorController} answers with the same status
   * and content type and the title "Internal Server Error". {@code /error} is listed in {@code
   * SecurityPaths.UNPROTECTED_PATHS}, so the re-entry into the security chains on the error
   * dispatch is served by the unprotected chain and an anonymous request still sees the 500.
   */
  @ConditionalOnAnyHttpGatewayEnabled
  @Bean
  public FilterRegistrationBean<RestApiCompositeFilter> restApiCompositeFilter() {
    final List<FilterCfg> filterCfgs = properties.getGateway().getFilters();
    final List<Filter> filters = new FilterRepository().load(filterCfgs).instantiate().toList();

    final var registration = new FilterRegistrationBean<>(new RestApiCompositeFilter(filters));
    registration.setEnabled(!filters.isEmpty());
    return registration;
  }

  @Bean
  public ActivateJobHandlerConfiguration activateJobHandlerConfiguration() {
    return new ActivateJobHandlerConfiguration(
        "ActivateJobsHandlerRest-Broker",
        properties.getGateway().getLongPolling(),
        properties.getGateway().getNetwork().getMaxMessageSize());
  }

  public Duration shutdownTimeout() {
    return lifecycle.getTimeoutPerShutdownPhase();
  }

  @Bean
  public ClusterConfig clusterConfig() {
    final var configFactory = new ClusterConfigFactory();
    return configFactory.mapConfiguration(properties);
  }

  @Bean
  public @Nullable String clusterId() {
    return properties.getCluster().getClusterId();
  }
}
