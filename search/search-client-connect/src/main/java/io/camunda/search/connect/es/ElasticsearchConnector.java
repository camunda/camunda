/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.connect.es;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.search.connect.SearchClientConnectException;
import io.camunda.search.connect.configuration.ConnectConfiguration;
import io.camunda.search.connect.configuration.ProxyConfiguration;
import io.camunda.search.connect.configuration.SecurityConfiguration;
import io.camunda.search.connect.jackson.JacksonConfiguration;
import io.camunda.search.connect.plugin.PluginRepository;
import io.camunda.search.connect.transport.Credentials;
import io.camunda.search.connect.transport.ForwardingElasticsearchTransport;
import io.camunda.search.connect.util.SecurityUtil;
import io.camunda.zeebe.util.VisibleForTesting;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy;
import org.apache.hc.client5.http.ssl.NoopHostnameVerifier;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpRequestInterceptor;
import org.apache.hc.core5.reactor.IOReactorConfig;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ElasticsearchConnector {

  private static final Logger LOGGER = LoggerFactory.getLogger(ElasticsearchConnector.class);

  private static final String ES8_MEDIA_TYPE =
      "application/vnd.elasticsearch+json;compatible-with=8";
  private static final int DEFAULT_CONNECT_REQUEST_TIMEOUT_MILLIS = 180_000;
  private static final int DEFAULT_CONNECT_TIMEOUT_MILLIS = 5_000;
  private static final int DEFAULT_SOCKET_TIMEOUT_MILLIS = 30_000;

  private final ConnectConfiguration configuration;
  private final ObjectMapper objectMapper;
  private final PluginRepository pluginRepository;
  private final Integer ioThreadCount;
  private final Integer connectionRequestTimeoutMillis;
  private final HttpRequestInterceptor[] requestInterceptors;
  private final boolean warnOnMissingCredentials;

  public ElasticsearchConnector(final ConnectConfiguration configuration) {
    this(
        configuration,
        new JacksonConfiguration(configuration).createObjectMapper(),
        new PluginRepository());
  }

  public ElasticsearchConnector(
      final ConnectConfiguration configuration,
      final ObjectMapper objectMapper,
      final PluginRepository pluginRepository) {
    this(
        configuration,
        objectMapper,
        pluginRepository,
        null,
        DEFAULT_CONNECT_REQUEST_TIMEOUT_MILLIS,
        new HttpRequestInterceptor[0],
        true);
  }

  private ElasticsearchConnector(
      final ConnectConfiguration configuration,
      final ObjectMapper objectMapper,
      final PluginRepository pluginRepository,
      final Integer ioThreadCount,
      final Integer connectionRequestTimeoutMillis,
      final HttpRequestInterceptor[] requestInterceptors,
      final boolean warnOnMissingCredentials) {
    this.configuration = configuration;
    this.objectMapper = objectMapper;
    this.pluginRepository = pluginRepository;
    this.ioThreadCount = ioThreadCount;
    this.connectionRequestTimeoutMillis = connectionRequestTimeoutMillis;
    this.requestInterceptors = requestInterceptors;
    this.warnOnMissingCredentials = warnOnMissingCredentials;
  }

  public static Builder builder() {
    return new Builder();
  }

  /**
   * Creates a connector for an Elasticsearch 8 server. The client of this version sends {@code
   * compatible-with=9} in its media types, which an Elasticsearch 8 server rejects, so every
   * request asks for the version 8 REST API instead.
   */
  public static ElasticsearchConnector forElasticsearch8(final ConnectConfiguration configuration) {
    // The client puts its own version into these headers, so they are overwritten right before
    // the request is sent.
    return builder()
        .configuration(configuration)
        .requestInterceptors(
            (request, entity, context) -> {
              request.setHeader("Accept", ES8_MEDIA_TYPE);
              request.setHeader("Content-Type", ES8_MEDIA_TYPE);
            })
        .build();
  }

  public ElasticsearchClient createClient() {
    LOGGER.debug("Creating Elasticsearch Client ...");
    return new ElasticsearchClient(createTransport());
  }

  public ElasticsearchAsyncClient createAsyncClient() {
    LOGGER.debug("Creating async Elasticsearch Client ...");
    return new ElasticsearchAsyncClient(createTransport());
  }

  public ObjectMapper objectMapper() {
    return objectMapper;
  }

  private ElasticsearchTransport createTransport() {
    // Load plugins
    pluginRepository.load(configuration.getInterceptorPlugins());

    final var credentials =
        new Credentials(configuration.getUsername(), configuration.getPassword());
    final var replaceable = configuration.replaceableTransports();
    if (replaceable == null) {
      return createTransport(credentials);
    }
    return new ForwardingElasticsearchTransport(
        replaceable.leases(credentials, this::createTransport));
  }

  private ElasticsearchTransport createTransport(final Credentials credentials) {
    final var restClient = createRestClient(configuration, credentials);
    return new Rest5ClientTransport(restClient, new JacksonJsonpMapper(objectMapper));
  }

  private Rest5Client createRestClient(
      final ConnectConfiguration configuration, final Credentials credentials) {
    final var httpHosts = getHttpHosts(configuration);
    final var restClientBuilder = Rest5Client.builder(httpHosts);

    restClientBuilder.setConnectionConfigCallback(
        configCallback -> setConnectionTimeouts(configCallback, configuration));
    restClientBuilder.setRequestConfigCallback(
        configCallback -> setRequestTimeouts(configCallback));

    final var defaultHeaders = new ArrayList<Header>();
    // Credentials go out with every request instead of in answer to a 401 challenge. A server that
    // lets anonymous users through for some requests never challenges them, so those requests
    // would run as anonymous. The Elasticsearch 8 client sent credentials with every request, so
    // do the same.
    SecurityUtil.basicAuthorizationHeader(credentials.username(), credentials.password())
        .ifPresentOrElse(
            defaultHeaders::add,
            () -> {
              if (warnOnMissingCredentials) {
                LOGGER.warn(
                    "Username and/or password are empty. Basic authentication for elasticsearch is not used.");
              }
            });

    return restClientBuilder
        .setDefaultHeaders(defaultHeaders.toArray(Header[]::new))
        .setConnectionManagerCallback(
            connectionManagerBuilder ->
                configureConnectionManager(connectionManagerBuilder, configuration))
        .setHttpClientConfigCallback(
            httpClientBuilder ->
                configureHttpClient(httpClientBuilder, configuration, allInterceptors()))
        .build();
  }

  private HttpRequestInterceptor[] allInterceptors() {
    final var interceptors = new ArrayList<HttpRequestInterceptor>();
    interceptors.add(pluginRepository.asRequestInterceptor());
    interceptors.addAll(Arrays.asList(requestInterceptors));
    return interceptors.toArray(HttpRequestInterceptor[]::new);
  }

  @VisibleForTesting
  void configureConnectionManager(
      final PoolingAsyncClientConnectionManagerBuilder connectionManagerBuilder,
      final ConnectConfiguration configuration) {
    final var security = configuration.getSecurity();
    if (security != null && security.isEnabled()) {
      setupTlsStrategy(connectionManagerBuilder, security);
    }

    setupConnectionPool(connectionManagerBuilder, configuration);
  }

  @VisibleForTesting
  void configureHttpClient(
      final HttpAsyncClientBuilder httpAsyncClientBuilder,
      final ConnectConfiguration configuration,
      final HttpRequestInterceptor... interceptors) {
    httpAsyncClientBuilder.setIoReactorExceptionCallback(new IoReactorExceptionCallback());
    setupKeepAlive(httpAsyncClientBuilder);

    for (final HttpRequestInterceptor interceptor : interceptors) {
      httpAsyncClientBuilder.addRequestInterceptorLast(interceptor);
    }

    final var proxyConfig = configuration.getProxy();
    if (proxyConfig != null && proxyConfig.isEnabled()) {
      setupProxy(httpAsyncClientBuilder, proxyConfig);
      addPreemptiveProxyAuthInterceptor(httpAsyncClientBuilder, proxyConfig);
    }
  }

  private void setupTlsStrategy(
      final PoolingAsyncClientConnectionManagerBuilder connectionManagerBuilder,
      final SecurityConfiguration security) {
    try {
      final var tlsStrategyBuilder =
          ClientTlsStrategyBuilder.create()
              .setSslContext(SecurityUtil.getSSLContext(security, "elasticsearch-host"));
      if (!security.isVerifyHostname()) {
        // a custom verifier alone leaves the policy at BOTH, which still checks the hostname
        tlsStrategyBuilder
            .setHostVerificationPolicy(HostnameVerificationPolicy.CLIENT)
            .setHostnameVerifier(NoopHostnameVerifier.INSTANCE);
      }
      connectionManagerBuilder.setTlsStrategy(tlsStrategyBuilder.buildAsync());
    } catch (final Exception e) {
      LOGGER.error("Error in setting up SSLContext", e);
    }
  }

  private void setupConnectionPool(
      final PoolingAsyncClientConnectionManagerBuilder connectionManagerBuilder,
      final ConnectConfiguration elsConfig) {
    if (elsConfig.getMaxConnections() != null) {
      connectionManagerBuilder.setMaxConnTotal(elsConfig.getMaxConnections());
    }
    if (elsConfig.getMaxConnectionsPerRoute() != null) {
      connectionManagerBuilder.setMaxConnPerRoute(elsConfig.getMaxConnectionsPerRoute());
    }
  }

  /**
   * Enables TCP keepalive on the NIO sockets. Without it, a firewall or NAT device between this
   * client and Elasticsearch drops its connection tracking entry for an idle connection without
   * sending an RST or FIN, and the next request to reuse that pooled connection blocks until the
   * socket timeout expires. In HC5 it is active by default, but we keep it explicit in case the
   * default ever changes.
   */
  private void setupKeepAlive(final HttpAsyncClientBuilder httpAsyncClientBuilder) {
    final var ioReactorConfig = IOReactorConfig.custom().setSoKeepAlive(true);
    if (ioThreadCount != null) {
      ioReactorConfig.setIoThreadCount(ioThreadCount);
    }
    httpAsyncClientBuilder.setIOReactorConfig(ioReactorConfig.build());
  }

  @VisibleForTesting
  void setConnectionTimeouts(
      final ConnectionConfig.Builder builder, final ConnectConfiguration elsConfig) {
    final var socketTimeoutMillis =
        Optional.ofNullable(elsConfig.getSocketTimeout()).orElse(DEFAULT_SOCKET_TIMEOUT_MILLIS);
    builder.setSocketTimeout(Timeout.ofMilliseconds(socketTimeoutMillis));

    final var connectTimeoutMillis =
        Optional.ofNullable(elsConfig.getConnectTimeout()).orElse(DEFAULT_CONNECT_TIMEOUT_MILLIS);
    builder.setConnectTimeout(Timeout.ofMilliseconds(connectTimeoutMillis));
  }

  @VisibleForTesting
  void setRequestTimeouts(final RequestConfig.Builder builder) {
    // Rest5ClientBuilder set this to 30s, so we are aligning this with the OS client
    // default of 3 minutes, unless the caller asked for the HTTP client's own default (null)
    if (connectionRequestTimeoutMillis != null) {
      builder.setConnectionRequestTimeout(Timeout.ofMilliseconds(connectionRequestTimeoutMillis));
    }
  }

  private HttpHost getHttpHost(final ConnectConfiguration elsConfig) {
    try {
      return HttpHost.create(elsConfig.getUrl());
    } catch (final Exception e) {
      throw new SearchClientConnectException("Error in url: " + elsConfig.getUrl(), e);
    }
  }

  private HttpHost[] getHttpHosts(final ConnectConfiguration elsConfig) {
    final var urls = elsConfig.getUrls();
    if (urls != null && !urls.isEmpty()) {
      return urls.stream()
          .map(
              url -> {
                try {
                  return HttpHost.create(url);
                } catch (final Exception e) {
                  throw new SearchClientConnectException("Error in url: " + url, e);
                }
              })
          .toArray(HttpHost[]::new);
    }
    return new HttpHost[] {getHttpHost(elsConfig)};
  }

  private void setupProxy(
      final HttpAsyncClientBuilder httpAsyncClientBuilder, final ProxyConfiguration proxyConfig) {
    httpAsyncClientBuilder.setProxy(
        new HttpHost(
            proxyConfig.isSslEnabled() ? "https" : "http",
            proxyConfig.getHost(),
            proxyConfig.getPort()));
  }

  private void addPreemptiveProxyAuthInterceptor(
      final HttpAsyncClientBuilder httpAsyncClientBuilder, final ProxyConfiguration proxyConfig) {
    final String username = proxyConfig.getUsername();
    final String password = proxyConfig.getPassword();

    if (username == null || password == null || username.isEmpty() || password.isEmpty()) {
      return;
    }

    final String credentials = username + ":" + password;
    final String encodedCredentials =
        Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    final String proxyAuthHeaderValue = "Basic " + encodedCredentials;

    httpAsyncClientBuilder.addRequestInterceptorFirst(
        (request, entity, context) -> {
          if (!request.containsHeader("Proxy-Authorization")) {
            request.addHeader("Proxy-Authorization", proxyAuthHeaderValue);
          }
        });

    LOGGER.debug("Preemptive proxy authentication enabled for proxy");
  }

  /**
   * Builds a connector from a {@link ConnectConfiguration} plus the options that must not be bound
   * from user properties. Unset options behave exactly like the constructors of {@link
   * ElasticsearchConnector}.
   */
  public static final class Builder {
    private ConnectConfiguration configuration;
    private ObjectMapper objectMapper;
    private PluginRepository pluginRepository = new PluginRepository();
    private Integer ioThreadCount;
    private Integer connectionRequestTimeoutMillis = DEFAULT_CONNECT_REQUEST_TIMEOUT_MILLIS;
    private HttpRequestInterceptor[] requestInterceptors = new HttpRequestInterceptor[0];
    private boolean warnOnMissingCredentials = true;

    private Builder() {}

    public Builder configuration(final ConnectConfiguration configuration) {
      this.configuration = configuration;
      return this;
    }

    /** Defaults to the mapper derived from the configuration. */
    public Builder objectMapper(final ObjectMapper objectMapper) {
      this.objectMapper = objectMapper;
      return this;
    }

    public Builder pluginRepository(final PluginRepository pluginRepository) {
      this.pluginRepository = pluginRepository;
      return this;
    }

    /** Number of I/O threads of the HTTP client; by default the HTTP client's own default. */
    public Builder ioThreadCount(final int ioThreadCount) {
      this.ioThreadCount = ioThreadCount;
      return this;
    }

    /**
     * How long a request waits to lease a pooled connection. Defaults to 3 minutes; {@code null}
     * leaves the HTTP client's own default.
     */
    public Builder connectionRequestTimeoutMillis(final Integer connectionRequestTimeoutMillis) {
      this.connectionRequestTimeoutMillis = connectionRequestTimeoutMillis;
      return this;
    }

    /** Applied after the plugin interceptor, in the given order. */
    public Builder requestInterceptors(final HttpRequestInterceptor... requestInterceptors) {
      this.requestInterceptors = requestInterceptors;
      return this;
    }

    /** Whether to warn that basic authentication is not used when no credentials are set. */
    public Builder warnOnMissingCredentials(final boolean warnOnMissingCredentials) {
      this.warnOnMissingCredentials = warnOnMissingCredentials;
      return this;
    }

    public ElasticsearchConnector build() {
      Objects.requireNonNull(configuration, "configuration is required");
      return new ElasticsearchConnector(
          configuration,
          objectMapper != null
              ? objectMapper
              : new JacksonConfiguration(configuration).createObjectMapper(),
          pluginRepository,
          ioThreadCount,
          connectionRequestTimeoutMillis,
          requestInterceptors,
          warnOnMissingCredentials);
    }
  }
}
