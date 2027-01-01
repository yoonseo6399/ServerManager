#!/usr/bin/env python3
"""Going back to a manager with a lower credential limit while more credentials than that are active.

Starts the real packaged managers one after another on the same isolated data: this build, each older JAR, this build again.
Every one must start, list all credentials as active and accept every token. The older one only refuses to issue more.
Everything lives in one new folder under /private/tmp. HTTPS goes to a closed local port, so no real host is reached.

Usage: ./gradlew bootJar && python3 -I scripts/test-credential-limit-rollback.py OLDER.jar [OLDER.jar …]
"""
import datetime, hashlib, json, os, secrets, signal, socket, struct, subprocess, sys, tempfile, time, urllib.error, urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
JAR = Path(os.environ.get("SM_AGENT_JAR") or REPO / f"build/libs/server-manager-{(REPO / 'VERSION').read_text().strip()}.jar")
PORT, LIMIT, OLD_LIMIT, MADE = 8791, 40, 20, 26
failures = []
def check(name, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + name + (f" — {detail}" if detail else ""), flush=True)
    if not ok: failures.append(name)


def main():
    older = [Path(a).resolve() for a in sys.argv[1:]]
    if not older or not all(j.is_file() for j in (JAR, *older)): sys.exit("Usage: test-credential-limit-rollback.py OLDER.jar [OLDER.jar …], after ./gradlew bootJar")
    with socket.socket() as s:
        if s.connect_ex(("127.0.0.1", PORT)) == 0: sys.exit(f"Test port {PORT} is busy.")
    os.umask(0o077)
    home = Path(tempfile.mkdtemp(prefix="smlimit.", dir="/private/tmp" if Path("/private/tmp").is_dir() else "/tmp")).resolve()
    java = str(Path(subprocess.check_output(["/usr/libexec/java_home", "-v", "21"], text=True).strip()) / "bin/java") if sys.platform == "darwin" else os.environ["JAVA_HOME"] + "/bin/java"
    admin = home / "admin"; admin.mkdir(0o700)
    (home / "test.properties").write_text(f"server.address=127.0.0.1\nserver.port={PORT}\nserver-manager.public-origin=\nserver-manager.agent-api.enabled=true\nspring.task.scheduling.pool.size=3\n")

    def local(*args):
        """The same bounded argv message that `sm-agent local` sends, without a new Java process each time."""
        with socket.socket(socket.AF_UNIX) as s:
            s.settimeout(40); s.connect(str(admin / "admin.sock"))
            data = json.dumps(args).encode(); s.sendall(struct.pack(">i", len(data)) + data)
            stream = s.makefile("rb"); return json.loads(stream.read(struct.unpack(">i", stream.read(4))[0]))
    def start(jar):
        log = open(home / "manager.log", "ab")
        process = subprocess.Popen([java, "-Xmx512m", f"-Duser.home={home}", "-Dhttps.proxyHost=127.0.0.1", "-Dhttps.proxyPort=9", "-Dhttp.proxyHost=127.0.0.1", "-Dhttp.proxyPort=9",
            "-jar", str(jar), f"--spring.config.location=file:{home / 'test.properties'}"], cwd=home, stdout=log, stderr=log,
            env={"PATH": "/usr/bin:/bin:/usr/sbin:/sbin", "HOME": str(home), "LANG": "en_US.UTF-8", "SERVER_MANAGER_LOCAL_ADMIN_DIR": str(admin),
                 "SERVER_MANAGER_DATA": str(home / "data"), "SERVER_MANAGER_HOME": str(home / "manager"), "SERVER_MANAGER_GAME_HOST": "off"})
        for _ in range(120):
            if process.poll() is not None: raise RuntimeError("the isolated manager stopped: " + (home / "manager.log").read_text()[-3000:])
            try: return process, local("owners")["data"][0]["owner"]
            except (OSError, KeyError, struct.error, ValueError): time.sleep(0.5)
        raise RuntimeError("the isolated manager did not open its socket")
    def stop(process):
        process.send_signal(signal.SIGTERM)
        try: process.wait(40)
        except subprocess.TimeoutExpired: process.kill(); process.wait()
    def active(owner): return {r["id"] for r in local("credentials", "--owner", owner)["data"] if r["status"] == "ACTIVE"}
    def accepted(token):
        request = urllib.request.Request(f"http://127.0.0.1:{PORT}/api/agent/v1/whoami", headers={"Authorization": "Bearer " + token})
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=20) as r: return r.status == 200
        except urllib.error.HTTPError: return False
    def issue(owner, name): return local("issue-diagnostic", "--owner", owner, "--name", name, "--scopes", "import:plan", "--ttl", "1440", "--out", name + ".token")
    def version(jar): return jar.stem.replace("server-manager-", "")

    process = None
    try:
        process, owner = start(JAR)
        for i in range(MADE - 6):
            if not issue(owner, f"plan-{i}")["ok"]: raise RuntimeError("the first credentials could not be issued")
        stop(process); process = None
        # Discord grants need a connected bot to issue. These records have exactly the stored form of each kind.
        file = next((home / "data").rglob("credentials.json")); stored = json.loads(file.read_text()); tokens = {}
        peer, guild, forum = "1700000000000000001", "1324016411466797108", "1586733212514787338"
        threads = [str(1700000000000000100 + i) for i in range(10)]
        now = datetime.datetime.now(datetime.timezone.utc); at = lambda t: t.strftime("%Y-%m-%dT%H:%M:%SZ")
        def grant(version, access, channel, thread=()): return dict(guildId=guild, channelId=channel, threadIds=list(thread), access=[f"{version}:user:{peer}:{a}" if version else a for a in access])
        kinds = [("forum-ten", ["forum-events"], grant("v5", ["forum-events"], forum, threads), False), ("forum-eight", ["forum-events"], grant("v4", ["forum-events"], forum, threads[:8]), False),
                 ("dm-send", ["dm-send"], grant("v2", ["dm-send"], peer), True), ("dm-read", ["dm-read", "events"], grant("v3", ["dm-read", "events"], peer), False),
                 ("channel", ["read", "send"], grant(None, ["read", "send"], "1700000000000000555"), True), ("dm-both", ["dm-read", "dm-send"], grant("v3", ["dm-read", "dm-send"], peer), False)]
        for name, scopes, one, forever in kinds:
            cid, secret = secrets.token_hex(16), secrets.token_urlsafe(32)
            stored["credentials"].append(dict(stored["credentials"][0], id=cid, name=name, tokenHash=hashlib.sha256(secret.encode()).hexdigest(), createdAt=at(now),
                expiresAt=None if forever else at(now + datetime.timedelta(hours=23)), scopes=["discord:" + s for s in scopes], noExpiry=forever, discord=[one]))
            tokens[cid] = f"sma1.{cid}.{secret}"
        file.write_text(json.dumps(stored))
        for f in admin.glob("*.token"): tokens[f.read_text().split(".")[1]] = f.read_text().strip()
        before = {c["id"]: c for c in stored["credentials"]}
        check(f"{MADE} credentials of every kind are prepared", len(tokens) == MADE)

        for jar in (JAR, *older, JAR):
            process, owner = start(jar); v = version(jar); new = jar == JAR
            status = local("status", "--owner", owner)["data"]
            check(f"{v} starts on the same data", status["agentApi"] is True and status.get("credentialLimit") == (LIMIT if new else None), f"limit told: {status.get('credentialLimit')}")
            check(f"{v} lists all {len(tokens)} as active", active(owner) == set(tokens))
            refused = [t.split(".")[1] for t in tokens.values() if not accepted(t)]
            check(f"{v} accepts every token", not refused, f"refused {len(refused)}" if refused else "")
            if not new:
                check(f"{v} issues no more above its limit", issue(owner, "over")["ok"] is False and not (admin / "over.token").exists())
                # A revocation makes the older program write the whole file again.
                gone = next(c for c in tokens if before[c]["scopes"] == ["import:plan"]); dead = tokens.pop(gone)
                check(f"{v} still revokes", local("revoke", "--owner", owner, "--id", gone)["ok"] and not accepted(dead) and active(owner) == set(tokens))
                now_stored = {c["id"]: c for c in json.loads(file.read_text())["credentials"]}
                check(f"{v} keeps every other record as it was", all(now_stored[c]["tokenHash"] == before[c]["tokenHash"] and now_stored[c]["expiresAt"] == before[c]["expiresAt"]
                    and [dict(g, access=sorted(g["access"]), threadIds=sorted(g["threadIds"])) for g in now_stored[c]["discord"]] == [dict(g, access=sorted(g["access"]), threadIds=sorted(g["threadIds"])) for g in before[c]["discord"]] for c in tokens))
            stop(process); process = None
        # Below the old limit the older program issues again, which needs no help from the newer one.
        process, owner = start(older[0])
        for c in [c for c in tokens if before[c]["scopes"] == ["import:plan"]][:len(tokens) - OLD_LIMIT + 1]:
            local("revoke", "--owner", owner, "--id", c); tokens.pop(c)
        check(f"{version(older[0])} issues again at {len(tokens)}", issue(owner, "again")["ok"] is True and len(active(owner)) == OLD_LIMIT)
        stop(process); process = None
        text = (home / "manager.log").read_text()
        check("no token in any log", "sma1." not in text)
    finally:
        if process is not None: stop(process)
    print(f"{'FAILED: ' + ', '.join(failures) if failures else 'ALL PASSED'} ({home})")
    sys.exit(1 if failures else 0)


if __name__ == "__main__": main()
