/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.exporter.tasks.incident.IncidentQueueState;
import io.camunda.search.test.utils.TestObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class ExporterMetadataTest {
  @Test
  void shouldHaveNullFromPositionAndEmptyOrdinalPositionsWhenCreated() {
    // given
    final var source = new ExporterMetadata(TestObjectMapper.objectMapper());

    // when
    final var state = source.getIncidentQueueState();

    // then
    assertThat(state.fromPosition()).isNull();
    assertThat(state.storageOrdinalFromPositions()).isEmpty();
  }

  @Test
  void shouldRetainNullFromPositionAndEmptyOrdinalPositionsWhenAfterSerializationRoundTrip() {
    // given
    final var source = new ExporterMetadata(TestObjectMapper.objectMapper());
    final var destination = new ExporterMetadata(TestObjectMapper.objectMapper());

    // when
    final var bytes = source.serialize();
    destination.deserialize(bytes);
    final var state = destination.getIncidentQueueState();

    // then
    assertThat(state.fromPosition()).isNull();
    assertThat(state.storageOrdinalFromPositions()).isEmpty();
  }

  @Test
  void shouldSerializeToJson() {
    // given
    final var source = new ExporterMetadata(TestObjectMapper.objectMapper());
    final var destination = new ExporterMetadata(TestObjectMapper.objectMapper());
    source.setIncidentQueueState(IncidentQueueState.of(3L, Map.of(123, 456L)));
    destination.setIncidentQueueState(IncidentQueueState.none());

    // when
    final var bytes = source.serialize();
    destination.deserialize(bytes);

    // then
    assertThat(destination.getIncidentQueueState())
        .isEqualTo(IncidentQueueState.of(3L, Map.of(123, 456L)));
  }

  @Test
  void shouldNotUpdateIncidentPositionWithALowerValue() {
    // given
    final var metadata = new ExporterMetadata(TestObjectMapper.objectMapper());
    metadata.setIncidentQueueState(IncidentQueueState.of(3L));

    // when
    metadata.setIncidentQueueState(IncidentQueueState.of(2L));

    // then
    assertThat(metadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(3L));
  }

  @Test
  void shouldNotUpdateIncidentPositionWhenNoPositionProvided() {
    // given
    final var metadata = new ExporterMetadata(TestObjectMapper.objectMapper());
    metadata.setIncidentQueueState(IncidentQueueState.of(3L));

    // when
    metadata.setIncidentQueueState(IncidentQueueState.of(null, Map.of(123, 456L)));

    // then
    assertThat(metadata.getIncidentQueueState())
        .isEqualTo(IncidentQueueState.of(3L, Map.of(123, 456L)));
  }

  @Test
  void shouldNotUpdateStorageOrdinalIncidentPositionWithALowerValue() {
    // given
    final var metadata = new ExporterMetadata(TestObjectMapper.objectMapper());
    metadata.setIncidentQueueState(IncidentQueueState.of(3L, Map.of(123, 456L, 124, 789L)));

    // when
    metadata.setIncidentQueueState(IncidentQueueState.of(3L, Map.of(123, 455L, 124, 790L)));

    // then
    assertThat(metadata.getIncidentQueueState())
        .isEqualTo(IncidentQueueState.of(3L, Map.of(123, 456L, 124, 790L)));
  }

  @Test
  void shouldNotRemoveStorageOrdinalIncidentPositionFromExistingMetadata() {
    // given
    final var metadata = new ExporterMetadata(TestObjectMapper.objectMapper());
    metadata.setIncidentQueueState(IncidentQueueState.of(3L, Map.of(123, 456L, 124, 789L)));

    // when
    metadata.setIncidentQueueState(IncidentQueueState.of(3L, Map.of(123, 457L)));

    // then
    assertThat(metadata.getIncidentQueueState())
        .isEqualTo(IncidentQueueState.of(3L, Map.of(123, 457L, 124, 789L)));
  }

  @Test
  void shouldDeserializeIncidentQueueStateFromPreviousFormat() {
    // given
    final var serialized =
        """
        {
          "lastIncidentUpdatePosition": 3,
          "firstUserTaskKeys": {"ZEEBE_USER_TASK": -1, "JOB_WORKER": -1},
          "firstProcessMessageSubscriptionKey": -1
        }
        """;

    // when
    final var destination = new ExporterMetadata(TestObjectMapper.objectMapper());
    destination.deserialize(serialized.getBytes(StandardCharsets.UTF_8));

    // then
    assertThat(destination.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(3L));
  }

  @Test
  void shouldNotSerializeOrdinalIncidentPositionsIfNoneSet() throws IOException {
    // given
    final var mapper = TestObjectMapper.objectMapper();
    final var source = new ExporterMetadata(mapper);
    source.setIncidentQueueState(IncidentQueueState.of(3L));

    // when
    final var bytes = source.serialize();

    // then
    final var json = mapper.readValue(bytes, Map.class);
    assertThat(json)
        .isEqualTo(
            Map.of(
                "lastIncidentUpdatePosition",
                3,
                "firstUserTaskKeys",
                Map.of("ZEEBE_USER_TASK", -1, "JOB_WORKER", -1),
                "firstProcessMessageSubscriptionKey",
                -1));
  }

  @Test
  void shouldSerializeOrdinalIncidentPositionsIfSet() throws IOException {
    // given
    final var mapper = TestObjectMapper.objectMapper();
    final var source = new ExporterMetadata(mapper);
    source.setIncidentQueueState(IncidentQueueState.of(4L, Map.of(123, 456L)));

    // when
    final var bytes = source.serialize();

    // then
    final var json = mapper.readValue(bytes, Map.class);
    assertThat(json)
        .isEqualTo(
            Map.of(
                "lastIncidentUpdatePosition",
                4,
                "lastStorageOrdinalIncidentUpdatePositions",
                Map.of("123", 456),
                "firstUserTaskKeys",
                Map.of("ZEEBE_USER_TASK", -1, "JOB_WORKER", -1),
                "firstProcessMessageSubscriptionKey",
                -1));
  }

  @Test
  void shouldSerializeUnsetIncidentPositionAsMinusOne() throws IOException {
    // given
    final var mapper = TestObjectMapper.objectMapper();
    final var source = new ExporterMetadata(mapper);

    // when
    final var bytes = source.serialize();

    // then
    final var json = mapper.readValue(bytes, Map.class);
    assertThat(json)
        .isEqualTo(
            Map.of(
                "lastIncidentUpdatePosition",
                -1,
                "firstUserTaskKeys",
                Map.of("ZEEBE_USER_TASK", -1, "JOB_WORKER", -1),
                "firstProcessMessageSubscriptionKey",
                -1));
  }
}
