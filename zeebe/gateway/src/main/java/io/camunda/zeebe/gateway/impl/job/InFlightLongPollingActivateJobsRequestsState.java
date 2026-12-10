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
import java.util.function.Predicate;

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
   * Completes the pending and active requests that match, and stops tracking them. A request that
   * already received jobs delivers them; jobs that a broker activates for it afterwards are
   * reactivated, because the request is no longer open.
   */
  public void completeRequests(final Predicate<InflightActivateJobsRequest<T>> matcher) {
    completeRequests(pendingRequests, matcher);
    completeRequests(activeRequests, matcher);
    activeRequestsToBeRepeated.removeIf(matcher);
    updatePendingMetrics();
  }

  private static <T> void completeRequests(
      final Set<InflightActivateJobsRequest<T>> requests,
      final Predicate<InflightActivateJobsRequest<T>> matcher) {
    requests.removeIf(
        request -> {
          if (!matcher.test(request)) {
            return false;
          }
          request.complete();
          return true;
        });
  }

  /**
   * Fails all pending and active requests with the given error, then clears all tracking state.
   * Used when the cluster is purged and all in-flight requests must be cancelled.
   */
  public void failAllRequests(final Throwable error) {
    for (final var request : pendingRequests) {
      request.onError(error);
    }
    for (final var request : activeRequests) {
      request.onError(error);
    }
    pendingRequests.clear();
    activeRequests.clear();
    activeRequestsToBeRepeated.clear();
    updatePendingMetrics();
  }
}
