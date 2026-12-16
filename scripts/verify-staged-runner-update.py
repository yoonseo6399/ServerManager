#!/usr/bin/env python3
"""Read-only: run RunnerBootstrap.verified() from this checkout against an installed package + runner data folder.

Tells whether the supervisor's own exit-75 check would accept the staged version. Older shipped bootstraps (beta.49
included) exit the whole supervisor when that check throws, so a rejection here explains a handoff with no new start.
Writes nothing into either folder. Example (Windows):
  python scripts\\verify-staged-runner-update.py "%LOCALAPPDATA%\\ServerManagerRunner" "%USERPROFILE%\\.servermanager-runner" 0.7.0-beta.53
"""
import os,pathlib,subprocess,sys,tempfile

ROOT=pathlib.Path(__file__).resolve().parent.parent
DRIVER=r'''import java.nio.file.*;
public class VerifyStaged {
 public static void main(String[] a)throws Exception {
  RunnerBootstrap.packageHome=Path.of(a[0]).toAbsolutePath().normalize();RunnerBootstrap.home=Path.of(a[1]).toAbsolutePath().normalize();
  RunnerBootstrap.updates=RunnerBootstrap.home.resolve("updates");
  RunnerBootstrap.bundled=RunnerBootstrap.text(RunnerBootstrap.packageHome.resolve("version.txt"),"0.0.0");
  try{System.out.println("ACCEPTED "+RunnerBootstrap.verified(a[2]));}
  catch(Exception e){System.out.println("REJECTED "+e.getClass().getSimpleName()+": "+e.getMessage());System.exit(2);}
 }
}'''
if len(sys.argv)!=4:raise SystemExit(__doc__)
home=os.environ.get('JAVA_HOME');java=pathlib.Path(home)/'bin' if home else None
def tool(n):return str(java/(n+('.exe' if os.name=='nt' else ''))) if java else n
with tempfile.TemporaryDirectory(prefix='sm-verify-staged-') as t:
    t=pathlib.Path(t);(t/'VerifyStaged.java').write_text(DRIVER)
    subprocess.run([tool('javac'),'--release','21','-d',str(t),str(t/'VerifyStaged.java'),str(ROOT/'packaging/runner/RunnerBootstrap.java')],check=True)
    sys.exit(subprocess.run([tool('java'),'-cp',str(t),'VerifyStaged',*sys.argv[1:]]).returncode)
