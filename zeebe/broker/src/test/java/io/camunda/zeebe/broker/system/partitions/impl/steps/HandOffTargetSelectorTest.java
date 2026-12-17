/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.protocol.impl.encoding.BrokerInfo;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class HandOffTargetSelectorTest {
  private static final String GROUP = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
  private static final MemberId LOCAL = MemberId.from("0");
  private static final VersionInfo REQUIRED = new VersionInfo(8, 11, 0);

  private final ClusterMembershipService membership = mock(ClusterMembershipService.class);

  @BeforeEach
  void setUp() {
    final var local = mock(Member.class);
    when(local.id()).thenReturn(LOCAL);
    when(membership.getLocalMember()).thenReturn(local);
    register(LOCAL, "8.10.13", true);
  }

  @Test
  void shouldSelectReplicaRunningTheRecordsVersion() {
    // given
    register(MemberId.from("1"), "8.10.13", true);
    register(MemberId.from("2"), "8.11.0", true);

    // when
    final var target = select("0", "1", "2");

    // then
    assertThat(target).hasValue(MemberId.from("2"));
  }

  @Test
  void shouldSelectReplicaRunningANewerVersionIgnoringQualifier() {
    // given
    register(MemberId.from("1"), "8.12.0-SNAPSHOT", true);

    // when
    final var target = select("0", "1");

    // then
    assertThat(target).hasValue(MemberId.from("1"));
  }

  @Test
  void shouldSelectLowestMemberIdAmongSuitableReplicas() {
    // given
    register(MemberId.from("1"), "8.11.0", true);
    register(MemberId.from("2"), "8.11.1", true);

    // when
    final var target = select("2", "1", "0");

    // then
    assertThat(target).hasValue(MemberId.from("1"));
  }

  @Test
  void shouldNotSelectUnreachableReplica() {
    // given
    register(MemberId.from("1"), "8.11.0", false);
    register(MemberId.from("2"), "8.11.0", true);

    // when
    final var target = select("0", "1", "2");

    // then
    assertThat(target).hasValue(MemberId.from("2"));
  }

  @Test
  void shouldNotSelectAnyReplicaWhenNoneRunsTheRecordsVersion() {
    // given
    register(MemberId.from("1"), "8.10.14", true);
    register(MemberId.from("2"), "8.10.13", true);

    // when
    final var target = select("0", "1", "2");

    // then
    assertThat(target).isEmpty();
  }

  @Test
  void shouldNotSelectReplicaWithoutBrokerInfoOrMembership() {
    // given
    final var withoutInfo = mock(Member.class);
    when(withoutInfo.isReachable()).thenReturn(true);
    when(withoutInfo.properties()).thenReturn(new Properties());
    when(membership.getMember(MemberId.from("1"))).thenReturn(withoutInfo);

    // when
    final var target = select("0", "1", "2");

    // then
    assertThat(target).isEmpty();
  }

  private Optional<MemberId> select(final String... replicas) {
    return HandOffTargetSelector.select(
        List.of(replicas).stream().map(MemberId::from).toList(), membership, GROUP, REQUIRED);
  }

  private void register(final MemberId id, final String version, final boolean reachable) {
    final var brokerInfo = new BrokerInfo(Integer.parseInt(id.id()), null, "localhost:26501");
    brokerInfo.setVersion(version);
    brokerInfo.setPartitionGroup(GROUP);
    final var properties = new Properties();
    brokerInfo.writeIntoProperties(properties);
    final var member = mock(Member.class);
    when(member.isReachable()).thenReturn(reachable);
    when(member.properties()).thenReturn(properties);
    when(membership.getMember(id)).thenReturn(member);
  }
}
