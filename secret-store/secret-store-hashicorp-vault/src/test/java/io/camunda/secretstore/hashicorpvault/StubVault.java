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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.jspecify.annotations.Nullable;

/**
 * A local HTTP(S) server standing in for HashiCorp Vault: it records every request and answers each
 * with a fixed status and body, or the next queued one (globally, or for a path or token), or never
 * answers at all.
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
  private final Map<String, Answer> routes = new ConcurrentHashMap<>();
  private final Map<String, Answer> exactRoutes = new ConcurrentHashMap<>();
  private final Map<String, Answer> tokens = new ConcurrentHashMap<>();
  private final Map<String, Duration> pathDelays = new ConcurrentHashMap<>();
  private final Map<String, Answer> lookups = new ConcurrentHashMap<>();
  private final Map<String, String> contentTypes = new ConcurrentHashMap<>();
  private final ConcurrentLinkedQueue<Answer> queued = new ConcurrentLinkedQueue<>();
  private final Map<String, ConcurrentLinkedQueue<Answer>> queuedByPath = new ConcurrentHashMap<>();
  private volatile boolean hanging;
  private volatile boolean stallingBody;
  private volatile Duration delay = Duration.ZERO;
  private volatile @Nullable String location;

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

  /**
   * Answers requests whose path starts with {@code pathPrefix} with {@code status} and {@code
   * body}.
   */
  StubVault answering(final String pathPrefix, final int status, final String body) {
    routes.put(pathPrefix, new Answer(status, body));
    return this;
  }

  /**
   * Answers requests whose path is exactly {@code rawPath} with {@code status} and {@code body}.
   * Unlike {@link #answering(String, int, String)}, another path that merely starts with it is not
   * answered, so an entry {@code a} and an entry {@code a.b} can be told apart. Used before the
   * routes by prefix, after queued, per-token and lookup answers.
   */
  StubVault answeringExactly(final String rawPath, final int status, final String body) {
    exactRoutes.put(rawPath, new Answer(status, body));
    return this;
  }

  /**
   * Answers requests that carry {@code token} with {@code status} and {@code body}, as Vault does
   * for a revoked token; other requests, those to {@code /v1/auth/} included, are answered as
   * before. Queued answers still come first.
   */
  StubVault answeringForToken(final String token, final int status, final String body) {
    tokens.put(token, new Answer(status, body));
    return this;
  }

  /**
   * Answers {@code auth/token/lookup-self} with {@code token} as Vault does: 200 with the token's
   * data, as an unlisted token is too, or {@code status} and an error body for a token Vault no
   * longer accepts, or for one whose policy lacks lookup-self.
   */
  StubVault answeringLookupFor(final String token, final int status) {
    lookups.put(
        token, status == 200 ? new Answer(200, lookupBody(token)) : new Answer(status, "{}"));
    return this;
  }

  /** Answers {@code auth/token/lookup-self} for {@code token} with {@code body}, status 200. */
  StubVault answeringLookupFor(final String token, final String body) {
    lookups.put(token, new Answer(200, body));
    return this;
  }

  /** Sends answers to requests whose path starts with {@code pathPrefix} with this type. */
  StubVault answeringWithContentType(final String pathPrefix, final String contentType) {
    contentTypes.put(pathPrefix, contentType);
    return this;
  }

  private static String lookupBody(final String token) {
    return "{\"data\":{\"id\":\"" + token + "\",\"ttl\":3600}}";
  }

  /** Waits this long before answering requests whose path starts with {@code pathPrefix}. */
  StubVault delayingAnswers(final String pathPrefix, final Duration delay) {
    pathDelays.put(pathPrefix, delay);
    return this;
  }

  /** Answers every request from now on with a redirect, which a client must not follow. */
  StubVault redirectingTo(final int status, final String location) {
    this.status = status;
    this.body = "";
    this.location = location;
    return this;
  }

  /**
   * Answers the next request whose path starts with {@code pathPrefix}, with {@code status} and
   * {@code body}: unlike {@link #answeringNextWith}, no request to another path can take it, so a
   * test that reads while it waits cannot steal a sign-in's answer. Used in order, after the
   * answers of {@link #answeringNextWith}.
   */
  StubVault answeringNextFor(final String pathPrefix, final int status, final String body) {
    queuedByPath
        .computeIfAbsent(pathPrefix, key -> new ConcurrentLinkedQueue<>())
        .add(new Answer(status, body));
    return this;
  }

  /**
   * Answers the next request, whatever its path, with {@code status} and {@code body}; queued
   * answers are used in order, before any other.
   */
  StubVault answeringNextWith(final int status, final String body) {
    queued.add(new Answer(status, body));
    return this;
  }

  /**
   * Sends the headers of every answer, then stalls instead of sending the body, until the stub is
   * closed: a call that only bounds waiting for headers never ends.
   */
  StubVault stallingBody() {
    stallingBody = true;
    return this;
  }

  /** Waits this long after receiving a request before answering it, as a slow Vault does. */
  StubVault delayingAnswers(final Duration delay) {
    this.delay = delay;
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
      final var requestBody =
          new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      requests.add(
          new Request(
              exchange.getRequestMethod(),
              exchange.getRequestURI().getRawPath(),
              exchange.getProtocol(),
              Map.copyOf(exchange.getRequestHeaders()),
              exchange.getRemoteAddress().getPort(),
              requestBody,
              System.nanoTime()));
      received.countDown();
      if (hanging) {
        released.await();
        return;
      }
      final var path = exchange.getRequestURI().getRawPath();
      TimeUnit.NANOSECONDS.sleep(delayFor(path).toNanos());
      final var answer = answerFor(path, exchange.getRequestHeaders().getFirst("X-Vault-Token"));
      final var bytes = answer.body().getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", contentTypeFor(path));
      final var redirect = location;
      if (redirect != null) {
        exchange.getResponseHeaders().add("Location", redirect);
      }
      exchange.sendResponseHeaders(answer.status(), bytes.length + (stallingBody ? 1 : 0));
      exchange.getResponseBody().write(bytes);
      exchange.getResponseBody().flush();
      if (stallingBody) {
        released.await();
      }
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private String contentTypeFor(final String rawPath) {
    return contentTypes.entrySet().stream()
        .filter(entry -> rawPath.startsWith(entry.getKey()))
        .map(Map.Entry::getValue)
        .findFirst()
        .orElse("application/json");
  }

  private Duration delayFor(final String rawPath) {
    return pathDelays.entrySet().stream()
        .filter(delayed -> rawPath.startsWith(delayed.getKey()))
        .map(Map.Entry::getValue)
        .findFirst()
        .orElse(delay);
  }

  private Answer answerFor(final String rawPath, final @Nullable String token) {
    final var next = queued.poll();
    if (next != null) {
      return next;
    }
    for (final var entry : queuedByPath.entrySet()) {
      if (rawPath.startsWith(entry.getKey())) {
        final var nextForPath = entry.getValue().poll();
        if (nextForPath != null) {
          return nextForPath;
        }
      }
    }
    if (rawPath.startsWith("/v1/auth/token/lookup-self")) {
      final var forLookup = token == null ? null : lookups.get(token);
      if (forLookup != null) {
        return forLookup;
      }
    }
    // reads only: a token that is refused for its reads is still renewed or looked up by Vault
    final var forToken =
        token == null || rawPath.startsWith("/v1/auth/") ? null : tokens.get(token);
    if (forToken != null) {
      return forToken;
    }
    final var exact = exactRoutes.get(rawPath);
    if (exact != null) {
      return exact;
    }
    return routes.entrySet().stream()
        .filter(route -> rawPath.startsWith(route.getKey()))
        .map(Map.Entry::getValue)
        .findFirst()
        .orElseGet(
            () ->
                rawPath.startsWith("/v1/auth/token/lookup-self") && status == 200 && token != null
                    ? new Answer(200, lookupBody(token))
                    : new Answer(status, body));
  }

  private static InetSocketAddress loopback() {
    return new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
  }

  /**
   * @param headers as the JDK server keeps them: names with the first letter upper case, the rest
   *     lower case
   * @param clientPort the port the request came from, the same for requests on one connection
   * @param body the request body
   * @param receivedAtNanos {@link System#nanoTime()} when the request arrived
   */
  record Request(
      String method,
      String rawPath,
      String protocol,
      Map<String, List<String>> headers,
      int clientPort,
      String body,
      long receivedAtNanos) {

    boolean hasHeader(final String name) {
      return headers.containsKey(name);
    }

    List<String> header(final String name) {
      return headers.getOrDefault(name, List.of());
    }
  }

  private record Answer(int status, String body) {}
}
