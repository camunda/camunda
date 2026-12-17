/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.util;

import static io.camunda.zeebe.test.util.record.RecordingExporter.jobRecords;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.fanout.client.FanoutFactory;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.security.configuration.EngineSecurityConfigurations;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.db.DbKey;
import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.api.FanoutFactories;
import io.camunda.zeebe.engine.processing.EngineProcessors;
import io.camunda.zeebe.engine.processing.message.command.SubscriptionCommandSender;
import io.camunda.zeebe.engine.processing.streamprocessor.JobStreamer;
import io.camunda.zeebe.engine.processing.streamprocessor.ProbeNotifier;
import io.camunda.zeebe.engine.state.DefaultZeebeDbFactory;
import io.camunda.zeebe.engine.state.ProcessingDbState;
import io.camunda.zeebe.engine.state.immutable.RoutingState;
import io.camunda.zeebe.engine.state.message.PendingSubscriptions;
import io.camunda.zeebe.engine.state.message.TransientPendingSubscriptionState.PendingSubscription;
import io.camunda.zeebe.engine.state.migration.DbMigratorImpl;
import io.camunda.zeebe.engine.util.TestInterPartitionCommandSender.CommandInterceptor;
import io.camunda.zeebe.engine.util.client.AdHocSubProcessActivityClient;
import io.camunda.zeebe.engine.util.client.AgentHistoryClient;
import io.camunda.zeebe.engine.util.client.AgentInstanceClient;
import io.camunda.zeebe.engine.util.client.AuthorizationClient;
import io.camunda.zeebe.engine.util.client.BatchOperationClient;
import io.camunda.zeebe.engine.util.client.ClockClient;
import io.camunda.zeebe.engine.util.client.ClusterBehaviorClient;
import io.camunda.zeebe.engine.util.client.ClusterVariableClient;
import io.camunda.zeebe.engine.util.client.ConditionalEvaluationClient;
import io.camunda.zeebe.engine.util.client.DecisionEvaluationClient;
import io.camunda.zeebe.engine.util.client.DeploymentClient;
import io.camunda.zeebe.engine.util.client.ExpressionClient;
import io.camunda.zeebe.engine.util.client.GlobalListenerBatchClient;
import io.camunda.zeebe.engine.util.client.GlobalListenerClient;
import io.camunda.zeebe.engine.util.client.GroupClient;
import io.camunda.zeebe.engine.util.client.HistoryDeletionClient;
import io.camunda.zeebe.engine.util.client.IdentitySetupClient;
import io.camunda.zeebe.engine.util.client.IncidentClient;
import io.camunda.zeebe.engine.util.client.JobActivationClient;
import io.camunda.zeebe.engine.util.client.JobClient;
import io.camunda.zeebe.engine.util.client.JobMetricsBatchClient;
import io.camunda.zeebe.engine.util.client.MappingRuleClient;
import io.camunda.zeebe.engine.util.client.MessageCorrelationClient;
import io.camunda.zeebe.engine.util.client.ProbeClient;
import io.camunda.zeebe.engine.util.client.ProcessDefinitionSuspensionClient;
import io.camunda.zeebe.engine.util.client.ProcessInstanceClient;
import io.camunda.zeebe.engine.util.client.PublishMessageClient;
import io.camunda.zeebe.engine.util.client.ResourceDeletionClient;
import io.camunda.zeebe.engine.util.client.ResourceFetchClient;
import io.camunda.zeebe.engine.util.client.RoleClient;
import io.camunda.zeebe.engine.util.client.ScaleClient;
import io.camunda.zeebe.engine.util.client.SignalClient;
import io.camunda.zeebe.engine.util.client.TenantClient;
import io.camunda.zeebe.engine.util.client.UsageMetricClient;
import io.camunda.zeebe.engine.util.client.UserClient;
import io.camunda.zeebe.engine.util.client.UserTaskClient;
import io.camunda.zeebe.engine.util.client.UserTaskLookupClient;
import io.camunda.zeebe.engine.util.client.VariableClient;
import io.camunda.zeebe.logstreams.log.LoggedEvent;
import io.camunda.zeebe.logstreams.util.ListLogStorage;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.intent.AuthorizationIntent;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.IdentitySetupIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.clock.ControlledActorClock;
import io.camunda.zeebe.stream.api.CommandResponseWriter;
import io.camunda.zeebe.stream.api.IncompatibleStateException;
import io.camunda.zeebe.stream.api.StreamClock;
import io.camunda.zeebe.stream.impl.ClusterContextImpl;
import io.camunda.zeebe.stream.impl.StreamProcessor;
import io.camunda.zeebe.stream.impl.StreamProcessor.Phase;
import io.camunda.zeebe.stream.impl.StreamProcessorListener;
import io.camunda.zeebe.stream.impl.StreamProcessorMode;
import io.camunda.zeebe.test.util.TestUtil;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher.ResetMode;
import io.camunda.zeebe.util.FeatureFlags;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.awaitility.Awaitility;
import org.junit.rules.ExternalResource;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;

public final class EngineRule extends ExternalResource {

  private static final int PARTITION_ID = Protocol.DEPLOYMENT_PARTITION;
  private final StreamProcessorRule environmentRule;
  private final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();
  private ResetRecordingExporterTestWatcherMode resetRecordingExporterTestWatcherMode =
      ResetRecordingExporterTestWatcherMode.BEFORE_EACH_TEST;
  private final int partitionCount;
  private boolean awaitIdentitySetup = false;
  private ResetRecordingExporterMode awaitIdentitySetupResetMode =
      ResetRecordingExporterMode.AFTER_IDENTITY_SETUP;
  private boolean initializeRoutingState = true;

  private LongConsumer onProcessedCallback = position -> {};
  private Consumer<LoggedEvent> onSkippedCallback = record -> {};
  private Consumer<IncompatibleStateException> onIncompatibleState = failure -> {};

  private long lastProcessedPosition = -1L;
  private JobStreamer jobStreamer = JobStreamer.noop();
  private ProbeNotifier probeNotifier = ProbeNotifier.noop();
  private SecretStoreRegistry secretStoreRegistry = new SecretStoreRegistry(Map.of());
  private FanoutFactory hubFanoutFactory = FanoutFactories.NOT_CONNECTED;

  private final FeatureFlags featureFlags = FeatureFlags.createDefaultForTests();
  private ArrayList<TestInterPartitionCommandSender> interPartitionCommandSenders;
  private boolean securityAuthorizationsEnabled = false;
  private boolean securityMultiTenancyChecksEnabled = false;
  private Consumer<EngineSecurityConfig> securityConfigModifier = cfg -> {};
  private Consumer<EngineConfiguration> engineConfigModifier =
      cfg -> {
        // identity setup is disabled by default so we can have deterministic writes
        // if you need it enabled, use #withIdentitySetup
        cfg.setEnableIdentitySetup(false);
        cfg.setEnableRpaReexportMigration(false);
        cfg.setEnableProcessDefinitionRestore(false);
      };
  private BiConsumer<Integer, EngineConfiguration> partitionEngineConfigModifier =
      (partitionId, cfg) -> {};
  private SearchClientsProxy searchClientsProxy;
  private BrokerRequestAuthorizationConverter brokerRequestAuthorizationConverter;
  private Optional<RoutingState> initialRoutingState = Optional.empty();

  private EngineRule(final int partitionCount) {
    this(partitionCount, null);
  }

  private EngineRule(final int partitionCount, final ListLogStorage sharedStorage) {
    this.partitionCount = partitionCount;
    environmentRule =
        new StreamProcessorRule(
            PARTITION_ID,
            partitionCount,
            DefaultZeebeDbFactory.defaultFactory(partitionCount),
            sharedStorage);
  }

  public static EngineRule singlePartition() {
    return new EngineRule(1);
  }

  public static EngineRule multiplePartition(final int partitionCount) {
    return new EngineRule(partitionCount);
  }

  public static EngineRule withSharedStorage(final ListLogStorage listLogStorage) {
    return new EngineRule(1, listLogStorage);
  }

  @Override
  public Statement apply(final Statement base, final Description description) {
    Statement statement = recordingExporterTestWatcher.apply(base, description);
    statement = super.apply(statement, description);
    return environmentRule.apply(statement, description);
  }

  @Override
  protected void before() {
    if (EnumSet.of(
            ResetRecordingExporterTestWatcherMode.ONLY_BEFORE_AND_AFTER_ALL_TESTS,
            ResetRecordingExporterTestWatcherMode.BEFORE_ALL_TESTS_AND_AFTER_EACH_TEST)
        .contains(resetRecordingExporterTestWatcherMode)) {
      RecordingExporter.reset();
    }
    start();
    if (awaitIdentitySetup) {
      awaitIdentitySetup();
    }
  }

  @Override
  protected void after() {
    if (resetRecordingExporterTestWatcherMode
        == ResetRecordingExporterTestWatcherMode.ONLY_BEFORE_AND_AFTER_ALL_TESTS) {
      RecordingExporter.reset();
    }
  }

  public void start() {
    start(environmentRule.getStreamProcessorMode(), true);
  }

  public void start(final StreamProcessorMode mode, final boolean awaitOpening) {
    startProcessors(mode, awaitOpening);
  }

  public void stop() {
    forEachPartition(environmentRule::closeStreamProcessor);
  }

  public EngineRule withIdentitySetup() {
    awaitIdentitySetup = true;
    withEngineConfig(c -> c.setEnableIdentitySetup(true));
    return this;
  }

  public EngineRule withIdentitySetup(
      final ResetRecordingExporterMode awaitIdentitySetupResetMode) {
    if (awaitIdentitySetupResetMode == ResetRecordingExporterMode.NO_RESET_AFTER_IDENTITY_SETUP
        && resetRecordingExporterTestWatcherMode
            == ResetRecordingExporterTestWatcherMode.BEFORE_EACH_TEST) {
      throw new IllegalStateException(
          """
          Expected to not reset RecordingExporter after identity setup, \
          but the RecordingExporterTestWatcher is configured to reset before each test. \
          This would mean that the identity setup is still not included in the recording exporter. \
          If you want to include the identity setup in the recording exporter, please call \
          .withResetRecordingExporterTestWatcherMode on the EngineRule to change the reset mode, \
          and choose one of the following modes:
          - ResetRecordingExporterTestWatcherMode.ONLY_BEFORE_AND_AFTER_ALL_TESTS
          - ResetRecordingExporterTestWatcherMode.BEFORE_ALL_TESTS_AND_AFTER_EACH_TEST

          Additionally, ensure that the RecordingExporterTestWatcher is not explicitly set up in the
          test class.
          """);
    }
    this.awaitIdentitySetupResetMode = awaitIdentitySetupResetMode;
    return withIdentitySetup();
  }

  public EngineRule withJobStreamer(final JobStreamer jobStreamer) {
    this.jobStreamer = jobStreamer;
    return this;
  }

  public EngineRule withProbeNotifier(final ProbeNotifier probeNotifier) {
    this.probeNotifier = probeNotifier;
    return this;
  }

  public EngineRule withSecretStoreRegistry(final SecretStoreRegistry secretStoreRegistry) {
    this.secretStoreRegistry = secretStoreRegistry;
    return this;
  }

  public EngineRule withFeatureFlags(final Consumer<FeatureFlags> modifier) {
    modifier.accept(featureFlags);
    return this;
  }

  public EngineRule withOnProcessedCallback(final LongConsumer onProcessedCallback) {
    this.onProcessedCallback = this.onProcessedCallback.andThen(onProcessedCallback);
    return this;
  }

  /**
   * Receives what a stream processor forwards to its owner when it cannot run the partition's
   * state, like the broker does.
   */
  public EngineRule withOnIncompatibleState(
      final Consumer<IncompatibleStateException> onIncompatibleState) {
    this.onIncompatibleState = onIncompatibleState;
    return this;
  }

  public EngineRule withOnSkippedCallback(final Consumer<LoggedEvent> onSkippedCallback) {
    this.onSkippedCallback = this.onSkippedCallback.andThen(onSkippedCallback);
    return this;
  }

  public EngineRule withStreamProcessorMode(final StreamProcessorMode streamProcessorMode) {
    environmentRule.withStreamProcessorMode(streamProcessorMode);
    return this;
  }

  public EngineRule withSecurityConfig(final Consumer<EngineSecurityConfig> modifier) {
    securityConfigModifier = securityConfigModifier.andThen(modifier);
    return this;
  }

  public EngineRule withAuthorizationsEnabled(final boolean enabled) {
    securityAuthorizationsEnabled = enabled;
    return this;
  }

  public EngineRule withMultiTenancyChecksEnabled(final boolean enabled) {
    securityMultiTenancyChecksEnabled = enabled;
    return this;
  }

  /** The fan-out client that a hub-managed partition 1 reads the feed of Hub with. */
  public EngineRule withHubFanoutFactory(final FanoutFactory hubFanoutFactory) {
    this.hubFanoutFactory = hubFanoutFactory;
    return this;
  }

  /**
   * The cluster behavior the engine supports, like a broker's catalog and version. Defaults to the
   * real catalog with this binary's version. Can be changed between {@link #stop()} and {@link
   * #start()}.
   */
  public EngineRule withSupportedClusterBehavior(final ClusterBehavior supportedClusterBehavior) {
    environmentRule.withSupportedClusterBehavior(supportedClusterBehavior);
    return this;
  }

  public EngineRule withEngineConfig(final Consumer<EngineConfiguration> modifier) {
    engineConfigModifier = engineConfigModifier.andThen(modifier);
    return this;
  }

  /**
   * Modifies the engine configuration of a single partition, applied after the modifiers given to
   * {@link #withEngineConfig(Consumer)}. Lets a test give partitions different settings.
   */
  public EngineRule withPartitionEngineConfig(
      final BiConsumer<Integer, EngineConfiguration> modifier) {
    partitionEngineConfigModifier = partitionEngineConfigModifier.andThen(modifier);
    return this;
  }

  public EngineRule withSearchClientsProxy(final SearchClientsProxy searchClientsProxy) {
    this.searchClientsProxy = searchClientsProxy;
    return this;
  }

  public EngineRule withBrokerRequestAuthorizationConverter(
      final BrokerRequestAuthorizationConverter authorizationConverter) {
    brokerRequestAuthorizationConverter = authorizationConverter;
    return this;
  }

  public EngineRule withInitializeRoutingState(final boolean initializeRoutingState) {
    this.initializeRoutingState = initializeRoutingState;
    return this;
  }

  public EngineRule withInitialRoutingState(final RoutingState routingInfo) {
    initializeRoutingState = false;
    initialRoutingState = Optional.of(routingInfo);
    return this;
  }

  public EngineRule withResetRecordingExporterTestWatcherMode(
      final ResetRecordingExporterTestWatcherMode resetMode) {
    resetRecordingExporterTestWatcherMode = resetMode;
    return switch (resetMode) {
      case ONLY_BEFORE_AND_AFTER_ALL_TESTS -> {
        // so, never on individual tests
        recordingExporterTestWatcher.withResetMode(ResetMode.NEVER);
        yield this;
      }
      case BEFORE_EACH_TEST -> {
        recordingExporterTestWatcher.withResetMode(ResetMode.ON_STARTING);
        yield this;
      }
      case BEFORE_ALL_TESTS_AND_AFTER_EACH_TEST -> {
        recordingExporterTestWatcher.withResetMode(ResetMode.ON_FINISHED);
        yield this;
      }
    };
  }

  private void startProcessors(final StreamProcessorMode mode, final boolean awaitOpening) {
    interPartitionCommandSenders = new ArrayList<>();

    final var securityConfig =
        EngineSecurityConfigurations.defaultConfig()
            .withAuthorizationsEnabled(securityAuthorizationsEnabled)
            .withMultiTenancyChecksEnabled(securityMultiTenancyChecksEnabled);
    securityConfigModifier.accept(securityConfig);

    forEachPartition(
        partitionId -> {
          final var interPartitionCommandSender =
              new TestInterPartitionCommandSender(environmentRule::newLogStreamWriter);
          interPartitionCommandSenders.add(interPartitionCommandSender);
          environmentRule.startTypedStreamProcessor(
              partitionId,
              (recordProcessorContext) -> {
                if (initializeRoutingState) {
                  final DbMigratorImpl migrator =
                      new DbMigratorImpl(
                          false,
                          new ClusterContextImpl(partitionCount),
                          recordProcessorContext.getProcessingState(),
                          null);

                  migrator.runMigrations();
                } else if (initialRoutingState.isPresent()) {
                  final var state = initialRoutingState.get();
                  final var dbRoutingState =
                      recordProcessorContext.getProcessingState().getRoutingState();
                  dbRoutingState.initializeRoutingInfo(state.currentPartitions().size());
                  dbRoutingState.setMessageCorrelation(state.messageCorrelation());
                  dbRoutingState.setDesiredPartitions(state.desiredPartitions(), 0L);
                }

                engineConfigModifier.accept(recordProcessorContext.getConfig());
                partitionEngineConfigModifier.accept(
                    partitionId, recordProcessorContext.getConfig());
                return EngineProcessors.createEngineProcessors(
                        recordProcessorContext,
                        partitionCount,
                        new SubscriptionCommandSender(partitionId, interPartitionCommandSender),
                        interPartitionCommandSender,
                        featureFlags,
                        jobStreamer,
                        probeNotifier,
                        searchClientsProxy,
                        brokerRequestAuthorizationConverter,
                        secretStoreRegistry,
                        hubFanoutFactory)
                    .withListener(
                        new ProcessingExporterTransistor(
                            environmentRule.getLogStream(partitionId)));
              },
              Optional.of(
                  new StreamProcessorListener() {
                    @Override
                    public void onProcessed(final long processedPosition) {
                      lastProcessedPosition = Math.max(lastProcessedPosition, processedPosition);
                      onProcessedCallback.accept(processedPosition);
                    }

                    @Override
                    public void onSkipped(final LoggedEvent skippedRecord) {
                      lastProcessedPosition =
                          Math.max(lastProcessedPosition, skippedRecord.getPosition());
                      onSkippedCallback.accept(skippedRecord);
                    }
                  }),
              cfg -> cfg.streamProcessorMode(mode).onIncompatibleState(onIncompatibleState),
              // when in replay mode, onRecovered callback is never called
              awaitOpening && mode != StreamProcessorMode.REPLAY,
              securityConfig);
        });
    interPartitionCommandSenders.forEach(s -> s.initializeWriters(partitionCount));
  }

  public void snapshot() {
    environmentRule.snapshot();
  }

  public void snapshot(final int partitionId) {
    environmentRule.snapshot(partitionId);
  }

  public void forEachPartition(final Consumer<Integer> partitionIdConsumer) {
    int partitionId = PARTITION_ID;
    for (int i = 0; i < partitionCount; i++) {
      partitionIdConsumer.accept(partitionId++);
    }
  }

  public void increaseTime(final Duration duration) {
    final var streamProcessor = environmentRule.getStreamProcessor(PARTITION_ID);
    if (streamProcessor.getCurrentPhase().join() == Phase.PROCESSING) {
      // When time traveling, we're generally want to make sure that the entire state machine cycle
      // for processing a record is completed, including the execution of post-commit tasks. For
      // example, we're often interested in scheduled timers when time traveling in tests, for which
      // the due date checker is scheduled through a post-commit task. When the engine has reached
      // the end of the log, all post-commit tasks have also been applied, because the state machine
      // will have executed them before switching the hasReachEnd flag.
      Awaitility.await("Expect that engine reaches the end of the log before increasing the time")
          .until(this::hasReachedEnd);
    }

    environmentRule.getClock().addTime(duration);
  }

  public void replay() {
    forEachPartition(
        partitionId -> {
          try {
            environmentRule.closeStreamProcessor(partitionId);
          } catch (final Exception e) {
            throw new RuntimeException(e);
          }
        });

    final int lastSize = RecordingExporter.getRecords().size();
    // we need to reset the record exporter
    RecordingExporter.reset();

    startProcessors(StreamProcessorMode.PROCESSING, true);
    TestUtil.waitUntil(
        () -> RecordingExporter.getRecords().size() >= lastSize,
        "Failed to replay all events, only re-exported %d but expected %d",
        RecordingExporter.getRecords().size(),
        lastSize);
  }

  public List<Integer> getPartitionIds() {
    return IntStream.range(PARTITION_ID, PARTITION_ID + partitionCount)
        .boxed()
        .collect(Collectors.toList());
  }

  public ControlledActorClock getClock() {
    return environmentRule.getClock();
  }

  /**
   * Returns the records written to the first partition's log, read with a fresh reader. Unlike
   * {@link RecordingExporter}, this does not depend on how far the export has progressed.
   */
  public RecordStream events() {
    return environmentRule.events();
  }

  /** Like {@link #events()}, for the given partition. */
  public RecordStream events(final int partitionId) {
    return environmentRule.events(partitionId);
  }

  /**
   * Returns the process message subscriptions waiting for a reply from the message partition. They
   * are kept in a thread-safe map in memory, so unlike the rest of the processing state they can be
   * read while the partition processes.
   */
  public List<PendingSubscription> getPendingProcessMessageSubscriptions() {
    return PendingSubscriptions.of(
        environmentRule.getProcessingState().getTransientPendingSubscriptionState());
  }

  public StreamProcessor getStreamProcessor(final int partitionId) {
    return environmentRule.getStreamProcessor(partitionId);
  }

  public StreamClock getStreamClock() {
    return getStreamClock(PARTITION_ID);
  }

  public StreamClock getStreamClock(final int partitionId) {
    return environmentRule.getStreamClock(partitionId);
  }

  public MeterRegistry getMeterRegistry() {
    return getMeterRegistry(PARTITION_ID);
  }

  public MeterRegistry getMeterRegistry(final int partitionId) {
    return environmentRule.getMeterRegistry(partitionId);
  }

  public long getLastProcessedPosition() {
    return lastProcessedPosition;
  }

  public DeploymentClient deployment() {
    return new DeploymentClient(environmentRule, this::forEachPartition, partitionCount);
  }

  public ProcessInstanceClient processInstance() {
    return new ProcessInstanceClient(environmentRule);
  }

  public DecisionEvaluationClient decision() {
    return new DecisionEvaluationClient(environmentRule);
  }

  public PublishMessageClient message() {
    return new PublishMessageClient(environmentRule, partitionCount);
  }

  public MessageCorrelationClient messageCorrelation() {
    return new MessageCorrelationClient(environmentRule, partitionCount);
  }

  public VariableClient variables() {
    return new VariableClient(environmentRule);
  }

  public ClusterVariableClient clusterVariables() {
    return new ClusterVariableClient(environmentRule);
  }

  public JobMetricsBatchClient jobMetricsBatch() {
    return new JobMetricsBatchClient(environmentRule);
  }

  public ExpressionClient expression() {
    return new ExpressionClient(environmentRule);
  }

  public ProbeClient probe() {
    return new ProbeClient(environmentRule, () -> getClock().getCurrentTimeInMillis());
  }

  public JobActivationClient jobs() {
    return new JobActivationClient(environmentRule);
  }

  public JobClient job() {
    return new JobClient(environmentRule);
  }

  public IncidentClient incident() {
    return new IncidentClient(environmentRule);
  }

  public ResourceDeletionClient resourceDeletion() {
    return new ResourceDeletionClient(environmentRule);
  }

  public ProcessDefinitionSuspensionClient processDefinitionSuspension() {
    return new ProcessDefinitionSuspensionClient(environmentRule);
  }

  public ResourceFetchClient resourceFetch() {
    return new ResourceFetchClient(environmentRule);
  }

  public AdHocSubProcessActivityClient adHocSubProcessActivity() {
    return new AdHocSubProcessActivityClient(environmentRule);
  }

  public AgentInstanceClient agentInstances() {
    return new AgentInstanceClient(environmentRule);
  }

  public AgentHistoryClient agentHistories() {
    return new AgentHistoryClient(environmentRule);
  }

  public SignalClient signal() {
    return new SignalClient(environmentRule);
  }

  public ConditionalEvaluationClient conditionalEvaluation() {
    return new ConditionalEvaluationClient(environmentRule);
  }

  public UserTaskClient userTask() {
    return new UserTaskClient(environmentRule);
  }

  public UserTaskLookupClient userTaskLookup() {
    return new UserTaskLookupClient(environmentRule);
  }

  public UserClient user() {
    return new UserClient(environmentRule);
  }

  public IdentitySetupClient identitySetup() {
    return new IdentitySetupClient(environmentRule);
  }

  public AuthorizationClient authorization() {
    return new AuthorizationClient(environmentRule);
  }

  public RoleClient role() {
    return new RoleClient(environmentRule);
  }

  public TenantClient tenant() {
    return new TenantClient(environmentRule);
  }

  public MappingRuleClient mappingRule() {
    return new MappingRuleClient(environmentRule);
  }

  public GroupClient group() {
    return new GroupClient(environmentRule);
  }

  public BatchOperationClient batchOperation() {
    return new BatchOperationClient(environmentRule);
  }

  public UsageMetricClient usageMetrics() {
    return new UsageMetricClient(environmentRule);
  }

  public Record<JobRecordValue> createJob(final String type, final String processId) {
    return createJob(type, processId, Collections.emptyMap());
  }

  public Record<JobRecordValue> createJob(
      final String type, final String processId, final Map<String, Object> variables) {
    return createJob(type, processId, variables, TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  }

  public Record<JobRecordValue> createJob(
      final String type,
      final String processId,
      final Map<String, Object> variables,
      final String tenantId) {
    deployment()
        .withXmlResource(
            processId + ".bpmn",
            Bpmn.createExecutableProcess(processId)
                .startEvent("start")
                .serviceTask("task", b -> b.zeebeJobType(type).done())
                .endEvent("end")
                .done())
        .withTenantId(tenantId)
        .deploy();

    final long instanceKey =
        processInstance()
            .ofBpmnProcessId(processId)
            .withVariables(variables)
            .withTenantId(tenantId)
            .create();

    return jobRecords(JobIntent.CREATED)
        .withType(type)
        .withTenantId(tenantId)
        .filter(r -> r.getValue().getProcessInstanceKey() == instanceKey)
        .getFirst();
  }

  public long writeRecords(final RecordToWrite... records) {
    return environmentRule.writeBatch(records);
  }

  public long writeRecordsOnPartition(final int partitionId, final RecordToWrite... records) {
    return environmentRule.writeBatch(partitionId, records);
  }

  public long writeCommandOnPartition(
      final int partitionId, final long key, final Intent intent, final UnifiedRecordValue value) {
    return environmentRule.writeCommandOnPartition(partitionId, key, intent, value);
  }

  public CommandResponseWriter getCommandResponseWriter() {
    return environmentRule.getCommandResponseWriter();
  }

  public void pauseProcessing(final int partitionId) {
    environmentRule.pauseProcessing(partitionId);
  }

  public void banInstanceInNewTransaction(final int partitionId, final long processInstanceKey) {
    environmentRule.banInstanceInNewTransaction(partitionId, processInstanceKey);
  }

  public void resumeProcessing(final int partitionId) {
    environmentRule.resumeProcessing(partitionId);
  }

  public Map<ZbColumnFamilies, Map<Object, Object>> collectState() {

    final var keyInstance = new VersatileBlob();
    final var valueInstance = new VersatileBlob();

    return Arrays.stream(ZbColumnFamilies.values())
        .collect(
            Collectors.toMap(
                Function.identity(),
                columnFamily -> {
                  final var entries = new HashMap<>();
                  ((ProcessingDbState) environmentRule.getProcessingState())
                      .forEach(
                          columnFamily,
                          keyInstance,
                          valueInstance,
                          (key, value) ->
                              entries.put(
                                  Arrays.toString(
                                      BufferUtil.cloneBuffer(key.getDirectBuffer())
                                          .byteArray()), // the key is written as plain bytes
                                  MsgPackConverter.convertToJson(value.getDirectBuffer())));
                  return entries;
                }));
  }

  public void awaitIdentitySetup() {
    // The INITIALIZED event payload is intentionally empty (see IdentitySetupInitializeProcessor).
    // Authorization count is read from the INITIALIZE command instead, which still carries it.
    final var identitySetup =
        RecordingExporter.identitySetupRecords(IdentitySetupIntent.INITIALIZE).getFirst();

    /*
     * We'll need to await for the identity setup to be completed before proceeding, but it's not
     * easy to know what to wait for. The INITIALIZED event is written before all the follow-up
     * commands are processed, so we can't wait just for that. Instead, we need to wait for all the
     * authorizations to be created on all partitions as well.
     */
    final int totalAmountOfAuthorizationsCreated =
        identitySetup.getValue().getAuthorizations().size();
    if (partitionCount > 1) {
      RecordingExporter.commandDistributionRecords(CommandDistributionIntent.FINISHED)
          .withDistributionIntent(AuthorizationIntent.CREATE)
          .skip(totalAmountOfAuthorizationsCreated - 1)
          .await();
    } else {
      RecordingExporter.authorizationRecords(AuthorizationIntent.CREATED)
          .skip(totalAmountOfAuthorizationsCreated - 1)
          .await();
    }

    if (awaitIdentitySetupResetMode == ResetRecordingExporterMode.AFTER_IDENTITY_SETUP) {
      // reset the RecordingExporter to avoid that the identity setup is included in the test
      RecordingExporter.reset();
    }
  }

  public void awaitProcessingOf(final Record<?> record) {
    final var recordPosition = record.getPosition();

    Awaitility.await(
            String.format(
                "Await the %s.%s to be processed at position %d",
                record.getValueType(), record.getIntent(), recordPosition))
        .untilAsserted(
            () ->
                assertThat(getLastProcessedPosition())
                    .describedAs(
                        "Last process position should be greater or equal to " + recordPosition)
                    .isGreaterThanOrEqualTo(recordPosition));
  }

  /**
   * Waits for the state transaction that produced an exported event. The event is visible in the
   * log before the processor necessarily commits that transaction to RocksDB.
   */
  public void awaitStateCommitFor(final Record<?> event) {
    assertThat(event.getRecordType()).isEqualTo(RecordType.EVENT);
    final long sourcePosition = event.getSourceRecordPosition();
    assertThat(sourcePosition).as("event must have a source command").isNotNegative();

    final var processor = getStreamProcessor(event.getPartitionId());
    Awaitility.await(
            "state commit for %s at position %d on partition %d"
                .formatted(event.getIntent(), event.getPosition(), event.getPartitionId()))
        .untilAsserted(
            () ->
                assertThat(processor.getLastProcessedPositionAsync().join())
                    .isGreaterThanOrEqualTo(sourcePosition));
  }

  public boolean hasReachedEnd() {
    return getStreamProcessor(PARTITION_ID).hasProcessingReachedTheEnd().join();
  }

  public EngineRule maxCommandsInBatch(final int maxCommandsInBatch) {
    environmentRule.maxCommandsInBatch(maxCommandsInBatch);
    return this;
  }

  public void interceptInterPartitionIntent(final int partitionId, final Intent targetIntent) {
    final var hasInterceptedPartition = new AtomicBoolean(false);
    interceptInterPartitionCommands(
        (receiverPartitionId, valueType, intent, recordKey, command) -> {
          if (hasInterceptedPartition.get()) {
            return true;
          }
          hasInterceptedPartition.set(true);
          return !(receiverPartitionId == partitionId && intent == targetIntent);
        });
  }

  public void interceptInterPartitionCommands(final CommandInterceptor interceptor) {
    if (interPartitionCommandSenders == null) {
      throw new IllegalStateException(
          "Cannot intercept inter-partition commands before the engine is started");
    }
    interPartitionCommandSenders.forEach(sender -> sender.intercept(interceptor));
  }

  public ClusterBehaviorClient clusterBehavior() {
    return new ClusterBehaviorClient(environmentRule);
  }

  public ClockClient clock() {
    return new ClockClient(environmentRule);
  }

  public ScaleClient scale() {
    return new ScaleClient(environmentRule);
  }

  public HistoryDeletionClient historyDeletion() {
    return new HistoryDeletionClient(environmentRule);
  }

  public ActorScheduler actorScheduler() {
    return environmentRule.getActorScheduler();
  }

  public GlobalListenerBatchClient globalListenerBatch() {
    return new GlobalListenerBatchClient(environmentRule);
  }

  public GlobalListenerClient globalListener() {
    return new GlobalListenerClient(environmentRule);
  }

  private static final class VersatileBlob implements DbKey, DbValue {

    private final DirectBuffer genericBuffer = new UnsafeBuffer(0, 0);

    @Override
    public void wrap(final DirectBuffer buffer, final int offset, final int length) {
      genericBuffer.wrap(buffer, offset, length);
    }

    @Override
    public int getLength() {
      return genericBuffer.capacity();
    }

    @Override
    public int write(final MutableDirectBuffer buffer, final int offset) {
      buffer.putBytes(offset, genericBuffer, 0, genericBuffer.capacity());
      return genericBuffer.capacity();
    }

    public DirectBuffer getDirectBuffer() {
      return genericBuffer;
    }
  }

  public enum ResetRecordingExporterTestWatcherMode {
    ONLY_BEFORE_AND_AFTER_ALL_TESTS,
    BEFORE_ALL_TESTS_AND_AFTER_EACH_TEST,
    BEFORE_EACH_TEST
  }

  public enum ResetRecordingExporterMode {
    AFTER_IDENTITY_SETUP,
    NO_RESET_AFTER_IDENTITY_SETUP
  }
}
