import {test,expect,type Page} from '@playwright/test';
async function fixture(page:Page,legacy=false,beta=false,block="",owner=true,record:any={}){
 const calls:any[]=[];let phase='CURRENT';
 const target=beta?'0.6.2':'0.7.0-beta.2';
 await page.route('**/api/**',async route=>{const p=new URL(route.request().url()).pathname;let body:any={};
  if(p==='/api/auth/session')body={appVersion:'0.6.2',user:{id:'owner',name:'Owner',owner,permissions:{}},csrf:'x',origin:'http://127.0.0.1:5186',setupRequired:false};
  else if(p==='/api/instances')body=[];
  else if(p==='/api/runners')body=[{id:'runner',name:'Test runner',platform:'MAC',registeredBy:'owner',version:beta?'0.7.0-beta.2':legacy?'0.6.1':'0.6.2',enabled:true,allowedInstanceIds:[],online:true,remoteUpdateSupported:true,releaseSelectionSupported:!legacy,rollbackSupported:!legacy,update:{phase,recovery:block?{version:'0.6.2',reason:'READY',phase:'KNOWN_GOOD',attempts:0,knownGood:'0.6.2',blockedVersion:target,block,supported:true,...record}:null,latest:target,downloadedBytes:50,totalBytes:100}}];
  else if(p==='/api/runners/runner/releases')body=[{version:target,name:'Target release',prerelease:!beta,publishedAt:'2026-10-16T00:00:00Z',url:'https://github.com/yoonseo6399/ServerManager/releases',installable:true,reason:null,rollback:beta}];
  else if(p==='/api/runners/runner/update'){calls.push(route.request().postDataJSON());phase='DOWNLOADING';}
  else if(p==='/api/runners/runner/update-status')body={available:true,components:[{component:'RUNNER_CONTROL',current:'0.6.2',target,stage:'WAITING',waitReason:'TRANSFER_ACTIVE',error:null}],log:[{seq:1,time:'2026-10-16T00:00:00Z',component:'RUNNER_CONTROL',stage:'WAITING',message:'전송 완료를 기다립니다'}],hostMode:{mode:'SERVICE',reason:null}};
  await route.fulfill({json:body});
 });
 await page.goto('/#runners');return calls;
}
test('stable runner selects beta with consent and shows exact target progress and logs',async({page})=>{
 const calls=await fixture(page);const panel=page.getByLabel('Test runner 업데이트',{exact:true});
 await expect(page.getByText('버전 0.6.2 · STABLE 채널',{exact:false})).toBeVisible();
 await expect(page.getByText('전송 완료를 기다립니다',{exact:false})).toBeVisible();
 await panel.getByRole('button',{name:'릴리즈 목록 새로고침'}).click();await panel.getByLabel('설치할 릴리즈').selectOption('0.7.0-beta.2');
 const install=panel.getByRole('button',{name:'선택한 릴리즈 설치'});await expect(install).toBeDisabled();await panel.getByLabel('베타 설치 동의').check();
 page.once('dialog',d=>d.accept());await install.click();await expect.poll(()=>calls.length).toBe(1);
 expect(calls[0]).toEqual({pauseTransfer:false,version:'0.7.0-beta.2',allowPrerelease:true,allowRollback:false});
 await expect(panel.getByRole('progressbar')).toHaveAttribute('value','50');await expect(panel.getByText('50%',{exact:false})).toBeVisible();
});
test('beta runner requires explicit stable rollback consent',async({page})=>{
 const calls=await fixture(page,false,true);const panel=page.getByLabel('Test runner 업데이트',{exact:true});
 await panel.getByRole('button',{name:'릴리즈 목록 새로고침'}).click();await panel.getByLabel('설치할 릴리즈').selectOption('0.6.2');
 const install=panel.getByRole('button',{name:'선택한 릴리즈 설치'});await expect(install).toBeDisabled();await panel.getByLabel('안정판 롤백 동의').check();
 page.once('dialog',async d=>{expect(d.message()).toContain('롤백');await d.accept();});await install.click();await expect.poll(()=>calls.length).toBe(1);
 expect(calls[0]).toEqual({pauseTransfer:false,version:'0.6.2',allowPrerelease:false,allowRollback:true});
});
test('old runner must first upgrade its stable control layer',async({page})=>{
 const calls=await fixture(page,true);const panel=page.getByLabel('Test runner 업데이트',{exact:true});
 await panel.getByRole('button',{name:'릴리즈 목록 새로고침'}).click();await panel.getByLabel('설치할 릴리즈').selectOption('0.7.0-beta.2');await panel.getByLabel('베타 설치 동의').check();
 await expect(panel.getByRole('button',{name:'선택한 릴리즈 설치'})).toBeDisabled();await expect(panel.getByText('먼저 위의 원격 업데이트 요청으로 실행기를 최신 안정판으로 업데이트하세요.',{exact:false})).toBeVisible();
 await panel.getByRole('button',{name:'원격 업데이트 요청',exact:true}).click();await expect.poll(()=>calls.length).toBe(1);expect(calls[0]).toEqual({pauseTransfer:false});
});

test('owner explicitly retries the selected legacy hold with beta consent',async({page})=>{
 const calls=await fixture(page,false,false,'LEGACY');
 await expect(page.getByText(/이전 설치판의 시작 실패 기록/)).toBeVisible();
 await page.getByRole('button',{name:'릴리즈 목록 새로고침'}).click();
 await page.getByLabel('설치할 릴리즈').selectOption('0.7.0-beta.2');
 const retry=page.getByRole('button',{name:'기존 패키지 검증 후 재시도'});
 await expect(retry).toBeDisabled();await page.getByLabel('베타 설치 동의').check();
 page.once('dialog',async d=>{expect(d.message()).toContain('다시 검증');await d.accept()});
 await retry.click();await expect.poll(()=>calls.length).toBe(1);
 expect(calls[0]).toEqual({version:'0.7.0-beta.2',retryFailed:true,pauseTransfer:false,allowPrerelease:true,allowRollback:false});
});
test('package rejection cannot be retried from the picker',async({page})=>{
 const calls=await fixture(page,false,false,'REJECTED');
 await expect(page.getByText(/패키지 검증 거부/)).toBeVisible();
 await page.getByRole('button',{name:'릴리즈 목록 새로고침'}).click();
 await page.getByLabel('설치할 릴리즈').selectOption('0.7.0-beta.2');
 await page.getByLabel('베타 설치 동의').check();
 await expect(page.getByRole('button',{name:'기존 패키지 검증 후 재시도'})).toBeDisabled();
 expect(calls).toHaveLength(0);
});
test('an overtaken failure record is history and the update buttons stay available',async({page})=>{
 const calls=await fixture(page,false,false,'LEGACY',true,{phase:'UNKNOWN',reason:'NO_RECORD',knownGood:null,blockedVersion:'0.6.1',superseded:true,supported:false});
 await expect(page.getByText(/^지난 기록 · 0\.6\.1 · 이전 설치판의 시작 실패 기록 .* 지금은 업데이트를 막지 않습니다$/)).toBeVisible();
 await expect(page.getByText(/적용 보류/)).toHaveCount(0);
 await expect(page.getByText(/^이 설치판도 자동 업데이트를 받습니다/)).toBeVisible();
 await page.getByRole('button',{name:'릴리즈 목록 새로고침'}).click();
 await page.getByLabel('설치할 릴리즈').selectOption('0.7.0-beta.2');await page.getByLabel('베타 설치 동의').check();
 await expect(page.getByRole('button',{name:'선택한 릴리즈 설치'})).toBeEnabled();
 await page.getByRole('button',{name:'원격 업데이트 요청',exact:true}).click();await expect.poll(()=>calls.length).toBe(1);expect(calls[0]).toEqual({pauseTransfer:false});
});
test('a version that is really held back is still called held back',async({page})=>{
 await fixture(page,false,false,'LEGACY',true,{superseded:false});
 await expect(page.getByText(/^적용 보류 · 0\.7\.0-beta\.2 · 이전 설치판의 시작 실패 기록/)).toBeVisible();
 await expect(page.getByText(/지난 기록/)).toHaveCount(0);
});
