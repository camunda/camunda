/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.gateway.rest.controller.ProductionControllers;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

/** Local lookup comparison only: no controller invocation, filters, network or broker. */
@Tag("performance")
class HandlerLookupBenchmarkTest extends OptimizedPhysicalTenantRequestMappingHandlerMapping {
  private final PhysicalTenantRequestMappingHandlerMapping original =
      new PhysicalTenantRequestMappingHandlerMapping() {
        @Override
        protected RequestMappingInfo getMatchingMapping(
            final RequestMappingInfo mapping, final HttpServletRequest request) {
          candidates++;
          return super.getMatchingMapping(mapping, request);
        }
      };
  private int candidates;
  private int mediaReads;

  @Override
  protected RequestMappingInfo getMatchingMapping(
      final RequestMappingInfo mapping, final HttpServletRequest request) {
    candidates++;
    return super.getMatchingMapping(mapping, request);
  }

  @Test
  void shouldMeasureGatewayLookup() throws Exception {
    try (final var context = new GenericApplicationContext()) {
      ProductionControllers.registerForLookup(context);
      context.registerBean(PhysicalTenantRequestMappingHandlerMapping.class, () -> original);
      context.registerBean(OptimizedPhysicalTenantRequestMappingHandlerMapping.class, () -> this);
      context.refresh();
      System.out.println(
          "MAPPINGS "
              + getHandlerMethods().size()
              + " tenant="
              + getHandlerMethods().keySet().stream()
                  .filter(
                      m ->
                          m.getPatternValues().stream()
                              .anyMatch(p -> p.startsWith("/physical-tenants/")))
                  .count());
      for (final var path :
          new String[] {
            "/v2/jobs/activation",
            "/v2/jobs/123/completion",
            "/v2/jobs/123/failure",
            "/v2/process-instances",
            "/v2/process-instances/123",
            "/v2/process-instances/search"
          }) {
        for (final int tenants : new int[] {0, 1, 10}) {
          final var expected = measure(original, path, tenants);
          assertThat(measure(this, path, tenants)).isEqualTo(expected);
        }
      }
    }
  }

  private HandlerMethod measure(
      final RequestMappingHandlerMapping mapping, final String path, final int tenants)
      throws Exception {
    final var requests = new MockHttpServletRequest[Math.max(1, tenants)];
    for (int i = 0; i < requests.length; i++) {
      final var request =
          new MockHttpServletRequest(
              path.endsWith("123") ? "GET" : "POST",
              (tenants == 0 ? "" : "/physical-tenants/t" + i) + path) {
            @Override
            public String getContentType() {
              mediaReads++;
              return super.getContentType();
            }
          };
      if (request.getMethod().equals("POST")) {
        request.setContentType("application/json");
        request.setContent(new byte[] {123, 125});
      }
      request.addHeader("Accept", "application/json");
      ServletRequestPathUtils.parseAndCache(request);
      requests[i] = request;
    }
    candidates = 0;
    mediaReads = 0;
    final var handler = (HandlerMethod) mapping.getHandler(requests[0]).getHandler();
    final int count = candidates;
    final int reads = mediaReads;
    final var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    final long[] cpu = new long[5];
    final long[] bytes = new long[5];
    final int n = count < 20 ? 20000 : 1000;
    for (int round = -4; round < 5; round++) {
      final long start = bean.getCurrentThreadCpuTime();
      final long alloc = bean.getCurrentThreadAllocatedBytes();
      for (int i = 0; i < n; i++) {
        if (!handler.equals(mapping.getHandler(requests[i % requests.length]).getHandler())) {
          throw new AssertionError("Handler changed for " + path);
        }
      }
      if (round >= 0) {
        cpu[round] = (bean.getCurrentThreadCpuTime() - start) / n;
        bytes[round] = (bean.getCurrentThreadAllocatedBytes() - alloc) / n;
      }
    }
    Arrays.sort(cpu);
    Arrays.sort(bytes);
    System.out.printf(
        "LOOKUP baseline=%b %s tenants=%d candidates=%d reads=%d ns=%d bytes=%d%n",
        mapping == original, path, tenants, count, reads, cpu[2], bytes[2]);
    return handler;
  }
}
