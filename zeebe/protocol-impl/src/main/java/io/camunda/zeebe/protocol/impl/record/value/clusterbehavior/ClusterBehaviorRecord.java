/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.clusterbehavior;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.value.ClusterBehaviorRecordValue;
import org.jspecify.annotations.NullMarked;

/**
 * The behavior version commit: the cluster behavior that a partition commits, in its serialized
 * form {@link ClusterBehaviorValue}. The command and the event carry the same value.
 *
 * <p>The nested value keeps the properties that a newer version added to it as long as the record
 * is copied as a whole. Decoding it with {@link #toClusterBehavior()} and setting it again with
 * {@link #setClusterBehavior(ClusterBehavior)} drops them.
 */
@MsgpackObject
@NullMarked
public final class ClusterBehaviorRecord extends MsgpackBufferValue<ClusterBehaviorRecord>
    implements MsgpackRecordValue, ClusterBehaviorRecordValue {

  final ClusterBehaviorValue clusterBehavior = new ClusterBehaviorValue();
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public ClusterBehaviorValue getClusterBehavior() {
    return clusterBehavior;
  }

  /**
   * Decodes the cluster behavior of the commit. The result lacks the properties that a newer
   * version added to the value: to forward the commit, pass the record on whole instead of setting
   * the result on a new record.
   */
  public ClusterBehavior toClusterBehavior() {
    return clusterBehavior.toClusterBehavior();
  }

  /** Sets the cluster behavior of the commit, replacing the previous one. */
  public ClusterBehaviorRecord setClusterBehavior(final ClusterBehavior clusterBehavior) {
    this.clusterBehavior.setClusterBehavior(clusterBehavior);
    return this;
  }

  @Override
  protected MsgpackCodec<ClusterBehaviorRecord> codec() {
    return ClusterBehaviorRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<ClusterBehaviorRecord> ops() {
    return ClusterBehaviorRecordOps.INSTANCE;
  }
}
