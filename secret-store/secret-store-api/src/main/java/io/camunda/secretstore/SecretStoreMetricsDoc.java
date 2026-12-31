/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore;

import io.micrometer.common.docs.KeyName;
import io.micrometer.core.instrument.Meter.Type;
import io.micrometer.core.instrument.docs.MeterDocumentation;

/**
 * Meters a {@link SecretStore} publishes about its own connection to the backend, as opposed to the
 * {@link SecretCacheMetricsDoc cache} in front of it and the engine's {@code
 * camunda.secret.resolution.*} meters behind it.
 *
 * <p>A store that signs in to its backend with a short-lived token (Azure Key Vault and HashiCorp
 * Vault) registers these once per instance. The Azure store removes them when it is closed; the
 * HashiCorp Vault store leaves them in the registry of its physical tenant, which drops them when
 * the tenant's registry is closed. A store that does not sign in, such as the env or file store,
 * emits none of them.
 *
 * <p>Like {@link SecretCacheMetricsDoc}, this implements Micrometer's own {@link
 * MeterDocumentation} rather than the repository's {@code ExtendedMeterDocumentation}, to keep
 * {@code zeebe-util} out of every store implementation.
 */
@SuppressWarnings("NullableProblems")
public enum SecretStoreMetricsDoc implements MeterDocumentation {
  /** Failed attempts of a secret store to sign in to its backend */
  SIGNIN_FAILURES {
    @Override
    public String getDescription() {
      return "Number of failed attempts of a secret store to sign in to its backend, per store. "
          + "Every failed attempt is counted, including a background refresh that fails while "
          + "the previous token is still valid, and an attempt that fails without calling the "
          + "backend, such as a retry the store holds back because the credential the backend "
          + "refused has not changed: that is the warning before resolutions start failing, so "
          + "alert on any sustained increase rather than waiting for "
          + "camunda.secret.resolution.outcome to report the store unavailable. The log names "
          + "the sign-in method and the reason, once when sign-in starts failing and once when it "
          + "recovers.";
    }

    @Override
    public String getName() {
      return "camunda.secret.store.signin.failures";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {SecretStoreKeyNames.STORE, SecretStoreKeyNames.STORE_TYPE};
    }
  },
  /** Failed renewals of the token a secret store signed in with, HashiCorp Vault only */
  TOKEN_RENEWAL_FAILURES {
    @Override
    public String getDescription() {
      return "Number of failed attempts of a secret store to renew the token it signed in with, "
          + "per store. A failed renewal makes the store sign in again, which succeeds without "
          + "the operator noticing: this counter is the only sign that Vault expires or revokes "
          + "tokens earlier than the store expects. A sign-in that fails after it is counted on "
          + "camunda.secret.store.signin.failures as well. Only the HashiCorp Vault store emits "
          + "it; the Azure Key Vault store does not renew a token of its own.";
    }

    @Override
    public String getName() {
      return "camunda.secret.store.token.renewal.failures";
    }

    @Override
    public Type getType() {
      return Type.COUNTER;
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {SecretStoreKeyNames.STORE, SecretStoreKeyNames.STORE_TYPE};
    }
  },
  /** Seconds the token a secret store signed in with is still valid, HashiCorp Vault only */
  TOKEN_REMAINING {
    @Override
    public String getDescription() {
      return "Seconds until the token a secret store signed in with expires, per store, as of the "
          + "last time Vault said how long it lives. The store renews the token after two thirds "
          + "of that time, so a value that keeps falling towards 0 means renewals and sign-ins "
          + "are failing. Not a number (NaN) while the store has no token yet, for a token it "
          + "was given and never renews or one that does not expire, and after it is closed. "
          + "Only the HashiCorp Vault store emits it.";
    }

    @Override
    public String getName() {
      return "camunda.secret.store.token.remaining";
    }

    @Override
    public Type getType() {
      return Type.GAUGE;
    }

    @Override
    public String getBaseUnit() {
      return "seconds";
    }

    @Override
    public KeyName[] getKeyNames() {
      return new KeyName[] {SecretStoreKeyNames.STORE, SecretStoreKeyNames.STORE_TYPE};
    }
  };

  /** Returns the description (also known as {@code help} in some systems) for the given meter. */
  public abstract String getDescription();

  @SuppressWarnings("NullableProblems")
  public enum SecretStoreKeyNames implements KeyName {
    /**
     * The ID of the store, as the operator configured it under {@code
     * camunda.secrets.stores.<type>.<id>}. The same key as {@link
     * SecretCacheMetricsDoc.SecretCacheKeyNames#STORE}, so a dashboard can join a store's sign-in
     * failures with its cache and resolution meters.
     *
     * <p>A store ID is only unique within one physical tenant: the Spring wiring hands each store a
     * registry tagged with its physical tenant ID.
     */
    STORE("store"),
    /**
     * The type of the store, for example {@code azure}: the {@code <type>} segment of {@code
     * camunda.secrets.stores.<type>.<id>}.
     */
    STORE_TYPE("storeType");

    private final String key;

    SecretStoreKeyNames(final String key) {
      this.key = key;
    }

    @Override
    public String asString() {
      return key;
    }
  }
}
