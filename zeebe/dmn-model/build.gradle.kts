plugins { id("buildlogic.server-conventions") }

group = "org.camunda.bpm.model"

java { disableAutoTargetJvm() }

tasks.withType<JavaCompile>().configureEach { options.release.set(8) }

dependencies {
  api(project(":camunda-xml-model"))
  testImplementation(libs.junit.junit)
  testRuntimeOnly(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(libs.org.xmlunit.xmlunit.core)
}

description = "Camunda DMN model API"
