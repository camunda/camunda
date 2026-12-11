/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.connect.transport;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.headRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.Endpoint;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.camunda.search.connect.configuration.ConnectConfiguration;
import io.camunda.search.connect.es.ElasticsearchConnector;
import io.camunda.search.connect.os.OpensearchConnector;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.opensearch.client.transport.OpenSearchTransport;

class ForwardingTransportTest {

  @RegisterExtension
  static WireMockExtension server =
      WireMockExtension.newInstance()
          .options(WireMockConfiguration.wireMockConfig().dynamicPort())
          .build();

  private final ReplacingTransports transports = new ReplacingTransports();
  private final ConnectConfiguration configuration = new ConnectConfiguration();
  private final List<Closeable> clientTransports = new ArrayList<>();

  @BeforeEach
  void setUp() {
    server.stubFor(
        head(urlEqualTo("/index"))
            .willReturn(ok().withHeader("X-Elastic-Product", "Elasticsearch")));
    configuration.setUrl(server.getRuntimeInfo().getHttpBaseUrl());
    configuration.setUsername("old");
    configuration.setPassword("old-password");
    configuration.replaceableTransports(transports);
  }

  @AfterEach
  void tearDown() throws IOException {
    for (final var transport : clientTransports) {
      transport.close();
    }
  }

  @Test
  void shouldSendElasticsearchRequestsWithTheCredentialsOfTheCurrentTransport() throws Exception {
    // given
    final var client = new ElasticsearchConnector(configuration).createClient();
    clientTransports.add(client._transport());
    client.indices().exists(request -> request.index("index"));

    // when
    transports.replace(new Credentials("new", "new-password"));
    client.indices().exists(request -> request.index("index"));

    // then
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index"))
            .withHeader("Authorization", equalTo(basic("old", "old-password"))));
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index"))
            .withHeader("Authorization", equalTo(basic("new", "new-password"))));
    assertThat(transports.closed).hasSize(1);
  }

  @Test
  void shouldSendOpenSearchRequestsWithTheCredentialsOfTheCurrentTransport() throws Exception {
    // given
    configuration.setType("opensearch");
    final var client = new OpensearchConnector(configuration).createClient();
    clientTransports.add(client._transport());
    client.indices().exists(request -> request.index("index"));

    // when
    transports.replace(new Credentials("new", "new-password"));
    client.indices().exists(request -> request.index("index"));

    // then
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index"))
            .withHeader("Authorization", equalTo(basic("old", "old-password"))));
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index"))
            .withHeader("Authorization", equalTo(basic("new", "new-password"))));
  }

  @Test
  void shouldCloseTheTransportsWhenTheClientClosesItsTransport() throws Exception {
    // given
    final var client = new ElasticsearchConnector(configuration).createClient();

    // when
    client._transport().close();

    // then
    assertThat(transports.leasesClosed).isTrue();
    assertThat(transports.closed).hasSize(1);
  }

  @Test
  void shouldCancelTheRequestWhenItsResponseIsCancelled() {
    // given
    final var request = new CompletableFuture<Object>();
    final var transport = mock(ElasticsearchTransport.class);
    when(transport.performRequestAsync(any(), any(), any())).thenReturn(request);
    final var leases = new CountingLeases<>(transport);
    final var forwarding = new ForwardingElasticsearchTransport(leases);

    // when
    forwarding.performRequestAsync(new Object(), mock(Endpoint.class), null).cancel(true);

    // then
    assertThat(request).isCancelled();
    assertThat(leases.open).hasValue(0);
  }

  @Test
  void shouldKeepTheLeaseUntilAnAsyncRequestCompletes() {
    // given
    final var request = new CompletableFuture<Object>();
    final var transport = mock(OpenSearchTransport.class);
    when(transport.performRequestAsync(any(), any(), any())).thenReturn(request);
    final var leases = new CountingLeases<>(transport);
    final var forwarding = new ForwardingOpenSearchTransport(leases);
    forwarding.performRequestAsync(
        new Object(), mock(org.opensearch.client.transport.Endpoint.class), null);
    assertThat(leases.open).hasValue(1);

    // when
    request.complete("response");

    // then
    assertThat(leases.open).hasValue(0);
  }

  private static String basic(final String username, final String password) {
    return "Basic "
        + Base64.getEncoder()
            .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
  }

  /** Hands out one transport at a time, and builds a new one with the factory on a replace. */
  private static final class ReplacingTransports implements ReplaceableTransports {

    private final List<Closeable> closed = new ArrayList<>();
    private Function<Credentials, ? extends Closeable> factory;
    private volatile Closeable current;
    private boolean leasesClosed;

    @Override
    public <T extends Closeable> TransportLeases<T> leases(
        final Credentials credentials, final Function<Credentials, T> factory) {
      assertThat(credentials).isEqualTo(new Credentials("old", "old-password"));
      this.factory = factory;
      current = factory.apply(credentials);
      return new TransportLeases<>() {
        @Override
        @SuppressWarnings("unchecked")
        public Lease<T> acquire() {
          final var transport = (T) current;
          return new Lease<>() {
            @Override
            public T transport() {
              return transport;
            }

            @Override
            public void close() {}
          };
        }

        @Override
        public void close() {
          leasesClosed = true;
          closeTransport(current);
        }
      };
    }

    private void replace(final Credentials credentials) {
      final var old = current;
      current = factory.apply(credentials);
      closeTransport(old);
    }

    private void closeTransport(final Closeable transport) {
      try {
        transport.close();
        closed.add(transport);
      } catch (final IOException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  /** Hands out one transport, and counts the leases on it that are open. */
  private static final class CountingLeases<T> implements TransportLeases<T> {

    private final T transport;
    private final AtomicInteger open = new AtomicInteger();

    private CountingLeases(final T transport) {
      this.transport = transport;
    }

    @Override
    public Lease<T> acquire() {
      open.incrementAndGet();
      final var closed = new AtomicBoolean();
      return new Lease<>() {
        @Override
        public T transport() {
          return transport;
        }

        @Override
        public void close() {
          if (closed.compareAndSet(false, true)) {
            open.decrementAndGet();
          }
        }
      };
    }

    @Override
    public void close() {}
  }
}
