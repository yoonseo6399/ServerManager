#!/bin/bash
# Isolated end-to-end check of transfer recovery using real web UI, virtual passkey and a paired runner.
# Disposable profile, certificate and runner home under /tmp; never touches the production profile, relays or DNS.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
if lsof -nP -iTCP:8797 -sTCP:LISTEN >/dev/null 2>&1; then echo 'Test port 8797 is busy.' >&2; exit 1; fi
export SM_AGENT_E2E_HOME="$(mktemp -d /tmp/servermanager-agent-cli.XXXXXX)"
export SM_AGENT_E2E_JAVA="$(/usr/libexec/java_home -v 21)/bin/java"
export SM_AGENT_E2E_JAR="$SM_AGENT_E2E_HOME/candidate.jar"
cp "$PWD/build/libs/server-manager-$(cat VERSION).jar" "$SM_AGENT_E2E_JAR"
keytool="${SM_AGENT_E2E_JAVA%/java}/keytool"
"$keytool" -genkeypair -alias fixture -keyalg RSA -storetype PKCS12 -keystore "$SM_AGENT_E2E_HOME/tls.p12" -storepass fixture-only-password -keypass fixture-only-password -dname CN=localhost -ext SAN=dns:localhost -validity 2 >/dev/null 2>&1
# PEM copy of the fixture certificate so Node-side TLS checks verify against it instead of disabling verification.
"$keytool" -exportcert -rfc -alias fixture -keystore "$SM_AGENT_E2E_HOME/tls.p12" -storepass fixture-only-password -file "$SM_AGENT_E2E_HOME/tls.pem" >/dev/null 2>&1
"$keytool" -importkeystore -srckeystore "${SM_AGENT_E2E_JAVA%/bin/java}/lib/security/cacerts" -srcstorepass changeit -destkeystore "$SM_AGENT_E2E_HOME/tls.p12" -deststorepass fixture-only-password -deststoretype PKCS12 -noprompt >/dev/null 2>&1
cat >"$SM_AGENT_E2E_HOME/test.properties" <<EOF
spring.config.import=
server.address=127.0.0.1
server.port=8797
server-manager.public-origin=https://localhost:8797
server-manager.agent-api.enabled=true
server.ssl.enabled=true
server.ssl.key-store=file:$SM_AGENT_E2E_HOME/tls.p12
server.ssl.key-store-password=fixture-only-password
server.ssl.key-store-type=PKCS12
server.servlet.session.cookie.name=SMSESSION
server.servlet.session.cookie.same-site=strict
spring.task.scheduling.pool.size=3
EOF
SERVER_MANAGER_DATA="$SM_AGENT_E2E_HOME/profiles" SERVER_MANAGER_HOME="$SM_AGENT_E2E_HOME/manager" "$SM_AGENT_E2E_JAVA" -jar "$SM_AGENT_E2E_JAR" --spring.config.location="file:$SM_AGENT_E2E_HOME/test.properties" >"$SM_AGENT_E2E_HOME/manager.log" 2>&1 &
manager_pid=$!
cleanup(){
 kill -TERM "$manager_pid" 2>/dev/null || true; wait "$manager_pid" 2>/dev/null || true
 # The manager and runner register keep-alive launchd game-host jobs; remove only the ones pointing into this fixture.
 for label in $(launchctl list | awk '/local\.servermanager\.game-host\./{print $3}'); do
  if launchctl print "gui/$(id -u)/$label" 2>/dev/null | grep -qF "$SM_AGENT_E2E_HOME"; then launchctl remove "$label" || true; fi
 done
}
trap cleanup EXIT
ready=false
for attempt in $(seq 1 60); do
 if curl -kfsS https://localhost:8797/api/auth/session >/dev/null 2>&1; then ready=true; break; fi
 if ! kill -0 "$manager_pid" 2>/dev/null; then tail -50 "$SM_AGENT_E2E_HOME/manager.log"; exit 1; fi
 sleep 1
done
if [ "$ready" != true ]; then echo 'Isolated manager did not start.' >&2; exit 1; fi
(cd frontend && node node_modules/@playwright/test/cli.js test --config playwright.agent-cli.config.ts transfer-recovery.spec.ts "$@")
echo "Transfer recovery fixture results: $SM_AGENT_E2E_HOME (no production profile used)"
