/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.util;

import static io.camunda.zeebe.engine.util.StreamProcessingComposite.getLogName;

import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.db.ZeebeDbFactory;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessorFactory;
import io.camunda.zeebe.engine.state.DefaultZeebeDbFactory;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.StreamProcessingComposite.StreamProcessorTestFactory;
import io.camunda.zeebe.engine.util.TestStreams.FluentLogWriter;
import io.camunda.zeebe.engine.util.client.CommandWriter;
import io.camunda.zeebe.logstreams.log.LogStreamWriter;
import io.camunda.zeebe.logstreams.util.ListLogStorage;
import io.camunda.zeebe.logstreams.util.TestLogStream;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.clock.ControlledActorClock;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerRule;
import io.camunda.zeebe.stream.api.CommandResponseWriter;
import io.camunda.zeebe.stream.api.StreamClock;
import io.camunda.zeebe.stream.impl.StreamProcessor;
import io.camunda.zeebe.stream.impl.StreamProcessorBuilder;
import io.camunda.zeebe.stream.impl.StreamProcessorContext;
import io.camunda.zeebe.stream.impl.StreamProcessorListener;
import io.camunda.zeebe.stream.impl.StreamProcessorMode;
import io.camunda.zeebe.test.util.AutoCloseableRule;
import io.camunda.zeebe.util.FileUtil;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.File;
import java.io.IOException;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import org.junit.rules.ExternalResource;
import org.junit.rules.RuleChain;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.TestRule;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StreamProcessorRule implements TestRule, CommandWriter {

  private static final Logger LOG = LoggerFactory.getLogger("io.camunda.zeebe.broker.test");

  private static final int PARTITION_ID = 1;

  // environment
  private final TemporaryFolder tempFolder;
  private final AutoCloseableRule closeables = new AutoCloseableRule();
  private final ControlledActorClock clock = new ControlledActorClock();
  private final ActorSchedulerRule actorSchedulerRule;
  private final ZeebeDbFactory zeebeDbFactory;
  private final int startPartitionId;
  private final int partitionCount;
  private final RuleChain chain;
  private TestStreams streams;
  private StreamProcessingComposite streamProcessingComposite;
  private ListLogStorage sharedStorage = null;
  private StreamProcessorMode streamProcessorMode = StreamProcessorMode.PROCESSING;
  private int maxCommandsInBatch = StreamProcessorContext.DEFAULT_MAX_COMMANDS_IN_BATCH;
  private @Nullable ClusterBehavior supportedClusterBehavior;

  public StreamProcessorRule() {
    this(new TemporaryFolder());
  }

  public StreamProcessorRule(final TemporaryFolder temporaryFolder) {
    this(PARTITION_ID, temporaryFolder);
  }

  public StreamProcessorRule(final int partitionId) {
    this(partitionId, 1, DefaultZeebeDbFactory.defaultFactory(), new TemporaryFolder());
  }

  public StreamProcessorRule(final int partitionId, final TemporaryFolder temporaryFolder) {
    this(partitionId, 1, DefaultZeebeDbFactory.defaultFactory(), temporaryFolder);
  }

  public StreamProcessorRule(
      final int startPartitionId,
      final int partitionCount,
      final ZeebeDbFactory dbFactory,
      final ListLogStorage sharedStorage) {
    this(startPartitionId, partitionCount, dbFactory, new TemporaryFolder());
    this.sharedStorage = sharedStorage;
  }

  public StreamProcessorRule(
      final int startPartitionId,
      final int partitionCount,
      final ZeebeDbFactory dbFactory,
      final TemporaryFolder temporaryFolder) {
    this.startPartitionId = startPartitionId;
    this.partitionCount = partitionCount;
    actorSchedulerRule = new ActorSchedulerRule(partitionCount, clock);

    final SetupRule rule = new SetupRule(startPartitionId, partitionCount);

    tempFolder = temporaryFolder;
    zeebeDbFactory = dbFactory;
    chain =
        RuleChain.outerRule(tempFolder)
            .around(actorSchedulerRule)
            .around(new CleanUpRule(tempFolder::getRoot))
            .around(closeables)
            .around(rule);
  }

  @Override
  public Statement apply(final Statement base, final Description description) {
    return chain.apply(base, description);
  }

  public StreamProcessorRule withStreamProcessorMode(
      final StreamProcessorMode streamProcessorMode) {
    this.streamProcessorMode = streamProcessorMode;
    return this;
  }

  public LogStreamWriter newLogStreamWriter(final int partitionId) {
    return streamProcessingComposite.newLogStreamWriter(partitionId);
  }

  public StreamProcessor startTypedStreamProcessor(final StreamProcessorTestFactory factory) {
    return startTypedStreamProcessor(factory, Optional.empty());
  }

  public StreamProcessor startTypedStreamProcessor(
      final StreamProcessorTestFactory factory,
      final Optional<StreamProcessorListener> streamProcessorListenerOpt) {
    return streamProcessingComposite.startTypedStreamProcessor(factory, streamProcessorListenerOpt);
  }

  public StreamProcessor startTypedStreamProcessor(
      final int partitionId,
      final TypedRecordProcessorFactory factory,
      final Optional<StreamProcessorListener> streamProcessorListenerOpt,
      final Consumer<StreamProcessorBuilder> processorConfiguration,
      final boolean awaitOpening) {
    return streamProcessingComposite.startTypedStreamProcessor(
        partitionId, factory, streamProcessorListenerOpt, processorConfiguration, awaitOpening);
  }

  public StreamProcessor startTypedStreamProcessor(
      final int partitionId,
      final TypedRecordProcessorFactory factory,
      final Optional<StreamProcessorListener> streamProcessorListenerOpt,
      final Consumer<StreamProcessorBuilder> processorConfiguration,
      final boolean awaitOpening,
      final EngineSecurityConfig securityConfig) {
    return streamProcessingComposite.startTypedStreamProcessor(
        partitionId,
        factory,
        streamProcessorListenerOpt,
        processorConfiguration,
        awaitOpening,
        securityConfig);
  }

  public void pauseProcessing(final int partitionId) {
    streamProcessingComposite.pauseProcessing(partitionId);
  }

  public void banInstanceInNewTransaction(final int partitionId, final long processInstanceKey) {
    streamProcessingComposite.banInstanceInNewTransaction(partitionId, processInstanceKey);
  }

  public void resumeProcessing(final int partitionId) {
    streamProcessingComposite.resumeProcessing(partitionId);
  }

  public void closeStreamProcessor(final int partitionId) {
    streamProcessingComposite.closeStreamProcessor(partitionId);
  }

  public StreamProcessor getStreamProcessor(final int partitionId) {
    return streamProcessingComposite.getStreamProcessor(partitionId);
  }

  public StreamClock getStreamClock(final int partitionId) {
    return streamProcessingComposite.getStreamClock(partitionId);
  }

  public MeterRegistry getMeterRegistry(final int partitionId) {
    return streamProcessingComposite.getMeterRegistry(partitionId);
  }

  public TestLogStream getLogStream(final int partitionId) {
    return streamProcessingComposite.getLogStream(partitionId);
  }

  public CommandResponseWriter getCommandResponseWriter() {
    return streams.getMockedResponseWriter();
  }

  public ControlledActorClock getClock() {
    return clock;
  }

  /**
   * Only for reads that do not go through the stream processor's transaction, as that is not safe
   * from another thread. Tests read through the {@link EngineRule} methods built on it.
   */
  MutableProcessingState getProcessingState() {
    return streamProcessingComposite.getProcessingState();
  }

  public StreamProcessorMode getStreamProcessorMode() {
    return streamProcessorMode;
  }

  public RecordStream events() {
    return events(startPartitionId);
  }

  public RecordStream events(final int partitionId) {
    return new RecordStream(streams.events(getLogName(partitionId)));
  }

  public void printAllRecords() {
    int partitionId = startPartitionId;
    for (int i = 0; i < partitionCount; i++) {
      final TestLogStream logStream = streams.getLogStream(getLogName(partitionId++));
      LogStreamPrinter.printRecords(logStream);
    }
  }

  public long writeBatch(final RecordToWrite... recordToWrites) {
    return streamProcessingComposite.writeBatch(recordToWrites);
  }

  public long writeBatch(final int partitionId, final RecordToWrite... recordToWrites) {
    return streamProcessingComposite.writeBatch(partitionId, recordToWrites);
  }

  @Override
  public long writeCommand(final Intent intent, final UnifiedRecordValue value) {
    return streamProcessingComposite.writeCommand(intent, value);
  }

  @Override
  public long writeCommand(
      final Intent intent, final UnifiedRecordValue value, final String... authorizedTenants) {
    return streamProcessingComposite.writeCommand(intent, value, authorizedTenants);
  }

  @Override
  public long writeCommand(
      final Intent intent,
      final String username,
      final UnifiedRecordValue recordValue,
      final String... authorizedTenants) {
    return streamProcessingComposite.writeCommand(intent, username, recordValue, authorizedTenants);
  }

  @Override
  public long writeCommand(final long key, final Intent intent, final UnifiedRecordValue value) {
    return streamProcessingComposite.writeCommand(key, intent, value);
  }

  @Override
  public long writeCommand(
      final Intent intent, final UnifiedRecordValue recordValue, final AuthInfo authorizations) {
    return streamProcessingComposite.writeCommand(intent, recordValue, authorizations);
  }

  @Override
  public long writeCommand(
      final long key,
      final Intent intent,
      final UnifiedRecordValue recordValue,
      final String... authorizedTenants) {
    return streamProcessingComposite.writeCommand(key, intent, recordValue, authorizedTenants);
  }

  @Override
  public long writeCommand(
      final long key,
      final Intent intent,
      final String username,
      final UnifiedRecordValue recordValue,
      final String... authorizedTenants) {
    return streamProcessingComposite.writeCommand(
        key, intent, username, recordValue, authorizedTenants);
  }

  @Override
  public long writeCommand(
      final long key,
      final int requestStreamId,
      final long requestId,
      final Intent intent,
      final UnifiedRecordValue recordValue,
      final String... authorizedTenants) {
    return streamProcessingComposite.writeCommand(
        key, requestStreamId, requestId, intent, recordValue, authorizedTenants);
  }

  @Override
  public long writeCommand(
      final int requestStreamId,
      final long requestId,
      final Intent intent,
      final UnifiedRecordValue recordValue,
      final String... authorizedTenants) {
    return streamProcessingComposite.writeCommand(
        requestStreamId, requestId, intent, recordValue, authorizedTenants);
  }

  @Override
  public long writeCommand(
      final long key,
      final int requestStreamId,
      final long requestId,
      final Intent intent,
      final String username,
      final UnifiedRecordValue recordValue,
      final String... authorizedTenants) {
    return streamProcessingComposite.writeCommand(
        key, requestStreamId, requestId, intent, username, recordValue, authorizedTenants);
  }

  @Override
  public long writeCommand(
      final long key,
      final int requestStreamId,
      final long requestId,
      final Intent intent,
      final AuthInfo authorizations,
      final UnifiedRecordValue recordValue) {
    return streamProcessingComposite.writeCommand(
        key, requestStreamId, requestId, intent, authorizations, recordValue);
  }

  @Override
  public long writeCommand(
      final int requestStreamId,
      final long requestId,
      final Intent intent,
      final UnifiedRecordValue value) {
    return streamProcessingComposite.writeCommand(requestStreamId, requestId, intent, value);
  }

  @Override
  public long writeCommand(
      final int requestStreamId,
      final long requestId,
      final Intent intent,
      final UnifiedRecordValue value,
      final String username) {
    return streamProcessingComposite.writeCommand(
        requestStreamId, requestId, intent, value, username);
  }

  @Override
  public long writeCommandOnPartition(
      final int partitionId, final UnaryOperator<FluentLogWriter> builder) {
    return streamProcessingComposite.writeCommandOnPartition(partitionId, builder);
  }

  @Override
  public long writeCommandOnPartition(
      final int partition, final Intent intent, final UnifiedRecordValue value) {
    return streamProcessingComposite.writeCommandOnPartition(partition, intent, value);
  }

  @Override
  public long writeCommandOnPartition(
      final int partitionId,
      final Intent intent,
      final UnifiedRecordValue recordValue,
      final String username) {
    return streamProcessingComposite.writeCommandOnPartition(
        partitionId, intent, recordValue, username);
  }

  @Override
  public long writeCommandOnPartition(
      final int partition, final long key, final Intent intent, final UnifiedRecordValue value) {
    return streamProcessingComposite.writeCommandOnPartition(partition, key, intent, value);
  }

  @Override
  public long writeCommandOnPartition(
      final int partition,
      final long key,
      final Intent intent,
      final UnifiedRecordValue value,
      final AuthInfo authorizations) {
    return streamProcessingComposite.writeCommandOnPartition(
        partition, key, intent, value, authorizations);
  }

  @Override
  public long writeCommandOnPartition(
      final int partition,
      final long key,
      final Intent intent,
      final UnifiedRecordValue value,
      final String... authorizedTenants) {
    return streamProcessingComposite.writeCommandOnPartition(
        partition, key, intent, value, authorizedTenants);
  }

  @Override
  public long writeCommandOnPartition(
      final int partitionId,
      final long key,
      final Intent intent,
      final String username,
      final UnifiedRecordValue recordValue,
      final String... authorizedTenants) {
    return streamProcessingComposite.writeCommandOnPartition(
        partitionId, key, intent, username, recordValue, authorizedTenants);
  }

  public void snapshot() {
    snapshot(startPartitionId);
  }

  public void snapshot(final int partitionId) {
    streamProcessingComposite.snapshot(partitionId);
  }

  public void maxCommandsInBatch(final int maxCommandsInBatch) {
    this.maxCommandsInBatch = maxCommandsInBatch;
  }

  /** Applies to every stream processor started from now on, also after a restart. */
  public void withSupportedClusterBehavior(final ClusterBehavior supportedClusterBehavior) {
    this.supportedClusterBehavior = supportedClusterBehavior;
    if (streams != null) {
      streams.withSupportedClusterBehavior(supportedClusterBehavior);
    }
  }

  public ActorScheduler getActorScheduler() {
    return actorSchedulerRule.get();
  }

  private class SetupRule extends ExternalResource {

    private final int startPartitionId;
    private final int partitionCount;

    SetupRule(final int startPartitionId, final int partitionCount) {
      this.startPartitionId = startPartitionId;
      this.partitionCount = partitionCount;
    }

    @Override
    protected void before() {
      streams = new TestStreams(tempFolder, closeables, actorSchedulerRule.get(), clock);
      streams.withStreamProcessorMode(streamProcessorMode);
      streams.maxCommandsInBatch(maxCommandsInBatch);
      if (supportedClusterBehavior != null) {
        streams.withSupportedClusterBehavior(supportedClusterBehavior);
      }

      int partitionId = startPartitionId;
      for (int i = 0; i < partitionCount; i++) {
        if (sharedStorage != null) {
          streams.createLogStream(getLogName(partitionId), partitionId++, sharedStorage);
        } else {
          streams.createLogStream(getLogName(partitionId), partitionId++);
        }
      }

      streamProcessingComposite =
          new StreamProcessingComposite(
              streams, startPartitionId, zeebeDbFactory, actorSchedulerRule.get());
    }

    @Override
    protected void after() {
      streams = null;
      streamProcessingComposite = null;
    }
  }

  private class CleanUpRule extends ExternalResource {

    private File root;
    private final Supplier<File> rootSupplier;

    CleanUpRule(final Supplier<File> rootSupplier) {
      this.rootSupplier = rootSupplier;
    }

    @Override
    protected void before() {
      root = rootSupplier.get();
    }

    @Override
    protected void after() {
      try {
        LOG.debug("Clean up test files on path {}", root);
        FileUtil.deleteFolder(root.toPath());
      } catch (final IOException e) {
        LOG.error("Error on deleting root test folder", e);
      }
    }
  }
}
