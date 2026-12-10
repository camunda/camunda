import buildlogic.projectArtifact
import buildlogic.ArtifactKind
plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
  id("buildlogic.test-jar-conventions")
  id("buildlogic.optimize-conventions")
}

dependencies {
  implementation(project(":camunda-search-client-connect"))
  implementation(libs.io.github.netmikey.logunit.logunit.log4j2)
  implementation(libs.co.elastic.clients.elasticsearch.java.optimize)
  implementation(libs.org.springframework.spring.context)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.co.elastic.clients.elasticsearch.rest5.client.optimize)
  implementation(libs.org.opensearch.client.opensearch.java) {
    exclude(group = "commons-logging", module = "commons-logging")
  }
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.com.fasterxml.jackson.core.jackson.core)
  implementation(libs.com.fasterxml.jackson.core.jackson.annotations)
  runtimeOnly(libs.org.opensearch.client.opensearch.rest.client)
  testImplementation(project(":optimize-backend"))
  testImplementation(projectArtifact(":optimize-backend", ArtifactKind.TESTS))
  testImplementation(project(":optimize-commons"))
  testImplementation(libs.org.junit.platform.junit.platform.suite.api)
  testImplementation(libs.org.junit.platform.junit.platform.suite)
  testRuntimeOnly(libs.org.junit.platform.junit.platform.suite.engine)
  testImplementation(libs.org.apache.httpcomponents.httpclient)
  testImplementation(libs.org.mock.server.mockserver.netty)
  testImplementation(libs.org.mock.server.mockserver.core)
  testImplementation(libs.org.mock.server.mockserver.client.java)
  testImplementation(libs.org.springframework.spring.web)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.apache.httpcomponents.httpcore)
  testImplementation(libs.org.apache.commons.commons.lang3)
  testImplementation(libs.com.vdurmont.semver4j)
  testImplementation(libs.com.google.guava.guava)
  compileOnly(project(":optimize-backend"))
  compileOnly(project(":optimize-commons"))
  compileOnly(libs.org.apache.commons.commons.lang3)
  compileOnly(libs.io.github.classgraph.classgraph)
  compileOnly(libs.com.vdurmont.semver4j)
  compileOnly(libs.com.google.guava.guava)
}

group = "io.camunda.optimize"

description = "Optimize Upgrade"

sourceSets.named("test") {
  java.srcDir("src/it/java")
  resources.srcDir("src/it/resources")
}
