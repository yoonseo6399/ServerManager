import {test,expect,type Page} from '@playwright/test';
import {fallback} from '../test-fallback';
// The button bar of a long dialog stays in view while its content scrolls. Nothing may show in the space between the bar and the dialog edge.
const files=Array.from({length:30},(_,i)=>`mods/example-${i}.jar`);
const pack={token:'t1',phase:'READY',message:'업데이트 방법을 선택하세요',completed:0,total:0,plan:{pack:{name:'Pack',version:'2',minecraft:'1.21.1',loader:'Fabric',loaderVersion:'0.16'},currentMods:[],incomingMods:files,configFiles:[],excludedClientMods:[],ignoredFiles:[],warnings:[]}};
async function fixture(page:Page){
 let uploaded=false;
 await page.route('**/api/**',async route=>{const url=new URL(route.request().url()),p=url.pathname,method=route.request().method();let body:any=fallback(p);
  if(p==='/api/auth/session')body={appVersion:'test',user:{id:'owner',name:'Owner',owner:true,permissions:{}},csrf:'test',origin:url.origin,setupRequired:false};
  else if(p==='/api/instances')body=[{config:{id:'test',name:'서버',loader:'Fabric',minecraft:'1.21.1',loaderVersion:'0.16',port:25565,memoryMb:2048,javaPath:'java',runnerId:null},state:'STOPPED',pid:null,directory:'/fixture'}];
  else if(p==='/api/memory')body={totalMb:24576,freeMb:15000,reservedMb:2000,maxHeapMb:22576,startableHeapMb:22576};
  else if(p==='/api/health')body={javaPath:'java'};
  else if(p==='/api/game-addresses')body={enabled:false};
  else if(p.endsWith('/mods'))body={remote:false,editable:true,inventory:{revision:'r',mods:[],warnings:[],dependencyFiles:[],dependencyReasons:{}},job:null,diagnostic:null,active:false};
  else if(p.endsWith('/log-display'))body={revision:0,enabled:true,rules:[],presets:[]};
  else if(p.endsWith('/event-page'))body={events:[],hasMore:false};
  else if(p.endsWith('/pack-update/preview')){uploaded=true;body=pack;}
  else if(p.endsWith('/pack-update'))body=uploaded?pack:null;
  else if(p==='/api/mrpacks/preview')body={token:'t2',plan:{name:'Pack',version:'2',minecraft:'1.21.1',loader:'Fabric',loaderVersion:'0.16',files:files.map(path=>({path,fileSize:10,server:'required'})),overrides:[],warnings:[]}};
  else if(p==='/api/server-archives/uploads'&&method==='POST')body={token:'t3',size:100,received:0,chunkSize:100};
  else if(p==='/api/server-archives/uploads/t3'&&method==='PUT')body={token:'t3',size:100,received:100,chunkSize:100};
  else if(p==='/api/server-archives/uploads/t3/preview')body={token:'t3',plan:{name:'Survival',root:'Survival/',files:400,bytes:1024,loader:'NeoForge',minecraft:'1.21.1',loaderVersion:'21.1.264',entryJar:null,requiredJava:null,jars:[],warnings:['월드·모드·설정을 새 서버로 복사합니다.']}};
  await route.fulfill({json:body});
 });
 await page.goto('/');
}
const dialogs={
 '기존 서버 mrpack 업데이트':async(page:Page)=>{
  await page.getByRole('button',{name:'모드 · 문제 찾기',exact:true}).click();await page.getByRole('button',{name:'mrpack으로 서버 업데이트'}).click();
  await page.getByLabel('업데이트 mrpack 파일').setInputFiles({name:'a.mrpack',mimeType:'application/zip',buffer:Buffer.from('x')});await expect(page.getByText('추가 모드 · 30개')).toBeAttached();},
 'mrpack 가져오기':async(page:Page)=>{
  await page.getByRole('button',{name:'mrpack 가져오기',exact:true}).click();await page.getByLabel('mrpack 파일',{exact:true}).setInputFiles({name:'a.mrpack',mimeType:'application/zip',buffer:Buffer.from('x')});
  await page.getByText('설치 파일과 제외 후보 보기').click();},
 '서버 ZIP 가져오기':async(page:Page)=>{
  await page.getByRole('button',{name:'서버 ZIP 가져오기',exact:true}).click();await page.getByLabel('서버 ZIP 파일',{exact:true}).setInputFiles({name:'a.zip',mimeType:'application/zip',buffer:Buffer.alloc(100,7)});
  await expect(page.getByText('미리보기 완료',{exact:false})).toBeAttached();},
};
/** The largest difference between two pixels of an area, 0 to 255. Background alone stays below 4. */
async function contrast(page:Page,clip:{x:number;y:number;width:number;height:number}){
 const png=(await page.screenshot({clip})).toString('base64');
 return page.evaluate(async png=>{const image=new Image();image.src='data:image/png;base64,'+png;await image.decode();const canvas=document.createElement('canvas');canvas.width=image.width;canvas.height=image.height;const g=canvas.getContext('2d')!;g.drawImage(image,0,0);
  const d=g.getImageData(0,0,canvas.width,canvas.height).data,low=[255,255,255],high=[0,0,0];for(let i=0;i<d.length;i++)if(i%4!==3){low[i%4]=Math.min(low[i%4],d[i]);high[i%4]=Math.max(high[i%4],d[i]);}return Math.max(...high.map((v,i)=>v-low[i]));},png);
}
for(const [name,open] of Object.entries(dialogs))for(const width of [1440,390])test(`${name}: nothing shows below the button bar at ${width}px`,async({page})=>{
 await page.setViewportSize({width,height:640});await page.emulateMedia({reducedMotion:'reduce'});await fixture(page);await open(page);
 const modal=page.getByRole('dialog',{name,exact:true}),end=await modal.evaluate(node=>node.scrollHeight-node.clientHeight);expect(end).toBeGreaterThan(100);
 const seen:string[]=[];let checked=0;
 for(let step=0;step<=16;step++){
  const area=await modal.evaluate((node,top)=>{node.scrollTop=top;const bar=node.querySelector('.modal-actions')!,b=bar.getBoundingClientRect(),d=node.getBoundingClientRect(),after=bar.closest('fieldset')?.nextElementSibling?.getBoundingClientRect();
   return {x:b.left,y:Math.ceil(b.bottom),width:b.width,height:Math.floor(d.bottom-2)-Math.ceil(b.bottom),after:!!after&&after.top<d.bottom};},Math.round(end*step/16));
  if(area.after)continue; // content that really follows the bar has arrived there
  expect(area.height).toBeGreaterThan(10);const {after:_,...clip}=area;const found=await contrast(page,clip);checked++;if(found>=4)seen.push(`${step}/16: ${found}`);
 }
 expect(checked).toBeGreaterThan(8);expect(seen).toEqual([]);
 // What follows the bar in the ZIP dialog must stay readable at the end.
 const status=modal.locator('fieldset.dialog-fields ~ [role=status] p');
 if(name==='서버 ZIP 가져오기'){await modal.evaluate(node=>{node.scrollTop=node.scrollHeight;});const box=(await status.boundingBox())!;expect(await contrast(page,{...box,height:box.height/2})).toBeGreaterThan(80);}
});
