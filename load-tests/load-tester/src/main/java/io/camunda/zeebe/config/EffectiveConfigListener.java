/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName.Form;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.IterableConfigurationPropertySource;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;

/**
 * Logs the effective load tester and client configuration as one line at startup, so that it can be
 * compared across load test runs.
 *
 * <p>Every setting that is set under {@code load-tester}, {@code camunda.client} or {@code
 * camunda.clients.<name>} is printed, so a new setting needs no change here. Each is resolved by
 * name with Spring's binder, so every spelling of it (kebab case, camel case, environment variable,
 * placeholders) gives the value the application uses, and is printed once. The settings in the
 * sections listed in {@link #HIDDEN_SECTIONS} are never read, wherever the name has them: they hold
 * credentials. Which section a name has is read from its elements, with every character that
 * binding ignores removed, so it does not depend on how the name is spelled. The value of an
 * address, which is a setting whose name ends in {@code address}, {@code url}, {@code uri} or
 * {@code endpoint}, or a value that is not plain text, is printed as scheme, host and port, and any
 * other value only when it is plain text, so no value can put a line break in the log. A credential
 * written into a setting that is printed is printed like any other value.
 *
 * <p>In the starter, {@code load-tester.starter.max-in-flight-requests} is added, as it is derived
 * from other settings and so never configured.
 *
 * <p>It runs when the application is prepared, before any bean is created: the starter and the
 * worker wait for the cluster while their beans are created, so a later event would never be
 * published for an application that cannot connect.
 */
@NullMarked
public class EffectiveConfigListener implements ApplicationListener<ApplicationPreparedEvent> {

  /**
   * The sections of the settings that hold a credential, or that locate one, written without the
   * characters that binding ignores. A name is hidden when a run of its elements is one of them, so
   * {@code auth}, {@code cluster-variables}, and {@code CLUSTER_VARIABLES} in an environment
   * variable, all are. The authentication method is the one setting of a section that is printed.
   */
  static final Set<String> HIDDEN_SECTIONS =
      Set.of(
          "auth",
          "mtls",
          "cloud",
          "identity",
          "clustervariables",
          "cacertificatepath",
          "deployment",
          "clientid",
          "clientsecret",
          "audience",
          "scope");

  private static final List<String> PRINTED_IN_HIDDEN_SECTION = List.of("auth", "method");

  private static final Logger LOGGER = LoggerFactory.getLogger(EffectiveConfigListener.class);

  private static final String STARTER_PREFIX = "load-tester.starter";
  private static final String STARTER_PROFILE = "starter";
  private static final String EXTRA_BPMN_MODELS = STARTER_PREFIX + ".extra-bpmn-models";
  private static final List<String> ADDRESS_SUFFIXES = List.of("address", "url", "uri", "endpoint");
  private static final String CLIENT = "camundaclient";
  private static final String CLIENTS = "camundaclients";
  private static final String LOAD_TESTER = "loadtester";
  private static final Bindable<String> TEXT = Bindable.of(String.class);
  private static final Bindable<List<String>> TEXTS = Bindable.listOf(String.class);
  private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^a-z0-9]");
  private static final Pattern NAME = Pattern.compile("[a-z0-9.-]+");
  private static final Pattern PLAIN = Pattern.compile("[\\p{L}\\p{N} ._/,-]*");
  private static final int MAX_PORT = 65_535;
  private static final String MASKED = "****";

  @Override
  public void onApplicationEvent(final ApplicationPreparedEvent event) {
    try {
      log(describe(event.getApplicationContext().getEnvironment()));
    } catch (final Exception e) {
      logFailure(e.getClass().getName());
    }
  }

  void logFailure(final String errorType) {
    LOGGER.warn("Could not describe the effective configuration: {}", errorType);
  }

  void log(final String description) {
    LOGGER.info("Effective config: {}", description);
  }

  static String describe(final ConfigurableEnvironment environment) {
    final var binder = Binder.get(environment);
    final var entries = new TreeMap<String, String>();
    settingsOf(environment)
        .forEach(
            (key, setting) ->
                value(binder, setting)
                    .ifPresent(v -> entries.put(setting.name(), printable(setting, v))));
    if (entries.getOrDefault(EXTRA_BPMN_MODELS, "").isEmpty()) {
      extraBpmnModelsOfVariables(environment)
          .ifPresent(models -> entries.put(EXTRA_BPMN_MODELS, models));
    }
    if (environment.acceptsProfiles(Profiles.of(STARTER_PROFILE))) {
      maxInFlightRequests(binder)
          .ifPresent(value -> entries.put(STARTER_PREFIX + ".max-in-flight-requests", value));
    }
    return entries.entrySet().stream()
        .map(entry -> entry.getKey() + "=" + entry.getValue())
        .collect(Collectors.joining(", "));
  }

  /**
   * The settings that are set and are not hidden, by the name without its separators, as the same
   * setting is set under several spellings: {@code rest-address}, {@code restAddress} and {@code
   * REST_ADDRESS} are one.
   */
  private static Map<String, Setting> settingsOf(final ConfigurableEnvironment environment) {
    final var settings = new HashMap<String, Setting>();
    for (final var source : ConfigurationPropertySources.get(environment)) {
      if (source instanceof final IterableConfigurationPropertySource iterable) {
        iterable.stream()
            .map(EffectiveConfigListener::printedSetting)
            .flatMap(Optional::stream)
            .forEach(
                setting ->
                    settings.merge(setting.key(), setting, EffectiveConfigListener::preferred));
      }
    }
    return settings;
  }

  private static Optional<Setting> printedSetting(final ConfigurationPropertyName property) {
    @Nullable ConfigurationPropertyName name = property;
    final var list = property.isLastElementIndexed();
    while (name != null && name.isLastElementIndexed()) {
      name = name.getParent();
    }
    if (name == null) {
      return Optional.empty();
    }
    final var elements = elementsOf(name);
    final var section = sectionOf(elements);
    final var display = canonicalRoot(name.toString());
    if (section.isEmpty() || isHidden(section) || !NAME.matcher(display).matches()) {
      return Optional.empty();
    }
    final var last = elements.get(elements.size() - 1);
    final var address = ADDRESS_SUFFIXES.stream().anyMatch(last::endsWith);
    return Optional.of(new Setting(name, display, String.join("", elements), list, address));
  }

  /** An environment variable gives {@code load.tester}, as it cannot tell a dash from a dot. */
  private static String canonicalRoot(final String name) {
    return name.startsWith("load.tester.") ? "load-tester." + name.substring(12) : name;
  }

  /** The name's elements without the characters that binding ignores. */
  private static List<String> elementsOf(final ConfigurationPropertyName name) {
    final var elements = new ArrayList<String>();
    for (int i = 0; i < name.getNumberOfElements(); i++) {
      final var element = name.getElement(i, Form.UNIFORM).toString().toLowerCase(Locale.ROOT);
      elements.add(NOT_ALPHANUMERIC.matcher(element).replaceAll(""));
    }
    return elements;
  }

  /**
   * The elements below {@code load-tester}, {@code camunda.client} or the name of a client of
   * {@code camunda.clients}, or an empty list when the name is not below one of them. An
   * environment variable gives an element for every underscore, so a root can be one or two
   * elements long.
   */
  private static List<String> sectionOf(final List<String> elements) {
    final var client = elementsBelow(elements, CLIENT);
    if (!client.isEmpty()) {
      return client;
    }
    final var named = elementsBelow(elements, CLIENTS);
    if (named.size() > 1) {
      return named.subList(1, named.size());
    }
    return elementsBelow(elements, LOAD_TESTER);
  }

  private static List<String> elementsBelow(final List<String> elements, final String root) {
    final var prefix = new StringBuilder();
    for (int i = 0; i < elements.size(); i++) {
      prefix.append(elements.get(i));
      if (prefix.toString().equals(root)) {
        return elements.subList(i + 1, elements.size());
      }
      if (!root.startsWith(prefix.toString())) {
        return List.of();
      }
    }
    return List.of();
  }

  private static boolean isHidden(final List<String> section) {
    if (section.equals(PRINTED_IN_HIDDEN_SECTION)) {
      return false;
    }
    for (int from = 0; from < section.size(); from++) {
      final var run = new StringBuilder();
      for (int to = from; to < section.size(); to++) {
        run.append(section.get(to));
        if (HIDDEN_SECTIONS.contains(run.toString())) {
          return true;
        }
      }
    }
    return false;
  }

  /** Of two spellings of a setting, the one with the fewest elements, and then the dashed one. */
  private static Setting preferred(final Setting first, final Setting second) {
    final var chosen =
        Comparator.comparingInt((Setting setting) -> setting.property().getNumberOfElements())
                    .thenComparing(Setting::name)
                    .compare(first, second)
                <= 0
            ? first
            : second;
    return new Setting(
        chosen.property(),
        chosen.name(),
        chosen.key(),
        first.list() || second.list(),
        first.address() || second.address());
  }

  private static Optional<String> value(final Binder binder, final Setting setting) {
    try {
      if (setting.list()) {
        final var entries = binder.bind(setting.property(), TEXTS);
        return entries.isBound() ? Optional.of(joined(entries.get())) : Optional.empty();
      }
      final var text = binder.bind(setting.property(), TEXT);
      return text.isBound() ? Optional.of(text.get()) : Optional.empty();
    } catch (final RuntimeException e) {
      return Optional.of(MASKED);
    }
  }

  private static String joined(final List<String> entries) {
    return entries.stream().anyMatch(entry -> entry.contains(","))
        ? MASKED
        : String.join(",", entries);
  }

  private static String printable(final Setting setting, final String value) {
    if (setting.address() || !PLAIN.matcher(value).matches()) {
      return addressWithoutCredentials(value);
    }
    return value;
  }

  private static String plain(final String value) {
    return PLAIN.matcher(value).matches() ? value : MASKED;
  }

  private static Optional<String> extraBpmnModelsOfVariables(
      final ConfigurableEnvironment environment) {
    final var models =
        StarterProperties.extraBpmnModelsOfVariables(
            name -> Objects.toString(environment.getSystemEnvironment().get(name), null));
    return models.isEmpty() ? Optional.empty() : Optional.of(plain(joined(models)));
  }

  private static Optional<String> maxInFlightRequests(final Binder binder) {
    try {
      final var starter =
          binder.bind(STARTER_PREFIX, StarterProperties.class).orElseGet(StarterProperties::new);
      return Optional.of(String.valueOf(starter.getMaxInFlightRequests()));
    } catch (final RuntimeException ignored) {
      return Optional.empty();
    }
  }

  private static String addressWithoutCredentials(final String value) {
    try {
      final var uri = new URI(value.strip());
      final var userInfoSeparators = uri.getRawUserInfo() == null ? 0 : 1;
      final var misplacedAtSign = value.chars().filter(c -> c == '@').count() != userInfoSeparators;
      final var validPort = uri.getPort() <= MAX_PORT;
      if (!misplacedAtSign && validPort && uri.getScheme() != null && uri.getHost() != null) {
        final var port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
        final var path = Objects.requireNonNullElse(uri.getRawPath(), "");
        return uri.getScheme()
            + "://"
            + uri.getHost()
            + port
            + (path.isEmpty() || path.equals("/") ? path : "/" + MASKED);
      }
    } catch (final URISyntaxException ignored) {
      return MASKED;
    }
    return MASKED;
  }

  /**
   * A setting that is set, as the application binds it.
   *
   * @param property the name to bind, without the index of a list entry
   * @param name the name as printed
   * @param key the name without its separators, the same for every spelling of the setting
   * @param list whether the setting is set as a list, one property for each entry
   * @param address whether the setting is an address, by the end of its name
   */
  private record Setting(
      ConfigurationPropertyName property, String name, String key, boolean list, boolean address) {}
}
