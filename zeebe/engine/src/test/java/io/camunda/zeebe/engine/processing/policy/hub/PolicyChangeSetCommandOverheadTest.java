/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.fanout.protocol.model.PolicyAuthorization;
import io.camunda.fanout.protocol.model.PolicyAuthorizationKey;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.fanout.protocol.model.PolicyDeletions;
import io.camunda.fanout.protocol.model.PolicyGroup;
import io.camunda.fanout.protocol.model.PolicyMappingRule;
import io.camunda.fanout.protocol.model.PolicyMembership;
import io.camunda.fanout.protocol.model.PolicyRole;
import io.camunda.fanout.protocol.model.PolicyTenant;
import io.camunda.fanout.protocol.model.PolicyUpserts;
import io.camunda.security.api.model.config.AuthenticationMethod;
import io.camunda.security.validation.ValidationConstants;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.log.format.framing.DataFrameDescriptor;
import io.camunda.zeebe.logstreams.log.LoggedEvent;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.AuthorizationIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.stream.impl.records.RecordBatchEntry;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.Rule;
import org.junit.Test;

/**
 * Guards {@link PolicyChangeSetSplitter#COMMAND_OVERHEAD}: the identity command that applying an
 * entry writes takes at most that many bytes more in the batch than the entry takes in its chunk.
 * If record metadata or an identity record grows, this test fails before the batch that applies a
 * chunk can outgrow the budget the splitter keeps it in.
 *
 * <p>It applies every kind of entry, as created, updated and deleted, and compares the size of each
 * identity command in the log, as the batch counts it, with the size of its entry. It does so with
 * short identifiers and with the longest ones the engine accepts, since the overhead must not grow
 * with them.
 */
public final class PolicyChangeSetCommandOverheadTest {

  private static final int ENTRIES_PER_KIND = 3;

  /** The longest tenant ID the engine accepts; the identifier validation keeps it private. */
  private static final int TENANT_ID_MAX_LENGTH = 31;

  private static final List<String> MEMBERSHIP_TARGETS = List.of("TENANT", "ROLE", "GROUP");

  /** The entity types that have members, and the types of their members. */
  private static final Map<String, List<String>> MEMBER_TYPES =
      Map.of(
          "TENANT", List.of("USER", "CLIENT", "GROUP", "ROLE", "MAPPING_RULE"),
          "ROLE", List.of("USER", "CLIENT", "GROUP", "MAPPING_RULE"),
          "GROUP", List.of("USER", "CLIENT", "MAPPING_RULE"));

  /**
   * Users come from the identity provider, as in hub-managed mode, so a user member is not looked
   * up.
   */
  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withSecurityConfig(
              config -> config.getAuthentication().setMethod(AuthenticationMethod.OIDC));

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String policyId = "policy-" + UUID.randomUUID();
  private final Map<String, Integer> smallestEntrySizes = new HashMap<>();

  @Test
  public void shouldWriteNoCommandMuchLargerThanItsEntry() {
    assertNoCommandMuchLargerThanItsEntry(new Texts(0, 0));
  }

  @Test
  public void shouldWriteNoCommandMuchLargerThanItsEntryWithTheLongestIdentifiers() {
    assertNoCommandMuchLargerThanItsEntry(
        new Texts(TENANT_ID_MAX_LENGTH, ValidationConstants.MAX_FIELD_LENGTH));
  }

  private void assertNoCommandMuchLargerThanItsEntry(final Texts texts) {
    // given entries of every kind, created, then updated, then deleted
    final var upserts = upserts(texts);
    apply(1, upserts, noDeletions());
    apply(2, upserts, noDeletions());
    apply(3, noUpserts(), deletions(texts));

    // when
    final var overheads = new HashMap<String, Integer>();
    engine
        .events()
        .forEach(
            event -> {
              final var metadata = new RecordMetadata();
              event.readMetadata(metadata);
              final var section = sectionOf(metadata.getValueType(), metadata.getIntent());
              if (metadata.getRecordType() == RecordType.COMMAND && section != null) {
                final int overhead =
                    sizeInBatch(event, metadata)
                        - smallestEntrySizes.get(metadata.getValueType() + " " + section);
                overheads.merge(
                    metadata.getValueType() + "." + metadata.getIntent(), overhead, Math::max);
              }
            });

    // then
    assertThat(overheads.keySet())
        .describedAs("the commands of every kind of entry")
        .containsAll(expectedCommands());
    assertThat(overheads)
        .allSatisfy(
            (command, overhead) ->
                assertThat(overhead)
                    .describedAs("bytes that %s takes more than its entry", command)
                    .isLessThanOrEqualTo(PolicyChangeSetSplitter.COMMAND_OVERHEAD));
  }

  private static Set<String> expectedCommands() {
    final var commands = new HashSet<String>();
    for (final var type : List.of("TENANT", "ROLE", "GROUP", "MAPPING_RULE")) {
      Stream.of("CREATE", "UPDATE", "DELETE").forEach(intent -> commands.add(type + "." + intent));
    }
    for (final var target : MEMBERSHIP_TARGETS) {
      commands.add(target + ".ADD_ENTITY");
      commands.add(target + ".REMOVE_ENTITY");
    }
    Stream.of("CREATE", "UPDATE", "DELETE")
        .forEach(intent -> commands.add("AUTHORIZATION." + intent));
    return commands;
  }

  /**
   * The section of the entries that the command applies, or {@code null} if no entry does. A
   * command is compared with the entries of its section that have its value type.
   */
  private static String sectionOf(final ValueType valueType, final Intent intent) {
    if (valueType == ValueType.AUTHORIZATION) {
      return intent == AuthorizationIntent.DELETE ? "authorizationDeletes" : "authorizations";
    }
    if (!Set.of(ValueType.TENANT, ValueType.ROLE, ValueType.GROUP, ValueType.MAPPING_RULE)
        .contains(valueType)) {
      return null;
    }
    return switch (intent.name()) {
      case "ADD_ENTITY" -> "memberships";
      case "REMOVE_ENTITY" -> "membershipDeletes";
      case "DELETE" -> "deletes";
      case "CREATE", "UPDATE" -> "upserts";
      default -> null;
    };
  }

  /**
   * The bytes the record takes in a batch: what the batch counts per entry, plus the frame header
   * and alignment that its size check adds per record.
   */
  private static int sizeInBatch(final LoggedEvent event, final RecordMetadata metadata) {
    final var value = UnifiedRecordValue.fromValueType(metadata.getValueType());
    event.readValue(value);
    return new RecordBatchEntry(metadata, event.getKey(), -1, value).getLength()
        + DataFrameDescriptor.HEADER_LENGTH
        + DataFrameDescriptor.FRAME_ALIGNMENT;
  }

  private void apply(
      final long version, final PolicyUpserts upserts, final PolicyDeletions deletions) {
    final var changeSet =
        new PolicyChangeSetV1(
            policyId,
            "Policy",
            null,
            version - 1,
            version,
            PolicyChangeSetKind.DELTA,
            upserts,
            deletions);
    final var updateId = "update-" + UUID.randomUUID();
    recordSmallestEntrySizes(PolicyChangeSetMapper.map(changeSet, version, updateId).get());
    new PolicyChangeSetSplitter(PolicyChangeSetSplitter.DEFAULT_CHUNK_BUDGET)
        .split(changeSet, version, updateId)
        .get()
        .forEach(
            chunk ->
                engine.writeRecords(
                    RecordToWrite.commandWithoutClaims()
                        .policyUpdate(PolicyUpdateIntent.APPEND_CHUNK, chunk)));
    RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.VERSION_COMMITTED)
        .filter(record -> record.getValue().getUpdateId().equals(updateId))
        .await();
  }

  private void recordSmallestEntrySizes(final PolicyUpdateRecord update) {
    record("upserts", update.getTenants(), PolicyUpdateRecord::setTenants, e -> "TENANT", update);
    record("upserts", update.getRoles(), PolicyUpdateRecord::setRoles, e -> "ROLE", update);
    record("upserts", update.getGroups(), PolicyUpdateRecord::setGroups, e -> "GROUP", update);
    record(
        "upserts",
        update.getMappingRules(),
        PolicyUpdateRecord::setMappingRules,
        e -> "MAPPING_RULE",
        update);
    record(
        "memberships",
        update.getMemberships(),
        PolicyUpdateRecord::setMemberships,
        e -> e.getTargetType().name(),
        update);
    record(
        "authorizations",
        update.getAuthorizations(),
        PolicyUpdateRecord::setAuthorizations,
        e -> "AUTHORIZATION",
        update);
    record(
        "authorizationDeletes",
        update.getAuthorizationDeletes(),
        PolicyUpdateRecord::setAuthorizationDeletes,
        e -> "AUTHORIZATION",
        update);
    record(
        "membershipDeletes",
        update.getMembershipDeletes(),
        PolicyUpdateRecord::setMembershipDeletes,
        e -> e.getTargetType().name(),
        update);
    record(
        "deletes",
        update.getDeletes(),
        PolicyUpdateRecord::setDeletes,
        e -> e.getEntityType().name(),
        update);
  }

  /**
   * Records the smallest size an entry of the section adds to a chunk, as the splitter counts, per
   * value type of the command that applies it.
   */
  private <T> void record(
      final String section,
      final List<T> entries,
      final BiConsumer<PolicyUpdateRecord, List<T>> setter,
      final Function<T, String> valueTypeOf,
      final PolicyUpdateRecord update) {
    final int emptySize = emptyChunk(update).getLength();
    for (final T entry : entries) {
      final var chunk = emptyChunk(update);
      setter.accept(chunk, List.of(entry));
      smallestEntrySizes.merge(
          valueTypeOf.apply(entry) + " " + section, chunk.getLength() - emptySize, Math::min);
    }
  }

  private static PolicyUpdateRecord emptyChunk(final PolicyUpdateRecord update) {
    return new PolicyUpdateRecord()
        .setPolicyId(update.getPolicyId())
        .setPolicyVersion(update.getPolicyVersion())
        .setBasePolicyVersion(update.getBasePolicyVersion())
        .setSeqNo(update.getSeqNo())
        .setUpdateId(update.getUpdateId());
  }

  private static PolicyUpserts upserts(final Texts texts) {
    return new PolicyUpserts(
        texts.tenantIds().stream()
            .map(id -> new PolicyTenant(id, texts.text("Tenant"), texts.text("Tenant")))
            .toList(),
        texts.ids("role").stream()
            .map(id -> new PolicyRole(id, texts.text("Role"), texts.text("Role")))
            .toList(),
        texts.ids("group").stream()
            .map(id -> new PolicyGroup(id, texts.text("Group"), texts.text("Group")))
            .toList(),
        texts.ids("rule").stream()
            .map(
                id ->
                    new PolicyMappingRule(
                        id, texts.text("Rule"), texts.text("claim"), texts.text(id)))
            .toList(),
        memberships(texts),
        texts.ids("role").stream()
            .map(
                id ->
                    new PolicyAuthorization(
                        authorizationKey(id, texts), List.of("READ_PROCESS_DEFINITION")))
            .toList());
  }

  private static PolicyDeletions deletions(final Texts texts) {
    return new PolicyDeletions(
        texts.tenantIds(),
        texts.ids("role"),
        texts.ids("group"),
        texts.ids("rule"),
        memberships(texts),
        texts.ids("role").stream().map(id -> authorizationKey(id, texts)).toList());
  }

  /**
   * A membership of every type of member in the first entity of every type that has members. A
   * failing update would not commit, so every member exists: a user or client is not looked up, and
   * a group, role or mapping rule is the last one of its type in the upserts.
   */
  private static List<PolicyMembership> memberships(final Texts texts) {
    final var targets =
        Map.of(
            "TENANT", texts.tenantIds().getFirst(),
            "ROLE", texts.ids("role").getFirst(),
            "GROUP", texts.ids("group").getFirst());
    final var members =
        Map.of(
            "USER", texts.text("member"),
            "CLIENT", texts.text("member"),
            "GROUP", texts.ids("group").getLast(),
            "ROLE", texts.ids("role").getLast(),
            "MAPPING_RULE", texts.ids("rule").getLast());
    return MEMBERSHIP_TARGETS.stream()
        .flatMap(
            target ->
                MEMBER_TYPES.get(target).stream()
                    .map(
                        memberType ->
                            new PolicyMembership(
                                target, targets.get(target), memberType, members.get(memberType))))
        .toList();
  }

  private static PolicyAuthorizationKey authorizationKey(final String roleId, final Texts texts) {
    return new PolicyAuthorizationKey(
        "ROLE", roleId, "PROCESS_DEFINITION", "ID", texts.text("process"), null);
  }

  private static PolicyUpserts noUpserts() {
    return PolicyChangeSets.noUpserts();
  }

  private static PolicyDeletions noDeletions() {
    return PolicyChangeSets.noDeletions();
  }

  /**
   * The identifiers and texts of the entries: as short as they come, or padded to the given
   * lengths, if not zero.
   */
  private record Texts(int tenantIdLength, int length) {

    List<String> tenantIds() {
      return IntStream.range(0, ENTRIES_PER_KIND)
          .mapToObj(index -> pad("tenant-" + index, tenantIdLength))
          .toList();
    }

    List<String> ids(final String prefix) {
      return IntStream.range(0, ENTRIES_PER_KIND)
          .mapToObj(index -> text(prefix + "-" + index))
          .toList();
    }

    String text(final String prefix) {
      return pad(prefix, length);
    }

    private static String pad(final String prefix, final int length) {
      return length == 0 ? prefix : prefix + "x".repeat(length - prefix.length());
    }
  }
}
