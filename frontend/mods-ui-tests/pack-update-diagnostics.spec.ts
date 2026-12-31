import {test,expect,type Page} from '@playwright/test';
// API responses mirror the backend PackUpdateStatus/PackUpdateError shapes (see PackUpdates.kt). No real backend is contacted.
const plan={pack:{name:'Sample Pack',version:'2.0.0',minecraft:'1.21.11',loader:'Fabric',loaderVersion:'0.19.3'},
 currentMods:['mods/fabric-api-0.139.0+1.21.11.jar','mods/lithium-fabric-0.20.0+mc1.21.11.jar','mods/custom-tools-1.0.jar','mods/broken-unknown.jar','mods/old-disabled.jar.disabled'],
 incomingMods:['mods/fabric-api-0.141.1+1.21.11.jar','mods/lithium-fabric-0.21.0+mc1.21.11.jar'],configFiles:['config/lithium.properties'],excludedClientMods:[],ignoredFiles:['world/level.dat'],warnings:[],
 supersededMods:[{modId:'fabric-api',existing:'mods/fabric-api-0.139.0+1.21.11.jar',incoming:'mods/fabric-api-0.141.1+1.21.11.jar'},{modId:'lithium',existing:'mods/lithium-fabric-0.20.0+mc1.21.11.jar',incoming:'mods/lithium-fabric-0.21.0+mc1.21.11.jar'}],
 unidentifiedMods:['mods/broken-unknown.jar'],server:'Fabric 0.19.3 · Minecraft 1.21.11',applyBlocker:null};
// A bundle of two mods of which the pack has only one, and a pack mod that is disabled on the server.
const partial={...plan,currentMods:[...plan.currentMods,'mods/bundle-1.jar'],incomingMods:[...plan.incomingMods,'mods/core-2.jar','mods/old-disabled-2.0.jar'],heldBackMods:['mods/old-disabled-2.0.jar'],
 supersededMods:[...plan.supersededMods,{modId:'bundle_core',existing:'mods/bundle-1.jar',incoming:'mods/core-2.jar',existingIds:['bundle_core','bundle_extra']}]};
type Mode='success'|'id-conflict'|'rollback'|'rollback-failed'|'sync-failed'|'version';
async function fixture(page:Page,mode:Mode,viewer=false){
 const posts:any[]=[];let pack:any=null;
 await page.route('**/api/**',async route=>{
  const url=new URL(route.request().url()),p=url.pathname,method=route.request().method();let body:any={};
  if(p==='/api/auth/session')body={appVersion:'fixture',user:{id:'user',name:'User',owner:!viewer,permissions:{test:viewer?'VIEWER':'ADMIN'}},csrf:'fixture',origin:url.origin,setupRequired:false};
  else if(p==='/api/instances')body=[{config:{id:'test',name:'서버',loader:'Fabric',minecraft:'1.21.11',loaderVersion:'0.19.3',port:25565,memoryMb:4096,javaPath:'java',runnerId:'runner',fileSyncEnabled:false},state:mode==='sync-failed'?'SYNC_FAILED':'STOPPED',pid:null,liveFiles:true,directory:'runner/server'}];
  else if(p==='/api/memory')body={totalMb:24000,freeMb:14000,reservedMb:2000,maxHeapMb:22000,startableHeapMb:22000};
  else if(p==='/api/game-addresses')body={enabled:false};
  else if(p.endsWith('/mods'))body={remote:true,editable:!viewer,inventoryRevision:'r',inventory:url.searchParams.has('inventory')?{revision:'r',mods:[{filename:'fabric-api-0.139.0+1.21.11.jar',enabled:true,size:10,sha256:'a'.repeat(64),source:null,warning:null}],warnings:[],dependencyFiles:[],dependencyReasons:{}}:null,job:null,diagnostic:null,next:null,active:false};
  else if(p.includes('/file-uploads'))body=[];
  else if(p.endsWith('/files'))body=[];
  else if(p.endsWith('/pack-update/preview')){
   if(mode==='version'){pack={token:'t1',phase:'FAILED',message:'x',completed:0,total:0,step:'COMPATIBILITY',correlationId:'pu-t1',error:{code:'VERSION_MISMATCH',step:'COMPATIBILITY',title:'Minecraft·로더 종류가 서버와 다릅니다',detail:'현재 서버 Fabric 0.19.3 · Minecraft 1.21.11, 팩 Fabric 0.19.4 · Minecraft 26.3. 기존 서버 업데이트는 같은 Minecraft 버전·로더 종류의 팩만 지원합니다.',hint:'① 월드 백업 ② mrpack 가져오기로 새 서버에서 먼저 시험 ③ 서버 설정 > 버전 변경',rollback:'NOT_STARTED',unrestored:[],correlationId:'pu-t1',at:'2026-12-22T12:00:00Z'}};return route.fulfill({status:400,json:{message:pack.error.detail,code:'VERSION_MISMATCH',step:'COMPATIBILITY'}});}
   pack={token:'t1',phase:'READY',message:'업데이트 방법을 선택하세요',plan:mode==='id-conflict'?partial:plan,completed:0,total:0,correlationId:'pu-t1'};body=pack;
  }
  else if(p.endsWith('/pack-update')&&method==='POST'){
   posts.push(route.request().postDataJSON());
   if(mode==='id-conflict'){const error={code:'MOD_ID_CONFLICT',step:'PRECHECK',title:'모드 ID가 일부만 겹치는 파일이 있습니다',detail:'기존 bundle-1.jar에는 모드 ID bundle_core, bundle_extra가 있는데 팩에서 설치할 파일(core-2.jar)에는 bundle_core만 있습니다. 이전 파일을 지우면 bundle_extra가 사라지고, 남기면 bundle_core가 중복됩니다.',file:'mods/bundle-1.jar',hint:'팩 모드 목록으로 교체하거나, 기존 파일을 직접 정리한 뒤 mrpack을 다시 업로드하세요.',rollback:'NOT_STARTED',unrestored:[],correlationId:'pu-t1',at:'2026-12-22T12:00:00Z'};pack={...pack,error};return route.fulfill({status:409,json:{message:error.detail,code:error.code,step:'PRECHECK'}});}
   if(mode==='sync-failed'){const error={code:'SYNC_FAILED',step:'PRECHECK',title:'종료 후 파일 인계 실패 상태입니다',detail:'서버 프로세스는 정지했지만 종료 후 실행기→관리 서버 파일 인계가 실패한 상태입니다(상태: 인계 재시도 대기 · SYNC_FAILED).',rollback:'NOT_STARTED',unrestored:[],correlationId:'pu-t1',at:'2026-12-22T12:00:00Z'};pack={...pack,error};return route.fulfill({status:409,json:{message:error.detail,code:'SYNC_FAILED',step:'PRECHECK'}});}
   pack={...pack,phase:'APPLYING',message:'원본 백업 후 업데이트합니다',step:'BACKUP',completed:0,total:4};body=pack;
   setTimeout(()=>{
    if(mode==='success')pack={...pack,phase:'COMPLETE',message:'업데이트 완료 · 월드와 데이터 보존 · 원본 백업: pack-updates/t1/backup (관리 서버 데이터 폴더 기준)',completed:4,step:null,backup:'pack-updates/t1/backup'};
    else pack={...pack,phase:'FAILED',step:'APPLY',backup:'pack-updates/t1/backup',error:{code:'PERMISSION_DENIED',step:'APPLY',title:'파일 권한이 없습니다',detail:'권한 거부(쓰기·삭제 불가): …/mods/fabric-api-0.139.0+1.21.11.jar',file:'mods/fabric-api-0.139.0+1.21.11.jar',hint:mode==='rollback'?'변경한 파일은 모두 원래대로 되돌렸습니다. 실행기 계정에 쓰기 권한이 있는지 확인하세요.':'서버 시작을 막았습니다. 원본 백업 pack-updates/t1/backup에서 복구하지 못한 파일을 되돌리세요.',rollback:mode==='rollback'?'RESTORED':'FAILED',unrestored:mode==='rollback'?[]:['mods/lithium-fabric-0.21.0+mc1.21.11.jar'],correlationId:'pu-t1',at:'2026-12-22T12:00:00Z'}};
   },700);
  }
  else if(p.endsWith('/pack-update'))body=pack;
  else if(p.endsWith('/event-page'))body={events:[],hasMore:false};
  else if(p.endsWith('/log-files'))body=[];
  else if(p.endsWith('/log-display'))body={revision:0,enabled:true,rules:[],presets:[]};
  await route.fulfill({json:body});
 });
 return posts;
}
async function open(page:Page){await page.goto('/');await page.getByRole('button',{name:'모드 · 문제 찾기',exact:true}).click();await page.getByRole('button',{name:'mrpack으로 서버 업데이트'}).click();
 const modal=page.getByRole('dialog',{name:'기존 서버 mrpack 업데이트'});await expect(modal).toBeVisible();
 await modal.getByLabel('업데이트 mrpack 파일').setInputFiles({name:'update.mrpack',mimeType:'application/zip',buffer:Buffer.from('fixture')});return modal;}

test('merge lists metadata-identified older versions, keeps unidentified files, refreshes after completion and sends the opt-out',async({page})=>{
 const posts=await fixture(page,'success');const modal=await open(page);
 await expect(modal).toContainText('현재 서버: Fabric 0.19.3 · Minecraft 1.21.11');
 await expect(modal).toContainText('교체할 이전 버전 (삭제) · 2개');await expect(modal).toContainText('fabric-api-0.141.1+1.21.11.jar (fabric-api)');
 await expect(modal).toContainText('모드 ID 미확인 · 유지 · 1개');await expect(modal).toContainText('mods/broken-unknown.jar');
 await modal.getByLabel('같은 모드 ID의 이전 버전 파일 교체',{exact:false}).uncheck();await expect(modal).toContainText('교체할 이전 버전 (삭제) · 0개');await expect(modal).toContainText('중복되어 서버가 시작하지 않을 수');
 await modal.getByLabel('같은 모드 ID의 이전 버전 파일 교체',{exact:false}).check();
 await modal.evaluate(node=>{node.scrollTop=node.scrollHeight;});await expect(modal.getByText('교체할 이전 버전 (삭제) · 2개')).toBeInViewport({ratio:1});await modal.screenshot({path:'test-results/pack-update-merge-preview.png'});
 const refreshed=page.waitForRequest(r=>r.url().includes('/mods')&&r.method()==='GET'&&Date.now()>0);
 await modal.getByRole('button',{name:'이 방법으로 업데이트'}).click();
 await expect(modal.getByRole('status')).toContainText('원본 백업 후 업데이트합니다');
 await expect(modal).toContainText('원본 백업 위치: pack-updates/t1/backup');await refreshed;
 expect(posts).toEqual([{token:'t1',mode:'merge',overwriteConfig:false,excludeClientOnly:true,replaceSuperseded:true}]);
 await modal.evaluate(node=>node.scrollTop=0);await modal.screenshot({path:'test-results/pack-update-merge-superseded.png'});
});
for(const [mode,label,severe] of [['rollback','변경한 파일을 모두 원래대로 복구했습니다',false],['rollback-failed','일부 파일을 복구하지 못했습니다 · 서버 시작을 막았습니다',true]] as const)
test(`failed apply shows step, file, reason, rollback outcome and error id (${mode})`,async({page})=>{
 await fixture(page,mode);const modal=await open(page);await modal.getByRole('button',{name:'이 방법으로 업데이트'}).click();
 const panel=modal.getByRole('alert',{name:'mrpack 업데이트 오류 상세'});await expect(panel).toBeVisible();
 await expect(panel).toContainText('파일 권한이 없습니다');await expect(panel).toContainText('파일 반영');await expect(panel).toContainText('mods/fabric-api-0.139.0+1.21.11.jar');
 await expect(panel).toContainText(label);await expect(panel).toContainText('pu-t1');await expect(panel).toContainText('PERMISSION_DENIED');
 if(severe){await expect(panel).toHaveClass(/severe/);await expect(panel).toContainText('mods/lithium-fabric-0.21.0+mc1.21.11.jar');}
 await expect(panel).not.toContainText('/Users/');await expect(modal.getByRole('button',{name:'이 방법으로 업데이트'})).toBeDisabled();
 await modal.evaluate(node=>node.scrollTop=0);await modal.screenshot({path:`test-results/pack-update-${mode}.png`});
});
test('stopped server waiting for file handoff is refused with its own reason and the preview stays usable',async({page})=>{
 await fixture(page,'sync-failed');const modal=await open(page);await modal.getByRole('button',{name:'이 방법으로 업데이트'}).click();
 const panel=modal.getByRole('alert',{name:'mrpack 업데이트 오류 상세'});await expect(panel).toContainText('적용하지 않았습니다');await expect(panel).toContainText('종료 후 파일 인계 실패 상태입니다');
 await expect(panel).toContainText('SYNC_FAILED');await expect(panel).toContainText('서버 파일은 변경되지 않았습니다');await expect(panel).not.toContainText('실행 중입니다');
 await expect(modal.getByRole('button',{name:'상태 확인 후 다시 적용'})).toBeEnabled();
 await modal.evaluate(node=>node.scrollTop=0);await modal.screenshot({path:'test-results/pack-update-sync-failed.png'});
});
test('partly covered bundle is not listed for replacement, a disabled mod is not added and the refusal names the file',async({page})=>{
 await fixture(page,'id-conflict');const modal=await open(page);
 await expect(modal).toContainText('교체할 이전 버전 (삭제) · 2개');await expect(modal).toContainText('추가 모드 · 3개');await expect(modal).toContainText('보존을 위해 반영하지 않는 팩 파일 · 2개');
 await modal.getByLabel('모드 업데이트 방식').selectOption('replace');await expect(modal).toContainText('추가 모드 · 4개');await modal.getByLabel('모드 업데이트 방식').selectOption('merge');
 await modal.getByRole('button',{name:'이 방법으로 업데이트'}).click();
 const panel=modal.getByRole('alert',{name:'mrpack 업데이트 오류 상세'});await expect(panel).toContainText('적용하지 않았습니다');await expect(panel).toContainText('mods/bundle-1.jar');await expect(panel).toContainText('MOD_ID_CONFLICT');await expect(panel).toContainText('서버 파일은 변경되지 않았습니다');
 await modal.evaluate(node=>node.scrollTop=0);await modal.screenshot({path:'test-results/pack-update-id-conflict.png'});
});
test('different Minecraft pack is rejected with both versions and next steps',async({page})=>{
 await fixture(page,'version');const modal=await open(page);
 const panel=modal.getByRole('alert',{name:'mrpack 업데이트 오류 상세'});await expect(panel).toContainText('Minecraft 26.3');await expect(panel).toContainText('Minecraft 1.21.11');await expect(panel).toContainText('월드 백업');await expect(panel).toContainText('버전 호환 확인');
 await expect(modal.getByLabel('모드 업데이트 방식')).toHaveCount(0);
 await modal.evaluate(node=>node.scrollTop=0);await modal.screenshot({path:'test-results/pack-update-version-mismatch.png'});
});
test('viewer cannot open the pack update',async({page})=>{
 await fixture(page,'success',true);await page.goto('/');await page.getByRole('button',{name:'모드 · 문제 찾기',exact:true}).click();
 await expect(page.getByRole('button',{name:'mrpack으로 서버 업데이트'})).toBeDisabled();
});
