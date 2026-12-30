import {test,expect} from '@playwright/test';

test('collaboration is opt-in, keeps filtered selections visible, and revokes the scoped credential',async({page},info)=>{
 const guildId='111111111111111111',forum='222222222222222222',thread='333333333333333333';
 const base='/api/admin/discord/collaboration';
 const credentials:any[]=[];
 await page.route('**/api/**',async route=>{
  const req=route.request(),url=new URL(req.url()),p=url.pathname;
  let json:any={};
  if(p==='/api/auth/session')json={user:{id:'owner',name:'Owner',owner:true,permissions:{}},csrf:'test-csrf',origin:url.origin,setupRequired:false};
  else if(p==='/api/instances'||p==='/api/runners')json=[];
  else if(p==='/api/admin/discord')json={revision:0,tokenConfigured:true,config:{enabled:true,grants:[],alerts:[],superAdmins:[]}};
  else if(p==='/api/admin/discord/status')json={state:'CONNECTED',message:'테스트',guilds:[{id:guildId,name:'시험 서버'}]};
  else if(p==='/api/admin/discord/modules')json={revision:0,modules:[]};
  else if(p===base+'/channels'){
   expect(url.searchParams.get('guildId')).toBe(guildId);
   json=[{id:forum,name:'공략 공유',kind:'forum',read:true,send:true,reply:true},{id:'444444444444444444',name:'일정',kind:'text',read:true,send:false,reply:false}];
  }else if(p===base&&req.method()==='POST'){
   expect(req.headers()['x-csrf-token']).toBe('test-csrf');
   const body=req.postDataJSON();
   expect(body.ttlMinutes).toBe(60);expect(body.noExpiry).toBeUndefined();
   expect(body.grants).toEqual([{guildId,channelId:forum,access:['read','send'],threadIds:[thread]}]);
   const credential={name:body.name,id:'12345678',status:'ACTIVE',expiresAt:'2026-12-29T00:00:00Z',discord:body.grants};
   credentials.push(credential);json={token:'mock-only-secret',credential};
  }else if(p===base)json={enabled:true,credentials,events:[]};
  else if(p==='/api/admin/agent-credentials/12345678'){
   expect(req.method()).toBe('DELETE');credentials[0].status='REVOKED';
  }
  await route.fulfill({json});
 });
 await page.goto('/#integrations');
 const section=page.getByRole('region',{name:'윤서 Discord 협업'});
 await section.getByLabel('협업 서버').selectOption(guildId);
 await section.getByText('채널 불러오기').click();
 await expect(section.getByText('선택한 0개 채널에 발급')).toBeDisabled();
 await expect(section.getByLabel('일정 전송')).toBeDisabled();
 await section.getByLabel('공략 공유 조회').check();
 await section.getByLabel('공략 공유 전송').check();
 await section.getByLabel('허용할 글 ID').fill(thread);
 await section.getByLabel('채널 검색').fill('일정');
 await expect(section.getByLabel('공략 공유 조회')).toHaveCount(0);
 await expect(section.getByText(new RegExp(thread))).toBeVisible();
 await section.getByLabel('채널 검색').clear();
 await expect(section.getByLabel('유효 기간')).toHaveValue('60');
 await section.getByLabel('유효 기간').selectOption('0');
 const issue=section.getByText('선택한 1개 채널에 발급');
 await expect(issue).toBeDisabled();
 await section.getByLabel(/폐기 전까지/).check();await expect(issue).toBeEnabled();
 await section.getByLabel('유효 기간').selectOption('60');
 await section.screenshot({path:info.outputPath('collaboration.png')});
 await section.getByText('선택한 1개 채널에 발급').click();
 await expect(section.getByText('토큰 파일 저장')).toBeVisible();
 await expect(page.locator('body')).not.toContainText('mock-only-secret');
 await section.getByText('닫기',{exact:true}).click();
 page.once('dialog',dialog=>dialog.accept());await section.getByText('폐기',{exact:true}).click();
 await expect(section).toContainText('REVOKED');
});
