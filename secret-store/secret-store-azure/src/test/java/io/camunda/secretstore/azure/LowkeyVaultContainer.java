/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.security.cert.X509Certificate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * Testcontainers wrapper around <a href="https://github.com/nagyesta/lowkey-vault">Lowkey
 * Vault</a>, a Key Vault emulator. Microsoft ships no Key Vault emulator, and the {@code
 * lowkey-vault-testcontainers} library would pull in its own client stack, so this is a plain
 * {@link GenericContainer}.
 *
 * <p>Configured to look like a real vault to the SDK:
 *
 * <ul>
 *   <li>its default vault answers as {@link #VAULT_HOST} too, so ids and paging links name that
 *       host, as Key Vault's do;
 *   <li>its sign-in challenge names the resource {@code https://vault.azure.net}, as Key Vault's
 *       does, so the SDK's check that the vault's host belongs to that resource passes unchanged.
 *       Lowkey's docs advise against setting it, as a client then signs in for real Key Vault; the
 *       test's HTTP client can only reach Lowkey, and its managed identity endpoint, so the SDK's
 *       production check is worth more here than Lowkey's default;
 *   <li>its relaxed port matching ignores the port, so a request on the mapped port still reaches
 *       the vault;
 *   <li>it serves HTTPS with a {@link TestCertificate} that also names the Docker host, so TLS
 *       hostname verification passes on a remote Docker host too, which Lowkey's own certificate
 *       does not name.
 * </ul>
 *
 * <p>The image is a third-party community image, so it is pinned by immutable {@code @sha256}
 * digest rather than a floating tag. The {@code -ubi10-minimal} variant is used as it is published
 * for both amd64 and arm64, while the plain version tag is amd64 only. When bumping the emulator
 * version, update the digest and the tag in the comment below together.
 */
final class LowkeyVaultContainer extends GenericContainer<LowkeyVaultContainer> {

  static final String VAULT_HOST = "camunda-it" + RoutedHttpClient.VAULT_DOMAIN;

  // nagyesta/lowkey-vault:7.4.30-ubi10-minimal (multi-arch index digest)
  private static final DockerImageName IMAGE =
      DockerImageName.parse(
          "nagyesta/lowkey-vault"
              + "@sha256:360f25173aaa0da6bb2417a69a107af1a733c5bb6c67f9b74f3fda65331f0240");

  /** Vault and management API, over HTTPS. */
  private static final int HTTPS_PORT = 8443;

  /** Health check and managed identity token endpoint, over HTTP. */
  private static final int HTTP_PORT = 8080;

  private static final String KEYSTORE = "/config/test-certificate.p12";

  private final X509Certificate certificate;

  LowkeyVaultContainer() {
    super(IMAGE);
    final var generated = generateCertificate();
    certificate = generated.certificate();
    withCopyToContainer(Transferable.of(readAndDelete(generated)), KEYSTORE)
        .withEnv(
            "LOWKEY_ARGS",
            String.join(
                " ",
                "--LOWKEY_VAULT_RELAXED_PORTS=true",
                "--LOWKEY_AUTH_RESOURCE=vault.azure.net",
                "--LOWKEY_VAULT_ALIASES=localhost=" + VAULT_HOST,
                "--server.ssl.key-store=" + KEYSTORE,
                "--server.ssl.key-store-type=PKCS12",
                "--server.ssl.key-store-password=" + generated.password()))
        .withExposedPorts(HTTPS_PORT, HTTP_PORT)
        .waitingFor(Wait.forHttp("/ping").forPort(HTTP_PORT).forStatusCode(200));
  }

  int httpsPort() {
    return getMappedPort(HTTPS_PORT);
  }

  int httpPort() {
    return getMappedPort(HTTP_PORT);
  }

  /** The certificate Lowkey serves HTTPS with. */
  X509Certificate certificate() {
    return certificate;
  }

  private static TestCertificate generateCertificate() {
    try {
      final var directory = Files.createTempDirectory("lowkey-vault");
      return TestCertificate.generate(
          directory, DockerClientFactory.instance().dockerHostIpAddress());
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static byte[] readAndDelete(final TestCertificate generated) {
    try {
      final var keystore = Files.readAllBytes(generated.keystore());
      Files.delete(generated.keystore());
      Files.delete(generated.keystore().getParent());
      return keystore;
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
