/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http.search;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.gateway.protocol.model.AdvancedStringFilter;
import io.camunda.gateway.protocol.model.simple.ElementInstanceFilter;
import io.camunda.gateway.protocol.model.simple.ElementInstanceFilterFields;
import io.camunda.gateway.protocol.model.simple.ProcessDefinitionFilter;
import io.camunda.gateway.protocol.model.simple.ProcessDefinitionFilterFields;
import io.camunda.gateway.protocol.model.simple.UserTaskFilter;
import io.camunda.gateway.protocol.model.simple.UserTaskFilterFields;
import java.util.List;
import org.junit.jupiter.api.Test;

class SimpleSearchQueryMapperTest {

  @Test
  void shouldMapElementInstanceOrGroupsIndependentlyOfTheOuterFilter() {
    // given
    final var simpleFilter =
        new ElementInstanceFilter()
            .tenantId("tenant-a")
            .$or(
                List.of(
                    new ElementInstanceFilterFields()
                        .type(ElementInstanceFilterFields.TypeEnum.USER_TASK),
                    new ElementInstanceFilterFields().hasIncident(true)));

    // when
    final var filter = SimpleSearchQueryMapper.toElementInstanceFilter(simpleFilter);

    // then
    assertThat(filter.getTenantId()).isEqualTo("tenant-a");
    assertThat(filter.get$Or()).hasSize(2);
    assertThat(filter.get$Or().getFirst().getType().getValue()).isEqualTo("USER_TASK");
    assertThat(filter.get$Or().getFirst().getHasIncident()).isNull();
    assertThat(filter.get$Or().getLast().getHasIncident()).isTrue();
    assertThat(filter.get$Or().getLast().getType()).isNull();
  }

  @Test
  void shouldMapProcessDefinitionOrGroups() {
    // given
    final var simpleFilter =
        new ProcessDefinitionFilter()
            .isLatestVersion(true)
            .$or(
                List.of(
                    new ProcessDefinitionFilterFields().processDefinitionId("invoice"),
                    new ProcessDefinitionFilterFields().name("Invoice")));

    // when
    final var filter = SimpleSearchQueryMapper.toProcessDefinitionFilter(simpleFilter);

    // then
    assertThat(filter.getIsLatestVersion()).isTrue();
    assertThat(filter.get$Or()).hasSize(2);
    assertThat(((AdvancedStringFilter) filter.get$Or().get(0).getProcessDefinitionId()).get$Eq())
        .isEqualTo("invoice");
    assertThat(filter.get$Or().get(0).getName()).isNull();
    assertThat(((AdvancedStringFilter) filter.get$Or().get(1).getName()).get$Eq())
        .isEqualTo("Invoice");
    assertThat(filter.get$Or().get(1).getProcessDefinitionId()).isNull();
  }

  @Test
  void shouldNotSetProcessDefinitionOrGroupsWhenListIsEmpty() {
    // given
    final var simpleFilter = new ProcessDefinitionFilter().$or(List.of());

    // when
    final var filter = SimpleSearchQueryMapper.toProcessDefinitionFilter(simpleFilter);

    // then
    assertThat(filter.get$Or()).isNullOrEmpty();
  }

  @Test
  void shouldMapUserTaskDisplayName() {
    // given
    final var simpleFilter = new UserTaskFilter().displayName("Review loan for Alice");

    // when
    final var filter = SimpleSearchQueryMapper.toUserTaskFilter(simpleFilter);

    // then
    assertThat(((AdvancedStringFilter) filter.getDisplayName()).get$Eq())
        .isEqualTo("Review loan for Alice");
  }

  @Test
  void shouldMapUserTaskDisplayNameInOrGroups() {
    // given
    final var simpleFilter =
        new UserTaskFilter()
            .$or(
                List.of(
                    new UserTaskFilterFields().displayName("Review loan for Alice"),
                    new UserTaskFilterFields().name("Review")));

    // when
    final var filter = SimpleSearchQueryMapper.toUserTaskFilter(simpleFilter);

    // then
    assertThat(filter.get$Or()).hasSize(2);
    assertThat(((AdvancedStringFilter) filter.get$Or().get(0).getDisplayName()).get$Eq())
        .isEqualTo("Review loan for Alice");
    assertThat(filter.get$Or().get(1).getDisplayName()).isNull();
  }
}
