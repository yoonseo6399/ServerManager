#!/usr/bin/env python3
"""Disposable launcher processes. No installation, OS service, real identity, game or network.

Every case has its own package and data folder, so they run side by side; the longest one waits for the real 90 s ready limit."""
import argparse, concurrent.futures, hashlib, os, pathlib, shutil, signal, subprocess, tempfile, time

ROOT=pathlib.Path(__file__).resolve().parents[1]
JAVA=pathlib.Path(os.environ.get('JAVA_HOME') or subprocess.check_output(['/usr/libexec/java_home','-v','21'],text=True).strip())/'bin'
OLD,NEW='0.7.0-beta.54','0.7.0-beta.59'
CHILD=r'''
import java.nio.file.*;
public class RecoveryFixture {
 public static void main(String[] args)throws Exception {
  Path h=Path.of(System.getenv("SERVER_MANAGER_RUNNER_HOME"));
  String v=new String(RecoveryFixture.class.getResourceAsStream("/version").readAllBytes());
  Files.writeString(h.resolve("starts"),v+"\n",StandardOpenOption.APPEND,StandardOpenOption.CREATE);
  Files.writeString(h.resolve("pid"),Long.toString(ProcessHandle.current().pid()));
  if(v.endsWith(".59") && (Files.deleteIfExists(h.resolve("once")) || Files.exists(h.resolve("always")))) System.exit(3);
  while(Files.exists(h.resolve("pause")) && v.endsWith(".59"))Thread.sleep(50);
  Files.writeString(Path.of(System.getenv("SERVER_MANAGER_RUNNER_READY_FILE")),"ready");
  Files.writeString(h.resolve("ready"),v);
  if(v.endsWith(".59") && Files.exists(h.resolve("crash"))){Thread.sleep(5000);System.exit(1);}
  while(!Files.deleteIfExists(h.resolve("handoff")))Thread.sleep(100);
  System.exit(75);
 }
}'''
def tool(name,*args):
    subprocess.run([str(JAVA/(name+('.exe' if os.name=='nt' else ''))),*map(str,args)],check=True,stdout=subprocess.DEVNULL)
def read(path):
    return path.read_text(errors='replace').strip() if path.is_file() else ''
def wait(test,why,limit=60):
    until=time.monotonic()+limit
    while time.monotonic()<until:
        if test(): return
        time.sleep(.1)
    raise AssertionError(why)
def stop(proc):
    if proc.poll() is None:
        if os.name=='nt':
            subprocess.run(['taskkill','/T','/F','/PID',str(proc.pid)],check=True)
        else:proc.terminate()
    proc.wait(timeout=15)
def held(path):
    """Takes a file lock the way the installer does and returns the open file that keeps it."""
    file=open(path,'a+b')
    if os.name=='nt':
        import msvcrt
        msvcrt.locking(file.fileno(),msvcrt.LK_NBLCK,1)
    else:
        import fcntl
        fcntl.lockf(file,fcntl.LOCK_EX|fcntl.LOCK_NB)
    return file

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('bootstrap',type=pathlib.Path)
    parser.add_argument('--baseline',action='store_true')
    args=parser.parse_args()
    with tempfile.TemporaryDirectory(prefix='sm-recovery-') as work:
        root=pathlib.Path(work)
        print('launcher sha256',hashlib.sha256(args.bootstrap.read_bytes()).hexdigest(),flush=True)
        keys=root/'keys';keys.mkdir()
        tool('java',ROOT/'packaging/bootstrap/Keygen.java',keys,root/'public.der')
        (root/'RecoveryFixture.java').write_text(CHILD)
        tool('javac','--release','21','-d',root,root/'RecoveryFixture.java')
        def jar(path,version):
            (root/'version').write_text(version)
            tool('jar','--create','--file',path,'--main-class','RecoveryFixture','-C',root,'RecoveryFixture.class','-C',root,'version')
        bundles={version:root/(version+'.jar') for version in (OLD,'0.7.0-beta.61')}
        for version,path in bundles.items():jar(path,version)
        staged=root/NEW;staged.mkdir()
        jarfile='server-manager-'+NEW+'.jar'
        jar(staged/jarfile,NEW)
        data=(staged/jarfile).read_bytes()
        manifest=staged/'update.properties'
        manifest.write_text(f'protocol=1\nversion={NEW}\nfile={jarfile}\nsize={len(data)}\nsha256={hashlib.sha256(data).hexdigest()}\n')
        tool('java',ROOT/'packaging/bootstrap/SignRelease.java',keys/'private.der',manifest,staged/'update.sig')

        class Runner:
            """One computer: an installed package, its data folder and the supervisors started on it."""
            def __init__(self,name,active=NEW,bundled=OLD):
                self.h=root/name;self.u=self.h/'updates';self.u.mkdir(parents=True);self.pkg=root/(name+'-package');self.pkg.mkdir();self.running=[]
                shutil.copy2(args.bootstrap,self.pkg/'runner-bootstrap.jar');shutil.copy2(root/'public.der',self.pkg/'update-public-key.der');self.bundle(bundled)
                (self.h/'world').write_text('preserve')
                shutil.copytree(staged,self.u/NEW)
                (self.u/'active.txt').write_text(active)
                (self.u/'previous.txt').write_text(OLD)
            def __enter__(self):return self
            def __exit__(self,*error):
                for proc in self.running:stop(proc)
                pid=read(self.h/'pid')
                if pid and os.name!='nt':
                    try:os.kill(int(pid),signal.SIGKILL)
                    except OSError:pass
                if error[0] is None:assert read(self.h/'world')=='preserve'
            def bundle(self,version):shutil.copy2(bundles[version],self.pkg/'server-manager.jar');(self.pkg/'version.txt').write_text(version)
            def launch(self,*extra,rest=300,hang=600):
                env=dict(os.environ,SERVER_MANAGER_RUNNER_HOME=str(self.h),RUNNER_PACKAGE_HOME=str(self.pkg))
                proc=subprocess.Popen([str(JAVA/('java.exe' if os.name=='nt' else 'java')),f'-Drunner.rest.seconds={rest}',f'-Drunner.hang.seconds={hang}','-jar',str(self.pkg/'runner-bootstrap.jar'),*extra],
                    env=env,cwd=root,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
                self.running.append(proc);return proc
            def starts(self):return read(self.h/'starts').split()
            def pointer(self,name):return read(self.u/(name+'.txt'))

        def known():
            with Runner('known') as r:
                p=r.launch();wait(lambda:read(r.h/'ready')==NEW,'initial verified launch');time.sleep(3.7);stop(p)
                (r.h/'once').touch();(r.h/'ready').unlink()
                r.launch();wait(lambda:read(r.h/'ready'),'recovery after preflight exit 3')
                if args.baseline:
                    assert r.pointer('active')==OLD and read(r.h/'failed-update-version.txt')==NEW
                    return 'REPRODUCED: previously started signed beta59, single exit 3, active beta54, permanent failed beta59'
                assert read(r.h/'ready')==NEW and r.pointer('active')==NEW and not (r.h/'failed-update-version.txt').exists()
                return 'known good reattached after transient exit 3'
        if args.baseline:print(known(),flush=True);return

        def clock():
            # No system clock change. Exercise the actual packaged budget class with
            # the observed forward jump, a backwards correction and a paused process.
            probe=root/'ClockProbe.java'
            probe.write_text("""public class ClockProbe {
                public static void main(String[] args) {
                    var b=new RunnerBootstrap.Budget(0,0);
                    for(long i=1;i<=100;i++)assert b.tick(i*500000000L,i*500);
                    assert b.seconds()==50;
                    assert !b.tick(50000000000L,50000+47958128);
                    assert !b.tick(47958128000000L,50000+47958128);
                    assert !b.tick(47958128000000L,0);
                    assert b.seconds()==50;
                    for(long i=1;i<=80;i++)assert b.tick(47958128000000L+i*500000000L,i*500);
                    assert b.seconds()==90;
                    long pid=ProcessHandle.current().pid();
                    assert RunnerBootstrap.sameProcess(pid,ProcessHandle.current().info().startInstant().orElseThrow().toEpochMilli());
                    assert !RunnerBootstrap.sameProcess(pid,1);
                }
            }""")
            tool('javac','--release','21','-cp',args.bootstrap,'-d',root,probe)
            tool('java','-ea','-cp',str(root)+os.pathsep+str(args.bootstrap),'ClockProbe')
            return 'synthetic suspend, clock correction, monotonic budget and reused PID'

        def late():
            with Runner('late') as r:
                (r.h/'pause').touch()
                (r.u/'controller.txt').write_text(str(os.getpid())+'|1')
                r.launch();wait(lambda:r.starts()==[NEW],'stale process ignored')
                assert r.launch().wait(timeout=15)!=0 and r.starts()==[NEW]
                wait(lambda:'READY_TIMEOUT' in r.pointer('recovery'),'late-ready observation',200)
                assert r.starts()==[NEW] and r.pointer('active')==NEW and not (r.h/'failed-update-version.txt').exists()
                (r.h/'pause').unlink()
                wait(lambda:r.pointer('known-good')==NEW,'same child recovered')
                assert r.starts()==[NEW]
                return 'real 90s ready timeout, duplicate lock refusal and late signal from same child'

        def trial():
            with Runner('trial',OLD) as r:
                (r.h/'always').touch();(r.u/'pending.txt').write_text(NEW)
                r.launch();wait(lambda:r.pointer('known-good')==OLD,'prior good')
                (r.h/'handoff').touch()
                wait(lambda:r.starts()==[OLD,NEW,NEW,NEW,OLD],'bounded trial fallback')
                assert r.pointer('active')==r.pointer('known-good')==r.pointer('previous')==OLD
                assert r.pointer('hold-'+NEW)=='HOST_UNAVAILABLE' and not (r.h/'failed-update-version.txt').exists()
                return 'trial retries bounded, prior good retained and deferred without blacklist'

        def crash():
            with Runner('crash',OLD) as r:
                (r.h/'crash').touch();(r.u/'pending.txt').write_text(NEW)
                r.launch();wait(lambda:r.pointer('known-good')==OLD,'prior good')
                (r.h/'handoff').touch()
                wait(lambda:read(r.h/'ready')==NEW,'update is ready');time.sleep(3.7)
                assert r.pointer('known-good')==OLD,'ready alone does not prove an update'
                wait(lambda:r.starts()==[OLD,NEW,NEW,NEW,OLD],'an update that ends within its first minute goes back',90)
                wait(lambda:read(r.h/'ready')==OLD,'the earlier version works again')
                assert r.pointer('active')==r.pointer('known-good')==OLD and r.pointer('hold-'+NEW)=='EARLY_EXIT'
                return 'update that becomes ready and then ends within its first minute goes back'

        def hang():
            with Runner('hang',OLD) as r:
                (r.h/'pause').touch();(r.u/'pending.txt').write_text(NEW)
                r.launch(hang=4);wait(lambda:r.pointer('known-good')==OLD,'prior good')
                (r.h/'handoff').touch()
                wait(lambda:r.starts()==[OLD,NEW,NEW,NEW,OLD],'an update that never becomes ready goes back',90)
                wait(lambda:read(r.h/'ready')==OLD,'the earlier version works again')
                assert r.pointer('active')==OLD and r.pointer('hold-'+NEW)=='EARLY_EXIT'
                return 'update that never becomes ready is ended and goes back'

        def cap():
            with Runner('cap') as r:
                (r.u/'known-good.txt').write_text(NEW);(r.u/'startup-failures.txt').write_text(NEW+'|2|HOST_UNAVAILABLE');(r.h/'once').touch()
                first=r.launch();wait(lambda:'RETRY_LIMIT' in r.pointer('recovery'),'retry limit')
                time.sleep(4);assert first.poll() is None and r.starts()==[NEW],'rests instead of ending or trying again at once'
                stop(first);second=r.launch();time.sleep(4)
                assert second.poll() is None and r.starts()==[NEW] and r.pointer('active')==NEW,'a new supervisor rests too'
                r.launch('--resume');wait(lambda:read(r.h/'ready')==NEW,'local supervised resume beside the resting supervisor')
                time.sleep(6);assert second.poll() is None and r.starts()==[NEW,NEW],'one supervisor at a time'
                return 'durable retry cap on known good, explicit resume'

        def rest():
            with Runner('rest') as r:
                (r.u/'known-good.txt').write_text(NEW);(r.u/'startup-failures.txt').write_text(NEW+'|2|HOST_UNAVAILABLE');(r.h/'always').touch()
                r.launch(rest=4);wait(lambda:len(r.starts())>=3,'one attempt after every rest')
                assert set(r.starts())=={NEW} and r.pointer('active')==NEW
                (r.h/'always').unlink();wait(lambda:read(r.h/'ready')==NEW,'back without help')
                stop(r.running[0]);(r.h/'ready').unlink();(r.u/'startup-failures.txt').write_text(NEW+'|3|EARLY_EXIT')
                past=time.time()-3600;os.utime(r.u/'startup-failures.txt',(past,past))
                r.launch();wait(lambda:read(r.h/'ready')==NEW,'a night asleep counts as rest',20)
                return 'known good comes back by itself after a rest, also after a long sleep'

        def damaged():
            with Runner('damaged') as r:
                (r.u/'active.txt').write_text('');(r.u/'trial.txt').write_bytes(b'\0\0\0');(r.u/'known-good.txt').write_bytes(b'\xff\xfe')
                (r.u/'startup-failures.txt').write_text(OLD);(r.u/'controller.txt').write_text('|')
                for name in ('recovery.txt','activation.json','supervised-activation.json'):(r.u/name).mkdir();(r.u/name/'keep').write_text('x')
                r.launch();wait(lambda:read(r.h/'ready')==OLD,'installed version despite damaged and unwritable records')
                wait(lambda:r.pointer('active')==r.pointer('known-good')==OLD,'pointers repaired')
                return 'damaged pointers and records that cannot be written do not keep the runner from starting'

        def unreadable():
            if os.name=='nt':return 'unreadable package skipped: needs POSIX permissions'
            with Runner('unreadable') as r:
                (r.u/'known-good.txt').write_text(NEW);(r.u/NEW/jarfile).chmod(0)
                r.launch();wait(lambda:read(r.h/'ready')==OLD,'installed version instead of an unreadable one')
                assert not (r.u/('rejected-'+NEW+'.txt')).exists(),'an unreadable file is not a rejected package'
                return 'package that stays unreadable is replaced by the installed version'

        def orphan():
            with Runner('orphan') as r:
                p=r.launch();wait(lambda:read(r.h/'ready')==NEW,'first controller');time.sleep(3.7);p.kill();p.wait()
                next_=r.launch();wait(lambda:'CONTROLLER_ALIVE' in r.pointer('recovery'),'controller without supervisor noticed')
                time.sleep(6);assert next_.poll() is None and r.starts()==[NEW],'no second controller'
                (r.h/'handoff').touch();wait(lambda:r.starts()==[NEW,NEW],'taken over after its end')
                return 'controller that lost its supervisor is left alone and followed up'

        def installer():
            with Runner('installer') as r:
                (r.u/'known-good.txt').write_text(NEW);(r.u/'startup-failures.txt').write_text(NEW+'|3|EARLY_EXIT')
                p=r.launch();wait(lambda:'RETRY_LIMIT' in r.pointer('recovery'),'resting');time.sleep(1.5);assert p.poll() is None
                with held(r.h/'setup.lock'):assert p.wait(timeout=10)==0,'leaves its folder to the installer'
                return 'resting supervisor makes room for the installer'

        def migration():
            # A replaced installation starts its own newer bundle. It does not
            # silently revive a held beta or discard prior rollback evidence.
            upgraded='0.7.0-beta.61'
            with Runner('migration',OLD,upgraded) as r:
                (r.h/'failed-update-version.txt').write_text(NEW);(r.u/'previous.txt').write_text('0.7.0-beta.53')
                r.launch();wait(lambda:r.pointer('known-good')==upgraded,'new installed controller')
                assert r.pointer('active')==upgraded and r.starts()==[upgraded]
                assert read(r.h/'failed-update-version.txt')==NEW and r.pointer('previous')=='0.7.0-beta.53'
                assert (r.u/NEW/jarfile).read_bytes()==data
                return 'beta54 pointer migration after new bundle ready, old hold and evidence preserved'

        def pointer_io():
            with Runner('io-retry',OLD) as r:
                (r.h/'failed-update-version.txt').write_text(NEW)
                (r.u/'previous.txt').unlink();(r.u/'previous.txt').mkdir()
                (r.u/'retry-approved.txt').write_text(NEW);(r.u/'pending.txt').write_text(NEW)
                r.launch();wait(lambda:r.pointer('known-good')==OLD,'old installed controller')
                (r.h/'handoff').touch()
                wait(lambda:r.pointer('hold-'+NEW)=='HANDOFF_IO','failed pointer update')
                assert not (r.u/'retry-approved.txt').exists() and r.pointer('pending')==NEW
                assert read(r.h/'failed-update-version.txt')==NEW and r.pointer('active')==OLD
                return 'failed pointer write cannot reuse one-shot consent'

        def package(mode):
            with Runner(mode,OLD) as r:
                marker=r.h/'failed-update-version.txt';marker.write_text(NEW)
                (r.u/'pending.txt').write_text(NEW)
                if mode!='legacy':(r.u/'retry-approved.txt').write_text(NEW)
                if mode=='missing':(r.u/NEW/jarfile).unlink()
                if mode in ('tamper','signature'):
                    f=r.u/NEW/(jarfile if mode=='tamper' else 'update.sig')
                    raw=f.read_bytes();f.write_bytes(bytes([raw[0]^1])+raw[1:])
                r.launch();wait(lambda:r.pointer('known-good')==OLD,'bundled stable')
                (r.h/'handoff').touch()
                if mode=='manual':
                    wait(lambda:r.pointer('known-good')==NEW and not marker.exists(),'verified retry, proven after its first minute',200)
                    assert r.pointer('previous')==OLD and not (r.u/'retry-approved.txt').exists()
                else:
                    wait(lambda:r.starts()==[OLD,OLD],'protected rollback')
                    assert read(marker)==NEW and r.pointer('active')==OLD
                    if mode!='legacy':
                        assert r.pointer('hold-'+NEW)=='REJECTED'
                        assert r.pointer('rejected-'+NEW)=={'tamper':'HASH_MISMATCH','signature':'SIGNATURE_INVALID','missing':'PACKAGE_MISSING'}[mode]
                assert not (r.u/'pending.txt').exists()
                return mode

        cases=[late,(package,'manual'),crash,hang,trial,cap,rest,orphan,unreadable,installer,known,clock,damaged,migration,pointer_io,*[(package,mode) for mode in ('legacy','tamper','signature','missing')]]
        failed=0
        with concurrent.futures.ThreadPoolExecutor(6) as pool:
            running={pool.submit(*(case if isinstance(case,tuple) else (case,))):case for case in cases}
            for done in concurrent.futures.as_completed(running):
                case=running[done];name=case[1] if isinstance(case,tuple) else case.__name__
                if done.exception():failed+=1;print('FAIL',name,repr(done.exception()),flush=True)
                else:print('PASS',done.result(),flush=True)
        if failed:raise SystemExit(f'{failed} of {len(cases)} cases failed')
        print(f'{len(cases)} cases passed',flush=True)
if __name__=='__main__':main()
