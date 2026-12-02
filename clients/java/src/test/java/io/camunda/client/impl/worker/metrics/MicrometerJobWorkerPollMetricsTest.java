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

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.api.worker.JobWorkerMetrics;
import io.camunda.client.api.worker.metrics.MicrometerJobWorkerMetricsBuilder.Names;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

final class MicrometerJobWorkerPollMetricsTest {
  private final MockClock clock = new MockClock();
  private final SimpleMeterRegistry meterRegistry =
      new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
  private final Iterable<Tag> tags = Tags.of("type", "payment");

  @Test
  void shouldEndAPollOnlyOnce() {
    // given a poll in flight next to another one
    final JobWorkerMetrics metrics = newMetrics();
    final Runnable endFirst = metrics.pollStarted();
    metrics.pollStarted();

    // when the first one is ended twice
    endFirst.run();
    endFirst.run();

    // then the other poll is still in flight
    assertThat(pollInFlight().activeTasks()).isEqualTo(1);
  }

  @Test
  void shouldReportTheOldestPollOfWorkersSharingTheSameTags() {
    // given two workers of the same job type, which share one timer
    final JobWorkerMetrics stalled = newMetrics();
    final JobWorkerMetrics healthy = newMetrics();
    stalled.pollStarted();
    clock.add(Duration.ofMinutes(10));
    final Runnable endHealthy = healthy.pollStarted();

    // when the healthy worker completes its poll
    endHealthy.run();

    // then the stalled worker is still visible, not hidden by the healthy one
    assertThat(pollInFlight().activeTasks()).isEqualTo(1);
    assertThat(pollInFlight().max(TimeUnit.MINUTES)).isGreaterThanOrEqualTo(10);
  }

  @Test
  void shouldKeepThePollsOfOneSharedInstanceApart() {
    // given one metrics instance that two workers share, each with a poll in flight
    final JobWorkerMetrics shared = newMetrics();
    final Runnable endFirst = shared.pollStarted();
    clock.add(Duration.ofMinutes(10));
    shared.pollStarted();

    // when the first worker's poll ends
    endFirst.run();

    // then the second worker's poll is neither ended nor forgotten
    assertThat(pollInFlight().activeTasks()).isEqualTo(1);
    assertThat(pollInFlight().max(TimeUnit.SECONDS)).isZero();
  }

  @Test
  void shouldNotTrackPollsWithoutATimer() {
    // given metrics built the way they were before the poll timer existed
    final MicrometerJobWorkerMetrics metrics =
        new MicrometerJobWorkerMetrics(
            meterRegistry.counter("activated"),
            meterRegistry.counter("handled"),
            meterRegistry.counter("zeebe.activated"),
            meterRegistry.counter("zeebe.handled"),
            meterRegistry.counter("refused"),
            meterRegistry.counter("expired"));

    // when
    metrics.pollStarted().run();

    // then nothing fails and no poll timer was registered
    assertThat(meterRegistry.find(Names.POLL_IN_FLIGHT.asString()).longTaskTimer()).isNull();
  }

  private JobWorkerMetrics newMetrics() {
    return JobWorkerMetrics.micrometer().withMeterRegistry(meterRegistry).withTags(tags).build();
  }

  private LongTaskTimer pollInFlight() {
    return meterRegistry.more().longTaskTimer(Names.POLL_IN_FLIGHT.asString(), tags);
  }
}
