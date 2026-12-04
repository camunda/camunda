import io.camunda.gradle.flags.asEnabledFlag
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.named

plugins {
  id("buildlogic.parent-conventions")
  id("buildlogic.integration-test-conventions")
}

// IT-only modules have no unit tests; test is a no-op.
tasks.named<Test>("test") {
  testClassesDirs = files()
  classpath = files()
}

tasks.named<Test>("it") {
  // The QA parents route both Surefire and Failsafe class names to Failsafe.
  include("**/Test*.class", "**/*Test.class", "**/*Tests.class", "**/*TestCase.class")

  // Mirror the Maven `smoke-test` profile: run only @Tag("smoke-test") tests, and honor
  // -PexcludedGroups (comma-separated tags) the same way Maven's -DexcludedGroups does
  // (used to skip the "container" tag on runners without Docker).
  val smokeTest = providers.gradleProperty("smoke-test").asEnabledFlag().get()
  val excludedGroups =
    providers
      .gradleProperty("excludedGroups")
      .orNull
      ?.split(",")
      ?.map { it.trim() }
      ?.filter { it.isNotEmpty() }
      .orEmpty()

  useJUnitPlatform {
    if (smokeTest) {
      includeTags("smoke-test")
    }
    if (excludedGroups.isNotEmpty()) {
      excludeTags(*excludedGroups.toTypedArray())
    }
  }
}
