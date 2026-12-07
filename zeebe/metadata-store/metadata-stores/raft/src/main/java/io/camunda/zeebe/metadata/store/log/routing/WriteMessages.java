/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log.routing;

import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ConditionFailedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ConditionFailedException.FailedCondition;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.InvalidArgumentException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.NamespaceAlreadyExistsException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.NamespaceNotFoundException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ViewStalledException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.WriteFailedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.WriteTimeoutException;
import io.camunda.zeebe.metadata.store.api.Condition;
import io.camunda.zeebe.metadata.store.api.KeyValue;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.NamespaceScope;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Write;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.BinaryProperty;
import io.camunda.zeebe.msgpack.property.BooleanProperty;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.ObjectValue;
import java.util.ArrayList;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * The messages of a write that a broker sends to the leader of the system partition: the request
 * carries the batch, the response the outcome. Both are one msgpack document with a format version;
 * the operations, statuses and scopes are written by name, so that a message can be read without a
 * table of ids.
 */
public final class WriteMessages {

  /** The subject of the write requests, in the cluster communication of the system partition. */
  static final String SUBJECT = "meta-store-write";

  static final int FORMAT_VERSION = 1;

  private static final DirectBuffer NO_BYTES = new UnsafeBuffer(new byte[0]);

  private WriteMessages() {}

  public static byte[] encode(final WriteRequest request) {
    final var document = new RequestDocument();
    document.formatVersion.setValue(FORMAT_VERSION);
    switch (request) {
      case final WriteRequest.Batched batched -> {
        document.kind.setValue(RequestKind.BATCH);
        batched.batch().writes().forEach(write -> write(document.writes.add(), write));
      }
      case final WriteRequest.DeleteNamespace delete -> {
        document.kind.setValue(RequestKind.DELETE_NAMESPACE);
        document.scope.setValue(delete.namespace().scope().name());
        document.namespace.setValue(delete.namespace().name());
      }
    }
    return bytes(document);
  }

  /**
   * @throws InvalidArgumentException if the bytes are not a request of a format version that this
   *     broker reads, or the batch breaks a rule of a batch
   */
  public static WriteRequest decodeRequest(final byte[] bytes) {
    final var document = new RequestDocument();
    read(document, bytes);
    requireVersion(document.formatVersion.getValue());
    return switch (document.kind.getValue()) {
      case BATCH -> {
        final var writes = new ArrayList<Write>();
        document.writes.forEach(write -> writes.add(read(write)));
        yield new WriteRequest.Batched(new Batch(writes));
      }
      case DELETE_NAMESPACE ->
          new WriteRequest.DeleteNamespace(
              readNamespace(document.scope.getValue(), document.namespace.getValue()));
    };
  }

  public static byte[] encode(final WriteResponse response) {
    final var document = new ResponseDocument();
    document.formatVersion.setValue(FORMAT_VERSION);
    switch (response) {
      case final WriteResponse.Written ignored -> document.status.setValue(Status.WRITTEN);
      case final WriteResponse.NotLeader ignored -> document.status.setValue(Status.NOT_LEADER);
      case final WriteResponse.Failed failed -> {
        document.status.setValue(Status.FAILED);
        write(document, failed.error());
      }
    }
    return bytes(document);
  }

  public static WriteResponse decodeResponse(final byte[] bytes) {
    final var document = new ResponseDocument();
    read(document, bytes);
    requireVersion(document.formatVersion.getValue());
    return switch (document.status.getValue()) {
      case WRITTEN -> new WriteResponse.Written();
      case NOT_LEADER -> new WriteResponse.NotLeader();
      case FAILED -> new WriteResponse.Failed(readError(document));
    };
  }

  private static void write(final WriteDocument target, final Write source) {
    target.scope.setValue("");
    target.namespace.setValue("");
    target.key.setValue("");
    target.value.setValue(NO_BYTES);
    target.condition.setValue(ConditionKind.NONE);
    target.expected.setValue(NO_BYTES);
    switch (source) {
      case final Write.Put put -> {
        target.kind.setValue(WriteKind.PUT);
        writeKey(target, put.key());
        target.value.setValue(new UnsafeBuffer(put.value().toByteArray()));
        writeCondition(target, put.condition());
      }
      case final Write.Delete delete -> {
        target.kind.setValue(WriteKind.DELETE);
        writeKey(target, delete.key());
        writeCondition(target, delete.condition());
      }
      case final Write.DeletePrefix deletePrefix -> {
        target.kind.setValue(WriteKind.DELETE_PREFIX);
        writeKey(target, deletePrefix.prefix());
      }
      case final Write.Check check -> {
        target.kind.setValue(WriteKind.CHECK);
        writeKey(target, check.key());
        writeCondition(target, check.condition());
      }
      case final Write.CreateNamespace create -> {
        target.kind.setValue(WriteKind.CREATE_NAMESPACE);
        target.scope.setValue(create.namespace().scope().name());
        target.namespace.setValue(create.namespace().name());
      }
    }
  }

  private static void writeKey(final WriteDocument target, final StoreKey key) {
    target.scope.setValue(key.namespace().scope().name());
    target.namespace.setValue(key.namespace().name());
    target.key.setValue(key.key());
  }

  private static void writeCondition(final WriteDocument target, final Condition condition) {
    switch (condition) {
      case final Condition.None ignored -> target.condition.setValue(ConditionKind.NONE);
      case final Condition.Absent ignored -> target.condition.setValue(ConditionKind.ABSENT);
      case final Condition.Exists ignored -> target.condition.setValue(ConditionKind.EXISTS);
      case final Condition.ValueEquals equals -> {
        target.condition.setValue(ConditionKind.VALUE_EQUALS);
        target.expected.setValue(new UnsafeBuffer(equals.expected().toByteArray()));
      }
    }
  }

  private static Write read(final WriteDocument source) {
    return switch (source.kind.getValue()) {
      case PUT ->
          new Write.Put(readKey(source), value(source.value.getValue()), readCondition(source));
      case DELETE -> new Write.Delete(readKey(source), readCondition(source));
      case DELETE_PREFIX -> new Write.DeletePrefix(readKey(source));
      case CHECK -> new Write.Check(readKey(source), readCondition(source));
      case CREATE_NAMESPACE -> new Write.CreateNamespace(readNamespace(source));
    };
  }

  private static Namespace readNamespace(final WriteDocument source) {
    return readNamespace(source.scope.getValue(), source.namespace.getValue());
  }

  private static Namespace readNamespace(final DirectBuffer scope, final DirectBuffer name) {
    return new Namespace(scope(scope), string(name));
  }

  private static StoreKey readKey(final WriteDocument source) {
    return StoreKey.of(readNamespace(source), string(source.key.getValue()));
  }

  private static Condition readCondition(final WriteDocument source) {
    return switch (source.condition.getValue()) {
      case NONE -> Condition.none();
      case ABSENT -> Condition.absent();
      case EXISTS -> Condition.exists();
      case VALUE_EQUALS -> Condition.valueEquals(value(source.expected.getValue()));
    };
  }

  private static void write(final ResponseDocument target, final ClusterMetadataStoreException e) {
    target.message.setValue(String.valueOf(e.getMessage()));
    switch (e) {
      case final NamespaceNotFoundException ignored ->
          target.errorKind.setValue(ErrorKind.NOT_FOUND);
      case final NamespaceAlreadyExistsException ignored ->
          target.errorKind.setValue(ErrorKind.ALREADY_EXISTS);
      case final InvalidArgumentException ignored -> target.errorKind.setValue(ErrorKind.INVALID);
      case final ConditionFailedException failed -> {
        target.errorKind.setValue(ErrorKind.CONDITION_FAILED);
        failed.failed().forEach(condition -> write(target.failed.add(), condition));
      }
      case final WriteTimeoutException ignored ->
          target.errorKind.setValue(ErrorKind.WRITE_TIMEOUT);
      case final StoreClosedException ignored -> target.errorKind.setValue(ErrorKind.STORE_CLOSED);
      case final ViewStalledException ignored -> target.errorKind.setValue(ErrorKind.VIEW_STALLED);
      default -> target.errorKind.setValue(ErrorKind.WRITE_FAILED);
    }
  }

  private static void write(final FailedDocument target, final FailedCondition source) {
    final var key = source.key();
    target.scope.setValue(key.namespace().scope().name());
    target.namespace.setValue(key.namespace().name());
    target.key.setValue(key.key());
    final var current = source.current();
    target.hasCurrent.setValue(current != null);
    target.current.setValue(
        current != null ? new UnsafeBuffer(current.current().toByteArray()) : NO_BYTES);
    final var previous = current != null ? current.previous() : null;
    target.hasPrevious.setValue(previous != null);
    target.previous.setValue(
        previous != null ? new UnsafeBuffer(previous.toByteArray()) : NO_BYTES);
  }

  private static ClusterMetadataStoreException readError(final ResponseDocument source) {
    final var message = string(source.message.getValue());
    return switch (source.errorKind.getValue()) {
      case NOT_FOUND -> new NamespaceNotFoundException(message);
      case ALREADY_EXISTS -> new NamespaceAlreadyExistsException(message);
      case INVALID -> new InvalidArgumentException(message);
      case CONDITION_FAILED -> {
        final var failed = new ArrayList<FailedCondition>();
        source.failed.forEach(condition -> failed.add(read(condition)));
        yield new ConditionFailedException(message, failed);
      }
      case WRITE_TIMEOUT -> new WriteTimeoutException(message);
      case STORE_CLOSED -> new StoreClosedException(message);
      case VIEW_STALLED -> new ViewStalledException(message);
      case WRITE_FAILED -> new WriteFailedException(message);
    };
  }

  private static FailedCondition read(final FailedDocument source) {
    final var key =
        StoreKey.of(
            readNamespace(source.scope.getValue(), source.namespace.getValue()),
            string(source.key.getValue()));
    @Nullable KeyValue current = null;
    if (source.hasCurrent.getValue()) {
      current =
          new KeyValue(
              key,
              value(source.current.getValue()),
              source.hasPrevious.getValue() ? value(source.previous.getValue()) : null);
    }
    return new FailedCondition(key, current);
  }

  private static void requireVersion(final int version) {
    if (version != FORMAT_VERSION) {
      throw new InvalidArgumentException(
          "Expected a message of format version %d, but got %d".formatted(FORMAT_VERSION, version));
    }
  }

  private static void read(final UnpackedObject document, final byte[] bytes) {
    try {
      document.wrap(new UnsafeBuffer(bytes), 0, bytes.length);
    } catch (final RuntimeException e) {
      throw new InvalidArgumentException(
          "Expected a readable message, but it could not be read: " + e.getMessage());
    }
  }

  private static byte[] bytes(final UnpackedObject document) {
    final var bytes = new byte[document.getLength()];
    document.write(new UnsafeBuffer(bytes), 0);
    return bytes;
  }

  private static NamespaceScope scope(final DirectBuffer buffer) {
    final var name = string(buffer);
    try {
      return NamespaceScope.valueOf(name);
    } catch (final IllegalArgumentException e) {
      throw new InvalidArgumentException(
          "Expected a known namespace scope, but got '%s'".formatted(name));
    }
  }

  private static StoreValue value(final DirectBuffer buffer) {
    final var bytes = new byte[buffer.capacity()];
    buffer.getBytes(0, bytes);
    return StoreValue.of(bytes);
  }

  private static String string(final DirectBuffer buffer) {
    return buffer.getStringWithoutLengthUtf8(0, buffer.capacity());
  }

  private static final class RequestDocument extends UnpackedObject {
    final IntegerProperty formatVersion = new IntegerProperty("formatVersion");
    final EnumProperty<RequestKind> kind = new EnumProperty<>("kind", RequestKind.class);
    final StringProperty scope = new StringProperty("scope", "");
    final StringProperty namespace = new StringProperty("namespace", "");
    final ArrayProperty<WriteDocument> writes = new ArrayProperty<>("writes", WriteDocument::new);

    RequestDocument() {
      super(5);
      declareProperty(formatVersion)
          .declareProperty(kind)
          .declareProperty(scope)
          .declareProperty(namespace)
          .declareProperty(writes);
    }
  }

  private static final class WriteDocument extends ObjectValue {
    final EnumProperty<WriteKind> kind = new EnumProperty<>("kind", WriteKind.class);
    final StringProperty scope = new StringProperty("scope");
    final StringProperty namespace = new StringProperty("namespace");
    final StringProperty key = new StringProperty("key");
    final BinaryProperty value = new BinaryProperty("value");
    final EnumProperty<ConditionKind> condition =
        new EnumProperty<>("condition", ConditionKind.class, ConditionKind.NONE);
    final BinaryProperty expected = new BinaryProperty("expected");

    WriteDocument() {
      super(7);
      declareProperty(kind)
          .declareProperty(scope)
          .declareProperty(namespace)
          .declareProperty(key)
          .declareProperty(value)
          .declareProperty(condition)
          .declareProperty(expected);
    }
  }

  private static final class ResponseDocument extends UnpackedObject {
    final IntegerProperty formatVersion = new IntegerProperty("formatVersion");
    final EnumProperty<Status> status = new EnumProperty<>("status", Status.class);
    final EnumProperty<ErrorKind> errorKind =
        new EnumProperty<>("errorKind", ErrorKind.class, ErrorKind.WRITE_FAILED);
    final StringProperty message = new StringProperty("message", "");
    final ArrayProperty<FailedDocument> failed = new ArrayProperty<>("failed", FailedDocument::new);

    ResponseDocument() {
      super(5);
      declareProperty(formatVersion)
          .declareProperty(status)
          .declareProperty(errorKind)
          .declareProperty(message)
          .declareProperty(failed);
    }
  }

  private static final class FailedDocument extends ObjectValue {
    final StringProperty scope = new StringProperty("scope");
    final StringProperty namespace = new StringProperty("namespace");
    final StringProperty key = new StringProperty("key");
    final BooleanProperty hasCurrent = new BooleanProperty("hasCurrent");
    final BinaryProperty current = new BinaryProperty("current");
    final BooleanProperty hasPrevious = new BooleanProperty("hasPrevious");
    final BinaryProperty previous = new BinaryProperty("previous");

    FailedDocument() {
      super(7);
      declareProperty(scope)
          .declareProperty(namespace)
          .declareProperty(key)
          .declareProperty(hasCurrent)
          .declareProperty(current)
          .declareProperty(hasPrevious)
          .declareProperty(previous);
    }
  }

  /** The operation of a request, written by name. */
  enum RequestKind {
    BATCH,
    DELETE_NAMESPACE
  }

  /** The operation of one write of a batch, written by name. */
  enum WriteKind {
    PUT,
    DELETE,
    DELETE_PREFIX,
    CHECK,
    CREATE_NAMESPACE
  }

  /** The condition of a write, written by name. */
  enum ConditionKind {
    NONE,
    ABSENT,
    EXISTS,
    VALUE_EQUALS
  }

  /** The status of a response, written by name. */
  enum Status {
    WRITTEN,
    NOT_LEADER,
    FAILED
  }

  /** The kind of error of a failed response, written by name. */
  enum ErrorKind {
    NOT_FOUND,
    ALREADY_EXISTS,
    INVALID,
    CONDITION_FAILED,
    WRITE_TIMEOUT,
    STORE_CLOSED,
    VIEW_STALLED,
    WRITE_FAILED
  }

  /**
   * What a broker asks the leader to write. A namespace is deleted by a request of its own, as it
   * is not a write of a batch: the leader evaluates it apart from the batches.
   */
  public sealed interface WriteRequest {

    /** The write of a batch. */
    record Batched(Batch batch) implements WriteRequest {}

    /** The deletion of a namespace, with all its keys. */
    record DeleteNamespace(Namespace namespace) implements WriteRequest {}
  }

  /** What the leader, or the broker that got the request instead of it, answers. */
  public sealed interface WriteResponse {

    /** The batch was committed. */
    record Written() implements WriteResponse {}

    /** The broker that got the request is not the leader of the system partition. */
    record NotLeader() implements WriteResponse {}

    /** The batch was not written, for the reason of the error. */
    record Failed(ClusterMetadataStoreException error) implements WriteResponse {}
  }
}
