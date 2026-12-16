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
package io.camunda.client.job.rest;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.camunda.client.api.worker.JobWorker;
import io.camunda.client.impl.CamundaObjectMapper;
import io.camunda.client.protocol.rest.JobActivationCancellationRequest;
import io.camunda.client.protocol.rest.JobActivationRequest;
import io.camunda.client.protocol.rest.JobActivationResult;
import io.camunda.client.util.ClientRestTest;
import io.camunda.client.util.RestGatewayPaths;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

public final class JobWorkerCancelActivationsRestTest extends ClientRestTest {

  private static final CamundaObjectMapper JSON_MAPPER = new CamundaObjectMapper();
  private static final String CANCELLATION_URL =
      RestGatewayPaths.getJobActivationUrl() + "/cancellation";

  @Test
  void shouldCancelJobActivationsOfSameWorkerInstanceOnClose() {
    // given
    gatewayService.onActivateJobsRequest(new JobActivationResult());
    WireMock.stubFor(WireMock.post(CANCELLATION_URL).willReturn(WireMock.noContent()));
    final JobWorker worker = openWorker();
    final String workerInstanceId = awaitActivationRequest().getWorkerInstanceId();

    // when
    worker.close();

    // then
    final List<LoggedRequest> cancellations =
        WireMock.findAll(WireMock.postRequestedFor(WireMock.urlEqualTo(CANCELLATION_URL)));
    assertThat(cancellations).hasSize(1);
    assertThat(
            JSON_MAPPER
                .fromJson(
                    cancellations.get(0).getBodyAsString(), JobActivationCancellationRequest.class)
                .getWorkerInstanceId())
        .isNotBlank()
        .isEqualTo(workerInstanceId);
  }

  @Test
  void shouldUseDifferentWorkerInstanceIdPerWorker() {
    // given
    gatewayService.onActivateJobsRequest(new JobActivationResult());
    final JobWorker firstWorker = openWorker();
    final String firstWorkerInstanceId = awaitActivationRequest().getWorkerInstanceId();
    firstWorker.close();
    WireMock.resetAllRequests();

    // when
    openWorker();

    // then
    assertThat(awaitActivationRequest().getWorkerInstanceId())
        .isNotBlank()
        .isNotEqualTo(firstWorkerInstanceId);
  }

  @Test
  void shouldCloseWorkerWhenCancellationFails() {
    // given
    gatewayService.onActivateJobsRequest(new JobActivationResult());
    WireMock.stubFor(WireMock.post(CANCELLATION_URL).willReturn(WireMock.serverError()));
    final JobWorker worker = openWorker();
    awaitActivationRequest();

    // when
    worker.close();

    // then
    assertThat(worker.isOpen()).isFalse();
    WireMock.verify(1, WireMock.postRequestedFor(WireMock.urlEqualTo(CANCELLATION_URL)));
  }

  @Test
  void shouldCancelJobActivationsOnlyOnceWhenClosedRepeatedly() {
    // given
    gatewayService.onActivateJobsRequest(new JobActivationResult());
    WireMock.stubFor(WireMock.post(CANCELLATION_URL).willReturn(WireMock.noContent()));
    final JobWorker worker = openWorker();
    awaitActivationRequest();

    // when
    worker.close();
    worker.close();

    // then
    WireMock.verify(1, WireMock.postRequestedFor(WireMock.urlEqualTo(CANCELLATION_URL)));
  }

  private JobWorker openWorker() {
    return client
        .newWorker()
        .jobType("foo")
        .handler((jobClient, job) -> {})
        .pollInterval(Duration.ofMillis(100))
        .open();
  }

  private static JobActivationRequest awaitActivationRequest() {
    return Awaitility.await("until the worker polls for jobs")
        .until(
            () ->
                WireMock.findAll(
                        WireMock.postRequestedFor(
                            WireMock.urlEqualTo(RestGatewayPaths.getJobActivationUrl())))
                    .stream()
                    .findFirst()
                    .map(
                        request ->
                            JSON_MAPPER.fromJson(
                                request.getBodyAsString(), JobActivationRequest.class)),
            Optional::isPresent)
        .get();
  }
}
