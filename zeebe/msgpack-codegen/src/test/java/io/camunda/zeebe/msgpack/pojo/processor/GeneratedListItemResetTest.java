/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * under this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.processor;

import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.compile;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.encoded;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.get;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.pojo;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.Result;
import java.util.List;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A list item is read like the same class read at the top level: it is reset first, so a
 * non-default initializer has no effect on what the message says, and an invalid default of a list
 * item is rejected like the default of the class itself.
 */
final class GeneratedListItemResetTest {

  // {"held": {}}
  private static final byte[] TOP_LEVEL =
      encoded(
          writer -> {
            writer.writeMapHeader(1);
            writer.writeString(utf8("held"));
            writer.writeMapHeader(0);
          });

  // {"entries": [{"held": {}}]}
  private static final byte[] AS_ITEM =
      encoded(
          writer -> {
            writer.writeMapHeader(1);
            writer.writeString(utf8("entries"));
            writer.writeArrayHeader(1);
            writer.writeMapHeader(1);
            writer.writeString(utf8("held"));
            writer.writeMapHeader(0);
          });

  // {"bads": [{}]}
  private static final byte[] AS_BAD_ITEM =
      encoded(
          writer -> {
            writer.writeMapHeader(1);
            writer.writeString(utf8("bads"));
            writer.writeArrayHeader(1);
            writer.writeMapHeader(0);
          });

  private static Result compiled;

  @BeforeAll
  static void compileSample() {
    compiled =
        compile(
            pojo("Held", "int value = 3;"),
            // the initializer of held is mutated after construction, which the reset must undo
            pojo(
                "Entry",
                """
                final Held held = new Held();
                { held.value = 42; }
                """),
            pojo("Bag", "final List<Entry> entries = new ArrayList<>();"),
            // an illegal default of a list-of-lists, which only the reset catches
            pojo("Bad", "final List<List<Long>> deep = new ArrayList<>(List.of(List.of(1L)));"),
            pojo("Box", "final List<Bad> bads = new ArrayList<>();"));
    assertThat(compiled.errors()).isEmpty();
  }

  @Test
  void shouldReadAListItemLikeTheSameClassAtTheTopLevel() throws Exception {
    // given an item whose constructor sets its nested value away from the default
    final var bag = compiled.newInstance("sample.Bag");

    // when
    bag.wrap(new UnsafeBuffer(AS_ITEM), 0, AS_ITEM.length);

    // then the item holds what the message says, like an Entry read at the top level
    final var entries = (List<?>) get(bag, "entries");
    assertThat(entries).hasSize(1);
    assertThat(get(get(entries.get(0), "held"), "value")).isEqualTo(3);
    final var entry = compiled.newInstance("sample.Entry");
    entry.wrap(new UnsafeBuffer(TOP_LEVEL), 0, TOP_LEVEL.length);
    assertThat(get(get(entry, "held"), "value")).isEqualTo(3);
  }

  @Test
  void shouldRejectTheInvalidDefaultOfAListItem() throws Exception {
    // given a message with one item whose list-of-lists default is not empty
    final var box = compiled.newInstance("sample.Box");

    // when
    final var failure =
        catchThrowable(() -> box.wrap(new UnsafeBuffer(AS_BAD_ITEM), 0, AS_BAD_ITEM.length));

    // then the reset of the item rejects it, like the reset of Bad itself would
    assertThat(failure)
        .hasRootCauseInstanceOf(IllegalStateException.class)
        .hasRootCauseMessage(
            "List deep of Bad must start empty: its elements are created while reading");
  }
}
