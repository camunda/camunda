/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration.mi;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.ManagementIdentityTestFixture;
import io.camunda.optimize.service.security.migration.mi.Mi.Snapshot;
import io.camunda.optimize.service.util.configuration.MiMigrationConfiguration;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The reader pages users and groups with {@code page} from 0 and stops on a short page. A real
 * Management Identity must agree, or users are read twice or missed.
 */
@Tag("ccsm-test")
class ManagementIdentityClientIT {

  @Test
  void shouldReadEveryUserAndGroupOnceWhenManagementIdentityAnswersInPagesOfOne() throws Exception {
    // given
    final Snapshot onePage = read(100);

    // when
    final Snapshot pagesOfOne = read(1);

    // then
    assertThat(userIds(onePage)).hasSizeGreaterThan(1);
    assertThat(groupIds(onePage)).isNotEmpty();
    assertThat(userIds(pagesOfOne)).doesNotHaveDuplicates().isEqualTo(userIds(onePage));
    assertThat(groupIds(pagesOfOne)).doesNotHaveDuplicates().isEqualTo(groupIds(onePage));
  }

  private static Snapshot read(final int pageSize) throws MiUnavailableException {
    final MiMigrationConfiguration settings = ManagementIdentityTestFixture.migrationSettings();
    return new ManagementIdentityClient(
            URI.create(settings.getBaseUrl()),
            URI.create(settings.getTokenUrl()),
            settings.getClientId(),
            settings.getClientSecret(),
            settings.getIdentityAudience(),
            settings.getScope(),
            pageSize)
        .read();
  }

  private static List<String> userIds(final Snapshot snapshot) {
    return snapshot.users().stream().map(user -> user.user().id()).sorted().toList();
  }

  private static List<String> groupIds(final Snapshot snapshot) {
    return snapshot.groups().stream().map(group -> group.group().id()).sorted().toList();
  }
}
