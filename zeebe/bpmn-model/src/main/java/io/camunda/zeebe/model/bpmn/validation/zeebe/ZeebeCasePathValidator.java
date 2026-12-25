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
package io.camunda.zeebe.model.bpmn.validation.zeebe;

import static java.util.Collections.emptyList;

import io.camunda.zeebe.model.bpmn.instance.BoundaryEvent;
import io.camunda.zeebe.model.bpmn.instance.EventDefinition;
import io.camunda.zeebe.model.bpmn.instance.ExtensionElements;
import io.camunda.zeebe.model.bpmn.instance.FlowNode;
import io.camunda.zeebe.model.bpmn.instance.IntermediateCatchEvent;
import io.camunda.zeebe.model.bpmn.instance.IntermediateThrowEvent;
import io.camunda.zeebe.model.bpmn.instance.LinkEventDefinition;
import io.camunda.zeebe.model.bpmn.instance.Process;
import io.camunda.zeebe.model.bpmn.instance.SequenceFlow;
import io.camunda.zeebe.model.bpmn.instance.StartEvent;
import io.camunda.zeebe.model.bpmn.instance.SubProcess;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeCase;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeStage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.camunda.bpm.model.xml.instance.ModelElementInstance;
import org.camunda.bpm.model.xml.validation.ModelElementValidator;
import org.camunda.bpm.model.xml.validation.ValidationResultCollector;

/**
 * Rejects a case that has no way through from start to end without entering an alternative stage.
 *
 * <p>The walk follows the top-level flow from the start events and stops at every stage marked with
 * {@code alternative="true"}. Everything else is passed through: tasks, gateways, events and
 * sub-processes without a stage marker. A path may leave an element through its sequence flows or
 * through an attached boundary event, and a link throw event continues at its link catch event. A
 * path ends at an element without outgoing sequence flows; a boundary event only adds a detour.
 * Each element is visited once, so loops end the walk. Event sub-process stages are not part of the
 * flow and do not take part.
 */
public class ZeebeCasePathValidator implements ModelElementValidator<ZeebeCase> {

  @Override
  public Class<ZeebeCase> getElementType() {
    return ZeebeCase.class;
  }

  @Override
  public void validate(
      final ZeebeCase element, final ValidationResultCollector validationResultCollector) {
    // a case marker that is not on a process is reported by its own validator
    final ModelElementInstance parent = element.getParentElement();
    final ModelElementInstance owner = parent == null ? null : parent.getParentElement();
    if (!(parent instanceof ExtensionElements) || !(owner instanceof Process)) {
      return;
    }
    final Process process = (Process) owner;

    final Collection<StartEvent> startEvents = process.getChildElementsByType(StartEvent.class);
    final boolean hasAlternativeStage =
        process.getChildElementsByType(SubProcess.class).stream()
            .filter(subProcess -> !subProcess.triggeredByEvent())
            .anyMatch(ZeebeCasePathValidator::isAlternativeStage);
    // without a start event the process is invalid for other reasons, and without an alternative
    // stage on the flow nothing can block the path
    if (startEvents.isEmpty() || !hasAlternativeStage) {
      return;
    }

    if (!hasPathThroughNonAlternativeStages(process, startEvents)) {
      validationResultCollector.addError(
          0,
          String.format(
              "The case in process '%s' must have at least one path from a start event to an end that passes only through stages that are not alternative, but every path passes through a stage with 'alternative' set to 'true'",
              process.getId()));
    }
  }

  private static boolean hasPathThroughNonAlternativeStages(
      final Process process, final Collection<StartEvent> startEvents) {
    final Map<FlowNode, List<FlowNode>> targets = getSequenceFlowTargets(process);
    final Map<FlowNode, List<FlowNode>> continuations = getContinuations(process, targets);
    final Map<FlowNode, List<FlowNode>> detours = getBoundaryEventDetours(process, targets);
    final Set<FlowNode> visited = new HashSet<>(startEvents);
    final Deque<FlowNode> pending = new ArrayDeque<>(startEvents);

    while (!pending.isEmpty()) {
      final FlowNode node = pending.pop();
      if (isAlternativeStage(node)) {
        continue;
      }

      final List<FlowNode> continuation = continuations.getOrDefault(node, emptyList());
      if (continuation.isEmpty()) {
        return true;
      }
      for (final FlowNode nextNode : continuation) {
        if (visited.add(nextNode)) {
          pending.push(nextNode);
        }
      }
      for (final FlowNode detour : detours.getOrDefault(node, emptyList())) {
        if (visited.add(detour)) {
          pending.push(detour);
        }
      }
    }
    return false;
  }

  /**
   * The targets of the sequence flows of each source node. It reads the {@code sourceRef} and
   * {@code targetRef} of the sequence flows, like the engine does, and not the optional {@code
   * outgoing} children of the flow nodes, which a model may omit.
   */
  private static Map<FlowNode, List<FlowNode>> getSequenceFlowTargets(final Process process) {
    final Map<FlowNode, List<FlowNode>> targets = new HashMap<>();
    for (final SequenceFlow sequenceFlow : process.getChildElementsByType(SequenceFlow.class)) {
      final FlowNode source = sequenceFlow.getSource();
      final FlowNode target = sequenceFlow.getTarget();
      if (source != null && target != null) {
        targets.computeIfAbsent(source, key -> new ArrayList<>()).add(target);
      }
    }
    return targets;
  }

  /**
   * The nodes a token continues at when a node completes: the targets of its outgoing sequence
   * flows, plus the matching link catch events of a link throw event. A node without an entry ends
   * the path.
   */
  private static Map<FlowNode, List<FlowNode>> getContinuations(
      final Process process, final Map<FlowNode, List<FlowNode>> targets) {
    final Map<String, List<FlowNode>> linkCatchEvents = new HashMap<>();
    for (final IntermediateCatchEvent catchEvent :
        process.getChildElementsByType(IntermediateCatchEvent.class)) {
      for (final String name : getLinkNames(catchEvent.getEventDefinitions())) {
        linkCatchEvents.computeIfAbsent(name, key -> new ArrayList<>()).add(catchEvent);
      }
    }

    final Map<FlowNode, List<FlowNode>> continuations = new HashMap<>();
    targets.forEach((node, next) -> continuations.put(node, new ArrayList<>(next)));
    for (final IntermediateThrowEvent throwEvent :
        process.getChildElementsByType(IntermediateThrowEvent.class)) {
      for (final String name : getLinkNames(throwEvent.getEventDefinitions())) {
        final List<FlowNode> catchEvents = linkCatchEvents.getOrDefault(name, emptyList());
        if (!catchEvents.isEmpty()) {
          continuations.computeIfAbsent(throwEvent, key -> new ArrayList<>()).addAll(catchEvents);
        }
      }
    }
    return continuations;
  }

  /** The targets of the sequence flows of the boundary events, by the node they are attached to. */
  private static Map<FlowNode, List<FlowNode>> getBoundaryEventDetours(
      final Process process, final Map<FlowNode, List<FlowNode>> targets) {
    final Map<FlowNode, List<FlowNode>> detours = new HashMap<>();
    for (final BoundaryEvent boundaryEvent : process.getChildElementsByType(BoundaryEvent.class)) {
      final FlowNode attachedTo = boundaryEvent.getAttachedTo();
      final List<FlowNode> next = targets.getOrDefault(boundaryEvent, emptyList());
      if (attachedTo != null && !next.isEmpty()) {
        detours.computeIfAbsent(attachedTo, key -> new ArrayList<>()).addAll(next);
      }
    }
    return detours;
  }

  private static List<String> getLinkNames(final Collection<EventDefinition> eventDefinitions) {
    return eventDefinitions.stream()
        .filter(LinkEventDefinition.class::isInstance)
        .map(definition -> ((LinkEventDefinition) definition).getName())
        .filter(Objects::nonNull)
        .collect(Collectors.toList());
  }

  private static boolean isAlternativeStage(final FlowNode node) {
    final ExtensionElements extensionElements = node.getExtensionElements();
    return node instanceof SubProcess
        && extensionElements != null
        && extensionElements.getElementsQuery().filterByType(ZeebeStage.class).list().stream()
            .anyMatch(ZeebeStage::isAlternative);
  }
}
