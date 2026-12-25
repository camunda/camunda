package io.camunda.gradle.flags

import org.gradle.api.provider.Property
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class FlagsTest {
  private val objects = ProjectBuilder.builder().build().objects

  private fun flagProperty(value: String? = null): Property<String> =
    objects.property(String::class.java).apply { if (value != null) set(value) }

  @Test
  fun `should default to false when unset`() {
    // given
    val property = flagProperty()

    // when / then
    assertFalse(property.asEnabledFlag().get())
  }

  @ParameterizedTest
  @ValueSource(strings = ["", "   ", "true", "TRUE", " True "])
  fun `should enable flag for empty or true values`(value: String) {
    // given
    val property = flagProperty(value)

    // when / then
    assertTrue(property.asEnabledFlag().get())
  }

  @ParameterizedTest
  @ValueSource(strings = ["false", "FALSE", " False "])
  fun `should disable flag for false values`(value: String) {
    // given
    val property = flagProperty(value)

    // when / then
    assertFalse(property.asEnabledFlag().get())
  }

  @ParameterizedTest
  @ValueSource(strings = ["ture", "yes", "1", "0"])
  fun `should fail fast on invalid flag values`(value: String) {
    // given
    val property = flagProperty(value)

    // when
    val error =
      assertThrows(IllegalArgumentException::class.java) { property.asEnabledFlag().get() }

    // then
    assertEquals(
      "Invalid boolean flag value '$value' (expected empty, 'true', or 'false')",
      error.message,
    )
  }
}
