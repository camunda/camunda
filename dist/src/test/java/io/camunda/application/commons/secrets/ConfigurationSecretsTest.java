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

import io.camunda.authentication.clusteradmin.ClusterAdminBasicAuthProperties;
import io.camunda.authentication.clusteradmin.ClusterAdminBasicSecurityConfiguration;
import io.camunda.authentication.clusteradmin.ClusterAdminUser;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.security.api.model.config.initialization.ConfiguredUser;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.mock.env.MockEnvironment;

class ConfigurationSecretsTest {

  private static final String PASSWORD = "data.secondary-storage.elasticsearch.password";

  @TempDir private Path secrets;

  @Test
  void shouldResolveTheReferencesOfEveryTenantInPlace() throws IOException {
    // given
    writeSecret("root", "es-password", "root-password");
    writeSecret("root", "license", "license-key");
    writeSecret("tenanta", "es-password", "tenanta-password");
    final var environment =
        environment(
            Map.of(
                "camunda.secrets.internal-config.file.path",
                secrets.resolve("root").toString(),
                "camunda." + PASSWORD,
                "secret:es-password",
                "camunda.license.key",
                "secret:license",
                "camunda.physical-tenants.tenanta.secrets.internal-config.file.path",
                secrets.resolve("tenanta").toString()));
    final var camunda = bind(environment);
    final var configurationSecrets = new ConfigurationSecrets(environment);

    // when
    final var resolver = configurationSecrets.resolve(camunda);

    // then
    assertThat(camunda.getData().getSecondaryStorage().getElasticsearch().getPassword())
        .isEqualTo("root-password");
    assertThat(camunda.getLicense().getKey()).isEqualTo("license-key");
    assertThat(
            resolver
                .forPhysicalTenant("tenanta")
                .getData()
                .getSecondaryStorage()
                .getElasticsearch()
                .getPassword())
        .isEqualTo("tenanta-password");
    assertThat(configurationSecrets.references().forPhysicalTenant("tenanta"))
        .containsEntry(PASSWORD, new ConfigurationSecretReference("es-password"));
    assertThat(configurationSecrets.references().forPhysicalTenant("default"))
        .containsEntry(PASSWORD, new ConfigurationSecretReference("es-password"))
        .containsEntry("license.key", new ConfigurationSecretReference("license"));
    assertThat(configurationSecrets.references().forPhysicalTenant("tenanta"))
        .doesNotContainKey("license.key");
    assertThat(configurationSecrets.references().readFromRoot("tenanta"))
        .containsEntry("license.key", new ConfigurationSecretReference("license"));
    assertThat(resolver.forPhysicalTenant("tenanta").getLicense().getKey())
        .isEqualTo("license-key");
    configurationSecrets.stores().close();
  }

  @ParameterizedTest
  @CsvSource({
    "secret:first, secret:second",
    "secret:first, literal",
    "literal, secret:second",
    "secret:first, secret:first"
  })
  void shouldRejectAmbiguousExporterArgumentsWhenEitherIsAReference(
      final String dotted, final String nested) throws IOException {
    // given
    writeSecret("root", "first", "first-value");
    writeSecret("root", "second", "second-value");
    final var environment = exporterEnvironment(dotted, nested);
    final var camunda = bind(environment);
    final var configurationSecrets = new ConfigurationSecrets(environment);

    // when / then
    try {
      assertThatThrownBy(() -> configurationSecrets.resolve(camunda))
          .hasMessageContaining("Physical tenant 'default'")
          .hasMessageContaining("data.exporters.custom.args.auth.token")
          .hasMessageContaining("ambiguous")
          .hasMessageNotContaining("first-value")
          .hasMessageNotContaining("second-value")
          .hasMessageNotContaining("literal");
    } finally {
      configurationSecrets.destroy();
    }
  }

  @Test
  void shouldKeepBothExporterArgumentsWhenNeitherIsAReference() throws IOException {
    // given
    writeSecret("root", "unrelated", "value");
    final var environment = exporterEnvironment("dotted", "nested");
    final var camunda = bind(environment);
    final var configurationSecrets = new ConfigurationSecrets(environment);

    // when / then
    try {
      configurationSecrets.resolve(camunda);
      assertThat(camunda.getData().getExporters().get("custom").getArgs())
          .containsEntry("auth.token", "dotted")
          .containsEntry("auth", Map.of("token", "nested"));
    } finally {
      configurationSecrets.destroy();
    }
  }

  @Test
  void shouldKnowTheSecretValuesOfEveryTenant() throws IOException {
    // given
    writeSecret("root", "bearer", "root-bearer");
    writeSecret("root", "host", "root-host");
    writeSecret("tenanta", "es-password", "tenanta-password");
    final var properties = new HashMap<String, Object>();
    properties.put("camunda.secrets.internal-config.file.path", secrets.resolve("root").toString());
    properties.put("camunda.data.exporters.custom.class-name", "com.acme.Exporter");
    properties.put("camunda.data.exporters.custom.args.auth.bearer", "secret:bearer");
    properties.put("camunda.data.exporters.custom.args.hosts[0]", "secret:host");
    properties.put("camunda.data.exporters.custom.args.level", "INFO");
    properties.put("camunda.data.exporters.custom.args.api.bearer", "literal-bearer");
    properties.put("camunda.data.exporters.custom.credential-arguments[0]", "api.bearer");
    properties.put("camunda.data.secondary-storage.elasticsearch.password", "literal-password");
    properties.put(
        "camunda.physical-tenants.tenanta.secrets.internal-config.file.path",
        secrets.resolve("tenanta").toString());
    properties.put("camunda.physical-tenants.tenanta." + PASSWORD, "secret:es-password");
    properties.put("camunda.physical-tenants.tenanta.data.exporters-assigned", "");
    final var environment = environment(properties);
    final var camunda = bind(environment);
    final var configurationSecrets = new ConfigurationSecrets(environment);

    // when
    try {
      configurationSecrets.resolve(camunda);

      // then
      final var sanitization = configurationSecrets.sanitization();
      assertThat(
              List.of(
                  "root-bearer",
                  "root-host",
                  "tenanta-password",
                  "literal-bearer",
                  "literal-password"))
          .allMatch(value -> sanitization.shouldMask("another.property", value));
      assertThat(sanitization.shouldMask("another.property", "INFO")).isFalse();
      assertThat(sanitization.shouldMask("another.property", "secret:bearer")).isFalse();
      assertThat(sanitization.shouldMask("another.property", null)).isFalse();
    } finally {
      configurationSecrets.destroy();
    }
  }

  @Test
  void shouldResolveTheInitialUsersOfEachTenantFromItsOwnStore() throws IOException {
    // given
    writeSecret("root", "admin-password", "root-password");
    writeSecret("tenanta", "admin-password", "tenanta-password");
    writeSecret("tenantb", "admin-password", "tenantb-password");
    final var properties = new HashMap<String, Object>();
    properties.put("camunda.secrets.internal-config.file.path", secrets.resolve("root").toString());
    properties.put("camunda.security.initialization.users[0].username", "admin");
    properties.put("camunda.security.initialization.users[0].password", "secret:admin-password");
    for (final var tenant : List.of("tenanta", "tenantb")) {
      final var prefix = "camunda.physical-tenants." + tenant + ".";
      properties.put(
          prefix + "secrets.internal-config.file.path", secrets.resolve(tenant).toString());
    }
    properties.put(
        "camunda.physical-tenants.tenantb.data.secondary-storage.elasticsearch.index-prefix",
        "tenantb");
    properties.put(
        "camunda.physical-tenants.tenantb.security.initialization.users[0].username", "admin-b");
    properties.put(
        "camunda.physical-tenants.tenantb.security.initialization.users[0].password",
        "secret:admin-password");
    final var environment = environment(properties);
    final var camunda = bind(environment);
    final var configurationSecrets = new ConfigurationSecrets(environment);

    // when
    final var resolver = configurationSecrets.resolve(camunda);

    // then
    assertThat(passwordsOfInitialUsers(camunda)).containsExactly("root-password");
    assertThat(passwordsOfInitialUsers(resolver.forPhysicalTenant("default")))
        .containsExactly("root-password");
    assertThat(passwordsOfInitialUsers(resolver.forPhysicalTenant("tenanta")))
        .containsExactly("tenanta-password");
    assertThat(passwordsOfInitialUsers(resolver.forPhysicalTenant("tenantb")))
        .containsExactly("tenantb-password");
    configurationSecrets.stores().close();
  }

  @Test
  void shouldNameTheTenantPropertyAndReferenceThatCantBeResolved() throws IOException {
    // given
    writeSecret("root", "other", "other-value");
    writeSecret("tenanta", "es-password", "tenanta-password");
    final var environment =
        environment(
            Map.of(
                "camunda.secrets.internal-config.file.path",
                secrets.resolve("root").toString(),
                "camunda." + PASSWORD,
                "secret:es-password",
                "camunda.physical-tenants.tenanta.secrets.internal-config.file.path",
                secrets.resolve("tenanta").toString()));
    final var camunda = bind(environment);
    final var configurationSecrets = new ConfigurationSecrets(environment);

    // when / then
    assertThatThrownBy(() -> configurationSecrets.resolve(camunda))
        .hasMessageContaining("Physical tenant 'default'")
        .hasMessageContaining("secret:es-password for " + PASSWORD)
        .hasMessageContaining("NOT_FOUND")
        .hasMessageNotContaining("tenanta-password")
        .hasMessageNotContaining("other-value");
  }

  @Test
  void shouldResolveTheRootConfigurationFromTheStoreOfADeclaredDefaultTenant() throws IOException {
    // given
    writeSecret("default", "license", "license-key");
    final var environment =
        environment(
            Map.of(
                "camunda.physical-tenants.default.secrets.internal-config.file.path",
                secrets.resolve("default").toString(),
                "camunda.license.key",
                "secret:license"));
    final var camunda = bind(environment);
    final var configurationSecrets = new ConfigurationSecrets(environment);

    // when
    configurationSecrets.resolve(camunda);

    // then
    assertThat(camunda.getLicense().getKey()).isEqualTo("license-key");
    configurationSecrets.stores().close();
  }

  @Test
  void shouldCompareTheTenantsByTheirResolvedValues() throws IOException {
    // given
    writeSecret("tenanta", "db-user-a", "camunda_owner");
    writeSecret("tenantb", "db-user-b", "camunda_owner");
    final var properties = new HashMap<String, Object>();
    properties.put("camunda.data.secondary-storage.type", "rdbms");
    properties.put("camunda.data.secondary-storage.rdbms.url", "jdbc:oracle:thin:@db:1521/ORCL");
    properties.put("camunda.data.secondary-storage.rdbms.database-vendor-id", "oracle");
    properties.put("camunda.data.secondary-storage.rdbms.username", "root-user");
    for (final var tenant : List.of("tenanta", "tenantb")) {
      final var prefix = "camunda.physical-tenants." + tenant + ".";
      properties.put(
          prefix + "secrets.internal-config.file.path", secrets.resolve(tenant).toString());
      properties.put(
          prefix + "data.secondary-storage.rdbms.username",
          "secret:db-user-" + tenant.substring("tenant".length()));
      properties.put(
          prefix + "security.initialization.default-roles.admin.users[0]", tenant + "-admin");
    }
    final var environment = new MockEnvironment();
    environment.getPropertySources().addFirst(new MapPropertySource("test", properties));
    final var camunda = bind(environment);
    final var configurationSecrets = new ConfigurationSecrets(environment);

    // when / then
    assertThatThrownBy(() -> configurationSecrets.resolve(camunda))
        .hasMessageContaining("must not share a secondary-storage location")
        .hasMessageContaining("connecting as the same user")
        .satisfies(e -> assertThat(e.getMessage()).doesNotContainIgnoringCase("camunda_owner"));
  }

  @Test
  void shouldRejectAReferenceThatResolvesToABlankValue() throws IOException {
    // given
    writeSecret("root", "es-password", " ");
    final var environment =
        environment(
            Map.of(
                "camunda.secrets.internal-config.file.path",
                secrets.resolve("root").toString(),
                "camunda." + PASSWORD,
                "secret:es-password"));
    final var camunda = bind(environment);
    final var configurationSecrets = new ConfigurationSecrets(environment);

    // when / then
    assertThatThrownBy(() -> configurationSecrets.resolve(camunda))
        .hasMessageContaining("Physical tenant 'default'")
        .hasMessageContaining("secret:es-password for " + PASSWORD + " (blank value)");
  }

  @Test
  void shouldNotPrintAResolvedUsernameThatConflictsWithALegacyProperty() throws IOException {
    // given
    writeSecret("root", "es-username", "alice");
    final var environment =
        environment(
            Map.of(
                "camunda.secrets.internal-config.file.path",
                secrets.resolve("root").toString(),
                "camunda.data.secondary-storage.elasticsearch.username",
                "secret:es-username",
                "camunda.database.username",
                "bob"));
    final var camunda = bind(environment);
    new ConfigurationSecrets(environment).resolve(camunda);
    UnifiedConfigurationHelper.setCustomEnvironment(environment);

    // when / then
    try {
      assertThatThrownBy(
              () -> camunda.getData().getSecondaryStorage().getElasticsearch().getUsername())
          .hasMessageContaining("camunda.data.secondary-storage.elasticsearch.username")
          .hasMessageNotContaining("alice");
    } finally {
      UnifiedConfigurationHelper.setCustomEnvironment(null);
    }
  }

  @Test
  void shouldResolveTheRootConfigurationBeforeAnyOtherBeanReadsIt() throws IOException {
    // given
    writeSecret("root", "es-password", "root-password");
    final var context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of(
                    "camunda.secrets.internal-config.file.path",
                    secrets.resolve("root").toString(),
                    "camunda." + PASSWORD,
                    "secret:es-password")));
    context.register(Application.class);

    // when
    context.refresh();

    // then
    try (context) {
      assertThat(context.getBean(PasswordReader.class).password()).isEqualTo("root-password");
    }
  }

  @Test
  void shouldResolveAReferenceFromAPropertySourceThatCantBeListed() throws IOException {
    // given
    writeSecret("root", "es-password", "root-password");
    final var properties =
        Map.of(
            "camunda.secrets.internal-config.file.path",
            secrets.resolve("root").toString(),
            "camunda." + PASSWORD,
            "secret:es-password");
    final var context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new PropertySource<>("test") {
              @Override
              public @Nullable Object getProperty(final String name) {
                return properties.get(name);
              }
            });
    context.register(Application.class);

    // when
    context.refresh();

    // then
    try (context) {
      assertThat(context.getBean(PasswordReader.class).password()).isEqualTo("root-password");
    }
  }

  @Test
  void shouldResolveTheSecurityLibrarysOwnBindingOfTheRootConfiguration() throws IOException {
    // given
    writeSecret("root", "admin-password", "resolved-admin-password");
    final var context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of(
                    "camunda.secrets.internal-config.file.path",
                    secrets.resolve("root").toString(),
                    "camunda.security.initialization.users[0].username",
                    "admin",
                    "camunda.security.initialization.users[0].password",
                    "secret:admin-password")));
    context.register(SecurityApplication.class);

    // when
    context.refresh();

    // then
    try (context) {
      assertThat(
              context
                  .getBean(CamundaSecurityLibraryProperties.class)
                  .getInitialization()
                  .getUsers())
          .singleElement()
          .satisfies(user -> assertThat(user.getPassword()).isEqualTo("resolved-admin-password"));
    }
  }

  @Test
  void shouldResolveTheClusterAdminUsersOfTheAuthenticationModule() throws IOException {
    // given
    writeSecret("root", "admin-name", "resolved-admin-name");
    writeSecret("root", "admin-password", "resolved-admin-password");
    final var context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of(
                    "camunda.secrets.internal-config.file.path",
                    secrets.resolve("root").toString(),
                    "camunda.security.cluster-admin.basic.users[0].name",
                    "secret:admin-name",
                    "camunda.security.cluster-admin.basic.users[0].password",
                    "secret:admin-password")));
    context.register(ClusterAdminApplication.class);

    // when
    context.refresh();

    // then
    try (context) {
      assertThat(context.getBean(ClusterAdminBasicAuthProperties.class).getUsers())
          .containsExactly(new ClusterAdminUser("resolved-admin-name", "resolved-admin-password"));
    }
  }

  @Test
  void shouldResolveAReferenceInThePlaceholderDefaultOfAClusterAdminUser() throws IOException {
    // given
    writeSecret("root", "admin-password", "resolved-admin-password");
    final var context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of(
                    "camunda.secrets.internal-config.file.path",
                    secrets.resolve("root").toString(),
                    "camunda.security.cluster-admin.basic.users[0].name",
                    "admin",
                    "camunda.security.cluster-admin.basic.users[0].password",
                    "${UNSET_ADMIN_PASSWORD:secret:admin-password}")));
    context.register(ClusterAdminApplication.class);

    // when
    context.refresh();

    // then
    try (context) {
      assertThat(context.getBean(ClusterAdminBasicAuthProperties.class).getUsers())
          .containsExactly(new ClusterAdminUser("admin", "resolved-admin-password"));
    }
  }

  @Test
  void shouldRejectClusterAdminUsersWhoseNamesResolveToTheSameValue() throws IOException {
    // given
    writeSecret("root", "admin-a", "alice");
    writeSecret("root", "admin-b", "alice");
    final var context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of(
                    "camunda.secrets.internal-config.file.path",
                    secrets.resolve("root").toString(),
                    "camunda.security.cluster-admin.basic.users[0].name",
                    "secret:admin-a",
                    "camunda.security.cluster-admin.basic.users[0].password",
                    "password-a",
                    "camunda.security.cluster-admin.basic.users[1].name",
                    "secret:admin-b",
                    "camunda.security.cluster-admin.basic.users[1].password",
                    "password-b")));
    context.register(ClusterAdminApplication.class);

    // when / then
    try (context) {
      assertThatThrownBy(context::refresh)
          .rootCause()
          .hasMessageContaining("users[1] has the same name as")
          .hasMessageNotContaining("alice");
    }
  }

  private static List<String> passwordsOfInitialUsers(final Camunda camunda) {
    return camunda.getSecurity().getInitialization().getUsers().stream()
        .map(ConfiguredUser::getPassword)
        .toList();
  }

  private void writeSecret(final String store, final String name, final String value)
      throws IOException {
    Files.createDirectories(secrets.resolve(store));
    Files.writeString(secrets.resolve(store).resolve(name), value);
  }

  private MockEnvironment exporterEnvironment(final String dotted, final String nested) {
    return environment(
        Map.of(
            "camunda.secrets.internal-config.file.path",
            secrets.resolve("root").toString(),
            "camunda.data.exporters.custom.class-name",
            "com.acme.Exporter",
            "camunda.data.exporters.custom.args.[auth.token]",
            dotted,
            "camunda.data.exporters.custom.args.auth.token",
            nested));
  }

  private static MockEnvironment environment(final Map<String, Object> properties) {
    final var all = new HashMap<>(properties);
    if (properties.keySet().stream().anyMatch(key -> key.contains(".tenanta."))) {
      all.put(
          "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
          "tenanta-admin");
      all.put(
          "camunda.physical-tenants.tenanta.data.secondary-storage.elasticsearch.index-prefix",
          "tenanta");
    }
    final var environment = new MockEnvironment();
    environment.getPropertySources().addFirst(new MapPropertySource("test", all));
    return environment;
  }

  private static Camunda bind(final Environment environment) {
    final var camunda = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(camunda));
    return camunda;
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(Camunda.class)
  static class Application {

    @Bean
    static ConfigurationSecrets configurationSecrets(final Environment environment) {
      return new ConfigurationSecrets(environment);
    }

    @Bean
    PasswordReader passwordReader(final Camunda camunda) {
      return new PasswordReader(
          camunda.getData().getSecondaryStorage().getElasticsearch().getPassword());
    }
  }

  record PasswordReader(String password) {}

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties({Camunda.class, CamundaSecurityLibraryProperties.class})
  static class SecurityApplication {

    @Bean
    static ConfigurationSecrets configurationSecrets(final Environment environment) {
      return new ConfigurationSecrets(environment);
    }
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(Camunda.class)
  static class ClusterAdminApplication {

    @Bean
    static ConfigurationSecrets configurationSecrets(final Environment environment) {
      return new ConfigurationSecrets(environment);
    }

    @Bean
    ClusterAdminBasicAuthProperties clusterAdminBasicAuthProperties(final Environment environment) {
      return new ClusterAdminBasicSecurityConfiguration()
          .clusterAdminBasicAuthProperties(environment);
    }
  }
}
