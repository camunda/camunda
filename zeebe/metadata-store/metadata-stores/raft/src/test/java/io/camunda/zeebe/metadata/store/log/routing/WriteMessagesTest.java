/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Write;
import io.camunda.zeebe.metadata.store.log.routing.WriteMessages.WriteRequest;
import io.camunda.zeebe.metadata.store.log.routing.WriteMessages.WriteResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

final class WriteMessagesTest {

  private static final Namespace CONFIG = Namespace.cluster("config");
  private static final Namespace TENANT = Namespace.tenant("tenant-a");
  private static final StoreValue ONE = StoreValue.of(new byte[] {1});
  private static final StoreValue TWO = StoreValue.of(new byte[] {2});

  @Test
  void shouldRoundTripABatchOfEveryKindOfWrite() {
    // given
    final var batch =
        Batch.of(
            new Write.CreateNamespace(TENANT),
            new Write.Put(StoreKey.of(CONFIG, "a"), ONE),
            new Write.Put(StoreKey.of(CONFIG, "b"), TWO, Condition.absent()),
            new Write.Put(StoreKey.of(CONFIG, "c"), TWO, Condition.valueEquals(ONE)),
            new Write.Delete(StoreKey.of(CONFIG, "d"), Condition.exists()),
            new Write.Delete(StoreKey.of(CONFIG, "e")),
            new Write.DeletePrefix(StoreKey.of(TENANT, "x.y")),
            new Write.Check(
                StoreKey.of(CONFIG, "f"), Condition.valueEquals(StoreValue.of(new byte[0]))));

    // when
    final var decoded =
        WriteMessages.decodeRequest(WriteMessages.encode(new WriteRequest.Batched(batch)));

    // then
    assertThat(decoded).isEqualTo(new WriteRequest.Batched(batch));
  }

  @Test
  void shouldRoundTripTheDeletionOfANamespace() {
    // when
    final var decoded =
        WriteMessages.decodeRequest(WriteMessages.encode(new WriteRequest.DeleteNamespace(TENANT)));

    // then it is a request of its own, not a write of a batch
    assertThat(decoded).isEqualTo(new WriteRequest.DeleteNamespace(TENANT));
  }

  @Test
  void shouldRoundTripAnEmptyBatch() {
    // when
    final var decoded =
        WriteMessages.decodeRequest(WriteMessages.encode(new WriteRequest.Batched(Batch.of())));

    // then
    assertThat(decoded).isEqualTo(new WriteRequest.Batched(Batch.of()));
  }

  @Test
  void shouldRoundTripTheOutcomesWithoutAnError() {
    assertThat(roundTrip(new WriteResponse.Written())).isEqualTo(new WriteResponse.Written());
    assertThat(roundTrip(new WriteResponse.NotLeader())).isEqualTo(new WriteResponse.NotLeader());
  }

  @Test
  void shouldRoundTripTheErrorsWithTheirKind() {
    assertThat(failure(new NamespaceNotFoundException("no namespace")))
        .isInstanceOf(NamespaceNotFoundException.class)
        .hasMessage("no namespace");
    assertThat(failure(new NamespaceAlreadyExistsException("exists")))
        .isInstanceOf(NamespaceAlreadyExistsException.class)
        .hasMessage("exists");
    assertThat(failure(new InvalidArgumentException("invalid")))
        .isInstanceOf(InvalidArgumentException.class)
        .hasMessage("invalid");
    assertThat(failure(new WriteFailedException("failed")))
        .isInstanceOf(WriteFailedException.class)
        .hasMessage("failed");
    // a timeout says that the batch may have been committed, a closed or stalled store says why
    assertThat(failure(new WriteTimeoutException("timeout")))
        .isInstanceOf(WriteTimeoutException.class)
        .hasMessage("timeout");
    assertThat(failure(new StoreClosedException("closed")))
        .isInstanceOf(StoreClosedException.class)
        .hasMessage("closed");
    assertThat(failure(new ViewStalledException("stalled")))
        .isInstanceOf(ViewStalledException.class)
        .hasMessage("stalled");
  }

  @Test
  void shouldRoundTripTheFailedConditionsWithTheKeysThatHeldTheValues() {
    // given a key that held a value that replaced one, a key that held a first value, and a key
    // that does not exist
    final var failed =
        List.of(
            new FailedCondition(
                StoreKey.of(CONFIG, "a"), new KeyValue(StoreKey.of(CONFIG, "a"), TWO, ONE)),
            new FailedCondition(
                StoreKey.of(TENANT, "b"), new KeyValue(StoreKey.of(TENANT, "b"), ONE, null)),
            new FailedCondition(StoreKey.of(CONFIG, "c"), null));

    // when
    final var error = failure(new ConditionFailedException("conditions failed", failed));

    // then
    assertThat(error).isInstanceOf(ConditionFailedException.class).hasMessage("conditions failed");
    assertThat(((ConditionFailedException) error).failed()).isEqualTo(failed);
  }

  @Test
  void shouldRejectAMessageOfAnotherFormatVersion() {
    // given a request of a later version: the same bytes with the version replaced
    final var bytes = WriteMessages.encode(new WriteRequest.Batched(Batch.of()));
    final var later = bytes.clone();
    final int versionAt = indexOfVersion(later);
    later[versionAt] = 2;

    // when - then
    assertThatThrownBy(() -> WriteMessages.decodeRequest(later))
        .isInstanceOf(InvalidArgumentException.class)
        .hasMessageContaining("format version 1")
        .hasMessageContaining("got 2");
  }

  @Test
  void shouldRejectBytesThatAreNotAMessage() {
    assertThatThrownBy(() -> WriteMessages.decodeRequest(new byte[] {(byte) 0xc1}))
        .isInstanceOf(InvalidArgumentException.class)
        .hasMessageContaining("readable message");
    assertThatThrownBy(() -> WriteMessages.decodeResponse(new byte[0]))
        .isInstanceOf(InvalidArgumentException.class);
  }

  @Test
  void shouldRejectARequestWithoutItsKind() {
    // given a request that says nothing about what it asks for
    final var bytes =
        new Msgpack().map(2).str("formatVersion").num(1).str("writes").array(0).bytes();

    // when - then it is not read as an empty batch, which the leader would answer as written
    assertThatThrownBy(() -> WriteMessages.decodeRequest(bytes))
        .isInstanceOf(InvalidArgumentException.class);
  }

  private static WriteResponse roundTrip(final WriteResponse response) {
    return WriteMessages.decodeResponse(WriteMessages.encode(response));
  }

  private static ClusterMetadataStoreException failure(final ClusterMetadataStoreException error) {
    return ((WriteResponse.Failed) roundTrip(new WriteResponse.Failed(error))).error();
  }

  /** The version is the byte after the key "formatVersion" in the msgpack map. */
  private static int indexOfVersion(final byte[] bytes) {
    final var key = "formatVersion".getBytes(StandardCharsets.UTF_8);
    outer:
    for (int i = 0; i < bytes.length - key.length; i++) {
      for (int j = 0; j < key.length; j++) {
        if (bytes[i + j] != key[j]) {
          continue outer;
        }
      }
      return i + key.length;
    }
    throw new IllegalStateException("no version in the message");
  }

  /** The few msgpack types that a hand-written message needs. */
  private static final class Msgpack {
    private final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();

    Msgpack map(final int size) {
      out.write(0x80 | size);
      return this;
    }

    Msgpack array(final int size) {
      out.write(0x90 | size);
      return this;
    }

    Msgpack str(final String value) {
      final var bytes = value.getBytes(StandardCharsets.UTF_8);
      out.write(0xa0 | bytes.length);
      out.writeBytes(bytes);
      return this;
    }

    Msgpack num(final int value) {
      out.write(value);
      return this;
    }

    byte[] bytes() {
      return out.toByteArray();
    }
  }
}
