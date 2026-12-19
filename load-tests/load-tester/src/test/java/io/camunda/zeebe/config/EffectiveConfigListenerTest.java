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
import org.springframework.util.PlaceholderResolutionException;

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
            "camunda.client.cluster-variables.variables[0].value",
            "camunda.clients.main.cluster-variables.variables[0].value",
            "camunda.client.auth.method",
            "camunda.client.auth.a-field-added-later",
            "camunda.clients.main.auth.audience",
            "camunda.client.mtls.key-path",
            "camunda.client.mtls.cert-path",
            "load-tester.optimize.client-secret",
            "load-tester.optimize.apiKey");
    final var environment = new MockEnvironment();
    secretKeys.forEach(key -> environment.setProperty(key, SECRET));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains(
            "camunda.client.auth=****",
            "camunda.clients.main.auth=****",
            "camunda.client.mtls=****",
            "camunda.clients.main.mtls=****",
            "camunda.client.cluster-variables=****",
            "camunda.clients.main.cluster-variables=****",
            "load-tester.optimize.client-secret=****",
            "load-tester.optimize.apiKey=****")
        .doesNotContain("key-passphrase", "client-assertion", "a-field-added-later");
  }

  @Test
  void shouldMaskTheValueOfSecretEnvironmentVariables() {
    // given
    final var secretVariables =
        List.of(
            "CAMUNDA_CLIENT_AUTH_CLIENT_SECRET",
            "CAMUNDA_CLIENT_MTLS_KEY",
            "CAMUNDA_CLIENT_MTLS_KEY_PASSPHRASE",
            "CAMUNDA_CLIENT_AUTH_METHOD",
            "CAMUNDA_CLIENT_MTLS_CERT_PATH");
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
        .contains("CAMUNDA_CLIENT_AUTH=****", "CAMUNDA_CLIENT_MTLS=****")
        .doesNotContain("PASSPHRASE", "CERT_PATH");
  }

  @Test
  void shouldNotMaskPropertiesOutsideTheCredentialSettings() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.mode", "self-managed")
            .withProperty("camunda.client.worker.defaults.type", "benchmark-task")
            .withProperty("camunda.client.max-http-connections", "100")
            .withProperty("load-tester.optimize.audience", "optimize-api")
            .withProperty("load-tester.worker.author-name", "me");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .contains("camunda.client.mode=self-managed")
        .contains("camunda.client.worker.defaults.type=benchmark-task")
        .contains("camunda.client.max-http-connections=100")
        .contains("load-tester.optimize.audience=optimize-api")
        .contains("load-tester.worker.author-name=me");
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
        .contains("camunda.client.rest-address=https://gateway:8080/****");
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
        .contains("camunda.client.rest-address=https://gateway:8080/****")
        .contains("camunda.client.grpc-address=http://gateway:26500");
  }

  @Test
  void shouldMaskValuesThatAreNeitherPlainTextNorAnAddress() {
    // given
    final var environment =
        new MockEnvironment().withProperty("load-tester.worker.message-name", "ready?#1");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("load-tester.worker.message-name=****");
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
        .isEqualTo("load-tester.starter.payload-path=****")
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
  void shouldMaskAddressesWithAnAtSignThatIsNotUserInfo() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "https://gateway/api?token=x@" + SECRET)
            .withProperty("camunda.client.grpc-address", " https://gateway:26500/#x@" + SECRET)
            .withProperty("load-tester.optimize.base-url", "http://user:12345#tail@gateway:8080")
            .withProperty(
                "load-tester.optimize.keycloak-url", "http://user:12345?tail@keycloak:80");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET, "12345", "tail")
        .contains("camunda.client.rest-address=****")
        .contains("camunda.client.grpc-address=****")
        .contains("load-tester.optimize.base-url=****")
        .contains("load-tester.optimize.keycloak-url=****");
  }

  @Test
  void shouldMaskAddressesWithMoreThanOneAtSign() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "https://user:first@second#last@gateway:1")
            .withProperty("camunda.client.grpc-address", "https://user:first@second@gateway:1")
            .withProperty(
                "load-tester.optimize.base-url", "https://user:first@second/last@gateway");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain("first", "second", "last")
        .contains("camunda.client.rest-address=****")
        .contains("camunda.client.grpc-address=****")
        .contains("load-tester.optimize.base-url=****");
  }

  @Test
  void shouldMaskAddressesThatHaveNoHost() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "http://user:" + SECRET)
            .withProperty("camunda.client.grpc-address", "https://user:" + SECRET + "/api")
            .withProperty("load-tester.optimize.base-url", "http://user:" + SECRET + "?x=1");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains("camunda.client.rest-address=****")
        .contains("camunda.client.grpc-address=****")
        .contains("load-tester.optimize.base-url=****");
  }

  @Test
  void shouldMaskCredentialsWhoseNameHasCharactersThatBindingIgnores() {
    // given
    final var spellings =
        List.of(
            "load-tester.optimize.client-se+cret",
            "load-tester.optimize.client-se~cret",
            "load-tester.optimize.client-se!cret",
            "load-tester.optimize.client-se:cret",
            "load-tester.optimize.client-se cret",
            "load-tester.optimize.client-se/cret",
            "camunda.client.mtls.key",
            "camunda.client.m+tls.key",
            "camunda.client.m~tls.key",
            "camunda.client.au~th.method");

    // when
    final var unmasked =
        spellings.stream()
            .filter(
                name -> {
                  final var environment = new MockEnvironment().withProperty(name, SECRET);
                  return EffectiveConfigListener.describe(environment).contains(SECRET);
                })
            .toList();

    // then
    assertThat(unmasked).isEmpty();
  }

  @Test
  void shouldMaskEnvironmentVariablesWhoseSectionNameHasCharactersThatBindingIgnores() {
    // given
    final var names =
        List.of(
            "CAMUNDA_CLIENTS_QUERY_M+TLS_KEY",
            "CAMUNDA_CLIENTS_QUERY_AU+TH_USERNAME",
            "CAMUNDA_CLIENT_AU~TH_METHOD",
            "CAMUNDA_CLIENT_CLUSTER+VARIABLES_VARIABLES_0__VALUE");

    // when
    final var unmasked =
        names.stream()
            .filter(
                name -> {
                  final var environment = new MockEnvironment();
                  environment
                      .getPropertySources()
                      .addFirst(
                          new SystemEnvironmentPropertySource(
                              "systemEnvironment", Map.of(name, SECRET)));
                  return EffectiveConfigListener.describe(environment).contains(SECRET);
                })
            .toList();

    // then
    assertThat(unmasked).isEmpty();
  }

  @Test
  void shouldNotLetAPropertyNameBreakTheLine() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.worker.override.a\nEffective config: forged", "x")
            .withProperty("camunda.client.worker.override.b\r\u001b[31mred c‮flipped", "y")
            .withProperty("camunda.client.auth.d\ne", "z");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain("\n", "\r", "\u001b", " ", "‮")
        .contains("camunda.client.worker.override.a?Effective config: forged=x")
        .contains("camunda.client.worker.override.b??[31mred?c?flipped=y")
        .contains("camunda.client.auth=****");
  }

  @Test
  void shouldNotPrintTheNonRootPathOfAnAddress() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty(
                "camunda.client.rest-address", "https://gateway:8080/api/access-token/" + SECRET)
            .withProperty("camunda.client.grpc-address", "https://gateway:26500/line%0Abreak")
            .withProperty("load-tester.optimize.base-url", "http://optimize/a;b=c/d");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains("camunda.client.rest-address=https://gateway:8080/****")
        .contains("camunda.client.grpc-address=https://gateway:26500/****")
        .contains("load-tester.optimize.base-url=http://optimize/****")
        .doesNotContain("\n");
  }

  @Test
  void shouldPrintAddressesWithoutAPathOrWithTheRootPathAsTheyAre() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "http://gateway:8080")
            .withProperty("camunda.client.grpc-address", "http://gateway:26500/");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo(
            "camunda.client.grpc-address=http://gateway:26500/, "
                + "camunda.client.rest-address=http://gateway:8080");
  }

  @Test
  void shouldMaskCredentialsWhoseNameHasBrackets() {
    // given
    final var spellings =
        List.of(
            "camunda.client.mtls[key]",
            "camunda.client.mtls[0].key",
            "camunda.client.auth[0]",
            "camunda.client.AUTH[0]",
            "camunda.client[auth].client-id",
            "camunda.client.m-tls[key]",
            "camunda.client.m+tls[0].key",
            "camunda.client.au~th[0]",
            "camunda.clients.query.auth[0]",
            "camunda.client.cluster-variables[0]");

    // when
    final var unmasked =
        spellings.stream()
            .filter(
                name -> {
                  final var environment = new MockEnvironment().withProperty(name, SECRET);
                  return EffectiveConfigListener.describe(environment).contains(SECRET);
                })
            .toList();

    // then
    assertThat(unmasked).isEmpty();
  }

  @Test
  void shouldMaskTheValueOfAnAddressSettingWhateverItsSyntax() {
    // given
    final var spellings =
        List.of(
            "camunda.client.rest-address",
            "camunda.client.grpc-address",
            "camunda.clients.query.rest-address",
            "camunda.client.zeebe.gateway-url",
            "camunda.client.rest-add+ress",
            "load-tester.optimize.base-url",
            "load-tester.optimize.keycloak-url");
    final var values =
        List.of("/api/access-token/" + SECRET, "api/" + SECRET, SECRET, "gateway:8080/" + SECRET);

    // when
    final var unmasked =
        spellings.stream()
            .flatMap(name -> values.stream().map(value -> Map.entry(name, value)))
            .filter(
                setting -> {
                  final var environment =
                      new MockEnvironment().withProperty(setting.getKey(), setting.getValue());
                  return EffectiveConfigListener.describe(environment).contains(SECRET);
                })
            .toList();

    // then
    assertThat(unmasked).isEmpty();
  }

  @Test
  void shouldMaskTheValueOfAnAddressSettingGivenByAnEnvironmentVariable() {
    // given
    final var environment = new MockEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment",
                Map.of("CAMUNDA_CLIENT_REST_ADDRESS", "/api/access-token/" + SECRET)));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain(SECRET).contains("=****");
  }

  @Test
  void shouldStillPrintTheRelativePathOfASettingThatIsNotAnAddress() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.payload-path", "bpmn/big_payload.json");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("load-tester.starter.payload-path=bpmn/big_payload.json");
  }

  @Test
  void shouldNotPrintTheNamesBelowACredentialSetting() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.cluster-variables.variables[0].value." + SECRET, "true")
            .withProperty("camunda.clients.main.cluster-variables.global.db-" + SECRET, "x")
            .withProperty("camunda.client.auth.nested." + SECRET, "x")
            .withProperty("camunda.client.mtls." + SECRET + ".key", "x")
            .withProperty("load-tester.optimize.password." + SECRET, "x");
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment",
                Map.of("CAMUNDA_CLIENT_CLUSTERVARIABLES_VARIABLES_0__VALUE_S3CR3T_SENTINEL", "x")));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContainIgnoringCase(SECRET)
        .doesNotContainIgnoringCase("s3cr3t_sentinel")
        .contains("camunda.client.cluster-variables=****")
        .contains("camunda.clients.main.cluster-variables=****")
        .contains("camunda.client.auth=****")
        .contains("camunda.client.mtls=****")
        .contains("load-tester.optimize.password=****");
  }

  @Test
  void shouldMaskCredentialsWrittenWithRelaxedBindingSpellings() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.optimize.client-se-cret", SECRET)
            .withProperty("camunda.client.m-tls.key", SECRET)
            .withProperty("camunda.client.m_tls.key-pass_phrase", SECRET)
            .withProperty("camunda.client.au-th.method", SECRET)
            .withProperty("camunda.clients.main.cluster-var-iables.global.value", SECRET)
            .withProperty("camunda.client.worker.defaults.na-me", "benchmark-worker");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains("load-tester.optimize.client-se-cret=****")
        .contains("camunda.client.m-tls=****")
        .contains("camunda.client.m_tls=****")
        .contains("camunda.client.au-th=****")
        .contains("camunda.clients.main.cluster-var-iables=****")
        .contains("camunda.client.worker.defaults.na-me=benchmark-worker");
  }

  @Test
  void shouldMaskAddressesWithAPortThatIsOutOfRange() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "http://user:48151623")
            .withProperty("camunda.client.grpc-address", "https://user:48151623/api")
            .withProperty("load-tester.optimize.base-url", "http://user:65536")
            .withProperty("load-tester.optimize.keycloak-url", "http://user:99999999999999999999");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain("48151623", "65536", "99999999999999999999")
        .contains("camunda.client.rest-address=****")
        .contains("camunda.client.grpc-address=****")
        .contains("load-tester.optimize.base-url=****")
        .contains("load-tester.optimize.keycloak-url=****");
  }

  @Test
  void shouldPrintAddressesWithTheHighestValidPort() {
    // given
    final var environment =
        new MockEnvironment().withProperty("camunda.client.rest-address", "http://gateway:65535");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("camunda.client.rest-address=http://gateway:65535");
  }

  @Test
  void shouldMaskAddressesThatHaveASchemeButNoSlashesAfterIt() {
    // given
    final var addresses =
        List.of(
            "https:/user:" + SECRET,
            "https:alice:" + SECRET,
            " https:/user:" + SECRET,
            "//user:" + SECRET,
            "user:" + SECRET);

    // when
    final var leaks =
        addresses.stream()
            .filter(
                address -> {
                  final var single =
                      new MockEnvironment().withProperty("camunda.client.rest-address", address);
                  return !EffectiveConfigListener.describe(single)
                      .equals("camunda.client.rest-address=****");
                })
            .toList();

    // then
    assertThat(leaks).isEmpty();
  }

  @Test
  void shouldNeverPrintAPasswordPlacedInAnAddress() {
    // given
    final var passwords = List.of("48151623", "s3cr3tsentinel", "first@second#last");
    final var passwordParts = List.of("48151623", "s3cr3tsentinel", "first", "second", "last");
    final var addresses =
        passwords.stream().flatMap(password -> addressesContaining(password).stream()).toList();

    // when
    final var leaks =
        addresses.stream()
            .filter(
                address -> {
                  final var environment =
                      new MockEnvironment().withProperty("camunda.client.rest-address", address);
                  final var description = EffectiveConfigListener.describe(environment);
                  return passwordParts.stream().anyMatch(description::contains);
                })
            .toList();

    // then
    assertThat(leaks).isEmpty();
  }

  @Test
  void shouldMaskAddressesThatCannotBeParsedSafely() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty(
                "camunda.client.grpc-address", "http://user:" + SECRET + "#tail@gateway:1")
            .withProperty("camunda.client.rest-address", "//user:" + SECRET + "@gateway:8080")
            .withProperty("load-tester.optimize.base-url", "https:/user:" + SECRET + "@gateway:80")
            .withProperty(
                "load-tester.optimize.keycloak-url", "http://user:" + SECRET + "?tail@keycloak:80");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .doesNotContain("tail")
        .contains("camunda.client.grpc-address=****")
        .contains("camunda.client.rest-address=****")
        .contains("load-tester.optimize.base-url=****")
        .contains("load-tester.optimize.keycloak-url=****");
  }

  @Test
  void shouldReportAFailureWithoutItsMessage() {
    // given
    final var failures = new ArrayList<String>();
    final var listener =
        new EffectiveConfigListener() {
          @Override
          void logFailure(final String errorType) {
            failures.add(errorType);
          }
        };
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "https://user:" + SECRET + "@${MISSING}");

    // when
    listener.onApplicationEvent(preparedEventOf(environment));

    // then
    assertThat(failures)
        .singleElement()
        .isEqualTo(PlaceholderResolutionException.class.getName())
        .satisfies(failure -> assertThat(failure).doesNotContain(SECRET));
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

  private static List<String> addressesContaining(final String password) {
    final var addresses = new ArrayList<String>();
    for (final var scheme :
        List.of("http://", "https://", "//", "https:/", "", " http://", "\thttp://")) {
      for (final var separator :
          List.of("", "#tail", "?tail", "/tail", ":tail", "@tail", "%40tail")) {
        addresses.addAll(addressesContaining(password, scheme, separator));
      }
    }
    return addresses;
  }

  @Test
  void shouldDescribeTheDerivedMaxInFlightRequestsOfTheStarterIncludingTheDefaults() {
    // given
    final var environment = new MockEnvironment();
    environment.setActiveProfiles("starter");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).contains("load-tester.starter.max-in-flight-requests=3000");
  }

  @Test
  void shouldDescribeTheMaxInFlightRequestsOfTheConfiguredWorkloadModel() {
    // given
    final var open =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "100")
            .withProperty("load-tester.starter.workload-model", "open");
    final var closed =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "100")
            .withProperty("load-tester.starter.workload-model", "closed");
    open.setActiveProfiles("starter");
    closed.setActiveProfiles("starter");

    // when / then
    assertThat(EffectiveConfigListener.describe(open))
        .contains("load-tester.starter.max-in-flight-requests=1000");
    assertThat(EffectiveConfigListener.describe(closed))
        .contains("load-tester.starter.max-in-flight-requests=100");
  }

  @Test
  void shouldNotDescribeTheMaxInFlightRequestsOutsideTheStarter() {
    // given
    final var environment = new MockEnvironment().withProperty("load-tester.starter.rate", "100");
    environment.setActiveProfiles("worker");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain("max-in-flight-requests");
  }

  @Test
  void shouldKeepTheDescriptionWhenTheStarterPropertiesCannotBeBound() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "fast")
            .withProperty("load-tester.starter.threads", "3");
    environment.setActiveProfiles("starter");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .contains("load-tester.starter.threads=3")
        .doesNotContain("max-in-flight-requests");
  }

  private static List<String> addressesContaining(
      final String password, final String scheme, final String separator) {
    final var addresses = new ArrayList<String>();
    for (final var suffix : List.of("", "/api", ":8080", ":8080/api?x=1#y")) {
      addresses.add(scheme + "user:" + password + separator + "@gateway" + suffix);
      addresses.add(scheme + password + separator + "@gateway" + suffix);
      addresses.add(scheme + "gateway" + suffix + "?token=" + password + separator);
      addresses.add(scheme + "gateway" + suffix + "#" + password + separator + "@x");
      addresses.add(scheme + "gateway" + suffix + "?x=a@" + password + separator);
    }
    return addresses;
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
