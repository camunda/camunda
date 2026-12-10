/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.record.value;

/**
 * The lifecycle status of a storage ordinal. A storage ordinal moves through the statuses in the
 * order they are declared here.
 */
public enum StorageOrdinalStatus {
  /** The storage ordinal is created, but it is not yet assigned to new entities. */
  PENDING,

  /** The storage ordinal is the current one, new entities are assigned to it. */
  ACTIVE,

  /**
   * The storage ordinal was rolled over. No new entities are assigned to it, but entities that
   * already have it can still be in progress.
   */
  CLOSED,

  /** All entities of the storage ordinal are finished, so its data does not change anymore. */
  COMPLETED,

  /** The deletion of the data of the storage ordinal is in progress. */
  DELETING,

  /** The data of the storage ordinal is purged from all systems. */
  PURGED
}
