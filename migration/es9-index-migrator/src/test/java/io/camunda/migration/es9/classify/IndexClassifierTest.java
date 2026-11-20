/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.classify;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.migration.es9.classify.IndexClassifier.Action;
import io.camunda.migration.es9.model.Group;
import io.camunda.migration.es9.model.IndexInfo;
import org.junit.jupiter.api.Test;

final class IndexClassifierTest {

  private final IndexClassifier classifier = new IndexClassifier("");

  private static IndexInfo index(final String name, final long docs, final boolean aliased) {
    return new IndexInfo(name, false, false, docs, aliased, 1, 1);
  }

  @Test
  void shouldDeleteEmptyOptimizeProcessInstanceIndex() {
    // when
    final var result = classifier.classify(index("optimize-process-instance-foo_v8", 0, false));

    // then
    assertThat(result.action()).isEqualTo(Action.DELETE);
    assertThat(result.group()).isEqualTo(Group.OPTIMIZE);
  }

  @Test
  void shouldMatchNamesBehindTheConfiguredIndexPrefix() {
    // given
    final var prefixed = new IndexClassifier("dev");

    // when / then
    assertThat(prefixed.classify(index("dev-analytics_state", 0, false)).action())
        .isEqualTo(Action.COPY);
    assertThat(prefixed.classify(index("dev-operate-user-1.2.0_", 5, false)).action())
        .isEqualTo(Action.DELETE);
  }

  @Test
  void shouldHandleSystemAndBackingIndicesAsOptimizeWork() {
    // when / then
    for (final var name : new String[] {".tasks", ".ds-ilm-history-5-2022.01.01-000001"}) {
      final var result = classifier.classify(index(name, 0, false));
      assertThat(result.action()).as(name).isEqualTo(Action.SYSTEM);
      assertThat(result.group()).as(name).isEqualTo(Group.OPTIMIZE);
    }
  }

  @Test
  void shouldCopyEveryOtherOptimizeIndexEvenWhenEmpty() {
    // when
    final var result =
        classifier.classify(index("optimize-position-based-import-index_v3", 0, false));

    // then
    assertThat(result.action()).isEqualTo(Action.COPY);
    assertThat(result.group()).isEqualTo(Group.OPTIMIZE);
  }

  @Test
  void shouldCopyAnalyticsStateAndZeebeRecordsAsOc() {
    // when / then
    for (final var name : new String[] {"analytics_state", "zeebe-record-job_8.2.0_2023-01-01"}) {
      final var result = classifier.classify(index(name, 0, false));
      assertThat(result.action()).as(name).isEqualTo(Action.COPY);
      assertThat(result.group()).as(name).isEqualTo(Group.OC);
    }
  }

  @Test
  void shouldDeleteCleanupListNameEvenWhenNotEmpty() {
    // when
    final var result = classifier.classify(index("operate-user-1.2.0_", 5, false));

    // then
    assertThat(result.action()).isEqualTo(Action.DELETE);
    assertThat(result.group()).isEqualTo(Group.OC);
  }

  @Test
  void shouldCopyCurrentDescriptorEvenWhenEmpty() {
    // when
    final var result = classifier.classify(index("operate-list-view-8.3.0_", 0, false));

    // then
    assertThat(result.action()).isEqualTo(Action.COPY);
  }

  @Test
  void shouldCopyDatedIndexOfACurrentDescriptor() {
    assertThat(classifier.classify(index("operate-list-view-8.3.0_2023-01-01", 0, false)).action())
        .isEqualTo(Action.COPY);
  }

  @Test
  void shouldNotDeleteACleanupNameThatIsAlsoCurrent() {
    assertThat(IndexClassifier.CLEANUP_LIST)
        .noneMatch(
            name -> IndexClassifier.CURRENT_DESCRIPTOR_NAMES.stream().anyMatch(name::startsWith));
  }

  @Test
  void shouldDeleteEmptyOutOfDateOcIndex() {
    assertThat(classifier.classify(index("operate-variable-8.2.0_", 0, false)).action())
        .isEqualTo(Action.DELETE);
  }

  @Test
  void shouldBlockNonEmptyOutOfDateOcIndexWithoutAlias() {
    // when
    final var result = classifier.classify(index("operate-variable-8.2.0_", 3, false));

    // then
    assertThat(result.action()).isEqualTo(Action.BLOCKED);
    assertThat(result.group()).isNull();
  }

  @Test
  void shouldCopyNonEmptyOutOfDateOcIndexWithAlias() {
    assertThat(classifier.classify(index("operate-variable-8.2.0_", 3, true)).action())
        .isEqualTo(Action.COPY);
  }

  @Test
  void shouldBlockIndexInNoGroupWhateverItsContentOrAlias() {
    assertThat(classifier.classify(index("foo", 3, false)).action()).isEqualTo(Action.BLOCKED);
    assertThat(classifier.classify(index("foo", 0, false)).action()).isEqualTo(Action.BLOCKED);
    assertThat(classifier.classify(index("foo", 3, true)).action()).isEqualTo(Action.BLOCKED);
  }

  @Test
  void shouldBlockUnreadableIndexWhateverItsName() {
    // when
    final var result =
        classifier.classify(new IndexInfo("analytics_state", false, true, -1, false, 1, 1));

    // then
    assertThat(result.action()).isEqualTo(Action.BLOCKED);
  }

  @Test
  void shouldTellTheGroupOfAnIndexName() {
    // given: a classifier without prefix

    // when
    final var optimize = classifier.groupOf("optimize-foo");
    final var system = classifier.groupOf(".tasks");
    final var analytics = classifier.groupOf("analytics_state");
    final var operate = classifier.groupOf("operate-list-view-8.3.0_");
    final var stray = classifier.groupOf("stray-index");

    // then
    assertThat(optimize).isEqualTo(Group.OPTIMIZE);
    assertThat(system).isEqualTo(Group.OPTIMIZE);
    assertThat(analytics).isEqualTo(Group.OC);
    assertThat(operate).isEqualTo(Group.OC);
    assertThat(stray).isNull();
  }
}
