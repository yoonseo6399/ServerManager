# Luonnotar 일반 DM · beta.63 후보

받은 글을 모아 자동으로 처리하는 프로그램은 이 저장소에 없다. 이 문서는 관리웹이 제공하는 명령만 다룬다.

[로컬 소유자 설정](LOCAL_ADMIN.md)에서 활성화한 소켓과 [계정 확인](DISCORD_HANDOFF.md)을 사용한다. 소유자는 공통 길드의 실제 사용자 ID, 표시 이름, 수신 및 **최근 24시간 기록 열람**에 대한 동의를 먼저 대조한다. 기존 dm-send 및 dm-replies는 일반 DM 조회 권한을 주지 않는다. 필요한 범위만 선택한다.

```sh
scripts/sm-agent local member --owner "$OWNER" --guild "$GUILD" --id "$PEER"
scripts/sm-agent local issue-dm --owner "$OWNER" --guild "$GUILD" --recipient "$PEER" \
  --kind user --consent yes --name project-inbox --scopes dm-read,dm-send --out inbox.token --no-expiry
export SM_AGENT_TOKEN_FILE="$SERVER_MANAGER_LOCAL_ADMIN_DIR/inbox.token"
scripts/sm-agent discord dm-status "$PEER"
scripts/sm-agent discord dm-inbox "$PEER" --unread --limit 20
scripts/sm-agent discord dm-inbox "$PEER" --before "$NEXT" --limit 20
scripts/sm-agent discord dm-read "$PEER" --through "$MESSAGE"
scripts/sm-agent discord dm-preview "$PEER" --reply-to "$MESSAGE" --key "$KEY" --body-file reply.txt
# 상대 ID·실제 DM 채널·원문 ID·답장 본문을 확인하고 승인된 경우에만 실행
scripts/sm-agent discord confirm --key "$KEY" --receipt "$RECEIPT"
scripts/sm-agent local revoke --owner "$OWNER" --id "$CREDENTIAL"
```

- 수신 전용은 dm-read만 사용한다. 전송 전용은 dm-send만 사용한다. reply-to는 두 권한과 같은 채널의 실제 상대가 작성한 최근 원문이 필요하다. 무기한 토큰은 폐기할 때까지 유효하므로 0600 파일과 계정 세대를 보호한다.
- 상태의 eventsEnabled는 DIRECT_MESSAGES 인텐트이며 수신 보장이나 전송 허가를 뜻하지 않는다. latestEventId와 unreadEvent는 연결 중 받은 신호다. 재접속 시 dm-inbox로 실제 기록을 확인한다. 서버는 일반 DM 본문을 저장하지 않는다. 한 페이지 1~50개를 검사하며 발신자 검증 후 최대 1000자와 첨부 개수만 표시한다. next가 있으면 빈 페이지도 계속 조회할 수 있다.
- 읽음은 자격 증명·봇·채널별로 분리한 로컬 표시다. 해당 자격 증명에 제공한 최근 200개 ID 중 하나까지 명시적으로 표시한다. 재시작하면 마지막 읽음 위치는 유지되며 새 읽음 처리 전에는 목록을 다시 조회한다. Discord 계정의 읽음 상태는 바꾸지 않는다.
- discord_cannot_dm(50007)은 Discord의 전송 거부이며 구체적인 개인 설정은 알 수 없다. discord_no_mutual_guild(50278), discord_missing_access(50001), discord_missing_permission(50013 또는 JDA 권한), discord_invalid_recipient, discord_peer_mismatch를 구분한다. 캐시에 사용자가 없으면 동일 채널의 수신자를 다시 조회한다. discord_rate_limit은 요청 제한이다. discord_transient, discord_unconfirmed, delivery_unknown은 전송 결과를 단정할 수 없다. 새 키로 재시도하지 않는다. 이미 거절된 영수증은 재전송하지 않는다.
- 기존 도우미에는 수신자마다 전용 파일 별칭을 추가하고 ACTIONS에 dm-status, dm-inbox, dm-read를 허용한다. 답장이 승인된 별칭에만 dm-preview, confirm을 허용한다. 원격 실행 시 본문 파일은 관리 호스트의 CLI가 읽는 0600 파일이어야 한다. 임의 명령이나 소유자 발급을 도우미에 개방하지 않는다.
