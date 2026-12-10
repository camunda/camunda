import buildlogic.CONTAINER_TEST_TAG
import buildlogic.DOCKER_IMAGE_USAGE
import buildlogic.dockerImageName
import buildlogic.excludedTestGroups
import buildlogic.useDockerImage
import io.camunda.gradle.flags.asEnabledFlag
import org.gradle.api.attributes.Usage
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions

// For modules with tests tagged @Tag("container") that start the Camunda container image:
// - Excludes "container" tests from `test` and `it` so regular builds/checks stay fast and never
//   pull in the distribution or Docker image build.
// - Registers `dockerIt`, which runs only @Tag("container") tests against the image built from
//   `:camunda-zeebe:buildDockerImage` (consumed via a variant, so no task path is referenced across
//   projects). `dockerIt` is intentionally not wired into `check`.
plugins { id("buildlogic.java-conventions") }

val dockerImageProviders = configurations.dependencyScope("dockerImageProviders")

val dockerImageIdFiles =
  configurations.resolvable("dockerImageIdFiles") {
    extendsFrom(dockerImageProviders.get())
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(DOCKER_IMAGE_USAGE)) }
  }

dependencies { add(dockerImageProviders.name, project(":camunda-zeebe")) }

tasks.named<Test>("test") { (options as JUnitPlatformOptions).excludeTags(CONTAINER_TEST_TAG) }

tasks.named<Test>("it") { (options as JUnitPlatformOptions).excludeTags(CONTAINER_TEST_TAG) }

tasks.register<Test>("dockerIt") {
  group = "verification"
  description = "Runs @Tag(\"$CONTAINER_TEST_TAG\") tests against the Camunda container image."
  testClassesDirs = sourceSets["test"].output.classesDirs
  classpath = sourceSets["test"].runtimeClasspath

  val smokeTest = providers.gradleProperty("smoke-test").asEnabledFlag().get()
  val excludedGroups = excludedTestGroups()
  val junitOptions = options as JUnitPlatformOptions
  junitOptions.includeTags(
    if (smokeTest) "$CONTAINER_TEST_TAG & smoke-test" else CONTAINER_TEST_TAG
  )
  if (excludedGroups.isNotEmpty()) {
    junitOptions.excludeTags(*excludedGroups.toTypedArray())
  }

  useDockerImage(dockerImageName(), dockerImageIdFiles.get())
}
