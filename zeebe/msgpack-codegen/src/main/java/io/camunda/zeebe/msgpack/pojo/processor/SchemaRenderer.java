/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.processor;

import java.util.Comparator;
import java.util.stream.Collectors;

/** The stored properties, independent of field names, declaration order and Java storage types. */
final class SchemaRenderer {

  private SchemaRenderer() {}

  static String schema(final Model model) {
    return model.properties().stream()
        .sorted(Comparator.comparing(Property::key))
        .map(
            p ->
                "  %s: {\"type\": \"%s\", \"hasDefault\": %s}"
                    .formatted(Templates.stringLiteral(p.key()), type(p), !p.canBeUnset()))
        .collect(Collectors.joining(",\n", "{\n", "\n}\n"));
  }

  private static String type(final Property property) {
    return switch (property.type()) {
      case LONG, BOXED_LONG, REQUIRED_LONG -> "long";
      case INT, BOXED_INT, REQUIRED_INT -> "int";
      case BOOLEAN, BOXED_BOOLEAN -> "boolean";
      case JAVA_STRING, STRING -> "string";
      case BINARY -> "binary";
      case DOCUMENT -> "document";
      case RAW -> "raw";
      case RAW_MAP, VALUE -> "map";
      case ENUM -> "enum<" + simpleName(property.javaType()) + ">";
      case NESTED -> nestedType(property.javaType());
      case LIST -> listType(property.listElement());
    };
  }

  private static String listType(final ListElement element) {
    final var item =
        switch (element.kind()) {
          case LONG -> "long";
          case INT -> "int";
          case JAVA_STRING, STRING -> "string";
          case ITEM -> nestedType(element.javaType());
          case LIST -> listType(element.inner());
        };
    return "list<" + item + ">";
  }

  // Legacy BaseValue fields and list items can encode scalars, not just objects.
  private static String nestedType(final String type) {
    return switch (type) {
      case "io.camunda.zeebe.msgpack.value.StringValue" -> "string";
      case "io.camunda.zeebe.msgpack.value.LongValue" -> "long";
      case "io.camunda.zeebe.msgpack.value.IntegerValue" -> "int";
      case "io.camunda.zeebe.msgpack.value.BooleanValue" -> "boolean";
      case "io.camunda.zeebe.msgpack.value.BinaryValue" -> "binary";
      case "io.camunda.zeebe.msgpack.value.DocumentValue" -> "document";
      default -> "object<" + simpleName(type) + ">";
    };
  }

  private static String simpleName(final String type) {
    return type.substring(type.lastIndexOf('.') + 1);
  }
}
