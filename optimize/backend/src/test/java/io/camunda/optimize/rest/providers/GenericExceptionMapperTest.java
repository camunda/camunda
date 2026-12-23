/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.providers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.camunda.optimize.dto.optimize.RoleType;
import io.camunda.optimize.dto.optimize.rest.AuthorizedReportDefinitionResponseDto;
import io.camunda.optimize.rest.exceptions.ForbiddenException;
import io.camunda.optimize.service.LocalizationService;
import io.camunda.optimize.service.exceptions.OptimizeRuntimeException;
import io.camunda.optimize.service.exceptions.OptimizeValidationException;
import io.camunda.optimize.service.exceptions.evaluation.ReportEvaluationException;
import io.camunda.optimize.service.exceptions.evaluation.TooManyBucketsException;
import io.camunda.optimize.service.security.AuthCookieService;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

class GenericExceptionMapperTest {

  private final LocalizationService localizationService = mock(LocalizationService.class);
  private final GenericExceptionMapper genericMapper = new GenericExceptionMapper();
  private final MockMvc mvc = buildMvc();

  @Test
  void shouldRejectMissingBodyWithGenericBadRequest() throws Exception {
    // given / when
    final ResultActions result =
        mvc.perform(post("/string").contentType(MediaType.APPLICATION_JSON));

    // then
    final String body = result.andReturn().getResponse().getContentAsString();
    result
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errorCode").value("badRequestError"));
    assertThat(body)
        .doesNotContain("java.", "io.camunda", "Required request body", "TestController");
  }

  @Test
  void shouldRejectMissingDtoBodyWithGenericBadRequest() throws Exception {
    // given / when
    final ResultActions result = mvc.perform(post("/dto").contentType(MediaType.APPLICATION_JSON));

    // then
    final String body = result.andReturn().getResponse().getContentAsString();
    result
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errorCode").value("badRequestError"));
    assertThat(body)
        .doesNotContain("java.", "io.camunda", "Required request body", "TestController");
  }

  @Test
  void shouldRejectMalformedJsonAsBadRequestWithoutInternals() throws Exception {
    // given / when
    final ResultActions result =
        mvc.perform(post("/dto").contentType(MediaType.APPLICATION_JSON).content("{\"name\":"));

    // then
    final String body = result.andReturn().getResponse().getContentAsString();
    result.andExpect(status().isBadRequest());
    assertThat(body).doesNotContain("com.fasterxml", "java.", "io.camunda");
  }

  @Test
  void shouldNotExposeMessageOfUnexpectedException() throws Exception {
    // given / when
    final ResultActions result = mvc.perform(post("/unexpected"));

    // then
    final String body = result.andReturn().getResponse().getContentAsString();
    result
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.errorCode").value("serverError"));
    assertThat(body).doesNotContain("io.camunda", "java.lang");
  }

  @Test
  void shouldKeepReasonOfResponseStatusException() throws Exception {
    // given / when / then
    mvc.perform(post("/forbidden"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.errorCode").value("forbiddenError"))
        .andExpect(
            jsonPath("$.detailedMessage")
                .value("User not authorized to create reports outside of a collection"));
  }

  @Test
  void shouldReturnOnlyReasonOfPlainResponseStatusException() throws Exception {
    // given / when / then
    mvc.perform(post("/status-with-reason"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.detailedMessage").value("Report is locked"));
  }

  @Test
  void shouldReturnNoDetailForResponseStatusExceptionWithoutReason() throws Exception {
    // given / when / then
    mvc.perform(post("/status-without-reason"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.detailedMessage").doesNotExist());
  }

  @Test
  void shouldNotExposeMessageOfWrappedOptimizeRuntimeException() throws Exception {
    // given / when
    final ResultActions result = mvc.perform(post("/optimize-runtime"));

    // then
    final String body = result.andReturn().getResponse().getContentAsString();
    result
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.errorCode").value("serverError"));
    assertThat(body).doesNotContain("io.camunda", "java.lang");
  }

  @Test
  void shouldKeepMessageOfOptimizeRuntimeExceptionWithoutCause() throws Exception {
    // given / when / then
    mvc.perform(post("/optimize-deliberate"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.errorCode").value("serverError"))
        .andExpect(jsonPath("$.detailedMessage").value("Deliberate optimize message"));
  }

  @Test
  void shouldKeepReportDefinitionForReportEvaluationErrors() throws Exception {
    // given / when / then
    mvc.perform(post("/report"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errorCode").value("reportEvaluationError"))
        .andExpect(jsonPath("$.reportDefinition").exists());
  }

  @Test
  void shouldKeepNameAndValueForTypeMismatch() throws Exception {
    // given / when / then
    mvc.perform(get("/typed").param("number", "abc"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.detailedMessage").value("Invalid value 'abc' for 'number'"));
  }

  @Test
  void shouldNotExposeSignatureWhenValidationFailsWithoutFieldError() throws Exception {
    // given
    final BeanPropertyBindingResult bindingResult =
        new BeanPropertyBindingResult(new SampleDto(), "sampleDto");
    bindingResult.reject("invalid", "Name and type must match");

    // when
    final var response =
        genericMapper.handleMethodArgumentNotValidException(validationFailure(bindingResult));

    // then
    assertThat(response.getBody().getDetailedMessage()).isEqualTo("Name and type must match");
  }

  @Test
  void shouldReturnNoDetailWhenValidationFailsWithoutAnyError() throws Exception {
    // given
    final BeanPropertyBindingResult bindingResult =
        new BeanPropertyBindingResult(new SampleDto(), "sampleDto");

    // when
    final var response =
        genericMapper.handleMethodArgumentNotValidException(validationFailure(bindingResult));

    // then
    assertThat(response.getBody().getDetailedMessage()).isNull();
  }

  @Test
  void shouldKeepFieldAndMessageWhenValidationFailsOnAField() throws Exception {
    // given
    final BeanPropertyBindingResult bindingResult =
        new BeanPropertyBindingResult(new SampleDto(), "sampleDto");
    bindingResult.rejectValue("name", "size", "must not be blank");

    // when
    final var response =
        genericMapper.handleMethodArgumentNotValidException(validationFailure(bindingResult));

    // then
    assertThat(response.getBody().getDetailedMessage()).isEqualTo("name: must not be blank");
  }

  @Test
  void shouldNameTheMissingRequiredParameter() throws Exception {
    // given / when / then
    mvc.perform(get("/typed"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errorCode").value("badRequestError"))
        .andExpect(jsonPath("$.detailedMessage").value("Missing required parameter 'number'"));
  }

  @Test
  void shouldRejectUnsupportedMethodWithMethodNotAllowed() throws Exception {
    // given / when / then
    mvc.perform(get("/string"))
        .andExpect(status().isMethodNotAllowed())
        .andExpect(
            jsonPath("$.detailedMessage")
                .value("HTTP method 'GET' is not supported for this endpoint"));
  }

  @Test
  void shouldRejectUnsupportedContentTypeWithUnsupportedMediaType() throws Exception {
    // given / when / then
    mvc.perform(post("/dto").contentType(MediaType.TEXT_PLAIN).content("x"))
        .andExpect(status().isUnsupportedMediaType())
        .andExpect(
            jsonPath("$.detailedMessage").value("Content type 'text/plain' is not supported"));
  }

  @Test
  void shouldNotExposeDatabaseMessageWhenReportHasTooManyBuckets() throws Exception {
    // given / when
    final var result = mvc.perform(post("/too-many-buckets"));

    // then
    result
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.errorCode").value("tooManyBuckets"));
    assertThat(result.andReturn().getResponse().getContentAsString())
        .doesNotContain("raw database error");
  }

  private MockMvc buildMvc() {
    when(localizationService.getDefaultLocaleMessageForApiErrorCode(anyString()))
        .thenReturn("localized");
    final GenericExceptionMapper generic = genericMapper;
    ReflectionTestUtils.setField(generic, "localizationService", localizationService);
    ReflectionTestUtils.setField(generic, "cookieService", mock(AuthCookieService.class));

    final OptimizeExceptionMapper optimize = new OptimizeExceptionMapper();
    ReflectionTestUtils.setField(optimize, "localizationService", localizationService);
    final ReportEvaluationExceptionMapper reportEvaluation = new ReportEvaluationExceptionMapper();
    ReflectionTestUtils.setField(reportEvaluation, "localizationService", localizationService);

    // generic is listed first on purpose: @Order, not registration order, decides the mapper
    return MockMvcBuilders.standaloneSetup(new TestController())
        .setControllerAdvice(
            new JsonExceptionMapper(),
            generic,
            optimize,
            reportEvaluation,
            new ServiceUnavailableExceptionMapper(),
            new BeanConstraintViolationExceptionMapper())
        .build();
  }

  private static MethodArgumentNotValidException validationFailure(
      final BeanPropertyBindingResult bindingResult) {
    try {
      return new MethodArgumentNotValidException(
          new MethodParameter(TestController.class.getDeclaredMethod("dto", SampleDto.class), 0),
          bindingResult);
    } catch (final NoSuchMethodException e) {
      throw new IllegalStateException(e);
    }
  }

  static class SampleDto {

    private String name;

    public String getName() {
      return name;
    }

    public void setName(final String name) {
      this.name = name;
    }
  }

  @RestController
  static class TestController {

    @PostMapping("/dto")
    void dto(@RequestBody final SampleDto body) {}

    @PostMapping("/string")
    void string(@RequestBody final String body) {}

    @PostMapping("/unexpected")
    void unexpected() {
      throw new IllegalStateException(
          "Failed in io.camunda.optimize.Internal#method(java.lang.String)");
    }

    @PostMapping("/forbidden")
    void forbidden() {
      throw new ForbiddenException("User not authorized to create reports outside of a collection");
    }

    @PostMapping("/status-with-reason")
    void statusWithReason() {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Report is locked");
    }

    @PostMapping("/status-without-reason")
    void statusWithoutReason() {
      throw new ResponseStatusException(HttpStatus.CONFLICT);
    }

    @PostMapping("/optimize-runtime")
    void optimizeRuntime() {
      throw new OptimizeRuntimeException(
          new IllegalStateException("Failed in io.camunda.optimize.Internal#method"));
    }

    @PostMapping("/optimize-deliberate")
    void optimizeDeliberate() {
      throw new OptimizeRuntimeException("Deliberate optimize message");
    }

    @PostMapping("/report")
    void report() {
      throw new ReportEvaluationException(
          new AuthorizedReportDefinitionResponseDto(null, RoleType.EDITOR),
          new OptimizeValidationException("incomplete"));
    }

    @PostMapping("/too-many-buckets")
    void tooManyBuckets() {
      throw new TooManyBucketsException(
          new AuthorizedReportDefinitionResponseDto(null, RoleType.EDITOR),
          new IllegalStateException("raw database error from io.camunda.optimize.Internal"));
    }

    @GetMapping("/typed")
    void typed(@RequestParam final int number) {}
  }
}
