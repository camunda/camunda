/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.descriptors.template;

import io.camunda.webapps.schema.descriptors.AbstractTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.ComponentNames;
import io.camunda.webapps.schema.descriptors.ProcessInstanceDependant;
import io.camunda.webapps.schema.descriptors.backup.Prio3Backup;
import java.util.Optional;

/**
 * Template descriptor for the {@code case} index, which holds a document per case and a child
 * document per stage of the case, joined by the {@code join} field. It is {@link
 * ProcessInstanceDependant} so the archiver and the history deletion handle it, and {@link
 * Prio3Backup} like the other entities that hang off a process instance.
 */
public class CaseTemplate extends AbstractTemplateDescriptor
    implements ProcessInstanceDependant, Prio3Backup {

  public static final String INDEX_NAME = "case";
  public static final String INDEX_VERSION = "8.11.0";

  public static final String CASE_KEY = "caseKey";
  public static final String PROCESS_DEFINITION_ID = "processDefinitionId";
  public static final String BUSINESS_ID = "businessId";
  public static final String TITLE = "title";
  public static final String STATE = "state";
  public static final String ELEMENT_ID = "elementId";
  public static final String NAME = "name";
  public static final String START = "start";
  public static final String ALTERNATIVE = "alternative";
  public static final String NEXT_STAGE_IDS = "nextStageIds";
  public static final String JOIN = "join";
  public static final String CASE_JOIN_RELATION = "case";
  public static final String STAGE_JOIN_RELATION = "stage";

  public CaseTemplate(final String indexPrefix, final boolean isElasticsearch) {
    super(indexPrefix, isElasticsearch);
  }

  @Override
  public String getIndexName() {
    return INDEX_NAME;
  }

  @Override
  public Optional<String> getTenantIdField() {
    return Optional.of(TENANT_ID);
  }

  @Override
  public String getVersion() {
    return INDEX_VERSION;
  }

  @Override
  public String getComponentName() {
    return ComponentNames.CAMUNDA.toString();
  }
}
