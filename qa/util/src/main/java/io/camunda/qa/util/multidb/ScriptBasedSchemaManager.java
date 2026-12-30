/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.qa.util.multidb;

import io.camunda.application.commons.rdbms.RdbmsDataSources;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.db.rdbms.LiquibaseScriptGenerator;
import io.camunda.db.rdbms.LiquibaseScriptGenerator.DatabaseVersion;
import io.camunda.db.rdbms.RdbmsSchemaManagerRegistry;
import io.camunda.db.rdbms.config.VendorDatabaseProperties;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;
import liquibase.exception.LiquibaseException;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;

/**
 * Bypasses Liquibase by pre-generating DDL SQL once per JVM (cached by databaseId) and executing it
 * directly. Significantly faster than Liquibase for databases with expensive precondition checks
 * (e.g. Oracle).
 *
 * <p>Runs the DDL against every physical tenant's datasource (with that tenant's table prefix), so
 * the fast init also works under physical-tenant mode where the application is configured with a
 * dedicated per-tenant secondary store.
 */
public class ScriptBasedSchemaManager implements RdbmsSchemaManagerRegistry, InitializingBean {
  private static final Logger LOGGER = LoggerFactory.getLogger(ScriptBasedSchemaManager.class);

  private static final ConcurrentHashMap<String, List<String>> STATEMENT_CACHE =
      new ConcurrentHashMap<>();

  private static final String CHANGELOG = "db/changelog/rdbms-exporter/changelog-master.xml";
  private static final String PREFIX_PLACEHOLDER = "__PREFIX__";

  private final RdbmsDataSources rdbmsDataSources;
  private final PhysicalTenantResolver physicalTenantResolver;

  private final Set<String> initializedTenants = ConcurrentHashMap.newKeySet();

  public ScriptBasedSchemaManager(
      final RdbmsDataSources rdbmsDataSources,
      final PhysicalTenantResolver physicalTenantResolver) {
    this.rdbmsDataSources = rdbmsDataSources;
    this.physicalTenantResolver = physicalTenantResolver;
  }

  @Override
  public void afterPropertiesSet() throws Exception {
    for (final String physicalTenantId : rdbmsDataSources.physicalTenantIds()) {
      initializeTenant(physicalTenantId);
    }
  }

  private void initializeTenant(final String physicalTenantId) throws Exception {
    final VendorDatabaseProperties vendorDatabaseProperties =
        rdbmsDataSources.vendorPropertiesFor(physicalTenantId);
    final DataSource dataSource = rdbmsDataSources.dataSourceFor(physicalTenantId);
    final String prefix = prefixFor(physicalTenantId);
    LOGGER.info(
        "Initializing schema for physical tenant '{}' with prefix '{}'", physicalTenantId, prefix);

    final String databaseId = vendorDatabaseProperties.databaseId();
    final List<String> templates =
        STATEMENT_CACHE.computeIfAbsent(
            databaseId,
            id -> {
              final DatabaseVersion dbVersion =
                  LiquibaseScriptGenerator.getDatabaseVersion(databaseId);
              try {
                return LiquibaseScriptGenerator.generateSqlStatements(
                    dbVersion,
                    CHANGELOG,
                    PREFIX_PLACEHOLDER,
                    vendorDatabaseProperties.userCharColumnSize(),
                    vendorDatabaseProperties.errorMessageSize(),
                    vendorDatabaseProperties.treePathSize());
              } catch (final LiquibaseException e) {
                throw new IllegalStateException(
                    "Failed to generate SQL statements for database '" + id + "'", e);
              }
            });

    try (final var conn = dataSource.getConnection();
        final var statement = conn.createStatement()) {
      // PostgreSQL rejects concurrent index builds in a transaction
      conn.setAutoCommit(true);
      for (final String template : templates) {
        final String sql = template.replace(PREFIX_PLACEHOLDER, StringUtils.trimToEmpty(prefix));
        LOGGER.info("Executing DDL statement: {}...", StringUtils.left(sql, 50));
        statement.execute(sql);
      }
    }

    initializedTenants.add(physicalTenantId);
  }

  private String prefixFor(final String physicalTenantId) {
    return physicalTenantResolver
        .forPhysicalTenant(physicalTenantId)
        .getData()
        .getSecondaryStorage()
        .getRdbms()
        .getPrefix();
  }

  @Override
  public boolean isInitialized(final String physicalTenantId) {
    return initializedTenants.contains(physicalTenantId);
  }
}
