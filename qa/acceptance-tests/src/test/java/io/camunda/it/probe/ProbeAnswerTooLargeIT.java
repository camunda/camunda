/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.probe;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ProbeOutcome;
import io.camunda.client.api.response.ProbeResult;
import io.camunda.client.api.worker.probe.ProbeAnswer;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/**
 * An answer too large for one log batch must not leave the client waiting for the deadline: the
 * worker gets 413 and the Java client answers ERROR in its place (AT20, D53). The broker runs with
 * a small maximum message size so that a modest answer is enough.
 *
 * <p>The engine writes the answer's data twice, in the ANSWER command and in the RESPOND that
 * carries it to the client, while ANSWERED and RESPOND carry the worker name. So an answer whose
 * request fits fails to fit the batch when the worker name is long, which is how this test reaches
 * the 413. An answer larger than the maximum message size itself is refused by the gateway with 400
 * before it reaches the engine, and does not take this path.
 */
@ZeebeIntegration
final class ProbeAnswerTooLargeIT {

  private static final DataSize MAX_MESSAGE_SIZE = DataSize.ofKilobytes(64);
  private static final int LONG_WORKER_NAME_LENGTH = 20 * 1024;

  /** Long enough that only the worker's ERROR answer can end the probe before it. */
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

  @TestZeebe(purgeAfterEach = false)
  private static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withUnauthenticatedAccess()
          .withClusterConfig(c -> c.getNetwork().setMaxMessageSize(MAX_MESSAGE_SIZE));

  @AutoClose
  private final CamundaClient client = BROKER.newClientBuilder().preferRestOverGrpc(true).build();

  private final String probeId = "validate-configuration/too-large:" + UUID.randomUUID();

  @Test
  void shouldAnswerErrorAtOnceWhenTheAnswerDoesNotFitInALogBatch() {
    // given - a worker whose answer fits a request but, with its worker name, not a log batch
    final String blob = "x".repeat((int) (MAX_MESSAGE_SIZE.toBytes() - LONG_WORKER_NAME_LENGTH));
    try (final var ignored =
        client
            .newProbeWorker()
            .probeId(probeId, probe -> ProbeAnswer.ok(Map.of("blob", blob)))
            .name("w".repeat(LONG_WORKER_NAME_LENGTH))
            .open()) {

      // when
      final ProbeResult result =
          client
              .newCreateProbeCommand()
              .probeId(probeId)
              .input("={region: \"eu-west-1\"}")
              .requestTimeout(REQUEST_TIMEOUT)
              .send()
              .join();

      // then the client gets the worker's ERROR answer, not a time-out at the deadline
      assertThat(result.getOutcome()).isEqualTo(ProbeOutcome.ERROR);
      assertThat(result.getMessage()).isEqualTo("The answer is too large.");
    }
  }
}
