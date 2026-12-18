/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import {render} from 'vitest-browser-react';
import {it} from '#/vitest-modules/test-extend';
import {createDocumentReference} from '#/shared-test-modules/api-mocks/documents';
import {toDocumentInfo} from '../documentInfo';
import {DocumentListModal} from './DocumentListModal';

const documents = [toDocumentInfo(createDocumentReference({metadata: {fileName: 'invoice.pdf'}}))];

describe('<DocumentListModal />', () => {
	it('should show the count and the label as its title', async () => {
		const screen = await render(<DocumentListModal documents={documents} labelSuffix="files" onClose={() => {}} />);

		await expect.element(screen.getByRole('dialog', {name: '1 document in files'})).toBeVisible();
		await expect.element(screen.getByRole('heading', {name: '1 document in files'})).toBeVisible();
	});

	it('should show a given title instead of the count', async () => {
		const screen = await render(
			<DocumentListModal documents={documents} labelSuffix="files" title="Input document" onClose={() => {}} />,
		);

		await expect.element(screen.getByRole('dialog', {name: 'Input document'})).toBeVisible();
		// Visually hidden text has no role or state to read, so the test reads the utility class.
		await expect.element(screen.getByRole('heading', {name: 'Input document'})).not.toHaveClass('sr-only');
		await expect.element(screen.getByText('1 document in files')).not.toBeInTheDocument();
	});
});
