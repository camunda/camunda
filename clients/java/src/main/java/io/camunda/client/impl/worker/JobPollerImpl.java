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

import io.camunda.client.api.command.ActivateJobsCommandStep1.ActivateJobsCommandStep3;
import io.camunda.client.api.command.enums.TenantFilter;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.impl.Loggers;
import io.camunda.client.impl.command.ActivateJobsCommandImpl;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.slf4j.Logger;

public final class JobPollerImpl implements JobPoller {

  private static final Logger LOG = Loggers.JOB_POLLER_LOGGER;
  // the client closes its connections right after its workers, so wait briefly for the cancel
  private static final Duration CANCEL_ACTIVATIONS_TIMEOUT = Duration.ofSeconds(2);

  private final JobClient jobClient;
  private final Duration requestTimeout;
  private final String jobType;
  private final String workerName;
  private final Duration timeout;
  private final List<String> fetchVariables;
  private final List<String> tenantIds;
  private final TenantFilter tenantFilter;
  private final boolean withLease;
  private final String workerInstanceId = UUID.randomUUID().toString();

  private int maxJobsToActivate;

  private Consumer<ActivatedJob> jobConsumer;
  private IntConsumer doneCallback;
  private Consumer<Throwable> errorCallback;
  private int activatedJobs;
  private BooleanSupplier openSupplier;

  public JobPollerImpl(
      final JobClient jobClient,
      final Duration requestTimeout,
      final String jobType,
      final String workerName,
      final Duration timeout,
      final List<String> fetchVariables,
      final List<String> tenantIds,
      final TenantFilter tenantFilter,
      final int maxJobsToActivate,
      final boolean withLease) {
    this.requestTimeout = requestTimeout;
    this.jobClient = jobClient;
    this.jobType = jobType;
    this.workerName = workerName;
    this.timeout = timeout;
    this.fetchVariables = fetchVariables;
    this.tenantIds = tenantIds;
    this.tenantFilter = tenantFilter;
    this.maxJobsToActivate = maxJobsToActivate;
    this.withLease = withLease;
  }

  private void reset() {
    activatedJobs = 0;
  }

  /**
   * Poll for available jobs. Jobs returned by zeebe are activated.
   *
   * @param maxJobsToActivate maximum number of jobs to activate
   * @param jobConsumer consumes each activated job individually
   * @param doneCallback consumes the number of jobs activated
   * @param errorCallback consumes thrown error
   * @param openSupplier supplies whether the consumer is open
   */
  @Override
  public void poll(
      final int maxJobsToActivate,
      final Consumer<ActivatedJob> jobConsumer,
      final IntConsumer doneCallback,
      final Consumer<Throwable> errorCallback,
      final BooleanSupplier openSupplier) {
    reset();

    this.maxJobsToActivate = maxJobsToActivate;
    this.jobConsumer = jobConsumer;
    this.doneCallback = doneCallback;
    this.errorCallback = errorCallback;
    this.openSupplier = openSupplier;

    poll();
  }

  private void poll() {
    LOG.trace(
        "Polling at max {} jobs for worker {} and job type {}",
        maxJobsToActivate,
        workerName,
        jobType);
    final ActivateJobsCommandStep3 activateCommand =
        jobClient
            .newActivateJobsCommand()
            .jobType(jobType)
            .maxJobsToActivate(maxJobsToActivate)
            .timeout(timeout)
            .workerName(workerName)
            .tenantIds(tenantIds)
            .tenantFilter(tenantFilter);
    if (fetchVariables != null) {
      activateCommand.fetchVariables(fetchVariables);
    }
    // only set when true: an explicit false is still sent over the wire, which would break
    // rolling upgrades against a gateway that doesn't yet know this field
    if (withLease) {
      activateCommand.withLease(true);
    }
    if (activateCommand instanceof ActivateJobsCommandImpl) {
      ((ActivateJobsCommandImpl) activateCommand).workerInstanceId(workerInstanceId);
    }
    activateCommand
        .requestTimeout(requestTimeout)
        .send()
        .whenComplete(
            (activateJobsResponse, throwable) -> {
              try {
                if (throwable != null) {
                  onPollFailure(throwable);
                } else {
                  onPollResponse(activateJobsResponse.getJobs());
                }
              } catch (final Throwable e) {
                LOG.warn(
                    "Failed to handle the result of activating jobs for worker {} and job type {}",
                    workerName,
                    jobType,
                    e);
              }
            });
  }

  @Override
  public void cancelActivations() {
    if (!(jobClient instanceof JobClientImpl)) {
      return;
    }
    try {
      ((JobClientImpl) jobClient)
          .cancelJobActivations(workerInstanceId, CANCEL_ACTIVATIONS_TIMEOUT)
          .get(CANCEL_ACTIVATIONS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (final ExecutionException | TimeoutException | RuntimeException e) {
      LOG.debug(
          "Failed to cancel pending job activations for worker {} and job type {}",
          workerName,
          jobType,
          e);
    }
  }

  private void onPollFailure(final Throwable throwable) {
    try {
      if (openSupplier.getAsBoolean()) {
        logFailure(throwable);
      }
    } finally {
      // also when closed: the callback hands the poller back, which isClosed() waits for
      errorCallback.accept(throwable);
    }
  }

  private void onPollResponse(final List<ActivatedJob> jobs) {
    activatedJobs += jobs.size();
    jobs.forEach(this::dispatch);
    if (activatedJobs > 0) {
      LOG.debug(
          "Activated {} jobs for worker {} and job type {}", activatedJobs, workerName, jobType);
    } else {
      LOG.trace("No jobs activated for worker {} and job type {}", workerName, jobType);
    }
    doneCallback.accept(activatedJobs);
  }

  /**
   * Hands one job to the consumer. Never throws: this runs in a stage nobody observes, so a failure
   * let out of here would go unseen, skip the rest of the response, and keep the done callback from
   * ever running, which leaves the worker without a poller for good. Checked exceptions are caught
   * too, since user code written in Kotlin, for example, can throw them without declaring them.
   */
  private void dispatch(final ActivatedJob job) {
    try {
      jobConsumer.accept(job);
    } catch (final Throwable e) {
      LOG.warn(
          "Failed to dispatch activated job with key {} for worker {} and job type {}",
          job.getKey(),
          workerName,
          jobType,
          e);
    }
  }

  private void logFailure(final Throwable throwable) {
    final String errorMsg = "Failed to activate jobs for worker {} and job type {}";

    if (throwable instanceof StatusRuntimeException) {
      final StatusRuntimeException statusRuntimeException = (StatusRuntimeException) throwable;
      if (statusRuntimeException.getStatus().getCode() == Status.RESOURCE_EXHAUSTED.getCode()
          || statusRuntimeException.getStatus().getCode() == Status.DEADLINE_EXCEEDED.getCode()) {
        // Log RESOURCE_EXHAUSTED and DEADLINE_EXCEEDED status exceptions only as trace,
        // otherwise it is just too noisy. RESOURCE_EXHAUSTED is expected on a fully loaded
        // cluster, and DEADLINE_EXCEEDED is expected during idle long-polling when the
        // gateway's long-polling timeout exceeds the client's gRPC deadline. Both should be
        // handled by the backoff mechanism, but if there is an issue or a configuration
        // mistake the user can turn on trace logging to see this.
        LOG.trace(errorMsg, workerName, jobType, throwable);
        return;
      }
    }

    LOG.warn(errorMsg, workerName, jobType, throwable);
  }
}
