/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import io.camunda.security.core.authz.TenantAccess;
import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbForeignKey;
import io.camunda.zeebe.db.impl.DbInt;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.engine.state.immutable.IncidentState;
import io.camunda.zeebe.engine.state.mutable.MutableIncidentState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.incident.IncidentRecord;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import java.util.function.ObjLongConsumer;

public final class DbIncidentState implements MutableIncidentState {

  public static final int MISSING_INCIDENT = -1;
  private static final String LOOP_DETECTION_ERROR_MESSAGE_PREFIX =
      "Expected to activate element '";

  /** incident key -> incident record */
  private final DbLong incidentKey;

  // we need two separate wrapper to not interfere with get and put
  // see https://github.com/zeebe-io/zeebe/issues/1916
  private final Incident incidentRead = new Incident();
  private final Incident incidentWrite = new Incident();
  private final ColumnFamily<DbLong, Incident> incidentColumnFamily;

  /** element instance key -> incident key */
  private final DbForeignKey<DbLong> elementInstanceKey;

  private final ColumnFamily<DbForeignKey<DbLong>, IncidentKey> processInstanceIncidentColumnFamily;

  /** job key -> incident key */
  private final DbForeignKey<DbLong> jobKey;

  private final ColumnFamily<DbForeignKey<DbLong>, IncidentKey> jobIncidentColumnFamily;
  private final IncidentKey incidentKeyValue = new IncidentKey();
  private final Incident incidentIndexRead = new Incident();
  private final DbLong loopDetectionProcessInstanceKey = new DbLong();
  private final DbString loopDetectionElementId = new DbString();
  private final DbCompositeKey<DbLong, DbString> loopDetectionIncidentKey;
  private final DbInt loopDetectionIncidentCount = new DbInt();
  private final ColumnFamily<DbCompositeKey<DbLong, DbString>, DbInt>
      loopDetectionIncidentColumnFamily;

  public DbIncidentState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb, final TransactionContext transactionContext) {
    incidentKey = new DbLong();
    incidentColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.INCIDENTS, transactionContext, incidentKey, incidentRead);

    elementInstanceKey = new DbForeignKey<>(new DbLong(), ZbColumnFamilies.ELEMENT_INSTANCE_KEY);
    processInstanceIncidentColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.INCIDENT_PROCESS_INSTANCES,
            transactionContext,
            elementInstanceKey,
            incidentKeyValue);

    jobKey = new DbForeignKey<>(new DbLong(), ZbColumnFamilies.JOBS);
    jobIncidentColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.INCIDENT_JOBS, transactionContext, jobKey, incidentKeyValue);

    loopDetectionIncidentKey =
        new DbCompositeKey<>(loopDetectionProcessInstanceKey, loopDetectionElementId);
    loopDetectionIncidentColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.LOOP_DETECTION_INCIDENTS,
            transactionContext,
            loopDetectionIncidentKey,
            loopDetectionIncidentCount);
  }

  @Override
  public void createIncident(final long incidentKey, final IncidentRecord incident) {
    this.incidentKey.wrapLong(incidentKey);
    incidentWrite.setRecord(incident);
    incidentColumnFamily.insert(this.incidentKey, incidentWrite);

    incidentKeyValue.set(incidentKey);
    if (isJobIncident(incident)) {
      jobKey.inner().wrapLong(incident.getJobKey());
      jobIncidentColumnFamily.insert(jobKey, incidentKeyValue);
    } else {
      elementInstanceKey.inner().wrapLong(incident.getElementInstanceKey());
      processInstanceIncidentColumnFamily.insert(elementInstanceKey, incidentKeyValue);
    }
  }

  @Override
  public void deleteIncident(final long key) {
    final IncidentRecord incidentRecord = getIncidentRecord(key);

    if (incidentRecord != null) {
      incidentColumnFamily.deleteExisting(incidentKey);

      if (isJobIncident(incidentRecord)) {
        jobKey.inner().wrapLong(incidentRecord.getJobKey());
        jobIncidentColumnFamily.deleteExisting(jobKey);
      } else {
        elementInstanceKey.inner().wrapLong(incidentRecord.getElementInstanceKey());
        processInstanceIncidentColumnFamily.deleteExisting(elementInstanceKey);
      }
    }
  }

  @Override
  public void migrateIncident(final long incidentKey, final IncidentRecord incident) {
    this.incidentKey.wrapLong(incidentKey);
    incidentWrite.setRecord(incident);
    incidentColumnFamily.update(this.incidentKey, incidentWrite);
  }

  @Override
  public IncidentRecord getIncidentRecord(final long incidentKey) {
    this.incidentKey.wrapLong(incidentKey);

    final Incident incident = incidentColumnFamily.get(this.incidentKey);
    if (incident != null) {
      return incident.getRecord();
    }
    return null;
  }

  @Override
  public IncidentRecord getIncidentRecord(
      final long incidentKey, final TenantAccess authorizedTenantIds) {
    final IncidentRecord incident = getIncidentRecord(incidentKey);
    if (incident != null && authorizedTenantIds.isAuthorizedForTenantId(incident.getTenantId())) {
      return incident;
    }
    return null;
  }

  @Override
  public boolean hasUnresolvedLoopDetectionIncident(
      final long processInstanceKey, final String elementId) {
    loopDetectionProcessInstanceKey.wrapLong(processInstanceKey);
    loopDetectionElementId.wrapString(elementId);
    final DbInt count = loopDetectionIncidentColumnFamily.get(loopDetectionIncidentKey);
    return count != null && count.getValue() > 0;
  }

  @Override
  public boolean indexLoopDetectionIncident(final IncidentRecord incident) {
    if (!isLoopDetectionIncident(incident)) {
      return false;
    }
    loopDetectionProcessInstanceKey.wrapLong(incident.getProcessInstanceKey());
    loopDetectionElementId.wrapBuffer(incident.getElementIdBuffer());
    final DbInt existing = loopDetectionIncidentColumnFamily.get(loopDetectionIncidentKey);
    final int newCount = existing == null ? 1 : existing.getValue() + 1;
    loopDetectionIncidentCount.wrapInt(newCount);
    loopDetectionIncidentColumnFamily.upsert(loopDetectionIncidentKey, loopDetectionIncidentCount);
    return true;
  }

  @Override
  public void unindexLoopDetectionIncident(final long key) {
    incidentKey.wrapLong(key);
    // The event value can already be backed by incidentRead, with the new migration fields.
    final var stored = incidentColumnFamily.get(incidentKey, () -> incidentIndexRead);
    if (stored == null || !isLoopDetectionIncident(stored.getRecord())) {
      return;
    }
    final var incident = stored.getRecord();
    loopDetectionProcessInstanceKey.wrapLong(incident.getProcessInstanceKey());
    loopDetectionElementId.wrapBuffer(incident.getElementIdBuffer());
    final DbInt existing = loopDetectionIncidentColumnFamily.get(loopDetectionIncidentKey);
    if (existing == null) {
      return;
    }
    final int newCount = existing.getValue() - 1;
    if (newCount > 0) {
      loopDetectionIncidentCount.wrapInt(newCount);
      loopDetectionIncidentColumnFamily.update(
          loopDetectionIncidentKey, loopDetectionIncidentCount);
    } else {
      loopDetectionIncidentColumnFamily.deleteExisting(loopDetectionIncidentKey);
    }
  }

  private static boolean isLoopDetectionIncident(final IncidentRecord incident) {
    return incident != null
        && incident.getErrorType() == ErrorType.CONDITION_ERROR
        && incident.getErrorMessage().startsWith(LOOP_DETECTION_ERROR_MESSAGE_PREFIX);
  }

  @Override
  public long getProcessInstanceIncidentKey(final long processInstanceKey) {
    elementInstanceKey.inner().wrapLong(processInstanceKey);

    final IncidentKey incidentKey = processInstanceIncidentColumnFamily.get(elementInstanceKey);

    if (incidentKey != null) {
      return incidentKey.get();
    }

    return MISSING_INCIDENT;
  }

  @Override
  public long getJobIncidentKey(final long jobKey) {
    this.jobKey.inner().wrapLong(jobKey);
    final IncidentKey incidentKey = jobIncidentColumnFamily.get(this.jobKey);

    if (incidentKey != null) {
      return incidentKey.get();
    }
    return MISSING_INCIDENT;
  }

  @Override
  public boolean isJobIncident(final IncidentRecord record) {
    return record.getJobKey() > 0;
  }

  @Override
  public void forExistingProcessIncident(
      final long elementInstanceKey, final ObjLongConsumer<IncidentRecord> resolver) {
    final long processIncidentKey = getProcessInstanceIncidentKey(elementInstanceKey);

    final boolean hasIncident = processIncidentKey != IncidentState.MISSING_INCIDENT;
    if (hasIncident) {
      final IncidentRecord incidentRecord = getIncidentRecord(processIncidentKey);
      resolver.accept(incidentRecord, processIncidentKey);
    }
  }

  @Override
  public long getIncidentCount() {
    return incidentColumnFamily.count();
  }
}
