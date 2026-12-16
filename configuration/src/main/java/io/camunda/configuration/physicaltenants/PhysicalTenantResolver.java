/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.spring.utils.InvalidPhysicalTenantIdException;
import io.camunda.spring.utils.PhysicalTenantAuthConfigurations;
import io.camunda.spring.utils.PhysicalTenantConfigUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.core.env.Environment;

/**
 * Eagerly resolves a {@link Camunda} configuration per discovered physical tenant.
 *
 * <p>Each tenant {@code Camunda} is produced by:
 *
 * <ol>
 *   <li>creating a fresh {@link Camunda} instance,
 *   <li>binding {@code camunda.*} into it (so non-overridden values match the root resolution),
 *   <li>binding {@code camunda.physical-tenants.<tenantId>.*} into it (so tenant-specific keys
 *       override the seeded values).
 * </ol>
 *
 * <p>Legacy property fallback for non-overridden properties is preserved: it lives in the existing
 * {@code Camunda} getters via {@code UnifiedConfigurationHelper}, which reads from the global
 * environment at getter-call time. Because step 2 produces the same field state as the root binding
 * for any property the tenant did not override, those getters resolve legacy properties exactly as
 * they would on the root {@code Camunda}.
 *
 * <p>If no {@value io.camunda.cluster.PhysicalTenantIds#DEFAULT_PHYSICAL_TENANT_ID} tenant is
 * declared under {@code camunda.physical-tenants.*}, an entry under that key is synthesized from
 * the root configuration so that consumers can always address the root configuration as a tenant.
 * An explicit {@code default} declaration is honored as-is.
 */
public final class PhysicalTenantResolver implements PhysicalTenantIds {

  static final int MAX_TENANT_ID_LENGTH = PhysicalTenantConfigUtil.MAX_TENANT_ID_LENGTH;
  static final String PHYSICAL_TENANTS_PREFIX = Camunda.PREFIX + ".physical-tenants";

  /**
   * Cross-tenant rules run at the end of {@link #of(Environment, Camunda, ReferenceResolution)}, on
   * the resolved secret references, so a multi-tenant deployment that would write into a shared or
   * incompatible secondary storage fails fast at boot. There is intentionally no opt-out toggle —
   * hard isolation between physical tenants is the point.
   *
   * <p>Running them last is load-bearing for {@link GenericExporterIsolationValidation}, which
   * compares each tenant's <em>narrowed</em> exporter map: moving this call above {@link
   * PhysicalTenantExporterConfigurations#narrowToAssigned} would make every unassigned root catalog
   * entry look like a cross-tenant collision.
   */
  private static final List<CrossTenantValidation> CROSS_TENANT_VALIDATIONS =
      List.of(
          new SecondaryStorageIsolationValidation(),
          new RetentionPolicyIsolationValidation(),
          new GenericExporterIsolationValidation(),
          new SecondaryStorageTypeHomogeneityValidation(),
          new DocumentStoreIsolationValidation(),
          new PrimaryStorageBackupIsolationValidation(),
          new SnapshotRepositoryIsolationValidation(),
          new ArchiverlessSecondaryStorageValidation(),
          new HubBaseUrlValidation(),
          new HubTargetValidation(),
          new HubFanoutValidation());

  /** Rules for the secret stores, which run before a store resolves any secret reference. */
  private static final List<CrossTenantValidation> SECRET_STORE_VALIDATIONS =
      List.of(new EnvSecretStoreSaasValidation(), new EnvSecretStoreIsolationValidation());

  private final Map<String, Camunda> resolved;

  private PhysicalTenantResolver(final Map<String, Camunda> resolved) {
    this.resolved = Collections.unmodifiableMap(resolved);
  }

  @Override
  public Set<String> known() {
    return resolved.keySet();
  }

  /** Like {@link #of(Environment, Camunda, ReferenceResolution)}, leaving any references as is. */
  public static PhysicalTenantResolver of(final Environment environment, final Camunda camunda) {
    return of(environment, camunda, (physicalTenants, root) -> {});
  }

  /**
   * Resolves the configuration of every physical tenant, and lets the given resolution replace the
   * secret references in it once they are validated, before the tenants are compared with each
   * other.
   */
  public static PhysicalTenantResolver of(
      final Environment environment,
      final Camunda camunda,
      final ReferenceResolution referenceResolution) {
    final Set<String> physicalTenantIds = discover(environment);
    PhysicalTenantOverridePolicyValidation.validate(environment);
    PhysicalTenantRequiredOverrideValidation.validate(environment);
    PhysicalTenantAssignedProvidersValidation.validate(environment);
    PhysicalTenantOidcClientSecretValidation.validate(environment);
    PhysicalTenantDocumentAssignedValidation.validateRootAssignedAbsent(environment);
    PhysicalTenantExporterAssignedValidation.validateRootAssignedAbsent(environment);
    final Map<String, Camunda> resolvedPhysicalTenants = new LinkedHashMap<>();
    final Binder binder = Binder.get(environment);
    for (final String physicalTenantId : physicalTenantIds) {
      final Camunda physicalTenant = new Camunda();
      binder.bind(Camunda.PREFIX, Bindable.ofInstance(physicalTenant));
      binder.bind(
          PHYSICAL_TENANTS_PREFIX + "." + physicalTenantId, Bindable.ofInstance(physicalTenant));
      // The two binds above leave typed-POJO maps (document stores, secret stores) with the
      // MapBinder defect: a partial PT override drops the entry's root fields. Recompute every
      // registered map config with the merge-aware overlay engine. The named OIDC providers are
      // merged with the rest of the authentication below.
      PhysicalTenantMapOverlays.apply(physicalTenant, physicalTenantId, environment);
      PhysicalTenantSecretConfigurations.replaceInternalConfig(
          physicalTenant, physicalTenantId, binder);
      // Exporter entries have the same defect but raw Map<String, Object> args that the typed
      // overlay engine cannot merge — recompute them with the dedicated exporter step (ADR-0008).
      PhysicalTenantExporterConfigurations.apply(
          camunda, physicalTenant, physicalTenantId, environment);
      // PhysicalTenantAuthConfigurations also resolves the authentication for the security filter
      // chains. Using it here keeps the broker, the gateways and the chains on one resolution,
      // including the merge of the named OIDC providers and the narrowing to providers.assigned.
      physicalTenant
          .getSecurity()
          .setAuthentication(
              PhysicalTenantAuthConfigurations.forPhysicalTenant(physicalTenantId, environment));
      resolvedPhysicalTenants.put(physicalTenantId, physicalTenant);
    }
    if (!resolvedPhysicalTenants.containsKey(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)) {
      resolvedPhysicalTenants.put(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, camunda);
    }

    PhysicalTenantExporterAssignedValidation.validate(
        environment, resolvedPhysicalTenants, physicalTenantIds);
    resolvedPhysicalTenants.forEach(
        (physicalTenantId, physicalTenantCfg) -> {
          PhysicalTenantExporterConfigurations.narrowToAssigned(
              physicalTenantCfg, physicalTenantId, environment);
        });

    final var defaultTenant =
        resolvedPhysicalTenants.get(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    resolvedPhysicalTenants.forEach(
        (physicalTenantId, physicalTenantCfg) ->
            ConfigurationSecretReferenceValidation.validate(
                physicalTenantId, physicalTenantCfg, physicalTenantCfg));
    if (defaultTenant != camunda) {
      // the root configuration is still read for the default tenant, next to its own declaration
      ConfigurationSecretReferenceValidation.validate(
          PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, camunda, defaultTenant);
    }
    LiteralCredentialValidation.validate(
        environment,
        camunda,
        resolvedPhysicalTenants,
        camunda.getSecrets().isRejectLiteralCredentials());
    SECRET_STORE_VALIDATIONS.forEach(v -> v.validate(resolvedPhysicalTenants));
    referenceResolution.resolve(Collections.unmodifiableMap(resolvedPhysicalTenants), camunda);

    // must stay below the narrowing above: GenericExporterIsolationValidation compares the tenants'
    // narrowed exporter maps
    CROSS_TENANT_VALIDATIONS.forEach(v -> v.validate(resolvedPhysicalTenants));
    PhysicalTenantDocumentAssignedValidation.validate(
        environment, resolvedPhysicalTenants, physicalTenantIds);
    return new PhysicalTenantResolver(resolvedPhysicalTenants);
  }

  /**
   * Whether the given tenant's own value of a property is read: a property that can't be overridden
   * per tenant is only read from the root configuration.
   *
   * @param property relative to {@code camunda.}, such as {@code license.key}
   */
  public static boolean isReadFromTenant(final String physicalTenantId, final String property) {
    return PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID.equals(physicalTenantId)
        || !PhysicalTenantOverridePolicyValidation.isNonOverridable(
            ConfigurationPropertyName.adapt(property, '.'));
  }

  public Map<String, Camunda> getAll() {
    return resolved;
  }

  public <T> Map<String, T> mapValues(final Function<Camunda, T> mapper) {
    final Map<String, T> out = new LinkedHashMap<>();
    resolved.forEach(
        (physicalTenantId, camunda) -> out.put(physicalTenantId, mapper.apply(camunda)));
    return Collections.unmodifiableMap(out);
  }

  public Camunda forPhysicalTenant(final String physicalTenantId) {
    if (!resolved.containsKey(physicalTenantId)) {
      throw new IllegalArgumentException("Unknown physical tenant id '" + physicalTenantId + "'");
    }
    return resolved.get(physicalTenantId);
  }

  /**
   * Walks the {@link Environment} and returns the set of physical-tenant ids by collecting the
   * distinct id segments from keys matching {@code camunda.physical-tenants.<id>.*}. Pure key
   * inspection — no binding takes place.
   *
   * <p>Tenant ids must be lowercase alphanumeric ({@code [a-z0-9]+}) — no dashes. This keeps yaml
   * and environment-variable forms addressing the same tenant: Spring strips dashes when matching
   * env var names to property names, so {@code camunda.physical-tenants.tenant-a.*} (yaml) and
   * {@code CAMUNDA_PHYSICALTENANTS_TENANTA_*} (env) would resolve to two different ids ({@code
   * tenant-a} vs. {@code tenanta}). Forbidding dashes makes the two forms collapse into one id.
   */
  private static Set<String> discover(final Environment environment) {
    try {
      return PhysicalTenantConfigUtil.discover(environment);
    } catch (final InvalidPhysicalTenantIdException e) {
      throw new UnifiedConfigurationException(e);
    }
  }

  @VisibleForTesting
  static void validateTenantId(final String tenantId) {
    try {
      PhysicalTenantConfigUtil.validateTenantId(tenantId);
    } catch (final InvalidPhysicalTenantIdException e) {
      throw new UnifiedConfigurationException(e);
    }
  }

  /** Replaces the secret references in the configuration of the physical tenants. */
  @FunctionalInterface
  public interface ReferenceResolution {

    /**
     * @param physicalTenants the configuration of every physical tenant, by id
     * @param root the root configuration, which is also read for the default tenant
     */
    void resolve(Map<String, Camunda> physicalTenants, Camunda root);
  }
}
