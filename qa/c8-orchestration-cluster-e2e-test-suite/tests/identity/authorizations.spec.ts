/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect} from '@playwright/test';
import {publicTest as test} from 'fixtures';
import {
  LOGIN_CREDENTIALS,
  createTestData,
  createComponentAuthorization,
  createSecretAuthorization,
  createUserAuthorization,
} from 'utils/constants';
import {waitForItemInList} from 'utils/waitForItemInList';
import {relativizePath, Paths} from 'utils/relativizePath';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {verifyAccess} from 'utils/accessVerification';
import {cleanupRoles} from 'utils/rolesCleanup';
import {isLegacyAdmin} from 'utils/adminUi';
import {cleanupUsers} from 'utils/usersCleanup';

const PROCESS_DEFINITION_RESOURCE_TYPE = 'PROCESS_DEFINITION';
const createdRoleIds: string[] = [];
const createdUserIds: string[] = [];

test.describe.serial('component authorizations CRUD', () => {
  let NEW_USER: {
    username: string;
    name: string;
    email: string;
    password: string;
  };
  let NEW_AUTH_ROLE: {id: string; name: string};
  let NEW_USER_AUTHORIZATION: NonNullable<
    ReturnType<typeof createUserAuthorization>
  >;
  let NEW_COMPONENT_AUTHORIZATION: NonNullable<
    ReturnType<typeof createComponentAuthorization>
  >;

  test.beforeAll(() => {
    const testData = createTestData({
      user: true,
      authRole: true,
      componentAuth: true,
    });
    NEW_USER = testData.user!;
    NEW_AUTH_ROLE = testData.authRole!;
    NEW_USER_AUTHORIZATION = createUserAuthorization({
      name: NEW_AUTH_ROLE.id,
    });
    NEW_COMPONENT_AUTHORIZATION = testData.componentAuth!;

    createdRoleIds.push(NEW_AUTH_ROLE.id);
    createdUserIds.push(NEW_USER.username);
  });

  test.afterAll(async ({request}) => {
    await cleanupRoles(request, createdRoleIds);
    await cleanupUsers(request, createdUserIds);
  });

  test.beforeEach(async ({page, loginPage, identityAuthorizationsPage}) => {
    await identityAuthorizationsPage.navigateToAuthorizations();
    await loginPage.login(
      LOGIN_CREDENTIALS.username,
      LOGIN_CREDENTIALS.password,
    );
    await expect(page).toHaveURL(/admin\/authorizations/);
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('tries to create an authorization with invalid id', async ({
    identityAuthorizationsPage,
  }) => {
    await identityAuthorizationsPage.selectResourceType(
      NEW_COMPONENT_AUTHORIZATION.resourceType,
    );
    await identityAuthorizationsPage.createAuthorizationButton.click();
    await identityAuthorizationsPage.selectAuthorizationOwnerType({
      ownerType: NEW_COMPONENT_AUTHORIZATION.ownerType,
    });

    // No owner selected: the owner search only lists existing owners, and this
    // role is never created. Resource ID validation does not depend on the owner.
    await identityAuthorizationsPage.fillResourceId('invalid!!%');
    await identityAuthorizationsPage.createAuthorizationResourceIdField.blur();
    await expect(
      identityAuthorizationsPage.createAuthorizationModal,
    ).toContainText('Please enter a valid Resource ID');
    await expect(
      identityAuthorizationsPage.createAuthorizationResourceIdField,
    ).toHaveAttribute('aria-invalid', 'true');
  });

  test('create user authorization', async ({
    page,
    identityUsersPage,
    identityRolesPage,
    identityRolesDetailsPage,
    identityAuthorizationsPage,
    identityHeader,
    loginPage,
  }) => {
    await test.step(`Create new user`, async () => {
      await identityUsersPage.navigateToUsers();
      await identityUsersPage.createUser(NEW_USER);
    });

    await test.step(`Login as new user and check users list`, async () => {
      await identityHeader.logout();
      await loginPage.login(NEW_USER.username, NEW_USER.password);
      await verifyAccess(page, false);
    });

    await test.step(`Login as main user and create role and assign the new user to it`, async () => {
      await identityHeader.logout();

      await loginPage.login(
        LOGIN_CREDENTIALS.username,
        LOGIN_CREDENTIALS.password,
      );
      // Logging out from the forbidden page keeps it as the login redirect in
      // the unified Admin (#71192), so go to the users page explicitly.
      await page.goto(relativizePath(Paths.users()));
      await expect(page).toHaveURL(relativizePath(Paths.users()));
      await identityHeader.navigateToRoles();
      await expect(page).toHaveURL(relativizePath(Paths.roles()));

      await identityRolesPage.createRole(NEW_AUTH_ROLE);
      await identityRolesPage.clickRole(NEW_AUTH_ROLE.id);

      await identityRolesDetailsPage.assignUser(NEW_USER);

      await identityAuthorizationsPage.navigateToAuthorizations();
      await expect(page).toHaveURL(/admin\/authorizations/);
    });

    await test.step(`Assign authorization to new user`, async () => {
      await identityAuthorizationsPage.createAuthorization(
        NEW_USER_AUTHORIZATION,
      );
      await identityHeader.logout();
      await loginPage.login(NEW_USER.username, NEW_USER.password);
      await verifyAccess(page, false);
    });
  });

  test('create component authorization for a role', async ({
    identityUsersPage,
    identityAuthorizationsPage,
    identityHeader,
    loginPage,
    page,
  }) => {
    const role = NEW_AUTH_ROLE;
    await identityHeader.navigateToAuthorizations();
    await identityAuthorizationsPage.createAuthorization({
      ...NEW_COMPONENT_AUTHORIZATION,
      ownerId: role.id,
    });
    await identityHeader.logout();
    await loginPage.login(NEW_USER.username, NEW_USER.password);
    await identityUsersPage.navigateToUsers();
    await expect(identityUsersPage.userCell('demo@example.com')).toBeVisible();
    await waitForItemInList(page, identityUsersPage.userCell(NEW_USER.email), {
      clickNext: true,
      timeout: 30000,
    });
  });

  test('filters the authorizations list by owner ID', async ({
    page,
    identityHeader,
    identityAuthorizationsPage,
  }) => {
    test.skip(
      await isLegacyAdmin(page),
      'The legacy Admin does not filter the authorizations list by owner ID.',
    );
    await identityHeader.navigateToAuthorizations();
    await identityAuthorizationsPage.selectResourceType(
      NEW_COMPONENT_AUTHORIZATION.resourceType,
    );
    await expect(
      identityAuthorizationsPage.getAuthorizationCell(NEW_AUTH_ROLE.id),
    ).toBeVisible();

    await identityAuthorizationsPage.ownerIdSearchInput.fill(
      `${NEW_AUTH_ROLE.id}-no-match`,
    );
    await expect(
      page.getByText(/^(No results found|No authorizations found\.)$/),
    ).toBeVisible();
    await expect(
      identityAuthorizationsPage.getAuthorizationCell(NEW_AUTH_ROLE.id),
    ).toBeHidden();

    await identityAuthorizationsPage.ownerIdSearchInput.fill(NEW_AUTH_ROLE.id);
    await expect(
      identityAuthorizationsPage.getAuthorizationCell(NEW_AUTH_ROLE.id),
    ).toBeVisible();
  });

  test('delete component authorization for role', async ({
    page,
    identityHeader,
    loginPage,
    identityUsersPage,
    identityAuthorizationsPage,
  }) => {
    await test.step(`Delete component authorization for role`, async () => {
      const role = NEW_AUTH_ROLE;
      await identityHeader.navigateToAuthorizations();
      const componentAuth = NEW_COMPONENT_AUTHORIZATION;
      const resourceType = componentAuth.resourceType;
      await identityAuthorizationsPage.selectResourceType(resourceType);
      await identityAuthorizationsPage.clickDeleteAuthorizationButton(role.id);

      await expect(
        identityAuthorizationsPage.deleteAuthorizationModal,
      ).toBeVisible();
      await identityAuthorizationsPage.clickDeleteAuthorizationSubButton();
      await expect(
        identityAuthorizationsPage.deleteAuthorizationModal,
      ).toBeHidden();

      await identityAuthorizationsPage.selectResourceType(resourceType);
      const item = identityAuthorizationsPage.getAuthorizationCell(role.id);
      await waitForItemInList(page, item, {
        shouldBeVisible: false,
        onAfterReload: () =>
          identityAuthorizationsPage.selectResourceType(resourceType),
      });
    });

    await test.step(`Logout and login with new user and assert authorization`, async () => {
      await identityHeader.logout();
      await loginPage.login(NEW_USER.username, NEW_USER.password);
      await verifyAccess(page, false);
      await identityHeader.logout();
    });

    await test.step(`Logout and login with main user and delete created user`, async () => {
      await loginPage.login(
        LOGIN_CREDENTIALS.username,
        LOGIN_CREDENTIALS.password,
      );
      // See #71192: the redirect after logging out of the forbidden page.
      await identityUsersPage.navigateToUsers();
      await expect(identityUsersPage.usersHeading).toBeVisible();
      await identityUsersPage.deleteUser(NEW_USER);
      const userItem = identityUsersPage.userCell(NEW_USER.username);
      await waitForItemInList(page, userItem, {shouldBeVisible: false});
    });
  });
});

test.describe('authorization scenarios', () => {
  test.beforeEach(async ({page, loginPage, identityAuthorizationsPage}) => {
    await identityAuthorizationsPage.navigateToAuthorizations();
    await loginPage.login(
      LOGIN_CREDENTIALS.username,
      LOGIN_CREDENTIALS.password,
    );
    await expect(page).toHaveURL(/admin\/authorizations/);
  });

  test.afterAll(async ({request}) => {
    await cleanupRoles(request, createdRoleIds);
    await cleanupUsers(request, createdUserIds);
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('create component authorization for a user', async ({
    page,
    identityUsersPage,
    identityAuthorizationsPage,
    identityHeader,
    loginPage,
  }) => {
    let testUser: {
      username: string;
      name: string;
      email: string;
      password: string;
    };

    await test.step(`Create new test user for direct authorization`, async () => {
      const testData = createTestData({user: true});
      testUser = testData.user!;

      createdUserIds.push(testUser.username);

      await identityUsersPage.navigateToUsers();
      await identityUsersPage.createUser(testUser);

      await identityAuthorizationsPage.navigateToAuthorizations();
      await expect(page).toHaveURL(/admin\/authorizations/);
    });

    await test.step(`Create component authorization for user`, async () => {
      await identityAuthorizationsPage.createAuthorization({
        ownerType: 'User',
        ownerId: testUser.username,
        resourceType: 'Component',
        resourceId: '*',
        accessPermissions: ['Access'],
      });

      const authorizationItem = identityAuthorizationsPage.getAuthorizationCell(
        testUser.username,
      );
      await waitForItemInList(page, authorizationItem, {
        shouldBeVisible: true,
        timeout: 10000,
        onAfterReload: () =>
          identityAuthorizationsPage.selectResourceType('Component'),
        clickNext: true,
      });
    });

    await test.step(`Verify user can access Identity after authorization`, async () => {
      await identityHeader.logout();
      await loginPage.login(testUser.username, testUser.password);
      await verifyAccess(page, true);
      await expect(identityHeader.rolesTab).toBeVisible();
    });
  });
});

test.describe('create authorization modal — resource type field', () => {
  test.beforeEach(async ({page, loginPage, identityAuthorizationsPage}) => {
    await identityAuthorizationsPage.navigateToAuthorizations();
    await loginPage.login(
      LOGIN_CREDENTIALS.username,
      LOGIN_CREDENTIALS.password,
    );
    await expect(page).toHaveURL(/admin\/authorizations/);
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('prefills resource type from the active tab and disables the dropdown', async ({
    identityAuthorizationsPage,
  }) => {
    await identityAuthorizationsPage.selectResourceType('Component');

    await identityAuthorizationsPage.createAuthorizationButton.click();
    await expect(
      identityAuthorizationsPage.createAuthorizationModal,
    ).toBeVisible();

    await expect
      .poll(() =>
        identityAuthorizationsPage.modalResourceType.evaluate((element) =>
          element instanceof HTMLInputElement
            ? element.value
            : (element.textContent ?? ''),
        ),
      )
      .toMatch(/Component/i);
    await expect(identityAuthorizationsPage.modalResourceType).toBeDisabled();
  });
});

test.describe('secret authorizations', () => {
  const createdSecretUserIds: string[] = [];
  const createdSecretRoleIds: string[] = [];

  test.beforeEach(async ({page, loginPage, identityAuthorizationsPage}) => {
    await identityAuthorizationsPage.navigateToAuthorizations();
    await loginPage.login(
      LOGIN_CREDENTIALS.username,
      LOGIN_CREDENTIALS.password,
    );
    await expect(page).toHaveURL(/admin\/authorizations/);
  });

  test.afterAll(async ({request}) => {
    await cleanupUsers(request, createdSecretUserIds);
    await cleanupRoles(request, createdSecretRoleIds);
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('renders READ and REVEAL as independent checkboxes on the SECRET tab', async ({
    identityAuthorizationsPage,
  }) => {
    await identityAuthorizationsPage.selectResourceType('Secret');
    await identityAuthorizationsPage.createAuthorizationButton.click();
    await expect(
      identityAuthorizationsPage.createAuthorizationModal,
    ).toBeVisible();

    const readCheckbox =
      identityAuthorizationsPage.accessPermissionCheckbox('read');
    const revealCheckbox =
      identityAuthorizationsPage.accessPermissionCheckbox('reveal');

    await expect(readCheckbox).not.toBeChecked();
    await expect(revealCheckbox).not.toBeChecked();

    // Selecting REVEAL must not cascade to READ.
    await identityAuthorizationsPage.togglePermission('reveal');

    await expect(revealCheckbox).toBeChecked();
    await expect(readCheckbox).not.toBeChecked();

    // Reset REVEAL, then verify the opposite direction: selecting READ must
    // not cascade to REVEAL.
    await identityAuthorizationsPage.togglePermission('reveal');
    await expect(revealCheckbox).not.toBeChecked();

    await identityAuthorizationsPage.togglePermission('read');

    await expect(readCheckbox).toBeChecked();
    await expect(revealCheckbox).not.toBeChecked();
  });

  test('grants SECRET REVEAL-only with a wildcard resource id', async ({
    page,
    identityUsersPage,
    identityAuthorizationsPage,
  }) => {
    const testData = createTestData({user: true});
    const testUser = testData.user!;
    createdSecretUserIds.push(testUser.username);

    await test.step('Create a new test user', async () => {
      await identityUsersPage.navigateToUsers();
      await identityUsersPage.createUser(testUser);

      await identityAuthorizationsPage.navigateToAuthorizations();
      await expect(page).toHaveURL(/admin\/authorizations/);
    });

    await test.step('Grant SECRET REVEAL-only with wildcard resource id', async () => {
      const secretAuth = createSecretAuthorization(
        {name: testUser.username},
        ['reveal'],
        'User',
      );
      await identityAuthorizationsPage.createAuthorization(secretAuth);
    });

    await test.step('Assert the grant lists REVEAL and not READ', async () => {
      await identityAuthorizationsPage.assertAuthorizationExists(
        testUser.username,
        'User',
        ['reveal'],
        'Secret',
      );

      const authorizationRow =
        identityAuthorizationsPage.authorizationRowByOwnerId(testUser.username);
      await expect(authorizationRow).not.toContainText('READ');
    });
  });

  test('grants SECRET READ and REVEAL to a role for a single secret reference', async ({
    page,
    identityHeader,
    identityRolesPage,
    identityAuthorizationsPage,
  }) => {
    const testData = createTestData({authRole: true});
    const testRole = testData.authRole!;
    const secretReference = `secret-${testData.id}`;
    createdSecretRoleIds.push(testRole.id);

    await test.step('Create a new test role', async () => {
      await identityHeader.navigateToRoles();
      await expect(page).toHaveURL(relativizePath(Paths.roles()));
      await identityRolesPage.createRole(testRole);

      await identityAuthorizationsPage.navigateToAuthorizations();
      await expect(page).toHaveURL(/admin\/authorizations/);
    });

    await test.step('Grant SECRET READ and REVEAL for a concrete resource id', async () => {
      await identityAuthorizationsPage.createAuthorization(
        createSecretAuthorization(
          {name: testRole.id},
          ['read', 'reveal'],
          'Role',
          secretReference,
        ),
      );
    });

    await test.step('Assert the grant lists both permissions for that reference', async () => {
      await identityAuthorizationsPage.assertAuthorizationExists(
        testRole.id,
        'Role',
        ['read', 'reveal'],
        'Secret',
      );

      // The resource-id cell renders the fully-qualified value
      // (`camunda.secrets.<reference>`) inside a button that truncates its
      // visible text with an ellipsis when long, so toContainText -- which
      // reads the truncated visible text -- no longer sees the full reference.
      // The complete value is preserved as the cell's accessible name, so
      // assert against that instead.
      await expect(
        identityAuthorizationsPage
          .authorizationRowByOwnerId(testRole.id)
          .getByRole('cell', {name: secretReference}),
      ).toBeVisible();
    });
  });
});

test.describe('process definition authorizations', () => {
  const createdProcessDefinitionUserIds: string[] = [];

  test.beforeEach(async ({page, loginPage, identityAuthorizationsPage}) => {
    await identityAuthorizationsPage.navigateToAuthorizations();
    await loginPage.login(
      LOGIN_CREDENTIALS.username,
      LOGIN_CREDENTIALS.password,
    );
    await expect(page).toHaveURL(/admin\/authorizations/);
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test.afterAll(async ({request}) => {
    await cleanupUsers(request, createdProcessDefinitionUserIds);
  });

  test('lists SUSPEND_PROCESS_DEFINITION on the PROCESS_DEFINITION tab', async ({
    identityAuthorizationsPage,
  }) => {
    await identityAuthorizationsPage.selectResourceType(
      PROCESS_DEFINITION_RESOURCE_TYPE,
    );
    await identityAuthorizationsPage.createAuthorizationButton.click();
    await expect(
      identityAuthorizationsPage.createAuthorizationModal,
    ).toBeVisible();

    await expect(
      identityAuthorizationsPage.accessPermissionCheckbox(
        'suspend_process_definition',
      ),
    ).not.toBeChecked();
  });

  test('grants SUSPEND_PROCESS_DEFINITION to a user for a single process', async ({
    page,
    identityUsersPage,
    identityAuthorizationsPage,
  }) => {
    const testData = createTestData({user: true});
    const testUser = testData.user!;
    const processDefinitionId = `pd-suspend-${testData.id}`;
    createdProcessDefinitionUserIds.push(testUser.username);

    await test.step('Create a new test user', async () => {
      await identityUsersPage.navigateToUsers();
      await identityUsersPage.createUser(testUser);

      await identityAuthorizationsPage.navigateToAuthorizations();
      await expect(page).toHaveURL(/admin\/authorizations/);
    });

    await test.step('Grant SUSPEND_PROCESS_DEFINITION for one process id', async () => {
      await identityAuthorizationsPage.createAuthorization({
        ownerType: 'User',
        ownerId: testUser.username,
        resourceType: PROCESS_DEFINITION_RESOURCE_TYPE,
        resourceId: processDefinitionId,
        accessPermissions: ['suspend_process_definition'],
      });
    });

    await test.step('Assert the grant is saved with that permission', async () => {
      await identityAuthorizationsPage.assertAuthorizationExists(
        testUser.username,
        'User',
        [],
        PROCESS_DEFINITION_RESOURCE_TYPE,
      );

      // The permission cell truncates its visible text, so the permission is
      // asserted through the cell's accessible name, which keeps it whole.
      const authorizationRow =
        identityAuthorizationsPage.authorizationRowByOwnerId(testUser.username);
      await expect(
        authorizationRow.getByRole('cell', {name: processDefinitionId}),
      ).toBeVisible();
      await expect(
        authorizationRow.getByRole('cell', {
          name: 'SUSPEND_PROCESS_DEFINITION',
          exact: true,
        }),
      ).toBeVisible();
    });
  });
});
