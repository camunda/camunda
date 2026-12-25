/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.io.IOException;

/**
 * Fetches one contiguous byte range {@code [offset, offset + length)} from a {@code .seg} object.
 */
@FunctionalInterface
public interface RangeFetcher {

  /** Returns exactly {@code length} bytes starting at {@code offset}. */
  byte[] fetch(long offset, long length) throws IOException;
}
