/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * An immutable value with a handwritten msgpack map encoding. A {@link MsgpackObject} can store it
 * in a field with a non-null default or a {@code @Nullable} field where null means unset, not
 * msgpack nil. Copies share the value, so it must own any bytes it retains after reading. Lists of
 * these values are not supported.
 *
 * <p>For a type {@code T}, declare {@code public static T read(MsgPackReader)} to consume one map,
 * {@code public int write(MsgPackWriter)} to write it and return the byte count, and {@code public
 * int getLength()} to return that count without writing.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface MsgpackValue {}
