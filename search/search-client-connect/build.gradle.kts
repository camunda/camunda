plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
}

dependencies {
  implementation(project(":zeebe-util"))
  api(project(":camunda-search-client"))
  implementation(project(":camunda-search-client-plugin"))
  api(libs.co.elastic.clients.elasticsearch.java)
  api(libs.co.elastic.clients.elasticsearch.rest5.client)
  api(libs.org.apache.httpcomponents.core5.httpcore5)
  api(libs.org.opensearch.client.opensearch.java)
  implementation(libs.software.amazon.awssdk.aws.core)
  implementation(libs.software.amazon.awssdk.sts)
  api(libs.software.amazon.awssdk.auth)
  api(libs.software.amazon.awssdk.aws.crt.client)
  api(libs.software.amazon.awssdk.http.client.spi)
  api(libs.software.amazon.awssdk.regions)
  api(libs.org.apache.httpcomponents.client5.httpclient5)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jdk8)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  api(libs.jakarta.json.jakarta.json.api)
  implementation(libs.org.slf4j.slf4j.api)
  api(libs.org.agrona.agrona)
  implementation(libs.org.jspecify.jspecify)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.net.bytebuddy.byte.buddy)
  testImplementation(libs.org.wiremock.wiremock.standalone)
  testImplementation(libs.org.opensearch.opensearch.testcontainers)
  testImplementation(project(":zeebe-test-util"))
}

description = "Camunda Search Client - Connect"
