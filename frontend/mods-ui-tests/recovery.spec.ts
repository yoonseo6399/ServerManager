import {test,expect,type Page} from '@playwright/test';
import {randomUUID} from 'node:crypto';
import {fallback} from '../test-fallback';
/** An answer the manager refuses with. */
class Refused{constructor(public status:number,public message:string){}}
type Cut={method:string;path:RegExp;left:number;arrives:boolean};
type Answer=(method:string,path:string,url:URL,data:()=>any)=>unknown;
const server=(id:string,name:string,more={})=>({config:{id,name,loader:'Fabric',loaderVersion:'0.19.5',minecraft:'1.21.1',port:25565,memoryMb:1024,javaPath:'java',runnerId:null},state:'STOPPED',directory:'/fixture/'+id,...more});
const line=(no:number)=>({no,kind:'output',text:`[12:00:00] [Server thread/INFO]: line ${no}`});
const part=(total:number,url:URL)=>{const from=Number(url.searchParams.get('from')),limit=Number(url.searchParams.get('limit'));const lines=Array.from({length:Math.max(0,Math.min(limit,total-from+1))},(_,i)=>line(from+i));return {lines,total,first:from,last:from+lines.length-1,next:from+lines.length<=total?from+lines.length:null};};
/** A manager whose connection can be cut: before a request arrives, or after it was carried out and only the answer is lost. */
async function manager(page:Page,answer:Answer=()=>undefined){
 const cuts:Cut[]=[],arrived:string[]=[];
 await page.route('**/api/**',async route=>{
  const url=new URL(route.request().url()),path=url.pathname.slice(4),method=route.request().method();
  const cut=cuts.find(c=>c.left>0&&c.method===method&&c.path.test(path+url.search));if(cut)cut.left--;
  if(cut&&!cut.arrives){await route.abort('connectionrefused');return;}
  arrived.push(method+' '+path+url.search);
  let body=answer(method,path,url,()=>route.request().postDataJSON());
  if(body===undefined){
   if(path==='/auth/session')body={appVersion:'fixture',user:{id:'owner',name:'Owner',owner:true,permissions:{}},csrf:'test',origin:url.origin,publicOrigin:'',setupRequired:false};
   else if(path==='/instances')body=[server('a','서버A')];
   else if(path==='/memory')body={totalMb:16000,freeMb:8000,reservedMb:1600,maxHeapMb:14400,committedHeapMb:0,startableHeapMb:14400};
   else if(path==='/game-addresses')body={enabled:false};
   else if(path==='/health')body={javaPath:'java'};
   else if(path.startsWith('/log-filters/'))body={revision:0,config:{enabled:false,rules:{keywords:[],mods:[],onlyDebug:false},presets:[],activeId:null}};
   else if(path.endsWith('/log-window'))body=part(3,url);
   else if(path==='/runners'||path==='/auth/credentials'||path==='/admin/audit')body=[];
   else body=fallback(path);
  }
  if(cut){await route.abort('connectionreset');return;}
  if(body instanceof Refused){await route.fulfill({status:body.status,json:{message:body.message}});return;}
  await route.fulfill({json:body});
 });
 return {arrived,count:(request:string)=>arrived.filter(v=>v===request).length,cut:(method:string,path:RegExp,times=1,arrives=false)=>{const c={method,path,left:times,arrives};cuts.push(c);return c;}};
}
const alert=(page:Page,text:string|RegExp)=>page.getByRole('alert').filter({hasText:text});
const LOST=/Failed to fetch/;
const row=(page:Page,no:number)=>page.locator(`[data-event-seq="${no}"]`);
const scrollTo=(page:Page,no:number)=>page.getByTestId('log-viewport').evaluate((v,top)=>{v.scrollTop=top;},(no-1)*28);

test.describe('logs',()=>{
 const file:Answer=(_,path,url)=>path.endsWith('/log-files')?[{path:'server/logs/old.log',name:'old.log',size:9000,compressed:false}]:path.endsWith('/log-window')?part(url.searchParams.get('path')==='live.log'?1000:2000,url):undefined;
 test('the raw view of a file opens and goes on after failed requests',async({page})=>{
  const m=await manager(page,file);await page.goto('/');await page.getByRole('button',{name:'원문 줄 보기'}).click();
  await expect(row(page,1000)).toContainText('line 1000');
  m.cut('GET',/log-window\?path=server.*from=1&/,2);await page.getByLabel('로그 파일',{exact:true}).selectOption('server/logs/old.log');
  await expect(alert(page,LOST)).toBeVisible();await expect(row(page,1)).toContainText('line 1',{timeout:8000});await expect(alert(page,LOST)).toHaveCount(0);
  m.cut('GET',/log-window\?path=server.*from=601&/,1);await scrollTo(page,700);
  await expect(alert(page,LOST)).toBeVisible();await expect(row(page,700)).toContainText('line 700',{timeout:8000});await expect(alert(page,LOST)).toHaveCount(0);
 });
 test('the raw console opens after its first request failed',async({page})=>{
  const m=await manager(page,file);await page.goto('/');await expect(row(page,1000)).toBeVisible();
  const cut=m.cut('GET',/log-window/,1);await page.getByRole('button',{name:'원문 줄 보기'}).click();
  await expect(row(page,1000)).toContainText('line 1000',{timeout:8000});expect(cut.left).toBe(0);await expect(alert(page,LOST)).toHaveCount(0);
 });
 test('the raw console shows every line above the ones it opened with',async({page})=>{
  await manager(page,file);await page.goto('/');await page.getByRole('button',{name:'원문 줄 보기'}).click();await expect(row(page,1000)).toContainText('line 1000');
  // It opens with the lines 701-1000. They begin in the middle of the part 601-900.
  await scrollTo(page,650);await expect(row(page,650)).toContainText('line 650');await scrollTo(page,602);await expect(row(page,602)).toContainText('line 602');
 });
 test('the raw console opens at its end with the filter every account starts with',async({page})=>{
  const m=await manager(page,(method,path,url)=>path.startsWith('/log-filters/')?{revision:0,config:{enabled:true,rules:{keywords:[],mods:[],onlyDebug:true},presets:[],activeId:null}}:file(method,path,url,()=>null));
  await page.goto('/');await page.getByRole('button',{name:'원문 줄 보기'}).click();await expect(row(page,1000)).toContainText('line 1000');
  await expect(page.getByTestId('log-count')).toContainText('현재 1,000줄');expect(m.count('GET /instances/a/log-window?path=live.log&from=1&limit=300')).toBe(0);
 });
 test('a failed live update is reported and forgotten when the next one arrives',async({page})=>{
  const m=await manager(page,file);await page.goto('/');await page.getByRole('button',{name:'원문 줄 보기'}).click();await expect(row(page,1000)).toBeVisible();
  m.cut('GET',/log-window/,2);await expect(alert(page,LOST)).toBeVisible();await expect(alert(page,LOST)).toHaveCount(0,{timeout:8000});
 });
 test('the grouped view of a file opens after its first request failed',async({page})=>{
  const m=await manager(page,file);await page.goto('/');await expect(page.getByTestId('log-count')).toContainText('전체 1,000줄');
  m.cut('GET',/log-window\?path=server/,1);await page.getByLabel('로그 파일',{exact:true}).selectOption('server/logs/old.log');
  await expect(row(page,1)).toContainText('line 1',{timeout:8000});await expect(alert(page,LOST)).toHaveCount(0);
 });
 test('a search goes on after failed requests',async({page})=>{
  let polls=0;const id=randomUUID(),view=(state:string,scanned:number)=>({id,state,scanned,bytes:scanned,totalBytes:2000,matches:1,retained:1,offset:0,next:null,rows:[line(7)]});
  const m=await manager(page,(method,path,url)=>path.endsWith('/log-search')&&method==='POST'?view('SCANNING',1):path.includes('/log-search/')?(method==='DELETE'?{}:view(++polls<3?'SCANNING':'COMPLETE',polls<3?500:2000)):file(method,path,url,()=>null));
  await page.goto('/');await expect(row(page,1000)).toBeVisible();const start=m.cut('POST',/log-search$/,1);const poll=m.cut('GET',/log-search\//,1);
  await page.getByLabel('블록 검색').fill('line 7');
  await expect(page.getByTestId('log-search-progress')).toContainText('파일 전체 검색 완료 · 2,000줄 확인',{timeout:12000});expect([start.left,poll.left]).toEqual([0,0]);await expect(alert(page,LOST)).toHaveCount(0);
 });
 test('logs are shown when the parser file cannot be loaded',async({page})=>{
  await page.route('**/logParser.worker**',route=>route.abort());await manager(page,file);await page.goto('/');
  await expect(row(page,1000)).toContainText('line 1000');await page.getByRole('button',{name:'원문 줄 보기'}).click();await expect(row(page,1000)).toContainText('line 1000');await expect(page.getByRole('alert')).toHaveCount(0);
 });
});

test.describe('transfers',()=>{
 function uploads(){
  const jobs=new Map<string,any>(),offsets:number[]=[];
  const answer:Answer=(method,path,url,data)=>{
   if(!path.includes('/file-uploads'))return undefined;const [token,step]=path.split('/file-uploads')[1].split('/').filter(Boolean),s=jobs.get(token);
   if(!token&&method==='GET')return [...jobs.values()];
   if(!token){const created={token:randomUUID(),instanceId:'a',phase:'RECEIVING',received:0,transferred:0,message:'파일을 받는 중',chunkSize:1048576,cancellable:true,revision:1,...data()};jobs.set(created.token,created);return created;}
   if(step==='content'){const offset=Number(url.searchParams.get('offset'));if(offset!==s.received)return new Refused(409,'업로드 위치가 달라졌습니다. 현재 상태를 확인하세요');offsets.push(offset);s.received=Math.min(s.size,offset+s.chunkSize);s.revision++;return s;}
   if(step==='complete'){if(s.phase==='RECEIVING')Object.assign(s,{phase:'COMPLETE',transferred:s.size,message:'업로드 완료',cancellable:false,revision:s.revision+1});return s;}
   if(step==='cancel'){Object.assign(s,{phase:'CANCELLED',message:'업로드 취소됨',cancellable:false,revision:s.revision+1});return s;}
   return s;
  };
  return {jobs,offsets,answer};
 }
 const choose=async(page:Page)=>{await page.goto('/');await page.getByRole('button',{name:'파일 관리자',exact:true}).click();await expect(page.getByLabel('파일 목록 새로고침')).toBeEnabled();await page.getByLabel('업로드할 파일',{exact:true}).setInputFiles({name:'mod.jar',mimeType:'application/java-archive',buffer:Buffer.alloc(2500000,1)});};
 test('an upload goes on after an interruption and sends nothing twice',async({page})=>{
  const u=uploads(),m=await manager(page,u.answer);
  const cuts=[m.cut('POST',/file-uploads$/,1,true),m.cut('PUT',/offset=0$/,1),m.cut('PUT',/offset=1048576$/,1,true),m.cut('POST',/complete$/,1,true)];await choose(page);
  await expect(page.locator('.managed-upload')).toContainText('업로드 완료',{timeout:20000});await expect(page.locator('.managed-upload')).toHaveCount(1);
  expect(u.jobs.size).toBe(1);expect(u.offsets).toEqual([0,1048576,2097152]);expect(cuts.map(c=>c.left)).toEqual([0,0,0,0]);
 });
 test('an upload that waits for the connection can be cancelled',async({page})=>{
  const u=uploads(),m=await manager(page,u.answer);m.cut('PUT',/offset=1048576$/,99);await choose(page);
  const card=page.locator('.managed-upload');await expect(card).toContainText('41%');await card.getByRole('button',{name:'취소',exact:true}).click();await expect(card).toContainText('업로드 취소됨');
  await expect(page.getByText(/mod\.jar: 업로드가 취소되었습니다/)).toBeVisible({timeout:8000});expect(u.offsets).toEqual([0]);
 });
 test('a folder ZIP is delivered after an interruption while it is made',async({page})=>{
  let polls=0;const status=(more:object)=>({token:'zip',phase:'WORKING',message:'압축 중',files:2,completed:1,bytes:1048576,totalBytes:2097152,zipBytes:10,downloadedBytes:0,downloadState:'WAITING',...more});
  const m=await manager(page,(method,path)=>path.endsWith('/files')?[{name:'world',path:'world',directory:true,size:0}]:path.endsWith('/folder-downloads')?status({}):path.endsWith('/folder-downloads/zip')?(++polls<2?status({}):status({phase:'READY',completed:2,downloadState:polls<4?'SENDING':'COMPLETE',downloadedBytes:10})):undefined);
  await page.goto('/');await page.getByRole('button',{name:'파일 관리자',exact:true}).click();const cut=m.cut('GET',/folder-downloads\/zip$/,2);
  await page.getByRole('button',{name:'world ZIP 다운로드',exact:true}).click();const card=page.locator('.upload-progress').filter({hasText:'world'});
  await expect(card).toContainText('ZIP 전송 완료',{timeout:15000});await expect(card).not.toHaveClass(/failed/);expect(cut.left).toBe(0);
 });
});

test.describe('pages',()=>{
 test('the page opens by itself when the manager answers again',async({page})=>{
  const m=await manager(page);m.cut('GET',/^\/auth\/session/,2);await page.goto('/');await expect(alert(page,LOST)).toBeVisible();await expect(page.locator('.title-row h1')).toContainText('서버A',{timeout:10000});
 });
 test('problems the manager reports after a restart are shown without reloading the page',async({page})=>{
  let damaged={};const m=await manager(page,(_,path)=>path==='/health'?{javaPath:'java',damagedSettings:damaged}:undefined);await page.goto('/');await expect(page.locator('.title-row h1')).toContainText('서버A');await expect.poll(()=>m.count('GET /health')).toBe(1);
  damaged={'security/discord/settings.json':'Discord 봇'};m.cut('GET',/^\/instances$/,1);await expect(alert(page,'Discord 봇: security/discord/settings.json')).toBeVisible({timeout:8000});await expect(alert(page,'서버 상태를 갱신하지 못했습니다')).toHaveCount(0);
 });
 test('one unexpected answer does not empty the whole page',async({page})=>{
  let broken=true;await manager(page,(_,path)=>path.endsWith('/file-uploads')?(broken?[{token:'x'}]:[]):undefined);await page.goto('/');
  await expect(alert(page,'파일 전송 화면을 표시하지 못했습니다')).toBeVisible();await expect(page.locator('.title-row h1')).toContainText('서버A');
  broken=false;await page.getByRole('button',{name:'다시 표시'}).click();await expect(alert(page,'파일 전송')).toHaveCount(0);await expect(page.locator('.title-row h1')).toContainText('서버A');
 });
 test('Back to a deleted server does not open its folder in another one',async({page})=>{
  let list=[server('a','서버A'),server('b','서버B')];await manager(page,(_,path,url)=>path==='/instances'?list:path.endsWith('/files')?(url.searchParams.get('path')?[]:[{name:'config',path:'config',directory:true,size:0}]):undefined);await page.goto('/');
  const title=page.locator('.title-row h1'),tab=(name:string)=>page.locator('.tabs').getByRole('button',{name});await expect(title).toContainText('서버A');
  await page.locator('aside nav button').filter({hasText:'서버B'}).click();await expect(title).toContainText('서버B');await tab('파일 관리자').click();await page.locator('.file-name').filter({hasText:'config'}).click();await expect(page.locator('.breadcrumb')).toContainText('config');
  await page.locator('aside nav button').filter({hasText:'서버A'}).click();await expect(title).toContainText('서버A');list=[server('a','서버A')];await expect(page.locator('aside nav button')).toHaveCount(1,{timeout:8000});
  await page.goBack();await page.waitForTimeout(300);await expect(title).toContainText('서버A');await expect(page.locator('.breadcrumb')).not.toContainText('config');
 });
 test('Back goes on working after it met a deleted server',async({page})=>{
  let list=[server('a','서버A'),server('b','서버B')];await manager(page,(_,path)=>path==='/instances'?list:undefined);await page.goto('/');
  const title=page.locator('.title-row h1'),tab=(name:string)=>page.locator('.tabs').getByRole('button',{name});await expect(title).toContainText('서버A');
  await page.locator('aside nav button').filter({hasText:'서버B'}).click();await expect(title).toContainText('서버B');await page.waitForTimeout(100);await page.locator('aside nav button').filter({hasText:'서버A'}).click();await expect(title).toContainText('서버A');
  list=[server('a','서버A')];await expect(page.locator('aside nav button')).toHaveCount(1,{timeout:8000});await page.goBack();await page.waitForTimeout(300);await expect(title).toContainText('서버A');
  await tab('파일 관리자').click();await expect(page.locator('.files-panel')).toBeVisible();await page.waitForTimeout(100);await tab('서버 설정').click();await expect(page.getByRole('heading',{name:'서버 설정',exact:true})).toBeVisible();await page.waitForTimeout(100);
  await page.goBack();await expect(page.locator('.files-panel')).toBeVisible();await page.goBack();await expect(page.locator('.console-panel')).toBeVisible();
 });
 test('the mod list is made after the first request failed',async({page})=>{
  let made=false;const m=await manager(page,(method,path)=>{if(path.endsWith('/mods/refresh')){made=true;return {};}if(path.endsWith('/mods'))return {inventoryRevision:made?'r1':null,inventory:made?{revision:'r1',mods:[],warnings:[],dependencyFiles:[],dependencyReasons:{}}:null,job:null,diagnostic:null,next:null,active:false};return undefined;});
  await page.goto('/');m.cut('GET',/\/mods$/,1);await page.getByRole('button',{name:'모드 · 문제 찾기'}).click();await expect(alert(page,LOST)).toBeVisible();
  await expect.poll(()=>m.count('POST /instances/a/mods/refresh'),{timeout:8000}).toBe(1);await expect(alert(page,LOST)).toHaveCount(0);
 });
});

test.describe('settings',()=>{
 const system:Answer=(method,path)=>path==='/admin/storage'?{supported:true,path:'/fixture/profile',pending:null}:path==='/admin/updates'?(method==='PUT'?new Refused(400,'저장하지 못했습니다'):{supported:true,current:'fixture',enabled:true,message:'확인 대기'}):path==='/admin/service-restart'?{supported:true,bootId:'one',canRestart:true,stage:'IDLE',message:'재시작할 수 있습니다'}:path==='/admin/system-logs'?{events:[],nextCursor:0,oldestCursor:0,reset:false,sessionId:'a'}:undefined;
 test('system settings unlock after a failed first request; later failures disappear and refused changes stay',async({page})=>{
  const m=await manager(page,system);m.cut('GET',/storage$/,1);await page.goto('/#system');const path=page.getByLabel('프로필 폴더 절대 경로',{exact:true});
  await expect(alert(page,LOST).first()).toBeVisible();await expect(path).toHaveValue('/fixture/profile',{timeout:8000});await expect(path).toBeEnabled();await expect(alert(page,LOST)).toHaveCount(0,{timeout:8000});
  m.cut('GET',/updates$/,1);m.cut('GET',/service-restart$/,1);await expect(alert(page,LOST).first()).toBeVisible();await expect(alert(page,LOST)).toHaveCount(0,{timeout:8000});
  await page.getByLabel('자동 업데이트',{exact:true}).click();await expect(alert(page,'저장하지 못했습니다').first()).toBeVisible();await page.waitForTimeout(4500);await expect(alert(page,'저장하지 못했습니다').first()).toBeVisible();
 });
 test('address and relay settings unlock after a failed first request',async({page})=>{
  const game={relayRunnerId:null,enabled:true,port:6399,sableUdpEnabled:false,baseDomain:'example.com',targetHost:'',defaultInstanceId:null,defaultHostname:'',labels:{},cloudflareEnabled:false,zoneId:''};
  const relay={enabled:false,relayRunnerId:null,candidateRunnerId:null,securePort:6400,agentHost:'',publicHost:'',graceSeconds:600,retiring:{},relayHosts:{}};
  const m=await manager(page,(_,path)=>path==='/admin/game-network'?{settings:{config:game,revision:1,tokenConfigured:false},dnsMessage:'',relayMessage:''}:path==='/admin/direct-relay'?{revision:1,phase:'OFF',message:'준비',config:relay,relays:[],agents:[]}:undefined);
  m.cut('GET',/game-network$/,1);m.cut('GET',/direct-relay$/,1);await page.goto('/#network');await expect(alert(page,LOST).first()).toBeVisible();
  await expect(page.getByLabel(/공유 게임 주소 사용/)).toBeEnabled({timeout:8000});await expect(page.getByLabel(/공유 게임 주소 사용/)).toBeChecked();await expect(page.getByText('OFF · 준비')).toBeVisible();await expect(alert(page,LOST)).toHaveCount(0,{timeout:8000});
 });
 test('the runner list forgets a failure after the next answer',async({page})=>{
  const m=await manager(page);await page.goto('/#runners');await expect(page.getByText('아직 등록된 실행기가 없습니다',{exact:false})).toBeVisible();m.cut('GET',/^\/runners$/,1);
  await expect(alert(page,'실행기 목록을 불러오지 못했습니다')).toBeVisible();await expect(alert(page,'실행기 목록을 불러오지 못했습니다')).toHaveCount(0,{timeout:8000});
 });
 test('one server without a cloud status does not hide the others',async({page})=>{
  const status=(lastSuccess:string|null)=>({enabled:true,inProgress:false,lastSuccess,lastError:null,generation:null});
  const m=await manager(page,(_,path)=>path==='/instances'?[server('a','서버A'),server('b','서버B')]:path==='/admin/webdav'?{config:{enabled:true,url:'https://cloud.invalid/dav',username:'u'},revision:1,passwordConfigured:true}:path==='/admin/webdav/status/a'?new Refused(400,'읽지 못했습니다'):path==='/admin/webdav/status/b'?status('2026-12-01T00:00:00Z'):path==='/admin/discord'?{config:{enabled:false,grants:[],alerts:[]},revision:0,tokenConfigured:false}:path==='/admin/discord/status'?{state:'OFF',message:'',guilds:[]}:path==='/admin/discord/modules'?{modules:[],revision:0}:undefined);
  m.cut('GET',/webdav$/,1);await page.goto('/#integrations');await expect(page.getByLabel('HTTPS WebDAV 폴더 URL')).toHaveValue('https://cloud.invalid/dav',{timeout:8000});await expect(page.getByText('서버B · 완료')).toBeVisible();await expect(page.getByText('서버A · 대기')).toBeVisible();
 });
 test('Discord cooperation is offered after its first request failed',async({page})=>{
  const m=await manager(page,(_,path)=>path==='/admin/discord'?{config:{enabled:true,grants:[],alerts:[],superAdmins:[]},revision:1,tokenConfigured:true}:path==='/admin/discord/status'?{state:'CONNECTED',message:'연결됨',inviteUrl:null,guilds:[{id:'111111111111111111',name:'길드'}]}:path==='/admin/discord/collaboration'?{enabled:true,credentials:[],events:[]}:undefined);
  m.cut('GET',/discord\/collaboration$/,1);await page.goto('/#integrations');const section=page.getByRole('region',{name:'윤서 Discord 협업'});
  await expect(section.getByRole('alert')).toContainText(LOST);await expect(section.getByLabel('협업 서버')).toBeEnabled({timeout:8000});await expect(section.getByRole('alert')).toHaveCount(0);
 });
 test('saving one account keeps the unsaved changes of another',async({page})=>{
  const saved:string[]=[],users=['kim','lee'].map(id=>({id,name:id,owner:false,registered:true,enabled:true,role:'MEMBER',permissions:{} as Record<string,string>}));
  await manager(page,(method,path,_,data)=>{if(path==='/admin/users')return users;if(method==='PUT'&&path.startsWith('/admin/users/')){const id=path.split('/').at(-1)!;saved.push(id);Object.assign(users.find(u=>u.id===id)!,data());return {};}return undefined;});
  await page.goto('/#users');await page.getByLabel('kim 계정 역할').selectOption('ADMIN');await page.getByLabel('lee · 서버A 권한').selectOption('ADMIN');
  await page.getByTestId('member-kim').getByRole('button',{name:'권한 저장'}).click();await expect(page.getByText('권한을 저장했습니다. 대상 계정은 다시 로그인하면 적용됩니다.')).toBeVisible();
  await expect(page.getByLabel('lee · 서버A 권한')).toHaveValue('ADMIN');await expect(page.getByLabel('kim 계정 역할')).toHaveValue('ADMIN');expect(saved).toEqual(['kim']);
  await page.getByTestId('member-lee').getByRole('button',{name:'권한 저장'}).click();await expect.poll(()=>saved).toEqual(['kim','lee']);await expect(page.getByLabel('사용자 권한 변경 사항')).toHaveCount(0);
 });
 test('a refused assignment stays visible while the lists are refreshed',async({page})=>{
  const recovery={transferId:null,runnerState:'ONLINE',managerState:'STOPPED',snapshotQueued:false,resetAllowed:false,reason:'NO_PENDING_TRANSFER',alert:null,observedAt:'',bytes:null,lastProgressAt:null,runnerReport:null};
  const m=await manager(page,(method,path)=>path==='/instances'?[server('a','서버A',{config:{...server('a','서버A').config,runnerId:'mac'}})]:path==='/runners'?['mac','pc'].map(id=>({id,name:id,platform:'Mac',online:true,enabled:true,version:'0.7.0',allowedInstanceIds:['a']})):path.endsWith('/runner')&&method==='PUT'?new Refused(409,'파일 인계가 끝나지 않았습니다'):path.endsWith('/transfer-recovery')?recovery:undefined);
  m.cut('GET',/transfer-recovery$/,1);await page.goto('/');await expect(page.getByTestId('transfer-recovery').getByRole('alert')).toContainText(LOST);
  await page.getByLabel('실행 위치',{exact:true}).selectOption('pc');const refused=page.locator('.runner-assignment').getByRole('alert');await expect(refused).toContainText('파일 인계가 끝나지 않았습니다');
  const before=m.count('GET /runners');await expect.poll(()=>m.count('GET /runners'),{timeout:15000}).toBeGreaterThan(before);await page.waitForTimeout(300);await expect(refused).toContainText('파일 인계가 끝나지 않았습니다');
  await expect(page.getByTestId('transfer-recovery').getByRole('alert')).toHaveCount(0,{timeout:5000});await expect(page.getByTestId('transfer-recovery')).toContainText('보존 및 재시도할 이전 전송 기록이 없습니다');
 });
});
