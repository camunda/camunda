/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import static io.camunda.secretstore.azure.StubAzureHttpClient.environment;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.Assume.assumeTrue;

import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.zeebe.engine.EngineConfiguration;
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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;

/**
 * Runs a real engine against the store while a mocked Key Vault ({@link MockAzure}) keeps
 * throttling, end to end: a job parks on a secret, the engine's background resolution reads the
 * vault through the Azure SDK over HTTPS, each read is retried as {@code Retry-After} asks and then
 * reported as the store being unavailable, and the engine backs off and retries until its own
 * budget is used up. Only then may a secret resolution incident be raised: an incident on the first
 * throttled answer would turn every throttling burst into incidents.
 *
 * <p>Each throttled resolution takes longer than the engine's backoff, so this also covers the
 * backoff being measured from when a resolution failed rather than when it started (#72941).
 *
 * <p>JUnit 4, as {@link EngineRule} is a JUnit 4 rule.
 */
public final class AzureKeyVaultThrottlingEngineIT {

  private static final List<String> MANAGED_IDENTITY_SOURCES =
      List.of("IDENTITY_ENDPOINT", "IDENTITY_HEADER", "MSI_ENDPOINT", "IMDS_ENDPOINT");

  private static final String PROCESS_ID = "process";
  private static final String JOB_TYPE = "task-type";
  private static final String SECRET_NAME = "token";

  private static final int ENGINE_MAX_ATTEMPTS = 3;
  private static final Duration ENGINE_INITIAL_DELAY = Duration.ofMillis(200);

  /**
   * How far the engine's clock may lag real time when it reads it as a store call fails: the actor
   * clock only advances when an actor thread loops, and an idle one parks for up to 20ms ({@code
   * ActorSchedulerBuilder.DEFAULT_MAX_PARK_PERIOD_NS}), plus a few millis of rounding.
   */
  private static final long ACTOR_CLOCK_LEEWAY_MILLIS = 25;

  /**
   * Reads of one resolution while Key Vault answers every one with {@code Retry-After: 1}: the
   * first and two retries, as a third 1s wait would not fit in the retry budget of half of the
   * default 5s call timeout.
   */
  private static final int READS_PER_RESOLUTION = 3;

  private static Path certificateDirectory;
  private static MockAzure azure;

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String vaultHost =
      "v" + UUID.randomUUID().toString().substring(0, 8) + RoutedHttpClient.VAULT_DOMAIN;
  private final AzureKeyVaultSecretStore store = throttledStore();

  private final EngineRule engine =
      EngineRule.singlePartition()
          .withSecretStoreRegistry(
              new SecretStoreRegistry(Map.of(SecretStoreRegistry.DEFAULT_STORE_ID, store)))
          .withEngineConfig(
              config ->
                  config
                      // the default interval is 5s, which would make every assertion wait on it
                      .setSecretResolutionInterval(Duration.ofMillis(100))
                      .setSecretResolutionRetryMaxAttempts(ENGINE_MAX_ATTEMPTS)
                      .setSecretResolutionRetryInitialDelay(ENGINE_INITIAL_DELAY));

  /** A method, not a field, as the engine must be created after the store it runs against. */
  @Rule
  public EngineRule engine() {
    return engine;
  }

  @BeforeClass
  public static void startMockAzure() throws Exception {
    assumeTrue(
        "MSAL would get managed identity tokens from this host, not the mock: one of "
            + MANAGED_IDENTITY_SOURCES
            + " is set",
        MANAGED_IDENTITY_SOURCES.stream().allMatch(variable -> System.getenv(variable) == null));
    certificateDirectory = Files.createTempDirectory("mock-azure");
    azure = MockAzure.start(certificateDirectory);
  }

  @AfterClass
  public static void stopMockAzure() throws Exception {
    if (azure != null) {
      azure.close();
    }
    if (certificateDirectory != null) {
      try (final var files = Files.walk(certificateDirectory)) {
        files.sorted((a, b) -> b.compareTo(a)).forEach(path -> path.toFile().delete());
      }
    }
  }

  @After
  public void closeStore() {
    store.close();
    azure.reset();
  }

  @Test
  public void shouldRaiseAnIncidentOnlyOnceKeyVaultThrottledThroughEveryEngineRetry() {
    // given - a job referencing a secret the cache does not hold, while Key Vault keeps throttling
    deploy();
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(PROCESS_ID).create();
    final long jobKey =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst()
            .getKey();

    // when - the job activates, parking it on the secret
    engine.jobs().withType(JOB_TYPE).withRequestStreamId(1).withRequestId(1L).activate();

    // then - an incident is raised for the job, once three resolutions of about 2s each and the
    // backoffs between them are over: past the exporter's default wait of 5s
    RecordingExporter.setMaximumWaitTime(Duration.ofSeconds(30).toMillis());
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(incident.getValue().getErrorType()).isEqualTo(ErrorType.SECRET_RESOLUTION_ERROR);
    assertThat(incident.getValue().getJobKey()).isEqualTo(jobKey);

    // and - only after every engine attempt read the vault, each with its own SDK retries
    final var reads = azure.signedInReadsOf(vaultHost, SECRET_NAME);
    assertThat(reads).hasSize(ENGINE_MAX_ATTEMPTS * READS_PER_RESOLUTION);

    // and - each engine attempt read the vault only once the backoff had passed since the attempt
    // before it failed, even though every attempt took longer than that backoff
    final List<Long> readsAtMillis =
        reads.stream().map(read -> read.getLoggedDate().getTime()).sorted().toList();
    final List<Long> gapsBetweenAttemptsMillis =
        IntStream.range(1, ENGINE_MAX_ATTEMPTS)
            .mapToObj(
                attempt ->
                    readsAtMillis.get(attempt * READS_PER_RESOLUTION)
                        - readsAtMillis.get(attempt * READS_PER_RESOLUTION - 1))
            .toList();
    assertThat(gapsBetweenAttemptsMillis)
        .satisfiesExactly(
            gap -> assertThat(gap).isGreaterThanOrEqualTo(backoffMillis(1)),
            gap -> assertThat(gap).isGreaterThanOrEqualTo(backoffMillis(2)));

    // and - the reference failed once, as the store being unavailable rather than the secret
    // missing, and that is what raised the incident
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

  /** The engine's backoff after {@code attempt}, less the leeway of its actor clock. */
  private static long backoffMillis(final int attempt) {
    return ENGINE_INITIAL_DELAY.toMillis()
            * (long)
                Math.pow(
                    EngineConfiguration.DEFAULT_SECRET_RESOLUTION_RETRY_BACKOFF_FACTOR, attempt - 1)
        - ACTOR_CLOCK_LEEWAY_MILLIS;
  }

  private AzureKeyVaultSecretStore throttledStore() {
    final String tenantId = UUID.randomUUID().toString();
    final String clientId = UUID.randomUUID().toString();
    final String token = "token-" + UUID.randomUUID();
    azure.imdsIssues(clientId, token, 3600);
    azure.vaultKeepsThrottling(vaultHost, tenantId, token, "1");
    return AzureKeyVaultSecretStore.fromConfig(
        "pt-" + UUID.randomUUID().toString().substring(0, 8),
        SecretStoreRegistry.DEFAULT_STORE_ID,
        new AzureKeyVaultStoreConfig(
            "https://" + vaultHost,
            null,
            null,
            clientId,
            null,
            AzureKeyVaultStoreConfig.DEFAULT_MAX_RETRIES,
            AzureKeyVaultStoreConfig.DEFAULT_CALL_TIMEOUT,
            AzureKeyVaultStoreConfig.DEFAULT_ATTEMPT_TIMEOUT),
        new SimpleMeterRegistry(),
        environment(Map.of()),
        azure.httpClient());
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
                                "\"Bearer \" + camunda.secrets." + SECRET_NAME, "authorization"))
                .endEvent()
                .done())
        .deploy();
  }
}
