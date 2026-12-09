상태: SSH 실접속·만료/인증/회수 검증 및 브라우저2개·런타임보안11개·TS/Vite 통과, Mac/Windows CI 진행 중

사용자 요청: 실행기 SSH 연결을 위한 패치와 릴리스. 관리웹 소유자 패스키 확인 후 지정 공개키만 허용, 기본 OFF/최대30분/1회 연결, 루프백 SSH를 HTTPS WebSocket으로 중계. OS 계정 권한으로 shell/exec 실행하며 포트포워딩과 비밀번호 인증은 금지. 게임/상주서비스 재시작 없음.

RSA 인증·잘못된 키 거절·포트포워딩 거절, Ed25519 SSH 명령의 실제 WebSocket 중계, 잘못된 중계 세션403, 자동 만료/즉시 종료와 포트 닫힘을 검증했다. 실제 SSW 접속과 상태 복구는 사용자 업데이트 후 수행한다. OS 계정 셸 권한을 화면과 문서에 명시한다.

CI e2994c4: Windows SSH 명령 실행 후 manager AuditLog의 POSIX chmod에서 테스트 실패. Windows 실행기 검증에서는 Mac 관리서버 감사 저장소를 mock하여 OS 역할을 분리한다. Mac 기존 TransferTasksTest의 실패 작업이 첫 poll 전에 끝나는 경합도 latch로 고정한다. 제품 전송 코드는 변경하지 않는다.

실행기와 관리 서버의 시계 차이로 최대30분 요청이 거절되지 않도록 제어 메시지는 상대 TTL을 전달한다. 양쪽 중계는 monotonic deadline으로 만료하며 표시용 종료 시각만 관리 서버 시간을 쓴다.
