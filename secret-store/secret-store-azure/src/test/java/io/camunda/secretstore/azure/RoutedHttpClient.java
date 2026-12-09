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
import java.security.cert.X509Certificate;

/**
 * Sends every request to Azure to the {@link MockAzure} endpoints instead, trusting only the {@link
 * TestCertificate}.
 *
 * <p>On the wire, requests go to {@code localhost}, so the Host header, SNI and hostname
 * verification use it. The original host travels in {@link #ORIGINAL_HOST}, for the mocks to match
 * on.
 */
final class RoutedHttpClient extends ReroutingHttpClient {

  static final String ORIGINAL_HOST = "X-Test-Original-Host";
  static final String VAULT_DOMAIN = ".vault.azure.net";

  /**
   * Not the SDK's default authority ({@code login.microsoftonline.com}), so a token request
   * reaching it proves the store's {@code authority-host} setting is used.
   */
  static final String AUTHORITY_HOST = "login.microsoftonline.us";

  static final String IMDS_HOST = "169.254.169.254";

  private final int httpsPort;
  private final int httpPort;

  RoutedHttpClient(final X509Certificate trusted, final int httpsPort, final int httpPort) {
    super(trusted);
    this.httpsPort = httpsPort;
    this.httpPort = httpPort;
  }

  @Override
  HttpRequest route(final HttpRequest request) {
    final var url = request.getUrl();
    final var host = url.getHost();
    final String target;
    if (host.endsWith(VAULT_DOMAIN) || host.equals(AUTHORITY_HOST)) {
      target = "https://localhost:" + httpsPort;
    } else if (host.equals(IMDS_HOST)) {
      target = "http://localhost:" + httpPort;
    } else {
      throw notRouted(host);
    }
    return request
        .copy()
        .setUrl(rewrite(url, target))
        .setHeader(HttpHeaderName.fromString(ORIGINAL_HOST), host);
  }
}
