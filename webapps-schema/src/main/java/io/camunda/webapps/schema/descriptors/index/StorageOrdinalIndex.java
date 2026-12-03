/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.descriptors.index;

import static io.camunda.webapps.schema.descriptors.ComponentNames.CAMUNDA;

import io.camunda.webapps.schema.descriptors.AbstractIndexDescriptor;
import io.camunda.webapps.schema.descriptors.backup.Prio1Backup;

/** Holds one document per storage ordinal, recording where the ordinal is in its lifecycle. */
public class StorageOrdinalIndex extends AbstractIndexDescriptor implements Prio1Backup {

  public static final String INDEX_NAME = "storage-ordinal";
  public static final String INDEX_VERSION = "8.11.0";

  public static final String ID = "id";
  public static final String STORAGE_ORDINAL = "storageOrdinal";
  public static final String STATE = "state";
  public static final String CREATED_AT = "createdAt";

  public StorageOrdinalIndex(final String indexPrefix, final boolean isElasticsearch) {
    super(indexPrefix, isElasticsearch);
  }

  @Override
  public String getIndexName() {
    return INDEX_NAME;
  }

  @Override
  public String getVersion() {
    return INDEX_VERSION;
  }

  @Override
  public String getComponentName() {
    return CAMUNDA.toString();
  }
}
