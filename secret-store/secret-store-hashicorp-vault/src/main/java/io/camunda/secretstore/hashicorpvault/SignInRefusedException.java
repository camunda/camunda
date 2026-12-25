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
 * the role out, so asking again with the same credential will not help and may make it worse. Also
 * thrown when the session does not ask Vault at all, either because it holds a credential Vault
 * refused back until the cool-down is over, or because a replacement has not yet been seen by two
 * checks in a row. Holds no part of Vault's answer, only the status.
 */
final class SignInRefusedException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final boolean heldBack;

  SignInRefusedException(final String message) {
    this(message, false);
  }

  /**
   * @param heldBack the session did not ask Vault, so there is no new refusal to report; either a
   *     refused credential waits for its cool-down, or a replacement waits for its second check
   */
  SignInRefusedException(final String message, final boolean heldBack) {
    super(message);
    this.heldBack = heldBack;
  }

  boolean heldBack() {
    return heldBack;
  }
}
