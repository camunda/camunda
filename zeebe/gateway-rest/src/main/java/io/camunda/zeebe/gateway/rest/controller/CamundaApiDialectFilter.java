/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static io.camunda.spring.utils.PhysicalTenantContext.PHYSICAL_TENANTS_PATH_SEGMENT;

import io.camunda.zeebe.util.VersionUtil;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.util.UriUtils;
import org.springframework.web.util.UrlPathHelper;

/**
 * Writes the {@code Camunda-Api-Dialect} response header on Orchestration Cluster REST ({@code
 * /v2/**}) responses, successful or error, except {@code 401 Unauthorized}; redirects (3xx) do not
 * reliably carry it.
 *
 * <p>For authenticated callers the value is {@link VersionUtil#getVersion()}, the same string
 * already returned as {@code gatewayVersion} on {@code GET /v2/topology}. Unauthenticated callers
 * (no authentication, or an anonymous one, when the header is written) only get {@code
 * major.minor}, which is all clients need: they compare it with {@code x-added-in-version} to
 * decide which operations this cluster supports, without a dedicated topology call. The header
 * starts as {@code major.minor} (authentication has not run yet when this filter is entered) and is
 * upgraded to the full version when the response is written while an authenticated caller is in the
 * security context. If the version cannot be reduced to {@code major.minor}, unauthenticated
 * responses carry no header.
 *
 * <p>The header is not sent on 401, so a request rejected for missing or invalid credentials does
 * not reveal the server version (OWASP ASVS 5.0 section 13.4.6). This is not an authentication
 * boundary: unauthenticated requests that are not rejected with 401 (endpoints that allow anonymous
 * access, or authentication disabled) receive the header, reduced to {@code major.minor}. Redirects
 * (3xx) do not reliably carry it; clients that follow the redirect read it from the final response.
 * A 401 is only known once a later filter or handler sets the status, and a servlet response cannot
 * remove a header once it is set, so the header is written eagerly when the request enters the
 * filter and the response wrapper removes it again when the status turns 401 before commit. The
 * request is wrapped so that a no-argument {@code startAsync()} keeps that response wrapper in the
 * async context.
 *
 * <p>This filter is registered before the other pre-security filters so a later filter that writes
 * the body and returns (for example {@link PhysicalTenantStatusScopeFilter}'s uniform 404) still
 * carries the header.
 *
 * <p>Path matching uses Spring's decoded path ({@link UrlPathHelper#getPathWithinApplication}), the
 * same view Spring MVC and Spring Security route against, so a percent-encoded {@code /v2} segment
 * is matched too. Malformed percent-encoding falls back to the raw URI rather than failing the
 * request.
 *
 * <p>Error responses rendered on an {@code ERROR} dispatch (an exception that escaped the chain, or
 * {@code sendError}) are covered too: the filter is registered for the {@code ERROR} dispatcher
 * type and matches such a dispatch against the original request URI ({@link
 * RequestDispatcher#ERROR_REQUEST_URI}), not the error page path. When an exception escapes the
 * chain on the original dispatch, the header is written before it propagates.
 *
 * <p>Tenant-prefixed REST paths ({@code /physical-tenants/{id}/v2/...}) are treated as {@code /v2}
 * after the tenant prefix. Non-REST paths (actuator, swagger, management) are left unchanged.
 */
public final class CamundaApiDialectFilter extends HttpFilter {

  public static final String CAMUNDA_API_DIALECT_HEADER = "Camunda-Api-Dialect";

  private static final Pattern MAJOR_MINOR = Pattern.compile("^(\\d+\\.\\d+)(?:[.\\-+].*)?$");
  private static final String V2_PREFIX = "/v2";
  private static final String V2_PREFIX_WITH_SLASH = "/v2/";

  @Override
  protected void doFilter(
      final HttpServletRequest request, final HttpServletResponse response, final FilterChain chain)
      throws IOException, ServletException {
    if (!isOrchestrationClusterRestPath(request)) {
      chain.doFilter(request, response);
      return;
    }
    final var dialectResponse =
        new DialectResponse(
            response, VersionUtil.getVersion(), majorMinor(VersionUtil.getVersion()));
    dialectResponse.writeHeader();
    try {
      chain.doFilter(new DialectRequest(request, dialectResponse), dialectResponse);
    } catch (final IOException | ServletException | RuntimeException | Error e) {
      // the container turns this into a 500 (or the error page's status) on an error dispatch
      dialectResponse.writeHeader();
      throw e;
    }
    if (!request.isAsyncStarted()) {
      // restores the header if a downstream reset() dropped it without hitting our hook
      dialectResponse.writeHeader();
    }
  }

  /** Returns {@code major.minor} of the version, or null if it has no such prefix. */
  static String majorMinor(final String version) {
    if (version == null) {
      return null;
    }
    final var matcher = MAJOR_MINOR.matcher(version);
    return matcher.matches() ? matcher.group(1) : null;
  }

  private static boolean isAuthenticatedCaller() {
    final var authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication != null
        && authentication.isAuthenticated()
        && !(authentication instanceof AnonymousAuthenticationToken);
  }

  private static boolean isOrchestrationClusterRestPath(final HttpServletRequest request) {
    final String path = contextRelativePath(request);
    if (path == null) {
      return false;
    }
    return isV2Path(path) || isTenantPrefixedV2Path(path);
  }

  private static boolean isV2Path(final String path) {
    return path.equals(V2_PREFIX) || path.startsWith(V2_PREFIX_WITH_SLASH);
  }

  private static boolean isTenantPrefixedV2Path(final String path) {
    if (!path.startsWith(PHYSICAL_TENANTS_PATH_SEGMENT)) {
      return false;
    }
    final int start = PHYSICAL_TENANTS_PATH_SEGMENT.length();
    final int slash = path.indexOf('/', start);
    if (slash <= start) {
      return false;
    }
    return isV2Path(path.substring(slash));
  }

  /**
   * Context-relative path as Spring MVC / Security see it (decoded, context stripped). Falls back
   * to the raw request URI when decoding fails so a malformed percent-sequence cannot 500 the
   * request.
   */
  private static String contextRelativePath(final HttpServletRequest request) {
    if (request.getDispatcherType() == DispatcherType.ERROR
        && request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI) instanceof final String uri) {
      // the request path is the error page (e.g. /error); match against the failed request
      return errorRequestPath(uri, request.getContextPath());
    }
    try {
      return UrlPathHelper.defaultInstance.getPathWithinApplication(request);
    } catch (final Exception e) {
      return rawContextRelativePath(request);
    }
  }

  private static String errorRequestPath(final String uri, final String contextPath) {
    final String path = stripContextPath(uri, contextPath);
    try {
      return UriUtils.decode(path, StandardCharsets.UTF_8);
    } catch (final Exception e) {
      return path;
    }
  }

  private static String rawContextRelativePath(final HttpServletRequest request) {
    final String uri = request.getRequestURI();
    if (uri == null) {
      return null;
    }
    return stripContextPath(uri, request.getContextPath());
  }

  private static String stripContextPath(final String uri, final String contextPath) {
    if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
      return uri.substring(contextPath.length());
    }
    return uri;
  }

  /**
   * Makes a no-argument {@link HttpServletRequest#startAsync()} keep the {@link DialectResponse} in
   * the async context; otherwise the container exposes the unwrapped response and an async 401
   * would bypass the header removal.
   */
  private static final class DialectRequest extends HttpServletRequestWrapper {

    private final DialectResponse response;

    private DialectRequest(final HttpServletRequest request, final DialectResponse response) {
      super(request);
      this.response = response;
    }

    @Override
    public AsyncContext startAsync() {
      return startAsync(this, response);
    }
  }

  /**
   * Keeps the header, written eagerly when the request enters the filter, consistent with the
   * status: removes it when the status becomes 401 (via setStatus or sendError, or already on an
   * error dispatch) and re-adds it after {@link HttpServletResponse#reset()} or a later non-401
   * status. The authentication-failure handler uses reset() to rebuild a 401/403 response.
   */
  private static final class DialectResponse extends HttpServletResponseWrapper {

    private final String fullVersion;
    private final String publicVersion;
    private boolean unauthorized;
    // sticky: the security context is cleared before the filter's final writeHeader() runs
    private boolean authenticated;

    private DialectResponse(
        final HttpServletResponse response, final String fullVersion, final String publicVersion) {
      super(response);
      this.fullVersion = fullVersion;
      this.publicVersion = publicVersion;
      // on an error dispatch the status is already set (e.g. sendError(401) on the original one)
      unauthorized = response.getStatus() == HttpServletResponse.SC_UNAUTHORIZED;
      if (unauthorized) {
        removeHeader();
      }
    }

    private void removeHeader() {
      // a null value removes the header (Servlet 6.0 setHeader contract)
      if (!isCommitted()) {
        super.setHeader(CAMUNDA_API_DIALECT_HEADER, null);
      }
    }

    private void writeHeader() {
      if (unauthorized || isCommitted()) {
        return;
      }
      authenticated = authenticated || isAuthenticatedCaller();
      // a null value removes the header (Servlet 6.0 setHeader contract)
      super.setHeader(CAMUNDA_API_DIALECT_HEADER, authenticated ? fullVersion : publicVersion);
    }

    private void onStatus(final int status) {
      unauthorized = status == HttpServletResponse.SC_UNAUTHORIZED;
      if (unauthorized) {
        // the header was written eagerly on entry
        removeHeader();
      } else {
        writeHeader();
      }
    }

    @Override
    public void setStatus(final int sc) {
      onStatus(sc);
      super.setStatus(sc);
    }

    @Override
    public void sendError(final int sc) throws IOException {
      onStatus(sc);
      super.sendError(sc);
    }

    @Override
    public void sendError(final int sc, final String msg) throws IOException {
      onStatus(sc);
      super.sendError(sc, msg);
    }

    @Override
    public void sendRedirect(final String location) throws IOException {
      writeHeader();
      super.sendRedirect(location);
    }

    @Override
    public ServletOutputStream getOutputStream() throws IOException {
      writeHeader();
      return super.getOutputStream();
    }

    @Override
    public PrintWriter getWriter() throws IOException {
      writeHeader();
      return super.getWriter();
    }

    @Override
    public void flushBuffer() throws IOException {
      writeHeader();
      super.flushBuffer();
    }

    @Override
    public void reset() {
      super.reset();
      unauthorized = false;
      // reset() clears headers; a following setStatus(401) removes it again
      writeHeader();
    }
  }
}
