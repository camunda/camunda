/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.secretreference;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretStore;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.SecretReferenceIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.ResolutionState;
import io.camunda.zeebe.protocol.record.value.SecretReferenceRecordValue;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import org.junit.Rule;
import org.junit.Test;

/**
 * Covers what the engine does with a store that keeps reporting itself unavailable, as a throttled
 * Azure Key Vault does (see {@code AzureKeyVaultThrottlingIT}): the resolution is retried with
 * backoff, and a secret resolution incident is raised only once the retries are used up — never on
 * the first unavailable answer, which would turn every throttling burst into incidents.
 */
public final class SecretStoreUnavailableLifecycleTest {

  private static final String PROCESS_ID = "process";
  private static final String JOB_TYPE = "task-type";
  private static final int MAX_ATTEMPTS = 3;
  private static final Duration INITIAL_DELAY = Duration.ofMillis(200);
  private static final int BACKOFF_FACTOR = 2;

  /** Leeway for the gap between reads against the backoff, as the clock counts in whole millis. */
  private static final long CLOCK_GRANULARITY_MILLIS = 5;

  @Rule public final EngineRule engine;

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final UnavailableStore store = new UnavailableStore();

  public SecretStoreUnavailableLifecycleTest() {
    engine =
        EngineRule.singlePartition()
            .withSecretStoreRegistry(
                new SecretStoreRegistry(Map.of(SecretStoreRegistry.DEFAULT_STORE_ID, store)))
            .withEngineConfig(
                config ->
                    config
                        // the default interval is 5s, which would make every assertion wait on it
                        .setSecretResolutionInterval(Duration.ofMillis(100))
                        .setSecretResolutionRetryMaxAttempts(MAX_ATTEMPTS)
                        .setSecretResolutionRetryInitialDelay(INITIAL_DELAY)
                        .setSecretResolutionRetryBackoffFactor(BACKOFF_FACTOR)
                        .setSecretResolutionRetryMaxDelay(Duration.ofSeconds(30)));
  }

  @Test
  public void shouldRaiseAnIncidentOnlyOnceAStoreStaysUnavailableThroughEveryRetry() {
    // given - a job parked on a secret that the cache does not hold
    deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();
    final long jobKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst()
            .getKey();

    // when - the activation parks the job, and the store answers every read as unavailable
    engine.jobs().withType(JOB_TYPE).withRequestStreamId(1).withRequestId(1L).activate();

    // then - an incident is raised for the job
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(incident.getValue().getErrorType()).isEqualTo(ErrorType.SECRET_RESOLUTION_ERROR);
    assertThat(incident.getValue().getJobKey()).isEqualTo(jobKey);

    // and - only after the store was read as often as the retries allow, each read after the
    // backoff of the one before
    final List<Long> reads = List.copyOf(store.readsAtNanos);
    assertThat(reads).hasSize(MAX_ATTEMPTS);
    final List<Long> gapsMillis =
        IntStream.range(1, reads.size())
            .mapToObj(i -> Duration.ofNanos(reads.get(i) - reads.get(i - 1)).toMillis())
            .toList();
    assertThat(gapsMillis)
        .satisfiesExactly(
            gap -> assertThat(gap).isGreaterThanOrEqualTo(backoffMillis(1)),
            gap -> assertThat(gap).isGreaterThanOrEqualTo(backoffMillis(2)));

    // and - the reference failed once, as the store being unavailable rather than the secret
    // missing, and that failure is what raised the incident
    assertThat(RecordingExporter.getRecords())
        .filteredOn(record -> record.getIntent() == SecretReferenceIntent.RESOLUTION_FAILED)
        .singleElement()
        .satisfies(
            failed -> {
              assertThat(((SecretReferenceRecordValue) failed.getValue()).getResolutionState())
                  .isEqualTo(ResolutionState.STORE_UNAVAILABLE);
              assertThat(failed.getPosition()).isLessThan(incident.getPosition());
            });
  }

  private static long backoffMillis(final int attempt) {
    return INITIAL_DELAY.toMillis() * (long) Math.pow(BACKOFF_FACTOR, attempt - 1)
        - CLOCK_GRANULARITY_MILLIS;
  }

  private void deploy() {
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(PROCESS_ID)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(JOB_TYPE)
                            .zeebeInputExpression(
                                "\"Bearer \" + camunda.secrets.token", "authorization"))
                .endEvent()
                .done())
        .deploy();
  }

  /** A store that is never reachable, recording when it was read. */
  private static final class UnavailableStore implements SecretStore {

    private final List<Long> readsAtNanos = new CopyOnWriteArrayList<>();

    @Override
    public Map<String, SecretResolutionResult> resolve(final Set<String> names) {
      readsAtNanos.add(System.nanoTime());
      throw new SecretStoreUnavailableException(
          "Azure Key Vault is unavailable to read secret token: Key Vault answered HTTP 429"
              + " Throttled");
    }

    @Override
    public List<String> list() {
      return List.of();
    }
  }
}
