/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import io.camunda.authentication.clusteradmin.ClusterAdminBasicAuthProperties;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;

/**
 * Resolves the secret references in the configuration of every physical tenant, and writes their
 * values in place.
 *
 * <p>When the environment holds a reference, this happens as soon as the root {@link Camunda} is
 * bound, so that no other bean can read a reference in place of its value.
 */
public final class ConfigurationSecrets
    implements BeanPostProcessor, BeanFactoryAware, DisposableBean {

  private final Environment environment;
  private final boolean holdsReference;
  private @Nullable ConfigurationSecretStores stores;
  private final ConfigurationReferences references = new ConfigurationReferences();
  private @Nullable PhysicalTenantResolver resolver;
  private volatile @Nullable BeanFactory beanFactory;

  public ConfigurationSecrets(final Environment environment) {
    this.environment = environment;
    holdsReference = holdsReference(environment);
  }

  @Override
  public void setBeanFactory(final BeanFactory beanFactory) {
    this.beanFactory = beanFactory;
  }

  @Override
  public Object postProcessAfterInitialization(final Object bean, final String beanName) {
    if (!holdsReference) {
      return bean;
    }
    if (bean instanceof final Camunda camunda) {
      resolve(camunda);
    } else if (bean instanceof final CamundaSecurityLibraryProperties security) {
      resolveOwnBinding(security, "security.");
    } else if (bean instanceof final ClusterAdminBasicAuthProperties clusterAdmin) {
      resolveOwnBinding(clusterAdmin, "security.cluster-admin.basic.");
      clusterAdmin.validate();
    }
    return bean;
  }

  /**
   * Resolves the configuration of every physical tenant from the given root configuration, unless
   * this already happened, and returns the resolver that holds it.
   */
  public synchronized PhysicalTenantResolver resolve(final Camunda camunda) {
    if (resolver != null) {
      return resolver;
    }
    // the getters of the configuration fall back to legacy properties through this helper
    if (beanFactory != null && beanFactory.containsBean("unifiedConfigurationHelper")) {
      beanFactory.getBean("unifiedConfigurationHelper");
    }
    final var built = new AtomicReference<@Nullable ConfigurationSecretStores>();
    try {
      final var resolved =
          PhysicalTenantResolver.of(
              environment,
              camunda,
              (physicalTenants, root) -> {
                built.set(ConfigurationSecretStores.of(physicalTenants));
                resolve(physicalTenants, root, Objects.requireNonNull(built.get()));
              });
      stores = Objects.requireNonNull(built.get());
      resolver = resolved;
      return resolved;
    } catch (final Throwable e) {
      try {
        CloseHelper.close(built.get());
      } catch (final Throwable closeFailure) {
        e.addSuppressed(closeFailure);
      }
      throw e;
    }
  }

  @Override
  public synchronized void destroy() {
    CloseHelper.close(stores);
  }

  /** The stores that {@link #resolve} read from, once it has. */
  public synchronized ConfigurationSecretStores stores() {
    return Objects.requireNonNull(stores, "The configuration hasn't been resolved yet");
  }

  public ConfigurationReferences references() {
    return references;
  }

  /**
   * The security library and the cluster-admin chain bind parts of {@code camunda.security.*}
   * themselves, for the cluster as a whole, so their copies of the root configuration are resolved
   * with the store of {@code default} too.
   */
  private void resolveOwnBinding(final Object binding, final String prefix) {
    final var camunda =
        beanFactory == null ? null : beanFactory.getBeanProvider(Camunda.class).getIfAvailable();
    if (camunda == null) {
      throw new IllegalStateException(
          "Can't resolve the secret references under camunda.%s without the Camunda configuration"
              .formatted(prefix));
    }
    resolve(camunda);
    final var defaultTenantId = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
    final var defaultStore = stores().forPhysicalTenant(defaultTenantId);
    ConfigurationSecretResolver.resolveInPlace(
        defaultTenantId, binding, prefix, defaultStore, defaultStore);
  }

  private void resolve(
      final Map<String, Camunda> physicalTenants,
      final Camunda root,
      final ConfigurationSecretStores stores) {
    final var defaultTenantId = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
    final var defaultStore = stores.forPhysicalTenant(defaultTenantId);
    if (physicalTenants.get(defaultTenantId) != root) {
      ConfigurationSecretResolver.resolveInPlace(defaultTenantId, root, defaultStore, defaultStore);
    }
    physicalTenants.forEach(
        (tenantId, configuration) ->
            references.put(
                tenantId,
                ConfigurationSecretResolver.resolveInPlace(
                    tenantId, configuration, stores.forPhysicalTenant(tenantId), defaultStore)));
  }

  private static boolean holdsReference(final Environment environment) {
    return environment instanceof final ConfigurableEnvironment configurable
        && configurable.getPropertySources().stream()
            .filter(EnumerablePropertySource.class::isInstance)
            .map(EnumerablePropertySource.class::cast)
            .anyMatch(source -> holdsReference(environment, source));
  }

  private static boolean holdsReference(
      final Environment environment, final EnumerablePropertySource<?> source) {
    for (final var name : source.getPropertyNames()) {
      if (source.getProperty(name) instanceof final CharSequence value
          && isReference(environment, value.toString())) {
        return true;
      }
    }
    return false;
  }

  /** Whether the value is a reference, once its placeholders are resolved where they can be. */
  private static boolean isReference(final Environment environment, final String value) {
    if (ConfigurationSecretReference.isReference(value)) {
      return true;
    }
    if (!value.contains("${")) {
      return false;
    }
    try {
      return ConfigurationSecretReference.isReference(environment.resolvePlaceholders(value));
    } catch (final IllegalArgumentException e) {
      // a circular placeholder, which isn't ours to report
      return false;
    }
  }
}
