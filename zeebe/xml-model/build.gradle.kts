plugins { id("buildlogic.server-conventions") }

group = "org.camunda.bpm.model"

java { disableAutoTargetJvm() }

tasks.withType<JavaCompile>().configureEach { options.release.set(8) }

dependencies {
  compileOnly(libs.org.junit.jupiter.junit.jupiter.api)
  compileOnly(libs.org.assertj.assertj.core)
}

description = "Camunda XML model API"
