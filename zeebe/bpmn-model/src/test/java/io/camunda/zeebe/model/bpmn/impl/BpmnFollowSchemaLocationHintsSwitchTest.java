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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.instance.StartEvent;
import io.camunda.zeebe.model.bpmn.instance.dc.Bounds;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicInteger;
import org.camunda.bpm.model.xml.ModelParseException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class BpmnFollowSchemaLocationHintsSwitchTest {

  private static final String ACCESS_EXTERNAL_SCHEMA_SYSTEM_PROPERTY =
      "javax.xml.accessExternalSchema";

  private static final String VENDOR_SCHEMA_XML =
      "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\""
          + "    targetNamespace=\"http://vendor.example/schema\" elementFormDefault=\"qualified\">"
          + "  <xs:element name=\"property\">"
          + "    <xs:complexType>"
          + "      <xs:attribute name=\"color\" type=\"xs:string\" default=\"blue\" />"
          + "    </xs:complexType>"
          + "  </xs:element>"
          + "</xs:schema>";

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
    final BpmnModelInstance model = parse(xml);

    // then
    assertThat(colorOf(model)).as("the schema in the hint should not be followed").isNull();
  }

  @Test
  void shouldApplyDefaultFromHintedSchemaWhenSwitchIsOn(@TempDir final Path tempDir)
      throws IOException {
    // given
    System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");
    final String xml = modelWithHintedDefault(tempDir);

    // when
    final BpmnModelInstance model = parse(xml);

    // then
    assertThat(colorOf(model))
        .as("the schema in the hint should be followed and default the attribute")
        .isEqualTo("blue");
  }

  @Test
  void shouldRejectBoundsWithoutHeightByDefault(@TempDir final Path tempDir) throws IOException {
    // given
    final String xml = boundsWithoutHeightHintingAtRelaxedDiagramSchema(tempDir);

    // when / then
    assertThatThrownBy(() -> parse(xml)).isInstanceOf(ModelParseException.class);
  }

  @Test
  void shouldAcceptBoundsWithoutHeightWhenSwitchIsOn(@TempDir final Path tempDir)
      throws IOException {
    // given
    System.setProperty(Bpmn.FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY, "true");
    final String xml = boundsWithoutHeightHintingAtRelaxedDiagramSchema(tempDir);

    // when
    final BpmnModelInstance model = parse(xml);

    // then
    final Bounds bounds = model.getModelElementsByType(Bounds.class).iterator().next();
    assertThat(bounds.getHeight())
        .as("the hinted schema should default the missing height")
        .isEqualTo(10.0);
  }

  @Test
  void shouldFetchRemoteHintedSchemaWithLegacyParser() throws IOException {
    // given
    final AtomicInteger fetches = new AtomicInteger();
    final HttpServer server = startVendorSchemaServer(fetches);
    try {
      final LegacyBpmnParser parser = new LegacyBpmnParser();
      final String xml = modelWithHintAt(vendorSchemaUrl(server));

      // when
      final BpmnModelInstance model =
          parser.parseModelFromStream(
              new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

      // then
      assertThat(fetches).as("the remote schema in the hint should be fetched").hasValue(1);
      assertThat(colorOf(model)).isEqualTo("blue");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void shouldNotFetchRemoteHintedSchemaWhenAccessExternalSchemaRestrictsIt() throws IOException {
    // given
    final AtomicInteger fetches = new AtomicInteger();
    final HttpServer server = startVendorSchemaServer(fetches);
    System.setProperty(ACCESS_EXTERNAL_SCHEMA_SYSTEM_PROPERTY, "file");
    try {
      final LegacyBpmnParser parser = new LegacyBpmnParser();
      final String xml = modelWithHintAt(vendorSchemaUrl(server));

      // when / then
      assertThatThrownBy(
              () ->
                  parser.parseModelFromStream(
                      new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))))
          .isInstanceOf(ModelParseException.class)
          .hasStackTraceContaining("accessExternalSchema");
      assertThat(fetches).as("the remote schema in the hint should not be fetched").hasValue(0);
    } finally {
      System.clearProperty(ACCESS_EXTERNAL_SCHEMA_SYSTEM_PROPERTY);
      server.stop(0);
    }
  }

  private static HttpServer startVendorSchemaServer(final AtomicInteger fetches)
      throws IOException {
    final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/vendor.xsd",
        exchange -> {
          fetches.incrementAndGet();
          final byte[] body = VENDOR_SCHEMA_XML.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (final OutputStream out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    return server;
  }

  private static String vendorSchemaUrl(final HttpServer server) {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/vendor.xsd";
  }

  /** A copy of the bundled DC.xsd, in which the height of a Bounds is optional and defaults. */
  private static String boundsWithoutHeightHintingAtRelaxedDiagramSchema(final Path tempDir)
      throws IOException {
    final Path diagramSchema = tempDir.resolve("DC.xsd");
    final Path bundled;
    try {
      bundled = Paths.get(BpmnParser.class.getClassLoader().getResource("DC.xsd").toURI());
    } catch (final URISyntaxException e) {
      throw new IOException(e);
    }
    final String relaxed =
        new String(Files.readAllBytes(bundled), StandardCharsets.UTF_8)
            .replace(
                "<xsd:attribute name=\"height\" type=\"xsd:double\" use=\"required\" />",
                "<xsd:attribute name=\"height\" type=\"xsd:double\" default=\"10\" />");
    assertThat(relaxed).contains("default=\"10\"");
    Files.write(diagramSchema, relaxed.getBytes(StandardCharsets.UTF_8));
    return String.format(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
            + "    xmlns:bpmndi=\"http://www.omg.org/spec/BPMN/20100524/DI\""
            + "    xmlns:dc=\"http://www.omg.org/spec/DD/20100524/DC\""
            + "    xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
            + "    xsi:schemaLocation=\"http://www.omg.org/spec/DD/20100524/DC %s\""
            + "    id=\"definitions\" targetNamespace=\"http://bpmn.io/schema/bpmn\">"
            + "  <bpmn:process id=\"process\" isExecutable=\"true\">"
            + "    <bpmn:startEvent id=\"start\" />"
            + "  </bpmn:process>"
            + "  <bpmndi:BPMNDiagram id=\"diagram\">"
            + "    <bpmndi:BPMNPlane id=\"plane\" bpmnElement=\"process\">"
            + "      <bpmndi:BPMNShape id=\"start_di\" bpmnElement=\"start\">"
            + "        <dc:Bounds x=\"100\" y=\"100\" width=\"36\" />"
            + "      </bpmndi:BPMNShape>"
            + "    </bpmndi:BPMNPlane>"
            + "  </bpmndi:BPMNDiagram>"
            + "</bpmn:definitions>",
        diagramSchema.toUri());
  }

  private static String modelWithHintedDefault(final Path tempDir) throws IOException {
    final Path vendorSchema = tempDir.resolve("vendor.xsd");
    Files.write(vendorSchema, VENDOR_SCHEMA_XML.getBytes(StandardCharsets.UTF_8));
    return modelWithHintAt(vendorSchema.toUri().toString());
  }

  private static String modelWithHintAt(final String vendorSchemaLocation) {
    return String.format(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\""
            + "    xmlns:vendor=\"http://vendor.example/schema\""
            + "    xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\""
            + "    xsi:schemaLocation=\"http://vendor.example/schema %s\""
            + "    id=\"definitions\" targetNamespace=\"http://bpmn.io/schema/bpmn\">"
            + "  <bpmn:process id=\"process\" isExecutable=\"true\">"
            + "    <bpmn:startEvent id=\"start\">"
            + "      <bpmn:extensionElements><vendor:property /></bpmn:extensionElements>"
            + "    </bpmn:startEvent>"
            + "  </bpmn:process>"
            + "</bpmn:definitions>",
        vendorSchemaLocation);
  }

  private static BpmnModelInstance parse(final String xml) {
    return Bpmn.readModelFromStream(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
  }

  private static String colorOf(final BpmnModelInstance model) {
    final StartEvent start = model.getModelElementById("start");
    return start
        .getExtensionElements()
        .getDomElement()
        .getChildElements()
        .get(0)
        .getAttribute("color");
  }
}
