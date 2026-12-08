/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test} from 'fixtures';
import {expect} from '@playwright/test';
import {
  cancelProcessInstance,
  deploy,
  createSingleInstance,
} from 'utils/zeebeClient';
import {searchVariableByNameAndProcessInstanceKey} from '@requestHelpers';
import {buildUrl, defaultHeaders} from 'utils/http';
import {CREATE_ON_FLY_DOCUMENT_REQUEST_BODY_WITH_METADATA} from 'utils/beans/requestBeans';
import {generateUniqueId} from 'utils/constants';
import {captureScreenshot, captureFailureVideo} from '@setup';

const VARIABLE_NAME = 'reference_document';
const PROCESS_ID = 'Job_Worker_Process';

type DocumentReference = {
  'camunda.document.type': string;
  storeId: string;
  documentId: string;
  contentHash: string;
  metadata: {
    fileName: string;
    contentType: string;
    size: number;
  };
};

let processInstanceKey: string;
let documentReference: DocumentReference;

test.beforeAll(async ({request}) => {
  await deploy(['./resources/Job_Worker_Process.bpmn']);

  const fileName = generateUniqueId();
  const response = await request.post(buildUrl('/documents'), {
    headers: defaultHeaders(),
    multipart: CREATE_ON_FLY_DOCUMENT_REQUEST_BODY_WITH_METADATA(
      fileName,
      PROCESS_ID,
    ),
  });
  expect(response.status()).toBe(201);
  documentReference = await response.json();

  const instance = await createSingleInstance(PROCESS_ID, 1, {
    [VARIABLE_NAME]: documentReference,
  });
  processInstanceKey = String(instance.processInstanceKey);
});

test.describe('Process Instance Document Variables', () => {
  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('should return from history to the filtered document and its history button', async ({
    page,
    request,
  }) => {
    const instance = await createSingleInstance(PROCESS_ID, 1, {
      ...Object.fromEntries(
        Array.from({length: 55}, (_, i) => [`amount_${i}`, i]),
      ),
      [VARIABLE_NAME]: documentReference,
    });
    const key = String(instance.processInstanceKey);
    try {
      await searchVariableByNameAndProcessInstanceKey(request, {
        processInstanceKey: key,
        name: VARIABLE_NAME,
      });
      const path = `/operate/processes/${key}/variables`;
      const search = page.getByRole('searchbox', {
        name: 'Search variables by name',
      });
      const documents = page.getByRole('button', {
        name: 'Documents',
        exact: true,
      });
      const history = page.getByRole('button', {
        name: `View history of ${VARIABLE_NAME}`,
      });
      await page.goto(path);
      await search.fill('reference');
      await expect(page.getByText(VARIABLE_NAME, {exact: true})).toBeVisible();
      await expect(history).toBeHidden();

      await page.goto(`${path}?enableVariableHistory=true`);
      await search.fill('reference');
      await documents.click();
      await history.click();

      const heading = page.getByRole('heading', {
        name: `History of ${VARIABLE_NAME}`,
      });
      await expect(heading).toBeFocused();
      await expect(page.getByText('Global', {exact: true})).toBeVisible();
      await expect(
        page.getByText('Current value', {exact: true}),
      ).toBeVisible();
      await expect(page).toHaveURL((url) =>
        url.searchParams.has('variableHistory'),
      );
      await page.getByRole('button', {name: 'Back to variables'}).click();

      await expect(history).toBeFocused();
      await expect(documents).toHaveAttribute('aria-pressed', 'true');
      await expect(search).toHaveValue('reference');
      await expect(page).not.toHaveURL((url) =>
        url.searchParams.has('variableHistory'),
      );
      await page.goBack();
      await expect(heading).toBeFocused();
    } finally {
      await cancelProcessInstance(key);
    }
  });

  test('View and download a document reference variable', async ({
    page,
    operateProcessInstancePage,
  }) => {
    test.slow();

    const documentRow =
      operateProcessInstancePage.getVariableTestId(VARIABLE_NAME);
    const previewButton = documentRow.getByRole('button', {name: 'Preview'});
    const downloadButton = documentRow.getByRole('link', {name: 'Download'});

    await test.step('Open the process instance and its variables', async () => {
      await expect(async () => {
        await operateProcessInstancePage.gotoProcessInstancePage({
          id: processInstanceKey,
        });
        await expect(operateProcessInstancePage.instanceHeader).toBeVisible({
          timeout: 15000,
        });
      }).toPass({timeout: 90000});

      await operateProcessInstancePage.variablesTabButton.click();
      await expect(operateProcessInstancePage.variablesList).toBeVisible({
        timeout: 60000,
      });
    });

    await test.step('Verify the reference is rendered as a document cell', async () => {
      await expect(documentRow).toBeVisible({timeout: 60000});
      await expect(
        documentRow.getByTitle(documentReference.metadata.fileName),
      ).toBeVisible();
    });

    await test.step('Verify preview is unavailable for a text document while download is enabled', async () => {
      await expect(previewButton).toBeDisabled();
      await expect(downloadButton).toBeEnabled();
    });

    await test.step('Download the document', async () => {
      const downloadPromise = page.waitForEvent('download');
      await downloadButton.click();
      const download = await downloadPromise;
      expect(download.suggestedFilename()).toBe(
        documentReference.metadata.fileName,
      );
    });
  });
});
