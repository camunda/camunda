/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test as base, expect, type Cookie} from '@playwright/test';
import AxeBuilder from '@axe-core/playwright';
import {OperateHomePage} from '@pages/OperateHomePage';
import {TaskPanelPage} from '@pages/TaskPanelPage';
import {LoginPage} from '@pages/LoginPage';
import {OperateProcessesPage} from '@pages/OperateProcessesPage';
import {OperateProcessInstancePage} from '@pages/OperateProcessInstancePage';
import {OperateDecisionInstancePage} from '@pages/OperateDecisionInstancePage';
import {OperateDecisionsPage} from '@pages/OperateDecisionsPage';
import {OperateFiltersPanelPage} from '@pages/OperateFiltersPanelPage';
import {OperateDashboardPage} from '@pages/OperateDashboardPage';
import {OperateDiagramPage} from '@pages/OperateDiagramPage';
import {OperateProcessMigrationModePage} from '@pages/OperateProcessMigrationModePage';
import {OperateProcessModificationModePage} from '@pages/OperateProcessModificationModePage';
import {OperateProcessInstanceViewModificationModePage} from '@pages/OperateProcessInstanceViewModificationMode';
import {TaskDetailsPage} from '@pages/TaskDetailsPage';
import {TasklistHeader} from '@pages/TasklistHeader';
import {TasklistProcessesPage} from '@pages/TasklistProcessesPage';
import {IdentityHeader} from '@pages/IdentityHeader';
import {IdentityAuthorizationsPage} from '@pages/IdentityAuthorizationsPage';
import {IdentityGroupsPage} from '@pages/IdentityGroupsPage';
import {IdentityUsersPage} from '@pages/IdentityUsersPage';
import {IdentityMappingRulesPage} from '@pages/IdentityMappingRulesPage';
import {IdentityRolesPage} from '@pages/IdentityRolesPage';
import {IdentityTenantsPage} from '@pages/IdentityTenantsPage';
import {IdentityRolesDetailsPage} from '@pages/IdentityRolesDetailsPage';
import {IdentityAuditLogPage} from '@pages/IdentityAuditLogPage';
import {IdentityGlobalTaskListenersPage} from '@pages/IdentityGlobalTaskListenersPage';
import {IdentityMcpProcessesPage} from '@pages/IdentityMcpProcessesPage';
import {OperateOperationsDetailsPage} from '@pages/OperateOperationsDetailsPage';
import {OperateOperationsLogPage} from '@pages/OperateOperationsLogPage';
import {SwaggerPage} from '@pages/SwaggerPage';
import {OperateBatchOperationsPage} from '@pages/OperateBatchOperationsPage';
import {logInViaApi} from 'utils/logInViaApi';

type PlaywrightFixtures = {
  makeAxeBuilder: () => AxeBuilder;
  operateHomePage: OperateHomePage;
  loginPage: LoginPage;
  taskPanelPage: TaskPanelPage;
  operateProcessesPage: OperateProcessesPage;
  operateProcessInstancePage: OperateProcessInstancePage;
  operateDecisionInstancePage: OperateDecisionInstancePage;
  operateDecisionsPage: OperateDecisionsPage;
  operateFiltersPanelPage: OperateFiltersPanelPage;
  operateDashboardPage: OperateDashboardPage;
  operateDiagramPage: OperateDiagramPage;
  operateProcessMigrationModePage: OperateProcessMigrationModePage;
  operateProcessModificationModePage: OperateProcessModificationModePage;
  operateProcessInstanceViewModificationModePage: OperateProcessInstanceViewModificationModePage;
  operateOperationsDetailsPage: OperateOperationsDetailsPage;
  operateOperationsLogPage: OperateOperationsLogPage;
  operateBatchOperationsPage: OperateBatchOperationsPage;
  taskDetailsPage: TaskDetailsPage;
  tasklistHeader: TasklistHeader;
  tasklistProcessesPage: TasklistProcessesPage;
  resetData: () => Promise<void>;
  identityHeader: IdentityHeader;
  identityMappingRulesPage: IdentityMappingRulesPage;
  identityUsersPage: IdentityUsersPage;
  identityGroupsPage: IdentityGroupsPage;
  identityAuthorizationsPage: IdentityAuthorizationsPage;
  identityRolesPage: IdentityRolesPage;
  identityTenantsPage: IdentityTenantsPage;
  identityRolesDetailsPage: IdentityRolesDetailsPage;
  identityAuditLogPage: IdentityAuditLogPage;
  identityMcpProcessesPage: IdentityMcpProcessesPage;
  swaggerPage: SwaggerPage;
  identityGlobalTaskListenersPage: IdentityGlobalTaskListenersPage;
  suppressHelperModals: void;
  enableOperateDesignSystem: boolean;
  operateDesignSystemFlag: void;
};

const publicTest = base.extend<PlaywrightFixtures>({
  suppressHelperModals: [
    async ({page}, use) => {
      await page.addInitScript(() => {
        const current = JSON.parse(
          window.localStorage.getItem('sharedState') || '{}',
        );
        window.localStorage.setItem(
          'sharedState',
          JSON.stringify({...current, hideProcessInstanceHelperModal: true}),
        );
      });
      await use();
    },
    {auto: true},
  ],
  enableOperateDesignSystem: [true, {option: true}],
  operateDesignSystemFlag: [
    async ({context, enableOperateDesignSystem}, use) => {
      if (enableOperateDesignSystem) {
        await context.addInitScript(() => {
          const enabledFlags: string[] = JSON.parse(
            sessionStorage.getItem('enabledFeatureFlags') ?? '[]',
          );
          sessionStorage.setItem(
            'enabledFeatureFlags',
            JSON.stringify([
              ...new Set([...enabledFlags, 'operateDesignSystem']),
            ]),
          );
        });
      }
      await use();
    },
    {auto: true},
  ],
  makeAxeBuilder: async ({page}, use) => {
    const makeAxeBuilder = () =>
      new AxeBuilder({page}).withTags([
        'best-practice',
        'wcag2a',
        'wcag2aa',
        'cat.semantics',
        'cat.forms',
      ]);

    await use(makeAxeBuilder);
  },
  operateHomePage: async ({page, enableOperateDesignSystem}, use) => {
    await use(new OperateHomePage(page, enableOperateDesignSystem));
  },
  operateDashboardPage: async ({page, enableOperateDesignSystem}, use) => {
    await use(new OperateDashboardPage(page, enableOperateDesignSystem));
  },
  operateDiagramPage: async ({page, enableOperateDesignSystem}, use) => {
    await use(new OperateDiagramPage(page, enableOperateDesignSystem));
  },
  operateProcessMigrationModePage: async (
    {page, enableOperateDesignSystem},
    use,
  ) => {
    await use(
      new OperateProcessMigrationModePage(page, enableOperateDesignSystem),
    );
  },
  operateProcessModificationModePage: async (
    {page, enableOperateDesignSystem},
    use,
  ) => {
    await use(
      new OperateProcessModificationModePage(page, enableOperateDesignSystem),
    );
  },
  loginPage: async ({page}, use) => {
    await use(new LoginPage(page));
  },
  swaggerPage: async ({page}, use) => {
    await use(new SwaggerPage(page));
  },
  taskPanelPage: async ({page}, use) => {
    await use(new TaskPanelPage(page));
  },
  operateProcessesPage: async ({page, enableOperateDesignSystem}, use) => {
    await use(new OperateProcessesPage(page, enableOperateDesignSystem));
  },
  operateProcessInstancePage: async (
    {page, enableOperateDesignSystem},
    use,
  ) => {
    await use(new OperateProcessInstancePage(page, enableOperateDesignSystem));
  },
  operateDecisionInstancePage: async ({page}, use) => {
    await use(new OperateDecisionInstancePage(page));
  },
  operateDecisionsPage: async ({page, enableOperateDesignSystem}, use) => {
    await use(new OperateDecisionsPage(page, enableOperateDesignSystem));
  },
  operateFiltersPanelPage: async ({page, enableOperateDesignSystem}, use) => {
    await use(new OperateFiltersPanelPage(page, enableOperateDesignSystem));
  },
  operateProcessInstanceViewModificationModePage: async (
    {page, enableOperateDesignSystem},
    use,
  ) => {
    await use(
      new OperateProcessInstanceViewModificationModePage(
        page,
        enableOperateDesignSystem,
      ),
    );
  },
  operateOperationsDetailsPage: async (
    {page, enableOperateDesignSystem},
    use,
  ) => {
    await use(
      new OperateOperationsDetailsPage(page, enableOperateDesignSystem),
    );
  },
  operateOperationsLogPage: async ({page, enableOperateDesignSystem}, use) => {
    await use(new OperateOperationsLogPage(page, enableOperateDesignSystem));
  },
  operateBatchOperationsPage: async (
    {page, enableOperateDesignSystem},
    use,
  ) => {
    await use(new OperateBatchOperationsPage(page, enableOperateDesignSystem));
  },
  taskDetailsPage: async ({page}, use) => {
    await use(new TaskDetailsPage(page));
  },
  tasklistHeader: async ({page}, use) => {
    await use(new TasklistHeader(page));
  },
  tasklistProcessesPage: async ({page}, use) => {
    await use(new TasklistProcessesPage(page));
  },

  identityHeader: async ({page}, use) => {
    await use(new IdentityHeader(page));
  },
  identityMappingRulesPage: async ({page}, use) => {
    await use(new IdentityMappingRulesPage(page));
  },

  identityUsersPage: async ({page}, use) => {
    await use(new IdentityUsersPage(page));
  },

  identityGroupsPage: async ({page}, use) => {
    await use(new IdentityGroupsPage(page));
  },

  identityAuthorizationsPage: async ({page}, use) => {
    await use(new IdentityAuthorizationsPage(page));
  },

  identityRolesPage: async ({page}, use) => {
    await use(new IdentityRolesPage(page));
  },

  identityTenantsPage: async ({page}, use) => {
    await use(new IdentityTenantsPage(page));
  },

  identityRolesDetailsPage: async ({page}, use) => {
    await use(new IdentityRolesDetailsPage(page));
  },
  identityAuditLogPage: async ({page}, use) => {
    await use(new IdentityAuditLogPage(page));
  },
  identityGlobalTaskListenersPage: async ({page}, use) => {
    await use(new IdentityGlobalTaskListenersPage(page));
  },
  identityMcpProcessesPage: async ({page}, use) => {
    await use(new IdentityMcpProcessesPage(page));
  },
});

type AuthWorkerFixtures = {
  loginUser: {username: string; password: string};
  loginState: {cookies: Cookie[]; csrfToken: string};
};

const test = publicTest.extend<NonNullable<unknown>, AuthWorkerFixtures>({
  loginUser: [
    {
      username: process.env.TEST_USERNAME ?? 'demo',
      password: process.env.TEST_PASSWORD ?? 'demo',
    },
    {scope: 'worker'},
  ],
  loginState: [
    async ({browser, loginUser}, use) => {
      const baseURL =
        process.env.CORE_APPLICATION_URL ?? 'http://localhost:8080';
      const context = await browser.newContext();
      let csrfToken = '';
      let cookies: Cookie[] = [];
      // loginState is worker-scoped, so a login that silently fails would send
      // every test on this worker (and its retries) to the login screen. Retry
      // the login until the session cookie is actually established, and fail
      // loudly if it never is, instead of proceeding unauthenticated.
      await expect(async () => {
        const login = await logInViaApi(context.request, baseURL, loginUser);
        expect(login.response.status()).toBe(204);
        csrfToken = login.csrfToken;
        cookies = await context.cookies();
        expect(
          cookies.some((cookie) => cookie.name === 'camunda-session'),
        ).toBe(true);
      }).toPass({timeout: 30_000});
      await context.close();
      await use({cookies, csrfToken});
    },
    {scope: 'worker'},
  ],
  page: async ({context, loginState, loginUser}, use) => {
    await context.addCookies(loginState.cookies);
    // The worker's session can expire during a long run. Renew it here, before
    // the CSRF init script is registered, so only one script writes the token
    // and it matches the session cookie in this context.
    const baseURL = process.env.CORE_APPLICATION_URL ?? 'http://localhost:8080';
    const me = await context.request.get(`${baseURL}/v2/authentication/me`);
    if (me.status() === 401) {
      const login = await logInViaApi(context.request, baseURL, loginUser);
      expect(login.response.status()).toBe(204);
      loginState.csrfToken = login.csrfToken;
      loginState.cookies = await context.cookies();
    }
    await context.addInitScript((csrfToken) => {
      sessionStorage.setItem('X-CSRF-TOKEN', csrfToken);
    }, loginState.csrfToken);
    const page = await context.newPage();
    await use(page);
  },
});

export {test, publicTest};
