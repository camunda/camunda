package buildlogic

import org.gradle.api.Project

/**
 * JUnit tags excluded via `-PexcludedGroups`, mirroring Maven's `-DexcludedGroups`: comma
 * separated, trimmed, empty entries dropped. One parser for every consumer of the property, so the
 * Gradle side cannot drift from the tag exclusion the test tasks themselves apply.
 */
fun Project.excludedTestGroups(): List<String> =
  providers
    .gradleProperty("excludedGroups")
    .orNull
    ?.split(",")
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() } ?: emptyList()
