// Standalone build (not part of the monorepo Gradle build): the same facade and the REAL, UNMODIFIED
// sources compiled to JavaScript with the TeaVM Gradle plugin. Mirrors ../teavm/pom.xml.
import org.teavm.gradle.api.OptimizationLevel

plugins {
  java
  id("org.teavm") version "0.17.1"
}

val camundaRoot = layout.projectDirectory.dir("../../..")
val spikeRoot = layout.projectDirectory.dir("..")

java {
  toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

sourceSets.main {
  java {
    srcDir(camundaRoot.dir("cluster/src/main/java"))
    srcDir(camundaRoot.dir("zeebe/dynamic-config/api/src/main/java"))
    srcDir(spikeRoot.dir("src/main/java"))
    srcDir(spikeRoot.dir("teavm/src/main/java"))
    // slf4j-api's LoggerFactory needs ClassLoader/ServiceLoader, which TeaVM lacks: use the 2-class stub.
    // The jspecify stubs in ../shims are for the J2CL build only; the real jspecify jar is used here.
    srcDir(spikeRoot.dir("shims"))
    // Only the transitive closure of the two distributors (same list as ../teavm/pom.xml).
    include(
      "dev/camunda/spike/**/*.java",
      "org/slf4j/*.java",
      "io/atomix/cluster/MemberId.java",
      "io/atomix/cluster/NodeId.java",
      "io/atomix/utils/AbstractIdentifier.java",
      "io/atomix/utils/Identifier.java",
      "io/atomix/primitive/partition/PartitionMetadata.java",
      "io/camunda/cluster/PartitionId.java",
      "io/camunda/cluster/ZoneLayout.java",
      "io/camunda/zeebe/dynamic/config/PartitionDistributor.java",
      "io/camunda/zeebe/dynamic/config/util/RoundRobinPartitionDistributor.java",
      "io/camunda/zeebe/dynamic/config/util/ZoneAwarePartitionDistributor.java",
      "io/camunda/zeebe/dynamic/config/util/PartitionPriorityAssigner.java",
      "io/camunda/zeebe/dynamic/config/util/ZoneSpecValidation.java",
      "io/camunda/zeebe/dynamic/config/state/PartitionDistributorConfig.java",
    )
    exclude("org/jspecify/**")
  }
}

repositories { mavenCentral() }

dependencies {
  implementation(teavm.libs.jso)
  implementation(teavm.libs.jsoApis)
  implementation("com.google.guava:guava:33.8.0-jre")
  implementation("org.jspecify:jspecify:1.0.0")
  implementation("com.google.jsinterop:jsinterop-annotations:2.1.0")
}

tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }

// -PteavmObfuscated=false gives readable (non-minified) output; -PteavmOpt=NONE|BALANCED|AGGRESSIVE.
val obfuscatedProp = providers.gradleProperty("teavmObfuscated").map(String::toBoolean).orElse(true)
val optProp = providers.gradleProperty("teavmOpt").map { OptimizationLevel.valueOf(it) }.orElse(OptimizationLevel.AGGRESSIVE)

teavm.js {
  mainClass = "dev.camunda.spike.TeaVmMain"
  targetFileName = "partition-distribution-teavm.js"
  addedToWebApp = false
  obfuscated = obfuscatedProp
  optimization = optProp
  debugInformation = false
  sourceMap = false
  outputDir = layout.buildDirectory.dir("js")
}
