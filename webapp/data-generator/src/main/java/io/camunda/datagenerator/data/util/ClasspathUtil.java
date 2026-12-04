/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.datagenerator.data.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

public final class ClasspathUtil {

  private ClasspathUtil() {}

  public static String readStringFromClasspath(final String filename) {
    try (final InputStream inputStream = ClasspathUtil.class.getResourceAsStream(filename)) {
      if (inputStream == null) {
        throw new IllegalStateException("Failed to find " + filename + " in classpath ");
      }
      return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to load file " + filename + " from classpath ", e);
    }
  }
}
