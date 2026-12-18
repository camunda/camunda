import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile

// Temporary migration check. Remove together with the CI step, apply line and src/msgpack.
val work = layout.buildDirectory.dir("msgpack").get().asFile
val archive = work.resolve("camunda-zeebe-8.11.0-SNAPSHOT.tar.gz")
val baseline = work.resolve("baseline")

// Resolve the distribution once per run: individual modules can be published at different times.
// Timestamped snapshots expire, so a fixed build number would eventually break clean CI runners.
val download = tasks.register("downloadMsgpackBaseline") {
  val target = archive
  val repo = "https://artifacts.camunda.com/artifactory/zeebe-io-snapshots/io/camunda/camunda-zeebe/8.11.0-SNAPSHOT"
  outputs.file(target)
  outputs.upToDateWhen { false }
  doLast {
    val metadata = URI("$repo/maven-metadata.xml").toURL().openConnection().apply {
      setRequestProperty("User-Agent", "Gradle")
    }.getInputStream().bufferedReader().use { it.readText() }
    val entry = metadata.split("<snapshotVersion>").drop(1)
      .map { it.substringBefore("</snapshotVersion>") }
      .single { "<extension>tar.gz</extension>" in it && "<classifier>" !in it }
    val version = Regex("<value>(8[.]11[.]0-[0-9.]+-[0-9]+)</value>").find(entry)?.groupValues?.get(1)
      ?: error("No distribution snapshot in $repo")
    val url = URI("$repo/camunda-zeebe-$version.tar.gz").toURL()
    val request = url.openConnection() as HttpURLConnection
    val expected = try {
      request.requestMethod = "HEAD"
      check(request.responseCode == 200) { "Cannot check $version: HTTP ${request.responseCode}" }
      checkNotNull(request.getHeaderField("X-Checksum-Sha256")) { "Missing SHA-256 for $version" }
    } finally {
      request.disconnect()
    }
    logger.lifecycle("MessagePack baseline: $version (SHA-256 $expected)")

    fun checksum(): String {
      val digest = MessageDigest.getInstance("SHA-256")
      target.inputStream().use { input ->
        java.security.DigestInputStream(input, digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
      }
      return HexFormat.of().formatHex(digest.digest())
    }

    if (!target.exists() || checksum() != expected) {
      url.openStream().use { input -> target.outputStream().use { input.copyTo(it) } }
      check(checksum() == expected) { "Wrong SHA-256 for $version" }
    }
  }
}

val unpack = tasks.register<Sync>("unpackMsgpackBaseline") {
  dependsOn(download)
  from(tarTree(archive)) { include("**/lib/*.jar") }
  into(baseline)
}

// Inspect the exact jar used for fixture discovery, not a separately resolved protocol snapshot.
val available = work.resolve("property-tree-available")
val probe = tasks.register("probeMsgpackSnapshot") {
  dependsOn(unpack)
  val marker = available
  val protocol = fileTree(baseline) { include("**/zeebe-protocol-impl-*.jar") }
  doLast {
    marker.delete()
    val job = "io/camunda/zeebe/protocol/impl/record/value/job/JobRecord"
    ZipFile(protocol.singleFile).use { jar ->
      check(jar.getEntry("$job.class") != null) { "Missing JobRecord in ${jar.name}" }
      if (jar.getEntry("${job}Codec.class") != null) {
        logger.lifecycle("Skipping MessagePack compatibility: the published distribution uses generated codecs")
      } else {
        marker.writeText(jar.name)
      }
    }
  }
}

fun Task.whileAvailable() {
  val marker = available
  dependsOn(probe)
  onlyIf("published distribution still uses the property tree") { marker.exists() }
}

val old = files(fileTree(baseline) { include("**/*.jar") }).builtBy(unpack)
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

// Only files cross JVM boundaries under build/msgpack/:
//   Fixtures (old only) -> inputs.json -> both generators -> {old,new}/cases.json
// Each verifier needs both outputs: its own for comparison and its peer's for cross-decoding.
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
  description = "Cross-read Zeebe records and state with the latest 8.11.0-SNAPSHOT distribution."
  dependsOn(verifyOld, verifyNew)
}
