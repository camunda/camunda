package buildlogic

import java.io.File
import java.io.Serializable
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SkipWhenEmpty
import org.gradle.api.tasks.TaskAction

/**
 * Fails when a module has IT-named test sources but has not opted into the `it` task.
 *
 * Maven's Surefire/Failsafe split applies to every module: `IT*`, `*IT` and `*ITCase` classes run
 * under Failsafe without touching the pom. In Gradle `it` is opt-in, so a module that adds its
 * first IT-named class without applying `buildlogic.integration-test-conventions` would run it in
 * `test` (or skip it entirely). The check reads the module's test source set, so it also covers
 * extra `srcDir`s such as `src/it/java`, and `@SkipWhenEmpty` makes it a no-op in unit-only
 * modules.
 */
abstract class VerifyIntegrationTestOptIn : DefaultTask() {
  @get:InputFiles
  @get:SkipWhenEmpty
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val itSources: ConfigurableFileCollection

  @TaskAction
  fun verify() {
    val files = itSources.files.map { it.path }.sorted()
    throw GradleException(
      buildString {
        appendLine(
          "IT-named test sources require the Gradle `it` task (Maven Failsafe equivalent):",
        )
        files.forEach { appendLine("  $it") }
        appendLine("Apply buildlogic.integration-test-conventions, or")
        append("buildlogic.integration-test-module-conventions for IT-only modules.")
      },
    )
  }
}

/**
 * Matches the Maven Failsafe class-name families (`IT*`, `*IT`, `*ITCase`) among Java sources.
 *
 * Used as a `FileCollection.filter` spec rather than a `FileTree.matching` pattern: Gradle's
 * `@SkipWhenEmpty` does not treat an empty pattern-filtered tree as empty, so the guard would run
 * in every module instead of skipping with `NO-SOURCE`. Serializable so the configuration cache can
 * store it.
 */
class IntegrationTestNameSpec : Spec<File>, Serializable {
  override fun isSatisfiedBy(file: File): Boolean {
    val name = file.name
    return name.endsWith(".java") &&
      (name.startsWith("IT") || name.endsWith("IT.java") || name.endsWith("ITCase.java"))
  }
}
