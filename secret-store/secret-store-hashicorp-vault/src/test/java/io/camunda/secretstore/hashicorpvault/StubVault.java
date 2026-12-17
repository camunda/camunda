/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * A local HTTP(S) server standing in for HashiCorp Vault: it records every request and answers each
 * with one fixed status and body, or never answers at all.
 */
final class StubVault implements AutoCloseable {

  /**
   * One body that every driver call this module makes can parse: a KV version 2 read, a list, and a
   * sign-in.
   */
  static final String OK_BODY =
      """
      {"data":{"data":{"value":"stored-value"},"metadata":{"version":1},"keys":["stored"]},
       "auth":{"client_token":"signed-in-token","lease_duration":60,"renewable":true,
       "policies":["default"]}}
      """;

  private final HttpServer server;
  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final CountDownLatch released = new CountDownLatch(1);
  private final CountDownLatch received = new CountDownLatch(1);
  private volatile int status = 200;
  private volatile String body = OK_BODY;
  private volatile boolean hanging;

  private StubVault(final HttpServer server) {
    this.server = server;
    server.createContext("/", this::handle);
    server.setExecutor(executor);
    server.start();
  }

  static StubVault http() throws IOException {
    return new StubVault(HttpServer.create(loopback(), 0));
  }

  /** Serves TLS with the given certificate, which names {@code localhost} and {@code 127.0.0.1}. */
  static StubVault https(final TestCertificate certificate)
      throws IOException, GeneralSecurityException {
    final var keyStore = KeyStore.getInstance("PKCS12");
    try (final InputStream in = Files.newInputStream(certificate.keystore())) {
      keyStore.load(in, certificate.password().toCharArray());
    }
    final var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keyManagers.init(keyStore, certificate.password().toCharArray());
    final var context = SSLContext.getInstance("TLS");
    context.init(keyManagers.getKeyManagers(), null, null);
    final var server = HttpsServer.create(loopback(), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(context));
    return new StubVault(server);
  }

  /** Answers every request from now on with {@code status} and {@code body}. */
  StubVault answering(final int status, final String body) {
    this.status = status;
    this.body = body;
    return this;
  }

  /** Never answers a request, until the stub is closed. */
  StubVault hanging() {
    hanging = true;
    return this;
  }

  String address(final String scheme) {
    return scheme + "://localhost:" + server.getAddress().getPort();
  }

  /**
   * Waits until the stub has received a request.
   *
   * @return whether one arrived within {@code timeout}
   */
  boolean awaitRequest(final Duration timeout) throws InterruptedException {
    return received.await(timeout.toNanos(), TimeUnit.NANOSECONDS);
  }

  List<Request> requests() {
    return List.copyOf(requests);
  }

  @Override
  public void close() {
    released.countDown();
    server.stop(0);
    executor.shutdownNow();
  }

  private void handle(final HttpExchange exchange) throws IOException {
    try (exchange) {
      exchange.getRequestBody().readAllBytes();
      requests.add(
          new Request(
              exchange.getRequestMethod(),
              exchange.getRequestURI().getRawPath(),
              exchange.getProtocol(),
              Map.copyOf(exchange.getRequestHeaders()),
              exchange.getRemoteAddress().getPort()));
      received.countDown();
      if (hanging) {
        released.await();
        return;
      }
      final var bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static InetSocketAddress loopback() {
    return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
  }

  /**
   * @param headers as the JDK server keeps them: names with the first letter upper case, the rest
   *     lower case
   * @param clientPort the port the request came from, the same for requests on one connection
   */
  record Request(
      String method,
      String rawPath,
      String protocol,
      Map<String, List<String>> headers,
      int clientPort) {

    boolean hasHeader(final String name) {
      return headers.containsKey(name);
    }

    List<String> header(final String name) {
      return headers.getOrDefault(name, List.of());
    }
  }
}
