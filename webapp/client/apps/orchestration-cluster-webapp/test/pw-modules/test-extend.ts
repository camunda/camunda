/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test as base, type Locator} from '@playwright/test';
import {defineNetworkFixture, type NetworkFixture} from '@msw/playwright';
import type {AnyHandler} from 'msw';
import {HttpNetworkFrame} from 'msw/experimental';
import AxeBuilder from '@axe-core/playwright';
import {LoginPage} from '#/pages/Login.page';
import {TasklistIndexPage} from '#/pages/tasklist/TasklistIndex.page';
import {TasklistProcessesPage} from '#/pages/tasklist/TasklistProcesses.page';
import {TasklistCasesPage} from '#/pages/tasklist/TasklistCases.page';
import {TaskDetailPage} from '#/pages/tasklist/TaskDetail.page';
import {OperateIndexPage} from '#/pages/operate/OperateIndex.page';
import {OperatePreviewPage} from '#/pages/operate/OperatePreview.page';
import {OperatePreviewBatchOperationsPage} from '#/pages/operate/OperatePreviewBatchOperations.page';
import {OperatePreviewDecisionsPage} from '#/pages/operate/OperatePreviewDecisions.page';
import {OperatePreviewOperationsLogPage} from '#/pages/operate/OperatePreviewOperationsLog.page';
import {OperatePreviewProcessesPage} from '#/pages/operate/OperatePreviewProcesses.page';
import {OperatePreviewProcessInstancePage} from '#/pages/operate/OperatePreviewProcessInstance.page';
import {OperateBatchOperationsPage} from '#/pages/operate/OperateBatchOperations.page';
import {OperateProcessesPage} from '#/pages/operate/OperateProcesses.page';
import {OperateProcessInstancePage} from '#/pages/operate/OperateProcessInstance.page';
import {OperateDecisionsPage} from '#/pages/operate/OperateDecisions.page';
import {OperateDecisionInstancePage} from '#/pages/operate/OperateDecisionInstance.page';
import {OperateOperationsLogPage} from '#/pages/operate/OperateOperationsLog.page';
import {AdminIndexPage} from '#/pages/admin/AdminIndex.page';
import {AdminLoginPage} from '#/pages/admin/AdminLogin.page';
import {AdminSetupPage} from '#/pages/admin/AdminSetup.page';
import {AdminMcpProcessesPage} from '#/pages/admin/AdminMcpProcesses.page';
import {AdminOperationsLogPage} from '#/pages/admin/AdminOperationsLog.page';
import {AdminMappingRulesPage} from '#/pages/admin/AdminMappingRules.page';
import {AdminRolesPage} from '#/pages/admin/AdminRoles.page';
import {AdminRoleDetailPage} from '#/pages/admin/AdminRoleDetail.page';
import {AdminTenantsPage} from '#/pages/admin/AdminTenants.page';
import {AdminTenantDetailPage} from '#/pages/admin/AdminTenantDetail.page';
import {AdminGroupsPage} from '#/pages/admin/AdminGroups.page';
import {AdminGroupDetailPage} from '#/pages/admin/AdminGroupDetail.page';
import {AdminUsersPage} from '#/pages/AdminUsers.page';
import {AdminUserDetailPage} from '#/pages/AdminUserDetail.page';
import {AdminClusterVariablesPage} from '#/pages/admin/AdminClusterVariables.page';
import {AdminGlobalTaskListenersPage} from '#/pages/admin/AdminGlobalTaskListeners.page';
import {AdminAuthorizationsPage} from '#/pages/admin/AdminAuthorizations.page';
import {NotFoundPage} from '#/pages/NotFound.page';
import {ForbiddenPage} from '#/pages/Forbidden.page';
import {ComponentAccessDeniedPage} from '#/pages/ComponentAccessDenied.page';
import {TasklistLoginPage} from '#/pages/tasklist/TasklistLogin.page';

type Fixtures = {
	handlers: Array<AnyHandler>;
	isProcessInstanceHelperHidden: boolean;
	network: NetworkFixture;
	makeAxeBuilder: () => AxeBuilder;
	expectAfterRetries: (locator: Locator) => Promise<void>;
	loginPage: LoginPage;
	tasklistLoginPage: TasklistLoginPage;
	tasklistIndexPage: TasklistIndexPage;
	tasklistProcessesPage: TasklistProcessesPage;
	tasklistCasesPage: TasklistCasesPage;
	taskDetailPage: TaskDetailPage;
	operateIndexPage: OperateIndexPage;
	operatePreviewPage: OperatePreviewPage;
	operatePreviewDecisionsPage: OperatePreviewDecisionsPage;
	operatePreviewOperationsLogPage: OperatePreviewOperationsLogPage;
	operatePreviewProcessesPage: OperatePreviewProcessesPage;
	operatePreviewBatchOperationsPage: OperatePreviewBatchOperationsPage;
	operatePreviewProcessInstancePage: OperatePreviewProcessInstancePage;
	operateBatchOperationsPage: OperateBatchOperationsPage;
	operateProcessesPage: OperateProcessesPage;
	operateProcessInstancePage: OperateProcessInstancePage;
	operateDecisionsPage: OperateDecisionsPage;
	operateDecisionInstancePage: OperateDecisionInstancePage;
	operateOperationsLogPage: OperateOperationsLogPage;
	adminIndexPage: AdminIndexPage;
	adminLoginPage: AdminLoginPage;
	adminSetupPage: AdminSetupPage;
	adminMcpProcessesPage: AdminMcpProcessesPage;
	adminOperationsLogPage: AdminOperationsLogPage;
	adminMappingRulesPage: AdminMappingRulesPage;
	adminRolesPage: AdminRolesPage;
	adminRoleDetailPage: AdminRoleDetailPage;
	adminTenantsPage: AdminTenantsPage;
	adminTenantDetailPage: AdminTenantDetailPage;
	adminGroupsPage: AdminGroupsPage;
	adminGroupDetailPage: AdminGroupDetailPage;
	adminUsersPage: AdminUsersPage;
	adminUserDetailPage: AdminUserDetailPage;
	adminClusterVariablesPage: AdminClusterVariablesPage;
	adminGlobalTaskListenersPage: AdminGlobalTaskListenersPage;
	adminAuthorizationsPage: AdminAuthorizationsPage;
	notFoundPage: NotFoundPage;
	forbiddenPage: ForbiddenPage;
	componentAccessDeniedPage: ComponentAccessDeniedPage;
};

const test = base.extend<Fixtures>({
	makeAxeBuilder: async ({page}, use) => {
		// TODO: drop the exclusion once https://github.com/camunda/design-system/issues/1114 is fixed
		const makeAxeBuilder = () => new AxeBuilder({page}).exclude('[data-slot="user-menu-trigger"]');
		await use(makeAxeBuilder);
	},
	expectAfterRetries: async ({page}, use) => {
		await page.clock.install();
		await use(async (locator) => {
			await expect(async () => {
				await page.clock.fastForward(5000);
				await expect(locator).toBeVisible({timeout: 250});
			}).toPass();
		});
	},
	loginPage: async ({page}, use) => {
		await use(new LoginPage(page));
	},
	tasklistLoginPage: async ({page}, use) => {
		await use(new TasklistLoginPage(page));
	},
	tasklistIndexPage: async ({page}, use) => {
		await use(new TasklistIndexPage(page));
	},
	tasklistProcessesPage: async ({page}, use) => {
		await use(new TasklistProcessesPage(page));
	},
	tasklistCasesPage: async ({page}, use) => {
		await use(new TasklistCasesPage(page));
	},
	taskDetailPage: async ({page}, use) => {
		await use(new TaskDetailPage(page));
	},
	operateIndexPage: async ({page}, use) => {
		await use(new OperateIndexPage(page));
	},
	operatePreviewPage: async ({page}, use) => {
		await use(new OperatePreviewPage(page));
	},
	operatePreviewDecisionsPage: async ({page}, use) => {
		await use(new OperatePreviewDecisionsPage(page));
	},
	operatePreviewOperationsLogPage: async ({page}, use) => {
		await use(new OperatePreviewOperationsLogPage(page));
	},
	operatePreviewProcessesPage: async ({page}, use) => {
		await use(new OperatePreviewProcessesPage(page));
	},
	operatePreviewBatchOperationsPage: async ({page}, use) => {
		await use(new OperatePreviewBatchOperationsPage(page));
	},
	operatePreviewProcessInstancePage: async ({page}, use) => {
		await use(new OperatePreviewProcessInstancePage(page));
	},
	operateBatchOperationsPage: async ({page}, use) => {
		await use(new OperateBatchOperationsPage(page));
	},
	operateProcessesPage: async ({page}, use) => {
		await use(new OperateProcessesPage(page));
	},
	operateProcessInstancePage: async ({page}, use) => {
		await use(new OperateProcessInstancePage(page));
	},
	operateDecisionsPage: async ({page}, use) => {
		await use(new OperateDecisionsPage(page));
	},
	operateDecisionInstancePage: async ({page}, use) => {
		await use(new OperateDecisionInstancePage(page));
	},
	operateOperationsLogPage: async ({page}, use) => {
		await use(new OperateOperationsLogPage(page));
	},
	adminIndexPage: async ({page}, use) => {
		await use(new AdminIndexPage(page));
	},
	adminLoginPage: async ({page}, use) => {
		await use(new AdminLoginPage(page));
	},
	adminSetupPage: async ({page}, use) => {
		await use(new AdminSetupPage(page));
	},
	adminMcpProcessesPage: async ({page}, use) => {
		await use(new AdminMcpProcessesPage(page));
	},
	adminMappingRulesPage: async ({page}, use) => {
		await use(new AdminMappingRulesPage(page));
	},
	adminTenantsPage: async ({page}, use) => {
		await use(new AdminTenantsPage(page));
	},
	adminTenantDetailPage: async ({page}, use) => {
		await use(new AdminTenantDetailPage(page));
	},
	adminClusterVariablesPage: async ({page}, use) => {
		await use(new AdminClusterVariablesPage(page));
	},
	adminGlobalTaskListenersPage: async ({page}, use) => {
		await use(new AdminGlobalTaskListenersPage(page));
	},
	adminAuthorizationsPage: async ({page}, use) => {
		await use(new AdminAuthorizationsPage(page));
	},
	adminOperationsLogPage: async ({page}, use) => {
		await use(new AdminOperationsLogPage(page));
	},
	adminRolesPage: async ({page}, use) => {
		await use(new AdminRolesPage(page));
	},
	adminRoleDetailPage: async ({page}, use) => {
		await use(new AdminRoleDetailPage(page));
	},
	adminGroupsPage: async ({page}, use) => {
		await use(new AdminGroupsPage(page));
	},
	adminGroupDetailPage: async ({page}, use) => {
		await use(new AdminGroupDetailPage(page));
	},
	adminUsersPage: async ({page}, use) => {
		await use(new AdminUsersPage(page));
	},
	adminUserDetailPage: async ({page}, use) => {
		await use(new AdminUserDetailPage(page));
	},
	notFoundPage: async ({page}, use) => {
		await use(new NotFoundPage(page));
	},
	forbiddenPage: async ({page}, use) => {
		await use(new ForbiddenPage(page));
	},
	componentAccessDeniedPage: async ({page}, use) => {
		await use(new ComponentAccessDeniedPage(page));
	},
	handlers: [[], {option: true}],
	isProcessInstanceHelperHidden: [true, {option: true}],
	page: async ({page, isProcessInstanceHelperHidden}, use) => {
		if (isProcessInstanceHelperHidden) {
			await page.addInitScript(() => localStorage.setItem('operate.hideProcessInstanceHelperModal', 'true'));
		}
		await use(page);
	},
	network: [
		async ({context, handlers, baseURL}, use) => {
			const appOrigin = baseURL === undefined ? undefined : new URL(baseURL).origin;

			const network = defineNetworkFixture({
				context,
				handlers,
				onUnhandledFrame({frame, defaults}) {
					if (!(frame instanceof HttpNetworkFrame)) {
						return;
					}
					const {request} = frame.data;
					const url = new URL(request.url);
					if (
						request.method === 'GET' &&
						url.origin === appOrigin &&
						request.headers.get('accept')?.includes('text/html')
					) {
						return;
					}
					defaults.error();
				},
			});

			await network.enable();
			await use(network);
			await network.disable();
		},
		{auto: true},
	],
});

export {expect, test};
