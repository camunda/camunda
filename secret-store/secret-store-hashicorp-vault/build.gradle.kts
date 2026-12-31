plugins { id("buildlogic.server-conventions") }

dependencies {
  implementation(project(":camunda-secret-store-api"))
  implementation(libs.org.jspecify.jspecify)
  implementation(libs.io.github.jopenlibs.vault.java.driver)
  implementation(libs.org.slf4j.slf4j.api)
  api(libs.io.micrometer.micrometer.core)

  testImplementation(libs.org.junit.jupiter.junit.jupiter.api)
  testRuntimeOnly(libs.org.junit.jupiter.junit.jupiter.engine)
  testImplementation(libs.org.assertj.assertj.core)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.org.apache.logging.log4j.log4j.api)
  testImplementation(libs.org.awaitility.awaitility)
}

description = "Camunda Secret Store HashiCorp Vault Implementation"

// The host settings the driver would fall back to; HashiCorpVaultClientsTest proves the store
// ignores them. Mirrors the surefire <environmentVariables> in pom.xml.
tasks.named<Test>("test") {
  environment("VAULT_ADDR", "http://127.0.0.1:9")
  environment("VAULT_TOKEN", "host-vault-token")
  environment("VAULT_SSL_CERT", "/nonexistent/host-vault-ca.pem")
}
