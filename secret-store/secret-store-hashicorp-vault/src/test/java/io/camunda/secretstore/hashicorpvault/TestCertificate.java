/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.UUID;

/**
 * A self-signed certificate for {@code localhost} and {@code 127.0.0.1}, generated with the JDK's
 * keytool, so tests need no checked-in key material.
 */
record TestCertificate(Path keystore, String password, X509Certificate certificate) {

  private static final String ALIAS = "stub-vault";

  static TestCertificate generate(final Path directory) throws IOException, InterruptedException {
    final var keystore = directory.resolve(UUID.randomUUID() + ".p12");
    final var password = UUID.randomUUID().toString();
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
                ALIAS,
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=dns:localhost,ip:127.0.0.1",
                "-validity",
                "1",
                "-storetype",
                "PKCS12",
                "-keystore",
                keystore.toString(),
                "-storepass",
                password)
            .redirectErrorStream(true)
            .start();
    final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    if (process.waitFor() != 0) {
      throw new IllegalStateException("keytool failed: " + output);
    }
    return new TestCertificate(keystore, password, readCertificate(keystore, password));
  }

  /** Writes this certificate as a PEM bundle and returns its path. */
  Path writePem(final Path directory) throws IOException {
    final String pem;
    try {
      pem =
          "-----BEGIN CERTIFICATE-----\n"
              + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                  .encodeToString(certificate.getEncoded())
              + "\n-----END CERTIFICATE-----\n";
    } catch (final GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
    return Files.writeString(directory.resolve(UUID.randomUUID() + ".pem"), pem);
  }

  private static X509Certificate readCertificate(final Path keystore, final String password)
      throws IOException {
    try (final InputStream in = Files.newInputStream(keystore)) {
      final var store = KeyStore.getInstance("PKCS12");
      store.load(in, password.toCharArray());
      return (X509Certificate) store.getCertificate(ALIAS);
    } catch (final GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
