package buildlogic

import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault

/**
 * Builds the Camunda container image from `camunda.Dockerfile` and a distribution tar.
 *
 * The image lives in the container daemon, which Gradle cannot observe, so the task always runs and
 * relies on the container layer cache; it is never restored from the build cache. The image id file
 * is the output that records the last build.
 */
@DisableCachingByDefault(because = "The image lives in the container daemon, not in the outputs")
abstract class BuildDockerImage
@Inject
constructor(private val execOperations: ExecOperations, providers: ProviderFactory) :
  DefaultTask() {

  @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val distball: RegularFileProperty

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val buildFiles: ConfigurableFileCollection

  @get:Input abstract val image: Property<String>

  /**
   * `docker` or `podman`; `build` is common to both, unlike `buildx`. Defaults to -Pcontainer.cli,
   * else whichever of the two is on PATH. When neither is, [build] fails with a hint instead of an
   * exec "command not found" — after the dist tarball has already been built.
   */
  @get:Input abstract val cli: Property<String>

  /**
   * The Dockerfile's `BASE` build argument: `hardened` (default, needs access to the Minimus
   * registry) or `public` (Temurin). Set with -Pdocker.base=public to build without that access.
   */
  @get:Input @get:Optional abstract val base: Property<String>

  /** The Docker build context; [distball] is passed relative to it. */
  @get:Internal abstract val contextDirectory: DirectoryProperty

  @get:OutputFile abstract val imageIdFile: RegularFileProperty

  init {
    outputs.upToDateWhen { false }
    base.convention(providers.gradleProperty("docker.base"))
    cli.convention(
      providers
        .gradleProperty("container.cli")
        .orElse(providers.environmentVariable("PATH").map(::firstCliOnPath).orElse("")),
    )
  }

  /**
   * `docker` or `podman`, whichever is executable on [path] first; empty if neither is installed.
   * Windows installs them as `docker.exe` and `podman.exe`, which `File.canExecute` does not infer.
   */
  private fun firstCliOnPath(path: String): String =
    listOf("docker", "podman").firstOrNull { name ->
      path.split(File.pathSeparator).any { dir ->
        listOf(File(dir, name), File(dir, "$name.exe")).any { it.isFile && it.canExecute() }
      }
    } ?: ""

  @TaskAction
  fun build() {
    val cliName = cli.get()
    check(cliName.isNotEmpty()) {
      "No container CLI (docker or podman) found on PATH. Install one, or set its location with -Pcontainer.cli."
    }
    val context = contextDirectory.get().asFile
    // The Dockerfile runs on Linux, so the path must use `/` even when Gradle runs on Windows.
    val distballPath = distball.get().asFile.relativeTo(context).invariantSeparatorsPath
    val baseArgs = base.map { listOf("--build-arg", "BASE=$it") }.getOrElse(emptyList())
    execOperations.exec {
      workingDir = context
      // camunda.Dockerfile uses BuildKit syntax (`COPY --link`); podman ignores this env var.
      environment("DOCKER_BUILDKIT", "1")
      commandLine(
        cliName,
        "build",
        "--target",
        "app",
        "-f",
        "camunda.Dockerfile",
        "-t",
        image.get(),
        "--iidfile",
        imageIdFile.get().asFile.absolutePath,
        "--build-arg",
        "DISTBALL=$distballPath",
        *baseArgs.toTypedArray(),
        ".",
      )
    }
  }
}
