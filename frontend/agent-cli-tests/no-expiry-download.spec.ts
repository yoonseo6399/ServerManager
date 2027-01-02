import {test,expect} from '@playwright/test';
import {readFile,writeFile,readdir,stat,mkdir,symlink,rm,lstat} from 'node:fs/promises';
import {spawn} from 'node:child_process';
import https from 'node:https';

// This test handles a (fixture-only) token: no trace, video or automatic screenshot may capture it.
test.use({trace:'off',video:'off',screenshot:'off'});

const home=process.env.SM_AGENT_E2E_HOME||'';
const java=process.env.SM_AGENT_E2E_JAVA||'',jar=process.env.SM_AGENT_E2E_JAR||'';
const origin='https://localhost:'+(process.env.SM_AGENT_E2E_PORT||'8797');
const repo=new URL('../..',import.meta.url).pathname;
const trust=['-Djavax.net.ssl.trustStore='+home+'/tls.p12','-Djavax.net.ssl.trustStorePassword=fixture-only-password'];
/** Stand-in for the Mac mini user's home directory: the UI's command runs with HOME pointing here. */
const mini=home+'/mac-mini-home';
function cliEnv(extra:Record<string,string>={}){const env:Record<string,string>={...process.env as Record<string,string>,HOME:mini,SM_AGENT_URL:origin,SM_AGENT_JAR:jar,JAVA:java,JAVA_TOOL_OPTIONS:trust.join(' ')};delete env.SM_AGENT_TOKEN_FILE;return {...env,...extra};}

function run(cmd:string,args:string[],env:Record<string,string>):Promise<{exit:number;out:string;err:string}>{
 return new Promise((resolve,reject)=>{const p=spawn(cmd,args,{cwd:repo,env,stdio:['ignore','pipe','pipe']});let out='',err='';
  p.stdout!.on('data',d=>out+=d);p.stderr!.on('data',d=>err+=d);p.once('error',reject);p.once('exit',c=>resolve({exit:c??-1,out,err}));});
}
async function smAgent(args:string[],tokenFile:string){const r=await run(repo+'scripts/sm-agent',args,cliEnv({SM_AGENT_TOKEN_FILE:tokenFile}));return {exit:r.exit,json:JSON.parse(r.out.trim()),raw:r.out+r.err};}
/** HTTPS against the fixture certificate (no verification bypass). A connection failure fails the test instead of skipping. */
function tlsStatus(method:string,path:string,headers:Record<string,string>,ca:string):Promise<number>{
 return new Promise((resolve,reject)=>{const req=https.request({host:'localhost',port:Number(new URL(origin).port),path,method,headers,ca},res=>{res.resume();res.once('end',()=>resolve(res.statusCode??0));});req.once('error',reject);req.end();});
}
const mode=async(p:string)=>((await stat(p)).mode&0o777).toString(8);
const agentCalls=async()=>((await readFile(home+'/profiles/security/audit.jsonl','utf8')).match(/"actor":"agent:[^"]*","action":"GET \/api\/agent\/v1\/whoami"/g)||[]).length;
async function walk(dir:string):Promise<string[]>{const out:string[]=[];for(const e of await readdir(dir,{withFileTypes:true})){const p=dir+'/'+e.name;if(e.isDirectory())out.push(...await walk(p));else if(e.isFile()&&(await stat(p)).size<64*1024*1024)out.push(p);}return out;}

test('owner issues a no-expiry read-only token, downloads it as a file, the shown command places it 0600 fail-closed and sm-agent uses it until revoked',async({page,context})=>{
 expect(home.startsWith('/tmp/servermanager-agent-cli.')).toBe(true);
 const ca=await readFile(home+'/tls.pem','utf8');
 const evidence:string[]=[];const note=(s:string)=>{evidence.push(s);console.log('[evidence] '+s);};
 const consoleLines:string[]=[];page.on('console',m=>consoleLines.push(m.text()));
 const cdp=await context.newCDPSession(page);await cdp.send('WebAuthn.enable');
 await cdp.send('WebAuthn.addVirtualAuthenticator',{options:{protocol:'ctap2',transport:'internal',hasResidentKey:true,hasUserVerification:true,isUserVerified:true,automaticPresenceSimulation:true}});
 await page.goto('/');await page.getByLabel('등록 코드').fill((await readFile(home+'/profiles/security/setup-code.txt','utf8')).trim());
 await page.getByRole('button',{name:'패스키 등록',exact:true}).click();await expect(page.getByRole('button',{name:'내 계정',exact:true})).toBeVisible();
 const session=await (await page.request.get('/api/auth/session')).json();
 async function api(path:string,method='GET',data?:any){const r=await page.request.fetch('/api'+path,{method,data,headers:{'X-CSRF-TOKEN':session.csrf}});expect(r.status(),`${method} ${path}`).toBeLessThan(300);return r.headers()['content-type']?.includes('json')?r.json():null;}

 // Fixture: two servers, two paired runners (pairing only; no runner process is left running).
 const edwardServer=(await api('/instances','POST',{name:'Edward server',loader:'Vanilla',minecraft:'1.21.1',loaderVersion:'1.21.1',port:25821,memoryMb:1024,javaPath:java})).config.id;
 const otherServer=(await api('/instances','POST',{name:'Other server',loader:'Vanilla',minecraft:'1.21.1',loaderVersion:'1.21.1',port:25822,memoryMb:1024,javaPath:java})).config.id;
 async function pair(name:string,dir:string){
  const code=(await api('/runners/enroll','POST',{name})).code;
  const p=spawn(java,[...trust,'-jar',jar,'--runner-pair','--manager-url='+origin],{env:{...process.env,SERVER_MANAGER_RUNNER_HOME:dir},stdio:['pipe','ignore','pipe']});p.stdin!.end(code+'\n');
  await new Promise<void>((res,rej)=>{let e='';p.stderr!.on('data',d=>e+=d);p.once('exit',n=>n===0?res():rej(Error('pair failed: '+e)));});
  return JSON.parse(await readFile(dir+'/identity.json','utf8')).id as string;
 }
 const edward=await pair('Edward',home+'/nx-runner-edward'),other=await pair('Other runner',home+'/nx-runner-other');
 await api(`/runners/${edward}/allow/${edwardServer}`,'PUT');await api(`/instances/${edwardServer}/runner`,'PUT',{runnerId:edward});
 await api(`/runners/${other}/allow/${otherServer}`,'PUT');

 await page.reload();await page.getByRole('button',{name:'AI 비서·에이전트'}).click();
 const panel=page.getByTestId('agent-cli-settings');await expect(panel).toBeVisible();
 await panel.getByLabel('진단 프리셋 실행기').selectOption(edward);
 await expect(panel.getByLabel('자격 증명 이름')).toHaveValue('Edward 진단');
 const ttl=panel.getByLabel('유효 기간');await expect(ttl).toHaveValue('30');
 const noneOption=ttl.locator('option[value="none"]');await expect(noneOption).toHaveText(/만료 없음/);
 // Invalid combination is not selectable: with dry-run planning on, "no expiry" is disabled, and vice versa.
 const plan=panel.getByRole('checkbox',{name:'ZIP 가져오기 계획 (dry-run)'});
 // (Playwright's toBeDisabled does not apply to <option>, so the attribute and the select's own behavior are checked.)
 await plan.check();await expect(noneOption).toHaveAttribute('disabled','');
 // A script can still force the disabled option (Playwright's selectOption does); the UI then drops the dry-run scope.
 await ttl.selectOption('none');await expect(plan).not.toBeChecked();await expect(plan).toBeDisabled();
 await ttl.selectOption('30');await expect(plan).toBeEnabled();await plan.check();await expect(noneOption).toHaveAttribute('disabled','');
 await plan.uncheck();await expect(noneOption).not.toHaveAttribute('disabled');
 await panel.getByRole('checkbox',{name:'정제된 서버 로그 조회 (민감)'}).check();
 await ttl.selectOption('none');await expect(plan).toBeDisabled();
 const warning=panel.getByTestId('agent-no-expiry-warning');await expect(warning).toBeVisible();await expect(warning).toContainText('시작·정지·콘솔·파일 변경 권한은 없습니다');
 const issueButton=panel.getByRole('button',{name:'패스키 확인 후 발급'});await expect(issueButton).toBeDisabled();
 await page.screenshot({path:home+'/ui-no-expiry-form.png',fullPage:true});
 await panel.getByRole('checkbox',{name:'만료 없는 토큰의 위험을 이해했습니다'}).check();await expect(issueButton).toBeEnabled();
 const sent=page.waitForRequest(r=>r.url().endsWith('/api/admin/agent-credentials')&&r.method()==='POST');
 await issueButton.click();
 const body=(await sent).postDataJSON();
 expect(body).toEqual({name:'Edward 진단',noExpiry:true,acknowledgeNoExpiry:true,scopes:expect.arrayContaining(['instances:read','runners:read','logs:read']),instanceIds:[edwardServer],runnerIds:[edward]});
 expect(body.scopes).toHaveLength(3);expect('ttlMinutes' in body).toBe(false);
 note('issue request body keys: '+Object.keys(body).sort().join(','));

 const box=panel.getByLabel('한 번만 표시되는 토큰');await expect(box).toBeVisible();
 const token=await box.inputValue();const secret=token.split('.')[2]??'';
 expect(/^sma1\.[a-f0-9]{32}\.[A-Za-z0-9_-]{43}$/.test(token),'token format').toBe(true);
 const command=(await panel.getByTestId('agent-token-file-steps').textContent())||'';
 expect(command.includes(secret)).toBe(false);
 expect(command.includes('"$HOME/Downloads/sm-agent-Edward.token"')&&command.includes('dst="$dir/edward.token"')).toBe(true);
 expect(command.includes('export ')).toBe(false);
 await page.screenshot({path:home+'/ui-token-box.png',fullPage:true,mask:[box]});

 // Download: a local blob, no server request; close the box immediately and the file must still be complete.
 const serverRequests:string[]=[];const onReq=(r:any)=>{if(r.url().startsWith(origin+'/'))serverRequests.push(r.method()+' '+new URL(r.url()).pathname);};page.on('request',onReq);
 const downloadEvent=page.waitForEvent('download');
 await panel.getByRole('button',{name:'파일로 저장 (sm-agent-Edward.token)'}).click();
 await panel.getByRole('button',{name:'저장했습니다 · 닫기'}).click();
 const download=await downloadEvent;
 await expect(box).toHaveCount(0);
 expect(download.suggestedFilename()).toBe('sm-agent-Edward.token');
 const blobUrl=download.url();expect(blobUrl.startsWith('blob:'+origin+'/')).toBe(true);
 await mkdir(mini+'/Downloads',{recursive:true,mode:0o755});
 const downloaded=mini+'/Downloads/sm-agent-Edward.token';await download.saveAs(downloaded);
 expect(await download.failure()).toBeNull();
 const exact=(await readFile(downloaded)).equals(Buffer.from(token+'\n','utf8'));
 expect(exact,'file must contain exactly the token and one newline').toBe(true);
 note(`download: name=${download.suggestedFilename()} scheme=blob bytes=${(await stat(downloaded)).size} (=token ${token.length} + LF) as-saved mode=${await mode(downloaded)}`);
 page.off('request',onReq);
 expect(serverRequests,'download must not contact the server').toEqual([]);
 await page.waitForTimeout(2500);
 expect(await page.evaluate(async u=>{try{await fetch(u);return 'alive';}catch{return 'revoked';}},blobUrl)).toBe('revoked');
 await expect(panel.getByRole('status')).toContainText('다시 볼 수 없습니다');

 // Nothing in browser storage, URL, cookies, console or DOM holds the secret.
 const storage=await page.evaluate(async()=>({local:JSON.stringify({...localStorage}),session:JSON.stringify({...sessionStorage}),idb:JSON.stringify(await (indexedDB as any).databases?.()??[]),url:location.href}));
 const places:Record<string,string>={...storage,cookies:JSON.stringify(await context.cookies()),console:consoleLines.join('\n'),html:await page.content()};
 for(const [where,text] of Object.entries(places))expect(text.includes(secret),`secret in ${where}`).toBe(false);
 note(`browser checked: localStorage=${storage.local.length}B sessionStorage=${storage.session.length}B idb=${storage.idb} url=${new URL(storage.url).pathname} console lines=${consoleLines.length}`);

 // As saved by the browser (group/other readable) the CLI refuses the file.
 if((await stat(downloaded)).mode&0o077){const loose=await smAgent(['whoami'],downloaded);expect(loose.exit).toBe(2);expect(loose.json.error.code).toBe('token_file_permissions');expect(loose.raw.includes(secret)).toBe(false);note('as-saved file refused by CLI: token_file_permissions');}

 // Run the complete displayed command (HOME = the fixture Mac mini home).
 const before=await agentCalls();
 const first=await run('/bin/sh',['-c',command],cliEnv());
 expect(first.exit).toBe(0);expect((first.out+first.err).includes(secret)).toBe(false);
 const who=JSON.parse(first.out.trim());expect(who.ok).toBe(true);
 expect(await agentCalls()).toBe(before+1);
 const dest=mini+'/.config/sm-agent/edward.token';
 expect(await mode(dest)).toBe('600');expect(await mode(mini+'/.config/sm-agent')).toBe('700');
 expect((await readFile(dest)).equals(Buffer.from(token+'\n'))).toBe(true);
 expect(await lstat(downloaded).then(()=>true,()=>false)).toBe(false);
 note(`run 1 of displayed command: exit=0, whoami ok, $FIXTURE/mac-mini-home/.config/sm-agent/edward.token mode=600 dir=700, download moved`);
 // Second run with a new same-named download: destination exists -> nonzero, nothing replaced, CLI never invoked.
 await writeFile(downloaded,'not-a-token\n',{mode:0o644});
 const second=await run('/bin/sh',['-c',command],cliEnv());
 expect(second.exit).not.toBe(0);expect(second.err).toContain('이미 있습니다');expect(second.out.includes('"ok"')).toBe(false);
 expect(await agentCalls()).toBe(before+1);
 expect((await readFile(dest)).equals(Buffer.from(token+'\n'))).toBe(true);expect(await readFile(downloaded,'utf8')).toBe('not-a-token\n');
 note(`run 2 (destination exists): exit=${second.exit}, no CLI call (audit whoami count unchanged), destination unchanged`);
 // Missing or symlinked download also fails closed before touching anything.
 await rm(downloaded);
 const missing=await run('/bin/sh',['-c',command],cliEnv());
 expect(missing.exit).not.toBe(0);expect(missing.err).toContain('일반 파일이 아닙니다');
 await writeFile(home+'/elsewhere.token','not-a-token\n',{mode:0o600});await symlink(home+'/elsewhere.token',downloaded);
 const linked=await run('/bin/sh',['-c',command],cliEnv());
 expect(linked.exit).not.toBe(0);expect(linked.err).toContain('일반 파일이 아닙니다');
 expect((await readFile(dest)).equals(Buffer.from(token+'\n'))).toBe(true);expect((await lstat(downloaded)).isSymbolicLink()).toBe(true);
 await rm(downloaded);
 // Symlinked destination directory is refused.
 const linkedHome=home+'/mac-mini-linked';await mkdir(linkedHome+'/Downloads',{recursive:true});await mkdir(linkedHome+'/.config',{recursive:true});
 await mkdir(home+'/foreign-dir',{recursive:true});await symlink(home+'/foreign-dir',linkedHome+'/.config/sm-agent');
 await writeFile(linkedHome+'/Downloads/sm-agent-Edward.token','not-a-token\n',{mode:0o644});
 const linkedDir=await run('/bin/sh',['-c',command],cliEnv({HOME:linkedHome}));
 expect(linkedDir.exit).not.toBe(0);expect(linkedDir.err).toContain('안전하지 않습니다');expect(linkedDir.out.includes('"ok"')).toBe(false);
 note(`fail-closed: missing download exit=${missing.exit}, symlinked download exit=${linked.exit}, symlinked directory exit=${linkedDir.exit}; no CLI call`);
 expect(await agentCalls()).toBe(before+1);

 // Read-only diagnostics through the real wrapper.
 expect(who.data).toMatchObject({name:'Edward 진단',noExpiry:true,expiresAt:null,readOnly:true,runnerIds:[edward],instanceIds:[edwardServer]});
 expect([...who.data.scopes].sort()).toEqual(['instances:read','logs:read','runners:read']);
 const runners=await smAgent(['runners','list'],dest);expect(runners.exit).toBe(0);expect(runners.json.data.map((r:any)=>r.id)).toEqual([edward]);
 const runnerStatus=await smAgent(['runners','status',edward],dest);expect(runnerStatus.exit).toBe(0);expect(runnerStatus.json.data.name).toBe('Edward');
 const logs=await smAgent(['logs',edwardServer,'--limit','20'],dest);expect(logs.exit).toBe(0);expect(logs.json.data.redacted).toBe(true);
 const inst=await smAgent(['instances','status',edwardServer],dest);expect(inst.exit).toBe(0);
 expect('fileTransfer' in inst.json.data && 'folderImport' in inst.json.data).toBe(true);
 note(`cli: whoami=0 runners list=0 runners status=0 logs=0 (source=${logs.json.data.source}, ${logs.json.data.lines.length} lines) instances status=0 state=${inst.json.data.state} fileTransfer=${JSON.stringify(inst.json.data.fileTransfer)}`);
 const otherRunner=await smAgent(['runners','status',other],dest);expect(otherRunner.exit).toBe(5);
 const cross=await smAgent(['instances','status',otherServer],dest);expect(cross.exit).toBe(4);expect(cross.json.error.code).toBe('instance_not_permitted');
 const remote=await smAgent(['--url','http://192.0.2.10:8787','whoami'],dest);expect(remote.exit).toBe(2);expect(remote.json.error.code).toBe('insecure_url');
 note('cli refusals: other runner=5 other server=4 non-loopback http=2 (insecure_url, no connection)');
 // The token drives no human or mutating endpoint (TLS verified against the fixture certificate).
 const probes:string[]=[];
 for(const [method,path] of [['POST',`/api/instances/${edwardServer}/start`],['POST',`/api/instances/${edwardServer}/command`],['GET','/api/instances'],['POST',`/api/agent/v1/instances/${edwardServer}/start`],['DELETE',`/api/agent/v1/instances/${edwardServer}`]] as const){
  const code=await tlsStatus(method,path,{Authorization:'Bearer '+token},ca);probes.push(`${method} ${path.replace(edwardServer,'<id>')} ${code}`);
  expect(code>=400,`${method} ${path.replace(edwardServer,'<id>')} must be refused`).toBe(true);
 }
 note('bearer on mutating/human paths: '+probes.join('; '));

 // List label after reload, then revoke in the UI: the CLI is refused immediately.
 await page.reload();await page.getByRole('button',{name:'AI 비서·에이전트'}).click();
 const row=page.getByTestId('agent-credential-Edward 진단');
 await expect(row).toContainText('만료 없음');await expect(row).toContainText('사용 중');
 await page.screenshot({path:home+'/ui-list-no-expiry.png',fullPage:true});
 page.on('dialog',d=>d.accept());
 await page.getByRole('button',{name:'Edward 진단 폐기'}).click();
 await expect(row).toContainText('폐기');
 const revoked=await smAgent(['whoami'],dest);expect(revoked.exit).toBe(3);expect(revoked.json.error.code).toBe('revoked');
 note('after UI revoke: whoami exit=3 revoked');

 const audit=await readFile(home+'/profiles/security/audit.jsonl','utf8');
 expect(audit.includes('expires=never')&&audit.includes('agent credential revoked')).toBe(true);
 const leaks:string[]=[];
 for(const file of await walk(home)){if(file===dest)continue;if((await readFile(file)).toString('latin1').includes(secret))leaks.push(file.replace(home,'$FIXTURE'));}
 for(const file of await walk(repo+'frontend/test-results').catch(()=>[] as string[]))if((await readFile(file)).toString('latin1').includes(secret))leaks.push(file);
 expect(leaks,'files containing the secret besides the intended token file').toEqual([]);
 note('secret scan: only the intended 0600 token file contains it');
 await writeFile(home+'/no-expiry-evidence.txt',evidence.join('\n')+'\n');
});
