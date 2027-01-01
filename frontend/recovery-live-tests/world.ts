import {expect,test,type Locator,type Page} from '@playwright/test';
import {execFileSync,spawn,type ChildProcess} from 'node:child_process';
import {readFileSync} from 'node:fs';
import {cp,mkdir,open,readFile,readdir,realpath,writeFile} from 'node:fs/promises';
import https from 'node:https';
import net from 'node:net';

const root=process.env.SM_RECOVERY_HOME||'',java=process.env.SM_RECOVERY_JAVA||'';
const app=root+'/Server Manager.app',runnerPackage=root+'/runner-package';
/** Nothing outside this computer can be reached: every other address goes to a proxy that does not exist. */
const offline='-Xmx512m -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=9 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=9';
const trust=`-Djavax.net.ssl.trustStore=${root}/tls.p12 -Djavax.net.ssl.trustStorePassword=fixture-only-password`;
export const pause=(millis:number)=>new Promise(resolve=>setTimeout(resolve,millis));

/** The network between a client and the manager. It can refuse, cut, slow down or silently swallow connections. */
export class Gate {
 private server?:net.Server;private links=new Set<{client:net.Socket;manager:net.Socket;silent:boolean}>();
 bytesPerSecond=0;passed=0;opened=0;
 constructor(readonly port:number,private target:number){}
 async open(){
  const server=net.createServer(client=>{
   const link={client,manager:net.connect(this.target,'127.0.0.1'),silent:false};this.links.add(link);this.opened++;
   const end=()=>{if(link.silent)return;this.links.delete(link);link.client.destroy();link.manager.destroy();};
   for(const [from,to] of [[link.client,link.manager],[link.manager,link.client]]){
    from.on('error',end);from.on('close',end);
    from.on('data',chunk=>{
     if(link.silent)return;
     this.passed+=chunk.length;const ready=to.write(chunk);
     if(ready&&!this.bytesPerSecond)return;
     from.pause();const go=()=>{if(!link.silent)from.resume();};
     setTimeout(()=>to.writableNeedDrain?to.once('drain',go):go(),this.bytesPerSecond?chunk.length*1000/this.bytesPerSecond:0);
    });
   }
  });
  await new Promise<void>((resolve,reject)=>server.once('error',reject).listen(this.port,'127.0.0.1',resolve));this.server=server;
 }
 cut(){for(const link of this.links){link.silent=false;link.client.destroy();link.manager.destroy();}this.links.clear();}
 async refuse(){const server=this.server;this.server=undefined;const closed=new Promise<void>(resolve=>server?server.close(()=>resolve()):resolve());this.cut();await closed;}
 /** Connections that exist now stay open for both sides, but nothing passes any more. New ones work. */
 silence(){for(const link of this.links){link.silent=true;link.client.pause();link.manager.pause();}}
}
function varint(n:number){const bytes:number[]=[];do{let b=n&127;n>>>=7;if(n)b|=128;bytes.push(b);}while(n);return Buffer.from(bytes);}
/** Joins with the address of the server, as a game client does, and notes the last answer of the game. */
export class Player {
 last=0;closed=false;private socket:net.Socket;
 constructor(port:number,host:string){
  this.socket=net.connect(port,'127.0.0.1',()=>{const name=Buffer.from(host);const body=Buffer.concat([varint(0),varint(767),varint(name.length),name,Buffer.from([port>>8,port&255]),varint(2)]);this.socket.write(Buffer.concat([varint(body.length),body]));});
  this.socket.on('data',data=>{const ticks=data.toString().match(/tick \d+/g);if(ticks)this.last=Number(ticks.at(-1)!.slice(5));});
  this.socket.on('error',()=>{});this.socket.on('close',()=>{this.closed=true;});
 }
 leave(){this.socket.destroy();}
}
const alive=(pid:number)=>{try{process.kill(pid,0);return true;}catch{return false;}};
const childOf=(process?:ChildProcess)=>{try{return Number(execFileSync('/usr/bin/pgrep',['-P',String(process?.pid)]).toString().split('\n')[0]);}catch{return 0;}};

/** A manager, a computer with a runner and an existing server folder, started the way the installed programs start them. */
export class World {
 readonly home:string;readonly data:string;readonly runnerHome:string;folder='';
 readonly url:string;readonly browserGate:Gate;readonly runnerGate:Gate;
 private readonly port:number;private readonly sharedPort:number;private readonly gamePort:number;
 private manager?:ChildProcess;private runner?:ChildProcess;private players:Player[]=[];private ending=false;private off=false;
 id='';
 private constructor(readonly page:Page,number:number){
  this.home=`${root}/world-${number}`;this.data=this.home+'/manager/data';this.runnerHome=this.home+'/runner';
  this.port=Number(process.env.SM_RECOVERY_PORT)+number*4;this.browserGate=new Gate(this.port+1,this.port);this.runnerGate=new Gate(this.port+2,this.port);
  this.sharedPort=this.port+3;this.gamePort=this.port+17000;this.url=`https://localhost:${this.port+1}`;
 }
 static async use(page:Page,number:number,action:(world:World)=>Promise<void>){
  expect(root.startsWith('/tmp/servermanager-recovery.')).toBe(true);
  const world=new World(page,number);page.on('dialog',dialog=>dialog.accept());
  try{await world.prepare();await action(world);}
  catch(error){await page.screenshot({path:world.home+'/failure.png'}).catch(()=>{});throw error;}
  finally{await world.end();}
 }
 private async prepare(){
  await mkdir(this.home,{recursive:true});await this.browserGate.open();await this.runnerGate.open();
  await writeFile(this.home+'/test.properties',`spring.config.import=\nserver.address=127.0.0.1\nserver.port=${this.port}\nserver-manager.public-origin=${this.url}\nserver.ssl.enabled=true\nserver.ssl.key-store=file:${root}/tls.p12\nserver.ssl.key-store-password=fixture-only-password\nserver.ssl.key-store-type=PKCS12\nserver.servlet.session.cookie.name=SMSESSION\nserver.servlet.session.cookie.same-site=strict\nserver.error.include-message=never\nspring.task.scheduling.pool.size=3\n`);
  await this.startManager();
  const cdp=await this.page.context().newCDPSession(this.page);await cdp.send('WebAuthn.enable');
  await cdp.send('WebAuthn.addVirtualAuthenticator',{options:{protocol:'ctap2',transport:'internal',hasResidentKey:true,hasUserVerification:true,isUserVerified:true,automaticPresenceSimulation:true}});
  await this.page.goto(this.url);await this.page.getByLabel('등록 코드').fill((await readFile(this.data+'/security/setup-code.txt','utf8')).trim());
  await this.page.getByRole('button',{name:'패스키 등록',exact:true}).click();await expect(this.page.getByRole('button',{name:'내 계정',exact:true})).toBeVisible();
  await this.api('/admin/game-network','PUT',{revision:0,config:{enabled:true,port:this.sharedPort,baseDomain:'server.example.com',targetHost:'gateway.example.com',defaultInstanceId:null,defaultHostname:'',labels:{},cloudflareEnabled:false,zoneId:''}});
  this.id=await this.createServer('알파',this.gamePort);
  await this.api(`/instances/${this.id}/game-domain`,'PUT',{label:'alpha'});
 }
 // ---- What the owner does on the page
 async createServer(name:string,port:number){
  await this.page.getByRole('button',{name:'서버 만들기',exact:true}).first().click();const dialog=this.page.getByRole('dialog',{name:'새로운 서버 만들기'});
  await dialog.getByLabel('서버 이름').fill(name);await dialog.getByLabel('서버 종류').selectOption('Vanilla');
  // The lists of versions come from the internet, so the page falls back to typing them.
  const version=dialog.getByLabel('Vanilla 버전 직접 입력');await expect(version).toBeEnabled();await expect(dialog.locator('input[aria-label="Minecraft 버전"]')).toHaveValue('1.21.1');
  await version.fill('1.21.1');await dialog.getByLabel('내부 게임 포트').fill(String(port));await dialog.getByLabel('최대 메모리 (MiB)').fill('512');
  await dialog.getByRole('button',{name:'서버 만들기',exact:true}).click();await expect(dialog).toHaveCount(0);
  await expect(this.page.getByRole('heading',{level:1,name})).toBeVisible();
  return (await this.api('/instances')).find((row:any)=>row.config.name===name).config.id as string;
 }
 async open(server:string,tab='콘솔'){await this.page.getByRole('navigation').getByRole('button',{name:server}).click();await this.page.locator('.tabs').getByRole('button',{name:tab}).click();}
 get status():Locator{return this.page.locator('h1 .status');}
 async signIn(){await this.page.getByRole('button',{name:'패스키로 로그인'}).click({timeout:60000});await expect(this.page.getByRole('button',{name:'내 계정',exact:true})).toBeVisible();}
 /** The last numbered line of the game that the console shows. */
 async shownTick(){return Number((await this.page.getByTestId('log-viewport').innerText()).match(/tick \d+/g)?.at(-1)?.slice(5)||0);}
 async command(text:string){await this.page.getByLabel('콘솔 명령').fill(text);await this.page.getByRole('button',{name:'보내기 ↵'}).click();}
 // ---- The computer that runs the game
 /** Registers this computer with a code from the page and connects an existing folder. [prepare] runs before the runner starts for the first time. */
 async addRunner(prepare:()=>Promise<void>=async()=>{}){
  await this.page.getByRole('button',{name:'실행기·네트워크'}).click();await this.page.getByLabel('새 실행기 이름').fill('시험 실행기');
  await this.page.getByRole('button',{name:'패스키로 실행기 등록 코드 발급'}).click();
  const code=await this.page.getByLabel('한 번만 표시되는 등록 코드').inputValue();
  const pairing=spawn(java,['-jar',runnerPackage+'/server-manager.jar','--runner-pair',`--manager-url=https://localhost:${this.runnerGate.port}`],{env:this.runnerEnvironment(),stdio:['pipe','ignore','pipe']});
  let message='';pairing.stderr!.on('data',data=>message+=data);pairing.stdin!.end(code+'\n');
  expect(await new Promise(resolve=>pairing.once('exit',resolve)),message).toBe(0);
  await mkdir(this.home+'/old server/world',{recursive:true});this.folder=await realpath(this.home+'/old server');
  await cp(root+'/stand-in.jar',this.folder+'/stand-in.jar');await writeFile(this.folder+'/server.properties',`server-ip=127.0.0.1\nserver-port=${this.gamePort}\nlevel-name=world\n`);await writeFile(this.folder+'/eula.txt','eula=true\n');
  await writeFile(this.folder+'/world/level.dat','0');await writeFile(this.folder+'/world/region.bin',Buffer.alloc(24*1024*1024,this.port));
  const profile=`${this.runnerHome}/instances/${this.id}`;await mkdir(profile,{recursive:true});
  await writeFile(profile+'/server-folder.properties',`path=${this.folder}\ninitial=true\njar=stand-in.jar\nrequiredJava=21\n`);
  await prepare();await this.startRunner();
  await expect(this.page.getByText(/^시험 실행기 · .* · 온라인$/)).toBeVisible({timeout:60000});await this.page.getByLabel('시험 실행기 · 알파 사용 허용').click();await expect(this.page.getByLabel('시험 실행기 · 알파 사용 허용')).toBeChecked();
  await this.open('알파','파일 관리자');
  const place=this.page.getByRole('combobox',{name:'실행 위치'}),choice=place.locator('option',{hasText:'시험 실행기'});
  await expect(choice).toBeEnabled({timeout:30000});await place.selectOption((await choice.getAttribute('value'))!);
  await expect(this.page.getByText('실행기를 배정했습니다.',{exact:false})).toBeVisible();
  // The page now shows the folder of that computer instead of the new server's empty one.
  await expect(this.page.getByRole('button',{name:'stand-in.jar',exact:true})).toBeVisible();
 }
 async importFolder(during:()=>Promise<void>=async()=>{}){
  await this.page.getByRole('button',{name:'실행기의 기존 폴더 가져오기'}).click();await during();
  await expect(this.page.getByText('가져오기 완료',{exact:true})).toBeVisible({timeout:90000});
  await expect(this.page.getByRole('button',{name:'stand-in.jar',exact:true})).toBeVisible();
 }
 async startGame(){
  await this.open('알파');await this.page.getByRole('button',{name:'시작',exact:true}).click();await expect(this.status).toHaveText('실행 중',{timeout:60000});
  await expect.poll(()=>this.shownTick()).toBeGreaterThan(0);
 }
 /** Everything up to a running game, for tests about what happens afterwards. */
 async playing(){await this.addRunner();await this.importFolder();await this.startGame();}
 async state():Promise<{state:string;pid:number|null}>{return (await this.api('/instances')).find((row:any)=>row.config.id===this.id);}
 join(){const player=new Player(this.sharedPort,'alpha.server.example.com');this.players.push(player);return player;}
 /** The copy of the world that the manager keeps. It arrives in the background once the server counts as stopped. */
 async copied(){const last=await readFile(this.folder+'/world/level.dat','utf8');await expect.poll(()=>readFile(`${this.data}/${this.id}/server/world/level.dat`,'utf8'),{timeout:60000}).toBe(last);return Number(last);}
 /** Gaps in the numbered lines of the game in the console file of the runner. A runner that was killed may write its last second again, but never skip a line. */
 lineErrors(kills=0){
  const ticks=(readFileSync(`${this.runnerHome}/instances/${this.id}/live.log`,'utf8').match(/tick \d+/g)||[]).map(line=>Number(line.slice(5)));
  expect(ticks.length).toBeGreaterThan(0);
  return ticks.flatMap((tick,index)=>{const before=ticks[index-1]??0;return tick===before+1||tick<=before&&before-tick<40&&kills-->0?[]:[`${before} -> ${tick}`];}).slice(0,5);
 }
 // ---- Processes
 async startManager(){
  const environment:NodeJS.ProcessEnv={...process.env,SERVER_MANAGER_APP_PATH:app,SERVER_MANAGER_HOME:this.home+'/manager',JAVA_TOOL_OPTIONS:offline};delete environment.SERVER_MANAGER_DATA;
  this.manager=await this.launch([app+'/Contents/Resources/bootstrap.jar','--service',`--spring.config.location=file:${this.home}/test.properties`],environment,'manager-supervisor.log');
  await this.managerAnswers();
 }
 async managerAnswers(){
  await expect.poll(()=>new Promise(resolve=>{const request=https.get({host:'localhost',port:this.port,path:'/api/auth/session',rejectUnauthorized:false},answer=>{answer.resume();resolve(answer.statusCode);});request.on('error',()=>resolve(0));}),{timeout:90000}).toBe(200);
 }
 /** Like the installed LaunchAgent, whose KeepAlive starts the supervisor again whenever it ends. */
 async startRunner(){
  this.runner=await this.launch([runnerPackage+'/runner-bootstrap.jar'],this.runnerEnvironment(),'runner-supervisor.log');
  this.runner.once('exit',()=>{if(!this.ending&&!this.off)void this.startRunner();});
 }
 /** The computer with the runner loses its power: nothing there can note, save or report anything any more. Then it is switched on again. */
 async powerOff(meanwhile:()=>Promise<void>=async()=>{}){
  const host=JSON.parse(readFileSync(this.runnerHome+'/host/endpoint.json','utf8')).pid as number,game=(await this.state()).pid!;
  this.off=true;const ended=new Promise(resolve=>this.runner!.once('exit',resolve));
  execFileSync('/bin/kill',['-KILL',...[this.runner!.pid!,host,this.runnerPid,game].map(String)]);await ended;
  await expect.poll(()=>alive(game)).toBe(false);await meanwhile();
  this.off=false;await this.startRunner();return game;
 }
 /** The runner stands still when the start is pressed and loses its power before it has read the request. Nothing of it is noted there. */
 async powerOffBeforeStart(){
  const host=JSON.parse(readFileSync(this.runnerHome+'/host/endpoint.json','utf8')).pid as number,layer=this.runnerPid;
  execFileSync('/bin/kill',['-STOP',String(layer)]);
  await this.page.getByRole('button',{name:'시작',exact:true}).click();await expect.poll(async()=>(await this.state()).state).toBe('TRANSFERRING');
  this.off=true;const ended=new Promise(resolve=>this.runner!.once('exit',resolve));
  execFileSync('/bin/kill',['-KILL',...[this.runner!.pid!,host,layer].map(String)]);await ended;this.off=false;await this.startRunner();
 }
 get managerPid(){return childOf(this.manager);}
 get runnerPid(){return childOf(this.runner);}
 async stopManager(){await this.stop(this.manager);}
 private runnerEnvironment():NodeJS.ProcessEnv{return {...process.env,RUNNER_PACKAGE_HOME:runnerPackage,SERVER_MANAGER_RUNNER_HOME:this.runnerHome,JAVA_TOOL_OPTIONS:offline+' '+trust};}
 private async launch(args:string[],env:NodeJS.ProcessEnv,log:string){const file=await open(this.home+'/'+log,'a');try{return spawn(java,['-jar',...args],{env,stdio:['ignore',file.fd,file.fd]});}finally{await file.close();}}
 private async stop(process?:ChildProcess){
  if(!process||process.exitCode!==null||process.signalCode!==null)return;
  const ended=new Promise(resolve=>process.once('exit',resolve));process.kill('SIGTERM');await Promise.race([ended,pause(40000).then(()=>process.kill('SIGKILL'))]);
 }
 private async end(){
  this.ending=true;this.players.forEach(player=>player.leave());
  const game=await this.state().then(row=>row.pid).catch(()=>null);
  await Promise.all([this.stop(this.runner),this.stop(this.manager)]);
  if(game&&alive(game))process.kill(game,'SIGTERM');
  await this.browserGate.refuse();await this.runnerGate.refuse();
 }
 async api(path:string,method='GET',data?:unknown){
  const csrf=(await (await this.page.request.get(this.url+'/api/auth/session')).json()).csrf;
  const answer=await this.page.request.fetch(this.url+'/api'+path,{method,data,headers:{'X-CSRF-TOKEN':csrf}});
  expect(answer.status(),`${method} ${path}: ${await answer.text()}`).toBeLessThan(300);return answer.headers()['content-type']?.includes('json')?answer.json():null;
 }
 async updateFolders(){return (await readdir(this.runnerHome+'/updates',{withFileTypes:true})).filter(entry=>entry.isDirectory()).map(entry=>entry.name).sort();}
}
export const step=test.step;
