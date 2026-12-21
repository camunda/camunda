/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.alert;

import static java.util.stream.Collectors.toSet;

import io.camunda.optimize.service.exceptions.OptimizeAlertEmailValidationException;
import io.camunda.optimize.service.identity.EnteredIdentityService;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import java.util.List;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Accepts alert recipients that are email addresses. Without Management Identity there is no user
 * to check an address against, so only its form can be checked.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class EnteredAlertRecipientValidator implements AlertRecipientValidator {

  @Override
  public void validateAlertRecipientEmailAddresses(final List<String> emails) {
    final Set<String> invalidEmails =
        emails.stream()
            .filter(StringUtils::isNotBlank)
            .map(String::trim)
            .filter(email -> !EnteredIdentityService.isEmailAddress(email))
            .collect(toSet());
    if (!invalidEmails.isEmpty()) {
      throw new OptimizeAlertEmailValidationException(invalidEmails);
    }
  }
}
