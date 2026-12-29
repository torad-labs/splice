/** Stands in for a gateway JVM. Compiled to one executable, it answers `java -version` and then serves the two ports of
 *  the desk that `run.ts` configured: the head forwards requests to the scripted upstream, the control port answers status reads. */
import { appendFileSync, readFileSync } from 'node:fs';

if (process.argv.includes('-version')) console.log('desk fixture, not a JVM');
else {
  const config = Bun.TOML.parse(readFileSync(process.env.SPLICE_CONFIG!, 'utf8')) as {
    daemon: { control_port: number }; heads: { bench: { port: number } }; providers: { bench: { base_url: string } } };
  Bun.serve({ hostname: '127.0.0.1', port: config.heads.bench.port, async fetch(request) {
    const { pathname } = new URL(request.url);
    if (pathname !== '/health') return fetch(config.providers.bench.base_url + pathname, { method: 'POST', body: await request.arrayBuffer() });
    appendFileSync('health.log', `${Date.now()}\n`);
    return Response.json({ ok: true });
  } });
  Bun.serve({ hostname: '127.0.0.1', port: config.daemon.control_port, fetch(request) {
    const { searchParams } = new URL(request.url);
    return Response.json({ status: 'ok', query: { from_ms: Number(searchParams.get('from')), until_ms: Number(searchParams.get('until')) } });
  } });
}
