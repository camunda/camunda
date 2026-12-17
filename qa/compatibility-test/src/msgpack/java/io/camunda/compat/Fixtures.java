/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.compat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.compat.Compatibility.Inputs;
import io.camunda.zeebe.msgpack.property.BaseProperty;
import io.camunda.zeebe.msgpack.property.BooleanProperty;
import io.camunda.zeebe.msgpack.property.ObjectProperty;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.msgpack.value.ArrayValue;
import io.camunda.zeebe.msgpack.value.BaseValue;
import io.camunda.zeebe.msgpack.value.BinaryValue;
import io.camunda.zeebe.msgpack.value.BooleanValue;
import io.camunda.zeebe.msgpack.value.EnumValue;
import io.camunda.zeebe.msgpack.value.IntegerValue;
import io.camunda.zeebe.msgpack.value.LongValue;
import io.camunda.zeebe.msgpack.value.ObjectValue;
import io.camunda.zeebe.msgpack.value.PackedValue;
import io.camunda.zeebe.msgpack.value.StringValue;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.MessageIntent;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.msgpack.jackson.dataformat.MessagePackMapper;

// Runs only against the frozen distribution. Discover actual declared keys, including properties
// with no public setter. Neither implementation's encoder supplies the shared test inputs.
final class Fixtures {
  private static final MessagePackMapper MSGPACK = new MessagePackMapper();

  public static void main(final String[] args) throws Exception {
    final var inputs = new TreeMap<String, Inputs>();
    for (final String name : Compatibility.classNames()) {
      final Class<?> type = Class.forName(name, false, Fixtures.class.getClassLoader());
      if (!ObjectValue.class.isAssignableFrom(type)
          || type.getSimpleName().equals("UnifiedRecordValue")) continue;
      try {
        final byte[] defaults = seed(type, false, 0, null);
        final byte[] full = seed(type, true, 1, null);
        final byte[] unknown = seed(type, true, 1, "future");
        // AgentInfo.reset() resets only elementId and leaves unknown properties behind.
        final String staleKey = type.getSimpleName().equals("AgentInfo") ? null : "stale";
        final byte[] dirty = seed(type, true, 100, staleKey);
        inputs.put(name, new Inputs(defaults, full, unknown, dirty));
      } catch (final Exception ex) {
        throw new IllegalStateException(name, ex);
      }
    }
    System.out.println("Discovered " + inputs.size() + " types");
    if (inputs.size() != 220) throw new AssertionError("Incomplete fixture set");
    new ObjectMapper().writeValue(Path.of(args[0], Compatibility.INPUT_FILE).toFile(), inputs);
  }

  private static byte[] seed(
      final Class<?> type, final boolean full, final int index, final String extraKey)
      throws Exception {
    final var ctor = type.getDeclaredConstructor();
    ctor.setAccessible(true);
    final var buffer = new ExpandableArrayBuffer();
    final var writer = new MsgPackWriter().wrap(buffer, 0);
    writeObject(writer, (ObjectValue) ctor.newInstance(), full, index, extraKey);
    return Arrays.copyOf(buffer.byteArray(), writer.getOffset());
  }

  private static Object field(final Class<?> owner, final Object object, final String name)
      throws Exception {
    final var field = owner.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(object);
  }

  private static void writeObject(
      final MsgPackWriter writer,
      final ObjectValue value,
      final boolean full,
      final int index,
      final String extraKey)
      throws Exception {
    final var fields =
        ((List<?>) field(ObjectValue.class, value, "declaredProperties"))
            .stream()
                .map(BaseProperty.class::cast)
                .filter(
                    p ->
                        full
                            || p.getKey().toString().equals("hashModPartitionCount")
                            || !p.hasValue()
                            || p instanceof ObjectProperty<?>)
                .toList();
    // 59d7608255a: the pinned snapshot predates checkpointTimestamp. Its reader must preserve
    // this as the first unknown property, after all seven declared properties.
    final boolean checkpoint = value instanceof CheckpointRecord;
    writer.writeMapHeader(fields.size() + (extraKey == null ? 0 : 1) + (checkpoint ? 1 : 0));
    if (checkpoint) {
      writer.writeString("checkpointTimestamp");
      writer.writeInteger(full ? 4294967296L + index : -1L);
    }
    if (extraKey != null) {
      writer.writeString(extraKey);
      writer.writeArrayHeader(2);
      writer.writeInteger(128);
      writer.writeNil();
    }
    int n = index;
    for (final var prop : fields) {
      final String key = prop.getKey().toString();
      writer.writeString(key);
      final var propertyValue = (BaseValue) field(BaseProperty.class, prop, "value");
      if (prop instanceof BooleanProperty bool && bool.hasValue()) {
        writer.writeBoolean(!bool.getValue());
      } else {
        write(writer, propertyValue, key, full, ++n);
      }
    }
  }

  private static void write(
      final MsgPackWriter w,
      final BaseValue value,
      final String key,
      final boolean full,
      final int n)
      throws Exception {

    switch (value) {
      case ObjectValue obj -> writeObject(w, obj, full, n, null);
      case ArrayValue<?> array -> {
        // Permission types are exported from a HashSet, so their JSON order varies across JVMs.
        final int size = key.equals("permissionTypes") ? 1 : 2;
        w.writeArrayHeader(size);
        for (int i = 0; i < size; i++) write(w, array.add(), key, full, n + i);
      }
      case EnumValue<?> e -> {
        final Class<?> type = (Class<?>) field(EnumValue.class, e, "klass");
        final var constants = type.getEnumConstants();
        final var constant = (Enum<?>) constants[full && constants.length > 1 ? 1 : 0];
        w.writeString(type == ValueType.class ? "MESSAGE" : constant.name());
      }
      case BooleanValue b -> w.writeBoolean(true);
      case IntegerValue i ->
          w.writeInteger(
              switch (key) {
                case "intent" -> MessageIntent.PUBLISH.value();
                case "slotId" -> 1 + n % 4;
                default -> full ? 65536 + n : n;
              });
      case LongValue l -> w.writeInteger(full ? 4294967296L + n : n);
      case StringValue s ->
          w.writeString(
              key.equals("permissionTypes") ? (n % 2 == 0 ? "READ" : "UPDATE") : "wire-λ-" + n);
      case PackedValue p -> w.writeRaw(document(key, n));
      case BinaryValue b -> w.writeBinary(document(key, n));
      default -> {
        if (!value.getClass().getSimpleName().equals("AuthInfoValue"))
          throw new AssertionError(value.getClass());
        AuthInfo.ofClaims(Map.of("username", "alice")).write(w);
      }
    }
  }

  private static UnsafeBuffer document(final String key, final int n) throws Exception {
    final Map<?, ?> data =
        switch (key) {
          case "authentication" -> Map.of("authenticated_username", "alice");
          case "permissions" -> Map.of("READ", List.of());
          case "tenantRPI", "tenantEDI", "counterValues" -> Map.of("x", n);
          case "tenantTU", "setValues" -> Map.of("x", List.of(n));
          default -> Map.of("x", "y" + n);
        };
    return new UnsafeBuffer(MSGPACK.writeValueAsBytes(data));
  }
}
