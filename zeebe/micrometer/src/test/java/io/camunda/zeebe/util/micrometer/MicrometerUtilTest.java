/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util.micrometer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.micrometer.core.instrument.Meter.Type;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

final class MicrometerUtilTest {
  @Test
  public void shouldThrowExceptionWhenBucketsExceedLongMax() {
    final var buckets = MicrometerUtil.exponentialBucketDuration(7, 6, 1023, ChronoUnit.MILLIS);
    assertThat(buckets).hasSizeLessThan(1023).allMatch(d -> d.toMillis() > 0L);
  }

  @Nested
  final class WrapTest {
    private final MeterRegistry wrapped = new SimpleMeterRegistry();

    @Test
    void shouldAddCommonTagsToWrapped() {
      // given
      final var tags = Tags.of("foo", "bar");

      // when
      final var registry = MicrometerUtil.wrap(wrapped, tags);
      registry.counter("foo").increment();

      // then
      assertThat(registry.get("foo").tag("foo", "bar").counter().count()).isOne();
    }

    @Test
    void shouldForwardMetricsToWrapped() {
      // given
      final var registry = MicrometerUtil.wrap(wrapped, Tags.empty());

      // when
      registry.counter("foo").increment();

      // then
      assertThat(wrapped.get("foo").counter().count()).isOne();
    }
  }

  @Nested
  final class CloseTest {
    private final MeterRegistry wrapped = new SimpleMeterRegistry();
    private final CompositeMeterRegistry registry = MicrometerUtil.wrap(wrapped, Tags.empty());

    @Test
    void shouldNotFailOnNull() {
      // given / when / then
      assertThatCode(() -> MicrometerUtil.close(null)).doesNotThrowAnyException();
    }

    @Test
    void shouldNotCloseWrappedRegistriesOnDiscard() {
      // given - when
      MicrometerUtil.close(registry);

      // then
      assertThat(wrapped.isClosed()).as("wrapped registry is not closed").isFalse();
    }

    @Test
    void shouldRemoveWrappedRegistryOnDiscard() {
      // given - when
      MicrometerUtil.close(registry);

      // then
      assertThat(registry.getRegistries()).as("has no more wrapped registries").isEmpty();
    }

    @Test
    void shouldCloseRegistryOnDiscard() {
      // given - when
      MicrometerUtil.close(registry);

      // then
      assertThat(registry.isClosed()).as("composite registry is closed").isTrue();
    }

    @Test
    void shouldClearRegistryOnDiscard() {
      // given
      registry.counter("foo");

      // when
      MicrometerUtil.close(registry);

      // then
      assertThat(registry.getMeters()).as("has no meters registered").isEmpty();
    }

    @Test
    void shouldNotRemoveMetersFromWrappedRegistryOnDiscard() {
      // given
      final var counter = wrapped.counter("foo");

      // when
      MicrometerUtil.close(registry);

      // then
      assertThat(registry.getMeters()).as("has no meters registered").isEmpty();
      assertThat(wrapped.getMeters()).as("has some meters registered").isNotEmpty();
      assertThat(wrapped.get(counter.getId().getName()).counter()).isSameAs(counter);
    }
  }

  @Nested
  final class BuilderTest {
    private final MeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void shouldBuildFunctionCounterFromDocumentationAndTags() {
      // given
      final var doc = testDoc("test.counter", "counter desc", Type.COUNTER, "seconds");
      final var state = new AtomicLong(42);

      // when
      final var counter =
          MicrometerUtil.buildFunctionCounter(
                  doc, state, AtomicLong::doubleValue, Tag.of("tenant", "a"), Tag.of("role", "x"))
              .register(registry);

      // then
      assertThat(counter.getId().getName()).isEqualTo("test.counter");
      assertThat(counter.getId().getDescription()).isEqualTo("counter desc");
      assertThat(counter.getId().getBaseUnit()).isEqualTo("seconds");
      assertThat(counter.getId().getTags())
          .containsExactlyInAnyOrder(Tag.of("tenant", "a"), Tag.of("role", "x"));
      assertThat(counter.count()).isEqualTo(42.0);
    }

    @Test
    void shouldBuildGaugeFromStateDocumentationAndTags() {
      // given
      final var doc = testDoc("test.gauge", "gauge desc", Type.GAUGE, "cpus");
      final var state = new AtomicLong(3);

      // when
      final var gauge =
          MicrometerUtil.buildGauge(doc, state, AtomicLong::doubleValue, Tag.of("tenant", "a"))
              .register(registry);

      // then
      assertThat(gauge.getId().getName()).isEqualTo("test.gauge");
      assertThat(gauge.getId().getDescription()).isEqualTo("gauge desc");
      assertThat(gauge.getId().getBaseUnit()).isEqualTo("cpus");
      assertThat(gauge.getId().getTags()).containsExactly(Tag.of("tenant", "a"));
      assertThat(gauge.value()).isEqualTo(3.0);
    }

    @Test
    void shouldBuildGaugeFromSupplierWithOptionalBaseUnit() {
      // given
      final var doc = testDoc("test.unitless.gauge", "unitless desc", Type.GAUGE, null);

      // when
      final var gauge = MicrometerUtil.buildGauge(doc, () -> 7).register(registry);

      // then
      assertThat(gauge.getId().getName()).isEqualTo("test.unitless.gauge");
      assertThat(gauge.getId().getDescription()).isEqualTo("unitless desc");
      assertThat(gauge.getId().getBaseUnit()).isNull();
      assertThat(gauge.getId().getTags()).isEmpty();
      assertThat(gauge.value()).isEqualTo(7.0);
    }

    private static ExtendedMeterDocumentation testDoc(
        final String name,
        final String description,
        final Type type,
        final @Nullable String baseUnit) {
      return new ExtendedMeterDocumentation() {
        @Override
        public String getName() {
          return name;
        }

        @Override
        public Type getType() {
          return type;
        }

        @Override
        public @Nullable String getBaseUnit() {
          return baseUnit;
        }

        @Override
        public String getDescription() {
          return description;
        }
      };
    }
  }
}
