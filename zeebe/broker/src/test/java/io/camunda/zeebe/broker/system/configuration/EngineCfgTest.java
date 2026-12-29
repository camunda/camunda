/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.broker.system.configuration.engine.EngineCfg;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.GlobalListenerConfiguration;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class EngineCfgTest {

  public final Map<String, String> environment = new HashMap<>();

  @Test
  void shouldNotBindExecutionLimitsFromLegacyProperties() {
    // given
    final var properties =
        Map.of(
            "zeebe.broker.experimental.engine.execution-limit.max-activations", "20",
            "zeebe.broker.experimental.engine.execution-limit.retry-activations", "5",
            "zeebe.broker.experimental.engine.execution-limit.max-activations-by-type[SERVICE_TASK]",
                "12");

    // when
    final var config =
        TestConfigReader.readConfig("empty", properties)
            .getExperimental()
            .getEngine()
            .createEngineConfiguration();

    // then
    assertThat(config.getExecutionLimitMaxActivations()).isEqualTo(Integer.MAX_VALUE);
    assertThat(config.getExecutionLimitRetryActivations()).isEqualTo(100);
    assertThat(config.getExecutionLimitMaxActivationsByType()).isEmpty();
  }

  @Test
  void shouldCreateEngineConfigurationFromDefaults() {
    // given
    final BrokerCfg cfg = TestConfigReader.readConfig("empty", environment);

    // when
    final var configuration = cfg.getExperimental().getEngine().createEngineConfiguration();

    // then
    assertThat(configuration.getMessagesTtlCheckerBatchLimit()).isEqualTo(100);
    assertThat(configuration.getMessagesTtlCheckerInterval()).isEqualTo(Duration.ofMinutes(1));
    assertThat(configuration.getMessagesPendingSubscriptionRecoveryBatchLimit())
        .isEqualTo(EngineConfiguration.DEFAULT_MESSAGES_PENDING_SUBSCRIPTION_RECOVERY_BATCH_LIMIT);
    assertThat(configuration.getDrgCacheCapacity()).isEqualTo(1000L);
    assertThat(configuration.getJobsTimeoutCheckerPollingInterval())
        .isEqualTo(Duration.ofSeconds(1));
    assertThat(configuration.getJobsTimeoutCheckerBatchLimit()).isEqualTo(Integer.MAX_VALUE);
    assertThat(configuration.getFormCacheCapacity())
        .isEqualTo(EngineConfiguration.DEFAULT_FORM_CACHE_CAPACITY);
    assertThat(configuration.getProcessCacheCapacity())
        .isEqualTo(EngineConfiguration.DEFAULT_PROCESS_CACHE_CAPACITY);
    assertThat(configuration.getValidatorsResultsOutputMaxSize())
        .isEqualTo(EngineConfiguration.DEFAULT_VALIDATORS_RESULTS_OUTPUT_MAX_SIZE);
    assertThat(configuration.getMaxProcessDepth())
        .isEqualTo(EngineConfiguration.DEFAULT_MAX_PROCESS_DEPTH);
    assertThat(configuration.getExecutionLimitMaxActivations()).isEqualTo(Integer.MAX_VALUE);
    assertThat(configuration.getExecutionLimitRetryActivations()).isEqualTo(100);
    assertThat(configuration.getExecutionLimitMaxActivationsByType()).isEmpty();
    assertThat(configuration.getCommandRedistributionInterval())
        .isEqualTo(EngineConfiguration.DEFAULT_COMMAND_REDISTRIBUTION_INTERVAL);
    assertThat(configuration.getCommandRedistributionMaxBackoff())
        .isEqualTo(EngineConfiguration.DEFAULT_COMMAND_REDISTRIBUTION_MAX_BACKOFF_DURATION);
    assertThat(configuration.getJobMetricsExportInterval())
        .isEqualTo(EngineConfiguration.DEFAULT_JOB_METRICS_EXPORT_INTERVAL);
    assertThat(configuration.isJobMetricsExportEnabled())
        .isEqualTo(EngineConfiguration.DEFAULT_JOB_METRICS_EXPORT_ENABLED);
    assertThat(configuration.getJobMetricsMaxWorkerNameLength())
        .isEqualTo(EngineConfiguration.DEFAULT_JOB_METRICS_MAX_WORKER_NAME_LENGTH);
    assertThat(configuration.getJobMetricsMaxTypeLength())
        .isEqualTo(EngineConfiguration.DEFAULT_JOB_METRICS_MAX_TYPE_LENGTH);
    assertThat(configuration.getMaxIdFieldLength())
        .isEqualTo(EngineConfiguration.DEFAULT_MAX_ID_FIELD_LENGTH);
    assertThat(configuration.getMaxNameFieldLength())
        .isEqualTo(EngineConfiguration.DEFAULT_MAX_NAME_FIELD_LENGTH);
    assertThat(configuration.getJobMetricsMaxTenantIdLength())
        .isEqualTo(EngineConfiguration.DEFAULT_JOB_METRICS_MAX_TENANT_ID_LENGTH);
    assertThat(configuration.getJobMetricsMaxUniqueKeys())
        .isEqualTo(EngineConfiguration.DEFAULT_JOB_METRICS_MAX_UNIQUE_KEYS);
    assertThat(configuration.getGlobalListeners().userTask()).isEmpty();
    assertThat(configuration.getExpressionEvaluationTimeout()).isEqualTo(Duration.ofSeconds(5));
    assertThat(configuration.isBusinessIdUniquenessEnabled())
        .isEqualTo(EngineConfiguration.DEFAULT_BUSINESS_ID_UNIQUENESS_ENABLED);
    assertThat(configuration.isEnableRpaReexportMigration())
        .isEqualTo(EngineConfiguration.DEFAULT_ENABLE_RPA_REEXPORT_MIGRATION);
    assertThat(configuration.isEnableProcessDefinitionRestore())
        .isEqualTo(EngineConfiguration.DEFAULT_ENABLE_PROCESS_DEFINITION_RESTORE);
    assertThat(configuration.getGroupNameCacheCapacity())
        .isEqualTo(EngineConfiguration.DEFAULT_GROUP_NAME_CACHE_CAPACITY);
    assertThat(configuration.isCandidateGroupNameResolution())
        .isEqualTo(EngineConfiguration.DEFAULT_CANDIDATE_GROUP_NAME_RESOLUTION);
    assertThat(configuration.isProcessCacheSoftValues())
        .isEqualTo(EngineConfiguration.DEFAULT_PROCESS_CACHE_SOFT_VALUES);
    assertThat(configuration.getSecretResolutionInterval())
        .isEqualTo(EngineConfiguration.DEFAULT_SECRET_RESOLUTION_INTERVAL);
    assertThat(configuration.getSecretResolutionRetryMaxAttempts())
        .isEqualTo(EngineConfiguration.DEFAULT_SECRET_RESOLUTION_RETRY_MAX_ATTEMPTS);
    assertThat(configuration.getSecretResolutionRetryInitialDelay())
        .isEqualTo(EngineConfiguration.DEFAULT_SECRET_RESOLUTION_RETRY_INITIAL_DELAY);
    assertThat(configuration.getSecretResolutionRetryMaxDelay())
        .isEqualTo(EngineConfiguration.DEFAULT_SECRET_RESOLUTION_RETRY_MAX_DELAY);
    assertThat(configuration.getSecretResolutionRetryBackoffFactor())
        .isEqualTo(EngineConfiguration.DEFAULT_SECRET_RESOLUTION_RETRY_BACKOFF_FACTOR);
    assertThat(configuration.getSecretResolutionBatchLimit())
        .isEqualTo(EngineConfiguration.DEFAULT_SECRET_RESOLUTION_BATCH_LIMIT);
    assertThat(configuration.isArchiverlessEnabled())
        .isEqualTo(EngineConfiguration.DEFAULT_ENGINE_STORAGE_ORDINALS_ENABLE_ARCHIVERLESS);
    assertThat(configuration.getFixedStorageOrdinals())
        .isEqualTo(EngineConfiguration.DEFAULT_ENGINE_STORAGE_ORDINALS_FIXED_STORAGE_ORDINALS);
    assertThat(configuration.getInputMappingMode())
        .isEqualTo(EngineConfiguration.InputMappingMode.COMBINED);
    assertThat(configuration.getOutputMappingMode())
        .isEqualTo(EngineConfiguration.OutputMappingMode.COMBINED);
    assertThat(configuration.getDeploymentCacheTtl())
        .isEqualTo(EngineConfiguration.DEFAULT_DEPLOYMENT_CACHE_TTL);
  }

  @Test
  void shouldSetDeploymentCacheTtl() {
    // given
    final var engineCfg = new EngineCfg();
    engineCfg.getCaches().setDeploymentCacheTtl(Duration.ofMinutes(5));

    // when
    final var configuration = engineCfg.createEngineConfiguration();

    // then
    assertThat(configuration.getDeploymentCacheTtl()).isEqualTo(Duration.ofMinutes(5));
  }

  @Test
  void shouldCreateEngineConfigurationFromConfig() {
    // given
    final BrokerCfg cfg = TestConfigReader.readConfig("engine", environment);

    // when
    final var configuration = cfg.getExperimental().getEngine().createEngineConfiguration();

    // then
    assertThat(configuration.getMessagesTtlCheckerBatchLimit()).isEqualTo(1000);
    assertThat(configuration.getMessagesTtlCheckerInterval()).isEqualTo(Duration.ofSeconds(15));
    assertThat(configuration.getDrgCacheCapacity()).isEqualTo(2000L);
    assertThat(configuration.getJobsTimeoutCheckerPollingInterval())
        .isEqualTo(Duration.ofSeconds(15));
    assertThat(configuration.getJobsTimeoutCheckerBatchLimit()).isEqualTo(1000);
    assertThat(configuration.getValidatorsResultsOutputMaxSize()).isEqualTo(2000);
    assertThat(configuration.getMaxProcessDepth()).isEqualTo(2000);
    assertThat(configuration.getCommandRedistributionInterval()).isEqualTo(Duration.ofSeconds(60));
    assertThat(configuration.getCommandRedistributionMaxBackoff())
        .isEqualTo(Duration.ofMinutes(20));
    assertThat(configuration.getJobMetricsExportInterval()).isEqualTo(Duration.ofMinutes(10));
    assertThat(configuration.isJobMetricsExportEnabled()).isFalse();
    assertThat(configuration.getMaxIdFieldLength()).isEqualTo(255);
    assertThat(configuration.getMaxNameFieldLength()).isEqualTo(256);
    assertThat(configuration.getJobMetricsMaxWorkerNameLength()).isEqualTo(50);
    assertThat(configuration.getJobMetricsMaxTypeLength()).isEqualTo(75);
    assertThat(configuration.getJobMetricsMaxTenantIdLength()).isEqualTo(20);
    assertThat(configuration.getJobMetricsMaxUniqueKeys()).isEqualTo(5000);
    assertThat(configuration.getGlobalListeners().userTask()).hasSize(2);
    final var taskListeners = configuration.getGlobalListeners().userTask();
    assertListenerCfg(
        taskListeners.get(0), "test1", new String[] {"creating", "canceling"}, "5", false);
    assertListenerCfg(
        taskListeners.get(1), "test2", new String[] {"assigning", "canceling"}, "2", true);
    assertThat(configuration.getExpressionEvaluationTimeout()).isEqualTo(Duration.ofSeconds(2));
    assertThat(configuration.isBusinessIdUniquenessEnabled()).isTrue();
    assertThat(configuration.isEnableRpaReexportMigration()).isFalse();
    assertThat(configuration.isEnableProcessDefinitionRestore()).isFalse();
    assertThat(configuration.getGroupNameCacheCapacity()).isEqualTo(2000);
    assertThat(configuration.isCandidateGroupNameResolution()).isFalse();
    assertThat(configuration.isArchiverlessEnabled()).isTrue();
    assertThat(configuration.getFixedStorageOrdinals()).containsExactly(1001, 1002);
    assertThat(configuration.isHubManaged()).isTrue();
    assertThat(configuration.getHubTarget()).isEqualTo("hub-target-a");
  }

  void assertListenerCfg(
      final GlobalListenerConfiguration config,
      final String type,
      final String[] eventTypes,
      final String retries,
      final boolean afterNonGlobal) {
    assertThat(config.type()).isEqualTo(type);
    assertThat(config.eventTypes()).containsExactly(eventTypes);
    assertThat(config.retries()).isEqualTo(retries);
    assertThat(config.afterNonGlobal()).isEqualTo(afterNonGlobal);
  }
}
