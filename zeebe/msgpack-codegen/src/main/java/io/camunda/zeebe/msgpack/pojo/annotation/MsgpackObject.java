/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.annotation;

import io.camunda.zeebe.msgpack.pojo.RequiredBuffer;
import io.camunda.zeebe.msgpack.pojo.RequiredInt;
import io.camunda.zeebe.msgpack.pojo.RequiredLong;
import io.camunda.zeebe.msgpack.pojo.UnknownProperties;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a plain, top-level data class for which a stateless {@code <Name>Codec} and {@code
 * <Name>Ops} are generated in the same package. The class may implement interfaces, but its direct
 * superclass must be {@code Object} or {@link io.camunda.zeebe.msgpack.pojo.MsgpackBufferValue}.
 *
 * <p>Retained in the class file, so a {@code @MsgpackObject} of another module can be nested.
 *
 * <p>The class needs a no-arg constructor that is accessible from the same package. Defaults are
 * the field initializers, and the class must be {@link io.camunda.zeebe.msgpack.Recyclable}: its
 * {@code reset()} is called before a value is read, so properties missing in the input keep their
 * default. Compilation fails otherwise. The generated {@code <Name>Ops.INSTANCE.reset(target)}
 * restores all defaults, so {@code reset()} is normally just that call. The generated code reads
 * and writes the fields directly, so they must not be private. Holders, nested objects, lists and
 * {@code UnsafeBuffer} fields must be final because they are updated in place. Other fields must
 * not be final. Every non-static field is stored unless annotated with {@link Ignore}. Properties
 * are written in field declaration order and keyed by field name or by {@link Key} (keys must be
 * unique), both of which are part of the stored format.
 *
 * <p>Supported field types: {@code long}, {@code int}, {@code boolean}, {@code String} (decoded
 * from UTF-8 on read), {@code DirectBuffer} (msgpack string, a binary with {@link Binary}, an
 * already encoded msgpack value with {@link Raw}, or a document with {@link Document}), enums
 * (stored by {@code toString()}), {@code List<String>} and {@code List<DirectBuffer>} (arrays of
 * strings), {@code List<Long>}, {@code List<Integer>}, {@code org.agrona.collections.IntArrayList}
 * and {@code LongArrayList} (arrays of integers, the agrona ones without boxing), lists of these
 * {@code List}s to any depth (arrays of arrays), other {@link MsgpackObject} types and {@code
 * io.camunda.zeebe.msgpack.value.BaseValue}s (e.g. an {@code UnpackedObject}, embedded as a nested
 * map that references the source buffer), and {@code final List}s of those (also nested), stored as
 * an array of maps. A list of them starts empty and its items need a public constructor without
 * parameters. List elements cannot be nullable. {@code PackedValue} is not supported as a field or
 * list element because it can write zero bytes. Use {@link Raw} on a buffer field instead.
 *
 * <p>A property without default, like a legacy property declared without one, is a {@link
 * RequiredLong}, {@link RequiredInt} or {@link RequiredBuffer}, or a {@code @Nullable} {@code
 * DirectBuffer}, {@code String}, enum, {@code Boolean}, {@code Long} or {@code Integer}. Writing it
 * while unset, and reading a message without its key, fails.
 *
 * <p>Buffer fields with a default need an initializer. The default buffer is shared, so it must
 * never be modified. For a buffer without a default, {@link RequiredBuffer} supports the same
 * encodings as {@code DirectBuffer} and reuses its view across reads.
 *
 * <p>Keys that the class does not declare are unknown properties. By default, the class keeps them
 * in its single final {@link UnknownProperties} field, and the codec writes them back after the
 * declared properties. Thus a read-modify-write by an older version does not drop the properties of
 * a newer version.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface MsgpackObject {
  /**
   * If true (default), the class must have exactly one final {@link UnknownProperties} field, which
   * keeps the unknown properties. If false, the class must not have such a field: the codec skips
   * unknown properties when it reads, so it does not write them back.
   */
  boolean unknownProperties() default true;
}
