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
package io.camunda.process.test.impl.client;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.process.test.impl.client.purge.ManagementClusterTopologyResponseDto;
import io.camunda.process.test.impl.client.purge.ManagementConfigurationChangeDto;
import io.camunda.process.test.impl.client.purge.MinimalPlannedOperationsResponseDto;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import org.apache.hc.client5.http.classic.methods.HttpDelete;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.util.Timeout;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionTimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class CamundaManagementClient {

  private static final Logger LOG = LoggerFactory.getLogger(CamundaManagementClient.class);

  private static final String CLUSTER_TOPOLOGY_ENDPOINT = "/actuator/cluster";
  private static final String CLUSTER_PURGE_ENDPOINT = "/actuator/cluster/purge";
  private static final String CLUSTER_CHANGES_ENDPOINT = "/actuator/cluster/changes/";
  private static final String JOB_ACTIVATIONS_ENDPOINT = "/actuator/jobActivations";
  // longer than the timeout of the endpoint itself, so its own error response arrives first
  private static final Duration JOB_ACTIVATIONS_RESPONSE_TIMEOUT = Duration.ofSeconds(15);

  private final ObjectMapper objectMapper =
      new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

  private final CloseableHttpClient httpClient = HttpClients.createDefault();

  private final URI camundaManagementApi;

  private volatile boolean jobActivationsEndpointAvailable = true;

  private CamundaManagementClient(final URI camundaManagementApi) {
    this.camundaManagementApi = camundaManagementApi;
  }

  public static CamundaManagementClient createClient(final URI camundaManagementApi) {
    return new CamundaManagementClient(camundaManagementApi);
  }

  /**
   * Purges all data from the cluster and all exporters. During this time, no other cluster
   * operations can be attempted and will automatically fail. Since purge is an asynchronous
   * operation, purgeCluster will wait until it receives an update indicating the purge is complete.
   * Default timeout of thirty seconds.
   *
   * @throws RuntimeException if the timeout expired or a request completed with a non-2XX status
   *     code
   */
  public void purgeCluster() {
    purgeCluster(Duration.ofSeconds(30));
  }

  /**
   * Purges all data from the cluster and all exporters. During this time, no other cluster
   * operations can be attempted and will automatically fail. Since purge is an asynchronous
   * operation, purgeCluster will wait until it receives an update indicating the purge is complete.
   *
   * @param timeout time until the purge completes exceptionally
   * @throws RuntimeException if the timeout expired or a request completed with a non-2XX status
   *     code
   */
  public void purgeCluster(final Duration timeout) {
    final long changeId = startPurge();

    try {
      Awaitility.await()
          .pollInterval(Duration.ofMillis(250))
          .atMost(timeout)
          .until(() -> isPurgeComplete(changeId));

    } catch (final ConditionTimeoutException e) {
      throw new RuntimeException("Failed to purge the cluster, timeout expired.", e);

    } catch (final Exception e) {
      throw new RuntimeException("Failed to purge the cluster.", e);
    }
  }

  /**
   * Cancels the pending job activation requests (long polling) of the gateway. The REST gateway
   * can't always detect that a client closed its connection, for example, behind the Docker
   * userland proxy. Without cancelling, the request of a closed job worker could activate a job of
   * the next test case that never reaches a worker.
   *
   * <p>The method never throws: a failure only affects job workers of the following test cases, so
   * it logs a warning instead. If the runtime doesn't provide the endpoint (an older version, the
   * endpoint isn't enabled, or the REST API is disabled), the method logs it once and skips all
   * further invocations.
   *
   * <p>The gateway cancels only the requests which it received before this call. A poll which is
   * still in transit can activate a job afterwards, until its long-polling timeout expires.
   */
  public void cancelPendingJobActivations() {
    if (!jobActivationsEndpointAvailable) {
      return;
    }

    final HttpDelete cancelRequest =
        new HttpDelete(camundaManagementApi + JOB_ACTIVATIONS_ENDPOINT);
    cancelRequest.setConfig(
        RequestConfig.custom()
            .setResponseTimeout(Timeout.of(JOB_ACTIVATIONS_RESPONSE_TIMEOUT))
            .build());
    try {
      httpClient.execute(
          cancelRequest,
          response -> {
            handleCancelJobActivationsResponse(response);
            return null;
          });
    } catch (final IOException | RuntimeException e) {
      LOG.warn(
          "Failed to cancel the pending job activation requests. Job workers using the REST API "
              + "may not receive jobs in the following test cases.",
          e);
    }
  }

  private void handleCancelJobActivationsResponse(final ClassicHttpResponse response) {
    final int code = response.getCode();
    if (code >= 400 && code < 500) {
      jobActivationsEndpointAvailable = false;
      LOG.info(
          "The runtime doesn't support cancelling pending job activation requests {}. The runtime "
              + "may be an older version, the endpoint may not be enabled, or the REST API may be "
              + "disabled. Skipping it for the following test cases. Job workers using the REST "
              + "API may not receive jobs if the data deletion mode is NONE.",
          formatResponse(response));
    } else if (isNotSuccessfulStatusCode(code)) {
      LOG.warn(
          "Failed to cancel the pending job activation requests {}. Job workers using the REST API "
              + "may not receive jobs in the following test cases.",
          formatResponse(response));
    } else {
      LOG.debug(
          "Cancelled pending job activation requests: {}",
          HttpClientUtil.getResponseAsString(response));
    }
  }

  private long startPurge() {
    final HttpPost purgeRequest = new HttpPost(camundaManagementApi + CLUSTER_PURGE_ENDPOINT);

    try {
      return sendRequest(purgeRequest, MinimalPlannedOperationsResponseDto.class).getChangeId();
    } catch (final IOException e) {
      throw new RuntimeException("Failed to initiate cluster purge", e);
    }
  }

  private boolean isPurgeComplete(final long changeId) {
    // Track the purge through the status of the change it planned. The cluster topology reports the
    // cluster-wide change state only for a response covering a single physical tenant, whereas the
    // change endpoint reports one change regardless of how many physical tenants the cluster has.
    final ManagementConfigurationChangeDto change = getConfigurationChange(changeId);
    if (change == null) {
      // Either the request failed, or the polled broker has not learned about the change yet.
      return false;
    }

    if (change.isTerminallyFailed()) {
      throw new IllegalStateException(
          String.format(
              "The cluster reported the purge as %s. [changeId: %d]",
              change.getStatus(), changeId));
    }

    return change.isCompleted() && isClusterHealthy();
  }

  /**
   * Reads the status of one configuration change. Returns {@code null} if the request failed -
   * which includes the change not being known to the polled broker yet - leaving it to the caller
   * to poll again; awaitility will abort after the timeout expires.
   */
  private ManagementConfigurationChangeDto getConfigurationChange(final long changeId) {
    try {
      final HttpGet changeRequest =
          new HttpGet(camundaManagementApi + CLUSTER_CHANGES_ENDPOINT + changeId);

      return sendRequest(changeRequest, ManagementConfigurationChangeDto.class);
    } catch (final Exception e) {
      return null;
    }
  }

  /** Reads the cluster topology (no auth required) to check that the cluster is usable again. */
  private boolean isClusterHealthy() {
    try {
      final HttpGet clusterStatusRequest =
          new HttpGet(camundaManagementApi + CLUSTER_TOPOLOGY_ENDPOINT);

      return sendRequest(clusterStatusRequest, ManagementClusterTopologyResponseDto.class)
          .isClusterHealthy();
    } catch (final Exception e) {
      return false;
    }
  }

  private <T> T sendRequest(final ClassicHttpRequest request, final Class<T> clazz)
      throws IOException {
    return objectMapper.readValue(sendRequest(request), clazz);
  }

  private String sendRequest(final ClassicHttpRequest request) throws IOException {
    return httpClient.execute(
        request,
        response -> {
          if (isNotSuccessfulStatusCode(response.getCode())) {
            throw new RuntimeException("Request failed. " + formatResponse(response));
          }
          return HttpClientUtil.getResponseAsString(response);
        });
  }

  private static String formatResponse(final ClassicHttpResponse response) {
    return String.format(
        "[code: %d, message: %s]",
        response.getCode(), HttpClientUtil.getResponseAsString(response));
  }

  private boolean isNotSuccessfulStatusCode(final int statusCode) {
    return statusCode < 200 || statusCode >= 300;
  }
}
