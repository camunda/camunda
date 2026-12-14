/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.InvalidArgumentException;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.impl.entry.EntryIds.LifecycleId;
import io.camunda.zeebe.metadata.store.impl.entry.EntryIds.OperationId;
import io.camunda.zeebe.metadata.store.impl.entry.EntryIds.ScopeId;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.NamespaceEntry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.Operation;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Writes an {@link Entry} as the msgpack document of a log entry and reads it back. The same
 * operations always give the same bytes: the namespaces and the keys are written in the order of
 * the format, whatever the order they were given in.
 */
public final class EntryCodec {

  private static final DirectBuffer NO_BYTES = new UnsafeBuffer(new byte[0]);
  private static final Comparator<Namespace> NAMESPACE_ORDER =
      Comparator.comparingInt((Namespace namespace) -> ScopeId.of(namespace.scope()).id)
          .thenComparing(Namespace::name);

  private EntryCodec() {}

  /** Writes the entry into new bytes of its length. */
  public static byte[] encode(final Entry entry) {
    final var document = document(entry);
    final var bytes = new byte[document.getLength()];
    document.write(new UnsafeBuffer(bytes), 0);
    return bytes;
  }

  /**
   * Writes the entry into the buffer at the offset, and grows the buffer first if it can expand.
   *
   * @return the length of the entry
   * @throws IndexOutOfBoundsException if the entry does not fit and the buffer cannot expand
   */
  public static int encode(final Entry entry, final MutableDirectBuffer buffer, final int offset) {
    final var document = document(entry);
    final var length = document.getLength();
    buffer.checkLimit(offset + length);
    document.write(buffer, offset);
    return length;
  }

  private static MetaStoreEntry document(final Entry entry) {
    final var document = new MetaStoreEntry();
    document.formatVersion.setValue(MetaStoreEntry.FORMAT_VERSION);
    document.producerVersion.setValue(entry.producerVersion());
    document.timestamp.setValue(entry.timestamp());
    entry.namespaces().stream()
        .sorted(Comparator.comparing(NamespaceEntry::namespace, NAMESPACE_ORDER))
        .forEach(namespace -> write(document.namespaces.add(), namespace));
    return document;
  }

  /**
   * Reads an entry that is the whole buffer and checks it: the format version, the properties, the
   * ids, the order of the namespaces and keys, and the rules of their names. A replica that cannot
   * read an entry never skips it.
   *
   * @throws InvalidEntryException if the bytes are not an entry this version can apply, with the
   *     cause in the message
   */
  public static Entry decode(final DirectBuffer buffer) {
    final var length = buffer.capacity();
    final var document = new MetaStoreEntry();
    final var reader = new MsgPackReader().wrap(buffer, 0, length);
    try {
      document.read(reader);
    } catch (final RuntimeException e) {
      throw unreadable(e);
    }
    // an entry is exactly one document: another one appended, or any other bytes, would be applied
    // by the leader's reader and silently ignored by this one
    if (reader.hasNext()) {
      throw new InvalidEntryException(
          "Expected the entry to be one document, but %d bytes follow it"
              .formatted(length - reader.getOffset()));
    }

    final var namespaces = new ArrayList<NamespaceEntry>();
    Namespace previous = null;
    for (final var changes : document.namespaces) {
      final var namespace = read(changes);
      requireAfter(previous, namespace.namespace());
      previous = namespace.namespace();
      namespaces.add(namespace);
    }
    return new Entry(
        asString(document.producerVersion.getValue()), document.timestamp.getValue(), namespaces);
  }

  /** The cause that a read reports, which the object values wrap once for every level. */
  private static InvalidEntryException unreadable(final RuntimeException error) {
    Throwable root = error;
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof final InvalidEntryException invalid) {
        return invalid;
      }
      root = cause;
    }
    return new InvalidEntryException(
        "Expected a readable entry, but it could not be read: " + root.getMessage(), error);
  }

  private static void requireAfter(final @Nullable Namespace previous, final Namespace namespace) {
    if (previous == null) {
      return;
    }
    final int order = NAMESPACE_ORDER.compare(previous, namespace);
    if (order == 0) {
      throw new InvalidEntryException(
          "Expected each namespace once in an entry, but '%s' appears again".formatted(namespace));
    }
    if (order > 0) {
      throw new InvalidEntryException(
          "Expected the namespaces of an entry sorted by scope id and name, but '%s' follows '%s'"
              .formatted(namespace, previous));
    }
  }

  private static void write(final NamespaceChanges target, final NamespaceEntry source) {
    final var namespace = source.namespace();
    target.scope.setValue(ScopeId.of(namespace.scope()).id);
    target.name.setValue(namespace.name());
    switch (source) {
      case final NamespaceEntry.Created created -> {
        target.lifecycle.setValue(LifecycleId.CREATED.id);
        writeOperations(target, created.operations());
      }
      case final NamespaceEntry.Deleted ignored -> {
        target.lifecycle.setValue(LifecycleId.DELETED.id);
        writeOperations(target, List.of());
      }
      case final NamespaceEntry.KeysChanged keysChanged -> {
        target.lifecycle.setValue(LifecycleId.NONE.id);
        writeOperations(target, keysChanged.operations());
      }
    }
  }

  private static void writeOperations(
      final NamespaceChanges target, final List<Operation> operations) {
    operations.stream()
        .sorted(Comparator.comparing(Operation::key))
        .forEach(operation -> write(target.changes.add(), operation));
  }

  private static void write(final KeyChange target, final Operation source) {
    target.key.setValue(source.key());
    switch (source) {
      case final Operation.Put put -> {
        target.operation.setValue(OperationId.PUT.id);
        target.value.setValue(new UnsafeBuffer(put.value().toByteArray()));
      }
      case final Operation.Delete ignored -> {
        target.operation.setValue(OperationId.DELETE.id);
        target.value.setValue(NO_BYTES);
      }
    }
  }

  private static NamespaceEntry read(final NamespaceChanges source) {
    final var namespace = namespace(source);
    final var operations = new ArrayList<Operation>();
    String previousKey = null;
    for (final var change : source.changes) {
      final var operation = read(namespace, change);
      requireAfter(namespace, previousKey, operation.key());
      previousKey = operation.key();
      operations.add(operation);
    }
    return switch (LifecycleId.fromId(source.lifecycle.getValue())) {
      case NONE -> new NamespaceEntry.KeysChanged(namespace, operations);
      case CREATED -> new NamespaceEntry.Created(namespace, operations);
      case DELETED -> {
        if (!operations.isEmpty()) {
          throw new InvalidEntryException(
              "Expected a deleted namespace '%s' to have no changes, but it has %d"
                  .formatted(namespace, operations.size()));
        }
        yield new NamespaceEntry.Deleted(namespace);
      }
    };
  }

  private static Namespace namespace(final NamespaceChanges source) {
    final var scope = ScopeId.fromId(source.scope.getValue()).scope;
    try {
      return new Namespace(scope, asString(source.name.getValue()));
    } catch (final InvalidArgumentException e) {
      throw new InvalidEntryException(String.valueOf(e.getMessage()), e);
    }
  }

  private static Operation read(final Namespace namespace, final KeyChange source) {
    final var key = asString(source.key.getValue());
    try {
      if (StoreKey.of(namespace, key).isEmpty()) {
        throw new InvalidEntryException(
            "Expected a non-empty key in namespace '%s', but got an empty one"
                .formatted(namespace));
      }
    } catch (final InvalidArgumentException e) {
      throw new InvalidEntryException(String.valueOf(e.getMessage()), e);
    }
    final var value = source.value.getValue();
    return switch (OperationId.fromId(source.operation.getValue())) {
      case PUT -> new Operation.Put(key, asValue(value));
      case DELETE -> {
        if (value.capacity() > 0) {
          throw new InvalidEntryException(
              "Expected the delete of key '%s' to have an empty value, but it has %d bytes"
                  .formatted(key, value.capacity()));
        }
        yield new Operation.Delete(key);
      }
    };
  }

  private static void requireAfter(
      final Namespace namespace, final @Nullable String previous, final String key) {
    if (previous == null) {
      return;
    }
    final int order = previous.compareTo(key);
    if (order == 0) {
      throw new InvalidEntryException(
          "Expected each key once in namespace '%s', but '%s' appears again"
              .formatted(namespace, key));
    }
    if (order > 0) {
      throw new InvalidEntryException(
          "Expected the keys of namespace '%s' sorted by key, but '%s' follows '%s'"
              .formatted(namespace, key, previous));
    }
  }

  private static String asString(final DirectBuffer buffer) {
    return buffer.getStringWithoutLengthUtf8(0, buffer.capacity());
  }

  private static StoreValue asValue(final DirectBuffer buffer) {
    final var bytes = new byte[buffer.capacity()];
    buffer.getBytes(0, bytes);
    return StoreValue.of(bytes);
  }
}
