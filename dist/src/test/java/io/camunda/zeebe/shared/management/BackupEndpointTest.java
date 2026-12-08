/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.shared.management;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.management.backups.BackupInfo;
import io.camunda.management.backups.BackupTenantInfo;
import io.camunda.management.backups.BackupType;
import io.camunda.management.backups.CheckpointState;
import io.camunda.management.backups.Error;
import io.camunda.management.backups.PartitionBackupInfo;
import io.camunda.management.backups.PartitionBackupRange;
import io.camunda.management.backups.PartitionBackupState;
import io.camunda.management.backups.PartitionCheckpointState;
import io.camunda.management.backups.StateCode;
import io.camunda.management.backups.TakeBackupRuntimeResponse;
import io.camunda.zeebe.backup.client.api.BackupAlreadyExistException;
import io.camunda.zeebe.backup.client.api.BackupApi;
import io.camunda.zeebe.backup.client.api.BackupRequestHandler;
import io.camunda.zeebe.backup.client.api.BackupStatus;
import io.camunda.zeebe.backup.client.api.PartitionBackupStatus;
import io.camunda.zeebe.backup.client.api.State;
import io.camunda.zeebe.backup.common.CheckpointIdGenerator;
import io.camunda.zeebe.backup.schedule.Schedule;
import io.camunda.zeebe.backup.schedule.Schedule.IntervalSchedule;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerErrorException;
import io.camunda.zeebe.broker.client.api.PartitionInRecoveryException;
import io.camunda.zeebe.broker.client.api.dto.BrokerError;
import io.camunda.zeebe.broker.system.configuration.backup.BackupCfg;
import io.camunda.zeebe.gateway.admin.IncompleteTopologyException;
import io.camunda.zeebe.protocol.impl.encoding.BackupRangesResponse;
import io.camunda.zeebe.protocol.impl.encoding.BackupRangesResponse.CheckpointInfo;
import io.camunda.zeebe.protocol.impl.encoding.CheckpointStateResponse;
import io.camunda.zeebe.protocol.management.BackupStatusCode;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.shared.management.BackupEndpoint.PhysicalTenantBackup;
import io.netty.channel.ConnectTimeoutException;
import java.net.ConnectException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.ArgumentsProvider;
import org.junit.jupiter.params.provider.ArgumentsSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;

@Execution(ExecutionMode.CONCURRENT)
final class BackupEndpointTest {

  static class Failures implements ArgumentsProvider {
    @Override
    public Stream<? extends Arguments> provideArguments(final ExtensionContext extensionContext) {
      return Stream.of(
          Arguments.of(new ConnectException("failure"), 502),
          Arguments.of(new ConnectTimeoutException("failure"), 504),
          Arguments.of(new TimeoutException("failure"), 504),
          Arguments.of(new IncompleteTopologyException("failure"), 502),
          Arguments.of(
              new BrokerErrorException(
                  new BrokerError(ErrorCode.PARTITION_LEADER_MISMATCH, "failure")),
              502),
          Arguments.of(
              new BrokerErrorException(new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "failure")),
              503),
          Arguments.of(
              new BrokerErrorException(new BrokerError(ErrorCode.PARTITION_UNAVAILABLE, "failure")),
              500),
          Arguments.of(
              new BrokerErrorException(new BrokerError(ErrorCode.INTERNAL_ERROR, "failure")), 500),
          Arguments.of(
              new BrokerErrorException(new BrokerError(ErrorCode.UNSUPPORTED_MESSAGE, "failure")),
              400),
          Arguments.of(new RuntimeException("failure"), 500));
    }
  }

  @Nested
  final class TakeTest {
    @Test
    void shouldReturnErrorOnException() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      final var failure = new RuntimeException("failure");
      doThrow(failure).when(api).takeBackup(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      // when
      final WebEndpointResponse<?> response = endpoint.take(1);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .isEqualTo(new Error().message("failure"));
    }

    @Test
    void shouldReturn409WhenBackupAlreadyExists() {

      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      final var failure = new BackupAlreadyExistException(2, 1);
      doReturn(CompletableFuture.failedFuture(failure))
          .when(api)
          .takeBackup(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      // when
      final WebEndpointResponse<?> response = endpoint.take(1);

      // then
      assertThat(response.getStatus()).isEqualTo(409);
      assertThat(response.getBody()).isInstanceOf(Error.class);
    }

    @ParameterizedTest
    @ArgumentsSource(Failures.class)
    void shouldReturnCorrectErrorCode(final Throwable error, final int expectedCode) {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      doReturn(CompletableFuture.failedFuture(error))
          .when(api)
          .takeBackup(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      // when
      final var response = endpoint.take(1);

      // then
      assertThat(response.getStatus()).isEqualTo(expectedCode);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .asString()
          .contains("failure");
    }

    @Test
    void shouldReturn503WhenPartitionIsInRecovery() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      doReturn(CompletableFuture.failedFuture(new PartitionInRecoveryException(2)))
          .when(api)
          .takeBackup(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      // when
      final var response = endpoint.take(1);

      // then
      assertThat(response.getStatus()).isEqualTo(503);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .isEqualTo("Partition 2 is currently in recovery mode.");
    }

    @Test
    void shouldReturn400WhenContinuousBackupsAreEnabled() {

      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(true);
      final var endpoint = new BackupEndpoint(api, config);

      // when
      final WebEndpointResponse<?> response = endpoint.take(1);

      // then
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(response.getBody())
          .isInstanceOf(Error.class)
          .extracting("message")
          .isEqualTo(
              "Cannot take backup with predetermined backupId when continuous backups and/or"
                  + " backup or checkpoint scheduler is enabled."
                  + " Use POST actuator/backupRuntime without specifying a backupId.");
    }

    @Test
    void shouldReturn400WhenContinuousBackupsAreDisabledBackupsEnabled() {

      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(new IntervalSchedule(Duration.ofSeconds(1)));
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);

      // when
      final WebEndpointResponse<?> response = endpoint.take(1);

      // then
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(response.getBody())
          .isInstanceOf(Error.class)
          .extracting("message")
          .isEqualTo(
              "Cannot take backup with predetermined backupId when continuous backups and/or"
                  + " backup or checkpoint scheduler is enabled."
                  + " Use POST actuator/backupRuntime without specifying a backupId.");
    }

    @Test
    void shouldReturn400WhenContinuousBackupsAreDisabledCheckpointsEnabled() {

      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(Duration.ofSeconds(1));
      final var endpoint = new BackupEndpoint(api, config);

      // when
      final WebEndpointResponse<?> response = endpoint.take(1);

      // then
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(response.getBody())
          .isInstanceOf(Error.class)
          .extracting("message")
          .isEqualTo(
              "Cannot take backup with predetermined backupId when continuous backups and/or"
                  + " backup or checkpoint scheduler is enabled."
                  + " Use POST actuator/backupRuntime without specifying a backupId.");
    }

    @Test
    void shouldReturn400WhenAllEnabled() {

      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(true);
      when(config.getSchedule()).thenReturn(new IntervalSchedule(Duration.ofSeconds(1)));
      when(config.getCheckpointInterval()).thenReturn(Duration.ofSeconds(1));
      final var endpoint = new BackupEndpoint(api, config);

      // when
      final WebEndpointResponse<?> response = endpoint.take(1);

      // then
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(response.getBody())
          .isInstanceOf(Error.class)
          .extracting("message")
          .isEqualTo(
              "Cannot take backup with predetermined backupId when continuous backups and/or"
                  + " backup or checkpoint scheduler is enabled."
                  + " Use POST actuator/backupRuntime without specifying a backupId.");
    }

    @Test
    void backupIdShouldBeCloseToNowWhenContinuousBackupsEnabled() throws InterruptedException {

      // given
      final var requestHandler =
          mock(BackupRequestHandler.class, withSettings().useConstructor(mock(BrokerClient.class)));
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(true);
      final var endpoint = new BackupEndpoint(requestHandler, config);

      doAnswer(
              invocation -> {
                final Long backupId = invocation.getArgument(1);
                return CompletableFuture.completedFuture(backupId);
              })
          .when(requestHandler)
          .takeBackup(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());
      when(requestHandler.takeBackup(DEFAULT_PHYSICAL_TENANT_ID)).thenCallRealMethod();

      // when
      final var now = Instant.now();
      final WebEndpointResponse<?> firstBackup = endpoint.take();
      Thread.sleep(100);
      final WebEndpointResponse<?> secondBackup = endpoint.take();

      // then
      verify(requestHandler, times(2)).takeBackup(DEFAULT_PHYSICAL_TENANT_ID);
      assertThat(firstBackup.getStatus()).isEqualTo(202);
      final var firstBody = (TakeBackupRuntimeResponse) firstBackup.getBody();
      final var backupId1 = firstBody.getBackupId();

      assertThat(secondBackup.getStatus()).isEqualTo(202);
      final var secondBody = (TakeBackupRuntimeResponse) secondBackup.getBody();
      final var backupId2 = secondBody.getBackupId();

      assertThat(backupId2).isGreaterThan(backupId1);
      assertThat(Instant.ofEpochMilli(backupId2))
          .isCloseTo(Instant.ofEpochMilli(backupId1), within(2, ChronoUnit.SECONDS))
          .isCloseTo(now, within(2, ChronoUnit.SECONDS));

      assertThat(Instant.ofEpochMilli(backupId1)).isCloseTo(now, within(2, ChronoUnit.SECONDS));
    }

    @Test
    void backupIdShouldIncludeOffsetOnContinuousBackups() {

      // given
      final long offset = 20251104131520L;
      final var requestHandler =
          mock(
              BackupRequestHandler.class,
              withSettings()
                  .useConstructor(mock(BrokerClient.class), new CheckpointIdGenerator(offset)));
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(true);
      when(config.getOffset()).thenReturn(offset);
      final var endpoint = new BackupEndpoint(requestHandler, config);

      when(requestHandler.takeBackup(DEFAULT_PHYSICAL_TENANT_ID)).thenCallRealMethod();
      doAnswer(
              invocation -> {
                final var backupId = invocation.getArgument(1);
                return CompletableFuture.completedFuture(backupId);
              })
          .when(requestHandler)
          .takeBackup(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      // when
      final var now = Instant.now();
      final WebEndpointResponse<?> response = endpoint.take();

      // then
      verify(requestHandler, times(1)).takeBackup(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());
      assertThat(response.getStatus()).isEqualTo(202);
      final var body = (TakeBackupRuntimeResponse) response.getBody();
      final var backupId = body.getBackupId();

      final var actualTimestamp = backupId - offset;

      assertThat(Instant.ofEpochMilli(actualTimestamp))
          .isCloseTo(now, within(2, ChronoUnit.SECONDS));
    }

    @Test
    void shouldTakeWhenContinuousBackupsAreEnabled() {

      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(true);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      when(api.takeBackup(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(1L));
      final var endpoint = new BackupEndpoint(api, config);

      // when
      final WebEndpointResponse<?> response = endpoint.take();

      // then
      assertThat(response.getStatus()).isEqualTo(202);
    }

    @Test
    void shouldTakeWhenContinuousBackupsAreDisabledBackupsEnabled() {

      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(new IntervalSchedule(Duration.ofSeconds(1)));
      when(config.getCheckpointInterval()).thenReturn(null);
      when(api.takeBackup(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(1L));
      final var endpoint = new BackupEndpoint(api, config);

      // when
      final WebEndpointResponse<?> response = endpoint.take();

      // then
      assertThat(response.getStatus()).isEqualTo(202);
    }

    @Test
    void shouldTakeWhenContinuousBackupsAreDisabledCheckpointsEnabled() {

      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(Duration.ofSeconds(1));
      when(api.takeBackup(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(1L));
      final var endpoint = new BackupEndpoint(api, config);

      // when
      final WebEndpointResponse<?> response = endpoint.take();

      // then
      assertThat(response.getStatus()).isEqualTo(202);
    }

    @Test
    void shouldTakeWhenAllEnabled() {

      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(true);
      when(config.getSchedule()).thenReturn(new IntervalSchedule(Duration.ofSeconds(1)));
      when(config.getCheckpointInterval()).thenReturn(Duration.ofSeconds(1));
      when(api.takeBackup(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(1L));
      final var endpoint = new BackupEndpoint(api, config);

      // when
      final WebEndpointResponse<?> response = endpoint.take();

      // then
      assertThat(response.getStatus()).isEqualTo(202);
    }
  }

  @Nested
  final class StatusTest {
    @Test
    void shouldReturnErrorOnException() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      final var failure = new RuntimeException("failure");
      doThrow(failure).when(api).getStatus(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      // when
      final WebEndpointResponse<?> response = endpoint.query("1", null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .isEqualTo(new Error().message("failure"));
    }

    @Test
    void shouldReturn404WhenBackupDoesNotExist() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      final var backupStatus =
          new BackupStatus(1, State.DOES_NOT_EXIST, Optional.empty(), List.of());
      doReturn(CompletableFuture.completedFuture(backupStatus))
          .when(api)
          .getStatus(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      // when
      final WebEndpointResponse<?> response = endpoint.query("1", null);

      // then
      assertThat(response.getStatus()).isEqualTo(404);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .isEqualTo(new Error().message("Backup with id 1 does not exist"));
    }

    @ParameterizedTest
    @ArgumentsSource(Failures.class)
    void shouldReturnCorrectErrorCode(final Throwable error, final int expectedCode) {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      doReturn(CompletableFuture.failedFuture(error))
          .when(api)
          .getStatus(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      // when
      final var response = endpoint.query("1", null);

      // then
      assertThat(response.getStatus()).isEqualTo(expectedCode);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .asString()
          .contains("failure");
    }

    @Test
    void shouldReturnCompletedBackupStatus() throws JsonProcessingException {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      final var status = createPartitionBackupStatus();
      doReturn(CompletableFuture.completedFuture(status))
          .when(api)
          .getStatus(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      final String expectedJson =
          """
          {
             "backupId" : 1,
             "state" : "COMPLETED",
             "details": [
               {
                 "partitionId": 1,
                 "physicalTenantId": "default",
                 "state": "COMPLETED",
                 "createdAt": "2022-09-19T14:44:17.340409393Z",
                 "lastUpdatedAt": "2022-09-20T14:44:17.340409393Z",
                 "snapshotId" : "1-1-1-1",
                 "firstLogPosition": 5,
                 "checkpointPosition": 1,
                 "brokerId": 0,
                 "brokerVersion": "8.0.6"
               },
               {
                 "partitionId": 2,
                 "physicalTenantId": "default",
                 "state": "COMPLETED",
                 "createdAt": "2022-09-19T14:44:17.340409393Z",
                 "lastUpdatedAt": "2022-09-20T14:44:17.340409393Z",
                 "snapshotId" : "1-1-1-1",
                 "firstLogPosition": 5,
                 "checkpointPosition": 1,
                 "brokerId": 0,
                 "brokerVersion": "8.0.6"
               }
             ],
             "physicalTenants": [
               {
                 "physicalTenantId": "default",
                 "state": "COMPLETED",
                 "details": [
                   {
                     "partitionId": 1,
                     "physicalTenantId": "default",
                     "state": "COMPLETED",
                     "createdAt": "2022-09-19T14:44:17.340409393Z",
                     "lastUpdatedAt": "2022-09-20T14:44:17.340409393Z",
                     "snapshotId" : "1-1-1-1",
                     "firstLogPosition": 5,
                     "checkpointPosition": 1,
                     "brokerId": 0,
                     "brokerVersion": "8.0.6"
                   },
                   {
                     "partitionId": 2,
                     "physicalTenantId": "default",
                     "state": "COMPLETED",
                     "createdAt": "2022-09-19T14:44:17.340409393Z",
                     "lastUpdatedAt": "2022-09-20T14:44:17.340409393Z",
                     "snapshotId" : "1-1-1-1",
                     "firstLogPosition": 5,
                     "checkpointPosition": 1,
                     "brokerId": 0,
                     "brokerVersion": "8.0.6"
                   }
                 ]
               }
             ]
           }
          """;
      final ObjectMapper mapper = new ObjectMapper();
      mapper.registerModule(new JavaTimeModule());
      final BackupInfo expectedResponse = mapper.readValue(expectedJson, BackupInfo.class);

      // when
      final WebEndpointResponse<?> response = endpoint.query("1", null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(BackupInfo.class))
          .isEqualTo(expectedResponse);
    }

    @Test
    void shouldReturnFailedBackupStatus() throws JsonProcessingException {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      final var status = createFailedBackupStatus();
      doReturn(CompletableFuture.completedFuture(status))
          .when(api)
          .getStatus(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      final String expectedJson =
          """
          {
             "backupId" : 1,
             "state" : "FAILED",
             "failureReason": "Failed backup",
             "details": [
               {
                 "partitionId": 1,
                 "physicalTenantId": "default",
                 "state": "COMPLETED",
                 "createdAt": "2022-09-19T14:44:17.340409393Z",
                 "lastUpdatedAt": "2022-09-20T14:44:17.340409393Z",
                 "snapshotId" : "1-1-1-1",
                 "firstLogPosition": 5,
                 "checkpointPosition": 1,
                 "brokerId": 0,
                 "brokerVersion": "8.0.6"
               },
               {
                 "partitionId": 2,
                 "physicalTenantId": "default",
                 "state": "FAILED",
                 "failureReason": "Failed backup"
               }
             ],
             "physicalTenants": [
               {
                 "physicalTenantId": "default",
                 "state": "FAILED",
                 "failureReason": "Failed backup",
                 "details": [
                   {
                     "partitionId": 1,
                     "physicalTenantId": "default",
                     "state": "COMPLETED",
                     "createdAt": "2022-09-19T14:44:17.340409393Z",
                     "lastUpdatedAt": "2022-09-20T14:44:17.340409393Z",
                     "snapshotId" : "1-1-1-1",
                     "firstLogPosition": 5,
                     "checkpointPosition": 1,
                     "brokerId": 0,
                     "brokerVersion": "8.0.6"
                   },
                   {
                     "partitionId": 2,
                     "physicalTenantId": "default",
                     "state": "FAILED",
                     "failureReason": "Failed backup"
                   }
                 ]
               }
             ]
           }
          """;
      final ObjectMapper mapper = new ObjectMapper();
      mapper.registerModule(new JavaTimeModule());
      final BackupInfo expectedResponse = mapper.readValue(expectedJson, BackupInfo.class);

      // when
      final WebEndpointResponse<?> response = endpoint.query("1", null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(BackupInfo.class))
          .isEqualTo(expectedResponse);
    }

    private BackupStatus createPartitionBackupStatus() {
      return new BackupStatus(
          1L,
          State.COMPLETED,
          Optional.empty(),
          List.of(createPartitionBackupStatus(1), createPartitionBackupStatus(2)));
    }

    private PartitionBackupStatus createPartitionBackupStatus(final int partitionId) {
      return new PartitionBackupStatus(
          partitionId,
          BackupStatusCode.COMPLETED,
          Optional.empty(),
          Optional.of("2022-09-19T14:44:17.340409393Z"),
          Optional.of("2022-09-20T14:44:17.340409393Z"),
          Optional.of("1-1-1-1"),
          OptionalLong.of(5),
          OptionalLong.of(1),
          OptionalInt.of(0),
          Optional.of("8.0.6"));
    }

    private BackupStatus createFailedBackupStatus() {
      return new BackupStatus(
          1L,
          State.FAILED,
          Optional.of("Failed backup"),
          List.of(createPartitionBackupStatus(1), createFailedPartitionBackupStatus(2)));
    }

    @SuppressWarnings("SameParameterValue")
    private PartitionBackupStatus createFailedPartitionBackupStatus(final int partitionId) {
      return new PartitionBackupStatus(
          partitionId,
          BackupStatusCode.FAILED,
          Optional.of("Failed backup"),
          Optional.empty(),
          Optional.empty(),
          Optional.empty(),
          OptionalLong.empty(),
          OptionalLong.empty(),
          OptionalInt.empty(),
          Optional.empty());
    }
  }

  @Nested
  final class ListTest {
    @Test
    void shouldReturnErrorOnException() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      final var failure = new RuntimeException("failure");
      doThrow(failure).when(api).listBackups(DEFAULT_PHYSICAL_TENANT_ID, "*");

      // when
      final WebEndpointResponse<?> response = endpoint.listAll(null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .isEqualTo(new Error().message("failure"));
    }

    @ParameterizedTest
    @ArgumentsSource(Failures.class)
    void shouldReturnCorrectErrorCode(final Throwable error, final int expectedCode) {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      doReturn(CompletableFuture.failedFuture(error))
          .when(api)
          .listBackups(DEFAULT_PHYSICAL_TENANT_ID, "*");

      // when
      final var response = endpoint.listAll(null);

      // then
      assertThat(response.getStatus()).isEqualTo(expectedCode);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .asString()
          .contains("failure");
    }

    @Test
    void shouldReturnListOfBackups() throws JsonProcessingException {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      final var backup1 =
          new BackupStatus(
              1,
              State.COMPLETED,
              Optional.empty(),
              List.of(createPartialPartitionStatus(BackupStatusCode.COMPLETED)));
      final var backup2 =
          new BackupStatus(
              2,
              State.IN_PROGRESS,
              Optional.empty(),
              List.of(createPartialPartitionStatus(BackupStatusCode.IN_PROGRESS)));
      doReturn(CompletableFuture.completedFuture(List.of(backup1, backup2)))
          .when(api)
          .listBackups(DEFAULT_PHYSICAL_TENANT_ID, "*");

      final String expectedJson =
          """
          [
            {
               "backupId" : 1,
               "state" : "COMPLETED",
               "details": [
                 {
                   "partitionId": 1,
                   "physicalTenantId": "default",
                   "state": "COMPLETED",
                   "createdAt": "2022-09-19T14:44:17.340409393Z",
                   "brokerVersion": "8.0.6"
                 }
               ],
               "physicalTenants": [
                 {
                   "physicalTenantId": "default",
                   "state": "COMPLETED",
                   "details": [
                     {
                       "partitionId": 1,
                       "physicalTenantId": "default",
                       "state": "COMPLETED",
                       "createdAt": "2022-09-19T14:44:17.340409393Z",
                       "brokerVersion": "8.0.6"
                     }
                   ]
                 }
               ]
             },
             {
               "backupId" : 2,
               "state" : "IN_PROGRESS",
               "details": [
                 {
                   "partitionId": 1,
                   "physicalTenantId": "default",
                   "state": "IN_PROGRESS",
                   "createdAt": "2022-09-19T14:44:17.340409393Z",
                   "brokerVersion": "8.0.6"
                 }
               ],
               "physicalTenants": [
                 {
                   "physicalTenantId": "default",
                   "state": "IN_PROGRESS",
                   "details": [
                     {
                       "partitionId": 1,
                       "physicalTenantId": "default",
                       "state": "IN_PROGRESS",
                       "createdAt": "2022-09-19T14:44:17.340409393Z",
                       "brokerVersion": "8.0.6"
                     }
                   ]
                 }
               ]
             }
           ]
          """;
      final ObjectMapper mapper = new ObjectMapper();
      mapper.registerModule(new JavaTimeModule());
      final List<BackupInfo> expectedResponse =
          mapper.readValue(
              expectedJson,
              mapper.getTypeFactory().constructCollectionType(List.class, BackupInfo.class));

      // when
      final WebEndpointResponse<?> response = endpoint.listAll(null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.list(BackupInfo.class))
          .containsExactlyInAnyOrderElementsOf(expectedResponse);
    }

    @Test
    void shouldReturnEmptyList() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      doReturn(CompletableFuture.completedFuture(List.of()))
          .when(api)
          .listBackups(DEFAULT_PHYSICAL_TENANT_ID, "*");

      // when
      final WebEndpointResponse<?> response = endpoint.listAll(null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.list(BackupInfo.class))
          .isEmpty();
    }

    private PartitionBackupStatus createPartialPartitionStatus(final BackupStatusCode completed) {
      return new PartitionBackupStatus(
          1,
          completed,
          Optional.empty(),
          Optional.of("2022-09-19T14:44:17.340409393Z"),
          Optional.empty(),
          Optional.empty(),
          OptionalLong.empty(),
          OptionalLong.empty(),
          OptionalInt.empty(),
          Optional.of("8.0.6"));
    }
  }

  @Nested
  final class DeleteTest {

    @Test
    void shouldReturnErrorOnException() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      final var failure = new RuntimeException("failure");
      doThrow(failure).when(api).deleteBackup(DEFAULT_PHYSICAL_TENANT_ID, 1);

      // when
      final WebEndpointResponse<?> response = endpoint.delete("1", null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .isEqualTo(new Error().message("failure"));
    }

    @ParameterizedTest
    @ArgumentsSource(Failures.class)
    void shouldReturnCorrectErrorCode(final Throwable error, final int expectedCode) {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      doReturn(CompletableFuture.failedFuture(error))
          .when(api)
          .deleteBackup(eq(DEFAULT_PHYSICAL_TENANT_ID), anyLong());

      // when
      final var response = endpoint.delete("1", null);

      // then
      assertThat(response.getStatus()).isEqualTo(expectedCode);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .asString()
          .contains("failure");
    }

    @Test
    void shouldDeleteBackup() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.isContinuous()).thenReturn(false);
      when(config.getSchedule()).thenReturn(Schedule.none());
      when(config.getCheckpointInterval()).thenReturn(null);
      final var endpoint = new BackupEndpoint(api, config);
      doReturn(CompletableFuture.completedFuture(null))
          .when(api)
          .deleteBackup(DEFAULT_PHYSICAL_TENANT_ID, 1);

      // when
      final WebEndpointResponse<?> response = endpoint.delete("1", null);

      // then
      assertThat(response.getStatus()).isEqualTo(204);
    }
  }

  @Nested
  final class DeleteStateTest {

    @Test
    void shouldDeleteState() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      final var endpoint = new BackupEndpoint(api, config);
      doReturn(CompletableFuture.completedFuture(null))
          .when(api)
          .deleteRuntimeState(DEFAULT_PHYSICAL_TENANT_ID);

      // when
      final WebEndpointResponse<?> response = endpoint.delete("state", null);

      // then
      assertThat(response.getStatus()).isEqualTo(204);
    }

    @ParameterizedTest
    @ArgumentsSource(Failures.class)
    void shouldReturnCorrectErrorCode(final Throwable error, final int expectedCode) {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      final var endpoint = new BackupEndpoint(api, config);
      doReturn(CompletableFuture.failedFuture(error))
          .when(api)
          .deleteRuntimeState(DEFAULT_PHYSICAL_TENANT_ID);

      // when
      final var response = endpoint.delete("state", null);

      // then
      assertThat(response.getStatus()).isEqualTo(expectedCode);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .asString()
          .contains("failure");
    }

    @Test
    void shouldReturnErrorOnException() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      final var endpoint = new BackupEndpoint(api, config);
      final var failure = new RuntimeException("failure");
      doThrow(failure).when(api).deleteRuntimeState(DEFAULT_PHYSICAL_TENANT_ID);

      // when
      final WebEndpointResponse<?> response = endpoint.delete("state", null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .isEqualTo(new Error().message("failure"));
    }
  }

  @Nested
  final class StateTest {
    @Test
    void shouldReturnCheckpointState() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      final var endpoint = new BackupEndpoint(api, config);

      final var stateResponse = new CheckpointStateResponse();
      stateResponse.setCheckpointStates(
          Set.of(
              new CheckpointStateResponse.PartitionCheckpointState(
                  1, 1L, CheckpointType.MARKER, 20L, 10L)));
      final var startTimestamp = Instant.parse("2024-01-01T00:00:00Z");
      final var endTimestamp = Instant.parse("2024-01-02T00:00:00Z");
      final var rangesResponse = new BackupRangesResponse();
      rangesResponse.setRanges(
          List.of(
              new BackupRangesResponse.PartitionBackupRange(
                  1,
                  new CheckpointInfo(1, 1L, 1L, CheckpointType.SCHEDULED_BACKUP, startTimestamp),
                  new CheckpointInfo(
                      10, 100L, 150L, CheckpointType.SCHEDULED_BACKUP, endTimestamp))));

      when(api.getCheckpointState(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(stateResponse));
      when(api.getBackupRanges(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(rangesResponse));

      // when
      final WebEndpointResponse<?> response = endpoint.query(BackupApi.STATE, null);

      // then
      assertThat(response.getBody())
          .isInstanceOf(CheckpointState.class)
          .isEqualTo(
              new CheckpointState()
                  .checkpointStates(
                      List.of(
                          new PartitionCheckpointState()
                              .partitionId(1)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(10L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(20L), ZoneId.of("UTC")))
                              .checkpointType(io.camunda.management.backups.CheckpointType.MARKER)))
                  .ranges(
                      List.of(
                          new PartitionBackupRange()
                              .partitionId(1)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .start(
                                  new PartitionBackupState()
                                      .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                                      .checkpointId(1L)
                                      .checkpointPosition(1L)
                                      .firstLogPosition(1L)
                                      .checkpointType(BackupType.SCHEDULED_BACKUP)
                                      .checkpointTimestamp(
                                          OffsetDateTime.ofInstant(
                                              startTimestamp, ZoneId.of("UTC"))))
                              .end(
                                  new PartitionBackupState()
                                      .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                                      .checkpointId(10L)
                                      .checkpointPosition(150L)
                                      .firstLogPosition(100L)
                                      .checkpointType(BackupType.SCHEDULED_BACKUP)
                                      .checkpointTimestamp(
                                          OffsetDateTime.ofInstant(
                                              endTimestamp, ZoneId.of("UTC")))))));
    }

    @Test
    void shouldReturnBackupOnDifferentTypeState() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      final var endpoint = new BackupEndpoint(api, config);

      final var stateResponse = new CheckpointStateResponse();
      stateResponse.setBackupStates(
          Set.of(
              new CheckpointStateResponse.PartitionCheckpointState(
                  1, 1L, CheckpointType.MANUAL_BACKUP, 20L, 10L, 5L)));
      when(api.getCheckpointState(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(stateResponse));
      when(api.getBackupRanges(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));

      // when
      final WebEndpointResponse<?> response = endpoint.query(BackupApi.STATE, null);

      // then
      assertThat(response.getBody())
          .isInstanceOf(CheckpointState.class)
          .isEqualTo(
              new CheckpointState()
                  .backupStates(
                      List.of(
                          new PartitionBackupState()
                              .partitionId(1)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(10L)
                              .firstLogPosition(5L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(20L), ZoneId.of("UTC")))
                              .checkpointType(BackupType.MANUAL_BACKUP))));
    }

    @Test
    void shouldReturnBothCheckpointAndBackupState() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      final var endpoint = new BackupEndpoint(api, config);

      final var stateResponse = new CheckpointStateResponse();
      stateResponse.setBackupStates(
          Set.of(
              new CheckpointStateResponse.PartitionCheckpointState(
                  1, 1L, CheckpointType.MANUAL_BACKUP, 20L, 10L, 5L)));
      stateResponse.setCheckpointStates(
          Set.of(
              new CheckpointStateResponse.PartitionCheckpointState(
                  1, 2L, CheckpointType.MARKER, 30L, 50L)));
      when(api.getCheckpointState(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(stateResponse));
      when(api.getBackupRanges(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));

      // when
      final WebEndpointResponse<?> response = endpoint.query(BackupApi.STATE, null);

      // then
      assertThat(response.getBody())
          .isInstanceOf(CheckpointState.class)
          .isEqualTo(
              new CheckpointState()
                  .backupStates(
                      List.of(
                          new PartitionBackupState()
                              .partitionId(1)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(10L)
                              .firstLogPosition(5L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(20L), ZoneId.of("UTC")))
                              .checkpointType(BackupType.MANUAL_BACKUP)))
                  .checkpointStates(
                      List.of(
                          new PartitionCheckpointState()
                              .partitionId(1)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(2L)
                              .checkpointPosition(50L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(30L), ZoneId.of("UTC")))
                              .checkpointType(
                                  io.camunda.management.backups.CheckpointType.MARKER))));
    }

    @Test
    void shouldReturnEmptyState() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      final var endpoint = new BackupEndpoint(api, config);

      final var stateResponse = new CheckpointStateResponse();

      when(api.getCheckpointState(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(stateResponse));
      when(api.getBackupRanges(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));

      // when
      final WebEndpointResponse<?> response = endpoint.query(BackupApi.STATE, null);

      // then
      assertThat(response.getBody())
          .isInstanceOf(CheckpointState.class)
          .isEqualTo(new CheckpointState());
    }

    @Test
    void shouldReturnAllPartitionsState() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      final var endpoint = new BackupEndpoint(api, config);

      final var stateResponse = new CheckpointStateResponse();

      final CheckpointStateResponse.PartitionCheckpointState p1State =
          new CheckpointStateResponse.PartitionCheckpointState(
              1, 1L, CheckpointType.MARKER, 20L, 10L);
      final CheckpointStateResponse.PartitionCheckpointState p2State =
          new CheckpointStateResponse.PartitionCheckpointState(
              2, 1L, CheckpointType.MARKER, 20L, 20L);
      final CheckpointStateResponse.PartitionCheckpointState p3State =
          new CheckpointStateResponse.PartitionCheckpointState(
              3, 1L, CheckpointType.MARKER, 30L, 40L);

      final CheckpointStateResponse.PartitionCheckpointState p1BackupState =
          new CheckpointStateResponse.PartitionCheckpointState(
              1, 1L, CheckpointType.MANUAL_BACKUP, 20L, 10L, 5L);
      final CheckpointStateResponse.PartitionCheckpointState p2BackupState =
          new CheckpointStateResponse.PartitionCheckpointState(
              2, 1L, CheckpointType.MANUAL_BACKUP, 20L, 20L, 15L);
      final CheckpointStateResponse.PartitionCheckpointState p3BackupState =
          new CheckpointStateResponse.PartitionCheckpointState(
              3, 1L, CheckpointType.MANUAL_BACKUP, 30L, 40L, 25L);

      stateResponse.setCheckpointStates(Set.of(p1State, p2State, p3State));
      stateResponse.setBackupStates(Set.of(p1BackupState, p2BackupState, p3BackupState));

      when(api.getCheckpointState(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(stateResponse));
      when(api.getBackupRanges(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));

      // when
      final WebEndpointResponse<?> response = endpoint.query(BackupApi.STATE, null);

      // then
      assertThat(response.getBody())
          .isInstanceOf(CheckpointState.class)
          .isEqualTo(
              new CheckpointState()
                  .checkpointStates(
                      List.of(
                          new PartitionCheckpointState()
                              .partitionId(1)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(10L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(20L), ZoneId.of("UTC")))
                              .checkpointType(io.camunda.management.backups.CheckpointType.MARKER),
                          new PartitionCheckpointState()
                              .partitionId(2)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(20L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(20L), ZoneId.of("UTC")))
                              .checkpointType(io.camunda.management.backups.CheckpointType.MARKER),
                          new PartitionCheckpointState()
                              .partitionId(3)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(40L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(30L), ZoneId.of("UTC")))
                              .checkpointType(io.camunda.management.backups.CheckpointType.MARKER)))
                  .backupStates(
                      List.of(
                          new PartitionBackupState()
                              .partitionId(1)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(10L)
                              .firstLogPosition(5L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(20L), ZoneId.of("UTC")))
                              .checkpointType(BackupType.MANUAL_BACKUP),
                          new PartitionBackupState()
                              .partitionId(2)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(20L)
                              .firstLogPosition(15L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(20L), ZoneId.of("UTC")))
                              .checkpointType(BackupType.MANUAL_BACKUP),
                          new PartitionBackupState()
                              .partitionId(3)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(40L)
                              .firstLogPosition(25L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(30L), ZoneId.of("UTC")))
                              .checkpointType(BackupType.MANUAL_BACKUP))));
    }

    @Test
    void shouldHandleNullType() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      final var endpoint = new BackupEndpoint(api, config);

      final var stateResponse = new CheckpointStateResponse();
      stateResponse.setCheckpointStates(
          Set.of(new CheckpointStateResponse.PartitionCheckpointState(1, 1L, null, 20L, 10L)));
      stateResponse.setBackupStates(
          Set.of(new CheckpointStateResponse.PartitionCheckpointState(1, 1L, null, 20L, 10L)));

      when(api.getCheckpointState(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(stateResponse));
      when(api.getBackupRanges(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));

      // when
      final WebEndpointResponse<?> response = endpoint.query(BackupApi.STATE, null);

      // then
      assertThat(response.getBody())
          .isInstanceOf(CheckpointState.class)
          .isEqualTo(
              new CheckpointState()
                  .checkpointStates(
                      List.of(
                          new PartitionCheckpointState()
                              .partitionId(1)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(10L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(20L), ZoneId.of("UTC")))
                              .checkpointType(null)))
                  .backupStates(
                      List.of(
                          new PartitionBackupState()
                              .partitionId(1)
                              .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
                              .checkpointId(1L)
                              .checkpointPosition(10L)
                              .firstLogPosition(-1L)
                              .checkpointTimestamp(
                                  OffsetDateTime.ofInstant(
                                      Instant.ofEpochMilli(20L), ZoneId.of("UTC")))
                              .checkpointType(null))));
    }
  }

  /**
   * Cluster-wide and per-tenant behavior. A cluster-wide backup is a set of independent per-tenant
   * backups, so these cover both the fan-out itself and how disagreeing tenants are reported.
   */
  @Nested
  final class PhysicalTenantTest {

    private static final String TENANT_A = "tenanta";
    private static final String TENANT_B = "tenantb";

    private BackupEndpoint endpoint(final PhysicalTenantBackup... tenants) {
      final var backups = new LinkedHashMap<String, PhysicalTenantBackup>();
      // deliberately not in id order, so the endpoint's own ordering is what the assertions see
      backups.put(TENANT_B, tenants[1]);
      backups.put(TENANT_A, tenants[0]);
      return new BackupEndpoint(backups);
    }

    private PhysicalTenantBackup explicitIds(final BackupApi api) {
      return new PhysicalTenantBackup(api, false);
    }

    private PhysicalTenantBackup generatedIds(final BackupApi api) {
      return new PhysicalTenantBackup(api, true);
    }

    @Test
    void shouldTakeBackupInEveryPhysicalTenantWithoutParameter() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.takeBackup(TENANT_A, 7L)).thenReturn(CompletableFuture.completedFuture(7L));
      when(apiB.takeBackup(TENANT_B, 7L)).thenReturn(CompletableFuture.completedFuture(7L));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.take(7L, null);

      // then
      assertThat(response.getStatus()).isEqualTo(202);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(TakeBackupRuntimeResponse.class))
          .extracting(TakeBackupRuntimeResponse::getBackupIds)
          .isEqualTo(Map.of(TENANT_A, 7L, TENANT_B, 7L));
      verify(apiA).takeBackup(TENANT_A, 7L);
      verify(apiB).takeBackup(TENANT_B, 7L);
    }

    @Test
    void shouldTakeBackupOnlyInRequestedPhysicalTenant() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiB.takeBackup(TENANT_B, 7L)).thenReturn(CompletableFuture.completedFuture(7L));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.take(7L, TENANT_B);

      // then
      assertThat(response.getStatus()).isEqualTo(202);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(TakeBackupRuntimeResponse.class))
          .extracting(TakeBackupRuntimeResponse::getBackupIds)
          .isEqualTo(Map.of(TENANT_B, 7L));
      verifyNoInteractions(apiA);
    }

    @Test
    void shouldReportGeneratedBackupIdOfEveryPhysicalTenant() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.takeBackup(TENANT_A)).thenReturn(CompletableFuture.completedFuture(101L));
      when(apiB.takeBackup(TENANT_B)).thenReturn(CompletableFuture.completedFuture(202L));
      final var endpoint = endpoint(generatedIds(apiA), generatedIds(apiB));

      // when
      final var response = endpoint.take();

      // then
      assertThat(response.getStatus()).isEqualTo(202);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(TakeBackupRuntimeResponse.class))
          .satisfies(
              body -> {
                assertThat(body.getBackupIds()).isEqualTo(Map.of(TENANT_A, 101L, TENANT_B, 202L));
                // no default tenant here, so the reported id falls back to the first in id order
                assertThat(body.getBackupId()).isEqualTo(101L);
              });
    }

    @Test
    void shouldReportDefaultPhysicalTenantIdAsTheBackupId() {
      // given
      final var defaultApi = mock(BackupApi.class);
      final var apiA = mock(BackupApi.class);
      when(defaultApi.takeBackup(DEFAULT_PHYSICAL_TENANT_ID))
          .thenReturn(CompletableFuture.completedFuture(555L));
      when(apiA.takeBackup(TENANT_A)).thenReturn(CompletableFuture.completedFuture(101L));
      final var backups = new LinkedHashMap<String, PhysicalTenantBackup>();
      backups.put(TENANT_A, generatedIds(apiA));
      backups.put(DEFAULT_PHYSICAL_TENANT_ID, generatedIds(defaultApi));

      // when
      final var response = new BackupEndpoint(backups).take();

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(TakeBackupRuntimeResponse.class))
          .extracting(TakeBackupRuntimeResponse::getBackupId)
          .isEqualTo(555L);
    }

    @Test
    void shouldRejectExplicitBackupIdWhenAnyPhysicalTenantGeneratesIds() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      final var endpoint = endpoint(explicitIds(apiA), generatedIds(apiB));

      // when
      final var response = endpoint.take(7L, null);

      // then
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .asString()
          .contains("Affected physical tenant(s): [tenantb]");
      verifyNoInteractions(apiA, apiB);
    }

    @Test
    void shouldAllowCallerChosenBackupIdOnDocumentStoreWithContinuousBackups() {
      // given — continuous backups on Elasticsearch/OpenSearch still require caller-chosen IDs
      final var esTenant = new Camunda();
      esTenant.getData().getSecondaryStorage().setType(SecondaryStorageType.elasticsearch);
      esTenant.getData().getPrimaryStorage().getBackup().setContinuous(true);
      final var osTenant = new Camunda();
      osTenant.getData().getSecondaryStorage().setType(SecondaryStorageType.opensearch);
      osTenant.getData().getPrimaryStorage().getBackup().setContinuous(true);
      final var tenants = new LinkedHashMap<String, Camunda>();
      tenants.put(TENANT_A, esTenant);
      tenants.put(TENANT_B, osTenant);
      final var resolver = mock(PhysicalTenantResolver.class);
      when(resolver.getAll()).thenReturn(tenants);
      final var brokerClient = mock(io.camunda.zeebe.broker.client.api.BrokerClient.class);
      final var endpoint = new BackupEndpoint(brokerClient, resolver);

      // when / then — omitting backupId is rejected (endpoint expects caller-chosen IDs)
      final var omittedResponse = endpoint.take();
      assertThat(omittedResponse.getStatus()).isEqualTo(400);
      assertThat(omittedResponse.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .asString()
          .contains("backupId must be provided");
      verify(brokerClient, never()).sendRequest(any());
    }

    @Test
    void shouldRejectCallerChosenBackupIdOnRdbmsWithContinuousBackups() {
      // given — RDBMS with continuous backups auto-generates IDs and rejects explicit IDs
      final var rdbmsTenant = new Camunda();
      rdbmsTenant.getData().getSecondaryStorage().setType(SecondaryStorageType.rdbms);
      rdbmsTenant.getData().getPrimaryStorage().getBackup().setContinuous(true);
      final var resolver = mock(PhysicalTenantResolver.class);
      when(resolver.getAll()).thenReturn(Map.of(DEFAULT_PHYSICAL_TENANT_ID, rdbmsTenant));
      final var brokerClient = mock(io.camunda.zeebe.broker.client.api.BrokerClient.class);
      final var endpoint = new BackupEndpoint(brokerClient, resolver);

      // when / then
      final var explicitResponse = endpoint.take(42L);
      assertThat(explicitResponse.getStatus()).isEqualTo(400);
      assertThat(explicitResponse.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .asString()
          .contains("Cannot take backup with predetermined backupId");
      verify(brokerClient, never()).sendRequest(any());
    }

    @Test
    void shouldRejectGeneratedBackupIdWhenAnyPhysicalTenantExpectsAnExplicitId() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      final var endpoint = endpoint(explicitIds(apiA), generatedIds(apiB));

      // when
      final var response = endpoint.take();

      // then
      assertThat(response.getStatus()).isEqualTo(400);
      verifyNoInteractions(apiA, apiB);
    }

    @Test
    void shouldReportTriggeredBackupIdsWhenOnePhysicalTenantFails() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.takeBackup(TENANT_A)).thenReturn(CompletableFuture.completedFuture(101L));
      when(apiB.takeBackup(TENANT_B))
          .thenReturn(CompletableFuture.failedFuture(new RuntimeException("tenantb is down")));
      final var endpoint = endpoint(generatedIds(apiA), generatedIds(apiB));

      // when
      final var response = endpoint.take();

      // then the id of the backup that was triggered is still reachable, which with generated ids
      // is the only way the operator can learn it
      assertThat(response.getStatus()).isEqualTo(500);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(TakeBackupRuntimeResponse.class))
          .satisfies(
              body -> {
                assertThat(body.getBackupIds()).isEqualTo(Map.of(TENANT_A, 101L));
                assertThat(body.getBackupId()).isEqualTo(101L);
                assertThat(body.getFailureReason()).isEqualTo("tenantb is down");
                assertThat(body.getMessage())
                    .contains("tenantb is down")
                    .contains("Backups were still triggered for physical tenant(s): [tenanta]");
              });
    }

    @Test
    void shouldReturn503WithTriggeredBackupIdsWhenPartitionOfOnePhysicalTenantIsInRecovery() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.takeBackup(TENANT_A)).thenReturn(CompletableFuture.completedFuture(101L));
      when(apiB.takeBackup(TENANT_B))
          .thenReturn(CompletableFuture.failedFuture(new PartitionInRecoveryException(1)));
      final var endpoint = endpoint(generatedIds(apiA), generatedIds(apiB));

      // when
      final var response = endpoint.take();

      // then
      assertThat(response.getStatus()).isEqualTo(503);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(TakeBackupRuntimeResponse.class))
          .satisfies(
              body -> {
                assertThat(body.getBackupIds()).isEqualTo(Map.of(TENANT_A, 101L));
                assertThat(body.getFailureReason())
                    .isEqualTo("Partition 1 is currently in recovery mode.");
              });
    }

    @Test
    void shouldNamePhysicalTenantsWhenOnlyTheDefaultOneWasTriggered() {
      // given a two-tenant cluster where the default tenant is the one that succeeded
      final var defaultApi = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(defaultApi.takeBackup(DEFAULT_PHYSICAL_TENANT_ID, 7L))
          .thenReturn(CompletableFuture.completedFuture(7L));
      when(apiB.takeBackup(TENANT_B, 7L))
          .thenReturn(CompletableFuture.failedFuture(new RuntimeException("tenantb is down")));
      final var backups = new LinkedHashMap<String, PhysicalTenantBackup>();
      backups.put(DEFAULT_PHYSICAL_TENANT_ID, explicitIds(defaultApi));
      backups.put(TENANT_B, explicitIds(apiB));

      // when
      final var response = new BackupEndpoint(backups).take(7L, null);

      // then the clause is not suppressed just because the reported set is exactly {default}
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(TakeBackupRuntimeResponse.class))
          .extracting(TakeBackupRuntimeResponse::getMessage)
          .asString()
          .contains("Backups were still triggered for physical tenant(s): [default]");
    }

    @Test
    void shouldNotNamePhysicalTenantsOnASingleTenantCluster() {
      // given
      final var api = mock(BackupApi.class);
      final var config = mock(BackupCfg.class);
      when(config.getSchedule()).thenReturn(new IntervalSchedule(Duration.ofMinutes(1)));
      final var endpoint = new BackupEndpoint(api, config);

      // when an explicit id is rejected because the single tenant generates its own
      final var response = endpoint.take(7L, null);

      // then the message reads exactly as it did before physical tenants existed
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .asString()
          .doesNotContain("physical tenant");
    }

    @Test
    void shouldAggregateStatusAcrossPhysicalTenants() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.getStatus(TENANT_A, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(State.COMPLETED, null)));
      when(apiB.getStatus(TENANT_B, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(State.FAILED, "disk full")));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.query("7", null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(BackupInfo.class))
          .satisfies(
              info -> {
                assertThat(info.getState()).isEqualTo(StateCode.FAILED);
                assertThat(info.getFailureReason()).isEqualTo("disk full");
                // partition 1 exists in both tenants, so only the tenant id tells them apart
                assertThat(info.getDetails())
                    .extracting(
                        PartitionBackupInfo::getPartitionId,
                        PartitionBackupInfo::getPhysicalTenantId)
                    .containsExactly(tuple(1, TENANT_A), tuple(1, TENANT_B));
                assertThat(info.getPhysicalTenants())
                    .extracting(BackupTenantInfo::getPhysicalTenantId, BackupTenantInfo::getState)
                    .containsExactly(
                        tuple(TENANT_A, StateCode.COMPLETED), tuple(TENANT_B, StateCode.FAILED));
              });
    }

    @Test
    void shouldReportIncompleteWhenBackupIsMissingInSomePhysicalTenants() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.getStatus(TENANT_A, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(State.COMPLETED, null)));
      when(apiB.getStatus(TENANT_B, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(State.DOES_NOT_EXIST, null)));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.query("7", null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(BackupInfo.class))
          .extracting(BackupInfo::getState)
          .isEqualTo(StateCode.INCOMPLETE);
    }

    @ParameterizedTest(name = "{0} + {1} -> {2}")
    @MethodSource("aggregatedStates")
    void shouldAggregateStateAsThePerPartitionRuleDoes(
        final State tenantA, final State tenantB, final StateCode expected) {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.getStatus(TENANT_A, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(7L, tenantA)));
      when(apiB.getStatus(TENANT_B, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(7L, tenantB)));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.query("7", null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(BackupInfo.class))
          .extracting(BackupInfo::getState)
          .isEqualTo(expected);
    }

    /**
     * The rule {@code BackupRequestHandler.getAggregatedStatus} applies across partitions, which
     * this must match across tenants. Note DELETED outranks IN_PROGRESS, and outranks the COMPLETED
     * + DOES_NOT_EXIST pair that would otherwise be INCOMPLETE.
     */
    private static Stream<Arguments> aggregatedStates() {
      return Stream.of(
          Arguments.of(State.COMPLETED, State.FAILED, StateCode.FAILED),
          Arguments.of(State.COMPLETED, State.INCOMPLETE, StateCode.INCOMPLETE),
          Arguments.of(State.COMPLETED, State.DOES_NOT_EXIST, StateCode.INCOMPLETE),
          Arguments.of(State.IN_PROGRESS, State.DOES_NOT_EXIST, StateCode.INCOMPLETE),
          Arguments.of(State.COMPLETED, State.DELETED, StateCode.DELETED),
          Arguments.of(State.IN_PROGRESS, State.DELETED, StateCode.DELETED),
          Arguments.of(State.DELETED, State.DOES_NOT_EXIST, StateCode.DELETED),
          Arguments.of(State.COMPLETED, State.IN_PROGRESS, StateCode.IN_PROGRESS),
          Arguments.of(State.COMPLETED, State.COMPLETED, StateCode.COMPLETED));
    }

    @Test
    void shouldReturn404WhenBackupIsMissingInEveryPhysicalTenant() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.getStatus(TENANT_A, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(State.DOES_NOT_EXIST, null)));
      when(apiB.getStatus(TENANT_B, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(State.DOES_NOT_EXIST, null)));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.query("7", null);

      // then
      assertThat(response.getStatus()).isEqualTo(404);
    }

    @Test
    void shouldGroupListedBackupsByIdAcrossPhysicalTenants() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.listBackups(TENANT_A, "*"))
          .thenReturn(
              CompletableFuture.completedFuture(
                  List.of(status(2L, State.COMPLETED), status(1L, State.COMPLETED))));
      when(apiB.listBackups(TENANT_B, "*"))
          .thenReturn(CompletableFuture.completedFuture(List.of(status(2L, State.IN_PROGRESS))));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.listAll(null);

      // then a backup only one tenant has is INCOMPLETE, exactly as querying it by id reports it,
      // and every in-scope tenant is accounted for
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.list(BackupInfo.class))
          .satisfies(
              backups -> {
                assertThat(backups)
                    .extracting(BackupInfo::getBackupId, BackupInfo::getState)
                    .containsExactly(
                        tuple(2L, StateCode.IN_PROGRESS), tuple(1L, StateCode.INCOMPLETE));
                assertThat(backups.getFirst().getPhysicalTenants())
                    .extracting(BackupTenantInfo::getPhysicalTenantId)
                    .containsExactly(TENANT_A, TENANT_B);
                assertThat(backups.getLast().getPhysicalTenants())
                    .extracting(BackupTenantInfo::getPhysicalTenantId, BackupTenantInfo::getState)
                    .containsExactly(
                        tuple(TENANT_A, StateCode.COMPLETED),
                        tuple(TENANT_B, StateCode.DOES_NOT_EXIST));
              });
    }

    @Test
    void shouldReportTheSameStateWhetherABackupIsListedOrQueriedById() {
      // given a backup only one of two tenants has
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.listBackups(TENANT_A, "*"))
          .thenReturn(CompletableFuture.completedFuture(List.of(status(7L, State.COMPLETED))));
      when(apiB.listBackups(TENANT_B, "*"))
          .thenReturn(CompletableFuture.completedFuture(List.of()));
      when(apiA.getStatus(TENANT_A, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(7L, State.COMPLETED)));
      when(apiB.getStatus(TENANT_B, 7L))
          .thenReturn(CompletableFuture.completedFuture(status(7L, State.DOES_NOT_EXIST)));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var listed =
          ((List<BackupInfo>) endpoint.listAll(null).getBody()).getFirst().getState();
      final var queried = ((BackupInfo) endpoint.query("7", null).getBody()).getState();

      // then
      assertThat(listed).isEqualTo(queried).isEqualTo(StateCode.INCOMPLETE);
    }

    @Test
    void shouldDeleteBackupInEveryPhysicalTenant() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.deleteBackup(TENANT_A, 7L)).thenReturn(CompletableFuture.completedFuture(null));
      when(apiB.deleteBackup(TENANT_B, 7L)).thenReturn(CompletableFuture.completedFuture(null));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.delete("7", null);

      // then
      assertThat(response.getStatus()).isEqualTo(204);
      verify(apiA).deleteBackup(TENANT_A, 7L);
      verify(apiB).deleteBackup(TENANT_B, 7L);
    }

    @Test
    void shouldDeleteRuntimeStateOfRequestedPhysicalTenantOnly() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.deleteRuntimeState(TENANT_A)).thenReturn(CompletableFuture.completedFuture(null));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.delete("state", TENANT_A);

      // then
      assertThat(response.getStatus()).isEqualTo(204);
      verifyNoInteractions(apiB);
    }

    @Test
    void shouldReportCheckpointStateOfEveryPhysicalTenant() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.getCheckpointState(TENANT_A))
          .thenReturn(CompletableFuture.completedFuture(checkpointState(1)));
      when(apiA.getBackupRanges(TENANT_A))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));
      when(apiB.getCheckpointState(TENANT_B))
          .thenReturn(CompletableFuture.completedFuture(checkpointState(1)));
      when(apiB.getBackupRanges(TENANT_B))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.query(BackupApi.STATE, null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(CheckpointState.class))
          .extracting(CheckpointState::getCheckpointStates)
          .asInstanceOf(InstanceOfAssertFactories.list(PartitionCheckpointState.class))
          .extracting(
              PartitionCheckpointState::getPartitionId,
              PartitionCheckpointState::getPhysicalTenantId)
          .containsExactly(tuple(1, TENANT_A), tuple(1, TENANT_B));
    }

    @Test
    void shouldReportCheckpointStateOfPhysicalTenantsThatAnswered() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.getCheckpointState(TENANT_A))
          .thenReturn(CompletableFuture.failedFuture(new RuntimeException("tenanta is down")));
      when(apiA.getBackupRanges(TENANT_A))
          .thenReturn(CompletableFuture.failedFuture(new RuntimeException("tenanta is down")));
      when(apiB.getCheckpointState(TENANT_B))
          .thenReturn(CompletableFuture.completedFuture(checkpointState(1)));
      when(apiB.getBackupRanges(TENANT_B))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.query(BackupApi.STATE, null);

      // then
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(CheckpointState.class))
          .extracting(CheckpointState::getCheckpointStates)
          .asInstanceOf(InstanceOfAssertFactories.list(PartitionCheckpointState.class))
          .extracting(PartitionCheckpointState::getPhysicalTenantId)
          .containsExactly(TENANT_B);
    }

    @Test
    void shouldSyncMetadataOfEveryPhysicalTenant() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.syncMetadata(TENANT_A))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));
      when(apiB.syncMetadata(TENANT_B))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));
      when(apiA.getCheckpointState(TENANT_A))
          .thenReturn(CompletableFuture.completedFuture(checkpointState(1)));
      when(apiB.getCheckpointState(TENANT_B))
          .thenReturn(CompletableFuture.completedFuture(checkpointState(1)));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.write(new String[] {BackupApi.STATE, BackupApi.SYNC});

      // then
      assertThat(response.getStatus()).isEqualTo(200);
      verify(apiA).syncMetadata(TENANT_A);
      verify(apiB).syncMetadata(TENANT_B);
    }

    @Test
    void shouldFailSyncMetadataWhenOnePhysicalTenantFails() {
      // given
      final var apiA = mock(BackupApi.class);
      final var apiB = mock(BackupApi.class);
      when(apiA.syncMetadata(TENANT_A))
          .thenReturn(CompletableFuture.completedFuture(new BackupRangesResponse()));
      when(apiB.syncMetadata(TENANT_B))
          .thenReturn(CompletableFuture.failedFuture(new RuntimeException("tenantb is down")));
      when(apiA.getCheckpointState(TENANT_A))
          .thenReturn(CompletableFuture.completedFuture(checkpointState(1)));
      when(apiB.getCheckpointState(TENANT_B))
          .thenReturn(CompletableFuture.completedFuture(checkpointState(1)));
      final var endpoint = endpoint(explicitIds(apiA), explicitIds(apiB));

      // when
      final var response = endpoint.write(new String[] {BackupApi.STATE, BackupApi.SYNC}, null);

      // then
      assertThat(response.getStatus()).isEqualTo(500);
      assertThat(response.getBody())
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .isEqualTo("tenantb is down");
    }

    @ParameterizedTest
    @MethodSource("unknownTenantRequests")
    void shouldRejectUnknownPhysicalTenant(
        final String description, final Function<BackupEndpoint, WebEndpointResponse<?>> request) {
      // given
      final var endpoint =
          endpoint(explicitIds(mock(BackupApi.class)), explicitIds(mock(BackupApi.class)));

      // when
      final var response = request.apply(endpoint);

      // then
      assertThat(response.getStatus()).as(description).isEqualTo(400);
      assertThat(response.getBody())
          .as(description)
          .asInstanceOf(InstanceOfAssertFactories.type(Error.class))
          .extracting(Error::getMessage)
          .isEqualTo(
              "Unknown physical tenant 'tenantz'. Configured physical tenants: [tenanta, tenantb].");
    }

    private static Stream<Arguments> unknownTenantRequests() {
      return Stream.of(
          Arguments.of(
              "take",
              (Function<BackupEndpoint, WebEndpointResponse<?>>)
                  endpoint -> endpoint.take(7L, "tenantz")),
          Arguments.of(
              "list",
              (Function<BackupEndpoint, WebEndpointResponse<?>>)
                  endpoint -> endpoint.listAll("tenantz")),
          Arguments.of(
              "status",
              (Function<BackupEndpoint, WebEndpointResponse<?>>)
                  endpoint -> endpoint.query("7", "tenantz")),
          Arguments.of(
              "state",
              (Function<BackupEndpoint, WebEndpointResponse<?>>)
                  endpoint -> endpoint.query(BackupApi.STATE, "tenantz")),
          Arguments.of(
              "delete",
              (Function<BackupEndpoint, WebEndpointResponse<?>>)
                  endpoint -> endpoint.delete("7", "tenantz")),
          Arguments.of(
              "sync",
              (Function<BackupEndpoint, WebEndpointResponse<?>>)
                  endpoint ->
                      endpoint.write(new String[] {BackupApi.STATE, BackupApi.SYNC}, "tenantz")));
    }

    private BackupStatus status(final State state, final String failureReason) {
      return status(7L, state, failureReason);
    }

    private BackupStatus status(final long backupId, final State state) {
      return status(backupId, state, null);
    }

    private BackupStatus status(
        final long backupId, final State state, final String failureReason) {
      return new BackupStatus(
          backupId,
          state,
          Optional.ofNullable(failureReason),
          List.of(
              new PartitionBackupStatus(
                  1,
                  state == State.FAILED ? BackupStatusCode.FAILED : BackupStatusCode.COMPLETED,
                  Optional.ofNullable(failureReason),
                  Optional.empty(),
                  Optional.empty(),
                  Optional.empty(),
                  OptionalLong.empty(),
                  OptionalLong.empty(),
                  OptionalInt.empty(),
                  Optional.empty())));
    }

    private CheckpointStateResponse checkpointState(final int partitionId) {
      final var response = new CheckpointStateResponse();
      response.setCheckpointStates(
          Set.of(
              new CheckpointStateResponse.PartitionCheckpointState(
                  partitionId, 1L, CheckpointType.MARKER, 20L, 10L)));
      return response;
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
      final var config = new Camunda();
      config.getData().getSecondaryStorage().setType(secondaryStorageType);
      config.getData().getPrimaryStorage().getBackup().setContinuous(true);
      config.getData().getPrimaryStorage().getBackup().setLogUploadInterval(Duration.ofMinutes(1));

      assertThat(BackupEndpoint.generatesBackupIds(config)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(
        value = SecondaryStorageType.class,
        names = {"rdbms", "none"})
    void shouldGenerateBackupIdsOnNonDocumentStoresWhenContinuousOrScheduled(
        final SecondaryStorageType secondaryStorageType) {
      final var manual = new Camunda();
      manual.getData().getSecondaryStorage().setType(secondaryStorageType);
      assertThat(BackupEndpoint.generatesBackupIds(manual)).isFalse();

      final var continuous = new Camunda();
      continuous.getData().getSecondaryStorage().setType(secondaryStorageType);
      continuous.getData().getPrimaryStorage().getBackup().setContinuous(true);
      assertThat(BackupEndpoint.generatesBackupIds(continuous)).isTrue();

      final var scheduled = new Camunda();
      scheduled.getData().getSecondaryStorage().setType(secondaryStorageType);
      scheduled.getData().getPrimaryStorage().getBackup().setSchedule("PT1H");
      assertThat(BackupEndpoint.generatesBackupIds(scheduled)).isTrue();

      final var checkpointed = new Camunda();
      checkpointed.getData().getSecondaryStorage().setType(secondaryStorageType);
      checkpointed
          .getData()
          .getPrimaryStorage()
          .getBackup()
          .setCheckpointInterval(Duration.ofMinutes(5));
      assertThat(BackupEndpoint.generatesBackupIds(checkpointed)).isTrue();
    }
  }
}
