/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.zeebe.broker.system.configuration.engine.HubCfg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

/** Hub manages a physical tenant only if the physical tenant declares it in its own config. */
class HubPhysicalTenantTest {

  private static final String TENANT_A = "tenanta";
  private static final String TENANT_PREFIX = "camunda.physical-tenants." + TENANT_A + ".";
  private static final String BASE_URL = "https://hub.example.com";
  private static final String DEFAULT_TENANT_PREFIX =
      "camunda.physical-tenants." + DEFAULT_PHYSICAL_TENANT_ID + ".";

  private MockEnvironment environment;

  @BeforeEach
  void setUp() {
    environment = new MockEnvironment();
    UnifiedConfigurationHelper.setCustomEnvironment(environment);
    environment.setProperty("camunda.data.secondary-storage.type", "elasticsearch");
    environment.setProperty(
        TENANT_PREFIX + "data.secondary-storage.elasticsearch.index-prefix", TENANT_A);
    environment.setProperty(
        TENANT_PREFIX + "security.initialization.default-roles.admin.users[0]",
        TENANT_A + "-admin");
  }

  @AfterEach
  void tearDown() {
    UnifiedConfigurationHelper.setCustomEnvironment(null);
  }

  @Test
  void shouldMakeOnlyTheTenantThatDeclaresItHubManaged() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty(TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(TENANT_PREFIX + "hub.target", "hub-target-a");

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, TENANT_A).isManaged()).isTrue();
    assertThat(hubOf(resolver, DEFAULT_PHYSICAL_TENANT_ID).isManaged()).isFalse();
  }

  @Test
  void shouldUseTheConfiguredTargetOfTheTenant() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty(TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(TENANT_PREFIX + "hub.target", "hub-target-a");

    // when
    final var hub = hubOf(newResolver(), TENANT_A);

    // then
    assertThat(hub.getTarget()).isEqualTo("hub-target-a");
  }

  @Test
  void shouldLetTheDefaultTenantBeHubManaged() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty(DEFAULT_TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(DEFAULT_TENANT_PREFIX + "hub.target", "hub-target-default");

    // when
    final var hub = hubOf(newResolver(), DEFAULT_PHYSICAL_TENANT_ID);

    // then
    assertThat(hub.isManaged()).isTrue();
    assertThat(hub.getTarget()).isEqualTo("hub-target-default");
  }

  @Test
  void shouldMakeEveryTenantHubManagedFromTheRoot() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty("camunda.hub.managed", "true");
    environment.setProperty(DEFAULT_TENANT_PREFIX + "hub.target", "hub-target-default");
    environment.setProperty(TENANT_PREFIX + "hub.target", "hub-target-a");

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, TENANT_A).isManaged()).isTrue();
    assertThat(hubOf(resolver, DEFAULT_PHYSICAL_TENANT_ID).isManaged()).isTrue();
  }

  @Test
  void shouldLetATenantOptOutOfTheHubManagementOfTheRoot() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty("camunda.hub.managed", "true");
    environment.setProperty("camunda.hub.target", "hub-target-default");
    environment.setProperty(TENANT_PREFIX + "hub.managed", "false");

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, TENANT_A).isManaged()).isFalse();
    assertThat(hubOf(resolver, DEFAULT_PHYSICAL_TENANT_ID).isManaged()).isTrue();
  }

  @Test
  void shouldRefuseATargetOfTheRootSharedByHubManagedTenants() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty("camunda.hub.managed", "true");
    environment.setProperty("camunda.hub.target", "shared-target");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("[" + DEFAULT_PHYSICAL_TENANT_ID + ", " + TENANT_A + "]")
        .withMessageContaining("'shared-target'");
  }

  @Test
  void shouldRefuseTwoHubManagedTenantsWithTheSameTarget() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty(DEFAULT_TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(DEFAULT_TENANT_PREFIX + "hub.target", "shared-target");
    environment.setProperty(TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(TENANT_PREFIX + "hub.target", "shared-target");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("hub.target")
        .withMessageContaining("[" + DEFAULT_PHYSICAL_TENANT_ID + ", " + TENANT_A + "]")
        .withMessageContaining("'shared-target'");
  }

  @Test
  void shouldIgnoreTheTargetOfATenantThatHubDoesNotManage() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty(DEFAULT_TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(DEFAULT_TENANT_PREFIX + "hub.target", "shared-target");
    environment.setProperty(TENANT_PREFIX + "hub.target", "shared-target");

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, DEFAULT_PHYSICAL_TENANT_ID).isManaged()).isTrue();
    assertThat(hubOf(resolver, TENANT_A).isManaged()).isFalse();
  }

  @Test
  void shouldLetATenantOverrideTheTargetOfTheRoot() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty("camunda.hub.managed", "true");
    environment.setProperty("camunda.hub.target", "hub-target-default");
    environment.setProperty(TENANT_PREFIX + "hub.target", "hub-target-a");

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, DEFAULT_PHYSICAL_TENANT_ID).getTarget())
        .isEqualTo("hub-target-default");
    assertThat(hubOf(resolver, TENANT_A).getTarget()).isEqualTo("hub-target-a");
  }

  @Test
  void shouldRequireATargetWhenATenantIsHubManaged() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty(TENANT_PREFIX + "hub.managed", "true");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("'hub.target'")
        .withMessageContaining("[" + TENANT_A + "]");
  }

  @Test
  void shouldRefuseABlankTargetWhenATenantIsHubManaged() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty(TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(TENANT_PREFIX + "hub.target", " ");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("'hub.target'")
        .withMessageContaining("[" + TENANT_A + "]");
  }

  @Test
  void shouldNotRequireATargetWithoutAHubManagedTenant() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, TENANT_A).getTarget()).isNull();
  }

  @Test
  void shouldNotRequireATargetForATenantThatOptsOutOfHubManagement() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty("camunda.hub.managed", "true");
    environment.setProperty(DEFAULT_TENANT_PREFIX + "hub.target", "hub-target-default");
    environment.setProperty(TENANT_PREFIX + "hub.managed", "false");

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, TENANT_A).isManaged()).isFalse();
    assertThat(hubOf(resolver, TENANT_A).getTarget()).isNull();
    assertThat(hubCfgOf(resolver, TENANT_A).getTarget()).isNull();
  }

  @Test
  void shouldRequireTheBaseUrlWhenATenantIsHubManaged() {
    // given
    environment.setProperty(TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(TENANT_PREFIX + "hub.target", "hub-target-a");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("camunda.hub.base-url")
        .withMessageContaining(TENANT_A);
  }

  @Test
  void shouldRefuseABaseUrlThatIsNoHttpUrl() {
    // given
    environment.setProperty("camunda.hub.base-url", "hub.example.com");
    environment.setProperty(TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(TENANT_PREFIX + "hub.target", "hub-target-a");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("absolute http or https URL");
  }

  @Test
  void shouldRefuseABaseUrlThatIsNoHttpUrlWithoutAHubManagedTenant() {
    // given
    environment.setProperty("camunda.hub.base-url", "hub.example.com");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("absolute http or https URL");
  }

  @Test
  void shouldRefuseABaseUrlWithAQuery() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL + "?tenant=a");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("no query and no fragment");
  }

  @Test
  void shouldAcceptABaseUrlWithAnUppercaseScheme() {
    // given
    environment.setProperty("camunda.hub.base-url", "HTTPS://hub.example.com");
    environment.setProperty(TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(TENANT_PREFIX + "hub.target", "hub-target-a");

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, TENANT_A).isManaged()).isTrue();
  }

  @Test
  void shouldNotRequireTheBaseUrlWithoutAHubManagedTenant() {
    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, TENANT_A).isManaged()).isFalse();
    assertThat(resolver.forPhysicalTenant(TENANT_A).getHub().getBaseUrl()).isNull();
  }

  @Test
  void shouldShareTheBaseUrlOfTheRootWithEveryTenant() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);

    // when
    final var tenant = newResolver().forPhysicalTenant(TENANT_A);

    // then
    assertThat(tenant.getHub().getBaseUrl()).isEqualTo(BASE_URL);
  }

  @Test
  void shouldRefuseABaseUrlPerTenant() {
    // given
    environment.setProperty(TENANT_PREFIX + "hub.base-url", "https://other-hub.example.com");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("hub.base-url");
  }

  @Test
  void shouldRefuseFanoutSettingsPerTenant() {
    // given
    environment.setProperty(TENANT_PREFIX + "hub.fanout.poll-wait", "10s");

    // when - then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(this::newResolver)
        .withMessageContaining("hub.fanout");
  }

  @Test
  void shouldResolveAHubManagedTenantWithoutAnInitializationBlock() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty(
        "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
        "tenantb");
    environment.setProperty("camunda.physical-tenants.tenantb.hub.managed", "true");
    environment.setProperty("camunda.physical-tenants.tenantb.hub.target", "hub-target-b");

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubOf(resolver, "tenantb").isManaged()).isTrue();
  }

  @Test
  void shouldHandTheHubSettingsOfEachTenantToItsBrokerConfig() {
    // given
    environment.setProperty("camunda.hub.base-url", BASE_URL);
    environment.setProperty(TENANT_PREFIX + "hub.managed", "true");
    environment.setProperty(TENANT_PREFIX + "hub.target", "hub-target-a");

    // when
    final var resolver = newResolver();

    // then
    assertThat(hubCfgOf(resolver, TENANT_A))
        .returns(true, HubCfg::isManaged)
        .returns("hub-target-a", HubCfg::getTarget);
    assertThat(hubCfgOf(resolver, DEFAULT_PHYSICAL_TENANT_ID))
        .returns(false, HubCfg::isManaged)
        .returns(null, HubCfg::getTarget);
  }

  private static HubCfg hubCfgOf(
      final PhysicalTenantResolver resolver, final String physicalTenantId) {
    return BrokerBasedPropertiesOverride.convert(resolver.forPhysicalTenant(physicalTenantId))
        .getExperimental()
        .getEngine()
        .getHub();
  }

  private static Hub hubOf(final PhysicalTenantResolver resolver, final String physicalTenantId) {
    return resolver.forPhysicalTenant(physicalTenantId).getHub();
  }

  private PhysicalTenantResolver newResolver() {
    final Camunda camunda = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(camunda));
    return PhysicalTenantResolver.of(environment, camunda);
  }
}
