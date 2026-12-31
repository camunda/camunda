/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultClients.Context;
import io.github.jopenlibs.vault.VaultException;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks once, when a store is built, that Vault accepts the token the store signed in with, so a
 * wrong address, a policy that lacks {@code auth/token/lookup-self} or a sealed Vault shows in the
 * log before the first secret is resolved.
 *
 * <p>Best effort: the outcome is only logged, and the store is built either way, so a Vault that is
 * down cannot stop the cluster from starting. The check waits for the first sign-in for at most the
 * call timeout and two seconds, and then makes one call, bounded by the call timeout: its worst
 * case is about twice the call timeout, which the configuration store's build pays too.
 *
 * <p>Logs one INFO line on success and one WARN line when Vault does not accept the token. A failed
 * sign-in is not repeated: the session has logged its WARN naming the method and the reason by the
 * time the check learns of it. The check is counted on neither of the store's counters, which are
 * about the sign-in and the renewal of the token.
 */
@FunctionalInterface
interface StartupCheck {

  Logger LOG = LoggerFactory.getLogger(StartupCheck.class);

  /** For tests that are about something else, and must not call Vault a second time. */
  StartupCheck NONE = (session, clients, config, identity) -> {};

  /** Never throws an {@link Exception}: it is logged, and the store is built. */
  void run(
      HashiCorpVaultSession session,
      HashiCorpVaultClients clients,
      HashiCorpVaultStoreConfig config,
      StoreIdentity identity);

  /** The check a store runs when it is built. */
  static void probe(
      final HashiCorpVaultSession session,
      final HashiCorpVaultClients clients,
      final HashiCorpVaultStoreConfig config,
      final StoreIdentity identity) {
    final var store = identity.describe(config.address());
    try {
      check(session, clients, config.callTimeout(), store);
    } catch (final RuntimeException e) {
      // only the type: a message may quote what Vault answered
      LOG.warn(
          "{} could not check its access to Vault ({}). The cluster starts anyway",
          store,
          e.getClass().getSimpleName());
    }
  }

  /** Saturates: a call timeout validation allows may be too long to add two seconds to. */
  static Duration withTwoSeconds(final Duration callTimeout) {
    final var noLimit = Duration.ofSeconds(Long.MAX_VALUE / 2);
    return callTimeout.compareTo(noLimit) > 0 ? callTimeout : callTimeout.plusSeconds(2);
  }

  private static void check(
      final HashiCorpVaultSession session,
      final HashiCorpVaultClients clients,
      final Duration callTimeout,
      final String store) {
    final Boolean signedIn;
    try {
      signedIn = session.awaitFirstSignIn(withTwoSeconds(callTimeout));
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      LOG.info("The startup check of {} was interrupted before it signed in", store);
      return;
    }
    if (signedIn == null) {
      LOG.warn(
          "{} is still signing in, after the call timeout of {} and two seconds. The cluster starts"
              + " anyway, and the store logs how its sign-in ends",
          store,
          callTimeout.toMillis() + " ms");
      return;
    }
    if (!signedIn) {
      // the session has logged why, and logs it again only if it changes
      LOG.debug("{} did not sign in, so its access is not checked", store);
      return;
    }
    try {
      clients.lookupSelf(session.client());
      LOG.info("{} can reach Vault, and Vault accepts its token", store);
    } catch (final VaultException e) {
      LOG.warn(
          "{} cannot use its token: {}. The cluster starts anyway, and the store is not checked again",
          store,
          clients.describe(Context.LOOKUP, e));
    } catch (final SecretStoreUnavailableException e) {
      // our own message: it names the call and the reason, never Vault's answer
      LOG.warn("{} cannot check its token: {}. The cluster starts anyway", store, e.getMessage());
    }
  }
}
