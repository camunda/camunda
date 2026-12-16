plugins { id("buildlogic.server-conventions") }

dependencies {
  implementation(project(":camunda-secret-store-api"))
  implementation(libs.org.jspecify.jspecify)

  testImplementation(libs.org.junit.jupiter.junit.jupiter.api)
  testRuntimeOnly(libs.org.junit.jupiter.junit.jupiter.engine)
  testImplementation(libs.org.assertj.assertj.core)
}

description = "Camunda Secret Store HashiCorp Vault Implementation"

