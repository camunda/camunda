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
package io.camunda.client.impl.worker;

import io.camunda.client.CamundaClientConfiguration;
import io.camunda.client.CredentialsProvider.StatusCode;
import io.camunda.client.api.JsonMapper;
import io.camunda.client.api.command.ActivateJobsCommandStep1;
import io.camunda.client.api.command.CompleteJobCommandStep1;
import io.camunda.client.api.command.FailJobCommandStep1;
import io.camunda.client.api.command.StreamJobsCommandStep1;
import io.camunda.client.api.command.ThrowErrorCommandStep1;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.impl.command.ActivateJobsCommandImpl;
import io.camunda.client.impl.command.CompleteJobCommandImpl;
import io.camunda.client.impl.command.FailJobCommandImpl;
import io.camunda.client.impl.command.StreamJobsCommandImpl;
import io.camunda.client.impl.command.ThrowErrorCommandImpl;
import io.camunda.client.impl.http.HttpCamundaFuture;
import io.camunda.client.impl.http.HttpClient;
import io.camunda.client.protocol.rest.JobActivationCancellationRequest;
import io.camunda.zeebe.gateway.protocol.GatewayGrpc.GatewayStub;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.apache.hc.client5.http.config.RequestConfig;

public final class JobClientImpl implements JobClient {

  private final GatewayStub asyncStub;
  private final HttpClient httpClient;
  private final CamundaClientConfiguration config;
  private final JsonMapper jsonMapper;
  private final Predicate<StatusCode> retryPredicate;

  public JobClientImpl(
      final GatewayStub asyncStub,
      final HttpClient httpClient,
      final CamundaClientConfiguration config,
      final JsonMapper jsonMapper,
      final Predicate<StatusCode> retryPredicate) {
    this.asyncStub = asyncStub;
    this.httpClient = httpClient;
    this.config = config;
    this.jsonMapper = jsonMapper;
    this.retryPredicate = retryPredicate;
  }

  @Override
  public CompleteJobCommandStep1 newCompleteCommand(final long jobKey) {
    return new CompleteJobCommandImpl(
        asyncStub,
        jsonMapper,
        jobKey,
        config.getDefaultRequestTimeout(),
        retryPredicate,
        httpClient,
        config.preferRestOverGrpc());
  }

  @Override
  public CompleteJobCommandStep1 newCompleteCommand(final ActivatedJob job) {
    return newCompleteCommand(job.getKey()).withJobLeaseToken(job.getJobLeaseToken());
  }

  @Override
  public FailJobCommandStep1 newFailCommand(final long jobKey) {
    return new FailJobCommandImpl(
        asyncStub,
        jsonMapper,
        jobKey,
        config.getDefaultRequestTimeout(),
        retryPredicate,
        httpClient,
        config.preferRestOverGrpc());
  }

  @Override
  public FailJobCommandStep1 newFailCommand(final ActivatedJob job) {
    final FailJobCommandImpl command = (FailJobCommandImpl) newFailCommand(job.getKey());
    command.withJobLeaseToken(job.getJobLeaseToken());
    return command;
  }

  @Override
  public ThrowErrorCommandStep1 newThrowErrorCommand(final long jobKey) {
    return new ThrowErrorCommandImpl(
        asyncStub,
        jsonMapper,
        jobKey,
        config.getDefaultRequestTimeout(),
        retryPredicate,
        httpClient,
        config.preferRestOverGrpc());
  }

  @Override
  public ThrowErrorCommandStep1 newThrowErrorCommand(final ActivatedJob job) {
    final ThrowErrorCommandImpl command =
        (ThrowErrorCommandImpl) newThrowErrorCommand(job.getKey());
    command.withJobLeaseToken(job.getJobLeaseToken());
    return command;
  }

  @Override
  public ActivateJobsCommandStep1 newActivateJobsCommand() {
    return new ActivateJobsCommandImpl(asyncStub, httpClient, config, jsonMapper, retryPredicate);
  }

  @Override
  public StreamJobsCommandStep1 newStreamJobsCommand() {
    return new StreamJobsCommandImpl(asyncStub, jsonMapper, retryPredicate, config);
  }

  /**
   * Cancels the pending REST job activations of the given job worker instance. Does nothing when
   * the client activates jobs over gRPC, because the gateway sees a cancelled gRPC call. Not part
   * of the public API.
   */
  public CompletableFuture<Void> cancelJobActivations(
      final String workerInstanceId, final Duration requestTimeout) {
    if (!config.preferRestOverGrpc()) {
      return CompletableFuture.completedFuture(null);
    }
    final HttpCamundaFuture<Void> result = new HttpCamundaFuture<>();
    final RequestConfig.Builder requestConfig = httpClient.newRequestConfig();
    requestConfig.setResponseTimeout(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
    httpClient.post(
        "/jobs/activation/cancellation",
        jsonMapper.toJson(
            new JobActivationCancellationRequest().workerInstanceId(workerInstanceId)),
        requestConfig.build(),
        ignored -> null,
        result);
    return result;
  }
}
