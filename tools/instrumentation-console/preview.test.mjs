import { afterAll, beforeAll, expect, test } from 'bun:test';
import { fileURLToPath } from 'node:url';

let server, line, base;
beforeAll(async () => {
  server = Bun.spawn(['node', 'tools/instrumentation-console/preview.mjs'], {
    cwd: fileURLToPath(new URL('../../', import.meta.url)), env: { ...process.env, SPLICE_CONSOLE_FIXTURE_PORT: '0' }, stdout: 'pipe', stderr: 'inherit',
  });
  line = new TextDecoder().decode((await server.stdout.getReader().read()).value);
  base = line.match(/http:\/\/127\.0\.0\.1:\d+/)[0];
});
afterAll(() => server.kill());
const objectives = async () => (await fetch(`${base}/api/perf/objectives`)).json();
const put = (body) => fetch(`${base}/api/perf/objectives`, { method: 'PUT', body });

test('the printed address is the one the fixture listens on', async () => {
  const page = await fetch(line.match(/http:\S+/)[0]);
  expect(page.status).toBe(200);
  expect(await page.text()).toContain('<title>Splice performance fixture</title>');
});
test('malformed settings are answered 400 and leave the settings alone', async () => {
  const before = await objectives();
  expect((await put('{')).status).toBe(400);
  expect(await objectives()).toEqual(before);
  expect(before.objectives[0].id).toBe('interactive');
});
test('the revision a save returns is the one the next read shows', async () => {
  const saved = await (await put(JSON.stringify({ schema_version: 1, revision: 'canonical-fixture-r1', objectives: [{ id: 'saved', first_content_ms: 3000 }], rules: [] }))).json();
  expect(saved.revision).toBe('canonical-fixture-r2');
  expect(await objectives()).toEqual({ schema_version: 1, revision: 'canonical-fixture-r2', objectives: [{ id: 'saved', first_content_ms: 3000 }], rules: [] });
});
test('an empty window has zero arrivals and complete coverage everywhere', async () => {
  const s = await (await fetch(`${base}/api/perf/summary?state=empty`)).json();
  expect(s.counts.known_arrivals).toBe(0);
  expect(s.comparison.workload).toMatchObject({ status: 'empty', population_complete: true, observed_arrivals: 0, measured_requests: 0, matching_requests: 0, partitions: [] });
  expect(s.coverage).toMatchObject({ complete: true, issues: [] });
  expect(s.rates.coverage).toEqual(s.coverage);
  expect(Object.values(s.population_coverage)).toEqual([s.coverage]);
});
