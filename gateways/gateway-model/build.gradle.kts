import buildlogic.GeneratedSourcesJavaExec
import buildlogic.GatewayModelGeneratorArguments
import buildlogic.OpenApiDefaults

plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.openapi-conventions")
}

val openapiDir = "${project.rootDir}/zeebe/gateway-protocol/src/main/proto/v2"
val advancedModelSourcesDir = layout.buildDirectory.dir("generated/openapi/src/main/java")
val advancedModelOutputDir =
  advancedModelSourcesDir.map { it.dir("io/camunda/gateway/protocol/model") }

// Separate source set for the ModelGenerator tool — compiled on demand, not shipped in the jar
val toolSources = sourceSets.create("toolSources") { java.srcDir("src/tool/java") }

// Runtime classpath for executing ModelGenerator
val modelGeneratorTool =
  configurations.create("modelGeneratorTool") {
    isCanBeConsumed = false
    isCanBeResolved = true
  }

val generateAdvancedModel =
  tasks.register<GeneratedSourcesJavaExec>("generateAdvancedModel") {
    group = "openapi"
    description = "Generate advanced model classes from OpenAPI spec using ModelGenerator"

    mainClass.set("io.camunda.gateway.protocol.model.tools.ModelGenerator")
    classpath = toolSources.output + modelGeneratorTool
    generatedSourcesDirectory.set(advancedModelSourcesDir)

    inputs
      .files(toolSources.allJava)
      .withPropertyName("toolSources")
      .withPathSensitivity(PathSensitivity.RELATIVE)
    argumentProviders.add(
      objects.newInstance<GatewayModelGeneratorArguments>().apply {
        openApiDirectory.set(layout.settingsDirectory.dir("zeebe/gateway-protocol/src/main/proto/v2"))
        outputDirectory.set(advancedModelOutputDir)
      }
    )

    outputs.cacheIf { true }

  }

// Second OpenAPI generation: "simple" models with simplified type mappings
val openApiGenerateSimple =
  tasks.register<org.openapitools.generator.gradle.plugin.tasks.GenerateTask>(
    "openApiGenerateSimple"
  ) {
    generatorName.set("spring")
    inputSpec.set("$openapiDir/rest-api.yaml")
    outputDir.set(layout.buildDirectory.dir("generated/openapi-simple"))
    modelPackage.set("io.camunda.gateway.protocol.model.simple")

    inputs
      .files(fileTree(openapiDir) { include("**/*.yaml", "**/*.yml") })
      .withPropertyName("openapiSpecs")
      .withPathSensitivity(PathSensitivity.RELATIVE)

    globalProperties.set(OpenApiDefaults.MODEL_ONLY_GLOBAL_PROPERTIES)

    typeMappings.set(
      mapOf(
        "OffsetDateTime" to "String",
        "ProcessInstanceModificationActivateInstructionAncestorElementInstanceKey" to "String",
        "ClearableDateTime" to "String",
        "ResourceKey" to "String",
        "ScopeKey" to "String",
        "ElementInstanceKey" to "String",
        "AuditLogEntityKeyFilterProperty" to "String",
        "AuditLogKeyFilterProperty" to "String",
        "BasicStringFilterProperty" to "String",
        "CaseKeyFilterProperty" to "String",
        "DecisionDefinitionKeyFilterProperty" to "String",
        "DecisionEvaluationInstanceKeyFilterProperty" to "String",
        "DecisionEvaluationKeyFilterProperty" to "String",
        "DecisionRequirementsKeyFilterProperty" to "String",
        "DeploymentKeyFilterProperty" to "String",
        "ElementIdFilterProperty" to "String",
        "ElementInstanceKeyFilterProperty" to "String",
        "FormKeyFilterProperty" to "String",
        "IntegerFilterProperty" to "Integer",
        "JobKeyFilterProperty" to "String",
        "MessageSubscriptionKeyFilterProperty" to "String",
        "ProcessDefinitionIdFilterProperty" to "String",
        "ProcessDefinitionKeyFilterProperty" to "String",
        "ProcessInstanceKeyFilterProperty" to "String",
        "ResourceKeyFilterProperty" to "String",
        "ScopeKeyFilterProperty" to "String",
        "StringFilterProperty" to "String",
        "VariableKeyFilterProperty" to "String",
        "VariableHistoryItemKeyFilterProperty" to "String",
        "DateTimeFilterProperty" to "SimpleDateTimeFilterProperty",
        "AuditLogActorTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.AuditLogActorTypeEnum",
        "AuditLogResultFilterProperty" to "io.camunda.gateway.protocol.model.AuditLogResultEnum",
        "BatchOperationItemStateFilterProperty" to
          "io.camunda.gateway.protocol.model.BatchOperationItemStateEnum",
        "BatchOperationStateFilterProperty" to
          "io.camunda.gateway.protocol.model.BatchOperationStateEnum",
        "BatchOperationTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.BatchOperationTypeEnum",
        "CaseStageStateFilterProperty" to "io.camunda.gateway.protocol.model.CaseStageStateEnum",
        "CaseStateFilterProperty" to "io.camunda.gateway.protocol.model.CaseStateEnum",
        "CategoryFilterProperty" to "io.camunda.gateway.protocol.model.AuditLogCategoryEnum",
        "ClusterVariableScopeFilterProperty" to
          "io.camunda.gateway.protocol.model.ClusterVariableScopeEnum",
        "DecisionInstanceStateFilterProperty" to
          "io.camunda.gateway.protocol.model.DecisionInstanceStateEnum",
        "EntityTypeFilterProperty" to "io.camunda.gateway.protocol.model.AuditLogEntityTypeEnum",
        "ElementInstanceStateFilterProperty" to
          "io.camunda.gateway.protocol.model.ElementInstanceStateEnum",
        "IncidentErrorTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.IncidentErrorTypeEnum",
        "IncidentStateFilterProperty" to "io.camunda.gateway.protocol.model.IncidentStateEnum",
        "JobKindFilterProperty" to "io.camunda.gateway.protocol.model.JobKindEnum",
        "JobListenerEventTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.JobListenerEventTypeEnum",
        "JobStateFilterProperty" to "io.camunda.gateway.protocol.model.JobStateEnum",
        "MessageSubscriptionStateFilterProperty" to
          "io.camunda.gateway.protocol.model.MessageSubscriptionStateEnum",
        "MessageSubscriptionTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.MessageSubscriptionTypeEnum",
        "ProcessInstanceStateFilterProperty" to
          "io.camunda.gateway.protocol.model.ProcessInstanceStateEnum",
        "OperationTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.AuditLogOperationTypeEnum",
        "UserTaskStateFilterProperty" to "io.camunda.gateway.protocol.model.UserTaskStateEnum",
        "VariableHistoryItemOperationTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.VariableHistoryItemOperationTypeEnum",
        "VariableHistoryItemVariableOperationTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.VariableHistoryItemVariableOperationTypeEnum",
        "VariableHistoryItemActorTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.VariableHistoryItemActorTypeEnum",
        "WaitStateElementTypeFilterProperty" to
          "io.camunda.gateway.protocol.model.WaitStateElementTypeEnum",
        "WaitStateTypeFilterProperty" to "io.camunda.gateway.protocol.model.WaitStateTypeEnum",
        "AuditLogSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.AuditLogSearchQuerySortRequest",
        "AuthorizationSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.AuthorizationSearchQuerySortRequest",
        "BatchOperationItemSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.BatchOperationItemSearchQuerySortRequest",
        "BatchOperationSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.BatchOperationSearchQuerySortRequest",
        "ClusterVariableSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.ClusterVariableSearchQuerySortRequest",
        "CorrelatedMessageSubscriptionSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.CorrelatedMessageSubscriptionSearchQuerySortRequest",
        "DecisionDefinitionSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.DecisionDefinitionSearchQuerySortRequest",
        "DecisionInstanceSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.DecisionInstanceSearchQuerySortRequest",
        "DecisionRequirementsSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.DecisionRequirementsSearchQuerySortRequest",
        "ElementInstanceSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.ElementInstanceSearchQuerySortRequest",
        "ElementInstanceWaitStateQuerySortRequest" to
          "io.camunda.gateway.protocol.model.ElementInstanceWaitStateQuerySortRequest",
        "GroupClientSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.GroupClientSearchQuerySortRequest",
        "GroupSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.GroupSearchQuerySortRequest",
        "GroupUserSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.GroupUserSearchQuerySortRequest",
        "IncidentSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.IncidentSearchQuerySortRequest",
        "JobSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.JobSearchQuerySortRequest",
        "MappingRuleSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.MappingRuleSearchQuerySortRequest",
        "MessageSubscriptionSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.MessageSubscriptionSearchQuerySortRequest",
        "ProcessDefinitionSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.ProcessDefinitionSearchQuerySortRequest",
        "ProcessInstanceSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.ProcessInstanceSearchQuerySortRequest",
        "ResourceSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.ResourceSearchQuerySortRequest",
        "RoleClientSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.RoleClientSearchQuerySortRequest",
        "RoleGroupSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.RoleGroupSearchQuerySortRequest",
        "RoleSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.RoleSearchQuerySortRequest",
        "RoleUserSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.RoleUserSearchQuerySortRequest",
        "TenantClientSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.TenantClientSearchQuerySortRequest",
        "TenantGroupSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.TenantGroupSearchQuerySortRequest",
        "TenantSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.TenantSearchQuerySortRequest",
        "TenantUserSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.TenantUserSearchQuerySortRequest",
        "UserSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.UserSearchQuerySortRequest",
        "UserTaskSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.UserTaskSearchQuerySortRequest",
        "UserTaskVariableSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.UserTaskVariableSearchQuerySortRequest",
        "VariableHistoryItemSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.VariableHistoryItemSearchQuerySortRequest",
        "VariableSearchQuerySortRequest" to
          "io.camunda.gateway.protocol.model.VariableSearchQuerySortRequest",
      )
    )

    skipValidateSpec.set(true)

    templateDir.set("${project.projectDir}/src/main/resources/templates/java-spring/simple")

    configOptions.set(
      mapOf(
        "additionalModelTypeAnnotations" to
          "@com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)" +
            ";@org.jspecify.annotations.NullMarked",
        "serializationLibrary" to "jackson",
        "library" to "spring-boot",
        "jdk8" to "true",
        "openApiNullable" to "false",
        "useEnumCaseInsensitive" to "true",
        "useOneOfInterfaces" to "false",
        "hideGenerationTimestamp" to OpenApiDefaults.HIDE_GENERATION_TIMESTAMP,
      )
    )
  }

sourceSets {
  main {
    java {
      srcDir(generateAdvancedModel)
      srcDir(openApiGenerateSimple)
    }
  }
}

dependencies {
  // Tool compile classpath (needed to compile src/tool/java)
  "toolSourcesCompileOnly"(libs.org.jboss.forge.roaster.roaster.api)
  "toolSourcesCompileOnly"(libs.org.jboss.forge.roaster.roaster.jdt)
  "toolSourcesCompileOnly"(libs.org.yaml.snakeyaml)
  "toolSourcesCompileOnly"(libs.org.jspecify.jspecify)

  // Tool runtime classpath (needed to execute ModelGenerator)
  modelGeneratorTool(libs.org.jboss.forge.roaster.roaster.api)
  modelGeneratorTool(libs.org.jboss.forge.roaster.roaster.jdt)
  modelGeneratorTool(libs.org.yaml.snakeyaml)
  modelGeneratorTool(libs.org.jspecify.jspecify)

  api(libs.org.springframework.spring.core)
  api(libs.org.springframework.spring.context)
  api(libs.org.springframework.spring.web)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.jakarta.validation.jakarta.validation.api)
  api(libs.jakarta.annotation.jakarta.annotation.api)
  api(libs.io.swagger.core.v3.swagger.annotations.jakarta)
  api(libs.org.jspecify.jspecify)
  testImplementation(libs.org.assertj.assertj.core)
}

description = "Camunda Gateway Model"
