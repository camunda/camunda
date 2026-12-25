import buildlogic.filterMavenResources

plugins { id("buildlogic.server-conventions") }

java { disableAutoTargetJvm() }

tasks.withType<JavaCompile>().configureEach { options.release.set(8) }

tasks.named<ProcessResources>("processResources") {
  this.filterMavenResources(
    this,
    "zeebeBpmnModelResourceTokens",
    mapOf("project.version" to project.version.toString()),
  )
}

dependencies {
  api(libs.org.camunda.bpm.model.camunda.xml.model)
  implementation(libs.org.slf4j.slf4j.api)
  testImplementation(libs.junit.junit)
  testRuntimeOnly(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.apache.logging.log4j.log4j.api)
  testImplementation(libs.org.apache.logging.log4j.log4j.core)
}

description = "Zeebe BPMN model API"
