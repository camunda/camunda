/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.variablehistory;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.generateRandomString;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.nextKey;
import static io.camunda.it.rdbms.db.fixtures.VariableHistoryFixtures.createRandomVariableHistoryItem;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.db.rdbms.sql.ProcessInstanceDependantMapper.DeleteProcessInstanceRelatedDataDto;
import io.camunda.db.rdbms.sql.ProcessInstanceDependantMapper.DeleteRootProcessInstanceRelatedDataDto;
import io.camunda.db.rdbms.sql.VariableHistoryMapper;
import io.camunda.db.rdbms.write.RdbmsMapperBundle;
import io.camunda.db.rdbms.write.queue.BatchInsertDto;
import io.camunda.it.rdbms.db.util.CamundaRdbmsInvocationContextProviderExtension;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests the variable history storage on every supported database. Most tests call the {@link
 * VariableHistoryMapper} directly, and one writes through the writer registered in {@code
 * RdbmsWriters}. The rows are read back with plain JDBC.
 */
@Tag("rdbms")
@ExtendWith(CamundaRdbmsInvocationContextProviderExtension.class)
public class VariableHistoryIT {

  private static final int PARTITION_ID = 1;
  private static final int BATCH_SIZE = 50;
  private static final int DELETE_LIMIT = 100;

  @TestTemplate
  public void shouldInsertBatchInOneStatement(final CamundaRdbmsTestApplication testApplication)
      throws SQLException {
    // given
    final long processInstanceKey = nextKey();
    final var models =
        IntStream.range(0, BATCH_SIZE)
            .mapToObj(
                i -> createRandomVariableHistoryItem(b -> b.processInstanceKey(processInstanceKey)))
            .toList();

    // when
    withMapper(testApplication, mapper -> mapper.insert(new BatchInsertDto<>(models)));

    // then
    assertThat(countRows(testApplication, "PROCESS_INSTANCE_KEY", processInstanceKey))
        .isEqualTo(BATCH_SIZE);
  }

  @TestTemplate
  public void shouldStoreAllColumns(final CamundaRdbmsTestApplication testApplication)
      throws SQLException {
    // given
    final var model =
        createRandomVariableHistoryItem(
            b ->
                b.rootProcessInstanceKey(nextKey())
                    .storageOrdinal(3)
                    .operationType(VariableHistoryItemOperationType.UPDATE)
                    .variableOperationType(VariableHistoryItemVariableOperationType.JOB_COMPLETION)
                    .elementInstanceKey(nextKey())
                    .elementId("element-" + nextKey())
                    .actorType(VariableHistoryItemActorType.CLIENT)
                    .actorId("actor-" + nextKey())
                    .agentElementId("agent-" + nextKey())
                    .itemIndex(7));

    // when
    withMapper(testApplication, mapper -> mapper.insert(new BatchInsertDto<>(List.of(model))));

    // then
    final var row = readRow(testApplication, model.variableHistoryItemKey());
    assertThat(row.variableKey).isEqualTo(model.variableKey());
    assertThat(row.name).isEqualTo(model.name());
    assertThat(row.value).isEqualTo(model.value());
    assertThat(row.fullValue).isNull();
    assertThat(row.isPreview).isFalse();
    assertThat(row.scopeKey).isEqualTo(model.scopeKey());
    assertThat(row.processInstanceKey).isEqualTo(model.processInstanceKey());
    assertThat(row.rootProcessInstanceKey).isEqualTo(model.rootProcessInstanceKey());
    assertThat(row.storageOrdinal).isEqualTo(3);
    assertThat(row.processDefinitionKey).isEqualTo(model.processDefinitionKey());
    assertThat(row.processDefinitionId).isEqualTo(model.processDefinitionId());
    assertThat(row.tenantId).isEqualTo(model.tenantId());
    assertThat(row.timestampIsSet).isTrue();
    assertThat(row.operationType).isEqualTo("UPDATE");
    assertThat(row.variableOperationType).isEqualTo("JOB_COMPLETION");
    assertThat(row.elementInstanceKey).isEqualTo(model.elementInstanceKey());
    assertThat(row.elementId).isEqualTo(model.elementId());
    assertThat(row.actorType).isEqualTo("CLIENT");
    assertThat(row.actorId).isEqualTo(model.actorId());
    assertThat(row.agentElementId).isEqualTo(model.agentElementId());
    assertThat(row.itemIndex).isEqualTo(7);
  }

  @TestTemplate
  public void shouldStoreNullForOptionalColumns(final CamundaRdbmsTestApplication testApplication)
      throws SQLException {
    // given
    final var model = createRandomVariableHistoryItem(b -> b);

    // when
    withMapper(testApplication, mapper -> mapper.insert(new BatchInsertDto<>(List.of(model))));

    // then
    final var row = readRow(testApplication, model.variableHistoryItemKey());
    assertThat(row.fullValue).isNull();
    assertThat(row.rootProcessInstanceKey).isNull();
    assertThat(row.storageOrdinal).isNull();
    assertThat(row.elementInstanceKey).isNull();
    assertThat(row.elementId).isNull();
    assertThat(row.actorId).isNull();
    assertThat(row.agentElementId).isNull();
    assertThat(row.itemIndex).isNull();
  }

  @TestTemplate
  public void shouldStoreValuePreviewAndFullValue(final CamundaRdbmsTestApplication testApplication)
      throws SQLException {
    // given: a value longer than the preview size of the database vendor
    final var vendorProperties = bundle(testApplication).vendorDatabaseProperties();
    final var previewSize = vendorProperties.variableValuePreviewSize();
    final var fullValue = generateRandomString(previewSize + 100);
    final var model =
        createRandomVariableHistoryItem(b -> b.value(fullValue))
            .truncateValue(previewSize, vendorProperties.charColumnMaxBytes());

    // when
    withMapper(testApplication, mapper -> mapper.insert(new BatchInsertDto<>(List.of(model))));

    // then
    final var row = readRow(testApplication, model.variableHistoryItemKey());
    assertThat(row.value).isEqualTo(fullValue.substring(0, previewSize));
    assertThat(row.fullValue).isEqualTo(fullValue);
    assertThat(row.isPreview).isTrue();
  }

  @TestTemplate
  public void shouldWriteThroughRegisteredWriter(final CamundaRdbmsTestApplication testApplication)
      throws SQLException {
    // given: two changes of one variable, and a value longer than the vendor's preview size
    final var rdbmsWriters = testApplication.getRdbmsService().createWriter(PARTITION_ID);
    final var previewSize =
        bundle(testApplication).vendorDatabaseProperties().variableValuePreviewSize();
    final var fullValue = generateRandomString(previewSize + 100);
    final long variableKey = nextKey();
    final var firstChange =
        createRandomVariableHistoryItem(
            b -> b.variableKey(variableKey).operationType(VariableHistoryItemOperationType.CREATE));
    final var secondChange =
        createRandomVariableHistoryItem(
            b -> b.variableKey(variableKey).operationType(VariableHistoryItemOperationType.UPDATE));
    final var longValueChange = createRandomVariableHistoryItem(b -> b.value(fullValue));

    // when
    final var writer = rdbmsWriters.getVariableHistoryWriter();
    writer.create(firstChange);
    writer.create(secondChange);
    writer.create(longValueChange);
    rdbmsWriters.flush();

    // then: both changes of the variable are separate rows
    assertThat(countRows(testApplication, "VAR_KEY", variableKey)).isEqualTo(2);
    // and the long value is cut to the preview size, with the full value kept
    final var row = readRow(testApplication, longValueChange.variableHistoryItemKey());
    assertThat(row.value).isEqualTo(fullValue.substring(0, previewSize));
    assertThat(row.fullValue).isEqualTo(fullValue);
    assertThat(row.isPreview).isTrue();
  }

  @TestTemplate
  public void shouldDeleteOnlyRowsOfGivenProcessInstances(
      final CamundaRdbmsTestApplication testApplication) throws SQLException {
    // given
    final long deletedInstance1 = nextKey();
    final long deletedInstance2 = nextKey();
    final long keptInstance = nextKey();
    final long keptChildInstance = nextKey();
    insertRowsFor(testApplication, deletedInstance1, 3);
    insertRowsFor(testApplication, deletedInstance2, 2);
    insertRowsFor(testApplication, keptInstance, 2);
    // only its root matches a deleted instance, so a delete by process instance must keep it
    insertRowsFor(testApplication, keptChildInstance, deletedInstance1, 2);

    // when
    final int deleted =
        callMapper(
            testApplication,
            mapper ->
                mapper.deleteProcessInstanceRelatedData(
                    new DeleteProcessInstanceRelatedDataDto(
                        List.of(deletedInstance1, deletedInstance2), DELETE_LIMIT)));

    // then
    assertThat(deleted).isEqualTo(5);
    assertThat(countRows(testApplication, "PROCESS_INSTANCE_KEY", deletedInstance1)).isZero();
    assertThat(countRows(testApplication, "PROCESS_INSTANCE_KEY", deletedInstance2)).isZero();
    assertThat(countRows(testApplication, "PROCESS_INSTANCE_KEY", keptInstance)).isEqualTo(2);
    assertThat(countRows(testApplication, "PROCESS_INSTANCE_KEY", keptChildInstance)).isEqualTo(2);
  }

  @TestTemplate
  public void shouldDeleteAtMostLimitRowsOfProcessInstance(
      final CamundaRdbmsTestApplication testApplication) throws SQLException {
    // given
    final long processInstanceKey = nextKey();
    insertRowsFor(testApplication, processInstanceKey, 5);

    // when
    final int deleted =
        callMapper(
            testApplication,
            mapper ->
                mapper.deleteProcessInstanceRelatedData(
                    new DeleteProcessInstanceRelatedDataDto(List.of(processInstanceKey), 2)));

    // then
    assertThat(deleted).isEqualTo(2);
    assertThat(countRows(testApplication, "PROCESS_INSTANCE_KEY", processInstanceKey)).isEqualTo(3);
  }

  @TestTemplate
  public void shouldDeleteOnlyRowsOfGivenRootProcessInstances(
      final CamundaRdbmsTestApplication testApplication) throws SQLException {
    // given: the rows of the deleted root belong to the root itself and to a child instance
    final long deletedRoot = nextKey();
    final long keptRoot = nextKey();
    insertRowsFor(testApplication, deletedRoot, deletedRoot, 2);
    insertRowsFor(testApplication, nextKey(), deletedRoot, 2);
    insertRowsFor(testApplication, keptRoot, keptRoot, 2);

    // when
    final int deleted =
        callMapper(
            testApplication,
            mapper ->
                mapper.deleteRootProcessInstanceRelatedData(
                    new DeleteRootProcessInstanceRelatedDataDto(
                        List.of(deletedRoot), DELETE_LIMIT)));

    // then
    assertThat(deleted).isEqualTo(4);
    assertThat(countRows(testApplication, "ROOT_PROCESS_INSTANCE_KEY", deletedRoot)).isZero();
    assertThat(countRows(testApplication, "ROOT_PROCESS_INSTANCE_KEY", keptRoot)).isEqualTo(2);
  }

  private static void insertRowsFor(
      final CamundaRdbmsTestApplication testApplication,
      final long processInstanceKey,
      final int count) {
    insertRowsFor(testApplication, processInstanceKey, processInstanceKey, count);
  }

  private static void insertRowsFor(
      final CamundaRdbmsTestApplication testApplication,
      final long processInstanceKey,
      final long rootProcessInstanceKey,
      final int count) {
    final var models =
        IntStream.range(0, count)
            .mapToObj(
                i ->
                    createRandomVariableHistoryItem(
                        b ->
                            b.processInstanceKey(processInstanceKey)
                                .rootProcessInstanceKey(rootProcessInstanceKey)))
            .toList();
    withMapper(testApplication, mapper -> mapper.insert(new BatchInsertDto<>(models)));
  }

  private static RdbmsMapperBundle bundle(final CamundaRdbmsTestApplication testApplication) {
    final Map<String, RdbmsMapperBundle> bundles = testApplication.bean("rdbmsMapperBundles");
    return bundles.get(DEFAULT_PHYSICAL_TENANT_ID);
  }

  private static void withMapper(
      final CamundaRdbmsTestApplication testApplication,
      final Consumer<VariableHistoryMapper> action) {
    callMapper(
        testApplication,
        mapper -> {
          action.accept(mapper);
          return null;
        });
  }

  /**
   * Runs the call in its own transaction. The connection pool does not auto commit, so the session
   * must commit, and it only does so when it was not opened with auto commit.
   */
  private static <R> R callMapper(
      final CamundaRdbmsTestApplication testApplication,
      final Function<VariableHistoryMapper, R> call) {
    try (final var session = bundle(testApplication).sqlSessionFactory().openSession()) {
      final R result = call.apply(session.getMapper(VariableHistoryMapper.class));
      session.commit();
      return result;
    }
  }

  private static long countRows(
      final CamundaRdbmsTestApplication testApplication, final String column, final long key)
      throws SQLException {
    try (final var connection = testApplication.bean(DataSource.class).getConnection();
        final var statement =
            connection.prepareStatement(
                "SELECT COUNT(*) FROM VARIABLE_HISTORY WHERE " + column + " = ?")) {
      statement.setLong(1, key);
      try (final var resultSet = statement.executeQuery()) {
        resultSet.next();
        return resultSet.getLong(1);
      }
    }
  }

  private static Row readRow(
      final CamundaRdbmsTestApplication testApplication, final long variableHistoryItemKey)
      throws SQLException {
    try (final var connection = testApplication.bean(DataSource.class).getConnection();
        final var statement =
            connection.prepareStatement(
                "SELECT * FROM VARIABLE_HISTORY WHERE VARIABLE_HISTORY_ITEM_KEY = ?")) {
      statement.setLong(1, variableHistoryItemKey);
      try (final var rs = statement.executeQuery()) {
        assertThat(rs.next()).as("row of key %d", variableHistoryItemKey).isTrue();
        final var row = new Row();
        row.variableKey = rs.getLong("VAR_KEY");
        row.name = rs.getString("VAR_NAME");
        row.value = rs.getString("VAR_VALUE");
        row.fullValue = rs.getString("VAR_FULL_VALUE");
        row.isPreview = rs.getBoolean("IS_PREVIEW");
        row.scopeKey = rs.getLong("SCOPE_KEY");
        row.processInstanceKey = rs.getLong("PROCESS_INSTANCE_KEY");
        row.rootProcessInstanceKey = rs.getObject("ROOT_PROCESS_INSTANCE_KEY", Long.class);
        row.storageOrdinal = rs.getObject("STORAGE_ORDINAL", Integer.class);
        row.processDefinitionKey = rs.getLong("PROCESS_DEFINITION_KEY");
        row.processDefinitionId = rs.getString("PROCESS_DEFINITION_ID");
        row.tenantId = rs.getString("TENANT_ID");
        row.timestampIsSet = rs.getTimestamp("TIMESTAMP") != null;
        row.operationType = rs.getString("OPERATION_TYPE");
        row.variableOperationType = rs.getString("VARIABLE_OPERATION_TYPE");
        row.elementInstanceKey = rs.getObject("ELEMENT_INSTANCE_KEY", Long.class);
        row.elementId = rs.getString("ELEMENT_ID");
        row.actorType = rs.getString("ACTOR_TYPE");
        row.actorId = rs.getString("ACTOR_ID");
        row.agentElementId = rs.getString("AGENT_ELEMENT_ID");
        row.itemIndex = rs.getObject("ITEM_INDEX", Integer.class);
        return row;
      }
    }
  }

  /** The columns of one row, as stored. */
  private static final class Row {
    long variableKey;
    String name;
    String value;
    String fullValue;
    boolean isPreview;
    long scopeKey;
    long processInstanceKey;
    Long rootProcessInstanceKey;
    Integer storageOrdinal;
    long processDefinitionKey;
    String processDefinitionId;
    String tenantId;
    boolean timestampIsSet;
    String operationType;
    String variableOperationType;
    Long elementInstanceKey;
    String elementId;
    String actorType;
    String actorId;
    String agentElementId;
    Integer itemIndex;
  }
}
