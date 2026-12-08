/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.service;

import io.camunda.application.commons.broker.client.BrokerClientConfiguration.BrokerClientCfg;
import io.camunda.application.commons.condition.ConditionalOnAnyHttpGatewayEnabled;
import io.camunda.application.commons.document.CamundaDocumentStoreConfigurationLoader;
import io.camunda.application.commons.secrets.SecretStoreRegistries;
import io.camunda.application.commons.security.AuthorizationCheckerProvider;
import io.camunda.application.commons.security.EngineSecurityConfigFactory;
import io.camunda.cluster.SecondaryStorageReadiness;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.document.store.SimpleDocumentStoreRegistry;
import io.camunda.gateway.protocol.model.JobActivationResult;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.security.api.model.config.AuthorizationsConfiguration;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.core.authz.AuthorizationChecker;
import io.camunda.service.AdHocSubProcessActivityServices;
import io.camunda.service.AgentDefinitionServices;
import io.camunda.service.AgentHistoryServices;
import io.camunda.service.AgentInstanceServices;
import io.camunda.service.ApiServicesExecutorProvider;
import io.camunda.service.AuditLogServices;
import io.camunda.service.AuthorizationServices;
import io.camunda.service.BatchOperationServices;
import io.camunda.service.CaseServices;
import io.camunda.service.ClockServices;
import io.camunda.service.ClusterExportingServices;
import io.camunda.service.ClusterHistoryBackupServices;
import io.camunda.service.ClusterRebalanceServices;
import io.camunda.service.ClusterRecoveryServices;
import io.camunda.service.ClusterRuntimeBackupServices;
import io.camunda.service.ClusterRuntimeBackupServices.PhysicalTenantBackupPort;
import io.camunda.service.ClusterStatusServices;
import io.camunda.service.ClusterTopologyServices;
import io.camunda.service.ClusterUpgradeStatusServices;
import io.camunda.service.ClusterVariableServices;
import io.camunda.service.ConditionalServices;
import io.camunda.service.DecisionDefinitionServices;
import io.camunda.service.DecisionInstanceServices;
import io.camunda.service.DecisionRequirementsServices;
import io.camunda.service.DocumentServices;
import io.camunda.service.ElementInstanceServices;
import io.camunda.service.ExportingServices;
import io.camunda.service.ExpressionServices;
import io.camunda.service.FormServices;
import io.camunda.service.GlobalListenerServices;
import io.camunda.service.GroupServices;
import io.camunda.service.HistoryBackupServices;
import io.camunda.service.IncidentServices;
import io.camunda.service.JobServices;
import io.camunda.service.ManagementServices;
import io.camunda.service.MappingRuleServices;
import io.camunda.service.MessageServices;
import io.camunda.service.MessageSubscriptionServices;
import io.camunda.service.MigrationStatusAggregator;
import io.camunda.service.ProbeServices;
import io.camunda.service.ProcessDefinitionServices;
import io.camunda.service.ProcessInstanceServices;
import io.camunda.service.RecoveryServices;
import io.camunda.service.ResourceServices;
import io.camunda.service.RoleServices;
import io.camunda.service.RuntimeBackupServices;
import io.camunda.service.SecretServices;
import io.camunda.service.SignalServices;
import io.camunda.service.TenantRestoreEnvironment;
import io.camunda.service.TenantServices;
import io.camunda.service.TopologyServices;
import io.camunda.service.UsageMetricsServices;
import io.camunda.service.UserServices;
import io.camunda.service.UserTaskServices;
import io.camunda.service.VariableHistoryServices;
import io.camunda.service.VariableServices;
import io.camunda.service.backup.HistoryBackupApi;
import io.camunda.service.cache.ProcessCache;
import io.camunda.service.registry.DefaultServiceRegistry;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.service.security.SecurityContextProvider;
import io.camunda.spring.utils.DatabaseTypeUtils;
import io.camunda.zeebe.backup.client.api.BackupRequestHandler;
import io.camunda.zeebe.backup.common.CheckpointIdGenerator;
import io.camunda.zeebe.backup.schedule.Schedule;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequestSender;
import io.camunda.zeebe.dynamic.config.api.ExportingStateController;
import io.camunda.zeebe.gateway.impl.job.ActivateJobsHandler;
import io.camunda.zeebe.gateway.impl.probe.LongPollingActivateProbesHandler;
import io.camunda.zeebe.gateway.rest.config.GatewayRestConfiguration;
import io.camunda.zeebe.gateway.validation.VariableNameLimits;
import io.camunda.zeebe.rebalance.RebalanceRequestSender;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration(proxyBeanMethods = false)
@ConditionalOnAnyHttpGatewayEnabled
public class CamundaServicesConfiguration {

  // -- cluster-wide beans --

  @Bean
  public SecurityContextProvider securityContextProvider() {
    return new SecurityContextProvider();
  }

  // Cluster-wide executor, uses the node's availableProcessors
  @Bean
  public ApiServicesExecutorProvider apiServicesExecutor(
      final UnifiedConfiguration unifiedConfiguration) {
    final var executor = unifiedConfiguration.getCamunda().getApi().getRest().getExecutor();
    return new ApiServicesExecutorProvider(
        executor.getCorePoolSizeMultiplier(),
        executor.getMaxPoolSizeMultiplier(),
        executor.getKeepAlive().getSeconds(),
        executor.getQueueCapacity());
  }

  /**
   * Builds one instance of each tenant-scoped {@code io.camunda.service.*} class per physical
   * tenant and exposes them through a typed {@link ServiceRegistry}. Each per-tenant instance is
   * bound to its tenant's search-client view (via {@link
   * SearchClientsProxy#withPhysicalTenant(String)}) so read queries are automatically scoped to
   * that tenant's secondary storage.
   *
   * <p>Cluster-wide services are shared singletons: {@code ManagementServices} is injected from its
   * own configuration class, {@code ClusterStatusServices} is assembled here because it folds over
   * every tenant's {@code TopologyServices}.
   *
   * <p>The authorization converter is derived per-tenant from that tenant's security config; the
   * executor is still shared from the global config (no isolation yet). The process cache uses a
   * tenant-scoped search view. See ADR {@code 0001-physical-tenant-service-serviceRegistry}.
   */
  @Bean
  public ServiceRegistry serviceRegistry(
      final PhysicalTenantResolver physicalTenantResolver,
      final BrokerClient brokerClient,
      final SecurityContextProvider securityContextProvider,
      final PasswordEncoder passwordEncoder,
      final ActivateJobsHandler<JobActivationResult> activateJobsHandler,
      final LongPollingActivateProbesHandler activateProbesHandler,
      final BrokerClientCfg brokerClientCfg,
      final SearchClientsProxy searchClients,
      final AuthorizationCheckerProvider authorizationCheckerProvider,
      final GatewayRestConfiguration gatewayRestConfiguration,
      final BrokerTopologyManager brokerTopologyManager,
      final ClusterConfigurationManagementRequestSender clusterConfigurationRequestSender,
      final RebalanceRequestSender rebalanceRequestSender,
      final ExportingStateController exportingStateController,
      final MeterRegistry meterRegistry,
      final Environment environment,
      final ManagementServices managementServices,
      final ObjectProvider<SecondaryStorageReadiness> secondaryStorageReadiness,
      final ObjectProvider<HistoryBackupApi> historyBackupApi,
      final ApiServicesExecutorProvider executor,
      final SecretStoreRegistries secretStoreRegistries,
      final MigrationStatusAggregator migrationStatusAggregator,
      final Camunda camunda) {

    final var storageType = camunda.getData().getSecondaryStorage().getType();
    final var variableNameLimits =
        VariableNameLimits.of(
            gatewayRestConfiguration.getMaxNameFieldLength(), storageType.isDocumentBased());
    final boolean secondaryStorageEnabled =
        DatabaseTypeUtils.isSecondaryStorageEnabled(environment);

    final var builder = new DefaultServiceRegistry.Builder();
    builder.managementServices(managementServices);

    // Collected here as well as registered per tenant, so the cluster-wide ClusterStatusServices
    // can fold over every tenant's topology below.
    final Map<String, TopologyServices> topologyServicesByTenant = new HashMap<>();
    // Collected here as well as bound per tenant, so the cluster-wide ClusterRecoveryServices can
    // resolve the restore environment of a tenant named in a cluster-admin restore's overrides.
    final Map<String, TenantRestoreEnvironment> restoreEnvironmentByTenant = new HashMap<>();
    // Collected here as well as bound per tenant, so the cluster-wide ClusterRuntimeBackupServices
    // fans out over the very ports the per-tenant services use.
    final List<PhysicalTenantBackupPort> runtimeBackupPorts = new ArrayList<>();

    physicalTenantResolver
        .getAll()
        .forEach(
            (tenantId, tenantConfig) -> {
              final var search = searchClients.withPhysicalTenant(tenantId);
              final var authorizationChecker =
                  authorizationCheckerProvider.withPhysicalTenant(tenantId);

              // -- per-tenant BrokerRequestAuthorizationConverter --
              final var tenantSecurity = tenantConfig.getSecurity();
              final var converter =
                  new BrokerRequestAuthorizationConverter(
                      EngineSecurityConfigFactory.create(tenantSecurity));

              // -- per-tenant restore environment: which backup store this tenant runs and
              // whether it takes continuous backups, both deployment-time choices --
              final var restoreEnvironment =
                  new TenantRestoreEnvironment(
                      tenantConfig.getData().getSecondaryStorage().getType().name(),
                      tenantConfig.getData().getPrimaryStorage().getBackup().isContinuous());
              restoreEnvironmentByTenant.put(tenantId, restoreEnvironment);

              // -- per-tenant runtime-backup port: the broker-facing backup API plus the
              // deployment-time backup-id mode, shared by the per-tenant and cluster-wide services
              final var runtimeBackupPort = runtimeBackupPort(tenantId, tenantConfig, brokerClient);
              runtimeBackupPorts.add(runtimeBackupPort);

              // -- per-tenant process cache --
              final var processCacheConfig = tenantConfig.getApi().getRest().getProcessCache();
              final var cacheConfiguration =
                  new ProcessCache.Configuration(
                      processCacheConfig.getMaxSize(),
                      processCacheConfig.getExpirationIdle().toMillis());
              final var processCache =
                  new ProcessCache(
                      cacheConfiguration, search, brokerTopologyManager, meterRegistry);

              // -- leaf services (no service-to-service dependencies) --
              final var form =
                  new FormServices(
                      tenantId, brokerClient, securityContextProvider, search, executor, converter);
              final var incident =
                  new IncidentServices(
                      tenantId, brokerClient, securityContextProvider, search, executor, converter);
              final var variable =
                  new VariableServices(
                      tenantId, brokerClient, securityContextProvider, search, executor, converter);
              final var variableHistory =
                  new VariableHistoryServices(
                      tenantId, brokerClient, securityContextProvider, search, executor, converter);
              final var auditLog =
                  new AuditLogServices(
                      tenantId, brokerClient, securityContextProvider, search, executor, converter);
              final var decisionRequirements =
                  new DecisionRequirementsServices(
                      tenantId, brokerClient, securityContextProvider, search, executor, converter);
              final var topology =
                  new TopologyServices(
                      tenantId, brokerClient, securityContextProvider, executor, converter);
              topologyServicesByTenant.put(tenantId, topology);

              // -- mid-tier services (depend on leaf services) --
              final var elementInstance =
                  new ElementInstanceServices(
                      tenantId,
                      brokerClient,
                      securityContextProvider,
                      search,
                      search,
                      processCache,
                      incident,
                      executor,
                      converter);
              final var processDefinition =
                  new ProcessDefinitionServices(
                      tenantId,
                      brokerClient,
                      securityContextProvider,
                      search,
                      form,
                      executor,
                      converter);

              // -- top-level services --
              final var processInstance =
                  new ProcessInstanceServices(
                      tenantId,
                      brokerClient,
                      securityContextProvider,
                      search,
                      search,
                      search,
                      incident,
                      executor,
                      converter,
                      variableNameLimits);
              final var userTask =
                  new UserTaskServices(
                      tenantId,
                      brokerClient,
                      securityContextProvider,
                      search,
                      form,
                      elementInstance,
                      variable,
                      auditLog,
                      processCache,
                      executor,
                      converter,
                      variableNameLimits);

              builder
                  .adHocSubProcessActivityServices(
                      tenantId,
                      new AdHocSubProcessActivityServices(
                          tenantId, brokerClient, securityContextProvider, executor, converter))
                  .agentDefinitionServices(
                      tenantId,
                      new AgentDefinitionServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .agentHistoryServices(
                      tenantId,
                      new AgentHistoryServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .agentInstanceServices(
                      tenantId,
                      new AgentInstanceServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .auditLogServices(tenantId, auditLog)
                  .authorizationServices(
                      tenantId,
                      new AuthorizationServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .backupServices(
                      tenantId,
                      runtimeBackupServices(
                          runtimeBackupPort,
                          brokerClient,
                          securityContextProvider,
                          authorizationChecker,
                          tenantSecurity.getAuthorizations(),
                          executor,
                          converter))
                  .batchOperationServices(
                      tenantId,
                      new BatchOperationServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .caseServices(
                      tenantId,
                      new CaseServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .clockServices(
                      tenantId,
                      new ClockServices(
                          tenantId, brokerClient, securityContextProvider, executor, converter))
                  .clusterVariableServices(
                      tenantId,
                      new ClusterVariableServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .conditionalServices(
                      tenantId,
                      new ConditionalServices(
                          tenantId, brokerClient, securityContextProvider, executor, converter))
                  .decisionDefinitionServices(
                      tenantId,
                      new DecisionDefinitionServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          decisionRequirements,
                          executor,
                          converter))
                  .decisionInstanceServices(
                      tenantId,
                      new DecisionInstanceServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .decisionRequirementsServices(tenantId, decisionRequirements)
                  .documentServices(
                      tenantId,
                      new DocumentServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          new SimpleDocumentStoreRegistry(
                              new CamundaDocumentStoreConfigurationLoader(tenantConfig)),
                          authorizationChecker,
                          tenantSecurity.getAuthorizations(),
                          executor,
                          converter))
                  .elementInstanceServices(tenantId, elementInstance)
                  .exportingServices(
                      tenantId,
                      new ExportingServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          exportingStateController.getByTenant(tenantId),
                          authorizationChecker,
                          tenantSecurity.getAuthorizations(),
                          executor,
                          converter))
                  .expressionServices(
                      tenantId,
                      new ExpressionServices(
                          tenantId, brokerClient, securityContextProvider, executor, converter))
                  .formServices(tenantId, form)
                  .globalListenerServices(
                      tenantId,
                      new GlobalListenerServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .groupServices(
                      tenantId,
                      new GroupServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .incidentServices(tenantId, incident)
                  .jobServices(
                      tenantId,
                      new JobServices<>(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          activateJobsHandler,
                          search,
                          executor,
                          converter,
                          variableNameLimits))
                  .mappingRuleServices(
                      tenantId,
                      new MappingRuleServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .messageServices(
                      tenantId,
                      new MessageServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          executor,
                          converter,
                          variableNameLimits))
                  .messageSubscriptionServices(
                      tenantId,
                      new MessageSubscriptionServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .processDefinitionServices(tenantId, processDefinition)
                  .probeServices(
                      tenantId,
                      new ProbeServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          executor,
                          converter,
                          activateProbesHandler,
                          brokerClientCfg.requestTimeout(),
                          InstantSource.system()))
                  .processInstanceServices(tenantId, processInstance)
                  .recoveryServices(
                      tenantId,
                      new RecoveryServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          clusterConfigurationRequestSender,
                          authorizationChecker,
                          tenantSecurity.getAuthorizations(),
                          executor,
                          converter,
                          restoreEnvironment))
                  .resourceServices(
                      tenantId,
                      new ResourceServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          executor,
                          converter,
                          search,
                          search,
                          search,
                          secondaryStorageEnabled))
                  .roleServices(
                      tenantId,
                      new RoleServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .secretServices(
                      tenantId,
                      new SecretServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          authorizationChecker,
                          tenantSecurity.getAuthorizations(),
                          secretStoreRegistries.forPhysicalTenant(tenantId),
                          executor,
                          converter))
                  .signalServices(
                      tenantId,
                      new SignalServices(
                          tenantId, brokerClient, securityContextProvider, executor, converter))
                  .tenantServices(
                      tenantId,
                      new TenantServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .topologyServices(tenantId, topology)
                  .usageMetricsServices(
                      tenantId,
                      new UsageMetricsServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          executor,
                          converter))
                  .userServices(
                      tenantId,
                      new UserServices(
                          tenantId,
                          brokerClient,
                          securityContextProvider,
                          search,
                          passwordEncoder,
                          executor,
                          converter))
                  .userTaskServices(tenantId, userTask)
                  .variableServices(tenantId, variable)
                  .variableHistoryServices(tenantId, variableHistory);

              historyBackupApi.ifAvailable(
                  historyBackup ->
                      builder.historyBackupServices(
                          tenantId,
                          new HistoryBackupServices(
                              tenantId,
                              historyBackup,
                              authorizationChecker,
                              tenantSecurity.getAuthorizations(),
                              executor)));
            });

    // Outside the per-tenant loop on purpose: one cluster-wide service fans out over every tenant,
    // so building it per tenant would construct N of them and keep only the last.
    historyBackupApi.ifAvailable(
        historyBackup ->
            builder.clusterHistoryBackupServices(
                new ClusterHistoryBackupServices(
                    historyBackup, physicalTenantResolver.getAll().keySet(), executor)));

    // The readiness bean must be resolved lazily, not injected directly: on Elasticsearch and
    // OpenSearch it depends on the search schema initializer, which depends on
    // BrokerModuleConfiguration, which depends back on this ServiceRegistry — injecting it eagerly
    // closes that cycle and the context fails to start. Resolving inside the predicate is safe
    // because it is only ever called while serving a request, long after startup.
    builder.clusterStatusServices(
        new ClusterStatusServices(
            topologyServicesByTenant,
            physicalTenantId -> secondaryStorageReadiness.getObject().isReady(physicalTenantId)));
    builder.clusterUpgradeStatusServices(
        new ClusterUpgradeStatusServices(migrationStatusAggregator));
    builder.clusterTopologyServices(new ClusterTopologyServices(topologyServicesByTenant));

    builder.clusterRecoveryServices(
        new ClusterRecoveryServices(clusterConfigurationRequestSender, restoreEnvironmentByTenant));

    builder.clusterExportingServices(
        new ClusterExportingServices(exportingStateController.clusterWide()));
    builder.clusterRebalanceServices(new ClusterRebalanceServices(rebalanceRequestSender));

    builder.clusterRuntimeBackupServices(new ClusterRuntimeBackupServices(runtimeBackupPorts));

    return builder.build();
  }

  /**
   * Builds the per-tenant runtime-backup port, mirroring the wiring of the {@code backupRuntime}
   * actuator ({@code BackupEndpoint}): backup ids must be omitted (they are generated from the
   * current timestamp plus the configured offset) whenever continuous backups, a backup schedule,
   * or a checkpoint interval is configured for the physical tenant.
   *
   * <p>The port is what both the per-tenant and the cluster-wide service are built on, so the mode
   * the per-tenant endpoint enforces is by construction the mode the cluster-wide one reports.
   */
  private static PhysicalTenantBackupPort runtimeBackupPort(
      final String tenantId, final Camunda tenantConfig, final BrokerClient brokerClient) {
    final var backupCfg = tenantConfig.getData().getPrimaryStorage().getBackup();
    final var backupIdGenerated =
        backupCfg.isContinuous()
            || !(Schedule.parseSchedule(backupCfg.getSchedule()) instanceof Schedule.NoneSchedule)
            || (backupCfg.getCheckpointInterval() != null
                && !backupCfg.getCheckpointInterval().isZero());
    final var backupApi =
        new BackupRequestHandler(brokerClient, new CheckpointIdGenerator(backupCfg.getOffset()));
    return new PhysicalTenantBackupPort(tenantId, backupApi, backupIdGenerated);
  }

  private static RuntimeBackupServices runtimeBackupServices(
      final PhysicalTenantBackupPort port,
      final BrokerClient brokerClient,
      final SecurityContextProvider securityContextProvider,
      final AuthorizationChecker authorizationChecker,
      final AuthorizationsConfiguration authorizationsConfig,
      final ApiServicesExecutorProvider executor,
      final BrokerRequestAuthorizationConverter converter) {
    return new RuntimeBackupServices(
        port.physicalTenantId(),
        brokerClient,
        securityContextProvider,
        port.api(),
        authorizationChecker,
        authorizationsConfig,
        port.backupIdGenerated(),
        executor,
        converter);
  }
}
