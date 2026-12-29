import { afterEach, expect, test } from "bun:test";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { resolve } from "node:path";
import { clientCaseIdentity, clientPeerPrograms, clientWitnessFindings, llvmSourceEntries } from "./current-client-profile";
import { currentClientCases, expandedClientInput } from "./current-client/cases";
import { astRules, type CurrentInventory } from "./current-inventory";
import { artifact, sha256 } from "./qualification";

const temporary:string[]=[];
afterEach(async()=>{await Promise.all(temporary.splice(0).map(path=>rm(path,{recursive:true,force:true})));});
async function fixture(text:string){
  const root=await mkdtemp(resolve(tmpdir(),"splice-llvm-source-"));temporary.push(root);const file="fixture.rs",filename=resolve(root,file);
  await writeFile(filename,text);
  const git=(args:string[],stdin="")=>{const run=Bun.spawnSync(["git",...args],{cwd:root,stdin:Buffer.from(stdin),stdout:"pipe",stderr:"pipe"});if(run.exitCode!==0)throw Error(run.stderr.toString());return run.stdout.toString().trim();};
  git(["init","--quiet"]);const blob=git(["hash-object","-w","--stdin"],text),tree=git(["mktree"],`100644 blob ${blob}\t${file}\n`);
  const revision=git(["-c","user.name=splice-fixture","-c","user.email=fixture@example.com","commit-tree",tree,"-m","Immutable parser fixture"]);
  const scan=Bun.spawn([resolve(import.meta.dir,"../../node_modules/.bin/ast-grep"),"scan","--inline-rules",astRules(),"--json=compact",filename],{stdout:"pipe",stderr:"pipe"});
  const [out,err,exit]=await Promise.all([new Response(scan.stdout).text(),new Response(scan.stderr).text(),scan.exited]);expect(exit,err).toBe(0);
  const ast=JSON.parse(out),units=ast.filter((node:any)=>["function_item","macro_definition","static_item"].includes(node.ruleId)).map((node:any)=>({
    id:`${file}#${node.ruleId}@${node.range.byteOffset.start}`,file,kind:node.ruleId,start:node.range.byteOffset.start,end:node.range.byteOffset.end,sha256:sha256(node.text),ownership:"ported",label:"",line:node.range.start.line+1,
  }));
  const inventory={schema:2,sourceRevision:revision,sourceTree:tree,files:[{path:file,sha256:sha256(text),gitBlob:blob,discovery:"crate",units:units.length}],units}as CurrentInventory;
  const bytes=Buffer.from(text),position=(offset:number)=>{const before=bytes.subarray(0,offset),line=before.toString().split("\n").length,last=before.lastIndexOf(10);return[line,offset-last];};
  const counter=(source:string,name="generated",count=1)=>{const start=Buffer.byteLength(text.slice(0,text.indexOf(source))),end=start+Buffer.byteLength(source);
    return{name,count,filenames:[filename],regions:[[...position(start),...position(end),count,0,0,0]]};};
  const decode=(functions:any[],value=inventory)=>llvmSourceEntries({data:[{functions}]},value,root,root);
  return{inventory,units,file,filename,root,text,bytes,counter,decode};
}

const macro='macro_rules! constructors { ($variant:ident) => { pub fn $variant(value: u32) -> u32 { value } }; }';

test("an exact generated macro body is audited while the positively entered named getter keeps its witness",async()=>{
  const f=await fixture(`// λ UTF8 columns\n${macro}\npub fn getter() -> u32 { 7 }\n`);
  const result=await f.decode([f.counter("pub fn $variant(value: u32) -> u32"),f.counter("pub fn getter() -> u32 { 7 }","getter")]);
  const getter=f.units.find((unit:any)=>unit.kind==="function_item")!,definition=f.units.find((unit:any)=>unit.kind==="macro_definition")!;
  expect(result.linked).toEqual([{id:getter.id,sha256:getter.sha256}]);expect(result.mappings.map(value=>value.id)).toEqual([getter.id]);
  expect(result.generatedMacroBodies).toHaveLength(1);
  expect(result.generatedMacroBodies[0]!.macro).toEqual({id:definition.id,sha256:definition.sha256});
  expect(result.generatedMacroBodies[0]!.fileSha256).toBe(sha256(f.text));expect(result.generatedMacroBodies[0]!.behavioralCoverage).toBe(false);
  const saved=JSON.parse(JSON.stringify(result));expect(await f.decode([f.counter("pub fn $variant(value: u32) -> u32"),f.counter("pub fn getter() -> u32 { 7 }","getter")])).toEqual(saved);
});

test("a generated entry inside a function-local macro cannot impersonate its enclosing named function",async()=>{
  const f=await fixture(`pub fn outer() { ${macro} }`),result=await f.decode([f.counter("pub fn $variant(value: u32) -> u32")]);
  expect(result.linked).toEqual([]);expect(result.mappings).toEqual([]);expect(result.generatedMacroBodies).toHaveLength(1);
});

test("ambiguous containing macros and changed whole-file or macro bytes cannot authorize an audit",async()=>{
  const f=await fixture(macro),entry=f.counter("pub fn $variant(value: u32) -> u32"),duplicate=structuredClone(f.inventory);
  duplicate.units.push({...duplicate.units[0]!,id:"ambiguous-macro"});
  await expect(f.decode([entry],duplicate)).rejects.toThrow("ambiguous macro body mapping");
  const changed=structuredClone(f.inventory);changed.units[0]!.sha256="0".repeat(64);
  await expect(f.decode([entry],changed)).rejects.toThrow("macro definition bytes differ");
  const file=structuredClone(f.inventory);file.files[0]!.sha256="0".repeat(64);
  await expect(f.decode([entry],file)).rejects.toThrow("immutable source file hash differs");
});

// GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
test("a closure in a function's attribute is audited under that function and credits nothing",async()=>{
  const closure="|id| shown(id.0)",body="pub fn getter() -> u32 { 7 }";
  const f=await fixture(`// λ #[ "not an attribute"\n#[doc = "a ] and \\" quote"]\n#[instrument(fields(id = value.map(${closure}), list = [1, ']' as u8]))]\n// a note\n#[inline] /* a /* nested */ note */\n${body}\n`);
  const result=await f.decode([f.counter(closure,"closure")]),getter=f.units.find((unit:any)=>unit.kind==="function_item")!;
  expect(result.linked).toEqual([]);expect(result.mappings).toEqual([]);expect(result.uncreditedBodies).toHaveLength(1);
  expect(result.uncreditedBodies[0]!.owner).toEqual({id:getter.id,sha256:getter.sha256});expect(result.uncreditedBodies[0]!.behavioralCoverage).toBe(false);
  const changed=structuredClone(f.inventory);changed.units.find(unit=>unit.kind==="function_item")!.sha256="0".repeat(64);
  await expect(f.decode([f.counter(closure,"closure")],changed)).rejects.toThrow("owning declaration bytes differ");
});

test("the closure that fills a static is audited under that static and credits nothing",async()=>{
  const f=await fixture("pub static SHOWN: LazyLock<Vec<u32>> = LazyLock::new(|| vec![7]);\npub fn getter() -> u32 { 7 }\n");
  const result=await f.decode([f.counter("vec![7]","SHOWN::{closure}")]),shown=f.units.find((unit:any)=>unit.kind==="static_item")!;
  expect(result.linked).toEqual([]);expect(result.mappings).toEqual([]);expect(result.uncreditedBodies).toHaveLength(1);
  expect(result.uncreditedBodies[0]).toMatchObject({kind:"static-initializer",owner:{id:shown.id,sha256:shown.sha256},behavioralCoverage:false});
});

test("a closure, async block or static inside a function cannot credit that function, and its own body still does",async()=>{
  const f=await fixture("pub fn outer() -> u32 {\n  static SHOWN: fn() -> u32 = || { 7 };\n  let add = |value: u32| value + 1;\n  let later = async move { 9 };\n  add(SHOWN())\n}\npub async fn own() -> u32 { 5 }\n");
  const unit=(kind:string,index=0)=>{const found=f.units.filter((item:any)=>item.kind===kind)[index]!;return{id:found.id,sha256:found.sha256};};
  const nested=await f.decode([f.counter("{ 7 }","static closure"),f.counter("value + 1","closure"),f.counter("{ 9 }","async block")]);
  expect(nested.linked).toEqual([]);expect(nested.mappings).toEqual([]);
  expect(nested.uncreditedBodies.map(body=>[body.kind,body.owner])).toEqual([["static-initializer",unit("static_item")],["nested-body",unit("function_item")],["nested-body",unit("function_item")]]);
  const entered=await f.decode([f.counter("pub fn outer() -> u32 {","outer"),f.counter("value + 1","closure"),f.counter("{ 5 }","own body")]);
  expect(entered.linked).toEqual([unit("function_item"),unit("function_item",1)]);expect(entered.uncreditedBodies).toHaveLength(1);
});

test("a client that ran against another peer than its case selects is refused",async()=>{
  const f=await fixture("pub fn getter() -> u32 { 7 }\n"),runId="run",jar={path:"/candidate/splice.jar",sha256:"0".repeat(64)};
  let saved=0;const save=async(data:unknown)=>{const path=resolve(f.root,`artifact-${saved++}`);await writeFile(path,typeof data==="string"?data:JSON.stringify(data));return artifact(path);};
  const proof=await save("tool"),empty=await save(""),wrapper=await save("wrapper");
  const build=await save({schema:1,sourceRevision:f.inventory.sourceRevision,sourceTree:f.inventory.sourceTree,compiler:"commit-hash: 58cf8f9c35b355199727627d07ae34a4e2846d67",
    flags:["-Cinstrument-coverage","-Cdebuginfo=1","-Copt-level=0","-Cdebug-assertions=no","-Coverflow-checks=no"],candidateJar:jar,binary:proof,driver:proof,cargoToml:proof,cargoLock:proof,tools:{cov:proof,profdata:proof},
    wrapper,wrapperSources:[],wrapperBuild:proof,wrapperEntries:["ClientCandidate.class"],cleanBefore:empty,cleanAfter:empty,sourceIdentity:await save(`${f.inventory.sourceRevision}\n${f.inventory.sourceTree}\n`)});
  const refusal=async(caseId:string,peers:{reference:string;candidate:string})=>{
    const input=expandedClientInput(currentClientCases.find(case_=>case_.id===caseId)!,runId),stdin=JSON.stringify(input);
    const command=(argv:string[])=>save({argv,exitCode:0,pid:7,stdin:{sha256:sha256(stdin),bytes:Buffer.byteLength(stdin)},stdout:'{"id":"another case"}'});
    const witness:any={producer:"rust-client-llvm",...clientCaseIdentity(input),input:await save(stdin),build,reference:await command([proof.path,peers.reference]),
      candidate:await command(["/java","-cp",`${wrapper.path}:${jar.path}`,"ClientCandidate",peers.candidate])};
    return (await clientWitnessFindings([witness],f.inventory,runId,jar)).find(finding=>finding.startsWith(`${caseId}: `))!;
  };
  const {fault,completion,host}=clientPeerPrograms;
  for(const [caseId,own,other] of [["rust-client/fault/open-no-event",fault,host],["rust-client/explicit-tonic-channel-provider",host,fault]] as const){
    expect(await refusal(caseId,{reference:other,candidate:own})).toContain("reference client did not run against the peer this case selects");
    expect(await refusal(caseId,{reference:own,candidate:other})).toContain("candidate client did not run against the peer this case selects");
    const matching=await refusal(caseId,{reference:own,candidate:own});expect(matching).toContain("invalid actual-client witness");expect(matching).not.toContain("peer this case selects");
  }
  expect(await refusal("rust-client/fault/callback-completion-at-limit",{reference:completion,candidate:fault})).toContain("candidate client did not run against the peer this case selects");
},30_000);

test("a closure outside both, or in one that belongs to no function, still has no mapping",async()=>{
  const closure="|id| shown(id.0)";
  for(const text of [`#[inline]\npub fn getter() -> u32 { 7 }\nfn_table! { ${closure} }\n`,`#[derive(Shown(${closure}))]\npub struct Value;\npub fn getter() -> u32 { 7 }\n`,
    `static TEXT: &str = "#["; table! { ${closure} } static END: &str = "]";\npub fn getter() -> u32 { 7 }\n`]){
    const f=await fixture(text);await expect(f.decode([f.counter(closure,"closure")])).rejects.toThrow("no exact AST body mapping");
  }
});

test("zero counters stay uncredited and invalid source positions fail without a fallback",async()=>{
  const f=await fixture(macro),zero=await f.decode([f.counter("pub fn $variant(value: u32) -> u32","cold",0)]);
  expect(zero).toEqual({linked:[],mappings:[],generatedMacroBodies:[],uncreditedBodies:[]});
  const entry=f.counter("pub fn $variant(value: u32) -> u32");entry.regions[0]![1]=1.5;
  await expect(f.decode([entry])).rejects.toThrow("not an exact source position");
  entry.regions[0]![1]=999999;
  await expect(f.decode([entry])).rejects.toThrow("column exceeds");
});
