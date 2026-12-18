/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.exporter.stream;

import static io.camunda.zeebe.test.util.TestUtil.doRepeatedly;
import static io.camunda.zeebe.test.util.TestUtil.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector.ExporterInitializationInfo;
import io.camunda.zeebe.broker.exporter.util.ControlledTestExporter;
import io.camunda.zeebe.broker.exporter.util.PojoConfigurationExporter;
import io.camunda.zeebe.broker.exporter.util.PojoConfigurationExporter.PojoExporterConfiguration;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.protocol.impl.encoding.MigrationStatusCode;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DeploymentRecord;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.stream.impl.SkipPositionsFilter;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import io.camunda.zeebe.util.health.HealthStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.awaitility.Awaitility;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.mockito.InOrder;
import org.mockito.verification.VerificationWithTimeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ExporterDirectorTest {

  private static final String EXPORTER_ID_1 = "exporter-1";
  private static final String EXPORTER_ID_2 = "exporter-2";

  private static final int TIMEOUT_MILLIS = 5_000;
  private static final VerificationWithTimeout TIMEOUT = timeout(TIMEOUT_MILLIS);

  @Rule public final ExporterRule rule = ExporterRule.activeExporter();
  @Rule public final ExporterRule passiveExporterRule = ExporterRule.passiveExporter();

  private final List<ControlledTestExporter> exporters = new ArrayList<>();
  private final List<ExporterDescriptor> exporterDescriptors = new ArrayList<>();

  public static Logger getExporterLogger(final String exporterId) {
    final String loggerName = String.format("io.camunda.zeebe.broker.exporter.%s", exporterId);
    return LoggerFactory.getLogger(loggerName);
  }

  @Before
  public void init() {
    exporters.clear();
    exporterDescriptors.clear();

    createExporter(EXPORTER_ID_1, Collections.singletonMap("x", 1));
    createExporter(EXPORTER_ID_2, Collections.singletonMap("y", 2));
  }

  private void createExporter(final String exporterId, final Map<String, Object> arguments) {
    final ControlledTestExporter exporter = spy(new ControlledTestExporter());

    final ExporterDescriptor descriptor =
        spy(new ExporterDescriptor(exporterId, exporter.getClass(), arguments));
    doAnswer(c -> exporter).when(descriptor).newInstance();

    exporters.add(exporter);
    exporterDescriptors.add(descriptor);
  }

  private void startExporterDirector(final List<ExporterDescriptor> exporterDescriptors) {
    rule.startExporterDirector(exporterDescriptors);
  }

  @Test
  public void shouldUpdatePositionWhenInitialRecordsAreSkipped() {
    // given
    final ControlledTestExporter tailingExporter = exporters.get(1);
    exporters.forEach(
        e ->
            e.onConfigure(withFilter(List.of(RecordType.COMMAND), List.of(ValueType.DEPLOYMENT)))
                .shouldAutoUpdatePosition(false));

    // when
    startExporterDirector(exporterDescriptors);
    final ExportersState state = rule.getExportersState();
    final long skippedRecordPosition =
        rule.writeEvent(DeploymentIntent.CREATED, new DeploymentRecord());
    rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());

    // then
    Awaitility.await("director has read all records until now")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(tailingExporter.getExportedRecords()).hasSize(1));
    assertThat(state.getPosition(EXPORTER_ID_1)).isEqualTo(skippedRecordPosition);
    assertThat(state.getPosition(EXPORTER_ID_2)).isEqualTo(skippedRecordPosition);
  }

  @Test
  public void shouldUpdatePositionOfUpToDateExportersOnSkipRecord() {
    // given
    final ControlledTestExporter filteringExporter = exporters.get(0);
    final ControlledTestExporter tailingExporter = exporters.get(1);
    tailingExporter
        .onConfigure(withFilter(List.of(RecordType.COMMAND), List.of(ValueType.DEPLOYMENT)))
        .shouldAutoUpdatePosition(false);
    filteringExporter
        .onConfigure(withFilter(List.of(RecordType.COMMAND), List.of(ValueType.DEPLOYMENT)))
        .shouldAutoUpdatePosition(false);

    // when
    startExporterDirector(exporterDescriptors);
    final ExportersState state = rule.getExportersState();

    // accepted by both
    final long firstRecordPosition =
        rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    Awaitility.await("filteringExporter has exported the first record")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(filteringExporter.getExportedRecords()).hasSize(1));
    filteringExporter.getController().updateLastExportedRecordPosition(firstRecordPosition);
    // skipped entirely
    final long skippedRecordPosition =
        rule.writeCommand(IncidentIntent.CREATED, new IncidentRecord());
    // accepted by both again
    rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());

    // then
    Awaitility.await("director has read all records until now")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(tailingExporter.getExportedRecords()).hasSize(2));
    assertThat(state.getPosition(EXPORTER_ID_1)).isEqualTo(skippedRecordPosition);
    assertThat(state.getPosition(EXPORTER_ID_2)).isEqualTo(-1L);
  }

  @Test
  public void shouldUpdateIfSkippingInitialRecordForSingleExporter() {
    final ControlledTestExporter filteringExporter = exporters.get(0);
    final ControlledTestExporter tailingExporter = exporters.get(1);
    tailingExporter
        .onConfigure(
            withFilter(
                List.of(RecordType.COMMAND, RecordType.EVENT), List.of(ValueType.DEPLOYMENT)))
        .shouldAutoUpdatePosition(false);
    filteringExporter
        .onConfigure(withFilter(List.of(RecordType.COMMAND), List.of(ValueType.DEPLOYMENT)))
        .shouldAutoUpdatePosition(false);

    // when
    startExporterDirector(exporterDescriptors);
    final ExportersState state = rule.getExportersState();

    // skipped only by filteringExporter
    final long skippedRecordPosition =
        rule.writeEvent(DeploymentIntent.CREATED, new DeploymentRecord());
    // accepted by both
    rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());

    // then
    Awaitility.await("director has read all records until now")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(tailingExporter.getExportedRecords()).hasSize(2));
    assertThat(state.getPosition(EXPORTER_ID_1)).isEqualTo(skippedRecordPosition);
    assertThat(state.getPosition(EXPORTER_ID_2)).isEqualTo(-1L);
  }

  @Test
  public void shouldRetryOpenCallIfFails() throws Exception {
    // given, when
    final var exporter = startExporterWithFaultyOpenCall();

    // then
    Awaitility.await("exporter open has been retried")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> verify(exporter, times(2)).open(any()));

    rule.closeExporterDirector();
  }

  @Test
  public void shouldExportAfterOpenRetried() throws Exception {
    // given
    final var exporter = startExporterWithFaultyOpenCall();

    Awaitility.await("exporter open has been retried")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> verify(exporter, times(2)).open(any()));

    // when
    final var eventPosition1 = writeEvent();
    final var eventPosition2 = writeEvent();

    // then
    Awaitility.await("Exporter has exported all records")
        .untilAsserted(
            () ->
                assertThat(exporter.getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(eventPosition1, eventPosition2));

    rule.closeExporterDirector();
  }

  @Test
  public void shouldNotStartExportingUntilExportersFinishOpening() throws Exception {
    writeEvent();

    final var exporter = startExporterWithFaultyOpenCall();

    Awaitility.await("Record has been exported")
        .until(() -> !exporter.getExportedRecords().isEmpty());

    final InOrder inOrder = inOrder(exporter);

    inOrder.verify(exporter).open(any());
    inOrder.verify(exporter).open(any());
    inOrder.verify(exporter, timeout(5000)).export(any());

    rule.closeExporterDirector();
  }

  @Test
  public void shouldNotResumeExportingUntilExportersFinishOpening() throws Exception {
    // given
    final var exporter = startExporterWithFaultyOpenCall(null);
    writeEvent();

    Awaitility.await("exporter open has been retried")
        .untilAsserted(() -> verify(exporter, times(3)).open(any()));

    // when - Resume exporting while exporters are still trying to open
    rule.getDirector().resumeExporting().join();

    // then - no records have been exported
    assertThat(exporter.getExportedRecords()).isEmpty();
    verify(exporter, never()).export(any());

    // when - the exporter finally opens successfully
    doCallRealMethod().when(exporter).open(any());

    // then - the record is exported
    Awaitility.await("Record has been exported")
        .until(() -> !exporter.getExportedRecords().isEmpty());

    rule.closeExporterDirector();
  }

  @Test
  public void shouldUpdateIfRecordSkipsSingleUpToDateExporter() {
    final ControlledTestExporter filteringExporter = exporters.get(0);
    final ControlledTestExporter tailingExporter = exporters.get(1);
    tailingExporter
        .onConfigure(
            withFilter(
                List.of(RecordType.COMMAND, RecordType.EVENT), List.of(ValueType.DEPLOYMENT)))
        .shouldAutoUpdatePosition(false);
    filteringExporter
        .onConfigure(withFilter(List.of(RecordType.COMMAND), List.of(ValueType.DEPLOYMENT)))
        .shouldAutoUpdatePosition(false);

    // when
    startExporterDirector(exporterDescriptors);
    final ExportersState state = rule.getExportersState();

    // accepted by both
    final long firstRecordPosition =
        rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    Awaitility.await("filteringExporter has exported the first record")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(filteringExporter.getExportedRecords()).hasSize(1));
    filteringExporter.getController().updateLastExportedRecordPosition(firstRecordPosition);
    // skipped only by filteringExporter
    final long skippedRecordPosition =
        rule.writeEvent(DeploymentIntent.CREATED, new DeploymentRecord());

    // then
    Awaitility.await("director has read all records until now")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(tailingExporter.getExportedRecords()).hasSize(2));
    assertThat(state.getPosition(EXPORTER_ID_1)).isEqualTo(skippedRecordPosition);
    assertThat(state.getPosition(EXPORTER_ID_2)).isEqualTo(-1L);
  }

  @Test
  public void shouldConfigureAllExportersProperlyOnStart() throws InterruptedException {
    // when
    final CountDownLatch latch = new CountDownLatch(exporters.size());
    exporters.forEach(exporter -> exporter.onOpen(c -> latch.countDown()));
    startExporterDirector(exporterDescriptors);

    // then
    assertThat(latch.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
    verify(exporters.get(0), TIMEOUT).open(any());
    verify(exporters.get(1), TIMEOUT).open(any());

    exporters.forEach(
        exporter -> {
          assertThat(exporter.getController()).isNotNull();
          assertThat(exporter.getContext().getLogger()).isNotNull();
          assertThat(exporter.getContext().getConfiguration()).isNotNull();
        });

    final Context exporterContext1 = exporters.get(0).getContext();
    assertThat(exporterContext1.getConfiguration().getId()).isEqualTo(EXPORTER_ID_1);
    assertThat(exporterContext1.getConfiguration().getArguments())
        .isEqualTo(Collections.singletonMap("x", 1));
    assertThat(exporterContext1.getLogger().getName())
        .isEqualTo(getExporterLogger(EXPORTER_ID_1).getName());

    final Context exporterContext2 = exporters.get(1).getContext();
    assertThat(exporterContext2.getConfiguration().getId()).isEqualTo(EXPORTER_ID_2);
    assertThat(exporterContext2.getConfiguration().getArguments())
        .isEqualTo(Collections.singletonMap("y", 2));
    assertThat(exporterContext2.getLogger().getName())
        .isEqualTo(getExporterLogger(EXPORTER_ID_2).getName());
  }

  @Test
  public void shouldIgnoreErrorsOnClose() throws Exception {
    // given
    startExporterDirector(exporterDescriptors);

    // when -- closing the first exporter will throw an exception
    doThrow(new RuntimeException()).when(exporters.get(0)).close();
    rule.closeExporterDirector();

    // then -- we still call close for both exporters, ignoring the exception
    verify(exporters.get(0), TIMEOUT).close();
    verify(exporters.get(1), TIMEOUT).close();
  }

  @Test
  public void shouldCloseAllExportersOnClose() throws Exception {
    // given
    startExporterDirector(exporterDescriptors);

    // when
    rule.closeExporterDirector();

    // then
    verify(exporters.get(0), TIMEOUT).close();
    verify(exporters.get(1), TIMEOUT).close();
  }

  @Test
  public void shouldCloseAllExportersOnCloseInPassiveMode() throws Exception {
    // given
    passiveExporterRule.startExporterDirector(exporterDescriptors);

    // when
    passiveExporterRule.closeExporterDirector();

    // then
    verify(exporters.get(0), TIMEOUT).close();
    verify(exporters.get(1), TIMEOUT).close();
  }

  @Test
  public void shouldInstantiateConfigurationClass() {
    // given
    final String foo = "bar";
    final int x = 123;
    final String bar = "baz";
    final double y = 32.12;

    final Map<String, Object> nested = new HashMap<>();
    nested.put("bar", bar);
    nested.put("y", y);

    final Map<String, Object> arguments = new HashMap<>();
    arguments.put("foo", foo);
    arguments.put("x", x);
    arguments.put("nested", nested);

    final ExporterDescriptor descriptor =
        new ExporterDescriptor(
            "instantiateConfiguration", PojoConfigurationExporter.class, arguments);

    startExporterDirector(Collections.singletonList(descriptor));

    // then
    waitUntil(() -> PojoConfigurationExporter.configuration != null);
    final PojoExporterConfiguration configuration = PojoConfigurationExporter.configuration;

    assertThat(configuration.getFoo()).isEqualTo(foo);
    assertThat(configuration.getX()).isEqualTo(x);
    assertThat(configuration.getNested().getBar()).isEqualTo(bar);
    assertThat(configuration.getNested().getY()).isEqualTo(y);
  }

  @Test
  public void shouldApplyRecordFilter() {
    // given
    exporters
        .get(0)
        .onConfigure(
            withFilter(
                Arrays.asList(RecordType.COMMAND, RecordType.EVENT),
                Collections.singletonList(ValueType.DEPLOYMENT),
                Arrays.asList(DeploymentIntent.CREATED, DeploymentIntent.CREATE)));

    exporters
        .get(1)
        .onConfigure(
            withFilter(
                Collections.singletonList(RecordType.EVENT),
                Arrays.asList(ValueType.DEPLOYMENT, ValueType.JOB),
                Arrays.asList(
                    DeploymentIntent.CREATED, DeploymentIntent.CREATE, JobIntent.CREATED)));

    startExporterDirector(exporterDescriptors);

    // when
    final long deploymentCommand =
        rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    final long deploymentEvent = rule.writeEvent(DeploymentIntent.CREATED, new DeploymentRecord());
    rule.writeEvent(IncidentIntent.CREATED, new IncidentRecord());
    final long jobEvent = rule.writeEvent(JobIntent.CREATED, new JobRecord());

    // then
    waitUntil(() -> exporters.get(1).getExportedRecords().size() == 2);

    assertThat(exporters.get(0).getExportedRecords())
        .extracting(Record::getPosition)
        .hasSize(2)
        .contains(deploymentCommand, deploymentEvent);
    assertThat(exporters.get(1).getExportedRecords())
        .extracting(Record::getPosition)
        .hasSize(2)
        .contains(deploymentEvent, jobEvent);
  }

  @Test
  public void shouldNotExportSkipRecordsFilter() {
    // given
    exporters
        .get(1)
        .onConfigure(withFilter(List.of(RecordType.COMMAND), List.of(ValueType.DEPLOYMENT)));

    rule.withPositionsToSkipFilter(SkipPositionsFilter.of(Set.of(1L)));
    startExporterDirector(exporterDescriptors);

    // when
    rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());

    // then
    Awaitility.await("filteringExporter has exported only the second record")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(exporters.get(1).getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(2L));
  }

  @Test
  public void shouldOnlyExportRecordsCoveredByCommonBackup() {
    // given
    final var backedUpPosition = new AtomicReference<OptionalLong>(OptionalLong.empty());
    rule.withExporterDirectorContextConfigurator(
        ctx ->
            ctx.backedUpPositionPollInterval(Duration.ofMillis(10))
                .backedUpPositionSource(
                    () -> CompletableFuture.completedFuture(backedUpPosition.get())));
    startExporterDirector(exporterDescriptors);
    final long first = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    final long second = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    final long third = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());

    // when
    backedUpPosition.set(OptionalLong.of(second));

    // then
    Awaitility.await("exporter has exported records up to the backed-up position")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(exporters.get(0).getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(first, second));

    // when the partitions disagree for a while, the director keeps the previous position
    backedUpPosition.set(OptionalLong.empty());

    // then
    Awaitility.await("exporter does not export beyond the backed-up position")
        .during(Duration.ofMillis(500))
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(exporters.get(0).getExportedRecords()).hasSize(2));

    // when
    backedUpPosition.set(OptionalLong.of(third));

    // then
    Awaitility.await("exporter continues once a newer backup is common to all partitions")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(exporters.get(0).getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(first, second, third));
  }

  @Test
  public void shouldNotExportWithoutBackedUpPosition() {
    // given
    rule.withExporterDirectorContextConfigurator(
        ctx ->
            ctx.backedUpPositionPollInterval(Duration.ofMillis(10))
                .backedUpPositionSource(
                    () -> CompletableFuture.completedFuture(OptionalLong.of(-1))));
    startExporterDirector(exporterDescriptors);

    // when
    rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());

    // then
    Awaitility.await("exporter does not export records that are not backed up")
        .during(Duration.ofMillis(500))
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(exporters.get(0).getExportedRecords()).isEmpty());
  }

  @Test
  public void shouldNotExportBeforeFirstBackupIsConfirmed() {
    // given
    rule.withExporterDirectorContextConfigurator(
        ctx ->
            ctx.backedUpPositionPollInterval(Duration.ofMillis(10))
                .backedUpPositionSource(
                    () -> CompletableFuture.completedFuture(OptionalLong.empty())));
    startExporterDirector(exporterDescriptors);

    // when
    rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());

    // then
    Awaitility.await("exporter does not export while backed-up position is unknown")
        .during(Duration.ofMillis(500))
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(exporters.get(0).getExportedRecords()).isEmpty());
  }

  @Test
  public void shouldGateSkippedRecordsBehindBackedUpPosition() {
    // given both exporters only accept deployment commands, so incident events are skipped
    exporters.forEach(
        e ->
            e.onConfigure(withFilter(List.of(RecordType.COMMAND), List.of(ValueType.DEPLOYMENT)))
                .shouldAutoUpdatePosition(true));
    final var backedUpPosition = new AtomicReference<>(OptionalLong.of(-1));
    rule.withExporterDirectorContextConfigurator(
        ctx ->
            ctx.backedUpPositionPollInterval(Duration.ofMillis(10))
                .backedUpPositionSource(
                    () -> CompletableFuture.completedFuture(backedUpPosition.get())));
    startExporterDirector(exporterDescriptors);
    final ExportersState state = rule.getExportersState();

    final long first = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    final long skipped = rule.writeEvent(IncidentIntent.CREATED, new IncidentRecord());
    final long third = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());

    // when only the first record is backed up
    backedUpPosition.set(OptionalLong.of(first));

    // then the first record is exported, while the skipped record does not advance exporter state
    Awaitility.await("exporters have exported and acknowledged the first record")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              assertThat(exporters.get(0).getExportedRecords())
                  .extracting(Record::getPosition)
                  .containsExactly(first);
              assertThat(state.getPosition(EXPORTER_ID_1)).isEqualTo(first);
              assertThat(state.getPosition(EXPORTER_ID_2)).isEqualTo(first);
            });
    Awaitility.await("skipped record beyond backed-up position does not advance exporter position")
        .during(Duration.ofMillis(500))
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              assertThat(state.getPosition(EXPORTER_ID_1)).isEqualTo(first);
              assertThat(state.getPosition(EXPORTER_ID_2)).isEqualTo(first);
            });

    // when the skipped record is backed up
    backedUpPosition.set(OptionalLong.of(skipped));

    // then the skipped record advances exporter state while the third record stays gated
    Awaitility.await("skipped record advances exporter state once backed up")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              assertThat(state.getPosition(EXPORTER_ID_1)).isEqualTo(skipped);
              assertThat(state.getPosition(EXPORTER_ID_2)).isEqualTo(skipped);
            });
    assertThat(exporters.get(0).getExportedRecords())
        .extracting(Record::getPosition)
        .containsExactly(first);

    // when the third record is backed up
    backedUpPosition.set(OptionalLong.of(third));

    // then
    Awaitility.await("third record is exported once backed up")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(exporters.get(0).getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(first, third));
  }

  @Test
  public void shouldStopExportingBeyondLoweredBackedUpPosition() {
    // given a paused director that first observes a higher backed-up position
    final var backedUpPosition = new AtomicReference<>(OptionalLong.empty());
    final var pollCount = new AtomicInteger();
    rule.withExporterDirectorContextConfigurator(
        ctx ->
            ctx.backedUpPositionPollInterval(Duration.ofMillis(10))
                .backedUpPositionSource(
                    () -> {
                      pollCount.incrementAndGet();
                      return CompletableFuture.completedFuture(backedUpPosition.get());
                    }));
    rule.startExporterDirector(exporterDescriptors, ExporterPhase.PAUSED);

    final long first = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    final long third = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());

    backedUpPosition.set(OptionalLong.of(third));
    final int pollsAfterHigh = pollCount.get();
    Awaitility.await("director has polled the higher backed-up position")
        .atMost(Duration.ofSeconds(5))
        .until(() -> pollCount.get() >= pollsAfterHigh + 2);

    // when the latest backup is deleted and the backed-up position drops to the first record
    backedUpPosition.set(OptionalLong.of(first));
    final int pollsAfterDrop = pollCount.get();
    Awaitility.await("director has polled the lowered backed-up position")
        .atMost(Duration.ofSeconds(5))
        .until(() -> pollCount.get() >= pollsAfterDrop + 2);

    rule.getDirector().resumeExporting().join();

    // then only the first record is exported, never records beyond the lowered boundary
    Awaitility.await("exporter exports up to the lowered backed-up position")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(exporters.get(0).getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(first));
    Awaitility.await("exporter stops at the lowered backed-up position")
        .during(Duration.ofMillis(500))
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(exporters.get(0).getExportedRecords()).hasSize(1));
  }

  @Test
  public void shouldRecoverFromBackedUpPositionPollFailures() {
    // given the source fails synchronously once, then asynchronously once, then succeeds
    final var attempt = new AtomicInteger();
    final var targetPosition = new AtomicLong(-1);
    rule.withExporterDirectorContextConfigurator(
        ctx ->
            ctx.backedUpPositionPollInterval(Duration.ofMillis(10))
                .backedUpPositionSource(
                    () -> {
                      final int n = attempt.incrementAndGet();
                      if (n == 1) {
                        throw new RuntimeException("sync failure");
                      }
                      if (n == 2) {
                        return CompletableFuture.failedFuture(
                            new RuntimeException("async failure"));
                      }
                      return CompletableFuture.completedFuture(
                          OptionalLong.of(targetPosition.get()));
                    }));
    startExporterDirector(exporterDescriptors);

    // when
    final long first = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    targetPosition.set(first);

    // then polling recovers and exports the record
    Awaitility.await("exporter recovers after transient poll failures")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(exporters.get(0).getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(first));
  }

  @Test
  public void shouldResetBackedUpPositionWhenBecomingIdle() {
    // given
    final var nextPoll =
        new AtomicReference<CompletableFuture<OptionalLong>>(
            CompletableFuture.completedFuture(OptionalLong.empty()));
    rule.withExporterDirectorContextConfigurator(
        ctx ->
            ctx.backedUpPositionPollInterval(Duration.ofMillis(10))
                .backedUpPositionSource(nextPoll::get));
    startExporterDirector(exporterDescriptors);

    final long first = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    final long second = rule.writeCommand(DeploymentIntent.CREATE, new DeploymentRecord());
    nextPoll.set(CompletableFuture.completedFuture(OptionalLong.of(second)));
    Awaitility.await("exporters export initial records")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(exporters.get(0).getExportedRecords()).hasSize(2));

    // when all exporters are removed (director goes idle), then a new exporter is enabled before
    // the fresh backup poll completes
    rule.getDirector().removeExporter(EXPORTER_ID_1).join();
    rule.getDirector().removeExporter(EXPORTER_ID_2).join();

    final var pendingFreshPoll = new CompletableFuture<OptionalLong>();
    nextPoll.set(pendingFreshPoll);

    final var newExporter = spy(new ControlledTestExporter());
    final var newDescriptor =
        spy(new ExporterDescriptor("exporter-3", newExporter.getClass(), Map.of()));
    doAnswer(c -> newExporter).when(newDescriptor).newInstance();
    rule.getDirector()
        .enableExporter("exporter-3", new ExporterInitializationInfo(0, null), newDescriptor)
        .join();

    // then the stale backed-up position from before idle is NOT used
    Awaitility.await("new exporter waits for fresh backed-up position poll")
        .during(Duration.ofMillis(500))
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(newExporter.getExportedRecords()).isEmpty());

    // when the fresh poll completes with the first record only
    pendingFreshPoll.complete(OptionalLong.of(first));

    // then only the first record is exported
    Awaitility.await("new exporter exports up to fresh backed-up position")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(newExporter.getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(first));
  }

  @Test
  public void shouldRetryExportingOnException() {
    // given
    final AtomicLong failCount = new AtomicLong(3);
    exporters
        .get(0)
        .onExport(
            e -> {
              if (failCount.getAndDecrement() > 0) {
                throw new RuntimeException("Export failed (expected)");
              }
            });

    startExporterDirector(exporterDescriptors);

    // when
    final long eventPosition1 = writeEvent();
    final long eventPosition2 = writeEvent();

    // then
    doRepeatedly(() -> rule.getClock().addTime(Duration.ofSeconds(1)))
        .until(r -> failCount.get() <= -2);

    Awaitility.await("Exporter %s has exported all records".formatted(EXPORTER_ID_1))
        .untilAsserted(
            () ->
                assertThat(exporters.get(0).getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(eventPosition1, eventPosition2));
    Awaitility.await("Exporter %s has exported all records".formatted(EXPORTER_ID_2))
        .untilAsserted(
            () ->
                assertThat(exporters.get(1).getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(eventPosition1, eventPosition2));
  }

  @Test
  public void shouldNotRetryExportingOnDeserializationException() {
    // given
    final var recordExporterRef = new AtomicReference<RecordExporter>();
    rule.startExporterDirector(
        exporterDescriptors,
        ExporterPhase.EXPORTING,
        recordExporter -> failingRecordExporter(recordExporter, recordExporterRef));
    Awaitility.await("exporter director has started")
        .untilAsserted(() -> assertThat(recordExporterRef.get()).isNotNull());
    final var recordExporter = recordExporterRef.get();
    doThrow(new RuntimeException("deserialization exception")).when(recordExporter).wrap(any());

    // when
    final long eventPosition1 = writeEvent();

    // then
    verify(recordExporter, timeout(10000))
        .wrap(argThat(evt -> evt.getPosition() == eventPosition1));
    verifyNoMoreInteractions(recordExporter);
    Awaitility.await("Until director is unhealthy")
        .untilAsserted(
            () ->
                assertThat(rule.getDirector().getHealthReport().status())
                    .isEqualTo(HealthStatus.DEAD));
    assertThat(rule.getDirector().getPhase())
        .succeedsWithin(Duration.ofSeconds(5))
        .satisfies(phase -> assertThat(phase).isEqualTo(ExporterPhase.CLOSED));
  }

  @Test
  public void shouldExecuteScheduledTask() throws Exception {
    // given
    final CountDownLatch timerTriggerLatch = new CountDownLatch(1);
    final CountDownLatch timerScheduledLatch = new CountDownLatch(1);
    final Duration delay = Duration.ofSeconds(10);

    exporters
        .get(0)
        .onExport(
            r -> {
              exporters
                  .get(0)
                  .getController()
                  .scheduleCancellableTask(delay, timerTriggerLatch::countDown);
              timerScheduledLatch.countDown();
            });

    // when
    startExporterDirector(exporterDescriptors);

    writeEvent();

    assertThat(timerScheduledLatch.await(5, TimeUnit.SECONDS)).isTrue();

    rule.getClock().addTime(delay);

    // then
    assertThat(timerTriggerLatch.await(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  public void shouldExecuteScheduledCancellableTask() throws InterruptedException {
    // given
    final CountDownLatch timerTriggerLatch = new CountDownLatch(1);
    final CountDownLatch timerScheduledLatch = new CountDownLatch(1);
    final Duration delay = Duration.ofSeconds(10);

    final ControlledTestExporter exporter = exporters.get(0);
    exporter.onExport(
        r -> {
          exporter.getController().scheduleCancellableTask(delay, timerTriggerLatch::countDown);
          timerScheduledLatch.countDown();
        });

    // when
    startExporterDirector(exporterDescriptors);

    writeEvent();

    assertThat(timerScheduledLatch.await(5, TimeUnit.SECONDS)).isTrue();

    rule.getClock().addTime(delay);

    // then
    assertThat(timerTriggerLatch.await(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  public void shouldCancelScheduledCancellableTask() throws InterruptedException {
    // given
    final CountDownLatch timerScheduledLatch = new CountDownLatch(1);
    final CountDownLatch timerTriggerLatch = new CountDownLatch(1);
    final Duration delay = Duration.ofSeconds(10);

    final var exporter = exporters.get(0);
    final var shouldBeNotModifiedVariable = new AtomicLong(0);
    exporter.onExport(
        r -> {
          final var taskToCancel =
              exporter
                  .getController()
                  .scheduleCancellableTask(delay, () -> shouldBeNotModifiedVariable.set(1));
          exporter.getController().scheduleCancellableTask(delay, timerTriggerLatch::countDown);
          taskToCancel.cancel();
          timerScheduledLatch.countDown();
        });

    // when
    startExporterDirector(exporterDescriptors);

    writeEvent();

    assertThat(timerScheduledLatch.await(5, TimeUnit.SECONDS)).isTrue();

    rule.getClock().addTime(delay);

    // then
    assertThat(timerTriggerLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(shouldBeNotModifiedVariable.get()).isZero();
  }

  @Test
  public void shouldRecoverPositionsFromState() throws Exception {
    // given
    startExporterDirector(exporterDescriptors);

    final long eventPosition1 = writeEvent();
    final long eventPosition2 = writeEvent();

    waitUntil(() -> exporters.get(0).getExportedRecords().size() == 2);
    waitUntil(() -> exporters.get(1).getExportedRecords().size() == 2);

    exporters.get(0).getController().updateLastExportedRecordPosition(eventPosition2);
    exporters.get(1).getController().updateLastExportedRecordPosition(eventPosition1);

    rule.closeExporterDirector();
    exporters.get(0).getExportedRecords().clear();
    exporters.get(1).getExportedRecords().clear();

    // then
    startExporterDirector(exporterDescriptors);

    // then
    waitUntil(() -> exporters.get(1).getExportedRecords().size() >= 1);
    assertThat(exporters.get(0).getExportedRecords()).isEmpty();
    assertThat(exporters.get(1).getExportedRecords())
        .extracting(Record::getPosition)
        .hasSize(1)
        .contains(eventPosition2);
  }

  @Test
  public void shouldRecoverMetadataFromState() throws Exception {
    // given
    startExporterDirector(exporterDescriptors);

    final long eventPosition1 = writeEvent();
    final long eventPosition2 = writeEvent();
    final var exporterMetadata1 = "e1".getBytes();
    final var exporterMetadata2 = "e2".getBytes();

    Awaitility.await("wait until the exporters read the records")
        .until(
            () ->
                exporters.get(0).getExportedRecords().size() == 2
                    && exporters.get(1).getExportedRecords().size() == 2);

    exporters
        .get(0)
        .getController()
        .updateLastExportedRecordPosition(eventPosition2, exporterMetadata1);
    exporters
        .get(1)
        .getController()
        .updateLastExportedRecordPosition(eventPosition1, exporterMetadata2);

    rule.closeExporterDirector();
    exporters.get(0).getExportedRecords().clear();
    exporters.get(1).getExportedRecords().clear();

    // then
    startExporterDirector(exporterDescriptors);
    Awaitility.await("wait until the exporters are opened")
        .until(() -> exporters.get(1).getExportedRecords().size() >= 1);

    // then
    assertThat(exporters.get(0).getController().readMetadata()).hasValue(exporterMetadata1);
    assertThat(exporters.get(1).getController().readMetadata()).hasValue(exporterMetadata2);
  }

  @Test
  public void shouldNotUpdatePositionToSmallerValue() throws Exception {
    // given
    final CountDownLatch latch = new CountDownLatch(1);
    final var controlledTestExporter = exporters.get(0);
    controlledTestExporter.onOpen(c -> latch.countDown());
    startExporterDirector(exporterDescriptors);
    latch.await();
    exporters.get(0).getController().updateLastExportedRecordPosition(1);
    final var firstPosition =
        Awaitility.await()
            .until(() -> rule.getExportersState().getPosition("exporter-1"), pos -> pos > -1);

    // when
    exporters.get(0).getController().updateLastExportedRecordPosition(-1);

    // then
    final var secondPosition = rule.getExportersState().getPosition("exporter-1");
    assertThat(secondPosition).isEqualTo(firstPosition);
  }

  @Test
  public void shouldUpdateLastExportedPositionOnClose() throws Exception {
    // given
    startExporterDirector(exporterDescriptors);

    final long eventPosition1 = writeEvent();
    final long eventPosition2 = writeEvent();

    waitUntil(() -> exporters.get(0).getExportedRecords().size() == 2);
    waitUntil(() -> exporters.get(1).getExportedRecords().size() == 2);

    exporters
        .get(0)
        .onClose(
            () ->
                exporters.get(0).getController().updateLastExportedRecordPosition(eventPosition1));

    // when
    rule.closeExporterDirector();
    exporters.get(0).getExportedRecords().clear();
    exporters.get(1).getExportedRecords().clear();

    startExporterDirector(exporterDescriptors);

    // then
    waitUntil(() -> exporters.get(1).getExportedRecords().size() >= 2);
    assertThat(exporters.get(0).getExportedRecords())
        .extracting(Record::getPosition)
        .hasSize(1)
        .contains(eventPosition2);
    assertThat(exporters.get(1).getExportedRecords())
        .extracting(Record::getPosition)
        .hasSize(2)
        .contains(eventPosition1, eventPosition2);
  }

  @Test
  public void shouldRemoveExporterFromState() throws Exception {
    // given
    startExporterDirector(exporterDescriptors);

    final long eventPosition = writeEvent();
    waitUntil(() -> exporters.get(0).getExportedRecords().size() == 1);
    waitUntil(() -> exporters.get(1).getExportedRecords().size() == 1);

    exporters.get(0).getController().updateLastExportedRecordPosition(eventPosition);
    exporters.get(1).getController().updateLastExportedRecordPosition(eventPosition);

    rule.closeExporterDirector();

    // when
    startExporterDirector(Collections.singletonList(exporterDescriptors.get(0)));

    verify(exporters.get(0), TIMEOUT.times(2)).open(any());

    // then
    final ExportersState exportersState = rule.getExportersState();
    assertThat(exportersState.getPosition(EXPORTER_ID_1)).isEqualTo(eventPosition);
    waitUntil(() -> exportersState.getPosition(EXPORTER_ID_2) == -1);
  }

  @Test
  public void shouldRecoverFromStartWithNonUpdatingExporter() throws Exception {
    // given
    startExporterDirector(exporterDescriptors);
    final long eventPosition = writeEvent();

    waitUntil(() -> exporters.get(0).getExportedRecords().size() == 1);
    waitUntil(() -> exporters.get(1).getExportedRecords().size() == 1);

    exporters.get(1).getController().updateLastExportedRecordPosition(eventPosition);

    // when
    rule.closeExporterDirector();
    exporters.get(0).getExportedRecords().clear();
    exporters.get(1).getExportedRecords().clear();
    startExporterDirector(exporterDescriptors);

    // then
    waitUntil(() -> exporters.get(0).getExportedRecords().size() >= 1);
    assertThat(exporters.get(0).getExportedRecords())
        .extracting(Record::getPosition)
        .containsExactly(eventPosition);
    assertThat(exporters.get(1).getExportedRecords()).isEmpty();
  }

  @Test
  public void shouldStartContainersSoftPaused() {
    // All containers of an exporter should be initialized as soft paused if this is also
    // the exporter director phase on initialization. This is to prevent that the
    // that exporter containers can start to update the exported position before the exporter
    // director is ready. When soft paused new events are exported the position should not update.

    // when
    rule.startExporterDirector(exporterDescriptors, ExporterPhase.SOFT_PAUSED);

    writeEvent();
    writeEvent();

    exporters.get(0).shouldAutoUpdatePosition(true);
    exporters.get(1).shouldAutoUpdatePosition(true);

    waitUntil(() -> exporters.get(0).getExportedRecords().size() == 2);
    waitUntil(() -> exporters.get(1).getExportedRecords().size() == 2);

    // then the position will not be updated.
    assertThat(rule.getExportersState().getPosition(EXPORTER_ID_1)).isEqualTo(-1);
    assertThat(rule.getExportersState().getPosition(EXPORTER_ID_2)).isEqualTo(-1);
  }

  @Test
  public void shouldReplayRecordsFromRequestedPositionOnward() throws Exception {
    // given - write and export 4 events
    rule.startExporterDirector(exporterDescriptors);

    final long eventPosition1 = writeEvent();
    final long eventPosition2 = writeEvent();
    final long eventPosition3 = writeEvent();
    final long eventPosition4 = writeEvent();

    waitUntil(() -> exporters.get(0).getExportedRecords().size() == 4);

    exporters.get(0).getController().updateLastExportedRecordPosition(eventPosition4);
    exporters.get(1).getController().updateLastExportedRecordPosition(eventPosition4);

    rule.closeExporterDirector();
    exporters.get(0).getExportedRecords().clear();
    exporters.get(1).getExportedRecords().clear();
    final var replayAccepted = new AtomicBoolean(false);

    // Simulate: exporter 0's DB was restored to eventPosition2 — records 3 and 4 are missing
    exporters
        .getFirst()
        .onOpen(controller -> replayAccepted.set(controller.requestReplay(eventPosition2)))
        .shouldAutoUpdatePosition(true);
    exporters.get(1).shouldAutoUpdatePosition(true);

    // when
    rule.startExporterDirector(exporterDescriptors);

    // then - only records 3 and 4 are re-exported; records 1 and 2 must NOT appear
    Awaitility.await("exporter 0 re-exports exactly the missing records")
        .atMost(Duration.ofSeconds(10))
        .until(() -> exporters.get(0).getExportedRecords().size() >= 2);

    assertThat(replayAccepted.get()).isTrue();
    assertThat(exporters.get(0).getExportedRecords())
        .extracting(Record::getPosition)
        .containsExactlyInAnyOrder(eventPosition3, eventPosition4)
        .doesNotContain(eventPosition1, eventPosition2);

    // exporter 1 should not re-export anything
    assertThat(exporters.get(1).getExportedRecords()).isEmpty();
  }

  @Test
  public void shouldReplayAndRedeliverGapRecordsWhenReopenedDuringExporting() throws Exception {
    // given - write and export 4 events; both exporters auto-acknowledge their position after
    // each export, exactly like a real exporter that updates its position per record
    final long eventPosition1 = writeEvent();
    final long eventPosition2 = writeEvent();
    final long eventPosition3 = writeEvent();
    final long eventPosition4 = writeEvent();

    final var openCount = new AtomicInteger(0);
    final var replayAccepted = new AtomicBoolean(false);
    final var shouldThrow = new AtomicBoolean(false);

    exporters
        .getFirst()
        .onOpen(
            controller -> {
              if (openCount.incrementAndGet() > 1) {
                // Simulate: exporter 0 detected a position mismatch and is re-syncing from
                // eventPosition2, i.e. records 3 and 4 were never durably persisted downstream.
                replayAccepted.set(controller.requestReplay(eventPosition2));
              }
            })
        .onExport(
            r -> {
              if (shouldThrow.compareAndSet(true, false)) {
                throw new ExporterException(
                    "position mismatch", ExporterException.Compensation.REOPEN);
              }
            })
        .shouldAutoUpdatePosition(true);
    exporters.get(1).shouldAutoUpdatePosition(true);

    rule.startExporterDirector(exporterDescriptors);
    waitUntil(() -> exporters.getFirst().getExportedRecords().size() == 4);

    // when - simulate the downstream storage falling behind: records 3 and 4 were never really
    // persisted (clear them here), then trigger a REOPEN on the next record
    exporters.getFirst().getExportedRecords().clear();
    shouldThrow.set(true);
    final long eventPosition5 = writeEvent();

    // then - reopen is triggered, replay from eventPosition2 is accepted, and the record that
    // triggered the REOPEN is abandoned (not retried immediately) so the rewound log redelivers
    // records 3, 4 and 5 in order - proving no record is leapfrogged/skipped by an immediate retry
    Awaitility.await("gap records are redelivered in order after a mid-run replay")
        .atMost(Duration.ofSeconds(10))
        .until(() -> exporters.getFirst().getExportedRecords().size() >= 3);

    assertThat(replayAccepted.get()).isTrue();
    assertThat(openCount.get())
        .describedAs("exporter was opened twice: once on startup, once on reopen")
        .isEqualTo(2);
    assertThat(exporters.getFirst().getExportedRecords())
        .extracting(Record::getPosition)
        .containsExactly(eventPosition3, eventPosition4, eventPosition5);

    // exporter 1 never requested replay; its own progress is unaffected by exporter 0's rewind
    Awaitility.await("exporter 1 exports the new record")
        .atMost(Duration.ofSeconds(10))
        .until(() -> exporters.get(1).getExportedRecords().size() == 5);
    assertThat(exporters.get(1).getExportedRecords())
        .extracting(Record::getPosition)
        .containsExactly(
            eventPosition1, eventPosition2, eventPosition3, eventPosition4, eventPosition5);
  }

  @Test
  public void shouldReplayFromTheEarliestPositionRequestedBeforeReadingResumes() throws Exception {
    // given
    exporters.forEach(exporter -> exporter.shouldAutoUpdatePosition(true));
    rule.startExporterDirector(exporterDescriptors);
    final long first = writeEvent();
    final long second = writeEvent();
    final long third = writeEvent();
    waitUntil(
        () ->
            rule.getExportersState().getPosition(EXPORTER_ID_1) == third
                && rule.getExportersState().getPosition(EXPORTER_ID_2) == third);
    rule.closeExporterDirector();
    exporters.forEach(exporter -> exporter.getExportedRecords().clear());
    exporters.getFirst().onOpen(controller -> controller.requestReplay(first));
    exporters.get(1).onOpen(controller -> controller.requestReplay(second));

    // when
    rule.startExporterDirector(exporterDescriptors);

    // then
    Awaitility.await()
        .untilAsserted(
            () -> {
              assertThat(exporters.getFirst().getExportedRecords())
                  .extracting(Record::getPosition)
                  .containsExactly(second, third);
              assertThat(exporters.get(1).getExportedRecords())
                  .extracting(Record::getPosition)
                  .containsExactly(third);
            });
  }

  @Test
  public void shouldPauseAllExportersUntilTheReplacementOpens() {
    // given
    exporters.forEach(exporter -> exporter.shouldAutoUpdatePosition(true));
    rule.startExporterDirector(exporterDescriptors);
    final var attempts = new AtomicInteger();
    final var ready = new AtomicBoolean();
    final var replacement =
        new ControlledTestExporter()
            .shouldAutoUpdatePosition(true)
            .onOpen(
                controller -> {
                  attempts.incrementAndGet();
                  if (!ready.get()) {
                    throw new IllegalStateException("not ready");
                  }
                });
    final var descriptor =
        spy(new ExporterDescriptor(EXPORTER_ID_2, ControlledTestExporter.class, Map.of()));
    doAnswer(c -> replacement).when(descriptor).newInstance();
    rule.getDirector().restartExporter(EXPORTER_ID_2, descriptor).join();
    waitUntil(() -> attempts.get() > 0);

    // when
    final long position = writeEvent();
    doRepeatedly(() -> rule.getClock().addTime(Duration.ofSeconds(1)))
        .until(ignored -> attempts.get() >= 3);

    // then
    assertThat(exporters.getFirst().getExportedRecords()).isEmpty();
    ready.set(true);
    doRepeatedly(() -> rule.getClock().addTime(Duration.ofSeconds(1)))
        .until(
            ignored ->
                rule.getExportersState().getPosition(EXPORTER_ID_1) == position
                    && rule.getExportersState().getPosition(EXPORTER_ID_2) == position);
  }

  @Test
  public void shouldReplayToTheRestartedExporterAnExporterThatAcknowledgedNothing() {
    // given
    exporters.getFirst().shouldAutoUpdatePosition(false);
    exporters.get(1).shouldAutoUpdatePosition(true);
    rule.startExporterDirector(exporterDescriptors);
    final long eventPosition1 = writeEvent();
    final long eventPosition2 = writeEvent();
    waitUntil(() -> exporters.getFirst().getExportedRecords().size() == 2);
    waitUntil(() -> rule.getExportersState().getPosition(EXPORTER_ID_2) == eventPosition2);
    final var restarted = new ControlledTestExporter().shouldAutoUpdatePosition(false);
    final var descriptor =
        spy(new ExporterDescriptor(EXPORTER_ID_1, ControlledTestExporter.class, Map.of("x", 2)));
    doAnswer(c -> restarted).when(descriptor).newInstance();

    // when
    rule.getDirector().restartExporter(EXPORTER_ID_1, descriptor).join();
    final long eventPosition3 = writeEvent();

    // then
    Awaitility.await("the restarted exporter gets every record again")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () ->
                assertThat(restarted.getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(eventPosition1, eventPosition2, eventPosition3));
    Awaitility.await("the other exporter keeps exporting")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () ->
                assertThat(exporters.get(1).getExportedRecords())
                    .extracting(Record::getPosition)
                    .containsExactly(eventPosition1, eventPosition2, eventPosition3));
  }

  @Test
  public void shouldRejectReplayRequestWhenRequestedPositionDoesNotExist() throws Exception {
    // given - write and export 2 events
    rule.startExporterDirector(exporterDescriptors);

    final long eventPosition1 = writeEvent();
    final long eventPosition2 = writeEvent();

    waitUntil(() -> exporters.get(0).getExportedRecords().size() == 2);

    exporters.get(0).getController().updateLastExportedRecordPosition(eventPosition2);
    exporters.get(1).getController().updateLastExportedRecordPosition(eventPosition2);

    rule.closeExporterDirector();
    exporters.get(0).getExportedRecords().clear();
    exporters.get(1).getExportedRecords().clear();
    final var replayAccepted = new AtomicBoolean(true);

    // Request replay from a position which is not present in the log; seek should fail.
    exporters
        .get(0)
        .onOpen(controller -> replayAccepted.set(controller.requestReplay(eventPosition2 + 1)))
        .shouldAutoUpdatePosition(true);
    exporters.get(1).shouldAutoUpdatePosition(true);

    // when
    rule.startExporterDirector(exporterDescriptors);

    // then
    Awaitility.await("replay request is rejected")
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(replayAccepted.get()).isFalse());

    Awaitility.await("no records are replayed after rejected request")
        .during(Duration.ofSeconds(1))
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(
            () -> {
              assertThat(exporters.get(0).getExportedRecords()).isEmpty();
              assertThat(exporters.get(1).getExportedRecords()).isEmpty();
            });
  }

  @Test
  public void shouldReopenExporterAndContinueExportingAfterReopenCompensation() {
    // given
    final ControlledTestExporter exporter0 = exporters.get(0);

    final AtomicInteger openCount = new AtomicInteger(0);
    final AtomicBoolean wasClosed = new AtomicBoolean(false);
    final AtomicBoolean shouldThrow = new AtomicBoolean(false);

    exporter0
        .onOpen(controller -> openCount.incrementAndGet())
        .onClose(() -> wasClosed.set(true))
        .onExport(
            record -> {
              if (shouldThrow.compareAndSet(true, false)) {
                throw new ExporterException(
                    "position mismatch", ExporterException.Compensation.REOPEN);
              }
            })
        .shouldAutoUpdatePosition(true);
    exporters.get(1).shouldAutoUpdatePosition(true);

    startExporterDirector(exporterDescriptors);

    // when — export one record successfully, then trigger a REOPEN exception on the next
    final long eventPosition1 = writeEvent();
    waitUntil(() -> exporter0.getExportedRecords().size() >= 1);

    shouldThrow.set(true);
    final long eventPosition2 = writeEvent();
    final long eventPosition3 = writeEvent();

    // then — advance the clock to drive back-off retries and wait for all records to appear
    doRepeatedly(() -> rule.getClock().addTime(Duration.ofSeconds(1)))
        .until(
            r ->
                exporter0.getExportedRecords().stream()
                    .map(Record::getPosition)
                    .anyMatch(pos -> pos == eventPosition3));

    assertThat(wasClosed.get())
        .describedAs("exporter was closed as part of REOPEN compensation")
        .isTrue();
    assertThat(openCount.get())
        .describedAs("exporter was opened twice: once on startup, once on reopen")
        .isEqualTo(2);
    assertThat(exporter0.getExportedRecords())
        .extracting(Record::getPosition)
        .containsExactly(eventPosition1, eventPosition2, eventPosition3);
  }

  @Test
  public void shouldReopenExporterWhenScheduledTaskRequestsReopen() {
    // given
    final ControlledTestExporter exporter0 = exporters.get(0);
    final AtomicInteger openCount = new AtomicInteger(0);
    final AtomicBoolean wasClosed = new AtomicBoolean(false);

    exporter0
        .onOpen(
            controller -> {
              if (openCount.incrementAndGet() == 1) {
                controller.scheduleCancellableTask(
                    Duration.ofSeconds(1),
                    () -> {
                      throw new ExporterException(
                          "position mismatch", ExporterException.Compensation.REOPEN);
                    });
              }
            })
        .onClose(() -> wasClosed.set(true))
        .shouldAutoUpdatePosition(true);
    exporters.get(1).shouldAutoUpdatePosition(true);

    startExporterDirector(exporterDescriptors);

    // when
    doRepeatedly(() -> rule.getClock().addTime(Duration.ofSeconds(1)))
        .until(r -> openCount.get() == 2);

    // then
    assertThat(wasClosed.get())
        .describedAs("exporter was closed as part of REOPEN compensation")
        .isTrue();
    final long eventPosition = writeEvent();
    waitUntil(
        () ->
            exporter0.getExportedRecords().stream()
                .anyMatch(r -> r.getPosition() == eventPosition));
  }

  @Test
  public void shouldRetryFailedReopenFromScheduledTaskWithoutNewRecords() {
    // given - write and export 4 events
    writeEvent();
    final long eventPosition2 = writeEvent();
    final long eventPosition3 = writeEvent();
    final long eventPosition4 = writeEvent();

    final ControlledTestExporter exporter0 = exporters.get(0);
    final AtomicInteger openCount = new AtomicInteger(0);
    final AtomicBoolean scheduleReopen = new AtomicBoolean(false);
    final AtomicReference<Controller> controllerRef = new AtomicReference<>();

    exporter0
        .onOpen(
            controller -> {
              controllerRef.set(controller);
              final int count = openCount.incrementAndGet();
              if (count == 2) {
                throw new RuntimeException("expected failure, the database is unavailable");
              }
              if (count > 2) {
                controller.requestReplay(eventPosition2);
              }
            })
        .onExport(
            record -> {
              if (scheduleReopen.compareAndSet(true, false)) {
                controllerRef
                    .get()
                    .scheduleCancellableTask(
                        Duration.ofSeconds(1),
                        () -> {
                          throw new ExporterException(
                              "position mismatch", ExporterException.Compensation.REOPEN);
                        });
              }
            })
        .shouldAutoUpdatePosition(true);
    exporters.get(1).shouldAutoUpdatePosition(true);

    startExporterDirector(exporterDescriptors);
    waitUntil(() -> exporter0.getExportedRecords().size() == 4);
    scheduleReopen.set(true);
    final long eventPosition5 = writeEvent();
    waitUntil(() -> exporter0.getExportedRecords().size() == 5);
    exporter0.getExportedRecords().clear();

    // when - the first reopen from the scheduled task fails, and no new record is written
    doRepeatedly(() -> rule.getClock().addTime(Duration.ofSeconds(1)))
        .until(r -> exporter0.getExportedRecords().size() >= 3);

    // then - the reopen is retried, and the replay redelivers the records in order
    assertThat(openCount.get()).isEqualTo(3);
    assertThat(exporter0.getExportedRecords())
        .extracting(Record::getPosition)
        .containsExactly(eventPosition3, eventPosition4, eventPosition5);
  }

  @Test
  public void shouldReplayFromScheduledTaskReopenWithoutNewRecords() {
    // given - write and export 4 events
    writeEvent();
    final long eventPosition2 = writeEvent();
    final long eventPosition3 = writeEvent();
    final long eventPosition4 = writeEvent();

    final ControlledTestExporter exporter0 = exporters.get(0);
    final AtomicInteger openCount = new AtomicInteger(0);
    final AtomicBoolean scheduleReopen = new AtomicBoolean(false);
    final AtomicReference<Controller> controllerRef = new AtomicReference<>();

    exporter0
        .onOpen(
            controller -> {
              controllerRef.set(controller);
              if (openCount.incrementAndGet() > 1) {
                controller.requestReplay(eventPosition2);
              }
            })
        .onExport(
            record -> {
              if (scheduleReopen.compareAndSet(true, false)) {
                controllerRef
                    .get()
                    .scheduleCancellableTask(
                        Duration.ofSeconds(1),
                        () -> {
                          throw new ExporterException(
                              "position mismatch", ExporterException.Compensation.REOPEN);
                        });
              }
            })
        .shouldAutoUpdatePosition(true);
    exporters.get(1).shouldAutoUpdatePosition(true);

    startExporterDirector(exporterDescriptors);
    waitUntil(() -> exporter0.getExportedRecords().size() == 4);
    scheduleReopen.set(true);
    final long eventPosition5 = writeEvent();
    waitUntil(() -> exporter0.getExportedRecords().size() == 5);
    exporter0.getExportedRecords().clear();

    // when - the scheduled task reopens the exporter, which requests a replay, and no new record
    // is written
    doRepeatedly(() -> rule.getClock().addTime(Duration.ofSeconds(1)))
        .until(r -> exporter0.getExportedRecords().size() >= 3);

    // then
    assertThat(openCount.get()).isEqualTo(2);
    assertThat(exporter0.getExportedRecords())
        .extracting(Record::getPosition)
        .containsExactly(eventPosition3, eventPosition4, eventPosition5);
  }

  @Test
  public void shouldAbandonRetriedRecordWhenScheduledTaskReopenRequestsReplay() {
    // given - write and export 4 events
    writeEvent();
    final long eventPosition2 = writeEvent();
    final long eventPosition3 = writeEvent();
    final long eventPosition4 = writeEvent();

    final ControlledTestExporter exporter0 = exporters.get(0);
    final AtomicInteger openCount = new AtomicInteger(0);
    final AtomicBoolean failExport = new AtomicBoolean(false);
    final AtomicBoolean scheduleReopen = new AtomicBoolean(false);
    final AtomicReference<Controller> controllerRef = new AtomicReference<>();

    exporter0
        .onOpen(
            controller -> {
              controllerRef.set(controller);
              if (openCount.incrementAndGet() > 1) {
                failExport.set(false);
                controller.requestReplay(eventPosition2);
              }
            })
        .onExport(
            record -> {
              if (scheduleReopen.compareAndSet(true, false)) {
                controllerRef
                    .get()
                    .scheduleCancellableTask(
                        Duration.ofSeconds(1),
                        () -> {
                          throw new ExporterException(
                              "position mismatch", ExporterException.Compensation.REOPEN);
                        });
              }
              if (failExport.get()) {
                throw new RuntimeException("expected failure, the record is retried");
              }
            })
        .shouldAutoUpdatePosition(true);
    exporters.get(1).shouldAutoUpdatePosition(true);

    startExporterDirector(exporterDescriptors);
    waitUntil(() -> exporter0.getExportedRecords().size() == 4);
    exporter0.getExportedRecords().clear();

    // when - the next record fails and is retried, and while it is retried a scheduled task
    // reopens the exporter, which requests a replay from eventPosition2
    failExport.set(true);
    scheduleReopen.set(true);
    final long eventPosition5 = writeEvent();
    doRepeatedly(() -> rule.getClock().addTime(Duration.ofSeconds(1)))
        .until(r -> exporter0.getExportedRecords().size() >= 3);

    // then - the retried record is abandoned and redelivered in order after the replayed ones
    assertThat(openCount.get()).isEqualTo(2);
    assertThat(exporter0.getExportedRecords())
        .extracting(Record::getPosition)
        .containsExactly(eventPosition3, eventPosition4, eventPosition5);
  }

  @Test
  public void shouldReportExportingMigratedWhenNoExportersConfigured() {
    // given - no exporters registered at all
    startExporterDirector(Collections.emptyList());

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATED);
  }

  @Test
  public void shouldReportExportingMigratedWhenEveryExporterIsCaughtUpToLogHead() {
    // given - both exporters acknowledge the only record written
    startExporterDirector(exporterDescriptors);
    final long eventPosition = writeEvent();
    waitUntil(() -> exporters.get(0).getExportedRecords().size() == 1);
    waitUntil(() -> exporters.get(1).getExportedRecords().size() == 1);
    exporters.get(0).getController().updateLastExportedRecordPosition(eventPosition);
    exporters.get(1).getController().updateLastExportedRecordPosition(eventPosition);
    Awaitility.await("both exporters' positions are durably persisted")
        .untilAsserted(
            () -> {
              assertThat(rule.getExportersState().getPosition(EXPORTER_ID_1))
                  .isEqualTo(eventPosition);
              assertThat(rule.getExportersState().getPosition(EXPORTER_ID_2))
                  .isEqualTo(eventPosition);
            });

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then - nothing remains unexported at all, so trivially no old-version backlog either
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATED);
  }

  @Test
  public void shouldReportExportingMigratedWhenNextUnexportedRecordIsAlreadyOnTheCurrentVersion() {
    // given - a record on the current version is written but never acknowledged by either
    // exporter; only a PREVIOUS-version backlog counts, so this must still report MIGRATED
    startExporterDirector(exporterDescriptors);
    writeEvent();

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATED);
  }

  @Test
  public void
      shouldReportExportingMigrationInProgressWhenNextUnexportedRecordIsOnAPreviousVersion() {
    // given - a record stamped with a version one minor behind the one actually running is
    // written and never acknowledged
    startExporterDirector(exporterDescriptors);
    rule.writeEventWithBrokerVersion(
        DeploymentIntent.CREATED, new DeploymentRecord(), oneMinorBehindTheCurrentVersion());

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATION_IN_PROGRESS);
  }

  @Test
  public void shouldReportExportingMigrationUnknownWhenNextUnexportedRecordVersionIsIncompatible() {
    // given - a record stamped with a version far ahead of the one actually running (as if this
    // broker had been downgraded), never acknowledged
    startExporterDirector(exporterDescriptors);
    rule.writeEventWithBrokerVersion(
        DeploymentIntent.CREATED, new DeploymentRecord(), new VersionInfo(99, 0, 0));

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.UNKNOWN);
  }

  @Test
  public void
      shouldReportExportingMigrationInProgressWhenAPreviousVersionRecordIsQueuedBehindACurrentVersionRecord() {
    // given - the immediate next unexported record is already on the current version, but a
    // second one further back in the backlog is on a previous version (e.g. from a briefly
    // re-elected not-yet-upgraded broker); a single-record peek would have missed this entirely
    startExporterDirector(exporterDescriptors);
    writeEvent();
    rule.writeEventWithBrokerVersion(
        DeploymentIntent.CREATED, new DeploymentRecord(), oneMinorBehindTheCurrentVersion());

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATION_IN_PROGRESS);
  }

  @Test
  public void shouldReportUnknownWhenTheBacklogExceedsTheConfiguredScanLimit() {
    // given - two unexported records, both on the current version, but the scan budget only
    // allows looking at one of them -- we cannot honestly claim the rest is fine without looking
    rule.withExporterDirectorContextConfigurator(
        context -> context.migrationStatusScanMaxRecords(1));
    startExporterDirector(exporterDescriptors);
    writeEvent();
    writeEvent();

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.UNKNOWN);
    assertThat(status.detail()).contains("more than 1 unexported records pending");
  }

  @Test
  public void shouldReportMigratedWhenScanLimitIsZeroButNothingIsPending() {
    // given - a scan budget of zero must not itself cause UNKNOWN when there is truly nothing to
    // scan; the log head must be checked before the budget is
    rule.withExporterDirectorContextConfigurator(
        context -> context.migrationStatusScanMaxRecords(0));
    startExporterDirector(exporterDescriptors);

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATED);
  }

  @Test
  public void shouldReportExportingMigrationInProgressWithDetailWhenSoftPausedAndBehind() {
    // given - soft-paused exporting keeps running but never persists its position, freezing a
    // genuine previous-version backlog behind it -- the operator needs to know pausing, not an
    // ongoing migration, is what's actually blocking progress
    startExporterDirector(exporterDescriptors);
    rule.writeEventWithBrokerVersion(
        DeploymentIntent.CREATED, new DeploymentRecord(), oneMinorBehindTheCurrentVersion());
    rule.getDirector().softPauseExporting().join();

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATION_IN_PROGRESS);
    assertThat(status.detail()).contains("SOFT_PAUSED").contains("resume it");
  }

  @Test
  public void shouldReportExportingMigrationInProgressWithDetailWhenHardPausedAndBehind() {
    // given - hard-paused exporting stops the export loop outright, freezing the same kind of
    // backlog behind it as soft-pausing does, for the same reason: the operator needs to know why
    startExporterDirector(exporterDescriptors);
    rule.writeEventWithBrokerVersion(
        DeploymentIntent.CREATED, new DeploymentRecord(), oneMinorBehindTheCurrentVersion());
    rule.getDirector().pauseExporting().join();

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATION_IN_PROGRESS);
    assertThat(status.detail()).contains("PAUSED").contains("resume it");
  }

  @Test
  public void shouldReportMigratedWhenPausedButNothingIsBehind() {
    // given - pausing alone doesn't create a previous-version backlog; the peek that decides
    // MIGRATED still reflects the log's true content, so a pause with nothing actually behind must
    // not be reported as blocking readiness
    startExporterDirector(exporterDescriptors);
    writeEvent();
    rule.getDirector().softPauseExporting().join();

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATED);
  }

  @Test
  public void shouldReportExportingMigrationInProgressWithDetailWhenGatedByBackup() {
    // given - backup gating holds back a previous-version record until a common backup completes
    rule.withExporterDirectorContextConfigurator(
        ctx ->
            ctx.backedUpPositionPollInterval(Duration.ofMillis(10))
                .backedUpPositionSource(
                    () -> CompletableFuture.completedFuture(OptionalLong.of(-1))));
    startExporterDirector(exporterDescriptors);
    rule.writeEventWithBrokerVersion(
        DeploymentIntent.CREATED, new DeploymentRecord(), oneMinorBehindTheCurrentVersion());

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATION_IN_PROGRESS);
    assertThat(status.detail()).contains("waiting for a common backup").contains("-1");
  }

  @Test
  public void shouldReportMigratedWhenGatedByBackupButNothingIsBehind() {
    // given - backup gating alone does not create a previous-version backlog
    rule.withExporterDirectorContextConfigurator(
        ctx ->
            ctx.backedUpPositionPollInterval(Duration.ofMillis(10))
                .backedUpPositionSource(
                    () -> CompletableFuture.completedFuture(OptionalLong.of(-1))));
    startExporterDirector(exporterDescriptors);
    writeEvent();

    // when
    final var status = rule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.MIGRATED);
  }

  @Test
  public void shouldReportExportingMigrationStatusInPassiveModeUsingItsOwnFreshReader() {
    // given - passive mode never opens the shared, ACTIVE-only logStreamReader field; this must
    // still answer correctly using its own throwaway reader over the same log
    passiveExporterRule.startExporterDirector(exporterDescriptors);
    passiveExporterRule.writeEventWithBrokerVersion(
        DeploymentIntent.CREATED, new DeploymentRecord(), new VersionInfo(99, 0, 0));

    // when
    final var status = passiveExporterRule.getDirector().getExportingMigrationStatus().join();

    // then
    assertThat(status.code()).isEqualTo(MigrationStatusCode.UNKNOWN);
  }

  private long writeEvent() {
    final DeploymentRecord event = new DeploymentRecord();
    return rule.writeEvent(DeploymentIntent.CREATED, event);
  }

  /**
   * A version exactly one minor behind whatever is actually running -- {@link
   * VersionUtil#getPreviousSemanticVersion()} is a separately-configured backwards-compatibility
   * baseline that only coincidentally stays one minor behind {@link VersionUtil#getVersion()}, so
   * relying on it here would make this test depend on the two staying in lockstep.
   */
  private static VersionInfo oneMinorBehindTheCurrentVersion() {
    final var current = SemanticVersion.parse(VersionUtil.getVersion()).orElseThrow();
    return new VersionInfo(current.major(), current.minor() - 1, 0);
  }

  private Consumer<Context> withFilter(
      final List<RecordType> acceptedTypes, final List<ValueType> valueTypes) {
    return context ->
        context.setFilter(
            new Context.RecordFilter() {
              @Override
              public boolean acceptType(final RecordType recordType) {
                return acceptedTypes.contains(recordType);
              }

              @Override
              public boolean acceptValue(final ValueType valueType) {
                return valueTypes.contains(valueType);
              }
            });
  }

  private Consumer<Context> withFilter(
      final List<RecordType> acceptedTypes,
      final List<ValueType> valueTypes,
      final List<Intent> intents) {
    return context ->
        context.setFilter(
            new Context.RecordFilter() {
              @Override
              public boolean acceptType(final RecordType recordType) {
                return acceptedTypes.contains(recordType);
              }

              @Override
              public boolean acceptValue(final ValueType valueType) {
                return valueTypes.contains(valueType);
              }

              @Override
              public boolean acceptIntent(final Intent intent) {
                return intents.contains(intent);
              }
            });
  }

  private ControlledTestExporter startExporterWithFaultyOpenCall() {
    return startExporterWithFaultyOpenCall(1);
  }

  // if numberOfRetries is null, it will keep failing forever
  private ControlledTestExporter startExporterWithFaultyOpenCall(final Integer numberOfRetries) {
    final ControlledTestExporter exporter = spy(new ControlledTestExporter());

    var stubbing = doThrow(new RuntimeException("open failed"));
    if (numberOfRetries != null) {
      for (int i = 1; i < numberOfRetries; i++) {
        stubbing = stubbing.doThrow(new RuntimeException("open failed"));
      }
      stubbing = stubbing.doCallRealMethod();
    }
    stubbing.when(exporter).open(any());

    final ExporterDescriptor descriptor =
        spy(
            new ExporterDescriptor(
                "exporter-failing", exporter.getClass(), Collections.singletonMap("x", 1)));
    doAnswer(c -> exporter).when(descriptor).newInstance();

    startExporterDirector(List.of(descriptor));

    return exporter;
  }

  private RecordExporter failingRecordExporter(
      final RecordExporter recordExporter, final AtomicReference<RecordExporter> exporterRef) {
    return exporterRef.updateAndGet(ignored -> spy(recordExporter));
  }
}
