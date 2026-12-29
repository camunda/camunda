/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.executionlimit;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbByte;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.engine.state.mutable.MutableExecutionCounterState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final class DbExecutionCounterState implements MutableExecutionCounterState {

  private final DbLong instanceKey = new DbLong();
  private final DbByte counterKind = new DbByte();
  private final DbString elementIdKey = new DbString();
  private final DbCompositeKey<DbLong, DbCompositeKey<DbByte, DbString>> counterKey =
      new DbCompositeKey<>(instanceKey, new DbCompositeKey<>(counterKind, elementIdKey));
  private final ColumnFamily<
          DbCompositeKey<DbLong, DbCompositeKey<DbByte, DbString>>, ExecutionCounterValue>
      counters;
  private final ExecutionCounterValue firstActivation = new ExecutionCounterValue();

  public DbExecutionCounterState(
      final ZeebeDb<ZbColumnFamilies> db, final TransactionContext transactionContext) {
    counters =
        db.createColumnFamily(
            ZbColumnFamilies.EXECUTION_COUNTERS,
            transactionContext,
            counterKey,
            new ExecutionCounterValue());
    firstActivation.increment();
  }

  @Override
  public ActivationCount get(
      final long processInstanceKey,
      final ExecutionCounterKind kind,
      final DirectBuffer elementId) {
    wrapKey(processInstanceKey, kind, elementId);
    final var counter = counters.get(counterKey);
    return counter == null ? ActivationCount.EMPTY : counter.snapshot();
  }

  @Override
  public void increment(
      final long processInstanceKey,
      final ExecutionCounterKind kind,
      final DirectBuffer elementId) {
    wrapKey(processInstanceKey, kind, elementId);
    final var counter = counters.get(counterKey);
    if (counter == null) {
      counters.upsert(counterKey, firstActivation);
    } else {
      counter.increment();
      counters.upsert(counterKey, counter);
    }
  }

  @Override
  public void markBreach(
      final long processInstanceKey,
      final ExecutionCounterKind kind,
      final DirectBuffer elementId) {
    wrapKey(processInstanceKey, kind, elementId);
    final var counter = getOrCreate();
    counter.markBreach();
    counters.upsert(counterKey, counter);
  }

  @Override
  public void clearBreach(
      final long processInstanceKey,
      final ExecutionCounterKind kind,
      final DirectBuffer elementId) {
    wrapKey(processInstanceKey, kind, elementId);
    clearOpenIncident();
  }

  @Override
  public void moveBreach(
      final long processInstanceKey,
      final ExecutionCounterKind kind,
      final DirectBuffer source,
      final DirectBuffer target) {
    if (source.equals(target)) {
      return;
    }
    wrapKey(processInstanceKey, kind, source);
    if (!clearOpenIncident()) {
      throw new IllegalStateException(
          "Cannot move a missing execution limit incident in process instance "
              + processInstanceKey);
    }
    wrapKey(processInstanceKey, kind, target);
    final var counter = getOrCreate();
    counter.addOpenIncident();
    counters.upsert(counterKey, counter);
  }

  @Override
  public void removeAll(final long processInstanceKey) {
    instanceKey.wrapLong(processInstanceKey);
    counters.whileEqualPrefix(instanceKey, counters::deleteExisting);
  }

  private ExecutionCounterValue getOrCreate() {
    final var counter = counters.get(counterKey);
    return counter == null ? new ExecutionCounterValue() : counter;
  }

  private boolean clearOpenIncident() {
    final var counter = counters.get(counterKey);
    if (counter == null || !counter.clearBreach()) {
      return false;
    }
    if (counter.hasNoActivationsOrIncidents()) {
      counters.deleteExisting(counterKey);
    } else {
      counters.upsert(counterKey, counter);
    }
    return true;
  }

  private void wrapKey(
      final long processInstanceKey,
      final ExecutionCounterKind kind,
      final DirectBuffer elementId) {
    instanceKey.wrapLong(processInstanceKey);
    counterKind.wrapByte(kind.code());
    elementIdKey.wrapBuffer(elementId);
  }
}
