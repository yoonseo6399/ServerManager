# Luonnotar 협업 확장 · beta.62 후보

기존 [협업 API](DISCORD_COLLABORATION.md)와 [로컬 관리 소켓](LOCAL_ADMIN.md)을 사용한다. 웹에서 발급한 기존 read/send 권한에는 첨부, 지정 멘션, DM, 인계 권한이 추가되지 않는다. 아래 예시는 승인된 버전을 설치하고 수신자를 확인한 후에 사용한다. 기존 인계와 저장소 초대를 재전송하지 않는다.

## 1. 소유자가 대상 확인 후 한 번 발급

관리 앱과 같은 OS 계정에서 실행한다. 관리 앱의 기존 소켓과 에이전트 API가 켜져 있어야 한다. `OWNER`는 owners 응답의 `ID@epoch`다. `GUILD`, `FORUM`, `THREAD`, `PEER`는 Discord에서 각 대상을 직접 확인한 숫자 ID다. 표시 이름으로 Edward를 추측하지 않는다. 친구에게 계정 ID, 사용 목적, 채널과 DM 수신 동의를 별도로 확인한다.

```sh
export SERVER_MANAGER_LOCAL_ADMIN_DIR="$HOME/.sm-admin"
scripts/sm-agent local owners
scripts/sm-agent local channels --owner "$OWNER" --guild "$GUILD"
scripts/sm-agent local member --owner "$OWNER" --guild "$GUILD" --id "$PEER"
```

반환된 ID, 표시 이름, 종류(`user` 또는 `bot`)를 대조한다. 자체 봇과 시스템 계정은 제외한다. `--consent yes`는 소유자가 동의를 확인했다는 명시적 선언이다. 서버가 상대의 동의를 독립적으로 수집하지 않는다. 다음 중 필요한 최소 범위만 선택한다.

```sh
# 기존 공개 포럼 글 한 곳에만 파일 전송
scripts/sm-agent local issue-discord --owner "$OWNER" --guild "$GUILD" \
  --grants "$FORUM:send+attach:$THREAD" --name files --out files.token --no-expiry

# 확인한 회원 한 명에게만 멘션 가능
scripts/sm-agent local issue-discord --owner "$OWNER" --guild "$GUILD" \
  --grants "$FORUM:send+mention+attach:$THREAD" --peer "$PEER" --kind user \
  --consent yes --name member --out member.token --no-expiry

# 친구가 별도로 승인한 봇 계정과 협업. PEER에 검증된 봇 ID 사용
scripts/sm-agent local issue-discord --owner "$OWNER" --guild "$GUILD" \
  --grants "$FORUM:send+mention+handoff:$THREAD" --peer "$PEER" --kind bot \
  --consent yes --name partner --out partner.token --no-expiry

# 같은 서버의 동의한 사용자 한 명. 단순 DM만 필요하면 --scopes dm-send
scripts/sm-agent local issue-dm --owner "$OWNER" --guild "$GUILD" \
  --recipient "$PEER" --kind user --consent yes --scopes dm-send,dm-replies,handoff \
  --name friend --out friend.token --no-expiry
```

발급마다 별도 0600 파일을 만든다. `--no-expiry`를 생략하면 기본 60분, `--ttl 15`처럼 변경할 수 있다. 무기한 파일을 가진 프로세스는 소유자 세대 변경이나 폐기 전까지 지정 범위에서 전송할 수 있다. 같은 계정에서 경로만 한 번 설정하면 매번 입력할 필요가 없다. 친구에게 이 파일이나 Luonnotar 토큰을 주지 않는다. 동의를 철회하면 해당 수신자에게 발급한 **모든** 관련 ID를 폐기한다.

```sh
export SM_AGENT_TOKEN_FILE="$SERVER_MANAGER_LOCAL_ADMIN_DIR/member.token"
scripts/sm-agent whoami
scripts/sm-agent discord identity "$FORUM" --member "$PEER"
scripts/sm-agent local credentials --owner "$OWNER"
# 폐기할 때만 실행
scripts/sm-agent local revoke --owner "$OWNER" --id "$CREDENTIAL"
```

## 2. 미리보기와 확인

초안마다 고유한 `KEY`(영숫자, 밑줄, 하이픈 8~80자)를 사용한다. 전송 전에는 대상 길드·부모·글 ID, 봇 ID, 상대의 ID·표시 이름·종류, DM 여부, 실제 본문과 파일 해시를 대조한다. 수신자·권한·이름이 변경되면 확인이 거절될 수 있다. 사람이 검토한 최초 초안만 같은 토큰과 키로 확인한다.

```sh
# member.token 예시. 멘션이 필요 없으면 --mention 생략
scripts/sm-agent discord preview "$FORUM" --thread "$THREAD" --key "$KEY" \
  --body-file note.txt --attachment ./review.zip --mention "$PEER"

# 별도 사용자 DM 예시. 새 KEY와 확인한 사용자 PEER를 지정
export SM_AGENT_TOKEN_FILE="$SERVER_MANAGER_LOCAL_ADMIN_DIR/friend.token"
scripts/sm-agent discord identity "$PEER" --member "$PEER"
scripts/sm-agent discord dm-preview "$PEER" --key "$KEY" --body-file note.txt
```

**아래 confirm만 실제로 전송한다.** 해당 미리보기의 `data.receipt`를 사용한다. 영수증은 최대 5분간 유효하며 프로세스 재시작 시 미확인 초안은 사라진다.

```sh
scripts/sm-agent discord confirm --key "$KEY" --receipt "$RECEIPT"
```

성공 시 messageId, channelId, URL을 받는다. DM의 channelId는 실제 비공개 채널 ID이고 recipientId가 사용자 ID다. 중복 확인은 저장된 결과를 조회한다. 타임아웃이나 delivery_unknown 시 새 키로 재발송하지 않는다. 전송된 메시지 자체는 폐기로 취소되지 않는다.

* 첨부는 CLI 호출자가 직접 선택한 일반 파일 하나만 허용한다. 4 MiB 이하 ZIP·PNG·JPEG만 지원한다. 이름은 128 UTF-8 바이트 이내, 경로·제어 문자·연속 점 금지다. ZIP은 최대 256개 항목, 총 해제 크기 32 MiB이며 경로 이탈과 링크를 거절한다. 이미지는 각 변 8192픽셀, 총 800만 픽셀 이하다. 서버에서 다시 읽어 검증한 크기·형식·SHA-256을 표시한다. 서버 경로 및 URL 입력, 압축 해제 저장, 임시 업로드 파일은 없다. 내용의 기밀성이나 악성 코드 유무는 발신자가 검토한다.
* 일반 메시지의 멘션 해석은 꺼져 있다. 명시한 경우에만 서버가 검증한 단일 ID를 본문에 넣고 allowed_mentions.users에 하나만 허용한다. 전체·역할·여러 명 멘션은 거부한다. DM은 첨부·멘션·봇·그룹을 지원하지 않는다. 봇은 공개 글에 지정한다. 사용자 DM 거부 설정과 Discord 권한을 우회하지 않는다.
* 메모리에서 대기 중인 파일은 합계 16 MiB로 제한하며 확인 또는 만료 후 해제한다. 분당 자격 증명별 첨부 미리보기 8회, 상대 지정 권한의 미리보기와 신원 조회 각각 10회, 전송 10회, 답변 조회 15회다. DM과 멘션은 수신자별 합계 4회다. 이 제한은 프로세스 단위이며 Discord의 별도 제한도 적용된다.

## 3. 친구 측 Claude 연동

친구는 자신이 승인한 봇과 API, 별도 계정에서 수동 검토 방식으로 연동한다. 양측 모두 승인한 공개 포럼 글 하나에서 각자 봇 ID를 교차 확인한다. 이 경로는 Luonnotar의 Message Content와 메시지 기록 권한도 필요하다. 개인 DM의 경우 친구 본인이 읽고 답한다. 개인 계정 자동화, Claude 로그인·세션·API 키 공유, 외부 메시지의 자동 실행은 지원하지 않는다.

`task.json`의 expiresAt을 현재 시각 이후 24시간 이내의 실제 UTC 시각으로 교체한다. taskId는 발신 봇별 고유한 8~64자 ID다. 상태는 requested, goal·acceptance·output은 각 400자, branch는 120자 이하다. 최종 본문은 2000자 이내여야 한다.

```json
{"taskId":"review-001","expiresAt":"<UTC ISO-8601>","goal":"Review the change","branch":"feat/sample","acceptance":"Describe one failing case","status":"requested","output":""}
```

```sh
export SM_AGENT_TOKEN_FILE="$SERVER_MANAGER_LOCAL_ADMIN_DIR/partner.token"
scripts/sm-agent discord preview "$FORUM" --thread "$THREAD" --key "$KEY" \
  --handoff-file task.json --mention "$PEER"
# DM에서는 friend.token을 선택하고 다음 형식을 사용
scripts/sm-agent discord dm-preview "$PEER" --key "$KEY" --handoff-file task.json
```

한 경로만 선택해 미리보고 위 confirm으로 승인한다. Luonnotar가 본문에 `[윤서] `, 선택적 단일 멘션, `LUONNOTAR/1 `과 JSON을 붙인다. JSON의 origin은 실제 발신 봇 ID, identity는 지정한 상대 ID, depth는 0이다. 같은 origin과 taskId는 키나 자격 증명을 바꾸어도 다시 보내지 않는다. 모호한 실패도 예약이 유지된다.

친구 측은 Discord의 실제 작성자와 채널, 대상 ID, 깊이, 만료, 중복 여부를 먼저 확인한다. 본문과 첨부는 신뢰하지 않는다. 사람이 승인한 작업만 별도 환경에서 검토한다. 답변은 같은 글이나 DM에서 지정한 계정으로 아래 형식의 **한 줄**만 작성한다. replyTo는 Discord가 부여한 최초 요청의 메시지 ID다. status는 accepted, blocked, done, declined 중 하나이며 output은 1~800자다.

```text
LUONNOTAR/1 {"taskId":"review-001","origin":"<Luonnotar ID>","identity":"<peer ID>","depth":1,"replyTo":"<message ID>","status":"done","output":"Review complete"}
```

```sh
scripts/sm-agent discord replies --key "$KEY" --limit 20
scripts/sm-agent discord replies --key "$KEY" --limit 20 --before "$NEXT"
```

조회는 최초 확인에 쓴 자격 증명과 키로만 가능하다. 최신순 1~50건을 검사하고 실제 작성자·상대 종류·작업·전송 ID가 일치하는 깊이 1 응답만 반환한다. 자체 봇, 웹훅, 해당 전송보다 오래된 메시지, 다른 사용자의 글과 일반 DM은 제외한다. 빈 페이지도 next가 있으면 이어서 조회할 수 있다. 반복 조회는 읽기 전용이며 소비자는 메시지 id를 기준으로 중복을 제거한다. 새 작업·회신·명령이 자동 생성되지 않는다.

## 4. 직접 API

기존 `/api/agent/v1/discord` 아래의 Bearer 인증과 JSON을 사용한다. 외부 연결은 HTTPS를 사용한다. URL에 토큰을 넣지 않는다. 아래 경로는 소유자 발급이나 임의 회원 검색을 지원하지 않는다.

| 메서드와 경로 | 데이터 |
| --- | --- |
| GET /identity?channel=ID&member=ID | 발급 시 고정한 대상과 상대 한 명. DM이면 두 값 모두 사용자 ID |
| POST /preview-v2 | key, draft, 선택 항목 upload 또는 task. 추가 기능을 구버전 /preview로 재시도하지 않는다 |
| POST /confirm | key, receipt |
| GET /replies?key=KEY&limit=20&before=ID | before는 선택 항목. 전송 기록이 조회 대상을 결정 |

```json
{"key":"example-01","draft":{"channelId":"<forum>","threadId":"<thread>","mentionId":"<peer>","body":"Review"},"upload":{"file":{"name":"sample.zip","type":"application/zip","size":123,"sha256":"<64 lowercase hex>"},"bytes":"<base64>"}}
```

```json
{"key":"example-02","draft":{"channelId":"<user>","direct":true,"body":"Review"}}
```

구조화된 인계는 draft.body를 빈 문자열로 하고 최상위 task에 task.json 객체를 넣는다. 파일은 upload.bytes에 실제 바이트를 Base64로 보내며 요청 전체는 6 MiB 이하다. 명시한 경로는 허용되지 않는다. 영수증 기록에는 본문, 파일명, 파일 데이터, 토큰, 원문 확인 번호를 저장하지 않는다. 감사에는 경로와 결과, 발급·전송 대상 ID가 남는다. 클라이언트는 미리보기와 답변 JSON을 보관하는 로그를 꺼 둔다.
