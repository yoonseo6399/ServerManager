상태: 시험 통과, beta.72에 넣을 것, 미게시 (기준 beta.71 `1a1b47e`)

# test/agent-cli-together — 5분씩 기다리는 시험 둘을 겹쳐 돌리기

전체 시험 12단계의 `edward.spec.ts`(가장 짧은 토큰의 만료)와 `real-reauth.spec.ts`(패스키 확인 5분)는 각각 5분 넘게 실제 시간을 기다린다. 기다리는 시간과 확인하는 내용은 그대로 두고 함께 돌릴 수 있게 했다. 프로그램 코드는 바뀌지 않았다.

    scripts/test-agent-cli-live.sh --together edward.spec.ts real-reauth.spec.ts

- **겹치던 것:** 포트 8797과 Playwright 결과 폴더(시작할 때 비운다). 이제 `SM_AGENT_E2E_PORT`(기본 8797)로 정하고, `--together`는 시험마다 다음 번호를 준다. 결과 폴더는 `test-results/agent-cli-<포트>`다.
- **원래 나뉘어 있던 것:** 자료·인증서·실행기 폴더(실행마다 새 임시 폴더), launchd 이름(폴더에서 나온다), 그 밖의 포트(빈 번호를 쓴다). 서버에 적는 게임 포트는 서로 다르며 열리지 않는다.
- 하나라도 실패하면 종료 코드 1이다. 기록은 시험별로 이어서 보여 준다.
- 상시 SSH, 전송 복구, 로그 필터, 로컬 명령줄 시험은 여전히 8797을 쓰므로 이것과 함께 돌리지 않는다.

시험(2027-01-02, Mac): 겹쳐서 328초(beta.71에서 따로 돌렸을 때 317초와 325초). 도는 동안 2초마다 두 쪽이 연 포트, 유닉스 소켓, launchd 이름을 적었고 겹친 것이 없었다. 끝난 뒤 남은 프로그램과 launchd 이름도 없었다. `no-expiry-download.spec.ts`는 혼자 돌려 통과했고, 없는 시험을 섞으면 종료 코드 1이 나오는 것도 확인했다.

릴리스 시험 도구(저장소 밖 `run-tests.sh`)의 12단계는 beta.72부터 이렇게 바꾼다.

    12) step 12 agentcli-two live scripts/test-agent-cli-live.sh --together edward.spec.ts real-reauth.spec.ts
        step 12 agentcli-no-expiry-download live scripts/test-agent-cli-live.sh no-expiry-download.spec.ts ;;
