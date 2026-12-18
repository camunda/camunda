/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import io.camunda.exporter.tasks.incident.IncidentQueueState;
import io.camunda.webapps.schema.entities.usertask.TaskEntity.TaskImplementation;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(Include.NON_DEFAULT)
public final class ExporterMetadata {
  private static final Logger LOGGER = LoggerFactory.getLogger(ExporterMetadata.class);
  private static final AtomicLongFieldUpdater<ExporterMetadata> INCIDENT_POSITION_SETTER =
      AtomicLongFieldUpdater.newUpdater(ExporterMetadata.class, "lastIncidentUpdatePosition");
  private static final int UNSET_POSITION = -1;

  @JsonIgnore private final ObjectWriter objectWriter;
  @JsonIgnore private final ObjectReader objectReader;
  private volatile long lastIncidentUpdatePosition = UNSET_POSITION;
  private final Map<Integer, Long> lastStorageOrdinalIncidentUpdatePositions =
      new ConcurrentHashMap<>();
  @JsonIgnore private volatile long lastFlushedPosition = UNSET_POSITION;
  private Map<TaskImplementation, Long> firstUserTaskKeys =
      new HashMap<>(
          Map.of(
              TaskImplementation.ZEEBE_USER_TASK,
              (long) UNSET_POSITION,
              TaskImplementation.JOB_WORKER,
              (long) UNSET_POSITION));
  private long firstProcessMessageSubscriptionKey = UNSET_POSITION;

  public ExporterMetadata(final ObjectMapper objectMapper) {
    // Specialized reader/writer for this class for efficiency
    objectWriter = objectMapper.writerFor(ExporterMetadata.class);
    objectReader = objectMapper.readerForUpdating(this);
  }

  public long getLastIncidentUpdatePosition() {
    return lastIncidentUpdatePosition;
  }

  public void setLastIncidentUpdatePosition(final long lastIncidentUpdatePosition) {
    INCIDENT_POSITION_SETTER.updateAndGet(
        this, prev -> updateLastIncidentUpdatePositionMonotonic(lastIncidentUpdatePosition, prev));
  }

  @JsonInclude(Include.NON_EMPTY)
  public Map<Integer, Long> getLastStorageOrdinalIncidentUpdatePositions() {
    return lastStorageOrdinalIncidentUpdatePositions;
  }

  public void setLastStorageOrdinalIncidentUpdatePositions(
      final Map<Integer, Long> lastStorageOrdinalIncidentUpdatePositions) {
    for (final var entry : lastStorageOrdinalIncidentUpdatePositions.entrySet()) {
      this.lastStorageOrdinalIncidentUpdatePositions.compute(
          entry.getKey(),
          (key, prev) ->
              updateOrdinalLastIncidentUpdatePositionMonotonic(
                  key, entry.getValue(), prev == null ? UNSET_POSITION : prev));
    }
  }

  @JsonIgnore
  public IncidentQueueState getIncidentQueueState() {
    return IncidentQueueState.of(
        lastIncidentUpdatePosition == UNSET_POSITION ? null : lastIncidentUpdatePosition,
        Map.copyOf(lastStorageOrdinalIncidentUpdatePositions));
  }

  public void setIncidentQueueState(final IncidentQueueState queueState) {
    if (queueState.fromPosition() != null) {
      setLastIncidentUpdatePosition(queueState.fromPosition());
    }
    setLastStorageOrdinalIncidentUpdatePositions(queueState.storageOrdinalFromPositions());
  }

  @JsonIgnore
  public long getLastFlushedPosition() {
    return lastFlushedPosition;
  }

  @JsonIgnore
  public void setLastFlushedPosition(final long lastFlushedPosition) {
    this.lastFlushedPosition = lastFlushedPosition;
  }

  public long getFirstUserTaskKey(final TaskImplementation implementation) {
    return firstUserTaskKeys.get(implementation);
  }

  public void setFirstUserTaskKey(final TaskImplementation implementation, final long userTaskKey) {
    if (firstUserTaskKeys.get(implementation) == UNSET_POSITION) {
      firstUserTaskKeys.put(implementation, userTaskKey);
    }
  }

  public Map<TaskImplementation, Long> getFirstUserTaskKeys() {
    return firstUserTaskKeys;
  }

  public void setFirstUserTaskKeys(final Map<TaskImplementation, Long> firstUserTaskKeys) {
    this.firstUserTaskKeys = firstUserTaskKeys;
  }

  public long getFirstProcessMessageSubscriptionKey() {
    return firstProcessMessageSubscriptionKey;
  }

  public void setFirstProcessMessageSubscriptionKey(final long processMessageSubscriptionKey) {
    if (firstProcessMessageSubscriptionKey == UNSET_POSITION) {
      firstProcessMessageSubscriptionKey = processMessageSubscriptionKey;
    }
  }

  public boolean keyIsBeforeFirstProcessMessageSubscriptionKey(final long key) {
    return getFirstProcessMessageSubscriptionKey() == UNSET_POSITION
        || key < getFirstProcessMessageSubscriptionKey();
  }

  public void deserialize(final byte[] bytes) {
    try {
      objectReader.readValue(bytes);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // TODO: cache serialized version and only re-serialize if values have changed
  public byte[] serialize() {
    try {
      return objectWriter.writeValueAsBytes(this);
    } catch (final JsonProcessingException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        lastIncidentUpdatePosition, firstUserTaskKeys, firstProcessMessageSubscriptionKey);
  }

  @Override
  public boolean equals(final Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    final ExporterMetadata that = (ExporterMetadata) o;
    return lastIncidentUpdatePosition == that.lastIncidentUpdatePosition
        && Objects.equals(
            lastStorageOrdinalIncidentUpdatePositions,
            that.lastStorageOrdinalIncidentUpdatePositions)
        && firstUserTaskKeys == that.firstUserTaskKeys
        && firstProcessMessageSubscriptionKey == that.firstProcessMessageSubscriptionKey;
  }

  @Override
  public String toString() {
    return "ExporterMetadata{"
        + "lastIncidentUpdatePosition="
        + lastIncidentUpdatePosition
        + ", lastOrdinalIncidentUpdatePositions="
        + lastStorageOrdinalIncidentUpdatePositions
        + ", firstUserTaskKeys="
        + firstUserTaskKeys
        + ", firstProcessMessageSubscriptionKey="
        + firstProcessMessageSubscriptionKey
        + '}';
  }

  private long updateLastIncidentUpdatePositionMonotonic(
      final long newLastIncidentUpdatePosition, final long prev) {
    return updateMonotonic(
        newLastIncidentUpdatePosition,
        prev,
        () ->
            LOGGER.warn(
                """
                Expected to update the last incident update position {} to a greater value, but got {}; \
                will ignore this update, but this could indicate a bug""",
                prev,
                newLastIncidentUpdatePosition));
  }

  private long updateOrdinalLastIncidentUpdatePositionMonotonic(
      final int storageOrdinal, final long newLastIncidentUpdatePosition, final long prev) {
    return updateMonotonic(
        newLastIncidentUpdatePosition,
        prev,
        () ->
            LOGGER.warn(
                """
          Expected to update the storage ordinal {} last incident update position {} to a greater value, but got {}; \
          will ignore this update, but this could indicate a bug""",
                storageOrdinal,
                prev,
                newLastIncidentUpdatePosition));
  }

  private long updateMonotonic(final long newValue, final long prev, final Runnable logWarning) {
    if (prev > newValue) {
      logWarning.run();
      return prev;
    }

    return newValue;
  }
}
