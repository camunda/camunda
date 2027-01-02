// Equivalence check: real Java distributors on the JVM vs. the J2CL-compiled JS.
// usage: node scripts/compare.mjs [path/to/partition-distribution.js]
import { execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync, mkdtempSync } from 'node:fs';
import vm from 'node:vm';
import { tmpdir } from 'node:os';
import { join, dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const root = resolve(here, '..');
const jsPath = resolve(process.argv[2] ?? join(root, 'target/js/partition-distribution.js'));

// ---- case grid ----
const cases = [];
const partitionCounts = [1, 2, 3, 4, 5, 6, 7, 9, 12, 13, 24, 31];
for (let cluster = 1; cluster <= 10; cluster++)
  for (const rf of [1, 2, 3, 4, 5])
    for (const p of partitionCounts) cases.push([p, rf, cluster, '', false]);

const zoneSets = [
  'a:1:1,b:1:1',
  'a:1:2,b:1:1',
  'a:1:1,b:1:2',
  'a:2:3,b:1:2,c:1:1',
  'a:1:1,b:1:1,c:1:1',
  'a:2:1,b:2:1',
  'a:2:2,b:2:1',
  'eu-west:1:3,us-east:1:2,ap-south:1:1',
  'a:1:1,a:1:1', // duplicate zone -> error path
  'only:1:1', // single zone -> warning path
];
for (const zones of zoneSets) {
  const rf = zones.split(',').reduce((s, z) => s + Number(z.split(':')[1]), 0);
  for (let cluster = 1; cluster <= 10; cluster++)
    for (const zoned of [false, true])
      for (const p of [1, 2, 3, 5, 6, 7, 12, 13, 24])
        for (const r of [rf, rf + 1]) cases.push([p, r, cluster, zones, zoned]);
}

// ---- JVM ----
const tmp = mkdtempSync(join(tmpdir(), 'pd-compare-'));
const casesFile = join(tmp, 'cases.tsv');
const outFile = join(tmp, 'jvm.jsonl');
writeFileSync(casesFile, cases.map((c) => c.join('\t')).join('\n') + '\n');
execFileSync('mvn', ['-B', '-q', '-f', join(root, 'jvm-reference/pom.xml'), 'compile', 'exec:java', `-Dcases=${casesFile}`, `-Dout=${outFile}`], { stdio: 'inherit' });
const jvm = readFileSync(outFile, 'utf8').trim().split('\n');

// ---- JS ----
// Run the script in the global scope like a <script> tag would. TeaVM output defines a global
// main() that has to be called; J2CL output installs the API on a deferred tick.
globalThis.self ??= globalThis; // TeaVM's UMD wrapper attaches main() to self
vm.runInThisContext(readFileSync(jsPath, 'utf8'), { filename: jsPath });
if (typeof globalThis.main === 'function') globalThis.main();
await new Promise((r) => setTimeout(r, 50));
const { distribute } = globalThis.zeebe.PartitionDistribution;

let same = 0, errors = 0;
const diffs = [];
cases.forEach((c, i) => {
  const js = distribute(...c);
  if (js === jvm[i]) {
    same++;
    if (js.startsWith('{"error"')) errors++;
  } else diffs.push({ case: c, jvm: jvm[i], js });
});
console.log(`cases: ${cases.length}, identical: ${same} (of which error results: ${errors}), different: ${diffs.length}`);
for (const d of diffs.slice(0, 5)) console.log(JSON.stringify(d, null, 1));
process.exit(diffs.length ? 1 : 0);
