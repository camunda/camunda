/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

class EffectiveConfigListenerTest {

  private static final String SECRET = "s3cr3t-sentinel";

  @Test
  void shouldDescribeTheLoadTesterAndClientProperties() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.threads", "3")
            .withProperty("camunda.client.rest-address", "http://gateway:8080")
            .withProperty("camunda.clients.query.primary", "false");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .contains("load-tester.starter.threads=3")
        .contains("camunda.client.rest-address=http://gateway:8080")
        .contains("camunda.clients.query.primary=false");
  }

  @Test
  void shouldDescribeTheValueOfAnOverridingEnvironmentVariableOnce() {
    // given
    final var environment =
        new MockEnvironment().withProperty("camunda.client.rest-address", "http://yaml:8080");
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of("CAMUNDA_CLIENT_REST_ADDRESS", "http://env:8080")));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .contains("camunda.client.rest-address=http://env:8080")
        .doesNotContain("CAMUNDA_CLIENT_REST_ADDRESS");
  }

  @Test
  void shouldDescribeAnEnvironmentVariableThatNoPropertyDeclares() {
    // given
    final var environment = new MockEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of("CAMUNDA_CLIENT_MAX_HTTP_CONNECTIONS", "50")));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).contains("CAMUNDA_CLIENT_MAX_HTTP_CONNECTIONS=50");
  }

  @Test
  void shouldNotDescribeUnrelatedProperties() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("java.class.path", "/app/secret.jar")
            .withProperty("spring.application.name", "load-tester")
            .withProperty("camunda.data.secondary-storage.type", "elasticsearch");
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource("systemEnvironment", Map.of("PATH", "/usr/bin")));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEmpty();
  }

  @Test
  void shouldMaskTheValueOfSecretProperties() {
    // given
    final var secretKeys =
        List.of(
            "camunda.client.auth.password",
            "camunda.client.auth.client-secret",
            "camunda.client.auth.token-url",
            "camunda.client.auth.client-assertion.keystore-password",
            "camunda.client.mtls.key-password",
            "camunda.client.mtls.key-passphrase",
            "camunda.client.mtls.key",
            "camunda.clients.main.mtls.key",
            "load-tester.optimize.client-secret",
            "load-tester.optimize.apiKey");
    final var environment = new MockEnvironment();
    secretKeys.forEach(key -> environment.setProperty(key, SECRET));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains(secretKeys.stream().map(key -> key + "=****").toList());
  }

  @Test
  void shouldMaskTheValueOfSecretEnvironmentVariables() {
    // given
    final var secretVariables =
        List.of(
            "CAMUNDA_CLIENT_AUTH_CLIENT_SECRET",
            "CAMUNDA_CLIENT_MTLS_KEY",
            "CAMUNDA_CLIENT_MTLS_KEY_PASSPHRASE");
    final var environment = new MockEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment",
                secretVariables.stream().collect(Collectors.toMap(name -> name, name -> SECRET))));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains(secretVariables.stream().map(name -> name + "=****").toList());
  }

  @Test
  void shouldNotMaskTheMtlsPathsOfTheKeyAndTheCertificate() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.mtls.key-path", "/certs/tls.key")
            .withProperty("camunda.client.mtls.cert-path", "/certs/tls.crt");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .contains("camunda.client.mtls.key-path=/certs/tls.key")
        .contains("camunda.client.mtls.cert-path=/certs/tls.crt");
  }

  @Test
  void shouldNotMaskPropertiesThatOnlyHaveKeyInTheirName() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.business-key", "businessKey")
            .withProperty("load-tester.worker.correlation-key-variable-name", "correlationKey-var");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .contains("load-tester.starter.business-key=businessKey")
        .contains("load-tester.worker.correlation-key-variable-name=correlationKey-var");
  }

  @Test
  void shouldRemoveUserInfoFromAddresses() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.grpc-address", "http://user:" + SECRET + "@gateway:26500")
            .withProperty("camunda.client.rest-address", "https://" + SECRET + "@gateway:8080/api");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains("camunda.client.grpc-address=http://gateway:26500")
        .contains("camunda.client.rest-address=https://gateway:8080/api");
  }

  @Test
  void shouldRemoveQueryAndFragmentFromAddresses() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty(
                "camunda.client.rest-address",
                "https://gateway:8080/api?access_token=" + SECRET + "#" + SECRET)
            .withProperty("camunda.client.grpc-address", "http://gateway:26500?key=" + SECRET);

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains("camunda.client.rest-address=https://gateway:8080/api")
        .contains("camunda.client.grpc-address=http://gateway:26500");
  }

  @Test
  void shouldKeepAQuestionMarkInValuesThatAreNotAddresses() {
    // given
    final var environment =
        new MockEnvironment().withProperty("load-tester.worker.message-name", "ready?#1");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("load-tester.worker.message-name=ready?#1");
  }

  @Test
  void shouldKeepTheDescriptionOnOneLine() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.payload-path", "first\nsecond\r\nthird");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo("load-tester.starter.payload-path=first second third")
        .doesNotContain("\n", "\r");
  }

  @Test
  void shouldNotFailTheStartupWhenThePropertiesCannotBeRead() {
    // given
    final var environment =
        new MockEnvironment() {
          @Override
          public String getProperty(final String key) {
            throw new IllegalStateException("cannot resolve " + key);
          }
        }.withProperty("load-tester.starter.threads", "3");
    final var listener = new EffectiveConfigListener();

    // when / then
    assertThatCode(() -> listener.onApplicationEvent(preparedEventOf(environment)))
        .doesNotThrowAnyException();
  }

  @Test
  @Timeout(30)
  void shouldLogBeforeAnyBeanIsCreated() {
    // given
    final var events = new ArrayList<String>();
    WaitingForTheCluster.events = events;
    final var listener =
        new EffectiveConfigListener() {
          @Override
          void log(final String description) {
            events.add("configuration logged");
          }
        };

    // when
    try (final var ignored =
        new SpringApplicationBuilder(WaitingForTheCluster.class)
            .web(WebApplicationType.NONE)
            .listeners(listener)
            .run()) {

      // then
      assertThat(events).containsExactly("configuration logged", "waiting for the cluster");
    }
  }

  private static ApplicationPreparedEvent preparedEventOf(
      final ConfigurableEnvironment environment) {
    final var context = new GenericApplicationContext();
    context.setEnvironment(environment);
    return new ApplicationPreparedEvent(new SpringApplication(), new String[0], context);
  }

  static class WaitingForTheCluster {

    static List<String> events = new ArrayList<>();

    @PostConstruct
    void waitForTheCluster() {
      events.add("waiting for the cluster");
    }
  }
}
