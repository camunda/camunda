package buildlogic

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Tests the per-module guard that keeps Gradle's opt-in `it` task aligned with Maven's
 * Surefire/Failsafe split. The fixture holds a unit-only module and one that applies
 * `buildlogic.integration-test-conventions`; only a real build shows the `testClasses` wiring and
 * the `NO-SOURCE` skip in unit-only modules.
 */
class IntegrationTestOptInGuardTest {
  @TempDir lateinit var tempDir: Path

  @Test
  fun `should fail testClasses when a unit-only module adds an IT class`() {
    // given
    val fixture = copyFixture()
    writeItClass(fixture, "unit-only", "AddedIT")
    writeItClass(fixture, "unit-only", "OtherITCase")

    // when
    val result = runAndFail(fixture, ":unit-only:testClasses")

    // then: the guard fails the build and points at every file and the opt-in plugin
    assertEquals(TaskOutcome.FAILED, result.task(":unit-only:verifyIntegrationTestOptIn")?.outcome)
    assertTrue(result.output.contains("AddedIT.java"), result.output)
    assertTrue(result.output.contains("OtherITCase.java"), result.output)
    assertTrue(result.output.contains("buildlogic.integration-test-conventions"), result.output)
  }

  @Test
  fun `should skip the guard when a unit-only module has only unit tests`() {
    // given: the module has an ordinary unit-test source, which the guard must not match
    val fixture = copyFixture()

    // when
    val result = run(fixture, ":unit-only:testClasses")

    // then
    assertEquals(
      TaskOutcome.NO_SOURCE,
      result.task(":unit-only:verifyIntegrationTestOptIn")?.outcome,
    )
  }

  @Test
  fun `should skip the guard when the module opts into integration tests`() {
    // given: the opted-in module already contains an IT class
    val fixture = copyFixture()

    // when
    val result = run(fixture, ":opted-in:testClasses")

    // then
    assertEquals(TaskOutcome.SKIPPED, result.task(":opted-in:verifyIntegrationTestOptIn")?.outcome)
  }

  @Test
  fun `should run IT classes only under it and unit tests only under test`() {
    // given
    val testFixture = copyFixture()
    val itFixture = copyFixture()

    // when
    run(testFixture, ":opted-in:test")
    run(itFixture, ":opted-in:it")

    // then
    assertTrue(Files.exists(marker(testFixture, "UnitTest")))
    assertFalse(Files.exists(marker(testFixture, "OptedInIT")))
    assertTrue(Files.exists(marker(itFixture, "OptedInIT")))
    assertFalse(Files.exists(marker(itFixture, "UnitTest")))
  }

  @Test
  fun `should wire test and it into check`() {
    // given
    val fixture = copyFixture()

    // when
    val result = run(fixture, ":opted-in:check", "--dry-run")

    // then
    assertTrue(result.output.contains(":opted-in:test"), result.output)
    assertTrue(result.output.contains(":opted-in:it"), result.output)
  }

  private fun marker(fixture: Path, name: String): Path =
    fixture.resolve("opted-in/build/ran/$name.txt")

  private fun writeItClass(fixture: Path, module: String, name: String) {
    val file = fixture.resolve("$module/src/test/java/fixture/$name.java")
    file.parent.createDirectories()
    file.writeText("package fixture;\n\nclass $name {}\n")
  }

  private fun run(fixture: Path, vararg arguments: String): BuildResult =
    runner(fixture, arguments).build()

  private fun runAndFail(fixture: Path, vararg arguments: String): BuildResult =
    runner(fixture, arguments).buildAndFail()

  private fun runner(fixture: Path, arguments: Array<out String>): GradleRunner =
    GradleRunner.create()
      .withProjectDir(fixture.toFile())
      .withArguments(*arguments, "--console=plain")
      .withPluginClasspath()

  private fun copyFixture(): Path {
    val sourceUrl =
      requireNotNull(javaClass.classLoader.getResource("fixtures/integration-test-opt-in")) {
        "Integration test opt-in fixture is missing"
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
      }
    }
    return destination
  }
}
