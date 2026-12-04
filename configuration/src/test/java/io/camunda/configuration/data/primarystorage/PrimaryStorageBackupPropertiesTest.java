/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.data.primarystorage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.beans.BrokerBasedProperties;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.zeebe.backup.schedule.Schedule.CronSchedule;
import io.camunda.zeebe.backup.schedule.Schedule.IntervalSchedule;
import io.camunda.zeebe.backup.schedule.Schedule.NoneSchedule;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.util.unit.DataSize;

@SpringJUnitConfig({
  UnifiedConfiguration.class,
  BrokerBasedPropertiesOverride.class,
  UnifiedConfigurationHelper.class
})
@ActiveProfiles("broker")
public class PrimaryStorageBackupPropertiesTest {

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.secondary-storage.type=rdbms",
        "camunda.data.primary-storage.backup.schedule=0 0 * * * ?",
        "camunda.data.primary-storage.backup.retention.clean-up-schedule=0 30 * * * ?",
      })
  class CronExpressionScheduleConfiguration {
    final BackupCfg backupSchedulerCfg;

    CronExpressionScheduleConfiguration(
        @Autowired final BrokerBasedProperties brokerBasedProperties) {
      backupSchedulerCfg = brokerBasedProperties.getData().getBackup();
    }

    @Test
    void shouldSetCronExpression() {
      assertThat(backupSchedulerCfg.getSchedule()).isInstanceOf(CronSchedule.class);

      assertThat(backupSchedulerCfg.getRetention().getCleanupSchedule())
          .isInstanceOf(CronSchedule.class);
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.secondary-storage.type=rdbms",
        "camunda.data.primary-storage.backup.schedule=PT5H",
        "camunda.data.primary-storage.backup.checkpoint-interval=PT2M",
        "camunda.data.primary-storage.backup.retention.clean-up-schedule=PT12H",
        "camunda.data.primary-storage.backup.retention.window=P7D"
      })
  class ISO8601ScheduleConfiguration {
    final BackupCfg backupSchedulerCfg;

    ISO8601ScheduleConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupSchedulerCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldSetIsoDurations() {
      assertThat(backupSchedulerCfg.getSchedule()).isInstanceOf(IntervalSchedule.class);
      assertThat(backupSchedulerCfg.getCheckpointInterval()).isEqualTo(Duration.ofMinutes(2));
      assertThat(backupSchedulerCfg.getRetention().getCleanupSchedule())
          .isInstanceOf(IntervalSchedule.class);
      assertThat(backupSchedulerCfg.getRetention().getWindow()).isEqualTo(Duration.ofDays(7));
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.secondary-storage.type=none",
        "camunda.data.primary-storage.backup.schedule=PT5H",
        "camunda.data.primary-storage.backup.checkpoint-interval=PT2M",
        "camunda.data.primary-storage.backup.retention.clean-up-schedule=PT12H",
        "camunda.data.primary-storage.backup.retention.window=P7D",
        "camunda.data.primary-storage.backup.continuous=true",
        "camunda.data.primary-storage.backup.required=true",
        "camunda.data.primary-storage.backup.offset=100"
      })
  class CompleteSchedulerConfiguration {
    final BackupCfg backupSchedulerCfg;

    CompleteSchedulerConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupSchedulerCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldParseConfig() {
      assertThat(backupSchedulerCfg.getSchedule()).isInstanceOf(IntervalSchedule.class);
      assertThat(backupSchedulerCfg.getCheckpointInterval()).isEqualTo(Duration.ofMinutes(2));
      assertThat(backupSchedulerCfg.getRetention().getCleanupSchedule())
          .isInstanceOf(IntervalSchedule.class);
      assertThat(backupSchedulerCfg.getRetention().getWindow()).isEqualTo(Duration.ofDays(7));
      assertThat(backupSchedulerCfg.isContinuous()).isTrue();
      assertThat(backupSchedulerCfg.isRequired()).isTrue();
      assertThat(backupSchedulerCfg.getOffset()).isEqualTo(100);
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.secondary-storage.type=rdbms",
        "camunda.data.primary-storage.backup.schedule=P5H",
        "camunda.data.primary-storage.backup.retention.cleanup-schedule=* * * t *",
      })
  class InvalidSchedulerConfiguration {
    final BackupCfg backupSchedulerCfg;

    InvalidSchedulerConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupSchedulerCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldThrowIllegalArgumentException() {
      assertThatThrownBy(backupSchedulerCfg::getSchedule)
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> backupSchedulerCfg.getRetention().getCleanupSchedule())
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.secondary-storage.type=rdbms",
        "camunda.data.primary-storage.backup.retention.clean-up-schedule=none",
      })
  class NoneRetentionSchedulerConfiguration {
    final BackupCfg backupSchedulerCfg;

    NoneRetentionSchedulerConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupSchedulerCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldParseConfig() {
      assertThat(backupSchedulerCfg.getRetention().getCleanupSchedule())
          .isInstanceOf(NoneSchedule.class);
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.primary-storage.backup.read-timeout=90s",
        "camunda.data.primary-storage.backup.write-timeout=120s"
      })
  class RequestTimeoutConfiguration {
    final BackupCfg backupCfg;

    RequestTimeoutConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldSetReadAndWriteTimeoutSeparately() {
      assertThat(backupCfg.getReadTimeout()).isEqualTo(Duration.ofSeconds(90));
      assertThat(backupCfg.getWriteTimeout()).isEqualTo(Duration.ofSeconds(120));
    }
  }

  @Nested
  class DefaultRequestTimeoutConfiguration {
    final BackupCfg backupCfg;

    DefaultRequestTimeoutConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldLeaveTimeoutsUnsetSoThatStoreDefaultsApply() {
      assertThat(backupCfg.getReadTimeout()).isNull();
      assertThat(backupCfg.getWriteTimeout()).isNull();
    }
  }

  @Nested
  @TestPropertySource(properties = "camunda.data.primary-storage.backup.max-read-rate=100MB")
  class MaxReadRateConfiguration {
    final BackupCfg backupCfg;

    MaxReadRateConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldSetMaxReadRate() {
      assertThat(backupCfg.getMaxReadRate()).isEqualTo(DataSize.ofMegabytes(100));
    }
  }

  @Nested
  class DefaultMaxReadRateConfiguration {
    final BackupCfg backupCfg;

    DefaultMaxReadRateConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldLeaveMaxReadRateUnsetSoThatReadsAreNotLimited() {
      assertThat(backupCfg.getMaxReadRate()).isNull();
    }
  }

  @Nested
  class MaxReadRateStartupValidation {

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1MB", "6553B"})
    void shouldFailToStartWithMaxReadRateBelowTheMinimum(final String maxReadRate) {
      // given
      final Map<String, Object> properties =
          Map.of(
              "camunda.data.secondary-storage.type",
              "rdbms",
              "camunda.data.primary-storage.backup.max-read-rate",
              maxReadRate);

      final var app =
          new SpringApplication(
              UnifiedConfiguration.class,
              BrokerBasedPropertiesOverride.class,
              UnifiedConfigurationHelper.class);
      app.setAdditionalProfiles("broker");
      app.setDefaultProperties(properties);

      // when/then - application startup should fail
      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("BackupStore maxReadRate must be at least 6554 bytes per second");
    }
  }

  @Nested
  class RequestTimeoutStartupValidation {

    @Test
    void shouldFailToStartWithNegativeReadTimeout() {
      // given
      final Map<String, Object> properties =
          Map.of(
              "camunda.data.secondary-storage.type",
              "rdbms",
              "camunda.data.primary-storage.backup.read-timeout",
              "-10s");

      final var app =
          new SpringApplication(
              UnifiedConfiguration.class,
              BrokerBasedPropertiesOverride.class,
              UnifiedConfigurationHelper.class);
      app.setAdditionalProfiles("broker");
      app.setDefaultProperties(properties);

      // when/then - application startup should fail
      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("BackupStore readTimeout must be positive");
    }

    @Test
    void shouldFailToStartWithNegativeWriteTimeout() {
      // given
      final Map<String, Object> properties =
          Map.of(
              "camunda.data.secondary-storage.type",
              "rdbms",
              "camunda.data.primary-storage.backup.write-timeout",
              "-10s");

      final var app =
          new SpringApplication(
              UnifiedConfiguration.class,
              BrokerBasedPropertiesOverride.class,
              UnifiedConfigurationHelper.class);
      app.setAdditionalProfiles("broker");
      app.setDefaultProperties(properties);

      // when/then - application startup should fail
      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("BackupStore writeTimeout must be positive");
    }

    @Test
    void shouldFailToStartWithZeroReadTimeout() {
      // given
      final Map<String, Object> properties =
          Map.of(
              "camunda.data.secondary-storage.type",
              "rdbms",
              "camunda.data.primary-storage.backup.read-timeout",
              "0s");

      final var app =
          new SpringApplication(
              UnifiedConfiguration.class,
              BrokerBasedPropertiesOverride.class,
              UnifiedConfigurationHelper.class);
      app.setAdditionalProfiles("broker");
      app.setDefaultProperties(properties);

      // when/then - application startup should fail
      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("BackupStore readTimeout must be positive");
    }

    @Test
    void shouldFailToStartWithZeroWriteTimeout() {
      // given
      final Map<String, Object> properties =
          Map.of(
              "camunda.data.secondary-storage.type",
              "rdbms",
              "camunda.data.primary-storage.backup.write-timeout",
              "0s");

      final var app =
          new SpringApplication(
              UnifiedConfiguration.class,
              BrokerBasedPropertiesOverride.class,
              UnifiedConfigurationHelper.class);
      app.setAdditionalProfiles("broker");
      app.setDefaultProperties(properties);

      // when/then - application startup should fail
      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("BackupStore writeTimeout must be positive");
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.secondary-storage.type=rdbms",
        "camunda.data.primary-storage.backup.continuous=true",
        "zeebe.broker.experimental.continuousBackups=true"
      })
  class ContinuousPropertyCompatibility {
    final BackupCfg backupSchedulerCfg;

    ContinuousPropertyCompatibility(@Autowired final BrokerBasedProperties brokerCfg) {
      backupSchedulerCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldParseConfig() {
      assertThat(backupSchedulerCfg.isContinuous()).isTrue();
    }
  }

  @Nested
  class ContinuousBackupsStartupCompatibility {

    private static SpringApplication brokerApp(final Map<String, Object> properties) {
      final var app =
          new SpringApplication(
              UnifiedConfiguration.class,
              BrokerBasedPropertiesOverride.class,
              UnifiedConfigurationHelper.class);
      app.setAdditionalProfiles("broker");
      app.setDefaultProperties(properties);
      return app;
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldStartWithDocumentStoreAndContinuousBackups(final String secondaryStorageType) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType));

      assertThatCode(app::run).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldStartWithDocumentStoreAndLogUploadIntervalAndRetention(
        final String secondaryStorageType) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.primary-storage.backup.log-upload-interval",
                  "PT1M",
                  "camunda.data.primary-storage.backup.retention.window",
                  "P7D",
                  "camunda.data.primary-storage.backup.retention.cleanup-schedule",
                  "PT1H",
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType));

      assertThatCode(app::run).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldFailToStartWithDocumentStoreAndSchedule(final String secondaryStorageType) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.primary-storage.backup.schedule",
                  "PT1H",
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType));

      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.schedule")
          .hasMessageContaining(secondaryStorageType);
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldFailToStartWithDocumentStoreAndScheduleWithoutContinuous(
        final String secondaryStorageType) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.schedule",
                  "PT1H",
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType));

      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.schedule")
          .hasMessageContaining(secondaryStorageType);
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldFailToStartWithDocumentStoreAndCheckpointInterval(
        final String secondaryStorageType) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.primary-storage.backup.checkpoint-interval",
                  "PT2M",
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType));

      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.checkpoint-interval")
          .hasMessageContaining(secondaryStorageType);
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldStartOnNoneScheduleAndZeroCheckpointInterval(final String secondaryStorageType) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.schedule",
                  "none",
                  "camunda.data.primary-storage.backup.checkpoint-interval",
                  "PT0S",
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType));

      assertThatCode(app::run).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldStartWithDocumentStoreAndRequiredContinuousBackupsWithoutSchedule(
        final String secondaryStorageType) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.primary-storage.backup.required",
                  "true",
                  "camunda.data.primary-storage.backup.store",
                  "FILESYSTEM",
                  "camunda.data.primary-storage.backup.filesystem.base-path",
                  "/tmp/backups",
                  "camunda.data.primary-storage.backup.retention.cleanup-schedule",
                  "PT1H",
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType));

      assertThatCode(app::run).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"rdbms", "none"})
    void shouldFailToStartWithRequiredContinuousBackupsWithoutSchedule(
        final String secondaryStorageType) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.primary-storage.backup.required",
                  "true",
                  "camunda.data.primary-storage.backup.store",
                  "FILESYSTEM",
                  "camunda.data.primary-storage.backup.filesystem.base-path",
                  "/tmp/backups",
                  "camunda.data.primary-storage.backup.retention.cleanup-schedule",
                  "PT1H",
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType));

      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Backup schedule is mandatory")
          .hasMessageContaining("camunda.data.primary-storage.backup.schedule");
    }

    @ParameterizedTest
    @ValueSource(strings = {"rdbms", "none"})
    void shouldStartWithRequiredContinuousBackupsAndSchedule(final String secondaryStorageType) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.primary-storage.backup.required",
                  "true",
                  "camunda.data.primary-storage.backup.store",
                  "FILESYSTEM",
                  "camunda.data.primary-storage.backup.filesystem.base-path",
                  "/tmp/backups",
                  "camunda.data.primary-storage.backup.schedule",
                  "PT1H",
                  "camunda.data.primary-storage.backup.retention.cleanup-schedule",
                  "PT1H",
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType));

      assertThatCode(app::run).doesNotThrowAnyException();
    }

    @Test
    void shouldStartOnRdbms() {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.primary-storage.backup.schedule",
                  "PT1H",
                  "camunda.data.primary-storage.backup.log-upload-interval",
                  "PT1M",
                  "camunda.data.secondary-storage.type",
                  "rdbms"));

      assertThatCode(app::run).doesNotThrowAnyException();
    }

    @Test
    void shouldStartOnNoDb() {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.primary-storage.backup.schedule",
                  "PT1H",
                  "camunda.data.primary-storage.backup.log-upload-interval",
                  "PT1M",
                  "camunda.data.secondary-storage.type",
                  "none"));

      assertThatCode(app::run).doesNotThrowAnyException();
    }

    @Test
    void shouldFailToStartWhenLogUploadIntervalSetWithoutContinuous() {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.log-upload-interval",
                  "PT1M",
                  "camunda.data.secondary-storage.type",
                  "rdbms"));

      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.log-upload-interval")
          .hasMessageContaining("camunda.data.primary-storage.backup.continuous");
    }

    @Test
    void shouldFailToStartWhenLegacyLogUploadIntervalSetWithoutContinuous() {
      final var app =
          brokerApp(
              Map.of(
                  "zeebe.broker.data.backup.logUploadInterval",
                  "PT1M",
                  "camunda.data.secondary-storage.type",
                  "rdbms"));

      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.log-upload-interval")
          .hasMessageContaining("camunda.data.primary-storage.backup.continuous");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0s", "-10s"})
    void shouldFailToStartWithNonPositiveLogUploadInterval(final String interval) {
      final var app =
          brokerApp(
              Map.of(
                  "camunda.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.data.primary-storage.backup.log-upload-interval",
                  interval,
                  "camunda.data.secondary-storage.type",
                  "rdbms"));

      assertThatThrownBy(app::run)
          .hasRootCauseInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.log-upload-interval")
          .hasMessageContaining("must be positive");
    }
  }

  @Nested
  class DefaultLogUploadIntervalConfiguration {
    final BackupCfg backupCfg;

    DefaultLogUploadIntervalConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldLeaveLogUploadIntervalUnsetByDefault() {
      assertThat(backupCfg.getLogUploadInterval()).isNull();
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.secondary-storage.type=elasticsearch",
        "camunda.data.primary-storage.backup.continuous=true",
        "camunda.data.primary-storage.backup.log-upload-interval=PT30S"
      })
  class UnifiedLogUploadIntervalConfiguration {
    final BackupCfg backupCfg;

    UnifiedLogUploadIntervalConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldBindLogUploadInterval() {
      assertThat(backupCfg.getLogUploadInterval()).isEqualTo(Duration.ofSeconds(30));
    }
  }

  @Nested
  @TestPropertySource(
      properties = {
        "camunda.data.secondary-storage.type=elasticsearch",
        "camunda.data.primary-storage.backup.continuous=true",
        "zeebe.broker.data.backup.logUploadInterval=PT45S"
      })
  class LegacyLogUploadIntervalConfiguration {
    final BackupCfg backupCfg;

    LegacyLogUploadIntervalConfiguration(@Autowired final BrokerBasedProperties brokerCfg) {
      backupCfg = brokerCfg.getData().getBackup();
    }

    @Test
    void shouldBindLegacyLogUploadIntervalAlias() {
      assertThat(backupCfg.getLogUploadInterval()).isEqualTo(Duration.ofSeconds(45));
    }
  }

  @Nested
  class PerTenantDocumentStoreValidation {

    private Camunda resolveTenantA(final Map<String, Object> properties) {
      final var environment = new MockEnvironment();
      environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
      UnifiedConfigurationHelper.setCustomEnvironment(environment);
      try {
        return resolveTenantA(environment);
      } finally {
        UnifiedConfigurationHelper.setCustomEnvironment(null);
      }
    }

    /**
     * Converts tenant A while the environment is still installed, so that legacy fallbacks resolve
     * against the root keys of the global environment as they do at broker startup.
     */
    private BrokerBasedProperties convertTenantAWithLegacyFallback(
        final Map<String, Object> properties) {
      final var environment = new MockEnvironment();
      environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
      UnifiedConfigurationHelper.setCustomEnvironment(environment);
      try {
        return BrokerBasedPropertiesOverride.convert(resolveTenantA(environment));
      } finally {
        UnifiedConfigurationHelper.setCustomEnvironment(null);
      }
    }

    private static Camunda resolveTenantA(final MockEnvironment environment) {
      final var root = new Camunda();
      Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(root));
      return PhysicalTenantResolver.of(environment, root).forPhysicalTenant("tenanta");
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldAllowContinuousLogUploadAndRetentionOnPerTenantDocumentStore(
        final String secondaryStorageType) {
      final var tenant =
          resolveTenantA(
              Map.of(
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType,
                  "camunda.physical-tenants.tenanta.data.secondary-storage."
                      + secondaryStorageType
                      + ".index-prefix",
                  "tenanta",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.log-upload-interval",
                  "PT1M",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.retention.window",
                  "P7D",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.retention.cleanup-schedule",
                  "PT1H"));

      assertThatCode(() -> BrokerBasedPropertiesOverride.convert(tenant))
          .doesNotThrowAnyException();
      final var converted = BrokerBasedPropertiesOverride.convert(tenant);
      assertThat(converted.getData().getBackup().isContinuous()).isTrue();
      assertThat(converted.getData().getBackup().getLogUploadInterval())
          .isEqualTo(Duration.ofMinutes(1));
      assertThat(converted.getData().getBackup().getRetention().getWindow())
          .isEqualTo(Duration.ofDays(7));
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldRejectScheduleOnPerTenantDocumentStore(final String secondaryStorageType) {
      final var tenant =
          resolveTenantA(
              Map.of(
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType,
                  "camunda.physical-tenants.tenanta.data.secondary-storage."
                      + secondaryStorageType
                      + ".index-prefix",
                  "tenanta",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.schedule",
                  "PT1H"));

      assertThatThrownBy(() -> BrokerBasedPropertiesOverride.convert(tenant))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.schedule")
          .hasMessageContaining(secondaryStorageType);
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldRejectCheckpointIntervalOnPerTenantDocumentStore(final String secondaryStorageType) {
      final var tenant =
          resolveTenantA(
              Map.of(
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType,
                  "camunda.physical-tenants.tenanta.data.secondary-storage."
                      + secondaryStorageType
                      + ".index-prefix",
                  "tenanta",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.checkpoint-interval",
                  "PT2M"));

      assertThatThrownBy(() -> BrokerBasedPropertiesOverride.convert(tenant))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.checkpoint-interval")
          .hasMessageContaining(secondaryStorageType);
    }

    @Test
    void shouldRejectPerTenantLogUploadIntervalWithoutContinuous() {
      final var tenant =
          resolveTenantA(
              Map.of(
                  "camunda.data.secondary-storage.type",
                  "elasticsearch",
                  "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                  "tenanta",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.log-upload-interval",
                  "PT1M"));

      assertThatThrownBy(() -> BrokerBasedPropertiesOverride.convert(tenant))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.log-upload-interval")
          .hasMessageContaining("camunda.data.primary-storage.backup.continuous");
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldAllowRequiredContinuousBackupsWithoutScheduleOnPerTenantDocumentStore(
        final String secondaryStorageType) {
      final var tenant =
          resolveTenantA(
              Map.of(
                  "camunda.data.secondary-storage.type",
                  secondaryStorageType,
                  "camunda.physical-tenants.tenanta.data.secondary-storage."
                      + secondaryStorageType
                      + ".index-prefix",
                  "tenanta",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.required",
                  "true",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.retention.cleanup-schedule",
                  "PT1H"));

      final var converted = BrokerBasedPropertiesOverride.convert(tenant);

      assertThat(converted.getData().getBackup().isContinuous()).isTrue();
      assertThat(converted.getData().getBackup().isRequired()).isTrue();
      assertThat(converted.getData().getBackup().getSchedule()).isInstanceOf(NoneSchedule.class);
    }

    @Test
    void shouldRequireScheduleForPerTenantRequiredContinuousBackupsWithoutDocumentStore() {
      final var tenant =
          resolveTenantA(
              Map.of(
                  "camunda.data.secondary-storage.type",
                  "none",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.required",
                  "true",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.retention.cleanup-schedule",
                  "PT1H"));

      assertThatThrownBy(() -> BrokerBasedPropertiesOverride.convert(tenant))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Backup schedule is mandatory")
          .hasMessageContaining("camunda.data.primary-storage.backup.schedule");
    }

    @Test
    void shouldPreferPerTenantLogUploadIntervalOverRootLegacyProperty() {
      final var converted =
          convertTenantAWithLegacyFallback(
              Map.of(
                  "camunda.data.secondary-storage.type",
                  "elasticsearch",
                  "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                  "tenanta",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "zeebe.broker.data.backup.logUploadInterval",
                  "PT1M",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.continuous",
                  "true",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.log-upload-interval",
                  "PT30S"));

      assertThat(converted.getData().getBackup().getLogUploadInterval())
          .isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void shouldFallBackToRootLegacyLogUploadIntervalWithoutPerTenantOverride() {
      final var converted =
          convertTenantAWithLegacyFallback(
              Map.of(
                  "camunda.data.secondary-storage.type",
                  "elasticsearch",
                  "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                  "tenanta",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "zeebe.broker.data.backup.logUploadInterval",
                  "PT1M",
                  "camunda.physical-tenants.tenanta.data.primary-storage.backup.continuous",
                  "true"));

      assertThat(converted.getData().getBackup().getLogUploadInterval())
          .isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void shouldRejectNonPositivePerTenantLogUploadIntervalDespiteRootLegacyProperty() {
      assertThatThrownBy(
              () ->
                  convertTenantAWithLegacyFallback(
                      Map.of(
                          "camunda.data.secondary-storage.type",
                          "elasticsearch",
                          "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                          "tenanta",
                          "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                          "tenanta-admin",
                          "zeebe.broker.data.backup.logUploadInterval",
                          "PT1M",
                          "camunda.physical-tenants.tenanta.data.primary-storage.backup.continuous",
                          "true",
                          "camunda.physical-tenants.tenanta.data.primary-storage.backup.log-upload-interval",
                          "PT0S")))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("camunda.data.primary-storage.backup.log-upload-interval")
          .hasMessageContaining("must be positive");
    }
  }

  @Nested
  class BackupIdGenerationRules {

    @ParameterizedTest
    @EnumSource(
        value = SecondaryStorageType.class,
        names = {"elasticsearch", "opensearch"})
    void shouldKeepCallerChosenBackupIdsOnDocumentStoresEvenWhenContinuous(
        final SecondaryStorageType secondaryStorageType) {
      final var backup = new PrimaryStorageBackup();
      backup.setContinuous(true);
      backup.setLogUploadInterval(Duration.ofMinutes(1));

      assertThat(backup.generatesBackupIds(secondaryStorageType)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(
        value = SecondaryStorageType.class,
        names = {"rdbms", "none"})
    void shouldGenerateBackupIdsOnNonDocumentStoresWhenContinuousOrScheduled(
        final SecondaryStorageType secondaryStorageType) {
      final var manual = new PrimaryStorageBackup();
      assertThat(manual.generatesBackupIds(secondaryStorageType)).isFalse();

      final var continuous = new PrimaryStorageBackup();
      continuous.setContinuous(true);
      assertThat(continuous.generatesBackupIds(secondaryStorageType)).isTrue();

      final var scheduled = new PrimaryStorageBackup();
      scheduled.setSchedule("PT1H");
      assertThat(scheduled.generatesBackupIds(secondaryStorageType)).isTrue();

      final var checkpointed = new PrimaryStorageBackup();
      checkpointed.setCheckpointInterval(Duration.ofMinutes(5));
      assertThat(checkpointed.generatesBackupIds(secondaryStorageType)).isTrue();
    }
  }

  @Nested
  class BackupLocationIsolation {

    @Test
    void shouldRejectPhysicalTenantsResolvingToOneBackupLocation() {
      // given a tenant that inherits the root backup store because it does not override it
      final var environment = new MockEnvironment();
      environment
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "test",
                  Map.of(
                      "camunda.data.primary-storage.backup.store", "FILESYSTEM",
                      "camunda.data.primary-storage.backup.filesystem.base-path", "/backups",
                      "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                          "tenanta",
                      "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                          "tenanta-admin")));
      UnifiedConfigurationHelper.setCustomEnvironment(environment);

      final var camunda = new Camunda();
      Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(camunda));

      // when / then
      try {
        assertThatThrownBy(() -> PhysicalTenantResolver.of(environment, camunda))
            .isInstanceOf(UnifiedConfigurationException.class)
            .hasMessageContaining("must not share a primary-storage backup location")
            .hasMessageContaining("tenanta");
      } finally {
        UnifiedConfigurationHelper.setCustomEnvironment(null);
      }
    }
  }
}
