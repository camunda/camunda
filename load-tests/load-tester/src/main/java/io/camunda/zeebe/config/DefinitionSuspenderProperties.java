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
  private boolean includeProcessInstances = true;
  private String bpmnPath = "bpmn/definition_suspend_target.bpmn";
  private String processId = "definitionSuspendTarget";
  private int instanceCount = 100_000;
  private int fillRate = 500;
  private int fillMaxInFlight = 200;
  private Duration fillMargin = Duration.ofMinutes(2);
  private Duration visibilityTimeout = Duration.ofMinutes(10);
  private Duration holdDuration = Duration.ofMinutes(10);
  private Duration timerOffset = Duration.ofMinutes(20);
  private Duration timerSpread = Duration.ofMinutes(5);
  private Duration settle = Duration.ofMinutes(5);
  private Duration cycleGap = Duration.ofMinutes(15);
  private Duration batchPollInterval = Duration.ofSeconds(1);
  private Duration batchTimeout = Duration.ofMinutes(30);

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

  public Duration getFillMargin() {
    return fillMargin;
  }

  public void setFillMargin(final Duration fillMargin) {
    this.fillMargin = fillMargin;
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

  public Duration getTimerOffset() {
    return timerOffset;
  }

  public void setTimerOffset(final Duration timerOffset) {
    this.timerOffset = timerOffset;
  }

  public Duration getTimerSpread() {
    return timerSpread;
  }

  public void setTimerSpread(final Duration timerSpread) {
    this.timerSpread = timerSpread;
  }

  public Duration getSettle() {
    return settle;
  }

  public void setSettle(final Duration settle) {
    this.settle = settle;
  }

  public Duration getCycleGap() {
    return cycleGap;
  }

  public void setCycleGap(final Duration cycleGap) {
    this.cycleGap = cycleGap;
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

  /** Expected time to create all instances at {@link #getFillRate()}, without the margin. */
  public Duration getFillDuration() {
    return Duration.ofMillis((long) Math.ceil(instanceCount * 1000.0 / Math.max(1, fillRate)));
  }
}
