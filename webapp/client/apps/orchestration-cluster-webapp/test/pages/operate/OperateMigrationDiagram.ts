/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {type Locator, type Page} from '@playwright/test';
import {View} from '#/pages/BasePage';

class OperateMigrationDiagram extends View {
	private readonly diagram: Locator;

	constructor(page: Page, diagram: Locator) {
		super(page);
		this.diagram = diagram;
	}

	get poweredByLink() {
		return this.diagram.getByRole('link', {name: /bpmn\.io/i});
	}

	element(elementId: string) {
		return this.diagram.locator(`[data-element-id="${elementId}"]`);
	}

	line(elementId: string) {
		return this.element(elementId).locator('.djs-visual > path').first();
	}

	async lineStroke(elementId: string) {
		return this.line(elementId).evaluate((line) => getComputedStyle(line).stroke);
	}

	endMarker(elementId: string) {
		return this.element(elementId).locator('.djs-visual > defs > marker:first-child > path');
	}

	async frameStroke(elementId: string) {
		return this.element(elementId)
			.locator('.djs-outline')
			.evaluateAll((outlines) => {
				for (const outline of outlines) {
					const {stroke, strokeWidth} = getComputedStyle(outline);
					if (stroke !== 'none' && stroke !== 'rgba(0, 0, 0, 0)' && parseFloat(strokeWidth) > 0) {
						return stroke;
					}
				}
				return null;
			});
	}

	async hoverLine(elementId: string) {
		const point = await this.line(elementId).evaluate((line) => {
			const matrix = line instanceof SVGPathElement ? line.getScreenCTM() : null;
			if (!(line instanceof SVGPathElement) || matrix === null) {
				return null;
			}
			const {x, y} = line.getPointAtLength(line.getTotalLength() * 0.1).matrixTransform(matrix);
			return {x, y};
		});
		if (point === null) {
			throw new Error(`Cannot locate the line of ${elementId}`);
		}
		await this.page.mouse.move(point.x, point.y);
	}

	async movePointerAway() {
		await this.page.mouse.move(0, 0);
	}
}

export {OperateMigrationDiagram};
