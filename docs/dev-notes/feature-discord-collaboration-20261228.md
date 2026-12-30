상태: beta.60 보존. beta.61 로컬 소유자 소켓 및 무기한 자격 증명 구현 중
# feature/discord-collaboration-20261228

기준은 beta.59 후보 aa75280이다. 이 워크트리에만 구현했다. 릴리즈 파일 및 기존 봇 연결·알림·명령 등록 로직은 변경하지 않았다. 푸시·서명·배포·실제 Discord 조회와 발송은 하지 않았다.

- 기존 JDA에 협업 어댑터를 추가했다. 기존 인증 저장소에서 한 길드의 지정 채널별 조회·전송 범위와 만료를 발급한다. 일반 진단 계정에 협업 권한을 혼합할 수 없다.
- 관리자 화면에는 채널 검색, 선택 요약, 선택적 공개 글 ID 제한, 일회성 토큰 다운로드, 폐기와 감사 기록이 있다. 전용 패널은 자동 정리와 충돌하므로 제외한다.
- sm-agent로 채널·포럼 글·메시지를 조회한다. 전송은 5분 미리보기와 확인 두 단계다. 본문·확인 번호 원문은 디스크 기록에 포함하지 않는다. 재시도는 자격 증명과 키 단위이며 결과 미확정 시 자동 재전송하지 않는다.
- [설정과 명령](../DISCORD_COLLABORATION.md)을 참고한다. 보관 조회는 최근 공개 글 100개 범위다. 메시지 내용은 인텐트가 필요하고 1000자까지 필터링한다. 수정·삭제·멘션·DM은 지원하지 않는다. 소유자가 운영 대상과 첫 초안을 추후 승인한다.

## 검증과 수정

- 기본 Kotlin 컴파일러의 메모리 부족을 재현해 이 빌드에만 `--offline --no-daemon --max-workers=2 -Dorg.gradle.jvmargs=-Xmx3500m -Pkotlin.compiler.execution.strategy=in-process`를 사용했다. 기존 세션과 전역 설정은 유지했다.
- 모의 JDA의 getSelfMember 반환형 오류로 테스트 5개가 초기화 단계에서 실패했다. JDA 6.7.0의 SelfMember로 수정한 뒤 모두 통과했다.
- 글 ID 필드가 누락되면 부모 포럼 전체를 허용하는 기본값이 적용될 수 있었다. 명시적인 배열을 필수로 만들고 잘못된 필드 이름의 발급 거절을 검증한다.
- 동일 키로 발송 결과를 재조회하면 감사 기록에 발송이 중복 표시될 수 있었다. 새 발송 성공 시에만 상세 기록을 남기고 요청별 접근 기록은 유지한다.
- `npm run build --prefix frontend` 성공. Vite 번들 크기 경고가 있다. Playwright 설정 테스트 두 건(discord-collaboration, discord-modules) 통과. 화면 캡처는 모의 데이터다.
- Gradle bootJar와 범위 테스트 9개 클래스 41개 통과, 실패·건너뜀 없음. 대상은 DiscordCollaborationTest, DiscordCollaborationApiTest, DiscordTest, DiscordModuleApiTest, DiscordModuleRegistryTest, DiscordModuleSettingsTest, AgentCliAccessTest, AgentCredentialNoExpiryTest, SecurityTest다.
- 실제 패키징한 scripts/sm-agent에서 임시 루프백 서버로 요청해 MockMvc 보안 필터와 모의 Discord를 검증한다. 별도 JDA 테스트에서 태그, 멘션 억제, 비동기 완료, 재시도, 권한 변경, 잠금·보관·비공개·타 서버 거절을 확인한다.
- 릴리즈 통합 전체 테스트와 실제 Discord 권한·네트워크·발송은 미실행이다. 기존 봇 토큰, 운영 프로필, 게임 서버에 접근하지 않았다.

## 릴리즈 메모 후보

소유자가 허용한 Discord 채널과 포럼에서 윤서가 공지와 답글을 준비할 수 있습니다. 대상과 내용을 확인한 뒤에만 전송하며, 조회와 전송 권한은 채널마다 따로 설정합니다.
