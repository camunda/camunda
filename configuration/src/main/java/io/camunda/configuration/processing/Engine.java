/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.processing;

import static io.camunda.zeebe.engine.EngineConfiguration.DEFAULT_MAX_PROCESS_DEPTH;

import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.UnifiedConfigurationHelper.BackwardsCompatibilityMode;
import io.camunda.configuration.processing.engine.Distribution;
import io.camunda.configuration.processing.engine.EngineBatchOperation;
import io.camunda.configuration.processing.engine.EngineCaches;
import io.camunda.configuration.processing.engine.EngineExecutionLimit;
import io.camunda.configuration.processing.engine.EngineJob;
import io.camunda.configuration.processing.engine.EngineMappings;
import io.camunda.configuration.processing.engine.EngineMessages;
import io.camunda.configuration.processing.engine.EngineSecrets;
import io.camunda.configuration.processing.engine.EngineStartup;
import io.camunda.configuration.processing.engine.EngineStorageOrdinals;
import io.camunda.configuration.processing.engine.EngineValidators;
import java.util.Set;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

public class Engine {
  private static final String PREFIX = "camunda.processing.engine";

  private static final Set<String> LEGACY_MAX_PROCESS_DEPTH_PROPERTIES =
      Set.of("zeebe.broker.experimental.engine.maxProcessDepth");

  /** Configuration properties for the engine's distribution settings. */
  @NestedConfigurationProperty private Distribution distribution = new Distribution();

  /** Configuration properties for the engine's batch operation settings. */
  @NestedConfigurationProperty
  private EngineBatchOperation batchOperations = new EngineBatchOperation();

  @NestedConfigurationProperty private EngineJob job = new EngineJob();

  /** Configuration properties for the engine's BPMN execution limits. */
  @NestedConfigurationProperty
  private EngineExecutionLimit executionLimit = new EngineExecutionLimit();

  /** Configuration properties for the engine's caches. */
  @NestedConfigurationProperty private EngineCaches caches = new EngineCaches();

  /** Configuration properties for the engine's message TTL checker. */
  @NestedConfigurationProperty private EngineMessages messages = new EngineMessages();

  /** Configuration properties for the engine's BPMN/DMN validators. */
  @NestedConfigurationProperty private EngineValidators validators = new EngineValidators();

  /** Configuration properties for the engine's secret resolution scheduler. */
  @NestedConfigurationProperty private EngineSecrets secrets = new EngineSecrets();

  @NestedConfigurationProperty
  private EngineStorageOrdinals storageOrdinals = new EngineStorageOrdinals();

  /** Configuration properties for the engine's mapping resolution strategy. */
  @NestedConfigurationProperty private EngineMappings mappings = new EngineMappings();

  /** Configuration properties applied by the engine on startup. */
  @NestedConfigurationProperty private EngineStartup startup = new EngineStartup();

  /**
   * Configures the maximum depth of nested call activities allowed before an incident is raised, to
   * guard against unbounded process recursion.
   */
  private int maxProcessDepth = DEFAULT_MAX_PROCESS_DEPTH;

  public Distribution getDistribution() {
    return distribution;
  }

  public void setDistribution(final Distribution distribution) {
    this.distribution = distribution;
  }

  public EngineBatchOperation getBatchOperations() {
    return batchOperations;
  }

  public void setBatchOperations(final EngineBatchOperation batchOperations) {
    this.batchOperations = batchOperations;
  }

  public EngineJob getJob() {
    return job;
  }

  public void setJob(final EngineJob job) {
    this.job = job;
  }

  public EngineExecutionLimit getExecutionLimit() {
    return executionLimit;
  }

  public void setExecutionLimit(final EngineExecutionLimit executionLimit) {
    this.executionLimit = executionLimit;
  }

  public EngineCaches getCaches() {
    return caches;
  }

  public void setCaches(final EngineCaches caches) {
    this.caches = caches;
  }

  public EngineStartup getStartup() {
    return startup;
  }

  public void setStartup(final EngineStartup startup) {
    this.startup = startup;
  }

  public EngineMessages getMessages() {
    return messages;
  }

  public void setMessages(final EngineMessages messages) {
    this.messages = messages;
  }

  public EngineValidators getValidators() {
    return validators;
  }

  public void setValidators(final EngineValidators validators) {
    this.validators = validators;
  }

  public EngineSecrets getSecrets() {
    return secrets;
  }

  public void setSecrets(final EngineSecrets secrets) {
    this.secrets = secrets;
  }

  public EngineMappings getMappings() {
    return mappings;
  }

  public void setMappings(final EngineMappings mappings) {
    this.mappings = mappings;
  }

  public int getMaxProcessDepth() {
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".max-process-depth",
        maxProcessDepth,
        Integer.class,
        BackwardsCompatibilityMode.SUPPORTED,
        LEGACY_MAX_PROCESS_DEPTH_PROPERTIES);
  }

  public void setMaxProcessDepth(final int maxProcessDepth) {
    this.maxProcessDepth = maxProcessDepth;
  }

  public EngineStorageOrdinals getStorageOrdinals() {
    return storageOrdinals;
  }

  public void setStorageOrdinals(final EngineStorageOrdinals storageOrdinals) {
    this.storageOrdinals = storageOrdinals;
  }
}
