import buildlogic.CONTAINER_TEST_TAG
import buildlogic.excludedTestGroups
import buildlogic.junitPlatformOptions
import io.camunda.gradle.flags.asEnabledFlag
import org.gradle.api.tasks.testing.Test

// Tests tagged @Tag("container") start the Camunda container image; this split keeps them out of
// `test` and `it` (and therefore `check`) so regular runs stay fast and never pull in the
// distribution or image build. `dockerIt` runs them instead and is intentionally not wired into
// `check`.
//
// The image wiring is added on top: docker-image-test-conventions builds the image from
// :camunda-zeebe before dockerIt runs; dist, which produces the image and cannot depend on
// itself, applies this plugin and wires its own buildDockerImage.
plugins { id("buildlogic.java-conventions") }

tasks.named<Test>("test") { junitPlatformOptions.excludeTags(CONTAINER_TEST_TAG) }

// `it` is opt-in now: only modules that apply integration-test-conventions (or the module variant)
// register it. Configure it lazily so this plugin still works where `it` is absent, and regardless
// of whether the IT convention is applied before or after this one.
tasks.withType<Test>().matching { it.name == "it" }.configureEach {
  junitPlatformOptions.excludeTags(CONTAINER_TEST_TAG)
}

tasks.register<Test>("dockerIt") {
  group = "verification"
  description = "Runs @Tag(\"$CONTAINER_TEST_TAG\") tests against the Camunda container image."
  testClassesDirs = sourceSets["test"].output.classesDirs
  classpath = sourceSets["test"].runtimeClasspath

  val smokeTest = providers.gradleProperty("smoke-test").asEnabledFlag().get()
  val excludedGroups = excludedTestGroups()
  junitPlatformOptions.includeTags(
    if (smokeTest) "$CONTAINER_TEST_TAG & smoke-test" else CONTAINER_TEST_TAG
  )
  if (excludedGroups.isNotEmpty()) {
    junitPlatformOptions.excludeTags(*excludedGroups.toTypedArray())
  }
}
