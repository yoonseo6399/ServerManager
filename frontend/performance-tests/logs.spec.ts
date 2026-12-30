import {test,expect} from '@playwright/test';
import {fallback,logWindow} from '../test-fallback';
import {parseLog} from '../src/logParser';
const raw='\tat TRANSFORMER/minecraft@1.21.1/net.minecraft.client.gui.screens.Screen.wrapScreenError(Screen.java:451) ~[client.jar:1.21.1] {re:mixin,pl:accesstransformer:B,pl:mixin:APP:fabric-screen-api-v1.mixins.json:ScreenMixin from mod fabric_screen_api_v1,pl:mixin:APP:fabric-screen-api-v1.mixins.json:ScreenAccessor from mod fabric_screen_api_v1,pl:mixin:APP:balm.neoforge.mixins.json:ScreenAccessor from mod balm,pl:mixin:A}';
const event={seq:1,time:null,kind:'output',text:raw};
test('runtime parser preserves raw frames, groups identities and tolerates unknown data',()=>{
 const parsed=parseLog(event);expect(parsed.text).toBe(raw);
 expect(parsed.display).toBe('Screen.wrapScreenError() · Screen.java:451');
 expect(parsed.frame?.module).toBe('TRANSFORMER/minecraft@1.21.1');
 expect(parsed.frame?.mixins).toHaveLength(3);
 expect(parsed.frame?.mixins[1]).toEqual({phase:'APP',config:'fabric-screen-api-v1.mixins.json',className:'ScreenAccessor',modId:'fabric_screen_api_v1'});
 expect(parsed.frame?.metadata).toEqual(['re:mixin','pl:accesstransformer:B','pl:mixin:A']);
 expect(parseLog({...event,text:'at java.base/java.lang.Thread.run(Unknown Source)'}).frame?.source).toBe('Unknown Source');
 expect(parseLog({...event,text:'Caused by: java.lang.Exception: test'}).frame).toBeUndefined();
 expect(parseLog({...event,text:'at malformed'}).display).toBe('at malformed');
 expect(parseLog({...event,text:'\u001b[31m[12:00:00] '+raw+'\u001b[0m'}).frame?.method).toBe('wrapScreenError');
});

test('file selection loads raw pages in worker with loading state and frame-specific mixins',async({page})=>{
 const windows:string[]=[],live=[{text:'Live console'}],old=[{text:raw},{text:'Caused by: test failure',kind:'error'},...Array.from({length:998},(_,i)=>({text:'filler '+i})),{text:'Last line'}];
 await page.route('**/api/**',async route=>{
  const url=new URL(route.request().url()),path=url.pathname;let result:any=fallback(path);
  if(path==='/api/auth/session')result={appVersion:'test',user:{id:'owner',name:'Owner',owner:true,permissions:{}},csrf:'test',origin:'http://127.0.0.1:8792',publicOrigin:'',setupRequired:false};
  else if(path==='/api/instances')result=[{config:{id:'test',name:'Logs',loader:'NeoForge',minecraft:'1.21.1',loaderVersion:'21.1.252',port:25565,memoryMb:2048,javaPath:'/java'},state:'STOPPED',pid:null,directory:'/test',resources:null}];
  else if(path.endsWith('/log-files'))result=[{path:'server/logs/old.log.gz',name:'server/logs/old.log.gz',size:8000,compressed:true}];
  else if(path.endsWith('/log-window')&&url.searchParams.get('path')==='live.log')result=logWindow(live,url);
  else if(path.endsWith('/log-window')){
   await new Promise(resolve=>setTimeout(resolve,400));
   expect(url.searchParams.get('path')).toBe('server/logs/old.log.gz');windows.push(url.searchParams.get('from')+'+'+url.searchParams.get('limit'));
   result=logWindow(old,url);
  }
  await route.fulfill({json:result});
 });
 await page.goto('/');await expect(page.getByText('Live console',{exact:true})).toBeVisible();await page.getByRole('button',{name:'원문 줄 보기'}).click();await expect(page.getByText('Live console',{exact:true})).toBeVisible();
 await page.getByLabel('로그 파일',{exact:true}).selectOption('server/logs/old.log.gz');
 const view=page.getByTestId('log-viewport'),frame=page.getByText('Screen.wrapScreenError() · Screen.java:451',{exact:true});
 await expect(view).toHaveAttribute('aria-busy','true');await expect(page.getByText('로그를 준비하고 있습니다.')).toBeVisible();
 await expect(frame).toBeVisible();await expect(view).toHaveAttribute('aria-busy','false');
 await expect(page.locator('.log-loading')).toHaveCount(0);
 await expect(page.getByRole('textbox',{name:'콘솔 명령',exact:true})).toHaveCount(0);
 await frame.click();
 const dialog=page.getByRole('dialog',{name:'로그 상세'});
 await expect(dialog.getByRole('heading',{name:'Screen.wrapScreenError()',exact:true})).toBeVisible();
 await expect(dialog.getByText('클래스에 연결된 Mixins · 3개',{exact:true})).toBeVisible();
 await expect(dialog.getByText('fabric_screen_api_v1',{exact:false}).first()).toBeVisible();
 await dialog.getByRole('button',{name:'닫기',exact:true}).click();await expect(dialog).toHaveCount(0);
 // The rest of the file is read only when it comes into view, and only once.
 expect(windows).toEqual(['1+1','1+300']);
 await view.evaluate(v=>{v.scrollTop=v.scrollHeight;});await expect(page.getByText('Last line',{exact:true})).toBeVisible();
 await view.evaluate(v=>{v.scrollTop=0;});await expect(frame).toBeVisible();await page.waitForTimeout(600);
 expect([...windows].sort()).toEqual(['1+1','1+300','901+300']);
 await page.getByRole('button',{name:'로그 다시 불러오기'}).click();await expect(frame).toBeVisible();
 await page.getByLabel('로그 파일',{exact:true}).selectOption('');
 await expect(page.getByText('Live console',{exact:true})).toBeVisible();
 await expect(page.getByRole('textbox',{name:'콘솔 명령',exact:true})).toBeDisabled();
});

test('only slow parsing shows a layout-stable overlay',async({page})=>{
 const lines=Array.from({length:300},(_,i)=>({text:'log '+i}));
 await page.addInitScript(()=>{
  const w=window as any;w.parseDelay=0;w.parseStarted=0;w.loadingTimes=[];
  const NativeWorker=window.Worker;
  window.Worker=class extends NativeWorker {
   postMessage(message:any,options?:any){w.parseStarted=performance.now();setTimeout(()=>super.postMessage(message,options),w.parseDelay);}
  };
  new MutationObserver(records=>{for(const record of records)for(const node of record.addedNodes)if(node instanceof HTMLElement&&node.matches('.log-loading'))w.loadingTimes.push(performance.now());}).observe(document,{childList:true,subtree:true});
 });
 await page.route('**/api/**',async route=>{
  const url=new URL(route.request().url()),path=url.pathname;let result:any=fallback(path);
  if(path==='/api/auth/session')result={appVersion:'test',user:{id:'owner',name:'Owner',owner:true,permissions:{}},csrf:'test',origin:'http://127.0.0.1:8792',publicOrigin:'',setupRequired:false};
  else if(path==='/api/instances')result=[{config:{id:'test',name:'Logs',loader:'NeoForge',minecraft:'1.21.1',loaderVersion:'21.1.252',port:25565,memoryMb:2048,javaPath:'/java'},state:'STOPPED',pid:null,directory:'/test',resources:null}];
  else if(path.endsWith('/log-window'))result=logWindow(lines,url);
  await route.fulfill({json:result});
 });
 await page.goto('/');await page.getByRole('button',{name:'원문 줄 보기'}).click();await expect(page.getByText('현재 300줄')).toBeVisible();
 await page.getByLabel('자동 스크롤',{exact:true}).uncheck();
 await page.getByTestId('log-viewport').evaluate(e=>{e.scrollTop=1000;});
 await page.evaluate(()=>{(window as any).parseDelay=200;});lines.push({text:'new log 301'});
 await expect(page.getByText('현재 301줄')).toBeVisible();
 expect(await page.evaluate(()=>(window as any).loadingTimes)).toEqual([]);
 async function position(){return page.getByTestId('log-viewport').evaluate(e=>({top:e.getBoundingClientRect().top,height:e.getBoundingClientRect().height,scroll:e.scrollTop,page:window.scrollY,document:document.documentElement.scrollHeight}));}
 await page.evaluate(()=>window.scrollTo(0,100));const before=await position();
 await page.evaluate(()=>{(window as any).parseDelay=1300;});lines.push({text:'new log 302'});
 await expect(page.locator('.log-loading')).toBeVisible();
 expect(await position()).toEqual(before);
 const times=await page.evaluate(()=>({start:(window as any).parseStarted,shown:(window as any).loadingTimes[0]}));expect(times.shown-times.start).toBeGreaterThanOrEqual(490);
 await page.evaluate(()=>{(window as any).parseDelay=0;});
 await expect(page.getByText('현재 302줄')).toBeVisible();await expect(page.locator('.log-loading')).toHaveCount(0);
 expect(await position()).toEqual(before);
});
