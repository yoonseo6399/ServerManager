상태: 수정·테스트 완료, 0.7.0-beta.40 핫픽스 대상
# fix/sable-status-recursion
- 증상: beta.39 관리웹에서 직접 중계+Sable UDP가 켜져 있으면 `GET /api/instances`가 실패, 화면에 "서버 상태를 갱신하지 못했습니다".
- 원인: beta.39가 `DirectRelayManager.sableStatus`에서 실행기를 찾으려고 `world.routes()`를 불렀다. routes()는 서버 목록(manager.list → view)을 만들고 view()는 다시 sableStatus를 부른다 → 무한 재귀(StackOverflowError). 테스트의 가짜 world는 목록을 다시 만들지 않아 못 잡았다.
- 수정: 호출자(RunnerGateway)가 서버의 실행기를 넘기고 sableStatus는 routes()를 부르지 않는다.
- 테스트: 서버 목록처럼 routes() 안에서 sableStatus를 부르는 world로 재진입을 검사하는 회귀 테스트 추가. 이전 동작으로 되돌리면 실패함을 확인. 중계·런타임 관련 94개 통과.
- 릴리즈 노트: beta.39에서 직접 중계와 Sable UDP를 함께 쓸 때 서버 목록을 불러오지 못하던 문제를 고쳤습니다.
