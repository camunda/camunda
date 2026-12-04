/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.distribution;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ObjectProperty;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook;

/** The hook of a command distribution for one trigger. */
public final class PersistedDistributionHook extends UnpackedObject implements DbValue {

  private final ObjectProperty<CommandDistributionHook> hookProperty =
      new ObjectProperty<>("hook", new CommandDistributionHook());

  public PersistedDistributionHook() {
    super(1);
    declareProperty(hookProperty);
  }

  public PersistedDistributionHook setHook(final CommandDistributionHook hook) {
    hookProperty.getValue().copyFrom(hook);
    return this;
  }

  /**
   * @return the hook, backed by this object: copy it to keep it beyond the next read of this object
   */
  public CommandDistributionHook getHook() {
    return hookProperty.getValue();
  }
}
