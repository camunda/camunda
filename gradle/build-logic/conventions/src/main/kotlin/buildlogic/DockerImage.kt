package buildlogic

import io.camunda.gradle.flags.asEnabledFlag
import org.gradle.api.Project
import org.gradle.api.attributes.Usage
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test

/** Usage attribute of the variant that publishes the id file of the container image. */
const val DOCKER_IMAGE_USAGE = "camunda-docker-image"

/** JUnit 5 tag for tests that run against the locally built Camunda container image. */
const val CONTAINER_TEST_TAG = "container"

/** Image built by `buildDockerImage` and used by the tests, overridable with -Pdocker.image. */
fun Project.dockerImageName(): Provider<String> =
  providers.gradleProperty("docker.image").orElse("camunda/camunda:current-test")

/**
 * Appends the tag Docker would default to anyway, so the value is unambiguous downstream: a colon
 * before the last slash is a registry port, not a tag, so only a colon after it counts.
 */
fun normalizeImageName(raw: String): String =
  if (raw.substringAfterLast('/').contains(':')) raw else "$raw:latest"

/**
 * Registers `buildDockerImage`, which builds the Camunda container image from the distribution tar
 * [distball]. The image is tagged with [dockerImageName].
 */
fun Project.registerBuildDockerImage(
  distball: Provider<RegularFile>,
): TaskProvider<BuildDockerImage> {
  val buildDockerImage =
    tasks.register("buildDockerImage", BuildDockerImage::class.java) {
      group = "distribution"
      description =
        "Builds the Camunda container image (-Pdocker.image=name:tag, -Pcontainer.cli=docker|podman)."
      this.distball.set(distball)
      buildFiles.from(
        layout.settingsDirectory.file("camunda.Dockerfile"),
        layout.settingsDirectory.file("zeebe/docker/utils/jvm.options"),
      )
      image.set(dockerImageName())
      contextDirectory.set(layout.settingsDirectory)
      imageIdFile.set(layout.buildDirectory.file("docker/image.iid"))
    }

  // Container tests in other projects consume the id file, which makes them wait for the image.
  configurations.consumable("dockerImageElements") {
    attributes {
      attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, DOCKER_IMAGE_USAGE))
    }
    outgoing.artifact(buildDockerImage.flatMap { it.imageIdFile }) { builtBy(buildDockerImage) }
  }

  return buildDockerImage
}

/**
 * Points the container tests of this task at [image] and makes the task wait for it. The id file
 * and the image name are task inputs, so the tests run again when the image changes.
 *
 * Does nothing under `-Pquickly`: a Test task is only skipped, its dependencies still run, and
 * building the distribution image is far too expensive to pay for a skipped task.
 *
 * Under `-Pdocker.skipBuild`, skips wiring [imageIdFile] so tests can run against an externally
 * built image (for example in CI) without rebuilding the distribution or image; because Gradle
 * cannot observe external daemon state, up-to-date checks are disabled in that mode.
 */
fun Test.useDockerImage(image: Provider<String>, imageIdFile: FileCollection) {
  if (project.providers.gradleProperty("quickly").asEnabledFlag().get()) return

  val skipBuild = project.providers.gradleProperty("docker.skipBuild").asEnabledFlag().get()
  if (!skipBuild) {
    inputs
      .files(imageIdFile)
      .withPropertyName("dockerImageId")
      .withPathSensitivity(PathSensitivity.NONE)
  } else {
    outputs.upToDateWhen { false }
  }
  val name = image.map(::normalizeImageName)
  inputs.property("dockerImage", name)
  // environment() takes Any and would stringify a provider, so resolve it when the task runs.
  doFirst {
    val resolved = name.get()
    environment("CAMUNDA_TEST_DOCKER_IMAGE", resolved)
    environment("CAMUNDA_CONTAINER_IMAGE", resolved.substringBeforeLast(':'))
    environment("CAMUNDA_CONTAINER_VERSION", resolved.substringAfterLast(':'))
  }
}
