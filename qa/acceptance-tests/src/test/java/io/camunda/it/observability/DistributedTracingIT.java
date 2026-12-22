/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.observability;

import static io.opentelemetry.sdk.testing.assertj.OpenTelemetryAssertions.assertThat;
import static io.opentelemetry.sdk.testing.assertj.OpenTelemetryAssertions.equalTo;
import static io.opentelemetry.sdk.testing.assertj.OpenTelemetryAssertions.satisfies;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.cluster.TestZeebePort;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.apache.hc.client5.http.async.AsyncExecCallback;
import org.apache.hc.client5.http.async.AsyncExecChain;
import org.apache.hc.client5.http.async.AsyncExecChainHandler;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.nio.AsyncEntityProducer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;

/**
 * Verifies that a request traced by a client produces one connected trace through the gateway (gRPC
 * and REST), broker client, command API, and stream processor until the response is sent.
 */
@ZeebeIntegration
final class DistributedTracingIT {

  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
  private static final String CLIENT_SPAN_ID = "b7ad6b7169203331";
  private static final String TRACEPARENT = "00-" + TRACE_ID + "-" + CLIENT_SPAN_ID + "-01";
  private static final String BROKER_CLIENT_SPAN_NAME =
      "camunda.broker_client PROCESS_INSTANCE_CREATION CREATE";
  private static final String STREAM_PROCESSOR_SPAN_NAME =
      "camunda.stream_processor PROCESS_INSTANCE_CREATION CREATE";

  private static final InMemorySpanExporter SPANS = InMemorySpanExporter.create();

  // Registered with its concrete type so Spring's SpanProcessor lookup does not fail on the test
  // harness's resolvable-dependency registration.
  @TestZeebe(purgeAfterEach = false)
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          // continuing callers' traces is opt-in; the default samples nothing
          .withProperty("management.opentelemetry.tracing.sampler", "parent_based_trace_id_ratio")
          .withBean(
              "testSpanProcessor",
              (SimpleSpanProcessor) SimpleSpanProcessor.create(SPANS),
              SimpleSpanProcessor.class);

  private static String processId;

  @BeforeAll
  static void deployProcess() {
    processId = "tracing-" + UUID.randomUUID();
    try (final var client = BROKER.newClientBuilder().build()) {
      client
          .newDeployResourceCommand()
          .addProcessModel(
              Bpmn.createExecutableProcess(processId)
                  .startEvent()
                  .serviceTask("task", t -> t.zeebeJobType("tracing-task"))
                  .endEvent()
                  .done(),
              "process.bpmn")
          .send()
          .join();
    }
  }

  @BeforeEach
  void resetSpans() {
    SPANS.reset();
  }

  @Test
  void shouldTraceGrpcRequestThroughGatewayBrokerClientAndStreamProcessor() {
    // when
    try (final var client =
        BROKER.newClientBuilder().withInterceptors(new TraceparentClientInterceptor()).build()) {
      client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    }

    // then - connected chain from broker -> broker client -> gRPC gateway -> caller
    final var chain = awaitChainFromBrokerSpan();
    assertThat(chain)
        .extracting(SpanData::getName, SpanData::getKind)
        .containsExactly(
            tuple(STREAM_PROCESSOR_SPAN_NAME, SpanKind.SERVER),
            tuple(BROKER_CLIENT_SPAN_NAME, SpanKind.CLIENT),
            tuple("gateway_protocol.Gateway/CreateProcessInstance", SpanKind.SERVER));
    assertChainIsConnected(chain);

    assertThat(chain.get(1))
        .hasAttributesSatisfying(
            equalTo(
                AttributeKey.stringKey("camunda.physical_tenant.id"),
                PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID),
            equalTo(AttributeKey.longKey("camunda.partition.id"), 1L),
            satisfies(AttributeKey.stringKey("camunda.broker.id"), id -> id.isNotBlank()));

    final var brokerRequest = chain.getFirst();
    assertThat(brokerRequest)
        .hasAttributesSatisfying(
            equalTo(
                AttributeKey.stringKey("camunda.physical_tenant.id"),
                PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID),
            equalTo(AttributeKey.longKey("camunda.partition.id"), 1L),
            satisfies(
                AttributeKey.longKey("camunda.log.position"), position -> position.isPositive()),
            equalTo(AttributeKey.stringKey("camunda.value_type"), "PROCESS_INSTANCE_CREATION"),
            equalTo(AttributeKey.stringKey("camunda.intent"), "CREATE"),
            satisfies(
                AttributeKey.longKey("camunda.queue.wait_ms"), waitMs -> waitMs.isNotNegative()));

    Awaitility.await("all broker stage spans are exported")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(childrenOf(brokerRequest))
                    .extracting(SpanData::getName)
                    .containsExactlyInAnyOrder(
                        "camunda.stream_processor.process",
                        "camunda.stream_processor.write",
                        "camunda.stream_processor.update_state",
                        "camunda.stream_processor.await_commit"));
    final var children = childrenOf(brokerRequest);
    assertThat(byName(children, "camunda.stream_processor.process"))
        .hasKind(SpanKind.INTERNAL)
        .hasAttributesSatisfying(
            satisfies(
                AttributeKey.longKey("camunda.batch.commands"), count -> count.isGreaterThan(1L)));
    assertThat(byName(children, "camunda.stream_processor.write"))
        .hasKind(SpanKind.INTERNAL)
        .hasAttributesSatisfying(
            satisfies(AttributeKey.longKey("camunda.write.records"), count -> count.isPositive()));
    assertThat(brokerRequest.getEndEpochNanos())
        .isGreaterThanOrEqualTo(
            byName(children, "camunda.stream_processor.await_commit").getEndEpochNanos());
  }

  @Test
  void shouldConnectRestRequestToBrokerSpan() {
    // when
    try (final var client =
        BROKER
            .newClientBuilder()
            .preferRestOverGrpc(true)
            .withChainHandlers(new TraceparentChainHandler())
            .build()) {
      client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    }

    // then
    final var chain = awaitChainFromBrokerSpan();
    assertThat(chain.getFirst().getName()).isEqualTo(STREAM_PROCESSOR_SPAN_NAME);
    assertThat(chain.get(1).getName()).isEqualTo(BROKER_CLIENT_SPAN_NAME);
    assertThat(chain.getLast().getKind()).isEqualTo(SpanKind.SERVER);
    assertThat(chain.getLast().getName()).startsWith("http post");
    assertChainIsConnected(chain);
  }

  @Test
  void shouldNotAddMetersForTracedGrpcRequests() {
    // given
    final var meterRegistry = BROKER.bean(MeterRegistry.class);

    // when
    try (final var client =
        BROKER.newClientBuilder().withInterceptors(new TraceparentClientInterceptor()).build()) {
      client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    }
    awaitChainFromBrokerSpan();

    // then
    final var grpcMeterNames =
        meterRegistry.getMeters().stream()
            .map(meter -> meter.getId().getName())
            .filter(name -> name.startsWith("grpc.server"))
            .collect(Collectors.toSet());
    assertThat(grpcMeterNames)
        .as("the observation of the gRPC call adds no meters to those of the gateway")
        .containsOnly(
            "grpc.server.requests.received",
            "grpc.server.responses.sent",
            "grpc.server.processing.duration");
  }

  @Test
  void shouldNotCreateSpansForUntracedRequests() {
    // when
    try (final var client = BROKER.newClientBuilder().build()) {
      client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    }

    // then
    assertThat(SPANS.getFinishedSpanItems()).isEmpty();
  }

  @Test
  void shouldNotCreateSpanExporterWithoutEndpoint() {
    assertThatThrownBy(() -> BROKER.bean(SpanExporter.class))
        .isInstanceOf(NoSuchBeanDefinitionException.class);
  }

  @Test
  void shouldAttachTraceExemplarToPrometheusMetricsForTracedRestRequest() throws Exception {
    // when
    try (final var client =
        BROKER
            .newClientBuilder()
            .preferRestOverGrpc(true)
            .withChainHandlers(new TraceparentChainHandler())
            .build()) {
      client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    }
    awaitChainFromBrokerSpan();

    // then - non-lazy OTel SpanContext replaced Spring Boot's lazy bean and OpenMetrics scrape
    // includes a trace exemplar linking back to the sampled trace
    assertThat((Object) BROKER.bean("openTelemetryPrometheusSpanContext")).isNotNull();
    assertThatThrownBy(() -> BROKER.bean("spanContext"))
        .isInstanceOf(NoSuchBeanDefinitionException.class);

    final var request =
        java.net.http.HttpRequest.newBuilder(BROKER.actuatorUri("prometheus"))
            .header("Accept", "application/openmetrics-text; version=1.0.0; charset=utf-8")
            .GET()
            .build();
    final var response = HttpClient.newHttpClient().send(request, BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).contains("trace_id=\"" + TRACE_ID + "\"");
  }

  @Test
  void shouldReturnCallersTraceIdWhenBrokerRejectsRestRequest() throws Exception {
    // when
    final var response = createUnknownProcessInstance(TRACEPARENT);

    // then
    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(traceIdOf(response)).isEqualTo(TRACE_ID);
  }

  @Test
  void shouldReturnTraceIdWhenBrokerRejectsUntracedRestRequest() throws Exception {
    // when
    final var response = createUnknownProcessInstance(null);

    // then
    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(traceIdOf(response)).matches("[0-9a-f]{32}").isNotEqualTo("0".repeat(32));
    assertThat(SPANS.getFinishedSpanItems()).isEmpty();
  }

  @Test
  void shouldReturnCallersTraceIdForUnknownRestEndpoint() throws Exception {
    // when
    final var response = sendRest(restRequest("/v2/unknown", TRACEPARENT).GET());

    // then
    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(traceIdOf(response)).isEqualTo(TRACE_ID);
  }

  @Test
  void shouldNotReturnTraceHeadersForSuccessfulRestRequest() throws Exception {
    // when
    final var response = sendRest(restRequest("/v2/topology", TRACEPARENT).GET());

    // then
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().map())
        .doesNotContainKeys("traceparent", "traceresponse", "x-trace-id");
  }

  private static HttpResponse<String> createUnknownProcessInstance(final String traceparent)
      throws Exception {
    final var body = "{\"processDefinitionId\": \"unknown-%s\"}".formatted(UUID.randomUUID());
    return sendRest(
        restRequest("/v2/process-instances", traceparent)
            .header("Content-Type", "application/json")
            .POST(BodyPublishers.ofString(body)));
  }

  private static java.net.http.HttpRequest.Builder restRequest(
      final String path, final String traceparent) {
    final var request =
        java.net.http.HttpRequest.newBuilder(
            URI.create("http://localhost:" + BROKER.mappedPort(TestZeebePort.REST) + path));
    return traceparent == null ? request : request.header("traceparent", traceparent);
  }

  private static HttpResponse<String> sendRest(final java.net.http.HttpRequest.Builder request)
      throws Exception {
    try (final var client = HttpClient.newHttpClient()) {
      return client.send(request.build(), BodyHandlers.ofString());
    }
  }

  private static String traceIdOf(final HttpResponse<String> response) throws Exception {
    return new ObjectMapper().readTree(response.body()).path("traceId").asText();
  }

  private static List<SpanData> childrenOf(final SpanData parent) {
    return SPANS.getFinishedSpanItems().stream()
        .filter(span -> span.getParentSpanId().equals(parent.getSpanId()))
        .toList();
  }

  private static boolean isBrokerSpan(final SpanData span) {
    return STREAM_PROCESSOR_SPAN_NAME.equals(span.getName()) && span.getKind() == SpanKind.SERVER;
  }

  private static SpanData byName(final List<SpanData> spans, final String name) {
    return spans.stream()
        .filter(span -> span.getName().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no span " + name + " in " + spans));
  }

  /**
   * Returns the spans from the broker span up to the gateway server span whose parent is the
   * client's span: broker first, gateway last.
   */
  private static List<SpanData> awaitChainFromBrokerSpan() {
    final List<SpanData> chain = new ArrayList<>();
    Awaitility.await("the trace chain is exported")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              chain.clear();
              final var finished = SPANS.getFinishedSpanItems();
              var current =
                  finished.stream()
                      .filter(DistributedTracingIT::isBrokerSpan)
                      .findFirst()
                      .orElseThrow(() -> new AssertionError("no broker span in " + finished));
              chain.add(current);
              while (!CLIENT_SPAN_ID.equals(current.getParentSpanId())) {
                final var parentId = current.getParentSpanId();
                current =
                    finished.stream()
                        .filter(span -> span.getSpanId().equals(parentId))
                        .findFirst()
                        .orElseThrow(
                            () ->
                                new AssertionError(
                                    "span %s has an unknown parent %s in %s"
                                        .formatted(chain.getLast().getName(), parentId, finished)));
                chain.add(current);
              }
            });
    return chain;
  }

  private static void assertChainIsConnected(final List<SpanData> chain) {
    assertThat(chain).allMatch(span -> TRACE_ID.equals(span.getTraceId()));
    assertThat(chain.getLast().getParentSpanId()).isEqualTo(CLIENT_SPAN_ID);
  }

  private static final class TraceparentClientInterceptor implements ClientInterceptor {
    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
        final MethodDescriptor<ReqT, RespT> method,
        final CallOptions callOptions,
        final Channel next) {
      return new SimpleForwardingClientCall<>(next.newCall(method, callOptions)) {
        @Override
        public void start(final Listener<RespT> responseListener, final Metadata headers) {
          headers.put(
              Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER), TRACEPARENT);
          super.start(responseListener, headers);
        }
      };
    }
  }

  private static final class TraceparentChainHandler implements AsyncExecChainHandler {
    @Override
    public void execute(
        final HttpRequest request,
        final AsyncEntityProducer entityProducer,
        final AsyncExecChain.Scope scope,
        final AsyncExecChain chain,
        final AsyncExecCallback callback)
        throws HttpException, IOException {
      request.setHeader("traceparent", TRACEPARENT);
      chain.proceed(request, entityProducer, scope, callback);
    }
  }
}
