/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gradle.flags

import java.nio.file.Files
import java.nio.file.Path
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class TestJvmHeapTest {
  @TempDir private lateinit var projectDir: Path

  private val objects = ProjectBuilder.builder().build().objects

  private fun providersWith(heapProperty: String? = null): ProviderFactory {
    if (heapProperty != null) {
      Files.writeString(
        projectDir.resolve("gradle.properties"),
        "$TEST_JVM_MAX_HEAP_PROPERTY=$heapProperty\n",
      )
    }
    return ProjectBuilder.builder().withProjectDir(projectDir.toFile()).build().providers
  }

  private fun moduleDefault(size: String): Provider<String> =
    objects.property(String::class.java).value(size)

  @Test
  fun `should use the module or central default when the property is unset`() {
    // given
    val providers = providersWith()

    // when / then
    assertEquals("4g", providers.testJvmMaxHeap(moduleDefault("4g")).get())
    assertEquals(
      TEST_JVM_MAX_HEAP_DEFAULT,
      providers.testJvmMaxHeap(objects.property(String::class.java)).get(),
    )
  }

  @Test
  fun `should prefer the property over the module default`() {
    // given
    val providers = providersWith("6g")

    // when / then
    assertEquals("6g", providers.testJvmMaxHeap(moduleDefault("4g")).get())
  }

  @Test
  fun `should fail fast on an invalid heap size`() {
    // given
    val providers = providersWith("2gb")

    // when
    val error =
      assertThrows(IllegalArgumentException::class.java) {
        providers.testJvmMaxHeap(moduleDefault("4g")).get()
      }

    // then
    assertEquals(
      "Invalid heap size '2gb' (expected a number with an optional k, m, g, or t suffix, e.g. '2g')",
      error.message,
    )
  }
}
