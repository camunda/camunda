/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.clusterbehavior;

import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.engine.state.mutable.MutableClusterBehaviorState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import org.jspecify.annotations.NullMarked;

/** Keeps the committed cluster behavior as a single entry under a constant key. */
@NullMarked
public final class DbClusterBehaviorState implements MutableClusterBehaviorState {

  private static final String KEY = "CURRENT";

  private final DbString key = new DbString();
  private final DbClusterBehavior stored = new DbClusterBehavior();
  private final ColumnFamily<DbString, DbClusterBehavior> columnFamily;

  public DbClusterBehaviorState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb, final TransactionContext transactionContext) {
    columnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.COMMITTED_CLUSTER_BEHAVIOR, transactionContext, key, stored);
  }

  @Override
  public ClusterBehaviorValue getCurrentClusterBehavior() {
    key.wrapString(KEY);
    final var found = columnFamily.get(key);
    final var copy = new ClusterBehaviorValue();
    if (found != null) {
      // the found value is only valid until the next read: hand out a copy
      copy.copyFrom(found.value());
    }
    return copy;
  }

  @Override
  public void setCurrentClusterBehavior(final ClusterBehaviorValue clusterBehavior) {
    // copies the bytes, including the properties this binary does not know
    stored.value().copyFrom(clusterBehavior);
    key.wrapString(KEY);
    columnFamily.upsert(key, stored);
  }
}
