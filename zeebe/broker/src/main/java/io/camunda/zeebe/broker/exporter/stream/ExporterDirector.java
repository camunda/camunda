/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.exporter.stream;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirectorContext.ExporterMode;
import io.camunda.zeebe.broker.system.partitions.PartitionMessagingService;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.ScheduledExecutorFactory;
import io.camunda.zeebe.logstreams.log.LogRecordAwaiter;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.logstreams.log.LogStreamReader;
import io.camunda.zeebe.logstreams.log.LoggedEvent;
import io.camunda.zeebe.protocol.impl.encoding.MigrationStatusCode;
import io.camunda.zeebe.protocol.impl.encoding.PartitionMigrationStatus;
import io.camunda.zeebe.protocol.impl.encoding.RecordMetadataBlock;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ScheduledTimer;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.retry.BackOffRetryStrategy;
import io.camunda.zeebe.scheduler.retry.RetryStrategy;
import io.camunda.zeebe.stream.api.EventFilter;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.exception.UnrecoverableException;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthMonitorable;
import io.camunda.zeebe.util.health.HealthReport;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.agrona.LangUtil;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

public final class ExporterDirector extends Actor implements HealthMonitorable, LogRecordAwaiter {

  private static final String ERROR_MESSAGE_DESERIALIZATION_ERROR_EXPORTING_ABORTED =
      "Expected to export record '{}' successfully, but exception was thrown when deserializing the record.";
  private static final String ERROR_MESSAGE_EXPORTING_ABORTED =
      "Expected to export record '{}' successfully, but exception was thrown.";
  private static final String ERROR_MESSAGE_RECOVER_FROM_SNAPSHOT_FAILED =
      "Expected to find event with the snapshot position %s in log stream, but nothing was found. Failed to recover '%s'.";
  private static final String LEGACY_EXPORTER_STATE_TOPIC_FORMAT = "exporterState-%d";
  private static final String EXPORTER_STATE_TOPIC_FORMAT = "%s-exporterState-%d";

  private static final Logger LOG = Loggers.EXPORTER_LOGGER;
  private final AtomicBoolean isOpened = new AtomicBoolean(false);
  // Set once the start-up opens finished and the reader is positioned. Using primitive boolean
  // since it is only used in actor
  private boolean allExportersOpened;

  // Use concrete type because it must be modifiable
  private final ArrayList<ExporterContainer> containers;
  private final LogStream logStream;
  private final RecordExporter recordExporter;
  private final ZeebeDb zeebeDb;
  private final ExporterMetrics metrics;
  private final RetryStrategy exportingRetryStrategy;
  private final Set<FailureListener> listeners = new HashSet<>();
  private LogStreamReader logStreamReader;
  private EventFilter eventFilter;
  private ExportersState state;

  @SuppressWarnings("java:S3077") // allow volatile here, health is immutable
  private volatile HealthReport healthReport;

  private boolean inExportingPhase;
  private boolean replayRequestedWhileExporting;
  private final Set<ExporterContainer> pendingRestarts = new HashSet<>();
  private ExporterPhase exporterPhase;
  // Opens of exporters enabled at runtime that have not succeeded yet, keyed by exporter id.
  // Accessed only on the actor. Record reading stays blocked while any of them is pending, not
  // just until the first one finished.
  private final Map<String, CompletableActorFuture<Void>> pendingOpens = new HashMap<>();
  private final PartitionMessagingService partitionMessagingService;
  private final String exporterPositionsSendingSubject;
  private final List<String> exporterPositionsReceivingSubjects;
  private final String clusterId;
  private final ExporterMode exporterMode;
  private final Duration distributionInterval;
  private final int migrationStatusScanMaxRecords;
  private ExporterStateDistributionService exporterDistributionService;
  private ScheduledTimer exporterDistributionTimer;
  private final PartitionId partitionId;
  private final EventFilter positionsToSkipFilter;
  private final MeterRegistry meterRegistry;
  private final @Nullable String licenseKey;
  // When idle, exporter director is not exporting any records because no exporters are configured.
  // The actor is still running, but it is not actively doing any work.
  private boolean idle;
  private final InstantSource clock;
  private final ScheduledExecutorFactory scheduledExecutorFactory;
  private final RecordMetadataBlock skipRecordDecoder = new RecordMetadataBlock();
  private final @Nullable BackedUpPositionGate backedUpPositionGate;

  public ExporterDirector(
      final ExporterDirectorContext context, final ExporterPhase exporterPhase) {
    this(context, exporterPhase, Function.identity());
  }

  @VisibleForTesting
  ExporterDirector(
      final ExporterDirectorContext context,
      final ExporterPhase exporterPhase,
      final Function<RecordExporter, RecordExporter> recorderExporter) {
    super("Exporter", context.getPartitionId());
    logStream = Objects.requireNonNull(context.getLogStream());
    partitionId = context.getPartitionId();
    clusterId = context.getClusterId();
    licenseKey = context.getLicenseKey();
    meterRegistry = context.getMeterRegistry();
    clock = context.getClock();
    scheduledExecutorFactory = context.getScheduledExecutorFactory();
    containers =
        context.getDescriptors().entrySet().stream()
            .map(
                descriptorEntry ->
                    new ExporterContainer(
                        descriptorEntry.getKey(),
                        partitionId,
                        clusterId,
                        licenseKey,
                        descriptorEntry.getValue(),
                        meterRegistry,
                        clock,
                        scheduledExecutorFactory,
                        this::onReplayRequested))
            .collect(Collectors.toCollection(ArrayList::new));
    metrics = new ExporterMetrics(meterRegistry);
    metrics.initializeExporterState(exporterPhase);
    recordExporter =
        recorderExporter.apply(
            new RecordExporter(metrics, containers, partitionId.number(), clock));
    exportingRetryStrategy = new BackOffRetryStrategy(actor, Duration.ofSeconds(10));
    zeebeDb = context.getZeebeDb();
    this.exporterPhase = exporterPhase;
    partitionMessagingService = context.getPartitionMessagingService();

    final var exporterPositionsLegacySubject =
        String.format(LEGACY_EXPORTER_STATE_TOPIC_FORMAT, partitionId.number());
    exporterPositionsSendingSubject =
        String.format(EXPORTER_STATE_TOPIC_FORMAT, partitionId.group(), partitionId.number());
    exporterPositionsReceivingSubjects =
        context.isReceiveOnLegacySubject()
            ? List.of(exporterPositionsLegacySubject, exporterPositionsSendingSubject)
            : List.of(exporterPositionsSendingSubject);

    exporterMode = context.getExporterMode();
    distributionInterval = context.getDistributionInterval();
    migrationStatusScanMaxRecords = context.getMigrationStatusScanMaxRecords();
    positionsToSkipFilter = context.getPositionsToSkipFilter();
    final var backedUpPositionSource = context.getBackedUpPositionSource();
    backedUpPositionGate =
        backedUpPositionSource != null
            ? new BackedUpPositionGate(
                backedUpPositionSource,
                context.getBackedUpPositionPollInterval(),
                actor,
                this::readNextEvent)
            : null;

    // needs name to be initialized
    healthReport = HealthReport.healthy(this);
  }

  public ActorFuture<Void> startAsync(final ActorSchedulingService actorSchedulingService) {
    return actorSchedulingService.submitActor(this, SchedulingHints.ioBound());
  }

  public ActorFuture<Void> stopAsync() {
    return actor.close();
  }

  /**
   * This method enables us to pause the exporting of records. No records are exported until resume
   * exporting is invoked.
   *
   * <p>If the exporter is soft paused and pauseExporting is called, the exporter will be "hard"
   * paused.
   */
  public ActorFuture<Void> pauseExporting() {
    if (actor.isClosed()) {
      // Actor can be closed when there are no exporters. In that case pausing is a no-op.
      // This is safe because the pausing state is persisted and will be applied later if exporters
      // are added.
      return CompletableActorFuture.completed(null);
    }
    return actor.call(
        () -> {
          containers.stream().forEach(ExporterContainer::hardPauseExporter);
          metrics.setExporterPaused();
          exporterPhase = ExporterPhase.PAUSED;
        });
  }

  /**
   * When the exporter is soft paused, we keep exporting the records without updating the exporter
   * state. Upon resuming, the exporter is updated with the position and metadata of the last
   * exported record.
   *
   * <p>If the exporter is hard paused and softPauseExporting is called, the exporter will be soft
   * paused.
   */
  public ActorFuture<Void> softPauseExporting() {
    if (actor.isClosed()) {
      // Actor can be closed when there are no exporters. In that case pausing is a no-op.
      // This is safe because the pausing state is persisted and will be applied later if exporters
      // are added.
      return CompletableActorFuture.completed(null);
    }
    return actor.call(
        () -> {
          containers.stream().forEach(ExporterContainer::softPauseExporter);
          exporterPhase = ExporterPhase.SOFT_PAUSED;
          metrics.setExporterSoftPaused();
        });
  }

  /**
   * This method enables us to resume the exporting of records after it has been paused. It works
   * both to resume the "soft pause" state and the "paused" state. Upon resuming, the exporter is
   * updated with the position and metadata of the last exported record.
   */
  public ActorFuture<Void> resumeExporting() {
    if (actor.isClosed()) {
      // Actor can be closed when there are no exporters. In that case resuming is a no-op.
      // This is safe because adding exporters requires a restart where the persisted non-pause
      // state will be applied and exporting "resumes".
      return CompletableActorFuture.completed(null);
    }

    return actor.call(
        () -> {
          containers.stream().forEach(ExporterContainer::resumeExporter);
          exporterPhase = ExporterPhase.EXPORTING;
          metrics.setExporterActive();
          if (exporterMode == ExporterMode.ACTIVE) {
            actor.submit(this::readNextEvent);
          }
        });
  }

  /**
   * Removes the given exporter if it exists. Once removed, no records will be sent to it, and
   * acknowledgments will no longer be awaited, allowing the log to be compacted.
   *
   * @param exporterId ID of the exporter to remove
   * @return a future completed when the removal is done
   */
  public ActorFuture<Void> removeExporter(final String exporterId) {
    if (actor.isClosed()) {
      return CompletableActorFuture.completed(null);
    }

    return actor.call(
        () -> {
          containers.stream()
              .filter(c -> c.getId().equals(exporterId))
              .findFirst()
              .ifPresentOrElse(
                  container -> removeExporter(exporterId, container),
                  () ->
                      LOG.debug(
                          "Exporter '{}' is not found. It may already be removed.", exporterId));
          return null;
        });
  }

  private void removeExporter(final String exporterId, final ExporterContainer container) {
    container.remove();
    containers.remove(container);
    updateEventFilter();
    state.removeExporterState(exporterId);
    // After removing this exporter, the exporter index has changed. Reset it so that we don't
    // miss to export the record to any of the exporters whose index has changed.
    recordExporter.resetExporterIndex();
    LOG.debug("Exporter '{}' is removed.", exporterId);

    // The open retry stops once the container is gone. Settle its enable now, so that a later
    // enable of the same id opens a new container instead of awaiting this abandoned open.
    final var pendingOpen = pendingOpens.remove(exporterId);
    if (pendingOpen != null) {
      pendingOpen.complete(null);
    }
    if (pendingRestarts.remove(container) || pendingOpen != null) {
      actor.submit(this::readNextEvent);
    }

    if (containers.isEmpty()) {
      becomeIdle();
    }
  }

  /**
   * Restarts the exporter at its last acknowledged position and replays unacknowledged records.
   *
   * @param descriptor replacement descriptor for the same exporter type
   * @return a future that completes when the old exporter closes, not when the replacement opens
   */
  public ActorFuture<Void> restartExporter(
      final String exporterId, final ExporterDescriptor descriptor) {
    if (actor.isClosed()) {
      return CompletableActorFuture.completed(null);
    }

    return actor.call(
        () -> {
          containers.stream()
              .filter(c -> c.getId().equals(exporterId))
              .findFirst()
              .ifPresentOrElse(
                  container -> {
                    pendingRestarts.add(container);
                    container.restart(
                        descriptor,
                        () -> {
                          pendingRestarts.remove(container);
                          updateEventFilter();
                          actor.submit(this::readNextEvent);
                        });
                  },
                  () -> LOG.debug("Exporter '{}' is not found, so not restarted.", exporterId));
          return null;
        });
  }

  /**
   * Enables an exporter with the given id and descriptor. The exporter will start exporting records
   * after this operation completes. Opening the exporter is retried until successful or the
   * exporter director closes; the returned future completes only once the exporter opened.
   *
   * <p>It is expected that the exporter to initialize from the metadata is of same type as the
   * exporter to enable. The caller of this method must verify that.
   *
   * @param exporterId id of the exporter to enable
   * @param initializationInfo the info required to initialize the exporter state
   * @param descriptor the descriptor of the exporter to enable
   * @return future which will be completed after the exporter is enabled.
   */
  public ActorFuture<Void> enableExporter(
      final String exporterId,
      final ExporterInitializationInfo initializationInfo,
      final ExporterDescriptor descriptor) {
    if (actor.isClosed()) {
      return CompletableActorFuture.completed(null);
    }

    final var exporterEnabled = new CompletableActorFuture<Void>();
    actor.run(
        () -> {
          try {
            addExporter(exporterId, initializationInfo, descriptor, exporterEnabled);
          } catch (final Exception e) {
            exporterEnabled.completeExceptionally(e);
          }
        });

    return exporterEnabled;
  }

  private void addExporter(
      final String exporterId,
      final ExporterInitializationInfo initializationInfo,
      final ExporterDescriptor descriptor,
      final CompletableActorFuture<Void> exporterEnabled) {

    final var pendingOpen = pendingOpens.get(exporterId);
    if (pendingOpen != null) {
      // The exporter is already being enabled and its open is still pending, e.g. its target is
      // unreachable. Await that open instead of reporting completion before the exporter runs.
      // Complete directly rather than via the actor: when closing settles the pending open, an
      // actor-bound callback would no longer run and this enable would never complete.
      pendingOpen.onComplete(
          (nothing, error) -> exporterEnabled.completeWith(pendingOpen), Runnable::run);
      return;
    }

    final var exporterAlreadyEnabled =
        containers.stream().map(ExporterContainer::getId).anyMatch(exporterId::equals);

    if (exporterAlreadyEnabled) {
      LOG.debug("Exporter '{}' is already enabled. Skipping the enabling operation.", exporterId);
      exporterEnabled.complete(null);
      return;
    }

    final ExporterContainer container =
        new ExporterContainer(
            descriptor,
            partitionId,
            clusterId,
            licenseKey,
            initializationInfo,
            meterRegistry,
            clock,
            scheduledExecutorFactory,
            this::onReplayRequested);
    container.initContainer(actor, metrics, state, exporterPhase);
    try {
      container.configureExporter();
    } catch (final Exception e) {
      LOG.error("Failed to configure exporter '{}'", exporterId, e);
      LangUtil.rethrowUnchecked(e);
    }
    // initializes metadata and position in the runtime state
    container.initMetadata();
    containers.add(container);
    updateEventFilter();
    LOG.debug("Exporter '{}' is enabled.", exporterId);

    if (idle) {
      becomeLive();
    }

    if (exporterMode == ExporterMode.ACTIVE) {
      openExporterWithRetry(container, exporterEnabled);
    } else {
      exporterEnabled.complete(null);
    }
  }

  /**
   * Opens the container with the same back-off retry as during start-up: an open can fail
   * transiently, e.g. when the secondary storage is unreachable. Retrying keeps the failure local
   * to this operation instead of failing the actor, so that exporting resumes once the target is
   * reachable again, without a broker restart. Until then, record reading is blocked via {@code
   * pendingOpens}.
   *
   * <p>{@code exporterOpened} is completed when the exporter opened, when it was removed before it
   * could be opened, or when the director closed first (by then the persisted config ensures a
   * later transition re-enables it). Removal and close settle it themselves, so a retry that ends
   * afterwards must not touch it again.
   */
  private void openExporterWithRetry(
      final ExporterContainer container, final CompletableActorFuture<Void> exporterOpened) {
    pendingOpens.put(container.getId(), exporterOpened);
    new BackOffRetryStrategy(actor, Duration.ofSeconds(10), Duration.ofMillis(150))
        .runWithRetry(
            () -> {
              try {
                // If the exporter was disabled or removed concurrently, then don't retry
                // opening.
                if (containers.contains(container)) {
                  container.openExporter();
                } else {
                  LOG.debug(
                      "Exporter '{}' was disabled or removed before it could be opened.",
                      container.getId());
                }
                return true;
              } catch (final Exception e) {
                LOG.warn("Failed to open exporter '{}'. Retrying...", container.getId());
                LOG.debug("Failed to open exporter '{}' => Stacktrace:", container.getId(), e);
                return false;
              }
            },
            this::isClosed)
        .onComplete(
            (ignored, error) -> {
              if (!pendingOpens.remove(container.getId(), exporterOpened)) {
                // already settled by removeExporter or onActorCloseRequested
                return;
              }
              if (error == null) {
                exporterOpened.complete(null);
              } else {
                exporterOpened.completeExceptionally(error);
              }
              // Records may already be waiting for the new exporter; resume reading. A no-op
              // while another open is pending or the start-up opens have not finished.
              actor.submit(this::readNextEvent);
            });
  }

  public ActorFuture<ExporterPhase> getPhase() {
    if (actor.isClosed()) {
      return CompletableActorFuture.completed(ExporterPhase.CLOSED);
    }
    return actor.call(() -> exporterPhase);
  }

  @Override
  protected void onActorStarting() {
    if (exporterMode == ExporterMode.ACTIVE) {
      logStreamReader = logStream.newLogStreamReader();
    }
  }

  @Override
  protected void onActorStarted() {
    try {
      LOG.debug("Recovering exporter from snapshot");
      recoverFromSnapshot();
      exporterDistributionService =
          new ExporterStateDistributionService(
              this::consumeExporterStateFromLeader,
              partitionMessagingService,
              exporterPositionsSendingSubject,
              exporterPositionsReceivingSubjects);

      // Initialize containers irrespective of if it is Active or Passive mode
      initContainers();
    } catch (final Exception e) {
      onFailure();
      LangUtil.rethrowUnchecked(e);
    }

    isOpened.set(true);

    // remove exporters from state
    // which are no longer in our configuration
    clearExporterState();
    if (exporterMode == ExporterMode.ACTIVE) {
      startActiveExportingMode();
    } else { // PASSIVE, we consume the messages and set it in our state
      startPassiveExportingMode();
    }
  }

  @Override
  protected void onActorClosing() {
    if (logStreamReader != null) {
      logStreamReader.close();
    }
    logStream.removeRecordAvailableListener(this);
  }

  @Override
  protected void onActorClosed() {
    LOG.debug("Closed exporter director '{}'.", getName());
    exporterPhase = ExporterPhase.CLOSED;
  }

  @Override
  protected void onActorCloseRequested() {
    isOpened.set(false);
    if (backedUpPositionGate != null) {
      backedUpPositionGate.stop();
    }
    // The retry timers of pending opens are cancelled on close, so settle their futures here.
    // Completing them matches the semantics of enableExporter on a closed actor: the operation
    // succeeds and the next role transition re-applies the persisted configuration.
    pendingOpens.values().forEach(future -> future.complete(null));
    pendingOpens.clear();
    pendingRestarts.clear();
    containers.forEach(ExporterContainer::close);
    exporterDistributionService.close();
  }

  @Override
  protected void handleFailure(final Throwable failure) {
    LOG.error(
        "Actor '{}' failed in phase {} with: {} .",
        getName(),
        actor.getLifecyclePhase(),
        failure,
        failure);
    actor.fail(failure);
    updateHealthStatusWithError(failure);
  }

  private void updateHealthStatusWithError(final Throwable failure) {
    if (failure instanceof UnrecoverableException) {
      healthReport = HealthReport.dead(this).withIssue(failure, clock.instant());

      for (final var listener : listeners) {
        listener.onUnrecoverableFailure(healthReport);
      }
    } else {
      healthReport = HealthReport.unhealthy(this).withIssue(failure, clock.instant());
      for (final var listener : listeners) {
        listener.onFailure(healthReport);
      }
    }
  }

  private void consumeExporterStateFromLeader(
      final String exporterId,
      final ExporterStateDistributeMessage.ExporterStateEntry exporterState) {

    if (!isExporterConfigured(exporterId)) {
      // The exporter is not configured (anymore) on this node, e.g. it was disabled or deleted.
      // Accepting its state would re-introduce a removed exporter into the runtime state, where its
      // stale position is never advanced and only removed again on the next restart via
      // clearExporterState(). Since getLowestPosition() is the minimum across all exporter states,
      // such a stale entry pins the snapshot/compaction position and prevents log compaction.
      LOG.trace(
          "Ignoring distributed state for exporter '{}' which is not configured anymore.",
          exporterId);
      return;
    }

    if (state.getPosition(exporterId) < exporterState.position()) {
      state.setExporterState(exporterId, exporterState.position(), exporterState.metadata());
      metrics.setLastUpdatedExportedPosition(exporterId, exporterState.position());
    }
  }

  private boolean isExporterConfigured(final String exporterId) {
    return containers.stream().anyMatch(container -> container.getId().equals(exporterId));
  }

  private void initContainers() throws Exception {
    for (final ExporterContainer container : containers) {
      container.initContainer(actor, metrics, state, exporterPhase);
      container.configureExporter();
    }

    updateEventFilter();
  }

  /**
   * Builds the event filter from the currently enabled exporters. Must run whenever an exporter is
   * added or removed: with the filter of an earlier set of exporters, a newly enabled exporter
   * would only get the records those accepted, and none at all if there were none, while the
   * skipped records still advance its position.
   */
  private void updateEventFilter() {
    eventFilter = positionsToSkipFilter.and(createEventFilter(containers));
    LOG.debug("Set event filter for exporters: {}", eventFilter);
  }

  private void recoverFromSnapshot() {
    state = new ExportersState(zeebeDb, zeebeDb.createContext());
    final long snapshotPosition = state.getLowestPosition();
    LOG.debug(
        "Recovered exporter '{}' from snapshot at lastExportedPosition {}",
        getName(),
        snapshotPosition);
  }

  private ExporterEventFilter createEventFilter(final List<ExporterContainer> containers) {

    final List<Context.RecordFilter> recordFilters =
        containers.stream().map(c -> c.getContext().getFilter()).toList();

    final Map<RecordType, Boolean> acceptRecordTypes =
        Arrays.stream(RecordType.values())
            .collect(
                Collectors.toMap(
                    Function.identity(),
                    type -> recordFilters.stream().anyMatch(f -> f.acceptType(type))));

    final Map<ValueType, Boolean> acceptValueTypes =
        Arrays.stream(ValueType.values())
            .collect(
                Collectors.toMap(
                    Function.identity(),
                    type -> recordFilters.stream().anyMatch(f -> f.acceptValue(type))));

    final Map<Intent, Boolean> acceptIntents =
        Intent.INTENT_CLASSES.stream()
            .flatMap(i -> Arrays.stream(i.getEnumConstants()))
            .collect(
                Collectors.toMap(
                    Function.identity(),
                    intent -> recordFilters.stream().anyMatch(f -> f.acceptIntent(intent))));

    return new ExporterEventFilter(acceptRecordTypes, acceptValueTypes, acceptIntents);
  }

  private void onFailure() {
    isOpened.set(false);
    actor.close();
  }

  private void becomeIdle() {
    idle = true;
    LOG.debug("No exporters are configured. Going idle.");
    logStream.removeRecordAvailableListener(this);
    exporterDistributionService.close();
    if (exporterDistributionTimer != null) {
      // closing the service do not stop the repeated timer task scheduled in this actor
      exporterDistributionTimer.cancel();
      exporterDistributionTimer = null;
    }
    if (backedUpPositionGate != null) {
      backedUpPositionGate.stop();
    }
    if (logStreamReader != null) {
      // We have to close it, otherwise it will prevent journal segment deletion
      logStreamReader.close();
      logStreamReader = null;
    }
  }

  private void becomeLive() {
    LOG.debug("New exporters are configured. Restart exporting.");
    if (exporterMode == ExporterMode.ACTIVE) {
      restartActiveExportingMode();
    } else {
      restartPassiveExportingMode();
    }
    idle = false;
  }

  private void startActiveExportingMode() {
    final var containerOpenFutures = new ArrayList<ActorFuture<Boolean>>();
    for (final ExporterContainer container : containers) {
      container.initMetadata();
      final var openFuture =
          new BackOffRetryStrategy(actor, Duration.ofSeconds(10), Duration.ofMillis(150))
              .runWithRetry(
                  () -> {
                    try {
                      // If the exporter was disable or removed concurrently, then don't retry
                      // opening.
                      if (containers.contains(container)) {
                        container.openExporter();
                      } else {
                        LOG.debug(
                            "Exporter '{}' was disabled or removed before it could be opened.",
                            container.getId());
                      }
                      return true;
                    } catch (final Exception e) {
                      LOG.warn("Failed to open exporter '{}'. Retrying...", container.getId());
                      LOG.debug(
                          "Failed to open exporter '{}' => Stacktrace:", container.getId(), e);
                      return false;
                    }
                  },
                  this::isClosed);

      containerOpenFutures.add(openFuture);
    }

    // Don't need to handle error as any are caught within the runWithRetry try catch
    actor.runOnCompletion(
        containerOpenFutures,
        (error) -> {
          allExportersOpened = true;
          if (state.hasExporters()) {
            final long snapshotPosition = state.getLowestPosition();
            // start reading and exporting
            startActiveExportingFrom(snapshotPosition);
          } else {
            becomeIdle();
          }
        });
  }

  private void restartActiveExportingMode() {
    logStreamReader = logStream.newLogStreamReader();
    startActiveExportingFrom(-1);
  }

  /**
   * Handles a replay request from an exporter container. Rewinds the shared reader only if it would
   * otherwise miss records after {@code lastExportedPosition}.
   *
   * <p>Replay may be requested at any time once the log stream reader has been created, both during
   * the initial startup handshake and while exporting is already under way, e.g. when an exporter
   * reopens after detecting that its secondary storage has fallen behind (an automatic failover to
   * a lagging async replica). If the reader rewinds while a record is currently mid-export ({@code
   * inExportingPhase == true}), the container's {@link ExporterContainer#exportRecord} caller
   * abandons that record instead of retrying it in place, so the rewound reader redelivers it - and
   * everything the requesting exporter missed before it - strictly in order on the next read.
   *
   * @param lastExportedPosition the position to seek the log reader to for replay
   * @return {@code true} if the replay was accepted, {@code false} if the request was rejected or
   *     the required log segments are no longer available
   */
  private boolean onReplayRequested(final long lastExportedPosition) {
    if (logStreamReader == null) {
      LOG.warn(
          "Cannot process replay request at position {}: log stream reader is not available.",
          lastExportedPosition);
      return false;
    }

    // Even a failed seek moves the reader. Only replace the shared reader after a successful seek.
    final var replayReader = logStream.newLogStreamReader();
    try {
      if (lastExportedPosition < 0) {
        // Nothing acknowledged yet, so there's no record to seek to.
        replayReader.seekToFirstEvent();
      } else if (!replayReader.seek(lastExportedPosition)) {
        LOG.warn(
            "Could not seek log reader to replay position {}. Log segments may have been deleted.",
            lastExportedPosition);
        return false;
      }

      // Startup already begins at the lowest acknowledged position. Once running, never advance
      // past an earlier replay, including a record still being retried.
      if (!allExportersOpened
          || (logStreamReader.hasNext()
              && logStreamReader.peekNext().getPosition() <= lastExportedPosition)) {
        return true;
      }

      LOG.info("Replay requested: seeking log reader to position {}", lastExportedPosition);
      final var previous = logStreamReader;
      logStreamReader = replayReader;
      previous.close();
    } finally {
      if (logStreamReader != replayReader) {
        replayReader.close();
      }
    }

    if (inExportingPhase) {
      // the record being exported is abandoned, so the rewound reader redelivers it in order
      replayRequestedWhileExporting = true;
    } else {
      // e.g. requested by a scheduled task: nothing else may read the rewound records
      actor.submit(this::readNextEvent);
    }
    return true;
  }

  private void startActiveExportingFrom(final long snapshotPosition) {
    final boolean failedToRecoverReader = !logStreamReader.seekToNextEvent(snapshotPosition);
    if (failedToRecoverReader) {
      throw new IllegalStateException(
          String.format(ERROR_MESSAGE_RECOVER_FROM_SNAPSHOT_FAILED, snapshotPosition, getName()));
    }
    logStream.registerRecordAvailableListener(this);
    if (!exporterPhase.equals(ExporterPhase.PAUSED)) {
      actor.submit(this::readNextEvent);
    }

    exporterDistributionTimer =
        actor.runAtFixedRate(distributionInterval, this::distributeExporterState);
    if (backedUpPositionGate != null) {
      backedUpPositionGate.start();
    }
  }

  private void startPassiveExportingMode() {
    // Only initialize the positions, do not open and start exporting
    for (final ExporterContainer container : containers) {
      container.initMetadata();
    }

    if (state.hasExporters()) {
      exporterDistributionService.subscribeForExporterState(actor::run);
    } else {
      becomeIdle();
    }
  }

  private void restartPassiveExportingMode() {
    exporterDistributionService.subscribeForExporterState(actor::run);
  }

  private void distributeExporterState() {
    final var exporterStateMessage = new ExporterStateDistributeMessage();
    state.visitExporterState(
        (exporterId, exporterStateEntry) ->
            exporterStateMessage.putExporter(
                exporterId, exporterStateEntry.getPosition(), exporterStateEntry.getMetadata()));
    exporterDistributionService.distributeExporterState(exporterStateMessage);
  }

  private void skipRecord(final LoggedEvent currentEvent) {
    final long eventPosition = currentEvent.getPosition();

    skipRecordDecoder.wrap(currentEvent.getMetadata(), currentEvent.getMetadataOffset());
    metrics.eventSkipped(skipRecordDecoder.valueType());

    // increase position of all up to date exporters - an up to date exporter is one which has
    // acknowledged the last record we passed to it
    for (final ExporterContainer container : containers) {
      container.updatePositionOnSkipIfUpToDate(eventPosition);
    }

    actor.submit(this::readNextEvent);
  }

  private void readNextEvent() {
    if (shouldExport()) {
      final LoggedEvent currentEvent = logStreamReader.next();
      if (eventFilter == null || eventFilter.applies(currentEvent)) {
        inExportingPhase = true;
        exportEvent(currentEvent);
      } else {
        skipRecord(currentEvent);
      }
    }
  }

  private boolean shouldExport() {
    return isOpened.get()
        && allExportersOpened
        && pendingOpens.isEmpty()
        && pendingRestarts.isEmpty()
        && !idle
        && logStreamReader.hasNext()
        && !inExportingPhase
        && !exporterPhase.equals(ExporterPhase.PAUSED)
        && isNextRecordBackedUp();
  }

  private boolean isNextRecordBackedUp() {
    return backedUpPositionGate == null
        || backedUpPositionGate.isAllowed(logStreamReader.peekNext().getPosition());
  }

  private void exportEvent(final LoggedEvent event) {
    try {
      recordExporter.wrap(event);
    } catch (final Exception exception) {
      LOG.warn(ERROR_MESSAGE_DESERIALIZATION_ERROR_EXPORTING_ABORTED, event, exception);
      updateHealthStatusWithError(new UnrecoverableException(exception));
      onFailure();
      return;
    }

    final AtomicReference<ExportOutcome> lastOutcome = new AtomicReference<>();
    replayRequestedWhileExporting = false;
    final ActorFuture<Boolean> retryFuture =
        exportingRetryStrategy.runWithRetry(
            () -> {
              if (!pendingOpens.isEmpty() || !pendingRestarts.isEmpty()) {
                // A restart can begin between attempts to deliver the same record.
                return false;
              }
              if (replayRequestedWhileExporting) {
                // a replay was accepted between two attempts, e.g. by an exporter that reopened
                // from a scheduled task, so this record must not be exported out of order
                lastOutcome.set(ExportOutcome.ABORT_REPLAY);
                return true;
              }
              final ExportOutcome outcome = recordExporter.export();
              // A reopen can accept a replay ahead of the shared reader. Without a rewind the
              // current record won't be read again, so retry it for the remaining exporters.
              if (outcome == ExportOutcome.ABORT_REPLAY && !replayRequestedWhileExporting) {
                return false;
              }
              lastOutcome.set(outcome);
              return outcome != ExportOutcome.RETRY;
            },
            this::isClosed);

    actor.runOnCompletion(
        retryFuture,
        (bool, throwable) -> {
          if (throwable != null) {
            LOG.error(ERROR_MESSAGE_EXPORTING_ABORTED, event, throwable);
            onFailure();
          } else if (lastOutcome.get() == ExportOutcome.ABORT_REPLAY) {
            // the record was abandoned because a reopened exporter's replay request rewound the
            // log reader; it will be redelivered, in order, once reading resumes below
            inExportingPhase = false;
            actor.submit(this::readNextEvent);
          } else {
            logStream.getFlowControl().onExported(recordExporter.getTypedEvent().getPosition());
            metrics.eventExported(recordExporter.getTypedEvent().getValueType());
            inExportingPhase = false;
            actor.submit(this::readNextEvent);
          }
        });
  }

  private void clearExporterState() {
    final List<String> exporterIds =
        containers.stream().map(ExporterContainer::getId).collect(Collectors.toList());

    state.visitExporterState(
        (exporterId, exporterStateEntry) -> {
          if (!exporterIds.contains(exporterId)) {
            state.removeExporterState(exporterId);
            LOG.info(
                "The exporter '{}' is not configured anymore. Its lastExportedPosition is removed from the state.",
                exporterId);
          }
        });
  }

  private boolean isClosed() {
    return !isOpened.get();
  }

  @Override
  public String componentName() {
    return getName();
  }

  @Override
  public HealthReport getHealthReport() {
    return healthReport;
  }

  @Override
  public void addFailureListener(final FailureListener listener) {
    actor.run(() -> listeners.add(listener));
  }

  @Override
  public void removeFailureListener(final FailureListener failureListener) {
    actor.run(() -> listeners.remove(failureListener));
  }

  @Override
  public void onRecordAvailable() {
    actor.run(this::readNextEvent);
  }

  public ActorFuture<Long> getLowestPosition() {
    if (actor.isClosed()) {
      return CompletableActorFuture.completed(ExportersState.VALUE_NOT_FOUND);
    }
    return actor.call(() -> state.getLowestPosition());
  }

  /**
   * Whether every exporter on this replica has finished exporting and acknowledging every record
   * written under a previous application version, for the upgrade-readiness endpoint.
   */
  public ActorFuture<PartitionMigrationStatus> getExportingMigrationStatus() {
    if (actor.isClosed()) {
      return CompletableActorFuture.completed(
          new PartitionMigrationStatus(
              MigrationStatusCode.UNKNOWN,
              "partition " + partitionId.number() + ": exporter director is closed"));
    }
    return actor.call(this::computeExportingMigrationStatus);
  }

  /**
   * Gathers the two already-durable facts {@link ExportingMigrationStatusCalculator} needs, reading
   * the lowest exported position and scanning the not-yet-exported records' versions within a
   * single, uninterrupted actor job so a compaction pass can't invalidate the position in between.
   * Reports a failure to read either fact as {@link MigrationStatusCode#UNKNOWN} rather than
   * letting the exception reach {@link #handleFailure(Throwable)} -- this is a best-effort
   * diagnostic read for an actuator endpoint, and must not be able to take down the exporter actor
   * itself.
   */
  private PartitionMigrationStatus computeExportingMigrationStatus() {
    try {
      final var hasExporters = state.hasExporters();
      if (!hasExporters) {
        return ExportingMigrationStatusCalculator.compute(partitionId.number(), false, null);
      }

      final long lowestExportedPosition = state.getLowestPosition();
      final var status = scanUnexportedRecordsForPreviousVersion(lowestExportedPosition);
      return explainIfBlocked(status);
    } catch (final Exception e) {
      LOG.warn(
          "Failed to determine partition {}'s exporting migration status", partitionId.number(), e);
      return new PartitionMigrationStatus(
          MigrationStatusCode.UNKNOWN,
          "partition "
              + partitionId.number()
              + ": failed to read exporting migration status: "
              + e.getMessage());
    }
  }

  /**
   * Names a pause or backup gate as the reason exporting hasn't caught up yet, since the operator's
   * fix for those ({@code resume exporting} or taking/completing a backup) is different from the
   * fix for a genuine backlog. Left as-is for MIGRATED/UNKNOWN -- the peek that produced {@code
   * status} already reflects the log's true content regardless of pause or gating, so neither ever
   * turns an otherwise-safe MIGRATED into something unsafe, and only naming them when the result is
   * MIGRATION_IN_PROGRESS avoids reporting "not ready" when nothing old-version is actually
   * blocked.
   */
  private PartitionMigrationStatus explainIfBlocked(final PartitionMigrationStatus status) {
    if (status.code() != MigrationStatusCode.MIGRATION_IN_PROGRESS) {
      return status;
    }
    var detail = status.detail();
    if (exporterPhase == ExporterPhase.PAUSED || exporterPhase == ExporterPhase.SOFT_PAUSED) {
      detail += "; exporting is " + exporterPhase + ", resume it to continue";
    }
    if (backedUpPositionGate != null
        && logStreamReader != null
        && logStreamReader.hasNext()
        && !backedUpPositionGate.isAllowed(logStreamReader.peekNext().getPosition())) {
      detail +=
          "; exporting is waiting for a common backup (backed up up to position "
              + backedUpPositionGate.backedUpPosition()
              + ")";
    }
    return detail.equals(status.detail())
        ? status
        : new PartitionMigrationStatus(MigrationStatusCode.MIGRATION_IN_PROGRESS, detail);
  }

  /**
   * Scans not-yet-exported records after {@code lowestExportedPosition}, looking for one stamped
   * with a previous application version. Stops the moment it finds a non-current-version record --
   * already conclusive -- or reaches the log head, having verified every pending record.
   *
   * @return {@code null} if every record up to the log head has already been exported
   */
  private PartitionMigrationStatus scanUnexportedRecordsForPreviousVersion(
      final long lowestExportedPosition) {
    try (final LogStreamReader reader = logStream.newLogStreamReader()) {
      if (!reader.seekToNextEvent(lowestExportedPosition)) {
        throw new IllegalStateException(
            "expected to find an event at or after position " + lowestExportedPosition);
      }
      final var metadata = new RecordMetadata();
      int scanned = 0;
      while (reader.hasNext()) {
        if (scanned >= migrationStatusScanMaxRecords) {
          return new PartitionMigrationStatus(
              MigrationStatusCode.UNKNOWN,
              "partition "
                  + partitionId.number()
                  + ": more than "
                  + migrationStatusScanMaxRecords
                  + " unexported records pending, cannot verify all of them are on the current"
                  + " version");
        }
        reader.next().readMetadata(metadata);
        scanned++;
        final var status =
            ExportingMigrationStatusCalculator.compute(
                partitionId.number(), true, metadata.getBrokerVersion().toString());
        if (status.code() != MigrationStatusCode.MIGRATED) {
          return status;
        }
      }
      return ExportingMigrationStatusCalculator.compute(partitionId.number(), true, null);
    }
  }

  /**
   * @param metadataVersion the version of the metadata to initialize the exporter with
   * @param initializeFrom the id of the exporter to initialize the metadata of the exporter from
   */
  public record ExporterInitializationInfo(long metadataVersion, String initializeFrom) {}

  private static class ExporterEventFilter implements EventFilter {

    private final RecordMetadataBlock decoder = new RecordMetadataBlock();
    private final Map<RecordType, Boolean> acceptRecordTypes;
    private final Map<ValueType, Boolean> acceptValueTypes;
    private final Map<Intent, Boolean> acceptIntents;

    ExporterEventFilter(
        final Map<RecordType, Boolean> acceptRecordTypes,
        final Map<ValueType, Boolean> acceptValueTypes,
        final Map<Intent, Boolean> acceptIntents) {
      this.acceptRecordTypes = acceptRecordTypes;
      this.acceptValueTypes = acceptValueTypes;
      this.acceptIntents = acceptIntents;
    }

    @Override
    public boolean applies(final LoggedEvent event) {
      decoder.wrap(event.getMetadata(), event.getMetadataOffset());

      final RecordType recordType = decoder.recordType();
      final ValueType valueType = decoder.valueType();
      final Intent intent = decoder.intent();

      try {
        return acceptRecordTypes.get(recordType)
            && acceptValueTypes.get(valueType)
            && acceptIntents.get(intent);
      } catch (final NullPointerException e) {
        // Log added to root cause https://github.com/camunda/camunda/issues/36621
        LOG.error(
            """
                NPE when applying event filter for event: {}
                - recordType={}, valueType={}, intent={}
                - acceptRecordTypes: {}
                - acceptValueTypes: {}
                - acceptIntents: {}""",
            event,
            recordType,
            valueType,
            intent,
            acceptRecordTypes,
            acceptValueTypes,
            acceptIntents.entrySet().stream()
                .map(
                    entry -> {
                      final var key = entry.getKey();
                      if (key == null) {
                        return "null: %s".formatted(entry.getValue());
                      }
                      return String.format(
                          "%s.%s: %s", key.getClass().getSimpleName(), key, entry.getValue());
                    })
                .toList());
        throw e;
      }
    }

    @Override
    public String toString() {
      return "ExporterEventFilter{"
          + "acceptRecordTypes="
          + acceptRecordTypes
          + ", acceptValueTypes="
          + acceptValueTypes
          + ", acceptIntents="
          + acceptIntents
          + '}';
    }
  }
}
