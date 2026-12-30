import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Small cross-platform supervisor. All downloaded JARs must match the pinned release signature. */
public final class RunnerBootstrap {
 static Path packageHome,home,updates;
 static String bundled;
 static volatile Process child;
 static String text(Path file,String fallback)throws IOException{
  try{return Files.readString(file).trim();}catch(NoSuchFileException absent){return fallback;}
 }
 /** One of the small records in the data folder. A damaged one, for example after a power cut, reads as text that matches nothing. */
 static String record(Path file)throws IOException{
  try{return new String(Files.readAllBytes(file),StandardCharsets.UTF_8).trim();}catch(NoSuchFileException absent){return "";}
 }
 static void atomic(Path file,String value)throws IOException{
  Files.createDirectories(file.getParent());Path temp=Files.createTempFile(file.getParent(),".write-",".tmp");
  try{Files.writeString(temp,value);try(FileChannel out=FileChannel.open(temp,StandardOpenOption.WRITE)){out.force(true);}Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}finally{Files.deleteIfExists(temp);}
 }
 static int compare(String a,String b){
  if(!a.matches("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}(-beta\\.[1-9][0-9]{0,5})?")||!b.matches("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}(-beta\\.[1-9][0-9]{0,5})?"))throw new IllegalArgumentException("Invalid version");
  int[] x=parts(a),y=parts(b);for(int i=0;i<4;i++){int c=Integer.compare(x[i],y[i]);if(c!=0)return c;}return 0;
 }
 static int[] parts(String v){String[] s=v.split("-beta\\.");String[] c=s[0].split("\\.");return new int[]{Integer.parseInt(c[0]),Integer.parseInt(c[1]),Integer.parseInt(c[2]),s.length==2?Integer.parseInt(s[1]):Integer.MAX_VALUE};}
 static boolean approvedRollback(String target,String current)throws Exception{return compare(target,current)<0 && compare(target,"0.6.0")>=0 && !target.contains("-beta.") && target.equals(record(updates.resolve("rollback-approved.txt")));}
 static void activate(String version)throws Exception{
  if(compare(version,bundled)<0)atomic(file("rollback-active"),version);
  atomic(file("active"),version);
  // Keep an approved prior stable floor during a trial. Retire it only on promotion.
 }
 static Path verified(String version)throws Exception{
  if(version.equals(bundled))return packageHome.resolve("server-manager.jar");
  if(compare(version,bundled)<0 && !version.equals(record(updates.resolve("rollback-active.txt"))) && !version.equals(record(updates.resolve("rollback-approved.txt"))))throw new SecurityException("Unapproved downgrade");
  Path dir=updates.resolve(version);
  if(Files.isSymbolicLink(dir)||Files.isSymbolicLink(dir.resolve("update.properties"))||
     Files.isSymbolicLink(dir.resolve("update.sig"))||Files.isSymbolicLink(dir.resolve("server-manager-"+version+".jar")))
   throw new SecurityException("Linked runner package");
  if(Files.size(dir.resolve("update.properties"))>65536 || Files.size(dir.resolve("update.sig"))!=64)
   throw new SecurityException("Invalid runner update metadata size");
  byte[] manifest=Files.readAllBytes(dir.resolve("update.properties"));
  Signature verifier=Signature.getInstance("Ed25519");verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Files.readAllBytes(packageHome.resolve("update-public-key.der")))));verifier.update(manifest);
  if(!verifier.verify(Files.readAllBytes(dir.resolve("update.sig"))))throw new SecurityException("Runner update signature mismatch");
  Properties p=new Properties();
  try{p.load(new ByteArrayInputStream(manifest));}
  catch(IllegalArgumentException invalid){throw new SecurityException("Invalid runner update manifest",invalid);}
  if(!version.equals(p.getProperty("version"))||!"1".equals(p.getProperty("protocol"))||!("server-manager-"+version+".jar").equals(p.getProperty("file")))throw new SecurityException("Invalid runner update manifest");
  Path jar=dir.resolve(p.getProperty("file"));long size=Long.parseLong(p.getProperty("size",""));if(size<1||size>150L*1024*1024||Files.size(jar)!=size)throw new SecurityException("Runner update size mismatch");
  MessageDigest hash=MessageDigest.getInstance("SHA-256");try(InputStream input=Files.newInputStream(jar)){byte[] b=new byte[65536];for(int n;(n=input.read(b))!=-1;)hash.update(b,0,n);}
  if(!HexFormat.of().formatHex(hash.digest()).equals(p.getProperty("sha256")))throw new SecurityException("Runner update hash mismatch");return jar;
 }
 /** Failures of the staged package itself (signature, manifest, size, hash, its own missing files). Key or pointer IO is not. */
 static boolean packageRejected(Exception failure){
  return failure instanceof SecurityException || failure instanceof SignatureException || failure instanceof NumberFormatException
   || (failure instanceof NoSuchFileException missing && missing.getFile()!=null && Path.of(missing.getFile()).toAbsolutePath().normalize().startsWith(updates));
 }
 /** Supervisor-side handoff trouble that says nothing about the package: kept apart from update-error.txt, pending untouched. */
 static void handoffError(Throwable failure){try{atomic(home.resolve("handoff-error.txt"),failure.getClass().getSimpleName()+": "+failure.getMessage());}catch(IOException ignored){}}
 // A long scheduling gap (including suspend) is not CPU time spent trying to start.
 // Neither a wall-clock correction nor a stopped monotonic clock consumes the budget.
 static final class Budget {
  long previous,wall,elapsed;
  Budget(long now,long utc){previous=now;wall=utc;}
  boolean tick(long now,long utc){
   long delta=now-previous,real=utc-wall;previous=now;wall=utc;
   if(delta<0 || delta>2_000_000_000L || real<0 || real>2000)return false;
   elapsed+=delta;return true;
  }
  long seconds(){return TimeUnit.NANOSECONDS.toSeconds(elapsed);}
 }
 static Budget clock(){return new Budget(System.nanoTime(),System.currentTimeMillis());}
 static final int MAX_FAILURES=3;
 // Seconds. A version that has worked gets one more attempt after each rest. A controller that is not ready after
 // so much waking time is ended. This program cannot be updated remotely, so it never gives up on its own.
 static final long REST=Long.getLong("runner.rest.seconds",300),HANG=Long.getLong("runner.hang.seconds",600);
 static Path file(String name){return updates.resolve(name+".txt");}
 static String pointer(String name,String fallback)throws IOException{
  String value=record(file(name));
  try{compare(value,"0.0.0");return value;}catch(IllegalArgumentException absentOrDamaged){return fallback;}
 }
 /** Only for people to read. A full disk or a locked file must not keep the runner from starting. */
 static void report(String version,String phase,String reason,int count){
  String state=version+"|"+phase+"|"+reason+"|"+count;
  try{if(!state.equals(record(file("recovery"))))atomic(file("recovery"),state);}catch(IOException failure){handoffError(failure);}
 }
 static void clearMatch(Path path,String version)throws IOException{
  if(version.equals(record(path)))Files.deleteIfExists(path);
 }
 static String block(String version)throws IOException{
  compare(version,"0.0.0");
  String held=record(file("hold-"+version));
  if(!held.isEmpty())return held;
  return version.equals(record(home.resolve("failed-update-version.txt")))?"LEGACY":"";
 }
 static void hold(String version,String reason)throws IOException{
  if(!block(version).equals("REJECTED"))atomic(file("hold-"+version),reason);
  atomic(file("blocked"),version);
 }
 static void reject(String version,Exception error)throws IOException{
  hold(version,"REJECTED");
  String reason=error instanceof SignatureException?"SIGNATURE_INVALID":error instanceof NoSuchFileException?"PACKAGE_MISSING":
   error instanceof NumberFormatException?"MANIFEST_INVALID":switch(String.valueOf(error.getMessage())){
    case "Runner update signature mismatch" -> "SIGNATURE_INVALID";
    case "Runner update hash mismatch" -> "HASH_MISMATCH";
    case "Runner update size mismatch" -> "SIZE_MISMATCH";
    case "Invalid runner update metadata size","Invalid runner update manifest" -> "MANIFEST_INVALID";
    default -> "REJECTED";
   };
  if(!Files.exists(file("rejected-"+version)))atomic(file("rejected-"+version),reason);
  atomic(home.resolve("update-error.txt"),"Package rejected "+version+": "+reason);
 }
 static int failures(String version)throws IOException{
  String[] entry=record(file("startup-failures")).split("\\|");
  if(!entry[0].equals(version))return 0;
  try{return Math.clamp(Integer.parseInt(entry[1]),0,MAX_FAILURES);}catch(RuntimeException damaged){return 0;}
 }
 /** Wall clock, so a night asleep counts as rest. A clock that was set back never prolongs it. */
 static long restLeft()throws IOException{
  long since=(System.currentTimeMillis()-Files.getLastModifiedTime(file("startup-failures")).toMillis())/1000;
  return since<0?0:REST-since;
 }
 static boolean sameProcess(long pid,long started){
  return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).map(p->
   p.info().startInstant().map(t->started<0 || t.toEpochMilli()==started).orElse(true)).orElse(false);
 }
 static boolean controllerPresent()throws IOException{
  try{
   String[] id=record(file("controller")).split("\\|");
   if(sameProcess(Long.parseLong(id[0]),Long.parseLong(id[1])))return true;
  }catch(RuntimeException absentOrDamaged){} // The lease below decides.
  // The controller owns this independent lifetime lease even if its supervisor died.
  try(FileChannel c=FileChannel.open(home.resolve("controller.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
      FileLock lease=c.tryLock()){return lease==null;}
 }
 static Process start(Path jar,Path ready)throws IOException{
  ProcessBuilder builder=new ProcessBuilder(System.getProperty("java.home")+"/bin/java","-jar",jar.toString(),"--runner")
    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(home.resolve("logs/runner.log").toFile()));
  builder.environment().put("RUNNER_BOOTSTRAP_PROTOCOL","2"); // legacy rollback handshake
  builder.environment().put("RUNNER_RECOVERY_PROTOCOL","1");
  builder.environment().put("RUNNER_PACKAGE_HOME",packageHome.toString());
  builder.environment().put("SERVER_MANAGER_RUNNER_HOME",home.toString());
  builder.environment().put("SERVER_MANAGER_RUNNER_READY_FILE",ready.toString());
  child=builder.start();
  try{atomic(file("controller"),child.pid()+"|"+child.info().startInstant().map(t->t.toEpochMilli()).orElse(-1L));}
  catch(IOException failure){handoffError(failure);} // Keep supervising the live child.
  return child;
 }
 static boolean ready(Process process,Path signal,String version,int count)throws Exception{
  Budget wait=clock();boolean slow=false;
  while(process.isAlive()&&!Files.isRegularFile(signal,LinkOption.NOFOLLOW_LINKS)){
   Thread.sleep(slow?1000:500);
   wait.tick(System.nanoTime(),System.currentTimeMillis());
   if(!slow&&wait.seconds()>=90){
    // A paused or slow controller might already own a host, so for now it is only
    // watched. No competing controller is started and no retry attempt is spent.
    slow=true;
    report(version,"WAITING","READY_TIMEOUT",count);
   }
   if(wait.seconds()>=HANG){
    // Ready needs no manager, only this computer. Without an end here a hanging update would stay offline for good.
    // Ending it costs no game: it has not started any yet, and earlier ones live in the resident service.
    handoffError(new IOException("Runner "+version+" was not ready after "+HANG+" s and was ended"));
    process.destroy();if(!process.waitFor(30,TimeUnit.SECONDS))process.destroyForcibly().waitFor();
   }
  }
  if(!process.isAlive())return false;
  Budget settle=clock();
  while(process.isAlive()&&settle.seconds()<3){
   Thread.sleep(250);settle.tick(System.nanoTime(),System.currentTimeMillis());
  }
  return process.isAlive();
 }
 static void promote(String version,int failures)throws Exception{
  boolean trial=version.equals(pointer("trial",""));
  // A newer installer supersedes an old, non-approved active pointer only
  // after the bundled controller is ready. Never change an absent legacy pointer.
  if(version.equals(bundled)&&Files.exists(file("active"))&&!version.equals(pointer("active","")))atomic(file("active"),version);
  atomic(file("known-good"),version);
  if(compare(version,bundled)>=0)Files.deleteIfExists(file("rollback-active"));
  clearMatch(file("trial"),version);
  if(trial && !block(version).equals("REJECTED")){
   Files.deleteIfExists(file("hold-"+version));
   clearMatch(file("blocked"),version);
   clearMatch(home.resolve("failed-update-version.txt"),version);
  }
  report(version,"KNOWN_GOOD",failures==0?"READY":"RECOVERED",failures);
 }
 static String fallback(String bad)throws Exception{
  // Never infer consent to downgrade from a previous pointer. verified() enforces it.
  for(String name:List.of("known-good","previous")){
   String candidate;
   try{candidate=pointer(name,"");}catch(IllegalArgumentException malformed){continue;}
   if(candidate.isEmpty()||candidate.equals(bad)||!block(candidate).isEmpty())continue;
   try{verified(candidate);return candidate;}
   catch(Exception unusable){if(!packageRejected(unusable))handoffError(unusable);} // The installed version is always left.
  }
  if(bad.equals(bundled))throw new IllegalStateException("No safe runner fallback");
  return bundled;
 }
 /** What runs now matters more than its records, which fail for example on a full disk. */
 static String goBack(String bad,String reason,Exception rejected)throws Exception{
  String prior=fallback(bad);
  try{
   if(rejected==null)hold(bad,reason);else reject(bad,rejected);
   activate(prior);clearMatch(file("trial"),bad);
  }catch(IOException failure){handoffError(failure);}
  return prior;
 }
 static void consumeJournal()throws IOException{
  // Older controllers otherwise undo a completed swap on their first late
  // manager connection. Preserve the evidence; this supervisor owns the pointers.
  Path journal=updates.resolve("activation.json");
  if(Files.exists(journal))Files.move(journal,updates.resolve("supervised-activation.json"),
   StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
 }
 static String apply(String active)throws Exception{
  String pending=pointer("pending",active);
  if(compare(pending,active)<=0&&!approvedRollback(pending,active))return active;
  String held=block(pending);
  if(!held.isEmpty() && (!Set.of("LEGACY","DEFERRED","HOST_UNAVAILABLE","EARLY_EXIT","HANDOFF_IO").contains(held)
       ||!pending.equals(pointer("retry-approved","")))){
   Files.deleteIfExists(file("pending"));return active;
  }
  // A failed pointer write must not leave an earlier owner's consent reusable.
  // The version-specific hold itself stays until an actual successful launch.
  clearMatch(file("retry-approved"),pending);
  try{verified(pending);}
  catch(Exception failure){
   if(!packageRejected(failure))throw failure;
   reject(pending,failure);Files.deleteIfExists(file("pending"));clearMatch(file("retry-approved"),pending);
   return active;
  }
  atomic(file("previous"),active);
  atomic(file("trial"),pending);
  activate(pending);
  return pending;
 }
 static void finishSwap(String active)throws IOException{
  // Complete an interrupted commit only when active actually names the trial.
  if(!active.equals(pointer("trial","")))return;
  clearMatch(file("pending"),active);clearMatch(file("rollback-approved"),active);
  clearMatch(file("retry-approved"),active);
 }
 static void failedAttempt(String version,int count,String cause)throws Exception{
  atomic(file("startup-failures"),version+"|"+count+"|"+cause);
  report(version,"WAITING",cause,count);
  if(count<MAX_FAILURES)Thread.sleep(count==1?3000:10000);
 }
 static void locate()throws Exception{
  String configured=System.getenv("RUNNER_PACKAGE_HOME");
  packageHome=configured!=null?Path.of(configured).toAbsolutePath().normalize():Path.of(RunnerBootstrap.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath().getParent();
  home=Path.of(System.getenv().getOrDefault("SERVER_MANAGER_RUNNER_HOME",text(packageHome.resolve("runner-home.txt"),System.getProperty("user.home")+"/.servermanager-runner"))).toAbsolutePath().normalize();
  updates=home.resolve("updates");Files.createDirectories(updates);Files.createDirectories(home.resolve("logs"));
  bundled=text(packageHome.resolve("version.txt"),"0.0.0");compare(bundled,"0.0.0");
 }
 /** Supervises until nothing runs any more. Returns the seconds to rest before the next round, or -1 beside another supervisor. */
 static long run(boolean resume)throws Exception{
  try(FileChannel channel=FileChannel.open(home.resolve("runner.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);FileLock lock=channel.tryLock()){
   if(lock==null)return -1;
   String active=pointer("active",bundled);
   if(compare(active,bundled)<0 && !active.equals(pointer("rollback-active","")))active=bundled;
   if(controllerPresent()){
    // It lost its supervisor and keeps working. This one takes over when it ends.
    report(active,"WAITING","CONTROLLER_ALIVE",0);
    return 5;
   }
   if(resume && failures(active)>=MAX_FAILURES && !active.equals(pointer("trial","")) && block(active).isEmpty()){
    verified(active);Files.deleteIfExists(file("startup-failures"));
   }
   int immediateHandoffs=0;
   for(;;){
    // There is nothing to go back to from the installed version, so it is never on trial.
    boolean trial=!active.equals(bundled)&&active.equals(pointer("trial",""))&&!active.equals(pointer("known-good",""));
    int attempts=failures(active);
    if(attempts>=MAX_FAILURES&&!trial){
     String cause=record(file("startup-failures"));
     // Files that stay unreadable, for example locked by a virus scanner, are the one thing another version can help with.
     if(cause.endsWith("|IO")&&!active.equals(bundled)){active=fallback(active);continue;}
     // Otherwise this version has worked before: the computer may be full, overloaded or barely awake.
     long left=restLeft();
     if(left>0){report(active,"HELD",cause.endsWith("|HANDOFF_LIMIT")?"HANDOFF_LIMIT":"RETRY_LIMIT",attempts);return left;}
     attempts=MAX_FAILURES-1;
    }
    if(attempts>=MAX_FAILURES){
     String cause=record(file("startup-failures"));
     active=goBack(active,cause.endsWith("|HOST_UNAVAILABLE")?"HOST_UNAVAILABLE":cause.endsWith("|IO")?"HANDOFF_IO":"EARLY_EXIT",null);
     continue;
    }
    Path jar;
    try{
     if(!active.equals(bundled)&&block(active).equals("REJECTED"))throw new SecurityException("Rejected runner package");
     jar=verified(active);
    }catch(Exception failure){
     if(!packageRejected(failure)){handoffError(failure);failedAttempt(active,attempts+1,"IO");continue;}
     active=goBack(active,null,failure);continue;
    }
    try{finishSwap(active);consumeJournal();}catch(IOException failure){handoffError(failure);} // Neither decides what runs.
    report(active,trial?"TRIAL":"STARTING",attempts==0?"START":"RETRY",attempts);
    Path signal=home.resolve("ready-"+UUID.randomUUID());
    Process process;
    try{process=start(jar,signal);}
    catch(IOException failure){
     handoffError(failure);
     failedAttempt(active,attempts+1,"IO");continue;
    }
    boolean healthy=ready(process,signal,active,attempts);
    boolean signalled=healthy||Files.isRegularFile(signal,LinkOption.NOFOLLOW_LINKS);
    try{
     Files.deleteIfExists(signal);
     // An update proves itself in its first minute. One that ends before can still go back.
     if(healthy&&!trial)promote(active,attempts);
    }catch(IOException failure){handoffError(failure);} // Storage trouble must not kill a live controller.
    Budget uptime=clock();
    while(process.isAlive()&&uptime.seconds()<60){
     process.waitFor(1,TimeUnit.SECONDS);
     uptime.tick(System.nanoTime(),System.currentTimeMillis());
    }
    if(uptime.seconds()>=60){
     try{if(healthy&&trial)promote(active,attempts);Files.deleteIfExists(file("startup-failures"));}catch(IOException failure){handoffError(failure);}
     attempts=0;
    }
    int exit=process.waitFor();child=null;
    try{Files.deleteIfExists(file("controller"));}catch(IOException failure){handoffError(failure);}
    // A ready controller may explicitly hand off before our final settle tick.
    // Do not promote an unproven trial or interpret an unsolicited exit as a handoff.
    if(exit==75 && (healthy || signalled&&!trial)){
     if(uptime.seconds()>=60)immediateHandoffs=0;
     // The application can exit 75 for an ordinary supervised restart as well.
     if(++immediateHandoffs>MAX_FAILURES){
      atomic(file("startup-failures"),active+"|"+MAX_FAILURES+"|HANDOFF_LIMIT");
      immediateHandoffs=0;continue;
     }
     try{
      String next=apply(active);
      if(!next.equals(active)){Files.deleteIfExists(file("startup-failures"));immediateHandoffs=0;}
      active=next;
     }catch(Exception failure){
      handoffError(failure);report(active,"WAITING","IO",0);
      active=pointer("active",active);
      if(active.equals(pointer("trial","")))continue;
      String pending=pointer("pending","");
      if(!pending.isEmpty())hold(pending,"HANDOFF_IO");
      Thread.sleep(2000);
     }
     continue;
    }
    failedAttempt(active,attempts+1,exit==3?"HOST_UNAVAILABLE":healthy?"PROCESS_EXIT":"EARLY_EXIT");
   }
  }
 }
 /** The installer replaces the folder this program runs from. On Windows that needs the end of this program. */
 static boolean installing(){
  Path file=home.resolve("setup.lock");if(!Files.exists(file))return false;
  try(FileChannel channel=FileChannel.open(file,StandardOpenOption.WRITE);FileLock free=channel.tryLock()){return free==null;}
  catch(IOException unknown){return false;}
 }
 /** Holds no lock, so --resume, a start by hand and the installer work meanwhile. */
 static void rest(long seconds)throws InterruptedException{
  long now=System.nanoTime(),utc=System.currentTimeMillis();boolean seen=false;
  while(System.nanoTime()-now<seconds*1_000_000_000L && System.currentTimeMillis()-utc<seconds*1000){
   Thread.sleep(500);
   // Twice in a row: an installer that only finds a working controller lets go at once.
   boolean busy=installing();if(busy&&seen&&(child==null||!child.isAlive()))System.exit(0);
   seen=busy;
  }
 }
 public static void main(String[] args)throws Exception{
  if(args.length>1 || args.length==1&&!"--resume".equals(args[0]))throw new IllegalArgumentException("Unknown runner option");
  locate();
  Runtime.getRuntime().addShutdownHook(new Thread(()->{Process active=child;if(active!=null&&active.isAlive()){active.destroy();try{active.waitFor();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}}}));
  // On Windows nothing starts this program again before the next login, so no trouble may end it.
  String told="";
  for(boolean first=true;;first=false){
   long rest=10;String why;
   try{rest=run(first&&args.length==1);why=rest<0?"another supervisor is active":record(file("recovery"));}
   catch(Exception | Error failure){handoffError(failure);why=failure.toString();}
   if(rest<0){if(first)throw new IllegalStateException("Runner is already active");rest=5;}
   if(!why.equals(told))System.out.println(java.time.Instant.now()+" No runner started by this supervisor ("+why+"). It keeps trying, next in "+rest+" s.");
   told=why;rest(rest);
  }
 }
}
