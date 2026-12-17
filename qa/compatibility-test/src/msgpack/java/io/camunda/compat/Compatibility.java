/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.compat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.camunda.zeebe.engine.state.instance.TaskListenerIndicesRecord;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeTaskListenerEventType;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageRecord;
import io.camunda.zeebe.protocol.impl.stream.job.JobActivationPropertiesImpl;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.stream.impl.state.NextValue;
import io.camunda.zeebe.util.buffer.BufferReader;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.io.File;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.msgpack.jackson.dataformat.MessagePackMapper;

final class Compatibility {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final List<String> CASES = List.of("defaults", "full", "reset", "unknown");

  private static final MessagePackMapper MSGPACK = new MessagePackMapper();

  public static void main(final String[] args) throws Exception {
    final Path root = Path.of(args[0]);
    final boolean verify = args[1].equals("verify");
    final String side = args[2];
    final boolean old = side.equals("old");
    final Path output = Files.createDirectories(root.resolve(side)).resolve("cases.json");
    final var inputs = JSON.readTree(root.resolve("inputs.json").toFile());
    if (!old && !verify) checkScope(inputs);
    final var generated = JSON.createObjectNode();
    final var failures = new ArrayList<String>();
    final var other = root.resolve(old ? "new" : "old").resolve("cases.json");
    final var expected = verify ? JSON.readTree(other.toFile()) : null;
    final var own = verify ? JSON.readTree(output.toFile()) : null;
    if (!verify) Files.deleteIfExists(output);

    for (final var entry : inputs.properties()) {
      final var type = Class.forName(entry.getKey());
      final var seeds = entry.getValue();
      for (final var scenario : CASES) {
        final String id = type.getName() + "#" + scenario;
        try {
          final Object value = create(type);
          if (verify) {
            wrap(value, seeds.required("dirty").binaryValue());
            final var peer = expected.required(id);
            wrap(value, peer.required("bytes").binaryValue());
            check("cross-decode", peer, snapshot(value, old));
            check("independent encoding", peer, own.required(id));
          } else {
            populate(value, seeds, scenario);
            final var result = snapshot(value, old);
            if (scenario.equals("reset"))
              check("reset", generated.required(type.getName() + "#defaults"), result);
            if (scenario.equals("full")
                && result
                    .get("semantic")
                    .equals(generated.required(type.getName() + "#defaults").get("semantic"))) {
              throw new AssertionError("Full fixture exposes no non-default value");
            }
            generated.set(id, result);
          }
        } catch (final Exception | AssertionError ex) {
          Throwable cause = ex;
          while (cause.getCause() != null) cause = cause.getCause();
          failures.add(id + ": " + cause);
        }
      }
    }
    failures.forEach(System.err::println);
    if (!failures.isEmpty())
      throw new AssertionError(failures.size() + " failures in " + args[1] + " " + side);
    final int count = inputs.size() * CASES.size();
    if (verify) {
      if (expected.size() != count || own.size() != count)
        throw new AssertionError("Expected exactly " + count + " cases per side");
    } else {
      JSON.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), generated);
    }
    System.out.println(args[1] + " " + side + ": " + count + " cases");
  }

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

  private static void checkScope(final JsonNode inputs) throws Exception {
    int count = 0;
    for (final var name : classNames()) {
      if (!name.endsWith("Codec")) continue;
      final var codec = Class.forName(name, false, Compatibility.class.getClassLoader());
      if (Arrays.stream(codec.getInterfaces())
          .noneMatch(i -> i.getSimpleName().equals("MsgpackCodec"))) continue;
      final var type = name.substring(0, name.length() - "Codec".length());
      if (!inputs.has(type)) throw new AssertionError("No old fixture for " + type);
      count++;
    }
    System.out.println("Generated codecs in scope: " + count + " of " + inputs.size());
  }

  private static Object create(final Class<?> type) throws Exception {
    final var ctor = type.getDeclaredConstructor();
    ctor.setAccessible(true);
    return ctor.newInstance();
  }

  private static void populate(final Object value, final JsonNode seeds, final String scenario)
      throws Exception {
    if (scenario.equals("reset")) {
      wrap(value, seeds.required("dirty").binaryValue());
      reset(value);
    }
    final var input =
        seeds.required(scenario.equals("reset") ? "defaults" : scenario).binaryValue();
    // For writable defaults, observe reset itself rather than resetting again inside wrap.
    if (input.length != 1 || input[0] != (byte) 0x80) wrap(value, input);
    if (scenario.equals("full")) {
      if (value instanceof MessageRecord message) {
        message.setName("λ".repeat(160)).setDeadline(Long.MAX_VALUE).setTimeToLive(128);
      } else if (value instanceof JobActivationPropertiesImpl job) {
        job.setTenantIds(List.of("tenant-α", "tenant-β"));
      } else if (value instanceof NextValue next) {
        next.set(32768);
      }
    }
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

  private static void wrap(final Object value, final byte[] bytes) throws Exception {
    final var buffer = new UnsafeBuffer(bytes);
    if (value instanceof BufferReader reader) {
      reader.wrap(buffer, 0, bytes.length);
    } else {
      reset(value);
      value
          .getClass()
          .getMethod("read", MsgPackReader.class)
          .invoke(value, new MsgPackReader().wrap(buffer, 0, bytes.length));
    }
  }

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

  private static JsonNode snapshot(final Object value, final boolean old) throws Exception {
    final var node = JSON.createObjectNode();
    final var bytes = encode(value);
    node.put("bytes", Base64.getEncoder().encodeToString(bytes));
    final JsonNode data = JSON.valueToTree(semantic(value));
    // Only the old JSON lacks this key. Require the current JSON to expose what the old
    // codec actually preserved, not merely a constant or an undeclared wire property.
    if (old && value instanceof CheckpointRecord) {
      ((ObjectNode) data)
          .set("checkpointTimestamp", MSGPACK.readTree(bytes).required("checkpointTimestamp"));
    }
    node.set("semantic", data);
    return JSON.readTree(JSON.writeValueAsBytes(node));
  }

  private static Object semantic(final Object value) throws Exception {
    if (value == null
        || value instanceof Number
        || value instanceof Boolean
        || value instanceof String) return value;
    if (value instanceof RecordValue record
        && !value.getClass().getSimpleName().equals("BatchOperationError"))
      return JSON.readTree(record.toJson());
    if (value instanceof TaskListenerIndicesRecord indices) {
      return List.of(
          indices.getTaskListenerIndex(ZeebeTaskListenerEventType.creating),
          indices.getTaskListenerIndex(ZeebeTaskListenerEventType.assigning),
          indices.getTaskListenerIndex(ZeebeTaskListenerEventType.updating),
          indices.getTaskListenerIndex(ZeebeTaskListenerEventType.completing),
          indices.getTaskListenerIndex(ZeebeTaskListenerEventType.canceling));
    }
    if (value.getClass().getSimpleName().equals("DbClockModification")) {
      final var method = value.getClass().getDeclaredMethod("modification");
      method.setAccessible(true);
      return semantic(method.invoke(value));
    }
    if (value.getClass().getSimpleName().startsWith("LegacyRuntimeInstruction")) {
      return MSGPACK.readTree(encode(value));
    }
    if (value instanceof java.time.Instant time) return time.toEpochMilli();
    if (value instanceof java.time.Duration duration) return duration.toMillis();
    if (value.getClass().isRecord()) {
      final var data = new TreeMap<String, Object>();
      data.put("type", value.getClass().getSimpleName());
      for (final var component : value.getClass().getRecordComponents())
        data.put(component.getName(), semantic(component.getAccessor().invoke(value)));
      return data;
    }
    if (value instanceof Enum<?> e) return e.name();
    if (value instanceof DirectBuffer buffer) {
      final byte[] bytes = new byte[buffer.capacity()];
      buffer.getBytes(0, bytes);
      return bytes;
    }
    if (value instanceof byte[]) return value;
    if (value instanceof Optional<?> o) return semantic(o.orElse(null));
    if (value instanceof Map<?, ?> map) {
      final var entries = new TreeMap<String, Object>();
      for (final var e : map.entrySet())
        entries.put(JSON.writeValueAsString(semantic(e.getKey())), semantic(e.getValue()));
      return entries;
    }
    if (value instanceof Iterable<?> items) {
      final var list = new ArrayList<Object>();
      for (final var item : items) list.add(semantic(item));
      if (items instanceof Set<?>)
        list.sort(Comparator.comparing(item -> JSON.valueToTree(item).toString()));
      return list;
    }
    if (value.getClass().isArray()) {
      final var list = new ArrayList<Object>();
      for (int i = 0; i < Array.getLength(value); i++) list.add(semantic(Array.get(value, i)));
      return list;
    }
    final var getters = new TreeMap<String, Object>();
    for (final Method method : value.getClass().getMethods()) {
      final var name = method.getName();
      if (method.getParameterCount() != 0
          || Modifier.isStatic(method.getModifiers())
          || method.isBridge()
          || !name.matches(
              "(get|is|has)[A-Z].*|get|jobKey|jobRecord|worker|fetchVariables|timeout|tenantIds|tenantFilter|authInfo|claims|withLease")
          || Set.of("getClass", "getLength", "getEncodedLength", "isEmpty").contains(name))
        continue;
      method.setAccessible(true);
      getters.put(name, semantic(method.invoke(value)));
    }
    if (getters.isEmpty()) throw new IllegalStateException("No getters: " + value.getClass());
    return getters;
  }
}
