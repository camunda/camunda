/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.backup;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.implement;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.webapps.schema.descriptors.backup.BackupPriority;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class BackupPrioritiesTest {

  static final List<JavaClass> ALL_IMPLEMENTATIONS;

  static {
    ALL_IMPLEMENTATIONS =
        new ClassFileImporter()
                .importPackages("io.camunda.webapps.schema")
                .that(implement(BackupPriority.class))
                .stream()
                .filter(clz -> !clz.getName().contains("Abstract"))
                .toList();
  }

  @BeforeAll
  public static void setUp() {
    new UnifiedConfigurationHelper(new MockEnvironment());
  }

  @AfterAll
  public static void tearDown() {
    UnifiedConfigurationHelper.setCustomEnvironment(null);
  }

  @Test
  public void allImplementationsContainIndicesFromAllApps() {
    final var index =
        ALL_IMPLEMENTATIONS.stream()
            .filter(clz -> clz.getPackage().getName().contains("index"))
            .toList();
    assertThat(index).isNotEmpty();
    final var template =
        ALL_IMPLEMENTATIONS.stream()
            .filter(clz -> clz.getPackage().getName().contains("template"))
            .toList();
    assertThat(template).isNotEmpty();
  }

  @Test
  public void onlyOneInterfaceIsImplemented() {
    assertThat(ALL_IMPLEMENTATIONS)
        .allSatisfy(
            clazz ->
                assertThat(
                        clazz.getAllRawInterfaces().stream()
                            .filter(i -> i.getName().matches(".*.Prio\\d+Backup"))
                            .count())
                    .isEqualTo(1));
  }

  @Test
  public void testBackupPriorities() {
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.elasticsearch);
    final var priorities =
        BackupServiceRegistryConfiguration.backupPriorities(
            camunda.getData().getSecondaryStorage());

    final Set<String> allPriorities =
        priorities.allPriorities().map(obj -> obj.getClass().getName()).collect(Collectors.toSet());

    final var missingInBackup = new HashSet<String>();
    ALL_IMPLEMENTATIONS.forEach(
        clzz -> {
          final var noSubclassMatch =
              clzz.getSubclasses().stream().noneMatch(sub -> allPriorities.contains(sub.getName()));
          if (!allPriorities.contains(clzz.getName()) && noSubclassMatch) {
            missingInBackup.add(clzz.getName());
          }
        });
    assertThat(missingInBackup).isEmpty();
  }

  @Test
  public void testBackupPrioritiesIndicesSplitBySnapshot() {
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.elasticsearch);
    final var priorities =
        BackupServiceRegistryConfiguration.backupPriorities(
            camunda.getData().getSecondaryStorage());

    final var indices = priorities.indicesSplitBySnapshot().toList();

    assertThat(indices.size()).isEqualTo(7);
    final var iterator = indices.iterator();
    // PRIO 1
    assertThat(iterator.next().allIndices())
        .containsExactlyInAnyOrder(
            "operate-metadata-8.8.0_",
            "camunda-history-deletion-8.9.0_",
            "camunda-storage-ordinal-8.11.0_");
    // PRIO 2 main indices
    assertThat(iterator.next().allIndices())
        .containsExactlyInAnyOrder("operate-list-view-8.3.0_", "tasklist-task-8.8.0_");
    // PRIO 2 dated indices
    assertThat(iterator.next().allIndices())
        .containsExactlyInAnyOrder(
            "operate-list-view-8.3.0_*",
            "-operate-list-view-8.3.0_",
            "tasklist-task-8.8.0_*",
            "-tasklist-task-8.8.0_");
    // PRIO 3 main indices
    assertThat(iterator.next().allIndices())
        .containsExactlyInAnyOrder(
            "camunda-agent-instance-8.10.0_",
            "camunda-case-8.11.0_",
            "camunda-correlated-message-subscription-8.8.0_",
            "operate-batch-operation-1.0.0_",
            "operate-operation-8.4.1_",
            "operate-decision-instance-8.3.0_",
            "operate-event-8.3.0_",
            "operate-flownode-instance-8.3.1_",
            "operate-job-8.6.0_",
            "operate-incident-8.3.1_",
            "operate-message-8.5.0_",
            "operate-post-importer-queue-8.3.0_",
            "operate-sequence-flow-8.3.0_",
            "operate-variable-8.3.0_",
            "tasklist-draft-task-variable-8.3.0_",
            "tasklist-task-variable-8.3.0_");
    // PRIO 3 dated indices
    assertThat(iterator.next().allIndices())
        .containsExactlyInAnyOrder(
            "camunda-agent-instance-8.10.0_*",
            "-camunda-agent-instance-8.10.0_",
            "camunda-case-8.11.0_*",
            "-camunda-case-8.11.0_",
            "camunda-correlated-message-subscription-8.8.0_*",
            "-camunda-correlated-message-subscription-8.8.0_",
            "operate-batch-operation-1.0.0_*",
            "-operate-batch-operation-1.0.0_",
            "operate-operation-8.4.1_*",
            "-operate-operation-8.4.1_",
            "operate-decision-instance-8.3.0_*",
            "-operate-decision-instance-8.3.0_",
            "operate-event-8.3.0_*",
            "-operate-event-8.3.0_",
            "operate-flownode-instance-8.3.1_*",
            "-operate-flownode-instance-8.3.1_",
            "operate-incident-8.3.1_*",
            "-operate-incident-8.3.1_",
            "operate-job-8.6.0_*",
            "-operate-job-8.6.0_",
            "operate-message-8.5.0_*",
            "-operate-message-8.5.0_",
            "operate-post-importer-queue-8.3.0_*",
            "-operate-post-importer-queue-8.3.0_",
            "operate-sequence-flow-8.3.0_*",
            "-operate-sequence-flow-8.3.0_",
            "operate-variable-8.3.0_*",
            "-operate-variable-8.3.0_",
            "tasklist-draft-task-variable-8.3.0_*",
            "-tasklist-draft-task-variable-8.3.0_",
            "tasklist-task-variable-8.3.0_*",
            "-tasklist-task-variable-8.3.0_");

    // PRIO 4 main indices
    assertThat(iterator.next().allIndices())
        .containsExactlyInAnyOrder(
            "operate-decision-8.3.0_",
            "operate-decision-requirements-8.3.0_",
            "operate-process-8.3.0_",
            "tasklist-form-8.4.0_",
            "camunda-authorization-8.8.0_",
            "camunda-group-8.8.0_",
            "camunda-mapping-rule-8.8.0_",
            "camunda-role-8.8.0_",
            "camunda-tenant-8.8.0_",
            "camunda-user-8.8.0_",
            "camunda-usage-metric-8.8.0_",
            "camunda-usage-metric-tu-8.8.0_",
            "camunda-agent-definition-8.10.0_",
            "camunda-agent-history-8.10.0_",
            "camunda-audit-log-8.9.0_",
            "camunda-audit-log-cleanup-8.9.0_",
            "camunda-cluster-variable-8.9.0_",
            "camunda-job-metrics-batch-8.9.0_",
            "camunda-global-listener-8.9.0_",
            "camunda-deployed-resource-8.10.0_",
            "camunda-variable-history-8.11.0_",
            "camunda-wait-state-8.10.0_");

    // PRIO 4 dated indices
    assertThat(iterator.next().allIndices())
        .containsExactlyInAnyOrder(
            "camunda-usage-metric-8.8.0_*",
            "-camunda-usage-metric-8.8.0_",
            "camunda-usage-metric-tu-8.8.0_*",
            "-camunda-usage-metric-tu-8.8.0_",
            "camunda-agent-history-8.10.0_*",
            "-camunda-agent-history-8.10.0_",
            "camunda-audit-log-8.9.0_*",
            "-camunda-audit-log-8.9.0_",
            "camunda-job-metrics-batch-8.9.0_*",
            "-camunda-job-metrics-batch-8.9.0_",
            "camunda-variable-history-8.11.0_*",
            "-camunda-variable-history-8.11.0_",
            "camunda-wait-state-8.10.0_*",
            "-camunda-wait-state-8.10.0_");

    for (final var indexList : indices) {
      assertThat(indexList.allIndices())
          .allSatisfy(i -> assertThat(i).doesNotStartWith("optimize"));
    }
  }
}
