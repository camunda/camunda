/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.cpu;

import io.camunda.zeebe.util.micrometer.ExtendedMeterDocumentation;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.common.docs.KeyName;
import io.micrometer.core.instrument.Meter.Type;
import org.jspecify.annotations.Nullable;

/**
 * Meters for per-physical-tenant CPU budget accounting and enforcement.
 *
 * <p>All meters are tagged by {@code physicalTenant}. In Prometheus, counters with base unit {@code
 * seconds} are exposed with a {@code _seconds_total} suffix, unitless counters with {@code _total},
 * and the limit gauge with {@code _cpus}.
 *
 * <p>Example PromQL queries:
 *
 * <ul>
 *   <li>CPU cores used by a tenant: {@code rate(camunda_cpu_budget_used_seconds_total[1m])}
 *   <li>Budget utilization ratio: {@code rate(camunda_cpu_budget_used_seconds_total[1m]) /
 *       camunda_cpu_budget_limit_cpus}
 *   <li>Fraction of wall time blocked: {@code rate(camunda_cpu_budget_blocked_seconds_total[1m])}
 *   <li>Fraction of periods blocked: {@code rate(camunda_cpu_budget_blocked_periods_total[1m]) /
 *       rate(camunda_cpu_budget_periods_total[1m])}
 *   <li>Rate of CPU debt generated (in cores): {@code
 *       rate(camunda_cpu_budget_debt_seconds_total[1m])}
 * </ul>
 */
@SuppressWarnings("NullableProblems")
public enum CpuBudgetMetricsDoc implements ExtendedMeterDocumentation {
  /** Total CPU time charged to the thread group of a physical tenant, in seconds. */
  USED {
    @Override
    public String getName() {
      return "camunda.cpu.budget.used";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public String getBaseUnit() {
      return "seconds";
    }

    @Override
    public String getDescription() {
      return "Total CPU time charged to the thread group of a physical tenant, in seconds. "
          + "Take rate() to obtain average CPU cores consumed and compare against "
          + "camunda_cpu_budget_limit_cpus.";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {PartitionKeyNames.PHYSICAL_TENANT};
    }
  },

  /** Configured CPU budget (quota) assigned to the thread group of a physical tenant, in CPUs. */
  LIMIT {
    @Override
    public String getName() {
      return "camunda.cpu.budget.limit";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public String getBaseUnit() {
      return "cpus";
    }

    @Override
    public String getDescription() {
      return "Current CPU budget assigned to the thread group of a physical tenant on this node, "
          + "in CPUs (share multiplied by local replicas).";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {PartitionKeyNames.PHYSICAL_TENANT};
    }
  },

  /** Total CPU debt generated whenever CPU used in a sample exceeds the sample's budget. */
  DEBT {
    @Override
    public String getName() {
      return "camunda.cpu.budget.debt";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public String getBaseUnit() {
      return "seconds";
    }

    @Override
    public String getDescription() {
      return "Total CPU time spent above the per-sample budget (debt generated) by a physical "
          + "tenant's thread group, in CPU-seconds. Take rate() to see how fast debt is being "
          + "generated.";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {PartitionKeyNames.PHYSICAL_TENANT};
    }
  },

  /** Total wall-clock time the thread group was blocked because its CPU budget was exhausted. */
  BLOCKED {
    @Override
    public String getName() {
      return "camunda.cpu.budget.blocked";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public String getBaseUnit() {
      return "seconds";
    }

    @Override
    public String getDescription() {
      return "Total wall-clock time a physical tenant's actor pool was blocked while its CPU "
          + "budget was exhausted, in seconds. Take rate() to obtain the fraction of wall time "
          + "spent blocked.";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {PartitionKeyNames.PHYSICAL_TENANT};
    }
  },

  /** Total number of CPU budget sampling periods completed for the thread group. */
  PERIODS {
    @Override
    public String getName() {
      return "camunda.cpu.budget.periods";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public @Nullable String getBaseUnit() {
      return null;
    }

    @Override
    public String getDescription() {
      return "Total number of CPU budget sampling periods completed for a physical tenant's "
          + "thread group. Pair with camunda_cpu_budget_blocked_periods_total to compute the "
          + "percentage of periods blocked.";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {PartitionKeyNames.PHYSICAL_TENANT};
    }
  },

  /** Number of CPU budget sampling periods during which the thread group was blocked. */
  BLOCKED_PERIODS {
    @Override
    public String getName() {
      return "camunda.cpu.budget.blocked.periods";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public @Nullable String getBaseUnit() {
      return null;
    }

    @Override
    public String getDescription() {
      return "Number of CPU budget sampling periods during which a physical tenant's actor pool "
          + "was blocked because its CPU budget debt was positive.";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {PartitionKeyNames.PHYSICAL_TENANT};
    }
  }
}
