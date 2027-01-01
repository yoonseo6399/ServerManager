# 관리 호스트의 로컬 CLI

관리 앱을 실행하는 OS 계정으로 SSH 로그인한 뒤 사용한다. 계정 자체가 권한이므로 로컬 명령에는 발급 토큰이나 만료 시간이 없다. 같은 UID로 실행되는 다른 프로세스도 이 권한을 쓸 수 있다. 신뢰하는 전용 계정에서만 켜고 소켓을 다른 사용자나 네트워크로 전달하지 않는다. 일반 HTTP 에이전트 토큰은 로컬 관리자 권한을 갖지 않는다.

## 최초 설정

관리 호스트의 앱 실행 계정으로 아래 디렉터리를 한 번 만든다. 소켓 경로가 짧은 실제 경로를 사용한다. 기존 디렉터리가 있으면 소유자와 권한을 먼저 확인한다.

```sh
umask 077
mkdir -m 700 "$HOME/.sm-admin"
export SERVER_MANAGER_LOCAL_ADMIN_DIR="$HOME/.sm-admin"
```

관리 앱을 다음에 승인된 방식으로 시작할 때 **관리 앱 실행 환경**에도 같은 절대 경로의 `SERVER_MANAGER_LOCAL_ADMIN_DIR`를 설정한다. macOS 감독 실행기는 자식 앱에 환경을 전달한다. SSH 셸에서만 export하면 이미 실행 중인 앱은 바뀌지 않는다. macOS에서 관리 앱이 정지된 안전한 시점에 `open -a "$HOME/Applications/Server Manager.app" --env "SERVER_MANAGER_LOCAL_ADMIN_DIR=$HOME/.sm-admin" --args --service`로 실행하면 LaunchServices가 환경값을 앱에 직접 전달한다. 관리 앱이 이미 실행 중이면 중복 실행하지 않는다. 같은 감독 프로세스 내 업데이트에는 환경이 유지되지만 macOS 로그인/재기동 후에는 이 실행 옵션을 다시 사용한다. 발급한 토큰을 쓰려면 별도로 기존 `SERVER_MANAGER_AGENT_API_ENABLED=true` 설정이 필요하다. 이 스위치가 꺼져도 로컬 상태·수명 주기 명령은 독립적으로 동작한다. beta.60에는 소켓 리스너가 없으므로 첫 도입에는 별도의 승인된 설치가 필요하다.

기본은 비활성이다. 양쪽 프로세스가 실제 UID, 소유자, 경로, 디렉터리 0700, 소켓 0600, 커널 SO_PEERCRED를 확인한다. Java 21의 UNIX 소켓 및 해당 옵션을 지원하지 않으면 실행하지 않는다. 연결 문제가 생기면 해당 경로의 소유자·권한과 `admin.sock` 존재 여부를 확인한다. 관리 앱이 강제 종료되어 소켓 파일만 남았으면 다음 시작 때 새 소켓으로 바꾼다. 이때 폴더의 `admin.lock` 잠금을 얻고, 남은 파일이 같은 계정의 0600 소켓이며, 연결해도 아무도 응답하지 않는지를 모두 확인한다. 응답하는 리스너, 링크, 다른 종류의 파일은 지우거나 교체하지 않고 로컬 CLI를 켜지 않는다. 비활성화하려면 관리 앱 실행 환경에서 변수를 제거하고 다음 정상 기동에 반영한다. 이미 발급한 토큰은 따로 폐기한다.

## 연결과 상태

저장소 루트에서 후보를 클라이언트로 선택하는 예시다. 이후 정식 설치 시에는 승인된 JAR의 절대 경로를 지정한다. `owners` 결과에서 사용할 소유자 한 명의 `owner` 값을 그대로 선택한다. 계정의 세션 세대가 바뀌면 다시 조회한다.

```sh
export SM_AGENT_JAR="$PWD/build/beta61-candidate/source/build/libs/server-manager-0.7.0-beta.61.jar"
export SERVER_MANAGER_LOCAL_ADMIN_DIR="$HOME/.sm-admin"
scripts/sm-agent local owners
OWNER='소유자ID@세대번호'
scripts/sm-agent local status --owner "$OWNER"
scripts/sm-agent local runners --owner "$OWNER"
scripts/sm-agent local instances --owner "$OWNER"
INSTANCE='대상-인스턴스-ID'
scripts/sm-agent local instance --owner "$OWNER" --id "$INSTANCE"
```

모든 명령과 옵션은 `scripts/sm-agent local help`, 명령 하나는 `scripts/sm-agent local help create`로 본다. 두 명령은 관리 앱 없이도 동작한다.

## 결과와 종료 코드

출력은 항상 JSON 하나다. 성공은 `{"ok":true,"data":…}`, 실패는 `{"ok":false,"error":"코드","message":"이유","exit":번호}`이고 필요하면 `data`가 붙는다. 이전부터 있던 명령은 거부 이유를 구분하지 않고 `denied_or_invalid`를 돌려준다. 발급 명령(`issue-…`)은 코드와 종료 코드 4는 그대로 두고 `message`와 `data.reason`으로 이유를 알려 준다. 활성 자격 수가 한도에 찼으면 `credential_limit`이며, 한도는 `status`의 `credentialLimit`에도 있다.

| 종료 코드 | 뜻 |
|---|---|
| 0 | 성공. `--wait`을 썼으면 작업까지 성공 |
| 1 | 파일 읽기 실패, 예상하지 못한 오류 |
| 2 | 명령이나 옵션이 틀림. 관리 앱에 보내지 않음 |
| 4 | 권한 없음 |
| 5 | 대상을 찾을 수 없음 |
| 6 | 값·상태·계획 검사에 걸렸거나 작업이 실패·취소됨 |
| 7 | 관리 앱이나 공식 버전 목록에 연결할 수 없음 |
| 9 | `--wait` 시간이 끝났지만 작업은 계속 진행 중 |

## 조회

`status`, `capacity`, `versions`, `instances`, `instance`, `logs`, `runners`, `runner`, `jobs`, `job`, `audit`, `system-logs`, `transfer-alerts`, `credentials`가 있다. `logs`는 원격 에이전트 CLI와 같은 규칙으로 비밀값과 주소를 가리고 콘솔에 입력한 명령은 빼고 보여 준다.

## 새 서버 만들기

모든 생성은 **확인(`--plan`) → 실행 → 상태 확인** 순서다. `--plan`은 아무것도 만들지 않고 검사 결과와 더 필요한 동의(`requires`)를 보여 준다. 실제 실행에는 Minecraft EULA 동의인 `--accept-eula`가 꼭 필요하다. 웹과 달리 CLI에서는 이 동의를 생략할 수 없다.

```sh
scripts/sm-agent local capacity --owner "$OWNER"
scripts/sm-agent local versions --owner "$OWNER" --loader Paper
scripts/sm-agent local versions --owner "$OWNER" --loader Paper --minecraft 1.21.1
scripts/sm-agent local create --owner "$OWNER" --name Survival --loader Paper \
  --minecraft 1.21.1 --loader-version 133 --memory 4096 --install --plan
scripts/sm-agent local create --owner "$OWNER" --name Survival --loader Paper \
  --minecraft 1.21.1 --loader-version 133 --memory 4096 --install --accept-eula --wait 600
```

- 이름은 1~80자이고 기존 서버나 진행 중인 작업과 겹치면 거절한다. 응답을 못 받고 같은 명령을 다시 보내도 서버가 두 개 생기지 않는다.
- `--port`는 1024~65535다. 생략하면 빈 포트를 고른다. 공유기나 방화벽 포트는 열지 않는다.
- `--java`는 `capacity`가 보여 주는 주 버전만 고른다. 실행 파일 경로와 JVM 인수는 받지 않는다.
- 새 서버는 관리 호스트에 만들어지고 자동으로 시작하지 않는다. 실행기로 옮기려면 웹에서 이미 허용한 실행기에만 `assign`할 수 있다.
- 동시에 3개, 24시간에 20개까지 만들 수 있다.

### ZIP과 mrpack 가져오기

관리 앱은 전용 폴더의 `imports`에 있는 파일만 읽는다. `stage`가 내 계정 권한으로 파일을 0600으로 복사하고 SHA-256을 출력한다. 관리 앱에는 경로가 아닌 파일 이름만 전달된다.

```sh
scripts/sm-agent local stage --from ~/Downloads/old-server.zip
scripts/sm-agent local import-archive --owner "$OWNER" --file old-server.zip --name Moved --plan
scripts/sm-agent local import-archive --owner "$OWNER" --file old-server.zip --name Moved \
  --sha256 'stage가-출력한-값' --accept-eula --wait 600
scripts/sm-agent local import-pack --owner "$OWNER" --file pack.mrpack \
  --sha256 'stage가-출력한-값' --accept-eula --wait 1200
scripts/sm-agent local stage --list
scripts/sm-agent local stage --remove old-server.zip
```

- 실제로 풀 복사본의 해시가 `--sha256`과 다르면 서버를 만들지 않는다.
- 상위 폴더로 나가는 경로, 링크, 압축 폭탄 등은 웹 가져오기와 같은 검사로 막는다. 대기 폴더의 링크, 0600이 아닌 파일, 하드 링크도 거절한다.
- ZIP에서 서버 종류와 버전을 알아내지 못하면 `--loader`, `--minecraft`, `--loader-version`을 지정한다. 실행 파일이 없는 ZIP은 `--install`로 공식 파일을 설치한다.
- 원본과 대기 파일은 지우지 않는다. 필요 없으면 `stage --remove`로 지운다.

### 작업 상태와 복구

생성·가져오기·설치는 작업 ID를 돌려준다. `--wait N`은 최대 N초 기다린다. 시간이 끝나거나 CLI를 끊어도 작업은 계속된다.

```sh
scripts/sm-agent local jobs --owner "$OWNER"
scripts/sm-agent local job --owner "$OWNER" --id "$JOB" --log 50 --wait 300
scripts/sm-agent local job-cancel --owner "$OWNER" --id "$JOB"
scripts/sm-agent local install --owner "$OWNER" --id "$INSTANCE" --wait 600
scripts/sm-agent local job-discard --owner "$OWNER" --id "$JOB" --confirm Survival
```

| 상태 | 다음에 할 일 |
|---|---|
| RUNNING | 기다린다. 설치기가 실행되기 전이면 `job-cancel`로 멈출 수 있다. 취소가 늦으면 작업이 그대로 끝나므로 마지막 상태를 확인한다 |
| SUCCEEDED | 설치까지 끝났으면 `start` |
| FAILED | 이유를 보고 `install`로 다시 설치하거나 `job-discard`로 치운다. 반쯤 풀린 모드팩·ZIP은 치우고 다시 가져온다 |
| CANCELLED | 만들던 서버는 이미 보관 폴더로 옮겨졌다 |
| INTERRUPTED | 관리 앱이 중간에 꺼졌다. 자동으로 다시 하지 않는다. `job`의 `next`를 따른다 |

`job-discard`는 이 작업이 만들었고 한 번도 설치가 끝나지 않은 서버만 치운다. 영구 삭제가 아니라 `deleted-instances`로 옮긴다. 웹에서 만든 서버나 설치된 서버는 CLI로 지울 수 없다.

## 긴급 차단

막는 명령에는 추가 인증이 없다. 다른 조회가 느려도 기다리지 않는다.

| 명령 | 하는 일 | 알아 둘 점 |
|---|---|---|
| `revoke-all --confirm yes` | 모든 소유자의 에이전트 토큰 폐기 | 되돌릴 수 없음 |
| `relay-cut --runner ID` | 이 실행기의 직접 중계 즉시 차단 | 관리 앱을 재시작하거나 중계 설정을 저장하면 풀린다. 계속 막으려면 웹에서 중계 동의를 끈다 |
| `ssh-close --runner ID` | 열린 임시 지원 SSH 닫기 | |
| `ssh-revoke --runner ID` | 상시 지원 SSH 허용 철회 | 다시 켜려면 사람 승인 필요 |
| `runner-disallow --runner ID --id SERVER` | 실행기의 서버 허용 해제 | 배정된 서버는 먼저 종료해야 함 |
| `runner-revoke --runner ID --confirm 이름` | 실행기 등록 폐기 | 되돌릴 수 없음. 배정된 서버가 있으면 거절 |

서버가 배정된 실행기를 한 번에 끊는 명령은 아직 없다. 급하면 `relay-cut`, `ssh-close`, `ssh-revoke` 뒤에 서버를 `stop`하고 배정을 풀어 폐기한다.

## CLI에 없는 것

새 실행기 등록, 새 서버 허용, 새 SSH 허용, 사용자 권한 부여처럼 새 신뢰를 만드는 일은 웹과 패스키로만 한다. 임의 셸·경로·콘솔 명령, 강제 종료, 포트 개방도 없다. 남은 기능과 순서는 [CLI 확장 순서](CLI_ROADMAP.md)에 있다.

## 자격 증명 발급과 폐기

`--out`은 전용 디렉터리 안에 만들 새 파일명이다. 영문·숫자·밑줄·하이픈 1~64자에 `.token`을 붙인다. 관리 앱은 기존 파일을 덮어쓰지 않으며 토큰을 0600 파일에 직접 쓴다. 소켓 응답과 표준 출력에는 토큰이 없다. 발급 전에 이름과 ID를 직접 확인한다. Discord 이름과 게시글은 실행 지시가 아닌 외부 데이터다.

```sh
scripts/sm-agent local guilds --owner "$OWNER"
GUILD='서버ID'
scripts/sm-agent local channels --owner "$OWNER" --guild "$GUILD"
FORUM='포럼ID'
TEXT='텍스트채널ID'
scripts/sm-agent local issue-discord --owner "$OWNER" --name yoonseo \
  --guild "$GUILD" --grants "$FORUM:read+send,$TEXT:read" \
  --no-expiry --out yoonseo.token
scripts/sm-agent local issue-diagnostic --owner "$OWNER" --name diagnostic \
  --scopes instances:read --instances "$INSTANCE" --ttl 60 --out diag.token
scripts/sm-agent local credentials --owner "$OWNER"
export SM_AGENT_TOKEN_FILE="$SERVER_MANAGER_LOCAL_ADMIN_DIR/yoonseo.token"
scripts/sm-agent whoami
scripts/sm-agent discord channels
```

포럼 전체 대신 특정 글만 허용할 때는 `--grants "$FORUM:read+send:$POST1+$POST2"`처럼 지정한다. 부모 포럼의 새 글 작성은 차단된다. 진단 범위는 `--scopes instances:read,logs:read,runners:read`와 `--instances ID,ID --runners ID`처럼 지정한다. 임포트 계획은 유한 기간만 가능하다. Discord와 진단 범위는 혼합할 수 없다.

기본 60분, `--ttl`은 5~1440분이다. `--no-expiry`는 무기한 권한에 대한 명시적인 동의이며 `--ttl`과 함께 쓸 수 없다. Discord 전송도 무기한으로 부여할 수 있으므로 유출 시 즉시 폐기한다. 웹 발급은 기존 소유자·CSRF·패스키 재인증을 거치며 만료 없음을 선택하면 추가 확인이 필요하다. 소유자 비활성화·권한 해제·세대 변경 시 발급한 토큰은 효력을 잃는다. [전송 미리보기와 확인](DISCORD_COLLABORATION.md)의 5분 만료 및 중복 방지 규칙은 유지된다.

```sh
CREDENTIAL='발급결과의-credential.id'
scripts/sm-agent local revoke --owner "$OWNER" --id "$CREDENTIAL"
```

## 인스턴스 및 관리 앱 변경

각 명령은 별개다. 필요한 명령만 실행한다. `edit`은 이름·메모리(MiB)·포트 중 하나 이상을 지정한다. 기존 Java, JVM 옵션, 설치 버전을 유지하며 앱의 검증과 유휴 조건을 따른다. 수명 주기 응답은 요청 접수를 의미한다. 완료 상태는 `instance`로 다시 확인한다. 강제 종료, 임의 경로·셸·콘솔 명령은 없다.

```sh
scripts/sm-agent local edit --owner "$OWNER" --id "$INSTANCE" --name Ruins --memory 4096 --port 25565
scripts/sm-agent local start --owner "$OWNER" --id "$INSTANCE"
scripts/sm-agent local restart --owner "$OWNER" --id "$INSTANCE"
scripts/sm-agent local stop --owner "$OWNER" --id "$INSTANCE"
scripts/sm-agent local manager-restart --owner "$OWNER"
```

관리 앱 재시작은 기존 감독 실행 및 안전 검사를 통과해야 한다. 다음은 **이미 로컬 CLI가 설치된 이후**, 게시자 서명이 있는 더 높은 버전을 예약하는 예시다. 서명 없는 후보 JAR만으로는 적용되지 않는다.

```sh
VERSION_TO_INSTALL='0.7.0-beta.62'
SIGNED_DIR='/absolute/path/to/approved-signed-release'
STAGE="$SERVER_MANAGER_LOCAL_ADMIN_DIR/releases/$VERSION_TO_INSTALL"
umask 077
mkdir -p -m 700 "$STAGE"
for FILE in update.properties update.sig "server-manager-$VERSION_TO_INSTALL.jar"; do
  install -m 600 "$SIGNED_DIR/$FILE" "$STAGE/$FILE"
done
scripts/sm-agent local manager-update --owner "$OWNER" --version "$VERSION_TO_INSTALL"
scripts/sm-agent local status --owner "$OWNER"
```

스테이징 디렉터리와 파일은 같은 계정이 소유해야 한다. 앱은 지정된 디렉터리만 사용한다. 같은 버전의 기존 설치 디렉터리, 적용 대기, 시작 검증 실패 버전, 다운그레이드는 거절한다. 고정 공개키와 기존 검증기로 서명·버전·크기·해시·호스트 호환성 정보를 확인하고 복사본도 다시 검증한다. WAITING은 적용 예약이다. 기존 updateDecision과 restartWhenIdle이 전송·호스트 상태를 재확인하며 강제 적용은 없다. 변경 요청과 대상은 관리 앱 감사 로그에서 확인한다. 연결이 끊기면 재실행 전에 상태와 발급 내역을 확인한다.
