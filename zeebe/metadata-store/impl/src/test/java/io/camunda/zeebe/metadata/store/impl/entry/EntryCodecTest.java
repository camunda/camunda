/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.NamespaceEntry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.Operation;
import java.util.List;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

/** An entry is written as one document, and read back as the same entry. */
final class EntryCodecTest {

  private static final Namespace CONFIG = Namespace.cluster("config");
  private static final Namespace TENANT_A = Namespace.tenant("tenant-a");
  private static final Namespace TENANT_B = Namespace.tenant("tenant-b");
  private static final StoreValue V1 = StoreValue.of(new byte[] {1, 2, 3});

  @Test
  void shouldReadBackWhatItWrote() {
    // given
    final var entry =
        new Entry(
            "8.11.0",
            1_700_000_000_000L,
            List.of(
                new NamespaceEntry.KeysChanged(
                    CONFIG, List.of(new Operation.Put("a", V1), new Operation.Delete("b.c"))),
                new NamespaceEntry.Created(TENANT_A, List.of(new Operation.Put("x", V1))),
                new NamespaceEntry.Deleted(TENANT_B)));

    // when
    final var decoded = EntryCodec.decode(new UnsafeBuffer(EntryCodec.encode(entry)));

    // then
    assertThat(decoded).isEqualTo(entry);
  }

  @Test
  void shouldReadBackAnEmptyValue() {
    // given
    final var entry =
        new Entry(
            "8.11.0",
            1L,
            List.of(
                new NamespaceEntry.KeysChanged(
                    CONFIG, List.of(new Operation.Put("a", StoreValue.of(new byte[0]))))));

    // when
    final var decoded = EntryCodec.decode(new UnsafeBuffer(EntryCodec.encode(entry)));

    // then
    assertThat(decoded).isEqualTo(entry);
  }

  @Test
  void shouldReadBackANamespaceCreatedWithoutKeys() {
    // given
    final var entry =
        new Entry("8.11.0", 1L, List.of(new NamespaceEntry.Created(CONFIG, List.of())));

    // when
    final var decoded = EntryCodec.decode(new UnsafeBuffer(EntryCodec.encode(entry)));

    // then
    assertThat(decoded).isEqualTo(entry);
  }

  @Test
  void shouldWriteTheSameBytesEveryTime() {
    // given
    final var entry = entry(CONFIG, TENANT_A);

    // when - then
    assertThat(EntryCodec.encode(entry)).isEqualTo(EntryCodec.encode(entry));
  }

  @Test
  void shouldWriteTheSameBytesWhateverTheOrderOfTheOperations() {
    // given the same operations in two orders
    final var sorted = entry(CONFIG, TENANT_A, TENANT_B);
    final var shuffled = entry(TENANT_B, CONFIG, TENANT_A);

    // when - then
    assertThat(EntryCodec.encode(shuffled)).isEqualTo(EntryCodec.encode(sorted));
  }

  @Test
  void shouldReadTheOperationsInTheOrderOfTheFormat() {
    // given
    final var entry =
        new Entry(
            "8.11.0",
            1L,
            List.of(
                new NamespaceEntry.KeysChanged(TENANT_A, List.of(new Operation.Delete("a"))),
                new NamespaceEntry.KeysChanged(
                    CONFIG, List.of(new Operation.Delete("b"), new Operation.Delete("a")))));

    // when
    final var decoded = EntryCodec.decode(new UnsafeBuffer(EntryCodec.encode(entry)));

    // then the cluster scope has the lower id, and the keys are sorted
    assertThat(decoded.namespaces())
        .containsExactly(
            new NamespaceEntry.KeysChanged(
                CONFIG, List.of(new Operation.Delete("a"), new Operation.Delete("b"))),
            new NamespaceEntry.KeysChanged(TENANT_A, List.of(new Operation.Delete("a"))));
  }

  private static Entry entry(final Namespace... namespaces) {
    return new Entry(
        "8.11.0",
        1L,
        java.util.Arrays.stream(namespaces)
            .<NamespaceEntry>map(
                namespace ->
                    new NamespaceEntry.KeysChanged(namespace, List.of(new Operation.Put("a", V1))))
            .toList());
  }

  @Test
  void shouldWriteTheSameBytesIntoABufferAtAnOffset() {
    // given
    final var entry =
        new Entry(
            "8.11.0",
            1L,
            List.of(new NamespaceEntry.KeysChanged(CONFIG, List.of(new Operation.Put("a", V1)))));
    final var buffer = new ExpandableArrayBuffer(1);

    // when
    final var length = EntryCodec.encode(entry, buffer, 7);

    // then
    final var bytes = new byte[length];
    buffer.getBytes(7, bytes);
    assertThat(bytes).isEqualTo(EntryCodec.encode(entry));
    assertThat(EntryCodec.decode(new UnsafeBuffer(buffer, 7, length))).isEqualTo(entry);
  }

  @Test
  void shouldNotWriteIntoABufferThatIsTooSmall() {
    // given
    final var entry =
        new Entry(
            "8.11.0",
            1L,
            List.of(new NamespaceEntry.KeysChanged(CONFIG, List.of(new Operation.Put("a", V1)))));
    final var buffer = new UnsafeBuffer(new byte[4]);

    // when / then
    assertThatThrownBy(() -> EntryCodec.encode(entry, buffer, 0))
        .isInstanceOf(IndexOutOfBoundsException.class);
    assertThat(buffer.byteArray()).containsOnly(0);
  }
}
