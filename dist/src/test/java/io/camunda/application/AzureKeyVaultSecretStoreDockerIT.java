/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application;

import static io.camunda.application.KeyVaultDockerSupport.AWAIT_TIMEOUT;
import static io.camunda.application.KeyVaultDockerSupport.REFERENCE_PREFIX;
import static io.camunda.application.KeyVaultDockerSupport.activateOneJob;
import static io.camunda.application.KeyVaultDockerSupport.awaitIncident;
import static io.camunda.application.KeyVaultDockerSupport.createInstance;
import static io.camunda.application.KeyVaultDockerSupport.deployProcess;
import static io.camunda.application.KeyVaultDockerSupport.uniqueJobType;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.search.enums.IncidentErrorType;
import io.camunda.client.api.search.enums.SecretStatus;
import io.camunda.client.api.search.response.Incident;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Runs the Camunda image against an Azure Key Vault emulated by {@link LowkeyVaultContainer}, with
 * the store built from configuration as in production, to check what a store-level test cannot:
 * that a job worker gets the value while no exported record carries it, that a missing secret
 * raises an incident naming it, and that the REST API filters the vault's secrets by state.
 *
 * <p>What the emulator cannot show, and needs a real Key Vault: that Key Vault answers with the
 * status codes the store expects (Lowkey's differ, e.g. for a disabled secret), and that a real
 * identity is authorized, since Lowkey accepts any token.
 */
@EnabledIfSystemProperty(named = "camunda.docker.test.enabled", matches = "true")
final class AzureKeyVaultSecretStoreDockerIT {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(AzureKeyVaultSecretStoreDockerIT.class);

  private static final String PATH_PREFIX = "camunda-";
  private static final String JOB_SECRET = "jobtoken";
  private static final String JOB_SECRET_VALUE = "lowkey-" + UUID.randomUUID();
  private static final String ACTIVE = "active";
  private static final String DISABLED = "disabled";
  private static final String EXPIRED = "expired";
  private static final String NOT_YET_ACTIVE = "notyetactive";
  // outside the path prefix, so the store must never list it
  private static final String UNPREFIXED = "unprefixed";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static Network network;
  private static ElasticsearchContainer elasticsearch;
  private static LowkeyVaultContainer lowkey;
  private static GenericContainer<?> camunda;
  private static CamundaClient client;
  private static CloseableHttpClient httpClient;

  @BeforeAll
  static void startContainers() throws IOException {
    network = Network.newNetwork();
    elasticsearch =
        TestSearchContainers.createElasticsearchContainer(
                DockerImageName.parse(AbstractCamundaDockerIT.ELASTICSEARCH_DOCKER_IMAGE))
            .withNetwork(network)
            .withNetworkAliases(AbstractCamundaDockerIT.ELASTICSEARCH_NETWORK_ALIAS);
    elasticsearch.start();

    lowkey = new LowkeyVaultContainer(network);
    lowkey.start();
    final var now = Instant.now();
    lowkey.putSecret(PATH_PREFIX + JOB_SECRET, JOB_SECRET_VALUE);
    lowkey.putSecret(PATH_PREFIX + ACTIVE, "active-value");
    lowkey.putSecret(PATH_PREFIX + DISABLED, "disabled-value", false, null, null);
    lowkey.putSecret(PATH_PREFIX + EXPIRED, "expired-value", true, null, now.minusSeconds(3600));
    lowkey.putSecret(
        PATH_PREFIX + NOT_YET_ACTIVE, "not-yet-active-value", true, now.plusSeconds(3600), null);
    lowkey.putSecret(UNPREFIXED, "unprefixed-value");

    camunda = lowkey.configure(newCamundaContainer());
    camunda.start();

    client = KeyVaultDockerSupport.newClientBuilder(camunda).build();
    httpClient = HttpClients.createDefault();
  }

  @AfterAll
  static void stopContainers() throws IOException {
    if (client != null) {
      client.close();
    }
    if (httpClient != null) {
      httpClient.close();
    }
    for (final var container : Arrays.asList(camunda, lowkey, elasticsearch)) {
      if (container != null) {
        container.stop();
      }
    }
    if (network != null) {
      network.close();
    }
  }

  @Test
  void shouldHandTheWorkerTheSecretWithoutExportingIt() throws IOException {
    // given - a job whose input references a vault secret, next to a plain variable
    final var jobType = uniqueJobType();
    final var canary = "canary-" + UUID.randomUUID();
    deployProcess(client, jobType, JOB_SECRET);
    createInstance(client, jobType, Map.of("canary", canary));

    // when
    final ActivatedJob job = activateOneJob(client, jobType);
    client.newCompleteCommand(job.getKey()).send().join();

    // then - the worker gets the vault's value
    assertThat(job.getVariablesAsMap())
        .containsEntry("token", JOB_SECRET_VALUE)
        .containsEntry("canary", canary);

    // and - the activation is exported with the job's variables, but without the value
    Awaitility.await("the job batch is exported with the plain variable")
        .atMost(AWAIT_TIMEOUT)
        .untilAsserted(
            () ->
                assertThat(search("/zeebe-record_job-batch*/_search?size=1000")).contains(canary));
    send(new HttpPost(elasticsearchUrl("/_refresh")));
    final var everything = MAPPER.readTree(search("/_search?size=10000&track_total_hits=true"));
    assertThat(everything.at("/hits/total/value").asInt())
        .as("every document fits in one page, so all of them are checked")
        .isLessThan(10000);
    assertThat(documentsContaining(everything, canary))
        .as("documents carrying the plain variable, which proves the sweep sees the job's")
        .isNotEmpty();
    // names the documents only, so a failure does not print every exported record to the log
    assertThat(documentsContaining(everything, JOB_SECRET_VALUE))
        .as("documents in Elasticsearch carrying the secret's value")
        .isEmpty();
  }

  @Test
  void shouldRaiseAnIncidentNamingAMissingSecret() {
    // given - a job referencing a secret the vault does not hold
    final var jobType = uniqueJobType();
    final var missing = "missing" + UUID.randomUUID().toString().replace("-", "");
    deployProcess(client, jobType, missing);
    final long processInstanceKey = createInstance(client, jobType, Map.of());

    // when - a worker polls, which is what makes the engine resolve the reference
    final Incident incident = awaitIncident(client, jobType, processInstanceKey);

    // then
    assertThat(incident.getErrorType()).isEqualTo(IncidentErrorType.SECRET_RESOLUTION_ERROR);
    assertThat(incident.getErrorMessage()).contains(missing);
  }

  @Test
  void shouldListOnlyTheSecretsUnderThePathPrefix() {
    // when
    final var references = client.newListSecretsCommand().send().join().getReferences();

    // then
    assertThat(references)
        .containsExactlyInAnyOrder(
            REFERENCE_PREFIX + JOB_SECRET,
            REFERENCE_PREFIX + ACTIVE,
            REFERENCE_PREFIX + DISABLED,
            REFERENCE_PREFIX + EXPIRED,
            REFERENCE_PREFIX + NOT_YET_ACTIVE);
  }

  @Test
  void shouldFilterTheSecretsByTheirStateInTheVault() {
    assertThat(listByStatus(SecretStatus.ACTIVE))
        .containsExactlyInAnyOrder(REFERENCE_PREFIX + JOB_SECRET, REFERENCE_PREFIX + ACTIVE);
    assertThat(listByStatus(SecretStatus.DISABLED)).containsExactly(REFERENCE_PREFIX + DISABLED);
    assertThat(listByStatus(SecretStatus.EXPIRED)).containsExactly(REFERENCE_PREFIX + EXPIRED);
    assertThat(listByStatus(SecretStatus.NOT_YET_ACTIVE))
        .containsExactly(REFERENCE_PREFIX + NOT_YET_ACTIVE);
  }

  private static List<String> listByStatus(final SecretStatus status) {
    return client
        .newListSecretsCommand()
        .filter(f -> f.status(status))
        .send()
        .join()
        .getReferences();
  }

  private static List<String> documentsContaining(final JsonNode searchResult, final String text) {
    final var documents = new ArrayList<String>();
    for (final var hit : searchResult.at("/hits/hits")) {
      if (hit.get("_source").toString().contains(text)) {
        documents.add(hit.get("_index").asText() + "/" + hit.get("_id").asText());
      }
    }
    return documents;
  }

  private static String search(final String path) {
    return send(new HttpGet(elasticsearchUrl(path)));
  }

  private static String send(final ClassicHttpRequest request) {
    try {
      return httpClient.execute(request, response -> EntityUtils.toString(response.getEntity()));
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String elasticsearchUrl(final String path) {
    return "http://" + elasticsearch.getHttpHostAddress() + path;
  }

  private static GenericContainer<?> newCamundaContainer() throws IOException {
    final var elasticsearchUrl = AbstractCamundaDockerIT.elasticsearchUrl();
    final var exporter = "camunda.data.exporters.elasticsearch.";
    final Map<String, Object> config =
        Map.ofEntries(
            Map.entry(
                "camunda.secrets.stores.azure.default.vault-url", LowkeyVaultContainer.vaultUrl()),
            Map.entry("camunda.secrets.stores.azure.default.path-prefix", PATH_PREFIX),
            Map.entry("camunda.processing.engine.secrets.interval", "200ms"),
            Map.entry(exporter + "class-name", "io.camunda.zeebe.exporter.ElasticsearchExporter"),
            Map.entry(exporter + "args.url", elasticsearchUrl),
            Map.entry(exporter + "args.bulk.size", 1),
            // every record type a job's variables could travel in; by default the exporter keeps
            // only the records Optimize needs, which leaves out job batches
            Map.entry(exporter + "args.includeEnabledRecords", true),
            Map.entry(exporter + "args.index.optimizeModeEnabled", false),
            Map.entry(exporter + "args.index.job", true),
            Map.entry(exporter + "args.index.jobBatch", true),
            Map.entry(exporter + "args.index.command", true),
            Map.entry(exporter + "args.index.rejection", true));
    return KeyVaultDockerSupport.newCamundaContainer(network, LOGGER, config)
        .withEnv("CAMUNDA_DATA_SECONDARYSTORAGE_TYPE", AbstractCamundaDockerIT.DATABASE_TYPE)
        .withEnv("CAMUNDA_DATA_SECONDARYSTORAGE_ELASTICSEARCH_URL", elasticsearchUrl);
  }
}
