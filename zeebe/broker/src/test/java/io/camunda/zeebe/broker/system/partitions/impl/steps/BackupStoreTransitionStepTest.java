/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.azure.AzureBackupStoreException;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.gcs.GcsBackupStoreException;
import io.camunda.zeebe.backup.processing.CheckpointRecordsProcessor;
import io.camunda.zeebe.backup.s3.S3BackupConfig.DefaultsMode;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.DataCfg;
import io.camunda.zeebe.broker.system.configuration.backup.AzureBackupStoreConfig;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg.BackupStoreType;
import io.camunda.zeebe.broker.system.configuration.backup.FilesystemBackupStoreConfig;
import io.camunda.zeebe.broker.system.configuration.backup.GcsBackupStoreConfig;
import io.camunda.zeebe.broker.system.configuration.backup.GcsBackupStoreConfig.GcsBackupStoreAuth;
import io.camunda.zeebe.broker.system.configuration.backup.S3BackupStoreConfig;
import io.camunda.zeebe.broker.system.partitions.TestPartitionTransitionContext;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldCloseService;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldDoNothing;
import io.camunda.zeebe.broker.system.partitions.impl.steps.PartitionTransitionTestArgumentProviders.TransitionsThatShouldInstallService;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.net.ConnectException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ArgumentsSource;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class BackupStoreTransitionStepTest {

  private static final TestConcurrencyControl TEST_CONCURRENCY_CONTROL =
      new TestConcurrencyControl();

  @Mock(answer = Answers.RETURNS_DEEP_STUBS)
  BrokerCfg brokerCfg;

  @Mock DataCfg dataCfg;
  @Mock BackupStore backupStorePreviousRole;

  private final TestPartitionTransitionContext transitionContext =
      new TestPartitionTransitionContext();
  private TenantBackupStore tenantBackupStore;
  private BackupStoreTransitionStep step;

  @BeforeEach
  void setup() {
    transitionContext.setConcurrencyControl(TEST_CONCURRENCY_CONTROL);
    transitionContext.setBrokerCfg(brokerCfg);

    tenantBackupStore =
        new TenantBackupStore(
            BackupReadRateLimiter.unlimited(),
            new SimpleMeterRegistry(),
            "tenant",
            OpenTelemetry.noop());
    step = new BackupStoreTransitionStep(tenantBackupStore);
  }

  @AfterEach
  void tearDown() {
    tenantBackupStore.closeAsync().join();
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldCloseService.class)
  void shouldDetachExistingServiceWithoutClosingSharedStore(
      final Role currentRole, final Role targetRole) {
    // given
    setUpCurrentRole(currentRole);
    transitionContext.setCheckpointProcessor(mock(CheckpointRecordsProcessor.class));

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();

    // then
    assertThat(transitionContext.getBackupStore())
        .describedAs("BackupStore must be detached from the partition context")
        .isNull();
    assertThat(transitionContext.getCheckpointProcessor())
        .describedAs("CheckpointRecordsProcessor must be cleared when detaching BackupStore")
        .isNull();
    verify(backupStorePreviousRole, never()).closeAsync();
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldInstallService.class)
  void shouldInstallAndReuseSharedStoreAcrossRoleTransitions(
      final Role currentRole, final Role targetRole) {
    // given
    setUpCurrentRole(currentRole);
    configureStore(BackupStoreType.S3);

    // when
    transitionTo(targetRole);
    final var firstInstalled = transitionContext.getBackupStore();
    transitionTo(targetRole == Role.LEADER ? Role.FOLLOWER : Role.LEADER);
    final var secondInstalled = transitionContext.getBackupStore();

    // then
    assertThat(firstInstalled).isInstanceOf(PartitionScopedBackupStore.class);
    assertThat(secondInstalled).isInstanceOf(PartitionScopedBackupStore.class);
    assertThat(((PartitionScopedBackupStore) firstInstalled).delegate()).isNotNull();
    assertThat(((PartitionScopedBackupStore) secondInstalled).delegate())
        .describedAs("Tenant BackupStore must be reused across role transitions")
        .isSameAs(((PartitionScopedBackupStore) firstInstalled).delegate());
  }

  @Test
  void shouldDetachWithoutWaitingForInFlightOperations() {
    // given: an installed partition-scoped handle with an in-flight metadata write
    final var sharedStore = mock(BackupStore.class);
    final var inFlightWrite = new CompletableFuture<Void>();
    when(sharedStore.storeBackupMetadata(1, new byte[] {42})).thenReturn(inFlightWrite);
    final var scopedStep = new BackupStoreTransitionStep(new TenantBackupStore(cfg -> sharedStore));
    setUpCurrentRole(null);
    configureStore(BackupStoreType.S3);
    scopedStep.prepareTransition(transitionContext, 1, Role.LEADER).join();
    scopedStep.transitionTo(transitionContext, 1, Role.LEADER).join();
    transitionContext.setCurrentRole(Role.LEADER);
    final var installedHandle = transitionContext.getBackupStore();
    assertThat(((PartitionScopedBackupStore) installedHandle).delegate()).isSameAs(sharedStore);
    final var write = installedHandle.storeBackupMetadata(1, new byte[] {42});

    // when: stepping down from leader to follower while the write is still running
    final var prepared = scopedStep.prepareTransition(transitionContext, 2, Role.FOLLOWER);

    // then: the role transition does not wait, the old handle admits nothing anymore, and the
    // shared store stays open for the in-flight write
    assertThat(prepared.isDone()).isTrue();
    assertThat(transitionContext.getBackupStore()).isNull();
    assertThat(write).isNotDone();
    assertThat(installedHandle.storeBackupMetadata(1, new byte[] {43}))
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class);
    verify(sharedStore, never()).closeAsync();

    // when
    inFlightWrite.complete(null);

    // then
    assertThat(write).isCompleted();
  }

  @Test
  void shouldClearPreviouslyInstalledBackupStoreWhenAcquireFails() {
    // given: a previously installed store on the context, and a failing tenant store
    final var failingStore = mock(BackupStore.class);
    when(failingStore.verifyConnection())
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("verify-failed")));
    when(failingStore.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
    final var customStep =
        new BackupStoreTransitionStep(new TenantBackupStore(cfg -> failingStore));

    setUpCurrentRole(Role.FOLLOWER);
    assertThat(transitionContext.getBackupStore()).isNotNull();
    final var backupCfg = new BackupCfg();
    backupCfg.setStore(BackupStoreType.NONE);
    backupCfg.setRequired(true);
    when(brokerCfg.getData()).thenReturn(dataCfg);
    when(dataCfg.getBackup()).thenReturn(backupCfg);

    // when: transitionTo fails to acquire
    final var future = customStep.transitionTo(transitionContext, 2, Role.LEADER);

    // then: previously installed store reference must be cleared
    assertThat(future)
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableOfType(ExecutionException.class);
    assertThat(transitionContext.getBackupStore()).isNull();
  }

  @Test
  // This test fails if you have AWS configured locally (eg:- ~/.aws/)
  void shouldFailToInstallWhenS3ConfigurationsAreNotAvailable() {
    // given
    setUpCurrentRole(null);
    configureStore(BackupStoreType.S3, new S3BackupStoreConfig());
    final var targetRole = Role.LEADER;

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();
    final var transitionFuture = step.transitionTo(transitionContext, 1, targetRole);

    // then
    assertThat(transitionFuture)
        .describedAs("Expected to fail installation when s3 configuration is not complete.")
        .failsWithin(Duration.ofMillis(500))
        .withThrowableOfType(ExecutionException.class);
  }

  @Test
  void shouldFailConnectionCheckWhenRequiredAndS3NotReachable() {
    // given
    setUpCurrentRole(null);
    configureStore(BackupStoreType.S3);
    final var s3Config = new S3BackupStoreConfig();
    s3Config.setBucketName("non-existent-bucket");
    s3Config.setRegion("us-east-1");
    s3Config.setEndpoint("http://localhost:1");
    s3Config.setAccessKey("key");
    s3Config.setSecretKey("secret");
    s3Config.setDefaultsMode(DefaultsMode.STANDARD);
    configureRequiredStore(BackupStoreType.S3, s3Config);
    final var targetRole = Role.LEADER;

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();
    final var transitionFuture = step.transitionTo(transitionContext, 1, targetRole);

    // then
    assertThat(transitionFuture)
        .describedAs(
            "Expected to fail installation when backup is required and S3 is not reachable.")
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableOfType(ExecutionException.class);
    assertThat(transitionContext.getBackupStore()).isNull();
  }

  @Test
  void shouldFailConnectionCheckWhenRequiredAndFilesystemBasePathNotWritable() {
    // given
    setUpCurrentRole(null);
    final var filesystemConfig =
        new io.camunda.zeebe.broker.system.configuration.backup.FilesystemBackupStoreConfig();
    filesystemConfig.setBasePath("/proc/non-existent-path-that-cannot-be-created");
    configureRequiredStore(filesystemConfig);
    final var targetRole = Role.LEADER;

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();
    final var transitionFuture = step.transitionTo(transitionContext, 1, targetRole);

    // then
    assertThat(transitionFuture)
        .describedAs(
            "Expected to fail installation when backup is required and filesystem path is not writable.")
        .failsWithin(Duration.ofMillis(500))
        .withThrowableOfType(ExecutionException.class);
    assertThat(transitionContext.getBackupStore()).isNull();
  }

  @Test
  void shouldFailConnectionCheckWhenRequiredAndAzureNotReachable() {
    // given
    setUpCurrentRole(null);
    final var azureConfig = new AzureBackupStoreConfig();
    azureConfig.setEndpoint("http://localhost:1");
    azureConfig.setAccountName("devstoreaccount1");
    azureConfig.setAccountKey(
        "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==");
    azureConfig.setBasePath("non-existent-container");
    azureConfig.setRetry(new AzureBackupStoreConfig.Retry(Optional.of(1)));
    configureRequiredStore(BackupStoreType.AZURE, azureConfig);
    final var targetRole = Role.LEADER;

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();
    final var transitionFuture = step.transitionTo(transitionContext, 1, targetRole);

    // then
    assertThat(transitionFuture)
        .describedAs(
            "Expected to fail installation when backup is required and Azure is not reachable.")
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableOfType(ExecutionException.class)
        .satisfies(
            e ->
                assertThat(e)
                    .hasRootCauseInstanceOf(ConnectException.class)
                    .hasStackTraceContaining(
                        AzureBackupStoreException.ConfigurationException.class.getName()));
    assertThat(transitionContext.getBackupStore()).isNull();
  }

  @Test
  void shouldFailConnectionCheckWhenRequiredAndGcsNotReachable() {
    // given
    setUpCurrentRole(null);
    final var gcsConfig = new GcsBackupStoreConfig();
    gcsConfig.setBucketName("non-existent-bucket");
    gcsConfig.setHost("http://localhost:1");
    gcsConfig.setAuth(GcsBackupStoreAuth.NONE);
    gcsConfig.setRetry(new GcsBackupStoreConfig.Retry(Optional.empty(), Optional.of(1)));
    configureRequiredStore(BackupStoreType.GCS, gcsConfig);
    final var targetRole = Role.LEADER;

    // when
    step.prepareTransition(transitionContext, 1, targetRole).join();
    final var transitionFuture = step.transitionTo(transitionContext, 1, targetRole);

    // then
    assertThat(transitionFuture)
        .describedAs(
            "Expected to fail installation when backup is required and GCS is not reachable.")
        .failsWithin(Duration.ofSeconds(5))
        .withThrowableOfType(ExecutionException.class)
        .satisfies(
            e ->
                assertThat(e)
                    .hasRootCauseInstanceOf(ConnectException.class)
                    .hasStackTraceContaining(
                        GcsBackupStoreException.ConfigurationException.class.getName()));

    assertThat(transitionContext.getBackupStore()).isNull();
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldInstallService.class)
  void shouldNotInstallServiceWhenStoreTypeIsNone(final Role currentRole, final Role targetRole) {
    // given
    setUpCurrentRole(currentRole);
    configureStore(BackupStoreType.NONE);

    // when
    transitionTo(targetRole);

    // then
    assertThat(transitionContext.getBackupStore()).isNull();
  }

  @ParameterizedTest
  @ArgumentsSource(TransitionsThatShouldDoNothing.class)
  void shouldNotReInstallService(final Role currentRole, final Role targetRole) {
    // given
    setUpCurrentRole(currentRole);
    final var existingBackupStore = transitionContext.getBackupStore();

    // when
    transitionTo(targetRole);

    // then
    assertThat(transitionContext.getBackupStore())
        .describedAs("Existing backup store must not be removed from the context.")
        .isEqualTo(existingBackupStore);
  }

  private void configureStore(final BackupStoreType type) {
    final S3BackupStoreConfig s3Config = new S3BackupStoreConfig();
    s3Config.setBucketName("bucket");
    s3Config.setRegion("region");
    s3Config.setRegion("endpoint");
    s3Config.setAccessKey("user");
    s3Config.setSecretKey("password");
    s3Config.setDefaultsMode(DefaultsMode.STANDARD);
    configureStore(type, s3Config);
  }

  private void configureStore(final BackupStoreType type, final S3BackupStoreConfig s3Config) {
    final var backupCfg = new BackupCfg();
    backupCfg.setStore(type);
    backupCfg.setS3(s3Config);
    when(brokerCfg.getData()).thenReturn(dataCfg);
    when(dataCfg.getBackup()).thenReturn(backupCfg);
  }

  private void configureRequiredStore(
      final BackupStoreType type, final S3BackupStoreConfig s3Config) {
    final var backupCfg = new BackupCfg();
    backupCfg.setStore(type);
    backupCfg.setRequired(true);
    backupCfg.setS3(s3Config);
    when(brokerCfg.getData()).thenReturn(dataCfg);
    when(dataCfg.getBackup()).thenReturn(backupCfg);
  }

  private void configureRequiredStore(
      final BackupStoreType type, final AzureBackupStoreConfig azureConfig) {
    final var backupCfg = new BackupCfg();
    backupCfg.setStore(type);
    backupCfg.setRequired(true);
    backupCfg.setAzure(azureConfig);
    when(brokerCfg.getData()).thenReturn(dataCfg);
    when(dataCfg.getBackup()).thenReturn(backupCfg);
  }

  private void configureRequiredStore(
      final BackupStoreType type, final GcsBackupStoreConfig gcsConfig) {
    final var backupCfg = new BackupCfg();
    backupCfg.setStore(type);
    backupCfg.setRequired(true);
    backupCfg.setGcs(gcsConfig);
    when(brokerCfg.getData()).thenReturn(dataCfg);
    when(dataCfg.getBackup()).thenReturn(backupCfg);
  }

  private void configureRequiredStore(final FilesystemBackupStoreConfig filesystemConfig) {
    final var backupCfg = new BackupCfg();
    backupCfg.setStore(BackupStoreType.FILESYSTEM);
    backupCfg.setRequired(true);
    backupCfg.setFilesystem(filesystemConfig);
    when(brokerCfg.getData()).thenReturn(dataCfg);
    when(dataCfg.getBackup()).thenReturn(backupCfg);
  }

  private void transitionTo(final Role role) {
    step.prepareTransition(transitionContext, 1, role).join();
    step.transitionTo(transitionContext, 1, role).join();
    transitionContext.setCurrentRole(role);
  }

  private void setUpCurrentRole(final Role currentRole) {
    transitionContext.setCurrentRole(currentRole);
    if (currentRole != null && currentRole != Role.INACTIVE) {
      transitionContext.setBackupStore(backupStorePreviousRole);
      lenient()
          .when(backupStorePreviousRole.closeAsync())
          .thenReturn(CompletableFuture.completedFuture(null));
    }
  }
}
