/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import io.camunda.zeebe.gateway.rest.annotation.ClusterScoped;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Permanently redirects the removed Zeebe REST v1 routes to their /v2 equivalents, which are served
 * by the same handlers. 308 is used instead of 301 because most clients follow a 301 for a POST as
 * a GET without the body, which would break the v1 completion, assignment, update and unassignment
 * calls.
 */
@CamundaRestController
@ClusterScoped
public class ZeebeRestV1RedirectController {

  static final String V1_PREFIX = "/v1/";
  static final String V2_PREFIX = "/v2/";

  @Hidden
  @RequestMapping(path = {"/v1/topology", "/v1/user-tasks/**"})
  public ResponseEntity<Void> redirectToV2(final HttpServletRequest request) {
    final String contextPath = request.getContextPath();
    final String v1Path = request.getRequestURI().substring(contextPath.length());
    final String query = request.getQueryString();
    final String location =
        contextPath
            + V2_PREFIX
            + v1Path.substring(V1_PREFIX.length())
            + (query == null ? "" : "?" + query);

    return ResponseEntity.status(HttpStatus.PERMANENT_REDIRECT)
        .header(HttpHeaders.LOCATION, location)
        .build();
  }
}
