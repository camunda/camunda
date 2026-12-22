/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest.SearchQueryPage;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.rest.providers.JsonExceptionMapper;
import io.camunda.optimize.service.security.access.GroupAdminService;
import io.camunda.optimize.service.security.access.MappingRuleAdminService;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class GroupAdminRestServiceTest {

  private final GroupAdminService service = mock(GroupAdminService.class);
  private final MappingRuleAdminService mappingRuleService = mock(MappingRuleAdminService.class);
  private final MockMvc mvc =
      MockMvcBuilders.standaloneSetup(new GroupAdminRestService(service, mappingRuleService))
          .setControllerAdvice(new JsonExceptionMapper())
          .build();

  @Test
  void shouldAnswerACreatedGroupWith201() throws Exception {
    // given
    final GroupDto group = new GroupDto("finance", "Finance", null);
    when(service.createGroup(any())).thenReturn(group);

    // when / then
    mvc.perform(
            post("/api/admin/groups")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"groupId\":\"finance\",\"name\":\"Finance\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.groupId").value("finance"));
    verify(service).createGroup(group);
  }

  @Test
  void shouldAnswerADeletedGroupWith204() throws Exception {
    // when / then
    mvc.perform(delete("/api/admin/groups/finance")).andExpect(status().isNoContent());
    verify(service).deleteGroup("finance");
  }

  @Test
  void shouldAddTheMemberGivenInThePath() throws Exception {
    // when / then
    mvc.perform(put("/api/admin/groups/finance/clients/reporting"))
        .andExpect(status().isNoContent());
    verify(service).addMember("finance", EntityType.CLIENT, "reporting");
  }

  @Test
  void shouldRemoveTheMemberGivenInThePath() throws Exception {
    // when / then
    mvc.perform(delete("/api/admin/groups/finance/mapping-rules/rule-1"))
        .andExpect(status().isNoContent());
    verify(service).removeMember("finance", EntityType.MAPPING_RULE, "rule-1");
  }

  @Test
  void shouldSearchThePageOfGroupsGivenInTheBody() throws Exception {
    // given
    when(service.getGroups(new SearchQueryRequest(new SearchQueryPage(20, 10))))
        .thenReturn(new SearchQueryResult<>(List.of(), 25L));

    // when / then
    mvc.perform(
            post("/api/admin/groups/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"page\":{\"from\":20,\"limit\":10}}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.page.totalItems").value(25))
        .andExpect(jsonPath("$.page.hasMoreTotalItems").value(false))
        .andExpect(jsonPath("$.page.startCursor").value((Object) null))
        .andExpect(jsonPath("$.page.endCursor").value((Object) null));
  }

  @Test
  void shouldRejectAPageThatEndsPastTheResultWindow() throws Exception {
    // when / then
    mvc.perform(
            post("/api/admin/groups/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"page\":{\"from\":9999,\"limit\":2}}"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }

  @Test
  void shouldRejectANegativePageStart() throws Exception {
    // when / then
    mvc.perform(
            post("/api/admin/groups/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"page\":{\"from\":-1,\"limit\":10}}"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(service);
  }

  @Test
  void shouldReturnTheMappingRulesOfTheGroupInFull() throws Exception {
    // given
    when(service.getMemberIds("finance", EntityType.MAPPING_RULE)).thenReturn(List.of("mr"));
    when(mappingRuleService.getMappingRules(List.of("mr"), new SearchQueryRequest()))
        .thenReturn(
            new SearchQueryResult<>(
                List.of(new MappingRuleDto("mr", "groups", "devs", "Devs")), 1L));

    // when / then
    mvc.perform(
            post("/api/admin/groups/finance/mapping-rules/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].claimName").value("groups"))
        .andExpect(jsonPath("$.page.totalItems").value(1));
  }

  @Test
  void shouldSearchThePageOfMembersOfTheTypeInThePath() throws Exception {
    // given
    when(service.getMembers(
            "finance", EntityType.USER, new SearchQueryRequest(new SearchQueryPage(0, 10))))
        .thenReturn(
            new SearchQueryResult<>(List.of(new GroupMemberDto(EntityType.USER, "alice")), 1L));

    // when / then
    mvc.perform(
            post("/api/admin/groups/finance/users/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"page\":{\"from\":0,\"limit\":10}}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].username").value("alice"))
        .andExpect(jsonPath("$.items[0].memberType").doesNotExist())
        .andExpect(jsonPath("$.page.totalItems").value(1));
  }

  @Test
  void shouldNotRouteAMemberTypeGroupsDoNotHave() throws Exception {
    // when / then
    mvc.perform(put("/api/admin/groups/finance/roles/ops")).andExpect(status().isNotFound());
    verifyNoInteractions(service);
  }

  @Test
  void shouldUpdateTheGroupOfThePath() throws Exception {
    // given
    when(service.updateGroup(new GroupDto("finance", "Finance EU", null)))
        .thenReturn(new GroupDto("finance", "Finance EU", null));

    // when / then
    mvc.perform(
            put("/api/admin/groups/finance")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"groupId\":\"other\",\"name\":\"Finance EU\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.groupId").value("finance"));
    verify(service).updateGroup(new GroupDto("finance", "Finance EU", null));
  }
}
