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

/** Generates the {@code <Pojo>Ops} class of a {@link Model}. */
final class OpsRenderer {

  private OpsRenderer() {}

  static String ops(final Model m) {
    final var reset = new StringBuilder();
    for (final var p : m.properties()) {
      reset.append(fill(p, resetStatement(p), "$pojo", m.name()));
    }
    if (m.unknownField() != null) {
      reset.append(fill("    target.$field.clear();\n", "$field", m.unknownField()));
    }
    return HEADER
        + fill(
            """
            package $pkg;

            import io.camunda.zeebe.msgpack.pojo.Decoding;
            import io.camunda.zeebe.msgpack.pojo.MsgpackOps;
            import io.camunda.zeebe.msgpack.value.BinaryValue;
            import io.camunda.zeebe.msgpack.value.PackedValue;
            import io.camunda.zeebe.msgpack.value.StringValue;
            import io.camunda.zeebe.util.buffer.BufferUtil;

            /** Generated and stateless. The operations on {@link $pojo} besides reading and writing. */
            public final class $pojoOps implements MsgpackOps<$pojo> {
              public static final $pojoOps INSTANCE = new $pojoOps();

              private static final $pojo DEFAULTS = new $pojo();

              private $pojoOps() {}

              /** Restores the field initializers. */
              @Override
              public void reset(final $pojo target) {
            $reset\
              }

            $copy\
            $equals\
            $hashCode\
            $toString\
            }
            """,
            "$pkg",
            m.pkg(),
            "$pojoOps",
            m.name() + "Ops",
            "$pojo",
            m.typeName(),
            "$reset",
            reset,
            "$copy",
            copy(m),
            "$equals",
            equalsMethod(m),
            "$hashCode",
            hashCodeMethod(m),
            "$toString",
            toStringMethod(m));
  }

  /** The statements of {@code reset} that restore the initializer of a property. */
  private static String resetStatement(final Property p) {
    if (p.presence() == Presence.HOLDER) {
      return "    target.$field.reset();\n";
    }
    if (p.presence() == Presence.NULLABLE) {
      return """
            MsgpackOps.requireUnset(DEFAULTS.$field, "$field", "$pojo");
            target.$field = null;
        """;
    }
    return switch (p.type()) {
      // checked on every reset: an exception in the static initializer would fail with
      // NoClassDefFoundError on every later call
      case LIST -> {
        final var e = p.listElement();
        if (e.kind() == ListElement.Kind.ITEM || e.kind() == ListElement.Kind.LIST) {
          yield """
                MsgpackOps.requireEmpty(DEFAULTS.$field, "$field", "$pojo");
                target.$field.clear();
            """;
        }
        yield fill(
            """
                target.$field.clear();
                for (int i0 = 0; i0 < DEFAULTS.$field.size(); i0++) {
                  target.$field.$add(DEFAULTS.$field.$get(i0));
                }
            """,
            "$add",
            e.add(),
            "$get",
            e.get());
      }
      case NESTED -> "    target.$field.reset();\n";
      case STRING, BINARY, RAW, RAW_MAP, DOCUMENT, JAVA_STRING, ENUM, VALUE ->
          p.inPlace()
              ? "    target.$field.wrap(DEFAULTS.$field);\n"
              : "    target.$field = MsgpackOps.requireDefault(DEFAULTS.$field, \"$field\", \"$pojo\");\n";
      default -> "    target.$field = DEFAULTS.$field;\n";
    };
  }

  private static String copyNested(
      final PojoKind kind, final String type, final String source, final String target) {
    return switch (kind) {
      case BUFFER_VALUE -> "%s.copyFrom(%s)".formatted(target, source);
      case PLAIN -> "%sOps.INSTANCE.copy(%s, %s)".formatted(type, source, target);
      case NONE -> "Decoding.copyValue(%s, %s)".formatted(source, target);
    };
  }

  /** Generates {@code copy(source, target)}. */
  private static String copy(final Model m) {
    final var body = new StringBuilder();
    for (final var p : m.properties()) {
      final var statements =
          switch (p.type()) {
            case LONG,
                INT,
                BOOLEAN,
                BOXED_BOOLEAN,
                BOXED_LONG,
                BOXED_INT,
                JAVA_STRING,
                ENUM,
                VALUE ->
                "    target.$field = source.$field;\n";
            case REQUIRED_LONG, REQUIRED_INT, STRING, BINARY, RAW, RAW_MAP, DOCUMENT -> {
              if (p.presence() == Presence.HOLDER) {
                yield "    target.$field.copyFrom(source.$field);\n";
              }
              yield p.inPlace()
                  ? "    Decoding.copyInto(source.$field, target.$field);\n"
                  : "    target.$field = Decoding.copy(source.$field);\n";
            }
            case LIST -> "    target.$field.clear();\n$list";
            case NESTED ->
                "    "
                    + copyNested(p.pojoKind(), "$type", "source.$field", "target.$field")
                    + ";\n";
          };
      final var list =
          p.type() == Type.LIST
              ? copyList("source." + p.field(), "target." + p.field(), p.listElement(), 0)
              : "";
      body.append(fill(p, statements, "$list", list.indent(4)));
    }
    if (m.unknownField() != null) {
      body.append(fill("    target.$field.copyFrom(source.$field);\n", "$field", m.unknownField()));
    }
    return fill(
        """
          /** Deep copy of the stored properties, see {@link MsgpackOps#copy}. */
          @Override
          public void copy(final $pojo source, final $pojo target) {
            if (source == target) {
              return;
            }
        $body\
          }

        """,
        "$pojo",
        m.typeName(),
        "$body",
        body);
  }

  /** Generates {@code equals(a, b)}. */
  private static String equalsMethod(final Model m) {
    final var body = new StringBuilder();
    for (final var p : m.properties()) {
      final var differs =
          switch (p.type()) {
            case LONG, INT, BOOLEAN, ENUM -> "a.$field != b.$field";
            case BOXED_BOOLEAN, BOXED_LONG, BOXED_INT, JAVA_STRING, VALUE ->
                "!java.util.Objects.equals(a.$field, b.$field)";
            case REQUIRED_LONG, REQUIRED_INT -> "a.$field.get() != b.$field.get()";
            case STRING, BINARY, RAW, RAW_MAP, DOCUMENT ->
                "!BufferUtil.contentsEqual(%s, %s)".formatted(p.value("a"), p.value("b"));
            case NESTED ->
                p.pojo()
                    ? "!$typeOps.INSTANCE.equals(a.$field, b.$field)"
                    : "!a.$field.equals(b.$field)";
            case LIST -> null;
          };
      if (p.canBeUnset()) {
        body.append(
            fill(
                p,
                """
                    if ($unsetA || $unsetB) {
                      throw Decoding.unset($key);
                    }
                """,
                "$unsetA",
                p.unset("a"),
                "$unsetB",
                p.unset("b")));
      }
      final var template =
          """
              if ($differs) {
                return false;
              }
          """;
      final var statements = differs != null ? fill(template, "$differs", differs) : "$list";
      final var list =
          p.type() == Type.LIST
              ? equalLists("a." + p.field(), "b." + p.field(), p.listElement(), 0)
              : "";
      body.append(fill(p, statements, "$list", list.indent(4)));
    }
    if (m.unknownField() != null) {
      body.append(
          fill(
              """
                  if (!a.$field.equals(b.$field)) {
                    return false;
                  }
              """,
              "$field",
              m.unknownField()));
    }
    return fill(
        """
          /** Equality of the stored properties, see {@link MsgpackOps#equals}. */
          @Override
          public boolean equals(final $pojo a, final $pojo b) {
            if (a == b) {
              return true;
            }
            if (a == null || b == null) {
              return false;
            }
        $body\
            return true;
          }

        """,
        "$pojo",
        m.typeName(),
        "$body",
        body);
  }

  /** Generates {@code toString(value)} and {@code appendTo(builder, value)}. */
  private static String toStringMethod(final Model m) {
    final var body = new StringBuilder();
    for (final var p : m.properties()) {
      final var value =
          p.sanitized()
              ? """
                    sb.append("\\"***\\"");
                """
              : switch (p.type()) {
                case LONG,
                    INT,
                    BOOLEAN,
                    BOXED_BOOLEAN,
                    BOXED_LONG,
                    BOXED_INT,
                    REQUIRED_LONG,
                    REQUIRED_INT ->
                    "    sb.append($value);\n";
                case STRING, JAVA_STRING -> "    StringValue.writeJSON(sb, $value);\n";
                case BINARY, DOCUMENT -> "    BinaryValue.writeJSON(sb, $value);\n";
                case RAW, RAW_MAP -> "    PackedValue.writeJSON(sb, $value);\n";
                case ENUM, VALUE ->
                    "    StringValue.writeJSON(sb, java.util.Objects.toString(v.$field, null));\n";
                case NESTED ->
                    p.pojo()
                        ? "    $typeOps.INSTANCE.appendTo(sb, v.$field);\n"
                        : "    v.$field.writeJSON(sb);\n";
                case LIST -> "$list";
              };
      // the comma goes with the property, so a property that is left out leaves none behind
      var statements =
          """
              if (sb.length() > start) {
                sb.append(',');
              }
              sb.append("\\"").append($key).append("\\":");
          """
              + value;
      final var list =
          p.type() == Type.LIST ? appendList("v." + p.field(), p.listElement(), 0) : "";
      statements = fill(p, statements, "$value", p.value("v"), "$list", list.indent(4));
      if (p.canBeUnset()) {
        statements =
            fill("    if ($set) {\n", "$set", p.isSet("v")) + statements.indent(2) + "    }\n";
      }
      body.append(statements);
    }
    if (m.unknownField() != null) {
      body.append(fill("    v.$field.appendJson(sb, start);\n", "$field", m.unknownField()));
    }
    return fill(
        """
          /** JSON of the stored properties, see {@link MsgpackOps#toString}. */
          @Override
          public java.lang.String toString(final $pojo v) {
            final java.lang.StringBuilder sb = new java.lang.StringBuilder();
            appendTo(sb, v);
            return sb.toString();
          }

          /** Appends {@link #toString} to a builder, for the string of a nested value. */
          public void appendTo(final java.lang.StringBuilder sb, final $pojo v) {
            sb.append('{');
            final int start = sb.length();
        $body\
            sb.append('}');
          }

        """,
        "$pojo",
        m.typeName(),
        "$body",
        body);
  }

  /** Generates {@code hashCode(value)}. */
  private static String hashCodeMethod(final Model m) {
    final var body = new StringBuilder();
    for (final var p : m.properties()) {
      final var hash =
          switch (p.type()) {
            case LONG -> "java.lang.Long.hashCode(v.$field)";
            case INT -> "v.$field";
            case BOOLEAN -> "java.lang.Boolean.hashCode(v.$field)";
            case REQUIRED_LONG ->
                "(v.$field.isSet() ? java.lang.Long.hashCode(v.$field.get()) : -1)";
            case REQUIRED_INT -> "(v.$field.isSet() ? v.$field.get() : -1)";
            case BOXED_BOOLEAN, BOXED_LONG, BOXED_INT, JAVA_STRING, ENUM, VALUE ->
                "java.util.Objects.hashCode(v.$field)";
            case STRING, BINARY, RAW, RAW_MAP, DOCUMENT ->
                p.presence() == Presence.HOLDER
                    ? "(v.$field.isSet() ? BufferUtil.contentsHash(v.$field.get()) : -1)"
                    : "BufferUtil.contentsHash(v.$field)";
            // the hash code of a BaseValue is not consistent with its equals (it includes whether
            // a property was set and the recycled ones), so it is not used: equal values must hash
            // alike
            case NESTED -> p.pojo() ? "$typeOps.INSTANCE.hashCode(v.$field)" : null;
            case LIST -> null;
          };
      final var statements =
          hash != null ? fill("    h = 31 * h + $hash;\n", "$hash", hash) : "$list";
      final var list = p.type() == Type.LIST ? hashList("v." + p.field(), p.listElement(), 0) : "";
      body.append(fill(p, statements, "$list", list.indent(4)));
    }
    if (m.unknownField() != null) {
      body.append(fill("    h = 31 * h + v.$field.hashCode();\n", "$field", m.unknownField()));
    }
    return fill(
        """
          /** Hash code of the stored properties, see {@link MsgpackOps#hashCode}. */
          @Override
          public int hashCode(final $pojo v) {
            int h = 1;
        $body\
            return h;
          }

        """,
        "$pojo",
        m.typeName(),
        "$body",
        body);
  }

  /**
   * Copies each element of the list {@code source} into the empty list {@code target}: a buffer as
   * a copy of its bytes, an item as a new item, and a list as a new {@code ArrayList} that the same
   * method fills one level deeper.
   */
  private static String copyList(
      final String source, final String target, final ListElement e, final int depth) {
    final var x = e.at(source, depth);
    final var y = "e" + depth;
    final var element =
        switch (e.kind()) {
          case STRING -> fill("$target.add(Decoding.copy($x));\n", "$target", target, "$x", x);
          case JAVA_STRING, LONG, INT ->
              fill("$target.$add($x);\n", "$target", target, "$add", e.add(), "$x", x);
          case ITEM ->
              fill(
                  """
                  final $type $y = new $type();
                  $copy;
                  $target.add($y);
                  """,
                  "$type",
                  e.javaType(),
                  "$y",
                  y,
                  "$copy",
                  copyNested(e.pojoKind(), e.javaType(), x, y),
                  "$target",
                  target);
          case LIST ->
              fill(
                  """
                  final $type $y = new java.util.ArrayList<>();
                  $copy\
                  $target.add($y);
                  """,
                  "$type",
                  e.javaType(),
                  "$y",
                  y,
                  "$copy",
                  copyList(x, y, e.inner(), depth + 1),
                  "$target",
                  target);
        };
    return loop(source, depth, element);
  }

  /**
   * Returns false if the lists differ: in size, or in an element, which a list compares by the same
   * method one level deeper.
   */
  private static String equalLists(
      final String a, final String b, final ListElement e, final int depth) {
    final var x = e.at(a, depth);
    final var y = e.at(b, depth);
    final var differs =
        switch (e.kind()) {
          case STRING -> "!BufferUtil.contentsEqual($x, $y)";
          case JAVA_STRING, LONG, INT -> e.unboxed() ? "$x != $y" : "!$x.equals($y)";
          // equals() of a list would call equals() of the items, which a POJO need not implement
          case ITEM -> e.pojo() ? "!$typeOps.INSTANCE.equals($x, $y)" : "!$x.equals($y)";
          case LIST -> null;
        };
    final var element =
        differs == null
            ? equalLists(x, y, e.inner(), depth + 1)
            : fill(
                fill(
                    """
                    if ($differs) {
                      return false;
                    }
                    """,
                    "$differs",
                    differs),
                "$type",
                e.javaType(),
                "$x",
                x,
                "$y",
                y);
    return fill(
            """
            if ($a.size() != $b.size()) {
              return false;
            }
            """,
            "$a",
            a,
            "$b",
            b)
        + loop(a, depth, element);
  }

  /**
   * Adds the size and the hash code of each element of a list to {@code h}; a list element adds its
   * own by the same method one level deeper.
   */
  private static String hashList(final String list, final ListElement e, final int depth) {
    final var x = e.at(list, depth);
    final var element =
        switch (e.kind()) {
          case STRING -> fill("h = 31 * h + BufferUtil.contentsHash($x);\n", "$x", x);
          case JAVA_STRING -> fill("h = 31 * h + $x.hashCode();\n", "$x", x);
          case LONG -> fill("h = 31 * h + java.lang.Long.hashCode($x);\n", "$x", x);
          case INT -> fill("h = 31 * h + java.lang.Integer.hashCode($x);\n", "$x", x);
          // nothing for a BaseValue, as its hash code is not used, see hashCodeMethod
          case ITEM ->
              e.pojo()
                  ? fill(
                      "h = 31 * h + $typeOps.INSTANCE.hashCode($x);\n",
                      "$type",
                      e.javaType(),
                      "$x",
                      x)
                  : "";
          case LIST -> hashList(x, e.inner(), depth + 1);
        };
    final var size = fill("h = 31 * h + $list.size();\n", "$list", list);
    return element.isEmpty() ? size : size + loop(list, depth, element);
  }

  /** Appends a list as a JSON array, and a list element by the same method one level deeper. */
  private static String appendList(final String list, final ListElement e, final int depth) {
    final var x = e.at(list, depth);
    final var element =
        switch (e.kind()) {
          case STRING, JAVA_STRING -> fill("StringValue.writeJSON(sb, $x);\n", "$x", x);
          case LONG, INT -> fill("sb.append($x);\n", "$x", x);
          case ITEM ->
              fill(
                  e.pojo() ? "$typeOps.INSTANCE.appendTo(sb, $x);\n" : "$x.writeJSON(sb);\n",
                  "$type",
                  e.javaType(),
                  "$x",
                  x);
          case LIST -> appendList(x, e.inner(), depth + 1);
        };
    final var body =
        fill(
            """
            if ($i > 0) {
              sb.append(',');
            }
            $element\
            """,
            "$i",
            "i" + depth,
            "$element",
            element);
    return "sb.append('[');\n" + loop(list, depth, body) + "sb.append(']');\n";
  }
}
