/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.metrics;

import io.camunda.zeebe.util.micrometer.ExtendedMeterDocumentation;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.common.docs.KeyName;
import io.micrometer.core.instrument.Meter.Type;

/** {@link EngineMetricsDoc} documents all workflow engine specific metrics. */
@SuppressWarnings("NullableProblems")
public enum EngineMetricsDoc implements ExtendedMeterDocumentation {
  /** Number of created (root) process instances */
  CREATED_ROOT_PROCESS_INSTANCES {
    private static final KeyName[] KEY_NAMES = new KeyName[] {EngineKeyNames.CREATION_MODE};

    @Override
    public String getName() {
      return "zeebe.process.instance.creations.total";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public String getDescription() {
      return "Number of created (root) process instances";
    }

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of process element instance events */
  ELEMENT_INSTANCE_EVENTS {
    private static final KeyName[] KEY_NAMES =
        new KeyName[] {
          EngineKeyNames.ACTION, EngineKeyNames.ELEMENT_TYPE, EngineKeyNames.EVENT_TYPE
        };

    @Override
    public String getDescription() {
      return "Number of process element instance events";
    }

    @Override
    public String getName() {
      return "zeebe.element.instance.events.total";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of executed (root) process instances */
  EXECUTED_EVENTS {
    private static final KeyName[] KEY_NAMES =
        new KeyName[] {
          EngineKeyNames.ACTION, EngineKeyNames.ELEMENT_TYPE, EngineKeyNames.ORGANIZATION_ID
        };

    @Override
    public String getDescription() {
      return "Number of executed (root) process instances";
    }

    @Override
    public String getName() {
      return "zeebe.executed.instances.total";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },
  /** Number of evaluated DMN elements including required decisions */
  EVALUATED_DMN_ELEMENTS {
    private static final KeyName[] KEY_NAMES =
        new KeyName[] {EngineKeyNames.ACTION, EngineKeyNames.ORGANIZATION_ID};

    @Override
    public String getDescription() {
      return "Number of evaluated DMN elements including required decisions";
    }

    @Override
    public String getName() {
      return "zeebe.evaluated.dmn.elements.total";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of currently active process instances */
  ACTIVE_PROCESS_INSTANCES {
    private static final KeyName[] KEY_NAMES = new KeyName[] {EngineKeyNames.ORGANIZATION_ID};

    @Override
    public String getDescription() {
      return "Number of currently active process instances";
    }

    @Override
    public String getName() {
      return "zeebe.active.instances.count";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of distinct active tenants seen since last broker start */
  ACTIVE_TENANTS {
    private static final KeyName[] KEY_NAMES = new KeyName[] {EngineKeyNames.ORGANIZATION_ID};

    @Override
    public String getDescription() {
      return "Number of distinct active tenants seen since last broker start";
    }

    @Override
    public String getName() {
      return "zeebe.active.tenants.count";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of banned instances */
  BANNED_INSTANCES {
    @Override
    public String getDescription() {
      return "Number of banned instances";
    }

    @Override
    public String getName() {
      return "zeebe.banned.instances.count";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Current number of buffered messages */
  BUFFERED_MESSAGES {
    @Override
    public String getDescription() {
      return "Current number of buffered messages";
    }

    @Override
    public String getName() {
      return "zeebe.buffered.messages.count";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of incident events */
  INCIDENT_EVENTS {
    @Override
    public String getDescription() {
      return "Number of incident events";
    }

    @Override
    public String getName() {
      return "zeebe.incident.events.total";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {EngineKeyNames.INCIDENT_ACTION};
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of pending incidents */
  PENDING_INCIDENTS {
    @Override
    public String getDescription() {
      return "Number of pending incidents";
    }

    @Override
    public String getName() {
      return "zeebe.pending.incidents.total";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of job events */
  JOB_EVENTS {
    @Override
    public String getDescription() {
      return "Number of job events";
    }

    @Override
    public String getName() {
      return "zeebe.job.events.total";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {EngineKeyNames.JOB_ACTION};
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  ACTIVATABLE_JOBS {
    @Override
    public String getDescription() {
      return "Current number of jobs that are activatable but not yet activated or pushed to a worker";
    }

    @Override
    public String getName() {
      return "zeebe.job.activatable.count";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of unique deployed process definitions (distinct BPMN process IDs) */
  DEPLOYED_PROCESS_DEFINITIONS {
    @Override
    public String getDescription() {
      return "Number of unique deployed process definitions (distinct BPMN process IDs)";
    }

    @Override
    public String getName() {
      return "zeebe.process.definitions.count";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Total size in bytes of all deployed versions of each process definition */
  PROCESS_DEFINITION_RESOURCE_SIZE {
    private static final KeyName[] KEY_NAMES =
        new KeyName[] {ProcessDefinitionKeyNames.BPMN_PROCESS_ID};

    @Override
    public String getDescription() {
      return "Total size in bytes of all deployed versions of each process definition";
    }

    @Override
    public String getName() {
      return "zeebe.process.definition.resource.size.bytes";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getKeyNames() {
      return KEY_NAMES;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of cached process definitions reclaimed by the GC under memory pressure */
  PROCESS_CACHE_COLLECTED {
    @Override
    public String getDescription() {
      return "Number of cached process definitions reclaimed by the GC under memory pressure";
    }

    @Override
    public String getName() {
      return "zeebe.process.cache.collected.total";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  },

  /** Number of process definitions currently draining (deleted, awaiting last instance) */
  DRAINING_PROCESS_DEFINITIONS {
    @Override
    public String getDescription() {
      return "Number of process definitions currently draining (deleted, awaiting last instance)";
    }

    @Override
    public String getName() {
      return "zeebe.process.definitions.draining.count";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getAdditionalKeyNames() {
      return PartitionKeyNames.values();
    }
  };

  /** Tags/label values possibly used by the engine metrics. */
  public enum EngineKeyNames implements KeyName {
    /**
     * Specifies the way in which the root process instance was created, e.g. at a specific element,
     * at the default start event, etc.
     *
     * <p>See {@link CreationMode} for possible values.
     */
    CREATION_MODE {
      @Override
      public String asString() {
        return "creation_mode";
      }
    },

    /**
     * The processing action that modified the given series; see {@link EngineAction} for possible
     * values.
     */
    ACTION {
      @Override
      public String asString() {
        return "action";
      }
    },

    /** The possible actions performed on an incident; see {@link IncidentAction} for more. */
    INCIDENT_ACTION {
      @Override
      public String asString() {
        return "action";
      }
    },

    /**
     * The BPMN element type which trigger the modification of the given meter. See {@link
     * io.camunda.zeebe.protocol.record.value.BpmnElementType} for values.
     */
    ELEMENT_TYPE {
      @Override
      public String asString() {
        return "type";
      }
    },

    /**
     * The {@link io.camunda.zeebe.protocol.record.value.BpmnEventType} which triggered the
     * modification to the meter.
     */
    EVENT_TYPE {
      @Override
      public String asString() {
        return "eventType";
      }
    },

    /** The possible actions performed on a job; see {@link JobAction} for possible values. */
    JOB_ACTION {
      @Override
      public String asString() {
        return "action";
      }
    },

    /** The type of the job that triggered the job event */
    JOB_TYPE {
      @Override
      public String asString() {
        return "type";
      }
    },

    /**
     * Specifies the kind of job triggered the event, e.g. service task related, user tasks, etc.
     *
     * <p>See {@link io.camunda.zeebe.protocol.record.value.JobKind} for possible values
     */
    JOB_KIND {
      @Override
      public String asString() {
        return "job_kind";
      }
    },

    /**
     * Metrics that are annotated with this label are vitally important for usage tracking and
     * data-based decision-making as part of Camunda's SaaS offering.
     *
     * <p>DO NOT REMOVE this label from existing metrics without previous discussion within the
     * team.
     *
     * <p>At the same time, NEW METRICS MAY NOT NEED THIS label. In that case, it is preferable to
     * not add this label to a metric as Prometheus best practices warn against using labels with a
     * high cardinality of possible values.
     */
    ORGANIZATION_ID {
      @Override
      public String asString() {
        return "organizationId";
      }
    }
  }

  public enum CreationMode {
    CREATION_AT_DEFAULT_START_EVENT,
    CREATION_AT_GIVEN_ELEMENT;

    @Override
    public String toString() {
      return name().toLowerCase();
    }
  }

  public enum EngineAction {
    ACTIVATED,
    COMPLETED,
    TERMINATED,
    EVALUATED_SUCCESSFULLY,
    EVALUATED_FAILED;

    @Override
    public String toString() {
      return name().toLowerCase();
    }
  }

  public enum IncidentAction {
    CREATED,
    RESOLVED;

    @Override
    public String toString() {
      return name().toLowerCase();
    }
  }

  public enum ProcessDefinitionKeyNames implements KeyName {
    /** The BPMN process ID of the process definition */
    BPMN_PROCESS_ID {
      @Override
      public String asString() {
        return "bpmnProcessId";
      }
    }
  }

  public enum JobAction {
    CREATED("created"),
    ACTIVATED("activated"),
    /**
     * A leased job skipped by an activation requested without a lease. Operators watch this as the
     * lease-collision signal, so the label stays {@code "skipped"} even though the constant is not:
     * panel 13 of {@code monitor/grafana/zeebe.json} keys its orange row highlight on {@code
     * action="skipped"}. Renaming the label means changing that dashboard in the same PR.
     */
    SKIPPED_LEASED("skipped"),
    /** A job skipped because one of its secret references is not cached yet. */
    SKIPPED_UNCACHED_SECRET("skipped uncached secret"),
    TIMED_OUT("timed out"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELED("canceled"),
    ERROR_THROWN("error thrown"),
    WORKERS_NOTIFIED("workers notified"),
    PUSHED("pushed");

    private final String label;

    JobAction(final String label) {
      this.label = label;
    }

    public String getLabel() {
      return label;
    }
  }
}
