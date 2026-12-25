import buildlogic.ArtifactKind
import buildlogic.filterMavenResources
import buildlogic.projectArtifact

plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
}

dependencies {
  implementation(project(":camunda-secret-store-api"))
  implementation(libs.org.jspecify.jspecify)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.io.micrometer.micrometer.core)
  implementation(libs.com.azure.azure.security.keyvault.secrets)
  implementation(libs.com.azure.azure.identity)
  implementation(libs.com.azure.azure.core)
  implementation(libs.io.projectreactor.reactor.core)

  testImplementation(libs.org.junit.jupiter.junit.jupiter.api)
  testRuntimeOnly(libs.org.junit.jupiter.junit.jupiter.engine)
  testImplementation(libs.org.assertj.assertj.core)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.org.apache.logging.log4j.log4j.api)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.wiremock.wiremock.standalone)
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.org.testcontainers.testcontainers.junit.jupiter)

  // runs a real engine (EngineRule) against this store, so throttling is tested end to end
  testImplementation(project(":zeebe-workflow-engine"))
  testImplementation(project(":zeebe-workflow-engine-api"))
  testImplementation(project(":zeebe-bpmn-model"))
  testImplementation(project(":zeebe-protocol"))
  testImplementation(projectArtifact(":zeebe-workflow-engine", ArtifactKind.TESTS))
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
  testImplementation(projectArtifact(":zeebe-logstreams", ArtifactKind.TESTS))
  testImplementation(libs.junit.junit)
  testImplementation(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(libs.org.mockito.mockito.core)
}

description = "Camunda Secret Store Azure Key Vault Implementation"

tasks.named<ProcessResources>("processTestResources") {
  filterMavenResources(
    this,
    "secretStoreAzureTestResourceTokens",
    mapOf("version.lowkey-vault.container" to libs.versions.parent.lowkey.vault.container.get()),
    matching = "secret-store-azure-testcontainers.properties",
  )
}
