/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.deployment.model.validation;

import io.camunda.zeebe.el.ExpressionLanguage;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor;
import io.camunda.zeebe.engine.processing.deployment.model.validation.ZeebeExpressionValidator.ExpressionVerification;
import io.camunda.zeebe.engine.processing.processinstance.BusinessIdValidator;
import io.camunda.zeebe.model.bpmn.instance.AdHocSubProcess;
import io.camunda.zeebe.model.bpmn.instance.Condition;
import io.camunda.zeebe.model.bpmn.instance.ConditionExpression;
import io.camunda.zeebe.model.bpmn.instance.Message;
import io.camunda.zeebe.model.bpmn.instance.MultiInstanceLoopCharacteristics;
import io.camunda.zeebe.model.bpmn.instance.Signal;
import io.camunda.zeebe.model.bpmn.instance.TimerEventDefinition;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeAdHoc;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeAssignmentDefinition;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeBindingType;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeCalledDecision;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeCalledElement;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeCase;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeDisplayNameDefinition;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeInput;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeLoopCharacteristics;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeOutput;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebePriorityDefinition;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeScript;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeSubscription;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeTaskDefinition;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeTaskSchedule;
import io.camunda.zeebe.model.bpmn.validation.zeebe.ZeebePriorityDefinitionValidator;
import java.util.Collection;
import java.util.List;
import org.camunda.bpm.model.xml.validation.ModelElementValidator;

public final class ZeebeRuntimeValidators {

  public static Collection<ModelElementValidator<?>> getValidators(
      final ExpressionLanguage expressionLanguage, final ExpressionProcessor expressionProcessor) {
    return List.of(
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeCase.class)
            .hasValidExpression(ZeebeCase::getTitle, ExpressionVerification::isMandatory)
            .build(expressionLanguage),
        ZeebeExpressionValidator.verifyThat(ZeebeInput.class)
            .hasValidExpression(ZeebeInput::getSource, ExpressionVerification::isOptional)
            .hasValidPath(ZeebeInput::getTarget)
            .build(expressionLanguage),
        // reject secret references used as a string literal in an input mapping (outbound) or a
        // property value (inbound), so both forms are handled uniformly
        SecretReferenceLiteralValidator.forInput(expressionLanguage),
        SecretReferenceLiteralValidator.forProperty(expressionLanguage),
        // reject a secret reference Camunda could never fill in, because it sits inside a list
        // or inside a context built by an 'if' branch
        new SecretReferenceLeafPrecisionValidator(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeOutput.class)
            .hasValidExpression(
                ZeebeOutput::getSource, expression -> expression.isNonStatic().isMandatory())
            .hasValidPath(ZeebeOutput::getTarget)
            .build(expressionLanguage),
        ZeebeExpressionValidator.verifyThat(Message.class)
            .hasValidExpression(Message::getName, ExpressionVerification::isOptional)
            .build(expressionLanguage),
        // Checks message name expressions of start event messages
        new ProcessMessageStartEventMessageNameValidator(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeSubscription.class)
            .hasValidExpression(
                ZeebeSubscription::getCorrelationKey,
                expression -> expression.isNonStatic().isMandatory())
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeLoopCharacteristics.class)
            .hasValidExpression(
                ZeebeLoopCharacteristics::getInputCollection,
                expression -> expression.isNonStatic().isMandatory())
            .hasValidExpression(
                ZeebeLoopCharacteristics::getOutputElement,
                expression -> expression.isNonStatic().isOptional())
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ConditionExpression.class)
            .hasValidExpression(
                ConditionExpression::getTextContent,
                expression -> expression.isNonStatic().isMandatory())
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeTaskDefinition.class)
            .hasValidExpression(ZeebeTaskDefinition::getType, ExpressionVerification::isMandatory)
            .hasValidExpression(
                ZeebeTaskDefinition::getRetries, ExpressionVerification::isMandatory)
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeCalledElement.class)
            .hasValidExpression(
                ZeebeCalledElement::getProcessId, ExpressionVerification::isMandatory)
            .hasValidExpression(
                ZeebeCalledElement::getBusinessId,
                expression ->
                    expression
                        .isOptional()
                        .satisfiesIfStatic(
                            staticExpression ->
                                BusinessIdValidator.validate(staticExpression.getExpression())
                                    .isRight(),
                            "be no longer than %d characters"
                                .formatted(BusinessIdValidator.MAX_BUSINESS_ID_LENGTH)))
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(TimerEventDefinition.class)
            .hasValidExpression(
                definition ->
                    definition.getTimeDate() != null
                        ? definition.getTimeDate().getTextContent()
                        : null,
                ExpressionVerification::isOptional)
            .hasValidExpression(
                definition ->
                    definition.getTimeDuration() != null
                        ? definition.getTimeDuration().getTextContent()
                        : null,
                ExpressionVerification::isOptional)
            .hasValidExpression(
                definition ->
                    definition.getTimeCycle() != null
                        ? definition.getTimeCycle().getTextContent()
                        : null,
                ExpressionVerification::isOptional)
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeAssignmentDefinition.class)
            .hasValidExpression(
                ZeebeAssignmentDefinition::getAssignee, ExpressionVerification::isOptional)
            .hasValidExpression(
                ZeebeAssignmentDefinition::getCandidateGroups,
                expression ->
                    expression
                        .isOptional()
                        .satisfiesIfStatic(
                            ZeebeExpressionValidator::isListOfCsv,
                            "be a list of comma-separated values, e.g. 'a,b,c'"))
            .hasValidExpression(
                ZeebeAssignmentDefinition::getCandidateUsers,
                expression ->
                    expression
                        .isOptional()
                        .satisfiesIfStatic(
                            ZeebeExpressionValidator::isListOfCsv,
                            "be a list of comma-separated values, e.g. 'a,b,c'"))
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeTaskSchedule.class)
            .hasValidExpression(
                ZeebeTaskSchedule::getDueDate,
                expression ->
                    expression
                        .isOptional()
                        .satisfiesIfStatic(
                            staticExpression ->
                                ZeebeExpressionValidator.isValidDateTime(
                                    staticExpression, expressionProcessor),
                            "be a valid DateTime String, e.g. '2023-03-02T15:35+02:00'"))
            .hasValidExpression(
                ZeebeTaskSchedule::getFollowUpDate,
                expression ->
                    expression
                        .isOptional()
                        .satisfiesIfStatic(
                            staticExpression ->
                                ZeebeExpressionValidator.isValidDateTime(
                                    staticExpression, expressionProcessor),
                            "be a valid DateTime String, e.g. '2023-03-02T15:35+02:00'"))
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeDisplayNameDefinition.class)
            .hasValidExpression(
                ZeebeDisplayNameDefinition::getDisplayName, ExpressionVerification::isOptional)
            .build(expressionLanguage),
        // ----------------------------------------
        new TimerCatchEventExpressionValidator(expressionLanguage, expressionProcessor),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeCalledDecision.class)
            .hasValidExpression(
                ZeebeCalledDecision::getDecisionId, ExpressionVerification::isMandatory)
            .hasValidExpression(
                calledDecision ->
                    calledDecision.getBindingType() == ZeebeBindingType.versionTag
                        ? calledDecision.getVersionTag()
                        : null,
                ExpressionVerification::isOptional)
            .build(expressionLanguage),
        // ----------------------------------------
        new ZeebeTaskHeadersValidator(),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(MultiInstanceLoopCharacteristics.class)
            .hasValidExpression(
                loopCharacteristics ->
                    loopCharacteristics.getCompletionCondition() != null
                        ? loopCharacteristics.getCompletionCondition().getTextContent()
                        : null,
                ExpressionVerification::isOptional)
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebeScript.class)
            .hasValidExpression(
                ZeebeScript::getExpression, expression -> expression.isNonStatic().isMandatory())
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(Signal.class)
            .hasValidExpression(Signal::getName, ExpressionVerification::isOptional)
            .build(expressionLanguage),
        // Checks signal name expressions of start event signals
        new ProcessSignalStartEventSignalNameValidator(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(ZeebePriorityDefinition.class)
            .hasValidExpression(
                ZeebePriorityDefinition::getPriority,
                expression ->
                    expression
                        .isMandatory()
                        .satisfiesIfStatic(
                            staticExpression ->
                                ZeebeExpressionValidator.isValidInt(
                                    staticExpression, expressionProcessor),
                            "be a valid Number between 0 and 100"))
            .build(expressionLanguage),
        new ZeebePriorityDefinitionValidator(),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(AdHocSubProcess.class)
            .hasValidExpression(
                adHocSubProcess ->
                    adHocSubProcess.getCompletionCondition() != null
                        ? adHocSubProcess.getCompletionCondition().getTextContent()
                        : null,
                expression -> expression.isOptional().isNonStatic())
            .build(expressionLanguage),
        ZeebeExpressionValidator.verifyThat(ZeebeAdHoc.class)
            .hasValidExpression(
                ZeebeAdHoc::getActiveElementsCollection,
                expression -> expression.isOptional().isNonStatic())
            .hasValidExpression(
                ZeebeAdHoc::getOutputElement, expression -> expression.isNonStatic().isOptional())
            .build(expressionLanguage),
        // ----------------------------------------
        ZeebeExpressionValidator.verifyThat(Condition.class)
            .hasValidExpression(
                Condition::getTextContent, expression -> expression.isNonStatic().isMandatory())
            .build(expressionLanguage),
        new ProcessConditionalStartEventValidator());
  }
}
