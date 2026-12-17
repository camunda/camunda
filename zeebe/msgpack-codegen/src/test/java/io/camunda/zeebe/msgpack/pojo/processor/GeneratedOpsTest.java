/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.processor;

import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.INNER;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.KIND;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.LEGACY;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.bytes;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.compile;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.copy;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.encoded;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.get;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.pojo;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.set;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.msgpack.Recyclable;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.pojo.MsgpackBufferValue;
import io.camunda.zeebe.msgpack.pojo.MsgpackOps;
import io.camunda.zeebe.msgpack.pojo.UnknownProperties;
import io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.Result;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.collections.IntArrayList;
import org.agrona.collections.LongArrayList;
import org.agrona.concurrent.UnsafeBuffer;
import org.assertj.core.api.ThrowingConsumer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Checks the operations of the generated {@code <Name>Ops} and what {@link MsgpackBufferValue}
 * delegates to them, on a class with every kind of property. Messages are written by hand, so the
 * tests do not depend on the code they check.
 */
final class GeneratedOpsTest {

  private static Result compiled;

  @BeforeAll
  static void compileSample() {
    compiled =
        compile(
            KIND,
            INNER,
            LEGACY,
            pojo(
                "Secret",
                """
                long id = 1;
                @Sanitized DirectBuffer password = Decoding.EMPTY;
                @Sanitized int pin = 4;
                @Sanitized final List<DirectBuffer> codes = new ArrayList<>();
                """),
            pojo(
                "Holder",
                """
                final Secret secret = new Secret();
                final List<Secret> secrets = new ArrayList<>();
                """),
            pojo(
                "Sample",
                """
                long key = -1L;
                int count = 7;
                boolean flag = true;
                DirectBuffer name = Decoding.EMPTY;
                @Binary DirectBuffer payload = Decoding.EMPTY;
                @Raw DirectBuffer raw = new UnsafeBuffer(new byte[] {(byte) 0xc0});
                @Document DirectBuffer doc = new UnsafeBuffer(new byte[] {(byte) 0x80});
                final UnsafeBuffer fixed = new UnsafeBuffer(new byte[0]);
                Kind kind = Kind.TWO;
                final List<DirectBuffer> ids = new ArrayList<>();
                final List<Long> versions = new ArrayList<>();
                final IntArrayList counts = new IntArrayList();
                final LongArrayList keys = new LongArrayList();
                final Inner inner = new Inner();
                final Legacy legacy = new Legacy();
                final List<Inner> items = new ArrayList<>();
                final List<Legacy> legacyItems = new ArrayList<>();
                final UnknownProperties unknown = new UnknownProperties();
                @Ignore int ignored;
                """));
    assertThat(compiled.errors()).isEmpty();
  }

  @Test
  void shouldCompilePojosNamedAfterImportedValueClasses() {
    // given
    final var text = pojo("StringValue", "String text = \"\";");
    final var binary = pojo("BinaryValue", "@Binary DirectBuffer data = Decoding.EMPTY;");
    final var packed = pojo("PackedValue", "@Raw DirectBuffer data = Decoding.EMPTY;");
    final var document = pojo("DocumentValue", "@Document @Nullable DirectBuffer doc;");

    // when
    final var result = compile(text, binary, packed, document);

    // then
    assertThat(result.errors()).isEmpty();
  }

  @Test
  void shouldCompilePojosNamedAfterGeneratedImports() {
    // given classes whose names shadow the imports of the generated code
    final var decoding = pojo("Decoding", "long key = 42L;");
    final var bufferUtil = pojo("BufferUtil", "long key = 42L;");
    // the shared imports name DirectBuffer, so this class uses a minimal import list
    final var directBuffer =
        new InMemoryCompiler.Source(
            "sample.DirectBuffer",
            "package sample;\n"
                + "import io.camunda.zeebe.msgpack.pojo.*;\n"
                + "import io.camunda.zeebe.msgpack.pojo.annotation.*;\n"
                + InMemoryCompiler.pojoClass(
                    "DirectBuffer",
                    "long key = 42L; final UnknownProperties unknown = new UnknownProperties();"));
    final var stringBuilder = pojo("StringBuilder", "long key = 42L;");

    // when
    final var result = compile(decoding, bufferUtil, directBuffer, stringBuilder);

    // then
    assertThat(result.errors()).isEmpty();
  }

  @Test
  void shouldHonorNestedCopyOverridesAndCopyPlainRecyclables() throws Exception {
    // given
    final var result =
        compile(
            pojo(
                "Child",
                """
            String text = "initial";
            @Ignore String cached = "INITIAL";
            @Override public void copyFrom(Child source) {
              super.copyFrom(source);
              cached = text.toUpperCase(Locale.ROOT);
            }
            """),
            InMemoryCompiler.source(
                "Plain",
                """
            @MsgpackObject(unknownProperties = false)
            public final class Plain implements io.camunda.zeebe.msgpack.Recyclable {
              int value;
              @Override public void reset() { PlainOps.INSTANCE.reset(this); }
            }
            """),
            pojo(
                "Parent",
                """
            final Child child = new Child();
            final List<Child> items = new ArrayList<>();
            final Plain plain = new Plain();
            """));
    assertThat(result.errors()).isEmpty();
    final var constructor = result.load("sample.Parent").getConstructor();
    final var source = constructor.newInstance();
    final var target = constructor.newInstance();
    set(get(source, "child"), "text", "new");
    final var item = result.load("sample.Child").getConstructor().newInstance();
    set(item, "text", "item");
    ((List<Object>) get(source, "items")).add(item);
    set(get(source, "plain"), "value", 42);

    // when
    copy(source, target);

    // then
    assertThat(get(get(target, "child"), "cached")).isEqualTo("NEW");
    assertThat(get(((List<?>) get(target, "items")).getFirst(), "cached")).isEqualTo("ITEM");
    assertThat(get(get(target, "plain"), "value")).isEqualTo(42);
  }

  @Test
  void shouldCopyEveryKindOfProperty() throws Exception {
    // given
    final var source = read(message(0));
    final var target = instance();

    // when
    copy(source, target);

    // then the target stores exactly what the source stores
    assertThat(bytes(target)).isEqualTo(bytes(source));
    assertThat(length(target)).isEqualTo(length(source)).isEqualTo(bytes(source).length);
    assertThat(get(target, "key")).isEqualTo(42L);
    assertThat(get(get(target, "inner"), "value")).isEqualTo(9);
  }

  @Test
  void shouldNotShareAnythingWithTheSource() throws Exception {
    // given
    final var buffer = new UnsafeBuffer(message(0));
    final var source = instance();
    wrap(source, buffer);
    final var expected = bytes(source);
    final var target = instance();

    // when the source is copied, and then its buffer is reused and the source itself is reset
    copy(source, target);
    buffer.setMemory(0, buffer.capacity(), (byte) 0xc1);
    ((MsgpackBufferValue<?>) source).reset();

    // then the target still stores the copied value
    assertThat(bytes(target)).isEqualTo(expected);
  }

  @Test
  void shouldReplaceEverythingTheTargetHeld() throws Exception {
    // given targets that hold another value, with longer lists and other keys
    final var source = read(message(0));
    final var expected = bytes(source);
    final var target = read(message(1));
    final var targetOfDefaults = read(message(1));

    // when a value, an instance of defaults and the value itself are copied
    copy(source, target);
    copy(instance(), targetOfDefaults);
    copy(source, source);

    // then
    assertThat(bytes(target)).isEqualTo(expected);
    assertThat(bytes(targetOfDefaults)).isEqualTo(bytes(instance()));
    assertThat(bytes(source)).isEqualTo(expected);
  }

  @Test
  void shouldLeaveStateThatIsNotStoredAlone() throws Exception {
    // given
    final var source = read(message(0));
    final var target = read(message(1));
    set(source, "ignored", 5);
    set(target, "ignored", 9);

    // when
    copy(source, target);

    // then
    assertThat(get(target, "ignored")).isEqualTo(9);
  }

  @Test
  void shouldOperateThroughTheOpsInstance() throws Exception {
    // given the ops instance, which code that is generic in the type uses
    @SuppressWarnings("unchecked")
    final MsgpackOps<Recyclable> ops =
        (MsgpackOps<Recyclable>) compiled.load("sample.SampleOps").getField("INSTANCE").get(null);
    final var source = (Recyclable) read(message(0));
    final var target = (Recyclable) instance();
    final var other = (Recyclable) read(message(1));

    // when
    ops.copy(source, target);

    // then
    assertThat(bytes(target)).isEqualTo(bytes(source));
    assertThat(ops.equals(source, target)).isTrue();
    assertThat(ops.equals(source, other)).isFalse();
    assertThat(ops.hashCode(source)).isEqualTo(ops.hashCode(target));
    assertThat(ops.toString(source)).isEqualTo(source.toString());

    // when
    ops.reset(target);

    // then
    assertThat(bytes(target)).isEqualTo(bytes(instance()));
  }

  @Test
  void shouldBeEqualToAnIndependentInstanceWithTheSameContent() throws Exception {
    // given two instances read from different buffers
    final var a = read(message(0));
    final var b = read(message(0));

    // then
    assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
    assertThat(a).isNotSameAs(b);
  }

  @Test
  void shouldBeEqualToACopy() throws Exception {
    // given
    final var source = read(message(0));
    final var target = read(message(1));

    // when
    copy(source, target);

    // then
    assertThat(target).isEqualTo(source).hasSameHashCodeAs(source);
  }

  @Test
  void shouldDifferWhenAnyStoredPropertyDiffers() throws Exception {
    // given
    final var mutations = mutations();
    assertThat(mutations).hasSize(20);

    for (final var mutation : mutations.entrySet()) {
      final var a = read(message(0));
      final var b = read(message(0));

      // when
      mutation.getValue().accept(b);

      // then
      assertThat(a).as("%s changed", mutation.getKey()).isNotEqualTo(b);
      assertThat(b).as("%s changed", mutation.getKey()).isNotEqualTo(a);
    }
  }

  @Test
  void shouldHashTheSizeOfAListWhoseElementsHashToZero() throws Exception {
    // given lists of elements that hash to 0 (the long 0), so only the size tells them apart
    final var none = instance();
    final var one = instance();
    final var two = instance();
    ((List<Long>) get(one, "versions")).add(0L);
    ((List<Long>) get(two, "versions")).add(0L);
    ((List<Long>) get(two, "versions")).add(0L);

    // then
    assertThat(one.hashCode()).isNotEqualTo(none.hashCode()).isNotEqualTo(two.hashCode());
    assertThat(two.hashCode()).isNotEqualTo(none.hashCode());
  }

  @Test
  void shouldIgnoreStateThatIsNotStoredWhenComparing() throws Exception {
    // given
    final var a = read(message(0));
    final var b = read(message(0));

    // when
    set(b, "ignored", 5);

    // then
    assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
  }

  @Test
  void shouldNotBeEqualToNullOrAnotherClass() throws Exception {
    // given
    final var sample = read(message(0));

    // then
    assertThat(sample).isNotEqualTo(null).isNotEqualTo("sample");
    assertThat(sample).isNotEqualTo(compiled.load("sample.Inner").getConstructor().newInstance());
  }

  @Test
  @SuppressWarnings("unchecked")
  void shouldCompareBuffersByBytesWhateverTheirClass() throws Exception {
    final var expandable = new ExpandableArrayBuffer(1);
    expandable.putByte(0, (byte) 0x80);
    for (final var field : List.of("name", "payload", "raw", "doc")) {
      // given
      final var a = instance();
      final var b = instance();
      set(a, field, expandable);
      set(b, field, new UnsafeBuffer(new byte[] {(byte) 0x80}));

      // then
      assertThat(a).as(field).isEqualTo(b).hasSameHashCodeAs(b);
      assertThat(b).as(field).isEqualTo(a);
    }
    final var a = instance();
    final var b = instance();
    ((List<DirectBuffer>) get(a, "ids")).add(expandable);
    ((List<DirectBuffer>) get(b, "ids")).add(new UnsafeBuffer(new byte[] {(byte) 0x80}));
    assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
  }

  @Test
  void shouldPrintTheStoredPropertiesAsJson() throws Exception {
    // given
    final var sample = read(message(0));
    final var base64 = java.util.Base64.getEncoder();

    // when
    final var string = sample.toString();

    // then the format of ObjectValue, with the unknown entries last
    assertThat(string)
        .isEqualTo(
            "{\"key\":42,\"count\":8,\"flag\":false,\"name\":\"zeebe\",\"payload\":\""
                + base64.encodeToString("bin".getBytes(StandardCharsets.UTF_8))
                + "\",\"raw\":\"[packed value (length=3)]\",\"doc\":\""
                + base64.encodeToString(
                    encoded(
                        d -> {
                          d.writeMapHeader(1);
                          d.writeString(utf8("a"));
                          d.writeInteger(1);
                        }))
                + "\",\"fixed\":\"fx\",\"kind\":\"ONE\",\"ids\":[\"a\",\"b\"],"
                + "\"versions\":[1,300,5000000000],\"counts\":[1,70000],"
                + "\"keys\":[5,-6000000000],"
                + "\"inner\":{\"value\":9,\"itemFuture\":\"[packed value (length=1)]\"},"
                + "\"legacy\":{\"value\":11},"
                + "\"items\":[{\"value\":1},{\"value\":2,\"itemFuture\":\"[packed value (length=1)]\"}],"
                + "\"legacyItems\":[{\"value\":5}],"
                + "\"future\":\"[packed value (length=1)]\"}");
  }

  @Test
  void shouldPrintTheDefaultsOfANewInstance() throws Exception {
    // when
    final var string = instance().toString();

    // then
    assertThat(string)
        .startsWith("{\"key\":-1,\"count\":7,\"flag\":true,\"name\":\"\",")
        .contains("\"doc\":\"gA==\"")
        .contains("\"kind\":\"TWO\"")
        .endsWith("\"items\":[],\"legacyItems\":[]}");
  }

  @Test
  void shouldMaskSanitizedFieldsInTheString() throws Exception {
    // given
    final var secret = secret("hunter2", 1234, "a", "b");

    // when
    final var string = secret.toString();

    // then
    assertThat(string)
        .isEqualTo("{\"id\":7,\"password\":\"***\",\"pin\":\"***\",\"codes\":\"***\"}")
        .doesNotContain("hunter2");
  }

  @Test
  void shouldMaskSanitizedFieldsOfNestedValues() throws Exception {
    // given a holder of a secret and of a list of secrets
    final var holder = compiled.load("sample.Holder").getConstructor().newInstance();
    final var secret = secret("hunter2", 1234);
    copy(secret, get(holder, "secret"));
    @SuppressWarnings("unchecked")
    final var secrets = (List<Object>) get(holder, "secrets");
    secrets.add(secret);

    // when
    final var string = holder.toString();

    // then
    assertThat(string)
        .isEqualTo(
            "{\"secret\":{\"id\":7,\"password\":\"***\",\"pin\":\"***\",\"codes\":\"***\"},"
                + "\"secrets\":[{\"id\":7,\"password\":\"***\",\"pin\":\"***\",\"codes\":\"***\"}]}");
  }

  @Test
  void shouldStillStoreSanitizedFields() throws Exception {
    // given
    final var secret = secret("hunter2", 1234, "a");

    // when it is written and read back
    final var read = compiled.load("sample.Secret").getConstructor().newInstance();
    wrap(read, new UnsafeBuffer(bytes(secret)));

    // then the value is there, only the string hides it
    assertThat(get(read, "password")).isEqualTo(utf8("hunter2"));
    assertThat(get(read, "pin")).isEqualTo(1234);
    assertThat(read).isEqualTo(secret);
  }

  private static Object secret(final String password, final int pin, final String... codes)
      throws Exception {
    final var secret = compiled.load("sample.Secret").getConstructor().newInstance();
    set(secret, "id", 7L);
    set(secret, "password", utf8(password));
    set(secret, "pin", pin);
    @SuppressWarnings("unchecked")
    final var list = (List<DirectBuffer>) get(secret, "codes");
    for (final var code : codes) {
      list.add(utf8(code));
    }
    return secret;
  }

  /** One change per stored property of the sample, each applied to an instance of message 0. */
  @SuppressWarnings("unchecked")
  private static Map<String, ThrowingConsumer<Object>> mutations() {
    final var m = new LinkedHashMap<String, ThrowingConsumer<Object>>();
    m.put("key", x -> set(x, "key", 43L));
    m.put("count", x -> set(x, "count", 9));
    m.put("flag", x -> set(x, "flag", true));
    m.put("name", x -> set(x, "name", utf8("other")));
    m.put("payload", x -> set(x, "payload", utf8("other")));
    m.put("raw", x -> set(x, "raw", new UnsafeBuffer(new byte[] {1})));
    m.put(
        "doc",
        x ->
            set(
                x,
                "doc",
                new UnsafeBuffer(
                    encoded(
                        d -> {
                          d.writeMapHeader(1);
                          d.writeString(utf8("a"));
                          d.writeInteger(5);
                        }))));
    m.put("fixed", x -> ((UnsafeBuffer) get(x, "fixed")).wrap(new byte[] {1}));
    m.put("kind", x -> set(x, "kind", compiled.load("sample.Kind").getEnumConstants()[1]));
    m.put("ids", x -> ((List<DirectBuffer>) get(x, "ids")).add(utf8("z")));
    m.put("versions", x -> ((List<Long>) get(x, "versions")).add(9L));
    m.put("counts", x -> ((IntArrayList) get(x, "counts")).addInt(3));
    m.put("keys", x -> ((LongArrayList) get(x, "keys")).addLong(3));
    m.put("inner", x -> set(get(x, "inner"), "value", 99));
    m.put(
        "legacy",
        x ->
            ((UnpackedObject) get(x, "legacy"))
                .wrap(new UnsafeBuffer(encoded(w -> item(w, 99, false)))));
    m.put(
        "items",
        x ->
            ((List<Object>) get(x, "items"))
                .add(compiled.load("sample.Inner").getConstructor().newInstance()));
    m.put(
        "legacyItems",
        x ->
            ((List<Object>) get(x, "legacyItems"))
                .add(compiled.load("sample.Legacy").getConstructor().newInstance()));
    m.put(
        "unknown",
        x -> {
          final var entry =
              encoded(
                  w -> {
                    w.writeString(utf8("zz"));
                    w.writeInteger(1);
                  });
          ((UnknownProperties) get(x, "unknown")).append(new UnsafeBuffer(entry), 0, entry.length);
        });
    m.put(
        "value of an unknown property",
        x -> {
          final var entry =
              encoded(
                  w -> {
                    w.writeString(utf8("future"));
                    w.writeInteger(8);
                  });
          final var unknown = (UnknownProperties) get(x, "unknown");
          unknown.clear();
          unknown.append(new UnsafeBuffer(entry), 0, entry.length);
        });
    m.put("item of a list", x -> set(((List<Object>) get(x, "items")).get(0), "value", 99));
    return m;
  }

  // ---------------------------------------------------------------- helpers

  /** A message with every key in declaration order; variant 1 has other values and no unknowns. */
  private static byte[] message(final int variant) {
    final boolean v0 = variant == 0;
    return encoded(
        w -> {
          w.writeMapHeader(v0 ? 18 : 17);
          entry(w, "key", v0 ? 42 : -5);
          entry(w, "count", v0 ? 8 : 70_000);
          entry(w, "flag", () -> w.writeBoolean(!v0));
          entry(w, "name", v0 ? "zeebe" : "a much longer name");
          entry(w, "payload", () -> w.writeBinary(utf8(v0 ? "bin" : "other")));
          entry(w, "raw", v0 ? 256 : 1);
          entry(
              w,
              "doc",
              () ->
                  w.writeBinary(
                      new UnsafeBuffer(
                          encoded(
                              d -> {
                                d.writeMapHeader(1);
                                entry(d, "a", v0 ? 1 : 2);
                              }))));
          entry(w, "fixed", v0 ? "fx" : "fixed value");
          entry(w, "kind", v0 ? "ONE" : "TWO");
          entry(
              w,
              "ids",
              () -> {
                w.writeArrayHeader(v0 ? 2 : 3);
                w.writeString(utf8("a"));
                w.writeString(utf8("b"));
                if (!v0) {
                  w.writeString(utf8("c"));
                }
              });
          longs(w, "versions", 1, 300, v0 ? 5_000_000_000L : 2);
          longs(w, "counts", v0 ? new long[] {1, 70_000} : new long[] {1});
          longs(w, "keys", 5, v0 ? -6_000_000_000L : 6);
          entry(w, "inner", () -> item(w, v0 ? 9 : 10, v0));
          entry(w, "legacy", () -> item(w, v0 ? 11 : 12, false));
          entry(
              w,
              "items",
              () -> {
                w.writeArrayHeader(v0 ? 2 : 3);
                item(w, 1, false);
                item(w, 2, v0);
                if (!v0) {
                  item(w, 3, false);
                }
              });
          entry(
              w,
              "legacyItems",
              () -> {
                w.writeArrayHeader(1);
                item(w, v0 ? 5 : 6, false);
              });
          if (v0) {
            entry(w, "future", 7);
          }
        });
  }

  /** A map {@code {"value": value}}, with an unknown key if requested. */
  private static void item(final MsgPackWriter w, final int value, final boolean withUnknown) {
    w.writeMapHeader(withUnknown ? 2 : 1);
    entry(w, "value", value);
    if (withUnknown) {
      entry(w, "itemFuture", 1);
    }
  }

  private static void entry(final MsgPackWriter w, final String key, final long value) {
    entry(w, key, () -> w.writeInteger(value));
  }

  private static void entry(final MsgPackWriter w, final String key, final String value) {
    entry(w, key, () -> w.writeString(utf8(value)));
  }

  private static void longs(final MsgPackWriter w, final String key, final long... values) {
    entry(
        w,
        key,
        () -> {
          w.writeArrayHeader(values.length);
          for (final long v : values) {
            w.writeInteger(v);
          }
        });
  }

  private static void entry(final MsgPackWriter w, final String key, final Runnable value) {
    w.writeString(utf8(key));
    value.run();
  }

  private static Object instance() throws ReflectiveOperationException {
    return compiled.newInstance();
  }

  private static Object read(final byte[] message) throws ReflectiveOperationException {
    final var sample = instance();
    wrap(sample, new UnsafeBuffer(message));
    return sample;
  }

  private static void wrap(final Object sample, final DirectBuffer buffer) {
    ((MsgpackBufferValue<?>) sample).wrap(buffer, 0, buffer.capacity());
  }

  private static int length(final Object sample) {
    return ((MsgpackBufferValue<?>) sample).getLength();
  }
}
