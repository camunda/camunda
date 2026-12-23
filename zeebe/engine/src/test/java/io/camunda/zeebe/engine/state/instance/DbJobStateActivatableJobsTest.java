/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbForeignKey;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbNil;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.db.impl.DbTenantAwareKey;
import io.camunda.zeebe.db.impl.DbTenantAwareKey.PlacementType;
import io.camunda.zeebe.engine.state.immutable.JobState.State;
import io.camunda.zeebe.engine.state.mutable.MutableJobState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ProcessingStateExtension.class)
final class DbJobStateActivatableJobsTest {

  private static final String OTHER_TENANT = "other-tenant";

  private ZeebeDb<ZbColumnFamilies> zeebeDb;
  private TransactionContext transactionContext;
  private MutableProcessingState processingState;
  private MutableJobState jobState;

  @BeforeEach
  void setUp() {
    jobState = processingState.getJobState();
  }

  @Test
  void shouldNotTrackChangesBeforeTrackingIsEnabled() {
    // given
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);

    // when
    createActivatable(1L, record);

    // then
    assertThat(jobState.countActivatableJobs()).isEqualTo(1);
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isZero();
  }

  @Test
  void shouldCountNewActivatableJob() {
    // given
    jobState.activatableJobsTracker().enable();
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);

    // when
    createActivatable(1L, record);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(1);
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isZero();
  }

  @Test
  void shouldNotCountTheSameJobTwice() {
    // given
    jobState.activatableJobsTracker().enable();
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);
    createActivatable(1L, record);
    jobState.activatableJobsTracker().takeUncommittedDelta();

    // when
    jobState.makeJobActivatableByPriority(
        record.getTypeBuffer(), 1L, record.getTenantId(), record.getPriority());

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isZero();
    assertThat(jobState.countActivatableJobs()).isEqualTo(1);
  }

  @Test
  void shouldCountActivation() {
    // given
    jobState.activatableJobsTracker().enable();
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);
    createActivatable(1L, record);
    jobState.activatableJobsTracker().takeUncommittedDelta();

    // when
    jobState.activate(1L, record);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(-1);
    assertThat(jobState.countActivatableJobs()).isZero();
  }

  @Test
  @SuppressWarnings("deprecation")
  void shouldCountLegacyCreateAndRemoval() {
    // given
    jobState.activatableJobsTracker().enable();
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);

    // when
    jobState.create(1L, record);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(1);

    // when
    jobState.activate(1L, record);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(-1);
    assertThat(jobState.countActivatableJobs()).isZero();
  }

  @Test
  void shouldCountOnceWhenLegacyColumnFamilyIsDrained() {
    // given: a scan over the empty legacy column family flips it to drained
    jobState.activatableJobsTracker().enable();
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);
    jobState.forEachActivatableJobs(
        record.getTypeBuffer(), List.of(TenantOwned.DEFAULT_TENANT_IDENTIFIER), (key, job) -> true);
    createActivatable(1L, record);
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(1);
    // a leftover legacy entry for the same job: only a drained flag that took effect skips it
    seedLegacyEntry(1L, record);

    // when
    jobState.activate(1L, record);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(-1);
  }

  private void seedLegacyEntry(final long key, final JobRecord record) {
    final var jobKey = new DbLong();
    final var typeKey = new DbString();
    final var tenantKey = new DbString();
    final var legacyKey =
        new DbTenantAwareKey<>(
            tenantKey,
            new DbCompositeKey<>(typeKey, new DbForeignKey<>(jobKey, ZbColumnFamilies.JOBS)),
            PlacementType.SUFFIX);
    final var legacyColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.JOB_ACTIVATABLE, transactionContext, legacyKey, DbNil.INSTANCE);
    jobKey.wrapLong(key);
    typeKey.wrapBuffer(record.getTypeBuffer());
    tenantKey.wrapString(record.getTenantId());
    legacyColumnFamily.insert(legacyKey, DbNil.INSTANCE);
  }

  @Test
  void shouldNotChangeOnPriorityUpdate() {
    // given
    jobState.activatableJobsTracker().enable();
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);
    createActivatable(1L, record);
    jobState.activatableJobsTracker().takeUncommittedDelta();

    // when
    jobState.updateJobPriority(1L, 5);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isZero();
    assertThat(jobState.countActivatableJobs()).isEqualTo(1);
  }

  @Test
  void shouldCountSecretParkingAndResolution() {
    // given
    jobState.activatableJobsTracker().enable();
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);
    createActivatable(1L, record);
    jobState.activatableJobsTracker().takeUncommittedDelta();

    // when
    jobState.parkForSecretResolution(1L, record);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(-1);

    // when
    jobState.makeActivatableAfterSecretResolution(1L);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(1);
    assertThat(jobState.countActivatableJobs()).isEqualTo(1);
  }

  @Test
  @SuppressWarnings("deprecation")
  void shouldCountFailWithRetriesAndFailWithoutRetries() {
    // given
    jobState.activatableJobsTracker().enable();
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);
    jobState.create(1L, record);
    jobState.activatableJobsTracker().takeUncommittedDelta();

    // when: a failure with retries left makes the job activatable again, but it is still there
    record.setRetries(1);
    jobState.fail(1L, record);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isZero();
    assertThat(jobState.countActivatableJobs()).isEqualTo(1);

    // when: a failure without retries removes the job from the activatable index
    record.setRetries(0);
    jobState.fail(1L, record);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(-1);
    assertThat(jobState.countActivatableJobs()).isZero();
  }

  @Test
  void shouldNotCountRemovalOfAMissingEntry() {
    // given
    jobState.activatableJobsTracker().enable();
    final JobRecord record = newJobRecord(randomType(), TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);
    jobState.insertJobRecordActivatable(1L, record);

    // when
    jobState.makeJobNotActivatable(1L, record);

    // then
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isZero();
    assertThat(jobState.countActivatableJobs()).isZero();
  }

  @Test
  @SuppressWarnings("deprecation")
  void shouldCountJobsOfEveryTenantAndBothIndexes() {
    // given
    jobState.activatableJobsTracker().enable();
    final String type = randomType();
    final JobRecord legacyRecord = newJobRecord(type, TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);
    final JobRecord defaultTenantRecord =
        newJobRecord(type, TenantOwned.DEFAULT_TENANT_IDENTIFIER, 0);
    final JobRecord otherTenantRecord = newJobRecord(type, OTHER_TENANT, 5);

    // when
    jobState.create(1L, legacyRecord);
    createActivatable(2L, defaultTenantRecord);
    createActivatable(3L, otherTenantRecord);

    // then
    assertThat(jobState.countActivatableJobs()).isEqualTo(3);
    assertThat(jobState.activatableJobsTracker().takeUncommittedDelta()).isEqualTo(3);
  }

  @Test
  void shouldMatchTheIndexAfterAMixOfTransitions() {
    // given
    jobState.activatableJobsTracker().enable();
    final Random random = new Random(42);
    final List<String> types = List.of(randomType(), randomType());
    final List<String> tenants = List.of(TenantOwned.DEFAULT_TENANT_IDENTIFIER, OTHER_TENANT);
    final Map<Long, JobRecord> records = new HashMap<>();
    long nextKey = 1L;
    long trackedDelta = 0;

    // when
    for (int step = 0; step < 20; step++) {
      final int choice = random.nextInt(4);
      if (choice == 0 || records.isEmpty()) {
        final long key = nextKey++;
        final JobRecord record =
            newJobRecord(
                types.get(random.nextInt(types.size())),
                tenants.get(random.nextInt(tenants.size())),
                random.nextInt(5) - 1);
        records.put(key, record);
        createActivatable(key, record);
      } else {
        final long key = pickKey(records, random);
        final JobRecord record = records.get(key);
        final State state = jobState.getState(key);
        if (state == State.ACTIVATABLE && choice == 1) {
          jobState.activate(key, record);
        } else if (state == State.ACTIVATABLE && choice == 2) {
          jobState.parkForSecretResolution(key, record);
        } else if (state == State.ACTIVATABLE) {
          final int newPriority = random.nextInt(5) - 1;
          jobState.updateJobPriority(key, newPriority);
          // the state keeps its own copy, so the caller's record must follow the new priority
          record.setPriority(newPriority);
        } else if (state == State.WAITING_FOR_SECRET_RESOLUTION) {
          jobState.makeActivatableAfterSecretResolution(key);
        } else if (state == State.ACTIVATED) {
          jobState.delete(key, record);
          records.remove(key);
        }
      }
      trackedDelta += jobState.activatableJobsTracker().takeUncommittedDelta();
    }

    // then
    final long activatableJobs =
        records.keySet().stream().filter(key -> jobState.isInState(key, State.ACTIVATABLE)).count();
    assertThat(trackedDelta).isEqualTo(jobState.countActivatableJobs());
    assertThat(trackedDelta).isEqualTo(activatableJobs);
  }

  private void createActivatable(final long key, final JobRecord record) {
    jobState.insertJobRecordActivatable(key, record);
    jobState.makeJobActivatableByPriority(
        record.getTypeBuffer(), key, record.getTenantId(), record.getPriority());
  }

  private static long pickKey(final Map<Long, JobRecord> records, final Random random) {
    final List<Long> keys = records.keySet().stream().sorted().toList();
    return keys.get(random.nextInt(keys.size()));
  }

  private static String randomType() {
    return "type-" + UUID.randomUUID();
  }

  private static JobRecord newJobRecord(
      final String type, final String tenantId, final int priority) {
    final JobRecord record = new JobRecord();
    record.setType(type);
    record.setTenantId(tenantId);
    record.setPriority(priority);
    record.setRetries(2);
    record.setDeadline(256L);
    return record;
  }
}
