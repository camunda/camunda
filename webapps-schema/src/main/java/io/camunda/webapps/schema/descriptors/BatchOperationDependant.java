/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.descriptors;

import java.util.List;
import java.util.Map;

/**
 * Marker interface for descriptors that are dependent on batch operations. Used to identify related
 * documents that need to be archived together with batch operations.
 *
 * <p>When implementing this interface, the {@code getBatchOperationDependantField} method must
 * return the field name that refers to the batch operation key.
 */
public interface BatchOperationDependant extends IndexTemplateDescriptor {

  /**
   * @return the field name that refers to the batch operation key
   */
  String getBatchOperationDependantField();

  /**
   * Returns additional filter criteria when archiving dependant documents. This is useful when only
   * a subset of documents for a given batch operation key should be archived.
   *
   * @return a map of field names to accepted values; a document is archived only if, for every
   *     field in the map, its value is one of the listed values
   */
  default Map<String, List<String>> getBatchOperationDependantFilters() {
    return Map.of();
  }
}
