/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

/**
 * Which store a log line or a thread belongs to: a cluster runs one store per id and physical
 * tenant, often against the same Vault address.
 *
 * @param physicalTenantId the physical tenant that owns the store
 * @param storeId the store's id within that tenant
 */
record StoreIdentity(String physicalTenantId, String storeId) {

  /** For the code and tests that have no tenant or store to name. */
  static final StoreIdentity DEFAULT = new StoreIdentity("default", "default");

  /** How the store is named in a log line. */
  String describe(final String address) {
    return "HashiCorp Vault store '%s' of physical tenant '%s' for '%s'"
        .formatted(storeId, physicalTenantId, address);
  }

  /** The tail of the names of the store's threads, so a thread dump tells the stores apart. */
  String threadSuffix() {
    return physicalTenantId + "-" + storeId;
  }
}
