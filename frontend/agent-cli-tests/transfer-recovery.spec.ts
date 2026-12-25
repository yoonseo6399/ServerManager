import {test,expect} from '@playwright/test';
import {readFile,writeFile,mkdir,readdir,stat} from 'node:fs/promises';
import {spawn} from 'node:child_process';
import {randomUUID,createHash} from 'node:crypto';
const home=process.env.SM_AGENT_E2E_HOME||'';
const java=process.env.SM_AGENT_E2E_JAVA||'',jar=process.env.SM_AGENT_E2E_JAR||'';
const trust=['-Djavax.net.ssl.trustStore='+home+'/tls.p12','-Djavax.net.ssl.trustStorePassword=fixture-only-password'];
test.use({trace:'off',video:'off',screenshot:'off'});
test('authenticated owner sees offline legacy handoff collision and can preserve-reset while stale click and lease are refused',async({page,context,browser})=>{
 expect(home.startsWith('/tmp/servermanager-agent-cli.')).toBe(true);
 const cdp=await context.newCDPSession(page);await cdp.send('WebAuthn.enable');await cdp.send('WebAuthn.addVirtualAuthenticator',{options:{protocol:'ctap2',transport:'internal',hasResidentKey:true,hasUserVerification:true,isUserVerified:true,automaticPresenceSimulation:true}});
 await page.goto('/');await page.getByLabel('등록 코드').fill((await readFile(home+'/profiles/security/setup-code.txt','utf8')).trim());await page.getByRole('button',{name:'패스키 등록',exact:true}).click();await expect(page.getByRole('button',{name:'내 계정',exact:true})).toBeVisible();
 const csrf=(await (await page.request.get('/api/auth/session')).json()).csrf;
 async function api(path:string,method='GET',data?:unknown){const r=await page.request.fetch('/api'+path,{method,data,headers:{'X-CSRF-TOKEN':csrf}});expect(r.status(),`${method} ${path}`).toBeLessThan(300);return r.headers()['content-type']?.includes('json')?r.json():null;}
 const id=(await api('/instances','POST',{name:'Recovery test server',loader:'Vanilla',minecraft:'1.21.1',loaderVersion:'1.21.1',port:25823,memoryMb:1024,javaPath:java})).config.id;
 const code=(await api('/runners/enroll','POST',{name:'Recovery test runner'})).code;const runnerHome=home+'/recovery-runner';
 const p=spawn(java,[...trust,'-jar',jar,'--runner-pair','--manager-url=https://localhost:8797'],{env:{...process.env,SERVER_MANAGER_RUNNER_HOME:runnerHome},stdio:['pipe','ignore','pipe']});p.stdin!.end(code+'\n');await new Promise<void>((res,rej)=>{let e='';p.stderr!.on('data',d=>e+=d);p.once('exit',n=>n===0?res():rej(Error('pair failed: '+e)));});
 const runner=JSON.parse(await readFile(runnerHome+'/identity.json','utf8')).id as string;
 await api(`/runners/${runner}/allow/${id}`,'PUT');await api(`/instances/${id}/runner`,'PUT',{runnerId:runner});
 const profile=home+'/profiles/'+id;const oldId=randomUUID(),generation=String(Date.now()).padStart(19,'0')+'-'+randomUUID();
 const path=`/admin/instances/${id}/transfer-recovery`;
 await page.reload();await page.getByRole('button',{name:/Recovery test server/}).click();const panel=page.getByTestId('transfer-recovery');await expect(panel.getByRole('button',{name:'전송 상태 초기화'})).toBeVisible();await expect(panel.getByRole('button',{name:'전송 상태 초기화'})).toBeDisabled();await expect(panel).toContainText('보존 및 재시도할 이전 전송 기록이 없습니다');
 // Fixture-only state: exactly the observed real mismatch, with no live game or network device.
 const manifest={files:{'world.dat':{size:6,sha256:createHash('sha256').update('before').digest('hex')}},directories:[]};
 await mkdir(profile+'/'+`runner-transfer/${oldId}`,{recursive:true});await mkdir(profile+'/server',{recursive:true});await writeFile(profile+'/server/world.dat','before');await writeFile(profile+`/runner-transfer/${oldId}/world.dat`,'old');
 const before={files:manifest.files,directories:[]};await writeFile(profile+`/runner-transfer/${oldId}.pending.json`,JSON.stringify({generation:null,protocol:1,runnerId:runner,instanceId:id,context:profile,manifest,before,importRequest:null}));
 const queue=JSON.stringify({runner,pending:[generation],seen:[generation],revisions:{}});await writeFile(profile+'/snapshot-sync.json',queue);
 await page.reload();await page.getByRole('button',{name:/Recovery test server/}).click();await expect(panel.getByRole('button',{name:'전송 상태 초기화'})).toBeEnabled();await expect(page.getByRole('alert',{name:'파일 인계 알림'})).toContainText('Recovery test server');await expect(panel).toContainText('오프라인 (원인 미확인)');
 const unauth=await browser.newContext({ignoreHTTPSErrors:true});try{expect((await unauth.request.get('https://localhost:8797/api'+path)).status()).toBe(401);}finally{await unauth.close();}
 const stale=await page.request.post('/api'+path,{data:{transferId:randomUUID(),confirmed:true},headers:{'X-CSRF-TOKEN':csrf}});expect(stale.status()).toBe(409);
 // Actual safety check rejects a stale UI click if lease appeared in the meantime.
 await writeFile(profile+'/remote-lease','fixture lease');const blocked=await page.request.post('/api'+path,{data:{transferId:oldId,confirmed:true},headers:{'X-CSRF-TOKEN':csrf}});expect(blocked.status()).toBe(409);expect(await readFile(profile+'/remote-lease','utf8')).toBe('fixture lease');
 const {unlink}=await import('node:fs/promises');await unlink(profile+'/remote-lease');
 await page.reload();await page.getByRole('button',{name:/Recovery test server/}).click();await expect(panel.getByRole('button',{name:'전송 상태 초기화'})).toBeEnabled();
 // Manager persists a redacted report independently of UI polling.
 await expect.poll(async()=>{try{return JSON.parse(await readFile(profile+'/transfer-recovery-report.json','utf8')).alert;}catch{return null;}},{timeout:45000}).toBe('LEGACY_SNAPSHOT_CONFLICT');
 await page.screenshot({path:home+'/transfer-recovery-before.png'});
 await panel.getByRole('button',{name:'전송 상태 초기화'}).click();await panel.getByRole('button',{name:'보존하고 재시도'}).click();await expect(panel.getByText(/전송 캐시 보존 완료/)).toBeVisible();await expect(panel.getByRole('button',{name:'전송 상태 초기화'})).toBeDisabled();
 expect(await readFile(profile+'/server/world.dat','utf8')).toBe('before');expect(await readFile(profile+'/snapshot-sync.json','utf8')).toBe(queue);
 const archive=(await readdir(profile+'/transfer-recovery')).filter(x=>!x.startsWith('.'));expect(archive).toHaveLength(1);const dest=profile+'/transfer-recovery/'+archive[0];expect(await readFile(dest+`/runner-transfer/${oldId}/world.dat`,'utf8')).toBe('old');expect(JSON.parse(await readFile(dest+'/report.json','utf8')).reason).toBe('OWNER_RESET');await expect(stat(profile+'/runner-transfer')).rejects.toThrow();await page.screenshot({path:home+'/transfer-recovery-after.png'});
 // A bounded preexisting diagnostic is buffered while offline and flushed by the actual
 // enrolled runner's authenticated WebSocket. It does not authorize cross-instance writes.
 const report={reportId:randomUUID(),observedAt:Date.now(),phase:'STOPPED_COPY',failure:'STATE_CONFLICT',httpStatus:409,gameObservation:'NOT_OBSERVED',dirtyMarker:true,stoppedCopies:1};
 const pendingReport=runnerHome+'/instances/'+id+'/handoff-report.pending.json';
 const denied=runnerHome+'/instances/'+randomUUID()+'/handoff-report.pending.json';
 const {dirname}=await import('node:path');await mkdir(dirname(pendingReport),{recursive:true});await mkdir(dirname(denied),{recursive:true});
 await writeFile(pendingReport,JSON.stringify(report));await writeFile(denied,JSON.stringify({...report,reportId:randomUUID()}));
 const live=spawn(java,[...trust,'-jar',jar,'--runner'],{env:{...process.env,SERVER_MANAGER_RUNNER_HOME:runnerHome},stdio:['ignore','ignore','ignore']});
 try{
   await expect.poll(async()=>{try{return JSON.parse(await readFile(profile+'/runner-handoff-diagnostic.json','utf8')).report.reportId;}catch{return null;}},{timeout:45000}).toBe(report.reportId);
   await expect.poll(async()=>{try{await stat(pendingReport);return false;}catch{return true;}},{timeout:10000}).toBe(true);
   expect(await readFile(denied,'utf8')).toContain('STATE_CONFLICT');
   await expect(panel).toContainText('최근 실행기 진단',{timeout:15000});await expect(panel).toContainText('HTTP 409');
 }finally{live.kill('SIGTERM');await new Promise<void>(resolve=>{if(live.exitCode!==null)resolve();else{live.once('exit',()=>resolve());setTimeout(()=>{live.kill('SIGKILL');resolve()},5000).unref();}});}

});
