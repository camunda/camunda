/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.search.entities.CommentEntity;
import io.camunda.search.entities.CommentEntity.CommentCreatorType;
import io.camunda.search.query.CommentQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.sort.SortOrder;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.security.api.model.config.MultiTenancyConfiguration;
import io.camunda.service.CommentServices;
import io.camunda.service.CommentServices.CommentCreateRequest;
import io.camunda.service.CommentServices.CreatedComment;
import io.camunda.service.ProcessInstanceServices;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.zeebe.gateway.rest.RestControllerTest;
import io.camunda.zeebe.protocol.impl.record.value.comment.CommentRecord;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;

@ExtendWith(MockitoExtension.class)
@WebMvcTest(value = ProcessInstanceController.class)
public class ProcessInstanceCommentControllerTest extends RestControllerTest {

  private static final String COMMENTS_URL = "/v2/process-instances/%s/comments";
  private static final String COMMENTS_SEARCH_URL = "/v2/process-instances/%s/comments/search";

  @MockitoBean CommentServices commentServices;
  @MockitoBean ProcessInstanceServices processInstanceServices;
  @MockitoBean ServiceRegistry serviceRegistry;
  @MockitoBean MultiTenancyConfiguration multiTenancyCfg;
  @MockitoBean CamundaAuthenticationProvider authenticationProvider;

  @Captor ArgumentCaptor<CommentCreateRequest> createRequestCaptor;
  @Captor ArgumentCaptor<CommentQuery> queryCaptor;

  @BeforeEach
  void setupServices() {
    Mockito.lenient().when(serviceRegistry.commentServices(any())).thenReturn(commentServices);
    Mockito.lenient()
        .when(serviceRegistry.processInstanceServices(any()))
        .thenReturn(processInstanceServices);
    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_DEFAULT_TENANT);
  }

  @Test
  void shouldCreateComment() {
    // given
    when(commentServices.createComment(any(CommentCreateRequest.class), any()))
        .thenReturn(
            CompletableFuture.completedFuture(
                new CreatedComment(42L, new CommentRecord().setProcessInstanceKey(1L))));

    // when / then
    webClient
        .post()
        .uri(COMMENTS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(
            """
            {"content": "Called the customer."}""")
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .json(
            """
            {"commentKey": "42", "processInstanceKey": "1"}""",
            JsonCompareMode.STRICT);

    verify(commentServices).createComment(createRequestCaptor.capture(), any());
    assertThat(createRequestCaptor.getValue())
        .isEqualTo(new CommentCreateRequest(1L, "Called the customer."));
  }

  @Test
  void shouldRejectBlankComment() {
    webClient
        .post()
        .uri(COMMENTS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(
            """
            {"content": "  "}""")
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectBody()
        .json(
            """
            {
              "type": "about:blank",
              "title": "INVALID_ARGUMENT",
              "status": 400,
              "detail": "No content provided.",
              "instance": "/v2/process-instances/1/comments"
            }""",
            JsonCompareMode.STRICT);

    verify(commentServices, never()).createComment(any(), any());
  }

  @Test
  void shouldRejectTooLongComment() {
    webClient
        .post()
        .uri(COMMENTS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue("{\"content\": \"%s\"}".formatted("a".repeat(10_001)))
        .exchange()
        .expectStatus()
        .isBadRequest();

    verify(commentServices, never()).createComment(any(), any());
  }

  @Test
  void shouldMapNotFoundWhenProcessInstanceIsNotActive() {
    // given
    when(commentServices.createComment(any(CommentCreateRequest.class), any()))
        .thenReturn(
            CompletableFuture.failedFuture(
                new ServiceException("not found", ServiceException.Status.NOT_FOUND)));

    // when / then
    webClient
        .post()
        .uri(COMMENTS_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(
            """
            {"content": "Hello"}""")
        .exchange()
        .expectStatus()
        .isNotFound();
  }

  @Test
  void shouldSearchCommentsOfProcessInstance() {
    // given
    when(commentServices.searchByProcessInstance(eq(1L), any(CommentQuery.class), any()))
        .thenReturn(
            new SearchQueryResult.Builder<CommentEntity>()
                .total(1L)
                .items(
                    List.of(
                        new CommentEntity(
                            42L,
                            1L,
                            7L,
                            "claim",
                            "<default>",
                            "Called the customer.",
                            "demo",
                            CommentCreatorType.USER,
                            OffsetDateTime.parse("2026-12-03T10:15:30Z"))))
                .build());

    // when / then
    webClient
        .post()
        .uri(COMMENTS_SEARCH_URL.formatted("1"))
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(
            """
            {
              "sort": [
                {"field": "creationDate", "order": "DESC"},
                {"field": "creatorId", "order": "ASC"}
              ],
              "filter": {"creatorId": "demo"}
            }""")
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .json(
            """
            {
              "items": [
                {
                  "commentKey": "42",
                  "processInstanceKey": "1",
                  "processDefinitionKey": "7",
                  "processDefinitionId": "claim",
                  "tenantId": "<default>",
                  "content": "Called the customer.",
                  "creatorId": "demo",
                  "creatorType": "USER",
                  "creationDate": "2026-12-03T10:15:30.000Z"
                }
              ],
              "page": {"totalItems": 1}
            }""",
            JsonCompareMode.LENIENT);

    verify(commentServices).searchByProcessInstance(eq(1L), queryCaptor.capture(), any());
    final var query = queryCaptor.getValue();
    assertThat(query.sort().getFieldSortings())
        .extracting(s -> s.field() + " " + s.order())
        .containsExactly("creationDate " + SortOrder.DESC, "creatorId " + SortOrder.ASC);
    assertThat(query.filter().creatorIdOperations()).hasSize(1);
  }
}
