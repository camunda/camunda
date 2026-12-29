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
import org.jspecify.annotations.NullMarked;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * Permanently redirects the removed Zeebe REST v1 routes to their /v2 equivalents, which are served
 * by the same handlers. 308 is used instead of 301 because most clients follow a 301 for a POST as
 * a GET without the body, which would break the v1 completion, assignment, update and unassignment
 * calls.
 */
@CamundaRestController
@ClusterScoped
@Hidden
@NullMarked
public class ZeebeRestV1RedirectController {

  static final String V2_SEGMENT = "v2/";

  @GetMapping(
      path = {"/v1/topology", "/v1/user-tasks/{userTaskKey}", "/v1/user-tasks/{userTaskKey}/form"})
  public ResponseEntity<Void> redirectGetToV2(final HttpServletRequest request) {
    return redirectToV2(request);
  }

  @PostMapping(
      path = {
        "/v1/user-tasks/search",
        "/v1/user-tasks/{userTaskKey}/completion",
        "/v1/user-tasks/{userTaskKey}/lookup",
        "/v1/user-tasks/{userTaskKey}/assignment",
        "/v1/user-tasks/{userTaskKey}/variables/search",
        "/v1/user-tasks/{userTaskKey}/effective-variables/search",
        "/v1/user-tasks/{userTaskKey}/audit-logs/search"
      })
  public ResponseEntity<Void> redirectPostToV2(final HttpServletRequest request) {
    return redirectToV2(request);
  }

  @PatchMapping(path = "/v1/user-tasks/{userTaskKey}")
  public ResponseEntity<Void> redirectPatchToV2(final HttpServletRequest request) {
    return redirectToV2(request);
  }

  @DeleteMapping(path = "/v1/user-tasks/{userTaskKey}/assignee")
  public ResponseEntity<Void> redirectDeleteToV2(final HttpServletRequest request) {
    return redirectToV2(request);
  }

  private ResponseEntity<Void> redirectToV2(final HttpServletRequest request) {
    final String contextPath = request.getContextPath();
    final String v1Path = request.getRequestURI().substring(contextPath.length());
    final int v1SegmentEnd = v1Path.indexOf('/', 1);
    final String remainder = v1Path.substring(v1SegmentEnd + 1);
    final int parentSegments = countSlashes(v1Path, v1SegmentEnd);
    final String query = request.getQueryString();
    final String location =
        "../".repeat(parentSegments) + V2_SEGMENT + remainder + (query == null ? "" : "?" + query);

    return ResponseEntity.status(HttpStatus.PERMANENT_REDIRECT)
        .header(HttpHeaders.LOCATION, location)
        .build();
  }

  private static int countSlashes(final String path, final int fromIndex) {
    int count = 0;
    for (int i = fromIndex; i < path.length(); i++) {
      if (path.charAt(i) == '/') {
        count++;
      }
    }
    return count;
  }
}
