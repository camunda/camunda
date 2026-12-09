import buildlogic.DOCKER_IMAGE_USAGE
import buildlogic.dockerImageName
import buildlogic.useDockerImage
import org.gradle.api.attributes.Usage
import org.gradle.api.tasks.testing.Test

// For modules whose integration tests start the Camunda container image: builds the image from the
// distribution before the tests run. The image id file is consumed from the distribution project
// through a variant, so no task path is referenced across projects.
//
// Modules that need the image on a task other than `it` (qa/testcontainer wires its `test` task)
// fetch the `dockerImageIdFiles` configuration and call useDockerImage themselves; that
// configuration is this plugin's public contract.
val dockerImageProviders = configurations.dependencyScope("dockerImageProviders")

val dockerImageIdFiles =
  configurations.resolvable("dockerImageIdFiles") {
    extendsFrom(dockerImageProviders.get())
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(DOCKER_IMAGE_USAGE)) }
  }

dependencies { add(dockerImageProviders.name, project(":camunda-zeebe")) }

tasks.withType<Test>().configureEach {
  // configureEach, not tasks.named: java-conventions registers `it`, and the plugin order
  // varies between modules.
  if (name == "it") {
    useDockerImage(dockerImageName(), dockerImageIdFiles.get())
  }
}
