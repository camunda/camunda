// usage: node scripts/screenshot.cjs <out-dir> [deviceScaleFactor]
// Loads web/index.html headless, drives the form, asserts on the rendered table and takes screenshots.
const { chromium } = require('playwright');
const path = require('path');
const assert = require('assert');

(async () => {
  const outDir = process.argv[2] || '.';
  const scale = Number(process.argv[3] || 1);
  const browser = await chromium.launch();
  const page = await browser.newPage({ viewport: { width: 1000, height: 900 }, deviceScaleFactor: scale });
  const errors = [];
  page.on('pageerror', (e) => errors.push(String(e)));
  await page.goto('file://' + path.resolve(__dirname, '../web/index.html'));
  await page.waitForSelector('#result table');

  // default: round robin, 6 partitions, RF 3, 3 brokers
  assert.strictEqual(await page.locator('#result tbody tr').count(), 3);
  assert.strictEqual(await page.locator('#result td.leader').count(), 6);
  await page.screenshot({ path: path.join(outDir, 'round-robin.png'), fullPage: true });

  // bigger cluster, RF 2
  await page.fill('#partitions', '8');
  await page.fill('#rf', '2');
  await page.fill('#brokers', '4');
  await page.click('button[type=submit]');
  assert.strictEqual(await page.locator('#result tbody tr').count(), 4);
  assert.strictEqual(await page.locator('#result thead th').count(), 9);

  // zone-aware: eu:2:2, us:1:1 -> RF 3, 6 brokers
  await page.check('#zoneAware');
  await page.fill('#partitions', '6');
  await page.fill('#brokers', '6');
  await page.click('button[type=submit]');
  await page.waitForSelector('#result tbody tr[data-broker="eu_0"]');
  const brokers = await page.locator('#result tbody tr').evaluateAll((rs) => rs.map((r) => r.dataset.broker));
  console.log('zone-aware brokers:', brokers.join(','));
  // the preferred leader of every partition sits in the highest priority zone (eu)
  const leaderRows = await page.locator('#result td.leader').evaluateAll((cs) => cs.map((c) => c.parentElement.dataset.broker));
  assert.ok(leaderRows.every((b) => b.startsWith('eu_')), 'leaders: ' + leaderRows);
  await page.screenshot({ path: path.join(outDir, 'zone-aware.png'), fullPage: true });

  // invalid configuration surfaces the Java exception message
  await page.fill('#rf', '4');
  await page.click('button[type=submit]');
  const err = await page.locator('#result .err').innerText();
  console.log('error shown:', err);
  assert.match(err, /sum of numberOfReplicas across all zones \(3\) does not match replicationFactor \(4\)/);

  assert.deepStrictEqual(errors, []);
  await browser.close();
  console.log('page checks passed');
})().catch((e) => { console.error(e); process.exit(1); });
