import buildlogic.ArtifactKind
import buildlogic.CONTAINER_TEST_TAG
import buildlogic.DistributionDependencyReportExtension
import buildlogic.OpenApiDefaults
import buildlogic.dockerImageName
import buildlogic.normalizeImageName
import buildlogic.registerBuildDockerImage
import buildlogic.reproducibleArchive
import buildlogic.requiredVersion
import buildlogic.useDockerImage
import buildlogic.filterMavenResources
import buildlogic.projectArtifact
import com.diffplug.gradle.spotless.SpotlessExtension
import io.camunda.gradle.flags.asEnabledFlag
import io.camunda.gradle.pom.PomResolver
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.file.FileTree
import org.gradle.api.tasks.WriteProperties
import org.gradle.api.tasks.bundling.Tar
import org.gradle.api.tasks.bundling.Zip
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import org.gradle.jvm.tasks.Jar
import org.gradle.process.CommandLineArgumentProvider
import org.openapitools.generator.gradle.plugin.tasks.GenerateTask

plugins {
  id("buildlogic.server-conventions")
  distribution
  id("buildlogic.distribution-dependency-report-conventions")
  alias(libs.plugins.spring.boot)
  id("buildlogic.openapi-conventions")
}

// OpenAPI generation tasks for the dist module (2 executions matching Maven pom.xml)
// Each generator task gets its own output directory so Gradle can track them independently.
// We then merge the generated Java sources into a single source directory for compilation.
val openApiBackupsOutputDir = layout.buildDirectory.dir("generated/openapi-backups")
val openApiUpgradeReadinessOutputDir =
  layout.buildDirectory.dir("generated/openapi-upgrade-readiness")
val mergedOpenApiJavaDir = layout.buildDirectory.dir("generated/openapi-merged/src/main/java")

private val commonOpenApiConfigOptions =
  mapOf(
    "additionalModelTypeAnnotations" to OpenApiDefaults.NON_NULL_MODEL_TYPE_ANNOTATIONS,
    "hideGenerationTimestamp" to OpenApiDefaults.HIDE_GENERATION_TIMESTAMP,
    "useSpringBoot3" to "true",
    "sourceFolder" to OpenApiDefaults.SOURCE_FOLDER,
  )

private fun GenerateTask.configureCommonOpenApiGeneration(
  inputFiles: FileTree,
  inputPropertyName: String,
) {
  generatorName.set("spring")
  inputs
    .files(inputFiles)
    .withPropertyName(inputPropertyName)
    .withPathSensitivity(PathSensitivity.RELATIVE)
  globalProperties.set(OpenApiDefaults.MODEL_ONLY_GLOBAL_PROPERTIES)
  skipValidateSpec.set(false)
  configOptions.set(commonOpenApiConfigOptions)
}

val openApiGenerateBackups =
  tasks.register<GenerateTask>("openApiGenerateBackups") {
    configureCommonOpenApiGeneration(
      fileTree("$projectDir/src/main/resources/api") {
        include("backup-management-api.yaml", "**/*.yaml", "**/*.yml")
      },
      "backupOpenApiSpecs",
    )
    inputSpec.set("$projectDir/src/main/resources/api/backup-management-api.yaml")
    outputDir.set(openApiBackupsOutputDir)
    modelPackage.set("io.camunda.management.backups")
  }

val openApiGenerateUpgradeReadiness =
  tasks.register<GenerateTask>("openApiGenerateUpgradeReadiness") {
    configureCommonOpenApiGeneration(
      fileTree("$projectDir/src/main/resources/api/cluster") { include("**/*.yaml", "**/*.yml") },
      "upgradeReadinessOpenApiSpecs",
    )
    inputSpec.set("$projectDir/src/main/resources/api/cluster/upgrade-readiness-api.yaml")
    outputDir.set(openApiUpgradeReadinessOutputDir)
    modelPackage.set("io.camunda.zeebe.management.cluster")
  }

val syncOpenApiGeneratedSources =
  tasks.register<Sync>("syncOpenApiGeneratedSources") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    into(mergedOpenApiJavaDir)
    from(openApiGenerateBackups.flatMap { it.outputDir }.map { it.dir("src/main/java") })
    from(openApiGenerateUpgradeReadiness.flatMap { it.outputDir }.map { it.dir("src/main/java") })
  }

// Add merged generated sources to the source set; the task output carries its dependency.
sourceSets { main { java { srcDir(syncOpenApiGeneratedSources) } } }

val gitCommitId =
  providers
    .exec { commandLine("git", "rev-parse", "--short", "HEAD") }
    .standardOutput
    .asText
    .map(String::trim)
val generateGitProperties =
  tasks.register<WriteProperties>("generateGitProperties") {
    property("git.commit.id.abbrev", gitCommitId)
    destinationFile.set(layout.buildDirectory.file("generated/resources/git.properties"))
  }

tasks.named<ProcessResources>("processResources") {
  dependsOn(generateGitProperties)
  this.filterMavenResources(
    this,
    "distProcessResourceTokens",
    mapOf("project.version" to project.version.toString()),
    beginToken = "@",
    endToken = "@",
  )
  from(generateGitProperties.map { it.destinationFile })
}

val versionCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
val elasticsearchVersion = versionCatalog.requiredVersion("co-elastic-clients-elasticsearch-java")
val distName = "camunda-zeebe"
val distVersion = project.version.toString()
val parentPom = providers.fileContents(layout.settingsDirectory.file("parent/pom.xml"))
val distPom = providers.fileContents(layout.projectDirectory.file("pom.xml"))
val jvmModuleOpens =
  PomResolver(parentPom.asText.get()).properties().getValue("jvm.module.opens").split(Regex("\\s+"))
val defaultJvmOpts =
  (PomResolver(distPom.asText.get()).elementText("extraJvmArguments")
      ?: error("Missing POM element: extraJvmArguments"))
    .split(Regex("\\s+"))
    .filterNot {
      it == "\${jvm.module.opens}"
    }

fun jvmOptsFor(baseDir: String) =
  defaultJvmOpts.map { it.replace("@BASEDIR@", baseDir) } + jvmModuleOpens

val startupPrograms =
  mapOf(
    "broker" to "io.camunda.application.StandaloneBroker",
    "gateway" to "io.camunda.application.StandaloneGateway",
    "restore" to "io.camunda.zeebe.restore.RestoreApp",
    "schema" to "io.camunda.application.StandaloneSchemaManager",
    "backup-webapps" to "io.camunda.application.StandaloneBackupManager",
    "camunda" to "io.camunda.application.StandaloneCamunda",
    "cdbg" to "io.camunda.debug.cli.Main",
    "es9-migrator" to "io.camunda.migration.es9.Es9MigratorApp",
  )

val generateDistReadme =
  tasks.register<Sync>("generateDistReadme") {
    val task = this
    from("README.txt") {
      this.filterMavenResources(
        task,
        "distReadmeTokens",
        mapOf("project.version" to distVersion, "version.elasticsearch" to elasticsearchVersion),
      )
    }
    into(layout.buildDirectory.dir("generated/dist/readme"))
  }

val generateDistScripts =
  tasks.register<Sync>("generateDistScripts") {
    into(layout.buildDirectory.dir("generated/dist/scripts"))
    val task = this

    startupPrograms.forEach { (applicationName, mainClass) ->
      from("src/main/scripts/unixBinTemplate") {
        rename { applicationName }
        this.filterMavenResources(
          task,
          "distUnixScriptTokens.$applicationName",
          mapOf(
            "LICENSE_HEADER" to "",
            "ENV_SETUP" to "",
            "REPO" to "lib",
            "CLASSPATH" to "\"\$BASEDIR\"/config:\"\$REPO\"/*",
            "ENDORSED_DIR" to "driver-lib",
            "EXTRA_JVM_ARGUMENTS" to jvmOptsFor("\"\$BASEDIR\"").joinToString(" "),
            "APP_NAME" to applicationName,
            "MAINCLASS" to mainClass,
            "APP_ARGUMENTS" to "",
            "UNIX_BACKGROUND" to "",
          ),
          beginToken = "@",
          endToken = "@",
        )
      }
      from("src/main/scripts/windowsBinTemplate") {
        rename { "$applicationName.bat" }
        this.filterMavenResources(
          task,
          "distWindowsScriptTokens.$applicationName",
          mapOf(
            "LICENSE_HEADER" to "",
            "ENV_SETUP" to "",
            "JAVA_BINARY" to "java",
            "REPO" to "lib",
            "CLASSPATH" to "\"%BASEDIR%\"\\config;\"%REPO%\"\\*",
            "ENDORSED_DIR" to "driver-lib",
            "EXTRA_JVM_ARGUMENTS" to jvmOptsFor("\"%BASEDIR%\"").joinToString(" "),
            "APP_NAME" to applicationName,
            "MAINCLASS" to mainClass,
            "APP_ARGUMENTS" to "",
          ),
          beginToken = "#",
          endToken = "#",
        )
      }
    }
  }

val copyOpenApiYaml =
  tasks.register<Sync>("copyOpenApiYaml") {
    from("../zeebe/gateway-protocol/src/main/proto/v2") { include("**/*.yaml") }
    into(layout.buildDirectory.dir("generated/dist/openapi/v2"))
  }

// JDBC drivers that are provided at runtime and must not be packaged into the distribution.
val distExcludedFilePrefixes = listOf("ojdbc", "mysql-connector-j")

extensions.configure<DistributionDependencyReportExtension> {
  excludedFilePrefixes.addAll(distExcludedFilePrefixes)
}

val distScripts =
  copySpec {
    from(generateDistScripts) {
      into("bin")
      exclude("*.bat")
      filePermissions { unix("0755".toInt(8)) }
    }
    from(generateDistScripts) {
      into("bin")
      include("*.bat")
      // Windows launches .bat files through cmd.exe; Maven packages Camunda's batch files as 0644.
      filePermissions { unix("0644".toInt(8)) }
    }
  }

// defaults.yaml is committed in src/main/config (and shipped from there); :configuration generates it
// from the Spring metadata. Mirrors Maven's exec:java@generate-default-config.
// Outside CI the archives and DefaultConfigTest consume the directory through updateDefaultConfig,
// so every build ships and tests the freshly generated file. In CI they read the committed
// directory as is, so that DefaultConfigTest catches a stale committed copy.
val generatedDefaultConfig =
  configurations.create("generatedDefaultConfig") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
  }

val updateDefaultConfig =
  tasks.register<Copy>("updateDefaultConfig") {
    group = "build tools"
    description = "Copies the generated defaults.yaml into src/main/config"
    from(generatedDefaultConfig)
    into(layout.projectDirectory.dir("src/main/config"))
  }

val shippedConfig: Any =
  if (providers.environmentVariable("CI").isPresent) layout.projectDirectory.dir("src/main/config")
  else updateDefaultConfig

// Compiling refreshes the committed copy too, not only the tasks that consume it.
if (!providers.environmentVariable("CI").isPresent) {
  tasks.named("compileJava") { finalizedBy(updateDefaultConfig) }
}

// updateDefaultConfig copies the generated defaults.yaml into src/main/config, inside
// spotlessJava's source tree. It is not Java, so excluding it costs no formatting coverage.
extensions.configure<SpotlessExtension> { java { targetExclude("src/main/config/defaults.yaml") } }

val distContents =
  copySpec {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    with(distScripts)
    from(shippedConfig) { into("config") }
    from(copyOpenApiYaml) { into("config/openapi/v2") }
    from(tasks.named<Jar>("jar")) { into("lib") }
    from(configurations.runtimeClasspath.map { it.asFileTree }) {
      into("lib")
      exclude(distExcludedFilePrefixes.map { "$it*" })
    }
    from(layout.settingsDirectory.dir("licenses"))
    from(layout.settingsDirectory.file("NOTICE.txt"))
    from(generateDistReadme)
  }

distributions {
  main {
    distributionBaseName.set(distName)
    contents { with(distContents) }
  }
}

val skipFrontendBuild =
  providers.gradleProperty("skip.fe.build").orElse(providers.gradleProperty("quickly")).asEnabledFlag()

// A backend-only distribution must not pull in the Node setup dependencies of npmBuild.
if (!skipFrontendBuild.get()) {
  tasks.matching { it.name in setOf("installDist", "distTar", "distZip") }.configureEach {
    dependsOn(":identity-webjar:npmBuild", ":webapp-webjar:npmBuild")
  }
}

// distTar and distZip are created by the distribution plugin from the main distribution above.
// Neither is cacheable: their inputs are every module jar, so a source change misses the cache
// instead of hitting it, and one entry is ~440 MB of already-compressed jars for a task that takes
// ~20s to rerun.
tasks.named<Tar>("distTar") {
  outputs.cacheIf { false }
  reproducibleArchive()
  // The plugin's tar is uncompressed; -Pdist.tar.gzip=true makes it a .tar.gz.
  if (providers.gradleProperty("dist.tar.gzip").asEnabledFlag().get()) {
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
  }
}

tasks.named<Zip>("distZip") {
  outputs.cacheIf { false }
  reproducibleArchive()
}

// dist produces the container image, so it cannot apply docker-image-test-conventions (which
// depends on :camunda-zeebe). It mirrors the same @Tag("container") split locally and additionally
// sets the camunda.docker.test.* properties that Maven CI passes for the *DockerIT suite.
val buildDockerImage = registerBuildDockerImage(tasks.distTar.flatMap { it.archiveFile })

tasks.register<Test>("dockerIt") {
  group = "verification"
  description = "Runs @Tag(\"$CONTAINER_TEST_TAG\") tests against the Camunda container image."
  testClassesDirs = sourceSets["test"].output.classesDirs
  classpath = sourceSets["test"].runtimeClasspath
  (options as JUnitPlatformOptions).includeTags(CONTAINER_TEST_TAG)
  useDockerImage(dockerImageName(), layout.files(buildDockerImage))
  // The DockerIT classes read the same system property Maven CI passes; resolving at configuration
  // time is safe because dockerImageName() only wraps -Pdocker.image and a constant.
  systemProperty("camunda.docker.test.enabled", "true")
  systemProperty("camunda.docker.test.image", normalizeImageName(dockerImageName().get()))
}

tasks.named<Test>("it") { (options as JUnitPlatformOptions).excludeTags(CONTAINER_TEST_TAG) }

// DefaultConfigTest compares the committed defaults.yaml with the one generated by :configuration.
// Passing the path is also what enables the test, which Maven never does.
class GeneratedDefaultsArguments(
  @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) val generated: FileCollection
) : CommandLineArgumentProvider {
  override fun asArguments() =
    listOf("-Dcamunda.test.generated-defaults-yaml=${generated.singleFile.absolutePath}")
}

tasks.named<Test>("test") {
  jvmArgumentProviders.add(GeneratedDefaultsArguments(generatedDefaultConfig.incoming.files))
  // The test also reads the committed file from the working directory.
  inputs.files(shippedConfig).withPropertyName("defaultsYaml").withPathSensitivity(PathSensitivity.NONE)
}

dependencies {
  add(
    generatedDefaultConfig.name,
    projectArtifact(":configuration", ArtifactKind.DEFAULT_CONFIG),
  )
  implementation(project(":camunda-cluster"))
  implementation(libs.org.jspecify.jspecify)
  implementation(project(":zeebe-bpmn-model"))
  implementation(project(":configuration"))
  implementation(project(":camunda-search-domain"))
  implementation(project(":camunda-search-client"))
  implementation(project(":camunda-search-client-reader"))
  implementation(project(":camunda-search-client-connect"))
  implementation(project(":camunda-spring-utils"))
  implementation(project(":camunda-schema-manager"))
  implementation(libs.co.elastic.clients.elasticsearch.java)
  implementation(libs.org.opensearch.client.opensearch.java)
  implementation(libs.software.amazon.awssdk.regions)
  runtimeOnly(libs.software.amazon.awssdk.rds)
  implementation(project(":camunda-search-client-query-transformer"))
  implementation(project(":camunda-service"))
  implementation(project(":dynamic-node-id-provider"))
  implementation(project(":zeebe-broker"))
  implementation(project(":zeebe-broker-client"))
  implementation(project(":zeebe-workflow-engine"))
  implementation(libs.io.camunda.fanout.fanout.client)
  implementation(libs.io.camunda.fanout.fanout.protocol)
  implementation(project(":zeebe-workflow-engine-api"))
  implementation(project(":zeebe-gateway"))
  implementation(project(":zeebe-gateway-grpc"))
  implementation(project(":zeebe-restore-standalone"))
  implementation(project(":camunda-gateway-model"))
  implementation(project(":camunda-gateway-mapping-http"))
  implementation(project(":zeebe-gateway-rest"))
  implementation(libs.org.springdoc.springdoc.openapi.starter.common) {
    exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
  }
  implementation(libs.org.springdoc.springdoc.openapi.starter.webmvc.ui) {
    exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
  }
  implementation(project(":camunda-gateway-mcp"))
  implementation(project(":zeebe-logstreams"))
  implementation(project(":camunda-security-protocol"))
  implementation(project(":camunda-exporter")) {
    exclude(group = "commons-logging", module = "commons-logging")
  }
  implementation(project(":app-integrations-exporter")) {
    exclude(group = "commons-logging", module = "commons-logging")
  }
  implementation(project(":analytics-exporter"))
  implementation(project(":zeebe-elasticsearch-exporter")) {
    exclude(group = "commons-logging", module = "commons-logging")
  }
  implementation(project(":zeebe-opensearch-exporter")) {
    exclude(group = "commons-logging", module = "commons-logging")
  }
  implementation(project(":rdbms-exporter")) {
    exclude(group = "commons-logging", module = "commons-logging")
  }
  implementation(project(":camunda-db-rdbms"))
  implementation(project(":camunda-db-rdbms-schema")) {
    exclude(group = "com.github.vertical-blank", module = "sql-formatter")
  }
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  implementation(project(":zeebe-scheduler"))
  implementation(project(":zeebe-atomix-messaging-api"))
  implementation(project(":zeebe-atomix-membership-api"))
  implementation(project(":zeebe-atomix-cluster"))
  implementation(project(":zeebe-atomix-utils"))
  implementation(project(":zeebe-backup"))
  implementation(project(":zeebe-backup-store-azure")) {
    exclude(group = "com.nimbusds", module = "oauth2-oidc-sdk")
  }
  implementation(project(":zeebe-backup-store-filesystem"))
  implementation(libs.com.nimbusds.oauth2.oidc.sdk)
  implementation(project(":zeebe-backup-store-s3"))
  implementation(project(":zeebe-backup-store-gcs"))
  implementation(project(":zeebe-cluster-config-api"))
  runtimeOnly(project(":zeebe-cluster-config-rest"))
  implementation(project(":zeebe-cluster-config-impl"))
  implementation(project(":camunda-client-java"))
  implementation(project(":webapp-server"))
  implementation(project(":identity-webjar"))
  implementation(project(":webapp-data-generator"))
  implementation(project(":webapps-common"))
  implementation(project(":webapps-backup"))
  implementation(project(":webapps-schema"))
  implementation(project(":camunda-authentication"))
  implementation(project(":camunda-search-client-elasticsearch"))
  implementation(project(":camunda-search-client-opensearch"))
  implementation(libs.org.mybatis.mybatis)
  implementation(libs.org.mybatis.mybatis.spring)
  implementation(libs.org.postgresql.postgresql)
  implementation(libs.org.mariadb.jdbc.mariadb.java.client)
  implementation(libs.com.microsoft.sqlserver.mssql.jdbc)
  implementation(libs.com.h2database.h2)
  implementation(libs.software.amazon.jdbc.aws.advanced.jdbc.wrapper)
  implementation(libs.io.camunda.identity.sdk)
  implementation(libs.io.camunda.identity.spring.boot.autoconfigure)
  implementation(project(":camunda-security-core"))
  implementation(project(":camunda-security-services"))
  implementation(libs.io.camunda.security.library.api)
  implementation(libs.io.camunda.security.library.core)
  implementation(libs.io.camunda.security.library.validation)
  implementation(libs.io.camunda.security.library.spring.boot.starter)
  implementation(project(":document-api"))
  implementation(project(":document-store"))
  implementation(project(":camunda-secret-store-api"))
  implementation(project(":camunda-secret-store-file"))
  implementation(project(":camunda-secret-store-aws"))
  implementation(project(":camunda-secret-store-gcp"))
  implementation(project(":camunda-secret-store-env"))
  implementation(project(":camunda-secret-store-azure"))
  implementation(project(":zeebe-rebalance"))
  implementation(project(":zeebe-restore"))
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.org.apache.logging.log4j.log4j.api)
  implementation(libs.org.apache.logging.log4j.log4j.core)
  implementation(libs.org.apache.logging.log4j.log4j.layout.template.json)
  implementation(libs.org.apache.logging.log4j.log4j.jul)
  implementation(libs.org.apache.logging.log4j.log4j.slf4j2.impl)
  annotationProcessor(libs.org.apache.logging.log4j.log4j.core)
  implementation(libs.org.springframework.boot.spring.boot.actuator)
  implementation(libs.org.springframework.boot.spring.boot.actuator.autoconfigure)
  implementation(libs.org.springframework.boot.spring.boot.health)
  implementation(libs.org.springframework.boot.spring.boot.micrometer.metrics)
  implementation(libs.org.springframework.spring.web)
  implementation(libs.org.springframework.security.spring.security.core)
  implementation(libs.org.springframework.security.spring.security.crypto)
  implementation(libs.org.springframework.security.spring.security.oauth2.jose)
  implementation(libs.org.springframework.session.spring.session.core)
  implementation(project(":zeebe-transport"))
  implementation(libs.io.micrometer.micrometer.commons)
  implementation(libs.io.micrometer.micrometer.core)
  implementation(libs.io.opentelemetry.opentelemetry.api)
  implementation(libs.io.opentelemetry.opentelemetry.context)
  implementation(libs.io.micrometer.micrometer.observation)
  implementation(libs.org.springframework.boot.spring.boot.micrometer.observation)
  implementation(libs.org.springframework.boot.spring.boot.starter.web) {
    exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
  }
  implementation(libs.org.springframework.boot.spring.boot.starter.data.jdbc) {
    exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
  }
  implementation(libs.org.springframework.boot.spring.boot.starter.log4j2)
  implementation(libs.org.springframework.boot.spring.boot.starter.security)
  implementation(libs.org.springframework.boot.spring.boot.starter.oauth2.resource.server)
  implementation(libs.io.micrometer.micrometer.registry.prometheus)
  implementation("io.prometheus:prometheus-metrics-tracer-common")
  implementation(libs.io.micrometer.micrometer.registry.otlp)
  implementation(libs.org.springframework.spring.beans)
  implementation(libs.org.springframework.spring.core)
  implementation(libs.org.springframework.spring.context)
  implementation(libs.org.springframework.spring.webmvc)
  implementation(libs.org.apache.tomcat.embed.tomcat.embed.core)
  implementation(libs.jakarta.annotation.jakarta.annotation.api)
  implementation(libs.jakarta.servlet.jakarta.servlet.api)
  implementation(libs.io.netty.netty.buffer)
  implementation(libs.jakarta.validation.jakarta.validation.api)
  implementation(libs.org.openapitools.jackson.databind.nullable)
  implementation(libs.com.fasterxml.jackson.core.jackson.annotations)
  implementation(libs.io.swagger.core.v3.swagger.annotations.jakarta)
  implementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.com.fasterxml.jackson.core.jackson.core)
  implementation(libs.io.netty.netty.handler)
  implementation(libs.org.agrona.agrona)
  implementation(project(":zeebe-protocol"))
  implementation(project(":zeebe-protocol-impl"))
  implementation(libs.io.netty.netty.transport)
  implementation(project(":debug-cli"))
  implementation(project(":es9-index-migrator"))
  implementation(libs.org.apache.commons.commons.lang3)
  implementation(libs.org.apache.httpcomponents.client5.httpclient5)
  implementation(libs.org.apache.httpcomponents.core5.httpcore5)
  implementation(libs.com.zaxxer.hikaricp)
  implementation(libs.io.github.resilience4j.resilience4j.core)
  runtimeOnly("org.springframework.boot:spring-boot-starter-opentelemetry") {
    // Match Maven / analytics-exporter: use the JDK HTTP sender instead of OkHttp.
    exclude(group = "io.opentelemetry", module = "opentelemetry-exporter-sender-okhttp")
  }
  runtimeOnly(libs.org.bouncycastle.bcpkix.jdk18on)
  runtimeOnly(libs.org.bouncycastle.bcprov.jdk18on)
  testImplementation(libs.org.apache.logging.log4j.log4j.core.test)
  testImplementation(libs.com.azure.azure.core)
  testImplementation(libs.com.azure.azure.identity)
  testImplementation(libs.io.projectreactor.reactor.core)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.com.tngtech.archunit.archunit)
  testImplementation(libs.com.tngtech.archunit.archunit.junit5.engine)
  testImplementation(libs.org.testcontainers.testcontainers.elasticsearch)
  testImplementation(libs.org.testcontainers.testcontainers.postgresql)
  testImplementation(libs.org.testcontainers.testcontainers.oracle.free)
  testImplementation(libs.org.testcontainers.testcontainers.mysql)
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.org.springframework.spring.test)
  testImplementation(libs.org.springframework.boot.spring.boot.test)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.wiremock.wiremock.standalone)
  testImplementation(libs.com.github.docker.java.docker.java.api)
  // Maven's provided JDBC drivers are available to test runtime as well as main compilation.
  compileOnly(libs.com.mysql.mysql.connector.j)
  testRuntimeOnly(libs.com.mysql.mysql.connector.j)
  compileOnly(libs.com.oracle.database.jdbc.ojdbc8)
  testRuntimeOnly(libs.com.oracle.database.jdbc.ojdbc8)
}

description = "Zeebe Distribution"

tasks.named("bootJar") { enabled = false }

tasks.named<Jar>("jar") { archiveClassifier.set("") }

configurations.named("runtimeClasspath") {
  exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
  exclude(group = "ch.qos.logback", module = "logback-classic")
  exclude(group = "ch.qos.logback", module = "logback-core")
  exclude(group = "org.apache.logging.log4j", module = "log4j-to-slf4j")
}

configurations.named("testRuntimeClasspath") {
  exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
  exclude(group = "ch.qos.logback", module = "logback-classic")
  exclude(group = "ch.qos.logback", module = "logback-core")
  exclude(group = "org.apache.logging.log4j", module = "log4j-to-slf4j")
}
