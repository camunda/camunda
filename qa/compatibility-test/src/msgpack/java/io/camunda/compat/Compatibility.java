/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.compat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationError;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.util.buffer.BufferReader;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import org.agrona.concurrent.UnsafeBuffer;
import org.msgpack.jackson.dataformat.MessagePackMapper;

/**
 * Compiled twice, once per classpath. Both generators start from the same inputs.json, never from
 * each other's output. Only verification reads the peer's cases.json.
 */
final class Compatibility {
  static final String INPUT_FILE = "inputs.json";

  /** One entry per fully qualified class name. Jackson stores each MessagePack buffer as Base64. */
  record Inputs(byte[] defaults, byte[] full, byte[] unknown, byte[] dirty) {}

  /** Resolves the migrated class name without changing the fixture ID shared by both JVMs. */
  private static String currentClassName(final String fixtureName) {
    return switch (fixtureName) {
      case "io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord$TransformerVersion" ->
          "io.camunda.zeebe.protocol.impl.record.value.deployment.TransformerVersion";
      default -> fixtureName;
    };
  }

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<String> CASES = List.of("defaults", "full", "reset", "unknown");

  private static final MessagePackMapper MSGPACK = new MessagePackMapper();

  public static void main(final String[] args) throws Exception {
    final Path root = Path.of(args[0]);
    final String mode = args[1];
    final String side = args[2];
    final boolean old = side.equals("old");
    final Path local = root.resolve(side).resolve("cases.json");
    final Map<String, Inputs> inputs =
        JSON.readValue(root.resolve(INPUT_FILE).toFile(), new TypeReference<>() {});

    switch (mode) {
      case "generate" -> generate(inputs, local, old);
      case "verify" -> {
        final Path peer = root.resolve(old ? "new" : "old").resolve("cases.json");
        verify(inputs, local, peer, old);
      }
      default -> throw new IllegalArgumentException("Unknown mode: " + mode);
    }
    System.out.println(mode + " " + side + ": " + inputs.size() * CASES.size() + " cases");
  }

  /**
   * Writes this JVM's cases.json from the shared inputs, without reading the other JVM's output.
   * Also checks that reset restores the defaults and that the full fixture changes observable
   * state.
   */
  private static void generate(
      final Map<String, Inputs> inputs, final Path output, final boolean old) throws Exception {
    Files.createDirectories(output.getParent());
    if (!old) {
      final var currentTypes = new TreeSet<String>();
      inputs.keySet().forEach(name -> currentTypes.add(currentClassName(name)));
      checkScope(currentTypes);
    }

    final var cases = JSON.createObjectNode();
    forEachCase(
        inputs,
        old,
        (fixtureName, value, seeds, scenario) -> {
          final String id = fixtureName + "#" + scenario;
          populate(value, seeds, scenario);
          final var result = snapshot(value);
          final String defaultId = fixtureName + "#defaults";
          if (scenario.equals("reset")) {
            final var defaults = cases.required(defaultId);
            check("reset", defaults, result);
            // Peer encoders write all known fields. Only the sparse input tests whether wrap
            // clears omitted fields without an explicit reset by the caller.
            if (value instanceof BufferReader reader) {
              wrap(reader, seeds.dirty());
              wrap(reader, seeds.defaults());
              check("wrap with omitted fields", defaults, snapshot(reader));
            }
          }
          final var field = result.has("semantic") ? "semantic" : "bytes";
          if (scenario.equals("full")
              && result.required(field).equals(cases.required(defaultId).required(field))) {
            throw new AssertionError("Full fixture exposes no non-default value");
          }
          cases.set(id, result);
        });
    JSON.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), cases);
  }

  /**
   * Checks that both JVMs independently produced the same bytes and values. Also decodes the peer's
   * bytes into a previously populated instance to detect stale fields after reuse.
   */
  private static void verify(
      final Map<String, Inputs> inputs, final Path local, final Path peer, final boolean old)
      throws Exception {
    final var ownCases = JSON.readTree(local.toFile());
    final var peerCases = JSON.readTree(peer.toFile());
    final int count = inputs.size() * CASES.size();
    if (peerCases.size() != count || ownCases.size() != count) {
      throw new AssertionError("Expected exactly " + count + " cases per side");
    }

    // Iterate the fixture manifest, not the intersection of the two outputs. A case missing
    // from both sides must also fail.
    forEachCase(
        inputs,
        old,
        (fixtureName, value, seeds, scenario) -> {
          final String id = fixtureName + "#" + scenario;
          final var expected = peerCases.required(id);
          wrap(value, seeds.dirty());
          wrap(value, expected.required("bytes").binaryValue());
          check("cross-decode", expected, snapshot(value));
          check("independent encoding", expected, ownCases.required(id));
        });
  }

  @FunctionalInterface
  private interface CaseAction {
    void run(String fixtureName, Object value, Inputs seeds, String scenario) throws Exception;
  }

  /** Runs each scenario on a fresh instance and reports failures by fixture name and scenario. */
  private static void forEachCase(
      final Map<String, Inputs> inputs, final boolean old, final CaseAction action)
      throws Exception {
    final var failures = new ArrayList<String>();
    for (final var entry : inputs.entrySet()) {
      final String fixtureName = entry.getKey();
      final var type = Class.forName(old ? fixtureName : currentClassName(fixtureName));
      for (final var scenario : CASES) {
        try {
          action.run(fixtureName, create(type), entry.getValue(), scenario);
        } catch (final Exception | AssertionError ex) {
          Throwable cause = ex;
          while (cause.getCause() != null) cause = cause.getCause();
          failures.add(fixtureName + "#" + scenario + ": " + cause);
        }
      }
    }
    failures.forEach(System.err::println);
    if (!failures.isEmpty()) {
      throw new AssertionError(failures.size() + " failed cases");
    }
  }

  /**
   * Returns sorted class names from the engine, stream platform and protocol implementation JARs.
   * Callers filter these names: {@code Fixtures.main} selects legacy {@code ObjectValue} types, and
   * {@link #checkScope} selects generated codecs.
   */
  static Set<String> classNames() throws Exception {
    final var names = new TreeSet<String>();
    int modules = 0;
    for (final String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
      final var file = new File(entry);
      if (!file.getName()
          .matches("zeebe-(workflow-engine|stream-platform|protocol-impl)-8.*[.]jar")) continue;
      modules++;
      try (final var jar = new JarFile(file)) {
        jar.stream()
            .map(e -> e.getName())
            .filter(name -> name.endsWith(".class"))
            .map(name -> name.replace('/', '.').replace(".class", ""))
            .forEach(names::add);
      }
    }
    if (modules != 3) throw new AssertionError("Expected three Zeebe modules, found " + modules);
    return names;
  }

  /** Fails if a generated codec has no corresponding fixture in the published distribution. */
  private static void checkScope(final Set<String> inputs) throws Exception {
    int count = 0;
    for (final var name : classNames()) {
      if (!name.endsWith("Codec")) continue;
      final var codec = Class.forName(name, false, Compatibility.class.getClassLoader());
      if (Arrays.stream(codec.getInterfaces())
          .noneMatch(i -> i.getSimpleName().equals("MsgpackCodec"))) continue;
      final var type = name.substring(0, name.length() - "Codec".length());
      if (!inputs.contains(type)) throw new AssertionError("No old fixture for " + type);
      count++;
    }
    System.out.println("Generated codecs in scope: " + count + " of " + inputs.size());
  }

  private static Object create(final Class<?> type) throws Exception {
    final var ctor = type.getDeclaredConstructor();
    ctor.setAccessible(true);
    return ctor.newInstance();
  }

  /**
   * Applies the scenario to the instance before taking its snapshot. The reset scenario starts with
   * dirty data and applies the same required fields as the defaults scenario after reset.
   */
  private static void populate(final Object value, final Inputs seeds, final String scenario)
      throws Exception {
    final byte[] input =
        switch (scenario) {
          case "defaults" -> seeds.defaults();
          case "full" -> seeds.full();
          case "unknown" -> seeds.unknown();
          case "reset" -> {
            wrap(value, seeds.dirty());
            reset(value);
            yield seeds.defaults();
          }
          default -> throw new IllegalArgumentException("Unknown scenario: " + scenario);
        };
    // For writable defaults, observe reset itself rather than resetting again inside wrap.
    if (input.length != 1 || input[0] != (byte) 0x80) wrap(value, input);
    if (scenario.equals("unknown")) {
      final var encoded = MSGPACK.readTree(encode(value));
      check("unknown property", JSON.readTree("[128,null]"), encoded.required("future"));
    }
  }

  private static void check(final String operation, final JsonNode expected, final JsonNode actual)
      throws Exception {
    if (expected.equals(actual)) return;
    if (expected.has("bytes") && !expected.get("bytes").equals(actual.get("bytes"))) {
      final int offset =
          Arrays.mismatch(expected.get("bytes").binaryValue(), actual.get("bytes").binaryValue());
      throw new AssertionError(operation + " differs at byte " + offset);
    }
    throw new AssertionError(
        operation
            + " expected "
            + (expected.has("semantic") ? expected.get("semantic") : expected)
            + " but got "
            + (actual.has("semantic") ? actual.get("semantic") : actual));
  }

  private static void reset(final Object value) throws Exception {
    final var method = value.getClass().getMethod("reset");
    method.setAccessible(true);
    method.invoke(value);
  }

  /** Decodes one MessagePack value into the supplied instance, which may already contain data. */
  private static void wrap(final Object value, final byte[] bytes) throws Exception {
    final var buffer = new UnsafeBuffer(bytes);
    if (value instanceof BufferReader reader) {
      reader.wrap(buffer, 0, bytes.length);
    } else {
      // Some nested types only expose the streaming API, which does not reset on read.
      reset(value);
      value
          .getClass()
          .getMethod("read", MsgPackReader.class)
          .invoke(value, new MsgPackReader().wrap(buffer, 0, bytes.length));
    }
  }

  /** Returns the exact MessagePack bytes and checks that the writer predicted their length. */
  private static byte[] encode(final Object value) throws Exception {
    final byte[] bytes;
    final int written;
    if (value instanceof BufferWriter writer) {
      bytes = new byte[writer.getLength()];
      written = writer.write(new UnsafeBuffer(bytes), 0);
    } else {
      bytes = new byte[(int) value.getClass().getMethod("getEncodedLength").invoke(value)];
      written =
          (int)
              value
                  .getClass()
                  .getMethod("write", MsgPackWriter.class)
                  .invoke(value, new MsgPackWriter().wrap(new UnsafeBuffer(bytes), 0));
    }
    if (written != bytes.length)
      throw new AssertionError("wrote " + written + " expected " + bytes.length);
    return bytes;
  }

  /**
   * Captures wire bytes for every type and exported JSON for records that support it. A reader can
   * preserve an unknown field's bytes even when the field disappears from the record JSON.
   */
  private static JsonNode snapshot(final Object value) throws Exception {
    final var node = JSON.createObjectNode();
    node.put("bytes", Base64.getEncoder().encodeToString(encode(value)));
    // BatchOperationError inherits JsonSerializable.toJson(), which throws
    // UnsupportedOperationException.
    if (value instanceof RecordValue record && !(record instanceof BatchOperationError)) {
      node.set("semantic", JSON.readTree(record.toJson()));
    }
    return node;
  }
}
