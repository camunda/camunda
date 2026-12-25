/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.netty.NettyAsyncHttpClientBuilder;
import com.azure.core.util.Configuration;
import com.azure.core.util.Context;
import io.netty.handler.ssl.SslContextBuilder;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLException;
import reactor.core.publisher.Mono;

/**
 * The SDK's own Netty HTTP client, trusting only one test certificate, that sends every request
 * where {@link #route(HttpRequest)} says instead of to Azure.
 *
 * <p>The SDK's pipeline keeps Azure's host names, so its checks on them run as in production: Key
 * Vault's challenge policy, for example, accepts only a vault host under the challenge's resource
 * ({@code *.vault.azure.net}). A subclass refuses a host it does not serve with {@link
 * #notRouted(String)}, so no test ever reaches the internet.
 */
abstract class ReroutingHttpClient implements HttpClient {

  private final HttpClient netty;

  ReroutingHttpClient(final X509Certificate trusted) {
    try {
      final var sslContext = SslContextBuilder.forClient().trustManager(trusted).build();
      netty =
          new NettyAsyncHttpClientBuilder(
                  reactor.netty.http.client.HttpClient.create()
                      .secure(spec -> spec.sslContext(sslContext)))
              // no proxy from this machine's environment
              .configuration(Configuration.NONE)
              .build();
    } catch (final SSLException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The request to send instead, or a {@link #notRouted(String)} error thrown. */
  abstract HttpRequest route(HttpRequest request);

  @Override
  public final Mono<HttpResponse> send(final HttpRequest request) {
    return send(request, Context.NONE);
  }

  @Override
  public final Mono<HttpResponse> send(final HttpRequest request, final Context context) {
    return Mono.defer(() -> netty.send(route(request), context));
  }

  @Override
  public final HttpResponse sendSync(final HttpRequest request, final Context context) {
    return netty.sendSync(route(request), context);
  }

  /** An Error, not an Exception, as azure-core's RetryPolicy retries every Exception. */
  static AssertionError notRouted(final String host) {
    return new AssertionError("Not routed to a test server, refusing to connect: " + host);
  }

  /**
   * The URL with its scheme, host and port replaced by {@code target}, e.g. {@code https://h:1}.
   */
  static URL rewrite(final URL url, final String target) {
    try {
      final var path = url.getFile().isEmpty() ? "/" : url.getFile();
      return new URI(target + path).toURL();
    } catch (final URISyntaxException | MalformedURLException e) {
      throw new IllegalArgumentException(e);
    }
  }
}
