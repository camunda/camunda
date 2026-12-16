/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.validation;

/**
 * Limits for the names of variables sent with a request.
 *
 * @param maxLength the maximum number of characters in a variable name
 * @param maxBytes the maximum number of bytes in a variable name when encoded as UTF-8
 */
public record VariableNameLimits(int maxLength, int maxBytes) {

  // ES/OS reject document ids over 512 bytes. The exporter builds variable ids as
  // "<key>-<name>-local", so 19 digits, a dash and the suffix leave 486 bytes for the name.
  public static final int SEARCH_ENGINE_MAX_BYTES = 486;

  public static final VariableNameLimits DEFAULT =
      ofMaxLength(VariableNameLengthValidator.DEFAULT_MAX_NAME_FIELD_LENGTH);

  /** Limits the number of characters only. */
  public static VariableNameLimits ofMaxLength(final int maxLength) {
    return new VariableNameLimits(maxLength, Integer.MAX_VALUE);
  }

  /** Also limits the bytes when the secondary storage is Elasticsearch or OpenSearch. */
  public static VariableNameLimits of(final int maxLength, final boolean searchEngineStorage) {
    return searchEngineStorage
        ? new VariableNameLimits(maxLength, SEARCH_ENGINE_MAX_BYTES)
        : ofMaxLength(maxLength);
  }
}
