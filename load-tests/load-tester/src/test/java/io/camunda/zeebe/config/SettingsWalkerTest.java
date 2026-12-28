/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static io.camunda.zeebe.config.ConfigTestSupport.MASKED;
import static io.camunda.zeebe.config.ConfigTestSupport.SECRET;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SettingsWalkerTest {

  @Test
  void shouldWalkTheSettingsOfAnyPropertiesClassWithoutAListOfThem() {
    // given
    final var properties = new SettingsOfAnyClass();

    // when
    final var settings = SettingsWalker.walk(properties);

    // then
    assertThat(settings.printed().keySet())
        .containsExactlyInAnyOrder(
            "threads", "names", "section.timeout", "sections.first.timeout", "mode");
    assertThat(settings.notPrinted()).containsExactlyInAnyOrder("headers", "blob", "objects");
    assertThat(ValueRenderer.renderAll(settings.printed()))
        .containsEntry("threads", "2")
        .containsEntry("names", "a,b")
        .containsEntry("section.timeout", "5s")
        .containsEntry("sections.first.timeout", "5s")
        .containsEntry("mode", "first-mode")
        .doesNotContainKeys("headers", "blob", "objects");
  }

  @Test
  void shouldMaskASettingWhoseGetterThrowsAndStillPrintTheOthers() {
    // given
    final var properties = new SettingsWithAThrowingGetter();

    // when
    final var printed = ValueRenderer.renderAll(SettingsWalker.walk(properties).printed());

    // then
    assertThat(printed).containsEntry("broken", MASKED).containsEntry("fine", "ok");
    assertThat(printed.values()).noneMatch(value -> value.contains(SECRET));
  }

  public enum Mode {
    FIRST_MODE,
    SECOND_MODE
  }

  public static class Section {

    public Duration getTimeout() {
      return Duration.ofSeconds(5);
    }
  }

  /** Properties of which one getter throws, with a message that holds a secret. */
  public static class SettingsWithAThrowingGetter {

    public String getFine() {
      return "ok";
    }

    public String getBroken() {
      throw new IllegalStateException("cannot derive " + SECRET);
    }
  }

  /**
   * Properties with a section of the package, a map of sections, and types that are not printed.
   */
  public static class SettingsOfAnyClass {

    public int getThreads() {
      return 2;
    }

    public List<String> getNames() {
      return List.of("a", "b");
    }

    public Mode getMode() {
      return Mode.FIRST_MODE;
    }

    public Section getSection() {
      return new Section();
    }

    public Map<String, Section> getSections() {
      return Map.of("first", new Section());
    }

    public Map<String, String> getHeaders() {
      return Map.of("Authorization", SECRET);
    }

    public Object getBlob() {
      return new Object();
    }

    public List<Object> getObjects() {
      return List.of();
    }
  }
}
