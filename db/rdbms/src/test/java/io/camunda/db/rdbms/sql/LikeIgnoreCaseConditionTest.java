/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.sql;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.db.rdbms.read.domain.DbQueryPage;
import io.camunda.db.rdbms.read.domain.IncidentDbQuery;
import io.camunda.db.rdbms.read.domain.VariableDbQuery;
import io.camunda.search.filter.IncidentFilter;
import io.camunda.search.filter.Operation;
import io.camunda.search.filter.VariableFilter;
import java.io.File;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code $likeIgnoreCase} is offered on every string field, but the mappers reach the operator
 * through three different SQL fragments. A fragment without a branch for it renders nothing, so the
 * statement keeps a dangling {@code AND} and the database rejects it. That cannot be caught by
 * testing one filter, because each fragment fails on its own.
 *
 * <p>This test therefore sends the operator through every fragment that carries a string condition,
 * and separately asserts that no fragment is added without one.
 */
class LikeIgnoreCaseConditionTest {

  private static final String MAPPER_DIRECTORY = "src/main/resources/mapper";
  private static final String PATTERN = "*Boom*";

  /** Fragments reached by a string filter. The generic delegate is covered through them. */
  private static final List<String> STRING_CONDITION_FRAGMENTS =
      List.of(
          "stringOperationCondition",
          "errorMessageOperationCondition",
          "variableOperationCondition");

  /** A rendered condition that collapsed to nothing leaves one of these behind. */
  private static final Pattern EMPTY_CONDITION =
      Pattern.compile("\\bAND\\s*(\\)|AND\\b|ORDER\\b|GROUP\\b|LIMIT\\b|OFFSET\\b|$)");

  static Stream<Arguments> stringFiltersAndDatabases() {
    return Stream.of("", "oracle")
        .flatMap(
            databaseId ->
                Stream.of(
                    Arguments.of(
                        "incident errorMessage",
                        databaseId,
                        "IncidentMapper.xml",
                        "io.camunda.db.rdbms.sql.IncidentMapper.search",
                        incidentQuery()),
                    Arguments.of(
                        "incident processDefinitionId",
                        databaseId,
                        "IncidentMapper.xml",
                        "io.camunda.db.rdbms.sql.IncidentMapper.search",
                        incidentProcessDefinitionIdQuery()),
                    Arguments.of(
                        "variable value",
                        databaseId,
                        "VariableMapper.xml",
                        "io.camunda.db.rdbms.sql.VariableMapper.search",
                        variableQuery())));
  }

  @ParameterizedTest(name = "{0} on {1}")
  @MethodSource("stringFiltersAndDatabases")
  void shouldRenderACaseInsensitiveConditionForEveryStringFilter(
      final String name,
      final String databaseId,
      final String mapperFile,
      final String statement,
      final Object query)
      throws Exception {
    final var configuration = mapperConfiguration(databaseId, mapperFile);

    final var sql =
        configuration
            .getMappedStatement(statement)
            .getBoundSql(query)
            .getSql()
            .replaceAll("\\s+", " ");

    assertThat(sql)
        .as("%s renders a case-insensitive comparison", name)
        .containsIgnoringCase("LOWER(");

    final Matcher dangling = EMPTY_CONDITION.matcher(sql);
    assertThat(dangling.find())
        .as("%s renders a condition rather than collapsing to an empty one: %s", name, sql)
        .isFalse();
  }

  @Test
  void shouldHandleTheOperatorInEveryStringConditionFragment() throws Exception {
    final var commons = Files.readString(new File(MAPPER_DIRECTORY, "Commons.xml").toPath());

    for (final var fragment : STRING_CONDITION_FRAGMENTS) {
      for (final var body : fragmentBodies(commons, fragment)) {
        assertThat(body)
            .as(
                "<sql id=\"%s\"> has a branch for LIKE_IGNORE_CASE; without one the condition "
                    + "renders empty and the statement is invalid",
                fragment)
            .contains("LIKE_IGNORE_CASE");
      }
    }
  }

  /** Every declaration of the fragment, including the vendor-specific ones. */
  private static List<String> fragmentBodies(final String commons, final String id) {
    final var pattern = Pattern.compile("<sql id=\"" + id + "\"[^>]*>(.*?)</sql>", Pattern.DOTALL);
    final var matcher = pattern.matcher(commons);
    final var bodies = new java.util.ArrayList<String>();
    while (matcher.find()) {
      bodies.add(matcher.group(1));
    }
    assertThat(bodies).as("<sql id=\"%s\"> is declared in Commons.xml", id).isNotEmpty();
    return bodies;
  }

  private static IncidentDbQuery incidentQuery() {
    return IncidentDbQuery.of(
        b ->
            b.filter(
                    new IncidentFilter.Builder()
                        .errorMessageOperations(Operation.likeIgnoreCase(PATTERN))
                        .build())
                .page(page()));
  }

  private static IncidentDbQuery incidentProcessDefinitionIdQuery() {
    return IncidentDbQuery.of(
        b ->
            b.filter(
                    new IncidentFilter.Builder()
                        .processDefinitionIdOperations(Operation.likeIgnoreCase(PATTERN))
                        .build())
                .page(page()));
  }

  private static VariableDbQuery variableQuery() {
    return VariableDbQuery.of(
        b ->
            b.filter(
                    new VariableFilter.Builder()
                        .valueOperations(List.of(Operation.likeIgnoreCase(PATTERN)))
                        .build())
                .page(page()));
  }

  private static DbQueryPage page() {
    return new DbQueryPage(10, 0, 1000, List.of(), false);
  }

  private Configuration mapperConfiguration(final String databaseId, final String mapperFile)
      throws Exception {
    final var configuration = new Configuration();
    if (!databaseId.isEmpty()) {
      configuration.setDatabaseId(databaseId);
    }
    final var properties = new Properties();
    properties.setProperty("prefix", "");
    properties.setProperty("escapeChar", "'\\\\'");
    properties.setProperty("keysetPaging.limit", "");
    properties.setProperty("paging.after", "");
    properties.setProperty("count.limit", "");
    configuration.setVariables(properties);

    for (final var fileName : List.of("Commons.xml", mapperFile)) {
      final var file = new File(MAPPER_DIRECTORY, fileName);
      try (var inputStream = new FileInputStream(file)) {
        new XMLMapperBuilder(
                inputStream, configuration, file.getPath(), configuration.getSqlFragments())
            .parse();
      }
    }
    return configuration;
  }
}
