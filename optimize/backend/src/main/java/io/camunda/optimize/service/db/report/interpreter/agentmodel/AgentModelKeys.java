/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.report.interpreter.agentmodel;

/**
 * How agentRun reports key a model. The key is {@code provider:model}, so the same model served by
 * two providers stays two entries; the label is the model as the connector reports it. A missing
 * provider or model is replaced by {@link #UNKNOWN} on its own: a run without either is keyed
 * {@code unknown:unknown}, one with only the model missing {@code openai:unknown}. Per-model sums
 * then still add up to the total.
 *
 * <p>The provider is free text sent with the agent run, so a {@code :} or {@code %} in it is
 * percent-encoded. The first {@code :} of a key then always ends the provider, and two different
 * provider and model pairs never share a key. The model is left as is: model ids often contain a
 * {@code :}, such as {@code llama3:8b}.
 */
public final class AgentModelKeys {

  public static final String PROVIDER_AGGREGATION = "agentRunProvider";
  public static final String MODEL_AGGREGATION = "agentRunModel";
  public static final String UNKNOWN = "unknown";

  private AgentModelKeys() {}

  public static String key(final String provider, final String model) {
    return provider.replace("%", "%25").replace(":", "%3A") + ":" + model;
  }
}
