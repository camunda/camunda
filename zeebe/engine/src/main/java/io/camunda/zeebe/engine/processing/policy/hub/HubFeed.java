/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.client.FanoutFactory;
import org.jspecify.annotations.NullMarked;

/**
 * Where the engine of partition 1 reads the Hub feed of its physical tenant.
 *
 * @param factory creates an inbox each time partition 1 starts processing as leader
 * @param target the target whose feed the inbox reads
 */
@NullMarked
public record HubFeed(FanoutFactory factory, String target) {}
