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
package io.camunda.process.test.impl.cleanup;

import static io.camunda.client.api.search.enums.ProcessInstanceState.ACTIVE;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.BatchOperationState;
import io.camunda.client.api.search.filter.ProcessInstanceFilter;
import io.camunda.client.api.search.response.BatchOperation;
import io.camunda.process.test.impl.client.CamundaManagementClient;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.awaitility.Awaitility;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cancels the active process instances that were started during the test case. It only uses the
 * public API of the runtime, so it also works if the runtime doesn't offer a management API, for
 * example, a remote runtime like Camunda 8 Run or SaaS.
 *
 * <p>The cancellation runs as a batch operation. The strategy returns when the batch operation
 * reached a final state. Child process instances (started by a call activity) are not part of the
 * batch operation. The runtime cancels them together with their root process instance.
 */
public final class CancelProcessInstancesCleanupStrategy implements CleanupStrategy {

  private static final Logger LOG =
      LoggerFactory.getLogger(CancelProcessInstancesCleanupStrategy.class);

  private static final Duration BATCH_OPERATION_TIMEOUT = Duration.ofSeconds(30);
  private static final Duration BATCH_OPERATION_POLL_INTERVAL = Duration.ofMillis(100);

  private static final Set<BatchOperationState> FINAL_STATES =
      EnumSet.of(
          BatchOperationState.COMPLETED,
          BatchOperationState.PARTIALLY_COMPLETED,
          BatchOperationState.FAILED,
          BatchOperationState.CANCELED);

  @Override
  public void cleanup(
      final CamundaManagementClient managementClient,
      final Supplier<CamundaClient> clientSupplier,
      final Instant testCaseStartTime) {
    if (testCaseStartTime == null) {
      LOG.warn("The test case has no start time. Skipping the cancellation of process instances.");
      return;
    }

    final Instant startTime = Instant.now();

    // Filter in the same way as the CamundaDataSource: the instances that started since the start
    // of the test case.
    final OffsetDateTime startDate = testCaseStartTime.atOffset(ZoneOffset.UTC);
    final Consumer<ProcessInstanceFilter> filter =
        f -> f.state(ACTIVE).startDate(b -> b.gte(startDate));
    final String filterDescription = String.format("state=%s, startDate>=%s", ACTIVE, startDate);

    try (final CamundaClient client = clientSupplier.get()) {
      // A batch operation without matching instances needs a few seconds to complete.
      if (!hasMatchingProcessInstances(client, filter)) {
        LOG.debug("No active process instances to cancel");
        return;
      }

      cancelActiveProcessInstances(client, filter, filterDescription);

      // The batch operation only finds the instances that the secondary storage has indexed when it
      // starts. An instance that was created shortly before is indexed by now, so it needs a second
      // batch operation.
      if (hasMatchingProcessInstances(client, filter)) {
        cancelActiveProcessInstances(client, filter, filterDescription);
      }
    }

    final Duration duration = Duration.between(startTime, Instant.now());
    LOG.debug("Active process instances cancelled in {}", duration);
  }

  private static void cancelActiveProcessInstances(
      final CamundaClient client,
      final Consumer<ProcessInstanceFilter> filter,
      final String filterDescription) {
    final String batchOperationKey =
        client
            .newCreateBatchOperationCommand()
            .processInstanceCancel()
            .filter(filter)
            .send()
            .join()
            .getBatchOperationKey();
    LOG.debug(
        "Created batch operation to cancel active process instances [key: {}, filter: {}]",
        batchOperationKey,
        filterDescription);

    final BatchOperationSummary batchOperation = awaitFinalState(client, batchOperationKey);
    if (batchOperation.state != BatchOperationState.COMPLETED) {
      throw new IllegalStateException(
          "Expected the batch operation to cancel all active process instances, but it is not "
              + "completed: "
              + batchOperation);
    }
  }

  private static boolean hasMatchingProcessInstances(
      final CamundaClient client, final Consumer<ProcessInstanceFilter> filter) {
    return !client
        .newProcessInstanceSearchRequest()
        .filter(filter)
        .page(page -> page.limit(1))
        .send()
        .join()
        .items()
        .isEmpty();
  }

  private static BatchOperationSummary awaitFinalState(
      final CamundaClient client, final String batchOperationKey) {
    final AtomicReference<BatchOperationSummary> lastSummary = new AtomicReference<>();

    Awaitility.await("Wait until the batch operation to cancel process instances is done")
        .atMost(BATCH_OPERATION_TIMEOUT)
        .pollInterval(BATCH_OPERATION_POLL_INTERVAL)
        .pollDelay(Duration.ZERO)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              lastSummary.set(
                  new BatchOperationSummary(
                      client.newBatchOperationGetRequest(batchOperationKey).send().join()));
              assertThat(lastSummary.get())
                  .matches(summary -> FINAL_STATES.contains(summary.state), "is in a final state");
            });

    return lastSummary.get();
  }

  /** The batch operation of the client has no useful {@code toString()}. */
  private static final class BatchOperationSummary {

    private final String key;
    private final BatchOperationState state;
    private final Integer completedCount;
    private final Integer failedCount;
    private final Integer totalCount;

    private BatchOperationSummary(final BatchOperation batchOperation) {
      key = batchOperation.getBatchOperationKey();
      state = batchOperation.getStatus();
      completedCount = batchOperation.getOperationsCompletedCount();
      failedCount = batchOperation.getOperationsFailedCount();
      totalCount = batchOperation.getOperationsTotalCount();
    }

    @Override
    public String toString() {
      return String.format(
          "batch operation '%s' [state: %s, operations: %s total, %s completed, %s failed]",
          key, state, totalCount, completedCount, failedCount);
    }
  }
}
