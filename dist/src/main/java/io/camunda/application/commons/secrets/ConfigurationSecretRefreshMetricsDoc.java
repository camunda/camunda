/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import io.camunda.zeebe.util.micrometer.ExtendedMeterDocumentation;
import io.camunda.zeebe.util.micrometer.PartitionKeyNames;
import io.micrometer.common.docs.KeyName;
import io.micrometer.core.instrument.Meter.Type;

/** Meters about the refresh of the configuration secrets of each physical tenant. */
@SuppressWarnings("NullableProblems")
public enum ConfigurationSecretRefreshMetricsDoc implements ExtendedMeterDocumentation {
  /** Set while a refresh of a configuration secret is failing */
  FAILING {
    @Override
    public String getDescription() {
      return "Set while a refresh of a configuration secret is failing, with the reason";
    }

    @Override
    public String getName() {
      return "camunda.secret.config.refresh.failing";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {
        PartitionKeyNames.PHYSICAL_TENANT,
        RefreshKeyNames.REFERENCE,
        RefreshKeyNames.CLIENT,
        RefreshKeyNames.REASON
      };
    }
  },

  /** When this node last applied a change to a configuration secret */
  LAST_APPLIED {
    @Override
    public String getDescription() {
      return "When this node last applied a change to a configuration secret";
    }

    @Override
    public String getName() {
      return "camunda.secret.config.refresh.last.applied";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public String getBaseUnit() {
      return "seconds";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {PartitionKeyNames.PHYSICAL_TENANT, RefreshKeyNames.REFERENCE};
    }
  };

  @SuppressWarnings("NullableProblems")
  public enum RefreshKeyNames implements KeyName {
    /** The reference, such as {@code secret:es-password}, or the file a client reads */
    REFERENCE {
      @Override
      public String asString() {
        return "reference";
      }
    },

    /** The client that uses the reference, or {@code startup} for one only read on startup */
    CLIENT {
      @Override
      public String asString() {
        return "client";
      }
    },

    /** Why the refresh failed, such as {@code not_found} */
    REASON {
      @Override
      public String asString() {
        return "reason";
      }
    }
  }
}
