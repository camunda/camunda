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

import static io.camunda.zeebe.model.bpmn.impl.BpmnModelConstants.BPMN_20_SCHEMA_LOCATION;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.camunda.bpm.model.xml.impl.util.ReflectUtil;

/**
 * Parses like {@link BpmnParser} did before it validated only against the bundled schemas: the
 * bundled BPMN schema is the JAXP schema source, so Xerces also follows the {@code
 * xsi:schemaLocation} hints in a model.
 *
 * <p>Models that only parse because a hinted schema defaults or relaxes something need this parser.
 * Use it through {@link io.camunda.zeebe.model.bpmn.Bpmn#FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY}.
 */
public final class LegacyBpmnParser extends BpmnParser {

  private static final String JAXP_SCHEMA_SOURCE =
      "http://java.sun.com/xml/jaxp/properties/schemaSource";
  private static final String JAXP_SCHEMA_LANGUAGE =
      "http://java.sun.com/xml/jaxp/properties/schemaLanguage";

  @Override
  protected void configureFactory(final DocumentBuilderFactory dbf) {
    super.configureFactory(dbf);
    // undo what BpmnParser set, and set what it set before it validated only the bundled schemas
    dbf.setSchema(null);
    dbf.setValidating(true);
    dbf.setAttribute(JAXP_SCHEMA_LANGUAGE, XMLConstants.W3C_XML_SCHEMA_NS_URI);
    dbf.setAttribute(
        JAXP_SCHEMA_SOURCE,
        ReflectUtil.getResource(BPMN_20_SCHEMA_LOCATION, BpmnParser.class.getClassLoader())
            .toString());
  }

  @Override
  protected boolean followsSchemaLocationHints() {
    return true;
  }

  @Override
  protected String resolveAccessExternalSchemaProperty() {
    // the default of AbstractModelParser, so -Djavax.xml.accessExternalSchema still applies
    final String configured = System.getProperty(JAXP_ACCESS_EXTERNAL_SCHEMA_SYSTEM_PROPERTY);
    return configured != null ? configured : JAXP_ACCESS_EXTERNAL_SCHEMA_ALL;
  }
}
