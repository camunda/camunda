package io.camunda.gradle.flags

import org.gradle.api.provider.Provider

/**
 * Reads a Gradle property as a boolean flag, defaulting to `false` when unset.
 *
 * An empty value means "enabled" so that `-Pflag` works without a value. Otherwise only `"true"`
 * and `"false"` (case-insensitive, trimmed) are accepted; any other value fails fast so typos like
 * `-Pflag=ture` do not silently disable the flag.
 */
fun Provider<String>.asEnabledFlag(): Provider<Boolean> = map { value ->
  when (value.trim().lowercase()) {
    "",
    "true" -> true
    "false" -> false
    else ->
      throw IllegalArgumentException(
        "Invalid boolean flag value '$value' (expected empty, 'true', or 'false')",
      )
  }
}
  .orElse(false)
