/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.time.Duration;

/**
 * Settings of {@link io.camunda.zeebe.suspender.DefinitionSuspensionMeter}, which suspends and
 * resumes a whole process definition with many running instances while the starter's workload keeps
 * running. See {@code load-tests/docs/definition-suspend-resume-load-test.md}.
 */
public class DefinitionSuspenderProperties {

  private boolean enabled = false;
  private boolean suspendEnabled = true;
  private SuspendMode suspendMode = SuspendMode.DEFINITION;
  private boolean includeProcessInstances = true;
  private boolean latestVersionOnly = false;
  private Target target = Target.OWN;
  private boolean recreateEachCycle = false;
  private int jobCount = 0;
  private int subscriptionCount = 0;
  private int userTaskCount = 0;
  private int timerCount = 0;
  private String bpmnPath = "bpmn/definition_suspend_target.bpmn";
  private String processId = "definitionSuspendTarget";
  private int versionCount = 1;
  private int deployRate = 2;
  private int instanceCount = 100_000;
  private int fillRate = 100;
  private int fillMaxInFlight = 200;
  private Duration quietBeforeSuspend = Duration.ofMinutes(15);
  private Duration visibilityTimeout = Duration.ofMinutes(10);
  private Duration holdDuration = Duration.ofMinutes(15);
  private Duration settle = Duration.ofMinutes(15);
  private int bufferedTimerCount = 0;
  private Duration bufferedTimerOffset = Duration.ofMinutes(5);
  private Duration bufferedTimerSpread = Duration.ofMinutes(1);
  private Duration batchPollInterval = Duration.ofSeconds(1);
  private Duration batchTimeout = Duration.ofMinutes(30);
  private int startEventRate = 0;
  private Duration startMessageTtl = Duration.ofMinutes(1);
  private Duration deployProbeInterval = Duration.ZERO;
  private Duration deployProbeTimeout = Duration.ofMinutes(5);

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(final boolean enabled) {
    this.enabled = enabled;
  }

  public boolean isSuspendEnabled() {
    return suspendEnabled;
  }

  public void setSuspendEnabled(final boolean suspendEnabled) {
    this.suspendEnabled = suspendEnabled;
  }

  public SuspendMode getSuspendMode() {
    return suspendMode;
  }

  public void setSuspendMode(final SuspendMode suspendMode) {
    this.suspendMode = suspendMode;
  }

  public Target getTarget() {
    return target;
  }

  public void setTarget(final Target target) {
    this.target = target;
  }

  public boolean isRecreateEachCycle() {
    return recreateEachCycle;
  }

  public void setRecreateEachCycle(final boolean recreateEachCycle) {
    this.recreateEachCycle = recreateEachCycle;
  }

  public int getJobCount() {
    return jobCount;
  }

  public void setJobCount(final int jobCount) {
    this.jobCount = jobCount;
  }

  public int getSubscriptionCount() {
    return subscriptionCount;
  }

  public void setSubscriptionCount(final int subscriptionCount) {
    this.subscriptionCount = subscriptionCount;
  }

  public int getUserTaskCount() {
    return userTaskCount;
  }

  public void setUserTaskCount(final int userTaskCount) {
    this.userTaskCount = userTaskCount;
  }

  public int getTimerCount() {
    return timerCount;
  }

  public void setTimerCount(final int timerCount) {
    this.timerCount = timerCount;
  }

  public boolean isIncludeProcessInstances() {
    return includeProcessInstances;
  }

  public void setIncludeProcessInstances(final boolean includeProcessInstances) {
    this.includeProcessInstances = includeProcessInstances;
  }

  public String getBpmnPath() {
    return bpmnPath;
  }

  public void setBpmnPath(final String bpmnPath) {
    this.bpmnPath = bpmnPath;
  }

  public String getProcessId() {
    return processId;
  }

  public void setProcessId(final String processId) {
    this.processId = processId;
  }

  public int getVersionCount() {
    return versionCount;
  }

  public void setVersionCount(final int versionCount) {
    this.versionCount = versionCount;
  }

  public int getDeployRate() {
    return deployRate;
  }

  public void setDeployRate(final int deployRate) {
    this.deployRate = deployRate;
  }

  public int getInstanceCount() {
    return instanceCount;
  }

  public void setInstanceCount(final int instanceCount) {
    this.instanceCount = instanceCount;
  }

  public int getFillRate() {
    return fillRate;
  }

  public void setFillRate(final int fillRate) {
    this.fillRate = fillRate;
  }

  public int getFillMaxInFlight() {
    return fillMaxInFlight;
  }

  public void setFillMaxInFlight(final int fillMaxInFlight) {
    this.fillMaxInFlight = fillMaxInFlight;
  }

  public Duration getQuietBeforeSuspend() {
    return quietBeforeSuspend;
  }

  public void setQuietBeforeSuspend(final Duration quietBeforeSuspend) {
    this.quietBeforeSuspend = quietBeforeSuspend;
  }

  public Duration getVisibilityTimeout() {
    return visibilityTimeout;
  }

  public void setVisibilityTimeout(final Duration visibilityTimeout) {
    this.visibilityTimeout = visibilityTimeout;
  }

  public Duration getHoldDuration() {
    return holdDuration;
  }

  public void setHoldDuration(final Duration holdDuration) {
    this.holdDuration = holdDuration;
  }

  public Duration getSettle() {
    return settle;
  }

  public void setSettle(final Duration settle) {
    this.settle = settle;
  }

  public int getBufferedTimerCount() {
    return bufferedTimerCount;
  }

  public void setBufferedTimerCount(final int bufferedTimerCount) {
    this.bufferedTimerCount = bufferedTimerCount;
  }

  public Duration getBufferedTimerOffset() {
    return bufferedTimerOffset;
  }

  public void setBufferedTimerOffset(final Duration bufferedTimerOffset) {
    this.bufferedTimerOffset = bufferedTimerOffset;
  }

  public Duration getBufferedTimerSpread() {
    return bufferedTimerSpread;
  }

  public void setBufferedTimerSpread(final Duration bufferedTimerSpread) {
    this.bufferedTimerSpread = bufferedTimerSpread;
  }

  public Duration getBatchPollInterval() {
    return batchPollInterval;
  }

  public void setBatchPollInterval(final Duration batchPollInterval) {
    this.batchPollInterval = batchPollInterval;
  }

  public Duration getBatchTimeout() {
    return batchTimeout;
  }

  public void setBatchTimeout(final Duration batchTimeout) {
    this.batchTimeout = batchTimeout;
  }

  /**
   * Whether the definition command suspends and resumes only the latest version, so its start
   * events are handed over to the previous version and back, instead of all versions.
   */
  public boolean isLatestVersionOnly() {
    return latestVersionOnly;
  }

  public void setLatestVersionOnly(final boolean latestVersionOnly) {
    this.latestVersionOnly = latestVersionOnly;
  }

  /**
   * Per second and start event type: messages published, signals broadcast and conditions evaluated
   * to start instances of the target through its start events. 0 sends none.
   */
  public int getStartEventRate() {
    return startEventRate;
  }

  public void setStartEventRate(final int startEventRate) {
    this.startEventRate = startEventRate;
  }

  /** Time to live of the start messages, so a message published during a handover is kept. */
  public Duration getStartMessageTtl() {
    return startMessageTtl;
  }

  public void setStartMessageTtl(final Duration startMessageTtl) {
    this.startMessageTtl = startMessageTtl;
  }

  /**
   * How often to deploy a new version of a small probe process and time until it is usable on every
   * partition. Deployments share their distribution queue with definition suspend and resume. 0
   * deploys none.
   */
  public Duration getDeployProbeInterval() {
    return deployProbeInterval;
  }

  public void setDeployProbeInterval(final Duration deployProbeInterval) {
    this.deployProbeInterval = deployProbeInterval;
  }

  /** How long a probe deployment may take to become usable on every partition. */
  public Duration getDeployProbeTimeout() {
    return deployProbeTimeout;
  }

  public void setDeployProbeTimeout(final Duration deployProbeTimeout) {
    this.deployProbeTimeout = deployProbeTimeout;
  }

  /** Expected time to create the given number of instances at {@link #getFillRate()}. */
  public Duration fillDuration(final int count) {
    return Duration.ofMillis((long) Math.ceil(count * 1000.0 / Math.max(1, fillRate)));
  }

  /** How the instances are suspended and resumed. */
  public enum SuspendMode {
    /** Suspends the definition, with its instances unless include-process-instances is off. */
    DEFINITION,
    /**
     * Suspends the active instances with a process instance batch operation, leaving the definition
     * active, like the instance suspension load test did.
     */
    INSTANCES
  }

  /** Which process the meter suspends. */
  public enum Target {
    /** A process the meter deploys and creates instances of itself. */
    OWN,
    /** The starter's process, with the instances the starter creates. */
    STARTER
  }
}
