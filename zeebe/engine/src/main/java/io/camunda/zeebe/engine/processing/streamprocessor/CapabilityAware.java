/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.streamprocessor;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;

/**
 * Opt-in declaration of the capability that a {@link TypedRecordProcessor} needs.
 *
 * <p>The primary gate (see {@code Engine#process}) asks the {@link EngineCapabilityGate} before it
 * calls the processor. While the capability is disabled the command is rejected with {@code
 * INVALID_STATE} and the processor is not called, so a processor that declares its capability does
 * not check it again.
 *
 * <p>The capability is declared by the processor itself and not in the catalog, so a backport of
 * the processor carries its gate with it.
 */
public interface CapabilityAware {

  String ERROR_MESSAGE_CAPABILITY_DISABLED =
      "Expected to process command '%s %s', but the capability '%s' is not enabled in the cluster.";

  /** The capability that must be enabled for the processor to process a command. */
  CapabilityCatalog capability();
}
