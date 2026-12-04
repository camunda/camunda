/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.job;

import io.camunda.zeebe.gateway.metrics.LongPollingMetrics;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.SequencedSet;
import java.util.Set;

public final class InFlightLongPollingActivateJobsRequestsState<T> {

  private final String jobType;
  private final LongPollingMetrics metrics;
  private final Set<InflightActivateJobsRequest<T>> activeRequests = new HashSet<>();
  private final SequencedSet<InflightActivateJobsRequest<T>> pendingRequests =
      new LinkedHashSet<>();
  private final Set<InflightActivateJobsRequest<T>> activeRequestsToBeRepeated = new HashSet<>();
  private int failedAttempts;
  private long lastUpdatedTime;
  private final NotificationThrottle notificationThrottle = new NotificationThrottle();

  public InFlightLongPollingActivateJobsRequestsState(
      final String jobType, final LongPollingMetrics metrics) {
    this.jobType = jobType;
    this.metrics = metrics;
  }

  public void incrementFailedAttempts(final long lastUpdatedTime) {
    failedAttempts++;
    this.lastUpdatedTime = lastUpdatedTime;
  }

  public boolean shouldAttempt(final int attemptThreshold) {
    return failedAttempts < attemptThreshold;
  }

  public void resetFailedAttempts() {
    setFailedAttempts(0);
  }

  public int getFailedAttempts() {
    return failedAttempts;
  }

  public void setFailedAttempts(final int failedAttempts) {
    this.failedAttempts = failedAttempts;
    if (failedAttempts == 0) {
      activeRequestsToBeRepeated.addAll(activeRequests);
    }
  }

  public long getLastUpdatedTime() {
    return lastUpdatedTime;
  }

  NotificationThrottle notificationThrottle() {
    return notificationThrottle;
  }

  public void enqueueRequest(final InflightActivateJobsRequest<T> request) {
    pendingRequests.add(request);
    updatePendingMetrics();
  }

  public void removeRequest(final InflightActivateJobsRequest<T> request) {
    pendingRequests.remove(request);
    updatePendingMetrics();
  }

  public InflightActivateJobsRequest<T> getNextPendingRequest() {
    if (pendingRequests.isEmpty()) {
      return null;
    }
    final var request = pendingRequests.removeFirst();
    updatePendingMetrics();
    return request;
  }

  public void addActiveRequest(final InflightActivateJobsRequest<T> request) {
    activeRequests.add(request);
    pendingRequests.remove(request);
    activeRequestsToBeRepeated.remove(request);
    updatePendingMetrics();
  }

  public void removeActiveRequest(final InflightActivateJobsRequest<T> request) {
    activeRequests.remove(request);
    activeRequestsToBeRepeated.remove(request);
  }

  public boolean hasActiveRequests() {
    return !activeRequests.isEmpty();
  }

  public boolean hasPendingRequests() {
    return !pendingRequests.isEmpty();
  }

  int activeRequestsCount() {
    return activeRequests.size();
  }

  int pendingRequestsCount() {
    return pendingRequests.size();
  }

  private void updatePendingMetrics() {
    metrics.setBlockedRequestsCount(jobType, pendingRequests.size());
  }

  /**
   * Returns whether the request should be repeated. A request should be repeated if the failed
   * attempts were reset to 0 (because new jobs became available) whilst the request was running,
   * and if the request's long polling is enabled.
   */
  public boolean shouldBeRepeated(final InflightActivateJobsRequest<T> request) {
    return activeRequestsToBeRepeated.contains(request) && !request.isLongPollingDisabled();
  }

  /**
   * Fails all pending and active requests with the given error, then clears all tracking state.
   * Used when all in-flight requests must be cancelled, e.g. when the cluster is purged. Requests
   * which already sent jobs to the client are completed instead, so these jobs are not lost.
   *
   * @return the number of requests which were still open and are failed now
   */
  public int failAllRequests(final Throwable error) {
    int failedRequests = 0;
    for (final var request : pendingRequests) {
      failedRequests += failRequest(request, error);
    }
    for (final var request : activeRequests) {
      failedRequests += failRequest(request, error);
    }
    pendingRequests.clear();
    activeRequests.clear();
    activeRequestsToBeRepeated.clear();
    updatePendingMetrics();
    return failedRequests;
  }

  private static int failRequest(
      final InflightActivateJobsRequest<?> request, final Throwable error) {
    if (!request.isOpen()) {
      return 0;
    }
    if (request.hasSentJobs()) {
      // complete instead, so the client receives the jobs which are already activated for it
      request.complete();
    } else {
      request.onError(error);
    }
    return 1;
  }
}
