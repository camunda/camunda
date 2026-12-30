/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms;

import static io.camunda.db.rdbms.config.VendorDatabaseProperties.H2;
import static io.camunda.db.rdbms.config.VendorDatabaseProperties.MARIADB;
import static io.camunda.db.rdbms.config.VendorDatabaseProperties.MSSQL;
import static io.camunda.db.rdbms.config.VendorDatabaseProperties.MYSQL;
import static io.camunda.db.rdbms.config.VendorDatabaseProperties.ORACLE;
import static io.camunda.db.rdbms.config.VendorDatabaseProperties.POSTGRESQL;

import io.camunda.db.rdbms.config.VendorDatabasePropertiesLoader;
import io.camunda.db.rdbms.schema.RollingUpgradeCompatibilityValidator;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import liquibase.Liquibase;
import liquibase.change.AbstractSQLChange;
import liquibase.change.Change;
import liquibase.changelog.ChangeSet;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.OfflineConnection;
import liquibase.exception.LiquibaseException;
import liquibase.resource.ClassLoaderResourceAccessor;
import liquibase.sqlgenerator.SqlGeneratorFactory;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

public class LiquibaseScriptGenerator {

  public static final String CHANGELOG_PATH = "db/changelog/rdbms-exporter/";
  public static final String CHANGESET_PATH = CHANGELOG_PATH + "changesets/";

  public static final DatabaseVersion[] DATABASE_VERSIONS = {
    new DatabaseVersion(H2),
    new DatabaseVersion(MARIADB),
    new DatabaseVersion(MYSQL),
    new DatabaseVersion(MSSQL),
    new DatabaseVersion(POSTGRESQL),
    // Oracle 19 target: generates NUMBER(1,0) for boolean columns (compatible with 19, 21, 23+)
    new DatabaseVersion(ORACLE, 19L),
  };

  /**
   * Generates Liquibase SQL scripts for a given database type.
   *
   * <p>arg0: target directory arg1: project version arg2: table prefix (optional)
   */
  public static void main(final String[] args) throws Exception {
    final var targetDir = args[0] + "/liquibase/sql";
    final var projectVersion = args[1];

    final var prefix = args.length >= 3 ? args[2] : "";

    // Identify upgrade changesets once (8.9.0 pre-dates rolling-upgrade guardrails and is exempt)
    final var upgradeChangesets =
        Arrays.stream(
                new PathMatchingResourcePatternResolver()
                    .getResources("classpath*:" + CHANGESET_PATH + "*.xml"))
            .filter(resource -> !Objects.equals(resource.getFilename(), "8.9.0.xml"))
            // sorting as version numbers so e.g. 8.9.9 will appear before 8.10.0 (instead of
            // lexical sorting, which would have 8.10.0 before 8.9.9)
            .sorted(Comparator.comparing(LiquibaseScriptGenerator::versionNumberFromResource))
            .map(it -> CHANGESET_PATH + it.getFilename())
            .distinct()
            .toList();

    // Validate rolling-upgrade compatibility once, before generating any scripts.
    validateRollingUpgradeCompatibility(upgradeChangesets);

    for (final var databaseVersion : DATABASE_VERSIONS) {
      // We generate create scripts for the latest version from the changelog-master.xml
      generateLiquibaseScript(
          databaseVersion,
          CHANGELOG_PATH + "changelog-master.xml",
          prefix,
          targetDir + "/create",
          databaseVersion.vendor() + "_master.sql");

      // We generate upgrade scripts for each version (except 8.9.0) from the changesets, so that
      // customers, who created their schema with an older version can upgrade to the latest
      // version step by step

      // 8.9.0 is the initial version of the RDBMS schema, so we start upgrades from there
      String previousVersion = "8.9.0";

      for (final var changesetFile : upgradeChangesets) {
        final String fileName = Paths.get(changesetFile).getFileName().toString();
        final String sqlOutputDir = targetDir + "/upgrade";
        generateLiquibaseScript(
            databaseVersion,
            changesetFile,
            prefix,
            sqlOutputDir,
            String.format(
                "%s_upgrade_%s_to_%s.sql",
                databaseVersion.vendor(), previousVersion, fileName.replace(".xml", "")));

        previousVersion = fileName.replace(".xml", "");
      }
    }
  }

  public static void generateLiquibaseScript(
      final DatabaseVersion databaseVersion,
      final String changesetFile,
      final String prefix,
      final String targetBaseDir,
      final String outputFileName)
      throws Exception {
    final var properties = VendorDatabasePropertiesLoader.load(databaseVersion.vendor());

    final var sqlScript =
        generateSqlScript(
            databaseVersion,
            changesetFile,
            prefix,
            properties.userCharColumnSize(),
            properties.errorMessageSize(),
            properties.treePathSize());

    final String basedir = targetBaseDir + "/" + databaseVersion.vendor();
    Files.createDirectories(Paths.get(basedir));
    Files.write(
        Paths.get(basedir + "/" + outputFileName),
        sqlScript.getBytes(),
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING);
  }

  public static String generateSqlScript(
      final DatabaseVersion databaseVersion,
      final String changesetFile,
      final String prefix,
      final int userCharColumnSize,
      final int errorMessageSize,
      final int treePathSize)
      throws LiquibaseException {
    final var database = createDatabase(databaseVersion);
    final var sqlScript = new StringBuilder();
    for (final var changeSet :
        loadChangeSets(
            database, changesetFile, prefix, userCharColumnSize, errorMessageSize, treePathSize)) {
      appendChangeSet(changeSet, sqlScript, database);
    }
    return runInstructions(sqlScript.toString(), database) + sqlScript;
  }

  /** Tells whoever runs the script by hand what its statements need from the SQL client. */
  private static String runInstructions(final String sqlScript, final Database database) {
    if (POSTGRESQL.equals(database.getShortName()) && sqlScript.contains(" CONCURRENTLY ")) {
      return """
          -- Do not run this script in a single transaction (for example with psql -1).
          -- PostgreSQL rejects concurrent index builds in a transaction.

          """;
    }
    if (ORACLE.equals(database.getShortName()) && sqlScript.contains("\n/\n")) {
      return """
          -- Run this script with SQL*Plus, SQLcl or another client that runs a PL/SQL block
          -- at the line with a slash that follows it.

          """;
    }
    return "";
  }

  /**
   * Generates the same SQL as {@link #generateSqlScript}, as single statements without terminators.
   * Use it to run the SQL over JDBC: splitting the script at semicolons would break PL/SQL blocks.
   * The connection must be in auto-commit mode, because PostgreSQL rejects concurrent index builds
   * in a transaction.
   */
  public static List<String> generateSqlStatements(
      final DatabaseVersion databaseVersion,
      final String changesetFile,
      final String prefix,
      final int userCharColumnSize,
      final int errorMessageSize,
      final int treePathSize)
      throws LiquibaseException {
    final var database = createDatabase(databaseVersion);
    return loadChangeSets(
            database, changesetFile, prefix, userCharColumnSize, errorMessageSize, treePathSize)
        .stream()
        .flatMap(
            changeSet ->
                changeSet.getChanges().stream()
                    .filter(change -> isSupported(change, database))
                    .flatMap(change -> toStatements(changeSet, change, database).stream()))
        .toList();
  }

  private static Database createDatabase(final DatabaseVersion databaseVersion)
      throws LiquibaseException {
    if (databaseVersion.targetVersion() != null) {
      final var resourceAccessor = new ClassLoaderResourceAccessor();
      final var conn =
          new OfflineConnection(
              "offline:" + databaseVersion.vendor() + "?version=" + databaseVersion.targetVersion(),
              resourceAccessor);
      return DatabaseFactory.getInstance().findCorrectDatabaseImplementation(conn);
    }
    return DatabaseFactory.getInstance().getDatabase(databaseVersion.vendor());
  }

  private static List<ChangeSet> loadChangeSets(
      final Database database,
      final String changesetFile,
      final String prefix,
      final int userCharColumnSize,
      final int errorMessageSize,
      final int treePathSize)
      throws LiquibaseException {
    final var liquibase = new Liquibase(changesetFile, new ClassLoaderResourceAccessor(), database);
    liquibase.setChangeLogParameter("prefix", prefix);
    liquibase.setChangeLogParameter("userCharColumnSize", userCharColumnSize);
    liquibase.setChangeLogParameter("errorMessageSize", errorMessageSize);
    liquibase.setChangeLogParameter("treePathSize", treePathSize);

    return liquibase.getDatabaseChangeLog().getChangeSets();
  }

  private static void appendChangeSet(
      final ChangeSet changeSet, final StringBuilder sqlScript, final Database database) {
    sqlScript.append("-- ");
    sqlScript.append(changeSet.getId());
    sqlScript.append("\n");

    for (final var change : changeSet.getChanges()) {
      if (!isSupported(change, database)) {
        continue;
      }

      for (final var sqlString : toStatements(changeSet, change, database)) {
        sqlScript.append(sqlString);
        sqlScript.append(isPlSqlBlock(sqlString, database) ? "\n/" : ";");
        sqlScript.append("\n");
      }

      sqlScript.append("\n");
    }
  }

  private static List<String> toStatements(
      final ChangeSet changeSet, final Change change, final Database database) {
    final var statements = new ArrayList<String>();
    for (final var sql : SqlGeneratorFactory.getInstance().generateSql(change, database)) {
      var sqlString = sql.toSql();

      // Apply SQL visitors (which handle modifySql directives)
      for (final var visitor : changeSet.getSqlVisitors()) {
        if (visitor.getApplicableDbms().contains(database.getShortName())) {
          sqlString = visitor.modifySql(sqlString, database);
        }
      }
      statements.add(sqlString);
    }
    return statements;
  }

  /** SQL*Plus runs a PL/SQL block only when a line with a slash follows it. */
  private static boolean isPlSqlBlock(final String sql, final Database database) {
    return ORACLE.equals(database.getShortName()) && sql.stripTrailing().endsWith("END;");
  }

  private static boolean isSupported(final Change change, final Database database) {
    return switch (change) {
      case final AbstractSQLChange sqlChange -> isSupported(sqlChange.getDbms(), database);
      default -> true; // For other change types, assume they are supported
    };
  }

  private static boolean isSupported(final String dbms, final Database database) {
    return StringUtils.isEmpty(dbms)
        || Arrays.stream(dbms.split(",")).anyMatch(d -> d.equals(database.getShortName()));
  }

  /**
   * Validates the given changeset files for rolling-upgrade compatibility.
   *
   * <p>Loads each file from the classpath using an in-memory H2 database (changelog parsing is
   * database-agnostic), runs {@link RollingUpgradeCompatibilityValidator}, and throws an {@link
   * IllegalStateException} if any violations are found. This causes the build to fail fast before
   * any SQL scripts are written.
   */
  private static void validateRollingUpgradeCompatibility(final List<String> changesetFiles)
      throws LiquibaseException {
    final var allViolations = new ArrayList<String>();

    for (final var changesetFile : changesetFiles) {
      final var database = DatabaseFactory.getInstance().getDatabase(H2);
      final var liquibase =
          new Liquibase(changesetFile, new ClassLoaderResourceAccessor(), database);
      liquibase.setChangeLogParameter("prefix", "");
      liquibase.setChangeLogParameter("userCharColumnSize", 256);
      liquibase.setChangeLogParameter("errorMessageSize", 4000);
      liquibase.setChangeLogParameter("treePathSize", 4000);

      final var changeSets = liquibase.getDatabaseChangeLog().getChangeSets();
      allViolations.addAll(RollingUpgradeCompatibilityValidator.validate(changeSets));
    }

    if (!allViolations.isEmpty()) {
      final var message =
          "Rolling-upgrade compatibility violations found in RDBMS schema changesets:\n"
              + String.join("\n", allViolations);
      throw new IllegalStateException(message);
    }
  }

  public static DatabaseVersion getDatabaseVersion(final String databaseId) {
    return Arrays.stream(LiquibaseScriptGenerator.DATABASE_VERSIONS)
        .filter(dv -> dv.vendor().equals(databaseId))
        .findFirst()
        .orElse(new DatabaseVersion(databaseId));
  }

  private static VersionNumber versionNumberFromResource(final Resource resource) {
    final var filename = resource.getFilename();
    if (filename != null) {
      return parseVersionNumber(filename.replace(".xml", ""));
    }
    throw new IllegalArgumentException(
        "Expected resource with filename in format 'major.minor.patch.xml', but got: " + resource);
  }

  private static VersionNumber parseVersionNumber(final String str) {
    final var parts = str.split("\\.");
    if (parts.length == 3) {
      try {
        return new VersionNumber(
            Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
      } catch (final NumberFormatException e) {
        // fall through to exception below
      }
    }
    throw new IllegalArgumentException(
        "Expected version number in format 'major.minor.patch', but got: " + str);
  }

  /**
   * Pairs a database vendor name with an optional target version for SQL generation.
   *
   * <p>When {@code targetVersion} is non-null, an {@link OfflineConnection} is used so that
   * Liquibase applies type mappings for that specific version rather than defaulting to the latest
   * (e.g. Oracle 19 emits {@code NUMBER(1,0)} for boolean columns instead of {@code BOOLEAN}).
   */
  public record DatabaseVersion(String vendor, Long targetVersion) {
    public DatabaseVersion(final String vendor) {
      this(vendor, null);
    }
  }

  record VersionNumber(int major, int minor, int patch) implements Comparable<VersionNumber> {
    @Override
    public int compareTo(final VersionNumber other) {
      if (major != other.major) {
        return Integer.compare(major, other.major);
      }
      if (minor != other.minor) {
        return Integer.compare(minor, other.minor);
      }
      return Integer.compare(patch, other.patch);
    }
  }
}
