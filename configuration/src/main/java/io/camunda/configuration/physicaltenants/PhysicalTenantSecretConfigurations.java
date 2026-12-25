/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.Secrets;
import io.camunda.configuration.Secrets.AwsSecretsManagerStore;
import io.camunda.configuration.Secrets.AzureKeyVaultStore;
import io.camunda.configuration.Secrets.EnvStore;
import io.camunda.configuration.Secrets.FileStore;
import io.camunda.configuration.Secrets.GcpSecretManagerStore;
import io.camunda.configuration.Secrets.HashiCorpVaultStore;
import io.camunda.configuration.Secrets.InternalConfig;
import io.camunda.configuration.physicaltenants.MapOverlaySpec.MapDescriptor;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;

/**
 * Per-tenant {@link Secrets} resolution: registers the {@code stores.file}, {@code stores.aws},
 * {@code stores.gcp}, {@code stores.env}, {@code stores.azure} and {@code stores.hashicorp-vault}
 * named maps so that {@link PhysicalTenantMapOverlay} deep-merges them per physical tenant (the
 * generic two-bind has a defect that drops unmentioned root entries when a tenant overrides only
 * some map keys).
 */
@NullMarked
final class PhysicalTenantSecretConfigurations {

  static final MapOverlaySpec<Secrets> SPEC =
      new MapOverlaySpec<>(
          "secrets",
          Secrets.class,
          Secrets::new,
          List.of(
              new MapDescriptor<>("stores.file", FileStore.class, s -> s.getStores().getFile()),
              new MapDescriptor<>(
                  "stores.aws", AwsSecretsManagerStore.class, s -> s.getStores().getAws()),
              new MapDescriptor<>(
                  "stores.gcp", GcpSecretManagerStore.class, s -> s.getStores().getGcp()),
              new MapDescriptor<>("stores.env", EnvStore.class, s -> s.getStores().getEnv()),
              new MapDescriptor<>(
                  "stores.azure", AzureKeyVaultStore.class, s -> s.getStores().getAzure()),
              new MapDescriptor<>(
                  "stores.hashicorp-vault",
                  HashiCorpVaultStore.class,
                  s -> s.getStores().getHashicorpVault())),
          MapOverlaySpec.noHook(),
          Camunda::setSecrets);

  private PhysicalTenantSecretConfigurations() {}

  /**
   * Replaces the root's configuration secrets store with the tenant's own, if it configures one.
   * Binding over the root's would keep a root store of another type alongside it.
   */
  static void replaceInternalConfig(
      final Camunda physicalTenant, final String physicalTenantId, final Binder binder) {
    binder
        .bind(
            PhysicalTenantResolver.PHYSICAL_TENANTS_PREFIX
                + "."
                + physicalTenantId
                + ".secrets.internal-config",
            Bindable.of(InternalConfig.class))
        .ifBound(physicalTenant.getSecrets()::setInternalConfig);
  }
}
