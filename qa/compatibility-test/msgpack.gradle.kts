import java.util.zip.ZipFile

// Temporary migration check. Remove together with the CI step, snapshot repository, apply line and src/msgpack.
val work = layout.buildDirectory.dir("msgpack").get().asFile
val baseline = work.resolve("baseline")

// Use a single published distribution because individual modules can be published at different times.
val archive = configurations.create("msgpackBaseline") {
  isCanBeConsumed = false
  resolutionStrategy.cacheChangingModulesFor(0, "seconds")
}
dependencies.add(archive.name, "io.camunda:camunda-zeebe:8.11.0-SNAPSHOT@tar.gz")

val unpack = tasks.register<Sync>("unpackMsgpackBaseline") {
  from(tarTree(archive.elements.map { it.single() })) { include("**/lib/*.jar") }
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
dependencies.add(current.name, dependencies.project(":zeebe-workflow-engine"))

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

val cleanFixtures = tasks.register<Delete>("cleanMsgpackFixtures") {
  delete(work.resolve("inputs.json"), work.resolve("old"), work.resolve("new"))
}

// Only files cross JVM boundaries under build/msgpack/:
//   Fixtures (old only) -> inputs.json -> both generators -> {old,new}/cases.json
// Each verifier needs both outputs: its own for comparison and its peer's for cross-decoding.
val fixtures = run("msgpackFixtures", oldRunner, "Fixtures")
fixtures.configure { dependsOn(cleanFixtures) }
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
