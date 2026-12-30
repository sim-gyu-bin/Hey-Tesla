# 요구사항

> 현재 제품은 연결 기반 음성 프렁크이며 연결 준비는 [v80 인증된 수면 상태의 단발 BLE 깨움](Tesla-Integration.md#v80-인증된-수면-상태의-단발-ble-깨움), 음성은 [v78 검증 모델 연결](Tesla-Integration.md#v78-검증-모델-연결)을 따른다. 현재 버전·설치·저장 ON/OFF·실행검증 수치는 [기기 검증 단일 정본](Device-Validation.md#현재-소스설치검증-상태)에만 둔다. UWB·좌표 거리/방향은 제품에서 제거했으며 기존 v76/v78 및 아래 명시한 과거 절은 당시 근거로 보존한다. 최신 실행 결과는 기기 검증 정본을 따르며 실차는 미검증이고 v79 sleep 원인도 미확정이다. 소스 구현을 실차 해결·잠금/주머니 성공으로 표시하지 않는다.

[Wiki 홈](Home.md) · [네이티브 아키텍처](Native-Architecture.md) · [상태 머신](State-Machine.md)

## 제품 범위

- 대상은 개인 1인, 1차량: Galaxy S23 Ultra와 Model Y 주니퍼 AWD 롱레인지 조합이다.
- 초기 설정 단계에서만 화면 조작을 허용한다. 이후에는 잠긴 휴대전화를 주머니에 넣은 채 차량 밖에서 접근하여, 한 문장 음성으로 프렁크 개방을 요청하는 것이 목표다. 앱 실행, 알림 터치, 잠금 해제, 매번 지문 인증, 마이크 버튼, 매사용 서비스 수동 시작은 운영 필수 단계가 될 수 없다.
- 제품의 차량 동작은 **프렁크 열기만**이다. 도어 열기, 후면 트렁크 열기, 공조 제어는 범위 밖이다.
- 기본 명령은 “프렁크 열어줘”다. 저장한 호출어는 다음 회차부터 포함해 전체 문장이 정확히 일치해야 한다. 잘림·잡음·발화 기한 만료 시 해당 발화만 버리고, 통화 중에는 녹음을 멈췄다가 자동 재개한다. 폰 키 이탈·사용자 OFF·권한 상실 시 중지한다.
- 내부 공백·상대 잔향은 끝까지 관측하고 끝단이 조용한 경우에 한해 Live 연결 불가 시 기기에서 전체 구간을 한 번 인식한다. 추가 발화·취소가 전사에 남으면 실행하지 않는다. 인식기가 부정어를 빠뜨리는 위험은 남는다.
- 실제 차량에서 명령이 프렁크 래치만 해제하는지, 후드가 완전히 개방되는지는 아직 확인되지 않았다. 문서와 UI는 둘을 동일한 결과로 단정하지 않는다.

### 차량 연동 개발 기준

- **로컬 BLE를 우선한다.** 앱이 자체 P-256 키를 생성하고 공개키 등록 요청을 BLE로 전송한 뒤 사용자가 실물 키카드와 차량 화면에서 승인한다. Tesla API에서 차량 명령용 개인키를 발급받는 것을 선행 조건으로 두지 않는다.
- 현재 앱의 키는 앱 UID의 AndroidKeyStore에서 생성·재사용하는 하드웨어 키다. 개인키를 추출하거나 기존 Tesla 공식 앱 폰키를 복사·공유하지 않는다. 등록 역할은 Driver이며 Fleet Manager 역할을 BLE 명령에 사용하지 않는다.
- OAuth는 선택 Fleet 경로, 앱 전용 P-256 키는 로컬 BLE 인증용이다. 과거 UWB 세션 키·파라미터는 별개였으며 v76은 UWB·좌표 거리/방향을 실행하거나 제어 조건으로 사용하지 않는다.
- Fleet API·OAuth·서버·개발자 도메인·결제수단은 로컬 BLE의 필수 단계가 아니다. 필요성과 사용자 승인을 확인한 경우에만 별도 인터넷 경로로 채택한다. 로컬 경로의 **Fleet API 호출 없음**과 Fleet API의 **월 무료 크레딧**을 구분한다.
- 제품 경로는 **fresh 정확 BLE 광고 → 기존 앱 키로 인증된 BODY 읽기 → fresh ASLEEP일 때만 같은 GATT 단발 깨움 → 새 domain3 인증·fresh DRIVE P → 연결 동안 음성 대기 → 정확 명령·오디오 정리 → 같은 GATT 새 P → 단발 프렁크 ACTION → BODY**다. 광고·연결·깨움 ACK만으로 물리 기상·현재 P·거리·제어 허가를 추정하지 않는다.
- 제품 음성은 사용자가 별도 전송 동의로 OpenAI 키를 등록한 경우에만 온라인 우선이다. 온라인에서는 두 VAD만으로 대기하고 전사 오류·빈 응답일 때만 기기 내 Zipformer 64를 준비한다. 키 미등록·손상·오프라인이면 기기 인식기도 미리 준비한다. 유효한 부정·불일치를 다른 엔진으로 재판정하지 않는다. Android STT로 대체하거나 점수를 만들지 않는다. 기본 비서·동의·P·기한·정리 조건은 그대로다.
- 등록 요청 전송, 사용자 승인, 차량 등록 완료 보고, 인증된 상태 수신, 명령 승인, 물리 완료를 각각 구분한다. 등록 보고만으로 영구 등록을 확정하지 않으며 결과 불명에 키 추가를 자동 반복하지 않는다.

### 인증된 수면 상태의 단발 연결 준비

- 사용자 승인 범위는 **인증된 차량 상태에서 ASLEEP 확인 때만 BLE 깨움 1회**다. 기존 own-key 인증의 READ_ONLY BODY 응답이 있어야 하며 원 callback ingress receipt가 없거나 음수·미래·5초 초과 stale이면 중단한다. 처리 시각으로 receipt를 새로 만들거나 BODY 인증 오류를 수면으로 추정하지 않는다.
- fresh `ASLEEP`만 같은 GATT의 **깨움 전용 새 conversation에서 RKE 30**을 허용한다. `AWAKE`·수면 상태 `UNKNOWN`은 깨움을 생략하고 READ_ONLY DRIVE를 조회한다. 깨움은 프렁크 ACTION과 별개이며 `REJECTED`·기타 `UNCONFIRMED`(unknown status/payload)·인증 실패·timeout에는 중단한다.
- encrypted ACK와 별도로, **현재 요청 상관 일치·signature 없음·payload 없음·명시 status OK/fault 0**을 모두 충족하는 명목 응답만 `NOMINAL_ACK`로 구분한다. 이는 인증된 깨움 성공이 아니며 새 domain3 인증·READ_ONLY DRIVE라는 독립 읽기로만 진행할 수 있다. 기존 프렁크 결과 불명 뒤 BODY 읽기와 같은 원칙이며 깨움은 재전송하지 않는다.
- encrypted ACK와 `NOMINAL_ACK` 어느 쪽 뒤에도 새 domain3 인증·fresh 명시 DRIVE P까지 제품 mic와 프렁크 ACTION은 0이다. 두 응답은 물리 기상·P·프렁크 성공이 아니다. 후속 응답 뒤2초 P poll과 명령용 DRIVE→ACTION→BODY에는 BODY/wake preflight를 다시 넣지 않는다.
- wake ACK/nominal 후 최초 fresh P 전의 인증 DRIVE가 명시 `INVALID`이면 같은 GATT에서2초 간격·추가 최대3회 **새 인증 READ_ONLY DRIVE**만 허용한다. ACK부터25초와 원 global의 min은 고정하며 source 시각·수신·재조회로 연장하지 않는다. 대기 중 mic/ACTION은0이고, 생략/빈/SNA/미지원/D/R/N·인증 오류·불량 시각의 P는 즉시 종료한다. fresh P 성공 뒤 monitor/명령 INVALID는 즉시 종료하며 이 준비 예외를 재사용하지 않는다.
- 각 실제 write 직전에 현재 owner·OFF·권한·제품 동의·기한을 다시 검사하고, 깨움 write의 모든 조각·재발급에는 원 ASLEEP receipt의 freshness도 재검사한다. 기존 global 기한과 각 실제 protocol 단계의 고정10초는 유지한다. 새 실제 거래 전이는 별도 단계이지만 `Waiting`·ACK 반복으로 기한을 연장하지 않는다.
- SDK201 미접수만 기존 BUSY 제한 안에서 동일 frame을 재발급할 수 있다. SDK 접수 뒤 timeout·결과 불명에는 재깨움·새 GATT fallback·같은 접근 회차 재시도를 하지 않는다. 위 초기 명시 INVALID의 새 인증 읽기는 확인된 상태 응답 뒤의 제한된 준비 예외이며 명령/transport 재전송 허가가 아니다.

공식 근거: [키카드 승인 등록](https://github.com/teslamotors/vehicle-command/blob/main/pkg/vehicle/security.go), [BLE 등록·프렁크 명령의 인증 요구](https://github.com/teslamotors/vehicle-command/blob/main/cmd/tesla-control/commands.go), [UWB 파라미터 교환](https://developer.android.com/develop/connectivity/uwb). 공식 SDK 지원은 현재 앱의 구현 완료나 실차 성공을 뜻하지 않는다.

## 사용자 화면 원칙

- 홈은 대상 차량의 비민감 정보·현재 상태·다음 행동을 보여준다. 권한·연결은 설정으로, 시험 절차·코드·계측·로그는 설정 하위 개발자 진단으로 분리한다.
- 상태는 실제 런타임 근거로 표시한다. 차량 등록·근접 신호·지원 보고·시험 문장 일치를 차량 인증·호출어 준비·안전한 명령 실행과 동일하게 표현하지 않는다.
- `CHECKING_VEHICLE`·`WAKING_VEHICLE`은 각각 차량 상태 확인·깨움 요청 진행으로 표시하며 P·음성 준비·물리 기상 완료로 표시하지 않는다. 실패·권한 상실·깨움 진행 중에도 OFF는 항상 가능해야 한다.
- 미구현 차량 제어 버튼, 가짜 배터리·기어·프렁크 상태, 낙관적 물리 완료 표시는 넣지 않는다. 사용자 참여를 줄이되 초기 권한·기본 비서·차량 등록의 승인을 자동 수락하지 않는다.
- Tesla 공개 UI의 정보 계층을 참고하되 기능·로고·공식 이미지·폰트를 복제하지 않는다. 시각 규칙과 현재 구현을 구분한 [UI 검토](UI-Design.md)와 [프로젝트 전용 스킬](../.omp/skills/hey-tesla-ui/SKILL.md)을 따른다.

## 보안 및 승인 경계

- 호출어는 사용자 인증이 아니다. 타인의 발화와 녹음 재생 공격 가능성이 있으므로 등록된 앱 키와 차량 명령 권한의 검증은 별도로 필수다. 로컬 BLE에 OAuth 계정 연결을 요구하지 않는다.
- 제품 경로는 별도 명시 동의 후 실제 명령을 보낼 수 있으며 무조건 mock/dry-run인 제품이 아니다. 일반 음성 진단의 dry-run과 별도 승인 수동 실차 시험은 유지한다. 개발 중 설치·기기 서비스/마이크 변경·실차 명령 시험의 승인은 제품 구현 승인과 별개다.
- `productVoiceConsent`는 기본 false인 별도 영속 설정이다. 기존 서비스 ON·키 등록·수동 시험 동의로 자동 승인하지 않는다. 사용자가 기본 비서로 Hey Tesla를 직접 선택하고 마이크 권한·제품 동의를 명시해야 하며 허용은 다음 새 접근부터 적용한다. OFF·동의 철회는 즉시 음성/명령 봉인과 회차 종료이며, false 저장 실패도 RAM 동의를 철회하고 `productVoiceConsentSaveFailed` 오류를 유지한다.
- 제품 동의 행동 가까이에 인증된 ASLEEP 차량에만 단발 BLE 깨움을 요청할 수 있고 **근처 차량의 전력 사용이 늘 수 있음**을 고지한다. 이 고지는 타인·재생음 위험과 기어 조회 지연 안내를 대체하지 않는다.
- 제품 PCM은 기기에서 RAM 전용이다. 선택한 온라인 전사에는 짧은 발화와 설정한 호출어를 보내며 후행 거절·주변 대화도 포함될 수 있다. 기존 마이크·차량 동의만으로 전송하지 않는다. 개발 확인용 인식 결과는 앱 내부 백업 제외 전용 파일과 홈 최근 5개에만 허용한다. 일반 로그·알림·Intent·예외에는 원문이나 자격 증명을 넣지 않는다. 실패·잘림·봉인 결과는 원문 없이 기록한다. 저장한 진단 녹음은 업로드하지 않는다.
- 유효한 차량 명령 권한과 발화자의 신원은 별개다. 주변 사람·재생 음성의 명령 위험을 초기 설정에서 고지하고, 보안 검사를 생략해 핸즈프리를 달성하지 않는다.

### 차량 방문용 키 등록·읽기 진단

- 현재 수동 **차량 키** 화면과 설정의 **차량에 앱 키 등록**은 제품의 자동 접근·음성 제어와 별도다. 사용자 동의와 실물 키카드 승인으로 우리 앱의 Android Keystore 공개 키를 Driver 역할로 추가 요청하고, 새 BLE 세션에서 상태를 한 번 읽는다. 기존 공식 앱 폰키·비밀키를 가져오지 않는다.
- 등록 요청은 차량 키 목록을 변경할 수 있으므로 상태 조회와 버튼·동의를 분리한다. 화면의 승인 대기나 등록 응답만으로 등록·인증 성공을 표시하지 않는다. 전송 후 취소·시간 초과는 등록 취소 보장이 아니며 자동 재등록하지 않는다.
- 인증의 명시적 무오류 `OK` ACK나 검증되지 않은 세션 응답에는 기존 기한 안에서 정상 인증 응답을 기다린다. 잘못된 서명·태그·HMAC을 수락하거나 기한을 연장하지 않는다. 키 미등록 응답은 미등록 보고로 표시하고 자동 등록으로 전환하지 않는다. 제외·실패 근거는 식별자·원시 응답 없이 고정 코드로 구분한다.
- 시작 전 입장 차단과 실행 중 자기 예약은 다르게 표시한다. 자기 예약을 외부 진단 충돌로 표시하지 않으며 진행 중 VIN·동의·모든 시작 버튼은 비활성화하고 단계·취소를 제공한다. 실제 외부 예약과 정리 실패 차단은 유지하며 정리 실패가 표시 우선순위다.
- VIN은 개발자 진단 상단에서 한 번 등록하고 AndroidKeyStore로 보호하는 앱 전용 암호화 저장소에서 재사용한다. 편집 입력만 RAM에 두며 저장 제출·화면 이탈·배경 전환 때 지운다. 개인키·세션키·VIN·원시 프로토콜 응답은 로그에 남기지 않는다. 이 수동 차량 작업은 휴대폰 잠금 해제·화면 표시·단일 등록 대상·기존 진단 중지 조건을 그대로 요구한다.
- 기존 VCSEC 조회는 암호화 상태 응답의 잠금·프렁크 값만 표시한다. v22의 별도 Infotainment 조회는 인증된 `GetDriveState` 응답의 P·R·N·D 또는 UNKNOWN과 원본/실제 수신 시각을 표시한다. 누락·Invalid·SNA는 P가 아니며 시각 누락을 로컬 wall clock으로 대체하지 않는다. 지난 조회를 현재 P·차량 감지·명령 실행 허가로 재사용하지 않는다. 프렁크·잠금·주행 제어, UWB 거리 측정, 반복 조회는 없다.

### 화면 표시 음성 프렁크 실차 시험

- v44에서 도입한 별도 수동 실차 시험을 유지한다. 이는 v76 제품 연결 음성 경로와 다른 시작점이다. 합성/TTS/PCM·음성 dry-run은 차량에 연결하지 않는다. 수동 실차 동의는 RAM에서 한 번만 사용하며 화면 표시·잠금 해제·감지 정상 중지 조건을 그대로 요구한다.
- 직접 마이크의 정확한 최종 명령이 인정되면 별도 “확인” 발화 없이 안전 조건을 검사해 개방을 요청한다. 주변 사람·재생 음성의 명령도 실행될 수 있으므로 동의와 직접 시작을 요구한다. 현재 정책은 n-best 중 정확한 전체 문법 후보를 허용하고, 어느 후보든 취소어가 있으면 먼저 차단한다. 실제 양수 유한 점수가 제공되면 채택 후보0.85 이상을 요구하며 승인된 점수 미제공 값은 점수 gate만 생략한다. 부분 결과·불명 문장·기한 만료는 전송하지 않는다. 마이크 해제와 인식기/pipe 정리를 별도로 확인하며 어느 쪽이든 불명이면 명령 dispatch·음성 lease 반환·차량 core 입장을 막고 정리 불명 예약을 유지한다. 이 정책은 화자 인증·실측 최적값을 뜻하지 않는다.
- 실제 전송 직전 같은 작업에서 검증한 P를 요구한다. 수신 monotonic5초·원 wall10초·원 wall 미래 skew2초 및 명령 인정부터40초 기한을 검사한다. 원 시각 보정·이전 접근 P 재사용·불명값의 P 승격은 금지한다. SDK0 이후 결과 불명 명령은 재전송하지 않으며 후속 인증 BODY 상태와 차량 명령 응답을 분리한다.
- 실차 시험의 기존 마스킹 순환 로그는 시험 어휘 밖 내용을 가리며 명령 판정은 마스킹 전 결과에 기존 정책을 적용한다. v49부터 사용자가 직접 시작한 개발용 마이크 음성 시험은 녹음·최종 인식 원문을 기본으로 백업 제외 전용 파일에 저장한다. 별도 저장 체크는 없으며 시작 버튼 가까이 기본 저장을 고지한다. 일반 STT의 직접 마이크·녹음 후 PCM과 실차 음성 시험에 적용하며 합성·무음 파일·부분 인식은 자동 저장하지 않는다. 화면 진입·복원·복귀만으로 녹음하지 않으며 실차 안전 동의는 별도로 유지한다. 저장 실패를 성공으로 표시하지 않는다.



## 음성 및 접근 원칙

1. 새 광고·기존 앱 키 인증·fresh 명시 P·사용자 동의·선택/ready 기본 비서를 모두 확인하기 전에는 제품 마이크/STT를 켜지 않는다. BLE 광고는 거리 측정이나 화자 인증이 아니다.
2. 인증된 연결과 fresh P가 유지되는 동안 제품 음성을 대기한다. 고정10초/90초 대기창이나 분리 호출어 세션은 없고, 발화마다 기존 정확 wholephrase 정책으로 판정한다. 별도 확인 발화는 요구하지 않는다.
3. 같은 GATT에서 매 조회 새 READ_ONLY DRIVE conversation을 사용하고 유효 응답 후2초 간격으로 확인한다. RX5초/source10초/future2초를 넘거나 D/R/N/UNKNOWN·응답 실패·disconnect이면 음성을 즉시 로컬 봉인한다. 실제 기어 변화에는 BLE 조회 지연이 있음을 고지한다.
4. 차량 깨움·인증 단계에 해당 연결 전용 인식기와 두 Silero VAD만 준비할 수 있다. 신선한 P 후 단일 음성 lease에 이관한다. 400ms pre-roll과 후행 검사를 유지하며 잘림은 인식 없이 폐기한다. 마이크 정리와 같은 연결의 fresh P 등 허용 조건을 재확인한 뒤 잘림과 전체 전사를 얻지 못한 가드 거절은 각각 최대 두 번 재대기한다. 취소·각 세 번째 거절은 종료한다. 첫 후보부터 판정 10초·인계 5초·명령 40초이며 안내 진동은 녹음 시작과 격리한다. OFF·P/권한/owner 상실을 봉인하며 미인계 모델까지 정리하기 전 예약을 반환하지 않는다.
5. 마이크 실제 해제 후 로컬 PCM 인식을 하고 native stream/recognizer까지 정상 정리해야 단발 gate를 소진한다. outstanding monitor 응답 drain·검증 후 같은 GATT의 새 명령용 P를 확인한다. audio와 BLE 정리 완료 전 전체 회차 예약 반환·감지 재개는 금지하며 불명이면 재시작 필요와 재입장 차단을 유지한다.
6. schema39 제품 음성 진단은 원문·PCM 없이 빈 결과/문법 불일치·발화 수치·준비/인식/정리 경과·모델 재사용·실제 해제를 구분한다. 인식 중에는 마이크 수집 중으로 표시하지 않고 진단 결과를 제어 권한·전송·물리 성공으로 승격하지 않는다. 상세는 [v92 음성 계약](Tesla-Integration.md#v92-발화-확인과-후행-취소-차단)을 따른다.
7. [v86 자동 음성 결과](Tesla-Integration.md#v86-자동-결과-보관홈-확인실패-알림)는 정확 owner·현재 readiness·실제 정리에서 정상 원문만 전용 보관한다. 최종 readiness 탈락도 수치 사건 생성 전에 SEALED·null 원문·실제 사유로 전환해 홈/전용 파일에 남긴다. 저장·복원·알림은 관측이며 차량 실행 권한이 아니다. 복원은 목록만 표시하고 새 실시간 결과를 우선하며 명령/마이크/현재 알림을 재생하지 않는다. 실제 SAVED만 건수이고 이번 실행 저장 실패는 이전 pending 성공으로 해제하지 않는다.

다음은 제품에서 금지한다.

- 차량 연결/P/동의 조건 밖의 마이크 수집·상시 STT, 무음10초마다 반복 재시작
- 무필터·무제한 고빈도 스캔, 제품 P 감시와 무관한 원격 반복 조회·위 인증된 ASLEEP 단발 예외 밖의 자동 차량 깨우기
- 상시 무기한 wake lock, 지난 P·트래픽·타이머만으로 기어 freshness 갱신
- 런타임 GPT·Codex·OpenAI API 및 LLM 명령 해석
- 승인 없는 외부 음성 서비스·유료 SDK 또는 클라우드 인식 fallback

접근 신호 후보와 OS 제약은 [네이티브 아키텍처](Native-Architecture.md)에, 실행 안전성은 [상태 머신](State-Machine.md)에 정의한다.

### 공통 VIN 등록·영구 재사용

- 개발자 진단 상단에서 VIN 17자리 형식을 검증해 등록·변경하며 기본 표시는 마스킹한다. 키 등록·인증·P 조회·광고명 감지는 같은 저장 VIN을 사용하고 각 화면의 중복 입력은 제거한다.
- 암호화 저장은 AndroidKeyStore로 보호하며 평문 저장·복호화 실패 시 평문 fallback을 금지한다. 앱 재실행·재부팅 뒤 복원할 수 있어야 하며 VIN·광고명/hash·키를 로그·Wiki·저장소에 남기지 않는다. 저장 데이터는 Android 백업·기기 간 전송에서 제외한다.
- 미등록·복원/저장 실패는 성공으로 숨기지 않는다. VIN 등록·변경·복원만으로 차량 연결·키 추가·조회·감지·마이크를 시작하지 않는다. 수동 작업은 명시적인 시작을, 제품 서비스는 별도로 승인·저장된 ON과 아래 새 광고 입장 조건을 요구한다.
- 실행·정리·예약 유지 중에는 VIN 변경을 막고 작업 시작 시 확정한 대상 VIN을 끝까지 사용한다. 기존 앱 키·차량 등록·설정·로그를 삭제·초기화·재등록하지 않고 `FLAG_SECURE` 및 승인·취소·자원 정리 경계를 유지한다.

## 과거 감지·읽기·UWB·좌표 요구사항

아래 v23~v75 계열 요구사항은 당시 운영/진단과 로그 해석 범위다. **다음 「시간 정책」 전까지의 `VEHICLE_SERVICE_UWB`·UWB/좌표 실행·전용 권한·음성 미연결 문구는 v76 현재 계약이 아니며 삭제된 실행 소스의 존재를 뜻하지 않는다.** 역사 근거는 보존하고 현재 경로는 위 연결 음성 원칙을 적용한다.

### 차량 광고명 감지 진단 — 과거/별도 모드

- 별도 BLE 진단은 저장 VIN의 시작 스냅샷으로 공식 광고명을 계산하고 AltBeacon의 native exact-name 필터로 감시한다. 이름/hash·MAC은 RAM에서만 처리하고 상태·로그·앱 Intent·영속 설정에 남기지 않는다. `ScanResult.timestampNanos`와 전달 시각을 구분하며 최신 일치 표본만 소비한다.
- `VEHICLE_NAME_DETECTION`은 감지 전용이며 GATT·TX·마이크·BT 보조·재시도를 사용하지 않는다. 별도 명시적 **접근 인증·상태 조회** 모드는 기존 앱 키로 BODY·DRIVE 읽기를 허용한다. 과거 감지 전용 ON 복원은 감지만 재개했으며 이전 후보·조회·명령·자동 음성 동의를 복원하지 않았다. 현재 홈의 `VEHICLE_SERVICE_UWB` 및 저장 ON 복원은 아래 별도 계약을 따른다.
- 광고 일치는 차량 인증·거리·현재 P·제어 허가가 아니다. foreground 스캔 기간 1,100ms·background 30,000ms와 `LOW_POWER`를 유지하고 두 모드의 betweenScanPeriod를 0ms로 설정한다. 앱 설정상의 5분 대기는 제거하지만 차량 미광고·OS/OEM 제한은 남는다. 실차 감지율·전력 비용·UWB 호환성은 별도 검증한다.

### 접근 기반 인증·읽기 조회 — 별도 모드

- 현재 광고의 원 `BluetoothDevice`·timestamp만 RAM 대상에 사용한다. 10초 freshness·미래/역순/중복/이전 세대·owner/token/후보/회차·VIN snapshot·단일 association 유지·BT/권한/위치/알림/FGS·배타 예약을 검사한다. CDM 당시 주소 fallback·BT/CDM만으로 새 읽기는 금지한다.
- native 스캔 정지 확인 후 단일 lease·GATT에서 기존 키만 원자 로드한다. alias가 없거나 손상되면 생성·삭제·교체·등록하지 않는다. BODY→새 DRIVE conversation은 각각 fresh domain handshake와 `start(false)`이며 총 40초 기한·재전송/연결 재시도 없음이다.
- 수동 등록·조회는 기존 화면/잠금 해제 조건을 유지한다. background 예외는 정확한 서비스 소유 읽기 회차에만 적용한다. HOME·잠금은 해당 읽기를 취소하지 않지만 사용자 OFF·권한/BT/owner 상실은 전송을 봉인한다. 준비 IO·정리 중에는 예약을 먼저 반환하지 않는다.
- BODY 성공 후 DRIVE 실패는 부분 결과다. 로컬 정리 불명은 예약 유지와 재입장 차단이며 실제 자원 해제 후 감지를 재개한다. 같은 후보에서는 다시 조회하지 않고 후보 철회/만료 후 새 광고에서만 재무장한다. 지난 P·누락 원 시각·UNKNOWN은 제어 허가가 아니다.

### v55 제품 서비스 감지·자동 UWB

- 홈 ON은 `VEHICLE_SERVICE_UWB`를 선택한다. **신선한 정확 `FILTERED_SCAN` 광고 → native scan pause 확인 → 기존 앱 키 단일 lease → 인증·FiRa 협상 → UWB 측정 → 정리 확인·lease 반환 → 스캔 재개**를 수행한다. 과거 감지 전용이나 BODY·DRIVE 읽기 모드를 묵시적으로 승격시키지 않는다. 키 생성·추가 등록·마이크·음성·프렁크·클라우드는 이 경로에 연결하지 않는다.
- 살아 있는 `ObservationService`·현재 token/후보/회차·시작 VIN·해당 광고의 실제 `BluetoothDevice`와 신선도를 모두 검사한다. CDM·자체 BT·주소 fallback·이전 세대/중복/역순 광고만으로 시작하지 않는다. 한 접근 후보당 한 번이며 pause·GATT·정리 시간은 부재로 세지 않는다. 정리 후 실제 재관측에서 후보가 철회/만료되고 새 광고가 와야 다음 접근으로 재무장한다.
- v60은 광고 입장 신선도와 이미 시작된 서비스 연결 수명을 분리한다. 최초 SDK 발급 직전까지 원 광고10초를 검사하고, 실제 non-null GATT handle을 소유한 뒤에는 기존 연결/단계/전체 기한을 적용한다. handshake 플래그나 원 광고 시각은 앞당기거나 덮어쓰지 않는다. 초기133은 전송 전·연결 진전 전·같은 handle·2초 뒤1회만 복구하며 서비스 OFF/owner·VIN·권한 상실·정리 불명은 계속 봉인한다. 수동 프렁크·UWB·기존 접근 읽기 경계를 일반적으로 완화하지 않는다.
- 저장 ON 복원은 새 token·빈 후보로 감지를 시작하고 이후 새 광고만 소비한다. 이전 후보·인증·UWB 세션·거리·명령은 재생하지 않는다. OFF/알림 중지는 영속화하고 OS의 복원 거절·force-stop·권한 제한을 성공으로 감추지 않는다.
- `RANGING` 미허용은 감지를 유지하고 UWB만 차단한다. 권한은 명시적인 UI 행동으로 기존 launcher에서 요청하며 결과·권한 팝업 복귀만으로 죽은 서비스를 다시 시작하거나 이전 회차를 재생하지 않는다. 실행 중 권한 상실은 해당 UWB의 새 전송을 봉인하고 정리하며, BLE 필수 권한 상실은 서비스 중지 경계다.
- HOME·잠금 유지 예외는 정확한 `serviceOwned` 요청에만 적용한다. 서비스 OFF·권한/BT/owner 상실에는 새 소비·전송을 봉인한 뒤 bounded 정리를 수행한다. native 정리 실패는 예약·FGS와 재입장 차단을 유지하고 정상 종료로 표시하지 않는다. 기존 수동 키/조회·UWB는 화면/잠금 게이트와 화면 이탈 취소를 그대로 따른다.
- 서비스 UWB는 최초 유효 거리 대기 60초, 유효 수신 후 callback elapsed 기준 10초 미수신으로 종료한다. 유효 수신이 이어지는 측정은 고정 60초·전체 180초로 자르지 않되 초기 연결·인증·협상의 180초 기한은 유지한다. 별도 수동 UWB는 서비스 OFF·직접 시작과 기존 측정 60초·전체 180초 제한을 유지한다. 이 수치는 종료 정책이며 RF 수신·근접 보장이 아니다.
- 대기 중 wake lock은 없다. 서비스 회차는 초기 연결 180초+정리 여유 5초의 유한 lock만 취득하고, 실제 `serviceOwned` `RANGING`의 새 유효 거리 수신에서만 최소 5초 간격으로 20초(갱신 간격 5초+미수신 종료 10초+정리 여유 5초)를 갱신한다. 회차 완료·정리 실패에도 lock 해제를 시도하되, 해제 자체가 불명이면 lock 참조·실패 상태·field/scan 예약·FGS를 유지하고 재시작을 요구한다. lock 해제 성공과 native 정리 불명의 FGS/lease 보존은 별개다. 기존 45초 회차 lock을 서비스 UWB의 지속 측정 상한으로 적용하지 않는다.
- 알림은 `serviceOwned`·`RANGING`·live peer·callback 수신 2초 이내의 유효 표본만 최근 거리로 표시한다. callback이 없어도 readiness 갱신에서 표시를 만료시키며 peer 정지·endpoint close·정리 즉시 제외한다. 최신 callback을 우선하고 동시 시각에는 작은 peer index를 선택하며 같은 peer의 거리/각도만 쓴다. 지난 표본은 진단 근거로만 보존하고 정리 실패·중지·오류를 거리보다 우선한다.
- 실제 이번 세션 capability에 따라 AoA를 요청한다. v55 당시 raw 각도·confidence는 독립 검증 후 RAM에만 두었다. 사용자가 선택한 “360도 검증부터 진행”에 따라 v59는 동일 거리 표본의 raw 각도·독립 축별 confidence·세션 지원 여부를 아래 schema24 계약으로 기존 순환 로그에 기록한다.
- UWB AoA의 설치 모듈 radians·공개 API degrees 충돌과 단위 식별/실차 앞뒤 근거 부족은 유지된다. **UWB 정밀360도**는 검증 중이며 단위를 추정·변환하거나 좌표 화살표와 합성하지 않는다. v59의 회전 화살표·GPS·나침반 미추가는 당시 범위다. 현재 v66의 별도 WGS 좌표·폰 진북 기반 대략적 안내는 아래 계약을 따르며 UWB 전후 판정 성공이 아니다.
- 소스 구현과 호스트 합성 smoke는 실제 BLE/UWB RF·잠금 지속·거리·방향·native 종료의 기기 검증과 별개다. v54 설치·앱 버전 표시 이력은 v55 기기 성공 근거가 아니며, v59 로그 추가 역시 설치·UI·실차 방향 검증 성공을 뜻하지 않는다.

### v61 FiRa 식별자·종료 계약 정정

- request `vd0.u0.field1`은 endpoint enum이 아닌 **uint32 상관 ID**다. request·plan·소유 세션의 `requestSessionId: Long`은 `0..0xffff_ffffL`을 끝까지 보존한다. 누락 기본값0·상위 bit·최댓값을 허용하고 중복 검사는 유지한다. response `vd0.v0.field1`은 원 ID를 그대로 echo하며0은 proto 기본값에 따라 생략한다. v60의 request1..11 제한은 잘못된 해석으로 정정한다.
- 새 FiRa/backend `firaSessionId: Int`와 request ID는 별개다. 기존 backend nonzero 정책은 유지하되 공식 `SecureRandom.nextInt()`의 보장으로 설명하지 않는다. peer 주소·peer index·Android session handle·상위/하위 bit에서 stop 대상 ID를 추정하지 않는다.
- stop/stopped `vd0.y1/z1`은 **0=NONE을 포함한0..11 enum** 목록이다. 알려진 stop값을 `Long`으로 확장해 원 request ID와 exact 비교하며 정상 부분 stop은 해당 세션만 정리한다.0은 exact0 ID 선택이지 전체 종료 표시가 아니다.
- 빈 목록·unknown enum·하나라도 미매칭인 stop은 회차 봉인·소유 RF 전체 로컬 정리·새 TX 금지로 보낸다. 이는 **우리 기존 fail-closed 정책**이며 공식의 미매칭 전체 종료 동등성을 주장하지 않는다.
- 자연 종료·timeout·peer 종료의 로컬 정리는 uint32 전체 ID에 대해 가능해야 한다. 정리 성공 뒤 stopped에는 원 ID 중0..11로 표현 가능한 항목만 직렬화한다. 혼합 목록은 해당 항목만 보내고 전부 비표현이면 새 TX 없이 `TESLA_UWB_SESSION_STOPPED_NOT_SENT`를 남겨 완료 정산한다. 실제 송신과 통지 처리 완료는 분리한다. **공식 `oc0.e.G`는 enum filter 뒤 빈 `z1`도 생성하므로 TX 생략은 공식과 다른 우리 보수 정책**이다.
- response 대기 중 stop된 plan은 늦은 BLE 완료 callback에도 RF를 시작하지 않는다. 취소·실패·OFF·권한/owner 상실의 전송 봉인, native close 불명의 lease 유지, 중복 close·late callback 봉인, 부분 세션 주소/STS 소거 격리를 유지한다. 기존 인증·권한·owner/token/VIN·replay·capability/config·기한·backend와 마이크/프렁크 경계는 바꾸지 않는다.
- [v61 REA·원 DEX 근거](Tesla-Integration.md#v61-rea원-dex-대조--fira-식별자-계약-정정)는 정적 계약이다. v60 실차는 로컬 `UNSUPPORTED_ENDPOINT`로 RF 전 종료됐다. 이후 v61 설치·호스트/비차량 회귀는 통과했지만10/26 17:07 실차1회는 키 인증·CCCD·native0·notification12 뒤30초 협상 기한이 만료됐다. request 처리·RF/거리/각도 성공은 관측되지 않았으며 ID 수정의 차량 수락 효과로 단정하지 않는다.

### v65 단말 정보·수신 시각 안전 요구사항

- wire·enum·실제 Android 데이터·구독/해제 상세는 [단말 정보 응답 정본](Tesla-Integration.md#v65-단말-정보-응답거리-receipt-시각)을 따른다. metadata는 기존 UWB owner·인증 송신 경로 안에서만 처리하며 모델/앱 버전 위장·가짜 배터리·미관측 AVAILABLE·종료 후 송신을 금지한다.
- ONCHANGE의 단일 구독·최신 변경 coalescing·모든 receiver/listener 해제와 실패 시 정리 불명 예약을 요구한다. route/UUID·AEAD·replay·owner/token/VIN·OFF·권한·기한·bounded queue 경계는 유지한다.
- field3 요청은 단말 정보나 거리 승인과 별개다. UNLOCK/DRIVE 자동 권한 승인과 임의 rejection을 추가하지 않으며 기존 키·마이크·프렁크·잠금/주행 제어 권한을 확대하지 않는다.
- 거리 source timestamp는 원값, receipt는 callback ingress monotonic, 처리 시각은 queue dispatch로 구분한다. 알림2초·유효 receipt+10초 무수신 종료·최초60초 및 기존 수동/협상 기한은 불변이며 지연 처리로 freshness를 새로 부여하지 않는다. 만료·권한 상실·close 뒤 queued 표본으로 현재값을 부활시키지 않는다.
- v65 당시 schema27과 v67의 [schema28 위치 관측](Tesla-Integration.md#v67-metadata-주소-처리위치-관측-정본)은 도입 이력이다. [v69 schema29](Tesla-Integration.md#v69-선행-rx-수신-경계-정본)는 기존 필드의 고정 enum만 확장하고 기존1..28 해석을 보존한다. field44 보완·과거 호스트 통과·설치를 실차 RF 원인 해결이나 유효 거리/방향·차량 수락으로 확대하지 않는다. channel·STS·AoA·timeout·retry와 기존 안전 정책은 그대로다.

### v66 좌표 안내·접근 한정 수집 요구사항

- 전송·좌표 선택·시각·FGS IPC의 단일 정본은 [v66 좌표 기반 나침반·UWB 병행](Tesla-Integration.md#v66-좌표-기반-나침반uwb-병행)이다. 기존 앱 키·단일 GATT에서 domain3 READ_ONLY 위치를15초 단발 sidecar로 읽고 domain2 UWB의 crypto/identity/replay·기한·주 전송 우선순위를 분리한다. 위치 거절/무응답은 UWB 독립, 실제 공유 transport 오류는 전체 실패다.
- 좌표/폰 센서값은 RAM 전용이고 raw GPS·heading·절대 GPS/state 시각의 로그·영속/백업·서버 전송을 금지한다. [v67에 도입한 위치 관측](Tesla-Integration.md#수정2--schema28-비민감-위치-관측)은 좌표 없는 typed 관측만 허용하며 이후 schema에서도 유지한다. 현재 차량 위치와 DriveState의 목적지를 혼동하거나 GCJ·누락/서로 다른 family 축·state/receipt 시각으로 정상 WGS fix를 꾸미지 않는다.
- 차량60초·폰15초·heading2초의 개별 TTL과 미래2초를 적용한다. 폰 accuracy100m 초과는 숫자를 숨기고 근처 `max(10m, accuracy)`에서는 방향을,1km 초과에서는 화살표를 숨긴다. 시계 샘플 지연은 일시 숨김, 실제 후퇴는 봉인이다. 임계값은 안내 정책이지 UWB/접근 인증·탑승·제어 조건이 아니다.
- 실제 AltBeacon BeaconService의 connectedDevice|location **양성 type ACK → armed**와 실제 phone source 수집을 구분한다. armed idle은 GPS/센서 OFF이고 현재 동일 serviceUwbRequest 접근에서만 시작한다. 위치 거절/timeout/null·좌표 없는 operation 종료는 해제, 유효 fix는 원 나이를 반영한60초 이내 남은 기간만 유지한다. 만료에는 긴 UWB 회차 중에도 해제하고 새 poll/retry를 추가하지 않는다.
- 선택 background 위치 권한은 설정의 **항상 위치 허용(선택)**에서 사용자 직접 승인만 허용한다. visible/unlocked에서 시작한 location FGS의 HOME·잠금 유지와 boot/복원을 구분한다. background 권한 없는 복원은 BLE/UWB 유지·좌표 명시 재개, 허용된 복원도 새 owner·빈 좌표다. 권한 복귀로 죽은 서비스를 재시작하지 않는다.
- OFF·VIN/owner/권한 상실은 raw RAM·late callback을 봉인한다. source/FGS 정리 불명은 기존 예약·FGS·재입장 차단을 유지한다. 자동 마이크·프렁크 미연결과 수동 작업의 화면/잠금 조건은 불변이다.

### v67 metadata 주소·위치 관측 안전 요구사항

- unsigned field44만 to 없음/DOMAIN0·2 synthetic allowlist를 적용한다. 명시 route/UUID exact 검사를 body semantic decode보다 먼저 수행하고 signed 응답의 상관관계·AEAD·replay와 FiRa/stop 경로는 변경하지 않는다. 실차 목적 domain/enum 복원·RF 원인 해결로 설명하지 않는다.
- schema28 optional `navigationObservation` / `VEHICLE_NAVIGATION_OBSERVATION`은 실제 sidecar 응답·authEvidence·최종 reason·frame TX·source/FGS 정리와 presentation status 전이만 기록한다. 생성/SDK 접수/전체 frame 완료·세션 인증/위치 fix/거리 성공은 별개다. 미관측을0·실패·미시도로 보충하지 않고 raw 위치/heading·시각·주소·키·ID·token을 넣지 않는다.
- 관측으로 수집·RF·freshness·기한·retry·권한 동작을 바꾸지 않는다. field3 grant/rejection·wake·cloud·키 등록·프렁크 추가는 미승인·미구현이며 검증 전 설치/실차 완료로 표시하지 않는다.

### v68 초기 실제 단말정보 안전 요구사항

- 기존 키 HMAC 검증을 통과한 UWB operation에서만 기존 실제 `source.snapshot(false)`의 field40을 field58 앞에 한 번 전송한다. 초기 배터리/thermal 조회·구독·가짜 지원값은 금지하고 명시 field44 GET_MODEL/ONCHANGE 계약을 보존한다. 반복 field1으로 metadata/capability를 재송신하지 않는다.
- `TESLA_UWB_INITIAL_DEVICE_INFO_SENT`는 전체 field40 frame의 실제 성공 callback 완료에만 발행한다. v68 당시 schema28 유지와 metadata raw값 미기록 계약은 도입 이력이며 v69의 enum 확장과 구분한다. 모델 원문·모델/버전 hash·metadata raw값은 로그에 넣지 않는다. 생성/SDK 접수/전송 완료·차량 수락·native RF·거리 성공은 구분한다.
- 공식 onWhitelist 연결 약1초 뒤와 우리 HMAC 검증 후 즉시라는 시점/보안 차이를 보존해 설명한다. 기존 single pump·AEAD·route/UUID·replay/counter·owner/OFF/권한·30초 협상·15초 sidecar·첫 거리60초를 완화하지 않는다. field19 재송신·passive-auth DRIVE·field3 grant/rejection·GET_STATUS legacy 초기화는 이번 변경에 추가하지 않으며 초기 metadata 보완을 실차 원인 해결로 단정하지 않는다.

### v69 선행 RX 수신 안전 요구사항

- [수신 경계 정본](Tesla-Integration.md#v69-선행-rx-수신-경계-정본)에 따라 비활성·oversize·음수/미래 ingress·실제 now 역행·기존 전체/응답 만료 거부를 먼저 적용하고, `0 <= receivedAt < conversation.startedAt`만 parse 전에 `TeslaBleStep.Ignored`로 제외한다. ingress를 처리 시각으로 덮지 않는다.
- 제외 수신은 인증·metadata·FiRa·좌표·성공·새 BODY fallback·actuator를 만들지 않는다. phase·기한·request identity·counter/replay·HMAC/AEAD·domain/route/UUID는 불변이며 schema29의 `IGNORED` / `RESPONSE_BEFORE_START`는 관측 분류일 뿐이다.
- RF 설정·기한·retry·passive-auth DRIVE·field3 응답·마이크·자동 프렁크 통합을 추가하지 않는다. 기존1..28 해석·원문/새 시각/PII 미추가와 수동 작업의 승인·화면·잠금 경계를 유지한다.

### v70 FiRa 재요청 안전 요구사항

- 공식 REA·동일 원 DEX 보완의 출처와 한계·교체/유지 순서·자원 상한은 [통합 정본](Tesla-Integration.md#v70-fira-재요청-교체유지-정본)에 둔다. 같은 request ID는 실제 old close 뒤 교체하고 다른 ID는 유지한다. 이전 response/close callback과 세대 표본이 새 세대를 시작·부활시키지 못해야 한다.
- 기존 HMAC/AEAD·route/UUID·counter/replay·owner/OFF/권한·첫 거리/무수신/정리 기한과 예약 보존을 유지한다. 재요청은 새 거리 수신·freshness·wake lock 갱신이나 metadata/source·좌표 sidecar 재시작의 근거가 아니다.
- v69 실패의 로그에 없는 요청 ID·payload를 복원하지 않는다. 호스트 실제 consumer·독립 peer 통과와 설치를 RF 수신·유효 거리/방향·자동 음성/프렁크 연결로 확대하지 않는다.

### v71 기한 관측 요구사항

초기 협상·전송 완료 대기·진행 단계·전체 작업의 실제 만료 원인을 구분하되 기존 종료 reason·기한·통신·권한을 유지한다. 과거1..29 로그와 미관측 null에서 원인을 추론하지 않으며 정리 실패·OFF·권한 상실을 기한 실패로 바꾸지 않는다. [관측 계약](Tesla-Integration.md#v71-기한-만료-원인-관측)은 진단 보강이지 실차 거리 실패 해결이나 다음 제어 단계의 합격 기준 충족이 아니다.









## 시간 정책

- 연결 음성 대기에는 고정10초/90초 종료가 없다. 초기 연결/인증은 유한하며 이후 새 유효 P가 있어야 수명을 유지한다.
- 발화 시작부터 최종 판정10초·인정 후 handoff5초·차량 명령 인정부터40초는 서로 다른 기한이다. 과거 수동 진단 전체40초를 제품 연결 대기 상한으로 적용하지 않는다.
- 종료 후 같은 접근에서는 자동 반복하지 않는다. 실제 후보 철회/만료와 새 광고를 요구하고 scan pause·GATT·정리 시간을 이탈로 세지 않는다. 동의·권한 복귀·이전 Intent만으로 종료 회차를 재생하지 않는다.

## 안전 요구사항

- 정확한 허용 문법으로 최종 인식 결과 전체를 평가한다. 단어 포함 여부나 부분 인식만으로 실행하지 않는다. 안전 분류와 명령 의도는 세션 메모리에서 처리한다. 사용자가 직접 시작한 개발 시험 전용 파일 이외에 임의 원문을 보관하지 않는다. 진단 화면의 n-best 표시는 RAM 상태일 뿐 보관이 아니며, 표시된 후보나 문장 인정은 차량 실행 허가가 아니다. 저장 녹음 재시험은 마이크·차량 경로와 분리하고 차량 명령을 절대 보내지 않는다.
- 기존 `FrunkVoicePolicy`의 정확 wholephrase·n-best 취소 우선을 유지한다. 실제 양수 유한 점수가 제공되면 후보 수와 점수를 검증하고 채택 후보0.85 이상을 요구한다. 점수 미제공은 점수 gate만 생략하며 나머지 안전 조건을 생략하지 않는다. 제품의 비명령/낮은 점수는 미전송 후 새 발화 대기이고 취소·실패·기한 만료는 회차 종료다.
- 실행 직전 명시적이고 신선한 주차 P와 권한을 확인한다. 기어 `null`, 오래된 상태, 속도 0을 P로 추정하지 않는다.
- v22의 로컬 BLE `GetDriveState`에서 v41 실차의 인증된 P·원본 시각 수신을 확인했다. v42는 음성 확인 후 같은 차량 작업의 신선한 P를 실행 gate에 연결했지만 실제 프렁크 전송·개방은 미검증이다. 화면의 지난 조회를 실행 허가로 쓰거나 OAuth·API 키 발급을 필수로 확대하지 않는다.
- 차량 요청 전 취소는 전송을 막아야 한다. 차량 요청 후 취소는 서버·차량에서 철회되었다고 보장할 수 없으며, 결과가 불명확하면 재전송하지 않는다.
- 만료·취소된 명령을 저장했다가 네트워크 복구 후 실행하지 않는다. 무제한 재시도·차량 깨우기는 허용하지 않는다.
- 전송·차량 승인·물리 완료를 구분한다. 완료를 관측하지 못하면 “열렸어요”라고 말하지 않으며, 명령 결과 `UNKNOWN`은 별도로 안내한다.
- 오류·취소·이탈·시간 초과에서도 마이크, STT, 버퍼 등 세션 자원을 해제한다. 저전력 접근 감시 서비스의 존속을 곧 녹음 지속으로 해석하지 않는다.

## 실차 시험 로그

- 비민감 진단 이벤트를 앱 내부 파일에 보관하고 시험 후 USB 디버깅 연결에서 회수한다. 이 기본 로그 동의는 외부 전송 승인이 아니다. 개발용 마이크 음성 시험은 기본 저장 안내를 표시하고 사용자의 직접 시작 시 녹음·최종 원문을 전용 영역에 보관한다.
- 프로세스·시험 식별자, 시각, 허용된 이벤트 코드와 권한·관찰·오디오 상태를 기록한다. 실차 음성 시험은 기존 마스킹 문장·신뢰도·판정 사유만 일반 순환 로그에 추가한다. VIN·Bluetooth 주소·association ID·위치·음성 녹음·임의 원문·예외 원문은 일반 로그에 넣지 않는다. 개발 시험 전용 녹음 보관과 사용자가 등록한 VIN의 암호화 설정 저장은 진단 로그와 별개다.
- 기존 `events.jsonl`은 보존한다. 승인된 새 `events-v2.jsonl`과 `.1`~`.3`만 파일당 512KiB·전체 2MiB 상한으로 순환한다. 비동기 큐는 512개로 제한하며 쓰기 실패·유실 가능성을 표시하되 감지 서비스를 중지시키지 않는다. 반복 광고는 집계하고 상태 전이·오류를 기록한다.

### 과거 UWB 관측 스키마 보존

아래 v59~v64 거리/각도·UWB 수신 관측은 기존 로그와 분석기 호환 계약이다. v76에서 UWB 표본을 새로 수집하거나 회전 시험을 운영 요구로 되살리는 근거가 아니다.

- v59의 FieldLog schema24는 같은 `lastReceivedSample`의 거리·peer·수신 시각에 `uwbLastAzimuthRaw`·`uwbLastElevationRaw`와 독립적인 `uwbLastAzimuthConfidence`·`uwbLastElevationConfidence`를 함께 기록하고, 세션의 `uwbAzimuthSupported`·`uwbElevationSupported`를 추가한다. raw는 음수를 허용하는 유한 Double/null, confidence는 축별 0..2 정수/null, 지원 여부는 Boolean/null이며 단위 변환이나 누락값의 0/false 대체를 하지 않는다.
- 다음 표본에 각도·confidence가 없으면 이전 값을 이월하지 않는다. 반복·종료 스냅샷의 지난 표본은 새 수신이 아니며 v1..v23 로그와 해석을 보존한다. 추가 필드는 비민감 숫자·Boolean/null만 허용하고 VIN·MAC·STS·GPS·자유 문구를 기록하지 않는다. 사용자 [정차 360도 시험](Tesla-Integration.md#v59-360도-검증용-raw-계측) 이후 USB 로그 회수·분석이 필요하며 로그 저장 자체는 단위·앞뒤 판별 성공 증거가 아니다.
- v60의 FieldLog schema25는 서비스 UWB의 같은 Operation에서 관측한 GATT 단계·사건·실제 elapsed 시각·CREATE/RECONNECT·SDK 접수·원 status/state·CCCD·연결/프로필/RX 관측을 추가한다. `connectedObserved`는 이번 작업에서 연결 성공을 관측했다는 뜻이지 현재 연결 유지나 인증 성공이 아니다. 미관측 원 코드는 null이며 SDK 접수를 callback 완료로 만들지 않는다. 신규 회차는 초기화하고 terminal 스냅샷은 보존하며 GATT 사건을 새 거리·각도 수신으로 세지 않는다. 이전 schema1..24는 새 필드 미관측으로 해석하고 기존 순환 상한·민감정보 제외를 유지한다.
- v62의 schema26은 서비스 UWB의 notification·완성 frame·실제 protocol 소비를 다른 분모로 기록한다. 기존 GATT RX 사건에는 해당 notification의 decoder frame 산출·미완성/실패를 추가하고 PROTOCOL 사건에는 실제 반환 step·입력 형식·기존 auth evidence·AEAD 검사·FiRa 분류와 비민감 header/제외 사유를 담는다. 원문·키·STS·VIN·MAC·UUID는 기록하지 않는다.
- 새 회차는 지원 카운터0·미관측 메타 null, schema1..25의 새 필드는 null이다. protocol별 header/암호/분류는 reset하고 terminal·capability·거리의 지난 snapshot을 새 수신으로 세지 않는다. 정상 FiRa를 `RESPONSE_INVALID`로 오표시하지 않되 수락·보안·replay·기한·backend 정책을 바꾸지 않는다. RX/PROTOCOL 관측은 거리·wake lock 갱신이나 차량 제어 허가가 아니다.
- v64 schema27은 UWB observer의 미분류/해석 오류 plaintext에 한해 최상위 필드 번호·wire·길이만4096바이트/8항목/135자 이내로 요약한다. 현재/직전 생성 요청과의 header 일치 분류는 인증·수락과 분리하고 이전 key/hash/replay context를 보존하지 않는다. raw 값·본문·식별자·해시·자유 문구를 제외하며 Kotlin/Python strict 검증·부분 요약 제외·수신별 reset·schema1..26 미관측·새 PROTOCOL 사건만 집계를 요구한다. 이전 응답 수락·복호·재시도·기한·차량 동작은 바꾸지 않는다.
- 기록된 이벤트는 프로세스 재시작 후 보존하되 종료 중 수신하지 못한 이벤트나 아직 저장하지 못한 내용을 복원했다고 표현하지 않는다. 로그가 없다는 사실만으로 차량 접근이 없었다고 단정하지 않는다.

## 과거 BLE 반복 시험의 경계와 로그 스키마

이 절은 기존 주말 BLE 비교 시험·접근 읽기 모드와 버전별 로그 해석 계약을 보존한다. 현재 사용자 표면의 제품명·조작 흐름이 아니며 감지만 복원·UWB 없음·45초 회차 lock·v55 `VEHICLE_SERVICE_UWB` 등은 해당 버전 범위다. v76에는 위 연결 음성 계약을 적용한다. 과거 로그·이벤트명·스키마를 삭제하거나 현재 제품 표현으로 재해석하지 않는다.

- 사용자가 명시적으로 시작한다. 비 self-managed Bluetooth association 한 개·Bluetooth ON·`BLUETOOTH_CONNECT`·알림 허용을 요구한다. AltBeacon 보조 스캔은 `BLUETOOTH_SCAN`·정확한 위치 동의·시스템 위치 ON을 추가 요구한다. 권한은 사용자가 직접 승인하며 UWB 권한·무필터 fallback은 추가하지 않는다. 로그 실패는 감지 입장 차단 조건이 아니다.
- **역사 구분:** v27 도입 당시 보조 스캔에서는 AltBeacon `BeaconService`가 location FGS·스캐너·알림 하나를, bound-only `ObservationService`가 CDM·후보 정책·기존 GATT 정리를 소유했다. 이후 v55~v65의 실제 BLE FGS는 connectedDevice였고 location FGS/백그라운드 위치 권한을 사용하지 않았다. v66은 실제 BeaconService의 connectedDevice 기본 감시에 선택 좌표 lease의 location type ACK를 추가한다. 따라서 과거 “BeaconService location 소유”를 v55~v65의 실제 유형이나 현재 센서 상시 수집으로 읽지 않는다. 마이크/STT·다른 진단의 상호 배제와 HOME·잠금 유지 경계는 각 경로 계약을 따른다.
- 기준 방식은 실제 CDM BLE 출현당 한 회차이며 종료 후 실제 이탈을 기다린다. 개선 방식은 선택한 CDM·외부 BT·필터 스캔 증거를 하나의 후보로 병합하고 후보와 GATT 회차 순번을 구분한다. BT 보조를 꺼도 비교 증거만 기록하며 GATT를 유발하지 않는다. 자체 GATT 중/close 후의 BT 연결 신호는 억제하고 BT 연결 해제는 기존 증거 철회에만 사용한다.
- 등록 주소 비교 프리셋과 감지만·스캔·BT 보조·백그라운드 연결·제한 재시도는 시작 전 RAM에서 선택하며 실행 중 고정한다. 감지만 모드는 GATT·회차 wake lock을 발급하지 않는다. 등록 주소 비교의 `autoConnect=true`는 별도 옵션이며 두 비교 프리셋 기본은 false다. 직접 GATT 키/상태 읽기는 v40부터 아래 연결 정책을 적용한다.
- 필터 스캔은 AltBeacon 2.22.0의 `ForegroundServiceScanStrategy`와 `LOW_POWER`를 사용한다. 5분 제한에 대비한 주기 재등록은 새 접근이나 GATT 전 정지 확인이 아니다. 실제 수신 시각으로 오래된/역순/중복 표본을 거절하고, 명시적 native stop 확인·콜백 세대 봉인을 유지한다.
- stock 비비콘 콜백에는 timestamp/필터 주입 계약이 없으므로 배포 소스의 좁은 raw ScanResult/정확한 OS 필터 어댑터를 사용한다. 가짜 beacon parser·주소 고정 가정·무광고 watchdog·상시 wake lock은 추가하지 않는다. FGS fallback/미실행은 감지 지연·제한으로 표시한다. 후보 만료 시험값은 실제 감지율 검증값이 아니다.
- 등록 주소 비교 모드의 재시도는 선택된 실패에만 후보당 최대2회·정리 포함 총40초, 이전 close 후2초·잔여12초 이상을 요구한다. 접근 인증 모드는 v39부터60초 이탈 대기 없이 일시 GATT 실패를 close·예약 반환 확인→3.5초→완료 이후 실제 수신한 새 광고에서 제한 복구한다. 후보당 최대2회·기존40초 예산은 유지하고 성공·보안/프로토콜 오류·정리 불명·중지는 자동 반복하지 않는다. 인증 모드의 광고 유효/부재 기준은10초이며 GATT/정리 시간은 부재로 세지 않고 정리 후10초 재관측 유예를 둔다. 비인증 후보 TTL과 초기133 내부 제한 재접속은 별개다. 중복 출현·자기 유발 BT·늦은 콜백으로 새 후보/회차를 무한 발급하지 않는다.
- 직접 GATT 읽기는 지원 OS(minSdk36)에서 autoConnect=true로 생성한다. 접근 인증의 전송 전 초기133에만2초 후 같은 handle의 connect()를1회 호출하며, 기존 close 후1초/새 handle 재접속 경로는 제거한다. 대기 중 성공/중복/이전 generation을 구분하고 SDK 거절·기한/권한/BT/OFF 상실은 종료한다. 최종 close와 예약 반환/보존, 광고10초·전체40초 기한을 유지하며 SDK 접수 Boolean을 연결·인증 성공으로 표시하지 않는다.
- 직접 GATT 쓰기는 v41부터 SDK 미접수201만 같은 조각으로100ms 뒤 최대2회 추가 발급한다. 새 Request 토큰·원 쓰기5초/회차40초 기한·취소/권한/OFF 게이트를 유지한다. SDK0 뒤 callback 실패·timeout·다른 SDK 오류/예외는 같은 쓰기를 재전송하지 않는다. 이 제한값은 Tesla APK의 확정 정책이 아니다. 인증된 BODY의 절전 원 코드와 수신 시각은 진단용 지난 관측이며 UNKNOWN을 awake로 보정하거나 DRIVE 준비·현재 P·제어 허가로 승격하지 않는다. 자동 차량 깨우기·bond는 추가하지 않는다.
- 앱·알림 중지·Bluetooth/권한/등록 조건 상실에는 신규 트리거를 봉인하고 bounded 정리를 수행한다. 로그 실패는 별도 진단 상태로 남긴다. 로컬 close 실패 때 예약과 미정상 marker를 유지한다.
- 감지 ON 설정과 실행 상태는 분리한다. 복원은 광고명 감지만 허용하고 차량 연결/명령/마이크를 재생하지 않는다. 백그라운드 location FGS 시작 제한·force-stop·권한 철회 때문에 복원이 거절될 수 있으며 앱에서 직접 다시 시작하도록 안내한다. `ApplicationExitInfo`의 종료 사유는 관측값이며 누락된 방문 원인을 확정하지 않는다.
- 이전 PendingIntent receiver/token은 고아 등록 정리 전용으로만 남긴다. 새로운 PendingIntent 스캐너와 IntentScanStrategy를 병행하지 않으며 고아 전달로 감지·GATT를 복원하지 않는다. 정리 불명은 신규 진단 입장 차단을 유지한다.
- 대기 중 마이크와 wake lock은 사용하지 않는다. GATT 회차의 partial wake lock은 최대 45초이며 서비스 존속 자체가 CPU 실행·모든 차량 접근 수신·주말 전체 생존을 보장하지 않는다.
- 기존 등록 주소 GATT 비교는 서비스/TX/RX·구독·정리만 검사하고 TX 인증·명령은 없다. 별도 접근 인증 모드만 BODY·DRIVE 읽기를 위한 인증/TX를 수행한다. 두 모드 모두 키 등록·차량 제어·HTTP·마이크·UWB는 없고 RX 원문·식별자를 상태/로그로 내보내지 않는다.
- 원격 해제는 CCCD `[0, 0]` 읽기 성공으로만 확인한다. 로컬 close·disconnect·구독 증거를 분리하고 미확인을 성공으로 표시하지 않는다.
- 파일 스키마 v6는 최초 수신/처리 시각·지연·거절 사유, 후보·회차, GATT 요청 반환/콜백·첫 RX와 본시험/정리 SDK status를 분리한다. SDK status 미수신은 null이며 0이나 성공으로 대체하지 않는다. 구독 COMPLETE·0 RX·UWB 세션 start는 인증·실제 방문·거리·잠금 해제 성공이 아니다.
- 파일 스키마 v8은 스캔 예약 지연·제한 복구와 광고 전달 처리 시점의 화면/잠금 값을 추가한다. 처리 시점의 잠금은 광고 관측 시점의 잠금을 증명하지 않으며 이전 스키마의 누락은 false/정상으로 채우지 않는다. 예약 성공·타이머 지연·실제 광고 수신을 구분하고 radio 정상 수신을 확인하지 못한 경우 조용한 먹통 자동 복구 완료를 주장하지 않는다.

## 성공 판단의 제한

이 문서는 목표와 안전 경계를 정의할 뿐, 호출어 인식률, 오프라인 한국어 인식 가능성, Android SDK 기능 지원, 저전력 접근 신호의 신뢰성, 차량 동작 성공을 보장하지 않는다. 각 항목은 실제 기기와 차량에서 별도 검증한다.
