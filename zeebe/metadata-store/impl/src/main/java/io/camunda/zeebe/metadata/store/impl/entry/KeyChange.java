/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import io.camunda.zeebe.msgpack.property.BinaryProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.ObjectValue;

/** One operation on one key of a namespace. */
final class KeyChange extends ObjectValue {

  /** The canonical dotted key, not the internal form that the state keeps. */
  final StringProperty key = new StringProperty("key");

  /** {@link EntryIds#OPERATION_PUT} or {@link EntryIds#OPERATION_DELETE}; 0 is never used. */
  final IntegerProperty operation = new IntegerProperty("operation");

  /** The opaque bytes of a put, empty for a delete. The store never reads them. */
  final BinaryProperty value = new BinaryProperty("value");

  KeyChange() {
    super(3);
    declareProperty(key).declareProperty(operation).declareProperty(value);
  }
}
