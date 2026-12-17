/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.alert;

import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import java.util.List;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Accepts every alert recipient as entered. Without Management Identity there is no user list to
 * check an email address against.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class EnteredAlertRecipientValidator implements AlertRecipientValidator {

  @Override
  public void validateAlertRecipientEmailAddresses(final List<String> emailAddresses) {
    // nothing to check against
  }
}
