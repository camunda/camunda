package buildlogic

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Tests the container-image wiring of the docker-image-test-conventions plugin against a fixture
 * build whose :camunda-zeebe builds the image through the real BuildDockerImage task with a fake
 * container CLI. The CLI derives the image id from the dist tar's checksum, so a changed tar means
 * a changed image, like a real rebuild. Dry runs cannot cover this: input invalidation and the
 * image values reaching the test JVM only show when tasks execute.
 */
class DockerImageConventionsTest {
  @TempDir lateinit var tempDir: Path

  @Test
  fun `should run dockerIt after the image build and pass the image to the test JVM`() {
    // given
    val fixture = copyFixture()

    // when
    val result =
      run(
        fixture,
        ":consumer:dockerIt",
        "-Pdocker.image=localhost:5000/camunda/camunda",
        cliArg(fixture),
      )

    // then: the image build is in the graph and runs before the tests
    assertEquals(TaskOutcome.SUCCESS, result.task(":camunda-zeebe:buildDockerImage")?.outcome)
    assertEquals(TaskOutcome.SUCCESS, result.task(":consumer:dockerIt")?.outcome)
    assertTrue(Files.exists(fixture.resolve("camunda-zeebe/build/docker/image.iid")))

    // then: the tests saw the image name, with an absent tag normalized to :latest
    assertEquals(
      "localhost:5000/camunda/camunda:latest|localhost:5000/camunda/camunda|latest",
      envDump(fixture),
    )
  }

  @Test
  fun `should rerun dockerIt when the image id changes`() {
    // given
    val fixture = copyFixture()
    run(fixture, ":consumer:dockerIt", cliArg(fixture))

    // when: the image build produces the same image id again
    val unchanged = run(fixture, ":consumer:dockerIt", cliArg(fixture))

    // then: the tests are up to date
    assertEquals(TaskOutcome.UP_TO_DATE, unchanged.task(":consumer:dockerIt")?.outcome)

    // when: the dist tar changes, so the fake CLI builds a different image id
    fixture.resolve("camunda-zeebe/distball.tar").writeText("changed distball")
    val rerun = run(fixture, ":consumer:dockerIt", cliArg(fixture))

    // then: the tests run again
    assertEquals(TaskOutcome.SUCCESS, rerun.task(":camunda-zeebe:buildDockerImage")?.outcome)
    assertEquals(TaskOutcome.SUCCESS, rerun.task(":consumer:dockerIt")?.outcome)
  }

  @Test
  fun `should not schedule the image build under quickly`() {
    // given
    val fixture = copyFixture()

    // when
    val result = run(fixture, ":consumer:dockerIt", "-Pquickly", cliArg(fixture))

    // then: skipping a Test task must not leave its expensive dependency running
    assertEquals(TaskOutcome.SKIPPED, result.task(":consumer:dockerIt")?.outcome)
    assertNull(result.task(":camunda-zeebe:buildDockerImage"))
    assertFalse(Files.exists(fixture.resolve("camunda-zeebe/build/docker/image.iid")))
  }

  @Test
  fun `should run dockerIt without the image build under skipBuild`() {
    // given
    val fixture = copyFixture()

    // when
    val first =
      run(
        fixture,
        ":consumer:dockerIt",
        "-Pdocker.skipBuild=true",
        "-Pdocker.image=localhost:5000/camunda/camunda",
        cliArg(fixture),
      )

    // then: no image build is scheduled, yet the tests still see the image
    assertNull(first.task(":camunda-zeebe:buildDockerImage"))
    assertEquals(TaskOutcome.SUCCESS, first.task(":consumer:dockerIt")?.outcome)
    assertEquals(
      "localhost:5000/camunda/camunda:latest|localhost:5000/camunda/camunda|latest",
      envDump(fixture),
    )

    // when: the tests run again against the same external image
    val second =
      run(
        fixture,
        ":consumer:dockerIt",
        "-Pdocker.skipBuild=true",
        "-Pdocker.image=localhost:5000/camunda/camunda",
        cliArg(fixture),
      )

    // then: Gradle cannot observe the external daemon, so they are never up to date
    assertEquals(TaskOutcome.SUCCESS, second.task(":consumer:dockerIt")?.outcome)
  }

  /** The fake CLI is passed with an absolute path, so the fixture needs no PATH entries. */
  private fun cliArg(fixture: Path): String =
    "-Pcontainer.cli=${fixture.resolve("fake-image-cli.sh")}"

  private fun envDump(fixture: Path): String =
    fixture.resolve("consumer/build/fixture-env.txt").readText()

  private fun run(fixture: Path, vararg arguments: String): BuildResult =
    GradleRunner.create()
      .withProjectDir(fixture.toFile())
      .withArguments(*arguments, "--console=plain")
      .withPluginClasspath()
      .build()

  private fun copyFixture(): Path {
    val sourceUrl =
      requireNotNull(javaClass.classLoader.getResource("fixtures/docker-image")) {
        "Docker image fixture is missing"
      }
    val source = Path.of(sourceUrl.toURI())
    val destination = tempDir.resolve("fixture-${Files.list(tempDir).use { it.count() }}")
    source.toFile().walkTopDown().forEach { file ->
      val relative = source.toFile().toPath().relativize(file.toPath())
      val target = destination.resolve(relative.toString())
      if (file.isDirectory) {
        target.createDirectories()
      } else {
        target.parent.createDirectories()
        file.copyTo(target.toFile())
        if (file.name == "fake-image-cli.sh") {
          assertTrue(target.toFile().setExecutable(true), "fake CLI must be executable")
        }
      }
    }
    return destination
  }
}
