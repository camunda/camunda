/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.model.bpmn.impl;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class BpmnParserSchemaLocationHintsLogTest {

  private static final String LOGGER_NAME = BpmnParser.class.getName();

  private final List<LogEvent> events = new CopyOnWriteArrayList<>();
  private AbstractAppender appender;

  @BeforeEach
  void captureLogs() {
    appender =
        new AbstractAppender("schema-location-hints", null, null, true, Property.EMPTY_ARRAY) {
          @Override
          public void append(final LogEvent event) {
            events.add(event.toImmutable());
          }
        };
    appender.start();
    final LoggerContext context = (LoggerContext) LogManager.getContext(false);
    context.getConfiguration().addLoggerAppender(context.getLogger(LOGGER_NAME), appender);
  }

  @AfterEach
  void releaseLogsAndSwitch() {
    final LoggerContext context = (LoggerContext) LogManager.getContext(false);
    context.getLogger(LOGGER_NAME).removeAppender(appender);
    appender.stop();
    System.clearProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY);
  }

  @Test
  void shouldLogAboutSchemaLocationHintForOtherNamespace() {
    // given
    final String xml =
        model(
            "xsi:schemaLocation=\"http://vendor.example/schema http://example.invalid/vendor.xsd\"",
            "process_a");

    // when
    parse(xml);

    // then
    assertThat(debugLogs())
        .singleElement()
        .satisfies(
            message ->
                assertThat(message)
                    .contains("process_a")
                    .contains("http://vendor.example/schema")
                    .contains("http://example.invalid/vendor.xsd")
                    .contains("Following hints is disabled"));
  }

  @Test
  void shouldNotWarnWhenHintsAreIgnored() {
    // when
    parse(
        model(
            "xsi:schemaLocation=\"http://vendor.example/schema http://example.invalid/vendor.xsd\"",
            "process_a"));

    // then
    assertThat(warnings()).isEmpty();
  }

  @Test
  void shouldLogAboutEveryPairOfASchemaLocationHint() {
    // given
    final String xml =
        model(
            "xsi:schemaLocation=\"http://vendor.example/one http://example.invalid/one.xsd"
                + " http://vendor.example/two http://example.invalid/two.xsd\"",
            "process_a");

    // when
    parse(xml);

    // then
    assertThat(debugLogs())
        .singleElement()
        .satisfies(
            message ->
                assertThat(message)
                    .contains("http://vendor.example/one")
                    .contains("http://example.invalid/one.xsd")
                    .contains("http://vendor.example/two")
                    .contains("http://example.invalid/two.xsd"));
  }

  @Test
  void shouldLogAboutNoNamespaceSchemaLocationHint() {
    // given
    final String xml =
        model("xsi:noNamespaceSchemaLocation=\"http://example.invalid/none.xsd\"", "process_a");

    // when
    parse(xml);

    // then
    assertThat(debugLogs())
        .singleElement()
        .satisfies(message -> assertThat(message).contains("http://example.invalid/none.xsd"));
  }

  @Test
  void shouldLogAboutHintOnANestedElement() {
    // given
    final String xml =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
            + "    xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
            + "    id=\"definitions\" targetNamespace=\"http://bpmn.io/schema/bpmn\">"
            + "  <bpmn:process id=\"process_a\" isExecutable=\"true\">"
            + "    <bpmn:startEvent id=\"start\""
            + "        xsi:schemaLocation=\"http://vendor.example/schema http://example.invalid/v.xsd\""
            + "    />"
            + "  </bpmn:process>"
            + "</bpmn:definitions>";

    // when
    parse(xml);

    // then
    assertThat(debugLogs())
        .singleElement()
        .satisfies(message -> assertThat(message).contains("http://example.invalid/v.xsd"));
  }

  @Test
  void shouldKeepAHintWithLineBreaksOnOneLogLine() {
    // given
    final String xml =
        model(
            "xsi:noNamespaceSchemaLocation=\"http://example.invalid/one&#10;two&#13;three.xsd\"",
            "process_a");

    // when
    parse(xml);

    // then
    assertThat(debugLogs())
        .singleElement()
        .satisfies(
            message ->
                assertThat(message)
                    .doesNotContain("\n")
                    .doesNotContain("\r")
                    .contains("http://example.invalid/one_two_three.xsd"));
  }

  @Test
  void shouldStillParseWhenLoggingTheHintsFails() {
    // given
    final BpmnParser parser =
        new BpmnParser() {
          @Override
          protected boolean followsSchemaLocationHints() {
            throw new IllegalStateException("simulated failure while logging");
          }
        };
    final String xml =
        model(
            "xsi:schemaLocation=\"http://vendor.example/schema http://example.invalid/vendor.xsd\"",
            "process_a");

    // when
    final BpmnModelInstance model =
        parser.parseModelFromStream(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

    // then
    assertThat(model.getDefinitions()).isNotNull();
  }

  @Test
  void shouldLogOnEveryParse() {
    // given
    final String xml =
        model(
            "xsi:schemaLocation=\"http://vendor.example/schema http://example.invalid/vendor.xsd\"",
            "process_a");

    // when
    parse(xml);
    parse(xml);

    // then
    assertThat(debugLogs()).hasSize(2);
  }

  @Test
  void shouldNotLogAboutSchemaLocationHintForBpmnNamespace() {
    // given
    final String xml =
        model(
            "xsi:schemaLocation=\"http://www.omg.org/spec/BPMN/20100524/MODEL BPMN20.xsd\"",
            "process_a");

    // when
    parse(xml);

    // then
    assertThat(debugLogs()).isEmpty();
  }

  @Test
  void shouldNotLogWithoutSchemaLocationHint() {
    // when
    parse(model("", "process_a"));

    // then
    assertThat(debugLogs()).isEmpty();
  }

  @Test
  void shouldWarnAboutFollowedSchemaLocationHint(@TempDir final Path tempDir) throws IOException {
    // given
    final Path vendorSchema = tempDir.resolve("vendor.xsd");
    final String vendorSchemaXml =
        "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\""
            + "    targetNamespace=\"http://vendor.example/schema\" elementFormDefault=\"qualified\">"
            + "  <xs:element name=\"property\" type=\"xs:string\" />"
            + "</xs:schema>";
    Files.write(vendorSchema, vendorSchemaXml.getBytes(StandardCharsets.UTF_8));
    System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");
    final String xml =
        model(
            "xsi:schemaLocation=\"http://vendor.example/schema " + vendorSchema.toUri() + "\"",
            "p");

    // when
    parse(xml);

    // then
    assertThat(warnings())
        .singleElement()
        .satisfies(
            message ->
                assertThat(message)
                    .contains("http://vendor.example/schema")
                    .contains(vendorSchema.toUri().toString())
                    .contains("Following hints is enabled"));
  }

  private List<String> warnings() {
    return messages(Level.WARN);
  }

  private List<String> debugLogs() {
    return messages(Level.DEBUG);
  }

  private List<String> messages(final Level level) {
    return events.stream()
        .filter(event -> event.getLevel() == level)
        .map(event -> event.getMessage().getFormattedMessage())
        .collect(Collectors.toList());
  }

  private static void parse(final String xml) {
    Bpmn.readModelFromStream(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
  }

  private static String model(final String hintAttribute, final String processId) {
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
        + "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
        + "    xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" "
        + hintAttribute
        + "    id=\"definitions\" targetNamespace=\"http://bpmn.io/schema/bpmn\">"
        + "  <bpmn:process id=\""
        + processId
        + "\" isExecutable=\"true\">"
        + "    <bpmn:startEvent id=\"start\" />"
        + "  </bpmn:process>"
        + "</bpmn:definitions>";
  }
}
