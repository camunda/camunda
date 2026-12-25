/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.deletion;

import io.camunda.exporter.tasks.util.AsyncDocumentPipeline.DocumentBatch;
import io.camunda.exporter.tasks.util.FilterByKeysQuery;
import io.camunda.exporter.tasks.util.SearchAfter;
import java.util.concurrent.CompletableFuture;

/**
 * This is a package internal interface to help make it slightly easier to hook into the
 * DeleteByIdPipeline class - these methods should not be called outside DeleteByIdPipeline (or
 * tests)
 */
interface DeleteByIdSupport {

  CompletableFuture<DocumentBatch<DocToDelete, SearchAfter>> searchDocumentsToDelete(
      final String indexName, FilterByKeysQuery<?> filter, SearchAfter searchAfter, int batchSize);

  CompletableFuture<Integer> deleteDocBatch(DocumentBatch<DocToDelete, SearchAfter> batch);

  /**
   * Whether a failed bulk item is worth retrying: rejections under load (429) and server-side
   * errors (5xx) are transient, and a version conflict (409) means the document changed since it
   * was searched, so a retry re-runs the search to re-evaluate the filter. Anything else (e.g. a
   * 4xx mapping or block error) will fail the same way again.
   */
  static boolean isRetryableBulkItemFailure(final int status) {
    return status == 409 || status == 429 || status >= 500;
  }
}
