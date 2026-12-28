import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createServer } from "node:http";
import { once } from "node:events";
import { readdirSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { setTimeout as sleep } from "node:timers/promises";

// Use a private in-memory H2 database and let Tomcat choose a free port.
const target = new URL("../server/target/", import.meta.url);
const jar = readdirSync(target).find(name => /^zhiping-.*[.]jar$/.test(name));
assert.ok(jar, "Build the server JAR before running this test");
// Deliberately return untrusted evidence. This test never needs an AI provider.
let analyze;
const analyzer = createServer(async (request, response) => {
  try {
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    const output = await analyze(JSON.parse(Buffer.concat(chunks).toString()));
    response.writeHead(200, {"Content-Type":"application/json"});
    response.end(JSON.stringify(output));
  } catch (error) {
    if (error instanceof assert.AssertionError) console.error(error);
    response.writeHead(500).end();
  }
});
analyzer.listen(0,"127.0.0.1");
await once(analyzer,"listening");
const child = spawn("java", [
  "-Xmx320m", "-jar", fileURLToPath(new URL(jar, target)),
  "--server.port=0", "--spring.profiles.active=test",
  "--spring.datasource.url=jdbc:h2:mem:smoke;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
  "--spring.datasource.username=sa", "--spring.datasource.password=",
], { stdio: ["ignore", "pipe", "inherit"],
     env: {...process.env, ZHIPING_AI_URL:"http://127.0.0.1:"+analyzer.address().port, ZHIPING_SERVICE_TOKEN:""} });
let log = "";
child.stdout.setEncoding("utf8").on("data", chunk => { log = (log + chunk).slice(-10000); });
process.on("exit", () => child.kill());

async function start() {
  for (let i = 0; i < 240 && child.exitCode === null; i++) {
    await sleep(250);
    const port = log.match(/Tomcat started on port ([0-9]+)/)?.[1];
    if (!port) continue;
    const url = `http://127.0.0.1:${port}/api`;
    const r = await fetch(url + "/workspace", {headers: {"X-Zhiping-Request": "web"}});
    if (r.ok && (await r.json()).fairs?.length) return url;
  }
  throw new Error("Test service did not start. " + log);
}

function future(days) {
  const date = new Date();
  date.setDate(date.getDate() + days);
  return date.toISOString().slice(0, 10);
}

try {
  await check(await start());
} finally {
  child.kill();
  analyzer.close();
  analyzer.closeAllConnections();
}

async function check(base) {
  const cookies = {};
  async function request(path, { actor, method = "GET", body, status = 200, raw = false } = {}) {
    const headers = { "X-Zhiping-Request": "web" };
    if (actor && cookies[actor]) headers.Cookie = cookies[actor];
    const multipart = body instanceof FormData;
    if (body !== undefined && !multipart) headers["Content-Type"] = "application/json";
    const r = await fetch(base + path, {
      method, headers, body: body === undefined ? undefined : multipart ? body : JSON.stringify(body),
    });
    if (r.headers.has("set-cookie") && actor) cookies[actor] = r.headers.get("set-cookie").split(";")[0];
    const data = raw ? await r.text() : await r.json();
    if (r.ok && ["/actions/join","/actions/fair"].includes(path)) assert.equal(r.headers.get("X-Fair-Source"),"database");
    if (r.ok && path === "/workspace") assert.equal(data.fairSource,"database");
    if (r.ok && /^\/(?:jobs\/\d+\/applications|applications|recruiter\/applications(?:\/\d+)?)(?:\?|$)/.test(path)) {
      assert.equal(r.headers.get("X-Application-Source"), "database");
    }
    if (method === "GET" && r.ok && /^\/(resume|recruiter\/applications)(?:\?|$)/.test(path)) {
      assert.equal(r.headers.get("X-Resume-Source"), "database");
      assert.match(r.headers.get("Cache-Control"), /no-store/);
    }
    if (method === "GET" && r.ok && /^\/jobs(?:[/?]|$)/.test(path)) {
      assert.equal(r.headers.get("X-Job-Source"), "database");
      const rows = Array.isArray(data) ? data : data.items ?? [data];
      for (const job of rows) {
        assert.equal(job.status, "OPEN");
        assert.ok(!("approval_id" in job) && !("review_note" in job));
      }
    }
    assert.ok([status].flat().includes(r.status), r.status + " " + method + " " + path + " " + JSON.stringify(data).slice(0, 250));
    if (r.status >= 400) assert.equal(typeof data.message, "string");
    return data;
  }
  const get = (path, actor, status) => request(path, {actor,status});
  const post = (path,actor,body,status) => request(path,{actor,method:"POST",body,status});
  const action = (name,actor,body,status) => post("/actions/"+name,actor,body,status);
  const patch = (path,actor,body,status) => request(path,{actor,method:"PATCH",body,status});
  const put = (path,actor,body,status) => request(path,{actor,method:"PUT",body,status});
  const C = "candidate", Q = "qinghe.hr", X = "xinghe.hr", A = "admin";

  const pub = await get("/workspace");
  assert.equal(pub.companies.length, 7);
  assert.equal(pub.fairs.length, 1);
  assert.equal(pub.files, undefined);
  assert.equal(pub.fairs[0].attendees, undefined);
  const jobs = await get("/jobs");
  const campusJobs = await get("/jobs?channel="+encodeURIComponent("校园招聘"));
  assert.ok(jobs.length >= 15 && campusJobs.length >= 3);
  const query = (text, rest = "") => get("/jobs/search?q=" + encodeURIComponent(text) + rest);
  const java = await query("Java");
  assert.equal(java.source, "database");
  assert.ok(java.items.length > 0);
  assert.ok(java.items.every(j => !j.title.startsWith("Web 前端")));
  const cityKeyword = await query("杭州 Java");
  assert.ok(cityKeyword.items.length > 0 && cityKeyword.items.every(j => j.city === "杭州"));
  const front = await query("frontend React", "&city=" + encodeURIComponent("杭州"));
  assert.ok(front.items.length > 0 && front.items.every(j => j.city === "杭州"));
  assert.deepEqual((await query("zzunmatchedcode")).items, []);
  const qingheJob = jobs.find(j => j.title === "前端开发工程师");
  const xingheJob = jobs.find(j => j.title === "Java 开发工程师");
  const candidates = await Promise.all([C,Q,X,A].map(actor => post("/session",actor,{username:actor,password:"demo-zhire"})));
  const [candidate, qinghe, xinghe, admin] = candidates.map(x => x.user);
  assert.deepEqual(candidates.map(x => x.user.role),["CANDIDATE","RECRUITER","RECRUITER","ADMIN"]);
  const qPub = await get("/workspace", Q);
  const xPub = await get("/workspace", X);
  const adminPub = await get("/workspace", A);
  const cw = await get("/workspace", C);
  assert.equal(cw.resumeFilesSource,"database");
  assert.equal(qPub.files,undefined);
  assert.equal(adminPub.files,undefined);
  assert.equal(cw.interviews.filter(i => i.status === "SCHEDULED").length, 1);
  assert.equal(qPub.approvals.length,3);
  assert.equal((await get("/recruiter/applications",Q)).filter(x=>x.status==="SUBMITTED"&&x.resume_snapshot).length,3);
  assert.ok((await get("/admin/jobs",A)).some(x=>x.title==="前端平台开发工程师"&&x.status==="PENDING"));
  assert.equal(xPub.approvals.length,0);
  assert.equal(adminPub.fairs.find(x=>x.id===pub.fairs[0].id).attendees[0].id,candidate.id);
  assert.equal(adminPub.stats.trend.length,30);
  assert.equal(adminPub.stats.source,"database");
  assert.equal(adminPub.recruiterStats,undefined);
  assert.equal(cw.recruiterStats,undefined);
  assert.equal(qPub.stats,undefined);
  assert.equal(qPub.recruiterStats.source,"database");
  assert.deepEqual((await get("/workspace?companyId="+xinghe.companyId,Q)).recruiterStats,qPub.recruiterStats);
  assert.equal((await get("/workspace?from=2026-12-23&to=2026-12-23", A)).stats.trend.length,1);
  await get("/admin/jobs", Q, 403);
  await get("/recruiter/applications", A, 403);
  console.log("PASS public, scoped workspaces, filters, statistics");

  const initial = await get("/resume", C);
  await get("/resume", undefined, 401);
  await get("/resume?candidateId="+candidate.id, Q, 403);
  await get("/resume", A, 403);
  await get("/recruiter/applications", C, 403);
  const vA = await put("/resume", C, {content:"示例版本 A",version:initial.version});
  assert.equal(vA.version,initial.version+1);
  assert.deepEqual(await get("/resume?candidateId="+admin.id,C),vA);
  const retries = await Promise.all([1,2,3,4].map(()=>post("/jobs/"+qingheJob.id+"/applications",C,{content:vA.content,version:vA.version})));
  const a1 = retries[0];
  const afterApply = (await get("/workspace",Q)).recruiterStats;
  assert.equal(afterApply.pendingApplications,qPub.recruiterStats.pendingApplications+1);
  assert.equal(afterApply.newApplications,qPub.recruiterStats.newApplications+1);
  assert.deepEqual((await get("/workspace",X)).recruiterStats,xPub.recruiterStats);
  assert.equal(new Set(retries.map(x=>x.id)).size,1);
  const vB = await put("/resume", C, {content:"示例版本 B",version:vA.version});
  await put("/resume", C, {content:"编辑冲突",version:vA.version},409);
  const saves = await Promise.all([1,2].map(()=>put("/resume",C,{content:"并发版本",version:vB.version},[200,409])));
  assert.equal(saves.filter(x=>x.version).length,1);
  const current = await get("/resume", C);
  await put("/resume",C,{content:"其他窗口的草稿",version:current.version,expectedAccountId:admin.id},409);
  assert.deepEqual(await get("/resume", C), current);
  await post("/jobs/"+xingheJob.id+"/applications",C,{content:vA.content,version:vA.version},409);
  const a2 = await post("/jobs/"+xingheJob.id+"/applications",C,{content:current.content,version:current.version});
  const same = await post("/jobs/"+qingheJob.id+"/applications",C,{content:vB.content,version:vB.version});
  assert.equal(same.id,a1.id);
  const qa = await get("/recruiter/applications",Q);
  const xa = await get("/recruiter/applications",X);
  assert.equal(qa.find(x=>x.id===a1.id).resume_snapshot,vA.content);
  assert.equal(qa.find(x=>x.id===a1.id).resume_version,vA.version);
  assert.deepEqual(await get("/recruiter/applications?companyId="+xinghe.companyId,Q),qa);
  assert.equal(xa.find(x=>x.id===a2.id).resume_snapshot,current.content);
  assert.ok(!qa.some(x=>x.id===a2.id)&&!xa.some(x=>x.id===a1.id));
  await patch("/recruiter/applications/"+a1.id,X,{status:"VIEWED"},404);
  await patch("/recruiter/applications/"+a1.id,Q,{status:"OFFER"},409);
  for (let i=0;i<2;i++) await patch("/recruiter/applications/"+a1.id,Q,{status:"VIEWED"});
  await patch("/recruiter/applications/"+a1.id,Q,{status:"INTERVIEW"},409);
  assert.deepEqual((await get("/applications",C)).find(x=>x.id===a1.id).history.map(e=>e.status),["SUBMITTED","VIEWED"]);
  assert.ok((await get("/recruiter/applications?status=VIEWED&job_id="+qingheJob.id,Q)).some(x=>x.id===a1.id));
  assert.deepEqual(await get("/recruiter/applications?job_id="+qingheJob.id,X),[]);
  await get("/recruiter/applications?status=INVALID",Q,400);
  await action("note",Q,{application_id:a1.id,content:"示例内部备注"});
  assert.equal((await get("/workspace",Q)).notes[0].content,"示例内部备注");
  assert.equal((await get("/workspace",C)).notes,undefined);
  await action("favorite",C,{id:qingheJob.id});
  assert.ok((await get("/workspace",C)).favorites.includes(qingheJob.id));
  await action("favorite",C,{id:qingheJob.id});
  assert.ok(!(await get("/workspace",C)).favorites.includes(qingheJob.id));
  await action("history",C,{id:qingheJob.id});
  await action("history",C,{id:qingheJob.id});
  await action("follow",C,{id:qinghe.companyId});
  await action("profile",C,{city:"杭州",flag:true});
  assert.equal((await get("/workspace",C)).profile.flag,true);
  await action("join",C,{id:pub.fairs[0].id});
  await action("join",C,{id:pub.fairs[0].id});
  assert.equal((await get("/workspace",C)).fairs[0].count,1);
  const fairDraft = {title:"虚构高校双选会",place:"线上",time:future(6)+"T14:00",status:"DRAFT",
    company_ids:[qinghe.companyId,qinghe.companyId,xinghe.companyId]};
  await action("fair",Q,fairDraft,403);
  const {id:fairId} = await action("fair",A,fairDraft);
  const fairFor = async actor => (await get("/workspace",actor)).fairs.find(row=>row.id===fairId);
  assert.equal(await fairFor(C),undefined);
  await action("join",C,{id:fairId},409);
  await action("fair",A,{id:fairId,status:"LIVE"},409);
  await action("fair",A,{id:fairId,status:"OPEN",company_ids:[9999999]},404);
  assert.equal((await fairFor(A)).status,"DRAFT");
  assert.equal((await fairFor(A)).company_ids.length,2);
  await action("fair",A,{id:fairId,status:"OPEN"});
  await action("join",Q,{id:fairId},403);
  await Promise.all([1,2,3,4].map(()=>action("join",C,{id:fairId,candidate_id:admin.id})));
  assert.deepEqual((await fairFor(A)).attendees.map(person=>person.id),[candidate.id]);
  assert.equal((await fairFor(C)).joined,true);
  assert.equal((await fairFor(Q)).attendees,undefined);
  await action("fair",A,{id:fairId,status:"LIVE"});
  assert.equal((await fairFor()).status,"LIVE");
  await action("join",C,{id:fairId},409);
  await action("fair",A,{id:fairId,status:"OPEN"},409);
  await action("fair",A,{id:fairId,status:"CLOSED"});
  assert.equal(await fairFor(C),undefined);
  await action("fair",A,{id:fairId,status:"OPEN"},409);
  assert.equal((await fairFor(A)).count,1);
  console.log("PASS fair lifecycle, rollback, concurrent joins and private attendees");
  console.log("PASS versions, immutable per-company snapshots, retries, notes, favorites, fairs");

  await action("message",C,{job_id:qingheJob.id,content:"共享简历",share_resume:true,version:current.version});
  await action("message",X,{job_id:qingheJob.id,candidate_id:candidate.id,content:"越权"},404);
  await action("message",Q,{job_id:qingheJob.id,candidate_id:candidate.id,content:"已收到"});
  const qm = (await get("/workspace",Q)).messages.filter(x=>x.job_id===qingheJob.id);
  assert.equal(qm[0].shared_resume,current.content);
  assert.ok(!(await get("/workspace",X)).messages.some(x=>x.job_id===qingheJob.id));
  assert.equal((await get("/workspace",C)).messages.find(x=>x.id===qm.at(-1).id).read,false);
  await action("read",C,{job_id:qingheJob.id});
  assert.equal((await get("/workspace",C)).messages.find(x=>x.id===qm.at(-1).id).read,true);
  const racing = await Promise.all([
    action("interview",Q,{application_id:a1.id,time:`${future(16)}T14:00`,place:"线上"},[200,409]),
    action("interview",X,{application_id:a2.id,time:`${future(16)}T14:00`,place:"线上"},[200,409]),
  ]);
  assert.equal(racing.filter(x=>x.ok).length,1);
  await action("cancelInterview",racing[0].ok?Q:X,{id:racing.find(x=>x.ok).id});
  const interview = await action("interview",Q,{application_id:a1.id,time:`${future(15)}T14:00`,place:"线上"});
  await action("interview",X,{application_id:a2.id,time:`${future(15)}T14:30`,place:"办公室"},409);
  await action("interview",X,{application_id:a1.id,time:`${future(15)}T15:00`,place:"越权"},404);
  await action("interview",Q,{id:interview.id,application_id:a1.id,time:`${future(15)}T16:00`,place:"改期"});
  assert.equal((await get("/workspace",C)).interviews.find(x=>x.id===interview.id).place,"改期");
  await action("cancelInterview",Q,{id:interview.id});
  assert.equal((await get("/workspace",C)).interviews.find(x=>x.id===interview.id).status,"CANCELLED");
  assert.ok((await get("/applications",C)).find(x=>x.id===a1.id).history.some(x=>x.note==="面试已取消"));
  console.log("PASS resume sharing, messages, unread, interviews, calendar conflicts and history");

  const file = new FormData();
  file.set("file", new Blob(["附件简历演示"],{type:"text/plain"}),"简历.txt");
  const uploaded = await post("/files",C,file);
  const attachment = (await get("/workspace?candidateId="+admin.id,C)).files.find(f=>f.id===uploaded.id);
  assert.deepEqual(attachment,{id:uploaded.id,name:uploaded.name,size:uploaded.size});
  assert.equal((await request("/files/"+uploaded.id,{actor:C,raw:true})), "附件简历演示");
  await get("/files/"+uploaded.id,Q,403);
  const approval = await action("approval",Q,{title:"验收职位",department:"工程",count:1,reason:"测试自动化"});
  await action("approve",X,{id:approval.id,status:"APPROVED"},404);
  await action("approve",Q,{id:approval.id,status:"APPROVED",note:"同意"});
  const input={
    title:"验收职位",salary:"20–30K",city:"杭州",experience:"1–3年",education:"本科",skills:"Java",
    description:"职责",requirements:"专业知识",district:"西湖区",address:"杭州西湖区",category:"技术",
    channel:"校园招聘",approval_id:approval.id,
  };
  await post("/recruiter/jobs",X,input,404);
  const created = await post("/recruiter/jobs",Q,input);
  await get("/jobs/"+created.id,undefined,404);
  assert.deepEqual((await query("验收职位")).items, []);
  await patch("/admin/jobs/"+created.id,A,{status:"OPEN",note:""},400);

  await patch("/admin/jobs/"+created.id,A,{status:"OPEN",note:"通过"});
  await patch("/admin/jobs/"+created.id,A,{status:"OPEN",note:"重复"},409);
  assert.equal((await get("/jobs/"+created.id)).district,"西湖区");
  const managed = (await get("/recruiter/jobs",Q)).find(job=>job.id===created.id);
  assert.equal(managed.approval_id, approval.id);
  assert.equal(managed.review_note, "通过");
  const listed = await get("/jobs?q="+encodeURIComponent("验收职位")+"&company_id="+qinghe.companyId);
  assert.deepEqual(listed.map(job=>job.id), [created.id]);
  assert.deepEqual(await get("/jobs?q="+encodeURIComponent("验收职位")+"&company_id="+xinghe.companyId), []);
  assert.equal((await query("验收职位")).items[0]?.id, created.id);
  const sample = await put("/resume",C,{content:"使用 Java 开发接口\n使用 JavaScript 设计检索流程",version:current.version});
  const match = status => post("/ai/match",C,{job_id:created.id,owner_id:admin.id,resume:"伪造原文",version:0},status);
  const output = {
    owner_id:candidate.id,version:sample.version,groups:[],advice:"内部字段",
    rows:[{label:"Java",state:"有原文依据",citations:[1],quote:"伪造原文"}],
  };
  analyze = body => {
    assert.equal(body.local_only,true);
    assert.equal(body.owner_id,candidate.id);
    assert.equal(body.resume,sample.content);
    return output;
  };
  const checked = await match(200);
  assert.deepEqual(checked.rows[0].citations,[{line:1,quote:"使用 Java 开发接口"}]);
  assert.equal(checked.rows[0].quote,"使用 Java 开发接口");
  assert.ok(!("owner_id" in checked || "advice" in checked));
  for (const rejected of [
    {...output,owner_id:admin.id}, {...output,version:sample.version-1}, {...output,rows:[]},
    {...output,groups:[{operator:"ANY",labels:["Java","SQL"]}]},
    {...output,rows:[{...output.rows[0],state:"未提及"}]},
    {...output,rows:[{...output.rows[0],label:"JavaScript"}]},
    ...[[0],[2],[3],[1,1],["1"],[]].map(citations=>({...output,rows:[{...output.rows[0],citations}]})),
  ]) {
    analyze = () => rejected;
    await match(502);
  }
  const recommend = (status,generate=false) => post("/ai/recommendations", C, {
    city:"杭州",category:"技术",channel:"校园招聘",experience:"1–3年",district:"西湖区",generate
  }, status);
  const briefing = {...output, id:created.id, remote:false, guide:[{row:1,line:1,focus:"action"}]};
  const review = (item, enabled=false, generate=false) => body => {
    // An unavailable encoder must not prevent exact skill retrieval.
    if (body.texts) throw Error("encoder unavailable");
    assert.equal(body.owner_id,candidate.id);
    assert.equal(body.version,sample.version);
    assert.equal(body.resume,sample.content);
    assert.equal(body.generate,generate);
    assert.deepEqual(body.jobs.map(j=>j.id),[created.id]);
    return {enabled,items:[item]};
  };
  analyze = review(briefing);
  const batch = await recommend(200);
  assert.equal(batch.semantic,"unavailable");
  assert.equal(batch.items.length,1);
  const jobReport = batch.items[0];
  assert.equal(jobReport.rows[0].citations[0].quote,"使用 Java 开发接口");
  assert(!JSON.stringify(batch).includes("伪造原文"));
  assert(!JSON.stringify(batch).includes("内部字段"));
  const stamp = {version:sample.version,items:[{id:created.id,stamp:jobReport.stamp}]};
  assert.equal((await post("/ai/recommendations/verify",C,stamp)).content,sample.content);
  analyze = review({...briefing,remote:true,guide:[{row:1,line:1,focus:"result"}]},true,true);
  const guided = (await recommend(200,true)).items[0];
  assert.equal(guided.remote,true);
  assert.match(guided.rows[0].question,/效果/);
  assert.deepEqual(guided.rows[0].citations,jobReport.rows[0].citations);
  assert.equal(guided.stamp,jobReport.stamp);
  for (const change of [
    {owner_id:admin.id},{version:sample.version-1},{id:created.id+1},{remote:true},
    {guide:[{row:1,line:2,focus:"action"}]}, {guide:[{row:2,line:1,focus:"action"}]},
    {guide:[{row:1,line:1,focus:"invented"}]}, {guide:[...briefing.guide,...briefing.guide]},
    {rows:[{...output.rows[0],citations:[2]}]}
  ]) {
    analyze = review({...briefing,...change},true);
    await recommend(502);
  }
  analyze = async body => {
    const result = review(briefing)(body);
    await put("/resume",C,{content:"更新后的简历使用 Java 开发接口",version:sample.version});
    return result;
  };
  await recommend(409);
  await post("/ai/recommendations/verify",C,stamp,409);
  console.log("PASS resume retrieval, untrusted guide, evidence, fallback and version race");
  const latest = await get("/resume",C);
  analyze = async () => {
    await put("/resume",C,{content:"再次更新简历",version:latest.version});
    return {...output,version:latest.version};
  };
  await match(409);
  console.log("PASS verified source lines, wrong owner/version, stale result and invalid evidence rejection");
  const a3 = await post("/jobs/"+created.id+"/applications",C,{file_id:uploaded.id});
  const submitted = (await get("/recruiter/applications",Q)).find(row=>row.id===a3.id);
  assert.equal(submitted.file_id,uploaded.id);
  assert.equal(submitted.file_name,uploaded.name);
  assert.equal(submitted.resume_snapshot,"附件简历："+uploaded.name);
  assert.equal(submitted.resume_version,null);
  console.log("PASS private resume versions, scoped attachment metadata and immutable recruiter snapshots");
  assert.equal(await request("/applications/"+a3.id+"/file",{actor:Q,raw:true}),"附件简历演示");
  await get("/applications/"+a3.id+"/file",X,404);
  const chat = status => post("/ai/chat",C,{
    question:"验收职位有哪些岗位",owner_id:admin.id,tool:"delete",applications:[{status:"OFFER"}]
  },status);
  const plan = {tool:"jobs",query:"验收职位",status:"",remote:false};
  const compose = {template:"公开在招职位\n{0}",remote:false};
  analyze = body => {
    if (!body.facts) {
      assert.deepEqual(Object.keys(body).sort(),["context","question"]);
      return plan;
    }
    assert.deepEqual(Object.keys(body.facts[0]).sort(),["company","quote","title","updatedAt"]);
    assert.equal(body.facts.length,1);
    return compose;
  };
  const grounded = await chat(200);
  assert.deepEqual(grounded.citations.map(row=>row.id),[created.id]);
  const cite = grounded.citations[0];
  const verify = status => post("/ai/chat/verify",C,{citations:[cite]},status);
  await verify(200);
  const generated = "公开在招职位\n{record}（{fact}）于{time}更新。\n{0}";
  analyze = body => body.facts ? {template:generated,remote:true} : {...plan,remote:true};
  const simulated = await chat(200);
  assert.ok(simulated.text.includes(cite.quote) && simulated.text.includes(cite.title));
  assert.deepEqual(simulated.citations,grounded.citations);
  analyze = body => body.facts ? {template:generated.replace("更新","录用"),remote:true} : {...plan,remote:true};
  await chat(502);
  for (const invalid of [{...plan,tool:"submit"},{...plan,owner_id:candidate.id},
                         {...plan,query:"***"},{...plan,status:"OFFER"}]) {
    analyze = () => invalid;
    await chat(502);
  }
  for (const invalid of [{...compose,text:"伪造结论"},{...compose,remote:true},
          ...["{1}","{0}\n{0}","未获录用\n{0}","你的投递进度\n{0}","{0} 伪造文本",""].map(template=>({...compose,template}))]) {
    analyze = body => body.facts ? invalid : plan;
    await chat(502);
  }
  analyze = async body => {
    if (!body.facts) return plan;
    await action("editJob",Q,{...input,id:created.id,title:"验收职位已编辑"});
    return compose;
  };
  await chat(409);
  await verify(409);
  console.log("PASS read-only chat scope, invalid tool, bad evidence, stale citations and in-flight changes");
  await get("/jobs/"+created.id,undefined,404);
  await patch("/admin/jobs/"+created.id,A,{status:"OPEN",note:"通过复审"});
  await action("jobStatus",Q,{id:created.id,status:"CLOSED"});
  await get("/jobs/"+created.id,undefined,404);
  assert.deepEqual((await query("验收职位")).items, []);
  const report = await action("report",C,{job_id:qingheJob.id,title:"虚构举报",content:"错误示例"});
  await action("resolve",A,{id:report.id,result:"已核实为演示"});
  assert.equal((await get("/workspace",C)).reports.find(x=>x.id===report.id).result,"已核实为演示");
  await action("settings",A,{name:"智聘云图",configNote:"运营内部信息"});
  const settings = (await get("/workspace",A)).settings;
  assert.equal(settings.name,"智聘云图");
  assert.equal(settings.configNote,"运营内部信息");
  const publicView = await get("/workspace");
  assert.equal(publicView.platform.name,"智聘云图");
  assert.equal(publicView.platform.configNote,undefined);
  assert.equal(publicView.settings,undefined);
  await action("member",A,{id:admin.id,department:"运营",permissions:["users"]},409);
  await action("userStatus",A,{id:admin.id,status:"DISABLED"},409);
  await post("/session","idleRecruiter",{username:X,password:"demo-zhire"});
  await post("/session","idleCandidate",{username:C,password:"demo-zhire"});
  await action("companyStatus",A,{id:xinghe.companyId,status:"DISABLED",reason:"验收停用"});
  await get("/jobs/"+xingheJob.id,undefined,404);
  assert.deepEqual(await get("/jobs?company_id="+xinghe.companyId), []);
  assert.deepEqual((await query("", "&company_id="+xinghe.companyId)).items, []);
  await get("/recruiter/jobs",X,403);
  await post("/session","blockedRecruiter",{username:X,password:"demo-zhire"},403);
  await get("/session","idleCandidate");
  await get("/recruiter/jobs",Q);
  await action("companyStatus",A,{id:xinghe.companyId,status:"ACTIVE"});
  await get("/session","idleRecruiter",401);
  await post("/session",X,{username:X,password:"demo-zhire"});
  await get("/recruiter/jobs",X);
  await action("userStatus",A,{id:candidate.id,status:"DISABLED",reason:"验收停用"});
  await get("/session",C,401);
  await action("userStatus",A,{id:candidate.id,status:"ACTIVE"});
  await get("/session","idleCandidate",401);
  console.log("PASS disabled company login, idle session revocation and unrelated accounts");
  await get("/session",C,401);
  console.log("PASS attachment access, approval and review workflow, reports, settings, permission guards and session invalidation");
}
