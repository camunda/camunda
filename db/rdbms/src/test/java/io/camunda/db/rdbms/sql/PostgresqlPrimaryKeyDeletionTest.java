/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.sql;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * The PostgreSQL batch-deletion statements must identify rows by the table's primary key rather
 * than by the PostgreSQL-only {@code ctid} system column, so that they also run on
 * PostgreSQL-compatible databases that do not expose {@code ctid}.
 *
 * <p>The expected key predicate of every statement is derived from the primary key declared in the
 * Liquibase changelog, so a statement that matches on columns other than the full primary key
 * (which could delete more rows than were selected) fails this test.
 */
class PostgresqlPrimaryKeyDeletionTest {

  private static final String MAPPER_DIRECTORY = "src/main/resources/mapper";
  private static final String NAMESPACE = "io.camunda.db.rdbms.sql.";
  private static final String CHANGELOG_MASTER = "db/changelog/rdbms-exporter/changelog-master.xml";
  private static final String TABLE_PREFIX = "${prefix}";
  private static final Pattern CTID = Pattern.compile("\\bctid\\b", Pattern.CASE_INSENSITIVE);

  private static Map<String, List<String>> primaryKeys;

  @BeforeAll
  static void readPrimaryKeysFromChangelog() throws Exception {
    primaryKeys = primaryKeysFromChangelog();
  }

  @Test
  void shouldNotUseCtidInAnyMapper() throws Exception {
    try (Stream<Path> mappers = Files.list(Path.of(MAPPER_DIRECTORY))) {
      final var offending =
          mappers
              .filter(p -> p.toString().endsWith(".xml"))
              .filter(
                  p -> {
                    try {
                      return CTID.matcher(Files.readString(p)).find();
                    } catch (final Exception e) {
                      throw new IllegalStateException(e);
                    }
                  })
              .map(p -> p.getFileName().toString())
              .toList();
      assertThat(offending).as("mapper files referencing ctid").isEmpty();
    }
  }

  @ParameterizedTest(name = "{0}.{1}")
  @MethodSource("statements")
  void shouldDeleteByPrimaryKeyOnPostgresql(
      final String mapper,
      final String statement,
      final Map<String, Object> parameters,
      final String table,
      final KeyMatch keyMatch)
      throws Exception {
    // given
    final var primaryKey = primaryKeys.get(table);
    assertThat(primaryKey).as("primary key of %s in the Liquibase changelog", table).isNotEmpty();
    final var configuration = mapperConfiguration("postgresql", mapper + ".xml");

    // when
    final var sql =
        normalize(
            configuration
                .getMappedStatement(NAMESPACE + mapper + "." + statement)
                .getBoundSql(parameters)
                .getSql());

    // then
    assertThat(sql).doesNotContainPattern(CTID).contains(keyMatch.fragments(primaryKey));
  }

  static Stream<Arguments> statements() {
    final var cleanup =
        Map.<String, Object>of("partitionId", 1, "cleanupDate", OffsetDateTime.now(), "limit", 10);
    final var byProcessDefinitionKeys =
        Map.<String, Object>of("processDefinitionKeys", List.of(1L, 2L), "limit", 10);
    final var byRootProcessInstanceKeys =
        Map.<String, Object>of("rootProcessInstanceKeys", List.of(1L, 2L), "limit", 10);
    final var byProcessInstanceKeys =
        Map.<String, Object>of("processInstanceKeys", List.of(1L, 2L), "limit", 10);
    return Stream.of(
        Arguments.of(
            "BatchOperationMapper", "cleanupHistory", cleanup, "BATCH_OPERATION", KeyMatch.IN),
        Arguments.of("UsageMetricMapper", "cleanupMetrics", cleanup, "USAGE_METRIC", KeyMatch.IN),
        Arguments.of(
            "UsageMetricTUMapper", "cleanupMetrics", cleanup, "USAGE_METRIC_TU", KeyMatch.IN),
        Arguments.of(
            "VariableMapper",
            "deleteLookupByProcessDefinitionKeys",
            byProcessDefinitionKeys,
            "PROCESS_DEF_VAR_NAME_LOOKUP",
            KeyMatch.IN),
        Arguments.of(
            "MessageSubscriptionMapper",
            "deleteStartEventSubscriptionsByProcessDefinitionKeys",
            byProcessDefinitionKeys,
            "MESSAGE_SUBSCRIPTION",
            KeyMatch.IN),
        Arguments.of(
            "DecisionDefinitionMapper",
            "deleteByDecisionRequirementsKeys",
            Map.<String, Object>of("decisionRequirementsKeys", List.of(1L, 2L), "limit", 10),
            "DECISION_DEFINITION",
            KeyMatch.IN),
        Arguments.of(
            "AuditLogMapper",
            "deleteProcessDefinitionRelatedData",
            byProcessDefinitionKeys,
            "AUDIT_LOG",
            KeyMatch.IN),
        Arguments.of(
            "AgentDefinitionMapper",
            "deleteByProcessDefinitionKeys",
            byProcessDefinitionKeys,
            "AGENT_DEFINITION",
            KeyMatch.IN),
        Arguments.of(
            "SequenceFlowMapper",
            "deleteRootProcessInstanceRelatedData",
            byRootProcessInstanceKeys,
            "SEQUENCE_FLOW",
            KeyMatch.JOIN),
        Arguments.of(
            "SequenceFlowMapper",
            "deleteProcessInstanceRelatedData",
            byProcessInstanceKeys,
            "SEQUENCE_FLOW",
            KeyMatch.JOIN),
        Arguments.of(
            "CorrelatedMessageSubscriptionMapper",
            "deleteRootProcessInstanceRelatedData",
            byRootProcessInstanceKeys,
            "CORRELATED_MESSAGE_SUBSCRIPTION",
            KeyMatch.JOIN),
        Arguments.of(
            "CorrelatedMessageSubscriptionMapper",
            "deleteProcessInstanceRelatedData",
            byProcessInstanceKeys,
            "CORRELATED_MESSAGE_SUBSCRIPTION",
            KeyMatch.JOIN),
        Arguments.of(
            "AuditLogMapper", "cleanupHistory", cleanup, "AUDIT_LOG", KeyMatch.COMMONS_JOIN),
        Arguments.of(
            "DecisionInstanceMapper",
            "cleanupHistory",
            cleanup,
            "DECISION_INSTANCE",
            KeyMatch.COMMONS_JOIN));
  }

  private static String normalize(final String sql) {
    return sql.replaceAll("\\s+", " ").trim();
  }

  /**
   * Reads the primary key of every table from the Liquibase changelog, applying the changesets in
   * the order of the master changelog.
   */
  private static Map<String, List<String>> primaryKeysFromChangelog() throws Exception {
    final var keys = new HashMap<String, List<String>>();
    final var master = parse(CHANGELOG_MASTER);
    for (final var include : elements(master, "include")) {
      final var changeset = parse(include.getAttribute("file").replaceFirst("^/", ""));
      for (final var element : elements(changeset, "*")) {
        final var table = element.getAttribute("tableName").replace(TABLE_PREFIX, "");
        switch (element.getTagName()) {
          case "createTable" -> keys.put(table, primaryKeyColumns(element));
          case "addPrimaryKey" ->
              keys.put(
                  table,
                  Arrays.stream(element.getAttribute("columnNames").split(","))
                      .map(String::trim)
                      .toList());
          case "dropPrimaryKey" -> keys.remove(table);
          case "dropTable" -> keys.remove(table);
          default -> {}
        }
      }
    }
    return keys;
  }

  private static List<String> primaryKeyColumns(final Element createTable) {
    return elements(createTable, "column").stream()
        .filter(
            column ->
                elements(column, "constraints").stream()
                    .anyMatch(c -> "true".equals(c.getAttribute("primaryKey"))))
        .map(column -> column.getAttribute("name"))
        .toList();
  }

  private static Element parse(final String resource) throws Exception {
    try (InputStream inputStream =
        PostgresqlPrimaryKeyDeletionTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertThat(inputStream).as("classpath resource %s", resource).isNotNull();
      return DocumentBuilderFactory.newInstance()
          .newDocumentBuilder()
          .parse(inputStream)
          .getDocumentElement();
    }
  }

  private static List<Element> elements(final Element parent, final String tagName) {
    final var nodes = parent.getElementsByTagName(tagName);
    final var result = new ArrayList<Element>();
    for (int i = 0; i < nodes.getLength(); i++) {
      if (nodes.item(i).getNodeType() == Node.ELEMENT_NODE) {
        result.add((Element) nodes.item(i));
      }
    }
    return result;
  }

  private static Configuration mapperConfiguration(final String databaseId, final String mapperFile)
      throws Exception {
    final var configuration = new Configuration();
    configuration.setDatabaseId(databaseId);
    final var properties = new Properties();
    properties.setProperty("prefix", "");
    properties.setProperty("escapeChar", "'\\\\'");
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

  /**
   * How a statement matches the rows it selected back to the table. Every fragment is built from
   * the full primary key, so matching on a subset of the key or on other columns fails.
   */
  enum KeyMatch {
    /** {@code WHERE K IN (SELECT K ...} or {@code WHERE (A, B) IN (SELECT A, B ...}. */
    IN {
      @Override
      List<String> fragments(final List<String> key) {
        final var columns = String.join(", ", key);
        return List.of(
            key.size() == 1
                ? "WHERE " + columns + " IN (SELECT " + columns + " "
                : "WHERE (" + columns + ") IN (SELECT " + columns + " ");
      }
    },
    /** {@code USING (SELECT A, B ...) t2 WHERE t1.A = t2.A AND t1.B = t2.B}. */
    JOIN {
      @Override
      List<String> fragments(final List<String> key) {
        return List.of(
            "USING (SELECT " + String.join(", ", key) + " FROM ",
            ") t2 WHERE "
                + key.stream()
                    .map(c -> "t1." + c + " = t2." + c)
                    .collect(Collectors.joining(" AND ")));
      }
    },
    /** The shared Commons fragments, which only support single-column keys. */
    COMMONS_JOIN {
      @Override
      List<String> fragments(final List<String> key) {
        assertThat(key).as("Commons fragments support single-column keys only").hasSize(1);
        return JOIN.fragments(key);
      }
    };

    abstract List<String> fragments(List<String> key);
  }
}
