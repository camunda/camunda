/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
/**
 * A {@link io.camunda.secretstore.SecretStore} backed by a HashiCorp Vault (or OpenBao) KV secrets
 * engine, version 1 or 2.
 *
 * <p>By default every reference is its own entry, {@code <mount>/<pathPrefix><name>}, with its
 * value in {@code field}. When {@code containerPath} is set, every reference is instead a field of
 * one entry, {@code <mount>/<pathPrefix><containerPath>}.
 *
 * <p>Each store signs in to Vault in the background, with Kubernetes auth, AppRole or a token, and
 * reports itself unavailable until that has worked, and renews the token; see {@link
 * io.camunda.secretstore.hashicorpvault.HashiCorpVaultSession}. No token, {@code secret_id}, role
 * or service account token is ever logged.
 *
 * <p>The store reaches Vault only with its own settings: it never falls back to the host's {@code
 * VAULT_ADDR}, {@code VAULT_TOKEN} or {@code ~/.vault-token}, see {@link
 * io.camunda.secretstore.hashicorpvault.HashiCorpVaultClients}.
 *
 * <p>See {@link io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig} for every setting
 * and its default.
 */
@NullMarked
package io.camunda.secretstore.hashicorpvault;

import org.jspecify.annotations.NullMarked;
