plugins { id("buildlogic.server-conventions") }

dependencies {
  implementation(project(":camunda-cluster"))
  implementation(libs.org.jspecify.jspecify)
  api(project(":zeebe-protocol"))
  api(project(":zeebe-msgpack-core"))
  api(project(":zeebe-msgpack-value"))
  api(project(":zeebe-msgpack-codegen"))
  annotationProcessor(project(":zeebe-msgpack-codegen"))
  api(project(":zeebe-cluster-behavior-api"))
  implementation(project(":zeebe-cluster-behavior-encoding"))
  api(project(":zeebe-util"))
  api(project(":camunda-security-protocol"))
  implementation(libs.io.camunda.security.library.api)
  api(libs.org.agrona.agrona)
  implementation(libs.org.slf4j.slf4j.api)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.org.msgpack.jackson.dataformat.msgpack)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  implementation(project(":zeebe-auth"))
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
}

tasks.test {
  val schemas = tasks.compileJava.flatMap { it.options.generatedSourceOutputDirectory }
  inputs.dir(schemas).withPathSensitivity(PathSensitivity.RELATIVE)
  systemProperty("msgpack.generatedSources", relativePath(schemas.get()))
}

description = "Zeebe Protocol Implementation"
