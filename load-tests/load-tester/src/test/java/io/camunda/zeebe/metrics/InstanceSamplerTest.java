/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.protocol.Protocol;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class InstanceSamplerTest {

  @Test
  void shouldTrackEveryInstanceWithSampleEveryOne() {
    // given
    final var sampler = InstanceSampler.everyInstance();

    // when - then
    assertThat(IntStream.rangeClosed(1, 50).filter(i -> sampler.registerStart(key(1, i))).count())
        .isEqualTo(50);
  }

  @Test
  void shouldTrackEveryNthInstance() {
    // given
    final var sampler = new InstanceSampler(10);

    // when
    final var tracked =
        IntStream.rangeClosed(1, 100)
            .filter(i -> sampler.registerStart(key(1, i)))
            .boxed()
            .toList();

    // then - the 1st, 11th, 21st, ... instance
    assertThat(tracked)
        .containsExactlyElementsOf(IntStream.iterate(1, i -> i + 10).limit(10).boxed().toList());
  }

  @Test
  void shouldTrackEveryPartitionWhenInstancesAreDistributedRoundRobin() {
    // given - a sampleEvery that shares a factor with the partition count, which a single counter
    // would turn into tracking only one partition
    final var sampler = new InstanceSampler(3);

    // when - 30 instances distributed round-robin over 3 partitions
    final var trackedPartitions =
        IntStream.range(0, 30)
            .filter(i -> sampler.registerStart(key(i % 3 + 1, i + 1)))
            .map(i -> i % 3 + 1)
            .boxed()
            .toList();

    // then - every third instance of each partition, 4 of its 10 instances
    assertThat(trackedPartitions).containsExactlyInAnyOrder(1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3);
  }

  @Test
  void shouldExposeTheEffectiveSamplingPercentage() {
    // when - then
    assertThat(new InstanceSampler(4).samplingPercentage()).isEqualTo(25);
  }

  @Test
  void shouldRejectSampleEveryBelowOne() {
    // when - then
    assertThatThrownBy(() -> new InstanceSampler(0)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldTrackTheConfiguredPercentageOfTheRate() {
    // when - then
    assertThat(InstanceSampler.forRate(300, 10).samplingPercentage())
        .describedAs("30 of 300 instances per second, every 10th")
        .isEqualTo(10);
    assertThat(InstanceSampler.forRate(150, 10).samplingPercentage())
        .describedAs("15 of 150 instances per second, every 10th")
        .isEqualTo(10);
    assertThat(InstanceSampler.forRate(15, 10).samplingPercentage())
        .describedAs("2 of 15 instances per second, every 7th")
        .isEqualTo(100.0 / 7);
    assertThat(InstanceSampler.forRate(300, 100).samplingPercentage())
        .describedAs("every instance")
        .isEqualTo(100);
  }

  @Test
  void shouldTrackAtLeastOneInstancePerSecond() {
    // when - then
    assertThat(InstanceSampler.forRate(1, 10).samplingPercentage())
        .describedAs("a low load stays fully covered")
        .isEqualTo(100);
    assertThat(InstanceSampler.forRate(5, 10).samplingPercentage())
        .describedAs("1 of 5 instances per second")
        .isEqualTo(20);
    assertThat(InstanceSampler.forRate(300, 0).samplingPercentage())
        .describedAs("1 of 300 instances per second")
        .isEqualTo(100.0 / 300);
  }

  private static long key(final int partitionId, final int sequence) {
    return Protocol.encodePartitionId(partitionId, sequence);
  }
}
