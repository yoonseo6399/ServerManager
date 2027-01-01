상태: 구현과 시험 완료, 미게시 (기준 beta.70 `7182627`)

# feat/credential-limit-40 — beta.71에 넣을 것

- 활성 에이전트 자격 증명 한도를 20개에서 40개로 올린다(`AgentCredentialStore.MAX_ACTIVE`). 20개는 처음에 정한 작은 안전값이었고, 저장 형식이나 Discord의 제한 때문이 아니다.
- `sm-agent local issue-…`가 거부될 때 `message`와 `data.reason`으로 이유를 알려 준다: `credential_limit`(한도 값 포함), `agent_api_disabled`, `output_exists`, `invalid_request`, Discord 쪽 코드(`discord_offline`, `discord_denied` 등). 오류 코드 `denied_or_invalid`와 종료 코드 4는 그대로다. 소유자 확인이 끝난 뒤에만 알려 준다.
- `sm-agent local status`에 `credentialLimit`을 더한다. 갱신기(`forum_renewal.py`)는 이 값을 읽고, 없으면 20으로 본다.

## 되돌리기

예전 판은 저장된 자격을 읽을 때 개수를 세지 않는다. 20개가 넘는 자격이 있어도 켜지고, 모두 그대로 쓰이며, 20개 아래로 내려갈 때까지 새 발급만 거부한다. `scripts/test-credential-limit-rollback.py`가 진짜 JAR로 확인한다.

## 릴리즈 노트 초안

- 활성 에이전트 자격 증명을 40개까지 쓸 수 있습니다(이전 20개).
- 이 컴퓨터에서 `sm-agent local`로 자격을 발급하지 못하면 이유를 알려 줍니다.

시험(2027-01-02): 관련 단위 시험 56개 통과. 실제 프로그램으로 자격 26개를 만든 뒤 beta.69, beta.68, beta.70으로 내렸다가 이 빌드로 다시 올렸다. 기존 자격은 모두 그대로 쓰였고 폐기도 됐으며, 한도 20개인 버전에서는 19개로 줄어야 새로 발급됐다. 전체 시험은 릴리스 가지에서 돌린다.
