/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.read.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.db.rdbms.read.RdbmsReaderConfig;
import io.camunda.db.rdbms.sql.CaseMapper;
import io.camunda.db.rdbms.write.domain.CaseDbModel;
import io.camunda.db.rdbms.write.domain.CaseStageDbModel;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.search.query.SearchQueryBuilders;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.authz.AuthorizationCheck;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.security.core.authz.TenantCheck;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class CaseDbReaderTest {

  private final CaseMapper caseMapper = mock(CaseMapper.class);
  private final CaseDbReader reader =
      new CaseDbReader(caseMapper, RdbmsReaderConfig.builder().build());

  private static CaseDbModel caseModel(final long key) {
    return new CaseDbModel(
        key, key + 1000, key + 1000, "proc", "tenant", null, null, CaseState.ACTIVE, 1);
  }

  private static CaseStageDbModel stage(
      final long caseKey, final String elementId, final List<String> next) {
    return new CaseStageDbModel(
        caseKey, elementId, "name", false, false, CaseStageState.ACTIVE, next);
  }

  @Test
  void shouldReturnEmptyWithoutAccess() {
    final var result =
        reader.search(
            SearchQueryBuilders.caseSearchQuery().build(),
            ResourceAccessChecks.of(
                AuthorizationCheck.enabled(
                    RequiredAuthorization.of(a -> a.processDefinition().readProcessDefinition())),
                TenantCheck.disabled()));

    assertThat(result.items()).isEmpty();
    verifyNoInteractions(caseMapper);
  }

  @Test
  void shouldAttachStagesWithOneQuery() {
    when(caseMapper.count(any())).thenReturn(2L);
    when(caseMapper.search(any())).thenReturn(List.of(caseModel(1), caseModel(2)));
    when(caseMapper.findStages(any()))
        .thenReturn(
            List.of(stage(1, "a", List.of()), stage(1, "b", List.of()), stage(2, "c", List.of())));

    final var result =
        reader.search(
            SearchQueryBuilders.caseSearchQuery().build(), ResourceAccessChecks.disabled());

    assertThat(result.items()).hasSize(2);
    assertThat(result.items().get(0).stages()).extracting("elementId").containsExactly("a", "b");
    assertThat(result.items().get(1).stages()).extracting("elementId").containsExactly("c");
    verify(caseMapper, times(1)).findStages(List.of(1L, 2L));
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldChunkStageKeysAt1000() {
    final var models =
        LongStream.rangeClosed(1, 1001).mapToObj(CaseDbReaderTest::caseModel).toList();
    when(caseMapper.count(any())).thenReturn(1001L);
    when(caseMapper.search(any())).thenReturn(models);
    when(caseMapper.findStages(any())).thenReturn(List.of());

    reader.search(SearchQueryBuilders.caseSearchQuery().build(), ResourceAccessChecks.disabled());

    final ArgumentCaptor<List<Long>> captor = ArgumentCaptor.forClass(List.class);
    verify(caseMapper, times(2)).findStages(captor.capture());
    assertThat(captor.getAllValues().get(0)).hasSize(1000);
    assertThat(captor.getAllValues().get(1)).containsExactly(1001L);
  }

  @Test
  void shouldReturnNullWhenCaseMissing() {
    when(caseMapper.findOne(5L)).thenReturn(null);

    assertThat(reader.getByKey(5L, ResourceAccessChecks.disabled())).isNull();
  }

  @Test
  void shouldGetByKeyWithStagesAndNextStageIds() {
    when(caseMapper.findOne(1L)).thenReturn(caseModel(1));
    when(caseMapper.findStages(List.of(1L))).thenReturn(List.of(stage(1, "a", List.of("b", "c"))));

    final var entity = reader.getByKey(1L, ResourceAccessChecks.disabled());

    assertThat(entity).isNotNull();
    assertThat(entity.stages()).hasSize(1);
    assertThat(entity.stages().getFirst().nextStageIds()).containsExactly("b", "c");
  }
}
