/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {Form} from 'react-final-form';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {setVariableConditions} from '../../VariablesFilter/variableFilterStore';
import {VariablesFilter} from './VariablesFilter';

const PATH = '/operate/processes';

const Host: React.FC = () => (
	<Form onSubmit={() => undefined}>
		{({handleSubmit}) => (
			<form onSubmit={handleSubmit}>
				<VariablesFilter />
			</form>
		)}
	</Form>
);

describe('<VariablesFilter /> (design system)', () => {
	afterEach(() => {
		vi.useRealTimers();
		sessionStorage.clear();
	});

	it('should render the inline name and value fields when there are no conditions', async () => {
		const screen = await renderWithRouter(Host, {path: PATH});

		await expect.element(screen.getByRole('textbox', {name: 'Name'})).toHaveValue('');
		await expect.element(screen.getByRole('textbox', {name: 'Value'})).toHaveValue('');
		await expect.element(screen.getByRole('button', {name: 'Add condition'})).toBeVisible();
	});

	it('should fill the inline fields from a single stored equals condition', async () => {
		setVariableConditions([{name: 'status', operator: 'equals', value: '"open"'}]);

		const screen = await renderWithRouter(Host, {path: PATH});

		await expect.element(screen.getByRole('textbox', {name: 'Name'})).toHaveValue('status');
		await expect.element(screen.getByRole('textbox', {name: 'Value'})).toHaveValue('"open"');
	});

	it('should list the conditions instead of the inline fields when there are several', async () => {
		setVariableConditions([
			{name: 'status', operator: 'equals', value: '"open"'},
			{name: 'retries', operator: 'exists', value: ''},
		]);

		const screen = await renderWithRouter(Host, {path: PATH});

		await expect
			.element(screen.getByRole('list', {name: 'Active variable filters'}).getByText('status equals "open"'))
			.toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Edit conditions'})).toBeVisible();
		await expect.element(screen.getByRole('textbox', {name: 'Name'})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('textbox', {name: 'Value'})).not.toBeInTheDocument();
	});

	it('should list a single condition that is not an equals condition', async () => {
		setVariableConditions([{name: 'status', operator: 'notEqual', value: '"open"'}]);

		const screen = await renderWithRouter(Host, {path: PATH});

		await expect
			.element(screen.getByRole('list', {name: 'Active variable filters'}).getByText('status not equal "open"'))
			.toBeVisible();
		await expect.element(screen.getByRole('textbox', {name: 'Name'})).not.toBeInTheDocument();
	});

	it('should show the inline fields again when the stored conditions are cleared', async () => {
		setVariableConditions([{name: 'status', operator: 'notEqual', value: '"open"'}]);
		const screen = await renderWithRouter(Host, {path: PATH});
		await expect.element(screen.getByRole('button', {name: 'Edit conditions'})).toBeVisible();

		setVariableConditions([]);

		await expect.element(screen.getByRole('textbox', {name: 'Name'})).toHaveValue('');
		await expect.element(screen.getByRole('button', {name: 'Edit conditions'})).not.toBeInTheDocument();
	});

	it('should ask for the value when only the name is filled', async () => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		const screen = await renderWithRouter(Host, {path: PATH});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Name'}), 'status');
		await vi.advanceTimersByTimeAsync(750);

		await expect.element(screen.getByText('Value has to be filled')).toBeVisible();
	});

	it('should ask for the name when only the value is filled', async () => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		const screen = await renderWithRouter(Host, {path: PATH});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Value'}), '"open"');
		await vi.advanceTimersByTimeAsync(750);

		await expect.element(screen.getByText('Name has to be filled')).toBeVisible();
	});

	it('should reject an unparseable inline value', async () => {
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		const screen = await renderWithRouter(Host, {path: PATH});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Name'}), 'status');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Value'}), '{"a":1');
		await vi.advanceTimersByTimeAsync(750);

		await expect.element(screen.getByText('Invalid value: {"a":1')).toBeVisible();
	});

	it('should open the variables modal from the Add condition button', async () => {
		const screen = await renderWithRouter(Host, {path: PATH});

		await userEvent.click(screen.getByRole('button', {name: 'Add condition'}));

		await expect.poll(() => screen.router.state.location.pathname).toBe('/operate/processes/filters/variables');
	});

	it('should carry an invalid inline draft into the modal', async () => {
		const screen = await renderWithRouter(Host, {path: PATH});
		await userEvent.fill(screen.getByRole('textbox', {name: 'Name'}), 'status');

		await userEvent.click(screen.getByRole('button', {name: 'Add condition'}));

		await expect
			.poll(() => screen.router.state.location.state.operateVariableFilterDraft)
			.toEqual({name: 'status', value: ''});
	});
});
