/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useState, type ComponentProps} from 'react';
import {useTranslation} from 'react-i18next';
import type {Monaco} from '@monaco-editor/react';
import type {editor} from 'monaco-editor';
import type {DocumentInfo} from '#/operate/shared/Documents/documentInfo';
import {toHumanReadableBytes} from '#/operate/shared/Documents/humanReadableBytes';
import {middleTruncate} from '#/operate/shared/Documents/middleTruncate';
import {DocumentListModal} from '#/operate/shared/Documents/shadcn.components/DocumentListModal';
import {RichTextEditor} from '#/operate/shared/Editors/shadcn.components/RichTextEditor';
import {findDocumentMarks, type HandleDocument} from '../documentHandles';
import './documentMark.css';

const MARK_CLASS = 'op-document-mark';
const MARK_NAME_LIMIT = 24;
const NO_HANDLES: HandleDocument[] = [];
// Monaco wraps the line at a space. A no-break space keeps the name of a mark in one piece.
const NO_BREAK_SPACE = '\u00a0';
const ASCII_PUNCTUATION = /[!-/:-@[-`{-~]/g;

type MarkOnLine = {lineNumber: number; column: number; markedDocument: DocumentInfo};

/**
 * The hover of Monaco renders Markdown. A file name is plain text, so each punctuation character
 * is escaped and the name cannot become formatting, a link or HTML.
 */
function toPlainText(text: string): string {
	return text.replace(/\s+/g, ' ').replace(ASCII_PUNCTUATION, '\\$&');
}

function getHoverLines(document: DocumentInfo, hint: string): string[] {
	const details = [
		typeof document.size === 'number' ? toHumanReadableBytes(document.size) : null,
		document.contentType,
	].filter((detail) => detail !== null);

	return [document.fileName, details.join(' · '), hint].filter((line) => line !== '');
}

type Props = Omit<ComponentProps<typeof RichTextEditor>, 'onEditorMount'> & {
	/** The documents of the history item. Only a JSON editor marks their handles. */
	handles: HandleDocument[];
	/** What a screen reader announces for the dialog that a mark opens. */
	dialogTitle: string;
};

/**
 * A read-only editor that marks each JSON object with the `type` and the `id` of a document handle.
 * The mark is a pill after the `{` that Monaco draws as injected text, so the text and the copied
 * text stay as they are. A click on the mark, or Enter on its line, opens the document.
 */
const DocumentMarkEditor: React.FC<Props> = ({handles, dialogTitle, ...editorProps}) => {
	const {t} = useTranslation();
	const hint = t('operate.processInstance.details.agent.documentMark.hint');
	const [mounted, setMounted] = useState<{editor: editor.IStandaloneCodeEditor; monaco: Monaco} | null>(null);
	const [openDocument, setOpenDocument] = useState<DocumentInfo | null>(null);
	const markedHandles = editorProps.language === 'json' ? handles : NO_HANDLES;

	useEffect(() => {
		if (mounted === null || markedHandles.length === 0) {
			return;
		}

		const {editor, monaco} = mounted;
		const decorations = editor.createDecorationsCollection();
		let marksOnLines: MarkOnLine[] = [];

		let pressedMark: MarkOnLine | undefined;

		const refresh = () => {
			const model = editor.getModel();
			marksOnLines =
				model === null
					? []
					: findDocumentMarks(model.getValue(), markedHandles)
							.map(({offset, document: markedDocument}) => {
								const {lineNumber, column} = model.getPositionAt(offset);
								return {lineNumber, column, markedDocument};
							})
							.sort((a, b) => a.lineNumber - b.lineNumber || a.column - b.column);
			decorations.set(
				marksOnLines.map(({lineNumber, column, markedDocument}) => ({
					range: new monaco.Range(lineNumber, column, lineNumber, column + 1),
					options: {
						after: {
							content: middleTruncate(markedDocument.fileName, MARK_NAME_LIMIT).replaceAll(' ', NO_BREAK_SPACE),
							inlineClassName: MARK_CLASS,
							cursorStops: monaco.editor.InjectedTextCursorStops.None,
						},
						hoverMessage: getHoverLines(markedDocument, hint).map((line) => ({value: toPlainText(line)})),
					},
				})),
			);
		};
		refresh();

		const getMarkAt = ({event, target: {position}}: editor.IEditorMouseEvent) => {
			// Monaco reports the container of the lines as the target, so the hit comes from the point.
			const hit = document.elementFromPoint(event.browserEvent.clientX, event.browserEvent.clientY);
			if (!hit?.classList.contains(MARK_CLASS) || position === null) {
				return undefined;
			}

			// A hit on injected text reports the position that the text is attached to, after the `{`.
			return marksOnLines.find(
				({lineNumber, column}) => lineNumber === position.lineNumber && column + 1 === position.column,
			);
		};

		const subscriptions = [
			editor.onDidChangeModelContent(refresh),
			editor.onMouseDown((event) => {
				pressedMark = getMarkAt(event);
			}),
			editor.onMouseUp((event) => {
				const mark = getMarkAt(event);
				const isClick = event.event.leftButton && editor.getSelection()?.isEmpty() === true;
				if (mark !== undefined && mark === pressedMark && isClick) {
					setOpenDocument(mark.markedDocument);
				}
				pressedMark = undefined;
			}),
			editor.onKeyDown((event) => {
				const position = editor.getPosition();
				if (
					event.keyCode !== monaco.KeyCode.Enter ||
					event.shiftKey ||
					event.ctrlKey ||
					event.altKey ||
					event.metaKey ||
					position === null
				) {
					return;
				}

				const onLine = marksOnLines.filter(({lineNumber}) => lineNumber === position.lineNumber);
				const mark = onLine.filter(({column}) => column <= position.column).at(-1) ?? onLine[0];
				if (mark !== undefined) {
					event.preventDefault();
					event.stopPropagation();
					setOpenDocument(mark.markedDocument);
				}
			}),
		];

		return () => {
			subscriptions.forEach((subscription) => subscription.dispose());
			decorations.clear();
		};
	}, [mounted, markedHandles, hint]);

	return (
		<>
			<RichTextEditor
				{...editorProps}
				options={{...editorProps.options, fixedOverflowWidgets: true}}
				onEditorMount={(editor, monaco) => setMounted({editor, monaco})}
			/>
			{openDocument !== null && (
				<DocumentListModal
					documents={[openDocument]}
					labelSuffix={openDocument.fileName}
					title={dialogTitle}
					onClose={() => setOpenDocument(null)}
				/>
			)}
		</>
	);
};

export {DocumentMarkEditor};
