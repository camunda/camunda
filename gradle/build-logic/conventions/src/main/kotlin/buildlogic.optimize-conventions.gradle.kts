import buildlogic.requiredVersion
import io.camunda.gradle.pom.PomResolver
import io.camunda.gradle.pom.resolvePomProperty
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.testretry.TestRetryTaskExtension

// Scoped version overrides for Optimize modules — mirrors Maven parent POM dependency management
// scoped to optimize/* only, preventing leakage into non-optimize modules.
val optimizePom =
  PomResolver(
      providers.fileContents(layout.settingsDirectory.file("optimize/pom.xml")).asText.get()
    )
    .properties()

fun optVersion(key: String) = resolvePomProperty(key, optimizePom)

val versionCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
val jodaTimeVersion = versionCatalog.requiredVersion("joda-time")
val mybatisVersion = versionCatalog.requiredVersion("mybatis")
val optimizeElasticsearchRestClientVersion =
  versionCatalog.requiredVersion("optimize-elasticsearch-client")

configurations.configureEach {
  resolutionStrategy.force(
    // Versions from optimize/pom.xml <properties>
    "com.github.sisyphsu:dateparser:${optVersion("version.dateparser")}",
    "com.icegreen:greenmail:${optVersion("greenmail.version")}",
    "com.opencsv:opencsv:${optVersion("version.opencsv")}",
    "com.sun.mail:jakarta.mail:${optVersion("version.jakarta-mail")}",
    "com.tdunning:t-digest:${optVersion("version.t-digest")}",
    "com.vdurmont:semver4j:${optVersion("version.semver4j")}",
    "io.github.netmikey.logunit:logunit-log4j2:${optVersion("logunit.version")}",
    "io.github.netmikey.logunit:logunit-core:${optVersion("logunit.version")}",
    "org.apache.lucene:lucene-core:${optVersion("version.lucene")}",
    "org.eclipse.angus:jakarta.mail:${optVersion("version.jakarta-mail-angus")}",
    "org.codehaus.janino:janino:${optVersion("version.janino")}",
    "org.elasticsearch:elasticsearch:${optVersion("version.elasticsearch")}",
    "co.elastic.clients:elasticsearch-rest5-client:$optimizeElasticsearchRestClientVersion",
    "org.glassfish.jersey.core:jersey-client:${optVersion("version.jersey")}",
    "joda-time:joda-time:$jodaTimeVersion",
    "org.mybatis:mybatis:$mybatisVersion",
    "org.glassfish.jersey.media:jersey-media-json-jackson:${optVersion("version.jersey")}",
    "org.mock-server:mockserver-client-java:${optVersion("mockserver.version")}",
    "org.mock-server:mockserver-core:${optVersion("mockserver.version")}",
    "org.mock-server:mockserver-netty:${optVersion("mockserver.version")}",
    "org.mock-server:mockserver-junit-jupiter:${optVersion("mockserver.version")}",
    "org.mockito:mockito-inline:${optVersion("mockito-inline.version")}",
    "org.quartz-scheduler:quartz:${optVersion("quartz.version")}",
  )
}

// Maven's optimize/pom.xml extends the shared surefire argLine with these two opens.
tasks.withType<Test>().configureEach {
  jvmArgs(
    "--add-opens=java.base/java.lang=ALL-UNNAMED",
    "--add-opens=java.base/java.util=ALL-UNNAMED",
  )
}

// Dedicated per-suite unit-test tasks: testCoreFeatures and testDataLayer.
//
// Optimize splits its backend unit tests into two owner-aligned JUnit Platform @Suite classes —
// OptimizeCoreFeaturesTestSuite (@camunda/core-features) and OptimizeDataLayerTestSuite
// (@camunda/data-layer) — and CI runs each suite as its own job so failures route to the right
// owner.
//
// We deliberately do NOT select a suite via `test --tests "*OptimizeCoreFeaturesTestSuite"`.
// Gradle's `--tests` is a post-discovery name filter: when it matches one suite, the
// junit-platform-suite engine still discovers the OTHER suite and applies the same filter to its
// children, stripping them all. The emptied sibling then throws NoTestsDiscoveredException and
// fails the build. (Maven never hits this: `-Dtest=<Suite>` selects only that suite class, and
// surefire runs with failIfNoSpecifiedTests=false.)
//
// `include("**/<Suite>.class")` is the faithful Gradle equivalent of Maven's `-Dtest=<Suite>`:
// only the named suite class is handed to the launcher as a discovery selector, so the sibling
// suite is never discovered and cannot be stranded. The suite's own @SelectPackages then expands
// normally. Both tasks are registered for every Optimize module; CI only invokes them on modules
// that actually contain the matching suite (see ci-optimize.yml module lists), so a module lacking
// a suite simply never runs the corresponding task.
plugins.withId("java") {
  val testSourceSet = extensions.getByType<SourceSetContainer>().named("test")

  // Only suite tasks need the engine. On the regular test classpath it discovers tests a
  // second time and can leave passing suites empty when the retry filter selects failures.
  val suiteEngine = configurations.dependencyScope("suiteEngine")
  val suiteEngineClasspath =
    configurations.resolvable("suiteEngineClasspath") { extendsFrom(suiteEngine.get()) }
  dependencies {
    add("suiteEngine", platform(versionCatalog.findLibrary("org-junit-junit-bom").get()))
    add("suiteEngine", versionCatalog.findLibrary("org-junit-platform-junit-platform-suite-engine").get())
  }

  fun Test.selectSuite(pattern: String) {
    testClassesDirs = testSourceSet.get().output.classesDirs
    classpath = testSourceSet.get().runtimeClasspath + suiteEngineClasspath.get()
    include(pattern)
    extensions.configure<TestRetryTaskExtension> {
      classRetry { includeAnnotationClasses.add("org.junit.platform.suite.api.Suite") }
    }
  }

  tasks.register<Test>("testCoreFeatures") {
    group = "verification"
    description = "Runs the Optimize Core Features unit-test suite only."
    selectSuite("**/OptimizeCoreFeaturesTestSuite.class")
  }
  tasks.register<Test>("testDataLayer") {
    group = "verification"
    description = "Runs the Optimize Data Layer unit-test suite only."
    selectSuite("**/OptimizeDataLayerTestSuite.class")
  }
}
