/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.beanoverrides;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.beans.GatewayRestProperties;
import io.camunda.configuration.beans.LegacyGatewayRestProperties;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.monitoring.metrics.JobMetricsConfig;
import io.camunda.zeebe.gateway.rest.config.GatewayRestConfiguration;
import io.camunda.zeebe.gateway.rest.config.GatewayRestConfiguration.JobMetricsConfiguration;
import org.springframework.beans.BeanUtils;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;

@Configuration
@EnableConfigurationProperties(LegacyGatewayRestProperties.class)
@DependsOn("unifiedConfigurationHelper")
public class GatewayRestPropertiesOverride {

  private final UnifiedConfiguration unifiedConfiguration;
  private final LegacyGatewayRestProperties legacyGatewayRestProperties;

  public GatewayRestPropertiesOverride(
      final UnifiedConfiguration unifiedConfiguration,
      final LegacyGatewayRestProperties legacyGatewayRestProperties) {
    this.unifiedConfiguration = unifiedConfiguration;
    this.legacyGatewayRestProperties = legacyGatewayRestProperties;
  }

  @Bean
  @Primary
  public GatewayRestProperties gatewayRestProperties() {
    final GatewayRestProperties override = new GatewayRestProperties();
    BeanUtils.copyProperties(legacyGatewayRestProperties, override);
    new Converter(unifiedConfiguration.getCamunda()).applyTo(override);
    return override;
  }

  /** Maps a {@link Camunda} configuration into a {@link GatewayRestConfiguration}. */
  public static final class Converter {

    // ES/OS reject document ids over 512 bytes. The exporter builds variable ids as
    // "<key>-<name>-local", so 19 digits, a dash and the suffix leave 486 bytes for the name.
    private static final int SEARCH_ENGINE_MAX_VARIABLE_NAME_BYTES = 486;

    private final Camunda camunda;

    public Converter(final Camunda camunda) {
      this.camunda = camunda;
    }

    public GatewayRestConfiguration convert() {
      final GatewayRestConfiguration config = new GatewayRestConfiguration();
      applyTo(config);
      return config;
    }

    public void applyTo(final GatewayRestConfiguration override) {
      populateFromJobMetrics(override);
      populateFromValidators(override);
      override.setWaitStatesEnabled(camunda.getData().getWaitStates().isEnabled());
    }

    private void populateFromJobMetrics(final GatewayRestConfiguration override) {
      final JobMetricsConfig jobMetrics = camunda.getMonitoring().getMetrics().getJobMetrics();
      final JobMetricsConfiguration jobMetricsConfiguration = override.getJobMetrics();
      jobMetricsConfiguration.setExportInterval(jobMetrics.getExportInterval());
      jobMetricsConfiguration.setMaxWorkerNameLength(jobMetrics.getMaxWorkerNameLength());
      jobMetricsConfiguration.setMaxJobTypeLength(jobMetrics.getMaxJobTypeLength());
      jobMetricsConfiguration.setMaxTenantIdLength(jobMetrics.getMaxTenantIdLength());
      jobMetricsConfiguration.setMaxUniqueKeys(jobMetrics.getMaxUniqueKeys());
      jobMetricsConfiguration.setEnabled(jobMetrics.isEnabled());
    }

    private void populateFromValidators(final GatewayRestConfiguration override) {
      final var maxClusterVariableMetadataSize =
          camunda.getApi().getRest().getClusterVariable().getMaxMetadataSize();
      if (maxClusterVariableMetadataSize != null) {
        override.setMaxClusterVariableMetadataSize(maxClusterVariableMetadataSize);
      }

      final var secondaryStorageType = camunda.getData().getSecondaryStorage().getType();
      if (secondaryStorageType == SecondaryStorageType.elasticsearch
          || secondaryStorageType == SecondaryStorageType.opensearch) {
        override.setMaxVariableNameBytes(SEARCH_ENGINE_MAX_VARIABLE_NAME_BYTES);
      }

      if (secondaryStorageType != SecondaryStorageType.rdbms) {
        return;
      }
      final var maxNameFieldLength =
          camunda.getData().getSecondaryStorage().getRdbms().getMaxVarcharFieldLength();
      override.setMaxNameFieldLength(maxNameFieldLength);
    }
  }
}
