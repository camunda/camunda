/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * under this work for additional information regarding copyright ownership.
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

  private static String golden(final String name) throws IOException {
    try (final InputStream in =
        GeneratedGoldenSourceTest.class.getResourceAsStream("golden/" + name)) {
      assertThat(in).as("golden file golden/%s".formatted(name)).isNotNull();
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
