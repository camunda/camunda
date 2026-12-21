/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.secretstore.hashicorpvault.RejectedCredential.Check;
import java.time.Duration;
import org.junit.jupiter.api.Test;

final class RejectedCredentialTest {

  private static final Duration COOL_DOWN = Duration.ofMinutes(15);
  private static final long START = 1_000L;

  private final RejectedCredential rejected = new RejectedCredential(COOL_DOWN);

  @Test
  void shouldSendAnyCredentialWhenNoneWasRefused() {
    // when / then
    assertThat(rejected.check("anything", START)).isEqualTo(Check.SEND);
  }

  @Test
  void shouldNotSendARefusedCredentialAgainWithinTheCoolDown() {
    // given
    rejected.refused("wrong", START);

    // when / then
    assertThat(rejected.check("wrong", START + COOL_DOWN.toNanos() - 1)).isEqualTo(Check.UNCHANGED);
  }

  @Test
  void shouldSendARefusedCredentialAgainOnceTheCoolDownHasPassed() {
    // given
    rejected.refused("wrong", START);

    // when / then
    assertThat(rejected.check("wrong", START + COOL_DOWN.toNanos())).isEqualTo(Check.SEND);
  }

  @Test
  void shouldSendAChangedCredentialOnceTwoChecksInARowSawIt() {
    // given
    rejected.refused("wrong", START);

    // when / then: the first check could have caught a file half written
    assertThat(rejected.check("right", START + 1)).isEqualTo(Check.CHANGED);
    assertThat(rejected.check("right", START + 2)).isEqualTo(Check.SEND);
  }

  @Test
  void shouldNotSendAChangedCredentialThatChangesAgainBetweenChecks() {
    // given
    rejected.refused("wrong", START);

    // when / then
    assertThat(rejected.check("ri", START + 1)).isEqualTo(Check.CHANGED);
    assertThat(rejected.check("right", START + 2)).isEqualTo(Check.CHANGED);
    assertThat(rejected.check("right", START + 3)).isEqualTo(Check.SEND);
  }

  @Test
  void shouldHoldTheRefusedCredentialWhenTheFileFlipsBackToIt() {
    // given: a new value seen once, then the old one again
    rejected.refused("wrong", START);
    rejected.check("right", START + 1);

    // when / then: the refused one is held, and the new one starts counting again
    assertThat(rejected.check("wrong", START + 2)).isEqualTo(Check.UNCHANGED);
    assertThat(rejected.check("right", START + 3)).isEqualTo(Check.CHANGED);
  }

  @Test
  void shouldHoldEveryRefusedCredentialUntilTheCoolDownSinceTheLastAttemptWithAnyOfThem() {
    // given: a file that alternates between two wrong values, each refused in turn
    final var cool = COOL_DOWN.toNanos();
    rejected.refused("wrong", START);
    rejected.refused("also-wrong", START + 10);

    // when / then: the quiet period counts from the last attempt, whichever value it was
    assertThat(rejected.check("wrong", START + cool)).isEqualTo(Check.UNCHANGED);
    assertThat(rejected.check("also-wrong", START + cool)).isEqualTo(Check.UNCHANGED);
    assertThat(rejected.check("wrong", START + 10 + cool - 1)).isEqualTo(Check.UNCHANGED);
    assertThat(rejected.check("wrong", START + 10 + cool)).isEqualTo(Check.SEND);
    // and that attempt starts it again for the other one
    assertThat(rejected.check("also-wrong", START + 10 + cool + 1)).isEqualTo(Check.UNCHANGED);
  }

  @Test
  void shouldNotLetAlternatingRefusedValuesComeCloserThanTheCoolDown() {
    // given: A refused at 0, then B, new, sent after two checks and refused
    final var minute = Duration.ofMinutes(1).toNanos();
    rejected.refused("A", 0);
    assertThat(rejected.check("B", 8 * minute)).isEqualTo(Check.CHANGED);
    assertThat(rejected.check("B", 8 * minute + 1)).isEqualTo(Check.SEND);
    rejected.refused("B", 8 * minute + 1);

    // when / then: A is not tried at 15 minutes, only 15 minutes after B
    assertThat(rejected.check("A", 15 * minute)).isEqualTo(Check.UNCHANGED);
    assertThat(rejected.check("A", 23 * minute + 1)).isEqualTo(Check.SEND);
  }

  @Test
  void shouldCountANewCredentialThatTimedOutAsAnAttemptForTheRefusedOnes() {
    // given: "wrong" was refused, then a new value was sent and gave no answer
    final var minute = Duration.ofMinutes(1).toNanos();
    rejected.refused("wrong", 0);
    rejected.check("new", 8 * minute);
    assertThat(rejected.check("new", 8 * minute + 1)).isEqualTo(Check.SEND);

    // when / then: the refused one is back, but Vault saw an attempt at 8 minutes
    assertThat(rejected.check("wrong", 15 * minute)).isEqualTo(Check.UNCHANGED);
    assertThat(rejected.check("wrong", 23 * minute + 1)).isEqualTo(Check.SEND);
  }

  @Test
  void shouldStillNeedTwoChecksForANewCredentialLongAfterTheRefusal() {
    // given
    rejected.refused("wrong", START);

    // when / then: the refusal is remembered until a sign-in succeeds, however long ago it was
    assertThat(rejected.check("new", START + 100 * COOL_DOWN.toNanos())).isEqualTo(Check.CHANGED);
    assertThat(rejected.check("new", START + 100 * COOL_DOWN.toNanos() + 1)).isEqualTo(Check.SEND);
  }

  @Test
  void shouldSendAConfirmedCredentialAgainWhenTheAttemptGaveNoRefusal() {
    // given: "wrong" was refused, and "new" was seen twice and sent
    rejected.refused("wrong", START);
    assertThat(rejected.check("new", START + 1)).isEqualTo(Check.CHANGED);
    assertThat(rejected.check("new", START + 2)).isEqualTo(Check.SEND);

    // when / then: it timed out or got a 503, so there is no refusal: the next check sends it
    // again, with no second round of two checks
    assertThat(rejected.check("new", START + 3)).isEqualTo(Check.SEND);
  }

  @Test
  void shouldSendAnyCredentialOnceVaultAcceptedOne() {
    // given
    rejected.refused("wrong", START);

    // when
    rejected.accepted();

    // then
    assertThat(rejected.check("wrong", START + 1)).isEqualTo(Check.SEND);
  }

  @Test
  void shouldHoldTheCredentialAgainForTheWholeCoolDownOnceItWasAllowedToBeSent() {
    // given: the cool-down has passed, so the refused credential may be sent again
    final var rejected = new RejectedCredential(Duration.ofMinutes(15));
    rejected.refused("wrong", 0);
    final var passed = Duration.ofMinutes(15).toNanos();
    assertThat(rejected.check("wrong", passed)).isEqualTo(Check.SEND);

    // when: that attempt ends in a timeout or a 503, which does not report a refusal
    // then: it is held for another cool-down, not sent again at the next check
    assertThat(rejected.check("wrong", passed + Duration.ofSeconds(1).toNanos()))
        .isEqualTo(Check.UNCHANGED);
    assertThat(rejected.check("wrong", 2 * passed)).isEqualTo(Check.SEND);
  }

  @Test
  void shouldNeedTwoNewChecksInARowWhenTheCredentialWasUnreadableBetween() {
    // given: a changed credential seen once
    final var rejected = new RejectedCredential(Duration.ofMinutes(15));
    rejected.refused("wrong", 0);
    assertThat(rejected.check("other", 1)).isEqualTo(Check.CHANGED);

    // when: the file could not be read, then holds the same value again
    rejected.unreadable();

    // then: that is a first sighting again, and only the next check sends it
    assertThat(rejected.check("other", 2)).isEqualTo(Check.CHANGED);
    assertThat(rejected.check("other", 3)).isEqualTo(Check.SEND);
  }
}
