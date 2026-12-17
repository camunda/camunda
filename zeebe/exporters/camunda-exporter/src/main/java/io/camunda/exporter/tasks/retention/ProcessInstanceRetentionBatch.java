/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.retention;

import io.camunda.exporter.tasks.util.FilterByKeysQuery;
import io.camunda.webapps.schema.descriptors.IndexTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.ProcessInstanceDependant;
import io.camunda.webapps.schema.descriptors.template.ListViewTemplate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface ProcessInstanceRetentionBatch {
  List<Long> processInstanceKeys();

  List<Long> rootProcessInstanceKeys();

  /**
   * Creates a filter of field names to lists of document IDs for the process instances and root
   * process instances in this batch. The field names are determined based on the provided template
   * descriptor.
   *
   * @param templateDescriptor the template descriptor used to determine the field names
   * @return a FilterByKeysQuery filter where the keysByField has keys that are the field name (e.g.
   *     "processInstanceKey" or "rootProcessInstanceKey") and the values are the list of IDs
   */
  default FilterByKeysQuery<String> createFilterForBatch(
      final IndexTemplateDescriptor templateDescriptor) {
    final Map<String, List<String>> idsMap = new HashMap<>();
    final String processInstanceKeyField;
    final String rootProcessInstanceKeyField;
    switch (templateDescriptor) {
      case final ListViewTemplate ignored -> {
        processInstanceKeyField = ListViewTemplate.PROCESS_INSTANCE_KEY;
        rootProcessInstanceKeyField = ListViewTemplate.ROOT_PROCESS_INSTANCE_KEY;
      }
      case final ProcessInstanceDependant pid -> {
        processInstanceKeyField = pid.getProcessInstanceDependantField();
        rootProcessInstanceKeyField = pid.getRootProcessInstanceKeyField();
      }
      default ->
          throw new IllegalArgumentException(
              "Unsupported template descriptor: " + templateDescriptor.getClass().getName());
    }
    if (!processInstanceKeys().isEmpty()) {
      idsMap.put(
          processInstanceKeyField, processInstanceKeys().stream().map(String::valueOf).toList());
    }
    if (!rootProcessInstanceKeys().isEmpty()) {
      idsMap.put(
          rootProcessInstanceKeyField,
          rootProcessInstanceKeys().stream().map(String::valueOf).toList());
    }
    return FilterByKeysQuery.of(idsMap);
  }

  /**
   * Creates a filter that target the descendant process/sub-process instances of the batch's root
   * process instances, but not the root process instances themselves.
   *
   * <p>This is useful for deleting or archiving the descendant process/sub-process instances before
   * the root process instances to help avoid orphaned descendant process/sub-process instances.
   */
  default Optional<FilterByKeysQuery<String>> createListViewSubProcessInstanceFilterForBatch() {
    // no actually root process instances in this batch, so no filter to create
    if (rootProcessInstanceKeys().isEmpty()) {
      return Optional.empty();
    }

    final var rootKeys = rootProcessInstanceKeys().stream().map(String::valueOf).toList();
    final var filter =
        FilterByKeysQuery.of(ListViewTemplate.ROOT_PROCESS_INSTANCE_KEY, rootKeys)
            .inclusion(
                ListViewTemplate.JOIN_RELATION, ListViewTemplate.PROCESS_INSTANCE_JOIN_RELATION)
            .excludingKeys(ListViewTemplate.PROCESS_INSTANCE_KEY, rootKeys);
    return Optional.of(filter);
  }
}
