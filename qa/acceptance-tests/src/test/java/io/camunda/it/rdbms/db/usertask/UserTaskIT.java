/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.usertask;

import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.generateRandomString;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.nextKey;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.resourceAccessChecksFromResourceIds;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.resourceAccessChecksFromTenantIds;
import static io.camunda.it.rdbms.db.fixtures.UserTaskFixtures.createAndSaveRandomUserTasks;
import static io.camunda.it.rdbms.db.fixtures.UserTaskFixtures.createAndSaveUserTask;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.application.commons.rdbms.RdbmsDataSources;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.db.rdbms.LiquibaseSchemaManager;
import io.camunda.db.rdbms.PerTenantSchemaConfig;
import io.camunda.db.rdbms.RdbmsService;
import io.camunda.db.rdbms.read.service.UserTaskDbReader;
import io.camunda.db.rdbms.write.RdbmsWriters;
import io.camunda.db.rdbms.write.domain.UserTaskDbModel;
import io.camunda.db.rdbms.write.domain.UserTaskDbModel.UserTaskState;
import io.camunda.db.rdbms.write.domain.VariableDbModel;
import io.camunda.it.rdbms.db.fixtures.ProcessDefinitionFixtures;
import io.camunda.it.rdbms.db.fixtures.UserTaskFixtures;
import io.camunda.it.rdbms.db.fixtures.VariableFixtures;
import io.camunda.it.rdbms.db.util.CamundaRdbmsInvocationContextProviderExtension;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.search.entities.UserTaskEntity;
import io.camunda.search.filter.Operation;
import io.camunda.search.filter.UntypedOperation;
import io.camunda.search.filter.UserTaskFilter;
import io.camunda.search.filter.VariableValueFilter;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.query.UserTaskQuery;
import io.camunda.search.sort.UserTaskSort;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.auth.condition.AuthorizationConditions;
import io.camunda.security.core.authz.AuthorizationCheck;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.security.core.authz.TenantCheck;
import java.sql.ResultSetMetaData;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.assertj.core.data.TemporalUnitWithinOffset;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

@Tag("rdbms")
@ExtendWith(CamundaRdbmsInvocationContextProviderExtension.class)
public class UserTaskIT {

  public static final int PARTITION_ID = 0;
  public static final OffsetDateTime NOW = OffsetDateTime.now();

  @TestTemplate
  public void shouldCreateAndFindUserTaskByKey(final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final var instance = rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get();
    assertUserTaskEntity(instance, userTask);
  }

  @TestTemplate
  public void shouldCreateAndFindUserTaskByKeyWithCustomHeader(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.customHeaders(Map.of("headerKey", "headerValue")));
    createAndSaveUserTask(rdbmsService, userTask);

    final var instance = rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get();
    assertUserTaskEntity(instance, userTask);
    assertThat(instance.customHeaders()).containsExactly(entry("headerKey", "headerValue"));
  }

  @TestTemplate
  public void shouldCreateAndFindUserTaskWithoutCandidatesByKey(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.candidateGroups(null).candidateUsers(null));
    createAndSaveUserTask(rdbmsService, userTask);

    final var instance = rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get();
    assertUserTaskEntity(instance, userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskWithoutSuspensionStateAsNotSuspended(
      final CamundaRdbmsTestApplication testApplication) throws Exception {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    // tasks written before the column existed, or by an older node during a rolling upgrade,
    // hold NULL there
    try (final var connection = testApplication.bean(DataSource.class).getConnection();
        final var statement =
            connection.prepareStatement(
                "UPDATE USER_TASK SET IS_SUSPENDED = NULL WHERE USER_TASK_KEY = ?")) {
      statement.setLong(1, userTask.userTaskKey());
      statement.executeUpdate();
    }

    // when
    final var instance = rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get();

    // then
    assertThat(instance.isSuspended()).isFalse();
  }

  @TestTemplate
  public void shouldFindUserTaskByIsSuspendedTrue(final CamundaRdbmsTestApplication testApplication)
      throws Exception {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final long processInstanceKey = nextKey();
    final var suspended =
        createUserTasksWithEachSuspensionState(testApplication, processInstanceKey);

    // when
    final var searchResult = searchUserTasksByIsSuspended(rdbmsService, processInstanceKey, true);

    // then
    assertThat(searchResult.items())
        .extracting(UserTaskEntity::userTaskKey)
        .containsExactly(suspended.userTaskKey());
  }

  @TestTemplate
  public void shouldFindUserTaskByIsSuspendedFalseIncludingNull(
      final CamundaRdbmsTestApplication testApplication) throws Exception {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final long processInstanceKey = nextKey();
    final var suspended =
        createUserTasksWithEachSuspensionState(testApplication, processInstanceKey);

    // when
    final var searchResult = searchUserTasksByIsSuspended(rdbmsService, processInstanceKey, false);

    // then
    assertThat(searchResult.items())
        .hasSize(2)
        .extracting(UserTaskEntity::userTaskKey)
        .doesNotContain(suspended.userTaskKey());
  }

  @TestTemplate
  public void shouldFindUserTasksByRootProcessInstanceKey(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final long rootProcessInstanceKey = nextKey();
    final var inRoot =
        UserTaskFixtures.createRandomized(
            b ->
                b.processInstanceKey(rootProcessInstanceKey)
                    .rootProcessInstanceKey(rootProcessInstanceKey));
    final var inCalledProcess =
        UserTaskFixtures.createRandomized(
            b -> b.processInstanceKey(nextKey()).rootProcessInstanceKey(rootProcessInstanceKey));
    final var inOtherRoot =
        UserTaskFixtures.createRandomized(b -> b.rootProcessInstanceKey(nextKey()));
    createAndSaveUserTask(rdbmsService, inRoot);
    createAndSaveUserTask(rdbmsService, inCalledProcess);
    createAndSaveUserTask(rdbmsService, inOtherRoot);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .rootProcessInstanceKeys(rootProcessInstanceKey)
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.items())
        .extracting(UserTaskEntity::userTaskKey)
        .containsExactlyInAnyOrder(inRoot.userTaskKey(), inCalledProcess.userTaskKey());
  }

  @TestTemplate
  public void shouldNotMatchUserTasksWithoutRootProcessInstanceKeyByNegatedOperators(
      final CamundaRdbmsTestApplication testApplication) {
    // given - a task exported before 8.9 has no root process instance key
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final long rootA = nextKey();
    final long rootB = nextKey();
    final var inRootA = UserTaskFixtures.createRandomized(b -> b.rootProcessInstanceKey(rootA));
    final var inRootB = UserTaskFixtures.createRandomized(b -> b.rootProcessInstanceKey(rootB));
    final var withoutRoot = UserTaskFixtures.createRandomized(b -> b.rootProcessInstanceKey(null));
    createAndSaveUserTask(rdbmsService, inRootA);
    createAndSaveUserTask(rdbmsService, inRootB);
    createAndSaveUserTask(rdbmsService, withoutRoot);
    final var keys =
        new Long[] {inRootA.userTaskKey(), inRootB.userTaskKey(), withoutRoot.userTaskKey()};

    // when
    final var notEquals = searchRootKeyOperations(rdbmsService, keys, Operation.neq(rootA));
    final var notIn = searchRootKeyOperations(rdbmsService, keys, Operation.notIn(rootB));
    final var notExists = searchRootKeyOperations(rdbmsService, keys, Operation.exists(false));

    // then - NULL never matches != or NOT IN; $exists: false finds it
    assertThat(notEquals).containsExactly(inRootB.userTaskKey());
    assertThat(notIn).containsExactly(inRootA.userTaskKey());
    assertThat(notExists).containsExactly(withoutRoot.userTaskKey());
  }

  private static java.util.List<Long> searchRootKeyOperations(
      final RdbmsService rdbmsService, final Long[] userTaskKeys, final Operation<Long> operation) {
    return rdbmsService
        .getUserTaskReader()
        .search(
            new UserTaskQuery(
                new UserTaskFilter.Builder()
                    .userTaskKeys(userTaskKeys)
                    .rootProcessInstanceKeyOperations(operation)
                    .build(),
                UserTaskSort.of(b -> b),
                SearchQueryPage.of(b -> b.from(0).size(10))))
        .items()
        .stream()
        .map(UserTaskEntity::userTaskKey)
        .toList();
  }

  @TestTemplate
  public void shouldMarkAndClearUserTaskSuspension(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    final RdbmsWriters writer = rdbmsService.createWriter(1L);

    // when
    writer.getUserTaskWriter().updateSuspended(userTask.userTaskKey(), true);
    writer.flush();

    // then
    assertThat(rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get())
        .satisfies(instance -> assertThat(instance.isSuspended()).isTrue());

    // when
    writer.getUserTaskWriter().updateSuspended(userTask.userTaskKey(), false);
    writer.flush();

    // then
    assertThat(rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get())
        .satisfies(instance -> assertThat(instance.isSuspended()).isFalse());
  }

  @TestTemplate
  public void shouldUpdateAndFindUserTaskByKey(final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final UserTaskDbModel updatedModel =
        userTask.toBuilder().state(UserTaskState.COMPLETED).completionDate(NOW.plusDays(2)).build();
    final RdbmsWriters writer = rdbmsService.createWriter(1L);
    writer.getUserTaskWriter().update(updatedModel);
    writer.flush();

    final var instance = rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get();
    assertUserTaskEntity(instance, updatedModel);
  }

  @TestTemplate
  public void shouldUpdateAndFindUserTaskWithoutCandidatesByKey(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.candidateGroups(null).candidateUsers(null));
    createAndSaveUserTask(rdbmsService, userTask);

    final UserTaskDbModel updatedModel =
        userTask.toBuilder()
            .state(UserTaskState.COMPLETED)
            .completionDate(NOW.plusDays(2))
            .assignee("newAssignee")
            .priority(2)
            .dueDate(NOW.plusDays(3))
            .followUpDate(NOW.plusDays(4))
            .build();
    final RdbmsWriters writer = rdbmsService.createWriter(1L);
    writer.getUserTaskWriter().update(updatedModel);
    writer.flush();

    final var instance = rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get();
    assertUserTaskEntity(instance, updatedModel);
  }

  @TestTemplate
  public void shouldDeletingExistingCandidates(final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final UserTaskDbModel updatedModel =
        userTask.toBuilder().candidateGroups(null).candidateUsers(null).build();
    final RdbmsWriters writer = rdbmsService.createWriter(1L);
    writer.getUserTaskWriter().update(updatedModel);
    writer.flush();

    final var instance = rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get();
    assertUserTaskEntity(instance, updatedModel);
  }

  @TestTemplate
  public void shouldUpdateCandidateUserAndGroupAndFindByKey(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final RdbmsWriters rdbmsWriters = rdbmsService.createWriter(1L);

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsWriters, userTask);

    final UserTaskDbModel updatedModel =
        userTask.toBuilder()
            .candidateUsers(List.of("user1", "user2", "user3"))
            .candidateGroups(List.of("group1", "group2"))
            .build();
    rdbmsWriters.getUserTaskWriter().update(updatedModel);
    rdbmsWriters.flush();

    final var instance = rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get();
    assertUserTaskEntity(instance, updatedModel);
  }

  @TestTemplate
  public void shouldFindAllUserTasksPagedWithHasMoreHits(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final String processDefinitionId = UUID.randomUUID().toString();
    createAndSaveRandomUserTasks(
        rdbmsService, 120, b -> b.processDefinitionId(processDefinitionId));

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder().processDefinitionIds(processDefinitionId).build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(5))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(100);
    assertThat(searchResult.hasMoreTotalItems()).isEqualTo(true);
    assertThat(searchResult.items()).hasSize(5);
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessInstanceKey(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .processInstanceKeys(userTask.processInstanceKey())
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessDefinitionIdEq(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String processDefinitionId = generateRandomString("processDefinitionId");
    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.processDefinitionId(processDefinitionId));
    createAndSaveUserTask(rdbmsService, userTask);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .processDefinitionIdOperations(Operation.eq(processDefinitionId))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessDefinitionIdNeq(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String tenantId = generateRandomString("tenant");
    final String processDefinitionIdA = generateRandomString("proc-a");
    final String processDefinitionIdB = generateRandomString("proc-b");
    final UserTaskDbModel taskA =
        UserTaskFixtures.createRandomized(
            b -> b.tenantId(tenantId).processDefinitionId(processDefinitionIdA));
    final UserTaskDbModel taskB =
        UserTaskFixtures.createRandomized(
            b -> b.tenantId(tenantId).processDefinitionId(processDefinitionIdB));
    createAndSaveUserTask(rdbmsService, taskA);
    createAndSaveUserTask(rdbmsService, taskB);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .tenantIds(tenantId)
                        .processDefinitionIdOperations(Operation.neq(processDefinitionIdA))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), taskB);
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessDefinitionIdLike(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String prefix = generateRandomString("order-process");
    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.processDefinitionId(prefix + "-v1"));
    createAndSaveUserTask(rdbmsService, userTask);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .processDefinitionIdOperations(Operation.like(prefix + "*"))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByBusinessIdEq(final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String businessId = generateRandomString("businessId");
    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.businessId(businessId));
    createAndSaveUserTask(rdbmsService, userTask);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .businessIdOperations(Operation.eq(businessId))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByBusinessIdLike(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String prefix = generateRandomString("business-transaction");
    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.businessId(prefix + "-v1"));
    createAndSaveUserTask(rdbmsService, userTask);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .businessIdOperations(Operation.like(prefix + "*"))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByDisplayNameEq(final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String displayName = generateRandomString("displayName");
    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.displayName(displayName));
    createAndSaveUserTask(rdbmsService, userTask);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .displayNameOperations(Operation.eq(displayName))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByDisplayNameLike(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String prefix = generateRandomString("display-name");
    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.displayName(prefix + "-v1"));
    createAndSaveUserTask(rdbmsService, userTask);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .displayNameOperations(Operation.like(prefix + "*"))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByDisplayNameExists(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final UserTaskDbModel withDisplayName = UserTaskFixtures.createRandomized();
    final UserTaskDbModel withoutDisplayName =
        UserTaskFixtures.createRandomized(b -> b.displayName(null));
    createAndSaveUserTask(rdbmsService, withDisplayName);
    createAndSaveUserTask(rdbmsService, withoutDisplayName);
    final Long[] userTaskKeys =
        new Long[] {withDisplayName.userTaskKey(), withoutDisplayName.userTaskKey()};

    // when
    final var existing = searchUserTasksByDisplayNameExists(rdbmsService, userTaskKeys, true);
    final var missing = searchUserTasksByDisplayNameExists(rdbmsService, userTaskKeys, false);

    // then
    assertThat(existing.items())
        .extracting(UserTaskEntity::userTaskKey)
        .containsExactly(withDisplayName.userTaskKey());
    assertThat(missing.items())
        .extracting(UserTaskEntity::userTaskKey)
        .containsExactly(withoutDisplayName.userTaskKey());
  }

  @TestTemplate
  public void shouldAddDisplayNameColumnToExistingUserTaskTable(
      final CamundaRdbmsTestApplication testApplication) throws Exception {
    // given a task stored while USER_TASK still had no DISPLAY_NAME column: the column is dropped
    // and its changeset forgotten, which leaves the table as it was before the upgrade
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    final var dataSource = testApplication.bean(DataSource.class);
    try (final var connection = dataSource.getConnection();
        final var statement = connection.createStatement()) {
      statement.execute("ALTER TABLE USER_TASK DROP COLUMN DISPLAY_NAME");
      statement.execute("DELETE FROM DATABASECHANGELOG WHERE ID = 'add_display_name_to_user_task'");
      if (!connection.getAutoCommit()) {
        connection.commit();
      }
    }

    // when the schema is migrated again, as on the start of the upgraded application
    final var vendorProperties =
        testApplication
            .bean(RdbmsDataSources.class)
            .vendorPropertiesFor(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
    new LiquibaseSchemaManager(
            new PerTenantSchemaConfig(
                dataSource, vendorProperties, "", true, Duration.ofMinutes(5)),
            readSchemaVersion(dataSource))
        .initialize();

    // then the column is back, nullable and as wide as the other user-text columns, and the task
    // stored before it existed has no display name
    try (final var connection = dataSource.getConnection();
        final var statement =
            connection.prepareStatement(
                "SELECT NAME, DISPLAY_NAME FROM USER_TASK WHERE USER_TASK_KEY = ?")) {
      statement.setLong(1, userTask.userTaskKey());
      try (final var resultSet = statement.executeQuery()) {
        final var metaData = resultSet.getMetaData();
        assertThat(metaData.isNullable(2)).isEqualTo(ResultSetMetaData.columnNullable);
        assertThat(metaData.getPrecision(2)).isEqualTo(metaData.getPrecision(1));
        assertThat(resultSet.next()).isTrue();
        assertThat(resultSet.getString("DISPLAY_NAME")).isNull();
      }
    }
    final var instance = rdbmsService.getUserTaskReader().findOne(userTask.userTaskKey()).get();
    assertThat(instance.displayName()).isNull();
  }

  private static String readSchemaVersion(final DataSource dataSource) throws Exception {
    try (final var connection = dataSource.getConnection();
        final var statement = connection.createStatement();
        final var resultSet = statement.executeQuery("SELECT VERSION FROM RDBMS_SCHEMA_VERSION")) {
      assertThat(resultSet.next()).isTrue();
      return resultSet.getString(1);
    }
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessDefinitionKeyNeq(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String tenantId = generateRandomString("tenant");
    final UserTaskDbModel taskA = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    final UserTaskDbModel taskB = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    createAndSaveUserTask(rdbmsService, taskA);
    createAndSaveUserTask(rdbmsService, taskB);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .tenantIds(tenantId)
                        .processDefinitionKeyOperations(Operation.neq(taskA.processDefinitionKey()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), taskB);
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessDefinitionKeyIn(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String tenantId = generateRandomString("tenant");
    final UserTaskDbModel taskA = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    final UserTaskDbModel taskB = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    final UserTaskDbModel taskC = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    createAndSaveUserTask(rdbmsService, taskA);
    createAndSaveUserTask(rdbmsService, taskB);
    createAndSaveUserTask(rdbmsService, taskC);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .tenantIds(tenantId)
                        .processDefinitionKeyOperations(
                            Operation.in(
                                taskA.processDefinitionKey(), taskB.processDefinitionKey()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(2);
    assertThat(searchResult.items()).hasSize(2);
    assertThat(searchResult.items().stream().map(UserTaskEntity::userTaskKey))
        .containsExactlyInAnyOrder(taskA.userTaskKey(), taskB.userTaskKey());
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessInstanceKeyNeq(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String tenantId = generateRandomString("tenant");
    final UserTaskDbModel taskA = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    final UserTaskDbModel taskB = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    createAndSaveUserTask(rdbmsService, taskA);
    createAndSaveUserTask(rdbmsService, taskB);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .tenantIds(tenantId)
                        .processInstanceKeyOperations(Operation.neq(taskA.processInstanceKey()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), taskB);
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessInstanceKeyIn(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String tenantId = generateRandomString("tenant");
    final UserTaskDbModel taskA = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    final UserTaskDbModel taskB = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    final UserTaskDbModel taskC = UserTaskFixtures.createRandomized(b -> b.tenantId(tenantId));
    createAndSaveUserTask(rdbmsService, taskA);
    createAndSaveUserTask(rdbmsService, taskB);
    createAndSaveUserTask(rdbmsService, taskC);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .tenantIds(tenantId)
                        .processInstanceKeyOperations(
                            Operation.in(taskA.processInstanceKey(), taskB.processInstanceKey()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    // then
    assertThat(searchResult.total()).isEqualTo(2);
    assertThat(searchResult.items()).hasSize(2);
    assertThat(searchResult.items().stream().map(UserTaskEntity::userTaskKey))
        .containsExactlyInAnyOrder(taskA.userTaskKey(), taskB.userTaskKey());
  }

  @TestTemplate
  public void shouldFindUserTaskByAuthorizedResourceId(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                resourceAccessChecksFromResourceIds(
                    AuthorizationResourceType.PROCESS_DEFINITION, userTask.processDefinitionId()));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByAuthorizedTenantId(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b), resourceAccessChecksFromTenantIds(userTask.tenantId()));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByPropertyBasedAuthorizationWithAssignee(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        RequiredAuthorization.of(b -> b.userTask().read().authorizedByAssignee())),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(builder -> builder.user(userTask.assignee()))));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByPropertyBasedAuthorizationWithCandidateUser(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    // when - authenticate as the first candidate user
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        RequiredAuthorization.of(
                            b -> b.userTask().read().authorizedByCandidateUsers())),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(
                        builder -> builder.user(userTask.candidateUsers().getFirst()))));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByPropertyBasedAuthorizationWithCandidateGroup(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    // when - authenticate with the first candidate group
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        RequiredAuthorization.of(
                            b -> b.userTask().read().authorizedByCandidateGroups())),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(
                        builder ->
                            builder.groupIds(List.of(userTask.candidateGroups().getFirst())))));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindNoUserTaskByCandidateGroupsAuthorizationWhenCallerHasNoGroups(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    createAndSaveRandomUserTasks(rdbmsService);

    // when - the only grant is property-based on candidateGroups, the caller has no groups
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        RequiredAuthorization.of(
                            b -> b.userTask().read().authorizedByCandidateGroups())),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(
                        builder -> builder.user(generateRandomString("user")))));

    // then
    assertThat(searchResult.total()).isZero();
    assertThat(searchResult.items()).isEmpty();
  }

  @TestTemplate
  public void shouldFindNoUserTaskByAssigneeAuthorizationWhenCallerHasNoUsername(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    createAndSaveRandomUserTasks(rdbmsService);

    // when - the only grant is property-based on assignee, the caller is a client without username
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        RequiredAuthorization.of(b -> b.userTask().read().authorizedByAssignee())),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(
                        builder -> builder.clientId(generateRandomString("client")))));

    // then
    assertThat(searchResult.total()).isZero();
    assertThat(searchResult.items()).isEmpty();
  }

  @TestTemplate
  public void shouldFindNoUserTaskByCandidateUsersAuthorizationWhenCallerHasNoUsername(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    createAndSaveRandomUserTasks(rdbmsService);

    // when - the only grant is property-based on candidateUsers, the caller has no username
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        RequiredAuthorization.of(
                            b -> b.userTask().read().authorizedByCandidateUsers())),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(
                        builder -> builder.clientId(generateRandomString("client")))));

    // then
    assertThat(searchResult.total()).isZero();
    assertThat(searchResult.items()).isEmpty();
  }

  @TestTemplate
  public void shouldFindNoUserTaskByUserTaskAuthorizationWithNonNumericResourceId(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    createAndSaveRandomUserTasks(rdbmsService);

    // when - the only grant is on a user task resource ID that is not a user task key
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        RequiredAuthorization.of(b -> b.userTask().read().resourceId("abc"))),
                    TenantCheck.disabled()));

    // then
    assertThat(searchResult.total()).isZero();
    assertThat(searchResult.items()).isEmpty();
  }

  @TestTemplate
  public void shouldFindSeveralUserTaskByPropertyBasedAuthorizationWithCandidateGroups(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final String group = generateRandomString("my_group");
    final UserTaskDbModel task1 =
        UserTaskFixtures.createRandomized(b -> b.candidateGroups(List.of(group)));
    final UserTaskDbModel task2 =
        UserTaskFixtures.createRandomized(b -> b.candidateGroups(List.of(group)));
    createAndSaveUserTask(rdbmsService, task1);
    createAndSaveUserTask(rdbmsService, task2);
    createAndSaveRandomUserTasks(rdbmsService);

    // when - authenticate with the candidate group that matches both tasks
    final var userGroups = List.of(group, generateRandomString("unrelatedGroup"));
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        RequiredAuthorization.of(
                            b -> b.userTask().read().authorizedByCandidateGroups())),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(builder -> builder.groupIds(userGroups))));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(2);
    assertThat(searchResult.items()).hasSize(2);
    assertThat(searchResult.items())
        .extracting(UserTaskEntity::userTaskKey)
        .containsExactlyInAnyOrder(task1.userTaskKey(), task2.userTaskKey());
  }

  @TestTemplate
  public void shouldFindUserTaskByPropertyBasedAuthorizationCombiningMultipleProperties(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    // Create three tasks - we'll make them all match a single user authentication
    final UserTaskDbModel task1 = UserTaskFixtures.createRandomized();
    final UserTaskDbModel task2 =
        UserTaskFixtures.createRandomized(b -> b.candidateUsers(List.of(task1.assignee())));
    final UserTaskDbModel task3 = UserTaskFixtures.createRandomized();

    createAndSaveUserTask(rdbmsService, task1);
    createAndSaveUserTask(rdbmsService, task2);
    createAndSaveUserTask(rdbmsService, task3);
    createAndSaveRandomUserTasks(rdbmsService);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        RequiredAuthorization.of(
                            b ->
                                b.userTask()
                                    .read()
                                    .authorizedByAssignee()
                                    .or()
                                    .authorizedByCandidateUsers()
                                    .or()
                                    .authorizedByCandidateGroups())),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(
                        builder ->
                            builder
                                // matches task1 by assignee and task2 by candidate user
                                .user(task1.assignee())
                                // matches task3 by candidate group
                                .groupIds(List.of(task3.candidateGroups().getFirst())))));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(3);
    assertThat(searchResult.items()).hasSize(3);
    assertThat(searchResult.items())
        .extracting(UserTaskEntity::userTaskKey)
        .containsExactlyInAnyOrder(task1.userTaskKey(), task2.userTaskKey(), task3.userTaskKey());
  }

  @TestTemplate
  public void shouldFindUserTaskByCompositeAuthorizationWhenBothBranchesMatch(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    // create another user task to ensure only the intended one is matched
    createAndSaveUserTask(rdbmsService, UserTaskFixtures.createRandomized());

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        // both branches match the user task
                        AuthorizationConditions.anyOf(
                            RequiredAuthorization.of(
                                b ->
                                    b.processDefinition()
                                        .resourceId(userTask.processDefinitionId())),
                            RequiredAuthorization.of(
                                b ->
                                    b.userTask()
                                        .read()
                                        .resourceId(String.valueOf(userTask.userTaskKey()))))),
                    TenantCheck.disabled()));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByCompositeAuthorizationWhenOnlyProcessDefinitionMatches(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    // create another user task to ensure only the intended one is matched
    createAndSaveUserTask(rdbmsService, UserTaskFixtures.createRandomized());

    final long nonExistentTaskKey = 99993999992L;

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        AuthorizationConditions.anyOf(
                            // only process definition branch matches
                            RequiredAuthorization.of(
                                b ->
                                    b.processDefinition()
                                        .resourceId(userTask.processDefinitionId())),
                            RequiredAuthorization.of(
                                b ->
                                    b.userTask()
                                        .read()
                                        .resourceId(String.valueOf(nonExistentTaskKey))))),
                    TenantCheck.disabled()));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByCompositeAuthorizationWhenOnlyUserTaskMatches(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    // create another user task to ensure only the intended one is matched
    createAndSaveUserTask(rdbmsService, UserTaskFixtures.createRandomized());

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        AuthorizationConditions.anyOf(
                            RequiredAuthorization.of(
                                b -> b.processDefinition().resourceId("non-existent-process-def")),
                            // only user task branch matches
                            RequiredAuthorization.of(
                                b ->
                                    b.userTask()
                                        .read()
                                        .resourceId(String.valueOf(userTask.userTaskKey()))))),
                    TenantCheck.disabled()));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldReturnEmptyResultWhenNeitherCompositeAuthorizationBranchMatches(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    final long nonExistentTaskKey = 99993999992L;

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        // either branch matches
                        AuthorizationConditions.anyOf(
                            RequiredAuthorization.of(
                                b -> b.processDefinition().resourceId("non-existent-process-def")),
                            RequiredAuthorization.of(
                                b ->
                                    b.userTask()
                                        .read()
                                        .resourceId(String.valueOf(nonExistentTaskKey))))),
                    TenantCheck.disabled()));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(0);
    assertThat(searchResult.items()).isEmpty();
  }

  @TestTemplate
  public void shouldFindMultipleUserTasksByCompositeAuthorizationWithPartialMatches(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    // create two user tasks with different process definitions
    final UserTaskDbModel userTask1 =
        UserTaskFixtures.createRandomized(b -> b.processDefinitionId("proc-def-1"));
    final UserTaskDbModel userTask2 =
        UserTaskFixtures.createRandomized(b -> b.processDefinitionId("proc-def-2"));
    createAndSaveUserTask(rdbmsService, userTask1);
    createAndSaveUserTask(rdbmsService, userTask2);
    createAndSaveRandomUserTasks(rdbmsService);

    // create another user task to ensure only the intended ones are matched
    createAndSaveUserTask(rdbmsService, UserTaskFixtures.createRandomized());

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        // composite authorization: proc-def-1 OR userTask2's key
                        AuthorizationConditions.anyOf(
                            RequiredAuthorization.of(
                                b -> b.processDefinition().resourceId("proc-def-1")),
                            RequiredAuthorization.of(
                                b ->
                                    b.userTask()
                                        .read()
                                        .resourceId(String.valueOf(userTask2.userTaskKey()))))),
                    TenantCheck.disabled()));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(2);
    assertThat(searchResult.items()).hasSize(2);
    assertThat(searchResult.items())
        .extracting(UserTaskEntity::userTaskKey)
        .containsExactlyInAnyOrder(userTask1.userTaskKey(), userTask2.userTaskKey());
  }

  @TestTemplate
  public void shouldFindUserTaskByCompositeAuthorizationWithMultipleResourceIdsPerType(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask1 =
        UserTaskFixtures.createRandomized(b -> b.processDefinitionId("proc-def-A"));
    final UserTaskDbModel userTask2 =
        UserTaskFixtures.createRandomized(b -> b.processDefinitionId("proc-def-B"));
    final UserTaskDbModel userTask3 = UserTaskFixtures.createRandomized();
    final UserTaskDbModel userTask4 = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask1);
    createAndSaveUserTask(rdbmsService, userTask2);
    createAndSaveUserTask(rdbmsService, userTask3);
    createAndSaveUserTask(rdbmsService, userTask4);
    createAndSaveRandomUserTasks(rdbmsService);

    // create another user task to ensure only the intended ones are matched
    createAndSaveUserTask(rdbmsService, UserTaskFixtures.createRandomized());

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        // multiple IDs for PROCESS_DEFINITION and USER_TASK
                        AuthorizationConditions.anyOf(
                            RequiredAuthorization.of(
                                b ->
                                    b.processDefinition()
                                        .resourceIds(List.of("proc-def-A", "proc-def-B"))),
                            RequiredAuthorization.of(
                                b ->
                                    b.userTask()
                                        .read()
                                        .resourceIds(
                                            List.of(
                                                String.valueOf(userTask3.userTaskKey()),
                                                String.valueOf(userTask4.userTaskKey())))))),
                    TenantCheck.disabled()));

    // then
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(4);
    assertThat(searchResult.items()).hasSize(4);
    assertThat(searchResult.items())
        .extracting(UserTaskEntity::userTaskKey)
        .containsExactlyInAnyOrder(
            userTask1.userTaskKey(),
            userTask2.userTaskKey(),
            userTask3.userTaskKey(),
            userTask4.userTaskKey());
  }

  @TestTemplate
  public void shouldFindUserTaskByCompositeAuthorizationWhenOnlyIdBranchMatches(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    // when - combining ID-based and property-based, but only ID matches
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        AuthorizationConditions.anyOf(
                            // ID-based: matches
                            RequiredAuthorization.of(
                                b ->
                                    b.userTask()
                                        .read()
                                        .resourceId(String.valueOf(userTask.userTaskKey()))),
                            // Property-based: doesn't match (different user)
                            RequiredAuthorization.of(
                                b -> b.userTask().read().authorizedByAssignee()))),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(
                        builder -> builder.user(generateRandomString("different-user")))));

    // then - should find the task because ID branch matches
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByCompositeAuthorizationWhenOnlyPropertyBranchMatches(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);
    createAndSaveRandomUserTasks(rdbmsService);

    final long nonExistentTaskKey = 99993999992L;

    // when - combining ID-based and property-based, but only property matches
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        AuthorizationConditions.anyOf(
                            // ID-based: doesn't match (wrong task key)
                            RequiredAuthorization.of(
                                b ->
                                    b.userTask()
                                        .read()
                                        .resourceId(String.valueOf(nonExistentTaskKey))),
                            // Property-based: matches by assignee
                            RequiredAuthorization.of(
                                b -> b.userTask().read().authorizedByAssignee()))),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(builder -> builder.user(userTask.assignee()))));

    // then - should find the task because property branch matches
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void
      shouldFindMultipleUserTasksByCompositeAuthorizationWithIdAndPropertyBasedPartialMatches(
          final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    // Create three tasks with different authorization scenarios
    final UserTaskDbModel task1 = UserTaskFixtures.createRandomized();
    final UserTaskDbModel task2 = UserTaskFixtures.createRandomized();
    final UserTaskDbModel task3 = UserTaskFixtures.createRandomized();

    createAndSaveUserTask(rdbmsService, task1);
    createAndSaveUserTask(rdbmsService, task2);
    createAndSaveUserTask(rdbmsService, task3);
    createAndSaveRandomUserTasks(rdbmsService);

    // when
    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                UserTaskQuery.of(b -> b),
                ResourceAccessChecks.of(
                    AuthorizationCheck.enabled(
                        AuthorizationConditions.anyOf(
                            // ID-based: matches task1
                            RequiredAuthorization.of(
                                b ->
                                    b.userTask()
                                        .read()
                                        .resourceId(String.valueOf(task1.userTaskKey()))),
                            // Property-based: matches task2 by assignee
                            RequiredAuthorization.of(
                                b -> b.userTask().read().authorizedByAssignee()),
                            // Property-based: matches task3 by candidate group
                            RequiredAuthorization.of(
                                b -> b.userTask().read().authorizedByCandidateGroups()))),
                    TenantCheck.disabled(),
                    CamundaAuthentication.of(
                        builder ->
                            builder
                                .user(task2.assignee())
                                .groupIds(List.of(task3.candidateGroups().getFirst())))));

    // then - should find task1 (ID), task2 (assignee), task3 (candidate group)
    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(3);
    assertThat(searchResult.items()).hasSize(3);
    assertThat(searchResult.items())
        .extracting(UserTaskEntity::userTaskKey)
        .containsExactlyInAnyOrder(task1.userTaskKey(), task2.userTaskKey(), task3.userTaskKey());
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessInstanceVariableName(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(
            b ->
                b.processInstanceKey(userTask.processInstanceKey())
                    .name("randomVariable" + UUID.randomUUID()));
    final RdbmsWriters writer = rdbmsService.createWriter(1L);
    writer.getVariableWriter().create(randomizedVariable);
    writer.flush();

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .processInstanceVariables(
                            List.of(
                                new VariableValueFilter.Builder()
                                    .name(randomizedVariable.name())
                                    .build()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByTwoProcessInstanceVariableNames(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(
            b ->
                b.processInstanceKey(userTask.processInstanceKey())
                    .name("randomVariable" + UUID.randomUUID()));
    final VariableDbModel randomizedVariable2 =
        VariableFixtures.createRandomized(
            b ->
                b.processInstanceKey(userTask.processInstanceKey())
                    .name("randomVariable" + UUID.randomUUID()));
    final RdbmsWriters writer = rdbmsService.createWriter(1L);
    writer.getVariableWriter().create(randomizedVariable);
    writer.getVariableWriter().create(randomizedVariable2);
    writer.flush();

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .processInstanceVariables(
                            List.of(
                                new VariableValueFilter.Builder()
                                    .name(randomizedVariable.name())
                                    .build(),
                                new VariableValueFilter.Builder()
                                    .name(randomizedVariable2.name())
                                    .build()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByProcessInstanceVariableNameAndValue(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(b -> b.processInstanceKey(userTask.processInstanceKey()));
    final RdbmsWriters writer = rdbmsService.createWriter(1L);
    writer.getVariableWriter().create(randomizedVariable);
    writer.flush();

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .processInstanceVariables(
                            List.of(
                                new VariableValueFilter.Builder()
                                    .name(randomizedVariable.name())
                                    .valueOperation(
                                        UntypedOperation.of(
                                            Operation.eq(randomizedVariable.value())))
                                    .build()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByTwoProcessInstanceVariableNamesAndValues(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(
            b ->
                b.processInstanceKey(userTask.processInstanceKey())
                    .name("randomVariable" + UUID.randomUUID()));
    final VariableDbModel randomizedVariable2 =
        VariableFixtures.createRandomized(
            b ->
                b.processInstanceKey(userTask.processInstanceKey())
                    .name("randomVariable" + UUID.randomUUID()));

    final RdbmsWriters writer = rdbmsService.createWriter(1L);
    writer.getVariableWriter().create(randomizedVariable);
    writer.getVariableWriter().create(randomizedVariable2);
    writer.flush();

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .processInstanceVariables(
                            List.of(
                                new VariableValueFilter.Builder()
                                    .name(randomizedVariable.name())
                                    .valueOperation(
                                        UntypedOperation.of(
                                            Operation.eq(randomizedVariable.value())))
                                    .build(),
                                new VariableValueFilter.Builder()
                                    .name(randomizedVariable2.name())
                                    .valueOperation(
                                        UntypedOperation.of(
                                            Operation.eq(randomizedVariable2.value())))
                                    .build()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByLocalVariableName(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(b -> b.scopeKey(userTask.elementInstanceKey()));
    final RdbmsWriters writer = rdbmsService.createWriter(1L);
    writer.getVariableWriter().create(randomizedVariable);
    writer.flush();

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .localVariables(
                            List.of(
                                new VariableValueFilter.Builder()
                                    .name(randomizedVariable.name())
                                    .build()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByTwoLocalVariableNames(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized();
    createAndSaveUserTask(rdbmsService, userTask);

    final VariableDbModel randomizedVariable =
        VariableFixtures.createRandomized(
            b ->
                b.scopeKey(userTask.elementInstanceKey())
                    .name("localVariable" + UUID.randomUUID()));

    final VariableDbModel randomizedVariable2 =
        VariableFixtures.createRandomized(
            b ->
                b.scopeKey(userTask.elementInstanceKey())
                    .name("localVariable" + UUID.randomUUID()));

    final RdbmsWriters writer = rdbmsService.createWriter(1L);
    writer.getVariableWriter().create(randomizedVariable);
    writer.getVariableWriter().create(randomizedVariable2);
    writer.flush();

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .localVariables(
                            List.of(
                                new VariableValueFilter.Builder()
                                    .name(randomizedVariable.name())
                                    .build(),
                                new VariableValueFilter.Builder()
                                    .name(randomizedVariable2.name())
                                    .build()))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindAllUserTasksPaged(final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final String processDefinitionId = UserTaskFixtures.nextStringId();
    createAndSaveRandomUserTasks(rdbmsService, processDefinitionId);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder().processDefinitionIds(processDefinitionId).build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(5))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(20);
    assertThat(searchResult.items()).hasSize(5);
  }

  @TestTemplate
  public void shouldFindAllUserTasksPageValuesAreNull(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final String processDefinitionId = UserTaskFixtures.nextStringId();
    createAndSaveRandomUserTasks(rdbmsService, processDefinitionId);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder().processDefinitionIds(processDefinitionId).build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(null).size(null))));

    assertThat(searchResult).isNotNull();
    assertThat(searchResult.total()).isEqualTo(20);
    assertThat(searchResult.items()).hasSize(20);
  }

  @TestTemplate
  public void shouldFindUserTaskByCreationDateGt(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final var creationDate = NOW.plusDays(15).truncatedTo(ChronoUnit.SECONDS);

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.creationDate(creationDate));
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .creationDateOperations(Operation.gt(creationDate.minusDays(1)))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByCompletionDateGte(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final var completionDate = NOW.plusDays(15).truncatedTo(ChronoUnit.SECONDS);

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.completionDate(completionDate));
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .completionDateOperations(Operation.gte(completionDate))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByCreationDateLte(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final var creationDate = NOW.minusDays(20).truncatedTo(ChronoUnit.SECONDS);

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.creationDate(creationDate));
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .creationDateOperations(Operation.lte(creationDate))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByCompletionDateLt(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final var completionDate = NOW.minusDays(15).truncatedTo(ChronoUnit.SECONDS);

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.completionDate(completionDate));
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResultGte =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .completionDateOperations(Operation.lt(completionDate.plusDays(1)))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResultGte.total()).isEqualTo(1);
    assertThat(searchResultGte.items()).hasSize(1);
    assertUserTaskEntity(searchResultGte.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByDueDateGt(final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final var dueDate = NOW.plusDays(15).truncatedTo(ChronoUnit.SECONDS);

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized(b -> b.dueDate(dueDate));
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .dueDateOperations(Operation.gt(dueDate.minusDays(1)))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByDueDateLte(final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final var dueDate = NOW.minusDays(20).truncatedTo(ChronoUnit.SECONDS);

    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized(b -> b.dueDate(dueDate));
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder().dueDateOperations(Operation.lte(dueDate)).build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByFollowUpDateGt(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final var followUpDate = NOW.plusDays(10).truncatedTo(ChronoUnit.SECONDS);

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.followUpDate(followUpDate));
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .followUpDateOperations(Operation.gt(followUpDate.minusDays(1)))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByFollowUpDateLte(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final var followUpDate = NOW.minusDays(12).truncatedTo(ChronoUnit.SECONDS);

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.followUpDate(followUpDate));
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResult =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .followUpDateOperations(Operation.lte(followUpDate))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertUserTaskEntity(searchResult.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskByCompletionDateEquals(
      final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();

    final var completionDate = NOW.minusDays(16).truncatedTo(ChronoUnit.SECONDS);

    final UserTaskDbModel userTask =
        UserTaskFixtures.createRandomized(b -> b.completionDate(completionDate));
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResultGte =
        rdbmsService
            .getUserTaskReader()
            .search(
                new UserTaskQuery(
                    new UserTaskFilter.Builder()
                        .completionDateOperations(Operation.eq(completionDate))
                        .build(),
                    UserTaskSort.of(b -> b),
                    SearchQueryPage.of(b -> b.from(0).size(10))));

    assertThat(searchResultGte.total()).isEqualTo(1);
    assertThat(searchResultGte.items()).hasSize(1);
    assertUserTaskEntity(searchResultGte.items().getFirst(), userTask);
  }

  @TestTemplate
  public void shouldFindUserTaskWithFullFilter(final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final UserTaskDbReader processInstanceReader = rdbmsService.getUserTaskReader();

    createAndSaveRandomUserTasks(rdbmsService);
    final UserTaskDbModel userTask = UserTaskFixtures.createRandomized(b -> b);
    createAndSaveUserTask(rdbmsService, userTask);

    final var searchResult =
        processInstanceReader.search(
            new UserTaskQuery(
                new UserTaskFilter.Builder()
                    .userTaskKeys(userTask.userTaskKey())
                    .elementIds(userTask.elementId())
                    .assignees(userTask.assignee())
                    .businessIds(userTask.businessId())
                    .displayNames(userTask.displayName())
                    .states(userTask.state().name())
                    .processInstanceKeys(userTask.processInstanceKey())
                    .processDefinitionKeys(userTask.processDefinitionKey())
                    .candidateUserOperations(Operation.in(userTask.candidateUsers()))
                    .candidateGroupOperations(Operation.in(userTask.candidateGroups()))
                    .creationDateOperations(Operation.lt(userTask.creationDate().plusDays(1)))
                    .completionDateOperations(Operation.gte(userTask.completionDate().minusDays(2)))
                    .dueDateOperations(Operation.lte(userTask.dueDate().plusDays(1)))
                    .followUpDateOperations(Operation.gte(userTask.followUpDate().minusDays(1)))
                    .tenantIds(userTask.tenantId())
                    .build(),
                UserTaskSort.of(b -> b),
                SearchQueryPage.of(b -> b.from(0).size(5))));

    assertThat(searchResult.total()).isEqualTo(1);
    assertThat(searchResult.items()).hasSize(1);
    assertThat(searchResult.items().getFirst().userTaskKey()).isEqualTo(userTask.userTaskKey());
  }

  @TestTemplate
  public void shouldFindWithSearchAfter(final CamundaRdbmsTestApplication testApplication) {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final UserTaskDbReader reader = rdbmsService.getUserTaskReader();

    createAndSaveRandomUserTasks(rdbmsService, b -> b.tenantId("tenant-1337"));
    final var sort = UserTaskSort.of(s -> s.priority().asc().completionDate().asc().desc());
    final var searchResult =
        reader.search(
            UserTaskQuery.of(
                b ->
                    b.filter(f -> f.tenantIds("tenant-1337"))
                        .sort(sort)
                        .page(p -> p.from(0).size(20))));

    assertThat(searchResult.items())
        .isSortedAccordingTo(Comparator.comparing(UserTaskEntity::priority));

    final var firstPage =
        reader.search(
            UserTaskQuery.of(
                b -> b.filter(f -> f.tenantIds("tenant-1337")).sort(sort).page(p -> p.size(15))));

    final var nextPage =
        reader.search(
            UserTaskQuery.of(
                b ->
                    b.filter(f -> f.tenantIds("tenant-1337"))
                        .sort(sort)
                        .page(p -> p.size(5).after(firstPage.endCursor()))));

    assertThat(nextPage.total()).isEqualTo(20);
    assertThat(nextPage.items()).hasSize(5);

    // compare only keys to avoid flaky test due random differences in candidate
    // users/groups
    assertThat(nextPage.items())
        .extracting(ut -> ut.userTaskKey())
        .isEqualTo(
            searchResult.items().subList(15, 20).stream()
                .map(UserTaskEntity::userTaskKey)
                .toList());
  }

  /**
   * Creates a suspended, a not suspended and a NULL-suspension-state user task for the given
   * process instance, and returns the suspended one.
   */
  private static UserTaskDbModel createUserTasksWithEachSuspensionState(
      final CamundaRdbmsTestApplication testApplication, final long processInstanceKey)
      throws Exception {
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final UserTaskDbModel suspended =
        UserTaskFixtures.createRandomized(
            b -> b.processInstanceKey(processInstanceKey).isSuspended(true));
    final UserTaskDbModel notSuspended =
        UserTaskFixtures.createRandomized(
            b -> b.processInstanceKey(processInstanceKey).isSuspended(false));
    final UserTaskDbModel withoutSuspensionState =
        UserTaskFixtures.createRandomized(b -> b.processInstanceKey(processInstanceKey));
    createAndSaveUserTask(rdbmsService, suspended);
    createAndSaveUserTask(rdbmsService, notSuspended);
    createAndSaveUserTask(rdbmsService, withoutSuspensionState);

    try (final var connection = testApplication.bean(DataSource.class).getConnection();
        final var statement =
            connection.prepareStatement(
                "UPDATE USER_TASK SET IS_SUSPENDED = NULL WHERE USER_TASK_KEY = ?")) {
      statement.setLong(1, withoutSuspensionState.userTaskKey());
      statement.executeUpdate();
    }
    return suspended;
  }

  private static SearchQueryResult<UserTaskEntity> searchUserTasksByDisplayNameExists(
      final RdbmsService rdbmsService, final Long[] userTaskKeys, final boolean exists) {
    return rdbmsService
        .getUserTaskReader()
        .search(
            new UserTaskQuery(
                new UserTaskFilter.Builder()
                    .userTaskKeys(userTaskKeys)
                    .displayNameOperations(Operation.exists(exists))
                    .build(),
                UserTaskSort.of(b -> b),
                SearchQueryPage.of(b -> b.from(0).size(10))));
  }

  private static SearchQueryResult<UserTaskEntity> searchUserTasksByIsSuspended(
      final RdbmsService rdbmsService, final long processInstanceKey, final boolean isSuspended) {
    return rdbmsService
        .getUserTaskReader()
        .search(
            new UserTaskQuery(
                new UserTaskFilter.Builder()
                    .processInstanceKeys(processInstanceKey)
                    .isSuspended(isSuspended)
                    .build(),
                UserTaskSort.of(b -> b),
                SearchQueryPage.of(b -> b.from(0).size(10))));
  }

  private static void assertUserTaskEntity(
      final UserTaskEntity instance, final UserTaskDbModel userTask) {
    assertThat(instance).isNotNull();
    assertThat(instance)
        .usingRecursiveComparison()
        .ignoringFields(
            "customHeaders",
            "creationDate",
            "completionDate",
            "dueDate",
            "followUpDate",
            "candidateUsers",
            "processName",
            "candidateGroups",
            "tags")
        .isEqualTo(userTask);
    assertThat(instance.creationDate())
        .isCloseTo(userTask.creationDate(), new TemporalUnitWithinOffset(1, ChronoUnit.MILLIS));
    assertThat(instance.completionDate())
        .isCloseTo(userTask.completionDate(), new TemporalUnitWithinOffset(1, ChronoUnit.MILLIS));
    assertThat(instance.dueDate())
        .isCloseTo(userTask.dueDate(), new TemporalUnitWithinOffset(1, ChronoUnit.MILLIS));
    assertThat(instance.followUpDate())
        .isCloseTo(userTask.followUpDate(), new TemporalUnitWithinOffset(1, ChronoUnit.MILLIS));

    if (userTask.candidateUsers() != null) {
      assertThat(instance.candidateUsers())
          .containsExactlyInAnyOrderElementsOf(userTask.candidateUsers());
    } else {
      assertThat(instance.candidateUsers()).isEmpty();
    }

    if (userTask.candidateGroups() != null) {
      assertThat(instance.candidateGroups())
          .containsExactlyInAnyOrderElementsOf(userTask.candidateGroups());
    } else {
      assertThat(instance.candidateGroups()).isEmpty();
    }

    if (userTask.tags() != null) {
      assertThat(instance.tags()).containsExactlyInAnyOrderElementsOf(userTask.tags());
    } else {
      assertThat(instance.tags()).isEmpty();
    }
  }

  @TestTemplate
  public void shouldDeleteProcessInstanceRelatedData(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final RdbmsWriters rdbmsWriters = rdbmsService.createWriter(PARTITION_ID);
    final UserTaskDbReader reader = rdbmsService.getUserTaskReader();

    final var definition =
        ProcessDefinitionFixtures.createAndSaveProcessDefinition(rdbmsWriters, b -> b);
    final var item1 =
        createAndSaveUserTask(
            rdbmsWriters, b -> b.processDefinitionKey(definition.processDefinitionKey()));
    final var item2 =
        createAndSaveUserTask(
            rdbmsWriters, b -> b.processDefinitionKey(definition.processDefinitionKey()));
    final var item3 =
        createAndSaveUserTask(
            rdbmsWriters, b -> b.processDefinitionKey(definition.processDefinitionKey()));

    // when
    final int deleted =
        rdbmsWriters
            .getUserTaskWriter()
            .deleteProcessInstanceRelatedData(List.of(item2.processInstanceKey()), 10);

    // then
    assertThat(deleted).isEqualTo(1);
    final var searchResult =
        reader.search(
            UserTaskQuery.of(
                b ->
                    b.filter(f -> f.processDefinitionKeys(definition.processDefinitionKey()))
                        .sort(s -> s)
                        .page(p -> p.from(0).size(20))));

    assertThat(searchResult.total()).isEqualTo(2);
    assertThat(searchResult.items()).hasSize(2);
    assertThat(searchResult.items().stream().map(UserTaskEntity::userTaskKey))
        .containsExactlyInAnyOrder(item1.userTaskKey(), item3.userTaskKey());
  }

  @TestTemplate
  public void shouldDeleteRootProcessInstanceRelatedData(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final RdbmsService rdbmsService = testApplication.getRdbmsService();
    final RdbmsWriters rdbmsWriters = rdbmsService.createWriter(PARTITION_ID);
    final UserTaskDbReader reader = rdbmsService.getUserTaskReader();

    final var definition =
        ProcessDefinitionFixtures.createAndSaveProcessDefinition(rdbmsWriters, b -> b);
    final var item1 =
        createAndSaveUserTask(
            rdbmsWriters, b -> b.processDefinitionKey(definition.processDefinitionKey()));
    final var item2 =
        createAndSaveUserTask(
            rdbmsWriters, b -> b.processDefinitionKey(definition.processDefinitionKey()));
    final var item3 =
        createAndSaveUserTask(
            rdbmsWriters, b -> b.processDefinitionKey(definition.processDefinitionKey()));

    // when
    final int deleted =
        rdbmsWriters
            .getUserTaskWriter()
            .deleteRootProcessInstanceRelatedData(List.of(item2.rootProcessInstanceKey()), 10);

    // then
    assertThat(deleted).isEqualTo(1);
    final var searchResult =
        reader.search(
            UserTaskQuery.of(
                b ->
                    b.filter(f -> f.processDefinitionKeys(definition.processDefinitionKey()))
                        .sort(s -> s)
                        .page(p -> p.from(0).size(20))));

    assertThat(searchResult.total()).isEqualTo(2);
    assertThat(searchResult.items()).hasSize(2);
    assertThat(searchResult.items().stream().map(UserTaskEntity::userTaskKey))
        .containsExactlyInAnyOrder(item1.userTaskKey(), item3.userTaskKey());
  }
}
