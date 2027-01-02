/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.processor;

import static io.camunda.zeebe.msgpack.pojo.processor.Templates.fill;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * @param key the serialized key, before escaping it for Java or JSON
 * @param javaType the type of the field in generated code
 * @param inPlace a {@code final UnsafeBuffer} that is wrapped around the read bytes instead of
 *     being replaced by a new view
 * @param presence whether and how the property can be unset
 * @param sanitized the value must not appear in a string representation
 * @param pojoKind how to copy a generated POJO, or {@code NONE} for other types
 * @param element the element of a {@link Type#LIST}, null for the other types
 */
record Property(
    String key,
    Type type,
    String field,
    String javaType,
    boolean inPlace,
    Presence presence,
    boolean sanitized,
    PojoKind pojoKind,
    @Nullable ListElement element) {

  boolean pojo() {
    return pojoKind != PojoKind.NONE;
  }

  ListElement listElement() {
    return Objects.requireNonNull(element);
  }

  /** Holders and {@code @Nullable} fields can be unset, a property without default. */
  boolean canBeUnset() {
    return presence != Presence.DEFAULT;
  }

  /** A non-nullable enum, String or immutable value that was assigned null cannot be written. */
  boolean checkedOnWrite() {
    return canBeUnset() || type == Type.ENUM || type == Type.JAVA_STRING || type == Type.VALUE;
  }

  /** Java condition that is true if the property is unset in the object {@code v}. */
  String unset(final String v) {
    return fill(
        presence == Presence.HOLDER ? "!$v.$field.isSet()" : "$v.$field == null",
        "$v",
        v,
        "$field",
        field);
  }

  /** Java condition that is true if the property is set in the object {@code v}. */
  String isSet(final String v) {
    return fill(
        presence == Presence.HOLDER ? "$v.$field.isSet()" : "$v.$field != null",
        "$v",
        v,
        "$field",
        field);
  }

  /** Java expression for the value of the property, which must not be unset. */
  String value(final String v) {
    return fill(
        presence == Presence.HOLDER ? "$v.$field.get()" : "$v.$field", "$v", v, "$field", field);
  }
}
