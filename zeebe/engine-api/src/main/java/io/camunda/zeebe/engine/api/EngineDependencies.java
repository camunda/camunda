/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.api;

import io.camunda.fanout.client.FanoutFactory;
import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.secretstore.SecretStoreRegistry;
import io.camunda.security.auth.BrokerRequestAuthorizationConverter;
import io.camunda.zeebe.clusterbehavior.tracker.ClusterBehaviorTracker;
import io.camunda.zeebe.engine.processing.streamprocessor.JobStreamer;
import io.camunda.zeebe.engine.processing.streamprocessor.ProbeNotifier;
import io.camunda.zeebe.util.FeatureFlags;

/**
 * The collaborators the broker provides to the engine of a partition.
 *
 * @param hubFanoutFactory the fan-out client that reads the feed of Hub; {@link
 *     FanoutFactories#NOT_CONNECTED} if the cluster is not connected to Hub
 */
public record EngineDependencies(
    int partitionCount,
    FeatureFlags featureFlags,
    JobStreamer jobStreamer,
    ProbeNotifier probeNotifier,
    SearchClientsProxy searchClientsProxy,
    BrokerRequestAuthorizationConverter authorizationConverter,
    SecretStoreRegistry secretStoreRegistry,
    ClusterBehaviorTracker clusterBehaviorTracker,
    FanoutFactory hubFanoutFactory) {}
