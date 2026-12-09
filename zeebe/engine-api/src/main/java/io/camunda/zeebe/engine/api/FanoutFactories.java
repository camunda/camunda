/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.api;

import io.camunda.fanout.client.FanoutFactory;
import org.jspecify.annotations.NullMarked;

/** Fan-out factories for the feed of Hub. */
@NullMarked
public final class FanoutFactories {

  /**
   * The fan-out factory of a cluster that is not connected to Hub. It opens no inbox: the
   * configuration validation refuses a hub-managed physical tenant without {@code
   * camunda.hub.base-url}, so only a bug reaches it.
   */
  public static final FanoutFactory NOT_CONNECTED =
      target -> {
        throw new IllegalStateException(
            "Expected to read the feed of Hub for target '%s', but the cluster is not connected to Hub; set camunda.hub.base-url"
                .formatted(target));
      };

  private FanoutFactories() {}
}
