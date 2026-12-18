/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.incident;

import io.camunda.webapps.schema.entities.incident.IncidentState;
import java.util.Map;

/**
 * A batch of pending incident updates fetched from the post importer queue. The {@code
 * highestPosition} returns the greatest position of the updates fetched, and the states are keyed
 * by incident key.
 */
public record PendingIncidentUpdateBatch(
    long highestPosition, Map<Long, IncidentState> newIncidentStates) {}
