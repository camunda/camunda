/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.camunda.application.commons.secrets.ConfigurationSecretRefresher.TenantRefresh;
import io.camunda.application.commons.secrets.ConfigurationSecretResolver.TenantReferences;
import io.camunda.application.commons.secrets.TenantSecretRefresh.Source;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStore;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.camunda.secretstore.refresh.RefreshableClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

class ConfigurationSecretRefresherTest {

  private static final Duration RETRY_DELAY = Duration.ofMillis(10);
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  @Test
  void shouldRunAgainAfterARunThrowsAnError() {
    // given
    final var runs = new AtomicInteger();
    final Function<Instant, Duration> run =
        started -> {
          if (runs.incrementAndGet() == 1) {
            throw new LinkageError("missing driver");
          }
          return Duration.ofHours(1);
        };

    // when
    try (var refresher =
        new ConfigurationSecretRefresher(
            Map.of("tenanta", new TenantRefresh(Duration.ZERO, run)),
            RETRY_DELAY,
            InstantSource.system())) {

      // then
      await().atMost(TIMEOUT).untilAsserted(() -> assertThat(runs).hasValue(2));
    }
  }

  @Test
  void shouldTimeTheNextRunFromTheStartOfTheLastOne() {
    // given
    final var now = new AtomicReference<>(Instant.EPOCH);
    final var runs = new AtomicInteger();
    final Function<Instant, Duration> run =
        started -> {
          if (runs.incrementAndGet() == 1) {
            now.updateAndGet(instant -> instant.plus(Duration.ofHours(1)));
          }
          return Duration.ofHours(1);
        };

    // when
    try (var refresher =
        new ConfigurationSecretRefresher(
            Map.of("tenanta", new TenantRefresh(Duration.ZERO, run)), RETRY_DELAY, now::get)) {

      // then
      await().atMost(TIMEOUT).untilAsserted(() -> assertThat(runs).hasValue(2));
    }
  }

  @Test
  void shouldInterruptARunningRefreshWhenClosed() throws Exception {
    // given
    final var started = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var interrupted = new CompletableFuture<Void>();
    final Function<Instant, Duration> run =
        startedAt -> {
          started.countDown();
          try {
            release.await();
          } catch (final InterruptedException e) {
            interrupted.complete(null);
          }
          return Duration.ofHours(1);
        };
    final var refresher =
        new ConfigurationSecretRefresher(
            Map.of("tenanta", new TenantRefresh(Duration.ZERO, run)),
            RETRY_DELAY,
            InstantSource.system());

    try {
      assertThat(started.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();

      // when
      refresher.close();

      // then
      interrupted.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    } finally {
      refresher.close();
      release.countDown();
    }
  }

  @Test
  void shouldReadTheReferencesOfTheRootConfigurationFromTheStoreOfTheDefaultTenant() {
    // given
    final var defaultStore = new FakeStore(Map.of("license", "new-license"));
    final var tenantStore = new FakeStore(Map.of("license", "tenant-license"));
    final var references = new ConfigurationReferences();
    references.put(
        "tenanta",
        new TenantReferences(
            Map.of(), Map.of("license.key", new ConfigurationSecretReference("license"))));
    final var camunda = new Camunda();
    camunda.getLicense().setKey("old-license");
    final var clients = new RefreshableClients();
    final var client = new RecordingClient(Set.of("license.key"));
    clients.register("tenanta", client);

    try (var stores =
        new ConfigurationSecretStores(
            (tenantId, secrets) -> "default".equals(tenantId) ? defaultStore : tenantStore)) {
      stores.put("default", camunda.getSecrets());
      stores.put("tenanta", camunda.getSecrets());
      final var refresh =
          ConfigurationSecretRefresher.tenantRefresh(
              "tenanta",
              camunda,
              Duration.ofMinutes(5),
              stores,
              references,
              clients,
              new ConfigurationSecretRefreshReport(
                  new SimpleMeterRegistry(), InstantSource.system()));

      // when
      refresh.run(Instant.EPOCH);

      // then
      assertThat(client.refreshes).containsExactly(Map.of("license.key", "new-license"));
    }
  }

  @Test
  void shouldTryAValueThatAClientRejectedAgainAtTheNextRun() {
    // given
    final var camunda = new Camunda();
    camunda.getLicense().setKey("old-license");
    final var clients = new RefreshableClients();
    final var client = new RecordingClient(Set.of("license.key"));
    client.rejections = 1;
    clients.register("tenanta", client);
    final var interval = Duration.ofMillis(100);
    final var refresh =
        new TenantSecretRefresh(
            "tenanta",
            interval,
            List.of(
                new Source(
                    "its configuration secrets store",
                    () -> Optional.of(new FakeStore(Map.of("license", "new-license"))),
                    Map.of("license.key", new ConfigurationSecretReference("license")))),
            camunda,
            () -> clients.forPhysicalTenant("tenanta"),
            new ConfigurationSecretRefreshReport(
                new SimpleMeterRegistry(), InstantSource.system()));
    final List<Integer> attemptsByRun = new CopyOnWriteArrayList<>();
    final Function<Instant, Duration> run =
        started -> {
          final var next = refresh.run(started);
          attemptsByRun.add(client.refreshes.size());
          return next;
        };

    // when
    try (var refresher =
        new ConfigurationSecretRefresher(
            Map.of("tenanta", new TenantRefresh(Duration.ZERO, run)),
            RETRY_DELAY,
            ConfigurationSecretRefresher.MONOTONIC)) {

      // then
      await().atMost(TIMEOUT).untilAsserted(() -> assertThat(attemptsByRun).hasSizeGreaterThan(1));
      // a copy, as the refresher keeps running: a view of the live list fails once it changes
      assertThat(List.copyOf(attemptsByRun).subList(0, 2)).containsExactly(1, 2);
    }
  }

  @Test
  void shouldReportAnInvalidRootRefreshIntervalUnderTheDefaultTenant() {
    // given
    final var env = new MockEnvironment();
    env.setProperty("camunda.secrets.refresh-interval", "10s");
    env.setProperty(
        "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
        "tenanta-admin");
    env.setProperty(
        "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
        "tenanta");
    final var camunda = new Camunda();
    Binder.get(env).bind(Camunda.PREFIX, Bindable.ofInstance(camunda));
    final var resolver = PhysicalTenantResolver.of(env, camunda);

    try (var stores = new ConfigurationSecretStores((tenantId, secrets) -> null)) {
      // when / then
      assertThatThrownBy(
              () ->
                  new ConfigurationSecretRefresher(
                      resolver,
                      stores,
                      new ConfigurationReferences(),
                      new RefreshableClients(),
                      new ConfigurationSecretRefreshReport(
                          new SimpleMeterRegistry(), InstantSource.system())))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageStartingWith("Physical tenant 'default' has an invalid secrets configuration");
    }
  }

  private static final class FakeStore implements SecretStore {

    private final Map<String, String> values;

    private FakeStore(final Map<String, String> values) {
      this.values = values;
    }

    @Override
    public Map<String, SecretResolutionResult> resolve(final Set<String> names) {
      final Map<String, SecretResolutionResult> results = new HashMap<>();
      names.forEach(name -> results.put(name, new Resolved(values.get(name))));
      return results;
    }

    @Override
    public List<String> list() {
      return List.copyOf(values.keySet());
    }
  }

  private static final class RecordingClient implements RefreshableClient {

    private final Set<String> properties;
    private final List<Map<String, String>> refreshes = new CopyOnWriteArrayList<>();
    private volatile int rejections;

    private RecordingClient(final Set<String> properties) {
      this.properties = properties;
    }

    @Override
    public String name() {
      return "recording";
    }

    @Override
    public Set<String> properties() {
      return properties;
    }

    @Override
    public void refresh(final Map<String, String> values) {
      refreshes.add(values);
      if (rejections > 0) {
        rejections--;
        throw new ClientRefreshException("rejected", null);
      }
    }
  }
}
