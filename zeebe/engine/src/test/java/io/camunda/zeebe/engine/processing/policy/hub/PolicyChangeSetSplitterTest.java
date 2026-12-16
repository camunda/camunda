/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.changeSet;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.delta;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noDeletions;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noUpserts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.fanout.protocol.model.PolicyAuthorization;
import io.camunda.fanout.protocol.model.PolicyAuthorizationKey;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyDeletions;
import io.camunda.fanout.protocol.model.PolicyGroup;
import io.camunda.fanout.protocol.model.PolicyMappingRule;
import io.camunda.fanout.protocol.model.PolicyMembership;
import io.camunda.fanout.protocol.model.PolicyRole;
import io.camunda.fanout.protocol.model.PolicyTenant;
import io.camunda.fanout.protocol.model.PolicyUpserts;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.value.GroupRecordValue;
import io.camunda.zeebe.protocol.record.value.PolicyDeleteEntryValue;
import io.camunda.zeebe.protocol.record.value.PolicyMembershipEntryValue;
import io.camunda.zeebe.protocol.record.value.RoleRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantRecordValue;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

final class PolicyChangeSetSplitterTest {

  /** Fits a few entries, so a change set of a dozen entries needs chunks. */
  private static final int SMALL_BUDGET = 1024;

  private static final String UPDATE_ID = "update-1";

  /** The sections of an update, in apply order. */
  private static final List<Section<?>> SECTIONS =
      List.of(
          new Section<>(PolicyUpdateRecord::getTenants, PolicyUpdateRecord::setTenants),
          new Section<>(PolicyUpdateRecord::getRoles, PolicyUpdateRecord::setRoles),
          new Section<>(PolicyUpdateRecord::getGroups, PolicyUpdateRecord::setGroups),
          new Section<>(PolicyUpdateRecord::getMappingRules, PolicyUpdateRecord::setMappingRules),
          new Section<>(PolicyUpdateRecord::getMemberships, PolicyUpdateRecord::setMemberships),
          new Section<>(
              PolicyUpdateRecord::getAuthorizations, PolicyUpdateRecord::setAuthorizations),
          new Section<>(
              PolicyUpdateRecord::getAuthorizationDeletes,
              PolicyUpdateRecord::setAuthorizationDeletes),
          new Section<>(
              PolicyUpdateRecord::getMembershipDeletes, PolicyUpdateRecord::setMembershipDeletes),
          new Section<>(PolicyUpdateRecord::getDeletes, PolicyUpdateRecord::setDeletes));

  @Test
  void shouldPutASmallChangeSetIntoOneChunk() {
    // given
    final var changeSet =
        delta(
            tenants(2),
            new PolicyDeletions(
                List.of("old"), List.of(), List.of(), List.of(), List.of(), List.of()));

    // when
    final var chunks =
        new PolicyChangeSetSplitter(PolicyChangeSetSplitter.DEFAULT_CHUNK_BUDGET)
            .split(changeSet, 9L, "update-9")
            .get();

    // then
    assertThat(chunks).hasSize(1);
    final var chunk = chunks.getFirst();
    assertThat(chunk.getChunkIndex()).isZero();
    assertThat(chunk.getChunkCount()).isOne();
    assertThat(chunk.getSeqNo()).isEqualTo(9L);
    assertThat(chunk.getUpdateId()).isEqualTo("update-9");
    assertThat(chunk.getTenants()).hasSize(2);
    assertThat(chunk.getDeletes()).extracting(PolicyDeleteEntryValue::getId).containsExactly("old");
  }

  @Test
  void shouldGiveAnEmptyChangeSetOneEmptyChunk() {
    // given an empty change set, which still moves the policy to its next version
    final var changeSet = delta(noUpserts(), noDeletions());

    // when
    final var chunks =
        new PolicyChangeSetSplitter(SMALL_BUDGET).split(changeSet, 1L, UPDATE_ID).get();

    // then
    assertThat(chunks).hasSize(1);
    assertThat(chunks.getFirst().getChunkCount()).isOne();
    assertThat(chunks.getFirst().getPolicyVersion()).isEqualTo(changeSet.policyVersion());
  }

  @Test
  void shouldSplitALargeChangeSetIntoChunks() {
    // given
    final var changeSet = delta(tenants(30), noDeletions());

    // when
    final var chunks =
        new PolicyChangeSetSplitter(SMALL_BUDGET).split(changeSet, 1L, UPDATE_ID).get();

    // then every chunk carries the update's identifiers and knows its place
    assertThat(chunks).hasSizeGreaterThan(1);
    assertThat(chunks).extracting(PolicyUpdateRecord::getUpdateId).containsOnly(UPDATE_ID);
    assertThat(chunks)
        .extracting(PolicyUpdateRecord::getChunkIndex)
        .containsExactlyElementsOf(IntStream.range(0, chunks.size()).boxed().toList());
    assertThat(chunks).extracting(PolicyUpdateRecord::getChunkCount).containsOnly(chunks.size());
    assertThat(chunks.stream().flatMap(chunk -> chunk.getTenants().stream()))
        .extracting(TenantRecordValue::getTenantId)
        .containsExactlyElementsOf(
            IntStream.range(0, 30).mapToObj(PolicyChangeSetSplitterTest::tenantId).toList());
  }

  @Test
  void shouldStartANewChunkOnceTheNextEntryExceedsTheBudget() {
    // given two tenants and two roles, and a budget for exactly two tenants and one role
    final var changeSet =
        delta(
            new PolicyUpserts(
                List.of(new PolicyTenant("t1", "T", null), new PolicyTenant("t2", "T", null)),
                List.of(new PolicyRole("r1", "R", null), new PolicyRole("r2", "R", null)),
                List.of(),
                List.of(),
                List.of(),
                List.of()),
            noDeletions());
    final var update = PolicyChangeSetMapper.map(changeSet, 1L, UPDATE_ID).get();
    final int budget =
        2 * costOf(new PolicyUpdateRecord().setTenants(List.of(update.getTenants().getFirst())))
            + costOf(new PolicyUpdateRecord().setRoles(List.of(update.getRoles().getFirst())));

    // when
    final var chunks = new PolicyChangeSetSplitter(budget).split(changeSet, 1L, UPDATE_ID).get();

    // then the budget counts the entries of all sections of a chunk
    assertThat(chunks).hasSize(2);
    assertThat(chunks.get(0).getTenants())
        .extracting(TenantRecordValue::getTenantId)
        .containsExactly("t1", "t2");
    assertThat(chunks.get(0).getRoles())
        .extracting(RoleRecordValue::getRoleId)
        .containsExactly("r1");
    assertThat(chunks.get(1).getTenants()).isEmpty();
    assertThat(chunks.get(1).getRoles())
        .extracting(RoleRecordValue::getRoleId)
        .containsExactly("r2");
  }

  @Test
  void shouldCountTheCommandsOfManySmallDeletes() {
    // given 35,000 tenant deletes, which take about 1 MB as entries, but whose delete commands
    // would not fit into the batch that applies a chunk of all of them
    final var tenantIds = IntStream.range(0, 35_000).mapToObj(index -> "t" + index).toList();
    final var changeSet =
        delta(
            noUpserts(),
            new PolicyDeletions(tenantIds, List.of(), List.of(), List.of(), List.of(), List.of()));

    // when
    final var chunks =
        new PolicyChangeSetSplitter(PolicyChangeSetSplitter.DEFAULT_CHUNK_BUDGET)
            .split(changeSet, 1L, UPDATE_ID)
            .get();

    // then no chunk holds more commands than the budget pays the overhead for
    assertThat(chunks).hasSizeGreaterThan(8);
    assertThat(chunks)
        .allSatisfy(
            chunk ->
                assertThat(chunk.getDeletes())
                    .hasSizeLessThanOrEqualTo(
                        PolicyChangeSetSplitter.DEFAULT_CHUNK_BUDGET
                            / PolicyChangeSetSplitter.COMMAND_OVERHEAD));
    assertThat(chunks.stream().flatMap(chunk -> chunk.getDeletes().stream()))
        .extracting(PolicyDeleteEntryValue::getId)
        .containsExactlyElementsOf(tenantIds);
  }

  @Test
  void shouldSplitEverySectionWithoutLosingAnEntry() {
    // given entries in all sections, and a budget for a few entries per chunk
    final var changeSet = delta(upsertsOfEveryKind(), deletionsOfEveryKind());
    final var update = PolicyChangeSetMapper.map(changeSet, 1L, UPDATE_ID).get();
    final int budget = 2048;

    // when
    final var chunks = new PolicyChangeSetSplitter(budget).split(changeSet, 1L, UPDATE_ID).get();

    // then every section, read across the chunks in index order, is the section of the update
    assertThat(chunks).hasSizeGreaterThan(SECTIONS.size());
    assertThat(SECTIONS)
        .allSatisfy(
            section ->
                assertThat(section.across(chunks)).isEqualTo(section.entries().apply(update)));
    // and every chunk holds entries within the budget
    assertThat(chunks)
        .allSatisfy(chunk -> assertThat(costOf(chunk)).isPositive().isLessThanOrEqualTo(budget));
  }

  @Test
  void shouldRejectABudgetTooSmallForAnyEntry() {
    // when
    final ThrowingCallable createSplitter =
        () -> new PolicyChangeSetSplitter(PolicyChangeSetSplitter.COMMAND_OVERHEAD);

    // then
    assertThatThrownBy(createSplitter)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("chunk budget");
  }

  @Test
  void shouldKeepTheApplyOrderAcrossChunks() {
    // given groups, memberships to them, and deletes, which the engine applies in this order
    final var upserts =
        new PolicyUpserts(
            List.of(),
            List.of(),
            IntStream.range(0, 6)
                .mapToObj(index -> new PolicyGroup("group-" + index, "Group " + index, null))
                .toList(),
            List.of(),
            IntStream.range(0, 6)
                .mapToObj(index -> new PolicyMembership("GROUP", "group-" + index, "USER", "u"))
                .toList(),
            List.of());
    final var deletions =
        new PolicyDeletions(
            List.of("tenant-x"), List.of(), List.of("group-x"), List.of(), List.of(), List.of());

    // when
    final var chunks =
        new PolicyChangeSetSplitter(SMALL_BUDGET)
            .split(delta(upserts, deletions), 1L, UPDATE_ID)
            .get();

    // then reading the chunks in index order, section by section, gives the change set's order
    final var applied =
        chunks.stream()
            .flatMap(
                chunk ->
                    java.util.stream.Stream.of(
                            chunk.getGroups().stream()
                                .map(GroupRecordValue::getGroupId)
                                .map(id -> "group " + id),
                            chunk.getMemberships().stream()
                                .map(PolicyMembershipEntryValue::getTargetId)
                                .map(id -> "membership " + id),
                            chunk.getDeletes().stream()
                                .map(PolicyDeleteEntryValue::getId)
                                .map(id -> "delete " + id))
                        .flatMap(entries -> entries))
            .toList();
    assertThat(chunks).hasSizeGreaterThan(1);
    assertThat(applied)
        .containsExactly(
            "group group-0",
            "group group-1",
            "group group-2",
            "group group-3",
            "group group-4",
            "group group-5",
            "membership group-0",
            "membership group-1",
            "membership group-2",
            "membership group-3",
            "membership group-4",
            "membership group-5",
            "delete group-x",
            "delete tenant-x");
  }

  @Test
  void shouldSplitTheSameChangeSetIntoTheSameChunks() {
    // given
    final var changeSet = delta(tenants(30), noDeletions());
    final var splitter = new PolicyChangeSetSplitter(SMALL_BUDGET);

    // when
    final var first = splitter.split(changeSet, 5L, UPDATE_ID).get();
    final var second = splitter.split(changeSet, 5L, UPDATE_ID).get();

    // then
    assertThat(second).isEqualTo(first);
  }

  @Test
  void shouldRejectAnEntryThatFitsIntoNoChunk() {
    // given
    final var changeSet =
        delta(
            new PolicyUpserts(
                List.of(new PolicyTenant("tenant", "Tenant", "x".repeat(SMALL_BUDGET))),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of()),
            noDeletions());

    // when
    final var result = new PolicyChangeSetSplitter(SMALL_BUDGET).split(changeSet, 1L, UPDATE_ID);

    // then
    assertThat(result.getLeft())
        .contains(changeSet.policyId())
        .contains("tenants")
        .contains(Integer.toString(SMALL_BUDGET));
  }

  @Test
  void shouldRejectAChangeSetTheMapperRejects() {
    // given
    final var changeSet = changeSet(PolicyChangeSetKind.SNAPSHOT, noUpserts(), noDeletions());

    // when
    final var result = new PolicyChangeSetSplitter(SMALL_BUDGET).split(changeSet, 1L, UPDATE_ID);

    // then
    assertThat(result.getLeft()).contains("SNAPSHOT");
  }

  private static PolicyUpserts tenants(final int count) {
    return new PolicyUpserts(
        IntStream.range(0, count)
            .mapToObj(index -> new PolicyTenant(tenantId(index), "Tenant " + index, null))
            .toList(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of());
  }

  private static PolicyUpserts upsertsOfEveryKind() {
    final var indexes = IntStream.range(0, 4).boxed().toList();
    return new PolicyUpserts(
        indexes.stream().map(i -> new PolicyTenant("tenant-" + i, "Tenant", null)).toList(),
        indexes.stream().map(i -> new PolicyRole("role-" + i, "Role", null)).toList(),
        indexes.stream().map(i -> new PolicyGroup("group-" + i, "Group", null)).toList(),
        indexes.stream()
            .map(i -> new PolicyMappingRule("rule-" + i, "Rule", "department", "d" + i))
            .toList(),
        indexes.stream()
            .map(i -> new PolicyMembership("GROUP", "group-" + i, "USER", "u"))
            .toList(),
        indexes.stream()
            .map(
                i ->
                    new PolicyAuthorization(
                        authorizationKey("role-" + i), List.of("READ_PROCESS_DEFINITION")))
            .toList());
  }

  private static PolicyDeletions deletionsOfEveryKind() {
    final var indexes = IntStream.range(0, 4).boxed().toList();
    return new PolicyDeletions(
        indexes.stream().map(i -> "old-tenant-" + i).toList(),
        indexes.stream().map(i -> "old-role-" + i).toList(),
        indexes.stream().map(i -> "old-group-" + i).toList(),
        indexes.stream().map(i -> "old-rule-" + i).toList(),
        indexes.stream().map(i -> new PolicyMembership("ROLE", "role-" + i, "USER", "v")).toList(),
        indexes.stream().map(i -> authorizationKey("old-role-" + i)).toList());
  }

  private static PolicyAuthorizationKey authorizationKey(final String roleId) {
    return new PolicyAuthorizationKey("ROLE", roleId, "PROCESS_DEFINITION", "ID", "process", null);
  }

  /** What the entries of the record cost together, as the splitter counts them. */
  private static int costOf(final PolicyUpdateRecord entries) {
    return SECTIONS.stream().mapToInt(section -> section.cost(entries)).sum();
  }

  private static String tenantId(final int index) {
    return "tenant-" + index;
  }

  /** One section of an update: a list of entries of one kind. */
  private record Section<T>(
      Function<PolicyUpdateRecord, List<T>> entries,
      BiConsumer<PolicyUpdateRecord, List<T>> setter) {

    /** The entries of this section in all chunks, in index order. */
    List<T> across(final List<PolicyUpdateRecord> chunks) {
      return chunks.stream().flatMap(chunk -> entries.apply(chunk).stream()).toList();
    }

    /** What the entries of this section in the record cost, each counted on its own. */
    int cost(final PolicyUpdateRecord record) {
      final int emptySize = new PolicyUpdateRecord().getLength();
      return entries.apply(record).stream()
          .mapToInt(
              entry -> {
                final var single = new PolicyUpdateRecord();
                setter.accept(single, List.of(entry));
                return single.getLength() - emptySize + PolicyChangeSetSplitter.COMMAND_OVERHEAD;
              })
          .sum();
    }
  }
}
