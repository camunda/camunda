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
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.compile;
import static io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.pojo;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.msgpack.pojo.processor.InMemoryCompiler.Result;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The generated source of a class with every kind of property must be exactly what the golden files
 * under {@code golden/} hold. This makes a change of the generated code reviewable: a change of a
 * renderer shows up as a diff of a golden file, not only as a change of behaviour.
 *
 * <p>The golden files hold the raw output of the renderer, without the formatting of the build:
 * Spotless formats every {@code .java} file under {@code src}, and the generated code is only
 * formatted when it is written to disk. Hence the {@code .generated} extension.
 *
 * <p>To update a golden file, generate it with the processor and overwrite {@code golden/<name>}
 * with the new source, and review the diff like a code change, because it is one.
 */
final class GeneratedGoldenSourceTest {

  private static Result compiled;

  @BeforeAll
  static void compileSample() {
    compiled =
        compile(
            KIND,
            INNER,
            LEGACY,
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
  void shouldGenerateTheCodecOfTheGoldenSample() throws IOException {
    assertThat(compiled.generatedSource("SampleCodec")).isEqualTo(golden("SampleCodec.generated"));
  }

  @Test
  void shouldGenerateTheOpsOfTheGoldenSample() throws IOException {
    assertThat(compiled.generatedSource("SampleOps")).isEqualTo(golden("SampleOps.generated"));
  }

  @Test
  void shouldDescribeOnlyStoredKeysInSortedOrder() {
    // given the sample with ignored fields, unknown properties and two kinds of nested values
    // when
    final var schema = compiled.generatedSource("Sample.json");

    // then
    assertThat(schema)
        .isEqualTo(
            """
        {
          "count": {"type": "int", "hasDefault": true},
          "counts": {"type": "list<int>", "hasDefault": true},
          "doc": {"type": "document", "hasDefault": true},
          "fixed": {"type": "string", "hasDefault": true},
          "flag": {"type": "boolean", "hasDefault": true},
          "ids": {"type": "list<string>", "hasDefault": true},
          "inner": {"type": "object<Inner>", "hasDefault": true},
          "items": {"type": "list<object<Inner>>", "hasDefault": true},
          "key": {"type": "long", "hasDefault": true},
          "keys": {"type": "list<long>", "hasDefault": true},
          "kind": {"type": "enum<Kind>", "hasDefault": true},
          "legacy": {"type": "object<Legacy>", "hasDefault": true},
          "legacyItems": {"type": "list<object<Legacy>>", "hasDefault": true},
          "name": {"type": "string", "hasDefault": true},
          "payload": {"type": "binary", "hasDefault": true},
          "raw": {"type": "raw", "hasDefault": true},
          "versions": {"type": "list<long>", "hasDefault": true}
        }
        """);
  }

  @Test
  void shouldUseWireKeysAndDistinguishRequiredFieldsFromDefaults() {
    // given
    final var sample =
        pojo(
            "Sample",
            """
        @Nullable Kind kind;
        @Binary final RequiredBuffer payload = new RequiredBuffer();
        final RequiredLong key = new RequiredLong();
        @Nullable Boolean flag;
        @Key("a\\"b\\\\c\\001\\r\\né") @Nullable String renamed;
        String name = "";
        final List<List<Inner>> children = new ArrayList<>();
        """);

    // when
    final var result = compile(KIND, INNER, sample);

    // then
    assertThat(result.errors()).isEmpty();
    assertThat(result.generatedSource("Sample.json"))
        .isEqualTo(
            """
        {
          "a\\"b\\\\c\\u0001\\r\\né": {"type": "string", "hasDefault": false},
          "children": {"type": "list<list<object<Inner>>>", "hasDefault": true},
          "flag": {"type": "boolean", "hasDefault": false},
          "key": {"type": "long", "hasDefault": false},
          "kind": {"type": "enum<Kind>", "hasDefault": false},
          "name": {"type": "string", "hasDefault": true},
          "payload": {"type": "binary", "hasDefault": false}
        }
        """);
  }

  @Test
  void shouldKeepLegacyScalarListTypesWhenMigratingRecords() {
    // given
    final var sample =
        pojo(
            "Sample",
            """
        final List<io.camunda.zeebe.msgpack.value.LongValue> jobKeys = new ArrayList<>();
        final List<io.camunda.zeebe.msgpack.value.StringValue> variables = new ArrayList<>();
        final List<io.camunda.zeebe.msgpack.value.BinaryValue> inputCollection = new ArrayList<>();
        """);

    // when
    final var result = compile(sample);

    // then
    assertThat(result.errors()).isEmpty();
    assertThat(result.generatedSource("Sample.json"))
        .isEqualTo(
            """
        {
          "inputCollection": {"type": "list<binary>", "hasDefault": true},
          "jobKeys": {"type": "list<long>", "hasDefault": true},
          "variables": {"type": "list<string>", "hasDefault": true}
        }
        """);
  }

  private static String golden(final String name) throws IOException {
    try (final InputStream in =
        GeneratedGoldenSourceTest.class.getResourceAsStream("golden/" + name)) {
      assertThat(in).as("golden file golden/%s".formatted(name)).isNotNull();
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
