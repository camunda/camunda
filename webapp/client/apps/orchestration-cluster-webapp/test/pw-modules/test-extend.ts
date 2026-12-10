/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, test as base, type Locator, type Page} from '@playwright/test';
import {defineNetworkFixture, type NetworkFixture} from '@msw/playwright';
import type {AnyHandler} from 'msw';
import {HttpNetworkFrame} from 'msw/experimental';
import AxeBuilder from '@axe-core/playwright';
import {LoginPage} from '#/pages/Login.page';
import {TasklistIndexPage} from '#/pages/tasklist/TasklistIndex.page';
import {TasklistProcessesPage} from '#/pages/tasklist/TasklistProcesses.page';
import {TasklistCasesPage} from '#/pages/tasklist/TasklistCases.page';
import {TaskDetailPage} from '#/pages/tasklist/TaskDetail.page';
import {OperateDashboardPage} from '#/pages/operate/OperateDashboard.page';
import {OperatePreviewProcessesPage} from '#/pages/operate/OperatePreviewProcesses.page';
import {OperatePreviewProcessInstancePage} from '#/pages/operate/OperatePreviewProcessInstance.page';
import {OperateBatchOperationsPage} from '#/pages/operate/OperateBatchOperations.page';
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
	enableOperateDesignSystem: boolean;
	operateDesignSystemFlag: void;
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
	operateDashboardPage: OperateDashboardPage;
	operatePreviewProcessesPage: OperatePreviewProcessesPage;
	operatePreviewProcessInstancePage: OperatePreviewProcessInstancePage;
	operateBatchOperationsPage: OperateBatchOperationsPage;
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

class SettledAxeBuilder extends AxeBuilder {
	readonly #page: Page;

	constructor(page: Page) {
		super({page});
		this.#page = page;
	}

	override async analyze() {
		await this.#page.evaluate(() =>
			Promise.all(
				document
					.getAnimations()
					.filter((animation) => animation instanceof CSSTransition)
					.map((animation) => animation.finished.catch(() => undefined)),
			),
		);
		return super.analyze();
	}
}

const test = base.extend<Fixtures>({
	enableOperateDesignSystem: [true, {option: true}],
	operateDesignSystemFlag: [
		async ({context, enableOperateDesignSystem}, use) => {
			if (enableOperateDesignSystem) {
				await context.addInitScript(() => {
					const enabledFlags: string[] = JSON.parse(sessionStorage.getItem('enabledFeatureFlags') ?? '[]');
					sessionStorage.setItem(
						'enabledFeatureFlags',
						JSON.stringify([...new Set([...enabledFlags, 'operateDesignSystem'])]),
					);
				});
			}
			await use();
		},
		{auto: true},
	],
	makeAxeBuilder: async ({page}, use) => {
		// TODO: drop the exclusion once https://github.com/camunda/design-system/issues/1114 is fixed
		const makeAxeBuilder = () => new SettledAxeBuilder(page).exclude('[data-slot="user-menu-trigger"]');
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
	operateDashboardPage: async ({page, enableOperateDesignSystem}, use) => {
		await use(new OperateDashboardPage(page, enableOperateDesignSystem));
	},
	operatePreviewProcessesPage: async ({page, enableOperateDesignSystem}, use) => {
		await use(new OperatePreviewProcessesPage(page, enableOperateDesignSystem));
	},
	operatePreviewProcessInstancePage: async ({page, enableOperateDesignSystem}, use) => {
		await use(new OperatePreviewProcessInstancePage(page, enableOperateDesignSystem));
	},
	operateBatchOperationsPage: async ({page, enableOperateDesignSystem}, use) => {
		await use(new OperateBatchOperationsPage(page, enableOperateDesignSystem));
	},
	operateDecisionsPage: async ({page, enableOperateDesignSystem}, use) => {
		await use(new OperateDecisionsPage(page, enableOperateDesignSystem));
	},
	operateDecisionInstancePage: async ({page, enableOperateDesignSystem}, use) => {
		await use(new OperateDecisionInstancePage(page, enableOperateDesignSystem));
	},
	operateOperationsLogPage: async ({page, enableOperateDesignSystem}, use) => {
		await use(new OperateOperationsLogPage(page, enableOperateDesignSystem));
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
