/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.processor;

import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.bytes;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.compile;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.copy;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.encoded;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.get;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.pojo;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.set;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.spec.MsgpackReaderException;
import io.camunda.zeebe.msgpack.value.StringValue;
import java.nio.ByteBuffer;
import java.util.List;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class GeneratedStringTest {
  private static InMemoryCompiler.Result compiled;

  @BeforeAll
  static void compileSample() {
    compiled =
        compile(
            pojo(
                "Text",
                """
        String worker = "default";
        @Nullable String id;
        final List<String> tags = new ArrayList<>();
        """),
            pojo("Nested", "final List<List<String>> groups = new ArrayList<>();"));
    assertThat(compiled.errors()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldReadLegacyStringsIndependentlyOfTheSourceBuffer(final boolean direct)
      throws Exception {
    // given
    final var legacy = new LegacyText();
    legacy.worker.setValue("東京");
    legacy.id.setValue("");
    legacy.tags.add().wrap("café");
    legacy.tags.add().wrap("🚀\uFFFD");
    final var expected = bytes(legacy);
    final int offset = 7;
    final int size = offset + expected.length;
    final var input =
        new UnsafeBuffer(direct ? ByteBuffer.allocateDirect(size) : ByteBuffer.allocate(size));
    input.putBytes(offset, expected);
    final var value = compiled.newInstance("sample.Text");

    // when
    value.wrap(input, offset, expected.length);
    input.setMemory(0, size, (byte) 0);

    // then
    assertThat(get(value, "worker")).isEqualTo("東京");
    assertThat(get(value, "id")).isEqualTo("");
    assertThat(get(value, "tags")).isEqualTo(List.of("café", "🚀\uFFFD"));
    assertThat(value.getLength()).isEqualTo(expected.length);
    assertThat(bytes(value)).isEqualTo(expected);
    assertThat(value).hasToString(legacy.toString());
  }

  @Test
  void shouldQuoteStringsWithoutEscapingLikeLegacyProperties() throws Exception {
    // given
    final var value = compiled.newInstance("sample.Text");
    final var text = "a\"b\\c\nd";
    set(value, "worker", text);

    // when
    final var printed = value.toString();

    // then
    assertThat(printed).isEqualTo("{\"worker\":\"" + text + "\",\"tags\":[]}");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 31, 32, 255, 256, 65535, 65536})
  void shouldSizeTheHeaderByUtf8Bytes(final int length) throws Exception {
    // given
    final var text = "🚀".repeat(length / 4) + "a".repeat(length % 4);
    final var legacy = new LegacyText();
    legacy.id.setValue(text);
    final var value = compiled.newInstance("sample.Text");
    set(value, "id", text);

    // when
    final var encoded = bytes(value);

    // then
    assertThat(encoded).isEqualTo(bytes(legacy));
    assertThat(value.getLength()).isEqualTo(encoded.length);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"a\uD800b\uDC00", "\u007F", "\u0080", "\u0081", "\u07FF", "\u0800", "\u0801"})
  void shouldSizeJavaStringsLikeStringProperty(final String text) throws Exception {
    // given
    final var legacy = new LegacyText();
    legacy.id.setValue(text);
    final var value = compiled.newInstance("sample.Text");
    set(value, "id", text);

    // when
    final var encoded = bytes(value);

    // then
    assertThat(encoded).isEqualTo(bytes(legacy));
    assertThat(value.getLength()).isEqualTo(encoded.length);
  }

  @Test
  void shouldRestoreDefaultsAndRequireTheKeyEvenAfterAValidRead() throws Exception {
    // given
    final var value = compiled.newInstance("sample.Text");
    set(value, "worker", "override");
    value.wrap(
        new UnsafeBuffer(
            encoded(
                w -> {
                  w.writeMapHeader(1);
                  w.writeString(utf8("id"));
                  w.writeString(utf8("abc"));
                })));
    assertThat(get(value, "worker")).isEqualTo("default");
    final var target = compiled.newInstance("sample.Text");
    copy(value, target);
    assertThat(target).isEqualTo(value).hasSameHashCodeAs(value);
    set(target, "id", new String("abc"));
    assertThat(target).isEqualTo(value);

    // when / then
    assertThatThrownBy(() -> value.wrap(new UnsafeBuffer(new byte[] {(byte) 0x80})))
        .hasRootCauseMessage("Property 'id' has no valid value");
    assertThat(get(value, "id")).isNull();
    assertThatThrownBy(value::getLength).hasMessageContaining("Property 'id' is invalid");
    assertThatThrownBy(() -> bytes(value)).hasMessageContaining("Property 'id' is invalid");
    assertThat(get(target, "id")).isEqualTo("abc");
  }

  @Test
  void shouldCopyNestedStringLists() throws Exception {
    // given
    final var value = compiled.newInstance("sample.Nested");
    final var message =
        encoded(
            w -> {
              w.writeMapHeader(1);
              w.writeString(utf8("groups"));
              w.writeArrayHeader(1);
              w.writeArrayHeader(1);
              w.writeString(utf8("café"));
            });
    value.wrap(new UnsafeBuffer(message));
    final var target = compiled.newInstance("sample.Nested");

    // when
    copy(value, target);

    // then
    assertThat(target)
        .isEqualTo(value)
        .hasSameHashCodeAs(value)
        .hasToString("{\"groups\":[[\"café\"]]}");
    value.reset();
    assertThat(bytes(target)).isEqualTo(message);
    assertThat(target.getLength()).isEqualTo(message.length);
  }

  @Test
  void shouldRejectMalformedUtf8RatherThanRewriteItAsAReplacementCharacter() throws Exception {
    // given
    final var value = compiled.newInstance("sample.Text");
    final var message =
        encoded(
            w -> {
              w.writeMapHeader(1);
              w.writeString(utf8("id"));
              w.writeString(new UnsafeBuffer(new byte[] {(byte) 0xff}));
            });

    // when / then
    assertThatThrownBy(() -> value.wrap(new UnsafeBuffer(message)))
        .hasRootCauseInstanceOf(MsgpackReaderException.class)
        .hasRootCauseMessage("Invalid UTF-8 in string");
  }

  private static final class LegacyText extends UnpackedObject {
    private final StringProperty worker = new StringProperty("worker", "default");
    private final StringProperty id = new StringProperty("id");
    private final ArrayProperty<StringValue> tags = new ArrayProperty<>("tags", StringValue::new);

    private LegacyText() {
      super(3);
      declareProperty(worker).declareProperty(id).declareProperty(tags);
    }
  }
}
