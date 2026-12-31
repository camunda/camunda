/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.util.configuration;

import java.util.Arrays;
import java.util.List;

/**
 * The settings of the one-off migration of Management Identity access into the access store, which
 * the 8.10 to 8.11 upgrade runs. They come from the service configuration, not from Spring, because
 * the upgrade runs without a Spring context.
 */
public class MiMigrationConfiguration {

  private boolean skip;
  private String baseUrl;
  private String tokenUrl;
  private String clientId;
  private String clientSecret;
  private String identityAudience;
  private String scope;
  private String optimizeAudience = "optimize-api";
  private int pageSize = 100;
  private String adminRoles;
  private String listClaims = "groups,roles,wids,amr";
  private String waitTimeout = "5m";
  private boolean dryRun;

  public List<String> adminRoleList() {
    return split(adminRoles);
  }

  public List<String> listClaimList() {
    return split(listClaims);
  }

  private static List<String> split(final String value) {
    return isBlank(value)
        ? List.of()
        : Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
  }

  public static boolean isBlank(final String value) {
    return value == null || value.isBlank();
  }

  public boolean isSkip() {
    return skip;
  }

  public void setSkip(final boolean skip) {
    this.skip = skip;
  }

  public String getBaseUrl() {
    return baseUrl;
  }

  public void setBaseUrl(final String baseUrl) {
    this.baseUrl = baseUrl;
  }

  public String getTokenUrl() {
    return tokenUrl;
  }

  public void setTokenUrl(final String tokenUrl) {
    this.tokenUrl = tokenUrl;
  }

  public String getClientId() {
    return clientId;
  }

  public void setClientId(final String clientId) {
    this.clientId = clientId;
  }

  public String getClientSecret() {
    return clientSecret;
  }

  public void setClientSecret(final String clientSecret) {
    this.clientSecret = clientSecret;
  }

  public String getIdentityAudience() {
    return identityAudience;
  }

  public void setIdentityAudience(final String identityAudience) {
    this.identityAudience = identityAudience;
  }

  public String getScope() {
    return scope;
  }

  public void setScope(final String scope) {
    this.scope = scope;
  }

  public String getOptimizeAudience() {
    return optimizeAudience;
  }

  public void setOptimizeAudience(final String optimizeAudience) {
    this.optimizeAudience = optimizeAudience;
  }

  public int getPageSize() {
    return pageSize;
  }

  public void setPageSize(final int pageSize) {
    this.pageSize = pageSize;
  }

  public String getAdminRoles() {
    return adminRoles;
  }

  public void setAdminRoles(final String adminRoles) {
    this.adminRoles = adminRoles;
  }

  public String getListClaims() {
    return listClaims;
  }

  public void setListClaims(final String listClaims) {
    this.listClaims = listClaims;
  }

  public String getWaitTimeout() {
    return waitTimeout;
  }

  public void setWaitTimeout(final String waitTimeout) {
    this.waitTimeout = waitTimeout;
  }

  public boolean isDryRun() {
    return dryRun;
  }

  public void setDryRun(final boolean dryRun) {
    this.dryRun = dryRun;
  }
}
