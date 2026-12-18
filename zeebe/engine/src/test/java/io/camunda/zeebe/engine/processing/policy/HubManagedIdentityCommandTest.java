/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import org.junit.ClassRule;
import org.junit.Test;

/** Hub is the only source of the identity data of a hub-managed physical tenant. */
public final class HubManagedIdentityCommandTest {

  @ClassRule
  public static final EngineRule ENGINE =
      EngineRule.singlePartition()
          .withEngineConfig(config -> config.setHubManaged(true).setHubTarget("hub-target"));

  @Test
  public void shouldRejectARoleCreatedThroughTheIdentityApi() {
    // when
    final var rejection = ENGINE.role().newRole(uid("role")).expectRejection().create();

    // then
    assertRejectedAsNotFromHub(rejection);
  }

  @Test
  public void shouldRejectATenantCreatedThroughTheIdentityApi() {
    // when
    final var rejection =
        ENGINE.tenant().newTenant().withTenantId(uid("tenant")).expectRejection().create();

    // then
    assertRejectedAsNotFromHub(rejection);
  }

  @Test
  public void shouldRejectAUserCreatedThroughTheIdentityApi() {
    // when
    final var rejection =
        ENGINE
            .user()
            .newUser(uid("user"))
            .withName("name")
            .withEmail("user@example.com")
            .withPassword("password")
            .expectRejection()
            .create();

    // then
    assertRejectedAsUserFromIdentityProvider(rejection);
  }

  @Test
  public void shouldRejectAUserUpdatedThroughTheIdentityApi() {
    // when
    final var rejection =
        ENGINE
            .user()
            .updateUser()
            .withUsername(uid("user"))
            .withName("new")
            .expectRejection()
            .update();

    // then
    assertRejectedAsUserFromIdentityProvider(rejection);
  }

  @Test
  public void shouldRejectAUserDeletedThroughTheIdentityApi() {
    // when
    final var rejection = ENGINE.user().deleteUser(uid("user")).expectRejection().delete();

    // then
    assertRejectedAsUserFromIdentityProvider(rejection);
  }

  @Test
  public void shouldRejectTheInitialAdmin() {
    // when
    final var rejection =
        ENGINE
            .user()
            .newInitialAdminUser(uid("admin"))
            .withName("name")
            .withEmail("admin@example.com")
            .withPassword("password")
            .expectRejection()
            .create();

    // then
    assertRejectedAsUserFromIdentityProvider(rejection);
  }

  private static void assertRejectedAsNotFromHub(final Record<?> rejection) {
    assertRejectedWithoutEvents(rejection, "to be part of a policy update from Hub");
  }

  private static void assertRejectedAsUserFromIdentityProvider(final Record<?> rejection) {
    assertRejectedWithoutEvents(
        rejection, "the users of a hub-managed physical tenant come from its identity provider");
  }

  private static void assertRejectedWithoutEvents(
      final Record<?> rejection, final String expectedReason) {
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.FORBIDDEN);
    assertThat(rejection.getRejectionReason()).contains(expectedReason);
    // the partition processes commands in order, so every record of the rejected command comes
    // before the rejection of a command sent after it
    final var marker = ENGINE.role().newRole(uid("marker")).expectRejection().create();
    assertThat(
            RecordingExporter.records()
                .limit(record -> record.getPosition() >= marker.getPosition())
                .filter(record -> record.getRecordType() == RecordType.EVENT)
                .filter(
                    record ->
                        record.getSourceRecordPosition() == rejection.getSourceRecordPosition()))
        .describedAs("events written for the rejected command")
        .isEmpty();
  }

  private static String uid(final String prefix) {
    return prefix + "-" + Strings.newRandomValidIdentityId();
  }
}
