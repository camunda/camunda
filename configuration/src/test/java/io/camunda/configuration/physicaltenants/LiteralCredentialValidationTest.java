/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.ConfigurationValues;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.data.primarystorage.backup.Azure;
import io.camunda.configuration.data.primarystorage.backup.S3;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver.ReferenceResolution;
import io.camunda.configuration.security.KeyStore;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

@Isolated("Other test classes resolve configurations with literal credentials, which log here too")
final class LiteralCredentialValidationTest {

  private static final String PASSWORD = "data.secondary-storage.elasticsearch.password";
  private static final String TENANT = "camunda.physical-tenants.tenanta.";

  @Test
  void shouldWarnAboutEachLiteralCredentialOfATenantsOwnProperties() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda." + PASSWORD, "root-password",
            TENANT + "data.primary-storage.backup.s3.secret-key", "tenant-key");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .hasSize(2)
          .anySatisfy(warning -> assertThat(warning).startsWith("camunda." + PASSWORD + " holds"))
          .anySatisfy(
              warning ->
                  assertThat(warning)
                      .startsWith(TENANT + "data.primary-storage.backup.s3.secret-key holds"))
          .allSatisfy(warning -> assertThat(warning).doesNotContain("root-password", "tenant-key"));
    }
  }

  @Test
  void shouldRecognizeBuiltInExporterCredentialsWithRelaxedBinding() {
    // given
    final var property = "camunda.data.exporters.optimize.args.authentication.PASSWORD";
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.reject-literal-credentials",
            "true",
            "camunda.data.exporters.optimize.class-name",
            "io.camunda.zeebe.exporter.ElasticsearchExporter",
            property,
            "literal");

    // when / then
    assertThatThrownBy(() -> resolve(properties))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining(property);
  }

  @Test
  void shouldWarnAboutALiteralCredentialOfAnExporterThatComesWithCamunda() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.data.exporters.optimize.class-name",
            "io.camunda.zeebe.exporter.ElasticsearchExporter",
            "camunda.data.exporters.optimize.args.authentication.username",
            "optimize",
            "camunda.data.exporters.optimize.args.authentication.password",
            "optimize-password");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              warning ->
                  assertThat(warning)
                      .startsWith(
                          "camunda.data.exporters.optimize.args.authentication.password holds")
                      .doesNotContain("optimize-password"));
    }
  }

  @Test
  void shouldRejectAnInheritedLiteralMarkedAsACredentialOnlyByTheTenant() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.reject-literal-credentials",
            "true",
            "camunda.data.exporters.custom.class-name",
            "com.acme.Exporter",
            "camunda.data.exporters.custom.args.auth.token",
            "custom-token",
            TENANT + "data.exporters-assigned[0]",
            "custom",
            TENANT + "data.exporters.custom.credential-arguments[0]",
            "auth.token");

    // when / then
    assertThatThrownBy(() -> resolve(properties))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining("camunda.data.exporters.custom.args.auth.token")
        .hasMessageNotContaining("custom-token");
  }

  @Test
  void shouldRejectAnInheritedCredentialWhenTheTenantOverridesAnotherArgument() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.reject-literal-credentials",
            "true",
            "camunda.data.exporters.custom.class-name",
            TestExporterConfigMergers.MERGEABLE_CLASS,
            "camunda.data.exporters.custom.args.token",
            "root-token",
            TENANT + "data.exporters-assigned[0]",
            "custom",
            TENANT + "data.exporters.custom.args.batchSize",
            "10",
            TENANT + "data.exporters.custom.credential-arguments[0]",
            "token");

    // when / then
    assertThatThrownBy(() -> resolve(properties))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining("camunda.data.exporters.custom.args.token")
        .hasMessageNotContaining("root-token");
  }

  @Test
  void shouldNotRejectARootArgumentThatTheTenantReplaced() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.reject-literal-credentials",
            "true",
            "camunda.data.exporters.custom.class-name",
            "com.acme.Exporter",
            "camunda.data.exporters.custom.args.token",
            "root-token",
            TENANT + "data.exporters-assigned[0]",
            "custom",
            TENANT + "data.exporters.custom.args.batchSize",
            "10",
            TENANT + "data.exporters.custom.credential-arguments[0]",
            "token");

    // when / then
    assertThatNoException().isThrownBy(() -> resolve(properties));
  }

  @Test
  void shouldCheckCustomCredentialsWithTheSpellingUsedByTheBroker() {
    // given
    final var property = "camunda.data.exporters.custom.args.auth.api-key";
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.reject-literal-credentials",
            "true",
            "camunda.data.exporters.custom.class-name",
            "com.acme.Exporter",
            "camunda.data.exporters.custom.credential-arguments[0]",
            "auth.apiKey",
            property,
            "custom-token");

    // when / then
    assertThatThrownBy(() -> resolve(properties))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining(property)
        .hasMessageNotContaining("custom-token");
  }

  @Test
  void shouldWarnAboutALiteralInAnArgumentTheOperatorListsAsACredential() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.data.exporters.custom.class-name",
            "com.acme.Exporter",
            "camunda.data.exporters.custom.credential-arguments[0]",
            "auth.token",
            "camunda.data.exporters.custom.args.auth.token",
            "custom-token",
            "camunda.data.exporters.custom.args.url",
            "http://custom");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              warning ->
                  assertThat(warning)
                      .startsWith("camunda.data.exporters.custom.args.auth.token holds")
                      .doesNotContain("custom-token"));
    }
  }

  @Test
  void shouldNotWarnAboutAnArgumentOfAnotherExporterThatIsntListed() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.data.exporters.custom.class-name",
            "com.acme.Exporter",
            "camunda.data.exporters.custom.args.auth.token",
            "custom-token");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldNotWarnAboutAReference() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.internal-config.file.path",
            "/etc/secrets",
            "camunda." + PASSWORD,
            "secret:es-password");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldNotWarnAboutABlankCredential() {
    // given
    final var properties =
        Map.<String, Object>of("camunda.data.primary-storage.backup.s3.secret-key", "");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldNotWarnAboutAPropertyThatIsntACredential() {
    // given
    final var properties =
        Map.<String, Object>of("camunda.data.secondary-storage.elasticsearch.username", "camunda");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldNotWarnAboutAReferenceThatIsResolved() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.internal-config.file.path",
            "/etc/secrets",
            "camunda." + PASSWORD,
            "secret:es-password");
    final ReferenceResolution resolution =
        (physicalTenants, root) -> {
          physicalTenants.values().forEach(LiteralCredentialValidationTest::resolveReferences);
          resolveReferences(root);
        };

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties, resolution);

      // then
      assertThat(logs.messagesAt(Level.WARN)).isEmpty();
    }
  }

  @Test
  void shouldFailOnALiteralCredentialWhenLiteralCredentialsAreRejected() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.reject-literal-credentials",
            "true",
            TENANT + PASSWORD,
            "tenant-password");

    // when / then
    assertThatThrownBy(() -> resolve(properties))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining(TENANT + PASSWORD)
        .hasMessageNotContaining("tenant-password");
  }

  @Test
  void shouldStartWithReferencesWhenLiteralCredentialsAreRejected() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.reject-literal-credentials",
            "true",
            "camunda.secrets.internal-config.file.path",
            "/etc/secrets",
            "camunda." + PASSWORD,
            "secret:es-password",
            TENANT + PASSWORD,
            "secret:tenant-password");

    // when / then
    assertThatNoException().isThrownBy(() -> resolve(properties));
  }

  @Test
  void shouldNotCheckACredentialThatDoesntAcceptAReference() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.reject-literal-credentials",
            "true",
            "camunda.security.authentication.oidc.client-secret",
            "client-secret");

    // when / then
    assertThatNoException().isThrownBy(() -> resolve(properties));
  }

  @Test
  void shouldNameThePropertyOfADeclaredDefaultTenant() {
    // given
    final var properties =
        Map.<String, Object>of("camunda.physical-tenants.default." + PASSWORD, "default-password");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              warning ->
                  assertThat(warning)
                      .startsWith("camunda.physical-tenants.default." + PASSWORD + " holds"));
    }
  }

  @Test
  void shouldWarnAboutARootLiteralThatADeclaredDefaultTenantReplaces() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.internal-config.file.path",
            "/etc/secrets",
            "camunda." + PASSWORD,
            "root-password",
            "camunda.physical-tenants.default." + PASSWORD,
            "secret:es-password");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(warning -> assertThat(warning).startsWith("camunda." + PASSWORD + " holds"));
    }
  }

  @Test
  void shouldWarnAboutALegacyCredential() {
    // given
    final var properties =
        Map.<String, Object>of("zeebe.broker.data.backup.s3.secretKey", "legacy-key");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              warning ->
                  assertThat(warning)
                      .startsWith("Legacy property zeebe.broker.data.backup.s3.secretKey holds")
                      .doesNotContain("legacy-key"));
    }
  }

  @Test
  void shouldFailOnALegacyCredentialWhenLiteralCredentialsAreRejected() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.secrets.reject-literal-credentials",
            "true",
            "camunda.data.backup.azure.account-key",
            "legacy-key");

    // when / then
    assertThatThrownBy(() -> resolve(properties))
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining("camunda.data.backup.azure.account-key")
        .hasMessageNotContaining("legacy-key");
  }

  @Test
  void shouldWarnAboutALegacyCredentialWithAnUnresolvablePlaceholder() {
    // given
    final var properties =
        Map.<String, Object>of("zeebe.gateway.security.keyStore.password", "${UNSET_PASSWORD}");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              warning ->
                  assertThat(warning)
                      .startsWith(
                          "Legacy property zeebe.gateway.security.keyStore.password holds"));
    }
  }

  @Test
  void shouldNameALegacyCredentialAsItIsWritten() {
    // given
    final var properties =
        Map.<String, Object>of("zeebe.broker.data.backup.s3.secret-key", "legacy-key");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              warning ->
                  assertThat(warning)
                      .startsWith("Legacy property zeebe.broker.data.backup.s3.secret-key holds"));
    }
  }

  @Test
  void shouldWarnAboutALegacyCredentialInAnEnvironmentVariable() {
    // given
    final var variables =
        Map.<String, Object>of(
            "ZEEBE_BROKER_DATA_BACKUP_S3_SECRETKEY", "legacy-key",
            "DOCUMENT_STORE_MYSTORE_CONNECTION_STRING", "legacy-connection");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(Map.of(), variables);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .hasSize(2)
          .anySatisfy(
              warning ->
                  assertThat(warning)
                      .startsWith("Legacy property zeebe.broker.data.backup.s3.secretKey holds"))
          .anySatisfy(
              warning ->
                  assertThat(warning)
                      .startsWith("Legacy property DOCUMENT_STORE_MYSTORE_CONNECTION_STRING holds"))
          .allSatisfy(
              warning -> assertThat(warning).doesNotContain("legacy-key", "legacy-connection"));
    }
  }

  @Test
  void shouldNameACredentialInAList() {
    // given
    final var properties =
        Map.<String, Object>of(
            "camunda.security.initialization.users[0].username", "demo",
            "camunda.security.initialization.users[0].password", "demo-password");

    // when
    try (final var logs = LogCapturer.capturing(LiteralCredentialValidation.class, Level.WARN)) {
      resolve(properties);

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .singleElement()
          .satisfies(
              warning ->
                  assertThat(warning)
                      .startsWith("camunda.security.initialization.users[0].password holds"));
    }
  }

  @Test
  void shouldListEveryLegacyPropertyThatACredentialFallsBackTo() {
    // given
    final Map<String, Function<Camunda, String>> credentials = new HashMap<>();
    final Function<Camunda, S3> s3 = c -> c.getData().getPrimaryStorage().getBackup().getS3();
    final Function<Camunda, Azure> azure =
        c -> c.getData().getPrimaryStorage().getBackup().getAzure();
    final Function<Camunda, KeyStore> grpc = c -> c.getApi().getGrpc().getSsl().getKeyStore();
    final Function<Camunda, KeyStore> cluster =
        c -> c.getSecurity().getTransportLayerSecurity().getCluster().getKeyStore();
    credentials.put("zeebe.broker.data.backup.s3.accessKey", s3.andThen(S3::getAccessKey));
    credentials.put("camunda.data.backup.s3.access-key", s3.andThen(S3::getAccessKey));
    credentials.put("zeebe.broker.data.backup.s3.secretKey", s3.andThen(S3::getSecretKey));
    credentials.put("camunda.data.backup.s3.secret-key", s3.andThen(S3::getSecretKey));
    credentials.put(
        "zeebe.broker.data.backup.azure.accountKey", azure.andThen(Azure::getAccountKey));
    credentials.put("camunda.data.backup.azure.account-key", azure.andThen(Azure::getAccountKey));
    credentials.put(
        "zeebe.broker.data.backup.azure.connectionString",
        azure.andThen(Azure::getConnectionString));
    credentials.put(
        "camunda.data.backup.azure.connection-string", azure.andThen(Azure::getConnectionString));
    credentials.put(
        "zeebe.broker.data.backup.azure.sasToken.value",
        azure.andThen(a -> a.getSasToken().getValue()));
    credentials.put(
        "camunda.data.backup.azure.sas-token.value",
        azure.andThen(a -> a.getSasToken().getValue()));
    credentials.put(
        "zeebe.broker.gateway.security.keyStore.password",
        grpc.andThen(k -> k.withBrokerKeyStoreProperties().getPassword()));
    credentials.put(
        "zeebe.gateway.security.keyStore.password",
        grpc.andThen(k -> k.withGatewayKeyStoreProperties().getPassword()));
    credentials.put(
        "zeebe.broker.network.security.keyStore.password",
        cluster.andThen(k -> k.withBrokerTlsClusterKeyStoreProperties().getPassword()));
    credentials.put(
        "zeebe.gateway.cluster.security.keyStore.password",
        cluster.andThen(k -> k.withGatewayTlsClusterKeyStoreProperties().getPassword()));
    credentials.put(
        "zeebe.broker.exporters.camundaexporter.args.notifier.m2mClientSecret",
        c ->
            c.getData()
                .getSecondaryStorage()
                .getElasticsearch()
                .getIncidentNotifier()
                .getM2mClientSecret());

    final Map<String, Function<Camunda, String>> mustMatch = new HashMap<>();
    final Function<Camunda, String> elasticsearch =
        c -> c.getData().getSecondaryStorage().getElasticsearch().getPassword();
    final Function<Camunda, String> opensearch =
        c -> c.getData().getSecondaryStorage().getOpensearch().getPassword();
    mustMatch.put("camunda.database.password", elasticsearch);
    mustMatch.put("camunda.operate.elasticsearch.password", elasticsearch);
    mustMatch.put("camunda.operate.opensearch.password", opensearch);
    mustMatch.put("camunda.tasklist.elasticsearch.password", elasticsearch);
    mustMatch.put("camunda.tasklist.opensearch.password", opensearch);
    mustMatch.put("zeebe.broker.exporters.camundaexporter.args.connect.password", elasticsearch);

    // when / then
    assertThat(LiteralCredentialValidation.LEGACY_CREDENTIALS)
        .containsExactlyInAnyOrderElementsOf(
            Stream.concat(credentials.keySet().stream(), mustMatch.keySet().stream()).toList());
    mustMatch.forEach(
        (legacyProperty, credential) -> {
          final var environment = new MockEnvironment().withProperty(legacyProperty, "legacy");
          UnifiedConfigurationHelper.setCustomEnvironment(environment);
          try {
            assertThatThrownBy(() -> credential.apply(new Camunda()))
                .as(legacyProperty)
                .isInstanceOf(UnifiedConfigurationException.class)
                .hasMessageContaining(legacyProperty);
          } finally {
            UnifiedConfigurationHelper.setCustomEnvironment(null);
          }
        });
    credentials.forEach(
        (legacyProperty, credential) -> {
          final var environment = new MockEnvironment().withProperty(legacyProperty, "legacy");
          UnifiedConfigurationHelper.setCustomEnvironment(environment);
          try {
            assertThat(credential.apply(new Camunda())).as(legacyProperty).isEqualTo("legacy");
          } finally {
            UnifiedConfigurationHelper.setCustomEnvironment(null);
          }
        });
  }

  private static void resolve(final Map<String, Object> properties) {
    resolve(properties, (physicalTenants, root) -> {});
  }

  private static void resolve(
      final Map<String, Object> properties, final ReferenceResolution resolution) {
    resolve(properties, Map.of(), resolution);
  }

  private static void resolve(
      final Map<String, Object> properties, final Map<String, Object> variables) {
    resolve(properties, variables, (physicalTenants, root) -> {});
  }

  private static void resolve(
      final Map<String, Object> properties,
      final Map<String, Object> variables,
      final ReferenceResolution resolution) {
    final var all = new HashMap<>(properties);
    if (properties.keySet().stream().anyMatch(key -> key.startsWith(TENANT))) {
      all.put(TENANT + "security.initialization.default-roles.admin.users[0]", "tenanta-admin");
      all.put(TENANT + "data.secondary-storage.elasticsearch.index-prefix", "tenanta");
    }
    final var environment = new MockEnvironment();
    environment.getPropertySources().addFirst(new MapPropertySource("test", all));
    environment
        .getPropertySources()
        .addLast(
            new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables));
    ConfigurationPropertySources.attach(environment);
    final var camunda = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(camunda));
    PhysicalTenantResolver.of(environment, camunda, resolution);
  }

  private static void resolveReferences(final Camunda camunda) {
    ConfigurationValues.walk(
        camunda,
        (property, field, value) ->
            ConfigurationSecretReference.isReference(value) ? "resolved-value" : value);
  }
}
