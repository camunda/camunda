/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.metrics;

import io.camunda.zeebe.util.micrometer.ExtendedMeterDocumentation;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.common.docs.KeyName;
import io.micrometer.core.instrument.Meter.Type;
import java.time.Duration;
import java.util.stream.Stream;

/** Object store meters. */
@SuppressWarnings("NullableProblems")
public enum ObjectStoreMetricsDoc implements ExtendedMeterDocumentation {

  /** Number of object store requests currently in flight */
  INFLIGHT {
    @Override
    public String getDescription() {
      return "Number of object store requests currently in flight; streaming reads count until"
          + " their stream is closed";
    }

    @Override
    public String getName() {
      return "zeebe.backup.object.store.inflight";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {MetricKeyName.OPERATION};
    }
  },

  /** Transfer budget shared across all partitions of one tenant on this broker. */
  INFLIGHT_LIMIT {
    @Override
    public String getDescription() {
      return "Maximum concurrent object store transfers, shared with file backups";
    }

    @Override
    public String getName() {
      return "zeebe.backup.object.store.inflight.limit";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {PartitionKeyNames.PHYSICAL_TENANT};
    }
  },

  /** Duration of object store requests */
  REQUEST_DURATION {
    @Override
    public String getDescription() {
      return "Duration of object store requests; streaming reads are measured until their stream"
          + " is closed";
    }

    @Override
    public String getName() {
      return "zeebe.backup.object.store.request.duration";
    }

    @Override
    public Type getType() {
      return Type.TIMER;
    }

    @Override
    public String getBaseUnit() {
      return "ms";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {MetricKeyName.OPERATION, MetricKeyName.OUTCOME};
    }

    @Override
    public Duration[] getTimerSLOs() {
      return Stream.of(5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5_000, 10_000, 30_000, 60_000)
          .map(s -> Duration.ofMillis(s.longValue()))
          .toArray(Duration[]::new);
    }
  },

  /** Distinct keys in successful batch deletes, including missing objects */
  DELETE_BATCH_KEYS {
    @Override
    public String getDescription() {
      return "Number of distinct keys per successful batch delete, including missing objects";
    }

    @Override
    public String getName() {
      return "zeebe.backup.object.store.delete.batch.keys";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }
  },

  /** Number of object bytes transferred to or from the object store */
  BYTES_TRANSFERRED {
    @Override
    public String getDescription() {
      return "Number of object bytes transferred to or from the object store";
    }

    @Override
    public String getName() {
      return "zeebe.backup.object.store.bytes.transferred";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public String getBaseUnit() {
      return "bytes";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {MetricKeyName.OPERATION, MetricKeyName.DIRECTION};
    }
  };

  @SuppressWarnings("NullableProblems")
  public enum MetricKeyName implements KeyName {
    /** The object store operation, see {@link Operation} */
    OPERATION("operation"),
    /** The outcome of the request, see {@link Outcome} */
    OUTCOME("outcome"),
    /** The direction of the transfer, see {@link Direction} */
    DIRECTION("direction");

    private final String key;

    MetricKeyName(final String key) {
      this.key = key;
    }

    @Override
    public String asString() {
      return key;
    }
  }

  public enum Operation {
    PUT("put"),
    PUT_FILE("put_file"),
    PUT_STAGED_FILE("put_staged_file"),
    GET("get"),
    GET_TO_FILE("get_to_file"),
    OPEN_STREAM("open_stream"),
    GET_RANGE("get_range"),
    OPEN_RANGE("open_range"),
    HEAD("head"),
    LIST("list"),
    DELETE("delete"),
    DELETE_BATCH("delete_batch"),
    DELETE_PREFIX("delete_prefix"),
    AWAIT_REPLICATION("await_replication");

    private final String value;

    Operation(final String value) {
      this.value = value;
    }

    public String getValue() {
      return value;
    }
  }

  public enum Outcome {
    /** The request succeeded */
    OK("ok"),
    /** The requested object did not exist */
    NOT_FOUND("not_found"),
    /** The request failed with an exception */
    ERROR("error");

    private final String value;

    Outcome(final String value) {
      this.value = value;
    }

    public String getValue() {
      return value;
    }
  }

  public enum Direction {
    UPLOAD("upload"),
    DOWNLOAD("download");

    private final String value;

    Direction(final String value) {
      this.value = value;
    }

    public String getValue() {
      return value;
    }
  }
}
