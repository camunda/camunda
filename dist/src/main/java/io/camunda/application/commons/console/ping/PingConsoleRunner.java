/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.console.ping;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.application.Profile;
import io.camunda.application.commons.console.ping.PingConsoleRunner.ConsolePingConfiguration;
import io.camunda.application.commons.console.ping.PingConsoleTask.LicensePayload;
import io.camunda.application.commons.hub.ping.M2MCredentials;
import io.camunda.application.commons.hub.ping.M2MTokenProvider;
import io.camunda.service.ManagementServices;
import io.camunda.zeebe.broker.client.api.BrokerTopologyListener;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.VersionUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.error.FatalErrorHandler;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import java.net.URI;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.NoneNestedConditions;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Pings the Camunda Console endpoint on a scheduled basis.
 *
 * @deprecated Use {@code camunda.hub.ping} configuration instead. This runner is retained for
 *     backwards compatibility and will be removed in a future release. It is disabled automatically
 *     when {@code camunda.hub.ping.enabled=true}.
 *     <p><b>Important:</b> The ping endpoint now requires authentication regardless of which
 *     configuration path is used. Before upgrading, you must add M2M credentials under {@code
 *     camunda.console.ping.credentials} ({@code token-endpoint}, {@code client-id}, {@code
 *     client-secret}). Missing credentials will cause all pings to fail at startup validation.
 */
@Deprecated
@Component
@EnableConfigurationProperties({ConsolePingConfiguration.class})
// both must match: runs only when the console ping is enabled and the Hub ping that replaces it is
// not, so a cluster that has both flags set pings once, through PingHubRunner
@ConditionalOnBooleanProperty("camunda.console.ping.enabled")
@Conditional(PingConsoleRunner.HubPingNotEnabled.class)
public class PingConsoleRunner implements ApplicationRunner, BrokerTopologyListener {
  private static final Logger LOGGER = LoggerFactory.getLogger(PingConsoleRunner.class);
  private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ISO_DATE_TIME;
  private final ConsolePingConfiguration pingConfiguration;
  private final ManagementServices managementServices;
  private Either<Exception, String> licensePayload;
  private final BrokerTopologyManager brokerTopologyManager;
  private final ApplicationContext applicationContext;

  @Autowired
  public PingConsoleRunner(
      final ConsolePingConfiguration pingConfigurationProperties,
      final ManagementServices managementServices,
      final ApplicationContext applicationContext,
      final BrokerTopologyManager brokerTopologyManager) {
    pingConfiguration = pingConfigurationProperties;
    this.managementServices = managementServices;
    this.applicationContext = applicationContext;
    this.brokerTopologyManager = brokerTopologyManager;
  }

  @Override
  public void run(final ApplicationArguments args) {
    LOGGER.warn(
        "camunda.console.ping is deprecated. Please migrate to camunda.hub.ping configuration.");
    waitForClusterId()
        .thenAccept(this::buildLicensePayload)
        .thenRun(
            () -> {
              final var validationResult = validateConfiguration();
              if (validationResult.isRight()) {
                startPingTask();
              } else {
                LOGGER.error("Configuration validation failed: {}", validationResult.getLeft());
              }
            });
  }

  private void startPingTask() {
    LOGGER.info(
        "Console ping is enabled for cluster ID of {}, with endpoint: {}, and period of {}.",
        brokerTopologyManager.getClusterConfiguration().clusterId().get(),
        pingConfiguration.endpoint(),
        pingConfiguration.pingPeriod());
    final var tokenProvider = new M2MTokenProvider(pingConfiguration.credentials());
    final var executor = createTaskExecutor();
    executor.scheduleAtFixedRate(
        new PingConsoleTask(pingConfiguration, tokenProvider, licensePayload.get()),
        1000,
        pingConfiguration.pingPeriod().toMillis(),
        TimeUnit.MILLISECONDS);
  }

  @VisibleForTesting
  protected Either<String, Void> validateConfiguration() {
    if (pingConfiguration.endpoint() == null) {
      return Either.left("Ping endpoint must not be null.");
    }
    if (pingConfiguration.endpoint().getScheme() == null
        || pingConfiguration.endpoint().getHost() == null) {
      return Either.left(
          String.format("Ping endpoint %s must be a valid URI.", pingConfiguration.endpoint()));
    }
    if (brokerTopologyManager.getClusterConfiguration().clusterId().get().isBlank()) {
      return Either.left("Cluster ID must not be null or empty.");
    }
    if (pingConfiguration.clusterName() == null || pingConfiguration.clusterName().isBlank()) {
      return Either.left("Cluster name must not be null or empty.");
    }
    if (pingConfiguration.pingPeriod().isZero() || pingConfiguration.pingPeriod().isNegative()) {
      return Either.left("Ping period must be greater than zero.");
    }
    if (pingConfiguration.retry() != null) {
      if (pingConfiguration.retry().getMaxRetries() <= 0) {
        return Either.left("Number of max retries must be greater than zero.");
      }
      if (pingConfiguration.retry().getRetryDelayMultiplier() <= 0) {
        return Either.left("Retry delay multiplier must be greater than zero.");
      }
      if (pingConfiguration.retry().getMaxRetryDelay().isZero()
          || pingConfiguration.retry().getMaxRetryDelay().isNegative()) {
        return Either.left("Max retry delay must be greater than zero.");
      }
      if (pingConfiguration.retry().getMinRetryDelay().isZero()
          || pingConfiguration.retry().getMinRetryDelay().isNegative()) {
        return Either.left("Min retry delay must be greater than zero.");
      }
      if (pingConfiguration
              .retry()
              .getMaxRetryDelay()
              .compareTo(pingConfiguration.retry().getMinRetryDelay())
          < 0) {
        return Either.left("Max retry delay must be greater than or equal to min retry delay.");
      }
    }
    if (pingConfiguration.credentials() == null) {
      return Either.left("M2M credentials must not be null.");
    }
    if (pingConfiguration.credentials().tokenEndpoint() == null) {
      return Either.left("M2M token endpoint must not be null.");
    }
    if (pingConfiguration.credentials().tokenEndpoint().getScheme() == null
        || pingConfiguration.credentials().tokenEndpoint().getHost() == null) {
      return Either.left(
          String.format(
              "M2M token endpoint %s must be a valid URI.",
              pingConfiguration.credentials().tokenEndpoint()));
    }
    if (pingConfiguration.credentials().clientId() == null
        || pingConfiguration.credentials().clientId().isBlank()) {
      return Either.left("M2M client ID must not be null or empty.");
    }
    if (pingConfiguration.credentials().clientSecret() == null
        || pingConfiguration.credentials().clientSecret().isBlank()) {
      return Either.left("M2M client secret must not be null or empty.");
    }
    final var tokenRequestParametersError =
        pingConfiguration.credentials().tokenRequestParametersValidationError();
    if (tokenRequestParametersError.isPresent()) {
      return Either.left(tokenRequestParametersError.get());
    }
    if (licensePayload.isLeft()) {
      return Either.left(
          "Failed to parse license payload for Console ping task: "
              + licensePayload.getLeft().getMessage());
    }
    return Either.right(null);
  }

  private List<String> getActiveProfiles() {
    return Arrays.stream(applicationContext.getEnvironment().getActiveProfiles())
        .filter(
            profile ->
                profile.equals(Profile.BROKER.getId())
                    || profile.equals(Profile.GATEWAY.getId())
                    || profile.equals(Profile.OPERATE.getId())
                    || profile.equals(Profile.TASKLIST.getId())
                    || profile.equals(Profile.STANDALONE.getId()))
        .toList();
  }

  private ScheduledThreadPoolExecutor createTaskExecutor() {
    final var threadFactory =
        Thread.ofPlatform()
            .name("console-license-ping-", 0)
            .uncaughtExceptionHandler(FatalErrorHandler.uncaughtExceptionHandler(LOGGER))
            .factory();
    final var executor = new ScheduledThreadPoolExecutor(1, threadFactory);
    executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    executor.setRemoveOnCancelPolicy(true);
    return executor;
  }

  private void buildLicensePayload(final String clusterId) {
    final ObjectMapper objectMapper = new ObjectMapper();
    final LicensePayload.License license =
        new LicensePayload.License(
            managementServices.isCamundaLicenseValid(),
            managementServices.getCamundaLicenseType().toString(),
            managementServices.isCommercialCamundaLicense(),
            managementServices.getCamundaLicenseExpiresAt() == null
                ? null
                : DATE_TIME_FORMATTER.format(managementServices.getCamundaLicenseExpiresAt()));
    final List<String> activeProfiles = getActiveProfiles();
    final LicensePayload payload =
        new LicensePayload(
            license,
            clusterId,
            pingConfiguration.clusterName(),
            VersionUtil.getVersion(),
            activeProfiles.isEmpty() ? null : activeProfiles,
            pingConfiguration.properties());
    try {
      licensePayload = Either.right(objectMapper.writeValueAsString(payload));
    } catch (final JsonProcessingException exception) {
      licensePayload = Either.left(exception);
    }
  }

  private CompletableFuture<String> waitForClusterId() {
    final CompletableFuture<String> future = new CompletableFuture<>();
    if (brokerTopologyManager.getClusterConfiguration().clusterId().isPresent()) {
      future.complete(brokerTopologyManager.getClusterConfiguration().clusterId().get());
    } else {
      brokerTopologyManager.addTopologyListener(
          new BrokerTopologyListener() {
            @Override
            public void completedClusterChange() {
              if (brokerTopologyManager.getClusterConfiguration().clusterId().isPresent()) {
                future.complete(brokerTopologyManager.getClusterConfiguration().clusterId().get());
                brokerTopologyManager.removeTopologyListener(this);
              }
            }
          });
    }
    return future;
  }

  @ConfigurationProperties("camunda.console.ping")
  public record ConsolePingConfiguration(
      boolean enabled,
      URI endpoint,
      String clusterName,
      Duration pingPeriod,
      RetryConfiguration retry,
      Map<String, String> properties,
      M2MCredentials credentials) {}

  /** The exact complement of the condition of {@code PingHubRunner}: exactly one of them pings. */
  static final class HubPingNotEnabled extends NoneNestedConditions {

    HubPingNotEnabled() {
      super(ConfigurationPhase.PARSE_CONFIGURATION);
    }

    @ConditionalOnBooleanProperty("camunda.hub.ping.enabled")
    static final class HubPingEnabled {}
  }
}
