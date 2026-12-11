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

    try (final CamundaClient client = clientSupplier.get()) {
      // A batch operation without matching instances needs a few seconds to complete.
      if (!hasMatchingProcessInstances(client, filter)) {
        LOG.debug("No active process instances to cancel");
        return;
      }

      LOG.debug("Cancelling active process instances");
      cancelActiveProcessInstances(client, filter);

      // The batch operation only finds the instances that the secondary storage has indexed when it
      // starts. An instance that was created shortly before is indexed by now, so it needs a second
      // batch operation.
      if (hasMatchingProcessInstances(client, filter)) {
        LOG.debug("Cancelling active process instances that were not indexed in time");
        cancelActiveProcessInstances(client, filter);
      }
    }

    final Duration duration = Duration.between(startTime, Instant.now());
    LOG.debug("Active process instances cancelled in {}", duration);
  }

  private static void cancelActiveProcessInstances(
      final CamundaClient client, final Consumer<ProcessInstanceFilter> filter) {
    final String batchOperationKey =
        client
            .newCreateBatchOperationCommand()
            .processInstanceCancel()
            .filter(filter)
            .send()
            .join()
            .getBatchOperationKey();

    final BatchOperation batchOperation = awaitFinalState(client, batchOperationKey);
    verifyCompleted(batchOperation);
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

  private static BatchOperation awaitFinalState(
      final CamundaClient client, final String batchOperationKey) {
    return Awaitility.await("Wait until the batch operation to cancel process instances is done")
        .atMost(BATCH_OPERATION_TIMEOUT)
        .pollInterval(BATCH_OPERATION_POLL_INTERVAL)
        .pollDelay(Duration.ZERO)
        .ignoreExceptions()
        .until(
            () -> client.newBatchOperationGetRequest(batchOperationKey).send().join(),
            batchOperation -> FINAL_STATES.contains(batchOperation.getStatus()));
  }

  private static void verifyCompleted(final BatchOperation batchOperation) {
    if (batchOperation.getStatus() != BatchOperationState.COMPLETED) {
      throw new IllegalStateException(
          String.format(
              "Expected the batch operation '%s' to cancel all active process instances, but it is %s: "
                  + "%d of %d cancellations failed. Errors: %s",
              batchOperation.getBatchOperationKey(),
              batchOperation.getStatus(),
              batchOperation.getOperationsFailedCount(),
              batchOperation.getOperationsTotalCount(),
              batchOperation.getErrors()));
    }
  }
}
