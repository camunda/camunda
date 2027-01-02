/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.descriptors.template;

import static io.camunda.webapps.schema.descriptors.ComponentNames.OPERATE;

import io.camunda.webapps.schema.descriptors.AbstractTemplateDescriptor;
import io.camunda.webapps.schema.descriptors.ProcessInstanceDependant;
import io.camunda.webapps.schema.descriptors.backup.Prio3Backup;
import java.util.OptionalInt;

public class PostImporterQueueTemplate extends AbstractTemplateDescriptor
    implements ProcessInstanceDependant, Prio3Backup {

  public static final String INDEX_NAME = "post-importer-queue";

  public static final String ID = "id";
  public static final String KEY = "key";
  public static final String PROCESS_INSTANCE_KEY = "processInstanceKey";
  public static final String ACTION_TYPE = "actionType";
  public static final String CREATION_TIME = "creationTime";
  public static final String INTENT = "intent";
  public static final String PARTITION_ID = "partitionId";
  public static final String ROOT_PROCESS_INSTANCE_KEY = "rootProcessInstanceKey";
  public static final String STORAGE_ORDINAL = "storageOrdinal";

  public PostImporterQueueTemplate(final String indexPrefix, final boolean isElasticsearch) {
    super(indexPrefix, isElasticsearch);
  }

  @Override
  public String getIndexName() {
    return INDEX_NAME;
  }

  @Override
  public String getVersion() {
    return "8.3.0";
  }

  @Override
  public OptionalInt getDefaultShardCount() {
    return OptionalInt.of(1);
  }

  @Override
  public String getComponentName() {
    return OPERATE.toString();
  }
}
