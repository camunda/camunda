/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.util;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.model.bpmn.Bpmn;
import io.github.netmikey.logunit.api.LogCapturer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.event.Level;

class BundledSchemaBpmnParserHintsLogTest {

  @RegisterExtension
  LogCapturer logs =
      LogCapturer.create().captureForType(BundledSchemaBpmnParser.class, Level.DEBUG);

  @AfterEach
  void resetSwitch() {
    System.clearProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY);
  }

  @Test
  void shouldLogSchemaLocationHintForOtherNamespaceAtDebug() {
    // given
    final String model =
        model(
            "xsi:schemaLocation=\"http://vendor.example/schema http://example.invalid/vendor.xsd\"");

    // when
    parse(model);

    // then
    assertThat(logs.getEvents())
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
              assertThat(event.getMessage())
                  .contains("process_a")
                  .contains("http://vendor.example/schema")
                  .contains("http://example.invalid/vendor.xsd")
                  .contains("Following hints is disabled");
            });
  }

  @Test
  void shouldLogNoNamespaceSchemaLocationHint() {
    // when
    parse(model("xsi:noNamespaceSchemaLocation=\"http://example.invalid/none.xsd\""));

    // then
    assertThat(logs.getEvents())
        .singleElement()
        .satisfies(
            event -> assertThat(event.getMessage()).contains("http://example.invalid/none.xsd"));
  }

  @Test
  void shouldKeepAHintWithLineBreaksOnOneLogLine() {
    // when
    parse(
        model(
            "xsi:noNamespaceSchemaLocation=\"http://example.invalid/one&#10;two&#13;three.xsd\""));

    // then
    assertThat(logs.getEvents())
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.getMessage())
                    .doesNotContain("\n")
                    .doesNotContain("\r")
                    .contains("http://example.invalid/one_two_three.xsd"));
  }

  @Test
  void shouldLogOnEveryParse() {
    // given
    final String model =
        model(
            "xsi:schemaLocation=\"http://vendor.example/schema http://example.invalid/vendor.xsd\"");

    // when
    parse(model);
    parse(model);

    // then
    assertThat(logs.getEvents()).hasSize(2);
  }

  @Test
  void shouldNotLogSchemaLocationHintForBpmnNamespace() {
    // when
    parse(model("xsi:schemaLocation=\"http://www.omg.org/spec/BPMN/20100524/MODEL BPMN20.xsd\""));

    // then
    assertThat(logs.getEvents()).isEmpty();
  }

  @Test
  void shouldNotLogWithoutSchemaLocationHint() {
    // when
    parse(model(""));

    // then
    assertThat(logs.getEvents()).isEmpty();
  }

  @Test
  void shouldLogAtWarnWhenFollowingHints(@TempDir final Path tempDir) throws IOException {
    // given
    final Path vendorSchema = tempDir.resolve("vendor.xsd");
    Files.writeString(
        vendorSchema,
        """
        <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema"
            targetNamespace="http://vendor.example/schema" elementFormDefault="qualified">
          <xs:element name="property" type="xs:string" />
        </xs:schema>
        """);
    System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");

    // when
    parse(
        model("xsi:schemaLocation=\"http://vendor.example/schema " + vendorSchema.toUri() + "\""));

    // then
    assertThat(logs.getEvents())
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getMessage())
                  .contains(vendorSchema.toUri().toString())
                  .contains("Following hints is enabled");
            });
  }

  private static void parse(final String model) {
    BundledSchemaBpmnParser.readModelFromStream(
        new ByteArrayInputStream(model.getBytes(StandardCharsets.UTF_8)));
  }

  private static String model(final String hintAttribute) {
    return """
        <?xml version="1.0" encoding="UTF-8"?>
        <definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"
            xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
            %s
            targetNamespace="http://example.com/bpmn">
          <process id="process_a" isExecutable="true">
            <startEvent id="start" />
          </process>
        </definitions>
        """
        .formatted(hintAttribute);
  }
}
