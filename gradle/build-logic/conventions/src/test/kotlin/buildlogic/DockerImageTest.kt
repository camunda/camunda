/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class DockerImageTest {
  @ParameterizedTest
  @CsvSource(
    value =
      [
        "camunda/camunda, camunda/camunda:latest",
        "camunda/camunda:SNAPSHOT, camunda/camunda:SNAPSHOT",
        "camunda/camunda:latest, camunda/camunda:latest",
        // A colon before the last slash is a registry port, not a tag.
        "localhost:5000/camunda/camunda, localhost:5000/camunda/camunda:latest",
        "localhost:5000/camunda/camunda:8.8, localhost:5000/camunda/camunda:8.8",
      ],
  )
  fun `should default the tag to latest when none is given`(raw: String, normalized: String) {
    assertEquals(normalized, normalizeImageName(raw))
  }
}
