/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo;

import io.camunda.zeebe.msgpack.Recyclable;
import io.camunda.zeebe.msgpack.pojo.annotation.Ignore;
import io.camunda.zeebe.msgpack.pojo.annotation.MsgpackObject;
import io.camunda.zeebe.msgpack.pojo.annotation.Sanitized;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The operations on a {@code T} besides reading and writing it, such as restoring the field
 * initializers of its {@link MsgpackObject} class. Generated as {@code <Name>Ops}, like the {@link
 * MsgpackCodec}, and stateless.
 */
public interface MsgpackOps<T extends Recyclable> {

  /** A default with mutable elements would share them across every reset. */
  static void requireEmpty(final List<?> value, final String field, final String pojo) {
    if (!value.isEmpty()) {
      throw new IllegalStateException(
          "List %s of %s must start empty: its elements are created while reading"
              .formatted(field, pojo));
    }
  }

  static <V> V requireDefault(final @Nullable V value, final String field, final String pojo) {
    if (value == null) {
      throw new IllegalStateException(
          "Field %s of %s has no default: give it an initializer".formatted(field, pojo));
    }
    return value;
  }

  static void requireUnset(final @Nullable Object value, final String field, final String pojo) {
    if (value != null) {
      throw new IllegalStateException(
          "Nullable field %s of %s has no default: leave it uninitialized".formatted(field, pojo));
    }
  }

  /** Restores the field initializers. */
  void reset(T target);

  /**
   * Copies the stored properties of {@code source} into {@code target}, which loses its previous
   * ones. The copy is deep: it shares no mutable state with the source, and it does not look at the
   * buffer the source was read from. Generated properties may be unset, but legacy {@code
   * BaseValue} children and list items must be writable because they are copied by serialization.
   * Fields that are not stored ({@link Ignore}) are left alone.
   */
  void copy(T source, T target);

  /**
   * Whether both have the same stored properties, compared by content: buffers by their bytes,
   * lists and nested values by their elements. {@link Ignore}d fields are not compared.
   */
  boolean equals(T a, T b);

  /**
   * A hash code of the stored properties, consistent with {@link #equals(Recyclable, Recyclable)}.
   */
  int hashCode(T value);

  /**
   * The stored properties as JSON, like {@code ObjectValue#toString}: {@code {"key":value,...}}
   * with strings and enums quoted, binaries and documents as quoted base64, raw values as quoted
   * {@code "[packed value (length=n)]"}, and the entries of unknown properties in the same form
   * after the declared ones. Properties marked {@link Sanitized} print {@code "***"}, and a
   * property without a value is omitted.
   */
  String toString(T value);
}
