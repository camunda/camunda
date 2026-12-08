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
package io.camunda.client.impl.search.response;

import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.response.CaseStage;
import io.camunda.client.impl.util.EnumUtil;
import io.camunda.client.protocol.rest.CaseStageResult;
import java.util.Collections;
import java.util.List;

public class CaseStageImpl implements CaseStage {

  private final String elementId;
  private final String name;
  private final boolean start;
  private final boolean alternative;
  private final CaseStageState state;
  private final List<String> nextStageIds;

  public CaseStageImpl(final CaseStageResult result) {
    elementId = result.getElementId();
    name = result.getName();
    start = Boolean.TRUE.equals(result.getStart());
    alternative = Boolean.TRUE.equals(result.getAlternative());
    state = EnumUtil.convert(result.getState(), CaseStageState.class);
    nextStageIds =
        result.getNextStageIds() != null ? result.getNextStageIds() : Collections.emptyList();
  }

  @Override
  public String getElementId() {
    return elementId;
  }

  @Override
  public String getName() {
    return name;
  }

  @Override
  public boolean isStart() {
    return start;
  }

  @Override
  public boolean isAlternative() {
    return alternative;
  }

  @Override
  public CaseStageState getState() {
    return state;
  }

  @Override
  public List<String> getNextStageIds() {
    return nextStageIds;
  }
}
