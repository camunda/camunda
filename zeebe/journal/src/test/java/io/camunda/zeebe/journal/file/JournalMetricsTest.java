/*
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.journal.file;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.test.util.logging.RecordingAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class JournalMetricsTest {

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final RecordingAppender recorder = new RecordingAppender();
  private final Logger logger = (Logger) LogManager.getLogger(JournalMetrics.class);

  @BeforeEach
  void setUp() {
    recorder.start();
    logger.addAppender(recorder);
  }

  @AfterEach
  void tearDown() {
    logger.removeAppender(recorder);
    recorder.stop();
  }

  @Test
  void shouldLogJournalFlushAboveSlowThreshold() {
    // given
    final var metrics = new JournalMetrics(meterRegistry, Duration.ofNanos(1), "raft-partition-1");

    // when
    metrics.observeJournalFlush().close();

    // then
    assertThat(meterRegistry.get(JournalMetricsDoc.JOURNAL_FLUSH_TIME.getName()).timer().count())
        .isOne();
    assertThat(recorder.getAppendedEvents())
        .singleElement()
        .satisfies(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getMessage().getFormattedMessage())
                  .startsWith("Flushing journal raft-partition-1 took")
                  .endsWith("which is above the slow threshold of PT0.000000001S");
            });
  }

  @Test
  void shouldNotLogJournalFlushBelowSlowThreshold() {
    // given
    final var metrics = new JournalMetrics(meterRegistry, Duration.ofHours(1), "raft-partition-1");

    // when
    metrics.observeJournalFlush().close();

    // then
    assertThat(meterRegistry.get(JournalMetricsDoc.JOURNAL_FLUSH_TIME.getName()).timer().count())
        .isOne();
    assertThat(recorder.getAppendedEvents()).isEmpty();
  }
}
