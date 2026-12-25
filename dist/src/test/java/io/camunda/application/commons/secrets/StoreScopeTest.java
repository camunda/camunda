/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.camunda.configuration.Secrets.AwsSecretsManagerStore;
import io.camunda.configuration.Secrets.AzureKeyVaultStore;
import io.camunda.configuration.Secrets.EnvStore;
import io.camunda.configuration.Secrets.FileStore;
import io.camunda.configuration.Secrets.GcpSecretManagerStore;
import io.camunda.configuration.Secrets.HashiCorpVaultStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class StoreScopeTest {

  @ParameterizedTest
  @CsvSource(
      nullValues = "-",
      value = {
        "camunda/, -, camunda/internal/, -, true",
        "camunda/internal/, -, camunda/, -, true",
        "-, -, camunda/internal/, -, true",
        "-, -, camunda/, config, true",
        "camunda/, config, camunda/, config, true",
        "-, camunda/config, camunda/, config, true",
        "camunda/jobs/, -, camunda/config/, -, false",
        "camunda/, jobs, camunda/, config, false",
        "camunda/jobs/, -, camunda/, config, false",
      })
  void shouldOverlapWhenOneStoreCanReachASecretOfTheOther(
      final String firstPrefix,
      final String firstContainer,
      final String secondPrefix,
      final String secondContainer,
      final boolean overlaps) {
    // given
    final var first = StoreScope.of(aws(firstPrefix, firstContainer, null));
    final var second = StoreScope.of(aws(secondPrefix, secondContainer, null));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isEqualTo(overlaps);
  }

  @ParameterizedTest
  @CsvSource(
      nullValues = "-",
      value = {"eu-west-1, eu-west-1, true", "eu-west-1, us-east-1, false", "-, us-east-1, true"})
  void shouldOnlyOverlapOnTheSameBackend(
      final String firstRegion, final String secondRegion, final boolean overlaps) {
    // given
    final var first = StoreScope.of(aws("camunda/", null, firstRegion));
    final var second = StoreScope.of(aws("camunda/internal/", null, secondRegion));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isEqualTo(overlaps);
  }

  @ParameterizedTest
  @CsvSource({
    "/etc/secrets, /etc/secrets/config, true",
    "/etc/secrets/, /etc/secrets, true",
    "/etc/secrets, /etc/secrets2, false",
    "/etc/jobs, /etc/config, false"
  })
  void shouldOverlapWhenOneDirectoryIsWithinTheOther(
      final String firstPath, final String secondPath, final boolean overlaps) {
    // given
    final var first = StoreScope.of(file(firstPath));
    final var second = StoreScope.of(file(secondPath));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isEqualTo(overlaps);
  }

  @Test
  void shouldOverlapWhenADirectoryIsASymlinkIntoTheOther(@TempDir final Path directory)
      throws IOException {
    // given
    final var jobs = Files.createDirectories(directory.resolve("jobs"));
    Files.createDirectories(jobs.resolve("config"));
    final var config =
        Files.createSymbolicLink(directory.resolve("config"), jobs.resolve("config"));
    final var first = StoreScope.of(file(jobs.toString()));
    final var second = StoreScope.of(file(config.toString()));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isTrue();
  }

  @Test
  void shouldOverlapWhenAMissingDirectoryIsWithinASymlinkedOne(@TempDir final Path directory)
      throws IOException {
    // given
    final var jobs = Files.createDirectories(directory.resolve("jobs"));
    final var link = Files.createSymbolicLink(directory.resolve("link"), jobs);
    final var first = StoreScope.of(file(jobs.toString()));
    final var second = StoreScope.of(file(link.resolve("config").toString()));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isTrue();
  }

  @Test
  void shouldResolveSymlinksBeforeAParentReference(@TempDir final Path directory)
      throws IOException {
    // given
    final var jobs = Files.createDirectories(directory.resolve("jobs"));
    final var nested = Files.createDirectories(jobs.resolve("nested"));
    final var link = Files.createSymbolicLink(directory.resolve("link"), nested);
    final var first = StoreScope.of(file(jobs.toString()));
    final var second = StoreScope.of(file(link + "/../config"));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isTrue();
  }

  @Test
  void shouldOverlapWhenThePathsAreApartButTheDirectoriesAreOne(@TempDir final Path directory)
      throws IOException {
    // given: the scopes a bind mount produces, whose real paths don't show that they are one
    // directory — a unit test can't mount, so this models what realPath resolves to in that case
    final var mounted = Files.createSymbolicLink(directory.resolve("mounted"), directory);
    final var jobs = new StoreScope(null, "/etc/camunda/jobs/", null, null, directory);
    final var config = new StoreScope(null, "/etc/camunda/config-secrets/", null, null, mounted);

    // when
    final var result = jobs.overlaps(config);

    // then
    assertThat(result).isTrue();
  }

  @Test
  void shouldOverlapWhenOneDirectoryIsInsideTheOtherAtAnotherPath(@TempDir final Path directory)
      throws IOException {
    // given: one directory mounted at a path of its own, and the other a mount of a directory
    // inside it, as when a host directory and one of its subdirectories are mounted separately
    final var host = Files.createDirectories(directory.resolve("host"));
    final var inside = Files.createDirectories(host.resolve("config"));
    final var mounted = Files.createSymbolicLink(directory.resolve("mounted"), inside);
    final var jobs = new StoreScope(null, "/etc/camunda/jobs/", null, null, host);
    final var config = new StoreScope(null, "/srv/config/", null, null, mounted);

    // when
    final var result = jobs.overlaps(config);

    // then
    assertThat(result).isTrue();
  }

  @Test
  void shouldOverlapFromEitherSideWhenOneDirectoryIsMountedInsideTheOther(
      @TempDir final Path directory) throws IOException {
    // given
    final var host = Files.createDirectories(directory.resolve("host"));
    final var inside = Files.createDirectories(host.resolve("nested/config"));
    final var mounted = Files.createSymbolicLink(directory.resolve("mounted"), inside);
    final var outer = new StoreScope(null, "/etc/camunda/jobs/", null, null, host);
    final var inner = new StoreScope(null, "/srv/config/", null, null, mounted);

    // when
    final var result = inner.overlaps(outer);

    // then
    assertThat(result).isTrue();
  }

  @Test
  void shouldRejectADirectoryWithTooManyDirectoriesBelowItToRuleOutAnOverlap(
      @TempDir final Path directory) throws IOException {
    // given
    final var host = Files.createDirectories(directory.resolve("host"));
    for (int i = 0; i < 1_000; i++) {
      Files.createDirectory(host.resolve("directory-" + i));
    }
    final var config = Files.createDirectories(directory.resolve("config"));
    final var jobs = new StoreScope(null, "/etc/camunda/jobs/", null, null, host);
    final var configuration = new StoreScope(null, "/srv/config/", null, null, config);

    // when
    final var result = catchThrowable(() -> jobs.overlaps(configuration));

    // then
    assertThat(result)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(host.toString());
  }

  @Test
  void shouldNotOverlapWhenADirectoryDoesNotExist(@TempDir final Path directory)
      throws IOException {
    // given
    final var existing = Files.createDirectories(directory.resolve("jobs"));
    final var jobs = new StoreScope(null, "/etc/camunda/jobs/", null, null, existing);
    final var config =
        new StoreScope(null, "/srv/config/", null, null, directory.resolve("missing"));

    // when
    final var result = jobs.overlaps(config);

    // then
    assertThat(result).isFalse();
  }

  @Test
  void shouldNotOverlapWhenTwoDirectoriesAreApartAtEveryPath(@TempDir final Path directory)
      throws IOException {
    // given
    final var jobs = Files.createDirectories(directory.resolve("jobs"));
    final var config = Files.createDirectories(directory.resolve("config"));
    final var first = new StoreScope(null, "/etc/camunda/jobs/", null, null, jobs);
    final var second = new StoreScope(null, "/etc/camunda/config-secrets/", null, null, config);

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isFalse();
  }

  @ParameterizedTest
  @CsvSource({
    "my-project, 123456789012, true",
    "123456789012, 210987654321, true",
    "my-project, other-project, false"
  })
  void shouldTreatAGcpProjectNumberAsPossiblyAnyProject(
      final String firstProject, final String secondProject, final boolean overlaps) {
    // given
    final var first = StoreScope.of(gcp(firstProject, null));
    final var second = StoreScope.of(gcp(secondProject, "camunda-internal-"));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isEqualTo(overlaps);
  }

  @Test
  void shouldTreatABlankAwsRegionAsAnyRegion() {
    // given
    final var first = StoreScope.of(aws("camunda/", null, " "));
    final var second = StoreScope.of(aws("camunda/internal/", null, "eu-west-1"));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isTrue();
  }

  @ParameterizedTest
  @CsvSource(
      nullValues = "-",
      value = {
        "arn:aws:secretsmanager:eu-west-1:123456789012:secret:camunda/, -, camunda/internal/, -,"
            + " true",
        "-, arn:aws:secretsmanager:eu-west-1:123456789012:secret:camunda/config, camunda/, -, true",
        "arn:aws:secretsmanager:eu-west-1:123456789012:secret:camunda/jobs/, -, camunda/config/, -,"
            + " false",
        "-, arn:aws:secretsmanager:eu-west-1:123456789012:secret:app-config-AbCdEf, -, app-config,"
            + " true",
        "-, arn:aws:secretsmanager:eu-west-1:123456789012:secret:app-config-AbCdEf, -, app-jobs,"
            + " false",
        "arn:aws:secretsmanager:eu-west-1:123456789012:secret:, app-config-AbCdEf, -, app-config,"
            + " true",
        "arn:aws:secretsmanager:eu-west-1:123456789012:secret:app-config-, -, -, app-config, true",
        "arn:aws:secretsmanager:eu-west-1:123456789012:secret:app-config-, -, -, app-jobs, false"
      })
  void shouldCompareAnAwsArnAsTheSecretNameItHolds(
      final String firstPrefix,
      final String firstContainer,
      final String secondPrefix,
      final String secondContainer,
      final boolean overlaps) {
    // given
    final var first = StoreScope.of(aws(firstPrefix, firstContainer, null));
    final var second = StoreScope.of(aws(secondPrefix, secondContainer, null));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isEqualTo(overlaps);
  }

  @Test
  void shouldTreatABlankAwsPathPrefixAsNoPrefix() {
    // given
    final var first = StoreScope.of(aws(" ", null, null));
    final var second = StoreScope.of(aws("camunda/internal/", null, null));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isTrue();
  }

  @ParameterizedTest
  @CsvSource({
    "https://vault.vault.azure.net, https://Vault.vault.azure.net/, true",
    "https://vault.vault.azure.net, https://vault.vault.azure.net:443, true",
    "https://vault.vault.azure.net, https://vault.vault.azure.net:8443, false",
    "https://vault.vault.azure.net, https://other.vault.azure.net, false"
  })
  void shouldTellAzureVaultsApartByHostAndPort(
      final String firstUrl, final String secondUrl, final boolean overlaps) {
    // given
    final var first = StoreScope.of(azure(firstUrl, "camunda-"));
    final var second = StoreScope.of(azure(secondUrl, "camunda-internal-"));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isEqualTo(overlaps);
  }

  @Test
  void shouldCompareAzureSecretNamesIgnoringCase() {
    // given
    final var first = StoreScope.of(azure("https://vault.vault.azure.net", "Camunda-"));
    final var second = StoreScope.of(azure("https://vault.vault.azure.net", "camunda-internal-"));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isTrue();
  }

  @ParameterizedTest
  @CsvSource({
    "APP_SECRET_, app_secret_config_, true",
    "APP_SECRET_CONFIG_, APP_SECRET_, true",
    "JOB_SECRET_, CONFIG_SECRET_, false"
  })
  void shouldCompareEnvironmentPrefixesIgnoringCase(
      final String firstPrefix, final String secondPrefix, final boolean overlaps) {
    // given
    final var first = StoreScope.of(env(firstPrefix));
    final var second = StoreScope.of(env(secondPrefix));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isEqualTo(overlaps);
  }

  private static AwsSecretsManagerStore aws(
      final String prefix, final String container, final String region) {
    final var store = new AwsSecretsManagerStore();
    store.setPathPrefix(prefix);
    store.setContainerSecretId(container);
    store.setRegion(region);
    return store;
  }

  private static AzureKeyVaultStore azure(final String vaultUrl, final String prefix) {
    final var store = new AzureKeyVaultStore();
    store.setVaultUrl(vaultUrl);
    store.setPathPrefix(prefix);
    return store;
  }

  private static GcpSecretManagerStore gcp(final String projectId, final String prefix) {
    final var store = new GcpSecretManagerStore();
    store.setProjectId(projectId);
    store.setPathPrefix(prefix);
    return store;
  }

  private static FileStore file(final String path) {
    final var store = new FileStore();
    store.setPath(path);
    return store;
  }

  private static EnvStore env(final String prefix) {
    final var store = new EnvStore();
    store.setPrefix(prefix);
    return store;
  }

  @ParameterizedTest
  @CsvSource(
      nullValues = "-",
      value = {
        // same server, namespace and mount: nested prefixes overlap
        "https://vault.example.com:8200, -, secret, camunda/, https://vault.example.com:8200, -, secret, camunda/internal/, true",
        // case of the host and an explicit default port don't make two servers
        "https://Vault.example.com, -, secret, camunda/, https://vault.example.com:443, -, secret, camunda/, true",
        "https://vault.example.com:8200, -, secret, camunda/, https://other.example.com:8200, -, secret, camunda/, false",
        // a reverse proxy can route paths of one host to different Vaults
        "https://proxy.example.com/team-a, -, secret, camunda/, https://proxy.example.com/team-b, -, secret, camunda/, false",
        "https://proxy.example.com/team-a, -, secret, camunda/, https://proxy.example.com/team-a/, -, secret, camunda/, true",
        "https://proxy.example.com/team-a, -, secret, camunda/, https://proxy.example.com, -, secret, camunda/, false",
        "https://vault.example.com:8200, team-a, secret, camunda/, https://vault.example.com:8200, team-b, secret, camunda/, false",
        "https://vault.example.com:8200, -, secret, camunda/, https://vault.example.com:8200, -, kv, camunda/, false",
        "https://vault.example.com:8200, -, secret, jobs/, https://vault.example.com:8200, -, secret, config/, false",
        // Vault paths are case-sensitive
        "https://vault.example.com:8200, -, secret, Camunda/, https://vault.example.com:8200, -, secret, camunda/, false",
        // Vault also accepts a namespace in the request path: namespace team + mount kv is mount
        // team/kv
        "https://vault.example.com:8200, team, kv, camunda/, https://vault.example.com:8200, -, team/kv, camunda/, true",
        "https://vault.example.com:8200, team/a, kv, camunda/, https://vault.example.com:8200, team, a/kv, camunda/, true",
        "https://vault.example.com:8200, team, kv, camunda/, https://vault.example.com:8200, -, kv, camunda/, false",
        // only the port tells two listeners apart, not the scheme
        "http://vault.example.com:8200, -, secret, camunda/, https://vault.example.com:8200, -, secret, camunda/, true",
        // a trailing dot on the host and the spelling of an IPv6 address name the same server
        "https://vault.example.com., -, secret, camunda/, https://vault.example.com, -, secret, camunda/, true",
        "https://[::1]:8200, -, secret, camunda/, https://[0:0:0:0:0:0:0:1]:8200, -, secret, camunda/, true",
        // another port may serve the same data, but that can't be known without asking: a limit
        "https://vault.example.com, -, secret, camunda/, https://vault.example.com:8200, -, secret, camunda/, false"
      })
  void shouldTellHashiCorpVaultStoresApartByServerNamespaceMountAndPath(
      final String firstAddress,
      final String firstNamespace,
      final String firstMount,
      final String firstPrefix,
      final String secondAddress,
      final String secondNamespace,
      final String secondMount,
      final String secondPrefix,
      final boolean overlaps) {
    // given
    final var first =
        StoreScope.of(hashicorpVault(firstAddress, firstNamespace, firstMount, firstPrefix));
    final var second =
        StoreScope.of(hashicorpVault(secondAddress, secondNamespace, secondMount, secondPrefix));

    // when
    final var result = first.overlaps(second);

    // then
    assertThat(result).isEqualTo(overlaps);
  }

  @ParameterizedTest
  @CsvSource({
    // a KV version 2 store reads below data/, which a version 1 store on the mount can name
    "1, kv, data/config/, 2, kv, config/, true",
    "1, kv, config/, 2, kv, config/, false",
    // metadata/ holds names and versions, no secret value
    "1, kv, metadata/config/, 2, kv, config/, false",
    "1, kv, config/, 1, kv, jobs/, false",
    "1, kv, config/, 1, kv, config/internal/, true",
    "2, kv, config/, 2, kv, config/internal/, true",
    // an empty prefix reads the whole mount
    "1, kv, '', 2, kv, config/, true",
    "2, kv, '', 2, kv, config/, true",
    // a secret's path is the prefix followed by its name, so prefix job reaches jobs/x
    "2, kv, job, 2, kv, jobs/x/, true",
    "2, kv, jobs/, 2, kv, jobsx/, false",
    // version 1 asks for mount/prefix as one path, so mount kv + prefix a/ is mount kv/a, and Vault
    // routes a path to the longest mount it starts with, so a nested mount is reachable
    "1, kv, a/b, 1, kv/a, b, true",
    "1, kv, '', 1, kv/config, '', true",
    "1, kv, jobs/, 1, kv/config, config/, false",
    "1, kv, config/data/, 2, kv/config, '', true",
    // version 2 puts data/ right after the mount, so the same spellings ask for other paths
    "2, kv, a/b, 2, kv/a, b, false",
    "2, kv, '', 2, kv/config, '', false",
    // a mount whose name merely starts with the other one's is apart
    "1, kv, '', 1, kv2, '', false"
  })
  void shouldCompareTheHashiCorpVaultPathThatVaultIsAskedFor(
      final int firstKvVersion,
      final String firstMount,
      final String firstPrefix,
      final int secondKvVersion,
      final String secondMount,
      final String secondPrefix,
      final boolean overlaps) {
    // given
    final var first = hashicorpVault("https://vault.example.com", null, firstMount, firstPrefix);
    first.setKvVersion(firstKvVersion);
    final var second = hashicorpVault("https://vault.example.com", null, secondMount, secondPrefix);
    second.setKvVersion(secondKvVersion);

    // when
    final var result = StoreScope.of(first).overlaps(StoreScope.of(second));

    // then
    assertThat(result).isEqualTo(overlaps);
  }

  @Test
  void shouldOverlapWhenAKvVersion1StoreReadsAKvVersion2Container() {
    // given
    final var container = hashicorpVault("https://vault.example.com", null, "kv", "config/");
    container.setContainerPath("all-secrets");
    final var version1 = hashicorpVault("https://vault.example.com", null, "kv", "data/config/");
    version1.setKvVersion(1);

    // when
    final var result = StoreScope.of(container).overlaps(StoreScope.of(version1));

    // then
    assertThat(result).isTrue();
  }

  @Test
  void shouldOverlapWhenAHashiCorpVaultContainerLiesBelowTheOthersPrefix() {
    // given
    final var container = hashicorpVault("https://vault.example.com", null, "secret", "camunda/");
    container.setContainerPath("all-secrets");
    final var prefix = hashicorpVault("https://vault.example.com", null, "secret", "camunda/");

    // when
    final var result = StoreScope.of(container).overlaps(StoreScope.of(prefix));

    // then
    assertThat(result).isTrue();
  }

  @Test
  void shouldNotOverlapWhenAHashiCorpVaultContainerLiesOutsideTheOthersPrefix() {
    // given
    final var container = hashicorpVault("https://vault.example.com", null, "secret", "camunda/");
    container.setContainerPath("all-secrets");
    final var prefix = hashicorpVault("https://vault.example.com", null, "secret", "jobs/");

    // when
    final var result = StoreScope.of(container).overlaps(StoreScope.of(prefix));

    // then
    assertThat(result).isFalse();
  }

  private static HashiCorpVaultStore hashicorpVault(
      final String address,
      final @org.jspecify.annotations.Nullable String namespace,
      final String mount,
      final String pathPrefix) {
    final var store = new HashiCorpVaultStore();
    store.setAddress(address);
    store.setNamespace(namespace);
    store.setMount(mount);
    store.setPathPrefix(pathPrefix);
    return store;
  }
}
