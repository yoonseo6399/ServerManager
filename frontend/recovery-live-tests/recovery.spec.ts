import {expect,test} from '@playwright/test';
import {createHash,randomBytes} from 'node:crypto';
import {existsSync,readFileSync,readdirSync,utimesSync,writeFileSync} from 'node:fs';
import {mkdir,readFile,writeFile} from 'node:fs/promises';
import {World,pause,step} from './world';

// Real programs, a real page and a stand-in game. Each test breaks one thing and then only waits: nothing is reloaded or restarted by hand.

test('the runner is killed: the game, its output and the exit it could not see are kept',({page})=>World.use(page,0,async w=>{
 await w.playing();
 const game=(await w.state()).pid!,player=w.join();await expect.poll(()=>player.last).toBeGreaterThan(0);
 await step('the game goes on and is taken over again',async()=>{
  const runner=w.runnerPid;process.kill(runner,'SIGKILL');
  await expect.poll(()=>w.runnerPid,{timeout:40000}).not.toBe(runner);await expect.poll(()=>w.runnerPid,{timeout:40000}).toBeGreaterThan(0);
  const shown=await w.shownTick();await expect(w.status).toHaveText('실행 중',{timeout:40000});await expect.poll(()=>w.shownTick(),{timeout:40000}).toBeGreaterThan(shown+20);
  expect((await w.state()).pid).toBe(game);expect(w.lineErrors(1)).toEqual([]);
 });
 await step('players can join and commands arrive again',async()=>{
  const again=w.join();await expect.poll(()=>again.last,{timeout:40000}).toBeGreaterThan(0);
  await w.command('/hello');await expect(page.getByTestId('log-viewport')).toContainText('Command: hello');
 });
 await step('a game that ends while nobody watches is handed over afterwards',async()=>{
  process.kill(w.runnerPid,'SIGKILL');process.kill(game,'SIGTERM');
  await expect(w.status).toHaveText('정지됨',{timeout:90000});
  expect(await w.copied()).toBeGreaterThan(20);expect(w.lineErrors(2)).toEqual([]);
 });
 await step('the next game starts and stops with the buttons',async()=>{
  await page.getByRole('button',{name:'시작',exact:true}).click();await expect(w.status).toHaveText('실행 중',{timeout:60000});
  await page.getByRole('button',{name:'종료',exact:true}).click();await expect(w.status).toHaveText('정지됨',{timeout:60000});
 });
 await step('the computer loses its power in the middle of a game',async()=>{
  await w.startGame();await w.powerOff();
  await expect(w.status).toHaveText('정지됨',{timeout:90000});await w.copied();
  await w.startGame();await expect(page.locator('.error-banner')).toHaveCount(0);
 });
}));

test('without file sync: a game that ended while the runner was away starts again',({page})=>World.use(page,6,async w=>{
 await w.addRunner();await w.importFolder();
 const sync=page.getByLabel('서버 파일 동기화');await sync.click();await expect(sync).not.toBeChecked();
 await w.startGame();
 const endUnseen=async()=>{const game=(await w.state()).pid!;process.kill(w.runnerPid,'SIGKILL');process.kill(game,'SIGTERM');return game;};
 await step('with the button',async()=>{
  await endUnseen();await expect(w.status).toHaveText('정지됨',{timeout:90000});
  await page.getByRole('button',{name:'시작',exact:true}).click();await expect(w.status).toHaveText('실행 중',{timeout:60000});await expect(page.locator('.error-banner')).toHaveCount(0);
 });
 await step('by the automatic restart',async()=>{
  await w.api(`/instances/${w.id}/auto-restart`,'PUT',{enabled:true,includeManual:false});
  const game=await endUnseen();
  await expect.poll(async()=>{const now=await w.state();return now.state==='RUNNING'&&now.pid!==game;},{timeout:120000}).toBe(true);
 });
 await step('after the computer lost its power',async()=>{
  await w.api(`/instances/${w.id}/auto-restart`,'PUT',{enabled:false,includeManual:false});
  // The page can still show the stop before the automatic restart, and a start at that moment is refused.
  await expect(w.status).toHaveText('실행 중',{timeout:60000});
  const world=readFileSync(w.folder+'/world/level.dat','utf8');
  await w.powerOff();await expect(w.status).toHaveText('정지됨',{timeout:90000});
  expect(readFileSync(w.folder+'/world/level.dat','utf8')).toBe(world);
  await page.getByRole('button',{name:'시작',exact:true}).click();await expect(w.status).toHaveText('실행 중',{timeout:60000});await expect(page.locator('.error-banner')).toHaveCount(0);
 });
 await step('when the power fails before the start got anywhere',async()=>{
  await page.getByRole('button',{name:'종료',exact:true}).click();await expect(w.status).toHaveText('정지됨',{timeout:60000});
  await w.powerOffBeforeStart();await expect(w.status).toHaveText('오류',{timeout:90000});
  await page.getByRole('button',{name:'시작',exact:true}).click();await expect(w.status).toHaveText('실행 중',{timeout:60000});
 });
 await step('when records are empty after the power failure',async()=>{
  const files=`${w.runnerHome}/instances/${w.id}`,world=readFileSync(w.folder+'/world/level.dat','utf8');
  // What an unflushed record looks like; a date before the restart, as the old file would have.
  await w.powerOff(async()=>{writeFileSync(files+'/dirty','');utimesSync(files+'/dirty',1,1);writeFileSync(files+'/exit.json','');});
  await expect(w.status).toHaveText('정지됨',{timeout:90000});expect(readFileSync(w.folder+'/world/level.dat','utf8')).toBe(world);
  await page.getByRole('button',{name:'시작',exact:true}).click();await expect(w.status).toHaveText('실행 중',{timeout:60000});
 });
}));

test('a server with players is stopped and started again at once',({page})=>World.use(page,5,async w=>{
 await w.playing();
 for(let round=0;round<2;round++){
  const player=w.join();await expect.poll(()=>player.last).toBeGreaterThan(0);
  await page.getByRole('button',{name:'종료',exact:true}).click();await expect(w.status).toHaveText('정지됨',{timeout:60000});await expect.poll(()=>player.closed).toBe(true);
  await page.getByRole('button',{name:'시작',exact:true}).click();await expect(w.status).toHaveText('실행 중',{timeout:60000});
  await expect(page.locator('.error-banner')).toHaveCount(0);
 }
 await page.getByRole('button',{name:'재시작',exact:true}).click();await expect(w.status).not.toHaveText('실행 중');await expect(w.status).toHaveText('실행 중',{timeout:60000});
 const last=w.join();await expect.poll(()=>last.last,{timeout:30000}).toBeGreaterThan(0);
}));

test('the connection of the runner goes silent: it is replaced without help',({page})=>World.use(page,1,async w=>{
 await w.playing();
 const game=(await w.state()).pid!,connections=w.runnerGate.opened;
 // The first answered heartbeat tells the runner that this manager answers them.
 await pause(12000);w.runnerGate.silence();
 await expect.poll(()=>w.runnerGate.opened,{timeout:100000,intervals:[1000]}).toBeGreaterThan(connections);
 await expect(w.status).toHaveText('실행 중',{timeout:30000});
 await w.command('/after silence');await expect(page.getByTestId('log-viewport')).toContainText('Command: after silence',{timeout:30000});
 const player=w.join();await expect.poll(()=>player.last,{timeout:30000}).toBeGreaterThan(0);
 expect((await w.state()).pid).toBe(game);expect(w.lineErrors()).toEqual([]);
}));

test('files: interrupted import and uploads arrive complete, leftovers of earlier versions disappear',({page})=>World.use(page,2,async w=>{
 const profile=`${w.runnerHome}/instances/${w.id}`,versions=[41,42,43,44,45,46,47].map(n=>`0.7.0-beta.${n}`);
 await w.addRunner(async()=>{
  for(const version of versions){const folder=`${w.runnerHome}/updates/${version}`;await mkdir(folder,{recursive:true});for(const file of [`server-manager-${version}.jar`,'update.properties','update.sig'])await writeFile(`${folder}/${file}`,'old');}
  await writeFile(w.runnerHome+'/updates/previous.txt',versions[1]);
  await mkdir(profile+'/stopped-snapshots/.capturing-1/server/world',{recursive:true});await writeFile(profile+'/stopped-snapshots/.capturing-1/server/world/region.bin','cut off');
  await mkdir(`${w.home}/.servermanager-files-${w.id}`);await writeFile(`${w.home}/.servermanager-files-${w.id}/.remote-upload-1.tmp`,'orphan');
 });
 await step('the import survives a lost connection',async()=>{
  await w.importFolder(async()=>{
   w.runnerGate.bytesPerSecond=12e6;const start=w.runnerGate.passed;await expect.poll(()=>w.runnerGate.passed-start,{timeout:30000,intervals:[50]}).toBeGreaterThan(8e6);
   await w.runnerGate.refuse();await pause(3000);w.runnerGate.bytesPerSecond=0;await w.runnerGate.open();
  });
  expect(hash(`${w.data}/${w.id}/server/world/region.bin`)).toBe(hash(w.folder+'/world/region.bin'));
 });
 await step('leftovers are gone, everything that may still be needed is there',async()=>{
  await expect.poll(()=>w.updateFolders(),{timeout:20000}).toEqual([versions[1],...versions.slice(-3)]);
  expect(existsSync(profile+'/stopped-snapshots/.capturing-1')).toBe(false);
  await expect.poll(()=>readdirSync(w.home).includes(`.servermanager-files-${w.id}`)&&readdirSync(`${w.home}/.servermanager-files-${w.id}`)).toEqual([]);
 });
 for(const [name,gate] of [['browser',w.browserGate],['runner',w.runnerGate]] as const)await step(`an upload survives a lost connection of the ${name}`,async()=>{
  const file={name:`from-${name}.bin`,mimeType:'application/octet-stream',buffer:randomBytes(30*1024*1024)};
  gate.bytesPerSecond=12e6;const start=gate.passed;await page.getByLabel('업로드할 파일').setInputFiles(file);
  await expect.poll(()=>gate.passed-start,{timeout:30000,intervals:[50]}).toBeGreaterThan(12e6);
  await gate.refuse();
  // The manager has the whole file by now, so nothing has to be sent again by hand.
  if(gate===w.runnerGate)await expect(page.locator('.managed-upload',{hasText:file.name})).toContainText('실행기 연결을 기다리는 중');
  await pause(4000);gate.bytesPerSecond=0;await gate.open();
  await expect(page.getByRole('button',{name:file.name,exact:true})).toBeVisible({timeout:90000});
  expect(hash(`${w.folder}/${file.name}`)).toBe(createHash('sha256').update(file.buffer).digest('hex'));
  await expect(page.locator('.files-panel').getByRole('alert')).toHaveCount(0);
 });
}));

test('the manager is killed: it comes back by itself and the open page goes on',({page})=>World.use(page,3,async w=>{
 await w.playing();
 const game=(await w.state()).pid!,manager=w.managerPid;process.kill(manager,'SIGKILL');
 await expect(page.getByRole('alert').filter({hasText:'서버 상태를 갱신하지 못했습니다'})).toBeVisible();
 await expect.poll(()=>w.managerPid,{timeout:40000}).toBeGreaterThan(0);expect(w.managerPid).not.toBe(manager);
 await w.signIn();await expect(w.status).toHaveText('실행 중',{timeout:60000});
 expect((await w.state()).pid).toBe(game);
 const shown=await w.shownTick();await expect.poll(()=>w.shownTick(),{timeout:30000}).toBeGreaterThan(shown+20);
 const player=w.join();await expect.poll(()=>player.last,{timeout:40000}).toBeGreaterThan(0);
 await page.getByRole('button',{name:'종료',exact:true}).click();await expect(w.status).toHaveText('정지됨',{timeout:60000});
 expect(await w.copied()).toBeGreaterThan(20);expect(w.lineErrors()).toEqual([]);
}));

test('damaged settings and a damaged server: the manager starts, names them and manages the others',({page})=>World.use(page,4,async w=>{
 const other=await w.createServer('베타',25999);await w.playing();
 const game=(await w.state()).pid!;await w.stopManager();
 // What a power failure leaves behind: empty and cut off files.
 const damaged={'security/discord/settings.json':'','security/webdav/settings.json':'{"config":{"enab','security/assistant-policy.json':''};
 await mkdir(w.data+'/security/discord',{recursive:true});await mkdir(w.data+'/security/webdav',{recursive:true});
 for(const [file,content] of Object.entries(damaged))await writeFile(`${w.data}/${file}`,content);
 const config=await readFile(`${w.data}/${other}/instance.json`,'utf8');await writeFile(`${w.data}/${other}/instance.json`,config.slice(0,60));
 await w.startManager();await w.signIn();
 const alerts=page.getByRole('alert');
 await expect(alerts.filter({hasText:'불러오지 못한 서버가 1개 있습니다'})).toContainText(other);
 for(const file of Object.keys(damaged))await expect(alerts.filter({hasText:'설정 파일이 손상되어'})).toContainText(file);
 await expect(w.status).toHaveText('실행 중',{timeout:60000});expect((await w.state()).pid).toBe(game);
 await w.command('/still here');await expect(page.getByTestId('log-viewport')).toContainText('Command: still here',{timeout:30000});
 await page.getByRole('button',{name:'종료',exact:true}).click();await expect(w.status).toHaveText('정지됨',{timeout:60000});
 // Nothing was thrown away, so the damaged files can still be repaired by hand.
 for(const [file,content] of Object.entries(damaged))expect(await readFile(`${w.data}/${file}`,'utf8')).toBe(content);
 expect(await readFile(`${w.data}/${other}/instance.json`,'utf8')).toBe(config.slice(0,60));
}));
function hash(file:string){return createHash('sha256').update(readFileSync(file)).digest('hex');}
