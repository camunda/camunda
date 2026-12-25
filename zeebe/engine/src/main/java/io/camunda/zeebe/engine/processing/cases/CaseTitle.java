/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.cases;

import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Normalizes the text of a case title into the title of a case. Text that is {@code null} or blank
 * leads to the fallback.
 *
 * <p>The title is truncated to {@link #MAX_LENGTH} characters.
 */
@NullMarked
public final class CaseTitle {

  public static final int MAX_LENGTH = 256;

  private CaseTitle() {}

  /**
   * @param text the title text, or {@code null} if there is none
   * @param fallback provides the title if the text is missing or blank; only called in that case
   * @return the title, at most {@link #MAX_LENGTH} characters long
   */
  public static String of(final @Nullable String text, final Supplier<String> fallback) {
    final var title = text == null || text.isBlank() ? fallback.get() : text;
    return title.substring(0, Math.min(title.length(), MAX_LENGTH));
  }
}
