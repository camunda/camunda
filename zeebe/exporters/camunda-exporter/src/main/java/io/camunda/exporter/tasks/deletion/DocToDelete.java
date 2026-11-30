/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.deletion;

/**
 * A document found by the deletion search. The sequence number and primary term identify the
 * version that matched the filter, so the delete only applies if the document was not changed in
 * the meantime.
 */
record DocToDelete(String id, String routing, String index, Long seqNo, Long primaryTerm) {}
