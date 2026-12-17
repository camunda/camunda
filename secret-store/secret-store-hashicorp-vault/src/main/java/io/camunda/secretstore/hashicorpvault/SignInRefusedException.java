/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

/**
 * Vault answered a sign-in with 400, 401 or 403: it did not accept the credential, or has locked
 * the role out, so asking again with the same credential will not help and may make it worse.
 * Holds no part of Vault's answer, only the status.
 */
final class SignInRefusedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  SignInRefusedException(final String message) {
    super(message);
  }
}
