/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretStoreMetricsDoc;
import io.camunda.secretstore.SecretStoreMetricsDoc.SecretStoreKeyNames;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * The meters of one HashiCorp Vault store, tagged with its id and type. The physical tenant tag
 * comes from the registry the store is given, see {@link SecretStoreMetricsDoc}.
 */
final class HashiCorpVaultMetrics {

  static final String STORE_TYPE = "hashicorp-vault";

  private final Counter signInFailures;
  private final Counter renewalFailures;

  HashiCorpVaultMetrics(final MeterRegistry registry, final String storeId) {
    final var meter = SecretStoreMetricsDoc.SIGNIN_FAILURES;
    signInFailures =
        Counter.builder(meter.getName())
            .description(meter.getDescription())
            .tag(SecretStoreKeyNames.STORE.asString(), storeId)
            .tag(SecretStoreKeyNames.STORE_TYPE.asString(), STORE_TYPE)
            .register(registry);
    final var renewal = SecretStoreMetricsDoc.TOKEN_RENEWAL_FAILURES;
    renewalFailures =
        Counter.builder(renewal.getName())
            .description(renewal.getDescription())
            .tag(SecretStoreKeyNames.STORE.asString(), storeId)
            .tag(SecretStoreKeyNames.STORE_TYPE.asString(), STORE_TYPE)
            .register(registry);
  }

  /** For a session that nobody scrapes: the meters exist, in a registry that is thrown away. */
  static HashiCorpVaultMetrics unpublished() {
    return new HashiCorpVaultMetrics(new SimpleMeterRegistry(), "default");
  }

  /** One attempt to sign in failed, also one that was held back without asking Vault. */
  void signInFailed() {
    signInFailures.increment();
  }

  /** The renewal of the token failed, or answered without a TTL, so the store signs in again. */
  void renewalFailed() {
    renewalFailures.increment();
  }
}
