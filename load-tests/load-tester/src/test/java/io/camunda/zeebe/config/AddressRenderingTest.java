/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static io.camunda.zeebe.config.ConfigTestSupport.MASKED;
import static io.camunda.zeebe.config.ConfigTestSupport.SECRET;
import static io.camunda.zeebe.config.ConfigTestSupport.entriesOf;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.mock.env.MockEnvironment;

/** The addresses that the line prints, and the values of address settings that it masks. */
class AddressRenderingTest {

  private static final String REST = "camunda.client.rest-address";
  private static final String GRPC = "camunda.client.grpc-address";
  private static final String BASE_URL = "load-tester.optimize.base-url";
  private static final String KEYCLOAK_URL = "load-tester.optimize.keycloak-url";

  @ParameterizedTest(name = "{0}: {1} -> {2}")
  @MethodSource({
    "addressesWithoutTheirCredentials",
    "addressesWithoutAPathOrWithTheRootPath",
    "addressesWithAnAtSignThatDoesNotEndTheUserInfo",
    "addressesWithMoreThanOneAtSign",
    "addressesWithoutAHost",
    "addressesWithAPortOutOfRange",
    "addressesThatAClientCouldReadDifferently",
    "addressesWithoutTheSlashesAfterTheScheme"
  })
  void shouldPrintAnAddressWithoutAnythingThatCouldBeACredentialOrMaskIt(
      final String setting, final String address, final String printed) {
    // given
    final var environment = new MockEnvironment().withProperty(setting, address);

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description)).contains(setting + "=" + printed);
    assertThat(description).doesNotContain(SECRET, "\n", "\r");
  }

  @ParameterizedTest(name = "{0} = {1}")
  @MethodSource("valuesOfAddressSettings")
  void shouldMaskTheValueOfAnAddressSettingWhateverItsSyntax(
      final String setting, final String value) {
    // given
    final var environment = new MockEnvironment().withProperty(setting, value);

    // when
    final var description = describeUnlessItCannotBeBound(environment);

    // then
    assertThat(description).doesNotContain(SECRET);
  }

  @ParameterizedTest
  @ValueSource(strings = {"48151623", "s3cr3tsentinel", "alpha@bravo#charlie"})
  void shouldNeverPrintAPasswordPlacedInAnAddress(final String password) {
    // given
    final var passwordParts = List.of(password.split("[@#]"));

    // when
    final var leaks =
        addressesContaining(password).stream()
            .filter(
                address -> {
                  final var environment = new MockEnvironment().withProperty(BASE_URL, address);
                  final var description = EffectiveConfigListener.describe(environment);
                  return passwordParts.stream().anyMatch(description::contains);
                })
            .toList();

    // then
    assertThat(leaks).isEmpty();
  }

  static Stream<Arguments> addressesWithoutTheirCredentials() {
    return Stream.of(
        Arguments.of(GRPC, "http://user:" + SECRET + "@gateway:26500", "http://gateway:26500"),
        Arguments.of(REST, "https://" + SECRET + "@gateway:8080/api", "https://gateway:8080/****"),
        Arguments.of(
            REST,
            "https://gateway:8080/api?access_token=" + SECRET + "#" + SECRET,
            "https://gateway:8080/****"),
        Arguments.of(GRPC, "http://gateway:26500?key=" + SECRET, "http://gateway:26500"),
        Arguments.of(
            REST, "https://gateway:8080/api/access-token/" + SECRET, "https://gateway:8080/****"),
        Arguments.of(GRPC, "https://gateway:26500/line%0Abreak", "https://gateway:26500/****"),
        Arguments.of(BASE_URL, "http://optimize/a;b=c/d", "http://optimize/****"));
  }

  static Stream<Arguments> addressesWithoutAPathOrWithTheRootPath() {
    return Stream.of(
        Arguments.of(REST, "http://gateway:8080", "http://gateway:8080"),
        Arguments.of(GRPC, "http://gateway:26500/", "http://gateway:26500/"),
        Arguments.of(REST, "http://gateway:65535", "http://gateway:65535"));
  }

  static Stream<Arguments> addressesWithAnAtSignThatDoesNotEndTheUserInfo() {
    return Stream.of(
        Arguments.of(REST, "https://gateway/api?token=x@" + SECRET, MASKED),
        Arguments.of(GRPC, "https://gateway:26500/#x@" + SECRET, MASKED),
        Arguments.of(BASE_URL, "http://user:12345#tail@gateway:8080", MASKED),
        Arguments.of(KEYCLOAK_URL, "http://user:12345?tail@keycloak:80", MASKED));
  }

  static Stream<Arguments> addressesWithMoreThanOneAtSign() {
    return Stream.of(
        Arguments.of(REST, "https://user:alpha@bravo#charlie@gateway:1", MASKED),
        Arguments.of(BASE_URL, "https://user:alpha@bravo/charlie@gateway", MASKED),
        Arguments.of(KEYCLOAK_URL, "https://user:alpha@bravo@gateway", MASKED));
  }

  static Stream<Arguments> addressesWithoutAHost() {
    return Stream.of(
        Arguments.of(BASE_URL, "http://user:" + SECRET + "?x=1", MASKED),
        Arguments.of(KEYCLOAK_URL, "https://user:" + SECRET + "/api", MASKED));
  }

  static Stream<Arguments> addressesWithAPortOutOfRange() {
    return Stream.of(
        Arguments.of(REST, "http://user:48151623", MASKED),
        Arguments.of(GRPC, "https://user:48151623/api", MASKED),
        Arguments.of(BASE_URL, "http://user:65536", MASKED),
        Arguments.of(KEYCLOAK_URL, "http://user:99999999999999999999", MASKED));
  }

  static Stream<Arguments> addressesThatAClientCouldReadDifferently() {
    return Stream.of(
        Arguments.of(BASE_URL, "http://user:" + SECRET + "#tail@gateway:1", MASKED),
        Arguments.of(KEYCLOAK_URL, "//user:" + SECRET + "@gateway:8080", MASKED));
  }

  static Stream<Arguments> addressesWithoutTheSlashesAfterTheScheme() {
    return Stream.of(
        Arguments.of(BASE_URL, "https:/user:" + SECRET, MASKED),
        Arguments.of(BASE_URL, "https:alice:" + SECRET, MASKED),
        Arguments.of(BASE_URL, " https:/user:" + SECRET, MASKED),
        Arguments.of(BASE_URL, "//user:" + SECRET, MASKED),
        Arguments.of(BASE_URL, "user:" + SECRET, MASKED));
  }

  /** Every address setting with every value that no address has. */
  static Stream<Arguments> valuesOfAddressSettings() {
    final var settings =
        List.of(REST, GRPC, "camunda.clients.query.rest-address", BASE_URL, KEYCLOAK_URL);
    final var values =
        List.of("/api/access-token/" + SECRET, "api/" + SECRET, SECRET, "gateway:8080/" + SECRET);
    return settings.stream()
        .flatMap(setting -> values.stream().map(value -> Arguments.of(setting, value)));
  }

  /** A value that a setting of the type of an address cannot take is not bound, so not printed. */
  private static String describeUnlessItCannotBeBound(final ConfigurableEnvironment environment) {
    try {
      return EffectiveConfigListener.describe(environment);
    } catch (final BindException e) {
      return "";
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
}
