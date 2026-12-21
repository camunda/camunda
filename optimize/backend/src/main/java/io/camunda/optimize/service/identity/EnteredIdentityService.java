/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.identity;

import io.camunda.optimize.dto.optimize.GroupDto;
import io.camunda.optimize.dto.optimize.IdentityDto;
import io.camunda.optimize.dto.optimize.IdentityWithMetadataResponseDto;
import io.camunda.optimize.dto.optimize.UserDto;
import io.camunda.optimize.dto.optimize.query.IdentitySearchResultResponseDto;
import io.camunda.optimize.service.security.AuthCookieService;
import io.camunda.optimize.service.security.CCSMTokenService;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * The users of a Self-Managed Optimize whose access store decides access, which has no Management
 * Identity to look users up in. A user is the value someone entered, and has an email address only
 * when that value is one.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class EnteredIdentityService extends AbstractIdentityService {

  private final CCSMTokenService ccsmTokenService;

  public EnteredIdentityService(
      final ConfigurationService configurationService, final CCSMTokenService ccsmTokenService) {
    super(configurationService);
    this.ccsmTokenService = ccsmTokenService;
  }

  public static boolean isEmailAddress(final String value) {
    try {
      new InternetAddress(value, true);
      return value.contains("@");
    } catch (final AddressException e) {
      return false;
    }
  }

  @Override
  public Optional<UserDto> getUserById(final String userId) {
    return Optional.of(enteredUser(userId));
  }

  @Override
  public Optional<UserDto> getCurrentUserById(
      final String userId, final HttpServletRequest request) {
    return Optional.ofNullable(request.getCookies())
        .flatMap(
            cookies ->
                AuthCookieService.extractJoinedCookieValueFromCookies(List.of(cookies))
                    .map(cookie -> ccsmTokenService.getUserInfoFromToken(userId, cookie)));
  }

  @Override
  public Optional<GroupDto> getGroupById(final String groupId) {
    return Optional.empty();
  }

  @Override
  public List<GroupDto> getAllGroupsOfUser(final String userId) {
    return List.of();
  }

  @Override
  public boolean isUserAuthorizedToAccessIdentity(final String userId, final IdentityDto identity) {
    // nothing is looked up, so there is no information about another user to protect
    return true;
  }

  @Override
  public IdentitySearchResultResponseDto searchForIdentitiesAsUser(
      final String userId,
      final String searchString,
      final int maxResults,
      final boolean excludeUserGroups) {
    return new IdentitySearchResultResponseDto(List.of());
  }

  @Override
  public List<IdentityWithMetadataResponseDto> getUsersById(final Set<String> userIds) {
    return userIds.stream()
        .map(EnteredIdentityService::enteredUser)
        .map(IdentityWithMetadataResponseDto.class::cast)
        .toList();
  }

  @Override
  public List<IdentityWithMetadataResponseDto> getGroupsById(final Set<String> groupIds) {
    return List.of();
  }

  private static UserDto enteredUser(final String value) {
    return new UserDto(value, value, isEmailAddress(value) ? value : null, List.of());
  }
}
