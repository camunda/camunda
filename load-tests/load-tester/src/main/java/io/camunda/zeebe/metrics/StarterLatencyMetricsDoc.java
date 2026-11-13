/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metrics;

import io.camunda.zeebe.metrics.StarterMetricsDoc.StarterMetricKeyNames;
import io.camunda.zeebe.util.micrometer.ExtendedMeterDocumentation;
import io.micrometer.common.docs.KeyName;
import io.micrometer.core.instrument.Meter.Type;
import java.time.Duration;

public enum StarterLatencyMetricsDoc implements ExtendedMeterDocumentation {
  /**
   * The data availability latency when starting process instances. It measures the time from
   * instance creation to the time the instance can be queried.
   */
  DATA_AVAILABILITY_LATENCY {
    private static final KeyName[] KEY_NAMES = new KeyName[] {StarterMetricKeyNames.PARTITION};

    private static final Duration[] BUCKETS = {
      Duration.ofMillis(500),
      Duration.ofSeconds(1),
      Duration.ofMillis(2500),
      Duration.ofSeconds(5),
      Duration.ofSeconds(10),
      Duration.ofSeconds(15),
      Duration.ofSeconds(30),
      Duration.ofSeconds(45),
      Duration.ofSeconds(60),
      Duration.ofSeconds(90),
    };

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public String getDescription() {
      return "The data availability latency when starting process instances. It measures the time from instance creation to the time the instance can be queried.";
    }

    @Override
    public String getName() {
      return "starter.data.availability.latency";
    }

    @Override
    public Type getType() {
      return Type.TIMER;
    }

    @Override
    public Duration[] getTimerSLOs() {
      return BUCKETS;
    }
  },

  /**
   * The data availability query duration. It measures the individual time for each search query
   * which we use to track the data availability of a process instance creation.
   */
  DATA_AVAILABILITY_QUERY_DURATION {

    private static final Duration[] BUCKETS = {
      Duration.ofMillis(500),
      Duration.ofSeconds(1),
      Duration.ofMillis(2500),
      Duration.ofSeconds(5),
      Duration.ofSeconds(10),
      Duration.ofSeconds(15),
      Duration.ofSeconds(30),
      Duration.ofSeconds(45),
      Duration.ofSeconds(60),
      Duration.ofSeconds(90),
    };

    @Override
    public String getDescription() {
      return "The data availability query duration. It measures the individual time for each search query, which we use to track the data availability of a process instance creation.";
    }

    @Override
    public String getName() {
      return "starter.data.availability.query.duration";
    }

    @Override
    public Type getType() {
      return Type.TIMER;
    }

    @Override
    public Duration[] getTimerSLOs() {
      return BUCKETS;
    }
  },

  /**
   * The response latency when starting process instances. It measures the time from sending the
   * request to receiving the response.
   */
  RESPONSE_LATENCY {
    private static final Duration[] BUCKETS = {
      Duration.ofMillis(10),
      Duration.ofMillis(25),
      Duration.ofMillis(50),
      Duration.ofMillis(75),
      Duration.ofMillis(100),
      Duration.ofMillis(250),
      Duration.ofMillis(300),
      Duration.ofMillis(400),
      Duration.ofMillis(500),
      Duration.ofMillis(750),
      Duration.ofSeconds(1),
      Duration.ofMillis(2500),
      Duration.ofSeconds(5),
      Duration.ofMillis(7500),
      Duration.ofSeconds(10),
      Duration.ofSeconds(15),
      Duration.ofSeconds(30)
    };

    @Override
    public String getDescription() {
      return "The response latency when starting process instances. It measures the time from sending the request to receiving the response.";
    }

    @Override
    public String getName() {
      return "starter.response.latency";
    }

    @Override
    public Type getType() {
      return Type.TIMER;
    }

    @Override
    public Duration[] getTimerSLOs() {
      return BUCKETS;
    }
  },

  /**
   * The latency of read benchmark queries executed against the Camunda cluster, labeled with the
   * outcome of the query and, for failures, the type of the error.
   */
  READ_BENCHMARK {
    private static final KeyName[] KEY_NAMES =
        new KeyName[] {
          StarterLatencyMetricKeyNames.QUERY_NAME,
          ResultMetricKeyNames.OUTCOME,
          ResultMetricKeyNames.ERROR
        };

    private static final Duration[] BUCKETS = {
      Duration.ofMillis(10),
      Duration.ofMillis(15),
      Duration.ofMillis(25),
      Duration.ofMillis(50),
      Duration.ofMillis(75),
      Duration.ofMillis(100),
      Duration.ofMillis(150),
      Duration.ofMillis(250),
      Duration.ofMillis(500),
      Duration.ofMillis(750),
      Duration.ofMillis(1000),
      Duration.ofMillis(1500),
      Duration.ofMillis(2500),
      Duration.ofMillis(5000),
      Duration.ofMillis(10000),
      Duration.ofMillis(15000)
    };

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public String getDescription() {
      return "The latency of read benchmark queries executed against the Camunda cluster, labeled with the outcome and the error type of failed queries.";
    }

    @Override
    public String getName() {
      return "starter.read.benchmark";
    }

    @Override
    public Type getType() {
      return Type.TIMER;
    }

    @Override
    public Duration[] getTimerSLOs() {
      return BUCKETS;
    }
  },

  PENDING_PROCESS_INSTANCES {

    @Override
    public String getDescription() {
      return "The number of tracked process instances that have been started by the starter, but are not yet available for querying. Only a sample of the started instances is tracked, see starter.data.availability.sampling.percentage.";
    }

    @Override
    public String getName() {
      return "starter.data.availability.pending.process.instances";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }
  },

  SAMPLING_PERCENTAGE {

    @Override
    public String getDescription() {
      return "The percentage of started process instances whose data availability is tracked: every n-th instance of each partition, derived from the starter rate and the configured sampling percentage, so at least one instance per second at the configured rate.";
    }

    @Override
    public String getName() {
      return "starter.data.availability.sampling.percentage";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }
  },

  /**
   * The number of process instances that were removed from the awaiting list because they were not
   * found within the maximum availability duration (the top latency bucket). These are still
   * recorded in {@link #DATA_AVAILABILITY_LATENCY} so a plateau at the limit stays visible, but
   * this counter separates true timeouts from instances that were genuinely found at the limit.
   */
  DATA_AVAILABILITY_TIMED_OUT {
    private static final KeyName[] KEY_NAMES = new KeyName[] {StarterMetricKeyNames.PARTITION};

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public String getDescription() {
      return "The number of process instances removed from the awaiting list because they were not found within the maximum availability duration.";
    }

    @Override
    public String getName() {
      return "starter.data.availability.timed.out";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }
  },

  /**
   * The number of availability checks whose result page was full, i.e. every instance of a full
   * batch was found. A check queries at most one page of the oldest pending instances, so a full
   * page means the number of confirmed instances per check hit its cap and the next check runs
   * immediately.
   */
  DATA_AVAILABILITY_FULL_PAGE {
    @Override
    public String getDescription() {
      return "The number of availability checks whose result page was full, meaning the confirmed instances per check hit the batch limit.";
    }

    @Override
    public String getName() {
      return "starter.data.availability.full.page";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }
  };

  public enum StarterLatencyMetricKeyNames implements KeyName {
    /** The name of the query being benchmarked */
    QUERY_NAME {
      @Override
      public String asString() {
        return "query";
      }
    },
  }
}
