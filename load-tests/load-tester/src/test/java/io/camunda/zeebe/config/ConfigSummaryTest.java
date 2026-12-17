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

import io.camunda.client.spring.properties.CamundaClientProperties;
import io.camunda.client.spring.properties.MultiCamundaClientProperties;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class ConfigSummaryTest {

  private static final String SECRET = "s3cr3t-sentinel";

  @Test
  void shouldRenderTitleAndEntriesInOrder() {
    // given
    final var summary = ConfigSummary.of("Test config");

    // when
    summary.add("first", 1).add("second", "two").add("third", Duration.ofMillis(250));

    // then
    assertThat(summary).hasToString("Test config: first=1, second=two, third=PT0.25S");
  }

  @Test
  void shouldRenderNullValuesWithoutThrowing() {
    // given
    final var summary = ConfigSummary.of("Test config");

    // when
    summary.add("value", null).uri("address", null);

    // then
    assertThat(summary).hasToString("Test config: value=null, address=null");
  }

  @Test
  void shouldRenderEveryClientSettingForEveryNamedClient() {
    // given
    final var main = new CamundaClientProperties();
    main.setPreferRestOverGrpc(true);
    main.setGrpcAddress(URI.create("http://zeebe-gateway:26500"));
    main.setRestAddress(URI.create("http://zeebe-gateway:8080"));
    main.setMaxHttpConnections(100);
    main.setExecutionThreads(0);
    main.getWorker().getDefaults().setMaxJobsActive(30);
    main.getWorker().getDefaults().setPollInterval(Duration.ofMillis(100));
    main.getWorker().getDefaults().setStreamEnabled(true);
    final var query = new CamundaClientProperties();
    query.setPreferRestOverGrpc(false);
    query.setRestAddress(URI.create("https://query.example.com:8443/api"));
    query.setMaxHttpConnections(7);
    final var clients = clients(Map.of("main", main, "query", query));

    // when
    final var line = ConfigSummary.of("Test config").clients(clients).toString();

    // then
    assertThat(line)
        .contains(
            "main{preferRestOverGrpc=true, grpcAddress=http://zeebe-gateway:26500, "
                + "restAddress=http://zeebe-gateway:8080, maxHttpConnections=100, "
                + "executionThreads=0, maxJobsActive=30, pollInterval=PT0.1S, "
                + "streamEnabled=true}")
        .contains("query{preferRestOverGrpc=false, ")
        .contains("restAddress=https://query.example.com:8443/api, maxHttpConnections=7");
  }

  @Test
  void shouldRenderEmptyClients() {
    // given
    final var clients = clients(Map.of());

    // when
    final var line = ConfigSummary.of("Test config").clients(clients).toString();

    // then
    assertThat(line).isEqualTo("Test config: clients=[]");
  }

  @Test
  void shouldRenderClientWithoutAddressesAndWorkerDefaults() {
    // given
    final var client = new CamundaClientProperties();
    client.setGrpcAddress(null);
    client.setRestAddress(null);
    client.getWorker().setDefaults(null);

    // when
    final var line = ConfigSummary.of("Test config").clients(clients(Map.of("main", client)));

    // then
    assertThat(line.toString())
        .contains(
            "grpcAddress=null", "restAddress=null", "maxJobsActive=null", "streamEnabled=null");
  }

  @Test
  void shouldDropUserInfoQueryAndFragmentFromAddresses() {
    // given
    final var address =
        URI.create("https://user:" + SECRET + "@host:8443/path?token=" + SECRET + "#" + SECRET);

    // when
    final var line = ConfigSummary.of("Test config").uri("address", address).toString();

    // then
    assertThat(line).isEqualTo("Test config: address=https://host:8443/path");
  }

  @Test
  void shouldReplaceAddressWithoutHostByPlaceholder() {
    // given — without "//" the address parses as an opaque URI (scheme "user"), so its credentials
    // cannot be separated from the rest and nothing of it is printed
    final var address = URI.create("user:" + SECRET + "@host:8080");

    // when
    final var line = ConfigSummary.of("Test config").uri("address", address).toString();

    // then
    assertThat(line).isEqualTo("Test config: address=<address without host>");
  }

  @Test
  void shouldNotRenderAnySecretOfTheClient() throws Exception {
    // given — every text, address and path property of the secret-bearing parts of the client holds
    // the sentinel, so a property added to them later is covered without changing this test
    final var client = new CamundaClientProperties();
    fillWithSentinel(client.getAuth());
    fillWithSentinel(client.getAuth().getClientAssertion());
    fillWithSentinel(client.getMtls());
    fillWithSentinel(client.getCloud());
    client.setGrpcAddress(URI.create("http://user:" + SECRET + "@gateway:26500?key=" + SECRET));
    client.setRestAddress(URI.create("http://user:" + SECRET + "@gateway:8080?key=" + SECRET));
    assertThat(client.getAuth().getClientSecret())
        .describedAs("the helper must have filled the secret fields, or this test is vacuous")
        .isEqualTo(SECRET);

    // when
    final var line = ConfigSummary.of("Test config").clients(clients(Map.of("main", client)));

    // then
    assertThat(line.toString()).doesNotContain(SECRET).contains("restAddress=http://gateway:8080");
  }

  @Test
  void shouldLogTheLineOnceWhenItCanBeBuilt() {
    // given
    final var calls = new AtomicInteger();

    // when
    ConfigSummary.logSafely(
        () -> {
          calls.incrementAndGet();
          return "Test config: a=1";
        });

    // then
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldNotPropagateAFailureToBuildTheLine() {
    // given
    final var failing =
        (java.util.function.Supplier<String>)
            () -> {
              throw new IllegalStateException("cannot describe");
            };

    // when / then
    assertThatCode(() -> ConfigSummary.logSafely(failing)).doesNotThrowAnyException();
  }

  private static MultiCamundaClientProperties clients(
      final Map<String, CamundaClientProperties> clients) {
    return new MultiCamundaClientProperties(new LinkedHashMap<>(clients), null);
  }

  private static void fillWithSentinel(final Object bean) throws Exception {
    for (final Method method : bean.getClass().getMethods()) {
      if (!method.getName().startsWith("set") || method.getParameterCount() != 1) {
        continue;
      }
      final var type = method.getParameterTypes()[0];
      if (type == String.class) {
        method.invoke(bean, SECRET);
      } else if (type == URI.class) {
        method.invoke(bean, URI.create("https://" + SECRET + ".example.com/" + SECRET));
      } else if (type == Path.class) {
        method.invoke(bean, Path.of(SECRET));
      }
    }
  }
}
