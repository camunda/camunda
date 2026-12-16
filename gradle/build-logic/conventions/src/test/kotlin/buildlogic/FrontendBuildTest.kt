/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package buildlogic

import java.nio.file.Files
import java.nio.file.Path
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class FrontendBuildTest {
  @TempDir private lateinit var projectDir: Path

  private fun projectWith(vararg properties: Pair<String, String>): Project {
    if (properties.isNotEmpty()) {
      Files.writeString(
        projectDir.resolve("gradle.properties"),
        properties.joinToString("\n", postfix = "\n") { (k, v) -> "$k=$v" },
      )
    }
    return ProjectBuilder.builder().withProjectDir(projectDir.toFile()).build()
  }

  @Test
  fun `should skip frontend builds by default`() {
    // given
    val project = projectWith()

    // when / then
    assertTrue(project.frontendBuildSkipped().get())
  }

  @Test
  fun `should enable frontend builds when skip_fe_build is false`() {
    // given
    val project = projectWith("skip.fe.build" to "false")

    // when / then
    assertFalse(project.frontendBuildSkipped().get())
  }

  @ParameterizedTest
  @ValueSource(strings = ["", "true", "TRUE"])
  fun `should skip frontend builds when skip_fe_build is empty or true`(value: String) {
    // given
    val project = projectWith("skip.fe.build" to value)

    // when / then
    assertTrue(project.frontendBuildSkipped().get())
  }

  @Test
  fun `should keep frontend builds skipped when quickly is false`() {
    // given
    val project = projectWith("quickly" to "false")

    // when / then
    assertTrue(project.frontendBuildSkipped().get())
  }
}
