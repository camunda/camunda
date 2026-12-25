/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.controllers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.list;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.application.commons.security.PhysicalTenantSecurityProperties;
import io.camunda.identity.webapp.controllers.AdminClientConfigController;
import io.camunda.security.api.model.authz.DefaultRole;
import io.camunda.security.api.model.config.AuthenticationConfiguration;
import io.camunda.security.api.model.config.AuthenticationMethod;
import io.camunda.security.api.model.config.MultiTenancyConfiguration;
import io.camunda.security.api.model.config.SaasConfiguration;
import io.camunda.security.api.model.config.oidc.OidcConfiguration;
import io.camunda.security.api.model.config.oidc.OidcProvidersConfiguration;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import io.camunda.spring.utils.PhysicalTenantContext;
import io.camunda.zeebe.gateway.rest.config.WebappConfiguration;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

public class AdminClientConfigControllerTest {
  private MockMvc mockMvc;
  private final ObjectMapper objectMapper = new ObjectMapper();

  @BeforeEach
  void setUp() {
    // MockMvc will be setup for each test with a specific controller configuration
  }

  static Stream<Arguments> configurationProvider() {
    return Stream.of(
        // AuthMethod, GroupsClaim, MultiTenancyEnabled, ExpectedIsOidc, ExpectedCamundaGroups,
        // ExpectedTenantsApi, ExpectedOrganizationId, ExpectedClusterId
        Arguments.of(
            AuthenticationMethod.OIDC,
            null,
            true,
            "true",
            "true",
            "true",
            "test-org",
            "test-cluster"),
        Arguments.of(
            AuthenticationMethod.OIDC,
            null,
            false,
            "true",
            "true",
            "false",
            "test-org",
            "test-cluster"),
        Arguments.of(
            AuthenticationMethod.OIDC,
            "",
            false,
            "true",
            "true",
            "false",
            "test-org",
            "test-cluster"),
        Arguments.of(
            AuthenticationMethod.OIDC,
            "groups",
            true,
            "true",
            "false",
            "true",
            "test-org",
            "test-cluster"),
        Arguments.of(
            AuthenticationMethod.OIDC,
            "groups",
            false,
            "true",
            "false",
            "false",
            "test-org",
            "test-cluster"),
        Arguments.of(AuthenticationMethod.BASIC, null, true, "false", "true", "true", null, null),
        Arguments.of(AuthenticationMethod.BASIC, null, false, "false", "true", "false", null, null),
        Arguments.of(
            AuthenticationMethod.BASIC, "groups", true, "false", "true", "true", null, null),
        Arguments.of(
            AuthenticationMethod.BASIC, "groups", false, "false", "true", "false", null, null));
  }

  @ParameterizedTest(
      name =
          "AuthMethod={0}, GroupsClaim={1}, MultiTenancy={2} -> OIDC={3}, CamundaGroups={4}, TenantsApi={5}")
  @MethodSource("configurationProvider")
  void shouldReturnCorrectClientConfigForAllPermutations(
      final AuthenticationMethod authMethod,
      final String groupsClaim,
      final boolean multiTenancyEnabled,
      final String expectedIsOidc,
      final String expectedCamundaGroups,
      final String expectedTenantsApi,
      final String expectedOrganizationId,
      final String expectedClusterId)
      throws Exception {

    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            authMethod,
            groupsClaim,
            multiTenancyEnabled,
            expectedOrganizationId,
            expectedClusterId);
    final var controller =
        new AdminClientConfigController(cslProperties, null, null, new MockEnvironment());

    // Setup MockMvc with the controller for this specific test
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    final String response =
        mockMvc
            .perform(get("/admin/config.js"))
            .andExpect(status().isOk())
            .andExpect(content().contentType("text/javascript;charset=UTF-8"))
            .andExpect(header().doesNotExist("Content-Security-Policy"))
            .andReturn()
            .getResponse()
            .getContentAsString();

    // Extract JSON configuration from JavaScript response
    final Map<String, Object> configResponse = extractConfigFromResponse(response);

    // Assert all configuration values
    assertThat(configResponse)
        .containsEntry("isOidc", expectedIsOidc)
        .containsEntry("isCamundaGroupsEnabled", expectedCamundaGroups)
        .containsEntry("isTenantsApiEnabled", expectedTenantsApi)
        .containsEntry("organizationId", expectedOrganizationId)
        .containsEntry("clusterId", expectedClusterId);
  }

  @Test
  void shouldEnableNewDesignSystemUnlessExplicitlyDisabled() throws Exception {
    // given
    final var selfManagedProperties =
        createCamundaSecurityLibraryProperties(AuthenticationMethod.BASIC, null, false, null, null);
    final var saasProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    final var enabledConfiguration = new WebappConfiguration();
    enabledConfiguration.setNewDesignSystemEnabled(true);
    final var disabledConfiguration = new WebappConfiguration();
    disabledConfiguration.setNewDesignSystemEnabled(false);

    // when / then
    assertThat(extractConfig(selfManagedProperties, null))
        .containsEntry("isNewDesignSystemEnabled", "true");
    assertThat(extractConfig(saasProperties, null))
        .containsEntry("isNewDesignSystemEnabled", "true");
    assertThat(extractConfig(selfManagedProperties, enabledConfiguration))
        .containsEntry("isNewDesignSystemEnabled", "true");
    assertThat(extractConfig(saasProperties, enabledConfiguration))
        .containsEntry("isNewDesignSystemEnabled", "true");
    assertThat(extractConfig(selfManagedProperties, disabledConfiguration))
        .containsEntry("isNewDesignSystemEnabled", "false");
    assertThat(extractConfig(saasProperties, disabledConfiguration))
        .containsEntry("isNewDesignSystemEnabled", "false");
  }

  @Test
  void shouldSetAdditionalIdpConfiguredWhenNamedProviderHasContent() throws Exception {
    // given
    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    final var namedProvider = new OidcConfiguration();
    namedProvider.setIssuerUri("https://customer-idp.example.com");
    namedProvider.setClientId("customer-client-id");
    final var providers = new OidcProvidersConfiguration();
    providers.setOidc(Map.of("entra", namedProvider));
    cslProperties.getAuthentication().setProviders(providers);
    final var controller =
        new AdminClientConfigController(cslProperties, null, null, new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final var config = extractConfigFromResponse(performGetConfig());

    // then
    assertThat(config).containsEntry("isAdditionalIdpConfigured", "true");
  }

  @Test
  void shouldNotSetAdditionalIdpConfiguredWhenNoNamedProviderConfigured() throws Exception {
    // given
    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    final var controller =
        new AdminClientConfigController(cslProperties, null, null, new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final var config = extractConfigFromResponse(performGetConfig());

    // then
    assertThat(config).containsEntry("isAdditionalIdpConfigured", "false");
  }

  @Test
  void shouldNotSetAdditionalIdpConfiguredWhenNamedProviderHasNoContent() throws Exception {
    // given: a named provider map entry exists but carries no actual configuration
    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    final var providers = new OidcProvidersConfiguration();
    providers.setOidc(Map.of("entra", new OidcConfiguration()));
    cslProperties.getAuthentication().setProviders(providers);
    final var controller =
        new AdminClientConfigController(cslProperties, null, null, new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final var config = extractConfigFromResponse(performGetConfig());

    // then
    assertThat(config).containsEntry("isAdditionalIdpConfigured", "false");
  }

  @Test
  void shouldNotSetAdditionalIdpConfiguredWhenNamedProviderMapContainsNullValue() throws Exception {
    // given: a named provider id is present but its configuration entry is null
    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    final var providers = new OidcProvidersConfiguration();
    final Map<String, OidcConfiguration> oidcProvidersWithNullEntry = new HashMap<>();
    oidcProvidersWithNullEntry.put("entra", null);
    providers.setOidc(oidcProvidersWithNullEntry);
    cslProperties.getAuthentication().setProviders(providers);
    final var controller =
        new AdminClientConfigController(cslProperties, null, null, new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final var config = extractConfigFromResponse(performGetConfig());

    // then
    assertThat(config).containsEntry("isAdditionalIdpConfigured", "false");
  }

  @Test
  void shouldNotSetAdditionalIdpConfiguredWhenOnlyFlatProviderIsConfigured() throws Exception {
    // given: the flat authentication.oidc slot (the primary IdP) is fully configured, but no
    // named provider exists
    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    cslProperties.getAuthentication().getOidc().setClientId("primary-client-id");
    cslProperties.getAuthentication().getOidc().setIssuerUri("https://primary-idp.example.com");
    final var controller =
        new AdminClientConfigController(cslProperties, null, null, new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final var config = extractConfigFromResponse(performGetConfig());

    // then
    assertThat(config).containsEntry("isAdditionalIdpConfigured", "false");
  }

  @Test
  void shouldNotSetAdditionalIdpConfiguredWhenNamedProviderHasNoClientId() throws Exception {
    // given: a named provider deviates from the default configuration (e.g. a groups claim) but
    // has no clientId, so it cannot back a working registration
    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    final var namedProvider = new OidcConfiguration();
    namedProvider.setGroupsClaim("groups");
    final var providers = new OidcProvidersConfiguration();
    providers.setOidc(Map.of("entra", namedProvider));
    cslProperties.getAuthentication().setProviders(providers);
    final var controller =
        new AdminClientConfigController(cslProperties, null, null, new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final var config = extractConfigFromResponse(performGetConfig());

    // then
    assertThat(config).containsEntry("isAdditionalIdpConfigured", "false");
  }

  @Test
  void shouldReturnTheGroupsModeOfTheRequestTenant() throws Exception {
    // given — the cluster has no groups claim, and tenanta sets one
    final var cslProperties =
        createCamundaSecurityLibraryProperties(AuthenticationMethod.OIDC, null, false, null, null);
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.security.authentication.method", "oidc")
            .withProperty(
                "camunda.physical-tenants.tenanta.security.authentication.oidc.groups-claim",
                "groups");
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new AdminClientConfigController(cslProperties, null, null, environment))
            .build();

    // when
    final var clusterConfig = extractConfigFromResponse(performGetConfig());
    final var tenantConfig =
        extractConfigFromResponse(
            mockMvc
                .perform(
                    get("/admin/config.js")
                        .requestAttr(
                            PhysicalTenantContext.REQUEST_ATTRIBUTE_PHYSICAL_TENANT_ID, "tenanta"))
                .andReturn()
                .getResponse()
                .getContentAsString());

    // then
    assertThat(clusterConfig).containsEntry("isCamundaGroupsEnabled", "true");
    assertThat(tenantConfig).containsEntry("isCamundaGroupsEnabled", "false");
  }

  @Test
  void shouldReturnTheIdPatternOfTheRequestTenant() throws Exception {
    // given — tenanta overrides the cluster's ID pattern
    final var cslProperties =
        createCamundaSecurityLibraryProperties(AuthenticationMethod.BASIC, null, false, null, null);
    cslProperties.setIdValidationPattern("^[a-z]+$");
    final var tenantaProperties =
        createCamundaSecurityLibraryProperties(AuthenticationMethod.BASIC, null, false, null, null);
    tenantaProperties.setIdValidationPattern("^[0-9]+$");
    final var tenantSecurityProperties =
        new PhysicalTenantSecurityProperties(
            Map.of("default", cslProperties, "tenanta", tenantaProperties));
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new AdminClientConfigController(
                    cslProperties, null, tenantSecurityProperties, new MockEnvironment()))
            .build();

    // when
    final var clusterConfig = extractConfigFromResponse(performGetConfig());
    final var tenantaConfig = extractConfigFromResponse(performGetConfig("tenanta"));
    final var unknownTenantConfig = extractConfigFromResponse(performGetConfig("unknown"));

    // then
    assertThat(clusterConfig).containsEntry("idPattern", "^[a-z]+$");
    assertThat(tenantaConfig).containsEntry("idPattern", "^[0-9]+$");
    assertThat(unknownTenantConfig).containsEntry("idPattern", "^[a-z]+$");
  }

  @Test
  void shouldReturnTheAdditionalIdpOfTheRequestTenant() throws Exception {
    // given — the cluster has no additional IdP, and tenantb configures one
    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.security.authentication.method", "oidc")
            .withProperty(
                "camunda.physical-tenants.tenantb.security.authentication.providers.oidc.byoidp"
                    + ".client-id",
                "byoidp-client");
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new AdminClientConfigController(cslProperties, null, null, environment))
            .build();

    // when
    final var clusterConfig = extractConfigFromResponse(performGetConfig());
    final var tenantConfig = extractConfigFromResponse(performGetConfig("tenantb"));

    // then
    assertThat(clusterConfig).containsEntry("isAdditionalIdpConfigured", "false");
    assertThat(tenantConfig).containsEntry("isAdditionalIdpConfigured", "true");
  }

  private String performGetConfig(final String physicalTenantId) throws Exception {
    return mockMvc
        .perform(
            get("/admin/config.js")
                .requestAttr(
                    PhysicalTenantContext.REQUEST_ATTRIBUTE_PHYSICAL_TENANT_ID, physicalTenantId))
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  @Test
  void shouldEnableCamundaGroupsWhenANamedProviderHasNoGroupsClaim() throws Exception {
    // given: one named provider reads groups from a claim, the other gets them from Camunda
    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    cslProperties
        .getAuthentication()
        .getProviders()
        .getOidc()
        .putAll(Map.of("keycloak", namedProvider("groups"), "partner", namedProvider(null)));
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new AdminClientConfigController(cslProperties, null, null, new MockEnvironment()))
            .build();

    // when
    final var config = extractConfigFromResponse(performGetConfig());

    // then: the partner's users need Camunda's group management
    assertThat(config).containsEntry("isCamundaGroupsEnabled", "true");
  }

  @Test
  void shouldDisableCamundaGroupsWhenTheOnlyNamedProviderHasAGroupsClaim() throws Exception {
    // given
    final var cslProperties =
        createCamundaSecurityLibraryProperties(
            AuthenticationMethod.OIDC, null, false, "test-org", "test-cluster");
    cslProperties
        .getAuthentication()
        .getProviders()
        .getOidc()
        .put("keycloak", namedProvider("groups"));
    mockMvc =
        MockMvcBuilders.standaloneSetup(
                new AdminClientConfigController(cslProperties, null, null, new MockEnvironment()))
            .build();

    // when
    final var config = extractConfigFromResponse(performGetConfig());

    // then
    assertThat(config).containsEntry("isCamundaGroupsEnabled", "false");
  }

  private static OidcConfiguration namedProvider(final String groupsClaim) {
    final var provider = new OidcConfiguration();
    provider.setClientId("client");
    provider.setIssuerUri("https://" + UUID.randomUUID() + ".example.com");
    if (groupsClaim != null) {
      provider.setGroupsClaim(groupsClaim);
    }
    return provider;
  }

  private String performGetConfig() throws Exception {
    return mockMvc.perform(get("/admin/config.js")).andReturn().getResponse().getContentAsString();
  }

  private CamundaSecurityLibraryProperties createCamundaSecurityLibraryProperties(
      final AuthenticationMethod authMethod,
      final String groupsClaim,
      final boolean multiTenancyEnabled,
      final String organizationId,
      final String clusterId) {

    final var cslProperties = new CamundaSecurityLibraryProperties();

    // Configure authentication
    final var authentication = new AuthenticationConfiguration();
    authentication.setMethod(authMethod);

    if (authMethod == AuthenticationMethod.OIDC) {
      final var oidcConfig = new OidcConfiguration();
      oidcConfig.setGroupsClaim(groupsClaim);
      authentication.setOidc(oidcConfig);
    }

    cslProperties.setAuthentication(authentication);

    // Configure multi-tenancy
    final var multiTenancy = new MultiTenancyConfiguration();
    multiTenancy.setApiEnabled(multiTenancyEnabled);
    cslProperties.setMultiTenancy(multiTenancy);

    // Configure SaaS
    final var saasConfiguration = new SaasConfiguration();
    saasConfiguration.setOrganizationId(organizationId);
    saasConfiguration.setClusterId(clusterId);
    cslProperties.setSaas(saasConfiguration);

    return cslProperties;
  }

  @Test
  void shouldExposeDefaultRoleIdsFromSharedConstant() throws Exception {
    // given
    final var controller =
        new AdminClientConfigController(
            createCamundaSecurityLibraryProperties(
                AuthenticationMethod.BASIC, null, false, null, null),
            null,
            null,
            new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final String response =
        mockMvc.perform(get("/admin/config.js")).andReturn().getResponse().getContentAsString();
    final var config = extractConfigFromResponse(response);

    // then
    assertThat(config.get("defaultRoleIds"))
        .asInstanceOf(list(String.class))
        .containsExactlyInAnyOrderElementsOf(DefaultRole.ids());
  }

  @Test
  void shouldIncludeResourcePermissionsInClientConfig() throws Exception {
    // given
    final var controller =
        new AdminClientConfigController(
            createCamundaSecurityLibraryProperties(
                AuthenticationMethod.BASIC, null, false, null, null),
            null,
            null,
            new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final String response =
        mockMvc.perform(get("/admin/config.js")).andReturn().getResponse().getContentAsString();
    final var config = extractConfigFromResponse(response);

    // then
    assertThat(config).containsKey("resourcePermissions");
    assertThat(config.get("resourcePermissions")).isInstanceOf(Map.class);
  }

  @Test
  void shouldContainExactlyAllUserProvidedResourceTypesInResourcePermissions() throws Exception {
    // given
    final var controller =
        new AdminClientConfigController(
            createCamundaSecurityLibraryProperties(
                AuthenticationMethod.BASIC, null, false, null, null),
            null,
            null,
            new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final String response =
        mockMvc.perform(get("/admin/config.js")).andReturn().getResponse().getContentAsString();
    final var resourcePermissions = extractResourcePermissions(extractConfigFromResponse(response));

    // then
    final var expectedKeys =
        AuthorizationResourceType.getUserProvidedResourceTypes().stream()
            .map(Enum::name)
            .collect(Collectors.toSet());
    assertThat(resourcePermissions.keySet()).containsExactlyInAnyOrderElementsOf(expectedKeys);
    assertThat(resourcePermissions).doesNotContainKey(AuthorizationResourceType.UNSPECIFIED.name());
  }

  @Test
  void shouldReturnPermissionsMatchingAuthorizationResourceTypeDefinition() throws Exception {
    // given
    final var controller =
        new AdminClientConfigController(
            createCamundaSecurityLibraryProperties(
                AuthenticationMethod.BASIC, null, false, null, null),
            null,
            null,
            new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final String response =
        mockMvc.perform(get("/admin/config.js")).andReturn().getResponse().getContentAsString();
    final var resourcePermissions = extractResourcePermissions(extractConfigFromResponse(response));

    // then
    for (final var resourceType : AuthorizationResourceType.getUserProvidedResourceTypes()) {
      final var expectedPermissions =
          resourceType.getSupportedPermissionTypes().stream()
              .map(PermissionType::name)
              .collect(Collectors.toSet());
      assertThat(resourcePermissions.get(resourceType.name()))
          .as("permissions for resource type %s", resourceType.name())
          .containsExactlyInAnyOrderElementsOf(expectedPermissions);
    }
  }

  @Test
  void shouldReturnPermissionsSortedAlphabetically() throws Exception {
    // given
    final var controller =
        new AdminClientConfigController(
            createCamundaSecurityLibraryProperties(
                AuthenticationMethod.BASIC, null, false, null, null),
            null,
            null,
            new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

    // when
    final String response =
        mockMvc.perform(get("/admin/config.js")).andReturn().getResponse().getContentAsString();
    final var resourcePermissions = extractResourcePermissions(extractConfigFromResponse(response));

    // then
    resourcePermissions.forEach(
        (resourceType, permissions) ->
            assertThat(permissions)
                .as(
                    "permissions for resource type %s should be sorted alphabetically",
                    resourceType)
                .isSortedAccordingTo(String::compareTo));
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> extractConfigFromResponse(final String response) throws Exception {
    final var jsonConfigBodyStartIdx = response.indexOf('{');
    assertThat(jsonConfigBodyStartIdx).isNotEqualTo(-1);
    final var jsonConfigBodyEndIdx = response.lastIndexOf('}');
    assertThat(jsonConfigBodyEndIdx).isNotEqualTo(-1);

    return objectMapper.readValue(
        response.substring(jsonConfigBodyStartIdx, jsonConfigBodyEndIdx + 1), Map.class);
  }

  private Map<String, Object> extractConfig(
      final CamundaSecurityLibraryProperties cslProperties,
      final WebappConfiguration webappConfiguration)
      throws Exception {
    final var controller =
        new AdminClientConfigController(
            cslProperties, webappConfiguration, null, new MockEnvironment());
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    final String response =
        mockMvc.perform(get("/admin/config.js")).andReturn().getResponse().getContentAsString();
    return extractConfigFromResponse(response);
  }

  @SuppressWarnings("unchecked")
  private Map<String, List<String>> extractResourcePermissions(final Map<String, Object> config) {
    return (Map<String, List<String>>) config.get("resourcePermissions");
  }
}
