import buildlogic.DOCKER_IMAGE_USAGE
import buildlogic.dockerImageName
import buildlogic.useDockerImage
import org.gradle.api.attributes.Usage
import org.gradle.api.tasks.testing.Test

// For modules whose @Tag("container") tests start the Camunda container image: applies the
// container test split (container-test-conventions) and builds the image from the distribution
// before dockerIt runs. The image id file is consumed from the distribution project through a
// variant, so no task path is referenced across projects.
plugins { id("buildlogic.container-test-conventions") }

val dockerImageProviders = configurations.dependencyScope("dockerImageProviders")

val dockerImageIdFiles =
  configurations.resolvable("dockerImageIdFiles") {
    extendsFrom(dockerImageProviders.get())
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, DOCKER_IMAGE_USAGE)) }
  }

dependencies { add(dockerImageProviders.name, project(":camunda-zeebe")) }

tasks.named<Test>("dockerIt") { useDockerImage(dockerImageName(), dockerImageIdFiles.get()) }
