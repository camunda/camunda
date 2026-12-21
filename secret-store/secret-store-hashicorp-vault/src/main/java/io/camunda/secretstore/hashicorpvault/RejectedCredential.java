/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Says whether to send an AppRole secret_id, so that one store does not get its role locked out:
 * Vault locks a role out after a few refused sign-ins, for every node that uses it, and forgets
 * them only after a quiet period. Keeps SHA-256 fingerprints only.
 *
 * <ol>
 *   <li>Until Vault has refused a secret_id, whatever the file holds is sent.
 *   <li>A secret_id Vault refused is sent again only once the cool-down has passed since the last
 *       attempt with any secret_id, so alternating values cannot keep the role from its quiet
 *       period. The refused values are kept until a sign-in succeeds.
 *   <li>Any other secret_id is sent once two checks in a row saw it, so that a file caught while it
 *       is being rewritten is not counted as an attempt.
 * </ol>
 *
 * <p>Limits, not bugs: each new secret_id Vault sees counts as an attempt, so five different wrong
 * ones within the lockout's counter reset still lock the role; a new secret_id that times out or
 * gets a 503 is retried on the normal backoff, as the first sign-in is, so that a sealed Vault does
 * not hold it back for 15 minutes; the 15 minutes are Vault's defaults, which an operator may have
 * tuned on the mount; and it is per store and per node, forgotten at a restart.
 *
 * <p>Used from the session thread only, which holds while re-signing in after a failed renewal
 * stays on it (camunda/camunda#71201, camunda/camunda#71202).
 */
final class RejectedCredential {

  private final Duration coolDown;
  private final List<byte[]> refused = new ArrayList<>();
  private long lastAttempt;
  private byte @Nullable [] seen;

  RejectedCredential(final Duration coolDown) {
    this.coolDown = coolDown;
  }

  /**
   * What to do with a credential checked at {@code nowNanos} ({@link System#nanoTime()}). On {@link
   * Check#SEND} the caller sends it now.
   */
  Check check(final String credential, final long nowNanos) {
    final var current = fingerprint(credential);
    if (refused.isEmpty()) {
      return send(nowNanos);
    }
    if (isRefused(current)) {
      seen = null;
      return nowNanos - lastAttempt >= coolDown.toNanos() ? send(nowNanos) : Check.UNCHANGED;
    }
    final var previous = seen;
    seen = current;
    return previous != null && MessageDigest.isEqual(previous, current)
        ? send(nowNanos)
        : Check.CHANGED;
  }

  /** Vault refused {@code credential} at {@code nowNanos}. */
  void refused(final String credential, final long nowNanos) {
    final var current = fingerprint(credential);
    if (!isRefused(current)) {
      refused.add(current);
    }
    lastAttempt = nowNanos;
    seen = null;
  }

  /** The credential could not be read, so a changed one seen before is no longer two in a row. */
  void unreadable() {
    seen = null;
  }

  /** Vault accepted a credential. */
  void accepted() {
    refused.clear();
    seen = null;
  }

  private Check send(final long nowNanos) {
    // seen stays: if the attempt times out or gets a 503, the next check sends it again
    lastAttempt = nowNanos;
    return Check.SEND;
  }

  private boolean isRefused(final byte[] fingerprint) {
    for (final var known : refused) {
      if (MessageDigest.isEqual(known, fingerprint)) {
        return true;
      }
    }
    return false;
  }

  private static byte[] fingerprint(final String credential) {
    try {
      return MessageDigest.getInstance("SHA-256")
          .digest(credential.getBytes(StandardCharsets.UTF_8));
    } catch (final NoSuchAlgorithmException e) {
      throw new IllegalStateException("Every JDK has SHA-256", e);
    }
  }

  enum Check {
    SEND,
    /** A secret_id Vault refused, within the quiet period. */
    UNCHANGED,
    /** A secret_id Vault did not refuse, seen for the first time. */
    CHANGED
  }
}
