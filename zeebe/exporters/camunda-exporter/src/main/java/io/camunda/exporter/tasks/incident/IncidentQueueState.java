/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

public record IncidentQueueState(long fromPosition) {
  public static IncidentQueueState of(final long position) {
    return new IncidentQueueState(position);
  }

  public static IncidentQueueState none() {
    return of(-1L);
  }
}
