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
import io.camunda.optimize.dto.optimize.UserDto;
import io.camunda.optimize.dto.optimize.query.IdentitySearchResultResponseDto;
import io.camunda.optimize.service.security.AuthCookieService;
import io.camunda.optimize.service.security.CCSMTokenService;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * The users of a Self-Managed Optimize that runs without Management Identity. Nobody can be looked
 * up, so a user is whatever was entered: the id of a collection member, the email address of a
 * process owner. Every entered value is taken as an existing user, which is why a typo is not
 * caught here.
 *
 * <p>An entered email address is also where that user's emails go. Any other value, such as the
 * user id of an owner set while Management Identity was still on, has no email address.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class EnteredIdentityService extends AbstractIdentityService {

  private static final Pattern EMAIL_ADDRESS = Pattern.compile("[^@\\s]+@[^@\\s]+");

  private final CCSMTokenService ccsmTokenService;

  public EnteredIdentityService(
      final ConfigurationService configurationService, final CCSMTokenService ccsmTokenService) {
    super(configurationService);
    this.ccsmTokenService = ccsmTokenService;
  }

  @Override
  public Optional<UserDto> getUserById(final String userId) {
    if (StringUtils.isBlank(userId)) {
      return Optional.empty();
    }
    final String email = EMAIL_ADDRESS.matcher(userId).matches() ? userId : null;
    return Optional.of(new UserDto(userId, userId, email, List.of()));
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
  public boolean looksUsersUp() {
    return false;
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
    // Same answer as with Management Identity, where the lookup itself enforced who may see whom.
    // Here nothing is looked up, so there is no information about another user to protect.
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
}
