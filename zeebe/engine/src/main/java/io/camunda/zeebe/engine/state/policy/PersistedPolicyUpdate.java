/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.policy;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import org.jspecify.annotations.NullMarked;

/**
 * A policy update: its identifiers, without policy data, and how many chunks are buffered. It is
 * either open, or the update the engine discarded last.
 */
@MsgpackObject
@NullMarked
public final class PersistedPolicyUpdate extends MsgpackBufferValue<PersistedPolicyUpdate>
    implements DbValue {

  final PolicyUpdateRecord update = new PolicyUpdateRecord();
  int bufferedChunkCount = 0;
  long updateKey = -1L;
  boolean discarded = false;
  final UnknownProperties unknownProperties = new UnknownProperties();

  /** The identifiers of the update; its sections are empty. */
  public PolicyUpdateRecord getUpdate() {
    return update;
  }

  public PersistedPolicyUpdate setUpdate(final PolicyUpdateRecord chunk) {
    update
        .setPolicyId(chunk.getPolicyId())
        .setPolicyVersion(chunk.getPolicyVersion())
        .setBasePolicyVersion(chunk.getBasePolicyVersion())
        .setSeqNo(chunk.getSeqNo())
        .setUpdateId(chunk.getUpdateId())
        .setChunkCount(chunk.getChunkCount());
    return this;
  }

  /**
   * The key of the update, from its first buffered chunk. The identity commands of the update carry
   * it as internal operation reference, so a rejection of one of them can be traced back to the
   * update.
   */
  public long getUpdateKey() {
    return updateKey;
  }

  public PersistedPolicyUpdate setUpdateKey(final long updateKey) {
    this.updateKey = updateKey;
    return this;
  }

  public int getBufferedChunkCount() {
    return bufferedChunkCount;
  }

  public PersistedPolicyUpdate setBufferedChunkCount(final int bufferedChunkCount) {
    this.bufferedChunkCount = bufferedChunkCount;
    return this;
  }

  /** Whether the engine failed or canceled the update, rather than buffering it. */
  public boolean isDiscarded() {
    return discarded;
  }

  public PersistedPolicyUpdate setDiscarded(final boolean discarded) {
    this.discarded = discarded;
    return this;
  }

  /** Whether every chunk of the update is buffered, so it can be applied. */
  public boolean hasAllChunksBuffered() {
    return getBufferedChunkCount() == getUpdate().getChunkCount();
  }

  /**
   * Whether the update is being applied. Applying starts when its last chunk is buffered and ends
   * when its version is committed, which removes the update. While it is applied, its identity
   * commands may already be written, and nothing can undo them, so a new chunk must not fail the
   * update. The update still fails if one of its identity commands is rejected.
   */
  public boolean isApplying() {
    return hasAllChunksBuffered();
  }

  @Override
  protected MsgpackCodec<PersistedPolicyUpdate> codec() {
    return PersistedPolicyUpdateCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<PersistedPolicyUpdate> ops() {
    return PersistedPolicyUpdateOps.INSTANCE;
  }
}
