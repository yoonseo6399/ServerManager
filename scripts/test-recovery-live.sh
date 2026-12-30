#!/bin/bash
# Isolated end-to-end check of everything that has to come back by itself: a killed manager or runner, silent and lost connections,
# interrupted transfers and damaged files. Uses the installed programs' own supervisors, the real web page with a virtual passkey, a paired
# runner and a stand-in game. Homes, certificate and signing key are disposable; no production profile, relay, DNS or download is used.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
# Each of the seven tests uses four ports from here on, and one 17000 higher for its game.
export SM_RECOVERY_PORT="${SM_RECOVERY_PORT:-8810}"
for port in $(seq "$SM_RECOVERY_PORT" $((SM_RECOVERY_PORT+27))); do
 if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then echo "Test port $port is busy." >&2; exit 1; fi
done
jar="$PWD/build/libs/server-manager-$(cat VERSION).jar"
bin="${JAVA_HOME:-$(/usr/libexec/java_home -v 21)}/bin"
export SM_RECOVERY_JAVA="$bin/java"
SM_RECOVERY_HOME="$(mktemp -d /tmp/servermanager-recovery.XXXXXX)"
export SM_RECOVERY_HOME
cleanup(){
 # Resident hosts are launchd jobs that would be started again for ever; only those of this fixture have its folder in their command line.
 for label in $(launchctl list | awk '/local\.servermanager\.game-host\./{print $3}'); do
  if launchctl print "gui/$(id -u)/$label" 2>/dev/null | grep -qF "$SM_RECOVERY_HOME"; then launchctl remove "$label" || true; fi
 done
 pkill -KILL -f "$SM_RECOVERY_HOME/" 2>/dev/null || true
}
trap cleanup EXIT
resources="$SM_RECOVERY_HOME/Server Manager.app/Contents/Resources"; package="$SM_RECOVERY_HOME/runner-package"; classes="$SM_RECOVERY_HOME/classes"
mkdir -p "$resources" "$package" "$classes/app" "$classes/runner" "$classes/game" "$SM_RECOVERY_HOME/keys"
cp "$jar" "$resources/server-manager.jar"; cp -c "$resources/server-manager.jar" "$package/server-manager.jar" 2>/dev/null || cp "$jar" "$package/server-manager.jar"
unzip -p "$jar" BOOT-INF/classes/app-version.txt | tee "$resources/version.txt" >"$package/version.txt"
cp config/application.properties.example "$resources/"
"$bin/java" packaging/bootstrap/Keygen.java "$SM_RECOVERY_HOME/keys" "$resources/update-public-key.der"; cp "$resources/update-public-key.der" "$package/"
"$bin/javac" --release 21 -d "$classes/app" packaging/bootstrap/Bootstrap.java
"$bin/jar" --create --file "$resources/bootstrap.jar" --main-class Bootstrap -C "$classes/app" .
"$bin/javac" --release 21 -d "$classes/runner" packaging/runner/RunnerBootstrap.java
"$bin/jar" --create --file "$package/runner-bootstrap.jar" --main-class RunnerBootstrap -C "$classes/runner" .
"$bin/javac" --release 21 -d "$classes/game" frontend/recovery-live-tests/StandInGame.java
"$bin/jar" --create --file "$SM_RECOVERY_HOME/stand-in.jar" --main-class StandInGame -C "$classes/game" .
"$bin/keytool" -genkeypair -alias fixture -keyalg RSA -storetype PKCS12 -keystore "$SM_RECOVERY_HOME/tls.p12" -storepass fixture-only-password -keypass fixture-only-password -dname CN=localhost -ext SAN=dns:localhost -validity 2 >/dev/null 2>&1
result=0
(cd frontend && node node_modules/@playwright/test/cli.js test --config playwright.recovery-live.config.ts "$@") || result=$?
if [ "$result" = 0 ]; then cleanup; rm -rf "$SM_RECOVERY_HOME"; else echo "Logs of the failed run: $SM_RECOVERY_HOME" >&2; fi
exit "$result"
