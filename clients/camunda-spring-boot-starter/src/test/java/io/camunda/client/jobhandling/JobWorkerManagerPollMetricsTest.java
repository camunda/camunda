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
package io.camunda.client.jobhandling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.camunda.client.CamundaClient;
import io.camunda.client.annotation.value.JobWorkerValue;
import io.camunda.client.api.worker.JobHandler;
import io.camunda.client.api.worker.JobWorkerBuilderStep1;
import io.camunda.client.api.worker.JobWorkerBuilderStep1.JobWorkerBuilderStep2;
import io.camunda.client.api.worker.JobWorkerBuilderStep1.JobWorkerBuilderStep3;
import io.camunda.client.api.worker.JobWorkerMetrics;
import io.camunda.client.api.worker.metrics.MicrometerJobWorkerMetricsBuilder.Names;
import io.camunda.client.metrics.MicrometerMetricsRecorder;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

final class JobWorkerManagerPollMetricsTest {

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final String jobType = "payment-" + UUID.randomUUID();

  @Test
  void shouldShowAPollWithoutAResponseOfASpringWorkerAsInFlight() {
    // given a worker opened by the starter with Micrometer metrics
    final JobWorkerMetrics metrics = openWorkerAndCaptureItsMetrics();

    // when the worker sends a poll that gets no response
    metrics.pollStarted();

    // then the poll is in flight under the same metric name the client uses
    assertThat(pollInFlight().activeTasks()).isOne();
  }

  @Test
  void shouldNoLongerShowAPollOfASpringWorkerOnceItEnds() {
    // given a poll in flight of a worker opened by the starter
    final Runnable endPoll = openWorkerAndCaptureItsMetrics().pollStarted();

    // when the poll ends
    endPoll.run();

    // then
    assertThat(pollInFlight().activeTasks()).isZero();
  }

  private JobWorkerMetrics openWorkerAndCaptureItsMetrics() {
    final Object builder =
        mock(
            JobWorkerBuilderStep1.class,
            withSettings()
                .extraInterfaces(JobWorkerBuilderStep2.class, JobWorkerBuilderStep3.class)
                .defaultAnswer(
                    invocation ->
                        invocation.getMethod().getReturnType().isInstance(invocation.getMock())
                            ? invocation.getMock()
                            : RETURNS_DEFAULTS.answer(invocation)));
    final CamundaClient client = mock(CamundaClient.class);
    when(client.newWorker()).thenReturn((JobWorkerBuilderStep1) builder);
    final JobWorkerValue jobWorkerValue = new JobWorkerValue();
    jobWorkerValue.setType(jobType);
    jobWorkerValue.setName("worker");
    final JobWorkerManager manager =
        new JobWorkerManager(
            null, new MicrometerMetricsRecorder(meterRegistry), null, null, null, null);

    manager.openWorker(client, jobWorkerValue, mock(JobHandler.class));

    final ArgumentCaptor<JobWorkerMetrics> metrics =
        ArgumentCaptor.forClass(JobWorkerMetrics.class);
    verify((JobWorkerBuilderStep3) builder).metrics(metrics.capture());
    return metrics.getValue();
  }

  private LongTaskTimer pollInFlight() {
    return meterRegistry.get(Names.POLL_IN_FLIGHT.asString()).tag("type", jobType).longTaskTimer();
  }
}
