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
package io.camunda.client.impl.worker.metrics;

import io.camunda.client.api.worker.JobWorkerMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.LongTaskTimer.Sample;
import java.util.Objects;

public final class MicrometerJobWorkerMetrics implements JobWorkerMetrics {

  private final Counter jobActivatedCounter;
  private final Counter jobHandledCounter;
  private final Counter zeebeJobActivatedCounter;
  private final Counter zeebeJobHandledCounter;
  private final Counter jobRefusedCounter;
  private final Counter jobExpiredCounter;
  private final LongTaskTimer pollInFlightTimer;

  /** Creates metrics that do not track the polls in flight. */
  public MicrometerJobWorkerMetrics(
      final Counter jobActivatedCounter,
      final Counter jobHandledCounter,
      final Counter zeebeJobActivatedCounter,
      final Counter zeebeJobHandledCounter,
      final Counter jobRefusedCounter,
      final Counter jobExpiredCounter) {
    this(
        jobActivatedCounter,
        jobHandledCounter,
        zeebeJobActivatedCounter,
        zeebeJobHandledCounter,
        jobRefusedCounter,
        jobExpiredCounter,
        null);
  }

  public MicrometerJobWorkerMetrics(
      final Counter jobActivatedCounter,
      final Counter jobHandledCounter,
      final Counter zeebeJobActivatedCounter,
      final Counter zeebeJobHandledCounter,
      final Counter jobRefusedCounter,
      final Counter jobExpiredCounter,
      final LongTaskTimer pollInFlightTimer) {
    this.pollInFlightTimer = pollInFlightTimer;
    this.jobActivatedCounter =
        Objects.requireNonNull(jobActivatedCounter, "must specify a job activated counter");
    this.jobHandledCounter =
        Objects.requireNonNull(jobHandledCounter, "must specify a job handled counter");
    this.zeebeJobActivatedCounter =
        Objects.requireNonNull(zeebeJobActivatedCounter, "must specify a job activated counter");
    this.zeebeJobHandledCounter =
        Objects.requireNonNull(zeebeJobHandledCounter, "must specify a job handled counter");
    this.jobRefusedCounter =
        Objects.requireNonNull(jobRefusedCounter, "must specify a job refused counter");
    this.jobExpiredCounter =
        Objects.requireNonNull(jobExpiredCounter, "must specify a job expired counter");
  }

  @Override
  public void jobActivated(final int count) {
    jobActivatedCounter.increment(count);
    zeebeJobActivatedCounter.increment(count);
  }

  @Override
  public void jobHandled(final int count) {
    jobHandledCounter.increment(count);
    zeebeJobHandledCounter.increment(count);
  }

  @Override
  public void jobRefused(final int count) {
    jobRefusedCounter.increment(count);
  }

  @Override
  public void jobExpired(final int count) {
    jobExpiredCounter.increment(count);
  }

  @Override
  public Runnable pollStarted() {
    if (pollInFlightTimer == null) {
      return JobWorkerMetrics.super.pollStarted();
    }
    // The sample belongs to the worker through the callback it gets back, not to this instance,
    // which several workers may share.
    final Sample sample = pollInFlightTimer.start();
    return sample::stop;
  }
}
