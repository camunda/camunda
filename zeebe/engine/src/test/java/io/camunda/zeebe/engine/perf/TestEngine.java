/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.perf;

import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfigurations;
import io.camunda.zeebe.engine.api.FanoutFactories;
import io.camunda.zeebe.engine.processing.EngineProcessors;
import io.camunda.zeebe.engine.processing.message.command.SubscriptionCommandSender;
import io.camunda.zeebe.engine.processing.streamprocessor.JobStreamer;
import io.camunda.zeebe.engine.processing.streamprocessor.ProbeNotifier;
import io.camunda.zeebe.engine.state.DefaultZeebeDbFactory;
import io.camunda.zeebe.engine.util.ProcessingExporterTransistor;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.engine.util.StreamProcessingComposite;
import io.camunda.zeebe.engine.util.TestInterPartitionCommandSender;
import io.camunda.zeebe.engine.util.TestStreams;
import io.camunda.zeebe.engine.util.client.DeploymentClient;
import io.camunda.zeebe.engine.util.client.JobActivationClient;
import io.camunda.zeebe.engine.util.client.ProcessDefinitionSuspensionClient;
import io.camunda.zeebe.engine.util.client.ProcessInstanceClient;
import io.camunda.zeebe.engine.util.client.PublishMessageClient;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.BufferedCommandIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessMessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.value.BufferedCommandRecordValue;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.clock.ActorClock;
import io.camunda.zeebe.scheduler.clock.DefaultActorClock;
import io.camunda.zeebe.stream.impl.StreamProcessorBuilder;
import io.camunda.zeebe.stream.impl.StreamProcessorMode;
import io.camunda.zeebe.test.util.AutoCloseableRule;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.util.FeatureFlags;
import java.io.IOException;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.rules.TemporaryFolder;

/** Helper class which should help to make it easy to create an engine for tests. */
public final class TestEngine {

  // performance tests build large states, a small RocksDB memory limit would skew the results
  private static final long LARGE_STATE_MEMORY_BYTES = 512L * 1024 * 1024;

  private final StreamProcessingComposite streamProcessingComposite;
  private final TestStreams testStreams;
  private final int partitionCount;

  private TestEngine(
      final int partitionId,
      final int partitionCount,
      final TestContext testContext,
      final InstantSource clock,
      final Consumer<StreamProcessorBuilder> processorConfiguration) {
    this.partitionCount = partitionCount;

    testStreams =
        new TestStreams(
            testContext.temporaryFolder(),
            testContext.autoCloseableRule(),
            testContext.actorScheduler(),
            clock);
    testStreams.withStreamProcessorMode(StreamProcessorMode.PROCESSING);
    // for performance reasons we want to enable batch processing
    testStreams.maxCommandsInBatch(100);

    testContext
        .autoCloseableRule()
        .manage(
            testStreams.createLogStream(
                StreamProcessingComposite.getLogName(partitionId), partitionId));

    streamProcessingComposite =
        new StreamProcessingComposite(
            testStreams,
            partitionId,
            DefaultZeebeDbFactory.defaultFactory(partitionCount, LARGE_STATE_MEMORY_BYTES),
            testContext.actorScheduler());

    final var interPartitionCommandSenders = new ArrayList<TestInterPartitionCommandSender>();
    final var featureFlags = FeatureFlags.createDefaultForTests();

    final var interPartitionCommandSender =
        new TestInterPartitionCommandSender(streamProcessingComposite::newLogStreamWriter);
    interPartitionCommandSenders.add(interPartitionCommandSender);
    testContext
        .autoCloseableRule()
        .manage(
            streamProcessingComposite.startTypedStreamProcessor(
                partitionId,
                (recordProcessorContext) ->
                    EngineProcessors.createEngineProcessors(
                            recordProcessorContext,
                            partitionCount,
                            new SubscriptionCommandSender(partitionId, interPartitionCommandSender),
                            interPartitionCommandSender,
                            featureFlags,
                            JobStreamer.noop(),
                            ProbeNotifier.noop(),
                            SearchClientsProxy.noop(),
                            new BrokerRequestAuthorizationConverter(
                                EngineSecurityConfigurations.defaultConfig()),
                            new SecretStoreRegistry(Map.of()),
                            FanoutFactories.NOT_CONNECTED)
                        .withListener(
                            new ProcessingExporterTransistor(
                                testStreams.getLogStream(
                                    StreamProcessingComposite.getLogName(partitionId)))),
                Optional.empty(),
                processorConfiguration,
                true));
    interPartitionCommandSenders.forEach(s -> s.initializeWriters(partitionCount));
  }

  public DeploymentClient createDeploymentClient() {
    return new DeploymentClient(streamProcessingComposite, (p) -> p.accept(1), partitionCount);
  }

  public ProcessInstanceClient createProcessInstanceClient() {
    return new ProcessInstanceClient(streamProcessingComposite);
  }

  public JobActivationClient createJobActivationClient() {
    return new JobActivationClient(streamProcessingComposite);
  }

  public ProcessDefinitionSuspensionClient createProcessDefinitionSuspensionClient() {
    return new ProcessDefinitionSuspensionClient(streamProcessingComposite).asAnonymousUser();
  }

  public PublishMessageClient createPublishMessageClient() {
    return new PublishMessageClient(streamProcessingComposite, partitionCount);
  }

  /**
   * Deploys {@code count} versions of a process, one deployment each, and returns their process
   * definition keys from version 1 upwards. {@code versionModel} gets the 1-based version and must
   * return a model that differs from the previous one, or the deployment creates no new version.
   * Resets the log every 1000 deployments, so large setups don't fill it. Each reset also sets the
   * {@link RecordingExporter} maximum wait time back to its default, so set it again after
   * deploying more than 1000 versions.
   */
  public List<Long> deployVersions(
      final int count, final IntFunction<BpmnModelInstance> versionModel) {
    final var keys = new ArrayList<Long>(count);
    for (int version = 1; version <= count; version++) {
      final var deployment =
          createDeploymentClient().withXmlResource(versionModel.apply(version)).deploy();
      keys.add(deployment.getValue().getProcessesMetadata().getFirst().getProcessDefinitionKey());
      if (version % 1000 == 0) {
        reset();
      }
    }
    return keys;
  }

  public void writeRecords(final RecordToWrite... recordsToWrite) {
    streamProcessingComposite.writeBatch(recordsToWrite);
  }

  /**
   * Appends {@code recordsToWrite} in batches of at most {@code chunkSize}. A single {@code
   * writeBatch} of many thousands of records exceeds the log's max append size; splitting keeps
   * each append within bounds while still landing every record.
   */
  public void writeRecordsInChunks(final int chunkSize, final RecordToWrite... recordsToWrite) {
    for (int start = 0; start < recordsToWrite.length; start += chunkSize) {
      final int end = Math.min(start + chunkSize, recordsToWrite.length);
      streamProcessingComposite.writeBatch(Arrays.copyOfRange(recordsToWrite, start, end));
    }
  }

  public static TestEngine createSinglePartitionEngine(final TestContext testContext) {
    return new TestEngine(1, 1, testContext, InstantSource.system(), cfg -> {});
  }

  public static TestEngine createSinglePartitionEngine(
      final TestContext testContext, final InstantSource clock) {
    return new TestEngine(1, 1, testContext, clock, cfg -> {});
  }

  public void reset() {
    RecordingExporter.reset();
    testStreams.resetLog();
  }

  /**
   * Builds a FEEL list literal {@code =[1,2,...,count]} for a parallel multi-instance collection.
   */
  public static String collectionExpression(final int count) {
    return "=["
        + IntStream.rangeClosed(1, count)
            .mapToObj(Integer::toString)
            .collect(Collectors.joining(","))
        + "]";
  }

  /**
   * Waits until {@code count} {@code REOPEN} commands for the given process instance's message
   * subscriptions have reached {@code BUFFERED}. Suspend closes every open subscription and buffers
   * a {@code REOPEN} once each close's async ack lands, so this trailing work can still be in
   * flight once {@code suspend()} itself returns.
   */
  public static void awaitReopenBuffered(final long processInstanceKey, final int count) {
    RecordingExporter.records()
        .withValueType(ValueType.BUFFERED_COMMAND)
        .withIntent(BufferedCommandIntent.BUFFERED)
        .filter(
            r -> {
              final var buffered = (BufferedCommandRecordValue) r.getValue();
              return buffered.getProcessInstanceKey() == processInstanceKey
                  && buffered.getValueType() == ValueType.PROCESS_MESSAGE_SUBSCRIPTION
                  && buffered.getIntent() == ProcessMessageSubscriptionIntent.REOPEN;
            })
        .limit(count)
        .count();
  }

  public static TestContext createTestContext() throws IOException {
    return createTestContext(new DefaultActorClock());
  }

  public static TestContext createTestContext(final ActorClock clock) throws IOException {
    final var autoCloseableRule = new AutoCloseableRule();
    final var temporaryFolder = new TemporaryFolder();
    temporaryFolder.create();
    final var actorScheduler =
        ActorScheduler.newActorScheduler()
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(1)
            .setActorClock(clock)
            .build();
    autoCloseableRule.manage(actorScheduler);
    actorScheduler.start();
    return new TestContext(actorScheduler, temporaryFolder, autoCloseableRule);
  }

  /**
   * Containing infrastructure related dependencies which might be shared between TestEngines.
   *
   * @param actorScheduler the scheduler which is used during tests
   * @param temporaryFolder the temporary folder where the log and runtime is written to
   * @param autoCloseableRule a collector of all to managed resources, which should be cleaned up
   *     later
   */
  public record TestContext(
      ActorScheduler actorScheduler,
      TemporaryFolder temporaryFolder,
      AutoCloseableRule autoCloseableRule) {

    /** Closes all managed resources and deletes the temporary folder. */
    public void close() {
      autoCloseableRule.close();
      temporaryFolder.delete();
    }
  }
}
