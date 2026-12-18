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
import org.agrona.ExpandableArrayBuffer;

/** Takes a private snapshot before the caller can reuse its value or scratch buffer. */
final class Values {

  private Values() {}

  static HeldValue hold(final DbValue value, final ExpandableArrayBuffer scratch) {
    if (value instanceof CopyableDbValue<?> copyable) {
      return new HeldValue.Deferred<>(copyable);
    }
    final int length = value.write(scratch, 0);
    final var bytes = new byte[length];
    scratch.getBytes(0, bytes);
    return new HeldValue.Encoded(bytes);
  }

  static void copyInto(final HeldValue held, final DbValue target) {
    held.copyInto(target);
  }
}
