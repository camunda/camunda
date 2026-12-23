/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test} from 'fixtures';
import {navigateToApp} from '@pages/UtilitiesPage';
import {expect} from '@playwright/test';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {relativizePath, Paths} from 'utils/relativizePath';
import {createTestData} from 'utils/constants';
import {verifyAccess} from 'utils/accessVerification';
import {waitForItemInList} from 'utils/waitForItemInList';
import {cleanupUsers} from '../../utils/usersCleanup';

test.describe('Identity User Flows', () => {
  const createdUsernames: string[] = [];

  test.beforeEach(async ({loginPage, page}) => {
    await navigateToApp(page, 'identity');
    await loginPage.login('demo', 'demo');
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test.afterAll(async ({request}) => {
    await cleanupUsers(request, createdUsernames);
  });

  test('Admin user can delete user', async ({
    page,
    loginPage,
    identityUsersPage,
    identityHeader,
  }) => {
    const testData = createTestData({user: true});
    const testUser = testData.user!;
    await identityUsersPage.createUser({
      username: testUser.username,
      password: testUser.password,
      email: testUser.email!,
      name: testUser.name,
    });

    await expect(identityUsersPage.usersList).toBeVisible();
    await expect(identityUsersPage.usersList).toContainText(testUser.username);
    await identityUsersPage.deleteUser(testUser);
    await identityHeader.logout();
    await expect(page).toHaveURL(
      `${relativizePath(Paths.login('identity'))}?next=/identity/`,
    );

    await test.step(`Deleted user cannot access Identity`, async () => {
      await navigateToApp(page, `identity`);
      await loginPage.login(testUser.username, testUser.password);
      await expect(page).toHaveURL(new RegExp(`identity`));
      await loginPage.expectInvalidCredentialsError();
    });

    await test.step(`Deleted user cannot access Tasklist`, async () => {
      await navigateToApp(page, `tasklist`);
      await loginPage.login(testUser.username, testUser.password);
      await expect(page).toHaveURL(new RegExp(`tasklist`));
      await loginPage.expectInvalidCredentialsError();
    });

    await test.step(`Deleted user cannot access Operate`, async () => {
      await navigateToApp(page, `operate`);
      await loginPage.login(testUser.username, testUser.password);
      await expect(page).toHaveURL(new RegExp(`operate`));
      await loginPage.expectInvalidCredentialsError();
    });
  });

  // eslint-disable-next-line playwright/expect-expect
  test('Brand new user cannot access any OC cluster apps', async ({
    page,
    loginPage,
    identityUsersPage,
    identityHeader,
    accessDeniedPage,
  }) => {
    let testUser:
      | {username: string; password: string; email?: string; name?: string}
      | undefined;

    await test.step(`Create new user`, async () => {
      const testData = createTestData({user: true});
      testUser = testData.user!;

      await identityUsersPage.createUser({
        username: testUser.username,
        password: testUser.password,
        email: testUser.email!,
        name: testUser.name ?? testUser.username,
      });

      createdUsernames.push(testUser.username);
    });

    await test.step(`Login with the new user and verify Identity access is denied`, async () => {
      await identityHeader.logout();
      await loginPage.login(testUser!.username, testUser!.password);

      await accessDeniedPage.expectAccessDenied();
    });

    await test.step(`Verify Operate access is denied`, async () => {
      await page.goto(relativizePath(`/operate`));
      await accessDeniedPage.expectAccessDenied();
      await verifyAccess(page, false, 'operate');
    });
  });

  test('Admin user can grant and revoke component authorization for user', async ({
    page,
    loginPage,
    identityUsersPage,
    identityHeader,
    identityAuthorizationsPage,
    accessDeniedPage,
  }) => {
    test.slow();

    let testUser: {
      username: string;
      name: string;
      email: string;
      password: string;
    };
    const verifyAccessWithRetry = async (
      shouldHaveAccess: boolean,
      appName?: string,
    ) => {
      try {
        await verifyAccess(page, shouldHaveAccess, appName);
      } catch (e) {
        const message = String(e);
        if (appName && message.includes('net::ERR_ABORTED')) {
          await page.waitForTimeout(1000);
          await page.goto(`${process.env.CORE_APPLICATION_URL}/${appName}/`, {
            waitUntil: 'domcontentloaded',
            timeout: 120_000,
          });
          await verifyAccess(page, shouldHaveAccess, appName);
          return;
        }
        throw e;
      }
    };

    await test.step(`Create new user`, async () => {
      const testData = createTestData({user: true});
      testUser = testData.user!;

      await identityUsersPage.createUser({
        username: testUser.username,
        password: testUser.password,
        email: testUser.email,
        name: testUser.name,
      });

      createdUsernames.push(testUser.username);
    });

    await test.step(`Grant Authorizations to user for all applications`, async () => {
      await identityAuthorizationsPage.navigateToAuthorizations();
      await expect(page).toHaveURL(relativizePath(Paths.authorizations()));

      await identityAuthorizationsPage.createAuthorization({
        ownerType: 'User',
        ownerId: testUser.username,
        resourceType: 'Component',
        resourceId: '*',
        accessPermissions: ['Access'],
      });

      const authorizationItem = identityAuthorizationsPage.getAuthorizationCell(
        testUser!.username,
      );

      await waitForItemInList(page, authorizationItem, {
        shouldBeVisible: true,
        timeout: 10000,
        onAfterReload: () =>
          identityAuthorizationsPage.selectResourceTypeTab('Component'),
        clickNext: true,
      });
    });

    await test.step(`Login with the new user and verify Identity access`, async () => {
      await identityHeader.logout();
      await loginPage.login(testUser!.username, testUser!.password);
      await expect(page).toHaveURL(new RegExp(`identity`), {timeout: 60_000});

      await verifyAccessWithRetry(true);
    });

    await test.step(`Verify Operate access`, async () => {
      await verifyAccessWithRetry(true, 'operate');
    });

    await test.step(`Verify Tasklist access`, async () => {
      await verifyAccessWithRetry(true, 'tasklist');
      const usernameField = page.getByLabel('Username');
      if (await usernameField.isVisible({timeout: 1000}).catch(() => false)) {
        await loginPage.login(testUser!.username, testUser!.password);
        await expect(page).toHaveURL(new RegExp(`tasklist`), {timeout: 60_000});
        await verifyAccessWithRetry(true, 'tasklist');
      }
    });

    await test.step(`Logout, login with demo and delete the created authorization`, async () => {
      // The new user can still be signed in here, and then no login form shows.
      await page.context().clearCookies();
      await identityAuthorizationsPage.navigateToAuthorizations();
      await loginPage.login('demo', 'demo');
      await expect(page).toHaveURL(relativizePath(Paths.authorizations()));

      await identityAuthorizationsPage.selectResourceTypeTab('Component');
      await identityAuthorizationsPage.clickDeleteAuthorizationButton(
        testUser!.username,
      );

      await expect(
        identityAuthorizationsPage.deleteAuthorizationModal,
      ).toBeVisible();
      await identityAuthorizationsPage.clickDeleteAuthorizationSubButton();
      await expect(
        identityAuthorizationsPage.deleteAuthorizationModal,
      ).toBeHidden();

      const authorizationItem = identityAuthorizationsPage.getAuthorizationCell(
        testUser!.username,
      );

      await waitForItemInList(page, authorizationItem, {
        shouldBeVisible: false,
        timeout: 15000,
        onAfterReload: () =>
          identityAuthorizationsPage.selectResourceTypeTab('Component'),
      });
    });

    await test.step(`Logout and login with the new user`, async () => {
      await identityHeader.logout();
      await loginPage.login(testUser!.username, testUser!.password);
    });

    await test.step(`Verify Identity access is denied`, async () => {
      await verifyAccessWithRetry(false);
    });

    await test.step(`Verify Tasklist access is denied`, async () => {
      // Tasklist V1 can ask for the credentials again, either before showing
      // the access denied page or by redirecting away from it.
      await expect(async () => {
        await page.goto(relativizePath(`/tasklist`));
        if (process.env.CAMUNDA_TASKLIST_V2_MODE_ENABLED === 'false') {
          const usernameField = page.getByLabel('Username');
          await expect(
            usernameField.or(accessDeniedPage.accessDeniedMessage),
          ).toBeVisible({timeout: 30_000});
          if (await usernameField.isVisible()) {
            await loginPage.login(testUser!.username, testUser!.password);
          }
        }
        await accessDeniedPage.expectAccessDenied();
      }).toPass({timeout: 120_000});
    });
  });
});
