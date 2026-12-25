/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.processor;

import io.camunda.zeebe.msgpack.pojo.Binary;
import io.camunda.zeebe.msgpack.pojo.Document;
import io.camunda.zeebe.msgpack.pojo.Ignore;
import io.camunda.zeebe.msgpack.pojo.Key;
import io.camunda.zeebe.msgpack.pojo.MsgpackObject;
import io.camunda.zeebe.msgpack.pojo.MsgpackValue;
import io.camunda.zeebe.msgpack.pojo.Raw;
import io.camunda.zeebe.msgpack.pojo.Sanitized;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.AnnotatedConstruct;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic.Kind;
import org.jspecify.annotations.Nullable;

/**
 * Validates a {@link MsgpackObject} class and describes its stored properties as a {@link Model}.
 */
final class ModelBuilder {

  private static final String JAVA_STRING = "java.lang.String";
  private static final String DIRECT_BUFFER = "org.agrona.DirectBuffer";
  private static final String UNSAFE_BUFFER = "org.agrona.concurrent.UnsafeBuffer";
  private static final String BUFFER_VALUE = "io.camunda.zeebe.msgpack.pojo.MsgpackBufferValue";
  private static final String LIST = "java.util.List";
  private static final String INT_ARRAY_LIST = "org.agrona.collections.IntArrayList";
  private static final String LONG_ARRAY_LIST = "org.agrona.collections.LongArrayList";
  private static final String REQUIRED_LONG = "io.camunda.zeebe.msgpack.pojo.RequiredLong";
  private static final String REQUIRED_BUFFER = "io.camunda.zeebe.msgpack.pojo.RequiredBuffer";
  private static final String REQUIRED_INT = "io.camunda.zeebe.msgpack.pojo.RequiredInt";
  private static final String NULLABLE = "org.jspecify.annotations.Nullable";
  private static final String UNKNOWN_PROPERTIES =
      "io.camunda.zeebe.msgpack.pojo.UnknownProperties";

  private final ProcessingEnvironment processingEnv;

  ModelBuilder(final ProcessingEnvironment processingEnv) {
    this.processingEnv = processingEnv;
  }

  /**
   * Validates the class and describes its stored properties. Throws an {@link
   * IllegalArgumentException} with the message of the compile error.
   */
  Model build(final TypeElement type) {
    requireTopLevel(type);
    requireInstantiable(type);
    requireSupportedSuperclass(type);
    requireRecyclable(type);
    requireNoCycle(type);
    return buildModel(type);
  }

  /** Codecs and ops are top-level classes named after the annotated class. */
  private static void requireTopLevel(final TypeElement type) {
    if (type.getNestingKind() != NestingKind.TOP_LEVEL) {
      throw new IllegalArgumentException("@MsgpackObject class must be a top-level class");
    }
  }

  /**
   * {@code <Pojo>Ops} creates the prototype {@code DEFAULTS = new <Pojo>()} in the same package.
   */
  private static void requireInstantiable(final TypeElement type) {
    final boolean hasNoArgConstructor =
        type.getEnclosedElements().stream()
            .anyMatch(
                e ->
                    e.getKind() == ElementKind.CONSTRUCTOR
                        && !e.getModifiers().contains(Modifier.PRIVATE)
                        && ((ExecutableElement) e).getParameters().isEmpty());
    if (type.getModifiers().contains(Modifier.ABSTRACT)
        || !type.getTypeParameters().isEmpty()
        || !hasNoArgConstructor) {
      throw new IllegalArgumentException(
          "@MsgpackObject class must not be abstract or generic, and needs a no-arg constructor that is not private");
    }
  }

  private void requireSupportedSuperclass(final TypeElement type) {
    final var superclass = type.getSuperclass();
    if (!isType(superclass, "java.lang.Object") && !isType(superclass, BUFFER_VALUE)) {
      throw new IllegalArgumentException(
          "@MsgpackObject class cannot extend %s: remove the superclass or extend MsgpackBufferValue directly"
              .formatted(superclass));
    }
  }

  /** Nested values form an owned tree, not a cyclic object graph. */
  private void requireNoCycle(final TypeElement root) {
    final var path = new ArrayList<TypeElement>();
    path.add(root);
    findCycle(root, root, new HashSet<>(), path);
  }

  private void findCycle(
      final TypeElement root,
      final TypeElement current,
      final Set<TypeElement> visited,
      final List<TypeElement> path) {
    for (final var next : nestedPojos(current)) {
      if (next.equals(root)) {
        throw new IllegalArgumentException(
            "@MsgpackObject classes must not contain themselves, directly or through other classes: "
                + path.stream()
                    .map(t -> t.getSimpleName().toString())
                    .collect(Collectors.joining(" -> "))
                + " -> "
                + root.getSimpleName());
      }
      if (visited.add(next)) {
        path.add(next);
        findCycle(root, next, visited, path);
        path.remove(path.size() - 1);
      }
    }
  }

  /** The {@code @MsgpackObject} classes that the stored fields hold, also as list elements. */
  private static Set<TypeElement> nestedPojos(final TypeElement type) {
    final var pojos = new LinkedHashSet<TypeElement>();
    for (final Element field : type.getEnclosedElements()) {
      if (isStored(field)) {
        collectPojos(field.asType(), pojos);
      }
    }
    return pojos;
  }

  private static void collectPojos(final TypeMirror mirror, final Set<TypeElement> pojos) {
    if (mirror.getKind() != TypeKind.DECLARED) {
      return;
    }
    final var declared = (DeclaredType) mirror;
    final var element = (TypeElement) declared.asElement();
    if (element.getAnnotation(MsgpackObject.class) != null) {
      pojos.add(element);
    }
    declared.getTypeArguments().forEach(argument -> collectPojos(argument, pojos));
  }

  private void requireRecyclable(final TypeElement type) {
    if (!isAssignable(type, "io.camunda.zeebe.msgpack.Recyclable")) {
      throw new IllegalArgumentException(
          "@MsgpackObject class must implement io.camunda.zeebe.msgpack.Recyclable, whose reset() "
              + "restores the default of every property (extend MsgpackBufferValue)");
    }
  }

  private Model buildModel(final TypeElement type) {
    final var pkg =
        processingEnv.getElementUtils().getPackageOf(type).getQualifiedName().toString();
    final var unknownProperties = type.getAnnotation(MsgpackObject.class).unknownProperties();
    final var properties = new ArrayList<Property>();
    final var keys = new HashSet<String>();
    String unknownField = null;
    for (final Element field : type.getEnclosedElements()) {
      if (!isStored(field)) {
        continue;
      }
      final var fieldName = field.getSimpleName().toString();
      if (field.getModifiers().contains(Modifier.PRIVATE)) {
        throw new IllegalArgumentException(
            "Field " + fieldName + " must not be private, or annotated with @Ignore");
      }
      if (isType(field.asType(), UNKNOWN_PROPERTIES)) {
        requireValidUnknownField(field, unknownProperties, unknownField);
        unknownField = fieldName;
      } else {
        properties.add(propertyOf(field, keys));
      }
    }
    if (properties.isEmpty()) {
      throw new IllegalArgumentException("@MsgpackObject class has no stored fields");
    }
    if (unknownProperties && unknownField == null) {
      throw new IllegalArgumentException(
          "@MsgpackObject class needs a final UnknownProperties field: it keeps the keys of a newer "
              + "version, so that writing the value back does not drop them. Use "
              + "@MsgpackObject(unknownProperties = false) to skip them instead");
    }
    return new Model(pkg, type.getSimpleName().toString(), properties, unknownField);
  }

  /** A non-static field without {@code @Ignore}, whose value is stored. */
  private static boolean isStored(final Element field) {
    return field.getKind() == ElementKind.FIELD
        && !field.getModifiers().contains(Modifier.STATIC)
        && field.getAnnotation(Ignore.class) == null;
  }

  /**
   * The one final field that keeps the entries of the keys the class does not declare, if the class
   * keeps them.
   */
  private static void requireValidUnknownField(
      final Element field, final boolean unknownProperties, final @Nullable String previous) {
    final var fieldName = field.getSimpleName();
    if (!unknownProperties) {
      throw new IllegalArgumentException(
          "Field %s: a @MsgpackObject(unknownProperties = false) class must not have an UnknownProperties field"
              .formatted(fieldName));
    }
    if (previous != null) {
      throw new IllegalArgumentException(
          "Fields %s and %s are both UnknownProperties fields".formatted(previous, fieldName));
    }
    if (!field.getModifiers().contains(Modifier.FINAL)) {
      throw new IllegalArgumentException(
          "UnknownProperties field %s must be final".formatted(fieldName));
    }
    if (!field.getAnnotationMirrors().isEmpty()
        || !field.asType().getAnnotationMirrors().isEmpty()) {
      throw new IllegalArgumentException(
          "UnknownProperties field %s must not be annotated".formatted(fieldName));
    }
  }

  /** Validates a stored field and describes it; {@code keys} collects the keys of the class. */
  private Property propertyOf(final Element field, final Set<String> keys) {
    final var fieldName = field.getSimpleName().toString();
    final var rawAnnotation = field.getAnnotation(Raw.class);
    final var raw = rawAnnotation != null;
    final var binary = field.getAnnotation(Binary.class) != null;
    final var document = field.getAnnotation(Document.class) != null;
    if (raw && binary || document && (raw || binary)) {
      throw new IllegalArgumentException(
          "Field %s: raw, binary and document cannot be combined".formatted(fieldName));
    }
    final var keyAnnotation = field.getAnnotation(Key.class);
    final var key = keyAnnotation == null ? fieldName : keyAnnotation.value();
    if (key.isEmpty()) {
      throw new IllegalArgumentException("Field %s: @Key must not be empty".formatted(fieldName));
    }
    if (hasUnpairedSurrogate(key)) {
      throw new IllegalArgumentException(
          "Field %s: @Key must not contain unpaired surrogates".formatted(fieldName));
    }
    if (!keys.add(key)) {
      throw new IllegalArgumentException(
          "Field " + fieldName + " uses the key '" + key + "' of another field");
    }
    final var mirror = field.asType();
    var kind = typeOf(mirror, fieldName);
    final var element = kind == Type.LIST ? elementOf(mirror, fieldName) : null;
    if (kind == Type.LIST && element == null) {
      throw unsupportedType(mirror, fieldName);
    }
    if (raw || binary || document) {
      if (kind != Type.STRING) {
        throw new IllegalArgumentException(
            "Field %s: raw, binary and document require a DirectBuffer, UnsafeBuffer or RequiredBuffer field"
                .formatted(fieldName));
      }
      if (rawAnnotation != null) {
        kind = rawAnnotation.map() ? Type.RAW_MAP : Type.RAW;
      } else {
        kind = binary ? Type.BINARY : Type.DOCUMENT;
      }
    }
    final var inPlace = isType(mirror, UNSAFE_BUFFER);
    final var presence = presenceOf(field, kind, inPlace);
    requireValidFinality(field, kind.container || presence == Presence.HOLDER, inPlace);
    final var sanitized = field.getAnnotation(Sanitized.class) != null;
    if (element != null && !element.unboxed()) {
      switch (element.kind()) {
        case INT -> warning(field, boxedListWarning(fieldName, "IntArrayList"));
        case LONG -> warning(field, boxedListWarning(fieldName, "LongArrayList"));
        default -> {}
      }
    }
    final var javaType = javaType(mirror, kind);
    final var pojo =
        kind == Type.NESTED
            ? pojoKind((TypeElement) ((DeclaredType) mirror).asElement())
            : PojoKind.NONE;
    return new Property(
        key, kind, fieldName, javaType, inPlace, presence, sanitized, pojo, element);
  }

  /** Unpaired surrogates are replaced by {@code ?} in UTF-8, so distinct keys could collide. */
  private static boolean hasUnpairedSurrogate(final String key) {
    for (int i = 0; i < key.length(); i++) {
      final char c = key.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= key.length() || !Character.isLowSurrogate(key.charAt(i + 1))) {
          return true;
        }
        i++;
      } else if (Character.isLowSurrogate(c)) {
        return true;
      }
    }
    return false;
  }

  /** Whether the field can be unset: {@code @Nullable} only where null is its unset state. */
  private Presence presenceOf(final Element field, final Type kind, final boolean inPlace) {
    final var fieldName = field.getSimpleName();
    final var nullable = isNullable(field);
    final var holder =
        kind == Type.REQUIRED_LONG
            || kind == Type.REQUIRED_INT
            || isType(field.asType(), REQUIRED_BUFFER);
    if (nullable && (!kind.nullable || holder)) {
      throw new IllegalArgumentException(
          ("Field %s must not be @Nullable: only a string, binary, raw, document, enum, @MsgpackValue, Boolean, "
                  + "Long or Integer field can be unset. Use Long, Integer, RequiredLong or "
                  + "RequiredInt for a long or int")
              .formatted(fieldName));
    }
    if (!nullable
        && (kind == Type.BOXED_LONG || kind == Type.BOXED_INT || kind == Type.BOXED_BOOLEAN)) {
      throw new IllegalArgumentException(
          "Field %s must be @Nullable, null is its unset state. Use %s for a default"
              .formatted(
                  fieldName,
                  kind == Type.BOXED_LONG ? "long" : kind == Type.BOXED_INT ? "int" : "boolean"));
    }
    if (nullable && inPlace) {
      throw new IllegalArgumentException(
          "Field %s must not be @Nullable: an UnsafeBuffer is final and never null"
              .formatted(fieldName));
    }
    if (nullable) {
      return Presence.NULLABLE;
    }
    return holder ? Presence.HOLDER : Presence.DEFAULT;
  }

  /**
   * Containers and {@code UnsafeBuffer}s are read into and reset in place, so they are final; the
   * other fields are replaced, so they are not.
   */
  private static void requireValidFinality(
      final Element field, final boolean container, final boolean inPlace) {
    final var fieldName = field.getSimpleName();
    final var isFinal = field.getModifiers().contains(Modifier.FINAL);
    if (!isFinal && container) {
      throw new IllegalArgumentException(
          "Field %s must be final: it is read into and reset in place".formatted(fieldName));
    }
    if (!isFinal && inPlace) {
      throw new IllegalArgumentException(
          ("Field %s must be final: an UnsafeBuffer is wrapped in place, which would modify the "
                  + "shared default. Declare it as DirectBuffer to replace it on every read")
              .formatted(fieldName));
    }
    if (isFinal && !container && !inPlace) {
      throw new IllegalArgumentException("Field " + fieldName + " must not be final");
    }
  }

  private Type typeOf(final TypeMirror mirror, final String field) {
    switch (mirror.getKind()) {
      case LONG:
        return Type.LONG;
      case INT:
        return Type.INT;
      case BOOLEAN:
        return Type.BOOLEAN;
      case DECLARED:
        final var declared = (DeclaredType) mirror;
        final var element = (TypeElement) declared.asElement();
        final var name = element.getQualifiedName().toString();
        if (name.equals(DIRECT_BUFFER)
            || name.equals(UNSAFE_BUFFER)
            || name.equals(REQUIRED_BUFFER)) {
          return Type.STRING;
        }
        if (name.equals(JAVA_STRING)) {
          return Type.JAVA_STRING;
        }
        if (name.equals(REQUIRED_LONG)) {
          return Type.REQUIRED_LONG;
        }
        if (name.equals(REQUIRED_INT)) {
          return Type.REQUIRED_INT;
        }
        if (name.equals("java.lang.Boolean")) {
          return Type.BOXED_BOOLEAN;
        }
        if (name.equals("java.lang.Long")) {
          return Type.BOXED_LONG;
        }
        if (name.equals("java.lang.Integer")) {
          return Type.BOXED_INT;
        }
        if (name.equals(INT_ARRAY_LIST) || name.equals(LONG_ARRAY_LIST) || name.equals(LIST)) {
          return Type.LIST;
        }
        if (element.getKind() == ElementKind.ENUM) {
          requireNoToString(element, field);
          return Type.ENUM;
        }
        if (element.getAnnotation(MsgpackValue.class) != null) {
          return Type.VALUE;
        }
        if (element.getAnnotation(MsgpackObject.class) != null) {
          return Type.NESTED;
        }
        if (isSupportedBaseValue(element, field)) {
          requireNotGeneric(element, field);
          return Type.NESTED;
        }
        break;
      default:
        break;
    }
    throw unsupportedType(mirror, field);
  }

  private static IllegalArgumentException unsupportedType(
      final TypeMirror mirror, final String field) {
    return new IllegalArgumentException("Unsupported type " + mirror + " of field " + field);
  }

  /**
   * Enums are written by {@code toString()} and read by {@code name()}, like {@code EnumValue}, so
   * an enum that overrides {@code toString()} could not be read back. A constant with a body could
   * override it without it being visible here, so such enums are rejected too: an enum is final
   * unless a constant has a body, also when it is read from a class file.
   */
  private static void requireNoToString(final TypeElement enumType, final String field) {
    if (!enumType.getModifiers().contains(Modifier.FINAL)) {
      throw new IllegalArgumentException(
          "Enum %s of field %s has a constant with a body, which could override toString(), but it is stored by toString() and read by name()"
              .formatted(enumType.getQualifiedName(), field));
    }
    final boolean overridden =
        enumType.getEnclosedElements().stream()
            .anyMatch(
                e ->
                    e.getKind() == ElementKind.METHOD
                        && e.getSimpleName().contentEquals("toString")
                        && ((ExecutableElement) e).getParameters().isEmpty());
    if (overridden) {
      throw new IllegalArgumentException(
          "Enum %s of field %s overrides toString(), but it is stored by toString() and read by name()"
              .formatted(enumType.getQualifiedName(), field));
    }
  }

  /**
   * The element of an agrona {@code IntArrayList} or {@code LongArrayList}, or of a {@code List<E>}
   * with {@code E} a {@code String}, a {@code DirectBuffer}, a {@code Long}, an {@code Integer}, a
   * {@link MsgpackObject}, a {@code BaseValue} or such a list again; null for any other type.
   */
  private @Nullable ListElement elementOf(final TypeMirror list, final String field) {
    if (isType(list, INT_ARRAY_LIST)) {
      return new ListElement(ListElement.Kind.INT, "int", true, PojoKind.NONE, null);
    }
    if (isType(list, LONG_ARRAY_LIST)) {
      return new ListElement(ListElement.Kind.LONG, "long", true, PojoKind.NONE, null);
    }
    final var arguments = ((DeclaredType) list).getTypeArguments();
    if (arguments.size() != 1) {
      return null;
    }
    final var argument = arguments.get(0);
    if (argument.getKind() == TypeKind.WILDCARD || argument.getKind() == TypeKind.TYPEVAR) {
      throw new IllegalArgumentException(
          "Elements of the list %s must have a concrete type, not a wildcard or a type variable"
              .formatted(field));
    }
    if (hasNullableAnnotation(argument)) {
      throw new IllegalArgumentException(
          "Elements of the list %s must not be @Nullable".formatted(field));
    }
    if (isType(argument, DIRECT_BUFFER)) {
      return new ListElement(ListElement.Kind.STRING, DIRECT_BUFFER, false, PojoKind.NONE, null);
    }
    if (isType(argument, JAVA_STRING)) {
      return new ListElement(ListElement.Kind.JAVA_STRING, JAVA_STRING, false, PojoKind.NONE, null);
    }
    if (isType(argument, "java.lang.Long")) {
      return new ListElement(ListElement.Kind.LONG, "java.lang.Long", false, PojoKind.NONE, null);
    }
    if (isType(argument, "java.lang.Integer")) {
      return new ListElement(ListElement.Kind.INT, "java.lang.Integer", false, PojoKind.NONE, null);
    }
    if (argument.getKind() != TypeKind.DECLARED) {
      return null;
    }
    if (isType(argument, LIST)) {
      final var inner = elementOf(argument, field);
      return inner == null
          ? null
          : new ListElement(
              ListElement.Kind.LIST,
              LIST + "<" + inner.javaType() + ">",
              false,
              PojoKind.NONE,
              inner);
    }
    final var item = (TypeElement) ((DeclaredType) argument).asElement();
    final var pojo = pojoKind(item);
    if (pojo != PojoKind.NONE || isSupportedBaseValue(item, field)) {
      requireNotGeneric(item, field);
      requirePublicConstructor(item, field);
      return new ListElement(
          ListElement.Kind.ITEM, item.getQualifiedName().toString(), false, pojo, null);
    }
    return null;
  }

  /**
   * Generated code names nested types by their qualified name without type arguments, so a generic
   * {@code BaseValue} would be emitted as a raw type.
   */
  private static void requireNotGeneric(final TypeElement type, final String field) {
    if (!type.getTypeParameters().isEmpty()) {
      throw new IllegalArgumentException(
          "Generic type %s of field %s is not supported".formatted(type.getQualifiedName(), field));
    }
  }

  /** Items are created while reading, so the generated codec must be able to call {@code new}. */
  private static void requirePublicConstructor(final TypeElement item, final String field) {
    final boolean found =
        (item.getNestingKind() == NestingKind.TOP_LEVEL
                || item.getModifiers().contains(Modifier.STATIC))
            && !item.getModifiers().contains(Modifier.ABSTRACT)
            && item.getEnclosedElements().stream()
                .anyMatch(
                    e ->
                        e.getKind() == ElementKind.CONSTRUCTOR
                            && e.getModifiers().contains(Modifier.PUBLIC)
                            && ((ExecutableElement) e).getParameters().isEmpty());
    if (!found) {
      throw new IllegalArgumentException(
          "Items of the list %s are created while reading, so %s must be top-level or static, must not be abstract, and needs a public constructor without parameters"
              .formatted(field, item.getQualifiedName()));
    }
  }

  /**
   * A type that javac could not resolve must never compare equal to an expected type: {@code
   * isSameType} reports {@code true} for two erroneous types, which would silently classify any
   * unresolvable field as the expected one instead of rejecting it. Erroneous types have the kind
   * {@link TypeKind#ERROR}; an {@code instanceof ErrorType} check is not reliable, because javac
   * also wraps types that carry type annotations, e.g. {@code @Nullable}, in a class that
   * implements it.
   */
  private boolean isType(final TypeMirror mirror, final String qualifiedName) {
    if (mirror.getKind() != TypeKind.DECLARED) {
      return false;
    }
    final var expected = processingEnv.getElementUtils().getTypeElement(qualifiedName);
    final var types = processingEnv.getTypeUtils();
    return expected != null
        && types.isSameType(types.erasure(mirror), types.erasure(expected.asType()));
  }

  /** {@code @Nullable} on the field itself, or on its type (jspecify's is a type annotation). */
  private static boolean isNullable(final Element field) {
    return hasNullableAnnotation(field) || hasNullableAnnotation(field.asType());
  }

  private static boolean hasNullableAnnotation(final AnnotatedConstruct type) {
    return type.getAnnotationMirrors().stream()
        .anyMatch(
            a ->
                ((TypeElement) a.getAnnotationType().asElement())
                    .getQualifiedName()
                    .contentEquals(NULLABLE));
  }

  private PojoKind pojoKind(final TypeElement type) {
    if (type.getAnnotation(MsgpackObject.class) == null) {
      return PojoKind.NONE;
    }
    final var types = processingEnv.getTypeUtils();
    final var base = processingEnv.getElementUtils().getTypeElement(BUFFER_VALUE);
    return base != null
            && types.isAssignable(type.asType(), types.getDeclaredType(base, type.asType()))
        ? PojoKind.BUFFER_VALUE
        : PojoKind.PLAIN;
  }

  private boolean isSupportedBaseValue(final TypeElement element, final String field) {
    if (element.getQualifiedName().contentEquals("io.camunda.zeebe.msgpack.value.BaseValue")) {
      throw new IllegalArgumentException(
          "Field %s: declare a specific BaseValue subtype so the processor can rule out PackedValue"
              .formatted(field));
    }
    if (isAssignable(element, "io.camunda.zeebe.msgpack.value.PackedValue")) {
      throw new IllegalArgumentException(
          "Field %s: PackedValue can write zero bytes. Use @Raw on a buffer field instead. Lists of packed values are not supported."
              .formatted(field));
    }
    return isAssignable(element, "io.camunda.zeebe.msgpack.value.BaseValue");
  }

  private boolean isAssignable(final TypeElement type, final String supertype) {
    final var expected = processingEnv.getElementUtils().getTypeElement(supertype);
    return expected != null
        && processingEnv.getTypeUtils().isAssignable(type.asType(), expected.asType());
  }

  private String javaType(final TypeMirror mirror, final Type kind) {
    return kind == Type.ENUM || kind == Type.VALUE || kind == Type.NESTED
        ? ((TypeElement) ((DeclaredType) mirror).asElement()).getQualifiedName().toString()
        : mirror.toString();
  }

  private static String boxedListWarning(final String field, final String agronaList) {
    return "Field %s boxes every element, so reading it allocates: use %s instead"
        .formatted(field, agronaList);
  }

  private void warning(final Element element, final String message) {
    processingEnv.getMessager().printMessage(Kind.WARNING, message, element);
  }
}
