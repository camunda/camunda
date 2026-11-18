plugins { id("buildlogic.server-conventions") }

group = "org.camunda.bpm.model"

java { disableAutoTargetJvm() }

tasks.withType<JavaCompile>().configureEach { options.release.set(8) }

dependencies {
  compileOnly(libs.junit.junit)
  compileOnly(libs.org.assertj.assertj.core)
  testImplementation(libs.junit.junit)
  testRuntimeOnly(libs.org.junit.vintage.junit.vintage.engine)
}

description = "Camunda XML model API"
