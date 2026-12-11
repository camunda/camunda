/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.exporter;

import static io.restassured.RestAssured.given;

import io.camunda.client.CamundaClient;
import io.camunda.configuration.Secrets.FileStore;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.zeebe.exporter.ElasticsearchExporter;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Rotates the password an Elasticsearch exporter connects with, which it reads from the
 * configuration secrets store, while the broker runs.
 */
@Timeout(4 * 60)
@Testcontainers
final class ExporterCredentialRotationIT {

  private static final String ELASTIC_USER = "elastic";
  private static final String ELASTIC_PASSWORD = "PASSWORD";
  private static final String INDEX_PREFIX = "rotation";

  @Container
  private static final ElasticsearchContainer ELASTICSEARCH =
      TestSearchContainers.createDefaultElasticsearchContainer()
          .withPassword(ELASTIC_PASSWORD)
          .withEnv("xpack.security.enabled", "true")
          .waitingFor(
              TestSearchContainers.waitForClusterHealth()
                  .withBasicCredentials(ELASTIC_USER, ELASTIC_PASSWORD));

  @TempDir private Path secrets;

  private final String username = "exporter-" + UUID.randomUUID();
  private TestStandaloneBroker broker;
  private CamundaClient client;

  @BeforeEach
  void setUp() throws Exception {
    admin()
        .body(
            """
            {"cluster": ["all"], "indices": [{"names": ["%s*"], "privileges": ["all"]}]}"""
                .formatted(INDEX_PREFIX))
        .put("/_security/role/rotation-exporter")
        .then()
        .statusCode(200);
    setPassword("Old_Pass123!");
  }

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.close();
    }
    if (broker != null) {
      broker.close();
    }
    admin().delete("/_security/user/" + username).then().statusCode(200);
  }

  @Test
  void shouldExportWithTheNewPasswordOnceItIsRotated() throws Exception {
    // given
    broker = startBroker();
    client = broker.newClientBuilder().build();
    createProcessInstance("before-rotation");
    awaitExported("before-rotation");

    // when
    setPassword("New_Pass123!");
    createProcessInstance("after-rotation");

    // then
    awaitExported("after-rotation");
  }

  private TestStandaloneBroker startBroker() throws Exception {
    Files.writeString(secrets.resolve("exporter-password"), "Old_Pass123!", StandardCharsets.UTF_8);
    final var store = new FileStore();
    store.setPath(secrets.toString());
    return new TestStandaloneBroker()
        .withUnauthenticatedAccess()
        .withSecondaryStorageType(SecondaryStorageType.none)
        .withUnifiedConfig(
            camunda -> {
              camunda.getSecrets().getInternalConfig().setFile(store);
              camunda.getSecrets().setRefreshInterval(Duration.ofSeconds(30));
            })
        .withExporter(
            "optimize",
            config -> {
              config.setClassName(ElasticsearchExporter.class.getName());
              config.setArgs(
                  Map.of(
                      "url",
                      "http://" + ELASTICSEARCH.getHttpHostAddress(),
                      "authentication",
                      Map.of("username", username, "password", "secret:exporter-password"),
                      "bulk",
                      Map.of("size", 1, "delay", 1),
                      "index",
                      Map.of("prefix", INDEX_PREFIX)));
            })
        .start()
        .awaitCompleteTopology();
  }

  /** Sets the password in Elasticsearch, and in the configuration secrets store. */
  private void setPassword(final String password) throws Exception {
    admin()
        .body(
            """
            {"password": "%s", "roles": ["rotation-exporter"]}"""
                .formatted(password))
        .put("/_security/user/" + username)
        .then()
        .statusCode(200);
    if (broker != null) {
      Files.writeString(secrets.resolve("exporter-password"), password, StandardCharsets.UTF_8);
    }
  }

  private void createProcessInstance(final String processId) {
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId).startEvent().endEvent().done(),
            processId + ".bpmn")
        .send()
        .join();
    client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
  }

  private void awaitExported(final String processId) {
    Awaitility.await("until the exporter exported the records of " + processId)
        .atMost(Duration.ofMinutes(2))
        .pollInterval(Duration.ofSeconds(1))
        .ignoreExceptions()
        .until(
            () -> {
              admin().post("/%s*/_refresh".formatted(INDEX_PREFIX)).then().statusCode(200);
              return admin()
                      .body(
                          """
                          {"query": {"term": {"value.bpmnProcessId": "%s"}}}"""
                              .formatted(processId))
                      .post("/%s*/_count".formatted(INDEX_PREFIX))
                      .then()
                      .statusCode(200)
                      .extract()
                      .<Integer>path("count")
                  > 0;
            });
  }

  private static RequestSpecification admin() {
    return given()
        .baseUri("http://" + ELASTICSEARCH.getHttpHostAddress())
        .auth()
        .preemptive()
        .basic(ELASTIC_USER, ELASTIC_PASSWORD)
        .contentType(ContentType.JSON);
  }
}
