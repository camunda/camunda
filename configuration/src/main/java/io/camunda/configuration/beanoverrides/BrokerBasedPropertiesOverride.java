/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.beanoverrides;

import io.atomix.cluster.messaging.MessagingConfig.CompressionAlgorithm;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.Data;
import io.camunda.configuration.ExporterArgsMergers;
import io.camunda.configuration.Hub;
import io.camunda.configuration.Processing;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.api.grpc.Interceptor;
import io.camunda.configuration.api.grpc.Ssl;
import io.camunda.configuration.api.rest.Filter;
import io.camunda.configuration.beans.BrokerBasedProperties;
import io.camunda.configuration.beans.LegacyBrokerBasedProperties;
import io.camunda.configuration.cluster.Membership;
import io.camunda.configuration.cluster.NodeIdProvider.Type;
import io.camunda.configuration.cluster.Partitioning;
import io.camunda.configuration.cluster.Zone;
import io.camunda.configuration.cluster.network.CommandApi;
import io.camunda.configuration.cluster.network.InternalApi;
import io.camunda.configuration.cluster.partitioning.FixedPartition;
import io.camunda.configuration.data.Export;
import io.camunda.configuration.data.Exporter;
import io.camunda.configuration.data.PrimaryStorage;
import io.camunda.configuration.data.SecondaryStorage;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup;
import io.camunda.configuration.data.primarystorage.backup.Azure;
import io.camunda.configuration.data.primarystorage.backup.Filesystem;
import io.camunda.configuration.data.primarystorage.backup.Gcs;
import io.camunda.configuration.data.primarystorage.backup.S3;
import io.camunda.configuration.data.primarystorage.backup.azure.SasToken;
import io.camunda.configuration.data.secondarystorage.Rdbms;
import io.camunda.configuration.monitoring.Metrics;
import io.camunda.configuration.processing.engine.EngineMappings.InputMode;
import io.camunda.configuration.processing.engine.EngineMappings.OutputMode;
import io.camunda.configuration.processing.engine.EngineStorageOrdinals;
import io.camunda.configuration.processing.flowcontrol.Limit;
import io.camunda.configuration.processing.flowcontrol.Write;
import io.camunda.configuration.processing.flowcontrol.write.Throttle;
import io.camunda.configuration.security.KeyStore;
import io.camunda.zeebe.backup.azure.SasTokenConfig;
import io.camunda.zeebe.broker.exporter.context.ExporterConfiguration;
import io.camunda.zeebe.broker.system.configuration.ConfigManagerCfg;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import io.camunda.zeebe.broker.system.configuration.ExportingCfg;
import io.camunda.zeebe.broker.system.configuration.MembershipCfg;
import io.camunda.zeebe.broker.system.configuration.RaftCfg.FlushConfig;
import io.camunda.zeebe.broker.system.configuration.SocketBindingCfg;
import io.camunda.zeebe.broker.system.configuration.SocketBindingCfg.CommandApiCfg;
import io.camunda.zeebe.broker.system.configuration.ThreadsCfg;
import io.camunda.zeebe.broker.system.configuration.backpressure.LimitCfg;
import io.camunda.zeebe.broker.system.configuration.backpressure.RateLimitCfg;
import io.camunda.zeebe.broker.system.configuration.backpressure.ThrottleCfg;
import io.camunda.zeebe.broker.system.configuration.backup.AzureBackupStoreConfig;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg.BackupStoreType;
import io.camunda.zeebe.broker.system.configuration.backup.FilesystemBackupStoreConfig;
import io.camunda.zeebe.broker.system.configuration.backup.GcsBackupStoreConfig;
import io.camunda.zeebe.broker.system.configuration.backup.GcsBackupStoreConfig.GcsBackupStoreAuth;
import io.camunda.zeebe.broker.system.configuration.backup.S3BackupStoreConfig;
import io.camunda.zeebe.broker.system.configuration.engine.ExecutionLimitCfg;
import io.camunda.zeebe.broker.system.configuration.engine.HubCfg;
import io.camunda.zeebe.broker.system.configuration.engine.StorageOrdinalsCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg;
import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.dynamic.config.gossip.ClusterConfigurationGossiperConfig;
import io.camunda.zeebe.engine.EngineConfiguration.InputMappingMode;
import io.camunda.zeebe.engine.EngineConfiguration.OutputMappingMode;
import io.camunda.zeebe.exporter.api.ExporterConfigMerger;
import io.camunda.zeebe.gateway.impl.configuration.FilterCfg;
import io.camunda.zeebe.gateway.impl.configuration.InterceptorCfg;
import io.camunda.zeebe.gateway.impl.configuration.KeyStoreCfg;
import io.camunda.zeebe.gateway.impl.configuration.NetworkCfg;
import io.camunda.zeebe.gateway.impl.configuration.SecurityCfg;
import io.camunda.zeebe.util.EnsureUtil;
import io.camunda.zeebe.util.Preconditions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration
@EnableConfigurationProperties(LegacyBrokerBasedProperties.class)
@Profile(value = {"broker", "restore"})
@DependsOn("unifiedConfigurationHelper")
public class BrokerBasedPropertiesOverride {

  public static final String RDBMS_EXPORTER_NAME = "rdbms";
  // also referenced by the per-physical-tenant exporter resolution, which must treat the
  // autoconfigured exporter ids as outside the generic-exporter catalog (ADR-0008 §1)
  public static final String CAMUNDA_EXPORTER_NAME = "camundaexporter";
  private static final Logger LOGGER = LoggerFactory.getLogger(BrokerBasedPropertiesOverride.class);
  private static final String CAMUNDA_EXPORTER_CLASS_NAME = "io.camunda.exporter.CamundaExporter";
  private static final String RDBMS_EXPORTER_CLASS_NAME = "io.camunda.exporter.rdbms.RdbmsExporter";
  private final UnifiedConfiguration unifiedConfiguration;
  private final LegacyBrokerBasedProperties legacyBrokerBasedProperties;

  public BrokerBasedPropertiesOverride(
      final UnifiedConfiguration unifiedConfiguration,
      final LegacyBrokerBasedProperties properties) {
    this.unifiedConfiguration = unifiedConfiguration;
    legacyBrokerBasedProperties = properties;
  }

  @Bean
  @Primary
  public BrokerBasedProperties brokerBasedProperties(final Environment environment) {
    if (Binder.get(environment)
        .bind(
            "zeebe.broker.experimental.engine.execution-limit",
            Bindable.mapOf(String.class, Object.class))
        .isBound()) {
      throw new IllegalArgumentException(
          "Configure execution limits under camunda.processing.engine.execution-limit. "
              + "The zeebe.broker.experimental.engine.execution-limit namespace is not supported.");
    }
    final var override = new BrokerBasedProperties();
    BeanUtils.copyProperties(legacyBrokerBasedProperties, override);

    populateFromCamunda(override, unifiedConfiguration.getCamunda());

    return override;
  }

  /**
   * Builds a per-physical-tenant {@link BrokerBasedProperties} entirely from the supplied
   * per-tenant {@link Camunda} object, using the same population logic as the root {@link
   * #brokerBasedProperties()} bean.
   *
   * <p>The per-tenant {@code Camunda} is produced by {@code PhysicalTenantResolver} via a two-step
   * bind: it inherits root values for every un-overridden key, so cluster-wide sections come out
   * identical to the root while per-tenant overrides apply on top.
   *
   * <p>Unlike the root bean, the legacy {@code zeebe.broker.*} properties that do not have a
   * corresponding unified configuration property are not inherited. The default tenant keeps legacy
   * support by reusing the root bean directly instead of this method.
   *
   * <p>The caller must stamp {@code cluster.nodeId} / {@code cluster.nodeVersion} (from {@code
   * NodeIdProvider}) and call {@code init()}, just as {@code BrokerBasedConfiguration} does for the
   * root bean.
   */
  public static BrokerBasedProperties convert(final Camunda perTenant) {
    final var props = new BrokerBasedProperties();
    populateFromCamunda(props, perTenant);
    return props;
  }

  /**
   * Populates the given {@link BrokerBasedProperties} from a {@link Camunda} object. Single code
   * path shared by the root bean and the per-tenant build so the two cannot drift.
   */
  private static void populateFromCamunda(
      final BrokerBasedProperties override, final Camunda camunda) {
    populateFromCluster(override, camunda);

    populateFromLongPolling(override, camunda);

    populateFromRestFilters(override, camunda);

    populateFromSystem(override, camunda);

    populateFromPrimaryStorage(override, camunda);

    populateFromGrpc(override, camunda);

    populateFromData(override, camunda);

    if (camunda.getData().getSecondaryStorage().getType() == SecondaryStorageType.rdbms) {
      populateRdbmsExporter(override, camunda);
    } else {
      populateCamundaExporter(override, camunda);
    }

    populateFromExporters(override, camunda);

    populateFromMonitoring(override, camunda);

    populateFromProcessing(override, camunda);

    populateFromFlowControl(override, camunda);

    populateFromSecurity(override, camunda);

    override.setLicenseKey(camunda.getLicense().getKey());
  }

  private static void populateFromSecurity(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var tlsCluster =
        camunda
            .getSecurity()
            .getTransportLayerSecurity()
            .getCluster()
            .withBrokerTlsClusterProperties();

    final var networkSecurity = override.getNetwork().getSecurity();
    networkSecurity.setEnabled(tlsCluster.isEnabled());
    networkSecurity.setCertificateChainPath(tlsCluster.getCertificateChainPath());
    networkSecurity.setPrivateKeyPath(tlsCluster.getCertificatePrivateKeyPath());
    networkSecurity
        .getKeyStore()
        .setFilePath(
            tlsCluster.getKeyStore().withBrokerTlsClusterKeyStoreProperties().getFilePath());
    networkSecurity
        .getKeyStore()
        .setPassword(
            tlsCluster.getKeyStore().withBrokerTlsClusterKeyStoreProperties().getPassword());
  }

  private static void populateFromProcessing(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Processing processing = camunda.getProcessing();

    // processing
    override.getProcessing().setMaxCommandsInBatch(processing.getMaxCommandsInBatch());
    override.getProcessing().setMaxRecoverableRetries(processing.getMaxRecoverableRetries());
    override.getProcessing().setMaxPendingSideEffects(processing.getMaxPendingSideEffects());
    override
        .getProcessing()
        .setScheduledTaskCheckInterval(processing.getScheduledTasksCheckInterval());
    override.getProcessing().setSkipPositions(processing.getSkipPositions());

    // consistency checks
    override
        .getExperimental()
        .getConsistencyChecks()
        .setEnablePreconditions(processing.isEnablePreconditionsCheck());
    override
        .getExperimental()
        .getConsistencyChecks()
        .setEnableForeignKeyChecks(processing.isEnableForeignKeyChecks());
    // features
    override
        .getExperimental()
        .getFeatures()
        .setEnableYieldingDueDateChecker(processing.isEnableYieldingDueDateChecker());
    override
        .getExperimental()
        .getFeatures()
        .setEnableMessageTtlCheckerAsync(processing.isEnableAsyncMessageTtlChecker());
    override
        .getExperimental()
        .getFeatures()
        .setEnableTimerDueDateCheckerAsync(processing.isEnableAsyncTimerDuedateChecker());
    override
        .getExperimental()
        .getFeatures()
        .setEnableStraightThroughProcessingLoopDetector(
            processing.isEnableStraightthroughProcessingLoopDetector());
    override
        .getExperimental()
        .getFeatures()
        .setEnableMessageBodyOnExpired(processing.isEnableMessageBodyOnExpired());
    override
        .getExperimental()
        .getFeatures()
        .setEvaluateBoundaryEventCorrelationKeyInActivityScope(
            processing.isEvaluateBoundaryEventCorrelationKeyInActivityScope());

    populateFromEngine(override, camunda);
  }

  private static void populateFromEngine(
      final BrokerBasedProperties override, final Camunda camunda) {
    populateFromDistribution(override, camunda);
    populateFromBatchOperations(override, camunda);
    populateFromExpression(override, camunda);
    populateFromProcessInstanceCreation(override, camunda);
    populateFromJobs(override, camunda);
    populateFromExecutionLimit(override, camunda);
    populateFromCaches(override, camunda);
    populateFromMessages(override, camunda);
    populateFromValidators(override, camunda);
    populateFromSecretResolution(override, camunda);
    populateFromStorageOrdinals(override, camunda);
    populateFromHub(override, camunda);

    override
        .getExperimental()
        .getEngine()
        .setMaxProcessDepth(camunda.getProcessing().getEngine().getMaxProcessDepth());

    override
        .getExperimental()
        .getEngine()
        .getStartup()
        .setRpaReexportMigrationEnabled(
            camunda.getProcessing().getEngine().getStartup().isRpaReexportMigrationEnabled());

    override
        .getExperimental()
        .getEngine()
        .getStartup()
        .setProcessDefinitionRestoreEnabled(
            camunda.getProcessing().getEngine().getStartup().isProcessDefinitionRestoreEnabled());

    override
        .getExperimental()
        .getEngine()
        .setInputMappingMode(
            toEngineMode(camunda.getProcessing().getEngine().getMappings().getInputMode()));

    final var inputComparisonMode =
        camunda.getProcessing().getEngine().getMappings().getInputComparisonMode();
    override
        .getExperimental()
        .getEngine()
        .setInputComparisonMode(
            inputComparisonMode != null ? toEngineMode(inputComparisonMode) : null);

    override
        .getExperimental()
        .getEngine()
        .setOutputMappingMode(
            toEngineOutputMode(camunda.getProcessing().getEngine().getMappings().getOutputMode()));

    final var outputComparisonMode =
        camunda.getProcessing().getEngine().getMappings().getOutputComparisonMode();
    override
        .getExperimental()
        .getEngine()
        .setOutputComparisonMode(
            outputComparisonMode != null ? toEngineOutputMode(outputComparisonMode) : null);
  }

  private static InputMappingMode toEngineMode(final InputMode mode) {
    return mode == InputMode.COMBINED ? InputMappingMode.COMBINED : InputMappingMode.ORDERED;
  }

  private static OutputMappingMode toEngineOutputMode(final OutputMode outputMode) {
    return outputMode == OutputMode.COMBINED
        ? OutputMappingMode.COMBINED
        : OutputMappingMode.ORDERED;
  }

  private static void populateFromDistribution(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var distribution = camunda.getProcessing().getEngine().getDistribution();

    final var distributionCfg = override.getExperimental().getEngine().getDistribution();
    distributionCfg.setMaxBackoffDuration(distribution.getMaxBackoffDuration());
    distributionCfg.setRedistributionInterval(distribution.getRedistributionInterval());
    distributionCfg.setPauseCommandDistribution(distribution.isPauseCommandDistribution());
  }

  private static void populateFromCaches(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var caches = camunda.getProcessing().getEngine().getCaches();

    final var cachesCfg = override.getExperimental().getEngine().getCaches();
    cachesCfg.setDrgCacheCapacity(caches.getDrgCacheCapacity());
    cachesCfg.setFormCacheCapacity(caches.getFormCacheCapacity());
    cachesCfg.setProcessCacheCapacity(caches.getProcessCacheCapacity());
    cachesCfg.setProcessCacheSoftValues(caches.isProcessCacheSoftValues());
    cachesCfg.setResourceCacheCapacity(caches.getResourceCacheCapacity());
    cachesCfg.setAuthorizationsCacheCapacity(caches.getAuthorizationsCacheCapacity());
    cachesCfg.setAuthorizationsCacheTtl(caches.getAuthorizationsCacheTtl());
    cachesCfg.setDeploymentCacheTtl(caches.getDeploymentCacheTtl());
    cachesCfg.setGroupNameCacheCapacity(caches.getGroupNameCacheCapacity());
    cachesCfg.setCandidateGroupNameResolution(caches.isCandidateGroupNameResolution());
  }

  private static void populateFromMessages(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var messages = camunda.getProcessing().getEngine().getMessages();

    final var messagesCfg = override.getExperimental().getEngine().getMessages();
    messagesCfg.setTtlCheckerBatchLimit(messages.getTtlCheckerBatchLimit());
    messagesCfg.setTtlCheckerInterval(messages.getTtlCheckerInterval());
    messagesCfg.setPendingSubscriptionRecoveryBatchLimit(
        messages.getPendingSubscriptionRecoveryBatchLimit());
  }

  private static void populateFromValidators(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var validators = camunda.getProcessing().getEngine().getValidators();

    override
        .getExperimental()
        .getEngine()
        .getValidators()
        .setResultsOutputMaxSize(validators.getResultsOutputMaxSize());
  }

  private static void populateFromBatchOperations(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var engineBatchOperation = camunda.getProcessing().getEngine().getBatchOperations();
    final var batchOperationsCfg = override.getExperimental().getEngine().getBatchOperations();
    batchOperationsCfg.setSchedulerInterval(engineBatchOperation.getSchedulerInterval());
    batchOperationsCfg.setChunkSize(engineBatchOperation.getChunkSize());
    batchOperationsCfg.setQueryPageSize(engineBatchOperation.getQueryPageSize());
    batchOperationsCfg.setQueryInClauseSize(engineBatchOperation.getQueryInClauseSize());
    batchOperationsCfg.setQueryRetryMax(engineBatchOperation.getQueryRetryMax());
    batchOperationsCfg.setQueryRetryInitialDelay(engineBatchOperation.getQueryRetryInitialDelay());
    batchOperationsCfg.setQueryRetryMaxDelay(engineBatchOperation.getQueryRetryMaxDelay());
    batchOperationsCfg.setQueryRetryBackoffFactor(
        engineBatchOperation.getQueryRetryBackoffFactor());
  }

  private static void populateFromExpression(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var expression = camunda.getExpression();
    override.getExperimental().getEngine().getExpression().setTimeout(expression.getTimeout());
  }

  private static void populateFromFlowControl(
      final BrokerBasedProperties override, final Camunda camunda) {
    populateFromBackpressureLimitRequest(override, camunda);
    populateFromWrite(override, camunda);
  }

  private static void populateFromBackpressureLimitRequest(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Limit request = camunda.getProcessing().getFlowControl().getRequest();

    if (request == null) {
      return;
    }

    final LimitCfg limitCfg =
        Optional.ofNullable(override.getFlowControl().getRequest()).orElse(new LimitCfg());
    limitCfg.setEnabled(request.isEnabled());
    limitCfg.setUseWindowed(request.isWindowed());
    // Convert kebab-case to uppercase with underscores for enum compatibility
    limitCfg.setAlgorithm(
        request.getAlgorithm() == null
            ? "AIMD"
            : request.getAlgorithm().replace("-", "_").toUpperCase());

    // AIMD algorithm properties
    limitCfg.getAimd().setRequestTimeout(request.getAimdRequestTimeout());
    limitCfg.getAimd().setInitialLimit(request.getAimdInitialLimit());
    limitCfg.getAimd().setMinLimit(request.getAimdMinLimit());
    limitCfg.getAimd().setMaxLimit(request.getAimdMaxLimit());
    limitCfg.getAimd().setBackoffRatio(request.getAimdBackoffRatio());

    // Fixed algorithm properties
    limitCfg.getFixed().setLimit(request.getFixedLimit());

    // Vegas algorithm properties
    limitCfg.getVegas().setAlpha(request.getVegasAlpha());
    limitCfg.getVegas().setBeta(request.getVegasBeta());
    limitCfg.getVegas().setInitialLimit(request.getVegasInitialLimit());

    // Gradient algorithm properties
    limitCfg.getGradient().setMinLimit(request.getGradientMinLimit());
    limitCfg.getGradient().setInitialLimit(request.getGradientInitialLimit());
    limitCfg.getGradient().setRttTolerance(request.getGradientRttTolerance());

    // Gradient2 algorithm properties
    limitCfg.getGradient2().setMinLimit(request.getGradient2MinLimit());
    limitCfg.getGradient2().setInitialLimit(request.getGradient2InitialLimit());
    limitCfg.getGradient2().setRttTolerance(request.getGradient2RttTolerance());
    limitCfg.getGradient2().setLongWindow(request.getGradient2LongWindow());

    // Legacy Vegas algorithm properties
    limitCfg.getLegacyVegas().setInitialLimit(request.getLegacyVegasInitialLimit());
    limitCfg.getLegacyVegas().setMaxConcurrency(request.getLegacyVegasMaxConcurrency());
    limitCfg.getLegacyVegas().setAlphaLimit(request.getLegacyVegasAlphaLimit());
    limitCfg.getLegacyVegas().setBetaLimit(request.getLegacyVegasBetaLimit());

    override.getFlowControl().setRequest(limitCfg);
  }

  private static void populateFromWrite(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Write write = camunda.getProcessing().getFlowControl().getWrite();

    if (write == null) {
      return;
    }

    final RateLimitCfg rateLimitCfg =
        Optional.ofNullable(override.getFlowControl().getWrite()).orElse(new RateLimitCfg());
    rateLimitCfg.setEnabled(write.isEnabled());
    rateLimitCfg.setLimit(write.getLimit());
    rateLimitCfg.setRampUp(write.getRampUp());
    override.getFlowControl().setWrite(rateLimitCfg);

    populateFromThrottle(override, camunda);
  }

  private static void populateFromThrottle(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Throttle throttle = camunda.getProcessing().getFlowControl().getWrite().getThrottle();

    final ThrottleCfg throttleCfg = override.getFlowControl().getWrite().getThrottling();
    throttleCfg.setEnabled(throttle.isEnabled());
    throttleCfg.setAcceptableBacklog(throttle.getAcceptableBacklog());
    throttleCfg.setMinimumLimit(throttle.getMinimumLimit());
    throttleCfg.setResolution(throttle.getResolution());
  }

  private static void populateFromGrpc(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var grpc = camunda.getApi().getGrpc().withBrokerNetworkProperties();

    override.getGateway().setEnable(camunda.getApi().isEnabled());

    final NetworkCfg networkCfg = override.getGateway().getNetwork();
    networkCfg.setHost(grpc.getAddress());
    networkCfg.setPort(grpc.getPort());
    networkCfg.setMinKeepAliveInterval(grpc.getMinKeepAliveInterval());
    networkCfg.setMaxConnectionAge(grpc.getMaxConnectionAge());
    networkCfg.setMaxConnectionAgeGrace(grpc.getMaxConnectionAgeGrace());

    populateFromSsl(override, camunda);
    populateFromInterceptors(override, camunda);

    final io.camunda.zeebe.gateway.impl.configuration.ThreadsCfg threadsCfg =
        override.getGateway().getThreads();
    threadsCfg.setManagementThreads(grpc.getManagementThreads());
    threadsCfg.setGrpcMinThreads(grpc.getGrpcMinThreads());
    threadsCfg.setGrpcMaxThreads(grpc.getGrpcMaxThreads());
  }

  private static void populateFromSsl(final BrokerBasedProperties override, final Camunda camunda) {
    final Ssl ssl = camunda.getApi().getGrpc().getSsl().withBrokerSslProperties();
    final SecurityCfg securityCfg = override.getGateway().getSecurity();
    securityCfg.setEnabled(ssl.isEnabled());
    securityCfg.setCertificateChainPath(ssl.getCertificate());
    securityCfg.setPrivateKeyPath(ssl.getCertificatePrivateKey());

    populateFromKeyStore(override, camunda);
  }

  private static void populateFromKeyStore(
      final BrokerBasedProperties override, final Camunda camunda) {
    final KeyStore keyStore =
        camunda.getApi().getGrpc().getSsl().getKeyStore().withBrokerKeyStoreProperties();
    final KeyStoreCfg keyStoreCfg = override.getGateway().getSecurity().getKeyStore();
    keyStoreCfg.setFilePath(keyStore.getFilePath());
    keyStoreCfg.setPassword(keyStore.getPassword());
  }

  private static void populateFromInterceptors(
      final BrokerBasedProperties override, final Camunda camunda) {
    // Order between legacy and new interceptor props is not guaranteed.
    // Log common interceptors warning instead of using UnifiedConfigurationHelper logging.
    if (!override.getGateway().getInterceptors().isEmpty()) {
      final String warningMessage =
          String.format(
              "The following legacy property is no longer supported and should be removed in favor of '%s': %s",
              "camunda.api.grpc.interceptors", "zeebe.broker.gateway.interceptors");
      LOGGER.warn(warningMessage);
    }

    final List<Interceptor> interceptors = camunda.getApi().getGrpc().getInterceptors();
    if (!interceptors.isEmpty()) {
      final List<InterceptorCfg> interceptorCfgList =
          interceptors.stream().map(Interceptor::toInterceptorCfg).toList();
      override.getGateway().setInterceptors(interceptorCfgList);
    }
  }

  private static void populateFromCluster(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var cluster = camunda.getCluster().withBrokerProperties();

    override.getCluster().setInitialContactPoints(cluster.getInitialContactPoints());
    if (cluster.getNodeIdProvider().getType() == Type.FIXED) {
      override.getCluster().setNodeId(cluster.getNodeId());
    }
    override.getCluster().setPartitionsCount(cluster.getPartitionCount());
    override.getCluster().setReplicationFactor(cluster.getReplicationFactor());
    override.getCluster().setClusterSize(cluster.getSize());
    override.getCluster().setClusterName(cluster.getName());
    override.getCluster().setClusterId(cluster.getClusterId());
    override.getCluster().setZone(cluster.getZone());

    populateFromMembership(override, camunda);
    populateFromRaftProperties(override, camunda);
    populateFromSystemPartition(override, camunda);
    populateFromClusterMetadata(override, camunda);
    populateFromClusterNetwork(override, camunda);

    override
        .getCluster()
        .setMessageCompression(
            CompressionAlgorithm.valueOf(cluster.getCompressionAlgorithm().name()));

    populateFromGlobalListeners(override, camunda);

    populateFromPartitioning(override, camunda);

    override.getExperimental().setReceiveOnLegacySubject(cluster.isReceiveOnLegacySubject());
  }

  @SuppressWarnings("MissingSwitchDefault")
  private static void populateFromPartitioning(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Partitioning partitioning = camunda.getCluster().getPartitioning();

    // Order between legacy and new partitioning props is not guaranteed.
    // Log common partitioning warning instead of using UnifiedConfigurationHelper logging.
    final var partitioningCfg = override.getExperimental().getPartitioning();
    switch (partitioning.getScheme()) {
      case FIXED -> {
        if (!partitioningCfg.getFixed().isEmpty()) {
          final String warningMessage =
              String.format(
                  "The following legacy property is no longer supported and should be removed in favor of '%s': %s",
                  "camunda.cluster.partitioning.fixed",
                  "zeebe.broker.experimental.partitioning.fixed");
          LOGGER.warn(warningMessage);
        }
        if (!partitioning.getFixed().isEmpty()) {
          partitioningCfg.setScheme(Scheme.FIXED);
          partitioningCfg.setFixed(
              partitioning.getFixed().stream().map(FixedPartition::toFixedPartitionCfg).toList());
        }
      }
      case ZONE_AWARE -> {
        partitioningCfg.setScheme(Scheme.ZONE_AWARE);
        partitioningCfg.setZoneAware(
            new ZoneAwareCfg(
                partitioning.getZoneAware().zones().stream().map(Zone::toZoneCfg).toList()));
      }
      case ROUND_ROBIN -> partitioningCfg.setScheme(Scheme.ROUND_ROBIN);
    }
  }

  private static void populateFromLongPolling(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var longPolling = camunda.getApi().getLongPolling().withBrokerLongPollingProperties();
    final var longPollingCfg = override.getGateway().getLongPolling();
    longPollingCfg.setEnabled(longPolling.isEnabled());
    longPollingCfg.setTimeout(longPolling.getTimeout());
    longPollingCfg.setProbeTimeout(longPolling.getProbeTimeout());
    longPollingCfg.setMinEmptyResponses(longPolling.getMinEmptyResponses());
    longPollingCfg.setNotificationBatchWindow(longPolling.getNotificationBatchWindow());
  }

  private static void populateFromMembership(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Membership membership =
        camunda.getCluster().getMembership().withBrokerMembershipProperties();
    final MembershipCfg membershipCfg = override.getCluster().getMembership();
    membershipCfg.setBroadcastUpdates(membership.isBroadcastUpdates());
    membershipCfg.setBroadcastDisputes(membership.isBroadcastDisputes());
    membershipCfg.setNotifySuspect(membership.isNotifySuspect());
    membershipCfg.setGossipInterval(membership.getGossipInterval());
    membershipCfg.setGossipFanout(membership.getGossipFanout());
    membershipCfg.setProbeInterval(membership.getProbeInterval());
    membershipCfg.setProbeTimeout(membership.getProbeTimeout());
    membershipCfg.setSuspectProbes(membership.getSuspectProbes());
    membershipCfg.setFailureTimeout(membership.getFailureTimeout());
    membershipCfg.setSyncInterval(membership.getSyncInterval());
  }

  private static void populateFromSystemPartition(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var systemPartition = camunda.getCluster().getSystemPartition();
    final var systemPartitionCfg = override.getCluster().getSystemPartition();
    systemPartitionCfg.setEnabled(systemPartition.isEnabled());
    systemPartitionCfg.setLogSegmentSize(systemPartition.getLogSegmentSize());
    systemPartitionCfg.setElectionTimeout(systemPartition.getElectionTimeout());
    systemPartitionCfg.setHeartbeatInterval(systemPartition.getHeartbeatInterval());
    systemPartitionCfg.setPriorityElectionEnabled(systemPartition.isPriorityElectionEnabled());
  }

  private static void populateFromRaftProperties(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var raft = camunda.getCluster().getRaft();
    override.getCluster().setHeartbeatInterval(raft.getHeartbeatInterval());
    override.getCluster().setElectionTimeout(raft.getElectionTimeout());
    override.getCluster().getRaft().setEnablePriorityElection(raft.isPriorityElectionEnabled());

    // Set flush configuration
    final var flushConfig = new FlushConfig(raft.isFlushEnabled(), raft.getFlushDelay());
    override.getCluster().getRaft().setFlush(flushConfig);

    override.getExperimental().setMaxAppendsPerFollower(raft.getMaxAppendsPerFollower());
    override.getExperimental().setMaxAppendBatchSize(raft.getMaxAppendBatchSize());
    override.getExperimental().getRaft().setRequestTimeout(raft.getRequestTimeout());
    override
        .getExperimental()
        .getRaft()
        .setSnapshotRequestTimeout(raft.getSnapshotRequestTimeout());
    override.getExperimental().getRaft().setSnapshotChunkSize(raft.getSnapshotChunkSize());
    override
        .getExperimental()
        .getRaft()
        .setBootstrapSnapshotRequestTimeout(raft.getBootstrapSnapshotRequestTimeout());
    override
        .getExperimental()
        .getRaft()
        .setConfigurationChangeTimeout(raft.getConfigurationChangeTimeout());
    override.getExperimental().getRaft().setJoinCatchUpTimeout(raft.getJoinCatchUpTimeout());
    override.getExperimental().getRaft().setPromotionLagThreshold(raft.getPromotionLagThreshold());
    override
        .getExperimental()
        .getRaft()
        .setMaxQuorumResponseTimeout(raft.getMaxQuorumResponseTimeout());
    override
        .getExperimental()
        .getRaft()
        .setMinStepDownFailureCount(raft.getMinStepDownFailureCount());
    override
        .getExperimental()
        .getRaft()
        .setPreferSnapshotReplicationThreshold(raft.getPreferSnapshotReplicationThreshold());
    override
        .getCluster()
        .getRaft()
        .setRebalanceReplicationLagThreshold(raft.getRebalance().getReplicationLagThreshold());
    override
        .getCluster()
        .getRaft()
        .setRebalanceReplicationTimeout(raft.getRebalance().getReplicationTimeout());
    override
        .getCluster()
        .getRaft()
        .setRebalanceMaxTransferAttempts(raft.getRebalance().getMaxTransferAttempts());
    override
        .getCluster()
        .getRaft()
        .setRebalanceLeaderWaitTimeout(raft.getRebalance().getLeaderWaitTimeout());
    override
        .getExperimental()
        .getRaft()
        .setPreallocateSegmentFiles(raft.isPreallocateSegmentFiles());
    override
        .getExperimental()
        .getRaft()
        .setSegmentPreallocationStrategy(raft.getSegmentPreallocationStrategy());
  }

  private static void populateFromClusterMetadata(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var metadata = camunda.getCluster().getMetadata();
    final var syncDelay = metadata.getSyncDelay();
    final var syncTimeout = metadata.getSyncRequestTimeout();
    final var gossipFanout = metadata.getGossipFanout();
    final var syncInitializerDelay = metadata.getSyncInitializerDelay();
    final var bootstrapTimeout = metadata.getBootstrapTimeout();
    final var configManagerGossipConfig =
        new ClusterConfigurationGossiperConfig(
            syncDelay, syncTimeout, gossipFanout, syncInitializerDelay, bootstrapTimeout);
    override.getCluster().setConfigManager(new ConfigManagerCfg(configManagerGossipConfig));
  }

  private static void populateFromClusterNetwork(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var network = camunda.getCluster().getNetwork().withBrokerNetworkProperties();

    final var brokerNetwork = override.getNetwork();
    brokerNetwork.setHost(network.getHost());
    brokerNetwork.setAdvertisedHost(network.getAdvertisedHost());
    brokerNetwork.setPortOffset(network.getPortOffset());
    brokerNetwork.setMaxMessageSize(network.getMaxMessageSize());
    brokerNetwork.setSocketSendBuffer(network.getSocketSendBuffer());
    brokerNetwork.setSocketReceiveBuffer(network.getSocketReceiveBuffer());
    brokerNetwork.setHeartbeatTimeout(network.getHeartbeatTimeout());
    brokerNetwork.setHeartbeatInterval(network.getHeartbeatInterval());

    override.getGateway().getNetwork().setMaxMessageSize(network.getMaxMessageSize());

    populateFromCommandApi(override, camunda);
    populateFromInternalApi(override, camunda);
  }

  private static void populateFromInternalApi(
      final BrokerBasedProperties override, final Camunda camunda) {
    final InternalApi internalApi =
        camunda.getCluster().getNetwork().getInternalApi().withBrokerInternalApiProperties();

    final SocketBindingCfg socketBindingCfg = override.getNetwork().getInternalApi();

    socketBindingCfg.setHost(internalApi.getHost());
    socketBindingCfg.setPort(internalApi.getPort());
    socketBindingCfg.setAdvertisedHost(internalApi.getAdvertisedHost());
    final Integer advertisedPort = internalApi.getAdvertisedPort();
    if (advertisedPort != null) {
      socketBindingCfg.setAdvertisedPort(advertisedPort);
    }
  }

  private static void populateFromCommandApi(
      final BrokerBasedProperties override, final Camunda camunda) {
    final CommandApi commandApi = camunda.getCluster().getNetwork().getCommandApi();
    final CommandApiCfg commandApiCfg = override.getNetwork().getCommandApi();

    commandApiCfg.setHost(commandApi.getHost());
    final Integer port = commandApi.getPort();
    if (port != null) {
      commandApiCfg.setPort(port);
    }
    commandApiCfg.setAdvertisedHost(commandApi.getAdvertisedHost());
    final Integer advertisedPort = commandApi.getAdvertisedPort();
    if (advertisedPort != null) {
      commandApiCfg.setAdvertisedPort(advertisedPort);
    }
  }

  private static void populateFromRestFilters(
      final BrokerBasedProperties override, final Camunda camunda) {
    // Order between legacy and new filters props is not guaranteed.
    // Log common filters warning instead of using UnifiedConfigurationHelper logging.
    if (!override.getGateway().getFilters().isEmpty()) {
      final String warningMessage =
          String.format(
              "The following legacy property is no longer supported and should be removed in favor of '%s': %s",
              "camunda.api.rest.filters", "zeebe.broker.gateway.filters");
      LOGGER.warn(warningMessage);
    }

    final List<Filter> filters = camunda.getApi().getRest().getFilters();
    if (!filters.isEmpty()) {
      final List<FilterCfg> filterCfgList = filters.stream().map(Filter::toFilterCfg).toList();
      override.getGateway().setFilters(filterCfgList);
    }
  }

  private static void populateFromSystem(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var system = camunda.getSystem();

    final var threadsCfg = new ThreadsCfg();
    threadsCfg.setCpuThreadCount(system.getCpuThreadCount());
    threadsCfg.setIoThreadCount(system.getIoThreadCount());
    final var tenantPool = system.getActorPool();
    tenantPool.validate();
    threadsCfg.setPhysicalTenantActorPoolEnabled(tenantPool.isEnabled());
    override.setThreads(threadsCfg);

    final var enableVersionCheck = system.getUpgrade().getEnableVersionCheck();
    override.getExperimental().setVersionCheckRestrictionEnabled(enableVersionCheck);

    override.getExperimental().getQueryApi().setEnabled(system.getLegacyQueryApi().isEnabled());
  }

  private static void populateFromData(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Data data = camunda.getData();
    override.getData().setSnapshotPeriod(data.getSnapshotPeriod());

    populateFromExport(override, camunda);
    populateFromBackup(override, camunda);
  }

  private static void populateFromExport(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Export export = camunda.getData().getExport();
    final var exportingCfg =
        new ExportingCfg(
            export.getSkipRecords(),
            export.getDistributionInterval(),
            export.getMigrationStatusScanMaxRecords(),
            export.isExportOnlyBackedUpRecords());
    override.setExporting(exportingCfg);
  }

  private static void populateFromBackup(
      final BrokerBasedProperties override, final Camunda camunda) {
    final PrimaryStorageBackup primaryStorageBackup =
        camunda.getData().getPrimaryStorage().getBackup();
    final BackupCfg backupCfg = override.getData().getBackup();
    backupCfg.setStore(BackupStoreType.valueOf(primaryStorageBackup.getStore().name()));
    Preconditions.test(
        primaryStorageBackup.getReadTimeout() != null
            && !primaryStorageBackup.getReadTimeout().isPositive(),
        "BackupStore readTimeout must be positive");
    backupCfg.setReadTimeout(primaryStorageBackup.getReadTimeout());

    Preconditions.test(
        primaryStorageBackup.getWriteTimeout() != null
            && !primaryStorageBackup.getWriteTimeout().isPositive(),
        "BackupStore writeTimeout must be positive");
    backupCfg.setWriteTimeout(primaryStorageBackup.getWriteTimeout());

    Preconditions.test(
        primaryStorageBackup.getMaxReadRate() != null
            && primaryStorageBackup.getMaxReadRate().toBytes() < BackupCfg.MIN_MAX_READ_RATE_BYTES,
        "BackupStore maxReadRate must be at least %d bytes per second; leave it unset to not limit the read rate"
            .formatted(BackupCfg.MIN_MAX_READ_RATE_BYTES));
    backupCfg.setMaxReadRate(primaryStorageBackup.getMaxReadRate());

    populateFromS3(override, camunda);
    populateFromGcs(override, camunda);
    populateFromAzure(override, camunda);
    populateFromFilesystem(override, camunda);

    override.getData().setBackup(backupCfg);
  }

  private static void populateFromPrimaryStorage(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var primaryStorage = camunda.getData().getPrimaryStorage();
    final var data = override.getData();
    data.setDirectory(primaryStorage.getDirectory());
    data.setRuntimeDirectory(primaryStorage.getRuntimeDirectory());
    data.setLogIndexDensity(primaryStorage.getLogStream().getLogIndexDensity());
    data.setLogSegmentSize(primaryStorage.getLogStream().getLogSegmentSize());

    final var brokerDiskConfig = data.getDisk();
    final var unifiedDiskConfig = primaryStorage.getDisk();
    brokerDiskConfig.getFreeSpace().setProcessing(unifiedDiskConfig.getFreeSpace().getProcessing());
    brokerDiskConfig
        .getFreeSpace()
        .setReplication(unifiedDiskConfig.getFreeSpace().getReplication());
    brokerDiskConfig.setEnableMonitoring(unifiedDiskConfig.isMonitoringEnabled());
    brokerDiskConfig.setMonitoringInterval(unifiedDiskConfig.getMonitoringInterval());
    brokerDiskConfig.setSlowFlushThreshold(
        EnsureUtil.ensureAtLeast(
            "camunda.data.primary-storage.disk.slow-flush-threshold",
            unifiedDiskConfig.getSlowFlushThreshold(),
            Duration.ofMillis(1)));
    brokerDiskConfig
        .getHealthProbe()
        .setInterval(
            EnsureUtil.ensureAtLeast(
                "camunda.data.primary-storage.disk.health-probe.interval",
                unifiedDiskConfig.getHealthProbe().getInterval(),
                Duration.ofSeconds(1)));

    // Migrate RocksDB configuration from new unified config to old broker config structure
    populateFromRocksDb(override, primaryStorage);

    populateBackupScheduler(override, primaryStorage.getBackup(), camunda);
  }

  private static void populateFromRocksDb(
      final BrokerBasedProperties override, final PrimaryStorage primaryStorage) {
    final var unifiedRocksDb = primaryStorage.getRocksDb();
    final var brokerRocksDb = override.getExperimental().getRocksdb();

    if (brokerRocksDb.getColumnFamilyOptions() != null
        && !brokerRocksDb.getColumnFamilyOptions().isEmpty()) {
      LOGGER.warn(
          "Legacy column family options are deprecated! "
              + "Please use camunda.data.primary-storage.rocks-db.column-family-options.* instead.");
    }

    if (!unifiedRocksDb.getColumnFamilyOptions().isEmpty()) {
      brokerRocksDb.setColumnFamilyOptions(unifiedRocksDb.getColumnFamilyOptions());
    }

    brokerRocksDb.setEnableStatistics(unifiedRocksDb.isStatisticsEnabled());
    brokerRocksDb.setAccessMetrics(
        AccessMetricsConfiguration.Kind.valueOf(unifiedRocksDb.getAccessMetrics().name()));
    brokerRocksDb.setMemoryLimit(unifiedRocksDb.getMemoryLimit());
    brokerRocksDb.setMemoryAllocationStrategy(unifiedRocksDb.getMemoryAllocationStrategy());
    brokerRocksDb.setMemoryFraction(unifiedRocksDb.getMemoryFraction());
    brokerRocksDb.setMemoryMinimum(unifiedRocksDb.getMemoryMinimum());
    brokerRocksDb.setMaxMemoryFraction(unifiedRocksDb.getMaxMemoryFraction());
    brokerRocksDb.setMaxOpenFiles(unifiedRocksDb.getMaxOpenFiles());
    brokerRocksDb.setMaxWriteBufferNumber(unifiedRocksDb.getMaxWriteBufferNumber());
    brokerRocksDb.setMinWriteBufferNumberToMerge(unifiedRocksDb.getMinWriteBufferNumberToMerge());
    brokerRocksDb.setIoRateBytesPerSecond(unifiedRocksDb.getIoRateBytesPerSecond());
    brokerRocksDb.setDisableWal(unifiedRocksDb.isWalDisabled());
    brokerRocksDb.setEnableSstPartitioning(unifiedRocksDb.isSstPartitioningEnabled());
  }

  private static void populateFromS3(final BrokerBasedProperties override, final Camunda camunda) {
    final S3 s3 = camunda.getData().getPrimaryStorage().getBackup().getS3();
    final S3BackupStoreConfig s3BackupStoreConfig = override.getData().getBackup().getS3();
    s3BackupStoreConfig.setBucketName(s3.getBucketName());
    s3BackupStoreConfig.setEndpoint(s3.getEndpoint());
    s3BackupStoreConfig.setRegion(s3.getRegion());
    s3BackupStoreConfig.setAccessKey(s3.getAccessKey());
    s3BackupStoreConfig.setSecretKey(s3.getSecretKey());
    s3BackupStoreConfig.setApiCallTimeout(s3.getApiCallTimeout());
    s3BackupStoreConfig.setForcePathStyleAccess(s3.isForcePathStyleAccess());
    s3BackupStoreConfig.setCompression(s3.getCompression());
    s3BackupStoreConfig.setMaxConcurrentConnections(s3.getMaxConcurrentConnections());
    s3BackupStoreConfig.setConnectionAcquisitionTimeout(s3.getConnectionAcquisitionTimeout());
    s3BackupStoreConfig.setBasePath(s3.getBasePath());
    s3BackupStoreConfig.setSupportLegacyMd5(s3.isSupportLegacyMd5());
    s3BackupStoreConfig.setSsecKey(s3.getSsecKey());
    s3BackupStoreConfig.setDefaultsMode(s3.getDefaultsMode());
    s3BackupStoreConfig.setWaitForReplication(s3.isWaitForReplication());
    s3BackupStoreConfig.setReplicationPollInterval(s3.getReplicationPollInterval());
    s3BackupStoreConfig.setReplicationTimeout(s3.getReplicationTimeout());

    override.getData().getBackup().setS3(s3BackupStoreConfig);
  }

  private static void populateFromGcs(final BrokerBasedProperties override, final Camunda camunda) {
    final Gcs gcs = camunda.getData().getPrimaryStorage().getBackup().getGcs();
    final GcsBackupStoreConfig gcsBackupStoreConfig = override.getData().getBackup().getGcs();
    gcsBackupStoreConfig.setBucketName(gcs.getBucketName());
    gcsBackupStoreConfig.setBasePath(gcs.getBasePath());
    gcsBackupStoreConfig.setHost(gcs.getHost());
    gcsBackupStoreConfig.setAuth(GcsBackupStoreAuth.valueOf(gcs.getAuth().name()));
    gcsBackupStoreConfig.setMaxConcurrentTransfers(gcs.getMaxConcurrentTransfers());
    gcsBackupStoreConfig.setBufferSize(gcs.getBufferSize());
    gcsBackupStoreConfig.setRetry(
        new GcsBackupStoreConfig.Retry(
            gcs.getRetry().getTotalTimeout(), gcs.getRetry().getMaxAttempts()));

    override.getData().getBackup().setGcs(gcsBackupStoreConfig);
  }

  private static void populateFromAzure(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Azure azure = camunda.getData().getPrimaryStorage().getBackup().getAzure();
    final AzureBackupStoreConfig azureBackupStoreConfig = override.getData().getBackup().getAzure();
    azureBackupStoreConfig.setEndpoint(azure.getEndpoint());
    azureBackupStoreConfig.setAccountName(azure.getAccountName());
    azureBackupStoreConfig.setAccountKey(azure.getAccountKey());
    azureBackupStoreConfig.setConnectionString(azure.getConnectionString());
    azureBackupStoreConfig.setBasePath(azure.getBasePath());
    azureBackupStoreConfig.setCreateContainer(azure.isCreateContainer());
    azureBackupStoreConfig.setRetry(
        new AzureBackupStoreConfig.Retry(azure.getRetry().getMaxAttempts()));
    populateFromSasToken(override, camunda);

    override.getData().getBackup().setAzure(azureBackupStoreConfig);
  }

  private static void populateFromSasToken(
      final BrokerBasedProperties override, final Camunda camunda) {
    final SasToken sasToken =
        camunda.getData().getPrimaryStorage().getBackup().getAzure().getSasToken();
    final SasTokenConfig sasTokenConfig = override.getData().getBackup().getAzure().getSasToken();

    if (sasToken != null) {
      override.getData().getBackup().getAzure().setSasToken(sasToken.toSasTokenConfig());
    } else if (sasTokenConfig != null) {
      override
          .getData()
          .getBackup()
          .getAzure()
          .setSasToken(SasToken.fromSasTokenConfig(sasTokenConfig).toSasTokenConfig());
    }
  }

  private static void populateFromFilesystem(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Filesystem filesystem = camunda.getData().getPrimaryStorage().getBackup().getFilesystem();
    final FilesystemBackupStoreConfig filesystemBackupStoreConfig =
        override.getData().getBackup().getFilesystem();
    filesystemBackupStoreConfig.setBasePath(filesystem.getBasePath());
    filesystemBackupStoreConfig.setMaxConcurrentTransfers(filesystem.getMaxConcurrentTransfers());

    override.getData().getBackup().setFilesystem(filesystemBackupStoreConfig);
  }

  private static void populateBackupScheduler(
      final BrokerBasedProperties override,
      final PrimaryStorageBackup primaryStorageBackup,
      final Camunda camunda) {
    validateSchedulerConfiguration(primaryStorageBackup, camunda);

    final BackupCfg backupCfg = override.getData().getBackup();
    backupCfg.setRequired(primaryStorageBackup.isRequired());
    backupCfg.setContinuous(primaryStorageBackup.isContinuous());
    backupCfg.setSchedule(primaryStorageBackup.getSchedule());
    backupCfg.setCheckpointInterval(primaryStorageBackup.getCheckpointInterval());
    backupCfg.setLogUploadInterval(primaryStorageBackup.getLogUploadInterval());
    backupCfg.setOffset(primaryStorageBackup.getOffset());
    backupCfg.setRetention(primaryStorageBackup.getRetention());
  }

  private static void validateSchedulerConfiguration(
      final PrimaryStorageBackup primaryStorageBackup, final Camunda camunda) {
    final var dbType = camunda.getData().getSecondaryStorage().getType();

    final var logUploadInterval = primaryStorageBackup.getLogUploadInterval();
    if (logUploadInterval != null) {
      if (!logUploadInterval.isPositive()) {
        throw new IllegalArgumentException(
            "camunda.data.primary-storage.backup.log-upload-interval must be positive.");
      }
      if (!primaryStorageBackup.isContinuous()) {
        throw new IllegalArgumentException(
            "camunda.data.primary-storage.backup.log-upload-interval requires "
                + "camunda.data.primary-storage.backup.continuous to be set to true.");
      }
    }

    if (dbType.isElasticSearch() || dbType.isOpenSearch()) {
      // continuous, log-upload-interval, and retention are supported on document-based stores;
      // scheduled backups and checkpoint intervals are not (time-range restore is unavailable).
      final var unsupported = new ArrayList<String>();
      if (hasScheduleConfig(primaryStorageBackup)) {
        unsupported.add("camunda.data.primary-storage.backup.schedule");
      }
      final var checkpointInterval = primaryStorageBackup.getCheckpointInterval();
      if (checkpointInterval != null && !checkpointInterval.isZero()) {
        unsupported.add("camunda.data.primary-storage.backup.checkpoint-interval");
      }
      if (!unsupported.isEmpty()) {
        throw new IllegalArgumentException(
            "Backup properties %s are not compatible with secondary storage: `%s`. Please remove them."
                .formatted(unsupported, dbType));
      }
    } else if (primaryStorageBackup.isContinuous()
        && primaryStorageBackup.isRequired()
        && !hasScheduleConfig(primaryStorageBackup)) {
      throw new IllegalArgumentException(
          "Backup schedule is mandatory, none provided. Set camunda.data.primary-storage.backup.schedule "
              + "when camunda.data.primary-storage.backup.continuous and "
              + "camunda.data.primary-storage.backup.required are true.");
    }
  }

  private static boolean hasScheduleConfig(final PrimaryStorageBackup primaryStorageBackup) {
    return primaryStorageBackup.getSchedule() != null
        && !primaryStorageBackup.getSchedule().isBlank()
        && !primaryStorageBackup.getSchedule().equalsIgnoreCase("none");
  }

  private static void populateCamundaExporter(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Data data = camunda.getData();
    final SecondaryStorage secondaryStorage = data.getSecondaryStorage();

    if (!secondaryStorage.getAutoconfigureCamundaExporter()) {
      LOGGER.debug("Skipping autoconfiguration of the (default) exporter 'camundaexporter'");
      return;
    }

    if (secondaryStorage.getDocumentBasedDatabase() == null) {
      LOGGER.debug(
          "Skipping Camunda exporter configuration because database type {} is not document based",
          secondaryStorage.getType());
      return;
    }

    /* Load exporter config map */
    ExporterCfg exporter = override.getCamundaExporter();
    if (exporter == null) {
      exporter = new ExporterCfg();
      exporter.setArgs(new LinkedHashMap<>());
      override.getExporters().put(CAMUNDA_EXPORTER_NAME, exporter);
    }
    if (!hasText(exporter.getClassName())) {
      exporter.setClassName(CAMUNDA_EXPORTER_CLASS_NAME);
    }

    // https://github.com/camunda/camunda/issues/37880
    // it is possible to have an exporter with no args defined
    Map<String, Object> args = exporter.getArgs();
    if (args == null) {
      args = new LinkedHashMap<>();
      exporter.setArgs(args);
    }

    exporter.setArgs(
        ExporterConfiguration.of(io.camunda.exporter.config.ExporterConfiguration.class, args)
            .apply(
                config -> {
                  CamundaExporterConfigurationApplier.applyRetention(config, camunda);
                  CamundaExporterConfigurationApplier.applyConnect(config, camunda);
                  CamundaExporterConfigurationApplier.applyIndex(config, camunda);
                  CamundaExporterConfigurationApplier.applyHistory(config, camunda);
                  CamundaExporterConfigurationApplier.applyPostExportConfiguration(config, camunda);
                  CamundaExporterConfigurationApplier.applyBulk(config, camunda);
                  CamundaExporterConfigurationApplier.applyIncidentNotifier(config, camunda);
                  CamundaExporterConfigurationApplier.applyMisc(config, camunda);
                  CamundaExporterConfigurationApplier.applyExtensionProperties(config, camunda);
                })
            .toArgs());
  }

  private static void populateRdbmsExporter(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Data data = camunda.getData();
    final SecondaryStorage secondaryStorage = data.getSecondaryStorage();

    final Rdbms database = secondaryStorage.getRdbms();

    /* Limit */
    override
        .getExperimental()
        .getEngine()
        .getValidators()
        .setMaxIdFieldLength(database.getMaxVarcharFieldLength());
    override
        .getExperimental()
        .getEngine()
        .getValidators()
        .setMaxNameFieldLength(database.getMaxVarcharFieldLength());
    override
        .getExperimental()
        .getEngine()
        .getValidators()
        .setMaxWorkerTypeLength(database.getMaxVarcharFieldLength());

    /* Load exporter config map */

    // 'rdbms' is a reserved exporter: it is provisioned internally and configured through
    // camunda.data.secondary-storage.rdbms.* (resolved per physical tenant, see #57804). Any
    // attempt to configure it through the generic exporter properties is ignored: the reserved
    // config below always wins. Here we only handle the legacy zeebe.broker.exporters.rdbms.*
    // entry, which was copied into 'override' from the legacy properties and is about to be
    // overwritten by the reserved config; warn so the ignored config is not silent. The unified
    // camunda.data.exporters.rdbms.* entry lives in camunda.data.exporters and is warned about +
    // dropped in populateFromExporters instead. At this point the reserved exporter has not been
    // added yet, so a non-null entry can only come from user configuration.
    if (override.getRdbmsExporter() != null) {
      warnReservedRdbmsExporter("zeebe.broker.exporters.rdbms.*");
    }

    final var exporter = new ExporterCfg();
    exporter.setClassName(RDBMS_EXPORTER_CLASS_NAME);
    exporter.setArgs(new LinkedHashMap<>());
    override.getExporters().put(RDBMS_EXPORTER_NAME, exporter);

    /* Override config map values */

    // https://github.com/camunda/camunda/issues/37880
    // it is possible to have an exporter with no args defined
    final Map<String, Object> args =
        exporter.getArgs() == null ? new LinkedHashMap<>() : exporter.getArgs();

    exporter.setArgs(
        ExporterConfiguration.of(io.camunda.exporter.rdbms.ExporterConfiguration.class, args)
            .apply(config -> applyRdbmsExporterConfiguration(config, camunda))
            .toArgs());
  }

  /**
   * Builds a fully-resolved {@link io.camunda.exporter.rdbms.ExporterConfiguration} from a {@link
   * Camunda} object, mapping {@code camunda.data.secondary-storage.rdbms.*} (plus the shared audit
   * log, wait state, history deletion and extension property sections).
   *
   * <p>The RDBMS exporter is provisioned outside the Broker via Spring, so the Broker cannot pass
   * per-physical-tenant config through the exporter context. This lets the exporter factory resolve
   * the config per physical tenant from that tenant's {@code Camunda} instead (see #57804). It
   * shares the same mapping as {@link #populateRdbmsExporter(BrokerBasedProperties, Camunda)} so
   * the per-tenant object and the broker-supplied args cannot drift.
   */
  public static io.camunda.exporter.rdbms.ExporterConfiguration toRdbmsExporterConfiguration(
      final Camunda camunda) {
    return ExporterConfiguration.of(
            io.camunda.exporter.rdbms.ExporterConfiguration.class, new LinkedHashMap<>())
        .apply(config -> applyRdbmsExporterConfiguration(config, camunda))
        .get();
  }

  private static void applyRdbmsExporterConfiguration(
      final io.camunda.exporter.rdbms.ExporterConfiguration config, final Camunda camunda) {
    final Rdbms database = camunda.getData().getSecondaryStorage().getRdbms();
    config.setQueueSize(database.getQueueSize());
    config.setQueueMemoryLimit(database.getQueueMemoryLimit());
    config.setFlushInterval(database.getFlushInterval());
    config.setExportBatchOperationItemsOnCreation(database.isExportBatchOperationItemsOnCreation());
    config.setBatchOperationItemInsertBlockSize(database.getBatchOperationItemInsertBlockSize());
    config.setAuditLog(camunda.getData().getAuditLog().toConfiguration());
    config.setWaitState(camunda.getData().getWaitStates().toConfiguration());
    config.setHistoryDeletion(camunda.getData().getHistoryDeletion().toConfiguration());

    applyRdbmsHistoryExporterConfiguration(config.getHistory(), database);

    if (database.getProcessCache() != null) {
      config.getProcessCache().setMaxSize(database.getProcessCache().getMaxSize());
    }

    if (database.getBatchOperationCache() != null) {
      config.getBatchOperationCache().setMaxSize(database.getBatchOperationCache().getMaxSize());
    }

    if (database.getInsertBatching() != null) {
      config
          .getInsertBatching()
          .setMaxAuditLogInsertBatchSize(
              database.getInsertBatching().getMaxAuditLogInsertBatchSize());
      config
          .getInsertBatching()
          .setMaxVariableInsertBatchSize(
              database.getInsertBatching().getMaxVariableInsertBatchSize());
      config
          .getInsertBatching()
          .setMaxJobInsertBatchSize(database.getInsertBatching().getMaxJobInsertBatchSize());
      config
          .getInsertBatching()
          .setMaxFlowNodeInsertBatchSize(
              database.getInsertBatching().getMaxFlowNodeInsertBatchSize());
    }

    if (database.getAsyncReplication() != null) {
      final var asyncReplication = database.getAsyncReplication();
      config.getAsyncReplication().setEnabled(asyncReplication.isEnabled());
      if (asyncReplication.getType() != null) {
        config.getAsyncReplication().setType(asyncReplication.getType());
      }
      config.getAsyncReplication().setPollingInterval(asyncReplication.getPollingInterval());
      config.getAsyncReplication().setMinSyncReplicas(asyncReplication.getMinSyncReplicas());
      config.getAsyncReplication().setMaxLag(asyncReplication.getMaxLag());
      config
          .getAsyncReplication()
          .setPauseOnMaxLagExceeded(asyncReplication.isPauseOnMaxLagExceeded());
      if (asyncReplication.getDelay() != null) {
        config.getAsyncReplication().setDelay(asyncReplication.getDelay());
      }
      config.getAsyncReplication().setQueueDebounceTime(asyncReplication.getQueueDebounceTime());
      config.getAsyncReplication().setQueueCapacity(asyncReplication.getQueueCapacity());
    }

    applyRdbmsExtensionPropertyConfiguration(
        config.getExtensionProperties(), camunda.getData().getExtensionProperties());
  }

  private static void applyRdbmsExtensionPropertyConfiguration(
      final io.camunda.zeebe.exporter.common.extensionproperty.ExtensionPropertyConfiguration
          extensionProperties,
      final io.camunda.configuration.data.ExtensionProperties source) {
    extensionProperties.setToolNameProperty(source.getToolNameProperty());
    extensionProperties.setInboundConnectorTypeProperty(source.getInboundConnectorTypeProperty());
    extensionProperties.setToolPropertiesPrefix(source.getToolPropertiesPrefix());
  }

  private static void applyRdbmsHistoryExporterConfiguration(
      final io.camunda.exporter.rdbms.ExporterConfiguration.HistoryConfiguration history,
      final Rdbms database) {
    if (database.getHistory() == null) {
      return;
    }

    history.setDefaultHistoryTTL(database.getHistory().getDefaultHistoryTTL());
    history.setDefaultBatchOperationHistoryTTL(
        database.getHistory().getDefaultBatchOperationHistoryTTL());
    history.setBatchOperationCancelProcessInstanceHistoryTTL(
        database.getHistory().getBatchOperationCancelProcessInstanceHistoryTTL());
    history.setBatchOperationMigrateProcessInstanceHistoryTTL(
        database.getHistory().getBatchOperationMigrateProcessInstanceHistoryTTL());
    history.setBatchOperationModifyProcessInstanceHistoryTTL(
        database.getHistory().getBatchOperationModifyProcessInstanceHistoryTTL());
    history.setBatchOperationResolveIncidentHistoryTTL(
        database.getHistory().getBatchOperationResolveIncidentHistoryTTL());
    history.setMinHistoryCleanupInterval(database.getHistory().getMinHistoryCleanupInterval());
    history.setMaxHistoryCleanupInterval(database.getHistory().getMaxHistoryCleanupInterval());
    history.setHistoryCleanupBatchSize(database.getHistory().getHistoryCleanupBatchSize());
    history.setHistoryCleanupProcessInstanceBatchSize(
        database.getHistory().getHistoryCleanupProcessInstanceBatchSize());
    history.setUsageMetricsCleanup(database.getHistory().getUsageMetricsCleanup());
    history.setUsageMetricsTTL(database.getHistory().getUsageMetricsTTL());
    history.setMaxHistoryCleanupUsage(database.getHistory().getMaxHistoryCleanupUsage());
    history.setDecisionInstanceTTL(database.getHistory().getDecisionInstanceTTL());
  }

  private static void populateFromMonitoring(
      final BrokerBasedProperties override, final Camunda camunda) {
    populateFromMetrics(override, camunda);
  }

  private static void populateFromMetrics(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Metrics metrics = camunda.getMonitoring().getMetrics();
    override.getExperimental().getFeatures().setEnableActorMetrics(metrics.isActor());
    override.setExecutionMetricsExporterEnabled(metrics.isEnableExporterExecutionMetrics());

    final var jobMetrics = metrics.getJobMetrics();
    final var jobMetricsCfg = override.getExperimental().getEngine().getJobMetrics();
    jobMetricsCfg.setExportInterval(jobMetrics.getExportInterval());
    jobMetricsCfg.setMaxWorkerNameLength(jobMetrics.getMaxWorkerNameLength());
    jobMetricsCfg.setMaxJobTypeLength(jobMetrics.getMaxJobTypeLength());
    jobMetricsCfg.setMaxTenantIdLength(jobMetrics.getMaxTenantIdLength());
    jobMetricsCfg.setMaxUniqueKeys(jobMetrics.getMaxUniqueKeys());
    jobMetricsCfg.setEnabled(jobMetrics.isEnabled());

    override
        .getExperimental()
        .getEngine()
        .getUsageMetrics()
        .setExportInterval(metrics.getUsageMetrics().getExportInterval());
  }

  private void setArgIfNotNull(
      final Map<String, Object> args, final String breadcrumb, final Object value) {
    if (value != null) {
      setArg(args, breadcrumb, value);
    }
  }

  @SuppressWarnings("unchecked")
  private void setArg(final Map<String, Object> args, final String breadcrumb, final Object value) {
    final String[] keys = breadcrumb.split("\\.");
    Map<String, Object> cursor = args;
    for (int i = 0; i < keys.length - 1; i++) {
      cursor = (Map<String, Object>) cursor.computeIfAbsent(keys[i], k -> new LinkedHashMap<>());
    }
    cursor.put(keys[keys.length - 1], value);
  }

  private static void populateFromExporters(
      final BrokerBasedProperties override, final Camunda camunda) {
    final Map<String, Exporter> exporters = camunda.getData().getExporters();

    // Log common legacy exporters warning instead of using UnifiedConfigurationHelper logging.
    if (!override.getExporters().isEmpty()) {
      final String warningMessage =
          String.format(
              "The following legacy property is no longer supported and should be removed in favor of '%s': %s",
              "camunda.data.exporters", "zeebe.broker.exporters");
      LOGGER.warn(warningMessage);
    }

    final boolean rdbmsReserved =
        camunda.getData().getSecondaryStorage().getType() == SecondaryStorageType.rdbms;
    final List<ExporterConfigMerger> mergers = ExporterArgsMergers.load();

    exporters.forEach(
        (name, exporter) -> {
          // The reserved 'rdbms' exporter is provisioned from
          // camunda.data.secondary-storage.rdbms.* in populateRdbmsExporter; the unified
          // camunda.data.exporters.rdbms.* config for it is ignored and must not overwrite the
          // reserved config. Warn (so it is not silent) and drop it.
          if (rdbmsReserved && RDBMS_EXPORTER_NAME.equals(name)) {
            warnReservedRdbmsExporter("camunda.data.exporters.rdbms.*");
            return;
          }
          final ExporterCfg newCfg = exporter.toExporterCfg();
          final ExporterCfg existing = override.getExporters().get(name);
          if (existing != null && existing.getArgs() != null) {
            newCfg.setArgs(mergeExporterArgs(mergers, name, newCfg, existing));
          }
          override.getExporters().put(name, newCfg);
        });

    ExporterIsolationValidation.validate(override.getExporters(), camunda);
  }

  private static void warnReservedRdbmsExporter(final String genericProperty) {
    LOGGER.warn(
        "The 'rdbms' exporter is reserved and cannot be configured through the generic exporter "
            + "property '{}'. This configuration is ignored; configure it through "
            + "'camunda.data.secondary-storage.rdbms.*' instead.",
        genericProperty);
  }

  /**
   * Merges the legacy {@code args} (base) with the unified {@code args} (overlay) for one exporter.
   * When an {@link ExporterConfigMerger} ships for the exporter's class, that class-aware merger
   * deep-merges them (unified wins per key, legacy fills gaps); otherwise the unified args replace
   * the legacy args wholesale — partial inheritance is only offered for classes whose config model
   * a merger can introspect. Never mutates the input maps.
   *
   * <p>Merging is therefore attempted only for a <em>bundled</em> exporter that both entries agree
   * on. It is skipped — unified args replace the legacy map wholesale — when either entry declares
   * a {@code jarPath}, i.e. an external exporter loaded from its own jar, and likewise when the two
   * entries name different classes or leave the class unset. An external exporter's args are an
   * opaque, user-defined shape: no bundled merger claims its class, and its jar is loaded in an
   * isolated class loader after configuration resolution, so there is nothing here that can safely
   * decide which legacy keys still apply. Replacing wholesale keeps the declared unified config
   * authoritative rather than silently reviving keys from a possibly incompatible older setup.
   */
  private static Map<String, Object> mergeExporterArgs(
      final List<ExporterConfigMerger> mergers,
      final String exporterName,
      final ExporterCfg unified,
      final ExporterCfg legacy) {
    if (hasText(unified.getJarPath()) || hasText(legacy.getJarPath())) {
      return unified.getArgs();
    }
    final String unifiedClassName = unified.getClassName();
    final String legacyClassName = legacy.getClassName();
    if (!hasText(unifiedClassName)
        || !hasText(legacyClassName)
        || !unifiedClassName.equals(legacyClassName)) {
      return unified.getArgs();
    }
    final String context = String.format("exporter '%s'", exporterName);
    final ExporterConfigMerger merger =
        ExporterArgsMergers.find(mergers, unifiedClassName, context);
    if (merger == null) {
      // no merger for this class: whole-map replace, the unified args exactly as declared
      return unified.getArgs();
    }
    // legacy is the base (root position), unified overrides (tenant position) so unified wins
    return ExporterArgsMergers.merge(merger, legacy.getArgs(), unified.getArgs(), context);
  }

  private static boolean hasText(final String value) {
    return value != null && !value.isBlank();
  }

  private static void populateFromGlobalListeners(
      final BrokerBasedProperties override, final Camunda camunda) {
    override
        .getExperimental()
        .getEngine()
        .setGlobalListeners(camunda.getCluster().getGlobalListeners());
  }

  private static void populateFromProcessInstanceCreation(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var processInstanceCreation = camunda.getProcessInstanceCreation();
    final var processInstanceCreationCfg =
        override.getExperimental().getEngine().getProcessInstanceCreation();
    processInstanceCreationCfg.setBusinessIdUniquenessEnabled(
        processInstanceCreation.isBusinessIdUniquenessEnabled());
    processInstanceCreationCfg.setMessageStartDedupExpirationSweepInterval(
        processInstanceCreation.getMessageStartDedupExpirationSweepInterval());
    processInstanceCreationCfg.setMessageStartDedupExpirationSweepBatchLimit(
        processInstanceCreation.getMessageStartDedupExpirationSweepBatchLimit());
    processInstanceCreationCfg.setMessageStartAskRetryInterval(
        processInstanceCreation.getMessageStartAskRetryInterval());
    processInstanceCreationCfg.setMessageStartLockReleasePollInterval(
        processInstanceCreation.getMessageStartLockReleasePollInterval());
    processInstanceCreationCfg.setMessageStartLockReleasePollBatchLimit(
        processInstanceCreation.getMessageStartLockReleasePollBatchLimit());
  }

  private static void populateFromJobs(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var job = camunda.getProcessing().getEngine().getJob();
    final var jobsCfg = override.getExperimental().getEngine().getJobs();
    jobsCfg.setIncludeVariablesInJobCompletedEvent(job.isIncludeVariablesInJobCompletedEvent());
    jobsCfg.setTimeoutCheckerBatchLimit(job.getTimeoutCheckerBatchLimit());
    jobsCfg.setTimeoutCheckerPollingInterval(job.getTimeoutCheckerPollingInterval());
  }

  private static void populateFromExecutionLimit(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var executionLimit = camunda.getProcessing().getEngine().getExecutionLimit();
    final var executionLimitCfg = new ExecutionLimitCfg();
    executionLimitCfg.setMaxActivations(executionLimit.getMaxActivations());
    executionLimitCfg.setRetryActivations(executionLimit.getRetryActivations());
    executionLimitCfg.setMaxActivationsByType(executionLimit.getMaxActivationsByType());
    override.getExperimental().getEngine().configureExecutionLimit(executionLimitCfg);
  }

  private static void populateFromSecretResolution(
      final BrokerBasedProperties override, final Camunda camunda) {
    final var engineSecrets = camunda.getProcessing().getEngine().getSecrets();
    final var secretResolutionCfg = override.getExperimental().getEngine().getSecretResolution();
    secretResolutionCfg.setInterval(engineSecrets.getInterval());
    secretResolutionCfg.setRetryMaxAttempts(engineSecrets.getRetryMaxAttempts());
    secretResolutionCfg.setRetryInitialDelay(engineSecrets.getRetryInitialDelay());
    secretResolutionCfg.setRetryMaxDelay(engineSecrets.getRetryMaxDelay());
    secretResolutionCfg.setRetryBackoffFactor(engineSecrets.getRetryBackoffFactor());
    secretResolutionCfg.setBatchResolutionLimit(engineSecrets.getBatchResolutionLimit());
    secretResolutionCfg.setWakeDelay(engineSecrets.getWakeDelay());
  }

  private static void populateFromHub(final BrokerBasedProperties override, final Camunda camunda) {
    final Hub hub = camunda.getHub();
    final HubCfg hubCfg = override.getExperimental().getEngine().getHub();
    hubCfg.setManaged(hub.isManaged());
    final String target = hub.getTarget();
    hubCfg.setTarget(target == null || target.isBlank() ? null : target);
  }

  private static void populateFromStorageOrdinals(
      final BrokerBasedProperties override, final Camunda camunda) {
    final EngineStorageOrdinals camundaStorageOrdinals =
        camunda.getProcessing().getEngine().getStorageOrdinals();
    final StorageOrdinalsCfg overrideStorageOrdinals =
        override.getExperimental().getEngine().getStorageOrdinals();
    overrideStorageOrdinals.setEnableArchiverless(camundaStorageOrdinals.isEnableArchiverless());
    overrideStorageOrdinals.setFixedStorageOrdinals(
        camundaStorageOrdinals.getFixedStorageOrdinals());
  }
}
