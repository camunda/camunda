/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpRequest;
import java.net.URL;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The HTTP client the store reaches {@link LowkeyVaultContainer} through: requests to {@link
 * LowkeyVaultContainer#VAULT_HOST} go to its HTTPS port, keeping that host in the {@code Host}
 * header so Lowkey picks the vault by it as Key Vault would, and requests to IMDS go to its managed
 * identity token endpoint. It trusts only the container's certificate and refuses any other host,
 * so no test can reach real Azure.
 *
 * <p>It connects to the container's Testcontainers host, with TLS hostname verification on, and
 * records every vault request, so a test can assert how often the vault was asked.
 */
final class LowkeyHttpClient extends ReroutingHttpClient {

  private final String vault;
  private final String imds;
  private final List<URL> vaultRequests = new CopyOnWriteArrayList<>();

  LowkeyHttpClient(final LowkeyVaultContainer lowkey) {
    this(lowkey, "https://%s:%d".formatted(lowkey.getHost(), lowkey.httpsPort()));
  }

  /**
   * @param vault where vault requests go instead, e.g. {@code https://localhost:1}
   */
  LowkeyHttpClient(final LowkeyVaultContainer lowkey, final String vault) {
    super(lowkey.certificate());
    this.vault = vault;
    imds = "http://%s:%d".formatted(lowkey.getHost(), lowkey.httpPort());
  }

  /** The original URLs of every vault request so far, oldest first. */
  List<URL> vaultRequests() {
    return List.copyOf(vaultRequests);
  }

  @Override
  HttpRequest route(final HttpRequest request) {
    final var url = request.getUrl();
    final var host = url.getHost();
    if (host.equals(LowkeyVaultContainer.VAULT_HOST)) {
      vaultRequests.add(url);
      return request.copy().setUrl(rewrite(url, vault)).setHeader(HttpHeaderName.HOST, host);
    }
    if (host.equals(RoutedHttpClient.IMDS_HOST)) {
      return request.copy().setUrl(rewrite(url, imds));
    }
    throw notRouted(host);
  }
}
