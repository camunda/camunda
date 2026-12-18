/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.cluster;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** A node-local lifecycle state and the time it began. */
public record PhysicalTenantLifecycleStatus(
    PhysicalTenantLifecycleState state, Instant since, @Nullable String error) {}
