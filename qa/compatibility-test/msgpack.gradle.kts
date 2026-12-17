import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipInputStream

// Temporary: ./gradlew :camunda-qa-compatibility-test:msgpackCompatibility --continue
// The distribution's git.properties identifies 5fe8dc8023912a905672cf8ab17865c4d02b1743.
// Compared with 261a066a1f6, only CheckpointRecord changed among the 220 fixture types.
// See Fixtures for the timestamp bridge. Remove this script, its apply line and src/msgpack
// after migration. No task here is attached to test, check or a published configuration.

val snapshot = "8.11.0-20261217.135751-1003"
val sha256 = "d6d4c6a12409336807215ba5d29e170487f485696fe3e5fe669dd5ad06a1a5df"
val repo = "https://artifacts.camunda.com/artifactory/zeebe-io-snapshots/io/camunda"
val work = layout.buildDirectory.dir("msgpack").get().asFile
val archive = work.resolve("camunda-zeebe-$snapshot.tar.gz")

// Probe the moving snapshot, but never compile against it or put it on a runner classpath.
val available = work.resolve("property-tree-available")
val probe = tasks.register("probeMsgpackSnapshot") {
  val marker = available
  val base = "$repo/zeebe-protocol-impl/8.11.0-SNAPSHOT"
  doLast {
    marker.parentFile.mkdirs()
    marker.delete()
    val metadata = URI("$base/maven-metadata.xml").toURL().openConnection().apply {
      setRequestProperty("User-Agent", "Gradle")
    }.getInputStream().bufferedReader().use { it.readText() }
    val version = Regex("<value>(8[.]11[.]0-[0-9.]+-[0-9]+)</value>").find(metadata)?.groupValues?.get(1)
      ?: error("No protocol snapshot in $base")
    val url = URI("$base/zeebe-protocol-impl-$version.jar").toURL()
    val job = "io/camunda/zeebe/protocol/impl/record/value/job/JobRecord"
    val entries = ZipInputStream(url.openStream().buffered()).use { zip ->
      generateSequence { zip.nextEntry?.name }.toSet()
    }
    check("$job.class" in entries) { "Missing JobRecord in $version" }
    if ("${job}Codec.class" in entries) {
      logger.lifecycle("Skipping MessagePack compatibility: $version already uses generated codecs")
    } else {
      marker.writeText(version)
    }
  }
}

fun Task.whileAvailable() {
  val marker = available
  dependsOn(probe)
  onlyIf("latest protocol snapshot still uses the property tree") { marker.exists() }
}

val download = tasks.register("downloadMsgpackBaseline") {
  whileAvailable()
  val target = archive
  val checksum = sha256
  val address = "$repo/camunda-zeebe/8.11.0-SNAPSHOT/${archive.name}"
  outputs.file(target)
  doLast {
    val digest = MessageDigest.getInstance("SHA-256")
    if (!target.exists()) {
      URI(address).toURL().openStream().use { input -> target.outputStream().use { input.copyTo(it) } }
    }
    target.inputStream().use { input ->
      java.security.DigestInputStream(input, digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
    }
    if (HexFormat.of().formatHex(digest.digest()) != checksum) {
      target.delete()
      error("Wrong SHA-256 for ${target.name}")
    }
  }
}

val unpack = tasks.register<Sync>("unpackMsgpackBaseline") {
  whileAvailable()
  dependsOn(download)
  from(tarTree(archive)) { include("**/lib/*.jar") }
  into(work.resolve("baseline"))
}

val old = files(fileTree(work.resolve("baseline")) { include("**/*.jar") }).builtBy(unpack)
val current = configurations.create("msgpackCurrent") {
  isCanBeConsumed = false
  attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME)) }
}
dependencies.add(current.name, project(":zeebe-workflow-engine"))

// javac reads these annotations from protocol interfaces. They are not runtime dependencies.
val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
val annotations = configurations.create("msgpackCompileOnly") { isCanBeConsumed = false }
for (alias in listOf("org-immutables-value", "org-immutables-annotate")) {
  dependencies.add(annotations.name, catalog.findLibrary(alias).get())
}

fun runner(side: String, jars: FileCollection): FileCollection {
  val compile = tasks.register<JavaCompile>("compile${side}MsgpackHarness") {
    whileAvailable()
    source("src/msgpack/java")
    if (side == "New") exclude("**/Fixtures.java")
    classpath = jars + annotations
    destinationDirectory.set(work.resolve("classes/$side"))
    options.release.set(21)
    options.compilerArgs.addAll(listOf("-proc:none", "-Werror"))
  }
  return files(compile, jars)
}

val launcher = extensions.getByType<JavaToolchainService>().launcherFor {
  languageVersion.set(JavaLanguageVersion.of(21))
}

val oldRunner = runner("Old", old)
val newRunner = runner("New", current)
fun run(name: String, runner: FileCollection, main: String, vararg arguments: String) =
  tasks.register<JavaExec>(name) {
    whileAvailable()
    javaLauncher.set(launcher)
    classpath = runner
    mainClass.set("io.camunda.compat.$main")
    args(work, *arguments)
    jvmArgs("--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED")
  }

val fixtures = run("msgpackFixtures", oldRunner, "Fixtures")
val generateOld = run("generateOldMsgpack", oldRunner, "Compatibility", "generate", "old")
val generateNew = run("generateNewMsgpack", newRunner, "Compatibility", "generate", "new")
generateOld.configure { dependsOn(fixtures) }
generateNew.configure { dependsOn(fixtures) }
val verifyNew = run("verifyNewMsgpack", newRunner, "Compatibility", "verify", "new")
val verifyOld = run("verifyOldMsgpack", oldRunner, "Compatibility", "verify", "old")
verifyNew.configure { dependsOn(generateNew, generateOld) }
verifyOld.configure { dependsOn(generateNew, generateOld) }
tasks.register("msgpackCompatibility") {
  group = "verification"
  description = "Cross-read Zeebe records and state with the pinned $snapshot distribution."
  dependsOn(verifyOld, verifyNew)
}
