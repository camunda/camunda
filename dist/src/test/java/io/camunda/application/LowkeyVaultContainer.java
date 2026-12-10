/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.apache.hc.client5.http.classic.methods.HttpPut;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;

/**
 * <a href="https://github.com/nagyesta/lowkey-vault">Lowkey Vault</a>, a Key Vault emulator, set up
 * so that the Camunda image signs in to it and reads it as it would a real Key Vault: unchanged
 * code, with only the environment pointing it here.
 *
 * <ul>
 *   <li>The vault answers as {@link #VAULT_HOST}, a {@code *.vault.azure.net} name, on the Docker
 *       network, and its sign-in challenge names the resource {@code https://vault.azure.net}, so
 *       the Key Vault SDK's check that the vault belongs to that resource passes as in production.
 *   <li>Managed identity gets its token from Lowkey's IMDS endpoint, which {@link
 *       #configure(GenericContainer)} points the SDK at with {@code
 *       AZURE_POD_IDENTITY_AUTHORITY_HOST}. Lowkey accepts any token, so this proves the sign-in
 *       flow runs, not that a real identity is authorized.
 *   <li>Lowkey serves HTTPS with a certificate generated for this run, which only the Camunda
 *       container and this class trust.
 * </ul>
 *
 * <p>A copy of the store module's own Lowkey container, kept to what a Docker test needs: dist
 * would otherwise need that module's test jar. Both read the image, pinned by digest as it is a
 * community image, from {@code version.lowkey-vault.container} in {@code parent/pom.xml}.
 */
@NullMarked
final class LowkeyVaultContainer extends GenericContainer<LowkeyVaultContainer> {

  private static final String VAULT_HOST = "camunda-it.vault.azure.net";

  private static final String VERSIONS_FILE = "/dist-testcontainers.properties";
  private static final DockerImageName IMAGE = DockerImageName.parse(lowkeyVaultImage());

  private static final String NETWORK_ALIAS = "lowkey";
  private static final int HTTPS_PORT = 8443;
  private static final int HTTP_PORT = 8080;
  private static final String KEYSTORE = "/config/test-certificate.p12";
  private static final String TRUSTSTORE = "/tmp/lowkey-truststore.p12";
  private static final String API_VERSION = "7.4";
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final String keystorePassword = UUID.randomUUID().toString();
  private final String truststorePassword = UUID.randomUUID().toString();
  private final X509Certificate certificate;
  private final byte[] truststore;

  LowkeyVaultContainer(final Network network) {
    super(IMAGE);
    final var dockerHost = DockerClientFactory.instance().dockerHostIpAddress();
    final var keystore = generateKeystore(dockerHost);
    certificate = readCertificate(keystore);
    truststore = truststoreOf(certificate);
    final var aliases = new LinkedHashSet<>(List.of("localhost=" + VAULT_HOST));
    if (!"localhost".equals(dockerHost)) {
      aliases.add("localhost=" + dockerHost);
    }
    withNetwork(network)
        .withNetworkAliases(NETWORK_ALIAS, VAULT_HOST)
        .withCopyToContainer(Transferable.of(keystore), KEYSTORE)
        .withEnv(
            "LOWKEY_ARGS",
            String.join(
                " ",
                "--LOWKEY_VAULT_RELAXED_PORTS=true",
                "--LOWKEY_AUTH_RESOURCE=vault.azure.net",
                "--LOWKEY_VAULT_ALIASES=" + String.join(",", aliases),
                "--server.ssl.key-store=" + KEYSTORE,
                "--server.ssl.key-store-type=PKCS12",
                "--server.ssl.key-store-password=" + keystorePassword))
        .withExposedPorts(HTTPS_PORT, HTTP_PORT)
        .waitingFor(Wait.forHttp("/ping").forPort(HTTP_PORT).forStatusCode(200));
  }

  /** The vault URL as the Camunda container on the same network reaches it. */
  static String vaultUrl() {
    return "https://" + VAULT_HOST + ":" + HTTPS_PORT;
  }

  /**
   * Makes the Camunda container trust Lowkey's certificate and sign in through Lowkey's IMDS
   * endpoint. The trust store replaces the JVM's default one, so the container can no longer reach
   * any other HTTPS endpoint, real Azure included.
   */
  <T extends GenericContainer<?>> T configure(final T camunda) {
    camunda
        .withCopyToContainer(Transferable.of(truststore, 0644), TRUSTSTORE)
        .withEnv(
            "JAVA_TOOL_OPTIONS",
            String.join(
                " ",
                "-Djavax.net.ssl.trustStore=" + TRUSTSTORE,
                "-Djavax.net.ssl.trustStorePassword=" + truststorePassword,
                "-Djavax.net.ssl.trustStoreType=PKCS12"))
        .withEnv("AZURE_POD_IDENTITY_AUTHORITY_HOST", "http://" + NETWORK_ALIAS + ":" + HTTP_PORT);
    return camunda;
  }

  /**
   * Creates the secret in Lowkey's vault through its REST API, the same call the Azure CLI makes.
   *
   * @param enabled whether the secret is enabled
   * @param notBefore its activation date, or {@code null} for none
   * @param expires its expiry date, or {@code null} for none
   */
  void putSecret(
      final String name,
      final String value,
      final boolean enabled,
      final @Nullable Instant notBefore,
      final @Nullable Instant expires) {
    final Map<String, Object> attributes = new LinkedHashMap<>();
    attributes.put("enabled", enabled);
    if (notBefore != null) {
      attributes.put("nbf", notBefore.getEpochSecond());
    }
    if (expires != null) {
      attributes.put("exp", expires.getEpochSecond());
    }
    final var request =
        new HttpPut(
            "https://%s:%d/secrets/%s?api-version=%s"
                .formatted(getHost(), getMappedPort(HTTPS_PORT), name, API_VERSION));
    // Lowkey accepts any bearer token, but answers a request without one with a sign-in challenge
    request.setHeader("Authorization", "Bearer lowkey");
    try (final var client = httpClient()) {
      request.setEntity(
          new StringEntity(
              MAPPER.writeValueAsString(Map.of("value", value, "attributes", attributes)),
              ContentType.APPLICATION_JSON));
      client.execute(
          request,
          response -> {
            final var body = EntityUtils.toString(response.getEntity());
            if (response.getCode() != 200) {
              throw new IllegalStateException(
                  "Lowkey rejected secret '%s' with %d: %s"
                      .formatted(name, response.getCode(), body));
            }
            return body;
          });
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  void putSecret(final String name, final String value) {
    putSecret(name, value, true, null, null);
  }

  private CloseableHttpClient httpClient() {
    try {
      final var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      final var store = KeyStore.getInstance("PKCS12");
      store.load(null, null);
      store.setCertificateEntry("lowkey", certificate);
      trust.init(store);
      final var sslContext = SSLContext.getInstance("TLS");
      sslContext.init(null, trust.getTrustManagers(), null);
      return HttpClients.custom()
          .setConnectionManager(
              PoolingHttpClientConnectionManagerBuilder.create()
                  .setTlsSocketStrategy(new DefaultClientTlsStrategy(sslContext))
                  .build())
          .build();
    } catch (final GeneralSecurityException | IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * A self-signed certificate generated with the JDK's keytool, so no key is committed. It names
   * the vault host the Camunda container calls, and the Docker host this class calls.
   */
  private byte[] generateKeystore(final String dockerHost) {
    final var names = new LinkedHashSet<>(List.of("dns:" + VAULT_HOST, "dns:localhost"));
    names.add("ip:127.0.0.1");
    names.add((isIpAddress(dockerHost) ? "ip:" : "dns:") + dockerHost);
    try {
      final var directory = Files.createTempDirectory("lowkey-vault");
      final var keystore = directory.resolve("lowkey.p12");
      final var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
      final var process =
          new ProcessBuilder(
                  keytool,
                  "-genkeypair",
                  "-keyalg",
                  "RSA",
                  "-keysize",
                  "2048",
                  "-alias",
                  "lowkey",
                  "-dname",
                  "CN=" + VAULT_HOST,
                  "-ext",
                  "SAN=" + String.join(",", names),
                  "-validity",
                  "1",
                  "-storetype",
                  "PKCS12",
                  "-keystore",
                  keystore.toString(),
                  "-storepass",
                  keystorePassword)
              .redirectErrorStream(true)
              .start();
      final var output =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (process.waitFor() != 0) {
        throw new IllegalStateException("keytool failed: " + output);
      }
      final var bytes = Files.readAllBytes(keystore);
      Files.delete(keystore);
      Files.delete(directory);
      return bytes;
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private X509Certificate readCertificate(final byte[] keystore) {
    try (final InputStream in = new ByteArrayInputStream(keystore)) {
      final var store = KeyStore.getInstance("PKCS12");
      store.load(in, keystorePassword.toCharArray());
      return (X509Certificate) store.getCertificate("lowkey");
    } catch (final GeneralSecurityException | IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private byte[] truststoreOf(final X509Certificate trusted) {
    try (final var out = new ByteArrayOutputStream()) {
      final var store = KeyStore.getInstance("PKCS12");
      store.load(null, null);
      store.setCertificateEntry("lowkey", trusted);
      store.store(out, truststorePassword.toCharArray());
      return out.toByteArray();
    } catch (final GeneralSecurityException | IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static boolean isIpAddress(final String host) {
    return host.contains(":") || host.chars().allMatch(c -> c == '.' || Character.isDigit(c));
  }

  /**
   * Returns the pinned Lowkey image, which resource filtering writes into {@value #VERSIONS_FILE}
   * from the {@code version.lowkey-vault.container} property in {@code parent/pom.xml}.
   */
  private static String lowkeyVaultImage() {
    final Properties properties = new Properties();
    try (final InputStream in = LowkeyVaultContainer.class.getResourceAsStream(VERSIONS_FILE)) {
      if (in == null) {
        throw new IllegalStateException(VERSIONS_FILE + " is not on the classpath");
      }
      properties.load(in);
    } catch (final IOException e) {
      throw new UncheckedIOException("Failed to read " + VERSIONS_FILE, e);
    }

    final String image = properties.getProperty("lowkey-vault.image");
    if (image == null || image.contains("${")) {
      // unresolved placeholder: the sources were used without the build having filtered them
      throw new IllegalStateException(
          "lowkey-vault.image in " + VERSIONS_FILE + " is unresolved; run a build first");
    }
    return image;
  }
}
