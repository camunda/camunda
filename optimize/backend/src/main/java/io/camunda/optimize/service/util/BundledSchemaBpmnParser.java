/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.util;

import io.camunda.optimize.util.LogUtil;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import org.camunda.bpm.model.bpmn.BpmnModelInstance;
import org.camunda.bpm.model.bpmn.impl.BpmnParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Parses BPMN models and validates them only against the BPMN schema bundled with the model API.
 * Unlike {@link org.camunda.bpm.model.bpmn.Bpmn#readModelFromStream(InputStream)}, it ignores the
 * {@code xsi:schemaLocation} and {@code xsi:noNamespaceSchemaLocation} hints in the model, so a
 * model parses the same way whatever hints it carries. When {@link
 * #FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY} is {@code true}, it reads models with {@link
 * org.camunda.bpm.model.bpmn.Bpmn#readModelFromStream(InputStream)} instead.
 */
public final class BundledSchemaBpmnParser extends BpmnParser {

  /**
   * System property that, when {@code true}, makes parsing follow the {@code xsi:schemaLocation}
   * hints in a model. Off by default. When on, the parser fetches the hinted schemas, including
   * remote ones, restricted only by the {@code javax.xml.accessExternalSchema} system property.
   * Same name as the property of the Zeebe BPMN model in later versions.
   */
  public static final String FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY =
      "camunda.security.bpmn.follow-schema-location-hints";

  private static final Logger LOG = LoggerFactory.getLogger(BundledSchemaBpmnParser.class);
  private static final String XSI_NS = "http://www.w3.org/2001/XMLSchema-instance";
  private static final String BPMN20_NS = "http://www.omg.org/spec/BPMN/20100524/MODEL";
  private static final String JAXP_SCHEMA_LANGUAGE =
      "http://java.sun.com/xml/jaxp/properties/schemaLanguage";
  private static final String JAXP_SCHEMA_SOURCE =
      "http://java.sun.com/xml/jaxp/properties/schemaSource";

  private static final BundledSchemaBpmnParser INSTANCE = new BundledSchemaBpmnParser();

  private BundledSchemaBpmnParser() {}

  public static BpmnModelInstance readModelFromStream(final InputStream stream) {
    final boolean followHints = Boolean.getBoolean(FOLLOW_SCHEMA_LOCATION_HINTS_PROPERTY);
    final BpmnModelInstance model =
        followHints
            ? org.camunda.bpm.model.bpmn.Bpmn.readModelFromStream(stream)
            : INSTANCE.parseModelFromStream(stream);
    try {
      logSchemaLocationHints(model, followHints);
    } catch (final RuntimeException e) {
      LOG.debug("Could not log the schema location hints of a parsed BPMN model", e);
    }
    return model;
  }

  private static void logSchemaLocationHints(
      final BpmnModelInstance model, final boolean followHints) {
    if (!followHints && !LOG.isDebugEnabled()) {
      return;
    }
    final Document document = (Document) model.getDocument().getDomSource().getNode();
    final List<String> hints = new ArrayList<>();
    final NodeList elements = document.getElementsByTagName("*");
    for (int i = 0; i < elements.getLength(); i++) {
      final Element element = (Element) elements.item(i);
      final String[] pairs = element.getAttributeNS(XSI_NS, "schemaLocation").trim().split("\\s+");
      for (int j = 0; j + 1 < pairs.length; j += 2) {
        if (!BPMN20_NS.equals(pairs[j])) {
          hints.add(LogUtil.sanitizeLogMessage(pairs[j] + " " + pairs[j + 1]));
        }
      }
      final String noNamespaceHint = element.getAttributeNS(XSI_NS, "noNamespaceSchemaLocation");
      if (!noNamespaceHint.isEmpty()) {
        hints.add(LogUtil.sanitizeLogMessage("(no namespace) " + noNamespaceHint));
      }
    }
    if (hints.isEmpty()) {
      return;
    }

    final List<String> processIds = new ArrayList<>();
    final NodeList processes = document.getElementsByTagNameNS(BPMN20_NS, "process");
    for (int i = 0; i < processes.getLength(); i++) {
      processIds.add(((Element) processes.item(i)).getAttribute("id"));
    }
    final String message =
        "The BPMN model with process ids {} has xsi:schemaLocation hints for namespaces other"
            + " than BPMN: {}. Following hints is {}.";
    if (followHints) {
      LOG.warn(message, processIds, hints, "enabled");
    } else {
      LOG.debug(message, processIds, hints, "disabled");
    }
  }

  @Override
  protected void configureFactory(final DocumentBuilderFactory dbf) {
    super.configureFactory(dbf);
    final Schema bundledSchema = compile((String) dbf.getAttribute(JAXP_SCHEMA_SOURCE));
    dbf.setAttribute(JAXP_SCHEMA_LANGUAGE, null);
    dbf.setAttribute(JAXP_SCHEMA_SOURCE, null);
    // only turns off DTD validation, which models don't use; the schema below still validates
    dbf.setValidating(false);
    dbf.setSchema(bundledSchema);
  }

  @Override
  protected String resolveAccessExternalSchemaProperty() {
    return "";
  }

  private static Schema compile(final String... schemaLocations) {
    final Source[] sources =
        Arrays.stream(schemaLocations).map(StreamSource::new).toArray(Source[]::new);
    try {
      return SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI).newSchema(sources);
    } catch (final SAXException e) {
      throw new IllegalStateException("Unable to compile the bundled BPMN schema", e);
    }
  }
}
