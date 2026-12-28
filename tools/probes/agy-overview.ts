import type { Generation } from "./agy-generation";

type Receipt = Generation & { drop?: string; gap?: number; ownerBoundary?: string; executionBoundary?: string };

function number(n?: number) {
  return n === undefined ? "—" : n.toLocaleString("en-US");
}

function changes(row: Receipt) {
  if (!row.snapshot?.inputOnly || !row.changes) return "Incomplete";
  return row.changes.map(field => field === "history" && row.firstChange ?
    "history at #" + row.firstChange : field).join(", ") || "No change";
}

function escape(s: string) {
  return s.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
}

export function page(rows: Receipt[], spliceTurns: number, disconnects = { exa: 0, brain: 0 }) {
  const observed = rows.filter(row => row.cached !== undefined);
  const misses = observed.filter(row => row.cached === 0);
  const total = rows.reduce((sum, row) => sum + row.fresh, 0);
  const cards = [
    ["Generations", rows.length], ["Fresh tokens", total], ["Zero reads", misses.length],
    ["Unknown reads", rows.length - observed.length],
    ["Warm drops", rows.filter(row => row.drop).length],
  ];
  return `<!doctype html><html lang="en"><meta charset="utf-8"><title>Gemini cache · Local</title>
  <meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="refresh" content="20">
  <style>body{font:15px/1.55 system-ui,sans-serif;margin:4vw auto;max-width:1280px;background:#111922;color:#e5eef6;padding:0 4vw}
  h1{font-size:30px;letter-spacing:-.6px;margin-bottom:0}p,small,th{color:#adc1cf}
  a{color:#79dacc}section{display:grid;grid-template-columns:repeat(auto-fit,minmax(145px,1fr));gap:16px;margin:30px 0}
  article{background:#1c2a36;border-radius:10px;padding:18px}b{display:block;font-size:26px;font-weight:550}
  table{width:100%;border-collapse:collapse}div{overflow:auto}td,th{font-variant-numeric:tabular-nums;text-align:left;border-bottom:1px solid #2a3946;padding:12px 9px;white-space:nowrap}
  th{font-size:13px;font-weight:500}td:nth-child(4),td:nth-child(5){text-align:right}.zero{color:#ffbd7c}footer{margin:20px 0}</style>
  <header><small>LOCAL OBSERVER · LAST 50 GENERATIONS</small><h1>Gemini cache activity</h1>
  <p>New agy calls from Splice, seatd and other local sessions. The view refreshes every 20 seconds.</p></header>
  <section>${cards.map(([title, value]) => `<article>${title}<b>${number(Number(value))}</b></article>`).join("")}</section>
  <p>Unexpected MCP disconnects since tracking began &nbsp; Exa <strong>${number(disconnects.exa)}</strong> &nbsp; Eli Brain <strong>${number(disconnects.brain)}</strong></p>
  <div><table><thead><tr>${["Local time","Route / origin","Gap","Fresh","Read","Output","Warm drop","Event","Process log","Execution","Prompt changes"].map(x=>"<th>"+x+"</th>").join("")}</tr></thead>
  <tbody>${rows.map(row => `<tr><td>${new Date(row.at*1000).toLocaleString("en-US",{hour12:false})}</td>
  <td>${escape(row.transport + " / " + (row.origin ?? "unknown"))}</td><td>${!row.snapshot?.inputOnly || row.gap == null ? "—" : number(row.gap)+"s"}</td>
  <td>${number(row.fresh)}</td><td class="${row.cached===0?"zero":""}">${number(row.cached)}</td>
  <td>${number(row.output)}</td><td class="zero">${escape(row.drop ?? "—")}</td>
  <td>${escape(row.events?.join(" + ") || row.trigger)}</td><td>${escape(row.ownerBoundary ?? "unknown")}</td>
  <td>${escape(row.executionBoundary ?? "unknown")}</td><td>${escape(changes(row))}</td></tr>`).join("")}</tbody></table></div>
  ${rows.length ? "" : "<p>Waiting for the next normal generation. Existing snapshots establish a baseline.</p>"}
  <p>Separate Splice feed · ${number(spliceTurns)} performance records across all providers since collection began.</p>
  <footer><small>Warm drops follow a cache hit within four minutes on the same model. Partial means losing over half and over 50,000 cached tokens. Zero reads include first turns. A dash means no measurement. Prompt changes compare retained local records.
  Appended messages are allowed. A matching CLI log alone cannot prove process identity. &nbsp; <a href="/metrics">Prometheus metrics</a></small></footer></html>`;
}
