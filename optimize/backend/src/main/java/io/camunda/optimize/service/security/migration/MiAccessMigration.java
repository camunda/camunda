/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.ADMIN_ROLE_ID;
import static io.camunda.optimize.service.util.configuration.ConfigurationServiceConstants.CLOUD_PROFILE;
import static io.camunda.optimize.service.util.configuration.MiMigrationConfiguration.isBlank;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
import io.camunda.optimize.service.db.os.OptimizeOpenSearchClient;
import io.camunda.optimize.service.db.repository.es.AuthorizationRepositoryES;
import io.camunda.optimize.service.db.repository.es.GroupRepositoryES;
import io.camunda.optimize.service.db.repository.es.MappingRuleRepositoryES;
import io.camunda.optimize.service.db.repository.es.RoleRepositoryES;
import io.camunda.optimize.service.db.repository.es.TaskRepositoryES;
import io.camunda.optimize.service.db.repository.es.TenantRepositoryES;
import io.camunda.optimize.service.db.repository.os.AuthorizationRepositoryOS;
import io.camunda.optimize.service.db.repository.os.GroupRepositoryOS;
import io.camunda.optimize.service.db.repository.os.MappingRuleRepositoryOS;
import io.camunda.optimize.service.db.repository.os.RoleRepositoryOS;
import io.camunda.optimize.service.db.repository.os.TenantRepositoryOS;
import io.camunda.optimize.service.security.migration.mi.ManagementIdentityClient;
import io.camunda.optimize.service.security.migration.mi.Mi.Snapshot;
import io.camunda.optimize.service.security.migration.mi.MiUnavailableException;
import io.camunda.optimize.service.security.migration.mi.SnapshotSource;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import io.camunda.optimize.service.util.configuration.MiMigrationConfiguration;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * Migrates the access in Management Identity into the access store, once, as a step of the 8.10 to
 * 8.11 upgrade: wait for Management Identity, read it, plan, log the findings, write.
 *
 * <p>The upgrade runs without Spring and before Optimize starts, so this class reads its settings
 * from the service configuration and binds {@code camunda.security} itself. The step log of the
 * upgrade makes it run once; the writes only create what is missing, so a run that failed halfway
 * is completed by the next one.
 */
public final class MiAccessMigration {

  private static final Logger LOG = LoggerFactory.getLogger(MiAccessMigration.class);
  private static final Duration RETRY_DELAY = Duration.ofSeconds(5);
  // the profile Optimize runs with in Self-Managed; its file wins over the default one
  private static final List<String> SPRING_CONFIG_FILES =
      List.of("application-ccsm.yaml", "application.yaml");

  private final MiMigrationConfiguration settings;
  private final MigrationPlanner.Config plannerConfig;
  private final SnapshotSource source;
  private final MigrationApplier applier;
  private final Duration retryDelay;

  public MiAccessMigration(
      final MiMigrationConfiguration settings,
      final MigrationPlanner.Config plannerConfig,
      final SnapshotSource source,
      final MigrationApplier applier,
      final Duration retryDelay) {
    this.settings = settings;
    this.plannerConfig = plannerConfig;
    this.source = source;
    this.applier = applier;
    this.retryDelay = retryDelay;
  }

  /** The migration as the upgrade runs it, against the database the upgrade upgrades. */
  public static MiAccessMigration forUpgrade(
      final DatabaseClient databaseClient,
      final ConfigurationService configurationService,
      final ObjectMapper objectMapper) {
    final MiMigrationConfiguration settings =
        skipInSaaS(configurationService.getMiMigrationConfiguration(), activeSpringProfiles());
    if (settings.isSkip()) {
      return new MiAccessMigration(settings, null, null, null, RETRY_DELAY);
    }
    return new MiAccessMigration(
        settings,
        plannerConfig(settings, loadSecurityProperties()),
        managementIdentity(settings),
        applier(databaseClient, configurationService, objectMapper),
        RETRY_DELAY);
  }

  /** The migration without a database: it only reads Management Identity and plans. */
  public static MiAccessMigration forDryRun(final ConfigurationService configurationService) {
    final MiMigrationConfiguration settings =
        skipInSaaS(configurationService.getMiMigrationConfiguration(), activeSpringProfiles());
    if (settings.isSkip()) {
      return new MiAccessMigration(settings, null, null, null, RETRY_DELAY);
    }
    return new MiAccessMigration(
        settings,
        plannerConfig(settings, loadSecurityProperties()),
        managementIdentity(settings),
        null,
        RETRY_DELAY);
  }

  /**
   * Plans and logs what the upgrade would migrate, with every principal's access before and after,
   * and writes nothing. Runs outside the upgrade, so reviewing the plan stops no deployment.
   *
   * @return whether the upgrade would migrate: false when the plan has blockers
   */
  public boolean dryRun() {
    if (settings.isSkip()) {
      LOG.info("The migration of Management Identity access is skipped; nothing to plan.");
      return true;
    }
    final Plan plan = planAndLog(true);
    LOG.info("Dry run of the Management Identity migration finished. {}", report(plan));
    return !plan.hasBlocker();
  }

  private Plan planAndLog(final boolean everyPrincipal) {
    requireConnectionSettings();
    final Plan plan = MigrationPlanner.plan(readWhenAvailable(), plannerConfig);
    logFindings(plan);
    logAccess(plan, everyPrincipal);
    return plan;
  }

  /**
   * @return whether anything was migrated; false when the migration is skipped
   * @throws MiMigrationException when nothing must be written: the upgrade must stop
   */
  public boolean run() {
    if (settings.isSkip()) {
      LOG.info("The migration of Management Identity access is skipped.");
      return false;
    }
    final Plan plan = planAndLog(settings.isDryRun());
    if (plan.hasBlocker()) {
      throw new MiMigrationException(
          "The migration of Management Identity access has blockers, see the log above.");
    }
    if (settings.isDryRun()) {
      throw new MiMigrationException(
          "Dry run of the Management Identity migration finished, nothing was written. "
              + report(plan)
              + " Unset CAMUNDA_OPTIMIZE_MI_MIGRATION_DRY_RUN to migrate.");
    }
    final int writes = applier.apply(plan);
    LOG.info(
        "Management Identity access migrated into the access store: {} documents created. {}",
        writes,
        report(plan));
    LOG.info(
        "Management Identity migration done. Remove the optimize-mi-migration client (Keycloak)"
            + " or the mapping rule optimizeMiMigration (OIDC), and set"
            + " optimize.miMigration.enabled=false.");
    return true;
  }

  /**
   * SaaS Optimize never used Management Identity, so it has nothing to migrate. The upgrade runs
   * without Spring, so it reads the profile the Optimize pod runs with itself.
   */
  static MiMigrationConfiguration skipInSaaS(
      final MiMigrationConfiguration settings, final String activeSpringProfiles) {
    if (!settings.isSkip()
        && activeSpringProfiles != null
        && Arrays.stream(activeSpringProfiles.split(","))
            .map(String::trim)
            .anyMatch(CLOUD_PROFILE::equals)) {
      LOG.info(
          "Optimize runs in SaaS (profile {}), which has no Management Identity: the migration is"
              + " skipped.",
          CLOUD_PROFILE);
      settings.setSkip(true);
    }
    return settings;
  }

  private static String activeSpringProfiles() {
    final String property = System.getProperty("spring.profiles.active");
    return property != null ? property : System.getenv("SPRING_PROFILES_ACTIVE");
  }

  private void requireConnectionSettings() {
    if (isBlank(settings.getBaseUrl())) {
      throw new MiMigrationException(
          "The upgrade to 8.11 migrates the access in Management Identity, but"
              + " CAMUNDA_OPTIMIZE_MI_MIGRATION_BASE_URL is not set. With Helm, set"
              + " optimize.miMigration.enabled=true for the 8.10 to 8.11 upgrade. Set"
              + " CAMUNDA_OPTIMIZE_MI_MIGRATION_SKIP=true only if this installation never used"
              + " Management Identity.");
    }
    require(settings.getTokenUrl(), "TOKEN_URL");
    require(settings.getClientId(), "CLIENT_ID");
    require(settings.getClientSecret(), "CLIENT_SECRET");
  }

  private static void require(final String value, final String name) {
    if (isBlank(value)) {
      throw new MiMigrationException("CAMUNDA_OPTIMIZE_MI_MIGRATION_" + name + " is not set.");
    }
  }

  /** Management Identity may still be starting, e.g. in the same Helm upgrade. */
  private Snapshot readWhenAvailable() {
    final Instant deadline =
        Instant.now().plus(DurationStyle.detectAndParse(settings.getWaitTimeout()));
    while (true) {
      try {
        return source.read();
      } catch (final MiUnavailableException e) {
        if (Instant.now().plus(retryDelay).isAfter(deadline)) {
          throw new MiMigrationException(
              "Management Identity could not be read within "
                  + settings.getWaitTimeout()
                  + ": "
                  + e.getMessage(),
              e);
        }
        LOG.warn("Management Identity cannot be read yet, retrying: {}", e.getMessage());
        sleep();
      }
    }
  }

  private void sleep() {
    try {
      Thread.sleep(retryDelay);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new MiMigrationException("Interrupted while waiting for Management Identity", e);
    }
  }

  private static String report(final Plan plan) {
    return "Planned: %d roles, %d groups, %d tenants, %d mapping rules, %d grants, %d members."
        .formatted(
            plan.roles().size(),
            plan.groups().size(),
            plan.tenants().size(),
            plan.mappingRules().size(),
            plan.authorizations().size(),
            plan.members().size());
  }

  /**
   * Every principal whose access changes is a warning, so it is reviewed before and after the
   * upgrade. A dry run lists every principal, so the operator sees the whole mapping.
   */
  private static void logAccess(final Plan plan, final boolean everyPrincipal) {
    int unchanged = 0;
    for (final AccessReport.PrincipalAccess access : plan.access()) {
      if (access.changed()) {
        LOG.warn("MI migration access change: {}", access);
      } else {
        unchanged++;
        if (everyPrincipal) {
          LOG.info("MI migration access unchanged: {}", access);
        }
      }
    }
    LOG.info(
        "MI migration access report: {} principals change access, {} keep it.",
        plan.access().size() - unchanged,
        unchanged);
  }

  private static void logFindings(final Plan plan) {
    for (final Finding finding : plan.findings()) {
      switch (finding.severity()) {
        case INFO -> LOG.info("MI migration: {}", finding.message());
        case WARN -> LOG.warn("MI migration: {}", finding.message());
        default -> LOG.error("MI migration BLOCKER: {}", finding.message());
      }
    }
  }

  /** The planner works against the identifiers and claims the security library will use. */
  static MigrationPlanner.Config plannerConfig(
      final MiMigrationConfiguration settings, final CamundaSecurityLibraryProperties security) {
    final var oidc = security.getAuthentication().getOidc();
    final var adminMembersByType =
        security.getInitialization().getDefaultRoles().get(ADMIN_ROLE_ID);
    return new MigrationPlanner.Config(
        settings.getOptimizeAudience(),
        oidc.getUsernameClaim(),
        oidc.isClientIdClaimSet() ? oidc.getClientIdClaim() : null,
        oidc.isPreferUsernameClaim(),
        oidc.isGroupsClaimConfigured(),
        security.getCompiledIdValidationPattern(),
        security.getCompiledGroupIdValidationPattern(),
        Set.copyOf(settings.adminRoleList()),
        adminMembersByType != null
            && adminMembersByType.values().stream().anyMatch(members -> !members.isEmpty()),
        SeededAccess.from(security.getInitialization()),
        Set.copyOf(settings.listClaimList()));
  }

  /**
   * Binds {@code camunda.security} the way Optimize does, from system properties, environment
   * variables and the Spring config files on the classpath ({@code upgrade.sh} puts {@code config/}
   * first), so the migration plans with the claims and id rules Optimize will authenticate with.
   */
  static CamundaSecurityLibraryProperties loadSecurityProperties() {
    final StandardEnvironment environment = new StandardEnvironment();
    final YamlPropertySourceLoader yaml = new YamlPropertySourceLoader();
    for (final String file : SPRING_CONFIG_FILES) {
      final ClassPathResource resource = new ClassPathResource(file);
      if (resource.exists()) {
        try {
          yaml.load(file, resource).forEach(environment.getPropertySources()::addLast);
        } catch (final IOException e) {
          throw new UncheckedIOException("Could not read " + file, e);
        }
      }
    }
    return Binder.get(environment)
        .bind("camunda.security", CamundaSecurityLibraryProperties.class)
        .orElseGet(CamundaSecurityLibraryProperties::new);
  }

  private static SnapshotSource managementIdentity(final MiMigrationConfiguration settings) {
    return () ->
        new ManagementIdentityClient(
                URI.create(settings.getBaseUrl()),
                URI.create(settings.getTokenUrl()),
                settings.getClientId(),
                settings.getClientSecret(),
                settings.getIdentityAudience(),
                settings.getScope(),
                settings.getPageSize())
            .read();
  }

  private static MigrationApplier applier(
      final DatabaseClient databaseClient,
      final ConfigurationService configurationService,
      final ObjectMapper objectMapper) {
    if (databaseClient instanceof final OptimizeElasticsearchClient es) {
      final TaskRepositoryES tasks = new TaskRepositoryES(es, configurationService);
      return new MigrationApplier(
          new RoleRepositoryES(es, tasks, configurationService, objectMapper),
          new GroupRepositoryES(es, tasks, configurationService, objectMapper),
          new TenantRepositoryES(es, tasks, configurationService, objectMapper),
          new MappingRuleRepositoryES(es, configurationService, objectMapper),
          new AuthorizationRepositoryES(es, tasks, configurationService, objectMapper));
    }
    final OptimizeOpenSearchClient os = (OptimizeOpenSearchClient) databaseClient;
    return new MigrationApplier(
        new RoleRepositoryOS(os),
        new GroupRepositoryOS(os),
        new TenantRepositoryOS(os),
        new MappingRuleRepositoryOS(os),
        new AuthorizationRepositoryOS(os));
  }

  /** Stops the upgrade: nothing, or not everything, was migrated. */
  public static class MiMigrationException extends IllegalStateException {
    public MiMigrationException(final String message) {
      super(message);
    }

    public MiMigrationException(final String message, final Throwable cause) {
      super(message, cause);
    }
  }
}
