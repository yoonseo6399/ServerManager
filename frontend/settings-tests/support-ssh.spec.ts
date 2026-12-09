import {test,expect} from '@playwright/test';
async function fixture(page:any,owner=true){
 let stage='OFF';const requests:any[]=[];
 await page.route('**/api/**',async(route:any)=>{
  const request=route.request(),path=new URL(request.url()).pathname;let body:any={};
  if(path==='/api/auth/session')body={appVersion:'0.7.0-beta.48',user:{id:'owner',name:'Owner',owner,permissions:{}},csrf:'x',publicOrigin:'http://127.0.0.1:5186',setupRequired:false};
  else if(path==='/api/runners')body=[{id:'fixture',name:'SSH fixture',platform:'WINDOWS',registeredBy:'owner',createdAt:'now',version:'0.7.0-beta.48',enabled:true,allowedInstanceIds:[],online:true,lastSeen:null}];
  else if(path.endsWith('/update-status'))body={available:true,components:[],log:[]};
  else if(path.endsWith('/support-ssh')){requests.push({method:request.method(),body:request.postDataJSON()});if(request.method()==='POST')stage='READY';if(request.method()==='DELETE')stage='CLOSED';body={stage,port:22001,runnerHome:'C:/RunnerData',hostPublicKey:'ssh-rsa PUBLIC',fingerprint:'SHA256:fixture',expiresAt:Date.now()+60000};}
  else if(['/api/instances','/api/auth/credentials'].includes(path))body=[];
  else if(path==='/api/game-addresses')body={enabled:false,labels:{},hosts:{}};
  await route.fulfill({json:body});
 });
 return requests;
}
test('owner opens a temporary SSH grant and revokes it',async({page})=>{
 const requests=await fixture(page);await page.goto('/');await page.getByRole('button',{name:'실행기·네트워크',exact:true}).click();
 await page.getByText('임시 SSH 진단 연결',{exact:true}).click();
 const allow=page.getByRole('button',{name:'SSH 진단 허용',exact:true});await expect(allow).toBeDisabled();
 await page.getByLabel('SSH 진단 공개키').fill('ssh-ed25519 PUBLICKEY');await page.getByLabel('SSH 진단 시간').fill('31');await expect(allow).toBeDisabled();
 await page.getByLabel('SSH 진단 시간').fill('5');await allow.click();await expect(page.getByText('실제 실행기 데이터 위치:',{exact:false})).toContainText('C:/RunnerData');
 await expect(page.getByText('SHA256:fixture',{exact:false})).toBeVisible();await expect(allow).toBeDisabled();
 await page.getByRole('button',{name:'SSH 진단 종료',exact:true}).click();await expect(page.getByText('상태: 종료됨',{exact:false})).toBeVisible();
 expect(requests.find(r=>r.method==='POST').body).toEqual({publicKey:'ssh-ed25519 PUBLICKEY',minutes:5});expect(requests.some(r=>r.method==='DELETE')).toBeTruthy();
});
test('ordinary users do not get SSH grant controls',async({page})=>{await fixture(page,false);await page.goto('/');await page.getByRole('button',{name:'실행기·네트워크',exact:true}).click();await expect(page.getByRole('heading',{name:'서버 실행기',exact:true})).toBeVisible();await expect(page.getByText('SSH fixture · WINDOWS',{exact:false})).toBeVisible();await expect(page.getByText('임시 SSH 진단 연결',{exact:true})).toHaveCount(0);});
