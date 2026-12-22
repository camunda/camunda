/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.streamprocessor;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.DefaultZeebeDbFactory;
import io.camunda.zeebe.engine.state.instance.TimerInstance;
import io.camunda.zeebe.engine.util.RecordStream;
import io.camunda.zeebe.engine.util.Records;
import io.camunda.zeebe.engine.util.TestStreams;
import io.camunda.zeebe.logstreams.log.LoggedEvent;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DeploymentRecord;
import io.camunda.zeebe.protocol.impl.record.value.error.ErrorRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.impl.record.value.multiinstance.MultiInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.ErrorIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.MultiInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerRule;
import io.camunda.zeebe.stream.api.CommandResponseWriter;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.impl.StreamProcessor;
import io.camunda.zeebe.test.util.AutoCloseableRule;
import io.camunda.zeebe.test.util.TestUtil;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.health.HealthStatus;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.agrona.CloseHelper;
import org.agrona.collections.MutableLong;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TemporaryFolder;

public final class EngineErrorHandlingTest {

  private static final String STREAM_NAME = "foo";
  private static final int PARTITION_ID = 1;

  private final TemporaryFolder tempFolder = new TemporaryFolder();
  private final AutoCloseableRule closeables = new AutoCloseableRule();
  private final ActorSchedulerRule actorSchedulerRule = new ActorSchedulerRule();

  @Rule
  public RuleChain ruleChain =
      RuleChain.outerRule(tempFolder).around(actorSchedulerRule).around(closeables);

  private TestStreams streams;
  private CommandResponseWriter mockCommandResponseWriter;
  private StreamProcessor streamProcessor;

  @Before
  public void setUp() {
    streams =
        new TestStreams(tempFolder, closeables, actorSchedulerRule.get(), InstantSource.system());
    mockCommandResponseWriter = streams.getMockedResponseWriter();
    streams.createLogStream(STREAM_NAME, PARTITION_ID);
  }

  @After
  public void tearDown() {
    CloseHelper.close(streamProcessor);
  }

  @Test
  public void shouldAutoRejectCommandOnProcessingFailure() {
    // given
    final MutableLong failingKey = new MutableLong();
    final MutableLong secondKey = new MutableLong();
    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              final var keyGenerator = processingContext.getProcessingState().getKeyGenerator();
              failingKey.set(keyGenerator.getCurrentKey());
              secondKey.set(keyGenerator.nextKey());
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.DEPLOYMENT,
                      DeploymentIntent.CREATE,
                      new TypedRecordProcessor<DeploymentRecord>() {
                        @Override
                        public void processRecord(final TypedRecord<DeploymentRecord> record) {
                          if (Protocol.decodeKeyInPartition(record.getKey()) == 0) {
                            throw new RuntimeException("expected");
                          }
                          processingContext
                              .getWriters()
                              .state()
                              .appendFollowUpEvent(
                                  record.getKey(), DeploymentIntent.CREATED, record.getValue());
                        }
                      });
            });

    streams
        .newRecord(STREAM_NAME)
        .event(deployment("foo"))
        .recordType(RecordType.COMMAND)
        .intent(DeploymentIntent.CREATE)
        .requestId(255L)
        .requestStreamId(99)
        .key(failingKey.get())
        .write();

    final long secondEventPosition =
        streams
            .newRecord(STREAM_NAME)
            .event(deployment("foo2"))
            .recordType(RecordType.COMMAND)
            .intent(DeploymentIntent.CREATE)
            .key(secondKey.get())
            .write();

    // when
    final LoggedEvent writtenEvent =
        TestUtil.doRepeatedly(
                () ->
                    streams
                        .events(STREAM_NAME)
                        .filter(
                            e -> Records.isEvent(e, ValueType.DEPLOYMENT, DeploymentIntent.CREATED))
                        .findFirst())
            .until(o -> o.isPresent())
            .get();

    // then
    assertThat(writtenEvent.getKey()).isEqualTo(secondKey.get());
    assertThat(writtenEvent.getSourceEventPosition()).isEqualTo(secondEventPosition);

    // error response
    Awaitility.await("until the error response is sent")
        .untilAsserted(() -> verify(mockCommandResponseWriter).tryWriteResponse(eq(99), eq(255L)));

    final Record<DeploymentRecord> deploymentRejection =
        new RecordStream(streams.events(STREAM_NAME))
            .onlyDeploymentRecords()
            .onlyRejections()
            .withIntent(DeploymentIntent.CREATE)
            .getFirst();

    assertThat(deploymentRejection.getKey()).isEqualTo(failingKey.get());
    assertThat(deploymentRejection.getRejectionType()).isEqualTo(RejectionType.PROCESSING_ERROR);
  }

  @Test
  public void shouldNotCountActivatableJobOfFailedCommand() {
    // given
    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              final var jobState = processingContext.getProcessingState().getJobState();
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.DEPLOYMENT,
                      DeploymentIntent.CREATE,
                      new TypedRecordProcessor<DeploymentRecord>() {
                        @Override
                        public void processRecord(final TypedRecord<DeploymentRecord> record) {
                          final var job =
                              new JobRecord()
                                  .setType("job-type")
                                  .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
                                  .setRetries(1);
                          jobState.insertJobRecordActivatable(record.getKey(), job);
                          jobState.makeJobActivatableByPriority(
                              job.getTypeBuffer(),
                              record.getKey(),
                              job.getTenantId(),
                              job.getPriority());
                          throw new RuntimeException("expected");
                        }
                      });
            });

    // when the command fails after it made a job activatable
    streams
        .newRecord(STREAM_NAME)
        .event(deployment("failing"))
        .recordType(RecordType.COMMAND)
        .intent(DeploymentIntent.CREATE)
        .key(1000L)
        .write();

    // then the rolled-back job is not counted by the error handling result
    Awaitility.await("until the command is rejected")
        .untilAsserted(
            () ->
                assertThat(
                        new RecordStream(streams.events(STREAM_NAME))
                            .onlyDeploymentRecords()
                            .onlyRejections()
                            .withIntent(DeploymentIntent.CREATE)
                            .exists())
                    .isTrue());
    Awaitility.await("until the gauge stays at zero")
        .during(java.time.Duration.ofMillis(300))
        .untilAsserted(
            () ->
                assertThat(
                        streams
                            .getMeterRegistry(STREAM_NAME)
                            .get("zeebe.job.activatable.count")
                            .gauge()
                            .value())
                    .isZero());
  }

  DeploymentRecord deployment(final String name) {
    final DeploymentRecord event = new DeploymentRecord();
    event.resources().add().setResource(wrapString("foo")).setResourceName(wrapString(name));
    return event;
  }

  @Test
  public void shouldFailWhenWritingAnEventWithWrongKey() {
    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              final var keyGenerator = processingContext.getProcessingState().getKeyGenerator();
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.PROCESS_INSTANCE,
                      ProcessInstanceIntent.ACTIVATE_ELEMENT,
                      new TypedRecordProcessor<UnifiedRecordValue>() {
                        @Override
                        public void processRecord(final TypedRecord<UnifiedRecordValue> record) {
                          processingContext
                              .getWriters()
                              .state()
                              .appendFollowUpEvent(
                                  keyGenerator.getCurrentKey() + 1000,
                                  ProcessInstanceIntent.ELEMENT_ACTIVATED,
                                  record.getValue());
                        }
                      });
            });
    final AtomicReference<HealthReport> reportRef = new AtomicReference<>();
    final AtomicBoolean unrecoverableFailure = new AtomicBoolean(false);
    streamProcessor.addFailureListener(
        new FailureListener() {
          @Override
          public void onFailure(final HealthReport report) {
            reportRef.set(report);
          }

          @Override
          public void onRecovered(final HealthReport report) {
            reportRef.set(report);
          }

          @Override
          public void onUnrecoverableFailure(final HealthReport report) {
            reportRef.set(report);
            unrecoverableFailure.set(true);
          }
        });

    // when
    final long failingEventPosition =
        streams
            .newRecord(STREAM_NAME)
            .event(Records.processInstance(1))
            .recordType(RecordType.COMMAND)
            .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
            .write();

    // then
    Awaitility.await()
        .untilAsserted(
            () -> {
              assertThat(streamProcessor.isFailed()).isTrue();
              assertThat(reportRef.get())
                  .isNotNull()
                  .returns(HealthStatus.DEAD, HealthReport::getStatus);
              assertThat(unrecoverableFailure.get()).isTrue();
            });
  }

  @Test
  public void shouldWriteErrorEvent() {
    // given
    final ErrorProneProcessor errorProneProcessor = new ErrorProneProcessor();

    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.PROCESS_INSTANCE,
                      ProcessInstanceIntent.ACTIVATE_ELEMENT,
                      errorProneProcessor);
            });

    final long failingEventPosition =
        streams
            .newRecord(STREAM_NAME)
            .event(Records.processInstance(1))
            .recordType(RecordType.COMMAND)
            .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
            .write();

    // when
    waitForRecordWhichSatisfies(e -> Records.isEvent(e, ValueType.ERROR, ErrorIntent.CREATED));

    // then
    assertThat(errorProneProcessor.getProcessCount()).isEqualTo(1);

    final ErrorRecord errorRecord =
        new RecordStream(streams.events(STREAM_NAME)).onlyErrorRecords().getFirst().getValue();

    assertThat(errorRecord.getErrorEventPosition()).isEqualTo(failingEventPosition);
    assertThat(BufferUtil.bufferAsString(errorRecord.getExceptionMessageBuffer()))
        .isEqualTo("expected");
    assertThat(errorRecord.getProcessInstanceKey()).isEqualTo(1);
  }

  @Test
  public void shouldAssignOrdinalOfPersistedInstanceToErrorRecordOnBan() {
    // given
    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              processingContext
                  .getProcessingState()
                  .getElementInstanceState()
                  .newInstance(
                      1,
                      Records.processInstance(1).setStorageOrdinal(7),
                      ProcessInstanceIntent.ELEMENT_ACTIVATED);
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.PROCESS_INSTANCE,
                      ProcessInstanceIntent.ACTIVATE_ELEMENT,
                      new ErrorProneProcessor());
            });

    // a client command arrives with the default ordinal 0
    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(1))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
        .write();

    // when
    waitForRecordWhichSatisfies(e -> Records.isEvent(e, ValueType.ERROR, ErrorIntent.CREATED));

    // then
    final ErrorRecord errorRecord =
        new RecordStream(streams.events(STREAM_NAME)).onlyErrorRecords().getFirst().getValue();

    assertThat(errorRecord.getProcessInstanceKey()).isEqualTo(1);
    assertThat(errorRecord.getStorageOrdinal()).isEqualTo(7);
  }

  @Test
  public void shouldAssignCommandOrdinalToErrorRecordOnBanWhenInstanceIsNotPersisted() {
    // given
    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.PROCESS_INSTANCE,
                      ProcessInstanceIntent.ACTIVATE_ELEMENT,
                      new ErrorProneProcessor());
            });

    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(1).setStorageOrdinal(7))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
        .write();

    // when
    waitForRecordWhichSatisfies(e -> Records.isEvent(e, ValueType.ERROR, ErrorIntent.CREATED));

    // then
    final ErrorRecord errorRecord =
        new RecordStream(streams.events(STREAM_NAME)).onlyErrorRecords().getFirst().getValue();

    assertThat(errorRecord.getProcessInstanceKey()).isEqualTo(1);
    assertThat(errorRecord.getStorageOrdinal()).isEqualTo(7);
  }

  @Test
  public void shouldMarkErrorRecordAsNotOrdinalControlledOnBanWhenCommandHasNoProcessInstance() {
    // given
    // MultiInstanceIntent bans the instance on error, but its record carries no process instance
    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.MULTI_INSTANCE,
                      MultiInstanceIntent.INPUT_COLLECTION_EVALUATED,
                      new TypedRecordProcessor<MultiInstanceRecord>() {
                        @Override
                        public void processRecord(final TypedRecord<MultiInstanceRecord> record) {
                          throw new RuntimeException("expected");
                        }
                      });
            });

    streams
        .newRecord(STREAM_NAME)
        .event(new MultiInstanceRecord())
        .recordType(RecordType.COMMAND)
        .intent(MultiInstanceIntent.INPUT_COLLECTION_EVALUATED)
        .write();

    // when
    waitForRecordWhichSatisfies(e -> Records.isEvent(e, ValueType.ERROR, ErrorIntent.CREATED));

    // then
    final ErrorRecord errorRecord =
        new RecordStream(streams.events(STREAM_NAME)).onlyErrorRecords().getFirst().getValue();

    assertThat(errorRecord.getProcessInstanceKey()).isEqualTo(-1);
    assertThat(errorRecord.getStorageOrdinal())
        .isEqualTo(StorageOrdinalRelated.NOT_ORDINAL_CONTROLLED);
  }

  @Test
  public void shouldWriteErrorEventWithNoMessage() {
    // given
    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.PROCESS_INSTANCE,
                      ProcessInstanceIntent.ACTIVATE_ELEMENT,
                      new TypedRecordProcessor<>() {
                        @Override
                        public void processRecord(final TypedRecord<UnifiedRecordValue> record) {
                          throw new NullPointerException();
                        }
                      });
            });

    final long failingEventPosition =
        streams
            .newRecord(STREAM_NAME)
            .event(Records.processInstance(1))
            .recordType(RecordType.COMMAND)
            .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
            .write();

    // when
    waitForRecordWhichSatisfies(e -> Records.isEvent(e, ValueType.ERROR, ErrorIntent.CREATED));

    // then
    final ErrorRecord errorRecord =
        new RecordStream(streams.events(STREAM_NAME)).onlyErrorRecords().getFirst().getValue();

    assertThat(errorRecord.getErrorEventPosition()).isEqualTo(failingEventPosition);
    assertThat(BufferUtil.bufferAsString(errorRecord.getExceptionMessageBuffer()))
        .isEqualTo("Without exception message.");
    assertThat(errorRecord.getProcessInstanceKey()).isEqualTo(1);
  }

  @Test
  public void shouldBanInstance() {
    // given
    final AtomicReference<DumpProcessor> dumpProcessorRef = new AtomicReference<>();
    final ErrorProneProcessor processor = new ErrorProneProcessor();

    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              dumpProcessorRef.set(spy(new DumpProcessor(processingContext.getWriters())));
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ACTIVATE_ELEMENT, processor)
                  .onCommand(
                      ValueType.PROCESS_INSTANCE,
                      ProcessInstanceIntent.COMPLETE_ELEMENT,
                      dumpProcessorRef.get());
            });

    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(1))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
        .write();
    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(1))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.COMPLETE_ELEMENT)
        .write();

    // other instance
    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(2))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.COMPLETE_ELEMENT)
        .write();

    // when
    waitForRecordWhichSatisfies(
        e ->
            Records.isEvent(
                e, ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_COMPLETED));

    // then - the engine rejects the next command for the banned instance
    assertThat(processor.getProcessCount()).isEqualTo(1);
    final Record<ProcessInstanceRecord> rejection =
        Awaitility.await("until the COMPLETE_ELEMENT command is rejected")
            .until(
                () ->
                    new RecordStream(streams.events(STREAM_NAME))
                        .onlyProcessInstanceRecords()
                        .onlyRejections()
                        .withIntent(ProcessInstanceIntent.COMPLETE_ELEMENT)
                        .findFirst(),
                Optional::isPresent)
            .orElseThrow();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .contains("process instance is banned due to previous errors");
    assertThat(rejection.getValue().getProcessInstanceKey()).isEqualTo(1);

    verify(dumpProcessorRef.get(), times(1)).processRecord(any());
    assertThat(dumpProcessorRef.get().processedInstances).containsExactly(2L);
  }

  @Test
  public void shouldBanInstanceOnStackOverflowError() {
    // given
    final AtomicReference<DumpProcessor> dumpProcessorRef = new AtomicReference<>();
    final ErrorProneProcessor processor =
        new ErrorProneProcessor(() -> new StackOverflowError("expected"));

    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              dumpProcessorRef.set(spy(new DumpProcessor(processingContext.getWriters())));
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ACTIVATE_ELEMENT, processor)
                  .onCommand(
                      ValueType.PROCESS_INSTANCE,
                      ProcessInstanceIntent.COMPLETE_ELEMENT,
                      dumpProcessorRef.get());
            });

    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(1))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
        .write();
    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(1))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.COMPLETE_ELEMENT)
        .write();

    // other instance
    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(2))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.COMPLETE_ELEMENT)
        .write();

    // when
    waitForRecordWhichSatisfies(
        e ->
            Records.isEvent(
                e, ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ELEMENT_COMPLETED));

    // then - the engine rejects the next command for the banned instance
    final Record<ProcessInstanceRecord> rejection =
        Awaitility.await("until the COMPLETE_ELEMENT command is rejected")
            .until(
                () ->
                    new RecordStream(streams.events(STREAM_NAME))
                        .onlyProcessInstanceRecords()
                        .onlyRejections()
                        .withIntent(ProcessInstanceIntent.COMPLETE_ELEMENT)
                        .findFirst(),
                Optional::isPresent)
            .orElseThrow();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .contains("process instance is banned due to previous errors");
    assertThat(rejection.getValue().getProcessInstanceKey()).isEqualTo(1);
    assertThat(dumpProcessorRef.get().processedInstances).containsExactly(2L);
  }

  @Test
  public void shouldBanInstanceOnReplay() throws Exception {
    // given
    final long failedPos =
        streams
            .newRecord(STREAM_NAME)
            .event(Records.processInstance(1))
            .recordType(RecordType.COMMAND)
            .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
            .write();
    streams
        .newRecord(STREAM_NAME)
        .event(Records.error((int) Records.processInstance(1).getProcessInstanceKey(), failedPos))
        .recordType(RecordType.EVENT)
        .sourceRecordPosition(failedPos)
        .intent(ErrorIntent.CREATED)
        .write();

    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.PROCESS_INSTANCE,
                      ProcessInstanceIntent.ACTIVATE_ELEMENT,
                      new DumpProcessor(processingContext.getWriters()));
            });

    // when - the instance is sent another command, which is processed after the replay
    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(1))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
        .write();

    // then - the replayed error banned it
    final Record<ProcessInstanceRecord> rejection =
        Awaitility.await("until the ACTIVATE_ELEMENT command is rejected")
            .until(
                () ->
                    new RecordStream(streams.events(STREAM_NAME))
                        .onlyProcessInstanceRecords()
                        .onlyRejections()
                        .withIntent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
                        .findFirst(),
                Optional::isPresent)
            .orElseThrow();
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .contains("process instance is banned due to previous errors");
    assertThat(rejection.getValue().getProcessInstanceKey()).isEqualTo(1);
  }

  @Test
  public void shouldNotBanInstanceOnJobCommand() {
    // given
    final List<Long> processedInstances = new ArrayList<>();

    final TypedRecordProcessor<JobRecord> errorProneProcessor =
        new TypedRecordProcessor<>() {
          @Override
          public void processRecord(final TypedRecord<JobRecord> record) {
            throw new RuntimeException("expected");
          }
        };

    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              return TypedRecordProcessors.processors()
                  .onCommand(ValueType.JOB, JobIntent.COMPLETE, errorProneProcessor)
                  .onCommand(
                      ValueType.JOB,
                      JobIntent.THROW_ERROR,
                      new TypedRecordProcessor<JobRecord>() {
                        @Override
                        public void processRecord(final TypedRecord<JobRecord> record) {
                          processedInstances.add(record.getValue().getProcessInstanceKey());
                          final var processInstanceKey =
                              (int) record.getValue().getProcessInstanceKey();
                          processingContext
                              .getWriters()
                              .command()
                              .appendFollowUpCommand(
                                  record.getKey(),
                                  ProcessInstanceIntent.COMPLETE_ELEMENT,
                                  Records.processInstance(processInstanceKey));
                        }
                      });
            });

    streams
        .newRecord(STREAM_NAME)
        .event(Records.job(1))
        .recordType(RecordType.COMMAND)
        .intent(JobIntent.COMPLETE)
        .write();
    streams
        .newRecord(STREAM_NAME)
        .event(Records.job(1))
        .recordType(RecordType.COMMAND)
        .intent(JobIntent.THROW_ERROR)
        .write();

    // other instance
    streams
        .newRecord(STREAM_NAME)
        .event(Records.job(2))
        .recordType(RecordType.COMMAND)
        .intent(JobIntent.THROW_ERROR)
        .write();

    // when
    TestUtil.doRepeatedly(
            () ->
                streams
                    .events(STREAM_NAME)
                    .filter(
                        e ->
                            Records.isCommand(
                                e,
                                ValueType.PROCESS_INSTANCE,
                                ProcessInstanceIntent.COMPLETE_ELEMENT))
                    .toList())
        .until(o -> o.size() == 2);

    // then - no error was written to ban the instance, and its next job command was processed.
    // The log already holds every record of the failing command: it was processed before the
    // commands awaited above
    assertThat(new RecordStream(streams.events(STREAM_NAME)).onlyErrorRecords()).isEmpty();
    assertThat(processedInstances).containsExactly(1L, 2L);
  }

  @Test
  public void shouldRejectCommandForBannedProcessInstance() {
    // given
    final ErrorProneProcessor processor = new ErrorProneProcessor();

    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.ACTIVATE_ELEMENT, processor)
                  .onCommand(
                      ValueType.PROCESS_INSTANCE,
                      ProcessInstanceIntent.COMPLETE_ELEMENT,
                      new DumpProcessor(processingContext.getWriters()));
            });

    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(1))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.ACTIVATE_ELEMENT)
        .write();

    // wait for error event to be written
    waitForRecordWhichSatisfies(e -> Records.isEvent(e, ValueType.ERROR, ErrorIntent.CREATED));

    // when - send another command for the same banned instance
    streams
        .newRecord(STREAM_NAME)
        .event(Records.processInstance(1))
        .recordType(RecordType.COMMAND)
        .intent(ProcessInstanceIntent.COMPLETE_ELEMENT)
        .requestId(100L)
        .requestStreamId(1)
        .write();

    // wait for rejection to be written
    waitForRecordWhichSatisfies(
        e ->
            Records.isRejection(
                e, ValueType.PROCESS_INSTANCE, ProcessInstanceIntent.COMPLETE_ELEMENT));

    // then - verify the second command was rejected
    final Record<ProcessInstanceRecord> rejection =
        new RecordStream(streams.events(STREAM_NAME))
            .onlyProcessInstanceRecords()
            .onlyRejections()
            .withIntent(ProcessInstanceIntent.COMPLETE_ELEMENT)
            .getFirst();

    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);
    assertThat(rejection.getRejectionReason())
        .contains("process instance is banned due to previous errors");
    assertThat(rejection.getValue().getProcessInstanceKey()).isEqualTo(1);

    // verify response was sent to client
    Awaitility.await("until the rejection response is sent")
        .untilAsserted(() -> verify(mockCommandResponseWriter).tryWriteResponse(eq(1), eq(100L)));

    // verify the processor was called only once (for the first command that failed)
    assertThat(processor.getProcessCount()).isEqualTo(1);
  }

  @Test
  public void shouldNotBanInstanceAndIgnoreTimerStartEvents() {
    // given
    final List<Long> processedInstances = new ArrayList<>();

    final BpmnModelInstance process =
        Bpmn.createExecutableProcess("process")
            .startEvent()
            .timerWithDuration("PT1S")
            .endEvent()
            .done();
    final DeploymentRecord deploymentRecord = new DeploymentRecord();
    deploymentRecord
        .resources()
        .add()
        .setResourceName("process.bpmn")
        .setResource(Bpmn.convertToString(process).getBytes());

    streamProcessor =
        streams.startStreamProcessor(
            STREAM_NAME,
            DefaultZeebeDbFactory.defaultFactory(),
            (processingContext) -> {
              return TypedRecordProcessors.processors()
                  .onCommand(
                      ValueType.DEPLOYMENT,
                      DeploymentIntent.CREATE,
                      new TypedRecordProcessor<DeploymentRecord>() {
                        @Override
                        public void processRecord(final TypedRecord<DeploymentRecord> record) {
                          if (record.getKey() == 0) {
                            throw new RuntimeException("expected");
                          }
                          processedInstances.add(TimerInstance.NO_ELEMENT_INSTANCE);
                          processingContext
                              .getWriters()
                              .state()
                              .appendFollowUpEvent(
                                  record.getKey(),
                                  TimerIntent.CREATED,
                                  Records.timer(TimerInstance.NO_ELEMENT_INSTANCE));
                        }
                      });
            });

    streams
        .newRecord(STREAM_NAME)
        .event(deploymentRecord)
        .recordType(RecordType.COMMAND)
        .intent(DeploymentIntent.CREATE)
        .key(0)
        .write();
    streams
        .newRecord(STREAM_NAME)
        .event(deploymentRecord)
        .recordType(RecordType.COMMAND)
        .intent(DeploymentIntent.CREATE)
        .key(1)
        .write();

    // when
    waitForRecordWhichSatisfies(e -> Records.isEvent(e, ValueType.TIMER, TimerIntent.CREATED));

    // then - no error was written to ban an instance. The log already holds every record of the
    // failing deployment: it was processed before the one that created the awaited timer
    assertThat(new RecordStream(streams.events(STREAM_NAME)).onlyErrorRecords()).isEmpty();
    assertThat(processedInstances).containsExactly(TimerInstance.NO_ELEMENT_INSTANCE);
  }

  private void waitForRecordWhichSatisfies(final Predicate<LoggedEvent> filter) {
    TestUtil.doRepeatedly(() -> streams.events(STREAM_NAME).filter(filter).findFirst())
        .until(o -> o.isPresent())
        .get();
  }

  protected static class ErrorProneProcessor
      implements TypedRecordProcessor<ProcessInstanceRecord> {

    public final AtomicLong processCount = new AtomicLong(0);
    private final Supplier<? extends Error> errorSupplier;

    public ErrorProneProcessor() {
      this(null);
    }

    public ErrorProneProcessor(final Supplier<? extends Error> errorSupplier) {
      this.errorSupplier = errorSupplier;
    }

    @Override
    public void processRecord(final TypedRecord<ProcessInstanceRecord> record) {
      processCount.incrementAndGet();
      if (errorSupplier != null) {
        throw errorSupplier.get();
      }
      throw new RuntimeException("expected");
    }

    public long getProcessCount() {
      return processCount.get();
    }
  }

  protected static class DumpProcessor implements TypedRecordProcessor<ProcessInstanceRecord> {
    final List<Long> processedInstances = new ArrayList<>();
    private final StateWriter stateWriter;

    public DumpProcessor(final Writers writers) {
      stateWriter = writers.state();
    }

    @Override
    public void processRecord(final TypedRecord<ProcessInstanceRecord> record) {
      processedInstances.add(record.getValue().getProcessInstanceKey());
      stateWriter.appendFollowUpEvent(
          record.getKey(), ProcessInstanceIntent.ELEMENT_COMPLETED, record.getValue());
    }
  }
}
