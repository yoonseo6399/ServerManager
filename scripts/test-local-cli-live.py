#!/usr/bin/env python3
"""Isolated end-to-end check of `sm-agent local`: the packaged app, its real socket and real child processes.

Everything lives in one new folder under /private/tmp. The manager trusts only a certificate made for this run and sends
HTTPS through the fixture proxy below, so it can reach neither Mojang nor any other real host; every "official" file is a
tiny fixture. No production profile, launchd job, account, runner or public port is used.

Usage: ./gradlew bootJar && python3 -I scripts/test-local-cli-live.py [evidence.txt]
"""
from concurrent.futures import ThreadPoolExecutor
import hashlib, io, json, os, re, shutil, signal, socket, ssl, stat, subprocess, sys, tempfile, threading, time, zipfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
JAR = Path(os.environ.get("SM_AGENT_JAR") or REPO / f"build/libs/server-manager-{(REPO / 'VERSION').read_text().strip()}.jar")
PORT = 8797
HOSTS = ["piston-meta.mojang.com", "piston-data.mojang.com", "meta.fabricmc.net", "maven.fabricmc.net", "cdn.modrinth.com", "api.modrinth.com"]
GAME = '''import java.io.*;import java.nio.file.*;
public class Game{public static void main(String[] a)throws Exception{
 System.out.println("[00:00:00] [Server thread/INFO]: Starting fixture password=hunter2");
 Files.createDirectories(Path.of("world"));Files.writeString(Path.of("world/started.txt"),"x");
 System.out.println("[00:00:00] [Server thread/INFO]: Done (0.1s)! For help, type \\"help\\"");
 var in=new BufferedReader(new InputStreamReader(System.in));String l;while((l=in.readLine())!=null)if(l.strip().equals("stop"))break;
 System.out.println("[00:00:00] [Server thread/INFO]: Stopping the server");}}'''
FABRIC = '''import java.nio.file.*;
public class Installer{public static void main(String[] a)throws Exception{
 for(var n:new String[]{"server.jar","fabric-server-launch.jar"})try(var in=Installer.class.getResourceAsStream("/game.bin")){Files.copy(in,Path.of(n),StandardCopyOption.REPLACE_EXISTING);}
 System.out.println("fixture installer finished");}}'''

lines, failures = [], []
began_at = time.time()
def say(text):
    lines.append(text); print(f"{time.time() - began_at:5.1f}s {text}", flush=True)
def check(name, ok, detail=""):
    say(("PASS " if ok else "FAIL ") + name + (f" — {detail}" if detail else ""))
    if not ok: failures.append(name)


class Fixture:
    """HTTPS proxy that answers for the hosts above from [files] and refuses everything else."""
    def __init__(self, cert, key):
        self.files, self.served, self.refused = {}, [], []
        self.hold = threading.Event(); self.hold.set(); self.held = None
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); self.tls.load_cert_chain(cert, key)
        self.listener = socket.create_server(("127.0.0.1", 0)); self.port = self.listener.getsockname()[1]
        threading.Thread(target=self.accept, daemon=True).start()
    def accept(self):
        while True:
            try: connection, _ = self.listener.accept()
            except OSError: return
            threading.Thread(target=self.serve, args=(connection,), daemon=True).start()
    @staticmethod
    def head(connection):
        data = b""
        while b"\r\n\r\n" not in data:
            part = connection.recv(4096)
            if not part: return None
            data += part
        return data.split(b"\r\n")[0].decode()
    def serve(self, connection):
        try:
            with connection:
                first = self.head(connection)
                if not first: return
                method, target, _ = first.split(" "); host = target.rsplit(":", 1)[0]
                if method != "CONNECT" or host not in HOSTS:
                    self.refused.append(host); connection.sendall(b"HTTP/1.1 403 Refused\r\nContent-Length: 0\r\n\r\n"); return
                connection.sendall(b"HTTP/1.1 200 OK\r\n\r\n")
                with self.tls.wrap_socket(connection, server_side=True) as secure:
                    while (line := self.head(secure)):
                        url = f"https://{host}{line.split(' ')[1]}"; body = self.files.get(url)
                        if url == self.held: self.hold.wait(60)
                        self.served.append(url)
                        status = "200 OK" if body is not None else "404 Not Found"
                        secure.sendall(f"HTTP/1.1 {status}\r\nContent-Length: {len(body or b'')}\r\n\r\n".encode() + (body or b""))
        except (OSError, ValueError): pass


def main():
    if not JAR.is_file(): sys.exit(f"{JAR} is missing. Run ./gradlew bootJar first.")
    with socket.socket() as s:
        if s.connect_ex(("127.0.0.1", PORT)) == 0: sys.exit(f"Test port {PORT} is busy.")
    os.umask(0o077)
    home = Path(tempfile.mkdtemp(prefix="smcli.", dir="/private/tmp" if Path("/private/tmp").is_dir() else "/tmp")).resolve()
    java_home = Path(subprocess.check_output(["/usr/libexec/java_home", "-v", "21"], text=True).strip()) if sys.platform == "darwin" else Path(os.environ["JAVA_HOME"])
    tool = lambda name: str(java_home / "bin" / name)
    admin = home / "admin"; admin.mkdir(0o700)
    build = home / "fixture"; build.mkdir()
    def run(*command, **options): return subprocess.run([str(c) for c in command], check=True, capture_output=True, **options)

    # ---- fixtures
    (build / "Game.java").write_text(GAME); (build / "Installer.java").write_text(FABRIC)
    run(tool("javac"), "-d", build, build / "Game.java", build / "Installer.java")
    run(tool("jar"), "--create", "--file", build / "game.jar", "--main-class", "Game", "-C", build, "Game.class")
    game = (build / "game.jar").read_bytes(); (build / "game.bin").write_bytes(game)
    run(tool("jar"), "--create", "--file", build / "installer.jar", "--main-class", "Installer", "-C", build, "Installer.class", "-C", build, "game.bin")
    installer = (build / "installer.jar").read_bytes()
    run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=fixture", "-addext",
        "subjectAltName=" + ",".join("DNS:" + h for h in HOSTS), "-keyout", build / "key.pem", "-out", build / "cert.pem")
    run(tool("keytool"), "-importcert", "-noprompt", "-alias", "fixture", "-file", build / "cert.pem", "-keystore", build / "trust.p12", "-storetype", "PKCS12", "-storepass", "fixture-only")
    web = Fixture(build / "cert.pem", build / "key.pem")
    def put(url, value): web.files[url] = value if isinstance(value, bytes) else json.dumps(value).encode()
    sha1 = lambda b: hashlib.sha1(b).hexdigest()
    versions = ["1.21.1", "1.21.2", "1.21.3"]
    put("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json", {"versions": [{"id": v, "type": "release", "url": f"https://piston-meta.mojang.com/v/{v}.json"} for v in versions]})
    for v in versions:
        # 1.21.3 is announced with a hash its file does not have.
        put(f"https://piston-meta.mojang.com/v/{v}.json", {"id": v, "javaVersion": {"majorVersion": 21}, "downloads": {"server": {
            "url": f"https://piston-data.mojang.com/{v}/server.jar", "sha1": sha1(game if v != "1.21.3" else b"other"), "size": len(game)}}})
        put(f"https://piston-data.mojang.com/{v}/server.jar", game)
    put("https://meta.fabricmc.net/v2/versions/game", [{"version": "1.21.1", "stable": True}])
    put("https://meta.fabricmc.net/v2/versions/loader/1.21.1", [{"loader": {"version": "0.16.0", "stable": True}}])
    tool_url = "https://maven.fabricmc.net/net/fabricmc/fabric-installer/1.0.0/fabric-installer-1.0.0.jar"
    put("https://meta.fabricmc.net/v2/versions/installer", [{"url": tool_url, "stable": True}])
    put(tool_url, installer); put(tool_url + ".sha256", hashlib.sha256(installer).hexdigest().encode())
    mod_file = io.BytesIO()
    with zipfile.ZipFile(mod_file, "w") as z: z.writestr("fabric.mod.json", json.dumps({"schemaVersion": 1, "id": "fixture", "version": "1", "environment": "*"}))
    mod = mod_file.getvalue(); mod_url = "https://cdn.modrinth.com/data/AAAAAAAA/versions/BBBBBBBB/fixture.jar"; put(mod_url, mod)
    def archive(name, files):
        with zipfile.ZipFile(build / name, "w") as z:
            for path, data in files.items(): z.writestr(path, data)
        return build / name
    ready = {"server.jar": game, "server.properties": "level-name=world\nmotd=kept\n", "world/level.dat": "old world",
             "server-manager-runtime.json": json.dumps({"loader": "Vanilla", "minecraft": "1.21.1", "loaderVersion": "1.21.1", "requiredJava": 21})}
    archive("server.zip", ready); archive("evil.zip", {**ready, "../outside.txt": "x"})
    archive("pack.mrpack", {"modrinth.index.json": json.dumps({"formatVersion": 1, "game": "minecraft", "versionId": "1", "name": "Fixture Pack",
        "dependencies": {"minecraft": "1.21.1", "fabric-loader": "0.16.0"}, "files": [{"path": "mods/fixture.jar", "fileSize": len(mod),
        "hashes": {"sha1": sha1(mod), "sha512": hashlib.sha512(mod).hexdigest()}, "downloads": [mod_url]}]}), "overrides/config/kept.txt": "from pack"})

    # ---- manager and client
    clean = {"PATH": "/usr/bin:/bin:/usr/sbin:/sbin", "HOME": str(home), "LANG": "en_US.UTF-8", "SERVER_MANAGER_LOCAL_ADMIN_DIR": str(admin)}
    (home / "test.properties").write_text(f"server.address=127.0.0.1\nserver.port={PORT}\nserver-manager.public-origin=\nserver-manager.agent-api.enabled=false\nspring.task.scheduling.pool.size=3\n")
    def launch():
        log = open(home / "manager.log", "ab")
        return subprocess.Popen([tool("java"), "-Xmx512m", f"-Duser.home={home}", "-Dhttps.proxyHost=127.0.0.1", f"-Dhttps.proxyPort={web.port}", "-Dhttp.proxyHost=127.0.0.1", f"-Dhttp.proxyPort={web.port}",
            f"-Djavax.net.ssl.trustStore={build / 'trust.p12'}", "-Djavax.net.ssl.trustStorePassword=fixture-only", "-jar", str(JAR), f"--spring.config.location=file:{home / 'test.properties'}"],
            cwd=home, stdout=log, stderr=log, env={**clean, "SERVER_MANAGER_DATA": str(home / "data"), "SERVER_MANAGER_HOME": str(home / "manager"), "SERVER_MANAGER_GAME_HOST": "off"})
    printed = []
    def cli(*args, want=0):
        done = subprocess.run([str(REPO / "scripts/sm-agent"), "local", *map(str, args)], capture_output=True, text=True, env={**clean, "SM_AGENT_JAR": str(JAR), "JAVA": tool("java")}, timeout=150)
        printed.append(done.stdout)
        shown = " ".join(a if not re.fullmatch(r"[0-9a-f-]{36}@\d+", str(a)) else "OWNER" for a in map(str, args))
        try: reply = json.loads(done.stdout)
        except ValueError: reply = {}
        good = done.returncode == want and reply.get("ok") is (want == 0)
        say(f"{'ok  ' if good else 'FAIL'} exit {done.returncode} | sm-agent local {shown}" + ("" if want == 0 and good else f"  → {reply.get('error')}: {reply.get('message')}"))
        if not good: failures.append(shown); say(done.stdout[:1500] + done.stderr[:500])
        return reply.get("data") or {}
    def ready_owner(process):
        for _ in range(40):
            if process.poll() is not None: raise RuntimeError("the isolated manager stopped: " + (home / "manager.log").read_text()[-3000:])
            if (admin / "admin.sock").exists():
                done = subprocess.run([str(REPO / "scripts/sm-agent"), "local", "owners"], capture_output=True, text=True, env={**clean, "SM_AGENT_JAR": str(JAR), "JAVA": tool("java")})
                if done.returncode == 0: return json.loads(done.stdout)["data"]
            time.sleep(0.5)
        raise RuntimeError("the isolated manager did not open its socket")
    def state(owner, server, wanted, seconds=30):
        end = time.time() + seconds
        while time.time() < end:
            now = next((r["state"] for r in cli("instances", "--owner", owner) if r["id"] == server), None)
            if now == wanted: return True
            time.sleep(0.5)
        return False

    manager = launch()
    try:
        accounts = ready_owner(manager); owner = accounts[0]["owner"]
        me = ("--owner", owner)
        check("socket is private", stat.S_IMODE((admin / "admin.sock").stat().st_mode) == 0o600 and stat.S_IMODE(admin.stat().st_mode) == 0o700)
        with ThreadPoolExecutor(3) as pool: list(pool.map(lambda c: cli(c, *me), ("status", "capacity", "instances", "runners", "jobs", "audit", "system-logs", "transfer-alerts", "credentials")))
        check("versions come from the catalog", cli("versions", *me, "--loader", "Vanilla").get("versions") == versions)
        cli("help"); cli("create", "--help"); cli("create", *me, "--name", "x", want=2); cli("shell", want=2)
        new = ("--loader", "Vanilla", "--loader-version", "1.21.1", "--minecraft", "1.21.1", "--memory", "512")
        plan = cli("create", *me, "--name", "Alpha", *new, "--install", "--plan")
        check("plan creates nothing", plan.get("executed") is False and not cli("instances", *me))

        def started_and_stopped(name, server, between=lambda: None):
            cli("start", *me, "--id", server); check(name + " runs", state(owner, server, "RUNNING")); between()
            cli("stop", *me, "--id", server); check(name + " stopped", state(owner, server, "STOPPED"))

        def created():
            cli("create", *me, "--name", "Alpha", *new, "--install", want=6)
            job = cli("create", *me, "--name", "Alpha", *new, "--install", "--accept-eula", "--wait", "60").get("job", {})
            check("created server is installed and stopped", job.get("installed") is True and job.get("instanceState") == "STOPPED")
            cli("create", *me, "--name", "Alpha", *new, "--accept-eula", want=6)
            def look():
                text = json.dumps(cli("logs", *me, "--id", job.get("instanceId"), "--limit", "50"))
                check("logs show the start and hide the password", "Done (0.1s)" in text and "hunter2" not in text)
                ports = subprocess.run(["lsof", "-nP", "-a", "-p", str(manager.pid), "-iTCP", "-sTCP:LISTEN", "-Fn"], capture_output=True, text=True).stdout
                listening = sorted({l[1:] for l in ports.splitlines() if l.startswith("n")})
                check("only loopback ports are open", bool(listening) and all(p.startswith(("127.0.0.1:", "[::1]:", "localhost:")) for p in listening), ", ".join(listening))
            started_and_stopped("Alpha", job.get("instanceId"), look)

        def archived():
            staged = cli("stage", "--from", build / "server.zip"); cli("import-archive", *me, "--file", "server.zip", "--name", "Moved", "--plan")
            cli("import-archive", *me, "--file", "server.zip", "--name", "Moved", "--accept-eula", "--sha256", "0" * 64, "--wait", "60", want=6)
            job = cli("import-archive", *me, "--file", "server.zip", "--name", "Moved", "--memory", "512", "--accept-eula", "--sha256", staged.get("sha256"), "--wait", "60").get("job", {})
            folder = next((p for p in (home / "data").rglob("level.dat")), None)
            check("world and settings were kept", folder is not None and folder.read_text() == "old world" and "motd=kept" in (folder.parent.parent / "server.properties").read_text())
            started_and_stopped("Moved", job.get("instanceId"))
            evil = cli("stage", "--from", build / "evil.zip"); cli("import-archive", *me, "--file", "evil.zip", "--name", "Evil", "--accept-eula", "--sha256", evil.get("sha256"), want=6)
            (admin / "imports" / "link.zip").symlink_to(build / "server.zip"); cli("import-archive", *me, "--file", "link.zip", "--name", "Evil", "--plan", want=6)
            cli("import-archive", *me, "--file", "../fixture/server.zip", "--name", "Evil", "--plan", want=6)
            check("no file left the server folders", not list(home.rglob("outside.txt")))

        def packed():
            pack = cli("stage", "--from", build / "pack.mrpack"); cli("import-pack", *me, "--file", "pack.mrpack", "--plan")
            job = cli("import-pack", *me, "--file", "pack.mrpack", "--memory", "512", "--accept-eula", "--sha256", pack.get("sha256"), "--wait", "90").get("job", {})
            found = next(iter((home / "data").rglob("mods/fixture.jar")), None)
            check("pack files were downloaded and verified", found is not None and found.read_bytes() == mod and (found.parent.parent / "config/kept.txt").read_text() == "from pack")
            started_and_stopped("Fabric pack", job.get("instanceId"))
            broken = cli("create", *me, "--name", "Broken", "--loader", "Vanilla", "--minecraft", "1.21.3", "--loader-version", "1.21.3", "--install", "--accept-eula", "--wait", "60", want=6).get("job", {})
            check("wrong hash is not installed", broken.get("installed") is False and broken.get("instanceState") == "FAILED")
            cli("job-discard", *me, "--id", broken.get("id"), "--confirm", "Nope", want=6); cli("job-discard", *me, "--id", broken.get("id"), "--confirm", "Broken")

        # Three independent stories, also as a check of parallel requests.
        with ThreadPoolExecutor(3) as pool:
            for story in [pool.submit(f) for f in (created, archived, packed)]: story.result()

        # wait timeout, emergency command meanwhile, manager stopped in the middle of an install, retry
        web.held = "https://piston-data.mojang.com/1.21.2/server.jar"; web.hold.clear()
        slow = cli("create", *me, "--name", "Slow", "--loader", "Vanilla", "--minecraft", "1.21.2", "--loader-version", "1.21.2", "--install", "--accept-eula", "--wait", "1", want=9).get("job", {})
        began = time.time(); cli("revoke-all", *me, "--confirm", "yes"); check("emergency command is not held up", time.time() - began < 5, f"{time.time() - began:.1f}s")
        manager.send_signal(signal.SIGKILL); manager.wait(30); web.hold.set()
        cli("status", *me, want=7)
        check("a killed manager leaves its socket file", (admin / "admin.sock").exists())
        manager = launch(); ready_owner(manager); check("the next start takes the socket over", True)
        cut = cli("job", *me, "--id", slow.get("id"), want=0).get("job", {})
        check("a killed manager reports the job as interrupted", cut.get("state") == "INTERRUPTED", f"server {cut.get('instanceState')}, next {cut.get('next')}")
        again = cli("install", *me, "--id", slow.get("instanceId"), "--wait", "60").get("job", {}); check("the same server can be installed again", again.get("installed") is True)
        names = sorted(r["name"] for r in cli("instances", *me)); check("exactly the expected servers exist", names == ["Alpha", "Fixture Pack", "Moved", "Slow"], ", ".join(names))
        actions = [r["action"] for r in cli("audit", *me, "--limit", "300")]
        check("audit has the accepted changes", all(any(w in a for a in actions) for w in ("create name=Alpha", "import-archive", "import-pack", "job-discard", "revoke-all", "eula=accepted")))
        check("nothing printed a secret or a private folder", not any("hunter2" in p or str(home) in p for p in printed), "")
        check("only fixture hosts were reached", bool(web.served), f"{len(web.served)} fixture answers, refused: {sorted(set(web.refused)) or 'none'}")
    except Exception as problem:
        say(f"FAIL script: {type(problem).__name__}: {problem}"); failures.append("script")
    finally:
        web.hold.set()
        if manager.poll() is None: manager.terminate()
        try: manager.wait(40)
        except subprocess.TimeoutExpired: manager.kill(); check("manager stopped in time", False)
        left = [l for l in subprocess.run(["ps", "-axo", "pid=,command="], capture_output=True, text=True).stdout.splitlines() if str(home) in l]
        check("no fixture process is left", not left, "; ".join(left)[:300])
        web.listener.close()
        if failures: say(f"fixture kept for inspection: {home}")
        else: shutil.rmtree(home)
    say(f"RESULT {'FAILED: ' + '; '.join(failures) if failures else 'all passed'} ({sum(l.startswith('PASS') for l in lines)} checks, {sum(l.startswith(('ok ', 'FAIL exit')) for l in lines)} CLI calls)")
    if len(sys.argv) > 1: Path(sys.argv[1]).write_text("\n".join(lines).replace(str(home), "<fixture>") + "\n")
    sys.exit(1 if failures else 0)


main()
