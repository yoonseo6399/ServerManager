import {test,expect} from '@playwright/test';
import {readFile} from 'node:fs/promises';
import {spawn} from 'node:child_process';

const home=process.env.SM_AGENT_E2E_HOME||'';
const java=process.env.SM_AGENT_E2E_JAVA||'',jar=process.env.SM_AGENT_E2E_JAR||'';
const origin='https://localhost:'+(process.env.SM_AGENT_E2E_PORT||'8797');
const repo=new URL('../..',import.meta.url).pathname;

function smAgentStdin(args:string[],token:string):Promise<{exit:number;json:any}>{
 return new Promise((resolve,reject)=>{
  const env={...process.env as Record<string,string>,SM_AGENT_URL:origin,SM_AGENT_JAR:jar,JAVA:java,JAVA_TOOL_OPTIONS:`-Djavax.net.ssl.trustStore=${home}/tls.p12 -Djavax.net.ssl.trustStorePassword=fixture-only-password`};
  delete (env as any).SM_AGENT_TOKEN_FILE;
  const p=spawn(repo+'scripts/sm-agent',['--token-stdin',...args],{env,stdio:['pipe','pipe','ignore']});let out='';
  p.stdout!.on('data',d=>out+=d);p.stdin!.end(token+'\n');p.once('error',reject);p.once('exit',c=>resolve({exit:c??-1,json:JSON.parse(out.trim())}));
 });
}

/** No page.route anywhere: the 428 comes from the server's own 5-minute passkey freshness rule. */
test('issuing after the passkey window expires triggers a real 428, a real passkey re-assertion and the retried issue',async({page,context})=>{
 expect(home.startsWith('/tmp/servermanager-agent-cli.')).toBe(true);
 const cdp=await context.newCDPSession(page);await cdp.send('WebAuthn.enable');
 const {authenticatorId}=await cdp.send('WebAuthn.addVirtualAuthenticator',{options:{protocol:'ctap2',transport:'internal',hasResidentKey:true,hasUserVerification:true,isUserVerified:true,automaticPresenceSimulation:true}});
 await page.goto('/');await page.getByLabel('등록 코드').fill((await readFile(home+'/profiles/security/setup-code.txt','utf8')).trim());
 await page.getByRole('button',{name:'패스키 등록',exact:true}).click();await expect(page.getByRole('button',{name:'내 계정',exact:true})).toBeVisible();
 const registeredAt=Date.now();
 const csrf=(await (await page.request.get('/api/auth/session')).json()).csrf;
 const created=await page.request.post('/api/instances',{data:{name:'Reauth server',loader:'Vanilla',minecraft:'1.21.1',loaderVersion:'1.21.1',port:25811,memoryMb:1024,javaPath:java},headers:{'X-CSRF-TOKEN':csrf}});
 expect(created.ok()).toBe(true);const instance=(await created.json()).config.id;
 const signBefore=(await cdp.send('WebAuthn.getCredentials',{authenticatorId})).credentials[0].signCount;

 // Wait past the server's 5-minute window (bounded: 5 min 15 s after registration). Nothing re-verifies meanwhile.
 const wait=registeredAt+5*60_000+15_000-Date.now();if(wait>0)await page.waitForTimeout(wait);
 const body={name:'direct-probe',ttlMinutes:15,scopes:['instances:read'],instanceIds:[instance],runnerIds:[]};
 const direct=await page.request.post('/api/admin/agent-credentials',{data:body,headers:{'X-CSRF-TOKEN':(await (await page.request.get('/api/auth/session')).json()).csrf}});
 expect(direct.status(),'server itself must demand a fresh passkey').toBe(428);

 const events:string[]=[];
 page.on('response',r=>{const u=new URL(r.url()).pathname;if(u==='/api/admin/agent-credentials'&&r.request().method()==='POST'||u.startsWith('/api/auth/login/'))events.push(`${r.request().method()} ${u} ${r.status()}`);});
 let reauthBody:any=null;page.on('request',r=>{if(r.url().endsWith('/api/auth/login/options'))reauthBody=r.postDataJSON();});
 await page.reload();await page.getByRole('button',{name:'AI 비서·에이전트'}).click();
 const panel=page.getByTestId('agent-cli-settings');
 await panel.getByLabel('자격 증명 이름').fill('real-reauth');
 await panel.getByRole('checkbox',{name:'서버 Reauth server'}).check();
 await panel.getByRole('button',{name:'패스키 확인 후 발급'}).click();
 const box=panel.getByLabel('한 번만 표시되는 토큰');await expect(box).toBeVisible({timeout:30000});
 const token=await box.inputValue();
 console.log('observed sequence: '+events.join(' -> '));
 const i428=events.indexOf('POST /api/admin/agent-credentials 428'),iFinish=events.indexOf('POST /api/auth/login/finish 200');
 expect(i428).toBeGreaterThanOrEqual(0);expect(iFinish).toBeGreaterThan(i428);
 expect(events.slice(iFinish).filter(e=>e==='POST /api/admin/agent-credentials 200')).toHaveLength(1);
 expect(reauthBody).toEqual({reauthenticate:true});
 const signAfter=(await cdp.send('WebAuthn.getCredentials',{authenticatorId})).credentials[0].signCount;
 expect(signAfter,'the virtual passkey must have signed a new assertion').toBeGreaterThan(signBefore);
 await panel.getByRole('button',{name:'저장했습니다 · 닫기'}).click();

 const who=await smAgentStdin(['whoami'],token);expect(who.exit).toBe(0);expect(who.json.data.name).toBe('real-reauth');
 page.on('dialog',d=>d.accept());await page.getByRole('button',{name:'real-reauth 폐기'}).click();
 await expect(page.getByTestId('agent-credential-real-reauth')).toContainText('폐기');
 expect((await smAgentStdin(['whoami'],token)).exit).toBe(3);
 const audit=await readFile(home+'/profiles/security/audit.jsonl','utf8');expect(audit).not.toContain(token.split('.')[2]);
 expect(audit).toMatch(/"action":"POST \/api\/admin\/agent-credentials","status":428/);
});
