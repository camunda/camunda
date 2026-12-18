/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.writebehind;

import io.camunda.zeebe.db.CopyableDbValue;
import io.camunda.zeebe.db.DbValue;
import org.agrona.concurrent.UnsafeBuffer;

/** A private snapshot shared by readers and the writer. Neither may mutate it. */
sealed interface HeldValue {

  int length();

  byte[] bytes();

  default void copyInto(final DbValue target) {
    final var encoded = bytes();
    target.wrap(new UnsafeBuffer(encoded), 0, encoded.length);
  }

  /** Takes ownership of the exact-size array returned by storage or copied out of scratch. */
  record Encoded(byte[] bytes) implements HeldValue {
    @Override
    public int length() {
      return bytes.length;
    }
  }

  /**
   * Compute the length once, before publication, not under the commit lock or on cache insertion.
   */
  final class Deferred<T extends CopyableDbValue<T>> implements HeldValue {
    private final T snapshot;
    private final int length;

    Deferred(final CopyableDbValue<T> value) {
      length = value.getLength();
      snapshot = value.copy();
    }

    @Override
    public int length() {
      return length;
    }

    @Override
    public byte[] bytes() {
      final var encoded = new byte[length];
      if (snapshot.write(new UnsafeBuffer(encoded), 0) != length) {
        throw new IllegalStateException("Encoded length changed for " + snapshot.getClass());
      }
      return encoded;
    }

    @Override
    public void copyInto(final DbValue target) {
      if (target.getClass() == snapshot.getClass()) {
        @SuppressWarnings("unchecked")
        final T sameType = (T) target;
        sameType.copyFrom(snapshot);
      } else {
        // Migrations can open the same column family with a different value type.
        HeldValue.super.copyInto(target);
      }
    }
  }
}
