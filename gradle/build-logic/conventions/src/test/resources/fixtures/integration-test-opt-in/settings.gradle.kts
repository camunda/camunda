rootProject.name = "integration-test-opt-in-fixture"

include(":unit-only")
include(":opted-in")

// The real catalog is generated from the Maven POMs; the fixture declares only the entries
// java-conventions reads, with the same versions, so test dependencies resolve from the local
// Gradle cache.
dependencyResolutionManagement {
  versionCatalogs {
    create("libs") {
      version("com-google-googlejavaformat-google-java-format", "1.35.0")
      version("parent-checkstyle", "14.5.0")
      version("parent-spotbugs-maven-plugin", "4.10.5.0")
      version("org-junit", "6.1.3")
      version("org-assertj", "3.27.7")
      version("error-prone", "2.54.0")
      version("nullaway", "0.14.4")
      library("org-junit-junit-bom", "org.junit", "junit-bom").versionRef("org-junit")
      library("org-junit-jupiter-junit-jupiter-api", "org.junit.jupiter", "junit-jupiter-api")
        .versionRef("org-junit")
      library("org-junit-jupiter-junit-jupiter-params", "org.junit.jupiter", "junit-jupiter-params")
        .versionRef("org-junit")
      library("org-junit-jupiter-junit-jupiter-engine", "org.junit.jupiter", "junit-jupiter-engine")
        .versionRef("org-junit")
      library(
          "org-junit-platform-junit-platform-launcher",
          "org.junit.platform",
          "junit-platform-launcher",
        )
        .versionRef("org-junit")
      library("org-assertj-assertj-core", "org.assertj", "assertj-core")
        .versionRef("org-assertj")
      library("com-google-errorprone-error-prone-core", "com.google.errorprone", "error_prone_core")
        .versionRef("error-prone")
      library("com-uber-nullaway-nullaway", "com.uber.nullaway", "nullaway")
        .versionRef("nullaway")
    }
  }
}
