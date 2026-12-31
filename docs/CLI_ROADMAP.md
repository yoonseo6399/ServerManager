# 관리 CLI 확장 순서

2026-12-31 전수 점검은 사람용 웹 경로 184개를 기준으로 했다. "완전"은 웹에서 하던 일을 `sm-agent`만으로 끝낼 수 있다는 뜻이다. ZIP 업로드의 여러 단계처럼 CLI에서 명령 하나로 대체된 경로도 완전으로 센다. 숫자는 경로 수이며 사용 빈도를 뜻하지 않는다.

| 시점 | 완전 | 부분 | 없음 | 브라우저 전용 |
|---|---:|---:|---:|---:|
| 점검 당시 | 9 | 27 | 139 | 9 |
| **1단계(이 변경)** | **32** | **25** | **118** | **9** |
| 2단계 뒤 예상 | 44 | | | 9 |
| 3단계 뒤 예상 | 76 | | | 9 |
| 4단계 뒤 예상 | 95 | | | 9 |
| 5단계 뒤 예상 | 113 | | | 9 |

1순위로 분류한 31개 경로 중 23개가 끝났다. 남은 8개는 모두 2단계에 있다.

## 1단계 · 조회, 긴급 차단, 서버 만들기 (이 변경)

감사·시스템 로그·버전·용량·실행기 조회, 토큰·중계·SSH·실행기 차단, 빈 서버·ZIP·mrpack 생성과 설치, 작업 대기·취소·복구. 사용법은 [LOCAL_ADMIN.md](LOCAL_ADMIN.md)에 있다.

## 2단계 · 실행기 관리와 복구 (12개)

- `runner-suspend`, `runner-resume`: 서버가 배정된 실행기도 바로 끊기. 웹에도 없는 기능이다. `devices.json`에 모르는 항목을 넣으면 이전 버전으로 되돌릴 때 읽지 못하므로 별도 파일이 필요하다. 가장 먼저 만든다.
- `runner-update`, `runner-restart`, `runner-releases`: 서명된 버전만, 기존 전송·유휴 검사를 그대로 사용.
- `transfer-recovery`, `backup-now`: 대상 이름을 확인하고 원본을 보존.
- `runner-enroll`, `runner-allow`: 새 신뢰를 만드므로 사람 승인 방식이 정해진 뒤에 추가.

## 3단계 · 파일, 로그, 모드 (32개)

- `files`, `file-get`, `file-put --revision`, `export`: 1단계의 비공개 대기 폴더와 해시 확인을 재사용.
- `logs --file`, `logs --search`, `mods`, `mod-toggle --plan`, `pack-update --plan`, `runtime-update`.

## 4단계 · 서버 설정, 백업, 네트워크 (19개)

`delete --confirm`, `auto-restart`, `power-saving`, `file-sync`, `backup-status`, `relay-status`, `relay-consent`, `addresses`. 월드 백업과 복원은 웹에도 없는 새 기능이라 따로 설계한다.

## 5단계 · 관리 앱과 계정 (18개)

`updates --check`, `updates --releases`, `users`, `user-disable`, `sessions-revoke`, `startup`, `storage`, `discord-status`, `discord-reconnect`.

## 웹에 남기는 것

나머지 62개 가운데 대부분은 로컬 AI 설정, 비서, Google 연결, 모드 문제 찾기처럼 화면에서 고르고 승인하는 일이다. 일부는 옛 화면용 경로이거나 비밀번호·토큰을 입력받는 설정이다. 요청이 생기면 그때 옮긴다.
