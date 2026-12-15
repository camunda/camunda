/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;

import com.google.rpc.Code;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.security.api.context.OidcClaimsProvider;
import io.camunda.security.api.model.config.AuthenticationConfiguration;
import io.camunda.security.configuration.EngineSecurityConfig;
import io.camunda.service.UserServices;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.gateway.health.GatewayHealthManager;
import io.camunda.zeebe.gateway.health.Status;
import io.camunda.zeebe.gateway.health.impl.GatewayHealthManagerImpl;
import io.camunda.zeebe.gateway.impl.configuration.GatewayCfg;
import io.camunda.zeebe.gateway.impl.configuration.NetworkCfg;
import io.camunda.zeebe.gateway.impl.configuration.SecurityCfg;
import io.camunda.zeebe.gateway.impl.configuration.ThreadsCfg;
import io.camunda.zeebe.gateway.impl.job.ActivateJobsHandler;
import io.camunda.zeebe.gateway.impl.job.LongPollingActivateJobsHandler;
import io.camunda.zeebe.gateway.impl.job.RoundRobinActivateJobsHandler;
import io.camunda.zeebe.gateway.impl.job.TenantAwareActivateJobsHandler;
import io.camunda.zeebe.gateway.impl.stream.StreamJobsHandler;
import io.camunda.zeebe.gateway.interceptors.impl.AuthenticationHandler;
import io.camunda.zeebe.gateway.interceptors.impl.AuthenticationInterceptor;
import io.camunda.zeebe.gateway.interceptors.impl.AuthenticationMetrics;
import io.camunda.zeebe.gateway.interceptors.impl.ContextInjectingInterceptor;
import io.camunda.zeebe.gateway.interceptors.impl.DecoratedInterceptor;
import io.camunda.zeebe.gateway.interceptors.impl.InterceptorRepository;
import io.camunda.zeebe.gateway.interceptors.impl.PhysicalTenantHandlerFactory;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsDoc;
import io.camunda.zeebe.gateway.metrics.LongPollingMetricsFactory;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivateJobsResponse;
import io.camunda.zeebe.gateway.query.impl.QueryApiImpl;
import io.camunda.zeebe.gateway.validation.VariableNameLimits;
import io.camunda.zeebe.protocol.impl.stream.job.JobActivationProperties;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.transport.stream.api.ClientStreamer;
import io.camunda.zeebe.util.CloseableSilently;
import io.camunda.zeebe.util.TlsConfigUtil;
import io.camunda.zeebe.util.error.FatalErrorHandler;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.grpc.BindableService;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.StatusException;
import io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.StatusProto;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.grpc.MetricCollectingServerInterceptor;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcServerInterceptor;
import io.micrometer.observation.ObservationRegistry;
import io.netty.handler.ssl.SslContextBuilder;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinPool.ForkJoinWorkerThreadFactory;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;

public final class Gateway implements CloseableSilently {

  public static final Function<String, Exception> RESOURCE_EXHAUSTED_EXCEPTION_PROVIDER =
      msg -> grpcStatusException(Code.RESOURCE_EXHAUSTED_VALUE, msg);
  public static final Function<String, Throwable> REQUEST_CANCELED_EXCEPTION_PROVIDER =
      msg -> grpcStatusException(Code.CANCELLED_VALUE, msg);

  private static final Logger LOG = Loggers.GATEWAY_LOGGER;
  private static final Duration DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(30);

  private final GatewayCfg gatewayCfg;
  private final Map<String, EngineSecurityConfig> securityConfigurationsByPhysicalTenant;
  private final ActorSchedulingService actorSchedulingService;
  private final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider;
  private final GatewayHealthManager healthManager;
  private final ClientStreamer<JobActivationProperties> jobStreamer;
  private final Duration shutdownTimeout;

  private Server server;
  private ExecutorService grpcExecutor;
  private TenantAwareActivateJobsHandler<ActivateJobsResponse> activateJobsHandler;
  private StreamJobsHandler streamJobsHandler;
  private final BrokerClient brokerClient;
  private final Function<AuthenticationConfiguration, JwtDecoder> jwtDecoderFactory;
  private final Function<AuthenticationConfiguration, OidcClaimsProvider> oidcClaimsProviderFactory;
  private final Function<String, UserServices> userServicesForTenant;
  private final PasswordEncoder passwordEncoder;
  private final MeterRegistry meterRegistry;
  private final VariableNameLimits variableNameLimits;
  private final PhysicalTenantIds physicalTenantIds;
  private final ObservationRegistry observationRegistry;

  public Gateway(
      final Duration shutdownDuration,
      final GatewayCfg gatewayCfg,
      final Map<String, EngineSecurityConfig> securityConfigurationsByPhysicalTenant,
      final BrokerClient brokerClient,
      final ActorSchedulingService actorSchedulingService,
      final ClientStreamer<JobActivationProperties> jobStreamer,
      final Function<AuthenticationConfiguration, JwtDecoder> jwtDecoderFactory,
      final Function<AuthenticationConfiguration, OidcClaimsProvider> oidcClaimsProviderFactory,
      final Function<String, UserServices> userServicesForTenant,
      final PasswordEncoder passwordEncoder,
      final MeterRegistry meterRegistry,
      final VariableNameLimits variableNameLimits,
      final PhysicalTenantIds physicalTenantIds,
      final ObservationRegistry observationRegistry) {
    this(
        shutdownDuration,
        gatewayCfg,
        securityConfigurationsByPhysicalTenant,
        brokerClient,
        actorSchedulingService,
        ignored -> Optional.empty(),
        jobStreamer,
        jwtDecoderFactory,
        oidcClaimsProviderFactory,
        userServicesForTenant,
        passwordEncoder,
        meterRegistry,
        variableNameLimits,
        physicalTenantIds,
        observationRegistry);
  }

  public Gateway(
      final Duration shutdownDuration,
      final GatewayCfg gatewayCfg,
      final Map<String, EngineSecurityConfig> securityConfigurationsByPhysicalTenant,
      final BrokerClient brokerClient,
      final ActorSchedulingService actorSchedulingService,
      final Function<String, Optional<ActorSchedulingService>> tenantSchedulingServiceProvider,
      final ClientStreamer<JobActivationProperties> jobStreamer,
      final Function<AuthenticationConfiguration, JwtDecoder> jwtDecoderFactory,
      final Function<AuthenticationConfiguration, OidcClaimsProvider> oidcClaimsProviderFactory,
      final Function<String, UserServices> userServicesForTenant,
      final PasswordEncoder passwordEncoder,
      final MeterRegistry meterRegistry,
      final VariableNameLimits variableNameLimits,
      final PhysicalTenantIds physicalTenantIds,
      final ObservationRegistry observationRegistry) {
    shutdownTimeout = shutdownDuration;
    this.gatewayCfg = gatewayCfg;
    this.securityConfigurationsByPhysicalTenant =
        Map.copyOf(securityConfigurationsByPhysicalTenant);
    Objects.requireNonNull(
        this.securityConfigurationsByPhysicalTenant.get(DEFAULT_PHYSICAL_TENANT_ID),
        "No security configuration registered for the default physical tenant");
    this.brokerClient = brokerClient;
    this.actorSchedulingService = actorSchedulingService;
    this.tenantSchedulingServiceProvider = Objects.requireNonNull(tenantSchedulingServiceProvider);
    this.jobStreamer = jobStreamer;
    this.jwtDecoderFactory = Objects.requireNonNull(jwtDecoderFactory);
    this.oidcClaimsProviderFactory = Objects.requireNonNull(oidcClaimsProviderFactory);
    this.userServicesForTenant = Objects.requireNonNull(userServicesForTenant);
    this.passwordEncoder = passwordEncoder;
    this.meterRegistry = meterRegistry;
    this.variableNameLimits = variableNameLimits;
    this.physicalTenantIds = physicalTenantIds;
    this.observationRegistry = Objects.requireNonNull(observationRegistry);

    healthManager = new GatewayHealthManagerImpl();
  }

  public GatewayCfg getGatewayCfg() {
    return gatewayCfg;
  }

  public Status getStatus() {
    return healthManager.getStatus();
  }

  public BrokerClient getBrokerClient() {
    return brokerClient;
  }

  public ActorFuture<Gateway> start() {
    final var resultFuture = new CompletableActorFuture<Gateway>();
    healthManager.setStatus(Status.STARTING);

    createAndStartActivateJobsHandler(brokerClient)
        .thenCombine(startClientStreamAdapter(), this::createServer)
        .thenAccept(this::startServer)
        .thenApply(ok -> this)
        .whenComplete(resultFuture);

    return resultFuture;
  }

  private void startServer(final Server server) {
    this.server = server;

    try {
      this.server.start();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }

    healthManager.setStatus(Status.RUNNING);
  }

  private CompletionStage<StreamJobsHandler> startClientStreamAdapter() {
    final var adapter = new StreamJobsHandler(jobStreamer, tenantSchedulingServiceProvider);
    streamJobsHandler = adapter;
    final var future = new CompletableFuture<StreamJobsHandler>();

    actorSchedulingService
        .submitActor(adapter)
        .onComplete(
            (ok, error) -> {
              if (error != null) {
                future.completeExceptionally(error);
                return;
              }

              future.complete(adapter);
            },
            ForkJoinPool.commonPool());

    return future;
  }

  private Server createServer(
      final ActivateJobsHandler<ActivateJobsResponse> activateJobsHandler,
      final StreamJobsHandler streamJobsHandler) {
    final NetworkCfg network = gatewayCfg.getNetwork();
    final var serverBuilder = applyNetworkConfig(network);
    applyExecutorConfiguration(serverBuilder);
    applySecurityConfiguration(serverBuilder);

    final var endpointManager =
        new EndpointManager(
            brokerClient,
            activateJobsHandler,
            streamJobsHandler,
            securityConfigurationsByPhysicalTenant,
            variableNameLimits);
    final var gatewayGrpcService = new GatewayGrpcService(endpointManager);
    return buildServer(serverBuilder, gatewayGrpcService);
  }

  private void applyExecutorConfiguration(final NettyServerBuilder builder) {

    final ThreadsCfg config = gatewayCfg.getThreads();

    // the default boss and worker event loop groups defined by the library are good enough; they
    // will appropriately select epoll or nio based on availability, and the boss loop gets 1
    // thread, while the worker gets the number of cores

    // by default will start 1 thread per core; however, fork join pools may start more threads when
    // blocked on tasks, and here up to 2 threads per core.

    grpcExecutor =
        new ForkJoinPool(
            config.getGrpcMinThreads(),
            new NamedForkJoinPoolThreadFactory(),
            FatalErrorHandler.uncaughtExceptionHandler(LOG),
            true,
            0,
            config.getGrpcMaxThreads(),
            1,
            pool -> false,
            1,
            TimeUnit.MINUTES);

    builder.executor(grpcExecutor);
  }

  private void applySecurityConfiguration(final NettyServerBuilder serverBuilder) {
    final SecurityCfg securityCfg = gatewayCfg.getSecurity();
    if (securityCfg.isEnabled()) {
      setSecurityConfig(serverBuilder, securityCfg);
    }
  }

  private Server buildServer(
      final ServerBuilder<?> serverBuilder, final BindableService interceptorService) {
    final var metricsInterceptor =
        new MetricCollectingServerInterceptor(
            meterRegistry,
            UnaryOperator.identity(),
            // for backwards compatibility, keep the old Prometheus buckets
            b -> b.serviceLevelObjectives(MicrometerUtil.defaultPrometheusBuckets()));
    return serverBuilder
        .addService(
            ServerInterceptors.intercept(applyInterceptors(interceptorService), metricsInterceptor))
        .addService(
            ServerInterceptors.intercept(healthManager.getHealthService(), metricsInterceptor))
        .build();
  }

  private NettyServerBuilder applyNetworkConfig(final NetworkCfg cfg) {
    final Duration minKeepAliveInterval = cfg.getMinKeepAliveInterval();

    if (minKeepAliveInterval.isNegative() || minKeepAliveInterval.isZero()) {
      throw new IllegalArgumentException("Minimum keep alive interval must be positive.");
    }

    final var maxMessageSize = (int) cfg.getMaxMessageSize().toBytes();
    if (maxMessageSize <= 0) {
      throw new IllegalArgumentException("maxMessageSize must be positive");
    }

    final var serverBuilder =
        NettyServerBuilder.forAddress(new InetSocketAddress(cfg.getHost(), cfg.getPort()))
            .maxInboundMessageSize(maxMessageSize)
            .permitKeepAliveTime(minKeepAliveInterval.toMillis(), TimeUnit.MILLISECONDS)
            .permitKeepAliveWithoutCalls(false);

    applyMaxConnectionAge(serverBuilder, cfg);

    return serverBuilder;
  }

  /**
   * Configures grpc-java's server-side {@code maxConnectionAge}/{@code maxConnectionAgeGrace},
   * which forces periodic GOAWAY-driven client reconnects. This is disabled by default (both
   * durations {@code null}), leaving grpc-java's own defaults (unbounded connection age) untouched.
   * Setting either duration to {@code null} (or a non-positive value) disables the corresponding
   * grpc-java behavior.
   */
  static void applyMaxConnectionAge(final NettyServerBuilder serverBuilder, final NetworkCfg cfg) {
    final Duration maxConnectionAge = cfg.getMaxConnectionAge();
    if (maxConnectionAge == null || !maxConnectionAge.isPositive()) {
      return;
    }

    serverBuilder.maxConnectionAge(maxConnectionAge.toMillis(), TimeUnit.MILLISECONDS);

    final Duration maxConnectionAgeGrace = cfg.getMaxConnectionAgeGrace();
    if (maxConnectionAgeGrace != null && maxConnectionAgeGrace.isPositive()) {
      serverBuilder.maxConnectionAgeGrace(maxConnectionAgeGrace.toMillis(), TimeUnit.MILLISECONDS);
    }
  }

  private void setSecurityConfig(
      final NettyServerBuilder serverBuilder, final SecurityCfg security) {
    final var certificateChainPath = security.getCertificateChainPath();
    final var privateKeyPath = security.getPrivateKeyPath();
    final var keyStorePath = security.getKeyStore().getFilePath();
    final var keyStorePassword = security.getKeyStore().getPassword();

    TlsConfigUtil.validateTlsConfig(certificateChainPath, privateKeyPath, keyStorePath);

    try {
      final SslContextBuilder sslContextBuilder;
      if (keyStorePath != null) {
        final var privateKey = TlsConfigUtil.getPrivateKey(keyStorePath, keyStorePassword);
        final var certChain = TlsConfigUtil.getCertificateChain(keyStorePath, keyStorePassword);
        sslContextBuilder = SslContextBuilder.forServer(privateKey, certChain);
      } else {
        sslContextBuilder = SslContextBuilder.forServer(certificateChainPath, privateKeyPath);
      }
      final var sslContext = GrpcSslContexts.configure(sslContextBuilder).build();
      serverBuilder.sslContext(sslContext);
    } catch (final Exception e) {
      throw new IllegalArgumentException(
          "Failed to start messaging service; invalid server TLS configuration", e);
    }
  }

  @Override
  public void close() {
    healthManager.setStatus(Status.SHUTDOWN);

    if (server != null && !server.isShutdown()) {
      server.shutdown();
      try {
        LOG.debug("Waiting {} for server to shut down cleanly", shutdownTimeout);
        final var cleanTermination =
            server.awaitTermination(shutdownTimeout.getSeconds(), TimeUnit.SECONDS);
        if (!cleanTermination) {
          LOG.warn("Server did not shut down cleanly within {}", shutdownTimeout);
          server.shutdownNow();
          server.awaitTermination();
        }
      } catch (final InterruptedException e) {
        LOG.warn("Failed to await termination of gRPC server", e);
        Thread.currentThread().interrupt();
      } finally {
        server = null;
      }
    }

    if (activateJobsHandler != null) {
      activateJobsHandler.close();
      activateJobsHandler = null;
    }

    if (streamJobsHandler != null) {
      try {
        streamJobsHandler.close();
      } catch (final Exception e) {
        LOG.warn("Failed to close stream jobs handler", e);
      } finally {
        streamJobsHandler = null;
      }
    }

    if (grpcExecutor != null) {
      grpcExecutor.shutdownNow();
      try {
        //noinspection ResultOfMethodCallIgnored
        grpcExecutor.awaitTermination(10, TimeUnit.SECONDS);
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        grpcExecutor = null;
      }
    }
  }

  private CompletableFuture<ActivateJobsHandler<ActivateJobsResponse>>
      createAndStartActivateJobsHandler(final BrokerClient brokerClient) {
    final var metricsFactory =
        new LongPollingMetricsFactory(meterRegistry, LongPollingMetricsDoc.GatewayProtocol.GRPC);
    final var handler =
        new TenantAwareActivateJobsHandler<>(
            buildActivateJobsHandler(brokerClient, metricsFactory, null),
            physicalTenantId ->
                buildActivateJobsHandler(brokerClient, metricsFactory, physicalTenantId),
            "ActivateJobsHandler",
            tenantSchedulingServiceProvider);
    activateJobsHandler = handler;
    return submitActorToActivateJobs(handler);
  }

  private CompletableFuture<ActivateJobsHandler<ActivateJobsResponse>> submitActorToActivateJobs(
      final ActivateJobsHandler<ActivateJobsResponse> handler) {
    final var future = new CompletableFuture<ActivateJobsHandler<ActivateJobsResponse>>();
    final var actor =
        Actor.newActor()
            .name("ActivateJobsHandler")
            .actorStartedHandler(handler.andThen(t -> future.complete(handler)))
            .build();
    actorSchedulingService.submitActor(actor);
    return future;
  }

  private ActivateJobsHandler<ActivateJobsResponse> buildActivateJobsHandler(
      final BrokerClient brokerClient,
      final LongPollingMetricsFactory metricsFactory,
      final String scopedPhysicalTenantId) {
    if (gatewayCfg.getLongPolling().isEnabled()) {
      return buildLongPollingHandler(brokerClient, metricsFactory, scopedPhysicalTenantId);
    } else {
      return new RoundRobinActivateJobsHandler<>(
          brokerClient,
          gatewayCfg.getNetwork().getMaxMessageSize().toBytes(),
          ResponseMapper::toActivateJobsResponse,
          REQUEST_CANCELED_EXCEPTION_PROVIDER);
    }
  }

  private LongPollingActivateJobsHandler<ActivateJobsResponse> buildLongPollingHandler(
      final BrokerClient brokerClient,
      final LongPollingMetricsFactory metricsFactory,
      final String scopedPhysicalTenantId) {
    return LongPollingActivateJobsHandler.<ActivateJobsResponse>newBuilder()
        .setBrokerClient(brokerClient)
        .setMaxMessageSize(gatewayCfg.getNetwork().getMaxMessageSize().toBytes())
        .setLongPollingTimeout(gatewayCfg.getLongPolling().getTimeout())
        .setProbeTimeoutMillis(gatewayCfg.getLongPolling().getProbeTimeout())
        .setMinEmptyResponses(gatewayCfg.getLongPolling().getMinEmptyResponses())
        .setNotificationBatchWindow(gatewayCfg.getLongPolling().getNotificationBatchWindow())
        .setActivationResultMapper(ResponseMapper::toActivateJobsResponse)
        .setResourceExhaustedExceptionProvider(RESOURCE_EXHAUSTED_EXCEPTION_PROVIDER)
        .setRequestCanceledExceptionProvider(REQUEST_CANCELED_EXCEPTION_PROVIDER)
        .setMetricsFactory(metricsFactory)
        .setScopedPhysicalTenantId(scopedPhysicalTenantId)
        .build();
  }

  private ServerServiceDefinition applyInterceptors(final BindableService service) {
    final var repository = new InterceptorRepository().load(gatewayCfg.getInterceptors());
    final var queryApi = new QueryApiImpl(brokerClient);
    final List<ServerInterceptor> interceptors =
        repository.instantiate().map(DecoratedInterceptor::decorate).collect(Collectors.toList());

    // reverse the user interceptors, such that they will be called in the order in which they are
    // configured, such that the first configured interceptor is the outermost interceptor in the
    // chain
    Collections.reverse(interceptors);
    interceptors.add(new ContextInjectingInterceptor(queryApi));

    final var defaultSecurityConfig =
        securityConfigurationsByPhysicalTenant.get(DEFAULT_PHYSICAL_TENANT_ID);
    final var authEnabled = !defaultSecurityConfig.getAuthentication().isUnprotectedApi();

    // Build one AuthenticationHandler per physical tenant (incl. default); the merged interceptor
    // stamps the resolved tenant id into the gRPC Context (for partition-group routing) and
    // authenticates against the per-tenant handler when the API is protected.
    final Map<String, AuthenticationHandler> handlersByTenant =
        PhysicalTenantHandlerFactory.build(
            securityConfigurationsByPhysicalTenant,
            authEnabled,
            jwtDecoderFactory,
            oidcClaimsProviderFactory,
            userServicesForTenant,
            passwordEncoder);

    // One metrics instance per tenant so the auth-method dimension reflects each tenant's method.
    final Map<String, AuthenticationMetrics> metricsByTenant = new LinkedHashMap<>();
    if (authEnabled) {
      securityConfigurationsByPhysicalTenant.forEach(
          (tenantId, config) ->
              metricsByTenant.put(
                  tenantId,
                  new AuthenticationMetrics(
                      meterRegistry, config.getAuthentication().getMethod())));
    }

    interceptors.add(
        new AuthenticationInterceptor(
            physicalTenantIds.known(),
            handlersByTenant,
            authEnabled,
            metricsByTenant,
            meterRegistry));
    // last added runs first: the span must surround authentication and everything inside
    interceptors.add(new ObservationGrpcServerInterceptor(observationRegistry));
    return ServerInterceptors.intercept(service, interceptors);
  }

  private static StatusException grpcStatusException(final int code, final String msg) {
    return StatusProto.toStatusException(
        com.google.rpc.Status.newBuilder().setCode(code).setMessage(msg).build());
  }

  private static final class NamedForkJoinPoolThreadFactory implements ForkJoinWorkerThreadFactory {

    @Override
    public ForkJoinWorkerThread newThread(final ForkJoinPool pool) {
      final var worker = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
      worker.setName("grpc-executor-" + worker.getPoolIndex());
      return worker;
    }
  }
}
