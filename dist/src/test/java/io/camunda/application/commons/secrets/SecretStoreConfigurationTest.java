/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.Secrets;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.secretstore.CaffeineSecretCache;
import io.camunda.secretstore.ConcurrentSecretStore;
import io.camunda.secretstore.LocallyCachedSecretStore;
import io.camunda.secretstore.SecretCacheMetricsDoc;
import io.camunda.secretstore.SecretCacheMetricsDoc.SecretCacheKeyNames;
import io.camunda.secretstore.SecretCacheMetricsDoc.SecretCacheResult;
import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStore;
import io.camunda.secretstore.SecretStoreMetricsDoc;
import io.camunda.secretstore.SecretStoreMetricsDoc.SecretStoreKeyNames;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.secretstore.aws.AwsSecretsManagerSecretStore;
import io.camunda.secretstore.azure.AzureKeyVaultSecretStore;
import io.camunda.secretstore.azure.AzureKeyVaultStoreConfig;
import io.camunda.secretstore.env.EnvVarSecretStore;
import io.camunda.secretstore.file.FileBasedSecretStore;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultSecretStore;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import io.camunda.zeebe.scheduler.clock.ControlledActorClock;
import io.camunda.zeebe.shared.management.ActorClockEndpoint;
import io.camunda.zeebe.shared.management.ActorClockService;
import io.camunda.zeebe.shared.management.ControlledActorClockService;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;

class SecretStoreConfigurationTest {

  private static final SecretStoreConfiguration CONFIG = new SecretStoreConfiguration();
  private static final ActorClockService CLOCK_SERVICE = System::currentTimeMillis;

  // a real Azure store checks its vault while it is built, over the network, for up to its call
  // timeout; the check itself is covered by the store module's tests
  private MockedStatic<AzureKeyVaultSecretStore> azureStores;

  @BeforeEach
  void stubAzureStores() {
    azureStores = mockStatic(AzureKeyVaultSecretStore.class);
    azureStores
        .when(() -> AzureKeyVaultSecretStore.fromConfig(any(), any(), any(), any()))
        .thenAnswer(invocation -> azureStore());
  }

  @AfterEach
  void closeAzureStores() {
    azureStores.close();
  }

  private static AzureKeyVaultSecretStore azureStore() {
    final var store = mock(AzureKeyVaultSecretStore.class);
    when(store.is(any())).thenCallRealMethod();
    return store;
  }

  @Test
  void shouldFallbackToNoopStoreForDefaultTenantWhenNoStoresConfigured() {
    // given
    final var resolver = resolverFor(Map.of());

    // when
    final var registries = registries(resolver).byPhysicalTenant();

    // then
    assertThat(registries).containsKey(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    final var registry = registries.get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    assertThat(registry.getStores()).containsKey("default");
    assertThatIsNoopStore(registry.getStores().get("default"));
  }

  @Test
  void shouldBuildFileBasedStoreWhenFileStoreConfigured(@TempDir final Path secretsDir)
      throws IOException {
    // given a directory holding one secret, so the store built for it can be told apart by what it
    // reads rather than by its type: the registry hands out a store that caches, not the store the
    // configuration constructed
    Files.writeString(secretsDir.resolve("token"), "token-value");
    final var resolver =
        resolverFor(Map.of("camunda.secrets.stores.file.default.path", secretsDir.toString()));

    // when
    final var registries = registries(resolver).byPhysicalTenant();

    // then the configured directory is what the store reads
    final var registry = registries.get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    assertThat(registry.getStores()).containsKey(SecretStoreRegistry.DEFAULT_STORE_ID);
    final var store = registry.getStores().get(SecretStoreRegistry.DEFAULT_STORE_ID);
    assertThat(store.list()).containsExactly("token");
    assertThat(store.resolve(Set.of("token"))).containsEntry("token", new Resolved("token-value"));
  }

  @Test
  void shouldThrowWhenFileStoreHasBlankPath() {
    // given a store under the only supported id, so the store id rule passes and the path is what
    // the configuration is rejected for
    final var resolver = resolverFor(Map.of("camunda.secrets.stores.file.default.path", ""));

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("no camunda.secrets.stores.file.default.path configured")
        .withMessageContaining(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
  }

  @Test
  void shouldThrowWhenEnvStoreHasBlankPrefix() {
    // given an env store under the only supported id whose prefix is blank, which would match every
    // variable in the environment
    final var resolver = resolverFor(Map.of("camunda.secrets.stores.env.default.prefix", " "));

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("prefix is missing")
        .withMessageContaining("camunda.secrets.stores.env.default.prefix")
        .withMessageContaining(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
  }

  @Test
  void shouldThrowWhenMoreThanOneStoreConfigured() {
    // given two file stores for the default tenant
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.file.store-a.path", "/etc/camunda/secrets-a",
                "camunda.secrets.stores.file.store-b.path", "/etc/camunda/secrets-b"));

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
        .withMessageContaining("only one is supported");
  }

  @Test
  void shouldNormalizeStoreIdToLowercase() {
    // given
    final var resolver =
        resolverFor(Map.of("camunda.secrets.stores.file.Default.path", "/etc/camunda/secrets"));

    // when
    final var registries = registries(resolver).byPhysicalTenant();

    // then
    final var registry = registries.get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    assertThat(registry.getStores()).containsOnlyKeys(SecretStoreRegistry.DEFAULT_STORE_ID);
  }

  @Test
  void shouldThrowWhenConfiguredStoreIsNotNamedDefault() {
    // given a single store under an id no secret reference can address
    final var resolver =
        resolverFor(Map.of("camunda.secrets.stores.file.main.path", "/etc/camunda/secrets"));

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
        .withMessageContaining("main")
        .withMessageContaining("the only supported store id is 'default'")
        // the full property the operator has to change, type segment included, so it can be
        // matched against their configuration as it is written there
        .withMessageContaining("camunda.secrets.stores.file.main")
        .withMessageContaining("camunda.secrets.stores.file.default");
  }

  @Test
  void shouldNameTheMisnamedStoreIdAsTheOperatorWroteIt() {
    // given a store id that is not lowercase, and so does not match the id it is registered under
    final var resolver =
        resolverFor(Map.of("camunda.secrets.stores.file.MyStore.path", "/etc/camunda/secrets"));

    // when / then — the normalized id appears in no configuration file, so naming it would send
    // the operator looking for a property they never wrote
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("camunda.secrets.stores.file.MyStore")
        .withMessageNotContaining("mystore");
  }

  @Test
  void shouldNameTheTenantScopedPropertyWhenAPhysicalTenantsStoreIsNotNamedDefault() {
    // given a store misnamed under a physical tenant, whose property carries the tenant prefix
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.physical-tenants.tenanta.secrets.stores.file.main.path",
                "/etc/tenanta/secrets",
                "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                "tenanta-admin",
                "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                "tenanta"));

    // when / then — pointing at camunda.secrets.stores would send the operator to configure a
    // different tenant, leaving this one's store misnamed
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("camunda.physical-tenants.tenanta.secrets.stores.file.default")
        .withMessageNotContaining("rename camunda.secrets.stores");
  }

  @Test
  void shouldRejectStoreUnderAnotherIdBeforeBuildingIt() {
    // given an aws store under an id no secret reference can address. Its construction eagerly
    // builds a client and probes credentials, so building it first would surface an unrelated aws
    // error for a configuration that is rejected either way.
    try (var construction = mockConstruction(AwsSecretsManagerSecretStore.class)) {
      final var resolver =
          resolverFor(Map.of("camunda.secrets.stores.aws.aws-main.region", "eu-west-1"));

      // when / then
      assertThatIllegalStateException()
          .isThrownBy(() -> registries(resolver))
          .withMessageContaining("the only supported store id is 'default'");

      // then — nothing was built, so nothing had to be rolled back
      assertThat(construction.constructed()).isEmpty();
    }
  }

  @Test
  void shouldNotAddNoopStoreWhenStoresAreConfigured(@TempDir final Path secretsDir)
      throws IOException {
    // given — the configured store and the noop fallback share the id 'default', so the only way to
    // tell them apart is by what the registered store reads
    Files.writeString(secretsDir.resolve("token"), "token-value");
    final var resolver =
        resolverFor(Map.of("camunda.secrets.stores.file.default.path", secretsDir.toString()));

    // when
    final var registries = registries(resolver).byPhysicalTenant();

    // then the configured store stands, rather than being replaced by the noop fallback
    final var registry = registries.get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    assertThat(registry.getStores()).containsOnlyKeys(SecretStoreRegistry.DEFAULT_STORE_ID);
    assertThat(registry.getStores().get(SecretStoreRegistry.DEFAULT_STORE_ID).list())
        .containsExactly("token");
  }

  @Test
  void shouldFallbackToNoopStoreForNonDefaultTenantWhenNoStoresConfigured() {
    // given
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.physical-tenants.mytenant.security.initialization.default-roles.admin.users[0]",
                "mytenant-admin",
                "camunda.physical-tenants.mytenant.data.secondary-storage.elasticsearch.index-prefix",
                "mytenant"));

    // when
    final var registries = registries(resolver).byPhysicalTenant();

    // then
    assertThat(registries).containsKey("mytenant");
    final var registry = registries.get("mytenant");
    assertThat(registry.getStores()).containsKey("default");
    assertThatIsNoopStore(registry.getStores().get("default"));
  }

  @Test
  void shouldProduceOneRegistryPerPhysicalTenant(@TempDir final Path secretsRoot)
      throws IOException {
    // given two tenants each with their own store — both under the id 'default', the only supported
    // one, so the stores are told apart by the directory each reads
    final var tenantASecrets = Files.createDirectory(secretsRoot.resolve("tenanta"));
    Files.writeString(tenantASecrets.resolve("tenanta-token"), "a");
    final var tenantBSecrets = Files.createDirectory(secretsRoot.resolve("tenantb"));
    Files.writeString(tenantBSecrets.resolve("tenantb-token"), "b");
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.physical-tenants.tenanta.secrets.stores.file.default.path",
                tenantASecrets.toString(),
                "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                "tenanta-admin",
                "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                "tenanta",
                "camunda.physical-tenants.tenantb.secrets.stores.file.default.path",
                tenantBSecrets.toString(),
                "camunda.physical-tenants.tenantb.security.initialization.default-roles.admin.users[0]",
                "tenantb-admin",
                "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
                "tenantb"));

    // when
    final var registries = registries(resolver).byPhysicalTenant();

    // then each tenant has its own registry with its own store
    assertThat(registries).containsKeys("tenanta", "tenantb");
    assertThat(
            registries.get("tenanta").getStores().get(SecretStoreRegistry.DEFAULT_STORE_ID).list())
        .containsExactly("tenanta-token");
    assertThat(
            registries.get("tenantb").getStores().get(SecretStoreRegistry.DEFAULT_STORE_ID).list())
        .containsExactly("tenantb-token");
  }

  @Test
  void shouldKeepTheCacheMetersOfTwoPhysicalTenantsApart(@TempDir final Path secretsRoot)
      throws IOException {
    // given two tenants whose stores both carry the id 'default', the only supported one
    final var tenantASecrets = Files.createDirectory(secretsRoot.resolve("tenanta"));
    Files.writeString(tenantASecrets.resolve("token"), "a");
    final var tenantBSecrets = Files.createDirectory(secretsRoot.resolve("tenantb"));
    Files.writeString(tenantBSecrets.resolve("token"), "b");
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.physical-tenants.tenanta.secrets.stores.file.default.path",
                tenantASecrets.toString(),
                "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                "tenanta-admin",
                "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                "tenanta",
                "camunda.physical-tenants.tenantb.secrets.stores.file.default.path",
                tenantBSecrets.toString(),
                "camunda.physical-tenants.tenantb.security.initialization.default-roles.admin.users[0]",
                "tenantb-admin",
                "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
                "tenantb"));
    // the meter has to survive the same nesting it does in production — a per-tenant wrapped
    // registry inside the composite Spring injects, which forwards to the backend — because
    // MicrometerUtil.wrap does not forward tags more than two levels down. Asserting against a bare
    // leaf registry would leave that hop, and so the collision this test is about, untested
    final var backend = new SimpleMeterRegistry();
    final var clusterRegistry = new CompositeMeterRegistry();
    clusterRegistry.add(backend);
    final var registries =
        CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, clusterRegistry).byPhysicalTenant();

    // when only one tenant resolves the name both stores hold
    registries
        .get("tenanta")
        .getStores()
        .get(SecretStoreRegistry.DEFAULT_STORE_ID)
        .resolve(Set.of("token"));

    // then the physical tenant tag tells the two caches apart, all the way down to the registry
    // that would export them — the store id alone cannot, so the two would share one series
    assertThat(cacheMisses(backend, "tenanta")).isOne();
    assertThat(cacheMisses(backend, "tenantb")).isZero();
  }

  @Test
  void shouldPublishNothingForATenantLeftOnTheNoopStore() {
    // given a tenant with no store configured at all, so it falls back to the noop store
    final var resolver = resolverFor(Map.of());
    final var meterRegistry = new SimpleMeterRegistry();
    final var registries =
        CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, meterRegistry).byPhysicalTenant();

    // when it is resolved through
    registries
        .get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
        .getStores()
        .get(SecretStoreRegistry.DEFAULT_STORE_ID)
        .resolve(Set.of("token"));

    // then no cache meter exists for it: the noop store caches nothing, so its hit rate would read
    // 0% forever against no TTL or maximum an operator could change
    assertThat(
            meterRegistry.getMeters().stream()
                .map(meter -> meter.getId().getName())
                .filter(name -> name.startsWith("camunda.secret.cache.")))
        .isEmpty();
  }

  @Test
  void shouldKeepTheCacheMetersOfATenantWhoseStoresAreReplaced(@TempDir final Path secretsRoot)
      throws IOException {
    // given a tenant that has resolved a secret through its cache
    final var tenantASecrets = Files.createDirectory(secretsRoot.resolve("tenanta"));
    Files.writeString(tenantASecrets.resolve("token"), "a");
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.physical-tenants.tenanta.secrets.stores.file.default.path",
                tenantASecrets.toString(),
                "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                "tenanta-admin",
                "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                "tenanta"));
    final var backend = new SimpleMeterRegistry();
    final var clusterRegistry = new CompositeMeterRegistry();
    clusterRegistry.add(backend);
    final var registries = CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, clusterRegistry);
    registries
        .forPhysicalTenant("tenanta")
        .getStores()
        .get(SecretStoreRegistry.DEFAULT_STORE_ID)
        .resolve(Set.of("token"));

    // when its stores are replaced, twice
    registries.put("tenanta", resolver.forPhysicalTenant("tenanta").getSecrets());
    registries.put("tenanta", resolver.forPhysicalTenant("tenanta").getSecrets());
    registries
        .forPhysicalTenant("tenanta")
        .getStores()
        .get(SecretStoreRegistry.DEFAULT_STORE_ID)
        .resolve(Set.of("token"));

    // then the cache meters belong to the new cache
    assertThat(cacheMisses(backend, "tenanta")).isOne();
  }

  @Test
  void shouldBuildHashiCorpVaultStoreForTheCluster() {
    // given a Vault store configured at the root
    final var resolver = resolverFor(hashicorpVaultStore("camunda.secrets"));

    // when
    final var registries = registries(resolver);

    // then the default tenant reads from it. Its token file is missing, so the startup check ends
    // at the failed
    // sign-in and never calls Vault
    assertThat(
            defaultStoreOf(registries, PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
                .is(HashiCorpVaultSecretStore.class))
        .isTrue();
    registries.close();
  }

  @Test
  void shouldNameAHashiCorpVaultStoreByTheRegisteredIdWhateverItsCase() {
    // given a store whose ID the operator wrote in capitals, which the registry looks up in lower
    // case
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.hashicorp-vault.DEFAULT.address",
                "https://vault.example.com:8200",
                "camunda.secrets.stores.hashicorp-vault.DEFAULT.auth-method",
                "token",
                "camunda.secrets.stores.hashicorp-vault.DEFAULT.token-file",
                "/etc/camunda/vault/token"));

    try (var vaultStores = mockStatic(HashiCorpVaultSecretStore.class)) {
      vaultStores
          .when(() -> HashiCorpVaultSecretStore.fromConfig(any(), any(), any(), any()))
          .thenAnswer(invocation -> vaultStore());

      // when
      registries(resolver).close();

      // then the store tags its meters and logs with the registered ID, joining the cache series
      vaultStores.verify(
          () ->
              HashiCorpVaultSecretStore.fromConfig(
                  any(), eq(SecretStoreRegistry.DEFAULT_STORE_ID), any(), any()));
    }
  }

  @Test
  void shouldBuildEachTenantsHashiCorpVaultStoreFromItsOwnSettings() {
    // given every setting at the root, and pt1 overriding namespace, sign-in and timeout
    final var properties = new HashMap<String, Object>();
    final var store = "camunda.secrets.stores.hashicorp-vault.default.";
    properties.put(store + "address", "https://vault.example.com:8200");
    properties.put(store + "namespace", "root");
    properties.put(store + "kv-version", "1");
    properties.put(store + "mount", "kv/camunda");
    properties.put(store + "path-prefix", "jobs/");
    properties.put(store + "container-path", "all-secrets");
    properties.put(store + "field", "secret");
    properties.put(store + "auth-method", "approle");
    properties.put(store + "auth-mount", "approle-eu");
    properties.put(store + "role", "root-role-id");
    properties.put(store + "secret-id-env", "ROOT_SECRET_ID");
    properties.put(store + "call-timeout", "4s");
    properties.putAll(physicalTenant("pt1"));
    final var pt1 = "camunda.physical-tenants.pt1.secrets.stores.hashicorp-vault.default.";
    properties.put(pt1 + "namespace", "pt1");
    properties.put(pt1 + "role", "pt1-role-id");
    properties.put(pt1 + "call-timeout", "2s");
    final var resolver = resolverFor(properties);
    final var built = ArgumentCaptor.forClass(HashiCorpVaultStoreConfig.class);

    try (var vaultStores = mockStatic(HashiCorpVaultSecretStore.class, CALLS_REAL_METHODS)) {
      // when
      registries(resolver).close();
      vaultStores.verify(
          () -> HashiCorpVaultSecretStore.fromConfig(any(), any(), built.capture(), any()),
          times(2));
    }

    // then the default tenant's store gets every setting, with the store module's defaults for
    // the rest, unchanged by pt1's overrides
    assertThat(built.getAllValues())
        .contains(
            new HashiCorpVaultStoreConfig(
                "https://vault.example.com:8200",
                false,
                "root",
                1,
                "kv/camunda",
                "jobs/",
                "all-secrets",
                "secret",
                AuthMethod.APPROLE,
                "approle-eu",
                "root-role-id",
                null,
                "ROOT_SECRET_ID",
                HashiCorpVaultStoreConfig.DEFAULT_JWT_PATH,
                null,
                null,
                null,
                Duration.ofSeconds(4)));
    // and pt1's store keeps its own namespace, role and timeout on top of the inherited rest
    assertThat(built.getAllValues())
        .extracting(
            HashiCorpVaultStoreConfig::namespace,
            HashiCorpVaultStoreConfig::role,
            HashiCorpVaultStoreConfig::callTimeout,
            HashiCorpVaultStoreConfig::mount)
        .containsExactlyInAnyOrder(
            tuple("root", "root-role-id", Duration.ofSeconds(4), "kv/camunda"),
            tuple("pt1", "pt1-role-id", Duration.ofSeconds(2), "kv/camunda"));
  }

  @Test
  void shouldDefaultTheAuthMountToTheSignInMethodsConventionalPath() {
    // given a Kubernetes store that sets neither auth-mount nor jwt-path
    final var properties = new HashMap<String, Object>();
    final var store = "camunda.secrets.stores.hashicorp-vault.default.";
    properties.put(store + "address", "https://vault.example.com:8200");
    properties.put(store + "auth-method", "kubernetes");
    properties.put(store + "role", "camunda");
    final var built = ArgumentCaptor.forClass(HashiCorpVaultStoreConfig.class);

    try (var vaultStores = mockStatic(HashiCorpVaultSecretStore.class, CALLS_REAL_METHODS)) {
      // when
      registries(resolverFor(properties)).close();
      vaultStores.verify(
          () -> HashiCorpVaultSecretStore.fromConfig(any(), any(), built.capture(), any()));
    }

    // then
    assertThat(built.getValue().authMount()).isEqualTo("kubernetes");
    assertThat(built.getValue().jwtPath()).isEqualTo(HashiCorpVaultStoreConfig.DEFAULT_JWT_PATH);
  }

  @Test
  void shouldStartWhenTwoTenantsShareAHashiCorpVaultLocation() {
    // given two tenants inheriting one Vault store, so the same address, namespace and path
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.put("camunda.secrets.stores.hashicorp-vault.default.namespace", "shared");
    properties.putAll(physicalTenant("tenanta"));
    properties.putAll(physicalTenant("tenantb"));
    final var resolver = resolverFor(properties);

    // when
    final var registries = registries(resolver);

    // then both start, each with its own store: sharing a location is a documented risk
    assertThat(defaultStoreOf(registries, "tenanta").is(HashiCorpVaultSecretStore.class)).isTrue();
    assertThat(defaultStoreOf(registries, "tenantb").is(HashiCorpVaultSecretStore.class)).isTrue();
    assertThat(defaultStoreOf(registries, "tenanta"))
        .isNotSameAs(defaultStoreOf(registries, "tenantb"));
    registries.close();
  }

  @Test
  void shouldNameTheRootPropertyWhenAnInheritedRootHashiCorpVaultSettingIsInvalid() {
    // given an invalid root kv-version, inherited by a declared physical tenant
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.put("camunda.secrets.stores.hashicorp-vault.default.kv-version", "3");
    properties.putAll(physicalTenant("tenanta"));
    final var resolver = resolverFor(properties);

    // when / then — the operator is pointed at the root property they wrote
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessageEndingWith(
            "camunda.secrets.stores.hashicorp-vault.default.kv-version must be 1 or 2, but was 3");
  }

  @Test
  void shouldNameTheTenantPropertyWhenATenantsHashiCorpVaultStoreIsInvalid() {
    // given a valid root store and pt1 overriding its mount with an absolute path
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.putAll(tenantWithStore("pt1", "hashicorp-vault", "mount", "/secret"));
    final var resolver = resolverFor(properties);

    // when / then — the operator is pointed at pt1's override, not the root property
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessage(
            "HashiCorp Vault store 'default' for physical tenant 'pt1' is misconfigured:"
                + " camunda.physical-tenants.pt1.secrets.stores.hashicorp-vault.default.mount must"
                + " not start with '/'");
  }

  @Test
  void shouldNameThePropertyWhenAHashiCorpVaultSignInNeedsExactlyOneCredentialSource() {
    // given a token sign-in with both token sources
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.put("camunda.secrets.stores.hashicorp-vault.default.token-env", "VAULT_TOKEN");
    final var resolver = resolverFor(properties);

    // when / then
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessage(
            "HashiCorp Vault store 'default' for physical tenant 'default' is misconfigured:"
                + " camunda.secrets.stores.hashicorp-vault.default.token-file or token-env: exactly"
                + " one must be set for auth-method token");
  }

  @Test
  void shouldNameThePropertyWhenAHashiCorpVaultCaBundleCannotBeRead(@TempDir final Path dir)
      throws Exception {
    // given
    final var caBundle = Files.writeString(dir.resolve("ca.pem"), "not a certificate");
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.put(
        "camunda.secrets.stores.hashicorp-vault.default.ca-bundle-path", caBundle.toString());
    final var resolver = resolverFor(properties);

    // when / then
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessage(
            "HashiCorp Vault store 'default' for physical tenant 'default' is misconfigured:"
                + " camunda.secrets.stores.hashicorp-vault.default.ca-bundle-path cannot be read as"
                + " PEM certificates");
  }

  @Test
  void shouldRefuseHashiCorpVaultStoreOverPlainHttpWithoutAllowInsecure() {
    // given
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.put(
        "camunda.secrets.stores.hashicorp-vault.default.address", "http://vault.example.com");
    final var resolver = resolverFor(properties);

    // when / then
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessageEndingWith(
            "camunda.secrets.stores.hashicorp-vault.default.address must use https; plain http is"
                + " only accepted with allow-insecure");
  }

  @Test
  void shouldWarnOnceWhenAHashiCorpVaultStoreAllowsPlainHttp() {
    // given
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.put(
        "camunda.secrets.stores.hashicorp-vault.default.address", "http://localhost:8200");
    properties.put("camunda.secrets.stores.hashicorp-vault.default.allow-insecure", "true");
    final var resolver = resolverFor(properties);

    try (var logs = LogCapturer.capturing(SecretStoreConfiguration.class, Level.WARN)) {
      // when
      registries(resolver).close();

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              message ->
                  assertThat(message)
                      .contains(
                          "camunda.secrets.stores.hashicorp-vault.default.allow-insecure",
                          "unencrypted",
                          "local development only"));
    }
  }

  @Test
  void shouldNotWarnWhenAllowInsecureIsSetButTheAddressIsHttps() {
    // given
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.put("camunda.secrets.stores.hashicorp-vault.default.allow-insecure", "true");
    final var resolver = resolverFor(properties);

    try (var logs = LogCapturer.capturing(SecretStoreConfiguration.class, Level.WARN)) {
      // when
      registries(resolver).close();

      // then nothing crosses the network unencrypted, so there is nothing to warn about
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldRefuseATenantThatSwitchesSignInMethodButInheritsTheRootsCredentialSource() {
    // given an AppRole root store, and pt1 switching to token sign-in without overriding
    // secret-id-env, which it inherits
    final var properties = new HashMap<String, Object>();
    final var store = "camunda.secrets.stores.hashicorp-vault.default.";
    properties.put(store + "address", "https://vault.example.com:8200");
    properties.put(store + "auth-method", "approle");
    properties.put(store + "role", "root-role-id");
    properties.put(store + "secret-id-env", "ROOT_SECRET_ID");
    properties.putAll(physicalTenant("pt1"));
    final var pt1 = "camunda.physical-tenants.pt1.secrets.stores.hashicorp-vault.default.";
    properties.put(pt1 + "auth-method", "token");
    properties.put(pt1 + "token-env", "PT1_VAULT_TOKEN");
    final var resolver = resolverFor(properties);

    // when / then — the operator learns pt1 still carries the root's AppRole credential source
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessageEndingWith(
            "camunda.physical-tenants.pt1.secrets.stores.hashicorp-vault.default.secret-id-env is"
                + " not used by auth-method token; remove it");
  }

  @Test
  void shouldDefaultEveryHashiCorpVaultSettingAsTheStoreModuleDoes() {
    // given the configuration module's copies of the store module's defaults, which it restates
    // because it cannot depend on that module
    final var configured = new Secrets.HashiCorpVaultStore();

    // when / then the two have not drifted apart
    assertThat(configured.getKvVersion()).isEqualTo(HashiCorpVaultStoreConfig.DEFAULT_KV_VERSION);
    assertThat(configured.getMount()).isEqualTo(HashiCorpVaultStoreConfig.DEFAULT_MOUNT);
    assertThat(configured.getField()).isEqualTo(HashiCorpVaultStoreConfig.DEFAULT_FIELD);
    assertThat(configured.getCallTimeout())
        .isEqualTo(HashiCorpVaultStoreConfig.DEFAULT_CALL_TIMEOUT);
    assertThat(Arrays.stream(Secrets.HashiCorpVaultStore.AuthMethod.values()).map(Enum::name))
        .containsExactlyElementsOf(Arrays.stream(AuthMethod.values()).map(Enum::name).toList());
  }

  @Test
  void shouldLetATenantUseAnotherSignInMethodWhenTheRootSetsNoCredentialSource() {
    // given a Kubernetes root store, which has no credential source to inherit, and pt1 signing
    // in with AppRole instead: a tenant cannot unset an inherited value, so this is the setup that
    // lets tenants use different methods
    final var properties = new HashMap<String, Object>();
    final var store = "camunda.secrets.stores.hashicorp-vault.default.";
    properties.put(store + "address", "https://vault.example.com:8200");
    properties.put(store + "auth-method", "kubernetes");
    properties.put(store + "role", "camunda");
    properties.putAll(physicalTenant("pt1"));
    final var pt1 = "camunda.physical-tenants.pt1.secrets.stores.hashicorp-vault.default.";
    properties.put(pt1 + "auth-method", "approle");
    properties.put(pt1 + "role", "pt1-role-id");
    properties.put(pt1 + "secret-id-env", "PT1_SECRET_ID");
    final var built = ArgumentCaptor.forClass(HashiCorpVaultStoreConfig.class);

    try (var vaultStores = mockStatic(HashiCorpVaultSecretStore.class, CALLS_REAL_METHODS)) {
      // when
      registries(resolverFor(properties)).close();
      vaultStores.verify(
          () -> HashiCorpVaultSecretStore.fromConfig(any(), any(), built.capture(), any()),
          times(2));
    }

    // then
    assertThat(built.getAllValues())
        .extracting(HashiCorpVaultStoreConfig::authMethod, HashiCorpVaultStoreConfig::role)
        .containsExactlyInAnyOrder(
            tuple(AuthMethod.KUBERNETES, "camunda"), tuple(AuthMethod.APPROLE, "pt1-role-id"));
  }

  @Test
  void shouldThrowWhenHashiCorpVaultStoreHasNoAddress() {
    // given
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.hashicorp-vault.default.auth-method",
                "token",
                "camunda.secrets.stores.hashicorp-vault.default.token-env",
                "VAULT_STORE_TOKEN"));

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(
            "has no camunda.secrets.stores.hashicorp-vault.default.address configured");
  }

  @Test
  void shouldThrowWhenHashiCorpVaultStoreHasNoAuthMethod() {
    // given
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.hashicorp-vault.default.address",
                "https://vault.example.com"));

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(
            "has no camunda.secrets.stores.hashicorp-vault.default.auth-method configured; set it"
                + " to kubernetes, approle or token");
  }

  @Test
  void shouldThrowWhenHashiCorpVaultStoreIsNotNamedDefault() {
    // given
    final var properties = new HashMap<String, Object>();
    hashicorpVaultStore("camunda.secrets")
        .forEach((key, value) -> properties.put(key.replace(".default.", ".vault."), value));
    final var resolver = resolverFor(properties);

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(
            "rename camunda.secrets.stores.hashicorp-vault.vault to"
                + " camunda.secrets.stores.hashicorp-vault.default");
  }

  @Test
  void shouldThrowWhenFileAndHashiCorpVaultStoresCombinedExceedOne(@TempDir final Path dir) {
    // given
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.put("camunda.secrets.stores.file.default.path", dir.toString());
    final var resolver = resolverFor(properties);

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("has 2 secret stores configured, but only one is supported");
  }

  @Test
  void shouldCloseTheHashiCorpVaultStoreWhenItIsReplacedAndOnShutdown() {
    // given a built Vault store, as each store owns an HTTP client
    final var resolver = resolverFor(hashicorpVaultStore("camunda.secrets"));
    final var built = new ArrayList<HashiCorpVaultSecretStore>();
    try (var vaultStores = mockStatic(HashiCorpVaultSecretStore.class)) {
      vaultStores
          .when(() -> HashiCorpVaultSecretStore.fromConfig(any(), any(), any(), any()))
          .thenAnswer(
              invocation -> {
                final var store = vaultStore();
                built.add(store);
                return store;
              });
      final var registries = registries(resolver);

      // when its tenant's stores are replaced, as on a configuration reload
      registries.put(
          PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
          resolver.forPhysicalTenant(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID).getSecrets());

      // then the replaced store is closed
      assertThat(built).hasSize(2);
      verify(built.get(0)).close();

      // and when the application shuts down, so is its replacement
      registries.close();
      verify(built.get(1)).close();
    }
  }

  @Test
  void shouldBuildAHashiCorpVaultConfigurationSecretsStore() {
    // given
    final var resolver = resolverFor(hashicorpVaultStore("camunda.secrets.internal-config"));
    final var secrets =
        resolver.forPhysicalTenant(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID).getSecrets();

    // when
    try (var store =
        SecretStoreConfiguration.buildConfigurationStore(
            PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, secrets)) {

      // then
      assertThat(store).isInstanceOf(HashiCorpVaultSecretStore.class);
    }
  }

  @Test
  void shouldRefuseAHashiCorpVaultJobStoreThatCanReadConfigurationSecrets() {
    // given a job store and a configuration secrets store on the same Vault location
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.putAll(hashicorpVaultStore("camunda.secrets.internal-config"));
    properties.put("camunda.secrets.internal-config.hashicorp-vault.path-prefix", "jobs/config/");
    properties.put("camunda.secrets.stores.hashicorp-vault.default.path-prefix", "jobs/");
    final var resolver = resolverFor(properties);

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                SecretStoreConfiguration.requireConfigurationStoresApart(
                    SecretStoreConfiguration.secretsDefaultFirst(resolver)))
        .withMessageContaining("shares secrets with the job secret store");
  }

  @Test
  void shouldRefuseATenantsHashiCorpVaultJobStoreThatCanReadItsConfigurationSecrets() {
    // given pt1's KV version 2 job store reads kv/data/jobs/..., and its configuration secrets
    // store, a KV version 1 store on the same mount, asks for the same path
    final var properties = new HashMap<String, Object>(hashicorpVaultStore("camunda.secrets"));
    properties.putAll(physicalTenant("pt1"));
    properties.putAll(hashicorpVaultStore("camunda.physical-tenants.pt1.secrets.internal-config"));
    final var job = "camunda.physical-tenants.pt1.secrets.stores.hashicorp-vault.default.";
    properties.put(job + "mount", "kv");
    properties.put(job + "path-prefix", "jobs/");
    final var configuration =
        "camunda.physical-tenants.pt1.secrets.internal-config.hashicorp-vault.";
    properties.put(configuration + "mount", "kv");
    properties.put(configuration + "kv-version", "1");
    properties.put(configuration + "path-prefix", "data/jobs/config/");
    final var resolver = resolverFor(properties);

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(
            () ->
                SecretStoreConfiguration.requireConfigurationStoresApart(
                    SecretStoreConfiguration.secretsDefaultFirst(resolver)))
        .withMessageContaining("Physical tenant 'pt1'")
        .withMessageContaining(
            "camunda.physical-tenants.pt1.secrets.internal-config.hashicorp-vault")
        .withMessageContaining("shares secrets with the job secret store");
  }

  /** A valid token sign-in Vault store under the given {@code camunda.secrets} property. */
  private static Map<String, Object> hashicorpVaultStore(final String secretsProperty) {
    final var store =
        secretsProperty
            + (secretsProperty.endsWith("internal-config")
                ? ".hashicorp-vault."
                : ".stores.hashicorp-vault.default.");
    return Map.of(
        store + "address", "https://vault.example.com:8200",
        store + "auth-method", "token",
        store + "token-file", "/etc/camunda/vault/token");
  }

  private static HashiCorpVaultSecretStore vaultStore() {
    final var store = mock(HashiCorpVaultSecretStore.class);
    when(store.is(any())).thenCallRealMethod();
    when(store.namesPerCall()).thenReturn(Integer.MAX_VALUE);
    return store;
  }

  private static double cacheMisses(
      final MeterRegistry meterRegistry, final String physicalTenantId) {
    return meterRegistry
        .get(SecretCacheMetricsDoc.CACHE_RESULT.getName())
        .tag(PartitionKeyNames.PHYSICAL_TENANT.asString(), physicalTenantId)
        .tag(SecretCacheKeyNames.STORE.asString(), SecretStoreRegistry.DEFAULT_STORE_ID)
        .tag(SecretCacheKeyNames.RESULT.asString(), SecretCacheResult.MISS.name())
        .counter()
        .count();
  }

  @Test
  void shouldBuildAwsSecretsManagerStoreEvenWithoutReachableCredentials() {
    // given — AwsSecretsManagerSecretStore.fromConfig() only probes connectivity/credentials
    // best-effort, logging a warning rather than failing, so wiring an aws-secrets-manager store
    // outside a real AWS/LocalStack environment still constructs successfully; the connectivity
    // error would only surface on first use. That is also why this asserts which store answers
    // rather than what it reads, as every read here would go to AWS. Real resolution against
    // credentials is covered at the integration level by AwsSecretsManagerSecretStoreIT, which runs
    // against LocalStack.
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.aws.default.region", "eu-west-1",
                "camunda.secrets.stores.aws.default.path-prefix", "camunda/"));

    // when
    final var registries = registries(resolver).byPhysicalTenant();

    // then the aws branch is what built the store, not the noop fallback or another store type
    final var registry = registries.get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    assertThat(registry.getStores()).containsKey(SecretStoreRegistry.DEFAULT_STORE_ID);
    assertThat(
            registry
                .getStores()
                .get(SecretStoreRegistry.DEFAULT_STORE_ID)
                .is(AwsSecretsManagerSecretStore.class))
        .isTrue();
  }

  @Test
  void shouldExpireACachedSecretWhenTheClockEndpointTravelsForward(@TempDir final Path secretsDir)
      throws IOException {
    // given a file store, resolved once so the value is cached
    Files.writeString(secretsDir.resolve("token"), "token-value");
    final var resolver =
        resolverFor(Map.of("camunda.secrets.stores.file.default.path", secretsDir.toString()));
    final var clockService = new ControlledActorClockService(new ControlledActorClock());
    final var registries =
        CONFIG
            .secretStoreRegistries(resolver, clockService, new SimpleMeterRegistry())
            .byPhysicalTenant();
    final var store =
        registries
            .get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
            .getStores()
            .get(SecretStoreRegistry.DEFAULT_STORE_ID);
    store.resolve(Set.of("token"));
    assertThat(store.lookupLocal("token")).contains("token-value");

    // when the /actuator/clock endpoint travels forward past the cache's TTL — driven through the
    // real endpoint rather than the mutable clock directly, since ControlledActorClock only
    // reflects a mutation once update() runs, which is exactly what the endpoint does for every
    // write; adding (never pinning) keeps the ticker moving forward relative to the write
    // timestamp already recorded for the cached entry
    final var response =
        new ActorClockEndpoint(clockService)
            .modify("add", null, CaffeineSecretCache.DEFAULT_TTL.plusMinutes(1).toMillis());
    assertThat(response.getStatus()).isEqualTo(200);

    // then the cached secret has expired
    assertThat(store.lookupLocal("token")).isEmpty();
  }

  @Test
  void shouldThrowWhenFileAndAwsSecretsManagerStoresCombinedExceedOne() {
    // given one file store and one aws store for the same tenant
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.file.file-store.path", "/etc/camunda/secrets",
                "camunda.secrets.stores.aws.aws-store.region", "eu-west-1"));

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
        .withMessageContaining("only one is supported");
  }

  @Test
  void shouldThrowWhenFileAndGcpStoresCombinedExceedOne() {
    // given one file store and one gcp store for the same tenant
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.file.file-store.path", "/etc/camunda/secrets",
                "camunda.secrets.stores.gcp.gcp-store.project-id", "my-project"));

    // when / then — the per-tenant cap is enforced before any GCP client is built
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
        .withMessageContaining("only one is supported");
  }

  @Test
  void shouldReleaseStoresAndMetersWhenTheRegistriesAreClosed(@TempDir final Path secretsDir) {
    // given a built registry whose store has published cache meters
    try (var construction =
        mockConstruction(
            FileBasedSecretStore.class,
            (mock, context) -> {
              when(mock.namesPerCall()).thenReturn(Integer.MAX_VALUE);
              when(mock.resolve(Set.of("token")))
                  .thenReturn(Map.of("token", new Resolved("token-value")));
            })) {
      final var meterRegistry = new SimpleMeterRegistry();
      final var resolver =
          resolverFor(Map.of("camunda.secrets.stores.file.default.path", secretsDir.toString()));
      final var registries = CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, meterRegistry);
      registries
          .forPhysicalTenant(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
          .getStores()
          .get(SecretStoreRegistry.DEFAULT_STORE_ID)
          .resolve(Set.of("token"));
      assertThat(meterRegistry.getMeters()).isNotEmpty();

      // when the application context shuts down
      registries.close();

      // then the store is closed and its meters no longer published, as in a failed startup
      verify(construction.constructed().get(0)).close();
      assertThat(meterRegistry.getMeters()).isEmpty();
    }
  }

  @Test
  void shouldBuildEnvVarStoreWhenEnvStoreConfigured() {
    try (var construction = mockEnvStoresListingTheirPrefix()) {
      // given
      final var resolver =
          resolverFor(Map.of("camunda.secrets.stores.env.default.prefix", "APP_SECRET_"));

      // when
      final var registry =
          registries(resolver).byPhysicalTenant().get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);

      // then the default store is an environment-variable store built with the configured prefix
      assertThat(construction.constructed()).hasSize(1);
      assertThat(registry.getStores()).containsOnlyKeys(SecretStoreRegistry.DEFAULT_STORE_ID);
      assertThat(registry.getStores().get(SecretStoreRegistry.DEFAULT_STORE_ID).list())
          .containsExactly("APP_SECRET_");
    }
  }

  @Test
  void shouldBuildEachPhysicalTenantsEnvVarStoreWithItsOwnPrefix() {
    try (var construction = mockEnvStoresListingTheirPrefix()) {
      // given two tenants with distinct prefixes
      final Map<String, Object> properties =
          new HashMap<>(tenantWithEnvStore("tenanta", "TENANTA_SECRET_"));
      properties.putAll(tenantWithEnvStore("tenantb", "TENANTB_SECRET_"));

      // when
      final var registries = registries(resolverFor(properties));

      // then each tenant's store is built with its own prefix
      assertThat(construction.constructed()).hasSize(2);
      assertThat(defaultStoreOf(registries, "tenanta").list()).containsExactly("TENANTA_SECRET_");
      assertThat(defaultStoreOf(registries, "tenantb").list()).containsExactly("TENANTB_SECRET_");
    }
  }

  @Test
  void shouldBuildEnvVarStoreOnlyForThePhysicalTenantThatConfiguresIt() {
    // given an env store configured for tenanta alone
    final var resolver = resolverFor(tenantWithEnvStore("tenanta", "TENANTA_SECRET_"));

    // when
    final var registries = registries(resolver);

    // then tenanta reads from the environment and the default tenant stays on the noop fallback
    assertThat(defaultStoreOf(registries, "tenanta").is(EnvVarSecretStore.class)).isTrue();
    assertThatIsNoopStore(defaultStoreOf(registries, PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID));
  }

  @Test
  void shouldHandOutTheEnvVarStoreWithoutACacheInFrontOfIt() {
    // given an env store, which already holds every value in memory
    final var resolver =
        resolverFor(Map.of("camunda.secrets.stores.env.default.prefix", "APP_SECRET_"));
    final var meterRegistry = new SimpleMeterRegistry();

    // when it is resolved through
    final var store =
        CONFIG
            .secretStoreRegistries(resolver, CLOCK_SERVICE, meterRegistry)
            .byPhysicalTenant()
            .get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
            .getStores()
            .get(SecretStoreRegistry.DEFAULT_STORE_ID);
    store.resolve(Set.of("token"));

    // then the registry hands out the store itself, so no second cache holds its values and none of
    // the cache meters exist for it
    assertThat(store).isInstanceOf(EnvVarSecretStore.class);
    assertThat(
            meterRegistry.getMeters().stream()
                .map(meter -> meter.getId().getName())
                .filter(name -> name.startsWith("camunda.secret.cache.")))
        .isEmpty();
  }

  @Test
  void shouldThrowWhenFileAndEnvStoresCombinedExceedOne() {
    // given one file store and one env store for the same tenant
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.file.file-store.path", "/etc/camunda/secrets",
                "camunda.secrets.stores.env.env-store.prefix", "APP_SECRET_"));

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
        .withMessageContaining("only one is supported");
  }

  @Test
  void shouldThrowWhenEnvStoreIsNotNamedDefault() {
    // given a single env store under an id no secret reference can address
    final var resolver =
        resolverFor(Map.of("camunda.secrets.stores.env.main.prefix", "APP_SECRET_"));

    // when / then — the property named carries the env type segment the operator wrote
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("the only supported store id is 'default'")
        .withMessageContaining("camunda.secrets.stores.env.main")
        .withMessageContaining("camunda.secrets.stores.env.default");
  }

  @Test
  void shouldRefuseToStartWhenAPhysicalTenantsEnvStorePrefixIsReserved() {
    // given a tenant whose env store prefix would read the engine's own ZEEBE_* variables
    final var resolver = resolverFor(tenantWithEnvStore("tenanta", "ZEEBE_"));

    // when / then — the message names the tenant-scoped setting and the reserved prefix
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("camunda.physical-tenants.tenanta.secrets.stores.env.default.prefix")
        .withMessageContaining("reserved prefix 'ZEEBE_'");
  }

  @Test
  void shouldBuildAzureKeyVaultStoreEvenWithoutAReachableVault() {
    // given a vault URL nothing answers on; the store checks it best-effort and is built anyway
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.azure.default.vault-url",
                "https://unreachable.vault.azure.net"));

    // when
    final var registries = registries(resolver);

    // then the azure branch is what built the store, not the noop fallback or another store type
    assertThat(
            defaultStoreOf(registries, PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
                .is(AzureKeyVaultSecretStore.class))
        .isTrue();
  }

  @Test
  void shouldTagEachAzureStoresSignInFailuresWithItsPhysicalTenant() {
    // given an azure store for the default tenant and for pt1, both under the store ID "default"
    final var properties = new HashMap<String, Object>();
    properties.put(
        "camunda.secrets.stores.azure.default.vault-url", "https://default.vault.azure.net");
    properties.putAll(tenantWithAzureStore("pt1", "vault-url", "https://pt1.vault.azure.net"));
    final var resolver = resolverFor(properties);
    // nested as in production, see shouldKeepTheCacheMetersOfTwoPhysicalTenantsApart
    final var backend = new SimpleMeterRegistry();
    final var clusterRegistry = new CompositeMeterRegistry();
    clusterRegistry.add(backend);
    // each store publishes its sign-in failures to the registry it is handed, as the real one does
    azureStores
        .when(() -> AzureKeyVaultSecretStore.fromConfig(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Counter.builder(SecretStoreMetricsDoc.SIGNIN_FAILURES.getName())
                  .tag(SecretStoreKeyNames.STORE.asString(), invocation.<String>getArgument(1))
                  .tag(SecretStoreKeyNames.STORE_TYPE.asString(), "azure")
                  .register(invocation.<MeterRegistry>getArgument(3));
              return azureStore();
            });

    // when
    final var registries = CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, clusterRegistry);

    // then each tenant's store publishes to its own tenant's series, which closing the registries
    // removes again
    assertThat(signInFailureTenants(backend))
        .containsExactlyInAnyOrder(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, "pt1");
    registries.close();
    assertThat(signInFailureTenants(backend)).isEmpty();
  }

  @Test
  void shouldTagSignInFailuresWithTheRegisteredStoreIdWhateverItsCase() {
    // given an azure store whose ID the operator wrote in a different case than the registered one
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.azure.Default.vault-url",
                "https://default.vault.azure.net"));

    // when
    try (final var registries =
        CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, new SimpleMeterRegistry())) {

      // then the store tags its sign-in series with the registered ID, joining the cache series
      azureStores.verify(
          () ->
              AzureKeyVaultSecretStore.fromConfig(
                  any(), eq(SecretStoreRegistry.DEFAULT_STORE_ID), any(), any()));
    }
  }

  @Test
  void shouldKeepTheMetersAStoreRegistersWhenItIsBuiltWhenItsStoresAreReplaced() {
    // given a tenant whose store publishes its own meters as it is built
    final var resolver =
        resolverFor(tenantWithAzureStore("pt1", "vault-url", "https://pt1.vault.azure.net"));
    final var backend = new SimpleMeterRegistry();
    final var clusterRegistry = new CompositeMeterRegistry();
    clusterRegistry.add(backend);
    azureStores
        .when(() -> AzureKeyVaultSecretStore.fromConfig(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Counter.builder(SecretStoreMetricsDoc.SIGNIN_FAILURES.getName())
                  .tag(SecretStoreKeyNames.STORE.asString(), invocation.<String>getArgument(1))
                  .tag(SecretStoreKeyNames.STORE_TYPE.asString(), "azure")
                  .register(invocation.<MeterRegistry>getArgument(3));
              return azureStore();
            });
    final var registries = CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, clusterRegistry);

    // when its stores are replaced, twice
    registries.put("pt1", resolver.forPhysicalTenant("pt1").getSecrets());
    registries.put("pt1", resolver.forPhysicalTenant("pt1").getSecrets());

    // then
    assertThat(signInFailureTenants(backend)).containsExactly("pt1");
  }

  @Test
  void shouldKeepTheMetersOfTheCurrentStoresWhenTheReplacementFailsToBuild() {
    // given a tenant whose store publishes its own meters as it is built, and fails the second time
    final var resolver =
        resolverFor(tenantWithAzureStore("pt1", "vault-url", "https://pt1.vault.azure.net"));
    final var backend = new SimpleMeterRegistry();
    final var clusterRegistry = new CompositeMeterRegistry();
    clusterRegistry.add(backend);
    final var builds = new AtomicInteger();
    azureStores
        .when(() -> AzureKeyVaultSecretStore.fromConfig(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Counter.builder(SecretStoreMetricsDoc.SIGNIN_FAILURES.getName())
                  .tag(SecretStoreKeyNames.STORE.asString(), invocation.<String>getArgument(1))
                  .tag(SecretStoreKeyNames.STORE_TYPE.asString(), "azure")
                  .register(invocation.<MeterRegistry>getArgument(3));
              if (builds.incrementAndGet() > 1) {
                throw new IllegalStateException("failed to build");
              }
              return azureStore();
            });
    final var registries = CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, clusterRegistry);
    final var registry = registries.forPhysicalTenant("pt1");

    // when its stores are replaced by ones that fail to build, after publishing their meters
    assertThatThrownBy(() -> registries.put("pt1", resolver.forPhysicalTenant("pt1").getSecrets()))
        .isInstanceOf(IllegalStateException.class);

    // then
    assertThat(registries.forPhysicalTenant("pt1")).isSameAs(registry);
    assertThat(signInFailureTenants(backend)).containsExactly("pt1");
  }

  @Test
  void shouldCountASignInFailureOfAStoreThatFailsWhileItIsBuilt() {
    // given an azure store that counts a failed sign-in during startup, before its meters are
    // published, and a second series that was registered but never counted
    final var resolver =
        resolverFor(tenantWithAzureStore("pt1", "vault-url", "https://pt1.vault.azure.net"));
    final var backend = new SimpleMeterRegistry();
    final var clusterRegistry = new CompositeMeterRegistry();
    clusterRegistry.add(backend);
    final var storeCounter = new AtomicReference<Counter>();
    azureStores
        .when(() -> AzureKeyVaultSecretStore.fromConfig(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              final var registry = invocation.<MeterRegistry>getArgument(3);
              final var failures =
                  Counter.builder(SecretStoreMetricsDoc.SIGNIN_FAILURES.getName())
                      .tag(SecretStoreKeyNames.STORE.asString(), invocation.<String>getArgument(1))
                      .tag(SecretStoreKeyNames.STORE_TYPE.asString(), "azure")
                      .register(registry);
              failures.increment();
              Counter.builder("camunda.secret.test.never.counted").register(registry);
              storeCounter.set(failures);
              return azureStore();
            });

    // when the stores are built and published
    try (final var registries =
        CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, clusterRegistry)) {

      // then the backend shows the failure counted before publish, and nothing for the series that
      // was never counted
      assertThat(signInFailures(backend, "pt1")).isEqualTo(1.0);
      assertThat(backend.get("camunda.secret.test.never.counted").counter().count()).isZero();

      // and later failures keep adding to it, without counting the first one again
      storeCounter.get().increment();
      assertThat(signInFailures(backend, "pt1")).isEqualTo(2.0);
    }
  }

  @Test
  void shouldCountASignInFailureOfAReplacementStoreThatFailsWhileItIsBuilt() {
    // given a tenant whose store counts one failed sign-in every time it is built
    final var resolver =
        resolverFor(tenantWithAzureStore("pt1", "vault-url", "https://pt1.vault.azure.net"));
    final var backend = new SimpleMeterRegistry();
    final var clusterRegistry = new CompositeMeterRegistry();
    clusterRegistry.add(backend);
    azureStores
        .when(() -> AzureKeyVaultSecretStore.fromConfig(any(), any(), any(), any()))
        .thenAnswer(
            invocation -> {
              Counter.builder(SecretStoreMetricsDoc.SIGNIN_FAILURES.getName())
                  .tag(SecretStoreKeyNames.STORE.asString(), invocation.<String>getArgument(1))
                  .tag(SecretStoreKeyNames.STORE_TYPE.asString(), "azure")
                  .register(invocation.<MeterRegistry>getArgument(3))
                  .increment();
              return azureStore();
            });
    try (final var registries =
        CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, clusterRegistry)) {

      // when its stores are replaced
      registries.put("pt1", resolver.forPhysicalTenant("pt1").getSecrets());

      // then the backend shows the replacement's failure, not the replaced store's nor a sum
      assertThat(signInFailures(backend, "pt1")).isEqualTo(1.0);
    }
  }

  @Test
  void shouldCountEachHashiCorpVaultStoresFirstSignInFailureForItsPhysicalTenant(
      @TempDir final Path secretIds) throws Exception {
    // given two tenants whose HashiCorp Vault stores share the store ID "default" and one Vault,
    // which refuses each tenant's first sign-in and then holds every later one until released, so
    // that nothing but the first failure can have been counted
    final var secretIdFile = Files.writeString(secretIds.resolve("secret-id"), "secret-id");
    final var release = new CountDownLatch(1);
    final var logins = new ConcurrentHashMap<String, AtomicInteger>();
    final var vault =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    vault.createContext(
        "/",
        exchange -> {
          final var body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
          final var role = body.contains("\"role-pt1\"") ? "role-pt1" : "role-pt2";
          if (logins.computeIfAbsent(role, ignored -> new AtomicInteger()).incrementAndGet() > 1) {
            try {
              release.await(30, TimeUnit.SECONDS);
            } catch (final InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          }
          final var answer = "{\"errors\":[\"sealed\"]}".getBytes(UTF_8);
          exchange.sendResponseHeaders(503, answer.length);
          exchange.getResponseBody().write(answer);
          exchange.close();
        });
    // one thread per request: the default executor would hold pt2's sign-in behind pt1's
    final var vaultThreads = Executors.newCachedThreadPool();
    vault.setExecutor(vaultThreads);
    vault.start();
    SecretStoreRegistries registries = null;
    try {
      final var properties = new HashMap<String, Object>();
      for (final var tenant : List.of("pt1", "pt2")) {
        final var store =
            "camunda.physical-tenants." + tenant + ".secrets.stores.hashicorp-vault.default.";
        properties.putAll(physicalTenant(tenant));
        properties.put(store + "address", "http://127.0.0.1:" + vault.getAddress().getPort());
        properties.put(store + "allow-insecure", "true");
        properties.put(store + "auth-method", "approle");
        properties.put(store + "role", "role-" + tenant);
        properties.put(store + "secret-id-file", secretIdFile.toString());
        // longer than the test waits for the held sign-in, which must not fail by itself
        properties.put(store + "call-timeout", "20s");
      }
      // nested as in production, see shouldKeepTheCacheMetersOfTwoPhysicalTenantsApart
      final var backend = new SimpleMeterRegistry();
      final var clusterRegistry = new CompositeMeterRegistry();
      clusterRegistry.add(backend);
      registries =
          CONFIG.secretStoreRegistries(resolverFor(properties), CLOCK_SERVICE, clusterRegistry);

      // when both stores have tried to sign in a second time, which Vault holds
      Awaitility.await()
          .atMost(Duration.ofSeconds(15))
          .until(() -> logins.values().stream().mapToInt(AtomicInteger::get).min().orElse(0) >= 2);

      // then the backend has the first failure of each, tagged with its own tenant: the failure
      // came before the tenant's registry was published, and must not be lost with it
      assertThat(signInFailures(backend, "pt1")).isEqualTo(1.0);
      assertThat(signInFailures(backend, "pt2")).isEqualTo(1.0);

      // and once Vault answers the held sign-ins, they are counted too, each for its own tenant
      release.countDown();
      Awaitility.await()
          .atMost(Duration.ofSeconds(15))
          .untilAsserted(
              () -> {
                assertThat(signInFailures(backend, "pt1")).isGreaterThanOrEqualTo(2.0);
                assertThat(signInFailures(backend, "pt2")).isGreaterThanOrEqualTo(2.0);
              });
    } finally {
      release.countDown();
      if (registries != null) {
        registries.close();
      }
      vault.stop(0);
      vaultThreads.shutdownNow();
    }
  }

  private static double signInFailures(
      final MeterRegistry meterRegistry, final String physicalTenantId) {
    return meterRegistry
        .get(SecretStoreMetricsDoc.SIGNIN_FAILURES.getName())
        .tag(PartitionKeyNames.PHYSICAL_TENANT.asString(), physicalTenantId)
        .counter()
        .count();
  }

  private static List<String> signInFailureTenants(final MeterRegistry meterRegistry) {
    return meterRegistry
        .find(SecretStoreMetricsDoc.SIGNIN_FAILURES.getName())
        .tag(SecretStoreKeyNames.STORE.asString(), SecretStoreRegistry.DEFAULT_STORE_ID)
        .tag(SecretStoreKeyNames.STORE_TYPE.asString(), "azure")
        .counters()
        .stream()
        .map(counter -> counter.getId().getTag(PartitionKeyNames.PHYSICAL_TENANT.asString()))
        .toList();
  }

  @Test
  void shouldBuildAzureKeyVaultStoreOnlyForThePhysicalTenantThatConfiguresIt() {
    // given an azure store configured for pt1 alone
    final var resolver =
        resolverFor(tenantWithAzureStore("pt1", "vault-url", "https://pt1.vault.azure.net"));

    // when
    final var registries = registries(resolver);

    // then pt1 reads from its vault and the default tenant stays on the noop fallback
    assertThat(defaultStoreOf(registries, "pt1").is(AzureKeyVaultSecretStore.class)).isTrue();
    assertThatIsNoopStore(defaultStoreOf(registries, PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID));
  }

  @Test
  void shouldBuildEachTenantsAzureStoreFromItsOwnVaultAndIdentity() {
    // given every setting for the default tenant's store, and pt1 overriding vault and identity
    final var properties = new HashMap<String, Object>();
    final var store = "camunda.secrets.stores.azure.default.";
    properties.put(store + "vault-url", "https://default.vault.azure.net");
    properties.put(store + "path-prefix", "camunda-");
    properties.put(store + "container-secret-id", "bundle");
    properties.put(store + "managed-identity-client-id", "default-client-id");
    properties.put(store + "authority-host", "https://login.microsoftonline.us");
    properties.put(store + "max-retries", "1");
    properties.put(store + "call-timeout", "4s");
    properties.put(store + "attempt-timeout", "1s");
    properties.putAll(tenantWithAzureStore("pt1", "vault-url", "https://pt1.vault.azure.net"));
    properties.put(
        "camunda.physical-tenants.pt1.secrets.stores.azure.default.managed-identity-client-id",
        "pt1-client-id");
    final var resolver = resolverFor(properties);
    final var built = ArgumentCaptor.forClass(AzureKeyVaultStoreConfig.class);

    // when
    registries(resolver);
    azureStores.verify(
        () -> AzureKeyVaultSecretStore.fromConfig(any(), any(), built.capture(), any()), times(2));

    // then the default tenant's store gets every setting, unchanged by pt1's overrides
    assertThat(built.getAllValues())
        .contains(
            new AzureKeyVaultStoreConfig(
                "https://default.vault.azure.net",
                "camunda-",
                "bundle",
                "default-client-id",
                "https://login.microsoftonline.us",
                1,
                Duration.ofSeconds(4),
                Duration.ofSeconds(1)));
    // and pt1's store uses its own vault and identity
    assertThat(built.getAllValues())
        .extracting(
            AzureKeyVaultStoreConfig::vaultUrl, AzureKeyVaultStoreConfig::managedIdentityClientId)
        .containsExactlyInAnyOrder(
            tuple("https://default.vault.azure.net", "default-client-id"),
            tuple("https://pt1.vault.azure.net", "pt1-client-id"));
  }

  @Test
  void shouldBuildAzureStoreWithTheStoreModulesDefaultsWhenOnlyTheVaultIsSet() {
    // given only the vault URL, so every other setting takes the configuration module's default,
    // which restates the store module's because the configuration module cannot depend on it
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.azure.default.vault-url",
                "https://my-vault.vault.azure.net"));
    final var built = ArgumentCaptor.forClass(AzureKeyVaultStoreConfig.class);

    // when
    registries(resolver);
    azureStores.verify(
        () -> AzureKeyVaultSecretStore.fromConfig(any(), any(), built.capture(), any()));

    // then the two modules' defaults have not drifted apart
    assertThat(built.getValue())
        .isEqualTo(AzureKeyVaultStoreConfig.of("https://my-vault.vault.azure.net"));
  }

  @Test
  void shouldThrowWhenTheDefaultTenantsAzureVaultUrlIsBlank() {
    // given a default-tenant azure store whose vault URL is only whitespace
    final var resolver =
        resolverFor(Map.of("camunda.secrets.stores.azure.default.vault-url", "  "));

    // when / then — the message names the root property, not a tenant-scoped one
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("has no camunda.secrets.stores.azure.default.vault-url configured");
  }

  @Test
  void shouldStripWhitespaceAroundEveryAzureStringSetting() {
    // given values with surrounding whitespace, as quoting in YAML or an env var can leave
    final var store = "camunda.secrets.stores.azure.default.";
    final var resolver =
        resolverFor(
            Map.of(
                store + "vault-url",
                " https://my-vault.vault.azure.net ",
                store + "path-prefix",
                " camunda- ",
                store + "container-secret-id",
                " bundle ",
                store + "managed-identity-client-id",
                " client-id ",
                store + "authority-host",
                " https://login.microsoftonline.us "));
    final var built = ArgumentCaptor.forClass(AzureKeyVaultStoreConfig.class);

    // when
    registries(resolver);
    azureStores.verify(
        () -> AzureKeyVaultSecretStore.fromConfig(any(), any(), built.capture(), any()));

    // then
    assertThat(built.getValue().vaultUrl()).isEqualTo("https://my-vault.vault.azure.net");
    assertThat(built.getValue().pathPrefix()).isEqualTo("camunda-");
    assertThat(built.getValue().containerSecretId()).isEqualTo("bundle");
    assertThat(built.getValue().managedIdentityClientId()).isEqualTo("client-id");
    assertThat(built.getValue().authorityHost()).isEqualTo("https://login.microsoftonline.us");
  }

  @Test
  void shouldExplainInheritedRootStoresWhenATenantExceedsOneStore(@TempDir final Path secretsDir) {
    // given a root file store, which pt1 inherits, and an azure store pt1 adds on top
    final var properties = new HashMap<String, Object>();
    properties.put("camunda.secrets.stores.file.default.path", secretsDir.toString());
    properties.putAll(tenantWithStore("pt1", "azure", "vault-url", "https://pt1.vault.azure.net"));
    final var resolver = resolverFor(properties);

    // when / then — the operator learns the second store is the inherited root one
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("Physical tenant 'pt1' has 2 secret stores configured")
        .withMessageContaining("inherited by every physical tenant");
  }

  @Test
  void shouldThrowWhenAzureStoreHasNoVaultUrl() {
    // given a pt1 azure store under the only supported id that sets everything but the vault URL
    final var resolver =
        resolverFor(tenantWithAzureStore("pt1", "managed-identity-client-id", "pt1-client-id"));

    // when / then — the message names the tenant-scoped property to set
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(
            "camunda.physical-tenants.pt1.secrets.stores.azure.default.vault-url");
  }

  @Test
  void shouldBuildTenantAzureStoreWhoseTimeoutsAreOnlyValidOnceMergedWithTheRoot() {
    // given a root call timeout of 30s and pt1 overriding only the attempt timeout to 10s, longer
    // than the 5s call-timeout default but within the 30s it inherits
    final var properties = new HashMap<String, Object>();
    properties.put(
        "camunda.secrets.stores.azure.default.vault-url", "https://root.vault.azure.net");
    properties.put("camunda.secrets.stores.azure.default.call-timeout", "30s");
    properties.putAll(tenantWithAzureStore("pt1", "attempt-timeout", "10s"));
    final var resolver = resolverFor(properties);
    final var built = ArgumentCaptor.forClass(AzureKeyVaultStoreConfig.class);

    // when
    registries(resolver);
    azureStores.verify(
        () -> AzureKeyVaultSecretStore.fromConfig(any(), any(), built.capture(), any()), times(2));

    // then pt1's store gets the merged timeouts
    assertThat(built.getAllValues())
        .extracting(AzureKeyVaultStoreConfig::callTimeout, AzureKeyVaultStoreConfig::attemptTimeout)
        .contains(tuple(Duration.ofSeconds(30), Duration.ofSeconds(10)));
  }

  @Test
  void shouldCapTheDefaultAttemptTimeoutAtATenantsShorterCallTimeout() {
    // given pt1 lowering only the call timeout, below the 2s attempt-timeout default
    final var properties = new HashMap<String, Object>();
    properties.put(
        "camunda.secrets.stores.azure.default.vault-url", "https://root.vault.azure.net");
    properties.putAll(tenantWithAzureStore("pt1", "call-timeout", "1s"));
    final var resolver = resolverFor(properties);
    final var built = ArgumentCaptor.forClass(AzureKeyVaultStoreConfig.class);

    // when
    registries(resolver);
    azureStores.verify(
        () -> AzureKeyVaultSecretStore.fromConfig(any(), any(), built.capture(), any()), times(2));

    // then startup succeeds, pt1's attempt bound follows its call bound and the root keeps 2s
    assertThat(built.getAllValues())
        .extracting(AzureKeyVaultStoreConfig::callTimeout, AzureKeyVaultStoreConfig::attemptTimeout)
        .containsExactlyInAnyOrder(
            tuple(Duration.ofSeconds(5), Duration.ofSeconds(2)),
            tuple(Duration.ofSeconds(1), Duration.ofSeconds(1)));
  }

  @Test
  void shouldNameTheTenantPropertyWhenATenantsAzureStoreIsInvalid() {
    // given a valid root azure store and pt1 overriding its max-retries with a negative value
    final var properties = new HashMap<String, Object>();
    properties.put(
        "camunda.secrets.stores.azure.default.vault-url", "https://root.vault.azure.net");
    properties.putAll(tenantWithAzureStore("pt1", "max-retries", "-1"));
    final var resolver = resolverFor(properties);

    // when / then — the operator is pointed at pt1's override, not the root property
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessage(
            "camunda.physical-tenants.pt1.secrets.stores.azure.default.max-retries must not be"
                + " negative, but was -1");
  }

  @Test
  void shouldNameTheRootPropertyWhenAnInheritedRootAzureSettingIsInvalid() {
    // given an invalid root vault url, inherited by two declared physical tenants
    final var properties = new HashMap<String, Object>();
    properties.put("camunda.secrets.stores.azure.default.vault-url", "http://root.vault.azure.net");
    properties.putAll(physicalTenant("tenanta"));
    properties.putAll(physicalTenant("tenantb"));
    final var resolver = resolverFor(properties);

    // when / then — the operator is pointed at the root property they wrote, not a tenant's
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessageStartingWith("camunda.secrets.stores.azure.default.vault-url must be");
  }

  @Test
  void shouldNameTheTenantPropertyWhenATenantsAwsStoreIsInvalid() {
    // given pt1 overriding its aws store's batch-size with a value above AWS's cap
    final var resolver = resolverFor(tenantWithStore("pt1", "aws", "batch-size", "50"));

    // when / then — the operator is pointed at pt1's override, not the root property
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessage(
            "camunda.physical-tenants.pt1.secrets.stores.aws.default.batch-size must be between"
                + " 1 and 20, but was 50");
  }

  @Test
  void shouldNameTheTenantPropertyWhenATenantsGcpStoreIsInvalid() {
    // given pt1 overriding its gcp store's path-prefix with a slash, invalid in a GCP secret id
    final var resolver = resolverFor(tenantWithStore("pt1", "gcp", "path-prefix", "bad/prefix"));

    // when / then — the operator is pointed at pt1's override, not the root property
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessage(
            "camunda.physical-tenants.pt1.secrets.stores.gcp.default.path-prefix must contain"
                + " only [a-zA-Z0-9_-] to form valid GCP secret ids, but was 'bad/prefix'");
  }

  @Test
  void shouldNameTheRootPropertyWhenAnInheritedRootAwsSettingIsInvalid() {
    // given an invalid root aws batch-size, inherited by a declared physical tenant
    final var properties = new HashMap<String, Object>();
    properties.put("camunda.secrets.stores.aws.default.batch-size", "50");
    properties.putAll(physicalTenant("tenanta"));
    final var resolver = resolverFor(properties);

    // when / then — the default tenant is built first, so the root property is named
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessage(
            "camunda.secrets.stores.aws.default.batch-size must be between 1 and 20, but was 50");
  }

  @Test
  void shouldNameTheRootPropertyWhenAnInheritedRootAzureStoreHasNoVaultUrl() {
    // given a root azure store without a vault url, inherited by a declared physical tenant
    final var properties = new HashMap<String, Object>();
    properties.put("camunda.secrets.stores.azure.default.max-retries", "1");
    properties.putAll(physicalTenant("tenanta"));
    final var resolver = resolverFor(properties);

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessage(
            "Azure Key Vault store 'default' for physical tenant 'default' has no"
                + " camunda.secrets.stores.azure.default.vault-url configured");
  }

  @Test
  void shouldNameTheRootPropertyWhenAnInheritedRootEnvPrefixIsInvalid() {
    // given a blank root env store prefix, inherited by a declared physical tenant; a non-blank
    // inherited prefix never gets here, as the cross-tenant overlap check refuses it first
    final var properties = new HashMap<String, Object>();
    properties.put("camunda.secrets.stores.env.default.prefix", " ");
    properties.putAll(physicalTenant("tenanta"));
    final var resolver = resolverFor(properties);

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("invalid camunda.secrets.stores.env.default.prefix")
        .withMessageContaining("prefix is missing")
        .withMessageNotContaining("camunda.physical-tenants.tenanta");
  }

  @Test
  void shouldRefuseAzureStoreOverPlainHttpForThePhysicalTenantThatConfiguresIt() {
    // given pt1 pointing its azure store at a vault over plain http
    final var resolver =
        resolverFor(tenantWithAzureStore("pt1", "vault-url", "http://pt1.vault.azure.net"));

    // when / then
    assertThatIllegalArgumentException()
        .isThrownBy(() -> registries(resolver))
        .withMessageStartingWith(
            "camunda.physical-tenants.pt1.secrets.stores.azure.default.vault-url must be")
        .withMessageContaining("Azure Key Vault requires HTTPS");
  }

  @Test
  void shouldThrowWhenFileAndAzureStoresCombinedExceedOne() {
    // given one file store and one azure store for the same tenant
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.file.default.path", "/etc/camunda/secrets",
                "camunda.secrets.stores.azure.default.vault-url",
                    "https://my-vault.vault.azure.net"));

    // when / then
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
        .withMessageContaining("only one is supported");
  }

  @Test
  void shouldThrowWhenAzureStoreIsNotNamedDefault() {
    // given a single azure store under an id no secret reference can address
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.azure.main.vault-url", "https://my-vault.vault.azure.net"));

    // when / then — the property named carries the azure type segment the operator wrote
    assertThatIllegalStateException()
        .isThrownBy(() -> registries(resolver))
        .withMessageContaining("the only supported store id is 'default'")
        .withMessageContaining("camunda.secrets.stores.azure.main")
        .withMessageContaining("camunda.secrets.stores.azure.default");
  }

  @ParameterizedTest
  @MethodSource("buildFailures")
  void shouldCloseAlreadyBuiltStoresWhenALaterTenantFailsToBuild(final Throwable buildFailure)
      throws Throwable {
    // given two tenants each with a single file store; the second store's construction blows up,
    // simulating a store that fails to build after an earlier tenant's store was already created.
    // Counting constructions (not tenants) keeps this deterministic regardless of tenant iteration
    // order: whichever tenant is processed first builds successfully, the second one fails.
    try (var construction =
        mockConstruction(
            FileBasedSecretStore.class,
            (mock, context) -> {
              if (context.getCount() == 2) {
                throw buildFailure;
              }
            })) {
      final var resolver =
          resolverFor(
              Map.of(
                  "camunda.physical-tenants.tenanta.secrets.stores.file.default.path",
                  "/etc/tenanta/secrets",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                  "tenanta",
                  "camunda.physical-tenants.tenantb.secrets.stores.file.default.path",
                  "/etc/tenantb/secrets",
                  "camunda.physical-tenants.tenantb.security.initialization.default-roles.admin.users[0]",
                  "tenantb-admin",
                  "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
                  "tenantb"));
      final var meterRegistry = new SimpleMeterRegistry();

      // when / then — the build fails and the failure propagates, whether an Exception or an Error
      // (Mockito may wrap the construction failure, so only the root cause is asserted)
      assertThatThrownBy(() -> CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, meterRegistry))
          .satisfies(
              thrown ->
                  assertThat(thrown.getCause() == null ? thrown : rootCause(thrown))
                      .isSameAs(buildFailure));

      // then — the first tenant's already-built store is rolled back (closed) so its client does
      // not leak
      verify(construction.constructed().get(0)).close();
      // and so is the registry its cache meters were published on: a failed startup that left them
      // behind would keep exporting the hit rate and size of a cache nothing resolves through
      assertThat(
              meterRegistry.getMeters().stream()
                  .map(meter -> meter.getId().getName())
                  .filter(name -> name.startsWith("camunda.secret.cache.")))
          .isEmpty();
    }
  }

  @Test
  void shouldKeepTheStartupFailureAsTheCauseWhenRollbackFailsToo() {
    // given two tenants; the first store's close() throws an Error and the second fails to build
    final var startupFailure = new IllegalStateException("second tenant's store failed to build");
    final var closeFailure = new NoClassDefFoundError("closing the first store");
    try (var construction =
        mockConstruction(
            FileBasedSecretStore.class,
            (mock, context) -> {
              if (context.getCount() == 2) {
                throw startupFailure;
              }
              doThrow(closeFailure).when(mock).close();
            })) {
      final var resolver =
          resolverFor(
              Map.of(
                  "camunda.physical-tenants.tenanta.secrets.stores.file.default.path",
                  "/etc/tenanta/secrets",
                  "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                  "tenanta-admin",
                  "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                  "tenanta",
                  "camunda.physical-tenants.tenantb.secrets.stores.file.default.path",
                  "/etc/tenantb/secrets",
                  "camunda.physical-tenants.tenantb.security.initialization.default-roles.admin.users[0]",
                  "tenantb-admin",
                  "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
                  "tenantb"));

      // when / then — the rollback failure rides along instead of replacing the startup failure
      assertThatThrownBy(
              () ->
                  CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, new SimpleMeterRegistry()))
          .satisfies(
              thrown -> {
                final var origin = thrown.getCause() == null ? thrown : rootCause(thrown);
                assertThat(origin).isSameAs(startupFailure);
                assertThat(thrown.getSuppressed()).contains(closeFailure);
              });
    }
  }

  private static Stream<Throwable> buildFailures() {
    return Stream.of(
        new IllegalStateException("second tenant's store failed to build"),
        new NoClassDefFoundError("second tenant's store failed to build"));
  }

  private static Throwable rootCause(final Throwable throwable) {
    var cause = throwable;
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    return cause;
  }

  @Test
  void shouldExpireACachedSecretAfterAConfiguredTtlShorterThanTheDefault(
      @TempDir final Path secretsDir) throws IOException {
    // given a file store with a one-minute cache ttl, resolved once so the value is cached
    Files.writeString(secretsDir.resolve("token"), "token-value");
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.file.default.path",
                secretsDir.toString(),
                "camunda.secrets.cache.ttl",
                "1m"));
    final var clockService = new ControlledActorClockService(new ControlledActorClock());
    final var store = defaultTenantStore(resolver, clockService);
    store.resolve(Set.of("token"));
    assertThat(store.lookupLocal("token")).contains("token-value");

    // when the clock travels forward two minutes — past the configured ttl but well short of the
    // 20-minute default, which would still serve the value
    travelForward(clockService, Duration.ofMinutes(2));

    // then the configured ttl is what governed the entry, so it has expired
    assertThat(store.lookupLocal("token")).isEmpty();
  }

  @Test
  void shouldServeACachedSecretPastTheDefaultTtlWhenTheConfiguredTtlIsLonger(
      @TempDir final Path secretsDir) throws IOException {
    // given a file store with a thirty-minute cache ttl, resolved once so the value is cached
    Files.writeString(secretsDir.resolve("token"), "token-value");
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.file.default.path",
                secretsDir.toString(),
                "camunda.secrets.cache.ttl",
                "30m"));
    final var clockService = new ControlledActorClockService(new ControlledActorClock());
    final var store = defaultTenantStore(resolver, clockService);
    store.resolve(Set.of("token"));

    // when the clock travels forward past the 20-minute default but not past the configured ttl
    travelForward(clockService, Duration.ofMinutes(21));

    // then the value is still cached — together with the shorter-ttl test this rules out the
    // configured value being read but the default silently applied, in either direction
    assertThat(store.lookupLocal("token")).contains("token-value");
  }

  @Test
  void shouldUseThePhysicalTenantsOwnCacheTtl(@TempDir final Path secretsDir) throws IOException {
    // given two tenants, each with its own file store, and a tenant that shortens the root ttl
    final var tenantaDir = Files.createDirectory(secretsDir.resolve("tenanta"));
    final var tenantbDir = Files.createDirectory(secretsDir.resolve("tenantb"));
    Files.writeString(tenantaDir.resolve("token"), "tenanta-value");
    Files.writeString(tenantbDir.resolve("token"), "tenantb-value");
    final var resolver =
        resolverFor(
            Map.ofEntries(
                Map.entry("camunda.secrets.cache.ttl", "30m"),
                Map.entry(
                    "camunda.physical-tenants.tenanta.secrets.stores.file.default.path",
                    tenantaDir.toString()),
                Map.entry("camunda.physical-tenants.tenanta.secrets.cache.ttl", "1m"),
                Map.entry(
                    "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                    "tenanta-admin"),
                Map.entry(
                    "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                    "tenanta"),
                Map.entry(
                    "camunda.physical-tenants.tenantb.secrets.stores.file.default.path",
                    tenantbDir.toString()),
                Map.entry(
                    "camunda.physical-tenants.tenantb.security.initialization.default-roles.admin.users[0]",
                    "tenantb-admin"),
                Map.entry(
                    "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
                    "tenantb")));
    final var clockService = new ControlledActorClockService(new ControlledActorClock());
    final var registries =
        CONFIG
            .secretStoreRegistries(resolver, clockService, new SimpleMeterRegistry())
            .byPhysicalTenant();
    final var tenanta =
        registries.get("tenanta").getStores().get(SecretStoreRegistry.DEFAULT_STORE_ID);
    final var tenantb =
        registries.get("tenantb").getStores().get(SecretStoreRegistry.DEFAULT_STORE_ID);
    tenanta.resolve(Set.of("token"));
    tenantb.resolve(Set.of("token"));

    // when the clock travels forward past tenanta's ttl and past the 20-minute default, but short
    // of tenantb's inherited 30 minutes — anything under 20 would leave tenantb cached whether it
    // inherited the root ttl or silently fell back to the default
    travelForward(clockService, Duration.ofMinutes(21));

    // then only tenanta's entry expired, so both the per-tenant override and the root value it
    // overrides reached the registry rather than stopping at the configuration object
    assertThat(tenanta.lookupLocal("token")).isEmpty();
    assertThat(tenantb.lookupLocal("token")).contains("tenantb-value");
  }

  @Test
  void shouldBoundEachStoresCacheByTheConfiguredMaxSize(@TempDir final Path secretsDir)
      throws IOException {
    // given a store holding three secrets and a cache configured to hold one
    for (final String name : Set.of("first", "second", "third")) {
      Files.writeString(secretsDir.resolve(name), name + "-value");
    }
    final var resolver =
        resolverFor(
            Map.of(
                "camunda.secrets.stores.file.default.path",
                secretsDir.toString(),
                "camunda.secrets.cache.max-size",
                "1"));
    final var store = defaultTenantStore(resolver, CLOCK_SERVICE);

    // when all three are resolved
    store.resolve(Set.of("first", "second", "third"));

    // then exactly the configured maximum is left cached — one, not zero, so a cache that stopped
    // holding anything at all would fail this too. Asserted eventually because eviction is
    // asynchronous and the cache's own cleanUp() is not reachable through the registry; once it has
    // run, the count is deterministic.
    Awaitility.await()
        .untilAsserted(
            () ->
                assertThat(
                        Stream.of("first", "second", "third")
                            .filter(name -> store.lookupLocal(name).isPresent())
                            .count())
                    .isEqualTo(1));
  }

  @Test
  void shouldFailToBuildRegistriesWhenTheCacheTtlIsBelowOneMinute() {
    // given a sub-minute cache ttl and no stores configured at all
    final var resolver = resolverFor(Map.of("camunda.secrets.cache.ttl", "30s"));

    // when / then the registries fail to build, naming the offending property — so the check runs
    // at startup, and on the noop-fallback path too
    assertThatThrownBy(() -> registries(resolver))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("camunda.secrets.cache.ttl");
  }

  @Test
  void shouldFailToBuildRegistriesWhenTheCacheMaxSizeIsBelowOne() {
    // given a max size below 1 and no stores configured at all
    final var resolver = resolverFor(Map.of("camunda.secrets.cache.max-size", "0"));

    // when / then the registries fail to build, naming the offending property — the same startup
    // check the ttl gets, rather than max-size being validated only at the configuration layer
    assertThatThrownBy(() -> registries(resolver))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("camunda.secrets.cache.max-size");
  }

  @Test
  void shouldNameThePhysicalTenantWhoseCacheConfigurationIsInvalid() {
    // given two tenants, only one of which overrides the cache ttl with a sub-minute value
    final var resolver =
        resolverFor(
            Map.ofEntries(
                Map.entry("camunda.physical-tenants.tenanta.secrets.cache.ttl", "30s"),
                Map.entry(
                    "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                    "tenanta-admin"),
                Map.entry(
                    "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
                    "tenanta"),
                Map.entry(
                    "camunda.physical-tenants.tenantb.security.initialization.default-roles.admin.users[0]",
                    "tenantb-admin"),
                Map.entry(
                    "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
                    "tenantb")));

    // when / then the failure names the tenant as well as the property — the config object reports
    // the canonical path whichever tenant it came from, so without the tenant an operator running
    // several cannot tell whose override is at fault
    assertThatThrownBy(() -> registries(resolver))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tenanta")
        .hasMessageContaining("camunda.secrets.cache.ttl");
  }

  @Test
  void shouldFailToBuildRegistriesWhenMaxConcurrencyIsBelowOne() {
    // given a max-concurrency of 0 and no stores configured at all
    final var resolver = resolverFor(Map.of("camunda.secrets.max-concurrency", "0"));

    // when / then the registries fail to build, naming the offending property
    assertThatThrownBy(() -> registries(resolver))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("camunda.secrets.max-concurrency");
  }

  @Test
  void shouldNotWrapFileStoreForConcurrency(@TempDir final Path secretsDir) {
    // given a file store, configured at the default (concurrency-enabled) max-concurrency: a local
    // disk read pays no round trip, so wrapping it would only add a thread hop with nothing to
    // overlap
    try (var construction = mockConstruction(ConcurrentSecretStore.class)) {
      final var resolver =
          resolverFor(Map.of("camunda.secrets.stores.file.default.path", secretsDir.toString()));

      // when
      final var store =
          registries(resolver)
              .byPhysicalTenant()
              .get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
              .getStores()
              .get(SecretStoreRegistry.DEFAULT_STORE_ID);

      // then no concurrency wrapper was ever built, and the store is still identifiable as the
      // file store it wraps for caching
      assertThat(construction.constructed()).isEmpty();
      assertThat(store.is(FileBasedSecretStore.class)).isTrue();
    }
  }

  @Test
  void shouldDefaultToTheProductionCacheDefaults() {
    // given the configuration module restates the cache defaults as literals, since it does not
    // depend on secret-store-api
    // when the unconfigured defaults are read
    final var cache = new Secrets().getCache();

    // then they match the cache implementation's own defaults; dist is the only module that sees
    // both, so this is where the two can be pinned together
    assertThat(cache.getTtl()).isEqualTo(CaffeineSecretCache.DEFAULT_TTL);
    assertThat(cache.getMaxSize()).isEqualTo(CaffeineSecretCache.DEFAULT_MAX_SIZE);
  }

  /**
   * Travels the clock forward through the real {@code /actuator/clock} endpoint rather than
   * mutating the clock directly, since {@link ControlledActorClock} only reflects a mutation once
   * update() runs, which is exactly what the endpoint does for every write. Adding (never pinning)
   * keeps the ticker moving forward relative to the write timestamp already recorded for a cached
   * entry.
   */
  private static void travelForward(
      final ControlledActorClockService clockService, final Duration offset) {
    final var response =
        new ActorClockEndpoint(clockService).modify("add", null, offset.toMillis());
    assertThat(response.getStatus()).isEqualTo(200);
  }

  private static LocallyCachedSecretStore defaultTenantStore(
      final PhysicalTenantResolver resolver, final ActorClockService clockService) {
    return CONFIG
        .secretStoreRegistries(resolver, clockService, new SimpleMeterRegistry())
        .byPhysicalTenant()
        .get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
        .getStores()
        .get(SecretStoreRegistry.DEFAULT_STORE_ID);
  }

  /**
   * Asserts the store is the noop fallback by what it answers: it holds nothing and reports every
   * name as missing with the fallback's own message.
   */
  private static void assertThatIsNoopStore(final SecretStore store) {
    assertThat(store.list()).isEmpty();
    assertThat(store.resolve(Set.of("token")))
        .containsEntry(
            "token", new Failed(SecretErrorCode.NOT_FOUND, "No secret store configured", null));
  }

  /**
   * Makes every environment-variable store list the prefix it was built with, so a test sees that
   * prefix through the registry's wrappers without reading the real environment.
   */
  private static MockedConstruction<EnvVarSecretStore> mockEnvStoresListingTheirPrefix() {
    return mockConstruction(
        EnvVarSecretStore.class,
        (mock, context) ->
            when(mock.list()).thenReturn(List.of((String) context.arguments().get(1))));
  }

  /** A physical tenant with an env store, plus the settings every physical tenant requires. */
  private static Map<String, Object> tenantWithEnvStore(
      final String tenantId, final String prefix) {
    return tenantWithStore(tenantId, "env", "prefix", prefix);
  }

  private static Map<String, Object> tenantWithAzureStore(
      final String tenantId, final String storeProperty, final String value) {
    return tenantWithStore(tenantId, "azure", storeProperty, value);
  }

  /**
   * A physical tenant setting one property of its default store of the given type, plus the
   * settings every physical tenant requires.
   */
  private static Map<String, Object> tenantWithStore(
      final String tenantId,
      final String storeType,
      final String storeProperty,
      final String value) {
    final var tenant = "camunda.physical-tenants." + tenantId;
    final var properties = new HashMap<>(physicalTenant(tenantId));
    properties.put(tenant + ".secrets.stores." + storeType + ".default." + storeProperty, value);
    return properties;
  }

  /** The settings every declared physical tenant requires. */
  private static Map<String, Object> physicalTenant(final String tenantId) {
    final var tenant = "camunda.physical-tenants." + tenantId;
    return Map.of(
        tenant + ".security.initialization.default-roles.admin.users[0]",
        tenantId + "-admin",
        tenant + ".data.secondary-storage.elasticsearch.index-prefix",
        tenantId);
  }

  private static SecretStore defaultStoreOf(
      final SecretStoreRegistries registries, final String tenantId) {
    return registries
        .byPhysicalTenant()
        .get(tenantId)
        .getStores()
        .get(SecretStoreRegistry.DEFAULT_STORE_ID);
  }

  private static SecretStoreRegistries registries(final PhysicalTenantResolver resolver) {
    return CONFIG.secretStoreRegistries(resolver, CLOCK_SERVICE, new SimpleMeterRegistry());
  }

  private static PhysicalTenantResolver resolverFor(final Map<String, Object> properties) {
    final var env = new MockEnvironment();
    if (!properties.isEmpty()) {
      env.getPropertySources().addFirst(new MapPropertySource("test", properties));
    }
    final var camunda = new Camunda();
    Binder.get(env).bind(Camunda.PREFIX, Bindable.ofInstance(camunda));
    return PhysicalTenantResolver.of(env, camunda);
  }
}
