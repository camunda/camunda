/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static io.camunda.zeebe.gateway.rest.controller.CamundaApiDialectFilter.CAMUNDA_API_DIALECT_HEADER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.security.spring.handler.JsonProblemDetailAuthFailureHandler;
import io.camunda.zeebe.gateway.rest.config.ApiFiltersConfiguration;
import io.camunda.zeebe.util.VersionUtil;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** Unit tests for {@link CamundaApiDialectFilter}. */
@ExtendWith(MockitoExtension.class)
class CamundaApiDialectFilterTest {

  private static final String PUBLIC_VERSION =
      CamundaApiDialectFilter.majorMinor(VersionUtil.getVersion());

  @Mock private FilterChain chain;

  private final CamundaApiDialectFilter filter = new CamundaApiDialectFilter();

  @AfterEach
  void clearSecurityContext() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void shouldDiscloseOnlyMajorMinorToUnauthenticatedCaller() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/status");
    final var response = new MockHttpServletResponse();

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(PUBLIC_VERSION).matches("\\d+\\.\\d+");
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldDiscloseOnlyMajorMinorToAnonymousCaller() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/license");
    final var response = new MockHttpServletResponse();
    doAnswer(
            invocation -> {
              SecurityContextHolder.getContext()
                  .setAuthentication(
                      new AnonymousAuthenticationToken(
                          "key", "anonymousUser", List.of(new SimpleGrantedAuthority("ANON"))));
              ((HttpServletResponse) invocation.getArgument(1)).getWriter().write("{}");
              SecurityContextHolder.clearContext();
              return null;
            })
        .when(chain)
        .doFilter(any(), any());

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldDiscloseFullVersionToAuthenticatedCaller() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();
    doAnswer(
            invocation -> {
              // the security chain authenticates, the handler writes, then the context is cleared
              SecurityContextHolder.getContext()
                  .setAuthentication(
                      UsernamePasswordAuthenticationToken.authenticated("demo", null, List.of()));
              ((HttpServletResponse) invocation.getArgument(1)).getWriter().write("{}");
              SecurityContextHolder.clearContext();
              return null;
            })
        .when(chain)
        .doFilter(any(), any());

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(VersionUtil.getVersion());
  }

  @ParameterizedTest
  @ValueSource(strings = {"8.9.3", "8.9.0-SNAPSHOT", "8.9", "8.9.3-alpha1+build.5"})
  void shouldReduceVersionToMajorMinor(final String version) {
    assertThat(CamundaApiDialectFilter.majorMinor(version)).isEqualTo("8.9");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "dev", "8", "8.x.1", "v8.9.3"})
  void shouldNotDiscloseUnparseableVersion(final String version) {
    assertThat(CamundaApiDialectFilter.majorMinor(version)).isNull();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/v2",
        "/v2/",
        "/v2/topology",
        "/v2/status",
        "/v2/process-instances/search",
        "/physical-tenants/default/v2/status",
        "/physical-tenants/tenanta/v2/users",
      })
  void shouldSetCamundaApiDialectOnOrchestrationClusterRestPaths(final String uri)
      throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", uri);
    final var response = new MockHttpServletResponse();

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
    verify(chain).doFilter(any(HttpServletRequest.class), any(HttpServletResponseWrapper.class));
  }

  @Test
  void shouldSetCamundaApiDialectWhenServletContextPathIsConfigured() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/zeebe/v2/topology");
    request.setContextPath("/zeebe");
    final var response = new MockHttpServletResponse();

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
    verify(chain).doFilter(any(HttpServletRequest.class), any(HttpServletResponseWrapper.class));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/actuator/health",
        "/swagger-ui/index.html",
        "/v1/topology",
        "/physical-tenants/tenanta/actuator/health",
        "/physical-tenants/",
        "/v20/topology",
      })
  void shouldNotSetCamundaApiDialectOnNonRestPaths(final String uri) throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", uri);
    final var response = new MockHttpServletResponse();

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isNull();
    verify(chain).doFilter(request, response);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/v%32/topology",
        "/v%32/",
        "/physical-tenants/default/v%32/topology",
        "/physical-tenants/tenanta/v%32/users",
      })
  void shouldSetCamundaApiDialectOnPercentEncodedV2Paths(final String uri) throws Exception {
    // given — Spring routes the decoded path; clients that encode a path segment must still
    // see Camunda-API-Dialect or they will treat this cluster as one that predates the header
    final var request = new MockHttpServletRequest("GET", uri);
    final var response = new MockHttpServletResponse();

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
    verify(chain).doFilter(any(HttpServletRequest.class), any(HttpServletResponse.class));
  }

  @Test
  void shouldNotSetCamundaApiDialectOnPercentEncodedNonV2Path() throws Exception {
    // /v%31/topology decodes to /v1/topology — not Orchestration Cluster REST
    final var request = new MockHttpServletRequest("GET", "/v%31/topology");
    final var response = new MockHttpServletResponse();

    filter.doFilter(request, response, chain);

    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isNull();
    verify(chain).doFilter(any(HttpServletRequest.class), any(HttpServletResponse.class));
  }

  @Test
  void shouldContinueTheChainWhenThePathHasMalformedPercentEncoding() {
    // UrlPathHelper throws on invalid sequences; the filter must not turn that into a 500
    final var request = new MockHttpServletRequest("GET", "/v2/%zz");
    final var response = new MockHttpServletResponse();

    assertThatCode(() -> filter.doFilter(request, response, chain)).doesNotThrowAnyException();
  }

  @Test
  void shouldKeepCamundaApiDialectWhenDownstreamResetsTheResponseToANon401Status()
      throws Exception {
    // given — JsonProblemDetailAuthFailureHandler (and anything else that rebuilds the
    // response) calls response.reset(), which clears headers already written
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();
    final FilterChain resetting =
        (req, res) -> {
          final var http = (HttpServletResponse) res;
          http.setHeader(CAMUNDA_API_DIALECT_HEADER, "stale");
          http.reset();
          http.setStatus(HttpServletResponse.SC_FORBIDDEN);
          http.getWriter().write("forbidden");
        };

    // when
    filter.doFilter(request, response, resetting);

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldNotSetCamundaApiDialectWhenDownstreamResetsTheResponseTo401() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();
    final FilterChain resetting =
        (req, res) -> {
          final var http = (HttpServletResponse) res;
          http.reset();
          http.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
          http.getWriter().write("unauthorized");
        };

    // when
    filter.doFilter(request, response, resetting);

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
    assertThat(response.containsHeader(CAMUNDA_API_DIALECT_HEADER)).isFalse();
  }

  @Test
  void shouldNotSetCamundaApiDialectWhenSendError401() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();
    final FilterChain unauthorized =
        (req, res) -> ((HttpServletResponse) res).sendError(HttpServletResponse.SC_UNAUTHORIZED);

    // when
    filter.doFilter(request, response, unauthorized);

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
    assertThat(response.containsHeader(CAMUNDA_API_DIALECT_HEADER)).isFalse();
  }

  @Test
  void shouldSetCamundaApiDialectOnOtherErrorStatuses() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();
    final FilterChain failing =
        (req, res) ->
            ((HttpServletResponse) res).sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);

    // when
    filter.doFilter(request, response, failing);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldNotSetCamundaApiDialectWhenAuthFailureHandlerWrites401() throws Exception {
    // given — the real CSL handler, not a stand-in: it is what unauthenticated /v2 calls hit
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();
    final var handler = new JsonProblemDetailAuthFailureHandler(new ObjectMapper());
    final FilterChain authFailure =
        (req, res) ->
            handler.commence(
                (HttpServletRequest) req,
                (HttpServletResponse) res,
                new AuthenticationCredentialsNotFoundException("unauthenticated"));

    // when
    filter.doFilter(request, response, authFailure);

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
    assertThat(response.containsHeader(CAMUNDA_API_DIALECT_HEADER)).isFalse();
  }

  @Test
  void shouldNotSetCamundaApiDialectWhenStatusTurns401AfterWriterWasObtained() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();
    final FilterChain late401 =
        (req, res) -> {
          final var http = (HttpServletResponse) res;
          http.setStatus(HttpServletResponse.SC_OK);
          http.getWriter();
          http.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        };

    // when
    filter.doFilter(request, response, late401);

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
    assertThat(response.containsHeader(CAMUNDA_API_DIALECT_HEADER)).isFalse();
  }

  @Test
  void shouldNotSetCamundaApiDialectWhenSendError401AfterStatus200() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();
    final FilterChain late401 =
        (req, res) -> {
          final var http = (HttpServletResponse) res;
          http.setStatus(HttpServletResponse.SC_OK);
          http.sendError(HttpServletResponse.SC_UNAUTHORIZED);
        };

    // when
    filter.doFilter(request, response, late401);

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
    assertThat(response.containsHeader(CAMUNDA_API_DIALECT_HEADER)).isFalse();
  }

  @Test
  void shouldSetCamundaApiDialectOnNoArgStartAsyncResponseWrittenThroughTheOriginalResponse()
      throws Exception {
    // given — no-arg startAsync() keeps the container's response, bypassing the wrapper's hooks
    final var request = new MockHttpServletRequest("POST", "/v2/jobs/activation");
    request.setAsyncSupported(true);
    final var response = new MockHttpServletResponse();
    final var asyncContext = new AtomicReference<AsyncContext>();
    final FilterChain async = (req, res) -> asyncContext.set(req.startAsync());

    // when
    filter.doFilter(request, response, async);
    final var asyncResponse = (HttpServletResponse) asyncContext.get().getResponse();
    asyncResponse.setStatus(200);
    asyncResponse.getWriter().write("{\"jobs\":[]}");

    // then
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldNotSetCamundaApiDialectWhenNoArgStartAsyncResponseWrites401() throws Exception {
    // given
    final var request = new MockHttpServletRequest("POST", "/v2/jobs/activation");
    request.setAsyncSupported(true);
    final var response = new MockHttpServletResponse();
    final var asyncContext = new AtomicReference<AsyncContext>();
    filter.doFilter(request, response, (req, res) -> asyncContext.set(req.startAsync()));

    // when — the async response turns 401 and completes without a re-dispatch
    final var asyncResponse = (HttpServletResponse) asyncContext.get().getResponse();
    asyncResponse.setStatus(401);
    asyncResponse.getWriter().write("{}");
    asyncContext.get().complete();

    // then
    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(response.containsHeader(CAMUNDA_API_DIALECT_HEADER)).isFalse();
  }

  @Test
  void shouldSetCamundaApiDialectOnLongPollingJobActivationAsyncDispatch() throws Exception {
    // given — DeferredResult/CompletableFuture: the request goes async, the result is written on
    // an ASYNC re-dispatch once jobs become available
    final var request = new MockHttpServletRequest("POST", "/v2/jobs/activation");
    request.setAsyncSupported(true);
    final var response = new MockHttpServletResponse();
    filter.doFilter(request, response, (req, res) -> req.startAsync(req, res));

    // when
    request.setDispatcherType(DispatcherType.ASYNC);
    filter.doFilter(
        request,
        response,
        (req, res) -> {
          ((HttpServletResponse) res).setStatus(200);
          res.getWriter().write("{\"jobs\":[{\"jobKey\":\"1\"}]}");
        });

    // then
    assertThat(response.getStatus()).isEqualTo(200);
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldSetCamundaApiDialectOnAsyncErrorResponse() throws Exception {
    // given — an async handler fails; the error is written on the async response
    final var request = new MockHttpServletRequest("POST", "/v2/jobs/activation");
    request.setAsyncSupported(true);
    final var response = new MockHttpServletResponse();
    final var asyncContext = new AtomicReference<AsyncContext>();
    filter.doFilter(request, response, (req, res) -> asyncContext.set(req.startAsync()));

    // when
    final var asyncResponse = (HttpServletResponse) asyncContext.get().getResponse();
    asyncResponse.sendError(503);

    // then
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldPassAResponseWrapperToTheRestOfTheChain() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();

    // when
    filter.doFilter(request, response, chain);

    // then — the wrapper is what withholds Camunda-API-Dialect on 401
    verify(chain).doFilter(any(HttpServletRequest.class), any(HttpServletResponseWrapper.class));
  }

  @Test
  void shouldSetCamundaApiDialectOnPhysicalTenantStatusScopeEarlyReturn() throws Exception {
    // given — PhysicalTenantStatusScopeFilter writes 404 and does not continue the chain
    final var request = new MockHttpServletRequest("GET", "/physical-tenants/tenanta/v2/status");
    final var response = new MockHttpServletResponse();
    final var statusScope = new PhysicalTenantStatusScopeFilter();

    // when — dialect filter first, as the registration order requires
    filter.doFilter(request, response, (req, res) -> statusScope.doFilter(req, res, chain));

    // then
    assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_NOT_FOUND);
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldRegisterBeforePhysicalTenantStatusScopeFilter() {
    // PhysicalTenantStatusScopeFilter returns 404 without continuing the chain. A tied
    // order that places it first skips this filter, so Camunda-API-Dialect must be strictly
    // earlier than the other pre-security filters (and still before Spring Security at -100).
    assertThat(ApiFiltersConfiguration.CAMUNDA_API_DIALECT_FILTER_ORDER)
        .isLessThan(ApiFiltersConfiguration.PHYSICAL_TENANT_FILTER_ORDER)
        .isLessThan(-100);
  }

  @Test
  void shouldRegisterForErrorDispatches() {
    // error pages (500 from an escaped exception, sendError 4xx) render on an ERROR dispatch
    final var registration = new ApiFiltersConfiguration().camundaApiDialectFilter();

    assertThat(registration.determineDispatcherTypes())
        .contains(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
  }

  @Test
  void shouldSetCamundaApiDialectWhenDownstreamThrows() throws Exception {
    // given
    final var request = new MockHttpServletRequest("GET", "/v2/topology");
    final var response = new MockHttpServletResponse();
    doThrow(new IllegalStateException("boom")).when(chain).doFilter(any(), any());

    // when
    assertThatThrownBy(() -> filter.doFilter(request, response, chain))
        .isInstanceOf(IllegalStateException.class);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @ParameterizedTest
  @ValueSource(ints = {400, 404, 500})
  void shouldSetCamundaApiDialectOnErrorDispatchForV2Request(final int status) throws Exception {
    // given — the container forwards to the error page after an escaped exception or sendError
    final var request = errorDispatch("/error", "/v2/process-instances/1", status);
    final var response = new MockHttpServletResponse();
    response.setStatus(status);
    doAnswer(
            inv -> {
              inv.<HttpServletResponse>getArgument(1).getWriter().write("{}");
              return null;
            })
        .when(chain)
        .doFilter(any(), any());

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getStatus()).isEqualTo(status);
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldSetCamundaApiDialectOnErrorDispatchForTenantPrefixedV2Request() throws Exception {
    // given
    final var request = errorDispatch("/error", "/physical-tenants/default/v2/users", 500);
    final var response = new MockHttpServletResponse();
    response.setStatus(500);

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isEqualTo(PUBLIC_VERSION);
  }

  @Test
  void shouldNotSetCamundaApiDialectOnErrorDispatchFor401() throws Exception {
    // given — sendError(401) on the original dispatch, rendered by the error page
    final var request = errorDispatch("/error", "/v2/topology", 401);
    final var response = new MockHttpServletResponse();
    response.setStatus(401);

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isNull();
  }

  @Test
  void shouldNotSetCamundaApiDialectOnErrorDispatchForNonRestRequest() throws Exception {
    // given
    final var request = errorDispatch("/error", "/actuator/health", 500);
    final var response = new MockHttpServletResponse();
    response.setStatus(500);

    // when
    filter.doFilter(request, response, chain);

    // then
    assertThat(response.getHeader(CAMUNDA_API_DIALECT_HEADER)).isNull();
  }

  private static MockHttpServletRequest errorDispatch(
      final String errorPage, final String originalUri, final int status) {
    final var request = new MockHttpServletRequest("GET", errorPage);
    request.setDispatcherType(DispatcherType.ERROR);
    request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, originalUri);
    request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
    return request;
  }
}
