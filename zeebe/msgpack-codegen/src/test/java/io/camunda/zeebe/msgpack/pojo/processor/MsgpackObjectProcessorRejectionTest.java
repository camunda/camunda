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
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.compile;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.pojo;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.pojoClass;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.source;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.Source;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Compiles classes in memory with the processor and checks which ones it rejects, and why. */
final class MsgpackObjectProcessorRejectionTest {

  /** Each case fails to compile with an error that contains every fragment. */
  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidPojos")
  void shouldRejectAnInvalidPojo(
      final String description, final List<Source> sources, final List<String> fragments) {
    // when
    final var result = compile(sources.toArray(Source[]::new));

    // then
    assertThat(result.errors())
        .as(description)
        .anyMatch(e -> fragments.stream().allMatch(e::contains));
  }

  @Test
  void shouldRejectInvalidImmutableValueMethodsEvenWithoutAnEnclosingPojo() {
    // given
    final var value =
        source(
            "Bad",
            """
        import io.camunda.zeebe.msgpack.spec.MsgPackReader;
        @MsgpackValue public final class Bad {
          public Bad read(MsgPackReader reader) { return this; }
          public int write(MsgPackReader reader) { return 0; }
          public long getLength() { return 0; }
        }
        """);

    // when
    final var result = compile(value);

    // then
    assertThat(result.errors())
        .anyMatch(e -> e.contains("public static sample.Bad read(MsgPackReader)"))
        .anyMatch(e -> e.contains("public int write(MsgPackWriter)"))
        .anyMatch(e -> e.contains("public int getLength()"));
  }

  static Stream<Arguments> invalidPojos() {
    return Stream.of(
        classes(
            "not a class",
            List.of(source("Bad", "@MsgpackObject public interface Bad {}")),
            "only be applied to classes"),
        classes(
            "generated codec name already in use",
            List.of(pojo("Sample", "long key;"), source("SampleCodec", "class SampleCodec {}")),
            "Could not write SampleCodec"),
        classes(
            "no stored fields",
            List.of(
                source(
                    "Sample",
                    pojoClass(
                        "Sample",
                        "@Ignore long ignored; final UnknownProperties unknown = new UnknownProperties();"))),
            "no stored fields"),
        classes(
            "not Recyclable",
            List.of(source("Bad", "@MsgpackObject public final class Bad { long key; }")),
            "must implement",
            "Recyclable"),
        classes(
            "not top-level",
            List.of(
                source(
                    "Outer",
                    "public class Outer { %s }"
                        .formatted(
                            pojoClass("Sample", "long key;").replace("final", "static final")))),
            "top-level"),
        classes(
            "abstract class",
            List.of(
                source(
                    "Sample",
                    pojoClass("Sample", "long key;")
                        .replace("public final class", "public abstract class"))),
            "must not be abstract"),
        classes(
            "generic class",
            List.of(source("Sample", "@MsgpackObject public final class Sample<T> { long key; }")),
            "generic"),
        fields("private Sample() {} long key;", "no-arg constructor"),
        fields("Sample(final int x) {} long key;", "no-arg constructor"),
        classes(
            "empty intermediate superclass",
            withSuperclass(""),
            "sample.Base",
            "extend MsgpackBufferValue directly"),
        classes(
            "private field in superclass",
            withSuperclass("private long inherited;"),
            "sample.Base",
            "extend MsgpackBufferValue directly"),
        classes(
            "ignored field in superclass",
            withSuperclass("@Ignore long inherited;"),
            "sample.Base",
            "extend MsgpackBufferValue directly"),
        classes(
            "JDK superclass",
            List.of(
                source(
                    "Sample",
                    """
                    @MsgpackObject(unknownProperties = false)
                    public final class Sample extends java.io.ByteArrayOutputStream
                        implements io.camunda.zeebe.msgpack.Recyclable {
                      long key;
                      public void reset() { key = 0; }
                    }
                    """)),
            "java.io.ByteArrayOutputStream",
            "extend MsgpackBufferValue directly"),
        classes(
            "no unknown properties field",
            List.of(source("Sample", pojoClass("Sample", "long key;"))),
            "needs a final UnknownProperties field"),
        fields(
            """
            long key;
            final UnknownProperties first = new UnknownProperties();
            final UnknownProperties second = new UnknownProperties();
            """,
            "first",
            "second",
            "both"),
        fields(
            "long key; UnknownProperties extra = new UnknownProperties();",
            "extra",
            "must be final"),
        fields(
            "long key; @Key(\"u\") final UnknownProperties extra = new UnknownProperties();",
            "extra",
            "must not be annotated"),
        fields(
            "long key; @Nullable final UnknownProperties extra = new UnknownProperties();",
            "extra",
            "must not be annotated"),
        classes(
            "unknown properties field with unknownProperties = false",
            List.of(
                source(
                    "Sample",
                    pojoClass(
                            "Sample",
                            "long key; final UnknownProperties extra = new UnknownProperties();")
                        .replace("@MsgpackObject", "@MsgpackObject(unknownProperties = false)"))),
            "extra",
            "must not have an UnknownProperties field"),
        fields("long key; @Key(\"key\") long other;", "other", "'key'"),
        fields("long key; @Key(\"\") long other;", "other", "@Key must not be empty"),
        fields("long key; @Key(\"\\uD800\") long other;", "other", "unpaired surrogates"),
        fields("long key; @Key(\"\\uDC00\") long other;", "other", "unpaired surrogates"),
        fields("private long key;", "key", "must not be private"),
        fields("final long key = 1L;", "key", "must not be final"),
        fields("List<DirectBuffer> key = new ArrayList<>();", "key", "must be final"),
        fields("List<Long> key = new ArrayList<>();", "key", "must be final"),
        fields("Inner key = new Inner();", "key", "must be final"),
        fields(
            "UnsafeBuffer key = new UnsafeBuffer(0, 0);", "key", "must be final", "DirectBuffer"),
        fields("Map<String, String> key;", "Unsupported type", "key"),
        fields("final StringBuilder key = new StringBuilder();", "Unsupported type", "key"),
        fields("final List<List<Double>> key = new ArrayList<>();", "Unsupported type", "key"),
        fields("final String name = \"\";", "name", "must not be final"),
        fields("List<String> names = new ArrayList<>();", "names", "must be final"),
        fields("final List key = new ArrayList();", "Unsupported type", "key"),
        fields("final List<long[]> key = new ArrayList<>();", "Unsupported type", "key"),
        fields(
            "final List<? extends Long> key = new ArrayList<>();",
            "key",
            "wildcard or a type variable"),
        fields(
            "final List<? extends DirectBuffer> key = new ArrayList<>();",
            "key",
            "wildcard or a type variable"),
        fields("final List<?> key = new ArrayList<>();", "key", "wildcard or a type variable"),
        fields(
            "final List<List<? extends Long>> key = new ArrayList<>();",
            "key",
            "wildcard or a type variable"),
        // a type javac cannot resolve must be reported as unsupported, not mistaken for another
        // type: isSameType compares two erroneous types as equal
        fields("final NoSuch key;", "Unsupported type", "key"),
        fields("final List<NoSuch> key = new ArrayList<>();", "Unsupported type", "key"),
        classes(
            "enum overriding toString()",
            List.of(
                source(
                    "BadKind",
                    "public enum BadKind { ONE; @Override public String toString() { return \"one\"; } }"),
                pojo("Sample", "BadKind kind = BadKind.ONE;")),
            "overrides toString()"),
        classes(
            "enum constant overriding toString()",
            List.of(
                source(
                    "BadKind",
                    "public enum BadKind { ONE { @Override public String toString() { return \"one\"; } } }"),
                pojo("Sample", "BadKind kind = BadKind.ONE;")),
            "BadKind",
            "has a constant with a body"),
        // agrona lists
        fields("IntArrayList key = new IntArrayList();", "key", "must be final"),
        fields("LongArrayList key = new LongArrayList();", "key", "must be final"),
        // buffer format annotations
        fields("@Raw String text;", "text", "require a DirectBuffer"),
        fields("@Binary String text;", "text", "require a DirectBuffer"),
        fields("@Document String text;", "text", "require a DirectBuffer"),
        fields("@Raw long doc;", "doc", "require a DirectBuffer"),
        fields("@Binary long doc;", "doc", "require a DirectBuffer"),
        fields("@Document long doc;", "doc", "require a DirectBuffer"),
        fields("@Raw @Binary DirectBuffer doc = Decoding.EMPTY;", "doc", "cannot be combined"),
        fields("@Document @Raw DirectBuffer doc = Decoding.EMPTY;", "doc", "cannot be combined"),
        fields("@Document @Binary DirectBuffer doc = Decoding.EMPTY;", "doc", "cannot be combined"),
        fields("@Document final DirectBuffer doc = Decoding.EMPTY;", "doc", "must not be final"),
        fields(
            "final io.camunda.zeebe.msgpack.value.PackedValue data = new io.camunda.zeebe.msgpack.value.PackedValue();",
            "data",
            "PackedValue",
            "@Raw"),
        fields(
            "final io.camunda.zeebe.msgpack.value.BaseValue data = new io.camunda.zeebe.msgpack.value.PackedValue();",
            "data",
            "specific BaseValue subtype",
            "PackedValue"),
        classes(
            "PackedValue subtype",
            List.of(
                source(
                    "Packed",
                    "public class Packed extends io.camunda.zeebe.msgpack.value.PackedValue {}"),
                pojo("Sample", "final List<List<Packed>> items = new ArrayList<>();")),
            "items",
            "PackedValue",
            "not supported"),
        fields(
            "final List<io.camunda.zeebe.msgpack.value.PackedValue> items = new ArrayList<>();",
            "items",
            "PackedValue",
            "not supported"),
        fields(
            "final List<@Nullable DirectBuffer> ids = new ArrayList<>();",
            "ids",
            "must not be @Nullable"),
        fields(
            "final List<List<@Nullable String>> ids = new ArrayList<>();",
            "ids",
            "must not be @Nullable"),
        fields(
            "final List<@Nullable List<Long>> ids = new ArrayList<>();",
            "ids",
            "must not be @Nullable"),
        // lists of nested objects
        fields("List<Inner> key = new ArrayList<>();", "key", "must be final"),
        fields("final List<Double> items = new ArrayList<>();", "Unsupported type", "items"),
        fields("List<Double> items;", "Unsupported type", "items"),
        fields(
            "final List<io.camunda.zeebe.msgpack.UnpackedObject> items = new ArrayList<>();",
            "items",
            "must not be abstract"),
        classes(
            "list item without a public constructor",
            List.of(
                pojo("Hidden", "int value; Hidden() {}"),
                pojo("Sample", "final List<Hidden> items = new ArrayList<>();")),
            "items",
            "public constructor without parameters"),
        classes(
            "non-static inner BaseValue as list item",
            List.of(
                source(
                    "Outer",
                    """
                    public final class Outer {
                      public final class InnerLegacy extends io.camunda.zeebe.msgpack.UnpackedObject {
                        public InnerLegacy() { super(0); }
                      }
                    }
                    """),
                pojo("Sample", "final List<Outer.InnerLegacy> items = new ArrayList<>();")),
            "items",
            "top-level or static"),
        classes(
            "generic BaseValue as nested field",
            List.of(
                source(
                    "GenericLegacy",
                    """
                    public final class GenericLegacy<T> extends io.camunda.zeebe.msgpack.UnpackedObject {
                      public GenericLegacy() { super(0); }
                    }
                    """),
                pojo("Sample", "final GenericLegacy<String> nested = new GenericLegacy<>();")),
            "Generic type",
            "nested"),
        classes(
            "generic BaseValue as list item",
            List.of(
                source(
                    "GenericLegacy",
                    """
                    public final class GenericLegacy<T> extends io.camunda.zeebe.msgpack.UnpackedObject {
                      public GenericLegacy() { super(0); }
                    }
                    """),
                pojo("Sample", "final List<GenericLegacy<String>> items = new ArrayList<>();")),
            "Generic type",
            "items"),
        classes(
            "list of its own class",
            List.of(pojo("Sample", "final List<Sample> children = new ArrayList<>();")),
            "must not contain themselves",
            "Sample -> Sample"),
        classes(
            "classes that contain each other",
            List.of(
                pojo("First", "final List<Second> items = new ArrayList<>();"),
                pojo("Second", "final List<List<First>> items = new ArrayList<>();"),
                pojo("Sample", "long key;")),
            "must not contain themselves",
            "First -> Second -> First"),
        // properties without a default
        fields("@Nullable long key;", "key", "@Nullable"),
        fields("Long key;", "key", "@Nullable", "Use long for a default"),
        fields("Integer count;", "count", "@Nullable", "Use int for a default"),
        fields("@Nullable final RequiredLong key = new RequiredLong();", "key", "@Nullable"),
        fields("RequiredLong key = new RequiredLong();", "key", "final"),
        fields("@Binary RequiredBuffer data = new RequiredBuffer();", "data", "final"),
        fields("@Nullable final RequiredBuffer data = new RequiredBuffer();", "data", "@Nullable"),
        fields("Boolean accepting;", "accepting", "@Nullable", "Use boolean for a default"),
        fields(
            "@Nullable final UnsafeBuffer name = new UnsafeBuffer(new byte[0]);",
            "name",
            "@Nullable"),
        fields("@Nullable final List<DirectBuffer> ids = new ArrayList<>();", "ids", "@Nullable"),
        fields("@Nullable final Inner nested = new Inner();", "nested", "@Nullable"));
  }

  @Test
  void shouldAcceptInterfacesOnAPlainPojo() {
    // given
    final var sample =
        source(
            "Sample",
            """
            interface Keyed { long key(); }

            @MsgpackObject(unknownProperties = false)
            public final class Sample implements io.camunda.zeebe.msgpack.Recyclable, Keyed {
              long key;
              public long key() { return key; }
              public void reset() { key = 0; }
            }
            """);

    // when
    final var result = compile(sample);

    // then
    assertThat(result.errors()).isEmpty();
  }

  @Test
  void shouldAcceptAStaticNestedBaseValueAsListItem() {
    // when
    final var result =
        compile(
            source(
                "Outer",
                """
                public final class Outer {
                  public static final class StaticLegacy extends io.camunda.zeebe.msgpack.UnpackedObject {
                    public StaticLegacy() { super(0); }
                  }
                }
                """),
            pojo("Sample", "final List<Outer.StaticLegacy> items = new ArrayList<>();"));

    // then
    assertThat(result.errors()).isEmpty();
  }

  // ---------------------------------------------------------------- helpers

  /**
   * A case of {@link #invalidPojos()}: the sample class with the fields, next to Kind and Inner.
   */
  private static Arguments fields(final String fields, final String... fragments) {
    return classes(fields, List.of(KIND, INNER, pojo("Sample", fields)), fragments);
  }

  private static Arguments classes(
      final String description, final List<Source> sources, final String... fragments) {
    return Arguments.of(description, sources, List.of(fragments));
  }

  private static List<Source> withSuperclass(final String field) {
    return List.of(
        source(
            "Base",
            "public abstract class Base extends MsgpackBufferValue<Sample> { %s }"
                .formatted(field)),
        source(
            "Sample",
            pojoClass(
                    "Sample",
                    "long key; final UnknownProperties unknown = new UnknownProperties();")
                .replace("extends MsgpackBufferValue<Sample>", "extends Base")));
  }
}
