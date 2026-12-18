/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value;

import io.camunda.zeebe.protocol.impl.record.value.RecordGoldenFilesTest.PropertySchema;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Extracts implementation-independent logical record schemas from handwritten Java record sources
 * by reusing the legacy regex-based property parser.
 */
final class LegacyRecordSchemaExtractor {

  static final String UNKEYED_FIELD_PREFIX = "field:";

  // Templates for patterns that require the record/field name to be injected
  private static final String RECORD_COMPONENTS_TEMPLATE =
      "record\\s+%s\\s*\\(((?:[^()]|\\([^()]*\\))*)\\)";
  private static final String NULL_CHECK_TEMPLATE = "if\\s*\\(\\s*%s\\s*==\\s*null\\s*\\)";

  // FIELD_DECLARATION_PATTERN matches declarations such as:
  //     private final List<String> names = new ArrayList<>();
  //     private final int count;
  //     private final SomeType<?>[] values = new SomeType[0];
  //     private final @Nullable Map<String, Integer> map;
  private static final Pattern FIELD_DECLARATION_PATTERN =
      Pattern.compile(
          "private\\s+final\\s+([\\w<>,?\\s.\\[\\]@]+?)\\s+(\\w+)\\s*(=\\s*[^;]+)?;",
          Pattern.DOTALL);

  // PROPERTY_CTOR_PATTERN matches constructor expressions such as:
  //     new StringProperty("name")
  //     new LongProperty(initialValues, 0)
  //     new StringProperty("password", "").sanitized()
  private static final Pattern PROPERTY_CTOR_PATTERN =
      Pattern.compile(
          "new\\s+([\\w.]+Property)(?:\\s*<[^>]*>)?\\s*\\((.*?)\\)(?:\\.\\w+\\([^)]*\\))*",
          Pattern.DOTALL);

  // Pattern to match individual top-level constructor arguments. It matches quoted strings,
  // simple angle-bracket generics, single-level parenthesis groups, or other tokens, each
  // followed by an optional comma or end of input. This allows counting top-level args.
  private static final Pattern CTOR_ARG_PATTERN =
      Pattern.compile(
          "\\s*(?:\"(?:\\\\.|[^\"])*\"|'(?:\\\\.|[^'])*'|<[^<>]*>|\\([^()]*\\)|[^,'\"()<>]+)\\s*(?:,|$)",
          Pattern.DOTALL);

  // Templates and patterns to resolve the serialized key of a property, which may be given as
  //     "name"
  //     new StringValue("name")
  //     NAME_KEY, declared in the same class or statically imported from another one, where
  //     NAME_KEY itself is again one of the above
  private static final String KEY_CONSTANT_TEMPLATE = "static\\s+final\\s+\\w+\\s+%s\\s*=([^;]+);";
  private static final String CONSTRUCTOR_ASSIGNMENT_TEMPLATE =
      "(?<![\\w.])(?:this\\.)?%s\\s*(=\\s*new\\s+[\\w.]+Property[^;]*);";
  private static final String KEY_STATIC_IMPORT_TEMPLATE =
      "import\\s+static\\s+(?:\\w+\\.)*(\\w+)\\.%s\\s*;";
  private static final Pattern STRING_LITERAL_PATTERN =
      Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"");
  private static final Pattern STRING_VALUE_PATTERN =
      Pattern.compile("new\\s+StringValue\\s*\\((.*)\\)", Pattern.DOTALL);
  private static final Pattern CONSTANT_REFERENCE_PATTERN =
      Pattern.compile("(?:(\\w+)\\.)?([A-Za-z_]\\w*)");
  private static final Pattern JSON_PROPERTY_PATTERN =
      Pattern.compile("@JsonProperty\\s*\\(\\s*\"((?:\\\\.|[^\"\\\\])*)\"\\s*\\)");
  private static final Pattern ANNOTATION_PATTERN =
      Pattern.compile("@[\\w.]+(?:\\s*\\([^)]*\\))?\\s*");
  private static final Pattern NESTED_CLASS_PATTERN =
      Pattern.compile(
          "(?:public|private|protected)?\\s*static\\s+(?:final\\s+)?class\\s+([A-Za-z_]\\w*)\\b[^{]*\\{");

  private LegacyRecordSchemaExtractor() {}

  /**
   * @param classSources looks up the content of another record class by its simple name, to resolve
   *     key constants imported from it; returns null if unknown
   */
  static Map<String, PropertySchema> extractSchema(
      final String javaSource,
      final String recordName,
      final Function<String, String> classSources) {
    final var schema = new LinkedHashMap<String, PropertySchema>();
    parseRecordComponents(javaSource, recordName, schema);
    parseFieldDeclarations(javaSource, recordName, classSources, schema);
    return Collections.unmodifiableMap(schema);
  }

  private static void parseRecordComponents(
      final String src, final String name, final Map<String, PropertySchema> schema) {
    final var pattern =
        Pattern.compile(
            String.format(RECORD_COMPONENTS_TEMPLATE, Pattern.quote(name)), Pattern.DOTALL);
    final var matcher = pattern.matcher(src);

    if (matcher.find()) {
      for (final String part : matcher.group(1).split(",")) {
        final var jsonPropMatcher = JSON_PROPERTY_PATTERN.matcher(part);
        final var jsonKey = jsonPropMatcher.find() ? jsonPropMatcher.group(1) : null;
        final var cleaned =
            ANNOTATION_PATTERN.matcher(part).replaceAll("").replaceAll("\\s+", " ").trim();
        final var lastSpace = cleaned.lastIndexOf(' ');
        if (lastSpace > 0) {
          final var fieldType = cleaned.substring(0, lastSpace).trim();
          final var fieldName = cleaned.substring(lastSpace + 1).trim();
          final var hasDefault =
              hasDefaultFor(src, fieldName) || containsFieldInitializer(src, fieldName);
          final var key = jsonKey != null ? jsonKey : UNKEYED_FIELD_PREFIX + fieldName;
          putUnique(schema, key, new PropertySchema(normalizeType(fieldType), hasDefault), name);
        }
      }
    }
  }

  private static void parseFieldDeclarations(
      final String src,
      final String recordName,
      final Function<String, String> classSources,
      final Map<String, PropertySchema> schema) {

    final var nestedScopes = findNestedClassScopes(src);
    final var matcher = FIELD_DECLARATION_PATTERN.matcher(src);
    while (matcher.find()) {
      final var type = matcher.group(1).trim();
      final var name = matcher.group(2).trim();
      final var initGroup = matcher.group(3);

      final var hasInit = initGroup != null;
      final var initializer = hasInit ? initGroup : constructorAssignment(src, name);
      final var isProperty = isPropertyInitializer(initializer);
      final var hasDefault =
          isProperty ? initializerImpliesDefault(initializer) : hasInit || hasDefaultFor(src, name);

      final var scopePrefix = scopePrefixAt(nestedScopes, matcher.start());
      final var key =
          isProperty
              ? scopePrefix + extractKey(initializer, name, recordName, src, classSources)
              : scopePrefix + UNKEYED_FIELD_PREFIX + name;

      putUnique(schema, key, new PropertySchema(normalizeType(type), hasDefault), recordName);
    }
  }

  private static void putUnique(
      final Map<String, PropertySchema> schema,
      final String key,
      final PropertySchema value,
      final String recordName) {
    final var previous = schema.putIfAbsent(key, value);
    if (previous != null) {
      throw new IllegalStateException(
          "Duplicate schema key '%s' in %s (existing: %s, duplicate: %s)"
              .formatted(key, recordName, previous, value));
    }
  }

  private static List<Scope> findNestedClassScopes(final String src) {
    final var scopes = new ArrayList<Scope>();
    final var matcher = NESTED_CLASS_PATTERN.matcher(src);
    while (matcher.find()) {
      final var start = matcher.end() - 1;
      var depth = 0;
      var end = src.length();
      for (int i = start; i < src.length(); i++) {
        final char c = src.charAt(i);
        if (c == '{') {
          depth++;
        } else if (c == '}') {
          depth--;
          if (depth == 0) {
            end = i;
            break;
          }
        }
      }
      scopes.add(new Scope(start, end, matcher.group(1)));
    }
    return scopes;
  }

  private static String scopePrefixAt(final List<Scope> scopes, final int position) {
    final var sb = new StringBuilder();
    for (final var scope : scopes) {
      if (position > scope.start() && position < scope.end()) {
        sb.append(scope.name()).append('.');
      }
    }
    return sb.toString();
  }

  static String normalizeType(final String rawType) {
    final var cleaned =
        ANNOTATION_PATTERN.matcher(rawType).replaceAll("").replaceAll("\\s+", " ").trim();
    final var genericStart = cleaned.indexOf('<');
    final var outer =
        simpleTypeName(genericStart >= 0 ? cleaned.substring(0, genericStart).trim() : cleaned);
    final var typeArgs =
        genericStart >= 0 && cleaned.endsWith(">")
            ? cleaned.substring(genericStart + 1, cleaned.length() - 1).trim()
            : null;

    return switch (outer) {
      case "LongProperty", "long" -> "long";
      case "IntegerProperty", "int" -> "int";
      case "BooleanProperty", "boolean" -> "boolean";
      case "StringProperty", "String" -> "string";
      case "BinaryProperty" -> "binary";
      case "DocumentProperty" -> "document";
      case "PackedProperty" -> "raw";
      case "AuthInfoProperty" -> "object<AuthInfo>";
      case "EnumProperty" -> typeArgs != null ? "enum<" + simpleTypeName(typeArgs) + ">" : outer;
      case "ObjectProperty" ->
          typeArgs != null ? "object<" + simpleTypeName(typeArgs) + ">" : outer;
      case "ArrayProperty" ->
          typeArgs != null ? "list<" + normalizeArrayElementType(typeArgs) + ">" : outer;
      case "List" -> typeArgs != null ? "list<" + normalizeType(typeArgs) + ">" : outer;
      case "Set" -> typeArgs != null ? "set<" + normalizeType(typeArgs) + ">" : outer;
      default -> cleaned;
    };
  }

  private static String normalizeArrayElementType(final String rawElementType) {
    final var cleaned = rawElementType.replaceAll("\\s+", " ").trim();
    final var genericStart = cleaned.indexOf('<');
    final var outer =
        simpleTypeName(genericStart >= 0 ? cleaned.substring(0, genericStart).trim() : cleaned);
    final var typeArgs =
        genericStart >= 0 && cleaned.endsWith(">")
            ? cleaned.substring(genericStart + 1, cleaned.length() - 1).trim()
            : null;

    return switch (outer) {
      case "StringValue" -> "string";
      case "LongValue" -> "long";
      case "IntegerValue" -> "int";
      case "BooleanValue" -> "boolean";
      case "BinaryValue" -> "binary";
      case "DocumentValue" -> "document";
      case "PackedValue" -> "raw";
      case "ArrayValue" ->
          typeArgs != null ? "list<" + normalizeArrayElementType(typeArgs) + ">" : "list";
      case "EnumValue" -> typeArgs != null ? "enum<" + simpleTypeName(typeArgs) + ">" : "enum";
      default -> "object<" + simpleTypeName(cleaned) + ">";
    };
  }

  private static String simpleTypeName(final String typeName) {
    final var trimmed = typeName.trim();
    final var lastDot = trimmed.lastIndexOf('.');
    return lastDot >= 0 ? trimmed.substring(lastDot + 1) : trimmed;
  }

  /**
   * Returns the initializer of a final field assigned in the constructor, or null if there is none.
   */
  private static String constructorAssignment(final String src, final String name) {
    final var matcher =
        Pattern.compile(
                CONSTRUCTOR_ASSIGNMENT_TEMPLATE.formatted(Pattern.quote(name)), Pattern.DOTALL)
            .matcher(src);
    return matcher.find() ? matcher.group(1) : null;
  }

  /** Returns the resolved serialized key of a property initializer, failing if unresolvable. */
  private static String extractKey(
      final String initGroup,
      final String fieldName,
      final String recordName,
      final String src,
      final Function<String, String> classSources) {
    final var rhs = initGroup.replaceFirst("^=\\s*", "").trim();
    final var matcher = PROPERTY_CTOR_PATTERN.matcher(rhs);
    if (!matcher.matches() || matcher.group(2).isBlank()) {
      throw new IllegalStateException(
          "Cannot extract serialized key for property '%s' in %s".formatted(fieldName, recordName));
    }
    final var keyExpr = firstArgument(matcher.group(2));
    final var resolved = resolveKey(keyExpr, src, classSources);
    if (resolved == null) {
      throw new IllegalStateException(
          "Cannot resolve serialized key expression '%s' for property '%s' in %s"
              .formatted(keyExpr, fieldName, recordName));
    }
    return resolved;
  }

  private static String firstArgument(final String args) {
    var depth = 0;
    var inString = false;
    for (int i = 0; i < args.length(); i++) {
      final char c = args.charAt(i);
      if (inString) {
        if (c == '\\') {
          i++;
        } else if (c == '"') {
          inString = false;
        }
      } else if (c == '"') {
        inString = true;
      } else if (c == '(') {
        depth++;
      } else if (c == ')') {
        if (depth == 0) {
          return args.substring(0, i).trim();
        }
        depth--;
      } else if (c == ',' && depth == 0) {
        return args.substring(0, i).trim();
      }
    }
    return args.trim();
  }

  /**
   * Resolves a key expression to the string it serializes to, or null if it cannot be resolved to a
   * string literal.
   */
  private static String resolveKey(
      final String expression, final String src, final Function<String, String> classSources) {
    final var expr = expression.trim();

    final var literal = STRING_LITERAL_PATTERN.matcher(expr);
    if (literal.matches()) {
      return literal.group(1);
    }

    final var stringValue = STRING_VALUE_PATTERN.matcher(expr);
    if (stringValue.matches()) {
      return resolveKey(stringValue.group(1), src, classSources);
    }

    final var reference = CONSTANT_REFERENCE_PATTERN.matcher(expr);
    if (!reference.matches()) {
      return null;
    }
    final var owner = reference.group(1);
    final var name = Pattern.quote(reference.group(2));
    final var ownerSrc = owner == null ? src : classSources.apply(owner);
    if (ownerSrc != null) {
      final var constant =
          Pattern.compile(KEY_CONSTANT_TEMPLATE.formatted(name), Pattern.DOTALL).matcher(ownerSrc);
      if (constant.find()) {
        return resolveKey(constant.group(1), ownerSrc, classSources);
      }
    }
    if (owner == null) {
      final var staticImport =
          Pattern.compile(KEY_STATIC_IMPORT_TEMPLATE.formatted(name)).matcher(src);
      if (staticImport.find()) {
        return resolveKey(staticImport.group(1) + "." + reference.group(2), src, classSources);
      }
    }
    return null;
  }

  private static boolean isPropertyInitializer(final String initGroup) {
    return initGroup != null
        && PROPERTY_CTOR_PATTERN.matcher(initGroup.replaceFirst("^=\\s*", "").trim()).matches();
  }

  private static boolean initializerImpliesDefault(final String initGroup) {
    final var rhs = initGroup.replaceFirst("^=\\s*", "").trim();
    final var matcher = PROPERTY_CTOR_PATTERN.matcher(rhs);

    if (matcher.matches()) {
      final var args = matcher.group(2);
      if (args == null || args.trim().isEmpty()) {
        return false;
      }

      final var propType = matcher.group(1);
      final var simpleType = propType.substring(propType.lastIndexOf('.') + 1);
      if ("DocumentProperty".equals(simpleType) || "AuthInfoProperty".equals(simpleType)) {
        return true;
      }

      final int requiredArgs = "EnumProperty".equals(simpleType) ? 3 : 2;
      final var argMatcher = CTOR_ARG_PATTERN.matcher(args);
      int count = 0;
      while (argMatcher.find()) {
        final var token = argMatcher.group().trim();
        if (!token.isEmpty()) {
          count++;
          if (count >= requiredArgs) {
            return true;
          }
        }
      }
      return false;
    }
    return true;
  }

  private static boolean hasDefaultFor(final String src, final String name) {
    final var assignPattern =
        Pattern.compile("this\\." + Pattern.quote(name) + "\\s*=\\s*([^;]+);", Pattern.DOTALL);
    final var matcher = assignPattern.matcher(src);
    while (matcher.find()) {
      if (!matcher.group(1).trim().equals(name)) {
        return true;
      }
    }

    if (Pattern.compile(String.format(NULL_CHECK_TEMPLATE, Pattern.quote(name)), Pattern.DOTALL)
        .matcher(src)
        .find()) {
      return true;
    }

    return src.contains("Objects.requireNonNullElse(") || src.contains("Optional.ofNullable(");
  }

  private static boolean containsFieldInitializer(final String src, final String name) {
    return Pattern.compile("\\b" + Pattern.quote(name) + "\\s*=\\s*[^;]+;", Pattern.DOTALL)
        .matcher(src)
        .find();
  }

  private record Scope(int start, int end, String name) {}
}
