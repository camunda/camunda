/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.secretstore.refresh.RefreshableClient;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class RefreshableClientsTest {

  private final RefreshableClients clients = new RefreshableClients();
  private final RefreshableClient client = new NamedClient();

  @Test
  void shouldRejectAClientThatIsAlreadyRegistered() {
    // given
    clients.register("tenanta", client);

    // when / then
    assertThatThrownBy(() -> clients.register("tenanta", client))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("The named client of physical tenant 'tenanta' is already registered");
    assertThat(clients.forPhysicalTenant("tenanta")).containsOnlyKeys(client);
  }

  @Test
  void shouldKeepAClientRegisteredAgainWhenItsEarlierRegistrationIsClosedAgain() throws Exception {
    // given
    final var earlier = clients.register("tenanta", client);
    earlier.close();
    clients.register("tenanta", client);

    // when
    earlier.close();

    // then
    assertThat(clients.forPhysicalTenant("tenanta")).containsOnlyKeys(client);
  }

  private static final class NamedClient implements RefreshableClient {

    @Override
    public String name() {
      return "named";
    }

    @Override
    public Set<String> properties() {
      return Set.of();
    }

    @Override
    public void refresh(final Map<String, String> values) {}
  }
}
