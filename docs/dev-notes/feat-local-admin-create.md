상태: 0.7.0-beta.68에 들어감. 시험 결과는 [candidate-after-beta.67.md](candidate-after-beta.67.md)
# 관리 호스트 CLI: 조회, 긴급 차단, 서버 만들기

- 기준: 0.7.0-beta.67 공개판 `4845387`. 2026-12-31에 소유자가 승인한 작업이다.
- 범위: 기존 0600 로컬 소켓 CLI만 확장. 원격 에이전트 CLI의 권한과 토큰 범위는 그대로다.
- 사용법은 `docs/LOCAL_ADMIN.md`, 다음 단계와 경로 수는 `docs/CLI_ROADMAP.md`.

## 구조

| 파일 | 역할 |
|---|---|
| `agentcli/LocalAdminSpec.kt` | 명령 표 하나로 도움말·옵션 검사·종료 코드 |
| `agentcli/LocalAdminOperations.kt` | 새 조회·차단·생성 명령. 계획 검사와 감사 기록 |
| `agentcli/LocalAdminJobs.kt` | 작업 기록(`<data>/local-jobs`), 한도, 취소·정리, 재시작 뒤 INTERRUPTED |
| `agentcli/LocalStaging.kt` | `imports` 대기 폴더와 SHA-256 |
| `agentcli/LocalAdminSocket.kt` | 요청 8개 동시 처리, `--wait`, 남은 소켓 교체 |
| `MrpackImporter`, `ServerArchiveImporter` | 취소 지점만 추가. 검사 규칙은 그대로 |
| `AgentLogRedactor.kt`, `AgentApi.kt` | 원격 `logs`의 본문을 `AgentLogs`로 옮겨 로컬 `logs`와 같이 사용 |

## 결정

- 생성은 기존 웹 규칙에서도 패스키 재인증이 없고 소유자 권한만 확인하므로 새 동의 장치를 만들지 않았다. 새 실행기 허용은 웹에 남겼다.
- 새 서버는 항상 관리 호스트에 만든다. `assign`은 이미 허용된 실행기만 받는다.
- **바뀐 동작:** 이전 문서는 "남은 소켓을 자동으로 지우지 않는다"였다. 강제 종료 뒤 로컬 CLI가 계속 꺼져 있어 긴급 차단도 못 쓰는 것을 실제 시험에서 확인했다. 이제 폴더 잠금을 얻고, 같은 계정의 0600 소켓이며, 아무도 응답하지 않을 때만 바꾼다. 되돌리려면 `clearStale()`을 이전의 `require(!path.exists(...))`로 바꾼다.
- 서버를 만드는 동안 목록 조회가 실패하던 문제(`ServerManager.list()`와 `create()`의 순서)는 beta.67에서 이미 고쳐져 여기서 바꾸지 않는다.
- 설정 파일이 깨져 beta.67이 건너뛴 서버(`unreadableServers`)는 `create`의 이름·포트 검사에 보이지 않는다. 웹에서 만들 때와 같다.

## 시험

아래 결과는 beta.67로 옮기기 전, beta.66 기준 코드에서 나온 것이다. 옮긴 뒤에는 아직 돌리지 않았다.

- `LocalAdminCreateTest` 19개, `LocalAdminTest` 3개, 건드린 코드의 기존 시험(토큰, ZIP·모드팩, 서버 관리, 포트, 재시작, 종료 감시) 통과.
- `scripts/test-local-cli-live.py`: 실제 `bootJar`와 `scripts/sm-agent`를 임시 폴더·임시 소켓에서 실행. 가짜 공식 파일만 주는 HTTPS 프록시를 쓰고 관리 앱은 그 인증서만 신뢰하므로 실제 사이트에 접속하지 않는다. 포트 8797이 비어 있어야 하며 약 35초 걸린다.
- 게시 전의 beta.67과 임시로 합친 사본에서도 새 시험과 위 실제 JAR 시험이 통과했다.
- 돌리지 않은 것: 전체 시험(범위 밖), Linux 실행, 실제 Mojang·Paper·Fabric·Forge·NeoForge·Modrinth 내려받기, 원격 실행기에 배정한 서버의 설치, 실제 SSH·중계 차단(모의 객체로만 확인), 운영 관리 앱. Windows는 로컬 소켓을 지원하지 않는다.

## 알려진 한계

- 서버가 배정된 실행기를 한 번에 끊는 명령이 없다(2단계 첫 항목).
- 작업이 파일을 복사하는 동안에는 관리 앱 재시작의 유휴 검사가 이를 보지 못한다. 재시작하면 서버를 만들지 않고 INTERRUPTED로 끝난다.
- `relay-cut`은 관리 앱 재시작이나 중계 설정 저장 때 풀린다. 웹의 차단 버튼과 같다.

릴리즈 문구:
- 관리 호스트의 `sm-agent local`로 서버를 만들고 ZIP·mrpack을 가져와 설치할 수 있습니다. 실행 전에 `--plan`으로 확인하고 `--wait`으로 완료를 기다립니다.
- 토큰, 실행기, 중계, 지원 SSH를 CLI에서 바로 차단할 수 있고, 관리 앱이 강제 종료된 뒤에도 로컬 CLI가 다시 켜집니다.
