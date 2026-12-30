/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.worker;

import io.camunda.zeebe.metrics.ErrorType;
import io.camunda.zeebe.metrics.ResultMetricKeyNames;
import io.camunda.zeebe.metrics.WorkerMetricsDoc;
import io.camunda.zeebe.metrics.WorkerMetricsDoc.WorkerMetricKeyNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.atomic.AtomicInteger;

/** Counts the results of the requests sent by the worker by outcome and error type. */
final class WorkerResultMetrics {

  private final MeterRegistry registry;
  private final String jobType;
  private final Counter publicationSuccess;
  private final Counter completionSuccess;
  private final AtomicInteger pendingCompletions = new AtomicInteger();

  WorkerResultMetrics(final MeterRegistry registry, final String jobType) {
    this.registry = registry;
    this.jobType = jobType;
    Gauge.builder(
            WorkerMetricsDoc.JOB_COMPLETIONS_PENDING.getName(),
            pendingCompletions,
            AtomicInteger::get)
        .description(WorkerMetricsDoc.JOB_COMPLETIONS_PENDING.getDescription())
        .tag(WorkerMetricKeyNames.JOB_TYPE.asString(), jobType)
        .register(registry);
    publicationSuccess = successCounter(WorkerMetricsDoc.MESSAGE_PUBLICATIONS);
    completionSuccess = successCounter(WorkerMetricsDoc.JOB_COMPLETIONS);
  }

  void recordMessagePublication() {
    publicationSuccess.increment();
  }

  void recordMessagePublication(final Throwable error) {
    counter(WorkerMetricsDoc.MESSAGE_PUBLICATIONS, "failure", ErrorType.of(error)).increment();
  }

  /**
   * Marks a sent job completion request as pending. Call before registering the callback, since the
   * future may already be complete.
   */
  void recordJobCompletionSent() {
    pendingCompletions.incrementAndGet();
  }

  /**
   * Removes one pending request and records its outcome. Call exactly once per {@link
   * #recordJobCompletionSent()} when the request's future completes.
   *
   * @param error the cause of failure, or {@code null} on success
   */
  void recordJobCompletion(final Throwable error) {
    pendingCompletions.decrementAndGet();
    if (error == null) {
      completionSuccess.increment();
    } else {
      counter(WorkerMetricsDoc.JOB_COMPLETIONS, "failure", ErrorType.of(error)).increment();
    }
  }

  private Counter successCounter(final WorkerMetricsDoc doc) {
    return Counter.builder(doc.getName())
        .description(doc.getDescription())
        .tag(WorkerMetricKeyNames.JOB_TYPE.asString(), jobType)
        .tag(ResultMetricKeyNames.OUTCOME.asString(), "success")
        .register(registry);
  }

  private Counter counter(final WorkerMetricsDoc doc, final String outcome, final String error) {
    return Counter.builder(doc.getName())
        .description(doc.getDescription())
        .tag(WorkerMetricKeyNames.JOB_TYPE.asString(), jobType)
        .tag(ResultMetricKeyNames.OUTCOME.asString(), outcome)
        .tag(ResultMetricKeyNames.ERROR.asString(), error)
        .register(registry);
  }
}
