상태: beta.62 서명 전 후보 완료. 대상 테스트 16건 통과. 운영 적용과 실제 수신자 확인 대기
# feat/discord-scoped-handoffs

기준은 beta.61 a9b9ebc다. VERSION은 그대로 두고 격리한 Gradle 초기화 스크립트로 후보 버전만 지정했다. [설정·명령·연동 문서](../DISCORD_HANDOFF.md)를 참고한다.

- 첨부 한 개, 해시와 수신자에 묶인 미리보기, 한 명의 승인된 사용자 또는 봇 멘션, 별도 사용자 DM 발급 및 폐기를 구현했다.
- 발신 봇별 고유 작업과 확인된 Discord 메시지에 연결한 답변만 조회한다. 발신 깊이 0과 답변 깊이 1을 지원한다. 받은 글은 실행하지 않는다.
- 신규 권한은 저장할 때 기존 4필드 grant의 access에 v2 접두어로 분리한다. beta.61은 이 항목을 read/send로 인식하지 않는다. 기존 자격 증명과 새 자격 증명의 재로딩을 검사했다.
- 프런트엔드 빌드, bootJar, DiscordCollaborationTest 8건, DiscordCollaborationApiTest 1건, LocalAdminTest 3건, AgentCredentialNoExpiryTest 4건 통과. 실물 CLI와 모의 JDA, 루프백, 테스트 전용 유닉스 소켓만 사용했다.
- 실 계정의 신원과 동의, Discord 권한과 인텐트, DM 수신 설정, 상대 에이전트 구성은 확인하지 않았다. 기존 인계·초대 재전송, 실발송, 운영 접근, 서명, 게시 작업은 하지 않았다.
