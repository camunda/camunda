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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.CamundaFuture;
import io.camunda.client.api.response.CreateBatchOperationResponse;
import io.camunda.client.api.search.enums.BatchOperationState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.filter.ProcessInstanceFilter;
import io.camunda.client.api.search.filter.builder.DateTimeProperty;
import io.camunda.client.api.search.page.AnyPage;
import io.camunda.client.api.search.response.BatchOperation;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.client.api.search.response.SearchResponse;
import io.camunda.process.test.impl.client.CamundaManagementClient;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CancelProcessInstancesCleanupStrategyTest {

  private static final String BATCH_OPERATION_KEY = "batch-key";
  private static final String SECOND_BATCH_OPERATION_KEY = "second-batch-key";
  private static final Instant TEST_CASE_START_TIME = Instant.parse("2026-12-10T08:00:00.123Z");

  @Mock private CamundaManagementClient managementClient;

  @Mock(answer = Answers.RETURNS_DEEP_STUBS)
  private CamundaClient camundaClient;

  private final CancelProcessInstancesCleanupStrategy strategy =
      new CancelProcessInstancesCleanupStrategy();

  @Test
  void shouldCancelActiveProcessInstancesAndWaitUntilBatchOperationIsCompleted() {
    // given
    givenActiveProcessInstances(true, false);
    givenBatchOperationsCreated(BATCH_OPERATION_KEY);
    final BatchOperation created = batchOperation(BATCH_OPERATION_KEY, BatchOperationState.CREATED);
    final BatchOperation active = batchOperation(BATCH_OPERATION_KEY, BatchOperationState.ACTIVE);
    final BatchOperation completed =
        batchOperation(BATCH_OPERATION_KEY, BatchOperationState.COMPLETED);
    when(camundaClient.newBatchOperationGetRequest(BATCH_OPERATION_KEY).send().join())
        .thenReturn(created, active, completed);

    // when
    strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME);

    // then
    verify(created).getStatus();
    verify(active).getStatus();
    verify(completed, atLeastOnce()).getStatus();
  }

  @Test
  void shouldCancelOnlyActiveProcessInstancesStartedDuringTheTestCase() {
    // given
    givenActiveProcessInstances(true, false);
    givenBatchOperationsCreated(BATCH_OPERATION_KEY);
    givenBatchOperationStates(BATCH_OPERATION_KEY, BatchOperationState.COMPLETED);

    // when
    strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME);

    // then
    final ArgumentCaptor<Consumer<ProcessInstanceFilter>> filterCaptor = filterCaptor();
    verify(camundaClient.newCreateBatchOperationCommand().processInstanceCancel(), atLeastOnce())
        .filter(filterCaptor.capture());

    final ProcessInstanceFilter filter = mock(ProcessInstanceFilter.class);
    final DateTimeProperty startDate = mock(DateTimeProperty.class);
    when(filter.state(any(ProcessInstanceState.class))).thenReturn(filter);
    filterCaptor.getValue().accept(filter);

    verify(filter).state(ProcessInstanceState.ACTIVE);
    final ArgumentCaptor<Consumer<DateTimeProperty>> startDateCaptor = startDateCaptor();
    verify(filter).startDate(startDateCaptor.capture());
    startDateCaptor.getValue().accept(startDate);
    verify(startDate).gte(OffsetDateTime.of(2026, 12, 10, 8, 0, 0, 123_000_000, ZoneOffset.UTC));
  }

  @Test
  void shouldCancelProcessInstancesThatWereNotIndexedWhenTheFirstBatchStarted() {
    // given
    givenActiveProcessInstances(true, true);
    givenBatchOperationsCreated(BATCH_OPERATION_KEY, SECOND_BATCH_OPERATION_KEY);
    givenBatchOperationStates(BATCH_OPERATION_KEY, BatchOperationState.COMPLETED);
    givenBatchOperationStates(SECOND_BATCH_OPERATION_KEY, BatchOperationState.COMPLETED);

    // when
    strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME);

    // then
    verify(camundaClient, atLeastOnce()).newBatchOperationGetRequest(SECOND_BATCH_OPERATION_KEY);
  }

  @Test
  void shouldNotCreateSecondBatchOperationIfNoProcessInstanceIsLeft() {
    // given
    givenActiveProcessInstances(true, false);
    givenBatchOperationsCreated(BATCH_OPERATION_KEY);
    givenBatchOperationStates(BATCH_OPERATION_KEY, BatchOperationState.COMPLETED);

    // when
    strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME);

    // then
    verify(camundaClient, never()).newBatchOperationGetRequest(SECOND_BATCH_OPERATION_KEY);
  }

  @Test
  void shouldFailIfSecondBatchOperationIsNotCompleted() {
    // given
    givenActiveProcessInstances(true, true);
    givenBatchOperationsCreated(BATCH_OPERATION_KEY, SECOND_BATCH_OPERATION_KEY);
    givenBatchOperationStates(BATCH_OPERATION_KEY, BatchOperationState.COMPLETED);
    givenBatchOperationStates(SECOND_BATCH_OPERATION_KEY, BatchOperationState.FAILED);

    // when / then
    assertThatThrownBy(
            () -> strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(SECOND_BATCH_OPERATION_KEY);
  }

  @Test
  void shouldNotCreateBatchOperationIfNoProcessInstanceIsActive() {
    // given
    givenActiveProcessInstances(false);

    // when
    strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME);

    // then
    verify(camundaClient, never()).newCreateBatchOperationCommand();
    verify(camundaClient, never()).newBatchOperationGetRequest(anyString());
  }

  @Test
  void shouldSkipIfTestCaseHasNoStartTime() {
    // given
    // when
    strategy.cleanup(managementClient, () -> camundaClient, null);

    // then
    verifyNoInteractions(camundaClient);
  }

  @Test
  void shouldFailIfBatchOperationIsNotCompleted() {
    // given
    givenActiveProcessInstances(true);
    givenBatchOperationsCreated(BATCH_OPERATION_KEY);
    givenBatchOperationStates(BATCH_OPERATION_KEY, BatchOperationState.PARTIALLY_COMPLETED);

    // when / then
    assertThatThrownBy(
            () -> strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(BATCH_OPERATION_KEY)
        .hasMessageContaining("PARTIALLY_COMPLETED");
  }

  @Test
  void shouldReportBasicInformationOfBatchOperationIfNotCompleted() {
    // given
    givenActiveProcessInstances(true);
    givenBatchOperationsCreated(BATCH_OPERATION_KEY);

    final BatchOperation failed = batchOperation(BATCH_OPERATION_KEY, BatchOperationState.FAILED);
    when(failed.getOperationsTotalCount()).thenReturn(5);
    when(failed.getOperationsCompletedCount()).thenReturn(3);
    when(failed.getOperationsFailedCount()).thenReturn(2);
    when(camundaClient.newBatchOperationGetRequest(BATCH_OPERATION_KEY).send().join())
        .thenReturn(failed);

    // when / then
    assertThatThrownBy(
            () -> strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("'" + BATCH_OPERATION_KEY + "'")
        .hasMessageContaining("state: FAILED")
        .hasMessageContaining("5 total, 3 completed, 2 failed");
  }

  @Test
  void shouldCloseClientAfterCleanup() {
    // given
    givenActiveProcessInstances(true, false);
    givenBatchOperationsCreated(BATCH_OPERATION_KEY);
    givenBatchOperationStates(BATCH_OPERATION_KEY, BatchOperationState.COMPLETED);

    // when
    strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME);

    // then
    verify(camundaClient).close();
  }

  @Test
  void shouldCloseClientWhenBatchOperationFails() {
    // given
    givenActiveProcessInstances(true);
    givenBatchOperationsCreated(BATCH_OPERATION_KEY);
    givenBatchOperationStates(BATCH_OPERATION_KEY, BatchOperationState.FAILED);

    // when
    assertThat(
            org.assertj.core.api.Assertions.catchThrowable(
                () ->
                    strategy.cleanup(managementClient, () -> camundaClient, TEST_CASE_START_TIME)))
        .isInstanceOf(IllegalStateException.class);

    // then
    verify(camundaClient).close();
  }

  /** Each search request returns the next flag: whether it finds an active process instance. */
  @SuppressWarnings("unchecked")
  private void givenActiveProcessInstances(final boolean first, final boolean... more) {
    final SearchResponse<ProcessInstance> firstResponse = searchResponse(first);
    final SearchResponse<ProcessInstance>[] moreResponses = new SearchResponse[more.length];
    for (int i = 0; i < more.length; i++) {
      moreResponses[i] = searchResponse(more[i]);
    }
    when(camundaClient
            .newProcessInstanceSearchRequest()
            .filter(this.<ProcessInstanceFilter>anyConsumer())
            .page(this.<AnyPage>anyConsumer())
            .send()
            .join())
        .thenReturn(firstResponse, moreResponses);
  }

  @SuppressWarnings("unchecked")
  private static SearchResponse<ProcessInstance> searchResponse(final boolean present) {
    final SearchResponse<ProcessInstance> response = mock(SearchResponse.class);
    when(response.items())
        .thenReturn(
            present
                ? Collections.singletonList(mock(ProcessInstance.class))
                : Collections.emptyList());
    return response;
  }

  /** Each batch operation command returns the next key. */
  private void givenBatchOperationsCreated(final String first, final String... more) {
    final CamundaFuture<CreateBatchOperationResponse> firstFuture = batchOperationFuture(first);
    @SuppressWarnings("unchecked")
    final CamundaFuture<CreateBatchOperationResponse>[] moreFutures =
        new CamundaFuture[more.length];
    for (int i = 0; i < more.length; i++) {
      moreFutures[i] = batchOperationFuture(more[i]);
    }
    when(camundaClient
            .newCreateBatchOperationCommand()
            .processInstanceCancel()
            .filter(this.<ProcessInstanceFilter>anyConsumer())
            .send())
        .thenReturn(firstFuture, moreFutures);
  }

  private static CamundaFuture<CreateBatchOperationResponse> batchOperationFuture(
      final String key) {
    final CreateBatchOperationResponse response = mock(CreateBatchOperationResponse.class);
    when(response.getBatchOperationKey()).thenReturn(key);
    return mockFuture(response);
  }

  @SuppressWarnings("unchecked")
  private static <T> CamundaFuture<T> mockFuture(final T result) {
    final CamundaFuture<T> future = mock(CamundaFuture.class);
    when(future.join()).thenReturn(result);
    return future;
  }

  private void givenBatchOperationStates(
      final String key, final BatchOperationState first, final BatchOperationState... more) {
    final BatchOperation firstOperation = batchOperation(key, first);
    final BatchOperation[] moreOperations = new BatchOperation[more.length];
    for (int i = 0; i < more.length; i++) {
      moreOperations[i] = batchOperation(key, more[i]);
    }
    when(camundaClient.newBatchOperationGetRequest(key).send().join())
        .thenReturn(firstOperation, moreOperations);
  }

  private static BatchOperation batchOperation(final String key, final BatchOperationState state) {
    final BatchOperation batchOperation = mock(BatchOperation.class);
    when(batchOperation.getStatus()).thenReturn(state);
    lenient().when(batchOperation.getBatchOperationKey()).thenReturn(key);
    return batchOperation;
  }

  @SuppressWarnings("unchecked")
  private <T> Consumer<T> anyConsumer() {
    return any(Consumer.class);
  }

  @SuppressWarnings("unchecked")
  private static ArgumentCaptor<Consumer<ProcessInstanceFilter>> filterCaptor() {
    return ArgumentCaptor.forClass(Consumer.class);
  }

  @SuppressWarnings("unchecked")
  private static ArgumentCaptor<Consumer<DateTimeProperty>> startDateCaptor() {
    return ArgumentCaptor.forClass(Consumer.class);
  }
}
