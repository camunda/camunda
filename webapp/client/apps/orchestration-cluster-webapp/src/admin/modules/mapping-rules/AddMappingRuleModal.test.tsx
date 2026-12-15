/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {Toaster, toast} from '@camunda/design-system';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {cleanup, render} from 'vitest-browser-react';
import {afterEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {it} from '#/vitest-modules/test-extend';
import {mockCreateMappingRuleEndpoint, mockQueryMappingRulesEndpoint} from '#/shared-test-modules/mock-handlers';
import {createMappingRule} from '#/shared-test-modules/api-mocks/mapping-rules';
import {AddMappingRuleModal} from './AddMappingRuleModal';

function getWrapper() {
	const queryClient = new QueryClient({defaultOptions: {queries: {retry: false}}});

	const Wrapper: React.FC<{children: React.ReactNode}> = ({children}) => (
		<QueryClientProvider client={queryClient}>
			{children}
			<Toaster />
		</QueryClientProvider>
	);

	return Wrapper;
}

describe('<AddMappingRuleModal />', () => {
	afterEach(async () => {
		vi.useRealTimers();
		await cleanup();
		toast.dismiss();
	});

	it('should create a mapping rule with the entered values', async ({worker}) => {
		const mockOnClose = vi.fn();
		const createdMappingRule = createMappingRule({
			mappingRuleId: 'my-rule',
			name: 'My rule',
			claimName: 'email',
			claimValue: 'demo@example.com',
		});
		worker.use(
			mockCreateMappingRuleEndpoint({
				schema: z.object({
					mappingRuleId: z.literal('my-rule'),
					name: z.literal('My rule'),
					claimName: z.literal('email'),
					claimValue: z.literal('demo@example.com'),
				}),
				successResponse: HttpResponse.json(createdMappingRule),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockQueryMappingRulesEndpoint({
				successResponse: HttpResponse.json({items: [createdMappingRule], page: {totalItems: 1}}),
			}),
		);

		const screen = await render(<AddMappingRuleModal idPattern={null} isOpen onClose={mockOnClose} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule ID'}), 'my-rule');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule name'}), 'My rule');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim name'}), 'email');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim value'}), 'demo@example.com');
		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		await expect.poll(() => mockOnClose).toHaveBeenCalledOnce();
	});

	it('should show validation errors when submitting with empty fields', async () => {
		const screen = await render(<AddMappingRuleModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		await expect
			.element(screen.getByRole('textbox', {name: 'Mapping rule ID'}))
			.toHaveAttribute('aria-invalid', 'true');
		await expect
			.element(screen.getByRole('textbox', {name: 'Mapping rule name'}))
			.toHaveAttribute('aria-invalid', 'true');
		await expect.element(screen.getByRole('textbox', {name: 'Claim name'})).toHaveAttribute('aria-invalid', 'true');
		await expect.element(screen.getByRole('textbox', {name: 'Claim value'})).toHaveAttribute('aria-invalid', 'true');
	});

	it('should show a validation error for an invalid mapping rule ID', async () => {
		const screen = await render(<AddMappingRuleModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule ID'}), 'invalid id!');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule name'}), 'My rule');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim name'}), 'email');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim value'}), 'demo@example.com');
		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		await expect
			.element(
				screen.getByText(
					'Please enter a valid mapping rule ID: up to 256 characters, using only letters, numbers, and _ ~ @ . + -',
				),
			)
			.toBeVisible();
	});

	it('should show a validation error for an invalid mapping rule ID on blur', async () => {
		const screen = await render(<AddMappingRuleModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule ID'}), 'invalid id!');
		await userEvent.tab();

		await expect
			.element(
				screen.getByText(
					'Please enter a valid mapping rule ID: up to 256 characters, using only letters, numbers, and _ ~ @ . + -',
				),
			)
			.toBeVisible();
	});

	it('should keep the readable message when the server serves the default pattern', async () => {
		// given
		const screen = await render(<AddMappingRuleModal idPattern="^[a-zA-Z0-9_~@.+-]+$" isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		// when
		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule ID'}), 'invalid id!');
		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		// then
		await expect
			.element(
				screen.getByText(
					'Please enter a valid mapping rule ID: up to 256 characters, using only letters, numbers, and _ ~ @ . + -',
				),
			)
			.toBeVisible();
	});

	it('should reject an ID that does not match the configured pattern', async () => {
		// given
		const screen = await render(<AddMappingRuleModal idPattern="^[a-z]+$" isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		// when
		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule ID'}), 'rule1');
		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		// then
		await expect
			.element(
				screen.getByText(
					'Must be at most 256 characters and match the ID pattern configured for this cluster: ^[a-z]+$',
				),
			)
			.toBeVisible();
	});

	it('should accept an ID that only the configured pattern allows', async () => {
		// given
		const screen = await render(<AddMappingRuleModal idPattern="^[a-z ]+$" isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		// when
		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule ID'}), 'my rule');
		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		// then
		await expect
			.element(screen.getByRole('textbox', {name: 'Mapping rule name'}))
			.toHaveAttribute('aria-invalid', 'true');
		await expect
			.element(screen.getByRole('textbox', {name: 'Mapping rule ID'}))
			.not.toHaveAttribute('aria-invalid', 'true');
	});

	it('should show an inline error when the mapping rule ID already exists', async ({worker}) => {
		worker.use(
			mockCreateMappingRuleEndpoint({
				successResponse: HttpResponse.json(
					{
						type: 'about:blank',
						title: 'ALREADY_EXISTS',
						status: 409,
						detail:
							"Expected to create mapping rule with id 'my-rule', but a mapping rule with this id already exists.",
						instance: '/v2/mapping-rules',
					},
					{status: 409},
				),
			}),
		);

		const screen = await render(<AddMappingRuleModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule ID'}), 'my-rule');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule name'}), 'My rule');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim name'}), 'email');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim value'}), 'demo@example.com');
		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		await expect.element(screen.getByText('A mapping rule with this ID already exists')).toBeVisible();
	});

	it('should show a generic error toast when the claim already exists on another mapping rule', async ({worker}) => {
		worker.use(
			mockCreateMappingRuleEndpoint({
				successResponse: HttpResponse.json(
					{
						type: 'about:blank',
						title: 'ALREADY_EXISTS',
						status: 409,
						detail:
							"Expected to create mapping rule with claimName 'email' and claimValue 'demo@example.com', but a mapping rule with this claim already exists.",
						instance: '/v2/mapping-rules',
					},
					{status: 409},
				),
			}),
		);

		const screen = await render(<AddMappingRuleModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule ID'}), 'my-rule');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule name'}), 'My rule');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim name'}), 'email');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim value'}), 'demo@example.com');
		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		await expect.element(screen.getByText('Failed to create mapping rule')).toBeVisible();
		await expect
			.element(
				screen.getByText(
					"Expected to create mapping rule with claimName 'email' and claimValue 'demo@example.com', but a mapping rule with this claim already exists.",
				),
			)
			.toBeVisible();
	});

	it('should warn once when a created mapping rule cannot be confirmed on the server', async ({worker}) => {
		worker.use(
			mockCreateMappingRuleEndpoint({
				successResponse: HttpResponse.json(createMappingRule({mappingRuleId: 'my-rule'})),
			}),
			mockQueryMappingRulesEndpoint({successResponse: HttpResponse.json({items: [], page: {totalItems: 0}})}),
		);
		const screen = await render(<AddMappingRuleModal idPattern={null} isOpen onClose={() => {}} />, {
			wrapper: getWrapper(),
		});

		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule ID'}), 'my-rule');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Mapping rule name'}), 'My rule');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim name'}), 'email');
		await userEvent.fill(screen.getByRole('textbox', {name: 'Claim value'}), 'demo@example.com');
		vi.useFakeTimers();
		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		await expect.element(screen.getByText('Mapping rule created')).toBeVisible();
		await expect
			.poll(async () => {
				await vi.advanceTimersByTimeAsync(1000);
				return screen.getByText("Couldn't confirm the change took effect");
			})
			.toBeInTheDocument();
		await expect.element(screen.getByText("Couldn't confirm the change took effect")).toHaveLength(1);
		await expect.element(screen.getByText("Couldn't confirm the change took effect")).toBeVisible();
	});

	it('should call onClose when cancelled', async () => {
		const mockOnClose = vi.fn();
		const screen = await render(<AddMappingRuleModal idPattern={null} isOpen onClose={mockOnClose} />, {
			wrapper: getWrapper(),
		});

		await userEvent.click(screen.getByRole('button', {name: 'Cancel'}).last());

		expect(mockOnClose).toHaveBeenCalledOnce();
	});
});
