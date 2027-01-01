import {test,expect,request as httpRequest} from '@playwright/test';
import {readFile,writeFile,readdir,stat} from 'node:fs/promises';
import {spawn,type ChildProcess} from 'node:child_process';
import {open} from 'node:fs/promises';

const home=process.env.SM_AGENT_E2E_HOME||'';
const java=process.env.SM_AGENT_E2E_JAVA||'',jar=process.env.SM_AGENT_E2E_JAR||'';
const origin='https://localhost:'+(process.env.SM_AGENT_E2E_PORT||'8797');
const repo=new URL('../..',import.meta.url).pathname;
const trust=['-Djavax.net.ssl.trustStore='+home+'/tls.p12','-Djavax.net.ssl.trustStorePassword=fixture-only-password'];

/** Runs the user-facing wrapper exactly as an agent would: token only via file/stdin, JSON on stdout. */
function smAgent(args:string[],tokenFile?:string,stdin?:string):Promise<{exit:number;json:any;raw:string}>{
 return new Promise((resolve,reject)=>{
  const env:Record<string,string>={...process.env as Record<string,string>,SM_AGENT_URL:origin,SM_AGENT_JAR:jar,JAVA:java,JAVA_TOOL_OPTIONS:trust.join(' ')};
  if(tokenFile)env.SM_AGENT_TOKEN_FILE=tokenFile;else delete env.SM_AGENT_TOKEN_FILE;
  const p=spawn(repo+'scripts/sm-agent',args,{env,stdio:['pipe','pipe','pipe']});let out='';
  p.stdout!.on('data',d=>out+=d);p.stderr!.on('data',()=>{});p.stdin!.end(stdin??'');
  p.once('error',reject);p.once('exit',code=>{try{resolve({exit:code??-1,json:JSON.parse(out.trim()),raw:out});}catch{reject(Error('non-JSON CLI output: '+out));}});
 });
}
async function walk(dir:string):Promise<string[]>{const out:string[]=[];for(const e of await readdir(dir,{withFileTypes:true})){const p=dir+'/'+e.name;if(e.isDirectory())out.push(...await walk(p));else if(e.isFile()&&(await stat(p)).size<64*1024*1024)out.push(p);}return out;}

test('owner issues an Edward-scoped token in the UI, sm-agent reads only that runner, expiry and revocation block it',async({page,context})=>{
 expect(home.startsWith('/tmp/servermanager-agent-cli.')).toBe(true);
 const cdp=await context.newCDPSession(page);await cdp.send('WebAuthn.enable');
 await cdp.send('WebAuthn.addVirtualAuthenticator',{options:{protocol:'ctap2',transport:'internal',hasResidentKey:true,hasUserVerification:true,isUserVerified:true,automaticPresenceSimulation:true}});
 await page.goto('/');await page.getByLabel('등록 코드').fill((await readFile(home+'/profiles/security/setup-code.txt','utf8')).trim());
 await page.getByRole('button',{name:'패스키 등록',exact:true}).click();await expect(page.getByRole('button',{name:'내 계정',exact:true})).toBeVisible();
 const session=await (await page.request.get('/api/auth/session')).json();
 async function api(path:string,method='GET',data?:any){const r=await page.request.fetch('/api'+path,{method,data,headers:{'X-CSRF-TOKEN':session.csrf}});expect(r.status(),`${method} ${path}: ${await r.text()}`).toBeLessThan(300);return r.headers()['content-type']?.includes('json')?r.json():null;}
 const runners:ChildProcess[]=[];const secrets:string[]=[];
 try {
  // Owner-side fixture: two servers, two paired runners ("Edward" is started for real, "Other runner" stays offline).
  const edwardServer=(await api('/instances','POST',{name:'Edward server',loader:'Vanilla',minecraft:'1.21.1',loaderVersion:'1.21.1',port:25801,memoryMb:1024,javaPath:java})).config.id;
  const otherServer=(await api('/instances','POST',{name:'Other server',loader:'Vanilla',minecraft:'1.21.1',loaderVersion:'1.21.1',port:25802,memoryMb:1024,javaPath:java})).config.id;
  async function pair(name:string,dir:string){
   const code=(await api('/runners/enroll','POST',{name})).code;
   const p=spawn(java,[...trust,'-jar',jar,'--runner-pair','--manager-url='+origin],{env:{...process.env,SERVER_MANAGER_RUNNER_HOME:dir},stdio:['pipe','ignore','pipe']});p.stdin!.end(code+'\n');
   await new Promise<void>((res,rej)=>{let e='';p.stderr!.on('data',d=>e+=d);p.once('exit',n=>n===0?res():rej(Error('pair failed: '+e)));});
   return JSON.parse(await readFile(dir+'/identity.json','utf8')).id as string;
  }
  const edward=await pair('Edward',home+'/runner-edward'),other=await pair('Other runner',home+'/runner-other');
  await api(`/runners/${edward}/allow/${edwardServer}`,'PUT');await api(`/instances/${edwardServer}/runner`,'PUT',{runnerId:edward});
  await api(`/runners/${other}/allow/${otherServer}`,'PUT');
  const log=await open(home+'/runner-edward/test.log','w');
  runners.push(spawn(java,[...trust,'-jar',jar,'--runner'],{env:{...process.env,SERVER_MANAGER_RUNNER_HOME:home+'/runner-edward'},stdio:['ignore',log.fd,log.fd]}));await log.close();
  await expect.poll(async()=>(await api('/runners')).find((r:any)=>r.id===edward)?.online,{timeout:60000}).toBe(true);

  // A 5-minute token (the minimum) issued now, used to prove expiry at the end.
  const short=await api('/admin/agent-credentials','POST',{name:'short-lived',ttlMinutes:5,scopes:['runners:read'],runnerIds:[edward]});
  const shortFile=home+'/tokens-short.token';await writeFile(shortFile,short.token+'\n',{mode:0o600});secrets.push(short.token.split('.')[2]);
  const shortIssuedAt=Date.now();

  // UI issuance. The first POST is answered with 428 so the UI's real passkey re-check (virtual authenticator) and retry run.
  let intercepted=false;
  await page.route('**/api/admin/agent-credentials',async route=>{if(route.request().method()==='POST'&&!intercepted){intercepted=true;await route.fulfill({status:428,contentType:'application/json',body:JSON.stringify({message:'패스키로 다시 인증하세요'})});}else await route.continue();});
  const reauth=page.waitForRequest(r=>r.url().endsWith('/api/auth/login/finish'));
  await page.reload();await page.getByRole('button',{name:'AI 비서·에이전트'}).click();
  const panel=page.getByTestId('agent-cli-settings');await expect(panel).toBeVisible();
  await panel.getByLabel('진단 프리셋 실행기').selectOption(edward);
  await expect(panel.getByLabel('자격 증명 이름')).toHaveValue('Edward 진단');
  await expect(panel.getByLabel('유효 기간')).toHaveValue('30');
  await expect(panel.getByRole('checkbox',{name:'실행기 Edward'})).toBeChecked();await expect(panel.getByRole('checkbox',{name:'실행기 Other runner'})).not.toBeChecked();
  await expect(panel.getByRole('checkbox',{name:'서버 Edward server'})).toBeChecked();await expect(panel.getByRole('checkbox',{name:'서버 Other server'})).not.toBeChecked();
  await expect(panel.getByRole('checkbox',{name:'정제된 서버 로그 조회 (민감)'})).not.toBeChecked();
  await panel.getByRole('button',{name:'패스키 확인 후 발급'}).click();
  await reauth;expect(intercepted).toBe(true);
  const box=panel.getByLabel('한 번만 표시되는 토큰');await expect(box).toBeVisible();
  const token=await box.inputValue();expect(token).toMatch(/^sma1\.[a-f0-9]{32}\.[A-Za-z0-9_-]{43}$/);secrets.push(token.split('.')[2]);
  const tokenFile=home+'/edward.token';await writeFile(tokenFile,token+'\n',{mode:0o600});
  await panel.getByRole('button',{name:'저장했습니다 · 닫기'}).click();await expect(box).toHaveCount(0);
  await page.reload();await page.getByRole('button',{name:'AI 비서·에이전트'}).click();
  await expect(page.getByTestId('agent-credential-Edward 진단')).toContainText('사용 중');
  expect(await page.content()).not.toContain(token.split('.')[2]);

  // CLI through the wrapper.
  const who=await smAgent(['whoami'],tokenFile);expect(who.exit).toBe(0);
  expect(who.json.data.runnerIds).toEqual([edward]);expect(who.json.data.instanceIds).toEqual([edwardServer]);expect(who.json.data.scopes.sort()).toEqual(['instances:read','runners:read']);
  const list=await smAgent(['runners','list'],tokenFile);expect(list.exit).toBe(0);
  expect(list.json.data.map((r:any)=>r.id)).toEqual([edward]);
  const ed=list.json.data[0];expect(ed.name).toBe('Edward');expect(ed.online).toBe(true);expect(ed.version).toMatch(/\d+\.\d+\.\d+/);expect(Date.parse(ed.lastSeen)).toBeGreaterThan(Date.now()-120000);
  expect(ed.assignedInstances).toEqual([{id:edwardServer,state:expect.any(String),running:false}]);
  const status=await smAgent(['runners','status',edward],tokenFile);expect(status.exit).toBe(0);expect(status.json.data.id).toBe(edward);
  const leaked=JSON.stringify([who.json,list.json,status.json]);
  for(const s of [other,otherServer,'Other runner','Other server',home])expect(leaked).not.toContain(s);
  const otherRunner=await smAgent(['runners','status',other],tokenFile);expect(otherRunner.exit).toBe(5);expect(otherRunner.json.error.code).toBe('runner_not_visible');
  const instances=await smAgent(['instances','list'],tokenFile);expect(instances.exit).toBe(0);expect(instances.json.data.map((i:any)=>i.id)).toEqual([edwardServer]);
  const cross=await smAgent(['instances','status',otherServer],tokenFile);expect(cross.exit).toBe(4);expect(cross.json.error.code).toBe('instance_not_permitted');
  const logs=await smAgent(['logs',edwardServer],tokenFile);expect(logs.exit).toBe(4);expect(logs.json.error.code).toBe('missing_scope');
  const plan=await smAgent(['import','plan','--zip','/nonexistent.zip','--name','x','--loader','Vanilla','--minecraft','1.21.1','--loader-version','1.21.1'],tokenFile);expect(plan.exit).toBe(2);
  const stdin=await smAgent(['--token-stdin','whoami'],undefined,token+'\n');expect(stdin.exit).toBe(0);
  const argv=await smAgent(['--token',token,'whoami']);expect(argv.exit).toBe(2);expect(argv.raw).not.toContain(token.split('.')[2]);
  // Session cookie on the agent API, agent token on human APIs: both refused.
  expect((await page.request.get('/api/agent/v1/whoami')).status()).toBe(401);
  const bareContext=await httpRequest.newContext({baseURL:origin,ignoreHTTPSErrors:true});
  for(const path of ['/api/runners','/api/instances','/api/admin/agent-credentials'])expect((await bareContext.get(path,{headers:{Authorization:'Bearer '+token}})).status(),path).toBe(401);
  await bareContext.dispose();

  // Revoke in the UI, then the CLI is refused.
  page.on('dialog',d=>d.accept());
  await page.getByRole('button',{name:'Edward 진단 폐기'}).click();
  await expect(page.getByTestId('agent-credential-Edward 진단')).toContainText('폐기');
  const revoked=await smAgent(['whoami'],tokenFile);expect(revoked.exit).toBe(3);expect(revoked.json.error.code).toBe('revoked');

  // Expiry of the 5-minute token.
  const ok=await smAgent(['runners','list'],shortFile);expect(ok.exit).toBe(0);
  const wait=shortIssuedAt+5*60_000+5_000-Date.now();if(wait>0)await page.waitForTimeout(wait);
  const expired=await smAgent(['runners','list'],shortFile);expect(expired.exit).toBe(3);expect(expired.json.error.code).toBe('expired');

  // Audit has the machine identity; nothing on disk (profile, logs, runner homes) contains a token secret.
  const audit=await readFile(home+'/profiles/security/audit.jsonl','utf8');
  expect(audit).toContain('agent credential issued');expect(audit).toContain('agent credential revoked');expect(audit).toMatch(/"actor":"agent:[a-f0-9]{32}","action":"GET \/api\/agent\/v1\/runners"/);
  for(const file of await walk(home)){
   if(file.endsWith('.token'))continue;
   const text=(await readFile(file)).toString('latin1');for(const s of secrets)expect(text.includes(s),`secret found in ${file}`).toBe(false);
  }
 } finally {for(const r of runners)r.kill('SIGTERM');}
});
