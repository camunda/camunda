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
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.camunda.bpm.model.bpmn.instance.StartEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Models that only parse thanks to a default from a hinted schema stay readable when the switch is
 * on.
 */
class FollowSchemaLocationHintsSwitchTest {

  @AfterEach
  void resetSwitch() {
    System.clearProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY);
  }

  @Test
  void shouldNotApplyDefaultFromHintedSchemaByDefault(@TempDir final Path tempDir)
      throws IOException {
    // given
    final String xml = modelWithHintedDefault(tempDir);

    // when
    final var model = BpmnModelUtil.parseBpmnModel(xml);

    // then
    assertThat(
            model
                .<io.camunda.zeebe.model.bpmn.instance.StartEvent>getModelElementById("start")
                .getExtensionElements()
                .getDomElement()
                .getChildElements()
                .get(0)
                .getAttribute("color"))
        .isNull();
  }

  @Test
  void shouldApplyDefaultFromHintedSchemaWhenParsingZeebeModelWithSwitchOn(
      @TempDir final Path tempDir) throws IOException {
    // given
    System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");
    final String xml = modelWithHintedDefault(tempDir);

    // when
    final var model = BpmnModelUtil.parseBpmnModel(xml);

    // then
    assertThat(
            model
                .<io.camunda.zeebe.model.bpmn.instance.StartEvent>getModelElementById("start")
                .getExtensionElements()
                .getDomElement()
                .getChildElements()
                .get(0)
                .getAttribute("color"))
        .isEqualTo("blue");
  }

  @Test
  void shouldNotApplyDefaultFromHintedSchemaForBranchAnalysisByDefault(@TempDir final Path tempDir)
      throws IOException {
    // given
    final String xml = modelWithHintedDefault(tempDir);

    // when
    final var model =
        BundledSchemaBpmnParser.readModelFromStream(
            new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

    // then
    assertThat(
            model
                .<StartEvent>getModelElementById("start")
                .getExtensionElements()
                .getDomElement()
                .getChildElements()
                .get(0)
                .getAttribute("color"))
        .isNull();
  }

  @Test
  void shouldApplyDefaultFromHintedSchemaForBranchAnalysisWithSwitchOn(@TempDir final Path tempDir)
      throws IOException {
    // given
    System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");
    final String xml = modelWithHintedDefault(tempDir);

    // when
    final var model =
        BundledSchemaBpmnParser.readModelFromStream(
            new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

    // then
    assertThat(
            model
                .<StartEvent>getModelElementById("start")
                .getExtensionElements()
                .getDomElement()
                .getChildElements()
                .get(0)
                .getAttribute("color"))
        .isEqualTo("blue");
  }

  private static String modelWithHintedDefault(final Path tempDir) throws IOException {
    final Path vendorSchema = tempDir.resolve("vendor.xsd");
    Files.writeString(
        vendorSchema,
        """
        <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema"
            targetNamespace="http://vendor.example/schema" elementFormDefault="qualified">
          <xs:element name="property">
            <xs:complexType>
              <xs:attribute name="color" type="xs:string" default="blue"/>
            </xs:complexType>
          </xs:element>
        </xs:schema>
        """);
    return """
        <?xml version="1.0" encoding="UTF-8"?>
        <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"
            xmlns:vendor="http://vendor.example/schema"
            xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
            xsi:schemaLocation="http://vendor.example/schema %s"
            id="definitions" targetNamespace="http://bpmn.io/schema/bpmn">
          <bpmn:process id="process" isExecutable="true">
            <bpmn:startEvent id="start">
              <bpmn:extensionElements><vendor:property/></bpmn:extensionElements>
            </bpmn:startEvent>
          </bpmn:process>
        </bpmn:definitions>
        """
        .formatted(vendorSchema.toUri());
  }
}
