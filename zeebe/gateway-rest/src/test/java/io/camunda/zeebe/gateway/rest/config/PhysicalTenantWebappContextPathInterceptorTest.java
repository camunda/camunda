/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.spring.utils.PhysicalTenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.ModelAndView;

class PhysicalTenantWebappContextPathInterceptorTest {

  private final PhysicalTenantWebappContextPathInterceptor interceptor =
      new PhysicalTenantWebappContextPathInterceptor();

  @Test
  void shouldPrefixContextPathForPhysicalTenantRequest() {
    // given
    final var request = new MockHttpServletRequest();
    PhysicalTenantContext.setPhysicalTenantId(request, "tenanta");
    final var modelAndView = new ModelAndView("operate/index");
    modelAndView.addObject("contextPath", "/operate/");

    // when
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), modelAndView);

    // then
    assertThat(modelAndView.getModel().get("contextPath"))
        .isEqualTo("/physical-tenants/tenanta/operate/");
  }

  @Test
  void shouldPrefixOperateContextPathForDefaultPhysicalTenant() {
    // given
    final var request = new MockHttpServletRequest();
    PhysicalTenantContext.setPhysicalTenantId(request, "default");
    final var modelAndView = new ModelAndView("operate/index");
    modelAndView.addObject("contextPath", "/operate/");

    // when
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), modelAndView);

    // then
    assertThat(modelAndView.getModel().get("contextPath"))
        .isEqualTo("/physical-tenants/default/operate/");
  }

  @Test
  void shouldInsertPrefixAfterServletContextPath() {
    // given — a non-empty servlet context path; the index controller's contextPath includes it
    final var request = new MockHttpServletRequest();
    request.setContextPath("/camunda");
    PhysicalTenantContext.setPhysicalTenantId(request, "tenanta");
    final var modelAndView = new ModelAndView("operate/index");
    modelAndView.addObject("contextPath", "/camunda/operate/");

    // when
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), modelAndView);

    // then — the PT segment is inserted after the context path, not before it
    assertThat(modelAndView.getModel().get("contextPath"))
        .isEqualTo("/camunda/physical-tenants/tenanta/operate/");
  }

  @Test
  void shouldNotChangeContextPathForClusterRequest() {
    // given — no physical tenant id stamped on the request
    final var request = new MockHttpServletRequest();
    final var modelAndView = new ModelAndView("operate/index");
    modelAndView.addObject("contextPath", "/operate/");

    // when
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), modelAndView);

    // then
    assertThat(modelAndView.getModel().get("contextPath")).isEqualTo("/operate/");
  }

  @Test
  void shouldNoOpWhenNoModelAndView() {
    // given
    final var request = new MockHttpServletRequest();
    PhysicalTenantContext.setPhysicalTenantId(request, "tenanta");

    // when / then — no model to mutate, must not throw
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), null);
  }

  @Test
  void shouldPrefixBaseNameForPhysicalTenantRequest() {
    // given — the unified webapp's model shape uses the servlet root as its baseName
    final var request = new MockHttpServletRequest();
    PhysicalTenantContext.setPhysicalTenantId(request, "tenanta");
    final var modelAndView = new ModelAndView("webapp/index");
    modelAndView.addObject("contextPath", "");
    modelAndView.addObject("baseName", "/");

    // when
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), modelAndView);

    // then
    assertThat(modelAndView.getModel().get("contextPath")).isEqualTo("/physical-tenants/tenanta");
    assertThat(modelAndView.getModel().get("baseName")).isEqualTo("/physical-tenants/tenanta/");
  }

  @Test
  void shouldInsertBaseNamePrefixAfterServletContextPath() {
    // given — a non-empty servlet context path; the index controller's baseName includes it
    final var request = new MockHttpServletRequest();
    request.setContextPath("/camunda");
    PhysicalTenantContext.setPhysicalTenantId(request, "tenanta");
    final var modelAndView = new ModelAndView("webapp/index");
    modelAndView.addObject("baseName", "/camunda/");

    // when
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), modelAndView);

    // then — the PT segment is inserted after the context path, not before it
    assertThat(modelAndView.getModel().get("baseName"))
        .isEqualTo("/camunda/physical-tenants/tenanta/");
  }

  @Test
  void shouldNotChangeBaseNameForClusterRequest() {
    // given — no physical tenant id stamped on the request
    final var request = new MockHttpServletRequest();
    final var modelAndView = new ModelAndView("webapp/index");
    modelAndView.addObject("baseName", "/");

    // when
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), modelAndView);

    // then
    assertThat(modelAndView.getModel().get("baseName")).isEqualTo("/");
  }

  @Test
  void shouldNoOpWhenModelHasNoBaseName() {
    // given — a legacy index controller model that only sets contextPath
    final var request = new MockHttpServletRequest();
    PhysicalTenantContext.setPhysicalTenantId(request, "tenanta");
    final var modelAndView = new ModelAndView("operate/index");
    modelAndView.addObject("contextPath", "/operate/");

    // when
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), modelAndView);

    // then
    assertThat(modelAndView.getModel())
        .doesNotContainKey("baseName")
        .containsEntry("contextPath", "/physical-tenants/tenanta/operate/");
  }

  @Test
  void shouldNoOpWhenModelHasNoContextPath() {
    // given
    final var request = new MockHttpServletRequest();
    PhysicalTenantContext.setPhysicalTenantId(request, "tenanta");
    final var modelAndView = new ModelAndView("operate/index");

    // when
    interceptor.postHandle(request, new MockHttpServletResponse(), new Object(), modelAndView);

    // then
    assertThat(modelAndView.getModel()).doesNotContainKey("contextPath");
  }
}
