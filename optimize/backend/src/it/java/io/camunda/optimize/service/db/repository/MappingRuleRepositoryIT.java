/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.repository;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.AbstractBrokerlessZeebeCCSMIT;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class MappingRuleRepositoryIT extends AbstractBrokerlessZeebeCCSMIT {

  private MappingRuleRepository mappingRuleRepository;

  @BeforeEach
  void setup() {
    mappingRuleRepository = embeddedOptimizeExtension.getBean(MappingRuleRepository.class);
  }

  @Test
  void shouldUpdateOnlyAnExistingMappingRule() {
    // given
    final String mappingRuleId = uniqueId();
    final String missingId = uniqueId();
    mappingRuleRepository.insertIfAbsent(new MappingRuleDto(mappingRuleId, "groups", "ops", "Ops"));

    // when
    final boolean updated =
        mappingRuleRepository.update(new MappingRuleDto(mappingRuleId, "roles", "sre", "SRE"));
    final boolean created =
        mappingRuleRepository.update(new MappingRuleDto(missingId, "roles", "dev", "Dev"));

    // then
    assertThat(updated).isTrue();
    assertThat(mappingRuleRepository.get(mappingRuleId))
        .contains(new MappingRuleDto(mappingRuleId, "roles", "sre", "SRE"));
    assertThat(created).isFalse();
    assertThat(mappingRuleRepository.get(missingId)).isEmpty();
  }

  @Test
  void shouldReplaceMappingRuleOnUpsert() {
    // given
    final String mappingRuleId = uniqueId();
    mappingRuleRepository.upsert(new MappingRuleDto(mappingRuleId, "groups", "analysts", "A"));
    final MappingRuleDto changed =
        new MappingRuleDto(mappingRuleId, "$.department", "finance", "Finance department");

    // when
    mappingRuleRepository.upsert(changed);

    // then
    assertThat(mappingRuleRepository.get(mappingRuleId)).contains(changed);
    assertThat(mappingRuleRepository.getAll()).containsExactly(changed);
  }

  @Test
  void shouldReturnOnePageOfMappingRulesOrderedByMappingRuleId() {
    // given
    final String prefix = uniqueId();
    mappingRuleRepository.upsert(new MappingRuleDto(prefix + "-c", "groups", prefix + "c", "C"));
    mappingRuleRepository.upsert(new MappingRuleDto(prefix + "-a", "groups", prefix + "a", "A"));
    mappingRuleRepository.upsert(new MappingRuleDto(prefix + "-b", "groups", prefix + "b", "B"));

    // when
    final var all = mappingRuleRepository.search(new SearchQueryPage(0, 1000));
    final var first = mappingRuleRepository.search(new SearchQueryPage(0, 1));

    // then
    assertThat(all.items())
        .extracting(MappingRuleDto::mappingRuleId)
        .filteredOn(id -> id.startsWith(prefix))
        .containsExactly(prefix + "-a", prefix + "-b", prefix + "-c");
    assertThat(all.page().totalItems()).isGreaterThanOrEqualTo(3);
    assertThat(first.items()).hasSize(1);
    assertThat(first.page().totalItems()).isEqualTo(all.page().totalItems());
  }

  @Test
  void shouldReturnOnePageOfOnlyTheMappingRulesWithTheGivenIds() {
    // given
    final String prefix = uniqueId();
    final MappingRuleDto b = new MappingRuleDto(prefix + "-b", "groups", prefix + "b", "B");
    mappingRuleRepository.upsert(new MappingRuleDto(prefix + "-a", "groups", prefix + "a", "A"));
    mappingRuleRepository.upsert(b);
    mappingRuleRepository.upsert(new MappingRuleDto(prefix + "-c", "groups", prefix + "c", "C"));

    // when
    final var page =
        mappingRuleRepository.search(
            new SearchQueryPage(0, 1), List.of(prefix + "-c", prefix + "-b", prefix + "-gone"));

    // then
    assertThat(page.items()).containsExactly(b);
    assertThat(page.page().totalItems()).isEqualTo(2);
    assertThat(mappingRuleRepository.search(new SearchQueryPage(0, 10), List.of()).items())
        .isEmpty();
  }

  @Test
  void shouldInsertOnlyWhenNoMappingRuleWithTheIdExists() {
    // given
    final String mappingRuleId = uniqueId();
    final MappingRuleDto first = new MappingRuleDto(mappingRuleId, "groups", "analysts", "A");

    // when
    final boolean firstInserted = mappingRuleRepository.insertIfAbsent(first);
    final boolean secondInserted =
        mappingRuleRepository.insertIfAbsent(
            new MappingRuleDto(mappingRuleId, "$.department", "finance", "Finance department"));

    // then the second insert leaves the first untouched
    assertThat(firstInserted).isTrue();
    assertThat(secondInserted).isFalse();
    assertThat(mappingRuleRepository.get(mappingRuleId)).contains(first);
  }

  @Test
  void shouldDeleteOnlyTheGivenMappingRule() {
    // given
    final MappingRuleDto deleted = new MappingRuleDto(uniqueId(), "groups", "analysts", "A");
    final MappingRuleDto kept = new MappingRuleDto(uniqueId(), "groups", "admins", "B");
    mappingRuleRepository.upsert(deleted);
    mappingRuleRepository.upsert(kept);

    // when
    mappingRuleRepository.delete(deleted.mappingRuleId());
    mappingRuleRepository.delete(uniqueId());

    // then
    assertThat(mappingRuleRepository.get(deleted.mappingRuleId())).isEmpty();
    assertThat(mappingRuleRepository.getAll()).containsExactly(kept);
  }

  @Test
  void shouldFindTheMappingRuleMatchingBothClaimNameAndValue() {
    // given
    final String claimValue = uniqueId();
    final MappingRuleDto matching = new MappingRuleDto(uniqueId(), "groups", claimValue, "A");
    mappingRuleRepository.upsert(matching);
    mappingRuleRepository.upsert(new MappingRuleDto(uniqueId(), "roles", claimValue, "B"));

    // when / then
    assertThat(mappingRuleRepository.getByClaim("groups", claimValue)).contains(matching);
    assertThat(mappingRuleRepository.getByClaim("groups", uniqueId())).isEmpty();
  }

  private static String uniqueId() {
    return "mapping-rule-" + UUID.randomUUID();
  }
}
