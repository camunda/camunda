/*
 * Evidence that the 25 "response-required-property-removed" findings the OC REST breaking-change
 * check reports for POST /user-tasks/search on camunda/camunda#72519 are false positives.
 *
 * oasdiff compares the old flat items schema with the new one in default (not flattened) mode, so
 * the required properties that now sit in the `allOf` branch (`UserTaskResult`) look removed. This
 * script resolves the allOf and checks the wire contract directly:
 *
 *   1. no required response property of the baseline is missing from the head;
 *   2. the response the gateway returns now (the strict fixture of UserTaskQueryControllerTest)
 *      is valid against the BASELINE response schema (an n-1 client keeps working) and the head's;
 *   3. negative controls: the same response without a required field fails both schemas, so the
 *      validation does see required properties;
 *   4. old request bodies are still valid against the head request schema.
 *
 * Usage (from the repository root, after `npm ci` in webapp/client):
 *   node .github/scripts/oas-breaking-change-check/evidence-72519/check-wire-compat.mjs [baselineRef] [headRef]
 * Defaults: baselineRef = backwards.compat.version tag (8.10.0), headRef = HEAD.
 */
import {execFileSync} from 'node:child_process';
import {mkdtempSync, readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {tmpdir} from 'node:os';
import {join, resolve, dirname} from 'node:path';
import {fileURLToPath} from 'node:url';

const root = execFileSync('git', ['rev-parse', '--show-toplevel']).toString().trim();
const requireFromWebapp = createRequire(join(root, 'webapp/client/package.json'));
const $RefParser = requireFromWebapp('@apidevtools/json-schema-ref-parser');
const Ajv = requireFromWebapp('ajv');

const baselineRef = process.argv[2] ?? '8.10.0';
const headRef = process.argv[3] ?? 'HEAD';
const specDir = 'zeebe/gateway-protocol/src/main/proto/v2';
const here = dirname(fileURLToPath(import.meta.url));

let failures = 0;
const check = (ok, message) => {
	console.log(`${ok ? 'PASS' : 'FAIL'}  ${message}`);
	if (!ok) failures += 1;
};

function exportTree(ref) {
	const dir = mkdtempSync(join(tmpdir(), 'oas-evidence-'));
	const tar = execFileSync('git', ['archive', ref, specDir], {cwd: root, maxBuffer: 1 << 28});
	execFileSync('tar', ['-x', '-C', dir], {input: tar});
	return join(dir, specDir, 'rest-api.yaml');
}

async function load(ref) {
	const spec = await $RefParser.dereference(exportTree(ref), {dereference: {circular: 'ignore'}});
	const operation = spec.paths['/user-tasks/search'].post;
	return {
		request: operation.requestBody.content['application/json'].schema,
		response: operation.responses['200'].content['application/json'].schema,
	};
}

/** Required properties of a schema, with every allOf branch merged (what a client actually sees). */
function effectiveRequired(schema, seen = new Set()) {
	if (!schema || seen.has(schema)) return new Set();
	seen.add(schema);
	const required = new Set(schema.required ?? []);
	for (const branch of schema.allOf ?? []) {
		for (const name of effectiveRequired(branch, seen)) required.add(name);
	}
	return required;
}

/** OpenAPI 3.0 `nullable: true` to plain JSON Schema, which Ajv understands (also without `type`). */
function normalize(node) {
	if (Array.isArray(node)) return node.map(normalize);
	if (node === null || typeof node !== 'object') return node;
	const copy = Object.fromEntries(Object.entries(node).map(([key, value]) => [key, normalize(value)]));
	if (copy.nullable !== true) {
		delete copy.nullable;
		return copy;
	}
	delete copy.nullable;
	if (typeof copy.type === 'string') {
		copy.type = [copy.type, 'null'];
		if (Array.isArray(copy.enum) && !copy.enum.includes(null)) copy.enum = [...copy.enum, null];
		return copy;
	}
	return {anyOf: [copy, {type: 'null'}]};
}

const validator = (schema) =>
	new Ajv({strict: false, validateFormats: false, allErrors: true}).compile(normalize(schema));

console.log(`baseline: ${baselineRef}   head: ${headRef}\n`);
const baseline = await load(baselineRef);
const head = await load(headRef);

// 1. required response properties of the items
const baselineItems = baseline.response.properties.items.items;
const headItems = head.response.properties.items.items;
const before = effectiveRequired(baselineItems);
const after = effectiveRequired(headItems);
const removed = [...before].filter((name) => !after.has(name));
const added = [...after].filter((name) => !before.has(name));
console.log(`required properties per item: baseline ${before.size}, head ${after.size}`);
console.log(`  removed: ${JSON.stringify(removed)}`);
console.log(`  added:   ${JSON.stringify(added)}\n`);
check(removed.length === 0, 'no required response property of the baseline is missing in the head');

// 2. the response the gateway returns now
const response = JSON.parse(readFileSync(join(here, 'search-response.fixture.json'), 'utf8'));
const validateBaselineResponse = validator(baseline.response);
const validateHeadResponse = validator(head.response);
check(validateBaselineResponse(response), 'current gateway response is valid against the BASELINE schema (n-1 client keeps working)');
if (validateBaselineResponse.errors) console.log(JSON.stringify(validateBaselineResponse.errors, null, 2));
check(validateHeadResponse(response), 'current gateway response is valid against the HEAD schema');
if (validateHeadResponse.errors) console.log(JSON.stringify(validateHeadResponse.errors, null, 2));

// 3. negative controls
for (const field of ['userTaskKey', 'tenantId', 'state']) {
	const broken = structuredClone(response);
	delete broken.items[0][field];
	check(!validateBaselineResponse(broken), `control: response without \`${field}\` is rejected by the baseline schema`);
	check(!validateHeadResponse(broken), `control: response without \`${field}\` is rejected by the head schema`);
}
const withoutVariables = structuredClone(response);
delete withoutVariables.items[0].variables;
check(validateBaselineResponse(withoutVariables), 'control: a response without `variables` is still valid against the baseline (it never had it)');
check(!validateHeadResponse(withoutVariables), 'head requires `variables`: the intended addition, which only adds a field to responses');

// 4. old requests: everything the baseline accepts, the head must accept too
const validateBaselineRequest = validator(baseline.request);
const validateHeadRequest = validator(head.request);
const oldRequests = {
	'empty body': {},
	'filter only': {filter: {state: 'CREATED', assignee: 'ana'}},
	'filter + sort': {filter: {state: 'CREATED'}, sort: [{field: 'creationDate', order: 'DESC'}]},
};
for (const [name, body] of Object.entries(oldRequests)) {
	const acceptedBefore = validateBaselineRequest(body);
	const acceptedNow = validateHeadRequest(body);
	check(!acceptedBefore || acceptedNow, `old request (${name}): baseline ${acceptedBefore ? 'accepts' : 'rejects'}, head ${acceptedNow ? 'accepts' : 'rejects'}`);
}
check(validateHeadRequest({includeVariables: ['a', 'b']}), 'new request with includeVariables is valid against the head request schema');
check(!validateHeadRequest({includeVariables: Array.from({length: 11}, (_, i) => `v${i}`)}), 'control: 11 names are rejected by the head request schema (maxItems 10)');

console.log(failures === 0 ? '\nAll checks passed: the reported breaks do not change the wire contract.' : `\n${failures} check(s) failed.`);
process.exit(failures === 0 ? 0 : 1);
