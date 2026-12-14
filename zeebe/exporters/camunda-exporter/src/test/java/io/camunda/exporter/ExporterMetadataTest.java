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
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

final class ExporterMetadataTest {
  @Test
  void shouldSerializeToJson() {
    // given
    final var source = new ExporterMetadata(TestObjectMapper.objectMapper());
    final var destination = new ExporterMetadata(TestObjectMapper.objectMapper());
    source.setIncidentQueueState(IncidentQueueState.of(3));
    destination.setIncidentQueueState(IncidentQueueState.none());

    // when
    final var bytes = source.serialize();
    destination.deserialize(bytes);

    // then
    assertThat(destination.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(3));
  }

  @Test
  void shouldNotUpdateIncidentPositionWithALowerValue() {
    // given
    final var metadata = new ExporterMetadata(TestObjectMapper.objectMapper());
    metadata.setIncidentQueueState(IncidentQueueState.of(3));

    // when
    metadata.setIncidentQueueState(IncidentQueueState.of(2));

    // then
    assertThat(metadata.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(3));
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
    assertThat(destination.getIncidentQueueState()).isEqualTo(IncidentQueueState.of(3));
  }
}
