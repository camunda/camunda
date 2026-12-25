/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef, useState} from 'react';
import {DiffEditor, type Monaco} from '@monaco-editor/react';
import type {editor} from 'monaco-editor';
import {observer} from 'mobx-react-lite';
import {useResolvedTheme} from '@camunda/design-system';
import {themeStore} from '#/shared/theme/theme';
import {FONT_SIZE_PX, LINE_HEIGHT_PX} from './editorMetrics';
import {applyDsTheme, defineDsTheme, getMonacoThemeName, type EditorTheme} from './dsMonacoTheme';

type Props = {
	originalValue: string;
	modifiedValue: string;
	originalAriaLabel?: string;
	modifiedAriaLabel?: string;
	height?: string;
	width?: string;
	theme?: EditorTheme;
	isInlineViewAllowed?: boolean;
	focusesChanges?: boolean;
};

const MonacoDiffEditor = observer(
	({
		originalValue,
		modifiedValue,
		originalAriaLabel,
		modifiedAriaLabel,
		height = '90vh',
		width = '100%',
		theme = 'stock',
		isInlineViewAllowed = true,
		focusesChanges = false,
	}: Props) => {
		const dsColorMode = useResolvedTheme(themeStore.selectedTheme);
		const colorMode = theme === 'ds' ? dsColorMode : themeStore.actualTheme;
		const mounted = useRef<{diffEditor: editor.IStandaloneDiffEditor; viewModel: editor.IDiffEditorViewModel} | null>(
			null,
		);
		const [monaco, setMonaco] = useState<Monaco | null>(null);
		const wrapperRef = useRef<HTMLElement>(null);

		useEffect(
			() => () => {
				if (mounted.current === null) {
					return;
				}
				const {diffEditor, viewModel} = mounted.current;
				if (diffEditor.getModel() !== null) {
					diffEditor.setModel(null);
				}
				void viewModel.waitForDiff().then(() => {
					viewModel.dispose();
					viewModel.model.original.dispose();
					viewModel.model.modified.dispose();
				});
			},
			[],
		);
		useEffect(() => {
			const container = mounted.current?.diffEditor.getContainerDomNode();
			if (theme === 'ds' && monaco && container) {
				applyDsTheme(monaco, container, colorMode);
			}
		}, [theme, monaco, colorMode]);

		return (
			<DiffEditor
				height={height}
				width={width}
				original={originalValue}
				modified={modifiedValue}
				theme={getMonacoThemeName(theme, colorMode)}
				wrapperProps={{ref: wrapperRef}}
				beforeMount={(monaco) => {
					if (theme === 'ds') {
						defineDsTheme(monaco, wrapperRef.current ?? document.body, colorMode);
					}
				}}
				language="json"
				options={{
					minimap: {enabled: false},
					fontSize: FONT_SIZE_PX,
					lineHeight: LINE_HEIGHT_PX,
					fontFamily: '"IBM Plex Mono", "Droid Sans Mono", monospace',
					wordWrap: 'on',
					scrollBeyondLastLine: false,
					disableMonospaceOptimizations: true,
					readOnly: true,
					renderOverviewRuler: focusesChanges,
					useInlineViewWhenSpaceIsLimited: isInlineViewAllowed,
					originalAriaLabel,
					modifiedAriaLabel,
					...(focusesChanges ? {hideUnchangedRegions: {enabled: true}} : {}),
				}}
				keepCurrentOriginalModel
				keepCurrentModifiedModel
				onMount={(diffEditor, monaco) => {
					const model = diffEditor.getModel();
					const viewModel = model === null ? null : diffEditor.createViewModel(model);
					if (viewModel !== null) {
						diffEditor.setModel(viewModel);
						if (focusesChanges) {
							diffEditor.revealFirstDiff();
						}
					}
					mounted.current = viewModel === null ? null : {diffEditor, viewModel};
					setMonaco(monaco);
				}}
			/>
		);
	},
);

export {MonacoDiffEditor};
