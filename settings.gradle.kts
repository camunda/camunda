/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
import io.camunda.gradle.catalog.camundaCatalog
import io.camunda.gradle.flags.asEnabledFlag
import io.camunda.gradle.pom.SettingsPomResolver

pluginManagement {
    includeBuild("gradle/build-logic")

    // Same mirror-first order as dependencyResolutionManagement below; the plugin portal is kept for
    // portal-only plugins.
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2")
        gradlePluginPortal()
    }
}

plugins {
    id("io.camunda.gradle.settings-pom-resolver")
}

val settingsPomResolver = extensions.getByType(SettingsPomResolver::class.java)

val pomVersions: Map<String, String> = settingsPomResolver.propertiesForPom("parent/pom.xml")

val bomPomVersions: Map<String, String> = settingsPomResolver.propertiesForPom("bom/pom.xml")

val testingCamundaProcessTestLangchain4jPomVersions: Map<String, String> =
    settingsPomResolver.propertiesForPom("testing/camunda-process-test-langchain4j/pom.xml")

val langchain4jVersion =
    settingsPomResolver.resolveProperty(
        "version.langchain4j",
        pomVersions,
        testingCamundaProcessTestLangchain4jPomVersions,
    )

val optimizePomVersions: Map<String, String> =
    settingsPomResolver.propertiesForPom("optimize/pom.xml")

val camundaSpringBootStarterPomVersions: Map<String, String> =
    settingsPomResolver.propertiesForPom("clients/camunda-spring-boot-starter/pom.xml")

val camundaSpringBoot3StarterPomVersions: Map<String, String> =
    settingsPomResolver.propertiesForPom("clients/camunda-spring-boot-3-starter/pom.xml")

val rootPomVersion = settingsPomResolver.projectVersionForPom("pom.xml")

val testingCamundaProcessTestJavaPomVersions: Map<String, String> =
    settingsPomResolver.propertiesForPom("testing/camunda-process-test-java/pom.xml")

val cptConnectorsDockerImageVersion =
    settingsPomResolver.resolveProperty(
        "io.camunda.process.test.connectorsDockerImageVersion",
        testingCamundaProcessTestJavaPomVersions,
        mapOf("project.version" to rootPomVersion),
    )

fun pomVersion(key: String) = settingsPomResolver.resolveProperty(key, bomPomVersions, pomVersions)

fun optimizePomVersion(key: String) =
    settingsPomResolver.resolveProperty(key, pomVersions, optimizePomVersions)

fun starterPomVersion(key: String): String {
    val baseStarterVersion =
        settingsPomResolver.resolveProperty(key, pomVersions, camundaSpringBootStarterPomVersions)
    val springBoot3StarterVersion =
        settingsPomResolver.resolveProperty(key, pomVersions, camundaSpringBoot3StarterPomVersions)
    if (baseStarterVersion != springBoot3StarterVersion) {
        error(
            "Mismatched starter POM property $key: " +
                    "$baseStarterVersion in camunda-spring-boot-starter and " +
                    "$springBoot3StarterVersion in camunda-spring-boot-3-starter"
        )
    }
    return baseStarterVersion
}

val quickly = providers.gradleProperty("quickly").asEnabledFlag().get()

rootProject.name = "camunda-8-root"

// Each project owns its version so isolated project configuration does not need to read mutable
// state from the root project. Capture the parsed value as a plain String in the callback.
rootPomVersion.let { versionFromMaven ->
    gradle.lifecycle.beforeProject {
        version = versionFromMaven
    }
}

// Shared CI shards can target projects without a test suite. Use plain tasks for placeholders
// so IDEs don't treat them as test runners.
gradle.lifecycle.afterProject {
    if ("test" !in tasks.names) {
        tasks.register("test") {
            group = "verification"
            description = "No-op placeholder (module has no unit tests)"
        }
    }
    if ("it" !in tasks.names) {
        // Running :<module>:it must fail when IT-named tests were added without opting in, like the
        // testClasses guard, instead of the placeholder reporting success without compiling them.
        val optInGuard =
            if ("verifyIntegrationTestOptIn" in tasks.names) {
                tasks.named("verifyIntegrationTestOptIn")
            } else {
                null
            }
        tasks.register("it") {
            group = "verification"
            description = "No-op placeholder (module has no integration tests)"
            if (optInGuard != null) {
                dependsOn(optInGuard)
            }
        }
    }
}

dependencyResolutionManagement {
    // PREFER_SETTINGS: repositories declared here take precedence over any a subproject declares.
    repositoriesMode = RepositoriesMode.PREFER_SETTINGS

    repositories {
        // Google-hosted Maven Central mirror first: shared CI/sandbox egress IPs get rate limited (HTTP
        // 429) by repo.maven.apache.org. Central stays as fallback for anything the mirror lacks.
        maven("https://maven-central.storage-download.googleapis.com/maven2")
        mavenCentral()

        maven("https://artifacts.camunda.com/artifactory/zeebe-io-snapshots") {
            content {
                onlyForConfigurations("msgpackBaseline")
                includeModule("io.camunda", "camunda-zeebe")
            }
        }

        ivy {
            name = "NodeJsDist"
            url = uri("https://nodejs.org/dist")
            patternLayout { artifact("v[revision]/[artifact](-v[revision]-[classifier]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("org.nodejs", "node") }
        }

        // mavenLocal — only when explicitly requested via -PuseMavenLocal
        if (providers.gradleProperty("useMavenLocal").asEnabledFlag().get()) {
            mavenLocal()
        }
    }

    versionCatalogs {
        // The catalog is built in code so versions come from the Maven POMs, which stay the single
        // source of truth while Maven exists. Replace with a TOML catalog when Maven is removed.
        create("libs") {
            camundaCatalog(
                pomVersion = { key -> pomVersion(key) },
                optimizePomVersion = { key -> optimizePomVersion(key) },
                starterPomVersion = { key -> starterPomVersion(key) },
                langchain4jVersion = langchain4jVersion,
                cptConnectorsDockerImageVersion = cptConnectorsDockerImageVersion,
            )
        }
    }
}

private fun org.gradle.api.initialization.Settings.registerProject(
    name: String,
    directory: String,
) {
    include(name)
    project(name).projectDir = settingsDir.resolve(directory)
}

registerProject(":zeebe-gateway-grpc", "zeebe/gateway-grpc")

if (!quickly) {
    registerProject(":camunda-optimize", "optimize-distro")
    registerProject(":optimize-commons", "optimize/util/optimize-commons")
    registerProject(":optimize-backend", "optimize/backend")
    registerProject(":upgrade-optimize", "optimize/upgrade")
    registerProject(":optimize-client", "optimize/client")
}

registerProject(":zeebe-qa-update-tests", "zeebe/qa/update-tests")

registerProject(
    ":camunda-spring-boot-starter-virtual-threads",
    "clients/camunda-spring-boot-starter-virtual-threads",
)

registerProject(":zeebe-gateway", "zeebe/gateway")

registerProject(":camunda-spring-boot-3-starter", "clients/camunda-spring-boot-3-starter")

registerProject(":camunda-gateway-model", "gateways/gateway-model")

registerProject(":zeebe-protocol-asserts", "zeebe/protocol-asserts")

registerProject(":zeebe-dmn", "zeebe/dmn")

registerProject(":camunda-search-test-utils", "search/search-test-utils")

registerProject(":zeebe-gateway-protocol", "zeebe/gateway-protocol")

registerProject(":zeebe-protocol-impl", "zeebe/protocol-impl")

registerProject(":zeebe-log-format", "zeebe/log-format")

registerProject(":zeebe-log-records", "zeebe/log-records")

registerProject(":zeebe-exporter-filter", "zeebe/exporter-filter")

registerProject(":camunda-exporter", "zeebe/exporters/camunda-exporter")

registerProject(":analytics-exporter", "zeebe/exporters/analytics-exporter")

registerProject(":camunda-security-services", "security/security-services")

registerProject(":camunda-security-core", "security/security-core")

registerProject(
    ":camunda-process-test-json-test-cases",
    "testing/camunda-process-test-json-test-cases",
)

registerProject(":camunda-process-test-langchain4j", "testing/camunda-process-test-langchain4j")

registerProject(":camunda-process-test-spring-boot-3", "testing/camunda-process-test-spring-boot-3")

registerProject(":camunda-process-test-spring-boot-4", "testing/camunda-process-test-spring-boot-4")

registerProject(":zeebe-atomix-utils", "zeebe/atomix/utils")

registerProject(":camunda-process-test-spring", "testing/camunda-process-test-spring")

registerProject(":zeebe-backup-store-s3", "zeebe/backup-stores/s3")

registerProject(":camunda-search-client-reader", "search/search-client-reader")

registerProject(":camunda-service", "service")

registerProject(":zeebe-exporter-api", "zeebe/exporter-api")

registerProject(":camunda-process-test-example", "testing/camunda-process-test-example")

registerProject(":camunda-load-tester", "load-tests/load-tester")

registerProject(":zeebe-protocol", "zeebe/protocol")

registerProject(":zeebe-scheduler", "zeebe/scheduler")

registerProject(":zeebe-cluster-config-api", "zeebe/dynamic-config/api")

registerProject(":zeebe-cluster-config-impl", "zeebe/dynamic-config/impl")
registerProject(":zeebe-cluster-config-openapi", "zeebe/dynamic-config/openapi")
registerProject(":zeebe-cluster-config-rest", "zeebe/dynamic-config/rest")

registerProject(":zeebe-metadata-store-api", "zeebe/metadata-store/api")
registerProject(":zeebe-metadata-store-impl", "zeebe/metadata-store/impl")
registerProject(":zeebe-metadata-store-in-memory", "zeebe/metadata-store/metadata-stores/in-memory")
registerProject(":zeebe-metadata-store-raft", "zeebe/metadata-store/metadata-stores/raft")
registerProject(":zeebe-metadata-store-testkit", "zeebe/metadata-store/metadata-stores/testkit")

registerProject(":zeebe-cluster-gossip-api", "zeebe/cluster-gossip/api")
registerProject(":zeebe-cluster-gossip-testkit", "zeebe/cluster-gossip/testkit")
registerProject(":zeebe-cluster-gossip-swim", "zeebe/cluster-gossip/swim")

registerProject(":zeebe-qa-integration-tests", "zeebe/qa/integration-tests")

registerProject(":dynamic-node-id-provider", "zeebe/dynamic-node-id-provider")

registerProject(":camunda-process-test-java", "testing/camunda-process-test-java")

registerProject(":camunda-process-test-coverage", "testing/camunda-process-test-coverage")

include(":webapps-schema")

registerProject(":identity-webjar", "identity/client")

registerProject(":zeebe-broker-client", "zeebe/broker-client")

registerProject(":camunda-zeebe", "dist")

registerProject(":zeebe-util", "zeebe/util")

registerProject(":zeebe-micrometer", "zeebe/micrometer")

registerProject(":camunda-qa-compatibility-test", "qa/compatibility-test")

include(":webapps-common")

registerProject(":camunda-authentication", "authentication")

registerProject(":camunda-search-client-plugin", "search/search-client-plugin")

registerProject(":zeebe-expression-language", "zeebe/expression-language")

registerProject(":zeebe-backup-testkit", "zeebe/backup-stores/testkit")

registerProject(":zeebe-workflow-engine", "zeebe/engine")

registerProject(":zeebe-workflow-engine-api", "zeebe/engine-api")

registerProject(":document-api", "document/api")

registerProject(":zeebe-journal", "zeebe/journal")

registerProject(":camunda-search-domain", "search/search-domain")

registerProject(":camunda-spring-boot-4-starter", "clients/camunda-spring-boot-4-starter")

registerProject(":zeebe-gateway-rest", "zeebe/gateway-rest")

registerProject(":camunda-security-protocol", "security/security-protocol")

registerProject(":camunda-qa-acceptance-tests", "qa/acceptance-tests")

registerProject(":camunda-qa-util", "qa/util")

registerProject(":camunda-spring-boot-starter", "clients/camunda-spring-boot-starter")

registerProject(":zeebe-protocol-jackson", "zeebe/protocol-jackson")

registerProject(":camunda-search-client-opensearch", "search/search-client-opensearch")

registerProject(":camunda-db-rdbms", "db/rdbms")

registerProject(":camunda-search-client-elasticsearch", "search/search-client-elasticsearch")

registerProject(":zeebe-atomix-cluster", "zeebe/atomix/cluster")

registerProject(":zeebe-atomix-messaging-api", "zeebe/atomix/messaging-api")

registerProject(":zeebe-atomix-membership-api", "zeebe/atomix/membership-api")

registerProject(":zeebe-msgpack-value", "zeebe/msgpack-value")

registerProject(":zeebe-msgpack-codegen", "zeebe/msgpack-codegen")

registerProject(":zeebe-qa-util", "zeebe/qa/util")

registerProject(":camunda-schema-manager", "schema-manager")

registerProject(":zeebe-auth", "zeebe/auth")

registerProject(":zeebe-gateway-protocol-impl", "zeebe/gateway-protocol-impl")

registerProject(":camunda-spring-utils", "spring-utils")

include(":configuration")

registerProject(":zeebe-snapshots", "zeebe/snapshot")

registerProject(":zeebe-backup-store-filesystem", "zeebe/backup-stores/filesystem")

registerProject(":zeebe-protocol-test-util", "zeebe/protocol-test-util")

registerProject(":zeebe-broker", "zeebe/broker")

include(":webapps-backup")

registerProject(":zeebe-feel-integration", "zeebe/feel")

registerProject(":zeebe-restore", "zeebe/restore")

registerProject(":zeebe-restore-standalone", "zeebe/restore-standalone")

registerProject(":camunda-search-client-connect", "search/search-client-connect")

registerProject(":zeebe-feel-tagged-parameters", "zeebe/feel-tagged-parameters")

include(":debug-cli")

registerProject(":es9-index-migrator", "migration/es9-index-migrator")

registerProject(":zeebe-opensearch-exporter", "zeebe/exporters/opensearch-exporter")

registerProject(":zeebe-msgpack-core", "zeebe/msgpack-core")

registerProject(":zeebe-backup-store-common", "zeebe/backup-stores/common")

registerProject(":zeebe-backup", "zeebe/backup")

registerProject(":zeebe-backup-segment", "zeebe/backup-segment")

registerProject(":zeebe-backup-store-azure", "zeebe/backup-stores/azure")

registerProject(":zeebe-logstreams", "zeebe/logstreams")

registerProject(":camunda-microbenchmarks", "microbenchmarks")

registerProject(":zeebe-stream-platform", "zeebe/stream-platform")

registerProject(":camunda-testcontainer", "qa/testcontainer")

registerProject(":zeebe-exporter-common", "zeebe/exporter-common")

registerProject(":zeebe-exporter-config-support", "zeebe/exporter-config-support")

registerProject(":zeebe-cluster-behavior-api", "zeebe/cluster-behavior/api")

registerProject(":zeebe-cluster-behavior-encoding", "zeebe/cluster-behavior/encoding")

registerProject(":zeebe-cluster-behavior-impl", "zeebe/cluster-behavior/impl")

registerProject(":zeebe-backup-store-gcs", "zeebe/backup-stores/gcs")

registerProject(":camunda-db-rdbms-schema", "db/rdbms-schema")

registerProject(":camunda-search-client", "search/search-client")

registerProject(":camunda-client-java", "clients/java")

registerProject(
    ":camunda-spring-boot-protobuf-compatibility",
    "clients/spring-boot-protobuf-compatibility",
)

registerProject(":rdbms-exporter", "zeebe/exporters/rdbms-exporter")

registerProject(":webapp-webjar", "webapp/client")

registerProject(":webapp-server", "webapp/server")

registerProject(":app-integrations-exporter", "zeebe/exporters/app-integrations-exporter")

registerProject(":document-store", "document/store")

registerProject(":zeebe-transport", "zeebe/transport")

registerProject(":camunda-gateway-mcp", "gateways/gateway-mcp")

registerProject(":zeebe-elasticsearch-exporter", "zeebe/exporters/elasticsearch-exporter")

registerProject(
    ":camunda-search-client-query-transformer",
    "search/search-client-query-transformer",
)

registerProject(":camunda-archunit-tests", "qa/archunit-tests")

registerProject(":zeebe-exporter-test", "zeebe/exporter-test")

registerProject(":zeebe-db", "zeebe/zb-db")

registerProject(":webapp-data-generator", "webapp/data-generator")

registerProject(":zeebe-bpmn-model", "zeebe/bpmn-model")

registerProject(":camunda-secret-store-api", "secret-store/secret-store-api")

registerProject(":camunda-secret-store-file", "secret-store/secret-store-file")

registerProject(":camunda-secret-store-aws", "secret-store/secret-store-aws")

registerProject(":camunda-secret-store-gcp", "secret-store/secret-store-gcp")

registerProject(":camunda-secret-store-env", "secret-store/secret-store-env")

registerProject(":camunda-secret-store-azure", "secret-store/secret-store-azure")

registerProject(":camunda-secret-store-hashicorp-vault", "secret-store/secret-store-hashicorp-vault")

registerProject(":zeebe-rebalance", "zeebe/rebalance")

registerProject(":zeebe-test-util", "zeebe/test-util")

registerProject(":camunda-gateway-mapping-http", "gateways/gateway-mapping-http")

registerProject(":camunda-cluster", "cluster")
