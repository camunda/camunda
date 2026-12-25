/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.distribution;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook;
import org.jspecify.annotations.NullMarked;

/** The hook of a command distribution for one trigger. */
@MsgpackObject
@NullMarked
public final class PersistedDistributionHook extends MsgpackBufferValue<PersistedDistributionHook>
    implements DbValue {

  final CommandDistributionHook hook = new CommandDistributionHook();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public PersistedDistributionHook setHook(final CommandDistributionHook hook) {
    this.hook.copyFrom(hook);
    return this;
  }

  /**
   * @return the hook, backed by this object: copy it to keep it beyond the next read of this object
   */
  public CommandDistributionHook getHook() {
    return hook;
  }

  @Override
  protected MsgpackCodec<PersistedDistributionHook> codec() {
    return PersistedDistributionHookCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<PersistedDistributionHook> ops() {
    return PersistedDistributionHookOps.INSTANCE;
  }
}
