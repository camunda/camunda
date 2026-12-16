/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.value;

/**
 * Thrown by {@link EnumValue#read} when the decoded MsgPack string does not match any constant of
 * the target enum (for example, an enum constant introduced by a newer broker version).
 */
public final class UnknownEnumValueException extends IllegalArgumentException {

  private final Class<? extends Enum<?>> enumType;
  private final String rawValue;

  public UnknownEnumValueException(
      final Class<? extends Enum<?>> enumType, final String rawValue, final Throwable cause) {
    super("No enum constant " + enumType.getCanonicalName() + "." + rawValue, cause);
    this.enumType = enumType;
    this.rawValue = rawValue;
  }

  public Class<? extends Enum<?>> enumType() {
    return enumType;
  }

  public String rawValue() {
    return rawValue;
  }
}
