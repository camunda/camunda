/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.operate.store.opensearch.client.sync;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import io.camunda.operate.exceptions.OperateRuntimeException;
import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.ErrorCause;
import org.opensearch.client.opensearch.core.BulkRequest;
import org.opensearch.client.opensearch.core.BulkResponse;
import org.opensearch.client.opensearch.core.bulk.BulkResponseItem;
import org.opensearch.client.opensearch.core.bulk.OperationType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanFactory;

@ExtendWith(MockitoExtension.class)
class OpenSearchBatchOperationsTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(OpenSearchBatchOperationsTest.class);
  private static final String DOC_ID = "123";

  @Mock private OpenSearchClient openSearchClient;
  @Mock private BeanFactory beanFactory;

  private OpenSearchBatchOperations batchOperations;

  @BeforeEach
  void setUp() {
    batchOperations = new OpenSearchBatchOperations(LOGGER, openSearchClient, beanFactory);
  }

  @Test
  void shouldIgnoreMissingProcessDocument() throws IOException {
    // given
    givenBulkFailsWithDocumentMissing("acme-process-process-8.3.0_");

    // when / then
    assertThatCode(() -> batchOperations.bulk(bulkIndex("acme-process-process-8.3.0_")))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldFailOnMissingDocumentOfOtherIndexWhenPrefixContainsProcess() throws IOException {
    // given
    givenBulkFailsWithDocumentMissing("acme-process-list-view-8.3.0_");

    // when / then
    assertThatThrownBy(() -> batchOperations.bulk(bulkIndex("acme-process-list-view-8.3.0_")))
        .isInstanceOf(OperateRuntimeException.class);
  }

  private BulkRequest bulkIndex(final String index) {
    return BulkRequest.of(
        b ->
            b.operations(
                op -> op.index(i -> i.index(index).id(DOC_ID).document(Map.of("state", "x")))));
  }

  private void givenBulkFailsWithDocumentMissing(final String index) throws IOException {
    final BulkResponseItem item =
        BulkResponseItem.of(
            i ->
                i.operationType(OperationType.Update)
                    .index(index)
                    .id(DOC_ID)
                    .status(404)
                    .error(
                        ErrorCause.of(
                            e ->
                                e.type("document_missing_exception")
                                    .reason("[123]: document missing"))));
    when(openSearchClient.bulk(any(BulkRequest.class)))
        .thenReturn(BulkResponse.of(r -> r.errors(true).took(1).items(item)));
  }
}
