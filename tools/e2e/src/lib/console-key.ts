/** Exchange the private fixture daemon's management credential for Console-only authority. */
export async function consoleKey(url: string, management: string): Promise<string> {
  const code = await fetch(url + "/api/console/code", {
    method: "POST", headers: { authorization: `Bearer ${management}`, "content-type": "application/json" },
    body: "{}", redirect: "error",
  });
  if (!code.ok) throw new Error(`Console code request failed (${code.status})`);
  const exchange = await fetch(url + "/api/console/key", {
    method: "POST", headers: { "content-type": "application/json" }, body: await code.text(), redirect: "error",
  });
  if (!exchange.ok) throw new Error(`Console code exchange failed (${exchange.status})`);
  const { key } = await exchange.json() as { key?: string };
  if (!key) throw new Error("Console exchange returned no key");
  return key;
}
