import buildlogic.ClientDiscriminatorArguments
import buildlogic.GeneratedSourcesJavaExec
import buildlogic.OpenApiDefaults
import buildlogic.OptionalDependenciesPomAction
import buildlogic.micrometerOptionalDependencies
import buildlogic.filterMavenResources
import buildlogic.projectVersionToken

plugins {
  id("buildlogic.client-conventions")
  id("buildlogic.integration-test-conventions")
  id("buildlogic.netty-tcnative-runtime-conventions")
  id("buildlogic.openapi-conventions")
}

publishing {
  publications.named<MavenPublication>("maven") {
    pom.withXml(
      OptionalDependenciesPomAction(
        micrometerOptionalDependencies("micrometer-core", "micrometer-commons")
      )
    )
  }
}

java { disableAutoTargetJvm() }

tasks.withType<JavaCompile>().configureEach { options.release.set(8) }

val openapiDir = "${project.rootDir}/zeebe/gateway-protocol/src/main/proto/v2"
val rawGeneratedOpenApiDir = layout.buildDirectory.dir("generated/openapi-raw")
val discriminatorOutputDir = layout.buildDirectory.dir("generated/openapi-discriminated")
val generatedOpenApiSources = layout.buildDirectory.dir("generated/openapi/src/main/java")
val openApiGenerateTask =
  tasks.named<org.openapitools.generator.gradle.plugin.tasks.GenerateTask>("openApiGenerate")

val discriminatorToolClasspath = configurations.create("discriminatorToolClasspath")

val compileDiscriminatorTool =
  tasks.register<JavaCompile>("compileDiscriminatorTool") {
    source = fileTree("src/tool/java")
    classpath = discriminatorToolClasspath
    destinationDirectory.set(layout.buildDirectory.dir("tool-classes"))
    options.release.set(21)
  }

val runDiscriminatorPostProcessor =
  tasks.register<GeneratedSourcesJavaExec>("runDiscriminatorPostProcessor") {
    classpath =
      files(discriminatorToolClasspath, compileDiscriminatorTool.flatMap { it.destinationDirectory })
    mainClass.set("io.camunda.client.protocol.tools.DiscriminatorModelPostProcessor")
    generatedSourcesDirectory.set(discriminatorOutputDir)
    argumentProviders.add(
      objects.newInstance<ClientDiscriminatorArguments>().apply {
        openApiDirectory.set(layout.settingsDirectory.dir("zeebe/gateway-protocol/src/main/proto/v2"))
        generatedOpenApiDirectory.set(openApiGenerateTask.flatMap { it.outputDir })
        outputDirectory.set(discriminatorOutputDir)
      }
    )

    // JavaExec is not cacheable by default; opt in so unchanged inputs hit the build cache.
    outputs.cacheIf { true }
  }

openApiGenerate {
  generatorName.set("java")
  inputSpec.set("$openapiDir/rest-api.yaml")
  outputDir.set(rawGeneratedOpenApiDir)
  modelPackage.set("io.camunda.client.protocol.rest")
  templateDir.set("${project.projectDir}/src/main/resources/templates")

  generateModelTests.set(false)
  generateModelDocumentation.set(false)
  generateApiTests.set(false)
  generateApiDocumentation.set(false)

  globalProperties.set(OpenApiDefaults.MODEL_ONLY_GLOBAL_PROPERTIES)

  typeMappings.set(
    mapOf(
      // map OffsetDateTime to String to avoid timezone issues and do validation manually
      "OffsetDateTime" to "String",
      // map complex String schemas to String
      "ProcessInstanceModificationActivateInstructionAncestorElementInstanceKey" to "String",
      "ClearableDateTime" to "String",
      "ClusterVariableResultBaseMetadataValue" to "Object",
      // OpenAPI Generator 7.21 keeps oneOf wrapper models for these filters; Maven's newer
      // generator collapses them through the metadata value mapping above.
      "AdvancedMetadataValueFilterEq" to "Object",
      "AdvancedMetadataValueFilterNeq" to "Object",
      "ResourceKey" to "String",
      "ScopeKey" to "String",
      "ElementInstanceKey" to "String",
      // map specific filter properties to basic filter types
      "AgentDefinitionKeyFilterProperty" to "BasicStringFilterProperty",
      "AuditLogEntityKeyFilterProperty" to "BasicStringFilterProperty",
      "AuditLogKeyFilterProperty" to "BasicStringFilterProperty",
      "CaseKeyFilterProperty" to "BasicStringFilterProperty",
      "DecisionDefinitionKeyFilterProperty" to "BasicStringFilterProperty",
      "DecisionEvaluationInstanceKeyFilterProperty" to "BasicStringFilterProperty",
      "DecisionEvaluationKeyFilterProperty" to "BasicStringFilterProperty",
      "DecisionRequirementsKeyFilterProperty" to "BasicStringFilterProperty",
      "DeploymentKeyFilterProperty" to "BasicStringFilterProperty",
      "ElementIdFilterProperty" to "StringFilterProperty",
      "ElementInstanceKeyFilterProperty" to "BasicStringFilterProperty",
      "FormKeyFilterProperty" to "BasicStringFilterProperty",
      "JobKeyFilterProperty" to "BasicStringFilterProperty",
      "MessageSubscriptionKeyFilterProperty" to "BasicStringFilterProperty",
      "ProcessDefinitionIdFilterProperty" to "StringFilterProperty",
      "ProcessDefinitionKeyFilterProperty" to "BasicStringFilterProperty",
      "ProcessInstanceKeyFilterProperty" to "BasicStringFilterProperty",
      "ResourceKeyFilterProperty" to "BasicStringFilterProperty",
      "ScopeKeyFilterProperty" to "BasicStringFilterProperty",
      "VariableKeyFilterProperty" to "BasicStringFilterProperty",
    )
  )

  // map type-mapped keys to String to avoid missing class errors in generated imports
  importMappings.set(
    mapOf(
      "ElementInstanceKey" to "java.lang.String",
      "ResourceKey" to "java.lang.String",
      "ScopeKey" to "java.lang.String",
    )
  )

  // validation already happens in zeebe-gateway-rest
  skipValidateSpec.set(true)

  configOptions.set(
    mapOf(
      "additionalModelTypeAnnotations" to OpenApiDefaults.NON_NULL_MODEL_TYPE_ANNOTATIONS,
      "documentationProvider" to "none",
      "enumUnknownDefaultCase" to "true",
      "hideGenerationTimestamp" to OpenApiDefaults.HIDE_GENERATION_TIMESTAMP,
      "library" to "google-api-client",
      "java8" to "true",
      "openApiNullable" to "false",
      "serializationLibrary" to "jackson",
      "useReflectionEqualsHashCode" to "false",
      "sourceFolder" to OpenApiDefaults.SOURCE_FOLDER,
    )
  )
}

tasks.named("openApiGenerate") {
  inputs
    .files(fileTree(openapiDir) { include("**/*.yaml", "**/*.yml") })
    .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
}

val stripJsonFormatFromGeneratedOpenApiSources =
  tasks.register<Sync>("stripJsonFormatFromGeneratedOpenApiSources") {
    from(
      runDiscriminatorPostProcessor
        .flatMap { it.generatedSourcesDirectory }
        .map { it.dir("src/main/java") }
    )
    into(generatedOpenApiSources)
    include("**/*.java")
    filter { line: String ->
      line.takeUnless { it == "@JsonFormat(shape=JsonFormat.Shape.OBJECT)" }
    }
  }

sourceSets { main { java { srcDir(stripJsonFormatFromGeneratedOpenApiSources) } } }

tasks.named<ProcessResources>("processResources") {
  val resourceTokens = project.projectVersionToken()

  this.filterMavenResources(
    this,
    "clientJavaResourceTokens",
    resourceTokens,
    matching = "client-java.properties",
  )
}

tasks.named<ProcessResources>("processTestResources") {
  filterMavenResources(
    this,
    "clientJavaTestResourceTokens",
    mapOf("version.keycloak.container" to libs.versions.parent.keycloak.container.get()),
    matching = "client-java-testcontainers.properties",
  )
}

dependencies {
  discriminatorToolClasspath(libs.org.jboss.forge.roaster.roaster.api)
  discriminatorToolClasspath(libs.org.jboss.forge.roaster.roaster.jdt)
  discriminatorToolClasspath(libs.org.yaml.snakeyaml)

  api(project(":zeebe-bpmn-model"))
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  implementation(libs.com.google.code.findbugs.jsr305)
  api(libs.org.apache.httpcomponents.core5.httpcore5)
  implementation(project(":zeebe-gateway-protocol-impl"))
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.org.bouncycastle.bcpkix.jdk18on)
  api(libs.org.apache.httpcomponents.client5.httpclient5)
  api(libs.io.grpc.grpc.stub)
  api(libs.io.grpc.grpc.core)
  api(libs.io.grpc.grpc.api)
  api(libs.io.grpc.grpc.netty)
  api(libs.com.google.protobuf.protobuf.java)
  compileOnly(libs.io.micrometer.micrometer.core)
  compileOnly(libs.io.micrometer.micrometer.commons)
  testImplementation(libs.io.micrometer.micrometer.core)
  testImplementation(libs.io.micrometer.micrometer.commons)
  api(libs.io.netty.netty.handler)
  api(libs.io.netty.netty.common)
  api(libs.com.fasterxml.jackson.dataformat.jackson.dataformat.yaml)
  api(libs.com.auth0.java.jwt)
  runtimeOnly(libs.io.grpc.grpc.util)
  runtimeOnly(libs.io.netty.netty.tcnative.boringssl.static)
  testImplementation(libs.io.grpc.grpc.testing)
  testImplementation(libs.io.grpc.grpc.inprocess)
  testImplementation(libs.junit.junit)
  testImplementation(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(libs.org.junit.jupiter.junit.jupiter.migrationsupport)
  testImplementation(libs.org.apache.logging.log4j.log4j.api)
  testImplementation(libs.org.apache.logging.log4j.log4j.core)
  testImplementation(libs.org.apache.logging.log4j.log4j.core.test)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.apache.httpcomponents.core5.httpcore5.h2)
  testImplementation(libs.org.jmock.jmock)
  testImplementation(libs.org.instancio.instancio.core)
  testImplementation(libs.org.wiremock.wiremock.standalone)
  testImplementation(libs.com.google.guava.guava)
  testImplementation(libs.org.hamcrest.hamcrest)
  testImplementation(project(":zeebe-protocol"))
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)
  testImplementation(libs.com.github.dasniko.testcontainers.keycloak)
  compileOnly(libs.javax.annotation.javax.annotation.api)
  compileOnly(libs.net.jcip.jcip.annotations)
}

description = "Camunda Client Java"
