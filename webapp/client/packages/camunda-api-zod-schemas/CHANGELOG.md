# Changelog

## v0.0.98

### 🚀 Enhancements

- Add the 8.11 `secret` module: the `listSecrets` endpoint, its request with the optional `filter.status` (a status, or the advanced operators `$eq`, `$neq`, `$exists`, `$in`, `$notIn`, `$like`) and its response ([#68644](https://github.com/camunda/camunda/issues/68644))
- Add the `suspendProcessDefinitions` and `resumeProcessDefinitions` endpoints with their request and response schemas to the 8.11 process definition schemas, with their types ([#65618](https://github.com/camunda/camunda/issues/65618))
- Add the `PROBE` audit log entity type to the 8.11 schemas ([#68871](https://github.com/camunda/camunda/issues/68871))
- Add the nullable `displayName` to the 8.11 user task and user task lookup result schemas, to the user task search filter, and to the user task search sort fields ([#72335](https://github.com/camunda/camunda/issues/72335))
- Add `queryVariableHistory` and `getVariableHistoryItem` to the 8.11 variable schemas, with request and response schemas and types ([#72741](https://github.com/camunda/camunda/issues/72741))
- Add the optional `variableHistory` section, which tells whether changes by users, clients, the engine and unknown sources are recorded, to the 8.11 system configuration schemas and types ([#72744](https://github.com/camunda/camunda/issues/72744))
- Add the optional `includeVariables` to the 8.11 user task search request, and the `variables` array of the named variables to the user task result ([#72350](https://github.com/camunda/camunda/issues/72350))
- Add the optional `traceId` to the 8.11 problem detail schema ([#74240](https://github.com/camunda/camunda/issues/74240))

### ❤️ Contributors

- Ambrose Tan ([@tanjinyi](https://github.com/tanjinyi))
- Helene ([@HeleneW-dot](https://github.com/HeleneW-dot))
- Kevin Cojean ([@kevincojean](https://github.com/kevincojean))
- Lautaro Fernandez ([@fernandezlautaro](https://github.com/fernandezlautaro))
- Mathias Vandaele ([@mathias-vandaele](https://github.com/mathias-vandaele))

## v0.0.97

### 🚀 Enhancements

- Add `authenticatedCurrentUserSchema` and `AuthenticatedCurrentUser` to the 8.11 schemas, for a current user with `isAnonymous` set to `false` and a set `username` ([#66964](https://github.com/camunda/camunda/pull/66964))
- Add the `PROBE` resource type and the `ANSWER` permission to the 8.11 authorization schemas ([#68863](https://github.com/camunda/camunda/issues/68863))
- Add `isWaitStatesEnabled` (deployment) to the 8.11 system configuration schema ([#62186](https://github.com/camunda/camunda/issues/62186))
- Add `$or` to the 8.11 process definition search filter, to match a process definition against alternative groups of filter fields (for example ID or name) in one request [#40123](https://github.com/camunda/camunda/issues/40123)

### 🩹 Fixes

- Accept the anonymous current user of an unprotected API in the 8.10 schema (`isAnonymous`, and a `null` username, display name and email) ([#66964](https://github.com/camunda/camunda/pull/66964))

### 💅 Refactors

- Remove the unused `'element-instances'` default of the required `statisticName` param in `getProcessDefinitionStatistics.getUrl` and `getProcessInstanceStatistics.getUrl` in the 8.8, 8.9, 8.10 and 8.11 schemas ([#70221](https://github.com/camunda/camunda/pull/70221))

### ❤️ Contributors

- Francesco Esposito ([@phoinixi](https://github.com/phoinixi))
- Mathias Vandaele ([@mathias-vandaele](https://github.com/mathias-vandaele))
- Tim Cline ([@timcline](https://github.com/timcline))
- Vinícius Goulart ([@vsgoulart](https://github.com/vsgoulart))
- Karl Heinsen ([@karl-heinsen](https://github.com/karl-heinsen))

## v0.0.96

### 🩹 Fixes

- Mark the process definition id/key of jobs, element instances and sequence flows, the process definition key of correlated message subscriptions, and job `elementId` as nullable in the 8.10 response schemas, matching the spec for legacy documents ([#66159](https://github.com/camunda/camunda/issues/66159))

### ❤️ Contributors

- Houssain Barouni ([@houssain-barouni](https://github.com/houssain-barouni))

## v0.0.95

### 🩹 Fixes

- Add `businessId` to the 8.9, 8.10 and 8.11 process definition statistics filter schemas, matching the spec ([#64678](https://github.com/camunda/camunda/pull/64678))

### ❤️ Contributors

- Francesco Esposito ([@phoinixi](https://github.com/phoinixi))

## v0.0.94

### 🚀 Enhancements

- Add the `8.11` schema version, mirroring 8.10 and adding `isTenantsApiEnabled` (deployment) and `isCamundaGroupsEnabled` (authentication) to the system configuration schema ([#63648](https://github.com/camunda/camunda/pull/63648))

### 🩹 Fixes

- Make `batchOperationType` nullable in the 8.10 and 8.11 batch operation schemas, for legacy Operate batches and documents without a stored type ([#63685](https://github.com/camunda/camunda/pull/63685))

### ⚠️ Breaking Changes

- Rename `jobLease` to `jobLeaseToken` on 8.10 and 8.11 agent instance history items, matching the REST API rename ([#63086](https://github.com/camunda/camunda/pull/63086))

### ❤️ Contributors

- HeleneW-dot ([@HeleneW-dot](https://github.com/HeleneW-dot))
- Nicola Puppa ([@nicpuppa](https://github.com/nicpuppa))
- Victor Ronnerstedt ([@Krypt0r7](https://github.com/Krypt0r7))

## v0.0.93

### 🩹 Fixes

- Add `reasoningTokenCount`, `cacheCreationTokenCount`, and `cacheReadTokenCount` to the 8.10 agent instance metrics and history item metrics schemas [#59320](https://github.com/camunda/camunda/issues/59320)

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.92

### 🚀 Enhancements

- Add `state` field (`ACTIVE`, `DRAINING`, `DELETED`) to the 8.8 and 8.9 process-definition schemas, exposing and enabling filtering on the draining state ([#56988](https://github.com/camunda/camunda/issues/56988))

### ❤️ Contributors

- Ambrose Tan ([@tanjinyi](https://github.com/tanjinyi))

## v0.0.91

### 🚀 Enhancements

- Accept a top-level `$or` clause in the 8.10 user task search filter, matching the other search endpoints ([#59998](https://github.com/camunda/camunda/issues/59998))

### ❤️ Contributors

- Aleksander Dytko ([@aleksander-dytko](https://github.com/aleksander-dytko))

## v0.0.90

### 🩹 Fixes

- Type `AgentInstanceDefinition.systemPrompt` as a content block array instead of a plain string, matching the breaking API change from [#60602](https://github.com/camunda/camunda/pull/60602) ([#60624](https://github.com/camunda/camunda/issues/60624))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.89

### 🩹 Fixes

- Align agent instance types with their latest OpenAPI spec
  - Add `agentDefinitionKey` to agent instances, their search filter, and sort fields
  - Add `CONFIGURATION` to the agent instance history role enum
  - Add `historyItemId`, `tools`, `model`, `provider`, `limits`, and `systemPrompt` to agent instance history items
  - Widen `AgentInstanceObjectContent.object` to accept any JSON value instead of only objects

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.88

### 🚀 Enhancements

- Add single-instance and batch suspend/resume request/response schemas and endpoints, plus `SUSPEND_PROCESS_INSTANCE`/`RESUME_PROCESS_INSTANCE` batch-operation types, to the 8.10 process-instance schemas ([#57534](https://github.com/camunda/camunda/issues/57534))

### ❤️ Contributors

- Francesco Esposito (@phoinixi)

## v0.0.87

### 🚀 Enhancements

- Add `state` field (`ACTIVE`, `DRAINING`, `DELETED`) to the 8.10 process-definition schema, exposing and enabling filtering on the draining state ([#56988](https://github.com/camunda/camunda/issues/56988))

### ❤️ Contributors

- Daniel Kelemen ([@danielkelemen](https://github.com/danielkelemen))

## v0.0.86

### 🩹 Fixes

- Mark `AgentInstanceHistoryItem.loopIteration` as non-nullable in the response schema ([#57399](https://github.com/camunda/camunda/issues/57399))

### ❤️ Contributors

- [@christoph-fricke](https://github.com/christoph-fricke)

## v0.0.85

### 🚀 Enhancements

- Add `creationTime` as a sortable field to the 8.10 jobs search schema, enabling jobs (including execution/task listeners) to be sorted by their creation time ([#58500](https://github.com/camunda/camunda/issues/58500))

### ❤️ Contributors

- [@aleksander-dytko](https://github.com/aleksander-dytko)

## v0.0.84

### 🚀 Enhancements

- Add `SECRET` authorization resource type and `REVEAL` permission ([#58391](https://github.com/camunda/camunda/pull/58391))

### ❤️ Contributors

- [@HeleneW-dot](https://github.com/HeleneW-dot)

## v0.0.83

### 🚀 Enhancements

- Add `suspendedDate` to the 8.10 process-instance schemas — nullable date-time on the `ProcessInstance` result, an advanced date-time filter, and a new sort field — completing the `SUSPENDED` state support added in [#58035](https://github.com/camunda/camunda/pull/58035) ([#58564](https://github.com/camunda/camunda/issues/58564))

### ❤️ Contributors

- [@danielkelemen](https://github.com/danielkelemen)

## v0.0.82

### 🩹 Fixes

- Mark `AgentInstanceHistoryItemMetrics` sub-fields as nullable in preparation for the upcoming API contract change ([#57703](https://github.com/camunda/camunda/issues/57703)). The following fields are now nullable:
  - `inputTokens`
  - `outputTokens`
  - `durationMs`

### ❤️ Contributors

- [@ce-dmelnych](https://github.com/ce-dmelnych)

## v0.0.81

### 🚀 Enhancements

- Rename `iteration` to `loopIteration` in agent instance history schemas (`AgentInstanceHistoryItem`, filter, and sort) ([#56504](https://github.com/camunda/camunda/issues/56504))

### ❤️ Contributors

- [@fabiopaini-camunda](https://github.com/fabiopaini-camunda)

## v0.0.80

### 🚀 Enhancements

- enhance endpoint mapping types ([#56683](https://github.com/camunda/camunda/issues/56683))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.79

### 🚀 Enhancements

- Add wait state statistics endpoint to the 8.10 process-instance schema ([#56422](https://github.com/camunda/camunda/issues/56422))

### ❤️ Contributors

- Daniel Kelemen ([@danielkelemen](https://github.com/danielkelemen))

## v0.0.78

### 🚀 Enhancements

- Add `businessId` property to decision-instance schema ([#52098](https://github.com/camunda/camunda/issues/52098))
- Add `businessId` property to user-task schema ([#51691](https://github.com/camunda/camunda/issues/51691))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.77

### 🚀 Enhancements

- Add MCP inbound channel fields to the 8.10 audit log schema ([#53594](https://github.com/camunda/camunda/issues/53594))

### ❤️ Contributors

- Daniel Kelemen ([@danielkelemen](https://github.com/danielkelemen))

## v0.0.76

### 🩹 Fixes

- Align agent instance types with their latest OpenAPI spec
  - Add `UNKNOWN` to agent instance status enum
  - Add available tools as `tools` to agent instances
  - Add `rootProcessInstanceKey`, `processDefinitionId`, `processDefinitionVersion`, and `processDefinitionVersionTag` to agent instances
- Reword `searchAgentInstances` -> `queryAgentInstances` and `searchAgentInstanceHistory` -> `queryAgentInstanceHistory` to align with the wording throughout the library

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.75

### 🚀 Enhancements

- Align element instance wait state (inspection) schemas with the OpenAPI definition for 8.10 ([#55099](https://github.com/camunda/camunda/issues/55099))

### ❤️ Contributors

- Daniel Kelemen ([@danielkelemen](https://github.com/danielkelemen))

## v0.0.74

### 🚀 Enhancements

- Add `priority` field to `jobChangesetSchema` for job update requests
- Use `.int()` constraint on `retries` in `jobChangesetSchema` to match the OpenAPI `int32` schema

### ❤️ Contributors

- Eddie Tsedeke ([@etcd](https://github.com/etcd))

## v0.0.73

### 🚀 Enhancements

- Introduce `BEFORE_ALL` listener event type

### ❤️ Contributors

- Konstantinos Mylosis ([@konstantinos-mylosis](https://github.com/konstantinos-mylosis))

## v0.0.72

### 🚀 Enhancements

- Add agent instance history API schemas and endpoints for 8.10 ([#52123](https://github.com/camunda/camunda/issues/52123))
  - `agentInstanceHistoryRoleSchema` enum (`USER`, `ASSISTANT`, `TOOL_RESULT`) and `agentInstanceHistoryCommitStatusSchema` enum (`COMMITTED`, `PENDING`, `DISCARDED`)
  - `agentInstanceMessageContentSchema` — discriminated union of `agentInstanceTextContentSchema`, `agentInstanceDocumentContentSchema`, and `agentInstanceObjectContentSchema` on `contentType`
  - `agentInstanceToolCallSchema` and `agentInstanceHistoryItemMetricsSchema` for tool calls and per-item LLM metrics
  - `agentInstanceHistoryItemSchema` — full history item with key, role, content, toolCalls, metrics, commitStatus, and producedAt
  - `POST /v2/agent-instances/{agentInstanceKey}/history` endpoint for creating a history item
  - `POST /v2/agent-instances/{agentInstanceKey}/history/search` endpoint for querying history items

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.71

### 🩹 Fixes

- Align `DocumentReference` nullable fields with OpenAPI schema. The following fields are now nullable:
  - `contentHash`
  - `metadata.expiresAt`
  - `metadata.processDefinitionId`
  - `metadata.processInstanceKey`

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.70

### 🚀 Enhancements

- Add typed variable filter schemas for `8.10/process-instance`
  - `processInstanceVariableValueFilterSchema` a discriminated union of single-key operator objects (`$eq` / `$neq` / `$like` / `$in` / `$notIn` / `$exists`) plus the shorthand bare-string form; mirrors
    backend schema
  - `processInstanceVariableFilterSchema` now uses the tighter value schema and is exported top-level
  - `ProcessInstanceVariableFilter` and `ProcessInstanceVariableValueFilter` types exported
  - Tightens variable filter validation: rejects multi-operator combinations (e.g. `{$eq: "x", $neq: "y"}`), unknown keys, and operator-shape mismatches

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.69

### 🚀 Enhancements

- Add Element Instance Inspection schemas and endpoint for 8.10 ([#52038](https://github.com/camunda/camunda/issues/52038))
  - `elementInstanceInspectionSchema` with `waitStateType`, `details`, and related fields
  - `queryElementInstanceInspectionFilterSchema` for search filtering
  - `POST /v2/element-instances/wait-states/search` endpoint

### ❤️ Contributors

- Luca Arienti ([@arienzIT](https://github.com/arienzIT))

## v0.0.68

### 🚀 Enhancements

- Add `priority` field to job schemas

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.67

### 🚀 Enhancements

- Remove redundant fields from system configuration schemas
  - `deploymentConfigurationSchema`: removed `isEnterprise` and `contextPath`
  - `cloudConfigurationSchema`: removed `organizationId`, `clusterId`, `mixpanelToken`, and `mixpanelAPIHost`

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.66

### 🚀 Enhancements

- Add `batchOperationKey` field
- Mark `batchOperationId` field deprecated

### ❤️ Contributors

- Patrick Dehn ([@pedesen](https://github.com/pedesen))

## v0.0.65

### 🚀 Enhancements

- Add `elementInstanceKeys` to agent instance schema and search filter ([#52888](https://github.com/camunda/camunda/issues/52888))
  - `elementInstanceKeys: z.array(z.string())` on `agentInstanceSchema` (response)
  - `elementInstanceKeys: z.array(basicStringFilterSchema)` on `agentInstanceFilterSchema` (search filter)

### ❤️ Contributors

- Omran Abazid ([@OmranAbazid](https://github.com/OmranAbazid))

## v0.0.64

### 🚀 Enhancements

- Add System Configuration schemas and endpoint for 8.10 ([#51313](https://github.com/camunda/camunda/issues/51313))
  - `systemConfigurationSchema` with `jobMetrics`, `components`, `deployment`, `authentication`, and `cloud` sections
  - `GET /v2/system/configuration` endpoint

### ❤️ Contributors

- Yedidiah Tsedeke ([@tsedekey](https://github.com/tsedekey))

## v0.0.63

### 🚀 Enhancements

- Add Agent Instance schemas and endpoints for 8.10 ([#51919](https://github.com/camunda/camunda/issues/51919))
  - `agentInstanceSchema` with status, definition, metrics, limits, and timestamps
  - `agentInstanceFilterSchema` for search filtering
  - `GET /v2/agent-instances/{agentInstanceKey}` endpoint
  - `POST /v2/agent-instances/search` endpoint

### ❤️ Contributors

- Omran Abazid ([@OmranAbazid](https://github.com/OmranAbazid))

## v0.0.62

### 🚀 Enhancements

- Rename `extensionProperties` to `toolProperties` in message subscriptions ([#52526](https://github.com/camunda/camunda/issues/52526))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.61

### 🚀 Enhancements

- Add `businessId` property to process-instance schema ([#52097](https://github.com/camunda/camunda/issues/52097))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.60

### 🩹 Fixes

- Replace `postinstall` script with `prepare`. Makes it possible to install the package again.

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.59

### 🚀 Enhancements

- Sync new properties to `MessageSubscription` that result in support for MCP Tools ([#51241](https://github.com/camunda/camunda/issues/51241))
  - `messageSubscriptionType` enum
  - `extensionProperties` (is a new loosely typed record)
  - `processDefinitionName`
  - `processDefinitionVersion`
  - `toolName`
  - `inboundConnectorType`

### 🩹 Fixes

- Mark `elementInstanceKey` and `correlationKey` as `nullable` in `CorrelatedMessageSubscription`
- Mark `elementInstanceKey`, `correlationKey`, `processDefinitionKey`, and `processInstanceKey` as `nullable` in `MessageSubscription`

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.58

### 🚀 Enhancements

- Support $like on all enum advanced filters
- Add decision instance batch deletion endpoint ([#51063](https://github.com/camunda/camunda/issues/51063))

### ❤️ Contributors

- Patrick Dehn ([@pedesen](https://github.com/pedesen))

## v0.0.57

### 🚀 Enhancements

- support $like search on elementName/elementId in element instance API ([#50744](https://github.com/camunda/camunda/issues/50744))

### ❤️ Contributors

- Aleksander Dytko ([@aleksander-dytko](https://github.com/aleksander-dytko))

## v0.0.56

### 🚀 Enhancements

- add process instance batch deletion to schema ([#50581](https://github.com/camunda/camunda/issues/50581))

### ❤️ Contributors

- Patrick Dehn ([@pedesen](https://github.com/pedesen))

## v0.0.55

### 🚀 Enhancements

- Copy 8.9 defs into 8.10 ([#49454](https://github.com/camunda/camunda/issues/49454))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.54

### 🚀 Enhancements

- Updated audit-log schema to support `processDefinitionId` filtering. ([#49391](https://github.com/camunda/camunda/issues/49391))

### ❤️ Contributors

- Daniel Kelemen ([@danielkelemen](https://github.com/danielkelemen))

## v0.0.53

### 🚀 Enhancements

- Switch `queryVariablesByUserTask` endpoint to `/user-tasks/{key}/effective-variables/search` API ([#46967](https://github.com/camunda/camunda/issues/46967))

### ❤️ Contributors

- Eddie Tsedeke ([@tsedekey](https://github.com/tsedekey))
- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.52

### 🩹 Fixes

- Remove `annotation` field from Audit Log schema ([#47668](https://github.com/camunda/camunda/issues/47668))

### ❤️ Contributors

- Luca Arienti ([@arienzIT](https://github.com/arienzIT))

## v0.0.51

### 🩹 Fixes

- make resourceId optional ([#47656](https://github.com/camunda/camunda/issues/47656))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.50

### 🩹 Fixes

- fix authorization types ([#47546](https://github.com/camunda/camunda/issues/47546))
- fix group/role types ([#47546](https://github.com/camunda/camunda/issues/47546))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.49

### 🩹 Fixes

- fix permission enum mistake ([#47543](https://github.com/camunda/camunda/issues/47543))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.48

### 🩹 Fixes

- fix mappingRuleId naming ([#47500](https://github.com/camunda/camunda/issues/47500))
- add query items to role, group and tenant queries ([#47500](https://github.com/camunda/camunda/issues/47500))
- add missing resource types ([#47500](https://github.com/camunda/camunda/issues/47500))
- remove unnecessary mapping rule schema ([#47500](https://github.com/camunda/camunda/issues/47500))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.47

### 🚀 Enhancements

- add `relatedEntityKey` filter to Audit Log ([#45201](https://github.com/camunda/camunda/issues/45201))

### ❤️ Contributors

- Luca Arienti ([@arienzIT](https://github.com/arienzIT))

## v0.0.46

### 🚀 Enhancements

- extend zod schemas ([#46832](https://github.com/camunda/camunda/issues/46832))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.45

### 🩹 Fixes

- make jobKey nullable in incident schema ([#46640](https://github.com/camunda/camunda/issues/46640))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.44

### 🩹 Fixes

- fix process instance query type ([#46537](https://github.com/camunda/camunda/issues/46537))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.43

- Add `DELETE_DECISION_INSTANCE` to `batchOperationTypeSchema` ([#45988](https://github.com/camunda/camunda/issues/45988))

### ❤️ Contributors

- Omran Abazeed ([@omranAbazeed](https://github.com/omranAbazeed))

## v0.0.42

### 🚀 Enhancements

- fix audit log shape ([#46339](https://github.com/camunda/camunda/issues/46339))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.41

### 🚀 Enhancements

- fix 8.9 defs and mark optional fields as nullable ([#46339](https://github.com/camunda/camunda/issues/46339))
- add missing 8.9 defs ([#463100](https://github.com/camunda/camunda/issues/463100))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.40

### 🚀 Enhancements

Accidental empty release

## v0.0.39

### 🚀 Enhancements

- update zod schema for audit log endpoint with `agentElementId` ([#45500](https://github.com/camunda/camunda/issues/45500))

### ❤️ Contributors

- Luca Arienti ([@arienzIT](https://github.com/arienzIT))

## v0.0.38

### 🚀 Enhancements

- update zod schema for audit log endpoint with related entity fields and description ([#45669](https://github.com/camunda/camunda/pull/45669))

### ❤️ Contributors

- Daniel Kelemen ([@danielkelemen](https://github.com/danielkelemen))

## v0.0.37

### 🚀 Enhancements

- update zod schema for version statistics endpoint ([#45418](https://github.com/camunda/camunda/pull/45418))

### ❤️ Contributors

- Eddie Tsedeke ([@tsedekey](https://github.com/tsedekey))

## v0.0.36

### 🚀 Enhancements

- Allow null processDefinitionName in incident statistics schema ([#44864](https://github.com/camunda/camunda/pull/44864))

### ❤️ Contributors

- Eddie Tsedeke ([@tsedekey](https://github.com/tsedekey))

## v0.0.35

### 🚀 Enhancements

- add process-instance modification request to 8.9 API schema ([#44723](https://github.com/camunda/camunda/pull/44723))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.34

### 🚀 Enhancements

- add incident statistics API schemas for v8.9 ([#44463](https://github.com/camunda/camunda/pull/44463))

### ❤️ Contributors

- Eddie Tsedeke ([@tsedekey](https://github.com/tsedekey))

## v0.0.33

### 🚀 Enhancements

- update resource deletion request and response schema ([#31690](https://github.com/camunda/camunda/issues/31690))

## v0.0.32

### 🚀 Enhancements

- add `operationType` field to `batchOperationItem` schema ([#42145](https://github.com/camunda/camunda/pull/42145))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.31

### 🚀 Enhancements

- add `isLatestVersion` filter for searching decision definitions ([#44093](https://github.com/camunda/camunda/pull/44093))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.30

### 🚀 Enhancements

- add optional `actorType` and `actorId` fields to batch operation schema ([#44029](https://github.com/camunda/camunda/pull/44029))
- add `actorId` as a sortable field for batch operations query ([#44029](https://github.com/camunda/camunda/pull/44029))

### 🩹 Fixes

- update batch operation methods (`cancel`, `suspend`, `resume`) to use POST instead of PUT ([#44029](https://github.com/camunda/camunda/pull/44029))
- remove `INCOMPLETED` from batch operation state enum ([#44029](https://github.com/camunda/camunda/pull/44029))

### ❤️ Contributors

- Omran Abazid ([@OmranAbazid](https://github.com/OmranAbazid))

## v0.0.29

### 🚀 Enhancements

- add user task audit log query ([#43973](https://github.com/camunda/camunda/pull/43973))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.28

### 🚀 Enhancements

- add process instance deletion v2 endpoint ([#43318](https://github.com/camunda/camunda/pull/43318))

## v0.0.27

### 🩹 Fixes

- fix exports ([#42145](https://github.com/camunda/camunda/pull/42145))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.26

### 🩹 Fixes

- add missing exports ([#42145](https://github.com/camunda/camunda/pull/42145))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.25

### 🚀 Enhancements

- add process definitions statistic v2 queries ([#42145](https://github.com/camunda/camunda/pull/42145))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.24

### 🚀 Enhancements

- update pd variable filter schema ([#42275](https://github.com/camunda/camunda/pull/42275))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.23

### 🚀 Enhancements

- update pi variable filer schema ([#42253](https://github.com/camunda/camunda/pull/42253))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.22

### 🚀 Enhancements

- support filtering BO items by operation type ([#42106](https://github.com/camunda/camunda/pull/42106))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.21

### 🚀 Enhancements

- add processedDate to sortFields in queryBatchOperationItemsRequestBodySchema ([#42081](https://github.com/camunda/camunda/pull/42081))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.20

### 🚀 Enhancements

- add Zod schemas for audit log entities and operations ([#41866](https://github.com/camunda/camunda/pull/41866))

### ❤️ Contributors

- Daniel Kelemen ([@danielkelemen](https://github.com/danielkelemen))

## v0.0.19

### 🩹 Fixes

- always send truncateValues when defineds ([#41390](https://github.com/camunda/camunda/pull/41390))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.18

### 🚀 Enhancements

- add full variable config to fetch variables typedefs ([#41390](https://github.com/camunda/camunda/pull/41390))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.17

### 🚀 Enhancements

- add process instance incident resolution to zod schema ([#41107](https://github.com/camunda/camunda/pull/41107))

### ❤️ Contributors

- Patrick Dehn ([@pedesen](https://github.com/pedesen))

## v0.0.16

### 🚀 Enhancements

- update decision-instances search with more advanced filters ([#40895](https://github.com/camunda/camunda/pull/40895))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.15

### 🩹 Fixes

- update process definition filtering types ([#40663](https://github.com/camunda/camunda/pull/40663))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.14

### 🩹 Fixes

- update process instance filtering and item types ([#40663](https://github.com/camunda/camunda/pull/40663))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.13

### 🩹 Fixes

- add missing element instance type ([#40368](https://github.com/camunda/camunda/pull/40368))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.12

### 🩹 Fixes

- fix search element instances endpoint filters schema ([#40132](https://github.com/camunda/camunda/pull/40132))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.11

### 🚀 Enhancements

- add root rootDecisionDefinitionKey to decision instance ([#37363](https://github.com/camunda/camunda/pull/37363))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.10

### 🩹 Fixes

- process-instance-incidents-search request body aliases wrong schema ([#39753](https://github.com/camunda/camunda/pull/39753))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.9

### 🚀 Enhancements

- use aliased incidents search request/response types ([de6fa21](https://github.com/camunda/camunda/commit/b6e683e959fdb7727cf53363e3eba95ec8a77646))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.8

### 🚀 Enhancements

- add query for element instance incident search ([#39686](https://github.com/camunda/camunda/pull/39686))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.7

### 🩹 Fixes

- remove impossible decision instance states ([#39686](https://github.com/camunda/camunda/pull/39686))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

## v0.0.6

### 🚀 Enhancements

- add message subscription endpoints ([#39031](https://github.com/camunda/camunda/pull/39031))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.5

### 🩹 Fixes

- update batch operation schema types ([#38331](https://github.com/camunda/camunda/pull/38331))

### ❤️ Contributors

- Yuliia Saienko ([@juliasaienko](https://github.com/juliasaienko))

## v0.0.4

### 🩹 Fixes

- rename decisionInstanceSchema properties to match the api spec ([#38357](https://github.com/camunda/camunda/pull/38357))

### ❤️ Contributors

- Christoph Fricke ([@christoph-fricke](https://github.com/christoph-fricke))

## v0.0.3

### 🩹 Fixes

- handle partially completed and failed batch operation states ([#37634](https://github.com/camunda/camunda/pull/37907))

### ❤️ Contributors

- Patrick Dehn ([@pedesen](https://github.com/pedesen))

## v0.0.2

### 🩹 Fixes

- incident resolutiona and cancellation batch operations schemas ([#37634](https://github.com/camunda/camunda/pull/37634))

### ❤️ Contributors

- Patrick Dehn ([@pedesen](https://github.com/pedesen))

## v0.0.1

### 🚀 Enhancements

- Migrate @vzeta/camunda-api-zod-schemas to @camunda/camunda-api-zod-schemas ([#36991](https://github.com/camunda/camunda/pull/36991)), ([#37073](https://github.com/camunda/camunda/pull/37073)), ([#37504](https://github.com/camunda/camunda/pull/37504))

### ❤️ Contributors

- Vinicius Goulart ([@vsgoulart](https://github.com/vsgoulart))

# Old Changelog

## v2.0.12

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.11...v2.1.0)

### 🚀 Enhancements

- Add process instance modification endpoint ([#55](https://github.com/vsgoulart/camunda-api-zod-schemas/pull/55))

### ❤️ Contributors

- Patrick Dehn ([@pedesen](https://github.com/pedesen))

## v2.0.11

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.10...v2.1.0)

### 🚀 Enhancements

- Align authentication schema with renamed API response property ([#54](https://github.com/vsgoulart/camunda-api-zod-schemas/pull/54))

### ❤️ Contributors

- Thorben Lindhauer ([@ThorbenLindhauer](https://github.com/ThorbenLindhauer))

## v2.0.10

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.9...v2.0.10)

### 🚀 Enhancements

- Decision instance search endpoint extention ([#51](https://github.com/vsgoulart/camunda-api-zod-schemas/pull/51))

### ❤️ Contributors

- Yuliia Saienko <yuliia.saienko-ext@camunda.com>

## v2.0.9

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.8...v2.0.9)

### 🩹 Fixes

- Remove userKey and userId from user references ([7d05814](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/7d05814))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>

## v2.0.8

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.7...v2.0.8)

### 🩹 Fixes

- Fix process definition advanced filter ([d2b3ed0](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/d2b3ed0))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>

## v2.0.7

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.6...v2.0.7)

### 🚀 Enhancements

- Add process definition advanced filters ([ddafaf1](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/ddafaf1))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>

## v2.0.6

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.5...v2.0.6)

### 🚀 Enhancements

- Update process definition shape and filtering ([d92f505](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/d92f505))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>

## v2.0.5

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.4...v2.0.5)

### 🚀 Enhancements

- Add scopeKey filter to element instance history query ([a7958c5](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/a7958c5))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>

## v2.0.4

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.3...v2.0.4)

### 🚀 Enhancements

- Add advanced filtering to state in user tasks ([#49](https://github.com/vsgoulart/camunda-api-zod-schemas/pull/49))

### 🩹 Fixes

- Naming and unnecessary exports ([3fea1a5](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/3fea1a5))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>
- Vítor Tavares ([@vitorwtavares](https://github.com/vitorwtavares))

## v2.0.3

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.2...v2.0.3)

### 🩹 Fixes

- Add email to current user ([89232e5](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/89232e5))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>

## v2.0.2

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.1...v2.0.2)

### 🩹 Fixes

- Fix current user response format ([c6638e9](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/c6638e9))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>

## v2.0.1

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v2.0.0...v2.0.1)

### 🩹 Fixes

- Rename batchOperationId -> batchOperationKey ([#47](https://github.com/vsgoulart/camunda-api-zod-schemas/pull/47))

### 🏡 Chore

- Fix formatting ([d2d1fa5](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/d2d1fa5))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>
- Patrick Dehn ([@pedesen](https://github.com/pedesen))

## v2.0.0

[compare changes](https://github.com/vsgoulart/camunda-api-zod-schemas/compare/v1.2.0...v2.0.0)

### ⚠️ Breaking Changes

- Bump to zod v4 ([c7f0cc5](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/c7f0cc5))
- Remove cjs support ([9df4d63](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/9df4d63))

### 🚀 Enhancements

- Add batch operation endpoints ([#44](https://github.com/vsgoulart/camunda-api-zod-schemas/pull/44))

### 💅 Refactors

- Replace biome with prettier ([9733d7b](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/9733d7b))

### ❤️ Contributors

- Vinicius Goulart <vinicius.goulart@camunda.com>
- Patrick Dehn ([@pedesen](https://github.com/pedesen))

## v1.1.0

### ⚠️ Breaking Changes

- Temporarily revert to Zod v3

### 🚀 Enhancements

- Temporarily add CJS support

### 🩹 Fixes

- Fixes inconsistency in `getProcessInstanceSequenceFlowsResponseBodySchema` name

### ❤️ Contributors

- Vinicius Goulart
- Patrick Dehn

## v1.0.0

### ⚠️ Breaking Changes

- Migrate to Zod v4
- Add Camunda unified version to export path. `@vzeta/camunda-api-zod-schemas` -> `@vzeta/camunda-api-zod-schemas/8.8`

### 🚀 Enhancements

- Implement all missing endpoints and definitions from the [Camunda API](docs.camunda.io/docs/8.8/apis-tools/camunda-api-rest/specifications/camunda-8-rest-api/)

### ❤️ Contributors

- Vinicius Goulart
- Alexandre Bremard
- Patrick Dehn
- Sebastian Stamm

## v0.0.1

### 🏡 Chore

- Bootstrap project ([0236e68](https://github.com/vsgoulart/camunda-api-zod-schemas/commit/0236e68))

### 🤖 CI

- Add renovate.json ([#1](https://github.com/vsgoulart/camunda-api-zod-schemas/pull/1))

### ❤️ Contributors

- Vinicius Goulart
