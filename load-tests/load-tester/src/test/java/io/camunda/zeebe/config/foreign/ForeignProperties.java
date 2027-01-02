/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config.foreign;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/**
 * Properties of a class that the load tester does not own, as those of the client are: a setting of
 * it that holds free text may have been added by a release that the load tester has not seen.
 */
public class ForeignProperties {

  private final String label = "text";
  private final List<String> labels = List.of("a", "b");
  private final URI address = URI.create("http://gateway:26500");
  private final int threads = 2;
  private final Duration timeout = Duration.ofSeconds(5);

  public String getLabel() {
    return label;
  }

  public List<String> getLabels() {
    return labels;
  }

  public URI getAddress() {
    return address;
  }

  public int getThreads() {
    return threads;
  }

  public Duration getTimeout() {
    return timeout;
  }
}
