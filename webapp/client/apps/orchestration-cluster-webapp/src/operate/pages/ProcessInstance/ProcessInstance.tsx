/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';
import {useNavigate, useRouterState} from '@tanstack/react-router';
import {Modal} from '@carbon/react';
import {useTranslation} from 'react-i18next';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {GenericErrorPage} from '#/shared/pages/GenericErrorPage';
import {VisuallyHiddenH1} from '#/operate/shared/VisuallyHiddenH1/VisuallyHiddenH1';
import {InstanceDetail} from '#/operate/shared/InstanceDetail/InstanceDetail';
import {Frame} from '#/operate/shared/Frame/Frame';
import {EmptyState} from '#/operate/components/EmptyState/EmptyState';
import permissionDeniedIconUrl from '#/operate/assets/permission-denied.svg';
import {useCallHierarchy} from '#/operate/shared/Operations/Operations.queries';
import {useDiagramXml} from '#/operate/pages/Processes/useDiagramXml';
import {ProcessInstancePageProvider} from './ProcessInstancePageProvider';
import {ProcessInstanceHeader} from './ProcessInstanceHeader';
import {ProcessInstanceHeaderSkeleton} from './ProcessInstanceHeaderSkeleton';
import {ProcessInstanceBreadcrumb} from './ProcessInstanceBreadcrumb';
import {ProcessInstanceModificationFooter} from './ProcessInstanceModificationFooter';
import {useModificationController} from './useProcessInstanceModification';
import {useModificationLeaveBlocker} from './useModificationLeaveBlocker';
import {ProcessInstanceHelperModal} from './ProcessInstanceHelperModal';
import {useProcessInstance} from './processInstance.queries';
import {ENABLE_VARIABLE_HISTORY} from '#/shared/feature-flags';
import {
	getProcessInstanceTabPath,
	hasProcessInstanceSelection,
	type ProcessInstanceSearch,
} from './processInstanceSearch';
import {Container} from './styled';

type Props = {
	processInstanceId: string;
	search: ProcessInstanceSearch;
	topPanel?: React.ReactNode;
	bottomPanel?: React.ReactNode;
	headerOperations?: React.ReactNode;
};

const ProcessInstance: React.FC<Props> = ({processInstanceId, search, topPanel, bottomPanel, headerOperations}) => {
	const {t} = useTranslation();
	const navigate = useNavigate();
	const {query, isUnauthorized, isNotFound, isGenericError} = useProcessInstance(processInstanceId);
	const {data: processInstance, error, refetch} = query;
	const {data: diagram, isPending: isDiagramPending} = useDiagramXml(processInstance?.processDefinitionKey);
	const pathname = useRouterState({select: (state) => state.location.pathname});
	const isVariablesTab = pathname.endsWith('/variables');
	const modification = useModificationController(processInstanceId);
	const {isModificationModeEnabled} = modification;
	const blocker = useModificationLeaveBlocker({
		processInstanceId,
		disabled: !isModificationModeEnabled || isUnauthorized || isNotFound,
	});
	const isVariableHistoryOpen = ENABLE_VARIABLE_HISTORY && search.variableHistory !== undefined && isVariablesTab;
	const previousSelection = useRef({
		processInstanceId,
		hasSelection: hasProcessInstanceSelection(search),
		elementId: search.elementId,
		isVariableHistoryOpen,
	});
	const {data: hierarchy} = useCallHierarchy(processInstanceId, {
		enabled: processInstance !== undefined && error === null,
	});

	useEffect(() => {
		if (isNotFound) {
			notificationsStore.displayNotification({
				kind: 'error',
				title: t('operate.processInstance.notFoundNotificationTitle', {processInstanceId}),
				isDismissable: true,
			});
			void navigate({
				to: '/operate-carbon/processes',
				search: {active: true, incidents: true, suspended: true, completed: false, canceled: false},
				replace: true,
			});
		}
	}, [isNotFound, processInstanceId, navigate, t]);

	useEffect(() => {
		const hasSelection = hasProcessInstanceSelection(search);
		const previous = previousSelection.current;
		if (previous.processInstanceId !== processInstanceId) {
			previousSelection.current = {processInstanceId, hasSelection, elementId: search.elementId, isVariableHistoryOpen};
			return;
		}
		if (!processInstance) {
			return;
		}
		const isFirstSelection = !previous.hasSelection && hasSelection;
		const hasSwitchedElement = previous.elementId && search.elementId && previous.elementId !== search.elementId;
		if (hasSwitchedElement && !isFirstSelection && isDiagramPending) {
			return;
		}
		const isSwitchingToCallActivity =
			hasSwitchedElement &&
			search.elementId !== undefined &&
			diagram?.businessObjects[search.elementId]?.$type === 'bpmn:CallActivity';
		previousSelection.current = {processInstanceId, hasSelection, elementId: search.elementId, isVariableHistoryOpen};
		const isHistorySuppressingSelectionNavigation =
			isVariablesTab && (isVariableHistoryOpen || previous.isVariableHistoryOpen);
		if (
			!isModificationModeEnabled &&
			!isHistorySuppressingSelectionNavigation &&
			(isFirstSelection || isSwitchingToCallActivity)
		) {
			void navigate({
				to: getProcessInstanceTabPath(processInstance.hasIncident ? 'incidents' : 'details'),
				params: {processInstanceId},
				search: true,
				replace: true,
			});
		}
	}, [
		processInstance,
		diagram,
		isDiagramPending,
		search,
		processInstanceId,
		navigate,
		isModificationModeEnabled,
		isVariablesTab,
		isVariableHistoryOpen,
	]);

	if (isUnauthorized) {
		return (
			<Container>
				<EmptyState
					icon={<img src={permissionDeniedIconUrl} alt="" />}
					heading={t('operate.processInstance.forbidden.heading')}
					description={t('operate.processInstance.forbidden.description')}
					link={{
						label: t('operate.processInstance.forbidden.learnMoreLink'),
						href: 'https://docs.camunda.io/docs/self-managed/operate-deployment/operate-authentication/#resource-based-permissions',
					}}
				/>
			</Container>
		);
	}

	if (isNotFound) {
		return null;
	}

	if (isGenericError && processInstance === undefined) {
		return (
			<Container>
				<GenericErrorPage reset={() => void refetch()} />
			</Container>
		);
	}

	if (processInstance === undefined) {
		return <ProcessInstancePending />;
	}

	return (
		<ProcessInstancePageProvider
			processInstanceId={processInstanceId}
			processInstance={processInstance}
			search={search}
			modification={modification}
		>
			<Container>
				<VisuallyHiddenH1>
					{t(
						isModificationModeEnabled
							? 'operate.processInstance.modification.pageHeading'
							: 'operate.processInstance.title',
					)}
				</VisuallyHiddenH1>
				<Frame
					frame={{
						isVisible: isModificationModeEnabled,
						headerTitle: t('operate.processInstance.modification.frameTitle'),
					}}
				>
					<InstanceDetail
						type="process"
						hasLoadingOverlay={modification.state.status === 'applying-modifications'}
						footer={isModificationModeEnabled ? <ProcessInstanceModificationFooter /> : undefined}
						breadcrumb={
							hierarchy && hierarchy.length > 0 ? (
								<ProcessInstanceBreadcrumb callHierarchy={hierarchy.slice(0, -1)} processInstance={processInstance} />
							) : undefined
						}
						header={<ProcessInstanceHeader operations={headerOperations} />}
						topPanel={topPanel ?? <div />}
						bottomPanel={bottomPanel ?? <div />}
					/>
				</Frame>
				<Modal
					open={blocker.status === 'blocked'}
					modalHeading={t('operate.processInstance.modification.leaveTitle')}
					preventCloseOnClickOutside
					onRequestClose={() => blocker.reset?.()}
					secondaryButtonText={t('operate.processInstance.modification.stay')}
					primaryButtonText={t('operate.processInstance.modification.leave')}
					onRequestSubmit={() => blocker.proceed?.()}
				>
					<p>{t('operate.processInstance.modification.leaveDescription')}</p>
				</Modal>
				<ProcessInstanceHelperModal />
			</Container>
		</ProcessInstancePageProvider>
	);
};

const ProcessInstancePending: React.FC = () => {
	const {t} = useTranslation();

	return (
		<Container>
			<VisuallyHiddenH1>{t('operate.processInstance.title')}</VisuallyHiddenH1>
			<InstanceDetail
				type="process"
				header={<ProcessInstanceHeaderSkeleton />}
				topPanel={<div />}
				bottomPanel={<div />}
			/>
		</Container>
	);
};

export {ProcessInstance, ProcessInstancePending};
