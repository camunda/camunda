/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import io.camunda.client.spring.properties.CamundaClientJobWorkerProperties;
import io.camunda.client.spring.properties.CamundaClientProperties;
import io.camunda.client.spring.properties.CamundaClientWorkerProperties;
import io.camunda.client.spring.properties.MultiCamundaClientPropertiesResolver;
import java.beans.PropertyDescriptor;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.DataObjectPropertyName;
import org.springframework.context.ApplicationListener;
import org.springframework.core.ResolvableType;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Profiles;
import org.springframework.util.unit.DataSize;

/**
 * Logs the effective load tester and client configuration as one line at startup, so that it can be
 * compared across load test runs.
 *
 * <p>The settings are not looked up by name in the environment: the properties of the load tester
 * and of the client are bound the way the application binds them, and every setting of the bound
 * objects is printed. A new setting therefore needs no change here, and every spelling of it, its
 * legacy names, environment variables and placeholders give the value the application uses, under
 * its name in kebab case. The settings of a named client under {@code camunda.clients.<name>} are
 * printed when they differ from the shared {@code camunda.client} ones.
 *
 * <p>What is printed is decided by the type of a setting, never by its value, so that a credential
 * is not printed because it was not recognised:
 *
 * <ul>
 *   <li>Only settings of a plain type are printed: text, numbers, booleans, enums, durations,
 *       sizes, URIs and lists of these. Any other type, such as a map of text, is not.
 *   <li>All sections of the load tester are printed. Of the sections of the client, only those in
 *       {@link #CLIENT_SECTIONS} are, so a credential section that a release of the client adds is
 *       hidden until somebody lists it. The authentication method is the one setting of the
 *       sections {@code auth}, {@code mtls}, {@code cloud}, {@code cluster-variables} and {@code
 *       deployment} that is printed.
 *   <li>A setting of the client that holds free text, which is text, an address or a list of these,
 *       is printed only when it is in {@link #CLIENT_TEXT_SETTINGS}. The client is not part of the
 *       load tester, so a text setting that a release of it adds, which could hold a credential, is
 *       hidden until somebody lists it. Settings of any other type, such as numbers, durations and
 *       booleans, are printed without being listed.
 *   <li>The settings in {@link #HIDDEN_SETTINGS} are not printed, as they hold a credential and do
 *       not sit in a section of their own.
 * </ul>
 *
 * <p>The test {@code EffectiveConfigListenerCredentialsTest} fails when a setting that looks like a
 * credential is printed, when a free text setting of the load tester is printed that nobody listed
 * there, or when a setting is not printed that is not known to be hidden on purpose, so a
 * credential that is added is hidden before it is released.
 *
 * <p>The value of an address, which is a setting whose name ends in {@code address}, {@code url},
 * {@code uri} or {@code endpoint}, or a value that is not plain text, is printed as scheme, host
 * and port, and any other value only when it is plain text, so no value can put a line break in the
 * log. A credential written into a setting that is printed is printed like any other value.
 *
 * <p>In the starter, the settings of {@code load-tester.worker} are not printed, and in the worker
 * those of {@code load-tester.starter}, as the other side does not read them.
 *
 * <p>It runs when the application is prepared, before any bean is created: the starter and the
 * worker wait for the cluster while their beans are created, so a later event would never be
 * published for an application that cannot connect.
 */
@NullMarked
public class EffectiveConfigListener implements ApplicationListener<ApplicationPreparedEvent> {

  /**
   * The settings of the load tester that hold a credential and sit in a section that is printed, by
   * their path from the properties object that is bound, in kebab case.
   */
  static final Set<String> HIDDEN_SETTINGS =
      Set.of("optimize.client-id", "optimize.client-secret", "optimize.audience");

  /**
   * The sections of the client that are printed. The other sections of the client are not printed,
   * and neither is a section that a release of the client adds.
   */
  static final Set<Class<?>> CLIENT_SECTIONS =
      Set.of(CamundaClientWorkerProperties.class, CamundaClientJobWorkerProperties.class);

  /**
   * The settings of the client that hold free text and are printed, by the class that has them and
   * their property name. Any other setting of the client that holds free text is not printed, such
   * as the path of the certificate authority, which locates a credential.
   */
  static final Map<Class<?>, Set<String>> CLIENT_TEXT_SETTINGS =
      Map.of(
          CamundaClientProperties.class,
          Set.of("grpcAddress", "restAddress", "overrideAuthority", "tenantId", "physicalTenantId"),
          CamundaClientJobWorkerProperties.class,
          Set.of("type", "name", "fetchVariables", "tenantIds"));

  /**
   * The durations of the client that its builder cuts to whole milliseconds, by their path. They
   * are printed as cut, so a connect timeout of half a millisecond is {@code 0ms}, which disables
   * it.
   */
  private static final Set<String> CLIENT_DURATIONS_IN_MILLIS =
      Set.of(
          "keep-alive",
          "connect-timeout",
          "message-time-to-live",
          "request-timeout",
          "request-timeout-offset",
          "worker.defaults.timeout",
          "worker.defaults.poll-interval");

  private static final Logger LOGGER = LoggerFactory.getLogger(EffectiveConfigListener.class);

  private static final String LOAD_TESTER = "load-tester";
  private static final String CLIENT = "camunda.client";
  private static final String CLIENTS = "camunda.clients";
  private static final String STARTER = "starter";
  private static final String WORKER = "worker";
  private static final List<String> ADDRESS_SUFFIXES = List.of("address", "url", "uri", "endpoint");
  private static final Set<Class<?>> PLAIN_TYPES =
      Set.of(
          CharSequence.class,
          Number.class,
          Boolean.class,
          Duration.class,
          DataSize.class,
          URI.class);

  /**
   * The text that is printed as it is: letters, digits and a few separators. It has no line break
   * and no colon or at sign, so the user information of an address does not pass for it.
   */
  private static final Pattern PLAIN = Pattern.compile("[\\p{L}\\p{N} ._/,<>-]*");

  private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._-]+");
  private static final Pattern WORD_BOUNDARY = Pattern.compile("([a-z0-9])([A-Z])");
  private static final int MAX_PORT = 65_535;
  private static final String MASKED = "****";
  private static final String ENTRY_SEPARATOR = ", ";
  private static final String UNSET = "<unset>";

  /** Stands for the value of a setting whose getter threw, which is printed masked. */
  private static final Object UNREADABLE = new Object();

  /**
   * Logs the effective configuration. A configuration that cannot be described does not stop the
   * application: it is logged as a warning with the type of the error only, as the message of the
   * error could hold the value of a setting.
   */
  @Override
  public void onApplicationEvent(final ApplicationPreparedEvent event) {
    try {
      log(describe(event.getApplicationContext().getEnvironment()));
    } catch (final Exception e) {
      logFailure(e.getClass().getName());
    }
  }

  /** Logs that the configuration could not be described, and of which type the error was. */
  void logFailure(final String errorType) {
    LOGGER.warn("Could not describe the effective configuration: {}", errorType);
  }

  /** Logs the description as the one line that holds the configuration. */
  void log(final String description) {
    LOGGER.info("Effective config: {}", description);
  }

  /**
   * Describes the configuration of the environment as {@code key=value} entries, sorted by key and
   * separated by a comma. The keys of the load tester start with {@code load-tester.}, those of the
   * shared client with {@code camunda.client.} and those of a named client with {@code
   * camunda.clients.<name>.}.
   *
   * @param environment the environment of the application that is prepared
   * @return the entries on one line, without any line break
   */
  static String describe(final ConfigurableEnvironment environment) {
    final var binder = Binder.get(environment);
    final var entries = new TreeMap<String, String>();

    final var loadTester = new LoadTesterProperties();
    binder.bind(LOAD_TESTER, Bindable.ofInstance(loadTester));
    final var notRead = sectionNotRead(environment);
    printed(loadTester)
        .forEach(
            (name, value) -> {
              if (notRead.stream().noneMatch(name::startsWith)) {
                entries.put(LOAD_TESTER + "." + name, value);
              }
            });

    final var client = new CamundaClientProperties();
    binder.bind(CLIENT, Bindable.ofInstance(client));
    normalizePhysicalTenantId(client);
    final var maskedNames = new HashMap<String, String>();
    final var shared = settingsOfClient(client, maskedNames);
    shared.printed().forEach((name, value) -> entries.put(CLIENT + "." + name, value));
    describeNamedClients(environment, binder, shared, maskedNames, entries);

    return entries.entrySet().stream()
        .map(entry -> entry.getKey() + "=" + maskedWhenItHoldsTheEntrySeparator(entry.getValue()))
        .collect(Collectors.joining(ENTRY_SEPARATOR));
  }

  /** The section of the load tester that the application does not read, by profile. */
  private static Optional<String> sectionNotRead(final ConfigurableEnvironment environment) {
    final var starter = environment.acceptsProfiles(Profiles.of(STARTER));
    final var worker = environment.acceptsProfiles(Profiles.of(WORKER));
    if (starter && !worker) {
      return Optional.of(WORKER + ".");
    }
    return worker && !starter ? Optional.of(STARTER + ".") : Optional.empty();
  }

  /**
   * The settings of the named clients that differ from the shared ones, and which of them is the
   * primary one. A setting differs when its value does, even if the difference is in a part that is
   * not printed, such as the path of an address. A shared setting that a named client clears is
   * {@code <unset>} for it. A client that is configured without a name is not named.
   */
  private static void describeNamedClients(
      final ConfigurableEnvironment environment,
      final Binder binder,
      final ClientSettings shared,
      final Map<String, String> maskedNames,
      final Map<String, String> entries) {
    final var named = binder.bind(CLIENTS, Bindable.mapOf(String.class, Object.class));
    if (!named.isBound()) {
      return;
    }
    final var clients = MultiCamundaClientPropertiesResolver.resolve(environment);
    final var primary = clients.getPrimaryClientName().orElse(null);
    new TreeMap<>(clients.getClients())
        .forEach(
            (name, properties) -> {
              final var prefix = CLIENTS + "." + name + ".";
              entries.put(prefix + "primary", String.valueOf(name.equals(primary)));
              final var own = settingsOfClient(properties, maskedNames);
              own.printed()
                  .forEach(
                      (setting, text) -> {
                        if (!Objects.equals(
                            own.values().get(setting), shared.values().get(setting))) {
                          entries.put(prefix + setting, text);
                        }
                      });
              shared.printed().keySet().stream()
                  .filter(setting -> !own.printed().containsKey(setting))
                  .forEach(setting -> entries.put(prefix + setting, UNSET));
            });
  }

  /**
   * Applies to the physical tenant id of the shared client what the client resolver applies to the
   * one of each client, so that it is printed as the application uses it: a blank one is not set,
   * and any other is trimmed.
   */
  private static void normalizePhysicalTenantId(final CamundaClientProperties client) {
    final var tenantId = client.getPhysicalTenantId();
    if (tenantId != null) {
      final var trimmed = tenantId.trim();
      client.setPhysicalTenantId(trimmed.isEmpty() ? null : trimmed);
    }
  }

  /**
   * The settings of a client that are printed. The authentication method is added to them, as it is
   * the one setting of the sections that are not printed that is.
   */
  private static ClientSettings settingsOfClient(
      final CamundaClientProperties client, final Map<String, String> maskedNames) {
    final var values = new TreeMap<String, @Nullable Object>(walk(client, maskedNames).printed());
    for (final var name : CLIENT_DURATIONS_IN_MILLIS) {
      if (values.get(name) instanceof final Duration duration) {
        values.put(name, inWholeMillis(duration));
      }
    }
    Optional.ofNullable(client.getAuth().getMethod())
        .ifPresent(method -> values.put("auth.method", method));
    return new ClientSettings(rendered(values), values);
  }

  /**
   * The duration as the client builder uses it, cut to whole milliseconds. A duration too long for
   * that is left as it is, as the client rejects it when it starts.
   */
  private static Duration inWholeMillis(final Duration duration) {
    try {
      return Duration.ofMillis(duration.toMillis());
    } catch (final ArithmeticException tooLong) {
      return duration;
    }
  }

  /** The settings of a properties object that are printed, by path, with the value as printed. */
  static Map<String, String> printed(final Object properties) {
    return rendered(walk(properties).printed());
  }

  private static Map<String, String> rendered(final Map<String, @Nullable Object> values) {
    final var settings = new TreeMap<String, String>();
    values.forEach(
        (name, value) -> render(name, value).ifPresent(text -> settings.put(name, text)));
    return settings;
  }

  /**
   * The settings of a properties object by path: the ones that are printed, with their value, the
   * ones among them that hold free text, and the ones that are not printed, whether they are
   * hidden, have a type that is not printed or hold free text that nobody listed.
   */
  static Settings walk(final Object properties) {
    return walk(properties, new HashMap<>());
  }

  /**
   * As {@link #walk(Object)}, with the keys that the entries of a map get when their name is not
   * printed kept in {@code maskedNames}, by name, so that clients that share it agree on them.
   */
  static Settings walk(final Object properties, final Map<String, String> maskedNames) {
    final var settings = new Settings(new TreeMap<>(), new TreeSet<>(), new TreeSet<>());
    walk(properties, "", settings, maskedNames);
    return settings;
  }

  /**
   * Adds the settings of the bean to the result, and those of its sections, which are the
   * properties of a type that {@link #isSection} accepts and the entries of a map of such a type,
   * named after their key.
   */
  private static void walk(
      final Object bean,
      final String path,
      final Settings settings,
      final Map<String, String> maskedNames) {
    for (final var property : BeanUtils.getPropertyDescriptors(bean.getClass())) {
      final var getter = property.getReadMethod();
      if (getter == null || getter.getDeclaringClass() == Object.class) {
        continue;
      }
      final var name = path + DataObjectPropertyName.toDashedForm(property.getName());
      final var type = ResolvableType.forMethodReturnType(getter);
      if (HIDDEN_SETTINGS.contains(name)) {
        settings.notPrinted().add(name);
      } else if (isPlain(type)) {
        final var freeText = isFreeText(type);
        if (freeText && !isOwned(getter.getDeclaringClass()) && !isListed(getter, property)) {
          settings.notPrinted().add(name);
          continue;
        }
        settings.printed().put(name, read(bean, getter));
        if (freeText) {
          settings.freeText().add(name);
        }
      } else if (isSection(type.resolve())) {
        Optional.ofNullable(read(bean, getter))
            .ifPresent(section -> walk(section, name + ".", settings, maskedNames));
      } else if (isSection(type.asMap().getGeneric(1).resolve())
          && read(bean, getter) instanceof final Map<?, ?> sections) {
        walkEntries(sections, name, settings, maskedNames);
      } else {
        settings.notPrinted().add(name);
      }
    }
  }

  /** Whether a setting of this type is printed: a plain type, or a collection of one. */
  private static boolean isPlain(final ResolvableType type) {
    final var raw = type.resolve(Object.class);
    if (Collection.class.isAssignableFrom(raw)) {
      final var element = type.asCollection().getGeneric(0).resolve();
      return element != null && isPlainClass(element);
    }
    return isPlainClass(raw);
  }

  private static boolean isPlainClass(final Class<?> type) {
    return type.isPrimitive()
        || type.isEnum()
        || PLAIN_TYPES.stream().anyMatch(plain -> plain.isAssignableFrom(type));
  }

  /**
   * Whether a setting of this type holds free text: text, an address or a list of these. This is
   * where a credential can be written, unlike a number, a duration, a size, a boolean or an enum.
   */
  private static boolean isFreeText(final ResolvableType type) {
    final var raw = type.resolve(Object.class);
    final var value =
        Collection.class.isAssignableFrom(raw) ? type.asCollection().getGeneric(0).resolve() : raw;
    return value != null
        && (CharSequence.class.isAssignableFrom(value) || URI.class.isAssignableFrom(value));
  }

  /** Whether the setting is one of the client in {@link #CLIENT_TEXT_SETTINGS}. */
  private static boolean isListed(final Method getter, final PropertyDescriptor property) {
    return CLIENT_TEXT_SETTINGS
        .getOrDefault(getter.getDeclaringClass(), Set.of())
        .contains(property.getName());
  }

  /** Whether the load tester owns the class, as opposed to a class of the client. */
  private static boolean isOwned(final Class<?> type) {
    return type.getPackageName().equals(LoadTesterProperties.class.getPackageName());
  }

  /**
   * Whether a type holds settings that are walked into: a class of the load tester, or one of the
   * client in {@link #CLIENT_SECTIONS}. This is what keeps the sections of the client that are not
   * listed from being printed.
   */
  private static boolean isSection(final @Nullable Class<?> type) {
    return type != null && !type.isEnum() && (isOwned(type) || CLIENT_SECTIONS.contains(type));
  }

  /**
   * The value of a setting, or {@link #UNREADABLE} when its getter throws, as the getter of a
   * derived setting can fail on a value that is not valid.
   */
  private static @Nullable Object read(final Object bean, final Method getter) {
    try {
      return getter.invoke(bean);
    } catch (final ReflectiveOperationException | RuntimeException e) {
      return UNREADABLE;
    }
  }

  /**
   * The value as it is printed, or empty when the setting is not set. A list is printed as its
   * entries separated by a comma, or masked as a whole when an entry has a comma of its own, as the
   * entries could not be told apart.
   */
  private static Optional<String> render(final String name, final @Nullable Object value) {
    if (value == null) {
      return Optional.empty();
    }
    if (value == UNREADABLE) {
      return Optional.of(MASKED);
    }
    if (value instanceof final Collection<?> entries) {
      return Optional.of(
          entries.stream().anyMatch(entry -> String.valueOf(entry).contains(","))
              ? MASKED
              : entries.stream()
                  .map(entry -> render(name, entry).orElse(""))
                  .collect(Collectors.joining(",")));
    }
    return Optional.of(
        switch (value) {
          case final Enum<?> constant -> kebab(constant.name());
          case final Duration duration -> compact(duration);
          case final Double number ->
              Double.isFinite(number) ? plain(BigDecimal.valueOf(number)) : number.toString();
          case final Float number ->
              Float.isFinite(number) ? plain(new BigDecimal(number.toString())) : number.toString();
          case final URI uri -> addressWithoutCredentials(uri.toString());
          case final CharSequence text -> text(name, text.toString());
          default -> String.valueOf(value);
        });
  }

  /**
   * Text that is printed as it is when it is plain, and as an address otherwise. The setting of an
   * address is printed as one even when its value is plain.
   */
  private static String text(final String name, final String value) {
    final var last = name.substring(name.lastIndexOf('.') + 1);
    if (ADDRESS_SUFFIXES.stream().anyMatch(last::endsWith) || !PLAIN.matcher(value).matches()) {
      return addressWithoutCredentials(value);
    }
    return value;
  }

  private static String maskedWhenItHoldsTheEntrySeparator(final String value) {
    return value.contains(ENTRY_SEPARATOR) ? MASKED : value;
  }

  /** The number without an exponent and without trailing zeros, such as {@code 0.0001}. */
  private static String plain(final BigDecimal number) {
    return number.stripTrailingZeros().toPlainString();
  }

  /**
   * The duration in the largest unit that holds it in whole numbers, such as {@code 90s}, {@code
   * 2h} or {@code 0ms}. A duration with a fraction of a millisecond is printed in its ISO form, as
   * the unit would round it.
   */
  private static String compact(final Duration duration) {
    if (duration.getNano() % 1_000_000 != 0) {
      return duration.toString();
    }
    final var millis = duration.toMillis();
    if (millis != 0 && millis % 3_600_000 == 0) {
      return millis / 3_600_000 + "h";
    }
    if (millis != 0 && millis % 60_000 == 0) {
      return millis / 60_000 + "m";
    }
    if (millis != 0 && millis % 1_000 == 0) {
      return millis / 1_000 + "s";
    }
    return millis + "ms";
  }

  /** The name of an enum constant in kebab case, as it is written in a property. */
  private static String kebab(final String name) {
    return WORD_BOUNDARY
        .matcher(name)
        .replaceAll("$1-$2")
        .replace('_', '-')
        .toLowerCase(Locale.ROOT);
  }

  /**
   * Walks the entries of a map of sections, such as the worker overrides, whose names are free
   * text, in the order of their names. A name that is not made of letters, digits, dots, dashes and
   * underscores is not printed, as it could break the line: the entry is named {@code ****}, {@code
   * ****2}, {@code ****3} and so on instead, in the order in which {@code maskedNames} first sees
   * the names. Two names never get the same key, and a name gets the same key in every client that
   * shares {@code maskedNames}, so that an inherited entry is not taken for an overridden one.
   */
  private static void walkEntries(
      final Map<?, ?> sections,
      final String path,
      final Settings settings,
      final Map<String, String> maskedNames) {
    final var byName = new TreeMap<String, Object>();
    sections.forEach(
        (name, section) -> {
          if (section != null) {
            byName.put(String.valueOf(name), section);
          }
        });
    byName.forEach(
        (name, section) ->
            walk(section, path + "." + key(name, maskedNames) + ".", settings, maskedNames));
  }

  private static String key(final String name, final Map<String, String> maskedNames) {
    if (KEY.matcher(name).matches()) {
      return name;
    }
    final var known = maskedNames.get(name);
    if (known != null) {
      return known;
    }
    final var masked = maskedNames.isEmpty() ? MASKED : MASKED + (maskedNames.size() + 1);
    maskedNames.put(name, masked);
    return masked;
  }

  /**
   * The address as {@code scheme://host[:port]}, with {@code /****} for a path that is not empty or
   * {@code /}, so that the user information, the path and the query are never printed. The value is
   * masked when it is not an address with a scheme and a host, when its port is out of range, or
   * when it has an at sign that is not the one that ends the user information, as such a value
   * could be read differently by a client.
   */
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
   * The settings of a properties object.
   *
   * @param printed the settings that are printed, by path, with their value, which is null when the
   *     setting is not set
   * @param notPrinted the settings that are not printed, by path
   * @param freeText the settings that are printed and hold free text, by path
   */
  record Settings(
      Map<String, @Nullable Object> printed, Set<String> notPrinted, Set<String> freeText) {}

  /**
   * The settings of a client that are printed.
   *
   * @param printed the settings by path, with their value as printed
   * @param values the settings by path, with their value as the client has it, so that two clients
   *     can be told apart by a part of a value that is not printed
   */
  private record ClientSettings(
      Map<String, String> printed, Map<String, @Nullable Object> values) {}
}
