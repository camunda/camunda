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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.context.ConfigurableApplicationContext;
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
    assertThat(entriesOf(description))
        .contains(
            "load-tester.starter.threads=3",
            "camunda.client.rest-address=http://gateway:8080",
            "camunda.clients.query.primary=false");
  }

  @Test
  void shouldDescribeEveryJobWorkerDefault() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.worker.defaults.stream-inactivity-timeout", "45s")
            .withProperty("camunda.client.worker.defaults.max-retries", "2")
            .withProperty("camunda.client.worker.defaults.retry-backoff", "300ms")
            .withProperty("camunda.client.worker.defaults.with-lease", "true")
            .withProperty("camunda.client.worker.defaults.force-fetch-all-variables", "true")
            .withProperty("camunda.client.worker.defaults.tenant-filter", "ASSIGNED")
            .withProperty("camunda.client.worker.defaults.tenant-ids[0]", "tenant-a")
            .withProperty("camunda.client.worker.defaults.tenant-ids[1]", "tenant-b")
            .withProperty("camunda.client.worker.defaults.fetch-variables", "first,second");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.worker.defaults.stream-inactivity-timeout=45s",
            "camunda.client.worker.defaults.max-retries=2",
            "camunda.client.worker.defaults.retry-backoff=300ms",
            "camunda.client.worker.defaults.with-lease=true",
            "camunda.client.worker.defaults.force-fetch-all-variables=true",
            "camunda.client.worker.defaults.tenant-filter=ASSIGNED",
            "camunda.client.worker.defaults.tenant-ids=tenant-a,tenant-b",
            "camunda.client.worker.defaults.fetch-variables=first,second");
  }

  @Test
  void shouldDescribeTheMessageAndRequestLimitsOfTheClient() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.request-timeout-offset", "2s")
            .withProperty("camunda.client.message-time-to-live", "30s")
            .withProperty("camunda.client.max-message-size", "8MB")
            .withProperty("camunda.client.max-metadata-size", "16KB")
            .withProperty("camunda.client.override-authority", "gateway.internal")
            .withProperty("camunda.client.prefix-physical-tenant-path", "false");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.request-timeout-offset=2s",
            "camunda.client.message-time-to-live=30s",
            "camunda.client.max-message-size=8MB",
            "camunda.client.max-metadata-size=16KB",
            "camunda.client.override-authority=gateway.internal",
            "camunda.client.prefix-physical-tenant-path=false");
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
  void shouldNeverPrintASettingOfACredentialSectionWhicheverWayItIsSpelled() {
    // given
    final var spellings =
        List.of(
            "camunda.client.auth.client-secret",
            "camunda.client.auth.password",
            "camunda.client.auth[0]",
            "camunda.client.auth.client-id",
            "camunda.client.mtls.key",
            "camunda.client.mtls[key]",
            "camunda.client.mtls[0].key",
            "camunda.client.m-tls.key",
            "camunda.client.m+tls.key",
            "camunda.client[auth].client-secret",
            "camunda.client[auth]" + SECRET + ".value",
            "camunda.client.cluster-variables.name",
            "camunda.client.cluster-variables.variables[0].value",
            "camunda.client.cluster-variables[0]",
            "camunda.client.ca-certificate-path",
            "camunda.client.cloud.client-secret",
            "camunda.client.deployment.resources",
            "camunda.clients.query.auth.password",
            "camunda.clients.query.mtls.key-passphrase",
            "camunda.clients[query].auth.password",
            "load-tester.optimize.client-secret",
            "load-tester.optimize.client-id",
            "load-tester.optimize.audience");
    final var environment = new MockEnvironment();
    spellings.forEach(name -> environment.setProperty(name, SECRET));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEmpty();
  }

  @Test
  void shouldNeverPrintASettingOfACredentialSectionGivenAsAnEnvironmentVariable() {
    // given
    final var variables =
        List.of(
            "CAMUNDA_CLIENT_AUTH_CLIENT_SECRET",
            "CAMUNDA_CLIENT_AUTH_PASSWORD",
            "CAMUNDA_CLIENT_MTLS_KEY",
            "CAMUNDA_CLIENT_MTLS_KEY_PASSPHRASE",
            "CAMUNDA_CLIENT_CLUSTER_VARIABLES_VARIABLES_0_VALUE",
            "CAMUNDA_CLIENT_CLUSTERVARIABLES_VARIABLES_0_VALUE",
            "CAMUNDA_CLIENT_CA_CERTIFICATE_PATH",
            "CAMUNDA_CLIENT_CLOUD_CLIENT_SECRET",
            "CAMUNDA_CLIENTS_QUERY_AUTH_PASSWORD",
            "CAMUNDA_CLIENTS_QUERY_M+TLS_KEY",
            "CAMUNDA_CLIENTS_QUERY_AU+TH_USERNAME",
            "CAMUNDA_CLIENTS_MY_CLIENT_AUTH_CLIENT_SECRET",
            "CAMUNDA_CLIENTS_MY_CLIENT_MTLS_KEY",
            "LOAD_TESTER_OPTIMIZE_CLIENT_SECRET",
            "LOAD_TESTER_OPTIMIZE_CLIENT_ID",
            "LOAD_TESTER_OPTIMIZE_AUDIENCE");
    final var values = new HashMap<String, Object>();
    variables.forEach(name -> values.put(name, SECRET));
    final var environment = new MockEnvironment();
    environment
        .getPropertySources()
        .addFirst(new SystemEnvironmentPropertySource("systemEnvironment", values));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEmpty();
  }

  @Test
  void shouldDescribeASettingThatNoListNamesSoANewSettingNeedsNoChangeHere() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.a-setting-of-a-future-release", "7")
            .withProperty("camunda.client.a-setting-of-a-future-release", "8")
            .withProperty("camunda.clients.query.a-setting-of-a-future-release", "9")
            .withProperty("camunda.client.worker.override.task.max-jobs-active", "5");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .containsExactly(
            "camunda.client.a-setting-of-a-future-release=8",
            "camunda.client.worker.override.task.max-jobs-active=5",
            "camunda.clients.query.a-setting-of-a-future-release=9",
            "load-tester.a-setting-of-a-future-release=7");
  }

  @Test
  void shouldNotDescribeSettingsOutsideTheLoadTesterAndTheClients() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("java.class.path", "first.jar:second.jar")
            .withProperty("spring.datasource.password", SECRET)
            .withProperty("zeebe.client.secret", SECRET)
            .withProperty("camunda.other.setting", "7")
            .withProperty("load-tester-other.setting", "7");
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of("PATH", "/usr/bin", "HOME", "/home/someone")));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEmpty();
  }

  @Test
  void shouldDescribeASettingOnceUnderItsDashedNameWhicheverWayItIsSpelled() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "http://dashed:8080")
            .withProperty("load-tester.starter.RATE", "7");
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of("CAMUNDA_CLIENT_REST_ADDRESS", "http://env:8080")));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo("camunda.client.rest-address=http://env:8080, " + "load-tester.starter.rate=7");
  }

  @Test
  void shouldDescribeASettingOfTheLoadTesterThatOnlyAnEnvironmentVariableSetsUnderItsRoot() {
    // given
    final var environment = new MockEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of("LOAD_TESTER_STARTER_NEW_SETTING", "7")));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("load-tester.starter.new.setting=7");
  }

  @Test
  void shouldDescribeTheValueOfAnEnvironmentVariableOverridingAProperty() {
    // given
    final var environment = new MockEnvironment().withProperty("load-tester.starter.threads", "3");
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment", Map.of("LOAD_TESTER_STARTER_THREADS", "5")));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("load-tester.starter.threads=5");
  }

  @Test
  void shouldDescribeASettingThatOnlyAnEnvironmentVariableSetsUnderTheNameOfTheVariable() {
    // given
    final var environment = new MockEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new SystemEnvironmentPropertySource(
                "systemEnvironment",
                Map.of(
                    "CAMUNDA_CLIENT_RESTADDRESS", "http://first:8080",
                    "CAMUNDA_CLIENT_GRPC_ADDRESS", "http://second:26500")));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo(
            "camunda.client.grpc.address=http://second:26500, "
                + "camunda.client.restaddress=http://first:8080");
  }

  @Test
  void shouldDescribeTheExtraBpmnModelsOfIndexedEnvironmentVariables() {
    // given
    final var environment =
        environmentWithVariables(
            Map.of(
                "LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_0_", "bpmn/realistic/first.bpmn",
                "LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_1_", "bpmn/realistic/second.bpmn",
                "LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_3_", "bpmn/realistic/after-a-gap.bpmn"));
    environment.setProperty("load-tester.starter.extra-bpmn-models", "");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo(
            "load-tester.starter.extra-bpmn-models="
                + "bpmn/realistic/first.bpmn,bpmn/realistic/second.bpmn");
  }

  @Test
  void shouldDescribeTheExtraBpmnModelsOfIndexedEnvironmentVariablesWithoutAnyProperty() {
    // given
    final var environment =
        environmentWithVariables(
            Map.of("LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_0_", "bpmn/realistic/first.bpmn"));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo("load-tester.starter.extra-bpmn-models=bpmn/realistic/first.bpmn");
  }

  @Test
  void shouldPreferTheExtraBpmnModelsOfAPropertyToThoseOfEnvironmentVariables() {
    // given
    final var environment =
        environmentWithVariables(
            Map.of("LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_0_", "bpmn/from-a-variable.bpmn"));
    environment.setProperty(
        "load-tester.starter.extra-bpmn-models[0]", "bpmn/from-a-property.bpmn");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo("load-tester.starter.extra-bpmn-models=bpmn/from-a-property.bpmn");
  }

  @Test
  void shouldMaskAnExtraBpmnModelOfAnEnvironmentVariableThatIsNotPlainText() {
    // given
    final var environment =
        environmentWithVariables(
            Map.of("LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_0_", "https://user:" + SECRET + "@x/a"));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo("load-tester.starter.extra-bpmn-models=****")
        .doesNotContain(SECRET);
  }

  @Test
  void shouldPrintAValueWithCommasAndSpacesAsItIsConfigured() {
    // given
    final var environment =
        new MockEnvironment().withProperty("load-tester.disabled-queries", "first, second ,,third");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("load-tester.disabled-queries=first, second ,,third");
  }

  @Test
  void shouldDescribeValuesThatDifferOnlyInTheirSpacesDifferently() {
    // given
    final var spaced =
        new MockEnvironment().withProperty("load-tester.disabled-queries", "first, second");
    final var tight =
        new MockEnvironment().withProperty("load-tester.disabled-queries", "first,second");

    // when / then
    assertThat(EffectiveConfigListener.describe(spaced))
        .isNotEqualTo(EffectiveConfigListener.describe(tight));
  }

  @Test
  void shouldDescribeTheExtraBpmnModelsOfIndexedProperties() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.extra-bpmn-models[0]", "bpmn/first.bpmn")
            .withProperty("load-tester.starter.extra-bpmn-models[1]", "bpmn/second.bpmn");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo("load-tester.starter.extra-bpmn-models=bpmn/first.bpmn,bpmn/second.bpmn");
  }

  @Test
  void shouldDescribeTheExtraBpmnModelsOfACommaSeparatedValueAsItIsConfigured() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty(
                "load-tester.starter.extra-bpmn-models", "bpmn/first.bpmn, bpmn/second.bpmn");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo("load-tester.starter.extra-bpmn-models=bpmn/first.bpmn, bpmn/second.bpmn");
  }

  @Test
  void shouldMaskAListWithAnEntryThatHoldsACommaSoTheEntriesCanBeToldApart() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.extra-bpmn-models[0]", "bpmn/first,second.bpmn")
            .withProperty("load-tester.starter.extra-bpmn-models[1]", "bpmn/third.bpmn");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("load-tester.starter.extra-bpmn-models=****");
  }

  @Test
  void shouldMaskTheExtraBpmnModelsOfAVariableThatHoldsAComma() {
    // given
    final var environment =
        environmentWithVariables(
            Map.of("LOAD_TESTER_STARTER_EXTRA_BPMN_MODELS_0_", "bpmn/first,second.bpmn"));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("load-tester.starter.extra-bpmn-models=****");
  }

  @Test
  void shouldDescribeTheSettingsOfEachNamedClient() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.clients.main.primary", "true")
            .withProperty("camunda.clients.query.primary", "false")
            .withProperty("camunda.clients.query.max-http-connections", "50")
            .withProperty("camunda.clients.query.auth.client-secret", SECRET);

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo(
            "camunda.clients.main.primary=true, "
                + "camunda.clients.query.max-http-connections=50, "
                + "camunda.clients.query.primary=false");
  }

  @Test
  void shouldNotLetTheNameOfAClientBreakTheLine() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.clients[first\nsecond].primary", "true")
            .withProperty("camunda.clients.Third_Name.primary", "true");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain("\n").doesNotContain("first").doesNotContain("Third");
  }

  @Test
  void shouldDescribeThePlainSettingsNextToTheCredentialsOfTheSameSection() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.auth.method", "oidc")
            .withProperty("camunda.client.auth.client-secret", SECRET)
            .withProperty("camunda.client.auth.token-url", "https://idp/token/" + SECRET);

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).isEqualTo("camunda.client.auth.method=oidc");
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
    final var listener = new EffectiveConfigListener();

    // when / then
    assertThatCode(() -> listener.onApplicationEvent(unreadableEvent("cannot read")))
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
  void shouldMaskAValueThatCannotBeResolved() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "https://user:" + SECRET + "@${MISSING}")
            .withProperty("load-tester.starter.threads", "3");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .isEqualTo("camunda.client.rest-address=****, load-tester.starter.threads=3");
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

    // when
    listener.onApplicationEvent(unreadableEvent("cannot read " + SECRET));

    // then
    assertThat(failures)
        .singleElement()
        .isEqualTo(IllegalStateException.class.getName())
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

  @Test
  @Timeout(30)
  void shouldDescribeASettingThatIsGivenByItsLegacyName() {
    // given
    final var logged = new ArrayList<String>();
    final var listener =
        new EffectiveConfigListener() {
          @Override
          void log(final String description) {
            logged.add(description);
          }
        };

    // when
    try (final var ignored =
        new SpringApplicationBuilder(WaitingForTheCluster.class)
            .web(WebApplicationType.NONE)
            .listeners(listener)
            .run("--zeebe.client.job.poll-interval=7s")) {

      // then
      assertThat(logged)
          .singleElement()
          .satisfies(
              line ->
                  assertThat(entriesOf(line))
                      .contains("camunda.client.worker.defaults.poll-interval=7s"));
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
    assertThat(entriesOf(description)).contains("load-tester.starter.max-in-flight-requests=3000");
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
    assertThat(entriesOf(EffectiveConfigListener.describe(open)))
        .contains("load-tester.starter.max-in-flight-requests=1000");
    assertThat(entriesOf(EffectiveConfigListener.describe(closed)))
        .contains("load-tester.starter.max-in-flight-requests=100");
  }

  @Test
  void shouldDescribeTheMaxInFlightRequestsOfTheRatePerSecondOfTheRateDuration() {
    // given
    final var closed =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "100")
            .withProperty("load-tester.starter.rate-duration", "10s")
            .withProperty("load-tester.starter.workload-model", "closed");
    final var open =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "100")
            .withProperty("load-tester.starter.rate-duration", "10s")
            .withProperty("load-tester.starter.workload-model", "open");
    closed.setActiveProfiles("starter");
    open.setActiveProfiles("starter");

    // when / then
    assertThat(entriesOf(EffectiveConfigListener.describe(closed)))
        .contains(
            "load-tester.starter.max-in-flight-requests=10",
            "load-tester.starter.rate-duration=10s");
    assertThat(entriesOf(EffectiveConfigListener.describe(open)))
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
    assertThat(entriesOf(description)).contains("load-tester.starter.threads=3");
    assertThat(description).doesNotContain("max-in-flight-requests");
  }

  private static List<String> entriesOf(final String description) {
    return List.of(description.split(", "));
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

  private static MockEnvironment environmentWithVariables(final Map<String, Object> variables) {
    return new MockEnvironment() {
      @Override
      public Map<String, Object> getSystemEnvironment() {
        return variables;
      }
    };
  }

  private static ApplicationPreparedEvent unreadableEvent(final String message) {
    return new ApplicationPreparedEvent(
        new SpringApplication(), new String[0], new GenericApplicationContext()) {
      @Override
      public ConfigurableApplicationContext getApplicationContext() {
        throw new IllegalStateException(message);
      }
    };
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
