import buildlogic.ARTIFACT_KIND
import buildlogic.readMavenLicenseSettings
import buildlogic.skipWhen
import buildlogic.spotbugsEngineVersion
import buildlogic.requiredVersion
import com.diffplug.gradle.spotless.SpotlessCheck
import com.diffplug.gradle.spotless.SpotlessExtension
import io.camunda.gradle.flags.TestJvmHeap
import com.github.spotbugs.snom.Confidence
import com.github.spotbugs.snom.Effort
import com.github.spotbugs.snom.SpotBugsTask
import io.camunda.gradle.flags.asEnabledFlag
import io.camunda.gradle.flags.testJvmMaxHeap
import io.camunda.gradle.pom.PomResolver
import io.camunda.gradle.pom.promotedErrorProneChecks
import net.ltgt.gradle.errorprone.errorprone
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.jvm.tasks.Jar

plugins {
  `java-library`
  `maven-publish`
  checkstyle
  id("com.github.spotbugs")
  id("com.diffplug.spotless")
  id("net.ltgt.errorprone")
  id("org.gradle.test-retry")
  id("buildlogic.dependency-report-conventions")
  id("buildlogic.jacoco-conventions")
}

group = "io.camunda"

java {
  sourceCompatibility = JavaVersion.VERSION_21
  targetCompatibility = JavaVersion.VERSION_21
}

val versionCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
val googleJavaFormatVersion =
  versionCatalog.requiredVersion("com-google-googlejavaformat-google-java-format")
val isCi =
  providers.environmentVariable("CI").map { it.equals("true", ignoreCase = true) }.getOrElse(false)
val quickly = providers.gradleProperty("quickly").asEnabledFlag()
val skipErrorProne = providers.gradleProperty("errorprone.skip").asEnabledFlag().get()
// Maven's error-prone.checks property is the single source of truth so the two builds cannot
// enforce different checks.
val errorProneChecks =
  providers
    .fileContents(layout.settingsDirectory.file("parent/pom.xml"))
    .asText
    .map { pomXml -> PomResolver(pomXml).promotedErrorProneChecks() }

dependencies {
  // A consumer that requests an artifact kind must get that variant, not the default jar variant.
  attributesSchema {
    setAttributeDisambiguationPrecedence(listOf(ARTIFACT_KIND) + attributeDisambiguationPrecedence)
  }
  add("implementation", platform(versionCatalog.findLibrary("org-junit-junit-bom").get()))
  add("errorprone", versionCatalog.findLibrary("com-google-errorprone-error-prone-core").get())
  add("errorprone", versionCatalog.findLibrary("com-uber-nullaway-nullaway").get())
  add("testImplementation", versionCatalog.findLibrary("org-junit-jupiter-junit-jupiter-api").get())
  add(
    "testImplementation",
    versionCatalog.findLibrary("org-junit-jupiter-junit-jupiter-params").get(),
  )
  add("testRuntimeOnly", versionCatalog.findLibrary("org-junit-jupiter-junit-jupiter-engine").get())
  add(
    "testRuntimeOnly",
    versionCatalog.findLibrary("org-junit-platform-junit-platform-launcher").get(),
  )
  add("testImplementation", versionCatalog.findLibrary("org-assertj-assertj-core").get())
}

extensions.configure<SpotlessExtension> {
  isEnforceCheck = isCi

  java {
    target("src/**/*.java")
    googleJavaFormat(googleJavaFormatVersion).style("GOOGLE")
  }
}

// Maven -Dquickly skips format checks; do the same for the per-module Spotless checks.
tasks.withType<SpotlessCheck>().configureEach { skipWhen(quickly) }

// Same checkstyle config and tool version as Maven's validate-java execution (parent/pom.xml).
checkstyle {
  toolVersion = versionCatalog.requiredVersion("parent-checkstyle")
  configFile =
    layout.settingsDirectory.file("build-tools/src/main/resources/check/.checkstyle.xml").asFile
  maxWarnings = 0
}

// Maven checks only the *.java files in the module's own src/main/java and src/test/java; Gradle's
// source sets also contain generated sources (SBE, protobuf, OpenAPI), which are not ours to fix.
tasks.named<Checkstyle>("checkstyleMain") {
  setSource(fileTree("src/main/java") { include("**/*.java") })
}

tasks.named<Checkstyle>("checkstyleTest") {
  setSource(fileTree("src/test/java") { include("**/*.java") })
}

// Maven -Dquickly skips checks (skipChecks); do the same here.
tasks.withType<Checkstyle>().configureEach { skipWhen(quickly) }

// Maven's license-maven-plugin check over the module's java sources, as a separate Spotless format
// so that javaChecks can run it without google-java-format. Header file and skipExistingHeaders are
// inherited from the module's POMs, as in Maven. Spotless cannot accept arbitrary existing headers,
// so modules that set skipExistingHeaders (code moved in with its original header) are not checked.
private val licenseSettings =
  readMavenLicenseSettings(layout.projectDirectory.file("pom.xml").asFile) { pom ->
    providers.fileContents(layout.projectDirectory.file(pom.absolutePath)).asText.orNull
  }

if (!licenseSettings.skipExistingHeaders) {
  val headerComment =
    layout.settingsDirectory
      .file(licenseSettings.headerFile)
      .asFile
      .readLines()
      .joinToString("\n", prefix = "/*\n", postfix = "\n */\n") {
        if (it.isBlank()) " *" else " * " + it.replace("\${year}", "\$YEAR")
      }
  extensions.configure<SpotlessExtension> {
    format("license") {
      target("src/**/*.java")
      // Spotless prepends ^; group the alternatives so @ cannot match inside a header email.
      licenseHeader(headerComment, "(?:package |import |module |open module |@)")
    }
  }
}

// Same effort, threshold and filters as Maven's spotbugs profile (parent/pom.xml). Maven applies
// the shared exclude filter and, when the module has one, spotbugs/spotbugs-exclude.xml too.
val spotbugsFilterDir = layout.settingsDirectory.dir("build-tools/src/main/resources/spotbugs")
val moduleExcludeFilter = layout.projectDirectory.file("spotbugs/spotbugs-exclude.xml")

spotbugs {
  // Maven's plugin 4.10.4.1 runs SpotBugs 4.10.4; a newer engine reports bugs Maven does not.
  toolVersion = versionCatalog.requiredVersion("parent-spotbugs-maven-plugin").let(::spotbugsEngineVersion)
  effort = Effort.MAX
  reportLevel = Confidence.LOW
  includeFilter = spotbugsFilterDir.file("spotbugs-include.xml")
  excludeFilter = spotbugsFilterDir.file("spotbugs-exclude.xml")
}

// The module's own exclude filter is applied as a second -exclude, like Maven's excludeFilterFiles.
// The path is relative so the cache key does not depend on where the repository is checked out.
if (moduleExcludeFilter.asFile.exists()) {
  tasks.withType<SpotBugsTask>().configureEach {
    extraArgs.addAll("-exclude", "spotbugs/spotbugs-exclude.xml")
    inputs
      .file(moduleExcludeFilter)
      .withPropertyName("moduleExcludeFilter")
      .withPathSensitivity(PathSensitivity.RELATIVE)
  }
}

// Maven's spotbugs check analyses main classes only (includeTests defaults to false).
tasks.named("spotbugsTest") { enabled = false }

tasks.withType<SpotBugsTask>().configureEach { skipWhen(quickly) }

// Maven runs source formatting in a separate CI job; only the license format is checked here.
tasks.register("javaChecks") {
  group = "verification"
  description = "Runs the checks of the Maven Java Checks job: checkstyle, license headers, spotbugs"
  // Not every Checkstyle task: extra source sets (e.g. src/tool) are not checked by Maven.
  dependsOn("checkstyleMain", "checkstyleTest", "spotbugsMain", "testClasses")
  // The license format only exists for modules whose headers are checked (see above).
  tasks.findByName("spotlessLicenseCheck")?.let { dependsOn(it) }
}

publishing {
  publications.create<MavenPublication>("maven") {
    from(components["java"])
    // The platforms from parent-conventions only pin versions at build time. Maven's ossrh flatten
    // mode publishes no dependencyManagement, so drop the BOM imports Gradle would emit.
    pom.withXml {
      asNode().children().removeIf {
        it is groovy.util.Node && it.name().toString().endsWith("dependencyManagement")
      }
    }
  }
}

tasks.withType<Jar>().configureEach {
  manifest {
    attributes(
      "Created-By" to "Gradle ${gradle.gradleVersion}",
      "Java-Version" to java.targetCompatibility.majorVersion,
      "Build-Jdk-Spec" to JavaVersion.current().majorVersion,
      "Implementation-Title" to (project.description ?: project.name),
      "Implementation-Version" to project.version.toString(),
      "Implementation-Vendor" to "Camunda Services GmbH",
    )
  }
}

tasks.withType<JavaCompile>().configureEach {
  options.encoding = "utf-8"
  options.compilerArgs.add("-parameters")
  options.errorprone.isEnabled.set(false)
}

tasks.named<JavaCompile>("compileJava") {
  options.compilerArgs.addAll(
    listOf(
      "-XDcompilePolicy=simple",
      "--should-stop=ifError=FLOW",
      "-XDaddTypeAnnotationsToSymbol=true",
    )
  )
  options.errorprone.isEnabled.set(true)
  // -Perrorprone.skip drops every check except NullAway.
  if (skipErrorProne) {
    options.errorprone.disableAllChecks.set(true)
  } else {
    options.errorprone.disableAllWarnings.set(true)
    // Off-by-default checks promoted to errors, as declared by Maven in parent/pom.xml.
    options.errorprone.error(*errorProneChecks.get().toTypedArray())
  }
  options.errorprone.error("NullAway")
  options.errorprone.excludedPaths.set(
    ".*/build/(generated|generated-sources|generated-test-sources|tmp|classes)/.*"
  )
  options.errorprone.option("NullAway:JSpecifyMode", "true")
  options.errorprone.option("NullAway:OnlyNullMarked", "true")
  options.errorprone.option("NullAway:AcknowledgeRestrictiveAnnotations", "true")
}

tasks.withType<Javadoc>().configureEach { options.encoding = "utf-8" }

val includeRandomTests = providers.gradleProperty("includeRandomTests").asEnabledFlag().get()
val includeSlowTests = providers.gradleProperty("includeSlowTests").asEnabledFlag().get()
val includePerformanceTests =
  providers.gradleProperty("includePerformanceTests").asEnabledFlag().get()
val includeStraceTests = providers.gradleProperty("includeStraceTests").asEnabledFlag().get()
val randomizedCategoryTag = "io.camunda.zeebe.engine.processing.randomized.RandomizedTestCategory"
val parallelTests = providers.gradleProperty("parallel.tests").asEnabledFlag().get()
val junitThreadCount = providers.gradleProperty("junit.thread.count").getOrElse("2")
// Test JVM heap: per module with testJvmHeap.set("4g"), for the whole build with
// -Ptest.jvm.maxheap, 2g otherwise.
val testJvmHeap = extensions.create("testJvmHeap", TestJvmHeap::class.java)
val testMaxForks = providers.gradleProperty("test.max.forks").orNull?.toInt() ?: 1
val testRetryMaxRetries =
  providers.gradleProperty("test.max.retries").map { it.toInt() }.getOrElse(0)

val itPatterns = listOf("**/IT*.class", "**/*IT.class", "**/*ITCase.class")

tasks.withType<Test>().configureEach {
  skipWhen(quickly)
  maxParallelForks = testMaxForks
  retry {
    maxRetries.set(testRetryMaxRetries)
    failOnPassedAfterRetry.set(false)
  }
  jvmArgs(
    "--add-opens=java.base/java.io=ALL-UNNAMED",
    "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
    "--enable-native-access=ALL-UNNAMED",
  )

  maxHeapSize = providers.testJvmMaxHeap(testJvmHeap.maxHeapSize).get()

  // Maven Surefire runs forked JVMs with UTF-8 regardless of the host locale; match that here so
  // tests behave the same whether the CI runner locale is UTF-8 or ASCII (e.g. C/POSIX).
  systemProperty("file.encoding", "UTF-8")
  systemProperty("stdout.encoding", "UTF-8")
  systemProperty("stderr.encoding", "UTF-8")
  environment("LANG", "en_US.UTF-8")
  environment("LC_ALL", "en_US.UTF-8")

  if (parallelTests) {
    systemProperty("junit.jupiter.execution.parallel.enabled", "true")
    systemProperty("junit.jupiter.execution.parallel.config.strategy", "fixed")
    systemProperty("junit.jupiter.execution.parallel.config.fixed.parallelism", junitThreadCount)
    // Match Maven: the execution modes are left to the module's junit-platform.properties or to
    // @Execution. System properties would override those, so do not set them here.
  }

  // Gradle-only for now: Maven has no default JUnit timeout. Re-enable together with a Maven setting.
  // systemProperty("junit.jupiter.execution.timeout.default", "5 m")

  useJUnitPlatform()

  // Tag selection is decided here and nowhere else. Like the Maven profiles, an include flag on the
  // unit-test task selects only its tests and replaces the default excludes. Every task keeps
  // performance and strace tests out unless they were asked for.
  val isUnitTest = name == "test"
  val profileSelectsTags = isUnitTest && (includeRandomTests || includePerformanceTests || includeStraceTests)
  val includedTags = buildList {
    if (includePerformanceTests) add("performance")
    if (includeStraceTests) add("strace")
    if (includeRandomTests && isUnitTest) {
      add("randomized")
      add(randomizedCategoryTag)
    }
  }
  val excludedTags = buildList {
    if (profileSelectsTags) return@buildList
    if (!includePerformanceTests) add("performance")
    if (!includeStraceTests) add("strace")
    if (isUnitTest) {
      addAll(listOf("randomized", randomizedCategoryTag, "dl-nightly"))
      if (!includeSlowTests) addAll(listOf("slow", "io.camunda.zeebe.test.util.junit.SlowTest"))
    }
  }
  val junitOptions = options as JUnitPlatformOptions
  junitOptions.includeTags(*includedTags.toTypedArray())
  junitOptions.excludeTags(*excludedTags.toTypedArray())
}

tasks.named<Test>("test") {
  description = "Runs unit tests (Maven surefire equivalent); excludes IT* patterns"
  exclude(itPatterns)

  if (includeRandomTests) {
    systemProperty("processCount", "10")
    systemProperty("executionCount", "100")
    systemProperty("replayExecutionCount", "5")
  }
}

val it =
  tasks.register<Test>("it") {
    group = "verification"
    description = "Runs integration tests (Maven failsafe equivalent); includes IT* patterns"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    shouldRunAfter(tasks.named("test"))
    include(itPatterns)
    providers.gradleProperty("it.exclude.tests").orNull?.split(",")?.forEach {
      filter.excludeTestsMatching(it.trim())
    }
  }

tasks.named("check") { dependsOn(it) }
