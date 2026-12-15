/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.processor;

import static io.camunda.zeebe.msgpack.pojo.processor.Templates.HEADER;
import static io.camunda.zeebe.msgpack.pojo.processor.Templates.fill;
import static io.camunda.zeebe.msgpack.pojo.processor.Templates.loop;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Generates the {@code <Pojo>Codec} class of a {@link Model}. */
final class CodecRenderer {

  private CodecRenderer() {}

  static String codec(final Model m) {
    final var unknown = m.unknownField();
    final var count =
        m.properties().size() + (unknown != null ? " + v." + unknown + ".count()" : "");
    final var hasUnset = m.properties().stream().anyMatch(Property::canBeUnset);
    final var hasWriteCheck = m.properties().stream().anyMatch(Property::checkedOnWrite);

    return HEADER
        + fill(
            """
            package $pkg;

            import io.camunda.zeebe.msgpack.pojo.Decoding;
            import io.camunda.zeebe.msgpack.pojo.MsgpackCodec;
            import io.camunda.zeebe.msgpack.spec.MsgPackReader;
            import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
            import io.camunda.zeebe.util.buffer.BufferUtil;
            import org.agrona.DirectBuffer;

            /** Generated, stateless and thread-safe. */
            public final class $pojoCodec implements MsgpackCodec<$pojo> {
              public static final $pojoCodec INSTANCE = new $pojoCodec();

            $constants\

              private $pojoCodec() {}

              @Override
              public int write(final MsgPackWriter w, final $pojo v) {
            $verifyOnWrite\
                int n = w.writeMapHeader($count);
            $write\
                return n;
              }

              @Override
              public int getLength(final $pojo v) {
            $verifyOnLength\
                int n = MsgPackWriter.getEncodedMapHeaderLength($count);
            $length\
                return n;
              }

              @Override
              public void read(final MsgPackReader r, final $pojo target) {
                final int size = r.readMapHeader();
                for (int i = 0; i < size; i++) {
            $entryStart\
                  final int keyLength = r.readStringLength();
                  final int keyOffset = r.getOffset();
                  r.skipBytes(keyLength);
                  final int property = indexOf(r.getBuffer(), keyOffset, keyLength, i);
                  try {
                    switch (property) {
            $cases\
                    }
                  } catch (final RuntimeException e) {
                    throw Decoding.propertyFailure(r.getBuffer(), keyOffset, keyLength, e);
                  }
                }
            $requireSet\
              }

            $unsetChecks\
              /** Keys are written in declaration order, so the expected index is tried first. */
              private static int indexOf(
                  final DirectBuffer buffer, final int offset, final int length, final int hint) {
                final int n = KEYS.length;
                for (int k = 0; k < n; k++) {
                  final int index = (hint + k) % n;
                  if (BufferUtil.contentsEqual(KEYS[index], buffer, offset, length)) {
                    return index;
                  }
                }
                return -1;
              }

            }
            """,
            "$pkg",
            m.pkg(),
            "$pojo",
            m.name(),
            "$constants",
            constants(m),
            "$count",
            count,
            "$verifyOnWrite",
            hasWriteCheck ? "    verifyFieldsAreSet(v, UNSET_ON_WRITE);\n" : "",
            "$write",
            writeBody(m),
            "$verifyOnLength",
            hasWriteCheck ? "    verifyFieldsAreSet(v, UNSET_ON_LENGTH);\n" : "",
            "$length",
            lengthBody(m),
            "$entryStart",
            unknown != null ? "      final int entryStart = r.getOffset();\n" : "",
            "$cases",
            readCases(m).indent(2),
            // like ObjectValue, a property without default must be in the input
            "$requireSet",
            hasUnset
                ? """
                      final String unset = firstUnset(target, false);
                      if (unset != null) {
                        throw new RuntimeException("Property '" + unset + "' has no valid value");
                      }
                  """
                : "",
            "$unsetChecks",
            hasWriteCheck ? unsetChecks(m) : "");
  }

  private static String writeBody(final Model m) {
    final var write = new StringBuilder();
    int i = 0;
    for (final var p : m.properties()) {
      final var value =
          switch (p.type()) {
            case LONG, INT, BOXED_LONG, BOXED_INT, REQUIRED_LONG, REQUIRED_INT ->
                "    n += w.writeInteger($value);\n";
            case BOOLEAN, BOXED_BOOLEAN -> "    n += w.writeBoolean($value);\n";
            case STRING -> "    n += w.writeString($value);\n";
            case JAVA_STRING -> "    n += w.writeString($value);\n";
            case BINARY -> "    n += w.writeBinary($value);\n";
            case RAW -> "    n += w.writeRaw(Decoding.raw($value, $key));\n";
            case DOCUMENT -> "    n += w.writeBinary(Decoding.document($value));\n";
            case ENUM -> "    n += w.writeString(ENUM_NAMES_$i[$value.ordinal()]);\n";
            case LIST -> "$list";
            case NESTED ->
                p.pojo()
                    ? "    n += $typeCodec.INSTANCE.write(w, $value);\n"
                    : "    n += $value.write(w);\n";
          };
      final var list = p.type() == Type.LIST ? writeList("v." + p.field(), p.listElement(), 0) : "";
      write.append(
          fill(
              p,
              "    n += w.writeString(KEY_$i);\n" + value,
              "$i",
              i,
              "$value",
              p.value("v"),
              "$list",
              list.indent(4)));
      i++;
    }
    if (m.unknownField() != null) {
      write.append(
          fill(
              """
                  if (!v.$field.isEmpty()) {
                    n += w.writeRaw(v.$field.buffer(), 0, v.$field.length());
                  }
              """,
              "$field",
              m.unknownField()));
    }
    return write.toString();
  }

  private static String lengthBody(final Model m) {
    final var length = new StringBuilder();
    int i = 0;
    for (final var p : m.properties()) {
      final var value =
          switch (p.type()) {
            case LONG, INT, BOXED_LONG, BOXED_INT, REQUIRED_LONG, REQUIRED_INT ->
                "    n += MsgPackWriter.getEncodedLongValueLength($value);\n";
            case BOOLEAN, BOXED_BOOLEAN ->
                "    n += MsgPackWriter.getEncodedBooleanValueLength();\n";
            case STRING -> "    n += MsgPackWriter.getEncodedStringLength($value.capacity());\n";
            case JAVA_STRING -> "    n += MsgPackWriter.getEncodedStringLength($value);\n";
            case BINARY ->
                "    n += MsgPackWriter.getEncodedBinaryValueLength($value.capacity());\n";
            case RAW -> "    n += Decoding.raw($value, $key).capacity();\n";
            case DOCUMENT ->
                "    n += MsgPackWriter.getEncodedBinaryValueLength(Decoding.document($value).capacity());\n";
            case ENUM ->
                "    n += MsgPackWriter.getEncodedStringLength(ENUM_NAMES_$i[$value.ordinal()].capacity());\n";
            case LIST -> "$list";
            case NESTED ->
                p.pojo()
                    ? "    n += $typeCodec.INSTANCE.getLength($value);\n"
                    : "    n += $value.getEncodedLength();\n";
          };
      final var list =
          p.type() == Type.LIST ? listLength("v." + p.field(), p.listElement(), 0) : "";
      length.append(
          fill(
              p,
              "    n += MsgPackWriter.getEncodedStringLength(KEY_$i.capacity());\n" + value,
              "$i",
              i,
              "$value",
              p.value("v"),
              "$list",
              list.indent(4)));
      i++;
    }
    if (m.unknownField() != null) {
      length.append(fill("    n += v.$field.length();\n", "$field", m.unknownField()));
    }
    return length.toString();
  }

  private static String readCases(final Model m) {
    final var cases = new StringBuilder();
    int i = 0;
    for (final var p : m.properties()) {
      final var statement =
          switch (p.type()) {
            case LONG, BOXED_LONG -> "target.$field = r.readInteger();";
            case INT, BOXED_INT -> "target.$field = r.readInt();";
            case BOOLEAN, BOXED_BOOLEAN -> "target.$field = r.readBoolean();";
            case REQUIRED_LONG -> "target.$field.set(r.readInteger());";
            case REQUIRED_INT -> "target.$field.set(r.readInt());";
            case STRING -> readBuffer(p, true, "readString");
            case JAVA_STRING -> "target.$field = r.readStringUtf8();";
            case RAW -> readBuffer(p, true, "readRaw");
            case BINARY -> readBuffer(p, true, "readBinary");
            case DOCUMENT -> readBuffer(p, false, "readDocument");
            case ENUM ->
                "target.$field = Decoding.readEnum(r, $type.class, ENUM_NAMES_$i, ENUM_VALUES_$i);";
            case LIST ->
                """
                {
                          target.$field.clear();
                $list\
                        }\
                """;
            case NESTED ->
                p.pojo() ? "$typeCodec.INSTANCE.read(r, target.$field);" : "target.$field.read(r);";
          };
      final var list =
          p.type() == Type.LIST ? readList("target." + p.field(), p.listElement(), 0) : "";
      cases.append(
          fill(p, "        case $i -> " + statement + "\n", "$i", i, "$list", list.indent(10)));
      i++;
    }
    cases.append(
        m.unknownField() != null
            ? fill(
                """
                        default -> {
                          r.skipValue();
                          target.$field.append(r.getBuffer(), entryStart, r.getOffset() - entryStart);
                        }
                """,
                "$field",
                m.unknownField())
            : "        default -> r.skipValue();\n");
    return cases.toString();
  }

  /**
   * Reads a buffer property: the reader returns the value, or wraps the target it is given, while
   * {@link Decoding} takes the reader as its first argument.
   */
  private static String readBuffer(final Property p, final boolean viaReader, final String method) {
    if (p.presence() == Presence.HOLDER) {
      return "target.$field.%s(r);".formatted(method);
    }
    if (viaReader) {
      return p.inPlace()
          ? "r.%s(target.$field);".formatted(method)
          : "target.$field = r.%s();".formatted(method);
    }
    return p.inPlace()
        ? "Decoding.%s(r, target.$field);".formatted(method)
        : "target.$field = Decoding.%s(r);".formatted(method);
  }

  /**
   * The check of the properties that can be unset, in the order of declaration, with the messages
   * of {@code ObjectValue}: one for writing, one for the length, and the one used after reading.
   */
  private static String unsetChecks(final Model m) {
    final var checks = new StringBuilder();
    for (final var p : m.properties()) {
      if (p.checkedOnWrite()) {
        final var unset = p.canBeUnset() ? p.unset("v") : fill(p, "write && v.$field == null");
        checks.append(
            fill(
                p,
                """
                    if ($unset) {
                      return $key;
                    }
                """,
                "$unset",
                unset));
      }
    }
    return fill(
        """
          private static final String UNSET_ON_WRITE =
              "Expected a value or default value to be set before writing, but has nothing";
          private static final String UNSET_ON_LENGTH =
              "Expected a value or default value to be specified, but has nothing";

          private static void verifyFieldsAreSet(final $pojo v, final String message) {
            final String unset = firstUnset(v, true);
            if (unset != null) {
              throw new io.camunda.zeebe.msgpack.MsgpackPropertyException(
                  new io.camunda.zeebe.msgpack.value.StringValue(unset), message);
            }
          }

          /**
           * The key of the first property without a value, or null. Non-nullable enums and strings
           * are checked only on write: they have a default unless assigned null.
           */
          private static String firstUnset(final $pojo v, final boolean write) {
        $checks\
            return null;
          }

        """,
        "$pojo",
        m.name(),
        "$checks",
        checks);
  }

  /**
   * Writes a list as an array, and each element with the code for its type. An element that is a
   * list is written by the same method one level deeper.
   */
  private static String writeList(final String list, final ListElement e, final int depth) {
    final var x = e.at(list, depth);
    final var element =
        switch (e.kind()) {
          case STRING -> fill("n += w.writeString($x);\n", "$x", x);
          case JAVA_STRING -> fill("n += w.writeString($x);\n", "$x", x);
          case LONG, INT -> fill("n += w.writeInteger($x);\n", "$x", x);
          case ITEM ->
              fill(
                  e.pojo() ? "n += $typeCodec.INSTANCE.write(w, $x);\n" : "n += $x.write(w);\n",
                  "$type",
                  e.javaType(),
                  "$x",
                  x);
          case LIST -> writeList(x, e.inner(), depth + 1);
        };
    return fill("n += w.writeArrayHeader($list.size());\n", "$list", list)
        + loop(list, depth, element);
  }

  /** The length of {@link #writeList}. */
  private static String listLength(final String list, final ListElement e, final int depth) {
    final var x = e.at(list, depth);
    final var element =
        switch (e.kind()) {
          case STRING ->
              fill("n += MsgPackWriter.getEncodedStringLength($x.capacity());\n", "$x", x);
          case JAVA_STRING -> fill("n += MsgPackWriter.getEncodedStringLength($x);\n", "$x", x);
          case LONG, INT -> fill("n += MsgPackWriter.getEncodedLongValueLength($x);\n", "$x", x);
          case ITEM ->
              fill(
                  e.pojo()
                      ? "n += $typeCodec.INSTANCE.getLength($x);\n"
                      : "n += $x.getEncodedLength();\n",
                  "$type",
                  e.javaType(),
                  "$x",
                  x);
          case LIST -> listLength(x, e.inner(), depth + 1);
        };
    return fill("n += MsgPackWriter.getEncodedArrayHeaderLength($list.size());\n", "$list", list)
        + loop(list, depth, element);
  }

  /**
   * Reads an array and adds each element to the list, which must be empty. An element that is a
   * list is a new {@code ArrayList}, read by the same method one level deeper; the locals have the
   * depth in their name ({@code n0}, {@code i0}, {@code e0}, ...), so the levels do not clash.
   */
  private static String readList(final String list, final ListElement e, final int depth) {
    final var x = "e" + depth;
    final var element =
        switch (e.kind()) {
          case STRING -> fill("$list.add(r.readString());\n", "$list", list);
          case JAVA_STRING -> fill("$list.add(r.readStringUtf8());\n", "$list", list);
          case LONG -> fill("$list.$add(r.readInteger());\n", "$list", list, "$add", e.add());
          case INT -> fill("$list.$add(r.readInt());\n", "$list", list, "$add", e.add());
          case ITEM ->
              fill(
                  """
                  final $type $x = new $type();
                  // the contract is a reset before every read, also for list items
                  $x.reset();
                  $read;
                  $list.add($x);
                  """,
                  "$type",
                  e.javaType(),
                  "$x",
                  x,
                  "$read",
                  fill(
                      e.pojo() ? "$typeCodec.INSTANCE.read(r, $x)" : "$x.read(r)",
                      "$type",
                      e.javaType(),
                      "$x",
                      x),
                  "$list",
                  list);
          case LIST ->
              fill(
                  """
                  final $type $x = new java.util.ArrayList<>();
                  $read\
                  $list.add($x);
                  """,
                  "$type",
                  e.javaType(),
                  "$x",
                  x,
                  "$read",
                  readList(x, e.inner(), depth + 1),
                  "$list",
                  list);
        };
    return fill(
        """
        final int $n = r.readArrayHeader();
        for (int $i = 0; $i < $n; $i++) {
        $element\
        }
        """,
        "$n",
        "n" + depth,
        "$i",
        "i" + depth,
        "$element",
        element.indent(2));
  }

  private static String constants(final Model m) {
    final var s = new StringBuilder();
    int i = 0;
    for (final var p : m.properties()) {
      s.append(
          fill(
              p,
              "  private static final DirectBuffer KEY_$i = BufferUtil.wrapString($key);\n",
              "$i",
              i));
      i++;
    }
    final var keys = IntStream.range(0, i).mapToObj(k -> "KEY_" + k);
    s.append(
        fill(
            "  private static final DirectBuffer[] KEYS = {$keys};\n",
            "$keys",
            keys.collect(Collectors.joining(", "))));
    i = 0;
    for (final var p : m.properties()) {
      if (p.type() == Type.ENUM) {
        s.append(
            fill(
                p,
                """
                  private static final $type[] ENUM_VALUES_$i = $type.values();
                  private static final DirectBuffer[] ENUM_NAMES_$i =
                      new DirectBuffer[ENUM_VALUES_$i.length];

                  static {
                    for (int i = 0; i < ENUM_VALUES_$i.length; i++) {
                      ENUM_NAMES_$i[i] = BufferUtil.wrapString(ENUM_VALUES_$i[i].name());
                    }
                  }
                """,
                "$i",
                i));
      }
      i++;
    }
    return s.toString();
  }
}
