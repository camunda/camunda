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

  public static final VariableNameLimits DEFAULT =
      ofMaxLength(VariableNameLengthValidator.DEFAULT_MAX_NAME_FIELD_LENGTH);

  /** Limits the number of characters only. */
  public static VariableNameLimits ofMaxLength(final int maxLength) {
    return new VariableNameLimits(maxLength, Integer.MAX_VALUE);
  }
}
