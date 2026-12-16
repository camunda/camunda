/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler;

import static io.camunda.zeebe.scheduler.ActorMetricsDoc.EXECUTION_COUNT;
import static io.camunda.zeebe.scheduler.ActorMetricsDoc.EXECUTION_LATENCY;
import static io.camunda.zeebe.scheduler.ActorMetricsDoc.JOB_QUEUE_LENGTH;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.cluster.PartitionId;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

final class ActorSchedulerMetricsTest {

  @Test
  void shouldTagMetricsOfSchedulersWithTheirName() throws Exception {
    // given
    final var registry = new SimpleMeterRegistry();
    try (final var first = newScheduler("first", registry);
        final var second = newScheduler("second", registry)) {
      first.start();
      second.start();

      // when
      for (final var scheduler : new ActorScheduler[] {first, second}) {
        final var actor = new Actor() {};
        scheduler.submitActor(actor);
        assertThat(actor.actor.call(() -> 1)).succeedsWithin(Duration.ofSeconds(10));
      }

      // then
      for (final var name : new String[] {"first", "second"}) {
        assertThat(
                registry
                    .get(ActorMetricsDoc.SCHEDULING_LATENCY.getName())
                    .tags(Tags.of("scheduler", name))
                    .timers())
            .isNotEmpty();
      }
    } finally {
      registry.close();
    }
  }

  @Test
  void shouldTagPartitionAndNonPartitionActorsWithPhysicalTenant() throws Exception {
    // given
    final var registry = new SimpleMeterRegistry();
    try (final var scheduler = newScheduler("broker", registry)) {
      scheduler.start();

      // when
      scheduler.submitActor(newStreamProcessor("pt1"));
      scheduler.submitActor(new Actor("NonPartitionActor") {});

      // then
      final var partitionTags = streamProcessorTags("pt1");
      final var nonPartitionTags =
          Tags.of("scheduler", "broker", "actorName", "NonPartitionActor", "physicalTenant", "");
      for (final var metric :
          new ActorMetricsDoc[] {EXECUTION_LATENCY, EXECUTION_COUNT, JOB_QUEUE_LENGTH}) {
        assertThat(registry.get(metric.getName()).tags(partitionTags).meter().getId().getTags())
            .containsExactlyElementsOf(partitionTags);
        assertThat(registry.get(metric.getName()).tags(nonPartitionTags).meter().getId().getTags())
            .containsExactlyElementsOf(nonPartitionTags);
      }
    } finally {
      registry.close();
    }
  }

  @Test
  void shouldRecordSameNamedActorsSeparatelyByPhysicalTenant() throws Exception {
    // given
    final var registry = new SimpleMeterRegistry();
    try (final var scheduler = newScheduler("broker", registry)) {
      scheduler.start();
      final var first = newStreamProcessor("pt1");
      final var second = newStreamProcessor("pt2");
      scheduler.submitActor(first);
      scheduler.submitActor(second);
      assertThat(second.call(() -> 1)).succeedsWithin(Duration.ofSeconds(10));
      assertThat(first.call(() -> 1)).succeedsWithin(Duration.ofSeconds(10));

      final var firstTags = streamProcessorTags("pt1");
      final var secondTags = streamProcessorTags("pt2");
      final var firstCount = registry.get(EXECUTION_COUNT.getName()).tags(firstTags).counter();
      final var secondCount = registry.get(EXECUTION_COUNT.getName()).tags(secondTags).counter();
      final var firstLatency = registry.get(EXECUTION_LATENCY.getName()).tags(firstTags).timer();
      final var secondLatency = registry.get(EXECUTION_LATENCY.getName()).tags(secondTags).timer();
      final var firstExecutions = firstCount.count();
      final var secondExecutions = secondCount.count();
      final var firstSamples = firstLatency.count();
      final var secondSamples = secondLatency.count();

      final var firstQueue = registry.get(JOB_QUEUE_LENGTH.getName()).tags(firstTags).gauge();
      final var secondQueue = registry.get(JOB_QUEUE_LENGTH.getName()).tags(secondTags).gauge();
      final var queuedJobs = new CompletableFuture<List<Double>>();

      // when
      first.run(
          () -> {
            first.run(() -> {});
            first.run(() -> queuedJobs.complete(List.of(firstQueue.value(), secondQueue.value())));
            // Yield with queued work so the scheduler samples the nonempty queue.
            first.actor.yieldThread();
          });

      // then
      assertThat(queuedJobs).succeedsWithin(Duration.ofSeconds(10)).isEqualTo(List.of(1.0, 0.0));
      assertThat(firstCount.count()).isGreaterThan(firstExecutions);
      assertThat(firstLatency.count()).isGreaterThan(firstSamples);
      assertThat(secondCount.count()).isEqualTo(secondExecutions);
      assertThat(secondLatency.count()).isEqualTo(secondSamples);
    } finally {
      registry.close();
    }
  }

  @Test
  void shouldRemoveOnlyClosedActorsPhysicalTenantSeries() throws Exception {
    // given
    final var registry = new SimpleMeterRegistry();
    try (final var scheduler = newScheduler("broker", registry)) {
      scheduler.start();
      final var first = newStreamProcessor("pt1");
      final var second = newStreamProcessor("pt2");
      assertThat(scheduler.submitActor(first)).succeedsWithin(Duration.ofSeconds(10));
      assertThat(scheduler.submitActor(second)).succeedsWithin(Duration.ofSeconds(10));

      // when
      assertThat(first.closeAsync()).succeedsWithin(Duration.ofSeconds(10));

      // then
      for (final var metric :
          new ActorMetricsDoc[] {EXECUTION_LATENCY, EXECUTION_COUNT, JOB_QUEUE_LENGTH}) {
        assertThat(registry.find(metric.getName()).tags(streamProcessorTags("pt1")).meters())
            .isEmpty();
        assertThat(registry.find(metric.getName()).tags(streamProcessorTags("pt2")).meters())
            .hasSize(1);
      }
    } finally {
      registry.close();
    }
  }

  @Test
  void shouldTagContextOnlyPhysicalTenantActors() throws Exception {
    // given
    final var registry = new SimpleMeterRegistry();
    try (final var scheduler = newScheduler("broker", registry)) {
      scheduler.start();
      final var first =
          new Actor("BackupRetention", null, Map.of(Actor.ACTOR_PROP_PHYSICAL_TENANT, "pt1")) {};
      final var second =
          new Actor("BackupRetention", null, Map.of(Actor.ACTOR_PROP_PHYSICAL_TENANT, "pt2")) {};

      // when
      assertThat(scheduler.submitActor(first)).succeedsWithin(Duration.ofSeconds(10));
      assertThat(scheduler.submitActor(second)).succeedsWithin(Duration.ofSeconds(10));

      // then
      final var firstTags =
          Tags.of("scheduler", "broker", "actorName", "BackupRetention", "physicalTenant", "pt1");
      final var secondTags =
          Tags.of("scheduler", "broker", "actorName", "BackupRetention", "physicalTenant", "pt2");
      for (final var metric :
          new ActorMetricsDoc[] {EXECUTION_LATENCY, EXECUTION_COUNT, JOB_QUEUE_LENGTH}) {
        assertThat(registry.find(metric.getName()).tags(firstTags).meters()).hasSize(1);
        assertThat(registry.find(metric.getName()).tags(secondTags).meters()).hasSize(1);
      }
    } finally {
      registry.close();
    }
  }

  private static Actor newStreamProcessor(final String physicalTenant) {
    return new Actor("StreamProcessor", new PartitionId(physicalTenant, 1)) {};
  }

  private static Tags streamProcessorTags(final String physicalTenant) {
    return Tags.of(
        "scheduler", "broker", "actorName", "StreamProcessor-1", "physicalTenant", physicalTenant);
  }

  private static ActorScheduler newScheduler(
      final String name, final SimpleMeterRegistry registry) {
    return ActorScheduler.newActorScheduler()
        .setSchedulerName(name)
        .setCpuBoundActorThreadCount(1)
        .setIoBoundActorThreadCount(0)
        .setMeterRegistry(registry)
        .build();
  }
}
