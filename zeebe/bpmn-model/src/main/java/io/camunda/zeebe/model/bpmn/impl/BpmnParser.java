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

import static io.camunda.zeebe.model.bpmn.impl.BpmnModelConstants.BPMN20_NS;
import static io.camunda.zeebe.model.bpmn.impl.BpmnModelConstants.BPMN_20_SCHEMA_LOCATION;

import io.camunda.zeebe.model.bpmn.Bpmn;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.validation.Schema;
import javax.xml.validation.SchemaFactory;
import org.camunda.bpm.model.xml.ModelValidationException;
import org.camunda.bpm.model.xml.impl.ModelImpl;
import org.camunda.bpm.model.xml.impl.parser.AbstractModelParser;
import org.camunda.bpm.model.xml.impl.util.ReflectUtil;
import org.camunda.bpm.model.xml.instance.DomDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * The parser used when parsing BPMN Files
 *
 * @author Daniel Meyer
 */
public class BpmnParser extends AbstractModelParser {

  private static final Logger LOG = LoggerFactory.getLogger(BpmnParser.class);
  private static final String XSI_NS = "http://www.w3.org/2001/XMLSchema-instance";

  public BpmnParser() {
    schemaFactory = SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI);
    addSchema(BPMN20_NS, BundledSchema.BPMN_20);
  }

  @Override
  protected void configureFactory(final DocumentBuilderFactory dbf) {
    super.configureFactory(dbf);
    // This only turns off DTD validation. Models are still validated against the schema set below.
    dbf.setValidating(false);
    dbf.setSchema(BundledSchema.BPMN_20);
  }

  @Override
  protected String resolveAccessExternalSchemaProperty() {
    return "";
  }

  @Override
  public BpmnModelInstanceImpl parseModelFromStream(final InputStream inputStream) {
    final BpmnModelInstanceImpl model =
        (BpmnModelInstanceImpl) super.parseModelFromStream(inputStream);
    try {
      logSchemaLocationHints(model);
    } catch (final RuntimeException e) {
      LOG.debug("Could not log the schema location hints of a parsed BPMN model", e);
    }
    return model;
  }

  protected boolean followsSchemaLocationHints() {
    return false;
  }

  private void logSchemaLocationHints(final BpmnModelInstanceImpl model) {
    final boolean followHints = followsSchemaLocationHints();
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
          hints.add(singleLine(pairs[j] + " " + pairs[j + 1]));
        }
      }
      final String noNamespaceHint = element.getAttributeNS(XSI_NS, "noNamespaceSchemaLocation");
      if (!noNamespaceHint.isEmpty()) {
        hints.add(singleLine("(no namespace) " + noNamespaceHint));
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

  private static String singleLine(final String hint) {
    return hint.replaceAll("\\p{Cntrl}", "_");
  }

  @Override
  public BpmnModelInstanceImpl getEmptyModel() {
    return (BpmnModelInstanceImpl) super.getEmptyModel();
  }

  @Override
  protected BpmnModelInstanceImpl createModelInstance(final DomDocument document) {
    return new BpmnModelInstanceImpl(
        (ModelImpl) Bpmn.INSTANCE.getBpmnModel(), Bpmn.INSTANCE.getBpmnModelBuilder(), document);
  }

  private static final class BundledSchema {
    private static final Schema BPMN_20 = compile(BPMN_20_SCHEMA_LOCATION);

    private static Schema compile(final String location) {
      final URL url = ReflectUtil.getResource(location, BpmnParser.class.getClassLoader());
      try {
        return SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI).newSchema(url);
      } catch (final SAXException e) {
        throw new ModelValidationException("Unable to compile schema " + url, e);
      }
    }
  }
}
