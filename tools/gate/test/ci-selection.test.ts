import { expect, test } from 'bun:test';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { commitLegs } from '../src/lib/prepush-scope.ts';
import { ciSelection } from '../src/lib/ci-selection.ts';
import { joinReceipts, partitionGraph, verifyReceipts, type Receipt, type TaskNode } from '../src/ci/plan.ts';
import { layout } from '../src/lib/repo.ts';
const root=layout().repoRoot;
/** Every module, read here and not by the gate's own reader: the ones settings.gradle.kts names, and each mode's folder. */
const declared=[
  ...[...readFileSync(join(root,'settings.gradle.kts'),'utf8').matchAll(/^include\(([^)]*)\)/gm)].flatMap(([,names])=>[...names!.matchAll(/"(:[^"]+)"/g)].map(([,path])=>path!)),
  ...[...new Bun.Glob('modes/*/mode.toml').scanSync(root)].map(file=>`:modes-${dirname(file).slice('modes/'.length)}`),
];
test('a TypeScript edit gets the full type census and source checks in CI, not at commit', () => {
  const changed = ['tools/gate/src/commands/hook/pre-push.ts'];
  const direct = ciSelection(root, changed).direct;
  expect(direct.map(leg => leg.task)).toEqual(expect.arrayContaining(['typescriptTypecheck', 'gateRules', 'noPython']));
  expect(commitLegs(direct, changed).map(leg => leg.task)).not.toContain('typescriptTypecheck');
});

test('private test changes check their owners and laws, not consumers of unchanged libraries', () => {
  const testFile = 'core/src/test/kotlin/splice/core/auth/BearerTokenTest.kt';
  const scope = ciSelection(root, [testFile, 'features/turns/src/test/kotlin/TurnTest.kt']);
  expect(scope.gradle).toContain(':core:check');
  expect(scope.gradle).toContain(':features-turns:check');
  expect(scope.gradle).toContain('lawSuites');
  expect(scope.gradle).not.toContain(':app:check');
  for (const shared of ['core/src/testFixtures/kotlin/Fixture.kt', 'core/src/main/kotlin/Library.kt']) {
    expect(ciSelection(root, [testFile, shared]).gradle).toContain(':app:check');
  }
});
test('fixture changes select their test-only consumers',()=>{
 const scope=ciSelection(root,['features/turns/src/testFixtures/kotlin/Fixture.kt']);
 expect(scope.gradle).toContain(':integrations-providers-grok:check');
 expect(scope.gradle).toContain(':integrations-providers-openai:check');
});
test('changing the CI execution adapter exercises all module checks',()=>{
 const scope=ciSelection(root,['tools/gate/ci.init.gradle']);
 expect(scope.gradle).toEqual(expect.arrayContaining(declared.map(module=>`${module}:check`)));
});
test('all declared modules participate in a full-scope change',()=>{
 const scope=ciSelection(root,['settings.gradle.kts']);
 expect(declared).toEqual(expect.arrayContaining([':core',':app',':modes-api']));
 expect(scope.gradle).toEqual(expect.arrayContaining(declared.map(module=>`${module}:check`)));
});
test('a file a module reads from outside its folder selects that module',()=>{
 // :app packages the plugin, and SplicePluginTest asserts on it
 expect(ciSelection(root,['plugin/skills/splice/SKILL.md']).gradle).toContain(':app:check');
 // both halves of the hub contract are tested against the one file the hub's module holds
 const contract=ciSelection(root,['integrations/mcp-hub/contract/mcp-hub-contract.json']);
 expect(contract.gradle).toContain(':integrations-mcp:check');
 expect(contract.gradle).toContain(':integrations-mcp-hub:check');
 // ReleaseReadinessLawTest grades the workflows
 expect(ciSelection(root,['.github/workflows/stale.yml']).gradle).toContain(':quality-architecture:check');
});
test('a file only a law reads selects the law suites, not the module that holds the law',()=>{
 // StateDirAgreementTest, a law of :features-diagnostics, sources the scripts under tools/
 const scope=ciSelection(root,['tools/e2e/docker/lib.sh']);
 expect(scope.gradle).toContain('lawSuites');
 expect(scope.gradle.filter(task=>task.endsWith(':check'))).toEqual([]);
});
test('a tracked file no script names selects the law suites, whose tree laws read every tracked file',()=>{
 // ReleaseReadinessLawTest refuses a tracked .claude/skills file, and ConventionalTypeLawTest reads AGENTS.md
 for(const path of ['.claude/skills/x.md','AGENTS.md']){
  const scope=ciSelection(root,[path]);
  expect(scope.gradle,path).toContain('lawSuites');
  expect(scope.gradle.filter(task=>task.endsWith(':check')),path).toEqual([]);
 }
 // Configuration files are tracked too. The architecture test reads detekt.yml
 // through lawSuites; its presence in a build script is not a module check.
 const detekt = ciSelection(root, ['quality/detekt/detekt.yml']);
 expect(detekt.gradle).toEqual(['lawSuites', 'detekt', 'build-logic:detekt']);
 expect(detekt.direct.map(row => row.task)).toContain('gateRules');
 for (const file of ['.editorconfig', 'core/.editorconfig']) {
  expect(ciSelection(root, [file]).gradle).toEqual(['lawSuites', 'ktlintCheck', 'build-logic:ktlintCheck']);
 }
});
test('unread prose does not acquire JVM work',()=>{
 expect(ciSelection(root,['docs/notes/a-new-note.md']).gradle).toEqual([]);
});

// GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
test('reply-view.js selects Chromium and its JVM resource consumers, not the unrelated app suite',()=>{
 const asset='app/src/main/resources/console/reply-view/reply-view.js';
 const scope=ciSelection(root,[asset]);
 expect(scope.gradle).toContain(':consoleTests');
 expect(scope.gradle).toContain('lawSuites');
 expect(scope.gradle).toContain(':app:test');
 expect(scope.gradle).toContain('--tests=splice.app.console.SettingsCoverageTest');
 expect(scope.gradle).toContain('--tests=splice.app.control.ControlServerAccessTest');
 expect(scope.gradle).not.toContain(':app:check');
 expect(scope.direct.map(row=>row.task)).toContain('gateRules');
 const mixed=ciSelection(root,[asset,'app/src/main/resources/splice.example.toml']);
 expect(mixed.gradle).toContain(':app:check');
 expect(mixed.gradle).toContain(':consoleTests');
 expect(mixed.gradle.some(task=>task.startsWith('--tests'))).toBe(false);
});

test('an export-engine change still runs the unfiltered App suite, and a downstream-only failure blocks the gate',()=>{
 const scope=ciSelection(root,['integrations/observability/src/main/kotlin/splice/observability/export/ExportEngine.kt']);
 expect(scope.gradle).toContain(':app:check');
 expect(scope.gradle).toContain(':integrations-observability:check');
 expect(scope.gradle.some(task=>task.startsWith('--tests'))).toBe(false);
 const t=(path:string,deps:string[]=[],kind='task',actions=true):TaskNode=>({path,deps,kind,actions});
 const plan=partitionGraph([t(':integrations-observability:test',[],'test'),t(':app:test',[],'test'),t(':app:check',[':app:test'],'task',false),t(':integrations-observability:check',[':integrations-observability:test'],'task',false)],[],4);
 expect(plan.sharded).toContain(':app:test');
 const receipts:Receipt[]=plan.workers.map(w=>({worker:w.id,candidate:'sha',plan:'digest',ok:w.id!=='jvm-2',tasks:w.tasks,direct:w.direct}));
 expect(plan.workers.find(w=>w.id==='jvm-2')?.tasks).toContain(':app:test');
 expect(()=>verifyReceipts(plan,receipts,'sha','digest')).toThrow('Failed or stale worker jvm-2');
});

test('a macOS job that ran with nothing assigned replaces its placeholder receipt, and a failed one still blocks',()=>{
 const plan=partitionGraph([{path:':core:test',deps:[],kind:'test',actions:true}],[],2);
 const receipt=(w:{id:string;tasks:string[];direct:string[]},ok=true)=>({receipt:{worker:w.id,candidate:'sha',plan:'digest',ok,tasks:w.tasks,direct:w.direct} satisfies Receipt});
 const active=plan.workers.filter(w=>w.tasks.length),idle=plan.workers.filter(w=>!w.tasks.length);
 const macos=idle.find(w=>w.id==='macos')!;
 const placeholders=idle.map(w=>receipt(w));
 const judge=(uploaded:ReturnType<typeof receipt>[])=>verifyReceipts(plan,joinReceipts(uploaded,placeholders).map(r=>r.receipt),'sha','digest');
 const ran=active.map(w=>receipt(w));
 expect(()=>judge(ran)).not.toThrow();
 expect(()=>judge([...ran,receipt(macos)])).not.toThrow();
 expect(()=>judge([...ran,receipt(macos,false)])).toThrow('Failed or stale worker macos');
 expect(()=>judge([...ran,receipt(macos),receipt(macos)])).toThrow();
 expect(()=>judge(ran.slice(1))).toThrow('Missing or extra worker receipts');
});
