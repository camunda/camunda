import buildlogic.excludedTestGroups
import buildlogic.junitPlatformOptions
import io.camunda.gradle.flags.asEnabledFlag
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.named

plugins { id("buildlogic.parent-conventions") }

// IT-only modules have no unit tests; test is a no-op.
tasks.named<Test>("test") {
  testClassesDirs = files()
  classpath = files()
}

// IT-only modules: run all test classes, no naming-convention filter needed.
tasks.named<Test>("it") {
  setIncludes(emptySet())

  // Mirror the Maven `smoke-test` profile: run only @Tag("smoke-test") tests, and honor
  // -PexcludedGroups (comma-separated tags) the same way Maven's -DexcludedGroups does
  // (used to skip the "container" tag on runners without Docker).
  val smokeTest = providers.gradleProperty("smoke-test").asEnabledFlag().get()
  val excludedGroups = excludedTestGroups()

  if (smokeTest) {
    junitPlatformOptions.includeTags("smoke-test")
  }
  if (excludedGroups.isNotEmpty()) {
    junitPlatformOptions.excludeTags(*excludedGroups.toTypedArray())
  }
}

tasks.named("check") { dependsOn(tasks.named("it")) }
