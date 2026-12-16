/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.clusteradmin;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/**
 * Binds and validates the statically configured cluster-admin Basic Auth users from {@code
 * camunda.security.cluster-admin.basic.users}.
 *
 * <p>An empty or entirely absent configuration is a legitimate, silently-accepted state (no
 * cluster-admin Basic users provisioned yet) — only a malformed entry (duplicate name, blank name
 * or password) fails startup.
 */
public final class ClusterAdminBasicAuthProperties {

  private static final String USERS_PROPERTY = "camunda.security.cluster-admin.basic.users";

  // Written reflectively when its secret references are resolved.
  private List<ClusterAdminUser> users;

  private ClusterAdminBasicAuthProperties(final List<ClusterAdminUser> users) {
    this.users = users;
  }

  /**
   * Binds the configured cluster-admin Basic Auth users and validates them.
   *
   * @param environment the Spring {@link Environment} to bind from
   * @return the validated configured users
   * @throws IllegalStateException if any entry has a blank/missing {@code name} or {@code
   *     password}, or if two entries share the same {@code name}
   */
  public static ClusterAdminBasicAuthProperties loadAndValidate(final Environment environment) {
    final List<ClusterAdminUser> users =
        Binder.get(environment)
            .bind(USERS_PROPERTY, Bindable.listOf(ClusterAdminUser.class))
            .orElse(List.of());
    validate(users);
    return new ClusterAdminBasicAuthProperties(users);
  }

  public List<ClusterAdminUser> getUsers() {
    return users;
  }

  /**
   * Validates the users again, after their secret references are resolved.
   *
   * @throws IllegalStateException as {@link #loadAndValidate}
   */
  public void validate() {
    validate(users);
  }

  // names and passwords may come from secret references, so the messages name entries by index
  private static void validate(final List<ClusterAdminUser> users) {
    final Map<String, Integer> indexByName = new HashMap<>();
    for (int i = 0; i < users.size(); i++) {
      final ClusterAdminUser user = users.get(i);
      if (user.name() == null || user.name().isBlank()) {
        throw new IllegalStateException(
            "%s[%d] has a blank or missing 'name'".formatted(USERS_PROPERTY, i));
      }
      if (user.password() == null || user.password().isBlank()) {
        throw new IllegalStateException(
            "%s[%d] has a blank or missing 'password'".formatted(USERS_PROPERTY, i));
      }
      final Integer duplicate = indexByName.putIfAbsent(user.name(), i);
      if (duplicate != null) {
        throw new IllegalStateException(
            "%s[%d] has the same name as %s[%d]"
                .formatted(USERS_PROPERTY, i, USERS_PROPERTY, duplicate));
      }
    }
  }
}
