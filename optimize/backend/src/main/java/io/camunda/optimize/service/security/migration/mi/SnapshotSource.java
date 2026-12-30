/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration.mi;

/** Where the migration reads Management Identity from: the REST client, or a stub in tests. */
@FunctionalInterface
public interface SnapshotSource {

  Mi.Snapshot read() throws MiUnavailableException;
}
