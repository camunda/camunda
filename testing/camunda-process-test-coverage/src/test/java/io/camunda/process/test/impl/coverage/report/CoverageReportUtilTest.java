/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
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
package io.camunda.process.test.impl.coverage.report;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.process.test.api.coverage.model.ImmutableCoverageReport;
import io.camunda.process.test.api.coverage.model.ImmutableCoverageRunReport;
import io.camunda.process.test.api.coverage.model.ImmutableCoverageSuiteReport;
import org.junit.jupiter.api.Test;

class CoverageReportUtilTest {

  private static final String MALICIOUS_NAME = "</script><img src=x onerror=alert(1)>";

  @Test
  void shouldNotBreakOutOfScriptElementWithFreeformNames() throws Exception {
    // given
    final ImmutableCoverageReport report =
        ImmutableCoverageReport.builder()
            .addSuites(
                ImmutableCoverageSuiteReport.builder()
                    .id(MALICIOUS_NAME)
                    .name(MALICIOUS_NAME)
                    .addRuns(
                        ImmutableCoverageRunReport.builder()
                            .name(MALICIOUS_NAME)
                            .displayName(MALICIOUS_NAME)
                            .build())
                    .build())
            .build();

    // when
    final String html = CoverageReportUtil.toHtml(report);

    // then
    assertThat(html).doesNotContain(MALICIOUS_NAME).doesNotContain("<img src=x");

    // and the escaped names are still the same strings once the data is parsed
    final String json =
        html.substring(
            html.indexOf("window.COVERAGE_DATA = ") + "window.COVERAGE_DATA = ".length(),
            html.indexOf(";\n    </script>"));
    assertThat(new ObjectMapper().readTree(json).at("/suites/0/name").asText())
        .isEqualTo(MALICIOUS_NAME);
  }
}
