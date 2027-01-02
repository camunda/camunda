/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The settings of a properties object, by path.
 *
 * @param printed the settings that are printed, with their value, which is null when the setting is
 *     not set
 * @param notPrinted the settings that are not printed, whether they are hidden, have a type that is
 *     not printed or hold free text that nobody listed
 * @param freeText the settings that are printed and hold free text
 */
@NullMarked
record Settings(
    Map<String, @Nullable Object> printed, Set<String> notPrinted, Set<String> freeText) {

  /** Stands for the value of a setting whose getter threw, which is printed masked. */
  static final Object UNREADABLE = new Object();

  Settings() {
    this(new TreeMap<>(), new TreeSet<>(), new TreeSet<>());
  }

  void print(final String name, final @Nullable Object value, final boolean holdsFreeText) {
    printed.put(name, value);
    if (holdsFreeText) {
      freeText.add(name);
    }
  }

  void hide(final String name) {
    notPrinted.add(name);
  }
}
