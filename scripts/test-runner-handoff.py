#!/usr/bin/env python3
"""OS-native runner supervisor handoff fixture (Windows and macOS). Disposable keys and data, never the installed app.

Runs the real RunnerBootstrap (built from this checkout, or any shipped runner-bootstrap.jar via --bootstrap-jar, e.g. the
official beta.49 copy) against a signed isolated beta.49 -> beta.53 package and checks:
  cold     cold start runs the bundled version and leaves the signed pending marker untouched
  handoff  with a live supervisor, exit 75 applies the pending version and writes previous.txt (the evidence ActivationGuard uses)
  orphan   after the supervisor is hard-killed (TerminateProcess / SIGKILL) the child survives, sees its launching parent gone through
           the captured ProcessHandle exactly like RunnerAgent.supervisorAlive, and keeps running instead of exiting 75
  rejected a pending package that fails verification after exit 75 does not end the supervisor and leaves identity, server
           data, staged files and pointers alone (fixed bootstrap only; with --bootstrap-jar the outcome is reported, not asserted)
  pointer-io  a verified package whose pointer write fails keeps pending and is not reported as a package rejection
  real-*   with --runner-jar: the actual `server-manager.jar --runner` under the selected bootstrap, throwaway Ed25519 identity,
           manager on unreachable loopback port 9, SERVER_MANAGER_GAME_HOST=off (no resident host). The target is a fixture
           signed with a throwaway key installed as the package key; signature, size and hash checks run unmodified.
"""
import argparse,base64,hashlib,json,os,pathlib,shutil,signal,subprocess,sys,tempfile,time,uuid

ROOT=pathlib.Path(__file__).resolve().parent.parent
WINDOWS=os.name=='nt'
OLD,NEW='0.7.0-beta.49','0.7.0-beta.53'
CHILD=r'''import java.nio.file.*;
public class HandoffFixture {
 public static void main(String[] a)throws Exception {
  Path home=Path.of(System.getenv("SERVER_MANAGER_RUNNER_HOME"));
  String v=new String(HandoffFixture.class.getResourceAsStream("/fixture-version.txt").readAllBytes()).trim();
  Files.writeString(home.resolve("reached"),v+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
  Files.writeString(home.resolve("child-pid"),Long.toString(ProcessHandle.current().pid()));
  Files.writeString(Path.of(System.getenv("SERVER_MANAGER_RUNNER_READY_FILE")),"ready");
  Path pending=home.resolve("updates/pending.txt");
  ProcessHandle launcher=ProcessHandle.current().parent().orElse(null); // captured once, same as RunnerAgent.supervisorAlive
  for(;;){
   boolean parent=launcher!=null&&launcher.isAlive();
   if(!parent&&ProcessHandle.current().parent().map(ProcessHandle::isAlive).orElse(false))Files.writeString(home.resolve("reparented-live"),"true"); // why parent() alone is wrong on macOS
   Files.writeString(home.resolve("parent-alive"),Boolean.toString(parent));
   if(Files.exists(home.resolve("handoff-allowed"))&&Files.exists(pending)&&!Files.readString(pending).trim().equals(v)){
    if(parent)System.exit(75);
    Files.writeString(home.resolve("orphan-held"),v);
   }
   Thread.sleep(200);
  }
 }
}'''

CHILD_PIDS='public class ChildPids{public static void main(String[] a){ProcessHandle.of(Long.parseLong(a[0])).ifPresent(p->p.children().forEach(c->System.out.println(c.pid())));}}'
def next_beta(version):
    core,_,beta=version.partition('-beta.')
    if beta:return f'{core}-beta.{int(beta)+1}'
    major,minor,patch=core.split('.');return f'{major}.{minor}.{int(patch)+1}'

def java_bin():
    home=os.environ.get('JAVA_HOME')
    if not home and sys.platform=='darwin':home=subprocess.check_output(['/usr/libexec/java_home','-v','21'],text=True).strip()
    if not home:raise SystemExit('Set JAVA_HOME to a JDK 21')
    return pathlib.Path(home)/'bin'
JAVA=java_bin()
def tool(name):return str(JAVA/(name+('.exe' if WINDOWS else '')))
def run(*args):subprocess.run([str(a) for a in args],check=True,stdout=subprocess.DEVNULL)

def wait(check,what,timeout=40):
    deadline=time.time()+timeout
    while time.time()<deadline:
        if check():return
        time.sleep(.1)
    raise AssertionError('timed out: '+what)
def text(path):return path.read_text(encoding='utf-8',errors='replace').strip() if path.is_file() else None
def pid_alive(pid):
    if WINDOWS:
        out=subprocess.run(['tasklist','/FI',f'PID eq {pid}','/NH'],capture_output=True,text=True).stdout
        return str(pid) in out
    try:os.kill(pid,0);return True
    except OSError:return False
def hard_kill(pid):
    if WINDOWS:subprocess.run(['taskkill','/F','/PID',str(pid)],check=False,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    else:
        try:os.kill(pid,signal.SIGKILL)
        except OSError:pass

def main():
    parser=argparse.ArgumentParser();parser.add_argument('--bootstrap-jar',type=pathlib.Path,help='shipped runner-bootstrap.jar to test instead of this checkout')
    parser.add_argument('--runner-jar',type=pathlib.Path,help='built server-manager.jar to run as the real bundled runner (real-handoff, real-orphan)')
    parser.add_argument('--runner-version',default=(ROOT/'VERSION').read_text().strip(),help='version embedded in --runner-jar')
    parser.add_argument('--candidate',action='store_true',help='enforce current recovery contract on a packaged launcher')
    args=parser.parse_args();external=args.bootstrap_jar is not None and not args.candidate
    with tempfile.TemporaryDirectory(prefix='sm-runner-handoff-') as folder:
        work=pathlib.Path(folder);classes=work/'classes';classes.mkdir()
        (work/'HandoffFixture.java').write_text(CHILD);(work/'ChildPids.java').write_text(CHILD_PIDS)
        run(tool('javac'),'--release','21','-d',classes,work/'HandoffFixture.java',work/'ChildPids.java')
        bootstrap=work/'runner-bootstrap.jar'
        if args.bootstrap_jar:shutil.copy2(args.bootstrap_jar,bootstrap)
        else:
            bclasses=work/'bclasses';bclasses.mkdir()
            run(tool('javac'),'--release','21','-d',bclasses,ROOT/'packaging/runner/RunnerBootstrap.java')
            run(tool('jar'),'--create','--file',bootstrap,'--main-class','RunnerBootstrap','-C',bclasses,'.')
        print('bootstrap sha256 '+hashlib.sha256(bootstrap.read_bytes()).hexdigest().upper(),flush=True)
        keys=work/'keys';keys.mkdir();public=work/'public.der'
        run(tool('java'),ROOT/'packaging/bootstrap/Keygen.java',keys,public)
        def jar(path,version):
            (classes/'fixture-version.txt').write_text(version)
            run(tool('jar'),'--create','--file',path,'--main-class','HandoffFixture','-C',classes,'HandoffFixture.class','-C',classes,'fixture-version.txt')
        def stage(home,target,tamper=False,pending=True):
            updates=home/'updates';staged=updates/target;staged.mkdir(parents=True,exist_ok=True);payload=staged/f'server-manager-{target}.jar';jar(payload,target)
            manifest=staged/'update.properties'
            manifest.write_text(f'protocol=1\nversion={target}\nfile={payload.name}\nsize={payload.stat().st_size}\nsha256={hashlib.sha256(payload.read_bytes()).hexdigest()}\n')
            run(tool('java'),ROOT/'packaging/bootstrap/SignRelease.java',keys/'private.der',manifest,staged/'update.sig')
            if tamper:payload.write_bytes(payload.read_bytes()[:-1]+b'X')
            if pending:(updates/'pending.txt').write_text(target)
        def case(name,tamper=False,real=None,pending=True):
            """real=(server-manager.jar,version): the actual runner as the bundled child, throwaway identity, unreachable manager."""
            old,new=(real[1],next_beta(real[1])) if real else (OLD,NEW)
            pkg=work/name/'package';home=work/name/'data';pkg.mkdir(parents=True);home.mkdir()
            shutil.copy2(bootstrap,pkg/'runner-bootstrap.jar');shutil.copy2(public,pkg/'update-public-key.der')
            if real:shutil.copy2(real[0],pkg/'server-manager.jar')
            else:jar(pkg/'server-manager.jar',old)
            (pkg/'version.txt').write_text(old)
            updates=home/'updates';updates.mkdir()
            if pending:stage(home,new,tamper)
            (updates/'active.txt').write_text(old)
            previous=updates/'previous.txt';previous.write_text('0.7.0-beta.47');os.utime(previous,(1_000_000_000,1_000_000_000))
            (home/'identity.json').write_text(identity(name) if real else '{"fixture":"preserved identity"}')
            (home/'instances/fixture-server').mkdir(parents=True);(home/'instances/fixture-server/world.dat').write_text('preserved world')
            env={k:v for k,v in os.environ.items() if k not in ('RUNNER_PACKAGE_HOME','SERVER_MANAGER_RUNNER_HOME')}
            env.update(RUNNER_PACKAGE_HOME=str(pkg),SERVER_MANAGER_RUNNER_HOME=str(home),SERVER_MANAGER_GAME_HOST='off')
            proc=subprocess.Popen([tool('java'),'-jar',str(pkg/'runner-bootstrap.jar')],env=env,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
            return home,updates,proc,old,new
        def identity(name):
            key=base64.urlsafe_b64encode((keys/'private.der').read_bytes()).decode().rstrip('=')
            # Port 9 on loopback: the manager is unreachable, so nothing leaves the machine and no real enrollment is used.
            return json.dumps({'managerUrl':'https://127.0.0.1:9','id':str(uuid.uuid4()),'name':'handoff-'+name,'privateKey':key,'platform':'WINDOWS' if WINDOWS else 'MAC'})
        def reached(home):return (text(home/'reached') or '').split()
        def children(pid):
            out=subprocess.run([tool('java'),'-cp',str(classes),'ChildPids',str(pid)],capture_output=True,text=True).stdout.split()
            return [int(x) for x in out]
        def cleanup(home,proc,extra=()):
            if proc.poll() is None:
                for c in children(proc.pid):hard_kill(c)
                proc.kill();proc.wait(timeout=15)
            for pid in [text(home/'child-pid'),*extra]:
                if pid and pid_alive(int(pid)):hard_kill(int(pid))
        def preserved(home):
            return text(home/'instances/fixture-server/world.dat')=='preserved world' and (home/'identity.json').exists()
        results=[]

        home,updates,proc,old,new=case('cold')
        try:
            wait(lambda:reached(home)==[old],'bundled start');time.sleep(3.5)
            assert reached(home)==[old] and text(updates/'pending.txt')==new,'cold start must run bundled and keep pending'
            assert text(home/'parent-alive')=='true';results.append('cold: bundled beta.49 ran first, signed pending beta.53 untouched')
        finally:cleanup(home,proc)

        home,updates,proc,old,new=case('handoff')
        try:
            wait(lambda:reached(home)==[old],'bundled start');time.sleep(3.5);before=time.time()
            (home/'handoff-allowed').write_text('1')
            wait(lambda:reached(home)==[old,new],'supervised handoff')
            assert text(updates/'active.txt')==new and text(updates/'previous.txt')==old and not (updates/'pending.txt').exists()
            assert (updates/'previous.txt').stat().st_mtime>=before-2,'previous.txt is rewritten at the swap'
            results.append('handoff: live supervisor applied beta.53 on exit 75 and rewrote previous.txt')
        finally:cleanup(home,proc)

        home,updates,proc,old,new=case('orphan')
        try:
            wait(lambda:reached(home)==[old],'bundled start');time.sleep(3.5)
            child=int(text(home/'child-pid'));hard_kill(proc.pid);proc.wait(timeout=15)
            wait(lambda:text(home/'parent-alive')=='false','child notices missing supervisor')
            (home/'handoff-allowed').write_text('1')
            wait(lambda:text(home/'orphan-held')==old,'orphan holds instead of exiting')
            time.sleep(1);assert pid_alive(child),'orphaned child must stay up (still connected)'
            assert text(updates/'pending.txt')==new and text(updates/'active.txt')==old and reached(home)==[old]
            results.append(f'orphan: supervisor hard-killed, child {child} survived, captured launcher handle reported it gone, pending kept'+(' (parent() alone would still report a live reparented parent)' if (home/'reparented-live').exists() else ''))
        finally:cleanup(home,proc)

        home,updates,proc,old,new=case('rejected',tamper=True)
        try:
            staged_files=sorted(x.name for x in (updates/new).iterdir())
            wait(lambda:reached(home)==[old],'bundled start');time.sleep(3.5);(home/'handoff-allowed').write_text('1')
            if external:
                try:wait(lambda:proc.poll() is not None or len(reached(home))>1,'outcome',timeout=20)
                except AssertionError:pass
                results.append('rejected: shipped bootstrap '+('EXITED (supervisor lost; computer offline until restarted)' if proc.poll() is not None else 'kept running'))
            else:
                wait(lambda:(home/'update-error.txt').exists(),'rejection recorded')
                wait(lambda:reached(home)==[old,old],'bundled relaunched by the same supervisor')
                assert proc.poll() is None and not (updates/'pending.txt').exists() and text(updates/'active.txt')==old
                assert text(updates/'previous.txt')=='0.7.0-beta.47' and not (home/'handoff-error.txt').exists() and not (home/'failed-update-version.txt').exists()
                assert sorted(x.name for x in (updates/new).iterdir())==staged_files,'rejected package left in place for inspection'
                assert preserved(home),'identity and server data untouched'
                results.append('rejected: tampered beta.53 refused and recorded, supervisor stayed up, identity/server data/staged files/pointers preserved')
        finally:cleanup(home,proc)

        if not external:
            home,updates,proc,old,new=case('pointer-io')
            try:
                # previous.txt replaced by a non-empty directory: the package verifies, but the pointer write fails.
                (updates/'previous.txt').unlink();(updates/'previous.txt').mkdir();(updates/'previous.txt/keep').write_text('x')
                wait(lambda:reached(home)==[old],'bundled start');(home/'handoff-allowed').write_text('1')
                wait(lambda:(home/'handoff-error.txt').exists(),'pointer failure recorded')
                wait(lambda:len(reached(home))>=2,'same supervisor relaunched a child')
                assert proc.poll() is None and reached(home)[1]==old and text(updates/'active.txt')==old
                assert text(updates/'pending.txt')==new,'pending kept: the package was not at fault'
                assert not (home/'update-error.txt').exists(),'pointer IO is not reported as a package rejection'
                results.append('pointer-io: verified package with failing pointer write kept pending, no package rejection, supervisor stayed up')
            finally:cleanup(home,proc)

        if args.runner_jar:
            real=(args.runner_jar.resolve(),args.runner_version)
            home,updates,proc,old,new=case('real-handoff',real=real)
            try:
                wait(lambda:reached(home)==[new],'real runner exits 75 and the supervisor starts the signed target',timeout=120)
                assert text(updates/'active.txt')==new and text(updates/'previous.txt')==old and not (updates/'pending.txt').exists()
                journalPath=updates/'supervised-activation.json'
                if external and not journalPath.exists():journalPath=updates/'activation.json'
                journal=json.loads(journalPath.read_text())
                assert (journal['from'],journal['to'])==(old,new) and journal['startedMillis']>0
                results.append(f'real-handoff: server-manager.jar --runner {old} handed off on exit 75, supervisor verified and started signed {new}, journal from/to/startedMillis written')
            finally:cleanup(home,proc)

            home,updates,proc,old,new=case('real-orphan',real=real,pending=False)
            child=None
            try:
                wait(lambda:'Server Manager' in (text(home/'logs/runner.log') or ''),'real runner started',timeout=120)
                wait(lambda:children(proc.pid),'runner child visible',timeout=30);child=children(proc.pid)[0]
                time.sleep(4);hard_kill(proc.pid);proc.wait(timeout=15)
                if args.candidate:
                    # No live supervisor lock remains. The replacement must respect
                    # the independent controller lease even if the PID record is stale.
                    (updates/'controller.txt').write_text('999999999|1')
                    pkg=home.parent/'package'
                    env=dict(os.environ,SERVER_MANAGER_RUNNER_HOME=str(home),RUNNER_PACKAGE_HOME=str(pkg),SERVER_MANAGER_GAME_HOST='off')
                    probe=subprocess.Popen([tool('java'),'-jar',str(pkg/'runner-bootstrap.jar')],env=env)
                    try:
                        wait(lambda:'CONTROLLER_ALIVE' in (text(updates/'recovery.txt') or ''),'the next supervisor notices the living controller')
                        time.sleep(6);assert probe.poll() is None,'it waits for the end of that controller'
                        assert pid_alive(child) and (text(home/'logs/runner.log') or '').count('Server Manager 실행기 대기 시작')==1
                    finally:
                        if probe.poll() is None:probe.terminate();probe.wait(timeout=10)
                stage(home,new)
                wait(lambda:'SUPERVISOR_MISSING' in (text(updates/'components.json') or ''),'runner reports missing supervisor',timeout=90)
                time.sleep(8)
                assert pid_alive(child),'real runner stays up instead of exiting into nothing'
                assert not (updates/'activation.json').exists() and text(updates/'pending.txt')==new and text(updates/'active.txt')==old
                assert not (home/'failed-update-version.txt').exists() and 'reached' not in [x.name for x in home.iterdir()]
                results.append(f'real-orphan: supervisor hard-killed, real runner {child} stayed up, reported SUPERVISOR_MISSING, no journal, pending kept')
            finally:cleanup(home,proc,extra=[str(child)] if child else [])

        for line in results:print(line,flush=True)
        print(('windows' if WINDOWS else sys.platform)+': runner handoff fixture passed',flush=True)

if __name__=='__main__':main()
