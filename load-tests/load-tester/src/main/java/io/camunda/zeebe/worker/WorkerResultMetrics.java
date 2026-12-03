/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.worker;

import io.camunda.zeebe.metrics.ErrorType;
import io.camunda.zeebe.metrics.ResultMetricKeyNames;
import io.camunda.zeebe.metrics.WorkerMetricsDoc;
import io.camunda.zeebe.metrics.WorkerMetricsDoc.WorkerMetricKeyNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Collection;

/** Counts the results of the requests sent by the worker by outcome and error type. */
final class WorkerResultMetrics {

  private final MeterRegistry registry;
  private final String jobType;
  private final Counter publicationSuccess;
  private final Counter completionSuccess;
  private final Counter trackingDropped;

  WorkerResultMetrics(
      final MeterRegistry registry, final String jobType, final Collection<?> pendingCompletions) {
    this.registry = registry;
    this.jobType = jobType;
    trackingDropped =
        Counter.builder(WorkerMetricsDoc.JOB_COMPLETION_TRACKING_DROPPED.getName())
            .description(WorkerMetricsDoc.JOB_COMPLETION_TRACKING_DROPPED.getDescription())
            .tag(WorkerMetricKeyNames.JOB_TYPE.asString(), jobType)
            .register(registry);
    Gauge.builder(
            WorkerMetricsDoc.JOB_COMPLETIONS_PENDING.getName(),
            pendingCompletions,
            Collection::size)
        .description(WorkerMetricsDoc.JOB_COMPLETIONS_PENDING.getDescription())
        .tag(WorkerMetricKeyNames.JOB_TYPE.asString(), jobType)
        .register(registry);
    publicationSuccess = counter(WorkerMetricsDoc.MESSAGE_PUBLICATIONS, "success", "");
    completionSuccess = counter(WorkerMetricsDoc.JOB_COMPLETIONS, "success", "");
  }

  void recordMessagePublication() {
    publicationSuccess.increment();
  }

  void recordMessagePublication(final Throwable error) {
    counter(WorkerMetricsDoc.MESSAGE_PUBLICATIONS, "failure", ErrorType.of(error)).increment();
  }

  void recordJobCompletion() {
    completionSuccess.increment();
  }

  void recordJobCompletion(final Throwable error) {
    counter(WorkerMetricsDoc.JOB_COMPLETIONS, "failure", ErrorType.of(error)).increment();
  }

  /** Counts a completion whose result will never be recorded because the queue was full. */
  void recordTrackingDropped() {
    trackingDropped.increment();
  }

  /**
   * Every series of a metric name carries the same tag keys, because the Prometheus registry of
   * Micrometer 1.15 silently drops a meter whose tag keys differ from an earlier one. A success has
   * an empty {@code error}, which Prometheus treats as an absent label.
   */
  private Counter counter(final WorkerMetricsDoc doc, final String outcome, final String error) {
    return Counter.builder(doc.getName())
        .description(doc.getDescription())
        .tag(WorkerMetricKeyNames.JOB_TYPE.asString(), jobType)
        .tag(ResultMetricKeyNames.OUTCOME.asString(), outcome)
        .tag(ResultMetricKeyNames.ERROR.asString(), error)
        .register(registry);
  }
}
