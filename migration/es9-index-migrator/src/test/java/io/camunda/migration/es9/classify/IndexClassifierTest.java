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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class IndexClassifierTest {

  private final IndexClassifier classifier = new IndexClassifier();

  private static IndexInfo index(final String name, final long docs, final boolean aliased) {
    return new IndexInfo(name, false, false, false, docs, 0, aliased);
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
  void shouldCopyANonEmptyOptimizeProcessInstanceIndex() {
    // when
    final var result = classifier.classify(index("optimize-process-instance-foo_v8", 3, false));

    // then
    assertThat(result.action()).isEqualTo(Action.COPY);
    assertThat(result.group()).isEqualTo(Group.OPTIMIZE);
  }

  @Test
  void shouldHandleIndicesThatEsReportsAsSystemAsOptimizeWork() {
    // given
    final var system = new IndexInfo(".tasks", false, false, true, 0, 0, false);

    // when
    final var result = classifier.classify(system);

    // then
    assertThat(result.action()).isEqualTo(Action.SYSTEM);
    assertThat(result.group()).isEqualTo(Group.OPTIMIZE);
  }

  @Test
  void shouldBlockADotIndexThatEsDoesNotReportAsSystem() {
    // when
    final var result = classifier.classify(index(".my-custom", 3, false));

    // then
    assertThat(result.action()).isEqualTo(Action.BLOCKED);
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

  @ParameterizedTest
  @ValueSource(
      strings = {
        "tasklist-process-8.4.0_",
        "operate-user-1.2.0_",
        "tasklist-variable-8.3.0_",
        "tasklist-import-position-8.2.0_",
        "tasklist-flownode-instance-8.3.0_",
        "operate-web-session-1.1.0_",
        "tasklist-metric-8.3.0_",
        "operate-import-position-8.3.0_",
        "operate-migration-steps-repository-1.1.0_",
        "tasklist-web-session-1.1.0_",
        "tasklist-user-1.4.0_",
        "operate-user-task-8.5.0_",
        "tasklist-process-instance-8.3.0_",
        "operate-metric-8.3.0_",
        "tasklist-migration-steps-repository-1.1.0_",
        "tasklist-list-view-8.6.0_"
      })
  void shouldDeleteEveryCleanupListName(final String name) {
    // when
    final var result = classifier.classify(index(name, 5, false));

    // then
    assertThat(result.action()).isEqualTo(Action.DELETE);
    assertThat(IndexClassifier.CLEANUP_LIST).contains(name).hasSize(16);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "operate-batch-operation-1.0.0_",
        "operate-decision-8.3.0_",
        "operate-decision-instance-8.3.0_",
        "operate-decision-requirements-8.3.0_",
        "operate-event-8.3.0_",
        "operate-flownode-instance-8.3.1_",
        "operate-incident-8.3.1_",
        "operate-job-8.6.0_",
        "operate-list-view-8.3.0_",
        "operate-message-8.5.0_",
        "operate-metadata-8.8.0_",
        "operate-operation-8.4.1_",
        "operate-post-importer-queue-8.3.0_",
        "operate-process-8.3.0_",
        "operate-sequence-flow-8.3.0_",
        "operate-variable-8.3.0_",
        "tasklist-draft-task-variable-8.3.0_",
        "tasklist-form-8.4.0_",
        "tasklist-task-8.8.0_",
        "tasklist-task-variable-8.3.0_"
      })
  void shouldCopyEveryCurrentDescriptorEvenWhenNonEmptyWithoutAlias(final String name) {
    // when
    final var result = classifier.classify(index(name, 3, false));

    // then
    assertThat(result.action()).isEqualTo(Action.COPY);
    assertThat(result.group()).isEqualTo(Group.OC);
    assertThat(IndexClassifier.CURRENT_DESCRIPTOR_NAMES).contains(name).hasSize(20);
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
        classifier.classify(new IndexInfo("analytics_state", false, true, false, -1, -1, false));

    // then
    assertThat(result.action()).isEqualTo(Action.BLOCKED);
  }

  @Test
  void shouldTellTheGroupOfAnIndexName() {
    // given: a classifier

    // when
    final var optimize = classifier.groupOf("optimize-foo");
    final var analytics = classifier.groupOf("analytics_state");
    final var operate = classifier.groupOf("operate-list-view-8.3.0_");
    final var tasklist = classifier.groupOf("tasklist-task-8.8.0_");
    final var zeebe = classifier.groupOf("zeebe-record-job_8.2.0_2023-01-01");
    final var stray = classifier.groupOf("stray-index");

    // then
    assertThat(optimize).isEqualTo(Group.OPTIMIZE);
    assertThat(analytics).isEqualTo(Group.OC);
    assertThat(operate).isEqualTo(Group.OC);
    assertThat(tasklist).isEqualTo(Group.OC);
    assertThat(zeebe).isEqualTo(Group.OC);
    assertThat(stray).isNull();
  }

  @ParameterizedTest
  @CsvSource({
    "ilm-history-5,true",
    ".logs-deprecation.elasticsearch-default,true",
    "ilm-history-5-000001,false",
    "ilm-history-7,false",
    "logs-app,false"
  })
  void shouldTellWhichStreamsMigrateDeletes(final String stream, final boolean deletable) {
    assertThat(new IndexClassifier().isDeletableStream(stream)).isEqualTo(deletable);
  }
}
