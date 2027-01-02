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
import java.beans.PropertyDescriptor;
import java.lang.reflect.Method;
import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.BeanUtils;
import org.springframework.boot.context.properties.bind.DataObjectPropertyName;
import org.springframework.core.ResolvableType;
import org.springframework.util.unit.DataSize;

/**
 * Finds the settings of a properties object that are printed, by walking its getters, so that a new
 * setting needs no change here.
 *
 * <p>What is printed is decided by the type of a setting, never by its value, so that a credential
 * is not printed because it was not recognised:
 *
 * <ul>
 *   <li>Only settings of a plain type are printed: text, numbers, booleans, enums, durations,
 *       sizes, URIs and lists of these. Any other type, such as a map of text, is not.
 *   <li>All sections of the load tester are printed. Of the sections of the client, only those in
 *       {@link #CLIENT_SECTIONS} are, so a credential section that a release of the client adds is
 *       hidden until somebody lists it.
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
 */
@NullMarked
final class SettingsWalker {

  /**
   * The settings of the load tester that hold a credential and sit in a section that is printed, by
   * their path from the properties object that is walked, in kebab case.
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

  private static final Set<Class<?>> PLAIN_TYPES =
      Set.of(
          CharSequence.class,
          Number.class,
          Boolean.class,
          Duration.class,
          DataSize.class,
          URI.class);

  private final Settings settings = new Settings();
  private final MaskedNames maskedNames;

  private SettingsWalker(final MaskedNames maskedNames) {
    this.maskedNames = maskedNames;
  }

  static Settings walk(final Object properties) {
    return walk(properties, new MaskedNames());
  }

  /**
   * Walks the properties with the keys that the entries of a map get when their name is not printed
   * kept in {@code maskedNames}, so that clients that share it agree on them.
   */
  static Settings walk(final Object properties, final MaskedNames maskedNames) {
    final var walker = new SettingsWalker(maskedNames);
    walker.walkBean(properties, "");
    return walker.settings;
  }

  /**
   * Adds the settings of the bean to the result, and those of its sections, which are the
   * properties of a type that {@link #isSection} accepts and the entries of a map of such a type,
   * named after their key.
   */
  private void walkBean(final Object bean, final String path) {
    for (final var property : BeanUtils.getPropertyDescriptors(bean.getClass())) {
      final var getter = property.getReadMethod();
      if (getter != null && getter.getDeclaringClass() != Object.class) {
        walkProperty(bean, property, getter, path);
      }
    }
  }

  private void walkProperty(
      final Object bean,
      final PropertyDescriptor property,
      final Method getter,
      final String path) {
    final var name = path + DataObjectPropertyName.toDashedForm(property.getName());
    final var type = ResolvableType.forMethodReturnType(getter);
    if (HIDDEN_SETTINGS.contains(name)) {
      settings.hide(name);
    } else if (isPlain(type)) {
      printOrHide(bean, property, getter, name, type);
    } else if (isSection(type.resolve())) {
      Optional.ofNullable(read(bean, getter)).ifPresent(section -> walkBean(section, name + "."));
    } else if (isSection(mapValueType(type)) && read(bean, getter) instanceof final Map<?, ?> map) {
      walkEntries(map, name);
    } else {
      settings.hide(name);
    }
  }

  private void printOrHide(
      final Object bean,
      final PropertyDescriptor property,
      final Method getter,
      final String name,
      final ResolvableType type) {
    final var holdsFreeText = isFreeText(type);
    if (holdsFreeText && !isOwned(getter.getDeclaringClass()) && !isListed(getter, property)) {
      settings.hide(name);
    } else {
      settings.print(name, read(bean, getter), holdsFreeText);
    }
  }

  /** Walks the entries of a map of sections in the order of their names. */
  private void walkEntries(final Map<?, ?> sections, final String path) {
    final var sectionsByName = new TreeMap<String, Object>();
    sections.forEach(
        (name, section) -> {
          if (section != null) {
            sectionsByName.put(String.valueOf(name), section);
          }
        });
    sectionsByName.forEach(
        (name, section) -> walkBean(section, path + "." + maskedNames.keyOf(name) + "."));
  }

  /** Whether a setting of this type is printed: a plain type, or a collection of one. */
  private static boolean isPlain(final ResolvableType type) {
    final var valueType = valueType(type);
    return valueType != null
        && (valueType.isPrimitive()
            || valueType.isEnum()
            || PLAIN_TYPES.stream().anyMatch(plain -> plain.isAssignableFrom(valueType)));
  }

  /**
   * Whether a setting of this type holds free text: text, an address or a list of these. This is
   * where a credential can be written, unlike a number, a duration, a size, a boolean or an enum.
   */
  private static boolean isFreeText(final ResolvableType type) {
    final var valueType = valueType(type);
    return valueType != null
        && (CharSequence.class.isAssignableFrom(valueType)
            || URI.class.isAssignableFrom(valueType));
  }

  /** The type of the setting, or of the entries of it when it is a collection. */
  private static @Nullable Class<?> valueType(final ResolvableType type) {
    final var raw = type.resolve(Object.class);
    return Collection.class.isAssignableFrom(raw)
        ? type.asCollection().getGeneric(0).resolve()
        : raw;
  }

  private static @Nullable Class<?> mapValueType(final ResolvableType type) {
    return type.asMap().getGeneric(1).resolve();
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
   * The value of a setting, or {@link Settings#UNREADABLE} when its getter throws, as the getter of
   * a derived setting can fail on a value that is not valid.
   */
  private static @Nullable Object read(final Object bean, final Method getter) {
    try {
      return getter.invoke(bean);
    } catch (final ReflectiveOperationException | RuntimeException e) {
      return Settings.UNREADABLE;
    }
  }
}
