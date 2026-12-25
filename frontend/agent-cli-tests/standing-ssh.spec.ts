import {test,expect} from '@playwright/test';
import {readFile,writeFile,open} from 'node:fs/promises';
import {spawn,execFile,ChildProcess} from 'node:child_process';
import {promisify} from 'node:util';
import net from 'node:net';
const exec=promisify(execFile);
const home=process.env.SM_AGENT_E2E_HOME||'',java=process.env.SM_AGENT_E2E_JAVA||'',jar=process.env.SM_AGENT_E2E_JAR||'';
const trust=['-Djavax.net.ssl.trustStore='+home+'/tls.p12','-Djavax.net.ssl.trustStorePassword=fixture-only-password'];
test.use({trace:'off',video:'off',screenshot:'off'});
async function terminate(p:ChildProcess){if(p.exitCode!==null||p.signalCode!==null)return;await new Promise<void>(r=>{p.once('exit',()=>r());p.kill('SIGTERM');setTimeout(()=>{p.kill('SIGKILL');r()},5000).unref()});}
async function reachable(port:number){return new Promise<boolean>(r=>{const s=net.createConnection({host:'127.0.0.1',port});s.on('connect',()=>{s.destroy();r(true)});s.on('error',()=>r(false));s.setTimeout(500,()=>{s.destroy();r(false)})})}
test('standing SSH requires exact independent consent and owner passkey; authenticated loopback connection renews, reconnects and revokes',async({page,context,browser})=>{
 expect(home.startsWith('/tmp/servermanager-agent-cli.')).toBe(true);
 const cdp=await context.newCDPSession(page);await cdp.send('WebAuthn.enable');await cdp.send('WebAuthn.addVirtualAuthenticator',{options:{protocol:'ctap2',transport:'internal',hasResidentKey:true,hasUserVerification:true,isUserVerified:true,automaticPresenceSimulation:true}});
 await page.goto('/');await page.getByLabel('등록 코드').fill((await readFile(home+'/profiles/security/setup-code.txt','utf8')).trim());await page.getByRole('button',{name:'패스키 등록',exact:true}).click();await expect(page.getByRole('button',{name:'내 계정',exact:true})).toBeVisible();
 const csrf=(await (await page.request.get('/api/auth/session')).json()).csrf;
 async function api(path:string,method='GET',data?:unknown){return page.request.fetch('/api'+path,{method,data,headers:{'X-CSRF-TOKEN':csrf}});}
 const key=home+'/ssh-allowed',wrong=home+'/ssh-wrong';
 for(const k of [key,wrong])await exec('ssh-keygen',['-q','-t','ed25519','-N','','-f',k]);
 const pub=(await readFile(key+'.pub','utf8')).trim(),bad=(await readFile(wrong+'.pub','utf8')).trim();
 const fp=(await exec('ssh-keygen',['-lf',key+'.pub'])).stdout.split(' ')[1];
 const children:ChildProcess[]=[];
 async function run(arg:string[],runnerHome:string,input=''){
  const p=spawn(java,[...trust,'-jar',jar,...arg],{env:{...process.env,SERVER_MANAGER_RUNNER_HOME:runnerHome},stdio:['pipe','pipe','pipe']});p.stdin!.end(input);
  return new Promise<{code:number|null;out:string}>(r=>{let out='';p.stdout!.on('data',d=>out+=d);p.stderr!.on('data',d=>out+=d);p.once('exit',code=>r({code,out}));});
 }
 async function pair(name:string,runnerHome:string){
  const r=await api('/runners/enroll','POST',{name});expect(r.status()).toBe(200);
  const code=(await r.json()).code;expect((await run(['--runner-pair','--manager-url=https://localhost:8797'],runnerHome,code+'\n')).code).toBe(0);
  return JSON.parse(await readFile(runnerHome+'/identity.json','utf8')).id as string;
 }
 async function start(runnerHome:string){const log=await open(runnerHome+'/standing-test.log','a');const p=spawn(java,[...trust,'-jar',jar,'--runner'],{env:{...process.env,SERVER_MANAGER_RUNNER_HOME:runnerHome},stdio:['ignore',log.fd,log.fd]});await log.close();children.push(p);return p;}
 const dir=home+'/standing-runner',otherDir=home+'/standing-other';
 try {
 const id=await pair('Standing target',dir),other=await pair('Standing other',otherDir);
 const path=(runner:string)=>'/admin/runners/'+runner+'/support-ssh/standing';
 async function status(runner=id){const res=await api(path(runner));expect(res.status()).toBe(200);return res.json();}
 let target=await start(dir);await start(otherDir);
 await expect.poll(async()=>(await (await api('/runners')).json()).every((x:any)=>x.online),{timeout:60000}).toBe(true);
 expect((await api(path(id),'PUT',{publicKey:pub,confirmed:true})).status()).toBe(409);
 expect((await run(['--runner-standing-ssh-consent=allow','--public-key-file='+key+'.pub'],dir,'NO\n')).code).not.toBe(0);
 expect((await run(['--runner-standing-ssh-consent=allow','--public-key-file='+key+'.pub'],dir,'ALLOW '+fp+'\n')).code).toBe(0);
 await expect.poll(async()=>(await status()).consentFingerprint,{timeout:20000}).toBe(fp);
 expect((await api(path(id),'PUT',{publicKey:bad,confirmed:true})).status()).toBe(409);
 expect((await api(path(other),'PUT',{publicKey:pub,confirmed:true})).status()).toBe(409);
 expect((await api(path(id),'PUT',{publicKey:pub,confirmed:false})).status()).toBe(400);
 const unauth=await browser.newContext({ignoreHTTPSErrors:true});try{expect((await unauth.request.get('https://localhost:8797/api'+path(id))).status()).toBe(401);}finally{await unauth.close();}
 await page.getByRole('button',{name:'실행기·네트워크'}).click();
 const member=page.locator('.runner-settings .member').filter({hasText:'Standing target'});
 const panel=member.locator('details[aria-label="상시 내부 SSH"]');await panel.locator('summary').click();
 await panel.getByLabel('상시 SSH 공개키').fill(pub);await panel.getByRole('checkbox').check();await panel.getByRole('button',{name:'상시 SSH 허용'}).click();
 await expect.poll(async()=>(await status()).stage,{timeout:30000}).toBe('READY');
 await expect(panel).toContainText('접속 대기');await expect(panel.getByRole('button',{name:'상시 SSH 철회'})).toBeVisible();
 const initial=await status();
 const local=async(runner:string)=>exec(java,['-jar',jar,'--manager-standing-ssh-info='+runner],{env:{...process.env,SERVER_MANAGER_DATA:home+'/profiles'}});
 const info=JSON.parse((await local(id)).stdout);expect(info.port).toBe(initial.port);expect(info.host).toBe('127.0.0.1');expect(info.fingerprint).toBe(initial.fingerprint);
 await expect(local(other)).rejects.toThrow();
 const sockets=(await exec('lsof',['-nP','-iTCP:'+initial.port,'-sTCP:LISTEN'])).stdout;expect(sockets).toContain('127.0.0.1:'+initial.port);expect(sockets).not.toContain('*:'+initial.port);
 async function sshArgs(s:any,k:string,command:string){const kh=home+'/known-hosts-'+s.port;await writeFile(kh,'[127.0.0.1]:'+s.port+' '+s.hostPublicKey+'\n',{mode:0o600});return ['-o','UserKnownHostsFile='+kh,'-o','StrictHostKeyChecking=yes','-o','BatchMode=yes','-o','IdentitiesOnly=yes','-o','ConnectTimeout=8','-i',k,'-p',String(s.port),'support@127.0.0.1',command];}
 expect((await exec('ssh',await sshArgs(initial,key,'printf standing-ok'))).stdout).toBe('standing-ok');
 await expect.poll(async()=>(await status()).stage,{timeout:15000}).toBe('READY');
 await expect(exec('ssh',await sshArgs(initial,wrong,'printf wrong-key-shell'))).rejects.toThrow(/Permission denied/);
 await expect.poll(async()=>(await status()).stage,{timeout:15000}).toBe('READY');
 // Hold a real shell through automatic renewal; no UI action or new key accepted.
 const long=exec('ssh',await sshArgs(initial,key,'sleep 50; printf renewed-ok'),{timeout:65000});
 await expect.poll(async()=>(await status()).expiresAt,{timeout:65000}).toBeGreaterThan(initial.expiresAt);
 expect((await long).stdout).toBe('renewed-ok');expect((await status()).port).toBe(initial.port);
 // Control disconnect must tear down its listener; restart uses same saved consent/grant, new loopback lease.
 await terminate(target);
 await expect.poll(async()=>(await status()).stage,{timeout:20000}).toBe('OFFLINE');
 await expect.poll(()=>reachable(initial.port),{timeout:5000}).toBe(false);await expect(local(id)).rejects.toThrow();
 target=await start(dir);await expect.poll(async()=>(await status()).stage,{timeout:30000}).toBe('READY');
 const reconnect=await status();expect(reconnect.hostPublicKey).not.toBe(initial.hostPublicKey);
 expect((await exec('ssh',await sshArgs(reconnect,key,'printf reconnect-ok'))).stdout).toBe('reconnect-ok');
 await expect.poll(async()=>(await status()).stage,{timeout:15000}).toBe('READY');
 // User-side revoke closes an active real SSH shell and prevents automated reissue while online.
 const active=spawn('ssh',await sshArgs(reconnect,key,'sleep 60'),{stdio:'ignore'});children.push(active);
 await expect.poll(async()=>(await status()).stage,{timeout:10000}).toBe('CONNECTED');
 await panel.getByRole('button',{name:'상시 SSH 철회'}).click();await expect.poll(async()=>(await status()).enabled).toBe(false);
 await expect.poll(()=>active.exitCode!==null||active.signalCode!==null,{timeout:10000}).toBe(true);
 expect(await reachable(reconnect.port)).toBe(false);await expect(local(id)).rejects.toThrow();
 await page.waitForTimeout(2500);expect((await status()).stage).toBe('OFF');
 // Owner can opt in again only with the same independently persisted installer permission.
 expect((await api(path(id),'PUT',{publicKey:pub,confirmed:true})).status()).toBe(200);
 await expect.poll(async()=>(await status()).stage,{timeout:30000}).toBe('READY');const localRevoked=await status();
 expect((await run(['--runner-standing-ssh-consent=revoke'],dir)).code).toBe(0);
 await expect.poll(async()=>(await status()).stage,{timeout:20000}).toBe('CONSENT_REQUIRED');
 await expect.poll(()=>reachable(localRevoked.port),{timeout:5000}).toBe(false);await expect(local(id)).rejects.toThrow();
 expect((await status(other)).enabled).toBe(false);
 // Renewing local consent after explicit withdrawal requires a fresh owner grant, even for the same key.
 expect((await run(['--runner-standing-ssh-consent=allow','--public-key-file='+key+'.pub'],dir,'ALLOW '+fp+'\n')).code).toBe(0);
 await expect.poll(async()=>(await status()).consentFingerprint,{timeout:20000}).toBe(fp);
 expect((await status()).stage).toBe('CONSENT_REQUIRED');await expect(local(id)).rejects.toThrow();
 await page.screenshot({path:home+'/standing-ssh-revoked.png'});
 }finally{for(const child of children.reverse())await terminate(child)}
});
