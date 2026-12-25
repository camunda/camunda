/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.db.rdbms.LiquibaseScriptGenerator.DatabaseVersion;
import java.nio.file.Files;
import java.nio.file.Paths;
import org.junit.jupiter.api.Test;

class LiquibaseScriptGeneratorTest {

  @Test
  public void testGenerateSqlScript() throws Exception {
    // given

    // when
    final String sqlScript =
        LiquibaseScriptGenerator.generateSqlScript(
            new DatabaseVersion("h2"), "test.xml", "", 4000, 4000, 4000);

    // then
    final var expected = Files.readString(Paths.get("src/test/resources/test.h2.sql"));
    assertThat(sqlScript).isEqualToIgnoringWhitespace(expected);
  }

  @Test
  public void testGenerateSqlMariaDbScript() throws Exception {
    // given

    // when
    final String sqlScript =
        LiquibaseScriptGenerator.generateSqlScript(
            new DatabaseVersion("mariadb"), "test.xml", "", 4000, 4000, 4000);

    // then
    final var expected = Files.readString(Paths.get("src/test/resources/test.mariadb.sql"));
    assertThat(sqlScript).isEqualToIgnoringWhitespace(expected);
  }

  @Test
  public void testGenerateSqlMssqlScript() throws Exception {
    // given

    // when
    final String sqlScript =
        LiquibaseScriptGenerator.generateSqlScript(
            new DatabaseVersion("mssql"), "test.xml", "", 4000, 4000, 4000);

    // then
    final var expected = Files.readString(Paths.get("src/test/resources/test.mssql.sql"));
    assertThat(sqlScript).isEqualToIgnoringWhitespace(expected);
  }

  @Test
  void shouldEndOraclePlSqlBlockWithSlash() throws Exception {
    // when
    final String sqlScript =
        LiquibaseScriptGenerator.generateSqlScript(
            new DatabaseVersion("oracle", 19L), "oracle-plsql.xml", "C8_", 4000, 4000, 4000);

    // then
    assertThat(sqlScript.lines().map(String::strip).filter(line -> !line.isEmpty()))
        .containsExactly(
            "-- Run this script with SQL*Plus, SQLcl or another client that runs a PL/SQL block",
            "-- at the line with a slash that follows it.",
            "-- plsql_block",
            "BEGIN",
            "EXECUTE IMMEDIATE 'CREATE INDEX C8_IDX ON C8_T (A)';",
            "END;",
            "/",
            "-- plain_statement",
            "CREATE INDEX C8_IDX2 ON C8_T (B);");
  }

  @Test
  void shouldWarnAboutTransactionsInPostgresScriptWithConcurrentIndexBuild() throws Exception {
    // when
    final String sqlScript =
        LiquibaseScriptGenerator.generateSqlScript(
            new DatabaseVersion("postgresql"),
            LiquibaseScriptGenerator.CHANGESET_PATH + "8.11.0.xml",
            "",
            4000,
            4000,
            4000);

    // then
    assertThat(sqlScript)
        .contains("CREATE INDEX CONCURRENTLY")
        .startsWith("-- Do not run this script in a single transaction");
  }

  @Test
  void shouldReturnOraclePlSqlBlockAsOneStatement() throws Exception {
    // when
    final var statements =
        LiquibaseScriptGenerator.generateSqlStatements(
            new DatabaseVersion("oracle", 19L), "oracle-plsql.xml", "C8_", 4000, 4000, 4000);

    // then
    assertThat(statements).hasSize(2);
    assertThat(statements.getFirst())
        .isEqualToIgnoringWhitespace(
            "BEGIN EXECUTE IMMEDIATE 'CREATE INDEX C8_IDX ON C8_T (A)'; END;");
    assertThat(statements.getLast()).isEqualTo("CREATE INDEX C8_IDX2 ON C8_T (B)");
  }

  @Test
  public void testGenerateSqlScriptWithPrefix() throws Exception {
    // given

    // when
    final String sqlScript =
        LiquibaseScriptGenerator.generateSqlScript(
            new DatabaseVersion("h2"), "test.xml", "C8_", 4000, 4000, 4000);

    // then
    final var expected = Files.readString(Paths.get("src/test/resources/test_prefix.h2.sql"));
    assertThat(sqlScript).isEqualToIgnoringWhitespace(expected);
  }
}
