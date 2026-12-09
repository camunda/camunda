/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.clustering;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.scheduler.ActorThread;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.runner.Description;
import org.junit.runners.model.Statement;

/**
 * Guards {@link ClusteringRule} against leaking broker threads into later test classes.
 *
 * <p>Test JVMs are reused across test classes, so any actor scheduler or Atomix thread the rule
 * leaves running stays alive until the JVM exits, and the leftovers add up with every class that
 * uses the rule. The test fails if the rule creates a broker it never closes, or does not close a
 * broker's actor scheduler when the broker is stopped, restarted, or the rule completes.
 *
 * <p>The check compares all threads of the JVM before and after, so it relies on this module
 * running test classes one at a time.
 */
final class ClusteringRuleTest {

  @Test
  void shouldStopAllBrokerThreadsWhenRuleCompletes() throws Throwable {
    // given
    final Set<Thread> threadsBefore = liveBrokerThreads();
    final var cluster = new ClusteringRule(1, 1, 1);
    final var restartBroker =
        new Statement() {
          @Override
          public void evaluate() {
            cluster.stopBroker(0);
            cluster.startBroker(0);
          }
        };

    // when
    cluster
        .apply(
            restartBroker, Description.createTestDescription(ClusteringRuleTest.class, "cluster"))
        .evaluate();

    // then
    Awaitility.await("all broker threads started by the rule have stopped")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(liveBrokerThreads())
                    .as("Expected no leaked broker threads; leaked ones are the extra elements")
                    .isSubsetOf(threadsBefore));
  }

  private static Set<Thread> liveBrokerThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(Thread::isAlive)
        .filter(
            thread ->
                thread instanceof ActorThread || thread.getName().startsWith("atomix-cluster"))
        .collect(Collectors.toSet());
  }
}
