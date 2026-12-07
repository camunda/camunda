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

import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.response.Case;
import io.camunda.client.api.search.response.CaseStage;
import io.camunda.client.impl.util.EnumUtil;
import io.camunda.client.protocol.rest.CaseResult;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

public class CaseImpl implements Case {

  private final long caseKey;
  private final long processInstanceKey;
  private final String processDefinitionId;
  private final String tenantId;
  private final String businessId;
  private final String title;
  private final CaseState state;
  private final List<CaseStage> stages;

  public CaseImpl(final CaseResult result) {
    caseKey = Long.parseLong(result.getCaseKey());
    processInstanceKey = Long.parseLong(result.getProcessInstanceKey());
    processDefinitionId = result.getProcessDefinitionId();
    tenantId = result.getTenantId();
    businessId = result.getBusinessId();
    title = result.getTitle();
    state = EnumUtil.convert(result.getState(), CaseState.class);
    stages =
        result.getStages() != null
            ? result.getStages().stream().map(CaseStageImpl::new).collect(Collectors.toList())
            : Collections.emptyList();
  }

  @Override
  public long getCaseKey() {
    return caseKey;
  }

  @Override
  public long getProcessInstanceKey() {
    return processInstanceKey;
  }

  @Override
  public String getProcessDefinitionId() {
    return processDefinitionId;
  }

  @Override
  public String getTenantId() {
    return tenantId;
  }

  @Override
  public String getBusinessId() {
    return businessId;
  }

  @Override
  public String getTitle() {
    return title;
  }

  @Override
  public CaseState getState() {
    return state;
  }

  @Override
  public List<CaseStage> getStages() {
    return stages;
  }
}
