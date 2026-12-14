/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.Document.AwsStore;
import io.camunda.configuration.Document.LocalStore;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

/**
 * Storage locations and document store ids are compared case-insensitively. In Turkish and
 * Azerbaijani, {@code "I"} lower-cases to a dotless {@code "ı"}, so with the default locale two
 * tenants could share a location undetected, and an assigned store id could match no store.
 */
@Isolated("Changes the JVM default locale")
final class PhysicalTenantStorageLocaleTest {

  private final Locale previousLocale = Locale.getDefault();
  private final Locale previousDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
  private final Locale previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
  private MockEnvironment environment;

  @BeforeEach
  void setUp() {
    environment = new MockEnvironment();
    UnifiedConfigurationHelper.setCustomEnvironment(environment);
  }

  @AfterEach
  void tearDown() {
    UnifiedConfigurationHelper.setCustomEnvironment(null);
    Locale.setDefault(previousLocale);
    Locale.setDefault(Locale.Category.DISPLAY, previousDisplayLocale);
    Locale.setDefault(Locale.Category.FORMAT, previousFormatLocale);
  }

  @ParameterizedTest
  @ValueSource(strings = {"tr", "az"})
  void shouldRejectSecondaryStorageUrlsThatDifferOnlyByCase(final String languageTag) {
    // given
    Locale.setDefault(Locale.forLanguageTag(languageTag));
    final Map<String, Camunda> resolved =
        tenants(
            "tenanta", elasticsearch("http://INDEX:9200"),
            "tenantb", elasticsearch("http://index:9200"));

    // when / then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> new SecondaryStorageIsolationValidation().validate(resolved))
        .withMessageContaining("must not share a secondary-storage location");
  }

  @ParameterizedTest
  @ValueSource(strings = {"tr", "az"})
  void shouldRejectLocalDocumentPathsThatDifferOnlyByCase(final String languageTag) {
    // given
    Locale.setDefault(Locale.forLanguageTag(languageTag));
    final Map<String, Camunda> resolved =
        tenants(
            "tenanta", localStore("/var/camunda/INVOICES"),
            "tenantb", localStore("/var/camunda/invoices"));

    // when / then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> new DocumentStoreIsolationValidation().validate(resolved))
        .withMessageContaining("must not share a document store location");
  }

  @ParameterizedTest
  @ValueSource(strings = {"tr", "az"})
  void shouldRejectDocumentEndpointsThatDifferOnlyByCase(final String languageTag) {
    // given
    Locale.setDefault(Locale.forLanguageTag(languageTag));
    final Map<String, Camunda> resolved =
        tenants(
            "tenanta", awsStore("invoices", "https://FILES.internal"),
            "tenantb", awsStore("invoices", "https://files.internal"));

    // when / then
    assertThatExceptionOfType(UnifiedConfigurationException.class)
        .isThrownBy(() -> new DocumentStoreIsolationValidation().validate(resolved))
        .withMessageContaining("must not share a document store location");
  }

  @ParameterizedTest
  @ValueSource(strings = {"tr", "az"})
  void shouldAcceptAssignedStoreIdThatDiffersOnlyByCase(final String languageTag) {
    // given
    Locale.setDefault(Locale.forLanguageTag(languageTag));
    environment.setProperty("camunda.physical-tenants.tenanta.document.assigned[0]", "INVOICES");
    final Map<String, Camunda> resolved =
        tenants("tenanta", awsStore("invoices", "https://files.internal"));

    // when / then
    assertThatCode(
            () ->
                PhysicalTenantDocumentAssignedValidation.validate(environment, resolved, Set.of()))
        .doesNotThrowAnyException();
  }

  private static Camunda elasticsearch(final String url) {
    final Camunda camunda = new Camunda();
    final var secondaryStorage = camunda.getData().getSecondaryStorage();
    secondaryStorage.setType(SecondaryStorageType.elasticsearch);
    secondaryStorage.getElasticsearch().setUrl(url);
    secondaryStorage.getElasticsearch().setIndexPrefix("shared");
    return camunda;
  }

  private static Camunda localStore(final String path) {
    final Camunda camunda = new Camunda();
    final LocalStore store = new LocalStore();
    store.setPath(path);
    camunda.getDocument().getLocal().put("local", store);
    return camunda;
  }

  private static Camunda awsStore(final String storeId, final String endpoint) {
    final Camunda camunda = new Camunda();
    final AwsStore store = new AwsStore();
    store.setBucketName("documents");
    store.setBucketPath("shared/");
    store.setEndpoint(endpoint);
    camunda.getDocument().getAws().put(storeId, store);
    return camunda;
  }

  private static Map<String, Camunda> tenants(final Object... idThenCamunda) {
    final Map<String, Camunda> map = new LinkedHashMap<>();
    for (int i = 0; i < idThenCamunda.length; i += 2) {
      map.put((String) idThenCamunda[i], (Camunda) idThenCamunda[i + 1]);
    }
    return map;
  }
}
