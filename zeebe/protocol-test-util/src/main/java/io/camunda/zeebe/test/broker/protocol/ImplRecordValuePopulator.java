/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.test.broker.protocol;

import io.camunda.zeebe.msgpack.pojo.Binary;
import io.camunda.zeebe.msgpack.pojo.Document;
import io.camunda.zeebe.msgpack.pojo.Ignore;
import io.camunda.zeebe.msgpack.pojo.Raw;
import io.camunda.zeebe.msgpack.pojo.RequiredBuffer;
import io.camunda.zeebe.msgpack.pojo.RequiredInt;
import io.camunda.zeebe.msgpack.pojo.RequiredLong;
import io.camunda.zeebe.msgpack.pojo.UnknownProperties;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.BaseProperty;
import io.camunda.zeebe.msgpack.property.BinaryProperty;
import io.camunda.zeebe.msgpack.property.BooleanProperty;
import io.camunda.zeebe.msgpack.property.DocumentProperty;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.ObjectProperty;
import io.camunda.zeebe.msgpack.property.PackedProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.BinaryValue;
import io.camunda.zeebe.msgpack.value.ObjectValue;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfoProperty;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.ValueTypeMapping;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.github.classgraph.ClassInfo;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.agrona.DirectBuffer;
import org.agrona.collections.IntArrayList;
import org.agrona.collections.LongArrayList;
import org.agrona.concurrent.UnsafeBuffer;
import org.jeasy.random.EasyRandom;

/** Populates implementation record values by directly setting property fields using reflection */
final class ImplRecordValuePopulator {

  private ImplRecordValuePopulator() {
    // utility class
  }

  /**
   * Populates an implementation record value by directly setting property fields with randomized
   * values. Supports legacy properties and generated msgpack objects.
   *
   * @param implInstance the implementation record instance to populate
   * @param random the EasyRandom instance to use for generating random values
   */
  static void populate(final Object implInstance, final EasyRandom random) {
    final Class<?> clazz = implInstance.getClass();
    ValueType valueType = null;
    IntegerProperty intentProperty = null;
    final var fields = ProtocolFactory.ClasspathScan.pojoFields(clazz);
    Field intentField = null;

    for (final Field field : clazz.getDeclaredFields()) {
      try {
        if (Modifier.isStatic(field.getModifiers())) {
          continue;
        }
        field.setAccessible(true);
        final Class<?> fieldType = field.getType();

        if (fields != null) {
          final var kind = fields.get(field.getName());
          if (kind == FieldKind.IGNORE || fieldType == UnknownProperties.class) {
            continue;
          }
          if (fieldType == int.class && field.getName().equals("intent")) {
            intentField = field;
          } else {
            populateField(implInstance, field, kind, random);
            if (fieldType == ValueType.class) {
              valueType = (ValueType) field.get(implInstance);
            }
          }
          continue;
        }

        // Handle different msgpack property types
        if (fieldType.equals(EnumProperty.class)) {
          populateEnumProperty(implInstance, field, random);
          final var enumProperty = (EnumProperty<?>) field.get(implInstance);
          if (enumProperty.getValue() instanceof final ValueType nestedValueType) {
            valueType = nestedValueType;
          }
        } else if (fieldType.equals(StringProperty.class)) {
          populateStringProperty(field, implInstance, random);
        } else if (fieldType.equals(LongProperty.class)) {
          populateLongProperty(field, implInstance, random);
        } else if (fieldType.equals(IntegerProperty.class)) {
          if ("intentProperty".equals(field.getName())) {
            intentProperty = (IntegerProperty) field.get(implInstance);
          } else {
            populateIntegerProperty(field, implInstance, random);
          }
        } else if (fieldType.equals(BinaryProperty.class)) {
          populateBinaryProperty(field, implInstance, random);
        } else if (fieldType.equals(DocumentProperty.class)) {
          populateDocumentProperty(field, implInstance, random);
        } else if (fieldType.equals(PackedProperty.class)) {
          populatePackedProperty(field, implInstance, random);
        } else if (fieldType.equals(BooleanProperty.class)) {
          populateBooleanProperty(field, implInstance, random);
        } else if (fieldType.equals(ArrayProperty.class)) {
          populateArrayProperty(field, implInstance, random);
        } else if (fieldType.equals(ObjectProperty.class)) {
          populateObjectProperty(field, implInstance, random);
        } else if (fieldType.equals(AuthInfoProperty.class)) {
          ((AuthInfoProperty) field.get(implInstance)).setValue(random.nextObject(AuthInfo.class));
        } else if (!BaseProperty.class.isAssignableFrom(fieldType)) {
          // Skip non-property fields (e.g. caches, internal state, MsgPackWriter/Reader)
        } else {
          throw new IllegalArgumentException(
              "Unsupported field type: "
                  + fieldType.getName()
                  + ", field: "
                  + field.getName()
                  + " in class: "
                  + clazz.getName());
        }
      } catch (final ReflectiveOperationException e) {
        throw new RuntimeException(
            "Failed to access field '" + field.getName() + "' in class '" + clazz.getName() + "'",
            e);
      }
    }

    // Resolve the intent after its value type, regardless of field order.
    if (intentProperty != null || intentField != null) {
      if (valueType == null) {
        throw new IllegalArgumentException(
            "Expected a value type for the intent property in class: " + clazz.getName());
      }
      final var intent = random.nextObject(ValueTypeMapping.get(valueType).getIntentClass());
      if (intentProperty != null) {
        intentProperty.setValue(intent.value());
      } else {
        try {
          intentField.setInt(implInstance, intent.value());
        } catch (final IllegalAccessException e) {
          throw new IllegalArgumentException("Cannot set " + intentField, e);
        }
      }
    }
  }

  enum FieldKind {
    IGNORE,
    AUTH_INFO,
    ENCODED,
    DEFAULT
  }

  // The POJO annotations have CLASS retention, so reflection alone cannot see them.
  static Map<String, FieldKind> fieldKinds(final ClassInfo info) {
    final var fields = new HashMap<String, FieldKind>();
    for (final var field : info.getDeclaredFieldInfo()) {
      if (field.hasAnnotation(Raw.class) && field.getName().equals("authInfo")) {
        fields.put(field.getName(), FieldKind.AUTH_INFO);
      } else if (field.hasAnnotation(Raw.class)
          && (field.getName().equals("commandValue") || field.getName().equals("recordValue"))) {
        // Without a matching concrete payload, keep the default empty map.
        fields.put(field.getName(), FieldKind.IGNORE);
      } else if (field.hasAnnotation(Ignore.class)) {
        fields.put(field.getName(), FieldKind.IGNORE);
      } else if (field.hasAnnotation(Document.class)
          || field.hasAnnotation(Raw.class)
          || field.hasAnnotation(Binary.class)) {
        fields.put(field.getName(), FieldKind.ENCODED);
      } else {
        fields.put(field.getName(), FieldKind.DEFAULT);
      }
    }
    return Map.copyOf(fields);
  }

  private static void populateField(
      final Object target, final Field field, final FieldKind kind, final EasyRandom random)
      throws ReflectiveOperationException {
    final var type = field.getType();
    final var current = field.get(target);
    if (current instanceof final RequiredLong holder) {
      holder.set(random.nextLong(0, Long.MAX_VALUE));
    } else if (current instanceof final RequiredInt holder) {
      holder.set(random.nextInt());
    } else if (current instanceof final RequiredBuffer holder) {
      holder.set(randomBuffer(kind, random));
    } else if (type == UnsafeBuffer.class) {
      ((UnsafeBuffer) current).wrap(randomBuffer(kind, random));
    } else if (type == DirectBuffer.class) {
      if (kind == FieldKind.AUTH_INFO) {
        field.set(target, BufferUtil.createCopy(random.nextObject(AuthInfo.class)));
      } else {
        field.set(target, randomBuffer(kind, random));
      }
    } else if (type.isEnum()) {
      final var values = enumConstantsFor(type);
      field.set(target, values[random.nextInt(values.length)]);
    } else if (current instanceof final LongArrayList longs) {
      longs.clear();
      longs.addLong(random.nextLong(0, Long.MAX_VALUE));
    } else if (current instanceof final IntArrayList ints) {
      ints.clear();
      ints.addInt(random.nextInt());
    } else if (current instanceof List<?>) {
      final var list = (List<Object>) current;
      list.clear();
      fillList(list, (ParameterizedType) field.getGenericType(), random);
    } else if (Modifier.isFinal(field.getModifiers())) {
      populate(current, random);
    } else if (type == long.class || type == Long.class) {
      field.set(target, random.nextLong(0, Long.MAX_VALUE));
    } else {
      field.set(target, random.nextObject(type));
    }
  }

  private static DirectBuffer randomBuffer(final FieldKind kind, final EasyRandom random) {
    final var value = random.nextObject(String.class);
    return switch (kind) {
      case ENCODED -> BufferUtil.wrapArray(MsgPackConverter.convertToMsgPack(Map.of("key", value)));
      default -> BufferUtil.wrapString(value);
    };
  }

  private static void fillList(
      final List<Object> list, final ParameterizedType type, final EasyRandom random)
      throws ReflectiveOperationException {
    final var element = type.getActualTypeArguments()[0];
    final int size = random.nextInt(1, 5);
    for (int i = 0; i < size; i++) {
      if (element instanceof final ParameterizedType nested) {
        final var items = new ArrayList<Object>();
        fillList(items, nested, random);
        list.add(items);
      } else if (element == DirectBuffer.class) {
        list.add(randomBuffer(FieldKind.DEFAULT, random));
      } else if (element == BinaryValue.class) {
        final var buffer = randomBuffer(FieldKind.ENCODED, random);
        list.add(new BinaryValue(buffer, 0, buffer.capacity()));
      } else if (element instanceof final Class<?> clazz
          && (ObjectValue.class.isAssignableFrom(clazz)
              || ProtocolFactory.ClasspathScan.pojoFields(clazz) != null)) {
        final var item = clazz.getDeclaredConstructor().newInstance();
        populate(item, random);
        list.add(item);
      } else {
        list.add(random.nextObject((Class<?>) element));
      }
    }
  }

  private static void populateEnumProperty(
      final Object implInstance, final Field field, final EasyRandom random)
      throws IllegalAccessException {
    // Get the enum type from the EnumProperty generic parameter
    final Type genericType = field.getGenericType();
    if (genericType instanceof final ParameterizedType paramType) {
      final Type[] typeArgs = paramType.getActualTypeArguments();
      if (typeArgs.length > 0
          && typeArgs[0] instanceof final Class<?> enumClass
          && enumClass.isEnum()) {
        final Object[] enumConstants = enumConstantsFor(enumClass);
        if (enumConstants.length > 0) {
          final Object randomEnum = enumConstants[random.nextInt(enumConstants.length)];
          final EnumProperty enumProperty = (EnumProperty<?>) field.get(implInstance);
          enumProperty.setValue((Enum) randomEnum);
        }
      }
    }
  }

  /**
   * Returns the constants to randomly pick from for the given enum type. For {@link ValueType},
   * this excludes {@link ValueType#NULL_VAL} and {@link ValueType#SBE_UNKNOWN}, as these are
   * synthetic placeholder values created by SBE and are never valid on an actual record - picking
   * one here would produce a record value with an inner value type that no consumer can handle.
   */
  private static Object[] enumConstantsFor(final Class<?> enumClass) {
    if (enumClass == ValueType.class) {
      return ValueTypeMapping.getAcceptedValueTypes().toArray();
    }
    return enumClass.getEnumConstants();
  }

  private static void populateStringProperty(
      final Field field, final Object implInstance, final EasyRandom random)
      throws IllegalAccessException {
    final StringProperty stringProperty = (StringProperty) field.get(implInstance);
    if (stringProperty != null) {
      final String randomString = random.nextObject(String.class);
      if (randomString != null && !randomString.isEmpty()) {
        stringProperty.setValue(randomString);
      }
    }
  }

  private static void populateLongProperty(
      final Field field, final Object implInstance, final EasyRandom random)
      throws IllegalAccessException {
    final LongProperty longProperty = (LongProperty) field.get(implInstance);
    if (longProperty != null) {
      longProperty.setValue(random.nextLong(0, Long.MAX_VALUE));
    }
  }

  private static void populateIntegerProperty(
      final Field field, final Object implInstance, final EasyRandom random)
      throws IllegalAccessException {
    final IntegerProperty integerProperty = (IntegerProperty) field.get(implInstance);
    if (integerProperty != null) {
      integerProperty.setValue(random.nextInt());
    }
  }

  private static void populateBinaryProperty(
      final Field field, final Object implInstance, final EasyRandom random)
      throws IllegalAccessException {
    final BinaryProperty binaryProperty = (BinaryProperty) field.get(implInstance);
    if (binaryProperty != null) {
      final String randomString = random.nextObject(String.class);
      binaryProperty.setValue(BufferUtil.wrapString(randomString));
    }
  }

  private static void populateDocumentProperty(
      final Field field, final Object implInstance, final EasyRandom random)
      throws IllegalAccessException {
    final DocumentProperty documentProperty = (DocumentProperty) field.get(implInstance);
    if (documentProperty != null) {
      // Generate a random map and encode it as msgpack document
      final Map<String, Object> randomMap = new HashMap<>();
      final int size = random.nextInt(1, 5); // 1-4 entries
      for (int i = 0; i < size; i++) {
        randomMap.put("key" + i, random.nextObject(String.class));
      }
      final byte[] msgPackBytes = MsgPackConverter.convertToMsgPack(randomMap);
      documentProperty.setValue(BufferUtil.wrapArray(msgPackBytes));
    }
  }

  private static void populatePackedProperty(
      final Field field, final Object implInstance, final EasyRandom random)
      throws IllegalAccessException {
    final PackedProperty packedProperty = (PackedProperty) field.get(implInstance);
    if (packedProperty != null) {
      final Map<String, Object> randomMap = new HashMap<>();
      final int size = random.nextInt(1, 5); // 1-4 entries
      for (int i = 0; i < size; i++) {
        randomMap.put("key" + i, random.nextObject(String.class));
      }
      final byte[] msgPackBytes = MsgPackConverter.convertToMsgPack(randomMap);
      final var directBuffer = BufferUtil.wrapArray(msgPackBytes);
      packedProperty.setValue(directBuffer, 0, directBuffer.capacity());
    }
  }

  private static void populateBooleanProperty(
      final Field field, final Object implInstance, final EasyRandom random)
      throws IllegalAccessException {
    final BooleanProperty booleanProperty = (BooleanProperty) field.get(implInstance);
    if (booleanProperty != null) {
      booleanProperty.setValue(random.nextBoolean());
    }
  }

  private static void populateObjectProperty(
      final Field field, final Object implInstance, final EasyRandom random)
      throws IllegalAccessException {
    final Type genericType = field.getGenericType();
    if (genericType instanceof final ParameterizedType paramType) {
      final Type[] typeArgs = paramType.getActualTypeArguments();
      if (typeArgs.length > 0 && typeArgs[0] instanceof final Class<?> clazz) {
        if (UnifiedRecordValue.class != typeArgs[0]) {
          final var objectProperty =
              new ObjectProperty<>(
                  ((ObjectProperty<?>) field.get(implInstance)).getKey(),
                  (ObjectValue) random.nextObject(clazz));
          field.set(implInstance, objectProperty);
        }
      }
    }
  }

  private static void populateArrayProperty(
      final Field field, final Object implInstance, final EasyRandom random)
      throws IllegalAccessException {
    final Type genericType = field.getGenericType();
    if (genericType instanceof final ParameterizedType paramType) {
      final Type[] typeArgs = paramType.getActualTypeArguments();
      if (typeArgs.length > 0 && typeArgs[0] instanceof final Class<?> clazz) {
        final var arrayProperty =
            new ArrayProperty(
                ((ArrayProperty<?>) field.get(implInstance)).getKey(),
                () -> random.nextObject(clazz));
        field.set(implInstance, arrayProperty);
        final int size = random.nextInt(1, 5); // 1-4 entries
        for (int i = 0; i < size; i++) {
          arrayProperty.add();
        }
      }
    }
  }
}
