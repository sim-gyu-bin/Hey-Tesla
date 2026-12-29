# Android 네이티브 아키텍처

> **v1.0.0 (`versionCode = 102`) 아키텍처 전환**: 자체 BLE 스캔(`:altbeacon`), 직접 GATT 연결, 수동 BLE 프로토콜/키 관리, CDM/위치 권한을 전면 제거하고 **스캔 없는 근접 감지(`proximity/`) + 기존 음성 파이프라인(`speech/product/`) + 중계 서버 없는 직접 Tesla Fleet API(`fleet/`, Bolt SDK `3.1.5`)** 단일 `:app` 모듈 구조로 전환했다. 기존 BLE 아키텍처는 `archive/ble-v0.101.0` 브랜치와 아래 역사 절에 보존한다. 현재 버전·설치·검증 수치는 [기기 검증 단일 정본](Device-Validation.md#현재-소스설치검증-상태)에만 둔다.

[Wiki 홈](Home.md) · [요구사항](Requirements.md) · [상태 머신](State-Machine.md)

## v1.0.0 스캔 없는 근접 + 직접 Fleet API 구조

- **단일 모듈**: `:app`만 유지(`:altbeacon` 및 `*.proto` 제거). 의존성에 `com.boltfortesla:tesla-fleet-sdk-kotlin-android:3.1.5` 추가.
- **`proximity/`**:
  - `TeslaNotificationListener` (`NotificationListenerService`): Tesla 공식 앱(`com.teslamotors.tesla`)의 Phone Key 연결/해제 알림 변화만 비민감 분류(`TeslaNotificationParser`). 알림 원문 미저장·미로깅.
  - `BluetoothAclReceiver` + `GattConnectionInspector`: `TRANSPORT_LE` ACL 이벤트 및 `getConnectedDevices(GATT)` 읽기 전용 보조 확인(차량 오디오 `TRANSPORT_BREDR` 무시, BLE 스캔 0회, `connectGatt` 0회).
  - `ProximityCoordinator`: 1.5초 디바운스, 30초 이탈/완료 쿨다운, disarm/복원 시 과거 신호 미재생.
- **`fleet/`**:
  - `FleetVirtualKeyStore`: `AndroidKeyStore` EC P-256 (`PURPOSE_AGREE_KEY`) 하드웨어 키 관리, PEM 공개키 내보내기, Bolt SDK `SharedSecretFetcher`(`SHA-1(ECDH_X)[0..15]`).
  - `FleetConfigStore` / `FleetTokenStore` / `FleetSessionCacheStore`: `no_backup/tesla-fleet-*.enc` AES-256-GCM 암호화 저장소(`ATOMIC_MOVE` + `fd.sync()`).
  - `FleetOAuthClient` + `FleetCallbackActivity`: PKCE(`S256`) + 단일 `Mutex` Refresh Token Rotation + 15분 전 사전 갱신 + `POST /api/1/partner_accounts` 도메인 등록.
  - `FleetFrunkController`: Bolt SDK 3.1.5 직접 호출, 공유 OkHttp `ConnectionPool`, 모든 차량 호출 `RetryConfig(maxRetries = 0)`(타임아웃 시 자동 재시도 금지), 명령 전 `vehicle_data` `drive_state` 주차 확인(`D`/`R`/`N`/이동/`ft!=0` 차단), 수면 시 명령 확정 후 5분당 최대 1회 `wake_up`, 세션 캐시 영속화.
- **음성 파이프라인 유지**: Android 16 백그라운드 마이크 FGS 예외를 위해 `AssistantService`(`VoiceInteractionService`) + `ProductMicrophoneService` + `ProductVoiceController`("프렁크 열어줘" 1종, OpenAI `gpt-live-transcribe` 온라인 우선 + 로컬 `Zipformer` 폴백, Silero VAD + Option A 가드, 주머니 진동 안내)를 그대로 재사용한다.

## 과거 BLE 아키텍처 (v0.50–v0.101 역사 기록)

> 아래 내용은 BLE 직접 제어 시점의 역사 기록이며 v1.0.0 현존 소스 목록이 아니다.

## v99 음성 모델 수명

- 등록 키와 검증된 인터넷이 있으면 연결별 프리로드에서 두 Silero VAD만 소유한다. 오프라인·미등록이면 Zipformer도 미리 연다. 실시간 전사 준비 실패가 확정되면 음성 수집과 병렬로 로컬 인식기를 준비한다. VAD는 이 로드를 기다리지 않는다. 로컬 인식과 다음 재대기는 같은 회차에서 한 번만 생성한 인식기를 공유하고, 종료 시 진행 중인 로드와 실제 해제를 기다린다.
- 로컬 인식기는 `noBackupFilesDir/sherpa-zipformer-ko-v1/`의 모델·어휘 5개를 절대 경로로 열고 CPU 4스레드를 요청한다. 전개는 임시 파일을 원자 이동하고 크기 검증 뒤 완료 마커를 게시한다. 다음에는 마커와 크기가 맞으면 재사용한다. 전개 실패 시 APK 자산으로 읽되 JNI 생성 실패 뒤 다시 생성하지 않는다.
- 음성 데이터나 네이티브 인식기를 회차 밖에 캐시하지 않는다. 취소·P 상실·시간 초과에는 먼저 봉인한다. 로드·디코드의 실제 반환과 생성한 자원의 정리 확인 전에는 명령이나 예약을 넘기지 않는다. 로컬을 열지 않았다면 두 VAD만 해제하며 생성·정리 불명은 재시작 전까지 차단한다.

## v95 공존 경계

- AltBeacon의 원시 이름 필터만 `LOW_POWER`로 등록한다. 단건과 배치 모두 연결 가능한 결과만 남긴다. 최초 광고는 접근 후보일 뿐이다. 같은 스캔에서 원 수신 시각 차이가 4초 이상인 새 광고를 받아야 스캔 정지 확인과 연결 소유권·권한·동의 검사를 거친다. 실제 스캔 중 10초간 유효 광고가 없으면 만료한다. 연결을 위한 스캔 중단 시간은 이탈이 아니다.
- 초기 연결 8초는 서비스 한정이며 동일 핸들 재시도도 기한을 갱신하지 않는다. 미접수 `201`은 같은 조각에만 100·250ms 추가 대기를 허용한다. 쓰기 중 조립이 끝난 응답은 활성 HELLO/STATUS의 도메인·경로와 대조한다. 알려진 다른 도메인 또는 같은 도메인의 다른 16바이트 경로만 조기 제외한다. 등록·모호한 응답은 기존 처리로 넘기고 큐 한도 8개/8192바이트, 서명·인증·수신 시각을 유지한다.
- 후행 검사 실패는 내부 공백, 후행 상대/절대 음량, 보조 Silero 다중 구간/미감지, 관측 부족을 구분한다. 240ms 공백, 보조 224ms 종료, 상대 기준 `max(200, p90 × 0.25)`, 절대 RMS 1000·1초 관측을 유지한다. 일반 로그에는 비민감 거절 코드만 추가하고 제품 PCM·원문은 남기지 않는다. 전용 결과의 `reason`도 같은 코드를 사용한다.

## 기능별 실제 소스구조

현재 Gradle 구성은 Android 애플리케이션 **`:app`과 배포 소스 라이브러리 `:altbeacon` 두 모듈**이다(`settings.gradle.kts`). 아래는 `app/src/main/java/com/heytesla/app/` 기준 Kotlin 소스 폴더이며 일반 구현 package도 `com.heytesla.app.<폴더 경로>`에 맞춘다. `app/` 소스 폴더는 런타임을 뜻하며 별도 Gradle 모듈이 아니다. 공유 보안/GATT 회귀는 기능별 connection 경로에 유지한다.

| 소스 폴더 / 일반 구현 패키지 접미사 | 담는 기존 구현 |
| --- | --- |
| `app/` | 앱 런타임·상태·사용자 설정 |
| `service/` | Android 서비스·리시버·수명주기·복원 |
| `vehicle/detection/` | 차량 접근·광고명 감지·스캔 후보와 감지 정책 |
| `vehicle/ble/` | Android GATT 연결·수신/쓰기·연결 소유권과 정리 |
| `vehicle/protocol/` | BLE framing·conversation·암호화 wire contract와 파서 |
| `vehicle/key/` | 앱 전용 차량 키·VIN 저장과 등록/인증 진단 |
| `vehicle/connection/` | 서비스 request·입장·fresh P monitor·연결 상태·공통 GATT 관측 |
| `vehicle/frunk/` | 제품/별도 수동 프렁크가 공유하는 정확 음성 정책·fresh P·단발 DRIVE→ACTION→BODY |
| `speech/` | 제품·비교진단 공통 로컬 인식기, 수동 Android STT·PCM 캡처·지원 조회·시험 녹음 |
| `speech/product/` | 제품 RAM 전용 idle/발화 버퍼·캡처·인식 수명·실제 정리 완료 |
| `diagnostics/` | 개발자 진단·진단 상태와 시험 요약 |
| `logging/` | 비민감 이벤트·마스킹·순환 파일 로그 |
| `logging/legacy/` | 과거 좌표 관측 로그 모델. 위치 센서·내비게이션 실행 경로가 아님 |
| `ui/` | Activity 진입·Compose 화면·테마·공통 표현과 UI 콜백 |

**Manifest Android component는 패키지 일치의 예외**다. Activity·Application·service·receiver의 구현 파일은 용도별 폴더로 이동하되 기존 `com.heytesla.app.*` FQCN을 유지한다. CDM association이 참조하는 서비스, 기본 비서 선택, 기존 PendingIntent, 런처의 component identity를 끊지 않기 위해서다. 래퍼·호환 alias를 만들거나 등록 component를 교체하지 않는다.

현재 제품 시작점은 정확 광고→기존 앱 키의 인증된 BODY→fresh ASLEEP만 같은 GATT 단발 깨움→새 domain3 인증·fresh DRIVE P→제품 음성→같은 GATT 프렁크다. `vehicle/uwb`·`vehicle/navigation` 실행/UI/전용 테스트와 전용 권한을 제거했고 공유 암호/GATT/보안 경계는 `vehicle/connection`과 기존 프로토콜에 유지한다. 수동 음성/키/프렁크·암호화 VIN·사용자 설정/키·역사 REA·로그/분석기는 보존한다. `BleFieldConfig`는 과거 로그 메타데이터의 고정값이며 UWB 실행 선택지가 아니다. 아래 파일명은 별도 경로가 없으면 basename이다.


## 홈 연결 음성 서비스와 복원

- `DiagnosticRuntime.setVehicleServiceEnabled(Boolean)`는 저장 ON과 실제 감지 실행을 구분한다. 복원은 새 token·빈 후보로 시작해 새 정확 광고만 소비한다. 이전 후보·인증·P·음성·명령을 재생하지 않으며 권한 복귀만으로 죽은 서비스를 시작하지 않는다.
- `setProductVoiceConsent(Boolean)`는 ON과 별개인 기본 false 영속 동의다. 사용자가 화면 표시·잠금 해제 상태에서 명시하고, 시스템 기본 비서도 직접 Hey Tesla로 선택한다. true는 새 회차부터 적용한다. false는 저장 IO 전에 RAM 철회·음성 봉인·연결 종료를 수행하며 저장 실패에는 `productVoiceConsentSaveFailed`를 유지한다.
- AltBeacon `BeaconService`는 **connectedDevice FGS만** 소유한다. `ObservationService`는 보조 스캔 중 bound-only이며 owner/token·후보/회차·native scan pause·차량 예약·알림·정리를 관리한다. 제품 위치 source·좌표 lease·location FGS는 없고 BLE 스캔에 필요한 위치 권한과 구분한다.
- `TeslaServiceConnectionRequest`는 현재 서비스 owner/token/후보/회차/association/VIN·원 광고 기기/시각에 묶인다. 광고10초 신선도는 최초 SDK 발급까지 검사하며 실제 GATT handle 소유 후에도 live owner·권한·BT·ON·유한 초기 연결/단계 기한을 확인한다. CDM 과거 주소·자체 BT 신호는 시작 근거가 아니다.
- `TeslaBleKeyProbe`는 Android 입장·기존 키·native GATT를, `TeslaBleKeySession`은 같은 GATT의 decoder/RX queue/write pump·새 DRIVE conversation·watchdog·정리를 소유한다. `TeslaParkMonitor`는 응답 뒤2초 순차 조회와 RX5초/source10초/future2초의 명시 P gate를 공유한다. D/R/N/UNKNOWN·stale·응답 실패·disconnect는 음성을 즉시 로컬 봉인하지만 실제 기어 변화와 동시 검출을 보장하지 않는다.
- 최초 연결 준비는 `TeslaConnectionPreparationPhase.BODY → WAKE(조건부) → DRIVE`다. `TeslaConnectionWakePolicy`는 인증된 BODY의 원 ingress receipt·수면 상태를 소유한다. receipt 없음/음수/미래/5초 초과·BODY 인증 오류는 중단한다. fresh ASLEEP만 같은 GATT의 별도 깨움 전용 conversation에서 RKE 30을 한 번 허용하며 AWAKE/UNKNOWN은 깨움 없이 READ_ONLY DRIVE로 간다.
- encrypted ACK와 별도로 현재 요청 상관 일치·signature/payload 없음·명시 status OK/fault 0만 `NOMINAL_ACK`로 구분한다. 이 비인증 명목 응답은 깨움 성공으로 승격하지 않고 새 domain3 인증·독립 READ_ONLY DRIVE로만 진행한다. 두 응답 뒤에도 fresh 명시 P까지 mic·프렁크 ACTION은 0이며 물리 기상·P·개방 증거가 아니다. `REJECTED`·기타 `UNCONFIRMED`(unknown status/payload)·timeout은 중단하고 재깨움은 없다. BODY/WAKE conversation은 소비 후 폐기하고 후속2초 P poll·명령용 DRIVE→ACTION→BODY에 preflight를 재실행하지 않는다.
- 기존 single write pump의 각 실제 write 직전 owner·OFF·권한·consent·기한을 검사하며 깨움 조각/SDK201 재발급에는 원 ASLEEP freshness도 재검사한다. SDK201 미접수의 동일 frame은 기존 BUSY 제한만 적용하고 접수 후 timeout에는 재깨움이 없다. 기존 global 기한·각 실제 protocol 단계 고정10초를 유지하고 새 실제 거래만 별도 단계로 전이한다. `Waiting`·ACK 반복은 기한을 연장하지 않는다.
- runtime/UI의 `CHECKING_VEHICLE`·`WAKING_VEHICLE`은 BODY 확인·조건부 깨움 진행을 구분한다. 제품 동의 가까이에 근처 차량 전력 사용 증가 가능성을 고지하고 진행/오류/권한 상실 중에도 OFF를 허용한다.
- 선택되어 ready인 `AssistantService`만 정확 RAM ticket/lease로 `ProductMicrophoneService`를 시작한다. 이 서비스는 별도 microphone FGS·`START_NOT_STICKY`이며 재생 Intent·late start·recreation은 이전 capture/명령을 복원하지 않는다. 일반 수동 `MicrophoneService`와 오디오 예약은 상호 배제한다.
- `ProductVoiceController`/`ProductVoiceSession`은 idle capture→완전한 bounded 발화→실제 mic 해제→`KoreanSpeechRecognizer`의 기존 튜닝 zipformer→native stream/recognizer 실제 정리를 관리한다. 고정10초/90초 연결 대기는 없고 모델 로드·decode를 포함한 발화 판정10초·handoff5초·명령40초만 적용한다. 비명령만 readiness 재검사 후 새 발화, 취소·실패·만료는 회차 종료다. native 실행 중 봉인과 반환/정리를 분리하며 제품 PCM/원문은 RAM 전용이다. Android STT fallback은 없다.
- 실제 audio 정리 완료 후 runtime이 기존 `FrunkVoicePolicy.takeForDispatch()`를 단발 소진하고 `dispatchServiceFrunk()`를 호출한다. outstanding monitor 응답 drain·검증 뒤 **같은 GATT**에 새 `TeslaFrunkSequence(DRIVE → ACTION → BODY)`를 만든다. monitor의 P 재사용·두 번째 GATT·SDK 접수 뒤 결과 불명 재전송은 없다.
- OFF·동의/권한/owner/비서 상실·통화/silenced는 새 음성 결과·TX를 봉인한다. 전체 회차 예약 반환·감지 재개는 audio와 BLE 정리가 모두 확인된 뒤다. cleanup불명은 예약·참조/필요 FGS·재입장 차단을 보존하고 재시작 필요로 표시한다. 한 접근 한 회차이며 pause·GATT·정리를 이탈로 세지 않는다.

## 과거 UWB·좌표 아키텍처

다음 버전별 절과 수동 UWB 절은 v54~v75 당시 소유권·REA·로그 설명이다. **아래 “현재”, UWB/좌표 클래스·실행·전용 권한·음성 미연결은 그 시점의 범위이며 v76 운영 계약이나 현존 소스 주장이 아니다.** 역사 근거·미확정 원인은 보존하고 현재 공용 GATT 관측은 `TeslaGattObservation`을 사용한다.

### v66 좌표 source·FGS·수집 소유권

- 전송/TTL/FGS IPC 상세는 [v66 정본](Tesla-Integration.md#v66-좌표-기반-나침반uwb-병행)에만 둔다. `TeslaBleKeySession`은 기존 단일 GATT·decoder·write pump에서 primary domain2 UWB와 fresh domain3 READ_ONLY 위치 sidecar를 병행한다.15초 단발 위치 실패는 독립이고 crypto/identity/replay는 분리되며 공유 transport 오류는 전체 실패다.
- `TeslaLocationStateParser`는 presence·같은 family WGS 쌍·estimated validity/raw 선택과 원 `gps_as_of` 초→ms를 처리한다. `VehicleNavigationTracker`는 raw RAM과 차량60초·폰15초·heading2초의 개별 freshness·clock anchor·구면 거리/rhumb bearing을 소유한다. UI/알림에는 좌표 없는 `VehicleNavigationPresentation`만 제공한다.
- v73은 parser의 malformed Timestamp→null 소거를 제거하고 명시 거부한다. tracker의 age 판정 불가와 실제 만료를 분리하며, runtime의 수신·tick·attempt 종료가 같은 시각 무효 상태를 보존한다. schema32는 고정 enum만 확장하고 새 원시 값은 보관하지 않는다. [계약·미확정 범위](Tesla-Integration.md#v73-좌표-시각-분류와-v72-uwb-대조)를 따른다.
- `AndroidPhoneNavigationSource`는 LocationManager GPS+NETWORK와 rotation vector·display remap·GeomagneticField 진북 보정을 소유한다. 원 native fix/ingress를 보존하고 늦은 NETWORK가 신선한 GPS를 지우지 않게 한다. source close는 전달 봉인·raw clear 뒤 모든 location/sensor 등록을 해제하고 불명을 기존 cleanup 차단에 합산한다.
- `CoordinateForegroundLease`는 **이미 실행 중인** BeaconService에만 바인딩한다. 실제 connectedDevice|location 양성 type ACK 뒤 armed로 두되 idle에서는 센서를 시작하지 않는다. runtime의 동일 새 `serviceUwbRequest` 입장만 phone source 수집을 허용한다. 위치 거절/timeout/null·좌표 없는 종료에는 source를 해제하고, 유효 fix는 기존 나이를 반영한60초 이내 남은 기간만 유지한다. source 해제 후 lease만 다음 새 접근에 재사용하며 poll/retry·상시 GPS/고빈도 센서 수집은 없다.
- visible/unlocked 시작 후 HOME·잠금 유지와 boot/복원을 구분한다. background 위치 권한 없는 복원은 BLE/UWB 유지·좌표 명시 앱 재개, 허용된 복원도 새 owner·빈 좌표다. 권한 복귀·바인딩은 죽은 서비스를 재시작하지 않는다. OFF·VIN/owner/권한 상실에는 raw RAM/late callback을 봉인하고 해제 불명은 예약·FGS를 보존한다.
- FGS IPC는 fieldToken/leaseId 분리·bounded128 terminal ledger·sequence/replay 차단·death owner generation 대조·close callback 단발을 구현했다. v66 호스트 검증과 실기기 정상 ACK·종료 경계를 통과했으나 실제 Binder death·native unregister 실패 주입은 미실행이다. 현재 [v67 schema28](Tesla-Integration.md#수정2--schema28-비민감-위치-관측)은 좌표 없는 typed 진행·결과·source/FGS cleanup·status 전이만 허용하며 raw GPS/heading·절대 GPS 시각 금지와 자동 마이크/프렁크 미연결은 유지한다.

### v67 metadata 주소·위치 관측 소유권

- metadata unsigned field44의 주소 정책은 응답용 `matchesRequest()`와 분리한다. to 없음/DOMAIN0·2만의 synthetic allowlist와 명시 route/UUID exact 검사를 semantic decode보다 먼저 적용하며 signed 상관관계·AEAD·replay·FiRa/stop은 유지한다. 실차 목적 domain·field44 enum을 복원한 것이 아니다.
- sidecar `onResponseObservation`·authEvidence·최종 reason과 HELLO/QUERY 생성 대 실제 전체 BE16 frame TX를 별도 `navigationObservation`으로 전달한다. primary `rxResponse` 의미·기존 protocol 분모를 유지하며 새 관측을 인증/거리 성공·freshness·기한 갱신으로 세지 않는다.
- source/FGS는 실제 시작·해제 결과를, presentation은 status 변경만 발행한다. FieldLog schema28 optional top-level 관측과 `VEHICLE_NAVIGATION_OBSERVATION`의 범위·금지 데이터·미관측 의미는 [v67 정본](Tesla-Integration.md#v67-metadata-주소-처리위치-관측-정본)에만 둔다. 기존1..27 해석·수명·RF·권한 동작은 불변이다. v67 당시 호스트/설치 smoke의 합성 위치 실패 분류·idle armed=true/collecting=false와 이후 실차의 유효 phone fix·차량 좌표 무응답은 [실측 기록](Device-Validation.md)에서 구분한다. 실제 source cleanup 실패 주입·잠금/OEM RF는 미검증이다.

### v68 초기 단말정보 송신 소유권

- 기존 키 HMAC 검증을 통과한 UWB operation에서 기존 실제 `source.snapshot(false)`를 한 번 읽고 field40을 기존 암호 송신 queue의 field58 앞에 넣는다. 초기 배터리/thermal 조회·구독은 없고 명시 field44 GET_MODEL/ONCHANGE 경로는 유지한다. 일반 field1 반복은 metadata/capability 재송신 원인이 아니다.
- 전체 field40 frame의 성공 callback 완료만 `TESLA_UWB_INITIAL_DEVICE_INFO_SENT`로 기록한다. 생성·queue·SDK 접수·차량 수락·native RF 시작은 다른 사건이며 v68 당시 schema28 유지와 모델/버전 hash·raw값 미기록은 도입 계약이다. v69는 별도로 기존 관측 필드의 enum만 확장한다.
- 기존 single pump·AEAD·route/UUID·counter/replay·owner/OFF/권한·30초 협상·15초 sidecar·첫 거리60초를 보존한다. 공식 onWhitelist 연결 약1초 뒤와 우리 HMAC 검증 직후라는 시점/보안 차이·정적 근거·해결 미확정은 [v68 정본](Tesla-Integration.md#v68-초기-실제-단말정보-전송-정본)을 따른다.

### v69 수신 판정·관측 소유권

- `TeslaBleConversation.receive()`의 수신별 관측 reset·실제 판정·판정 뒤 관측 기록은 private helper로 분리한다. 새 파서/transport/상태 머신을 만들지 않으며 원 callback ingress는 보존한다.
- 비활성·크기·잘못된 ingress·실제 now 역행·기존 전체/응답 만료 거부 뒤 시작 전 ingress만 `TeslaBleStep.Ignored` singleton으로 제외한다. `TeslaBleRxStep.IGNORED` / `RESPONSE_BEFORE_START`는 고정 관측이고 parse·인증·metadata·FiRa·좌표·frunk actuator나 새 BODY fallback을 발생시키지 않는다.
- phase·request identity·counter/replay·HMAC/AEAD·domain/route/UUID·기한과 single write pump는 유지한다. schema29는 기존 필드의 새 enum만 허용하고1..28 해석·raw/새 시각/PII 미추가를 보존한다. 상세와 실제 smoke 근거는 [통합 정본](Tesla-Integration.md#v69-선행-rx-수신-경계-정본)·[검증 정본](Device-Validation.md#현재-소스설치검증-상태)에 둔다.

### v70 FiRa plan·세대·callback 소유권

- builder는 이번 request의 plan만 생성하고 caller가 소유한다. coordinator가 같은 ID 교체·다른 ID 유지와 실제 close/response 전체 TX/native start의 순서를 소유한다. 이전 endpoint 객체의 callback이 같은 숫자 ID의 새 세대에 작용하지 못하게 한다. 상세 계약·공식 정적 근거·원 DEX 보완의 한계는 [v70 정본](Tesla-Integration.md#v70-fira-재요청-교체유지-정본)에 둔다.
- 최신 capability는 기존+pending plan 호환 검사 뒤 후속 builder에만 반영하고 survivor의 plan/native를 변경하지 않는다. 실패 시 이번 임시 민감 배열만 소거하며 종료 세대 표본·record를 회수하되 최종 historical 관측을 보존한다.
- 기존 single pump·암호/route/replay·owner/OFF/권한·정리 불명 예약·원 기한을 유지한다. 재요청을 새 거리 receipt·source/좌표 sidecar 재시작으로 취급하지 않으며 호스트 SDK 경계 관측을 실제 RF/OS 동등성으로 설명하지 않는다.

### v71 기한 관측 소유권

`TeslaBleKeySession`이 기한 설정 경계와 최초 종료 원인을 소유하고 `TeslaUwbGattObservation.deadlineCause`로 전달한다. facade·harness의 별도 전체기한 종료도 같은 기록 경계를 사용한다. schema30 직렬화·분석기·UI는 고정 enum만 소비하며 원인 추정이나 새 timeout 정책을 만들지 않는다. null·재진입·동률 우선순위와 안전 불변은 [정본](Tesla-Integration.md#v71-기한-만료-원인-관측)을 따른다.






### v60 서비스 GATT 입장·수명·실제 관측

- 광고10초 신선도는 입장·키 준비·capability·settle·최초 SDK 발급 직전까지 검사한다. 이번 Operation에 **실제 non-null 반환 handle을 소유한 뒤**만 단조 admission latch를 세워 서비스 UWB 연결 수명을 원 광고 age와 분리한다. null/예외는 입장 완료가 아니며 원 광고 timestamp나 handshake 완료 플래그를 앞당기지 않는다.
- latch 뒤에도 owner/token/후보/회차/association/VIN/서비스 ON/권한/BT/FGS/native scan-pause·연결/단계/초기 전체180초 기한과 정리 실패 봉인을 유지한다. 수동 UWB·수동 프렁크·접근 읽기의 기존 freshness·화면 경계는 바꾸지 않는다.
- 서비스 UWB의 초기133도 **전송 전·연결 진전 전·같은 handle·2초 뒤1회** `BluetoothGatt.connect()` 제한 복구 대상에 포함한다. false/예외·handle 불명·취소·기한/owner/권한 상실은 기존 정리로 끝낸다. 기한 연장·새 handle fallback·같은 후보 새 회차·접수된 명령 재생은 없다. 이 정책은 과거 v40 접근 읽기 이력을 서비스에 한정해 적용하는 것이며 공식 앱의 장시간/상위 retry를 복제하지 않는다.
- `TeslaUwbProbeState.gatt`의 `TeslaUwbGattObservation`과 `TESLA_UWB_GATT_OBSERVATION`/FieldLog **schema25**는 같은 Operation의 단계·발급/반환·CREATE/RECONNECT 접수·원 status/state/callback 시각·서비스/TX/RX·CCCD·첫/마지막 RX·실제 경과시간·`connectedObserved`를 보존한다. 서비스 종료 `BleProbeState`도 실제 snapshot을 사용한다. 신규 회차 초기화·terminal 보존·미관측 null을 유지하며 `connectedObserved=false`는 미관측이지 연결 불가 확정이 아니다.
- GATT 관측은 차량 인증·UWB 거리/각도 수신·물리 완료가 아니다. GATT 사건으로 거리 freshness·무수신 기한·wake lock을 갱신하지 않고 schema1~24의 새 필드는 미관측으로 남긴다. VIN·주소·STS·자유 문구는 추가하지 않는다.
- v59 보존 상세4~6은 광고 후10.060/10.068/10.072초 `SCAN_RESULT_STALE`,7은8.719초 `GATT_CONNECTION_LOST`이며 거리·각도는0이었다.7의 소실된 하위 status를133으로 추정하지 않는다. 공식 앱의10초 background 연결 간격과 우리 광고 age 검사는 다른 조건이다. 후속 v60 실차1회(10/26 11:12:42~54 KST,11.675초)는 키 인증·CCCD·native0·RX12까지 진전했지만 로컬 `UNSUPPORTED_ENDPOINT`로 RF 전 종료됐다. 거리·각도는0이며 이것만으로 연결 수정의 모든 효과나 v61 성공을 확정하지 않는다.

### v61 FiRa 식별자·정리 분리

- `TeslaFiraProtocol.kt`의 request·plan은 endpoint 대신 `requestSessionId: Long`으로 **uint32 전체0..0xffff_ffffL**를 보존한다. 누락 기본값0·상위 bit·최댓값과 중복 검사를 함께 다루며 `vd0.v0.field1` response에 원 ID를 echo한다.0은 proto 기본값에 따라 field를 생략한다. v60의 유한 request endpoint 가정은 정정한다.
- `vd0.t0.field4`와 RF에 쓰는 새 `firaSessionId: Int`는 별개다. 기존 backend nonzero 정책은 유지하지만 공식 random 생성기의 nonzero 보장은 없다. peer 목록·주소·index·Android session handle·상위/하위 bit로 request ID나 stop enum을 추정하지 않는다.
- `TeslaUwbNegotiation`은 원 request ID로 plan·RF 수명과 부분 정리를 관리한다. stop/stopped enum domain은 **0=NONE을 포함한0..11**이며, stop을 `Long`으로 확장해 원 ID와 exact 비교한다.0은 exact0 key이지 전체 stop이 아니다. response 대기 중 닫힌 plan은 늦은 완료 callback에서 RF를 시작하지 않는다.
- 빈/unknown/하나라도 미매칭 stop의 회차 봉인·전체 로컬 정리·새 TX 금지는 **우리 기존 fail-closed 정책**이다. 공식 원 DEX의 exact key 정리에서 미매칭 전체 종료를 도출하지 않는다.
- 자연 종료·timeout·peer 종료는 uint32 전체 ID를 로컬 정리한다. close 성공 뒤 stopped에는 원 ID 중0..11로 표현 가능한 값만 넣고 혼합 목록도 해당 값만 전송한다. 전부 비표현이면 기존 `TESLA_UWB_SESSION_STOPPED_NOT_SENT`로 새 TX 없이 로컬 완료 정산한다. **공식은 `mapNotNull` 의미의 enum filter 뒤 빈 `z1`까지 생성하므로 TX 생략은 우리 정책 차이**다. 실제 전송과 통지 처리 완료를 분리해 미표현 ID가 정리를 영구 대기시키지 않는다.
- 취소·실패·OFF·권한/owner 상실의 새 TX 금지·불확실한 native close의 lease 보존·중복 close/late callback 봉인·부분 소거 격리를 유지한다. 키·인증·replay·주소/STS/config/capability·서비스 기한·RAW backend·마이크/프렁크는 바꾸지 않는다.
- [v61 REA·원 DEX 대조](Tesla-Integration.md#v61-rea원-dex-대조--fira-식별자-계약-정정)에 공식 APK SHA·Evidence와 별도 원 DEX SHA/methodIndex/codeOffset/branch를 기록했다. collector/accessor 본문의 REA 누락을 원 DEX supplement로 보완한 것이지 REA가 본문을 반환한 것은 아니다. v61 설치·비차량 회귀는 통과했지만 실제 차량 response 수락·RF/거리/각도 성공은 미확인이다.


### v62 서비스 수신 관측

- `TeslaBleResponseObservation`을 공유해 실제 conversation의 반환 step·입력 형식·기존 auth evidence·AEAD 검사·FiRa request/stop/미분류/오류와 header 판정을 전달한다. 새 parser를 만들거나 raw/wrapped/encrypted 수락 정책을 바꾸지 않는다. 정상 FiRa가 기본 `RESPONSE_INVALID`로 표시되던 관측 결손만 교정한다.
- 기존 `TeslaUwbGattObservation`과 `TESLA_UWB_GATT_OBSERVATION` 안에 notification별 decoder 결과와 완성 frame/실제 protocol 소비 분모·시각을 추가한다. RX1행과 실제 protocol 결과1행을 사용하며 중간 단계마다 같은 전체 snapshot을 중복 발행하지 않는다.
- schema26의 고정 숫자/Boolean/enum/header match만 영속화하고 원문·키·STS·VIN·MAC·UUID는 남기지 않는다. schema1..25는 새 필드 미확인 null, 지원 작업 무수신은0이다. 마지막 protocol 결과와 그 수신/처리 시각을 함께 보존하며 terminal·거리 사건으로 새 RX/분류를 세지 않는다.
- GATT 사건은 기존 `uwbStateChanged()` 제외를 유지한다. 관측으로 거리 freshness·30초 협상 기한·wake lock·서비스/수동 보안 경계를 바꾸지 않는다. [공식 수신 REA 대조](Tesla-Integration.md#v62-rea-수신-대조--프레임프로토콜-관측)는 v61 notification12의 실내용이나 타임아웃 원인을 복원한 근거가 아니다.

### v63 동일 생산 consumer·독립 차량 상대편

- `TeslaBleKeyProbe`는 Android 입장·권한·owner·lease·native handle adapter를 유지하고, `TeslaBleKeySession`이 모든 read/approach/frunk/UWB의 실제 decoder·RX queue·receipt timestamp·conversation dispatch·TX chunk/pump·write 완료·watchdog·종료 소거를 소유한다. 호스트용으로 소비자를 복제하지 않는다.
- `TeslaUwbNegotiation`과 `TeslaUwbRanging`의 상태 머신은 공통 코드다. `TeslaUwbPlatform`/`TeslaUwbNativeRanging`은 capability 등록과 native prepare/create/start/close·미검증 raw callback만 제공한다. `AndroidTeslaUwbPlatform`은 framework builder·session을 연결한다. scheduler는 항상 queued 전달하며 native close 반환과 `onClosed`를 구분한다.
- response write 완료 직전에 이미 queue된 RX를 기존 conversation 경로로 먼저 소비한다. 별도 stop parser나 plaintext 특례로 수신 순서를 우회하지 않고, stop된 endpoint가 늦은 response 완료로 시작하지 않게 한다.
- v75부터 새 UWB 송신의 request identity를 생성하기 전에도 이미 `incoming`에 들어온 완성 frame을 먼저 소비한다. metadata 응답이 뒤따르는 current 암호 FiRa/STOP을 추월하지 않으며, decoder의 미완성 frame이나 아직 owner queue에 도착하지 않은 입력까지 기다리지는 않는다. 기존 active frame1+대기 body8의 총9송신 슬롯을 유지하되 active가 없으면 그 빈 슬롯을 대기 body가 사용할 수 있다. battery 최신1개·sidecar 대기1개의 기존 별도 보유 정책은 유지한다.
- SessionInfo의 차량 시각 기준은 최종 fragment 수신 elapsed다. 처리 시각으로 기준을 다시 잡아 알려진 queue 대기시간만큼 요청 유효기간을 잃지 않는다. framing 오류에서 아직 반환하지 않은 완성 frame의 소유 mutable 배열도 소거한다.
- 독립 peer는 test source에만 있고 production framer·crypto·metadata·FiRa codec·기존 `VehicleFixture`를 사용하지 않는다. pinned 공개 계약·REA 필드 oracle·JCA·공개 protobuf binding으로 차량 측을 구성하고 실제 client 송신은 UWB58/59/43만 허용한다.
- 호스트의 synthetic 거리 callback은 생산 validator와 수명주기를 검증하는 입력이며 RF 측정값이 아니다. 실제 Android callback adapter·KeyStore·권한·FGS/lease와 OEM/RF·차량 firmware 수락은 별도 검증 범위다.

### v64 미분류 관측의 분리

- `TeslaBleResponseObservation.bodySummary`는 UWB observer의 실제 미분류/해석 오류 body만 요약한다. `TeslaBleRxBodySummary`는 최상위8개·4096바이트의 필드 번호/wire/길이만 소유하며 값·본문·중첩·식별자·해시를 참조하지 않는다. 암호문이나 route 제외·AEAD 실패를 plaintext처럼 분석하지 않는다.
- `requestCorrelation`은 동일 conversation의 현재/직전 생성 route·UUID와 source domain의 header 비교다. 이전 key/hash/replay context는 남기지 않고 직전 identity 배열도 회전·실패·종료에 소거한다. `PREVIOUS`는 기존 route 제외를 유지하며 복호화·재전송 권한이 아니다.
- 기존 `rxResponse → fieldSnapshot → FieldJson → Python uwbRxOperations`를 사용한다. schema27의 numeric triple은 Kotlin/Python에서 각각 strict 검증하며 schema1..26은 새 필드null이다. 정상 request/stop·observer 없는 경로는 요약하지 않고 snapshot 반복을 새 protocol이나 관측으로 세지 않는다.

### v65 단말 정보 source·거리 receipt

- `TeslaUwbAppDeviceInfoProtocol`은 private 요청/응답 codec, `AndroidTeslaUwbAppDeviceInfoSource`는 실제 모델·Hey Tesla 버전·Android 상태의 owner별 snapshot/구독을 소유한다. wire·enum·필드 생략 상세는 [v65 정본](Tesla-Integration.md#v65-단말-정보-응답거리-receipt-시각)에만 둔다. Tesla 모델/버전 위장·가짜 배터리·미관측 AVAILABLE은 없다.
- `TeslaBleConversation`의 별도 typed metadata step을 `TeslaBleKeySession`이 소비한다. 기존 personalized AES-GCM·route/UUID·AEAD·replay·owner/권한/OFF/기한·write pump를 재사용하며 metadata wrapper의 명시 destination과 UUID는 독립 검사한다. 기존 FiRa/stop 수락이나 field3 UNLOCK/DRIVE 미처리·자동 승인 없음은 바꾸지 않는다.
- ONCHANGE는 BLE owner당 단일 배터리/절전 receiver·thermal listener를 등록한다. callback task 하나·최신 미송신 변경 하나로 합치며 seal에서 callbacks·TX를 봉인하고 task/body와 모든 구독을 정리한다. 부분 등록/해제 실패는 기존 cleanup 불명·lease/예약·재입장 차단으로 합산한다.
- `TeslaUwbRanging.onResults()`는 owner queue 전 ingress elapsed를 `receivedAtElapsedMs`로 캡처한다. framework timestamp는 원값으로 분리하고 dispatch에서 기존 활성 상태·권한·기한을 검사한다. 처리 지연을 새 수신으로 만들지 않으며 알림2초·receipt+10초 종료·최초60초·수동/협상 기한과 wake lock 정책은 유지한다.
- v65의 schema27 유지·v67의 [schema28 위치 관측](Tesla-Integration.md#v67-metadata-주소-처리위치-관측-정본)은 도입 이력이며 이후 [v69 schema29](Tesla-Integration.md#v69-선행-rx-수신-경계-정본)는 기존 필드의 고정 enum만 확장한다. 기존 RF channel·STS·AoA·timeout·retry는 불변이다. metadata·호스트 synthetic callback은 RF 수신·차량 권한·물리 완료가 아니다. 실제 SDK builder·OEM 하위 동작·거리 무수신 원인은 별도 미검증 경계로 남긴다.


## 과거 수동 UWB 거리 진단

아래는 v54에 도입했던 수동 경로의 역사다. v76에서 실행·UI·전용 권한/테스트는 제거했으므로 현재도 유지되는 진단으로 읽지 않는다. 당시 서비스 OFF·명시 시작·정리 경계와 검증 근거만 보존한다.

- `DiagnosticRuntime.startUwbRanging()`은 기존 `TeslaBleKeyProbe`의 단일 lease로 BLE 인증/OOB와 RAW UWB를 함께 소유한다. 지원 조회용 독립 예약을 동시에 잡거나 전역 상호 배제를 풀지 않는다.
- 기존 키 `loadExisting()`만 허용하고 키 등록·생성·프렁크·마이크 경로를 사용하지 않는다. 실제 framework capability 검사 뒤 세션 HMAC을 검증하며, FiRa 응답의 새 STS는 기존 personalized AES-GCM으로만 보낸다. plaintext 차량 요청은 협상 입력이지 인증된 차량 수락이나 제어 허가가 아니다.
- `TeslaFiraNegotiation`은 모든 원 uint32 `requestSessionId`·2바이트 peer를 보존하고 framework config를 의미 기준으로 변환한다. `TeslaUwbNegotiation`은 BLE 응답 프레임 완료 후 살아 있는 request 세션별 `TeslaUwbRanging`을 시작한다. 이 선후는 우리 구현 정책이며 공식 APK의 전송 대기 순서를 입증한 것은 아니다. request ID와 backend FiRa ID·stop enum의 분리는 위 v61 절을 따른다.
- `RANGING` 권한만 추가한다. Android16 RAW initiator public API를 쓰며 GMS/알파 라이브러리·INTERNET 권한은 추가하지 않는다. 화면 이탈·잠금·권한/대상/연결 상실은 정리하고 이전 세션을 복원하지 않는다.
- capability10초·협상30초·측정60초·전체180초로 제한한다. native close는 실제 `onClosed`까지 최대5초 기다리며 부분 등록·unregister·start/close 예외·종료 미확인은 기존 GATT 정리와 합산해 lease를 유지한다.
- `TeslaUwbProbeState`는 세션 열림·peer 시작·실제 유효 거리·무효 수신·open 실패·close 사유를 분리한다. peer별 마지막 값과 이번 callback의 정확한 샘플을 따로 보존해 같은 elapsed ms의 다른 peer와 로그가 섞이지 않는다. framework 시각의 기준은 미확정이며 수신 elapsed와 합치지 않는다.
- 실제 폰·차량 결과와 capabilities 의미의 미확정 경계는 [v0.54 검증](Device-Validation.md#0540-probe--수동-uwb-거리-진단), wire/매개변수 근거는 [Tesla 통합](Tesla-Integration.md#v54-수동-tesla-uwb-거리-진단)에 둔다.


## 설계 결정

React Native나 JavaScript 브리지는 사용하지 않는다. UI, 권한, Android 서비스 수명, 오디오 캡처, 상태 전이는 Kotlin으로 소유하며 Compose UI, Coroutines와 StateFlow, DataStore, AndroidKeyStore를 사용한다. **현재 유효한 차량 통합 방향은 로컬 BLE 우선**이며 Fleet/OAuth/도메인/서버/결제는 별도 승인하는 선택 인터넷 경로다.

현재 구성은 `:app`·`:altbeacon`이다. 불필요한 기능별 멀티모듈화·DI·서버 선행 구현은 피한다. 제품 연결 음성, 일반 음성 dry-run, 별도 수동 프렁크·키 등록/읽기를 분리한다. 지난 P UI 관측은 현재 실행 허가가 아니며 소스 구현은 잠금·주머니 동작이나 실차 물리 개방의 검증 결과가 아니다.

| 영역 | 책임 |
| --- | --- |
| UI | Compose 화면, 초기 설정, 상태 표시, 명시 승인 입력. 서비스 재생성과 독립적으로 StateFlow를 구독한다. |
| platform | 선택/ready `VoiceInteractionService`, 사용자 권한, 정확 Bluetooth 광고, connectedDevice/microphone FGS와 Android 수명 경계. |
| audio | 제품 idle/발화 캡처와 PCM 인식·실제 정리, 별도 수동 진단 입력·TTS. 제품은 분리 호출어 엔진이나 확인 발화를 추가하지 않음 |
| domain | 명령 파서, 안전 정책, 상태 머신, 만료·취소·중복 규칙. |
| gateway | 일반 진단 dry-run·별도 수동 프렁크·제품 같은 GATT 프렁크를 분리. 공유 기존 키/암호·fresh P·단발 actuator·ACK/후속 BODY·정리 gate를 적용하며 기존 n-best/점수 미제공 정책을 재사용 |
| settings | DataStore의 비민감 설정과 현재 AndroidKeyStore의 앱 전용 비추출 하드웨어 P-256/ECDH 키. 선택 Fleet 토큰·서버 비밀 보관은 별도 승인·설계 전 |

### 현재 주요 구현과 책임

| 파일 | 실제 책임 |
| --- | --- |
| `MainActivity.kt` | Activity 소유 음성 probe와 런타임 상태 수집, 사용자 권한·설정 진입, 저장 VIN의 시작 스냅샷을 사용하는 정확 광고명 CDM chooser 및 pending 변경 게이트. 화면 이탈 시 수동 음성 진단 정리; 제품 서비스는 별도 소유권으로 유지 |
| `ui/AppActions.kt` / `ui/HeyTeslaApp.kt` | UI 효과의 기존 Activity/런타임 콜백 연결, 홈·설정·진단·차량 앱 키 등록과 뒤로 이동. 진단/키 등록 이탈은 수동 probe를 취소하며 서비스 BLE 시험은 유지 |
| `ui/HomeScreen.kt` / `ui/SettingsScreen.kt` | 실제 런타임 상태의 짧은 요약·다음 행동, 시스템 차량 등록·앱 키 등록·권한·기본 비서 설정. 가짜 차량 상태·명령 버튼 없음 |
| `ui/DiagnosticsScreen.kt` / `ui/VehicleVinSection.kt` | 공통 VIN 등록·마스킹·저장/복원, 수동 음성·차량 키·마이크·이벤트와 설정 앱 키 등록. UWB/좌표 진단은 제거하고 수동 동의/취소 유지 |
| `ui/AppTheme.kt` / `ui/AppComponents.kt` | 차콜 색상·타이포의 단일 원본과 설정 행·제목·상세 행의 공통 표현 및 접근성 의미 |
| `DiagnosticApp.kt` | 프로세스 상태·ON/OFF/복원·owner/token·제품 별도 영속 동의·audio/차량 예약과 정리 합류. `productVoiceFinished`에서 실제 정리 확인 뒤 gate 소진·같은 request 인계 |
| `VehicleVin.kt` / `VehicleVinController.kt` / `VehicleVinStore.kt` | VIN 형식·redacted 객체, Main 상태/입장 직렬화와 IO 암호화 저장·복원, 독립 AndroidKeyStore AES-GCM alias 및 noBackup 암호문. 정적 실패 코드·작업 시작 스냅샷·실행 중 변경 차단, 자동 실행/평문 fallback 없음 |
| `vehicle/connection/TeslaServiceConnectionRequest.kt` / `TeslaConnectionState.kt` / `TeslaGattObservation.kt` | 현재 서비스 request·fresh P monitor·연결 단계/기어/명령 관측. 역사 UWB 관측과 live 연결 허가를 분리 |
| `FieldEventLog.kt` | 비민감 허용목록 JSONL·단일 IO writer·큐512·512KiB×4 순환과 실패/유실 표시. 과거 schema24 거리/각도·schema25 GATT의 해석을 보존하되 현재 UWB 수집이나 인증으로 승격하지 않음 |
| `AccessServices.kt` | BLE presence와 기본 비서 lifecycle. 선택/ready `AssistantService`만 제품 microphone FGS 시작, shutdown/destroy 즉시 봉인 |
| `ObservationService.kt` | 현재 감지 owner/token·한 접근 한 회차·scan pause·기존 키 lease·연결 알림·정리. bound-only이고 정확 serviceOwned만 HOME/잠금 유지 |
| `ProductMicrophoneService.kt` / `speech/product/*` | 별도 microphone FGS·RAM ticket/lease·제품 캡처/로컬 인식·mic/native stream/recognizer/FGS 실제 정리. 정리 불명 예약 유지·재시작 필요 |
| `MicrophoneService.kt` | microphone FGS, 16 kHz PCM 입력의 개수·RMS 요약, silenced·만료·종료 처리. 오디오 저장·STT 없음 |
| `SessionPolicy.kt` | 수동 마이크·명시 음성 진단의 단일 세션·만료·명시 해제, 서비스 요청 토큰 정책. 이전 START·STOP·finish가 새 소유권을 변경하지 못하게 함 |
| `BleProbeState.kt` | 서비스 GATT·공유 실행/결과·정리 상태. 과거 UWB 실행 허가와 무관 |
| `BleFieldConfig.kt` / `BleFieldTrialPolicy.kt` | 고정 로그 메타데이터와 현재 서비스의 새 정확 광고·한 접근 한 회차·CDM/BT shadow·native pause/close/lease·후보/세대 봉인. v60 초기133 내부1회 복구는 새 회차 재시도가 아님 |
| `BleSupplementalScanner.kt` / `BleScanReceiver.kt` / `BleScanTarget.kt` / `TeslaBleAdvertisement.kt` | AltBeacon 2.22.0 raw-scan 어댑터·정확 OS 필터·원 timestamp·세대 봉인. connectedDevice FGS이며 receiver의 이전 PendingIntent는 고아 정리 전용 |
| `BleEventEvidence.kt` / `BleTrialSummary.kt` / `TeslaApproachReadSummary.kt` / `FieldEventLog.kt` | 비민감 BLE·과거 BODY/DRIVE·로그 근거 보존. 미관측 null·식별자/키/RX 원문 미기록과 과거 스키마 해석 유지 |
| `UnsupportedRecognitionService.kt` | Android 비서 등록에 필수인 인식 서비스. 인식·지원 검사에는 명시적 비지원 오류를 반환하고 캡처·모델 다운로드·외부 인식을 시작하지 않음 |
| `SessionPolicyTest.kt` | 수동/진단 lease의 배타 예약·원 deadline·낡은 finish 거절·명시 해제 경계. 실제 오디오·OS 동작 검증의 대체물이 아님 |
| `ObservationLifecycleTest.kt` | 관찰 시작 중 OFF, 낡은 START·STOP·서비스 종료, 중복 ON, 종료 후 명시 재시작, 새 프로세스의 이전 Intent 거부 경계. 실행 결과는 검증 정본 참조 |
| `SpeechSupportProbe.kt` | Activity 소유의 온디바이스 지원 조회. `createOnDeviceSpeechRecognizer()`의 `checkRecognitionSupport()`로 `ko-KR` 지원 메타데이터를 조회하며 마이크·인식은 시작하지 않음. 조회 결과는 준비 상태이며 인식 성공이 아님 |
| `SpeechSupportPolicy.kt` / `SpeechSupportPolicyTest.kt` | `KoreanLanguageSupport`·`SpeechSupportMetadata`로 지원 메타데이터를 분류 |
| `AndroidPcmRecognizer.kt` | 수동 진단·수동 프렁크의 external PCM pipe·segmented session, n-best/점수와 실제 정리 결과. 제품 자동 음성의 엔진·fallback이 아님 |
| `KoreanSpeechRecognizer.kt` | 제품·비교진단 공통 기존 튜닝 zipformer. PCM16 변환·asset 사전 확인·decode/전체 접수·두 native 자원 정리·취소 뒤 원문 폐기. 원문은 RAM 전용 |
| `SpeechMicCapture.kt` / `SpeechRecordingStore.kt` | 16 kHz mono PCM 최대 10초(320,000바이트) 캡처와 개발 시험 녹음의 `no_backup/speech-recordings/<id>/` 보관 |
| `SpeechRecognitionProbe.kt` / `SpeechPcmFixture.kt` / `SpeechPcmFixtureTest.kt` | Activity 소유 시험. 직접 마이크 최대 10초 캡처·고정 파일·무음 대조를 같은 `AndroidPcmRecognizer` 경로로 인식하고, 캡처 종료·취소·자원 정리·재시작 요구를 관리. WAV는 PCM16·16 kHz·mono만 허용 |
| `res/raw/speech_trial_ko.wav` | [진단 WAV 출처](#진단-wav-출처). 기계 생성 한국어 시험 문장으로, 사람 녹음·모델 가중치가 아님 |
| `TeslaBleKeyStore.kt` | 우리 앱 UID의 고정 alias에서 P-256 키 생성·재사용. 개인키는 AndroidKeyStore 밖으로 추출하지 않고 제공자 ECDH를 사용한다. TEE/StrongBox의 생성 키·`PURPOSE_AGREE_KEY`만 허용하며 손상·소프트웨어/imported 키를 삭제/교체하거나 fallback하지 않음 |
| `TeslaBleProtocol.kt` | 등록·읽기·제품/수동 프렁크의 공유 conversation. fresh handshake·HMAC·personalized AES-GCM·domain/route/UUID/request hash/counter/ingress 검증, 자동 명령 재전송·세션 캐시 없음 |
| `TeslaBleKeyProbe.kt` / `TeslaBleKeySession.kt` | Android 기존 키/native GATT·lease와 생산 RX/TX·watchdog·정리. 제품은 같은 GATT에서 매번 새 DRIVE 감시와 명령용 DRIVE→ACTION→BODY로 전환, 수동 화면 경계 유지 |
| `TeslaNativeGattOwner.kt` / `TeslaNativeGattConnection.kt` | 시도별 native handle 소유권·할당 불명·취소·단계별 단일 pending 요청·이전 handle/요청 거절·Service Changed 봉인. 실제 SDK 생성·disconnect/close 호출 경계 |
| `TeslaGattWritePump.kt` / `TeslaGattWriteObservation.kt` | callback 밖 단일 쓰기 예약·접수/완료 분리·분할 진행과 마지막 실제 쓰기 관측 보존. 로컬 순번은 native 요청 ID가 아님 |

### 진단 WAV 출처

`app/src/main/res/raw/speech_trial_ko.wav`는 `supertonic==1.2.2`, [Supertonic 2 모델](https://huggingface.co/Supertone/supertonic-2/tree/75e6727618a02f323c720cba9478152d4bc16ca4)의 내장 F1·`ko`로 `SpeechCommandPhrases.displaySentence`를 호스트에서 합성한 결과다. 합성 시 8단계·속도 1.0·NumPy seed 20261118을 사용했고 FFmpeg로 16 kHz·mono·PCM16 LE로 변환했다. 합성 모델 가중치와 음성 스타일은 Git이나 APK에 동봉하지 않으며, 앱에 합성 의존성이나 다운로드 경로를 추가하지 않는다.

- 기계 생성 출력만 사용하며 [Open RAIL-M 출력 조항 §6과 부속서 A](https://huggingface.co/Supertone/supertonic-2/blob/75e6727618a02f323c720cba9478152d4bc16ca4/LICENSE)를 따른다.
- 43,468샘플, 2.71675초. SHA-256: `e11778b1e2346cb4916a90a6a694be6427894f4c4218ba048cf8cd2d44c0d6cc`.
- 이 입력은 마이크·차량 제어 경로와 분리된 파일 인식용이다. 과거 Apple 시스템 음성으로 측정한 결과를 이 입력에 적용하지 않는다.
- 호스트에서 기존 sherpa-onnx 1.13.8 한국어 모델과 앱과 같은 핫워드로 정규화 문장 일치를 확인했다. Android 온디바이스 `SpeechRecognizer`의 결과나 실차 동작을 확인한 것은 아니다.

### 과거 도입·이관 기록

아래 v0.5~v65 등 버전별 내용은 당시 진단/엔진/스캔/소유권과 실측 기록이다. 삭제된 자동 마이크·주소 비교·접근 읽기·UWB/좌표 클래스의 현존이나 v76 동의/복원 계약을 뜻하지 않는다. 현재 책임은 위 표와 연결 음성 절을 따른다.

`0.5.0-probe`에서 UI 책임을 위와 같이 분리했다. 음성 probe는 화면 재구성마다 만들지 않고 Activity가 소유한다. `onPause`/`onDestroy` 정리를 보존하며 같은 Activity의 진단 이탈은 `leaveDiagnostics()`로 지원 조회·STT·수동 마이크를 정리한다. `0.13.0-probe`의 BLE 시험은 별도로 서비스가 소유하여 화면 이탈·HOME·Activity 재생성에도 유지한다. v24는 VIN을 암호화 설정으로 보존하지만 편집 중 원문은 `remember` RAM에만 두고 제출·이탈·배경 전환 때 비운다. VIN 복원은 진단 자동 재시작이 아니며 원문을 saved UI state·Intent·로그에 옮기지 않는다. 화면 실측 범위는 [실측 기록](Device-Validation.md)을 따른다.

`0.6.0-probe`의 접근 진단은 기본적으로 관찰 전용이다. `automaticMicrophoneEnabled`는 프로세스 기본값 false·비영속이며, 관찰과 세션·음성 예약이 모두 꺼진 상태에서만 별도 변경한다. 관찰 전용 출현은 정책 debounce를 만들기 전에 반환하고 `automaticAllowed()`도 별도 동의를 요구한다. 진단 비활성화 시 동의·지연 작업을 해제한다. 활성화 시 이전 현재 감지를 지우되 실제 이탈·cooldown 조건은 보존한다. 출현·이탈 콜백 횟수와 최근 이벤트는 비민감 RAM 상태로만 누적하며 중복 콜백도 포함한다.

`0.7.0-probe`는 별도 시험 파일을 `noBackupFilesDir/field-diagnostics/events.jsonl`에 보관한다. 프로세스·시험 UUID와 시각·고정 이벤트 코드·허용 상태만 기록하며 기존 RAM 표시와 구분한다. 파일은 자동 삭제·회전·덮어쓰지 않고 프로세스 재시작 후 추가 기록한다. USB 디버깅의 `run-as`로 디버그 APK 파일을 회수한다. 별도 상주 서비스·마이크·깨우기·외부 전송은 추가하지 않는다. 프로세스 생존이나 수신하지 못한 콜백의 복원을 보장하지 않는다.

`0.8.0-probe`는 접근 ON의 CDM 수명을 `ObservationService`로 옮긴다. `observationStartPending`은 요청 대기, `observationServiceRunning`은 FGS 승격 완료, `observing`은 CDM 요청 수락, `present`는 실제 BLE 출현으로 구분한다. 알림·Bluetooth 조건을 시작 전에 검사하고 앱이 표시된 상태의 명시적 ON에서만 요청한다. 앱·알림 종료와 실패는 동일한 정리 경계를 사용한다. 서비스는 `START_NOT_STICKY`이며 프로세스 재생성 시 OFF다. 별도 자동 마이크 동의·기본 비서·기존 오디오 게이트를 유지하며 관찰 ON 자체는 캡처를 시작하지 않는다. 상시 wake lock·추가 BLE 스캔·주기적 원격 조회는 도입하지 않는다. 유형·권한은 [Android 공식 connectedDevice FGS 조건](https://developer.android.com/develop/background-work/services/fgs/service-types#connected-device)을 따른다.

`0.13.0-probe`는 같은 서비스의 `BLE_FIELD` 모드에 반복 BLE 회차를 이관한다. 실제 BLE 출현당 한 회차이며 종료 후 실제 이탈을 요구한다. 회차 정리 중 재출현은 이전 소유권을 모두 비운 뒤에만 진행한다. `BT_CONNECTED`는 접근 트리거가 아니다. 화면/HOME/잠금과 독립적이나 명시적 중지·Bluetooth/권한/등록/로그 조건 상실은 신규 트리거를 봉인하고 서비스 정리로 이어진다. 대기 중에는 마이크·wake lock·주기적 GATT 연결을 사용하지 않는다. heartbeat는 CPU 절전 중 지연될 수 있으며 파일 공백만으로 서비스 종료나 차량 미접근을 단정하지 않는다.

`0.14.0-probe`는 위 동작을 기준 방식으로 보존하고 같은 정책의 선택 조건으로 개선 방식을 제공한다. BT 보조 미선택은 shadow 계측만 남긴다. 선택된 외부 BT·CDM·필터 스캔은 후보로 병합하며 자체 GATT 중/close 후 15초의 BT 연결은 억제한다. 개선 후보의 CDM 이탈은 30초 유예하고 스캔 증거는 180초 뒤 만료한다. 감지만은 후보를 기록하되 probe·wake lock을 만들지 않는다. 재시도는 선택된 실패에만 2회/총 40초·실제 close 후 2초·잔여 12초 이상을 요구하며 정리 실패·COMPLETE·BLOCKED·프로필 없음·중지는 재시도하지 않는다.

필터 스캔은 주소 또는 광고명 하나를 사용한다. v25는 LOW_POWER·5초 배치의 `startScan(filters, settings, PendingIntent)`로 등록하고, 비공개 명시 receiver에서 현재 RAM 소유자·창별 token·기한을 확인한다. 40초 창 예약·최소 120초 시작 간격을 유지하고 GATT 동안 정지한다. Handler는 절전 중 지연될 수 있어 실제 radio 등록의 40초 상한을 보장하지 않는다. 만료 후 현재 세션 전달은 소비하지 않고 등록만 정리한다. `ScanResult.timestampNanos`의 원 monotonic 시각을 사용해 배치 지연이 증거 수명을 늘리지 못하게 한다. offloaded filtering/batching 미지원·권한·SDK 등록 오류·전달/정리 실패를 구분하고 무필터·고빈도 fallback은 없다. 창별 시작/종료와 후보 첫 match를 JSONL v7로 기록하며 패킷마다 행을 만들지 않는다.

`noBackupFilesDir/ble_pending_scan_token`은 무작위 token만 가진 정리용 메타데이터다. scan 등록 전에 동기 저장하고 동일 PendingIntent의 stopScan 정상 반환 뒤에만 비운다. VIN·광고명·MAC·키는 저장하지 않는다. Application 시작과 소유자 없는 receiver 전달은 고아 등록만 정리하며 실행을 복원하지 않는다. 정리 실패는 process-wide 진단 입장 차단으로 남는다. 이 전환은 스캔 주기 증가나 배터리 절감 입증이 아니며 실제 잠금/주머니 광고 수신과 전력 비용은 별도 측정한다.

v26은 같은 readiness 점검에서 scanner의 elapsed 기한을 조정한다. CPU를 새로 깨우지 않으며, 이미 실행 기회가 생겼을 때 밀린 uptime 예약을 기다리지 않고 만료 등록을 정리한다. 스캔 SDK 오류 2/3/5만 정상 stop 이후 최대 2회·120초/240초 cooldown으로 복구하며 기존 최소 시작 간격을 지킨다. 정상 창/수신으로 예산을 되돌리지 않고 권한·정리·비지원·불명 오류는 중단한다. 무광고에 대한 watchdog 복구는 없고 GATT 연결 재시도와도 별개다. JSONL v8은 예약 지연·복구·광고 전달 처리 시점 잠금을 분리하며 패킷별 로그·식별자 필드는 추가하지 않는다.

실행의 비민감 미정상 marker는 시작 전에 동기 `commit()`으로 기록하고 최종 회차·중지 행의 `fd.sync`와 pending 0 확인 후에만 정상 종료로 지운다. 새 실행은 이전 비동기 완료가 새 marker를 지우지 못하도록 봉인한다. close/로그 실패는 marker를 유지한다. 다음 프로세스는 이전 미정상 실행을 원인 불명으로 남길 뿐 실행을 자동 복원하지 않는다. JSONL v6의 `bleTrial`과 `bleEvidence`는 해당 증거 행에만 있으며 시작/heartbeat는 attempt 0·IDLE·단계시간 null로 이전 회차를 재사용하지 않는다. 기존 v1~v5 바이트는 유지한다.

v27은 명시적 광고명 감지 ON 설정만 복원한다. 이전 후보·GATT·명령·마이크는 재생하지 않으며 다른 진단 모드는 자동 재시작하지 않는다. 백그라운드 location FGS 시작 제한과 사용자 종료를 존중한다. 위 v25/v26 스케줄·로그 실패 종료·복원 금지 설명은 해당 버전의 이력이며 현재 스캔 경로는 아래 v27 계약으로 대체한다.

v46까지 `0.2.0-probe`의 한국어 지원 진단은 `UnsupportedRecognitionService`의 인식 제공 기능과 별개였다. 전자는 OS의 온디바이스 서비스에 지원 정보만 물었고, 후자는 우리 앱에 들어온 인식 요청을 계속 비지원 오류로 거절한다. 지원 조회는 기존 오디오 세션의 소유권이나 종료 사유를 바꾸지 않았다. 완료·오류·시간 초과·취소마다 인식 객체를 해제하고, 완료된 메타데이터는 화면 이탈만으로 지우지 않았다. Activity 재생성 시에는 미조회 상태로 시작했다. v47은 OS 지원 조회 자체를 제거했으며 `UnsupportedRecognitionService`의 비지원 거절만 남는다.

VIN 광고명 계산은 [공식 Tesla BLE 코드의 `VehicleLocalName`](https://github.com/teslamotors/vehicle-command/blob/main/pkg/connector/ble/ble.go)을 따른다. CDM은 이름 필터로 사용자의 최초 선택을 받은 뒤 association 기반 presence를 요청한다. 광고 노출·주소 회전·장기 관찰 가능성은 미검증이며, 이 식별자는 차량 인증이나 발화자 인증이 아니다.

설정의 앱 키 등록과 개발자 진단의 읽기 전용 조회는 같은 프로토콜을 사용하되, 주말 BLE 관찰·음성 dry-run과는 별도 경로다. 사용자 NFC 키카드 접촉·차량 UI 승인은 앱이 대행하지 않는다. 공식 Tesla 앱의 폰키·사설 키·세션을 가져오거나 우리 앱 개인키를 서버로 옮기지 않는다. [공식 등록 계약](https://github.com/teslamotors/vehicle-command/blob/main/pkg/vehicle/security.go)은 P-256 `PRESENT_KEY`를 BLE로 보내며 정상 반환도 전송만 보장한다. 등록/infotainment 동기화 확인용 `DomainInfotainment SessionInfo` 안내와 현재 VCSEC 읽기 진단은 구분한다.

v42 당시 소스·기기 설치는 `versionCode=42` / `0.42.0-probe`였다. 화면 표시 음성 프렁크 경로·S23 기기31개 검증·실제 화면 조작을 확인했으며, 아래 내용은 그 시점의 시스템 음성 인식기 기록이다. 현재 v0.50은 앱 PCM을 Android 온디바이스 `SpeechRecognizer`에 파이프로 전달하므로 [최신 검증 절차](Device-Validation.md#0500-probe--android-온디바이스-speechrecognizer-전환)를 따른다.

### v42 화면 표시 음성 프렁크

**이 절은 v42~v46의 Android 시스템 음성 인식기 실차 음성 기록이다.** v47~v49는 Moonshine을 썼고 v0.50은 n-best 정확 일치·점수 미제공 시 신뢰도 게이트 생략으로 바꿨으므로, 아래 “최종 단일 후보·신뢰도 0.85 이상” 조건은 현재 경로에 그대로 적용되지 않는다.

- 기존 `SpeechRecognitionProbe`·`VehicleGateway`는 차량 미전송 dry-run으로 유지한다. 별도 `FrunkVoiceProbe`는 온디바이스 DIRECT_MIC만 사용한다. RAM 동의·설치된 ko-KR·foreground/잠금 해제·감지 정상 중지·단일 예약을 확인한다. 명령10초/확인8초·최종 단일 후보·신뢰도0.85 이상·정확한 “헤이 테슬라 프렁크 열어줘”와 “확인”을 요구한다. 확인 차례는 화면 안내이며 TTS/상시 호출어 탐지가 아니다.
- `FrunkVoicePolicy`의 승인 ticket은 한 번만 소비한다. recognizer cancel/destroy 정상 반환→speech 예약 반환→차량 작업 입장을 같은 Main 직렬 경계에서 수행한다. VIN/association snapshot·화면·권한·동의/작업 기한을 재검사한다. HOME·잠금·진단 이탈·회전은 신규 전송을 취소하며 화면 복귀/프로세스 복원은 승인 재생 사건이 아니다.
- `TeslaFrunkSequence`는 단일 GATT에서 fresh DRIVE P→새 VCSEC actuator 대화→새 BODY 상태 조회를 수행한다. `TeslaBlePurpose.FRUNK_OPEN`만 공개 `ClosureMoveRequest.frontTrunk=MOVE(1)`를 생성한다. 기존 등록키만 사용하고 domain/route/UUID/HMAC/AEAD/response counter 검증을 유지한다.
- 확인부터40초, P 수신 monotonic5초·원 wall10초를 제한으로 사용한다. 주말 실측의 차량/폰 wall 시계차 약1.1초를 고려해 원 wall 미래차만2초 허용한다. 원 시각은 보정하지 않으며 monotonic 미래·역행에는 이 허용치를 적용하지 않는다. 승인 검사와 실제 actuator SDK 발급 직전에 P·기한·취소를 다시 검사한다.
- `TeslaFrunkPolicy`는 offset별 미접수201만 기존 펌프로 복구한다. SDK0 이후 동일 offset·전체 명령 재전송은 금지한다. SDK 예외/반환 불명은 전송 가능성을 남긴다. 명령 frame 완료·AEAD 검증 ACK·명시 거절·후속 BODY의 명시 OPEN을 구분하며 ACK와 OPEN 모두 있어야 전체 완료다. 응답 불명 뒤 허용하는 것은 남은 기한 안의 BODY 조회1회뿐이며 명령은 재발급하지 않는다.
- 로그v21은 요청·SDK 접수·차량 응답·열림 관측·정리 Boolean과 고정 이벤트만 보존한다. `COMMAND_SENT`는 첫 actuator 조각 SDK0이며 전체 frame·차량 승인·물리 개방 완료가 아니다. 분석기의 `frunkEvents`는 BLE 시험 ID 없는 수동 회차도 비민감 값으로 제공한다. 원문 발화·음성·키·VIN·주소·payload는 기록하지 않는다.

### v41 쓰기 BUSY 제한 복구·BODY 절전 관측

- `TeslaGattWritePump`는 SDK 반환201만 BUSY_WAIT로 분리해100ms 후 최대2회 추가 발급한다. 다른 SDK 오류·예외·SDK0 뒤 callback 오류/timeout은 동일 쓰기를 재전송하지 않는다. 예약 세대·중복 큐·권한/OFF/owner·취소·원 쓰기5초/단계/회차 기한을 검사하며 기존 조각 buffer를 재사용한다.100ms는 우리 제한값이지 Tesla APK에서 확인한 수치가 아니다.
- `TeslaNativeGattOwner`는 미접수 WRITE201의 pending 토큰만 해제하고 새 발급은 새 Request를 사용한다. 이전 토큰을 캡처해 게시된 callback은 거절한다. Android에는 native 쓰기 요청ID가 없으므로 새 발급 이후 진입한 callback의 실제 RF 요청까지 식별한다고 주장하지 않는다.
- `writeBusyRetryCount`는 실제 SDK 추가 발급 직전에만0→1→2로 증가하고 다음 조각/쓰기는0부터 시작한다. 예약 취소는 마지막 SDK 결과를 지우지 않는다.201만으로 차량 전송·키 등록·차량 인증이 성립하지 않는다.
- `TeslaBleConversation.receiveBodyStatus`는 매칭·AEAD 검증 뒤 원 `vehicleSleepStatusValue`를 `TeslaReadOnlyStatus.bodyVehicleSleepStatus`에 전달한다. sequence는 BODY 수신 elapsed와 함께 보존하고 DRIVE timeout에도 지우지 않되 새 회차에 재사용하지 않는다.0=UNKNOWN,1=AWAKE,2=ASLEEP, 미래 nonnegative 값은 미지원 코드다. 당시 BODY 상태이며 이후 Infotainment 준비나 현재 상태를 보증하지 않는다.
- 로그v20·분석기·진단 상세는 이 두 관측을 전달한다. BODY 검증/수신 시각 없는 절전 값과 범위 밖 재발급 횟수는 null이다. 구버전은 새 필드를 관측한 것으로 해석하지 않는다. BODY/DRIVE 세션 분리·domain/route/UUID/HMAC·응답 암호 검증·제어 금지를 유지한다. 자동 wake/bond·HELLO 반복·timeout 연장은 추가하지 않는다.

### v40 Tesla 연결 모드·기존 GATT 재접속

아래는 v40 당시 접근 읽기의 이력이다. 현재 서비스 UWB의 입장 latch·복구 범위는 위 v60 절을 따른다.

- `TeslaNativeGattOwner.connectNative`는 지원 OS가 모두 SDK36 이상이므로 Tesla APK의 SDK34+ 조건에 맞춰 `autoConnect=true`를 실제 SDK에 전달한다. 불필요한 버전 분기·별도 라이브러리·무기한 복원은 추가하지 않는다.
- 접근 인증의 전송 전 초기133만 원래 NativeTransport·owner·handle을 유지한 채2초 뒤 `BluetoothGatt.connect()`를1회 호출한다. SDK false/예외·handle 없음/불명·연결 진전·기한/권한/BT/OFF 상실에는 새 handle fallback 없이 기존 종료 경로로 정리한다. 상위 v39의 새 광고/3.5초/최대2회 읽기 복구와는 별도 한도다.
- 연결 콜백 진입에서 generation을 캡처하고 MainHandler 처리에서 검증한다. 대기 중 중복133은 기존 예약을 유지하고 CONNECTED0은 예약 취소·초기화1회로 처리한다. 연결 재발급 이후 native callback에 새로 진입한 이벤트의 원래 RF 시도는 SDK 요청ID가 없어 구별할 수 없다.
- 최종 종료는 disconnect+close·예약 반환/보존을 유지한다. 최초500ms 준비·원 광고10초·단계/전체40초 기한·키/암호·쓰기/부분결과 경계를 늘리거나 완화하지 않는다.
- 로그v19의 `gattConnectAction=CREATE/RECONNECT`와 `gattConnectAccepted`는 실제 SDK 호출/Boolean 관측이다. `gattAutoConnect`는 해당 handle 생성 인자이며 인자가 없는 `connect()`의 별도 설정값이 아니다. SDK 접수·콜백 연결·차량 인증을 분리하고 구버전 미관측은 null로 유지한다.

### v39 60초 이탈 대기 제거·제한 재조회

- 인증 읽기는 `READ_START_FRESH_MS=10초`를 광고 최신성·부재 기준으로 사용하며60초 이탈을 재조회 전제로 삼지 않는다. GATT/정리 중에는 후보 만료 대신 원래40초 조회 기한만 적용하고, 실제 정리 후10초 재관측 유예로 스캔 중단을 이탈로 오인하지 않는다. 비인증 모드의60초 후보 TTL은 변경하지 않는다.
- 일시 GATT 실패·단계/쓰기 타임아웃만 localClosed·예약 반환 확인 후3.5초 대기한다. 완료 이후 실제 수신한 신선한 새 ScanResult에서만 같은 후보의 다음 회차를 만든다. timer·이전 세대·미래/역순/중복·완료 이전 수신 결과는 조회를 시작하지 않는다.
- 후보당 최대2회·첫 시작의40초 기한·최소 연결/정리 잔여 예산을 유지한다. COMPLETE·BLOCKED·CANCELED·보안/프로토콜 오류·OFF·close 불명은 자동 반복하지 않는다. 초기133 내부1회 재접속과 전체 조회 재시도는 별도 한도이며, 차량 제어 명령의 재전송 정책이 아니다.
- 로그v18은 기존 후보·회차·`RETRY_SCHEDULED/COOLDOWN`으로 복구를 구분한다. 분석기는 v18의 두 회차·clean 실패·대기/예산/예약 근거를 확인할 때만 복구로 분류하며 v1~v17의 반복 조회 위반 판정은 유지한다. 복구 관측·SDK0·구독은 인증 성공이 아니다.

### v38 직접 GATT 전환

- `connectGatt(autoConnect=false, TRANSPORT_LE, PHY_LE_1M, MainHandler)`의 반환 handle을 시도별로 보유한다. 연결 status0/state2→서비스/TX/RX 속성·CCCD 확인→MTU callback의 실제값→로컬 notification 설정·CCCD SDK 접수/성공 callback→기존 프로토콜 순서다. 같은 단계의 중복 callback이 초기화를 재실행하지 않는다.
- SDK callback 진입에서 시각·pending identity를 캡처하고 항상 MainHandler에 post한다. 이것은 앱이 실제 SDK callback을 실행한 시각이지 RF/controller 발생 시각이 아니다. 현재 op/handle/요청·권한·기한·단계를 다시 확인하며 Service Changed는 `GATT_SERVICES_INVALIDATED`로 봉인·정리한다.
- API33+ `writeCharacteristic(characteristic, value, WRITE_TYPE_DEFAULT)`를 사용한다. 요청 관측 후 SDK 직전 취소를 재검사하고 이때까지는 queued로 남긴다. 실제 SDK 호출 직전만 마지막 제출로 바꾸고 SDK 원 Int/고정 예외 분류/반환 시각을 RESULT에 기록한다. 접수0만으로 offset을 진행하지 않으며 올바른 TX callback 성공 뒤에만 다음 MTU-3 조각/RX 처리를 진행한다.
- 종료는 먼저 op·큐·settle·retry·callback을 봉인한다. 할당 중 취소는 실제 반환 handle 부착 후 정리하며, 할당 불명/close 예외는 예약을 유지한다. 준비/할당 대기가 끝난 뒤 cleanup을 한 번만 시작해 null 반환/예외의 stop+finally가 종료 통지를 중복하지 않는다. close 정상 반환은 로컬 호출 완료 관측이며 원격 disconnect·플랫폼 내부 자원 회수 ACK가 아니다.
- 기존500ms 준비·초기 native133에만 close 확인→1초→새 handle1회·총40초·원 광고10초·후보60초·인증/암호·키/VIN·부분 결과 경계는 유지한다. Nordic 기본 discovery 대기/내부 retry와 package-private bridge는 남기지 않는다. Tesla의 legacy write API·1초 device-info 지연을 HELLO 정책으로 복사하지 않았다.
- 로그v17은 `gattTransport=NATIVE`와 SDK 발급/반환·callback·RX 시각을 기록하고 library 전용 필드는 생산 writer/UI에서 제거한다. 분석기는 보존된 v14~v16 행의 원 library 관측만 계속 읽으며 native 관측으로 변환하지 않는다. 개인키·VIN·주소·원시 payload·예외 원문은 기록하지 않는다.


### v27 AltBeacon 배포 소스 전환

- 현재 `:altbeacon`은 [AltBeacon 2.22.0 Maven 배포본](https://repo.maven.apache.org/maven2/org/altbeacon/android-beacon-library/2.22.0/) 기준이다. sources SHA-256 `acea12373782ea6659969fb02168281c9cc21d332a9866ba837b032b541161f6`, AAR SHA-256 `bc824f132ba08b753e8ab0307ea677fdada3302aab9d3f7c601fca17a0778d87`. Apache LICENSE/NOTICE, 거리 모델 및 알림 채널 리소스를 포함한다.
- `BeaconManager`의 전용 필터와 `RawScanCallback`, `CycledLeScannerForLollipop`의 원본 광고·세대·시작/정지/오류 전달은 로컬 패치다. `PermissionsInspector`는 2.22.0 원본의 Android 12 이상 `BLUETOOTH_SCAN` 선언 검사와 nullable flags 처리를 사용한다. 앱의 런타임 권한·위치 서비스 검사는 별도다.
- `NonBeaconLeScanCallback`의 콜백 도착 시각을 원 수신 시각으로 위장하지 않는다. native OS 필터를 비콘 manufacturer/service-data 필터 대신 정확한 Tesla 이름/선택 주소로 대체한다. 가짜 parser·무필터 OR fallback·MAC 고정·GATT UUID 광고 포함 가정은 없다.
- v27 당시의 location FGS와 달리 현재 `BeaconService`는 Manifest와 `startForeground` 양쪽 모두 `connectedDevice`다. `NotificationSource.NEW`로 앱이 구성한 알림 102를 사용한다. `ObservationService`는 같은 ID의 상태와 중지 동작을 관리한다.
- 전경 1,100ms·배경 30,000ms, 대기 0ms, `LOW_POWER` 비배치 스캔이다. Android 17 배치·Intent 스캔은 병행하지 않는다. `longScanForcingEnabled=true`로 다음 주기 종료가 연속 4분을 넘길 때 갱신한다. 갱신은 같은 세대 안에서 진행하며 접근·4초 양보를 초기화하지 않는다. 갱신 중 정지 실패 시 재등록하지 않으며, 주기 종료를 GATT용 정지 확인으로 사용하지 않는다.
- 재등록 공백은 회차 종료 후 이탈 대기 시간에 넣지 않는다. 연결 전 광고 유효기간은 공백만큼 연장하지 않으며 재등록 전에 수신된 늦은 결과는 거절한다. `Settings`의 알림 전략 비교에도 알림 출처를 포함한다.
- binding 수락과 native 스캔 등록은 구분한다. FGS 미실행/fallback을 실패로 드러내고 소비자를 해제한다. GATT pause·최종 stop은 SDK stop 무예외 반환 이후에만 진행하며 이는 RF ACK가 아니다. native callback은 등록 시점 세대로 캡처해 이전 결과로 새 후보를 되살리지 않는다.
- 신규 로그만 512KiB×4·큐 512로 순환하며 로그 실패는 감지 중지에서 분리한다. 복원은 ON 설정·VIN·권한을 다시 확인하고 새 후보로 시작한다. ApplicationExitInfo의 USER_REQUESTED는 kill-background/force-stop을 공개 사유만으로 세분할 수 없어 자동 복원을 보수적으로 억제한다.


### v28 접근 기반 기존 키 읽기

- `TeslaApproachReadRequest`는 현재 광고의 기기·원 시각·owner/token/후보/회차/association·기한을 RAM에서만 묶는다. `TeslaApproachReadSequence`는 기존 프로토콜을 바꾸지 않고 같은 연결에서 BODY→별도 fresh DRIVE conversation을 순차 실행한다. 무결성 검증은 차량 인증서 기반 신원 인증과 다르다.
- `TeslaBleKeyProbe`가 기존 native 연결/발견/MTU/구독/fragment/정리를 재사용한다. `getExistingReadOnly()`는 기존 하드웨어 P256 alias만 읽는다. 수동 읽기도 새 키를 생성하지 않으며 키 생성은 명시적 등록 경로에만 남는다.
- runtime은 현재 FGS owner·request 인스턴스·회차·native pause·VIN/association/권한/기한으로 background 예외를 제한한다. Activity의 일반 취소는 수동 목적만 대상으로 한다. 40초에는 pause 대기도 포함되며 Keystore IO는 전송을 봉인한 후 반환까지 소유권을 유지한다.
- 결과 snapshot은 RAM 및 허용된 v9 scalar 로그로 전달한다. 양쪽 응답 검증과 실제 자원 해제·예약 반환이 모두 있어야 전체완료다. 복원은 감지만이며 조회 목적·후보·결과를 재생하지 않는다.

### v29 쓰기 요청 진단

- `TeslaBleKeyProbe`는 SDK 호출 전 `TESLA_APPROACH_WRITE_REQUESTED`, 반환/고정 예외 뒤 `TESLA_APPROACH_WRITE_RESULT`, 유효 native 완료에서 `TESLA_APPROACH_WRITE_CALLBACK`을 기록한다. SDK nonzero는 `GATT_WRITE_REJECTED`, 예외는 `GATT_WRITE_EXCEPTION`, callback 실패는 `GATT_WRITE_FAILED`다. SDK 반환 0은 차량 인증 성공이 아니다.
- v10 로그의 nullable 쓰기 관측은 로컬 순번·쓰기 방식·TX 속성·MTU·프레임/조각 길이·offset·pending·요청/반환/콜백 monotonic 시각을 포함한다. 순번은 native request ID가 아니며 예외 원문·주소·키·VIN·패킷은 기록하지 않는다. 마지막 실제 쓰기 관측은 정리/최종 결과까지 유지한다.
- 기존 TX 이벤트 및 새 REQUESTED 이벤트 이후 owner/권한/기한을 다시 검사해 재진입 취소 뒤 native 호출을 막는다. offset은 SDK 접수가 아닌 유효 성공 callback 이후에만 진행한다. 근거 없는 delay/retry/NO_RESPONSE 전환은 없다.

### v30 DRIVE 응답 진단

- `TESLA_APPROACH_RX_NOTIFICATION`은 현재 op/GATT/RX 소유 경계 뒤의 실제 native callback 관측, `RX_FRAME`은 decoder가 완성한 프레임, `RX_RESPONSE`는 conversation.receive 판정 후의 고정 분류다. 이전 세대·다른 characteristic·취소 입력을 새 회차 통계에 붙이지 않는다. 새 로그 이벤트 뒤에도 allowed를 다시 검사해 취소 후 송신을 막는다.
- v11의 RX/프레임/protocol count는 query별이 아닌 회차 누적이다. 마지막 RX/프레임 시각은 완성 fragment의 native monotonic 시각을 사용한다. `responseQuery`는 마지막 실제 처리 대상이므로 현재 `query=DRIVE_STATE`라도 마지막 관측이 BODY일 수 있다. count0은 관측 경로에서 미수신이지 차량이 송신하지 않았다는 증명이 아니다.
- optional protocol observer는 도메인·route·요청 UUID 불일치, ACK 대기, SessionInfo 검증/제외, 상태 검증/미완성을 고정 사유로만 기록한다. 매칭·암호·ACK 기한 판단은 그대로다. raw RX·키·VIN·주소·UUID·route·hash·예외 원문은 저장하지 않는다.

### v31 GATT 단일 쓰기 큐

- `TeslaGattWritePump`는 op당 재사용 runnable 하나를 가진다. descriptor pending·queued·SDK 제출·callback 대기를 구분하고 첫 frame/후속 chunk/새 protocol SEND를 모두 같은 MainHandler 큐에 등록한다. callback 내부에서 native 쓰기를 즉시 제출하지 않는다. 추가 시간 지연은 없다.
- 등록 전·예약 이벤트 뒤·runnable 실행·SDK 직전에 owner/GATT/권한/기한/봉인과 현재 frame을 검사한다. stop은 runnable 제거와 봉인을 수행해 살아남은 이전 runnable도 제출하지 못하게 한다. SDK nonzero는 재시도 없이 실패·봉인, SDK0은 callback 대기, 성공 callback만 offset을 진행한다.
- v12는 native 연결 status/state/entry 시각, CCCD SDK 반환/native 완료와 queue/실제 제출 시각을 별도 nullable로 기록한다. 봉인 뒤 disconnect는 최종 결과를 덮지 않는다. 마지막 실제 쓰기와 새 예약을 분리해 예약 취소가 이전 SDK/callback 관측을 지우거나 새 예약에 붙이지 않는다.
- queue false는 취소·해제를 포함하므로 SDK 접수나 성공 증거가 아니다. 마지막 실제 writeSequence가 마지막 QUEUED보다 작을 수도 있다. 실제 호출/접수/완료는 dispatch 시각·SDK 반환·native callback을 각각 확인한다. 임의 지연·앱 retry·autoConnect 변경·wake lock은 없다.

### v36 초기 GATT 133 제한 재접속

- 접근 읽기의 초기 `ConnectRequest.fail(133)`에 한해 기존 GATT의 `closeConfirmed()` 성공 후 같은 조회 회차에서 한 번 새 manager를 만든다. 대기는 단조 시계 기준 1초이며 원 광고 최신성·OFF·권한·association·CONNECTING/전체 기한을 다시 검사한다. 초기 scan pause 뒤 500ms 대기는 유지한다.
- 연결 성공·서비스 탐색·프로토콜 전송 이후 오류, 수동 조회·키 등록, 다른 오류에는 적용하지 않는다. 조회/인증 요청 재송신·기한 연장·autoConnect·차량 깨움은 없다. Nordic 내부 retry는 0으로 유지해 첫 native handle만 확보하는 소유권 계약을 우회하지 않는다.
- 정리 실패는 owner와 lease를 보존하며 재접속을 금지한다. retiring manager의 observer·서비스 무효화·initialize·늦은 callback은 새 manager 상태를 변경하지 못한다. `TeslaGattConnectRetry`의 예약은 취소/봉인 시 제거한다.
- schema16의 기존 summary로 `TESLA_APPROACH_GATT_RETRY_SCHEDULED/STARTED/CANCELED`를 남긴다. 최초 133을 보존하고 STARTED에서는 이전 연결 시각/status를 비운다. STARTED는 대기 종료이며 실제 새 enqueue·native 연결 성공과 다르다. 분석기는 이를 같은 조회 회차의 단계로 보존한다.
- 133은 원인명이 아니다. [Nordic 공식 논의](https://github.com/nordicsemi/Android-BLE-Library/issues/170#issuecomment-693442033)와 [2.11.0 재접속 API](https://github.com/nordicsemi/Android-BLE-Library/blob/2.11.0/ble/src/main/java/no/nordicsemi/android/ble/ConnectRequest.java)를 참고했으며 OS·차량 측 문제 해결을 보장하지 않는다. DRIVE 인증·암호 검증은 변경하지 않았다.

### v35 BODY ACK·차량 오류·Nordic 쓰기 실패 관측

- BODY STATUS는 기존 domain→route→UUID·기한 검사를 통과한 명시 status 존재/fault0/operationOK/payload부재/서명부재 ACK만 `ACK_WAITING`으로 처리한다. ACK는 성공·BODY 완료·DRIVE 전환·재송신·counter 소비·기한 연장이 아니다. 기존 request hash·nonce/tag·counter·AEAD를 통과한 실제 암호 BODY가 있어야 진행한다. DRIVE STATUS에는 이번 ACK 정책을 확장하지 않는다.
- BODY의 fault 또는 WAIT/ERROR/unknown operation 보고는 `RESPONSE_REJECTED`로 관측하고 기존 실패/정리 경로를 유지한다. 오류 header는 비인증 보고이며 인증된 차량 상태·키 미등록 증거로 승격하지 않는다. 공식 VCSEC의 nominal envelope 수용과 앱의 암호 BODY 후속 대기는 구분한다.
- 로그v16은 `responseSignedStatusPresent`·`responseSignedMessageFault`·`responseOperationStatus`를 기록한다. status 부재는 false/null/null이고 unknown enum은 원 Int를 유지한다. malformed/expired 수신은 이전 값을 재사용하지 않는다. 원문·UUID/route·새 hash·예외는 추가 저장하지 않는다.
- Nordic write fail의 원 Int는 `libraryWriteFailureCode`, 전달 시각은 `libraryWriteCompletedElapsedMs`다. 음수 library reason을 native GATT status로 바꾸지 않는다. 제출 객체 동일성·op/GATT/봉인 검사를 통해 이전 callback을 차단하고 새 쓰기에는 이전 실패를 붙이지 않는다. 최종 봉인은 queued보다 마지막 실제 쓰기 근거를 우선 보존한다.
- 공식 근거: 고정 [VCSEC response parser](https://github.com/teslamotors/vehicle-command/blob/a4b43c1eff0e09d77deb9f2dce97031141fe8c8a/pkg/vehicle/vcsec.go), [GetError](https://github.com/teslamotors/vehicle-command/blob/a4b43c1eff0e09d77deb9f2dce97031141fe8c8a/pkg/protocol/error.go), Nordic2.11.0 [FailCallback](https://github.com/NordicSemiconductor/Android-BLE-Library/blob/2.11.0/ble/src/main/java/no/nordicsemi/android/ble/callback/FailCallback.java). AltBeacon·500ms·MTU·기한·같은 후보1회·180초 TTL·retry0/autoConnect=false·차량 제어 경계는 유지한다.

### v34 반복 광고·후보 만료·응답 대응 관측

- `BleFieldTrialPolicy`는 실제 filtered 광고의 원 단조 수신 시각과 앱 적용 시각을 별도로 관측한다. 유효 광고 세대 누계·후보별 광고 수·같은 후보 조회 억제 수는 전체 무선 패킷·실제 방문 수가 아니다. 중복/역순/미래/오래된 입력은 관측값을 갱신하지 않는다. 180초 TTL·실제 expire·같은 후보1회·source 게이트는 유지한다.
- `BleCandidateDiagnosticsPublisher`는 세대별 재사용 Runnable 하나로 dirty 집계를 최대10초 빈도로 기록한다. 후보/조회/스캔/정지 전이는 강제 flush하며 clean 상태를 계속 polling하지 않는다. 진단 getter/타이머는 후보 만료·조회·스캔 재시작을 실행하지 않고, OFF/이전 세대의 periodic 전달을 봉인한다. 진단 기록 예외도 감지를 정지시키지 않는다.
- 로그v15의 `candidateDiagnostics`는 `BLE_CANDIDATE_DIAGNOSTICS` 전용 행에만 붙인다. 원 수신/앱 처리·만료 예정·실제 만료/지연을 구분하고 unknown은 null이다. 진단 화면의 다음 접근 상태와 접힌 상세는 같은 RAM snapshot을 사용하며 복원 후보로 재생하지 않는다.
- 수신 헤더의 `requestUuidPresent`/`requestUuidMatches`/`toRouteMatches`는 RAM의 현재 요청과 비인증 Boolean 비교다. DOMAIN_MISMATCH 조기 반환 전 관측하지만 domain→route→UUID·ACK/HMAC/AEAD 판정은 유지한다. 원 UUID/route·새 hash·payload는 보존하지 않고 미발급/부재는 unknown이다. malformed/expired는 이전 대응 값을 지우며 새 RX 없는 BODY→DRIVE 전환은 마지막 BODY 근거를 재라벨하지 않는다.

### v33 Nordic GATT 이관

- `TeslaBleKeyProbe.NordicTransport`가 회차별 Nordic `BleManager` 하나로 수동 등록·수동 읽기·FGS 접근 읽기의 연결/탐색/MTU/CCCD/with-response 쓰기/notify를 맡는다. 앱의 직접 connectGatt·descriptor/characteristic write 경로는 제거했다. 기존 프레임·쓰기 pump·BODY→DRIVE·ACK/HMAC/AEAD/domain/route/UUID 검증은 유지한다. Nordic ready는 Tesla 인증·전체 조회 완료가 아니다.
- `TeslaGattConnectSettle`은 elapsed 기준 최소500ms, 조기 wake의 잔여 대기·깊은 절전 후 기한 검사·취소/관측 재진입·이전 회차 봉인을 처리한다. 상시 wake lock·Thread.sleep은 추가하지 않았다. Nordic retry0·autoConnect=false·PHY1M, 기존 MTU247 요청/5초 기한·40초 접근 총기한·같은 후보1회는 유지한다. 서비스 탐색 전 Nordic 기본 대기는 non-bonded300ms/bonded1600ms이며 스캔 정지 후 대기와 다른 단계다.
- `TeslaNordicConnection`은 첫 enqueue 직후 실제 handle을 보유하고 cleanup에서 명시 close 반환을 확인한 다음 manager 자원을 정리한다. Nordic 내부 close가 예외를 삼키므로 manager.close 반환만으로 lease를 풀지 않는다. 생성된 handle의 close가 불명이면 기존 예약 유지·재입장 차단을 적용한다.
- 작은 `NordicGattAccess.java`는 같은 upstream package에서 2.11.0의 package-private `requestHandler.bluetoothGatt`만 읽는다. 공개 API가 아니며 reflection·대규모 fork도 아니다. 초기 서비스 검색 전 실패에서 실제 정리 증거를 확보하기 위한 최소 내부 접근이다. 버전 업그레이드에는 필드 접근·빈 큐 첫 enqueue 동기 실행·같은 Handler callback·초기 fail 게시 순서를 다시 검증해야 한다.
- 초기 실패 observer의 mapped reason은 native status가 아니다. 뒤따르는 ConnectRequest.fail의 양수 원 status만 연결 실패 코드로 관측한다. 라이브러리 전달/완료 시각은 v14 `library*ElapsedMs`, 실제 대기는 `connectSettle*ElapsedMs`로 구분한다. 미제공 SDK 반환·native 발급/진입 시각은 null이며 enqueue를 대입하지 않는다. 원 광고 timestamp는 AltBeacon raw ScanResult 경로를 유지한다.
- raw logger를 no-op으로 두고 Log.ASSERT 최소 우선순위로 payload 문자열 생성을 억제한다. 앱 소유 세션 재료·프레임·수신 큐는 지운다. Nordic 성공 쓰기의 공개 packet/Data는 지우지만 실패·취소의 private WriteRequest 복사본까지 즉시 zeroize한다는 보장은 없다. 비추출 개인키·차량 키/VIN 저장·허용 로그 정책은 유지한다.

### v32 수신 header·연결 시작 관측

- optional observer를 작은 immutable `TeslaBleResponseObservation`으로 전환했다. 기존 String callback shim은 없으며 Sequence·fixture를 이동했다. parsing 뒤 받은 header의 from/to 존재·형식, 실제 DOMAIN의 raw value, payload case와 기대 domain을 관측한다. `DOMAIN_MISMATCH` 조건은 그대로이며 `FROM_MISSING`/`FROM_NOT_DOMAIN`/`DOMAIN_DIFFERENT`로만 세분한다.
- receive마다 비민감 scalar 관측을 초기화하고 callback 직전에 immutable 값 하나를 만든다. observer가 없으면 관측 객체를 만들지 않는다. malformed·만료 입력에 이전 header를 재사용하지 않으며 새 RX가 없으면 이전 BODY 관측을 DRIVE로 재라벨하지 않는다. 0은 실제 DOMAIN 값일 때만 관측하며 필드 부재·비DOMAIN은 null이다.
- 실제 `ScanResult.isConnectable`을 RAM 요청에 전달한다. `TeslaBleKeyProbe.connect`는 Main의 `connectGatt` 호출 직전/반환 또는 예외 시각과 원 광고 elapsed 기준 age를 기록한다. 이는 앱 API 경계이며 RF/controller 완료 시각이 아니다. `TESLA_APPROACH_GATT_CONNECT_RESULT`는 정상 API 반환의 관측이고, 예외 경로도 최종 summary에 시각을 보존한다.
- connectable은 관측만 하며 광고 필터·후보 소비·연결 허가·133 원인을 대신하지 않는다. 같은 후보1회, 원기기·freshness·scan stop·실제 FGS owner·기존 키·단일 lease와 ACK/HMAC/AEAD/domain/route/UUID 조건은 유지한다. raw header는 인증 전 관측이며 주소·route·UUID·packet·키·VIN·hash를 보존하지 않는다.





## 서비스와 UI의 수명

음성 서비스가 단일 활성 세션의 수명과 오디오 소유권을 가진다. Compose UI의 재생성·백스택·프로세스 화면 상태가 녹음 세션이나 차량 명령을 소유해서는 안 된다. 서비스 상주 여부와 오디오 캡처 여부, 그리고 배터리 사용은 별개의 상태로 추적한다. 서비스가 살아 있다고 해서 항상 마이크를 쓰거나 wake lock을 보유하는 설계가 아니다.

통화/communication·silenced·권한 철회·비서/owner 상실은 제품 입력과 결과를 봉인한다. 정상 침묵과 정책에 의한 무음 입력을 구분하며 오디오 출력 포커스를 마이크 소유권의 증거로 쓰지 않는다. 제품은 TTS 확인 질문을 추가하지 않는다. 기존 수동 진단의 TTS는 입력 실제 정리 후 실행하고 출력/포커스 정리까지 해당 예약을 유지한다.

제품 오디오는 RAM lease로 구분하고 연결 전체 대기와 발화/인계 기한을 분리한다. 실제 소유자가 `AudioRecord.stop/release`, native stream/recognizer release·PCM 소거를 완료한다. native 실행을 강제 취소한 것처럼 정리를 보고하지 않는다. 수동 Android 경로는 인식기 cancel/destroy·writer join·pipe/FD close와 기존 Activity/runtime 예약·화면 이탈 취소를 유지한다. 해제 불명은 재시작 필요와 예약 유지이며 프로세스 복구로 이전 명령을 재생하지 않는다.

### 현재 수동 음성 프렁크의 정리·인계 경계

- 수동 경로는 별도 RAM 실차 동의·화면 표시·잠금 해제·단일 예약·정확 wholephrase와 대상 snapshot을 요구한다. 기존 n-best 취소 우선·점수 미제공 정책을 유지하고 취소·실패·만료는 전송하지 않는다. 이 수동 경로의 background 예외를 넓히지 않으며 v76 제품 서비스는 별도 명시 동의/소유권 경로다.
- v60은 인식 결과와 인식기/pipe 정리를 분리한다. 정리 확인값 `cleanupConfirmed == true` 전에는 `takeForDispatch`·`finishFrunkVoiceAudio`에서 **dispatch·음성 lease 반환·차량 core 입장**을 모두 금지한다. 정상 최종 명령과 정리 불명이 함께 있어도 성공으로 숨기거나 먼저 handoff하지 않으며 기존 예약·재입장 차단을 유지한다.
- 정리 확인 후에도 같은 작업의 신선한 P·명시 승인·대상/권한/기한을 실행 경계와 actuator SDK 직전에 재검사한다. 공개 SDK closure `frontTrunk=MOVE(1)`만 한 번 실행하고 공식 APK의 RKE와 바이트 동등·잘못된 closure라는 근거 없는 추정을 하지 않는다. RKE fallback·이중 명령·SDK 접수 뒤 재발급은 없다.
- 검증된 ACK와 별도 후속 BODY의 명시 OPEN은 독립 근거다. ACK만으로 열림을 표시하지 않고 OPEN만 있어도 ACK가 없으면 UNKNOWN이며, 둘을 관측해도 후드 전체 개방 스트로크 완료는 사용자 실차 관측과 별개다. 응답 불명에는 남은 기한 내 BODY 조회1회만 허용하며 mock 성공으로 대체하지 않는다.

## 제품 접근·마이크 경계

1. 사용자가 시스템 기본 비서로 직접 선택한 ready `AssistantService`.
2. 현재 정확 BLE 광고와 기존 앱 키 인증·fresh 명시 DRIVE P의 단일 GATT.
3. 별도 영속 제품 동의·RAM lease/ticket 뒤 `ProductMicrophoneService`의 microphone FGS.

이 소스 경로는 실기기 잠금/주머니 동작을 보장하지 않는다. CDM의 FGS 시작 예외와 microphone while-in-use 예외는 별개이며 BLE presence만으로 마이크를 열지 않는다. OS가 시작을 거절하면 명시 차단으로 종료하고 fallback·재생 Intent로 우회하지 않는다. 초기 설정 이후 매번 화면/알림/마이크 버튼을 누르는 흐름을 제품의 정상 필수 단계로 삼지 않는다.

관련 Android 제약은 다음 공식 문서가 기준이다.

- [Foreground service background-start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
- [VoiceInteractionService API](https://developer.android.com/reference/android/service/voice/VoiceInteractionService)
- [SpeechRecognizer API](https://developer.android.com/reference/android/speech/SpeechRecognizer)

현재 검증 앱은 Android 16/API 36 기기에 맞춰 compile/min/target SDK 36과 도구 버전을 고정했다. 검증 조합은 [README](../README.md#빌드와-실행)에 기록한다. 더 최신 SDK 경고는 숨기지 않았으며, 제한 우회를 위한 target SDK 하향이나 더 최신 OS에서의 동작 보장은 하지 않는다.

## 호출어와 STT

2026-09-22에 다음 후보의 공식 지원·배포 조건을 비교했다. 아래 결정 열은 그 비교 시점의 판단이며, v47~v49는 마지막 Moonshine Tiny Korean 행을 패키지 경로로 썼고 v0.50에서 제거했다. v0.52는 Korean Zipformer 행을 진단 그림자 인식으로 채택했다(명령 판정 미사용). **KWS는 호출어 탐지, STT는 문장 전사이며 서로 같은 기능이 아니다.** 한국어 STT 모델이 있다고 한국어 전용 KWS도 준비된 것은 아니다.

### 후보와 선택 근거

| 후보 | 한국어·Android·PCM | 코드와 모델/서비스 조건 | 결정 |
| --- | --- | --- | --- |
| Android 온디바이스 `SpeechRecognizer` | Android 공식 API. 한국어는 서비스와 설치 모델에 따라 다름. 외부 PCM은 선택 기능 | OS 제공 모델을 재배포하지 않는 경로. 일반 인식기는 원격 처리 가능하므로 사용하지 않음 | 추가 SDK·계정 없는 지원 조회 및 **수동 STT·PCM 진단** 채택. S23 NO_MATCH 시험만으로 실제 엔진 채택 확정 안 함 |
| Porcupine | 공식 한국어 `.pv`, Android custom `.ppn`, mono PCM16 low-level API | 공개 저장소 Apache-2.0과 별개로 모델·SDK 서비스 약관 적용. 계정·비밀 AccessKey 필요. Android 문서는 키 검증용 `INTERNET` 요구 | 한국어 KWS 후보지만 **승인 전 도입 보류**. “헤이 테슬라” 모델 생성·배포권·가격·오프라인 키 검증 조건 미확인 |
| sherpa-onnx + Korean Zipformer | Android·직접 PCM 가능. 한국어 ASR 모델 제공. 조사한 공식 KWS 목록은 중국어/영어이며 한국어 KWS를 확인하지 못함 | 런타임 Apache-2.0(AAR 내 ONNX Runtime MIT). `sherpa-onnx-zipformer-korean-2024-06-24`의 원본 가중치 카드도 별도로 Apache-2.0 표기. 학습 데이터 KsponSpeech 조건은 별도일 수 있음 | 당시 보류. **v0.52 진단 그림자로 채택(명령 판정 미사용)**. 사용자 승인 후 1.13.8·int8·핫워드로 패키지. 기기 성능·연속 발화·신뢰도는 미검증 |
| sherpa-onnx + SenseVoice | 한국어 포함 다국어 ASR, Android 경로 제공. KWS는 아님 | 런타임 Apache-2.0과 달리 원본 `SenseVoiceSmall`은 **별도 FunASR 모델 라이선스** | 런타임 라이선스만 보고 채택하지 않음. 모델 재배포 조건과 기기 실측 검토 후 결정 |
| whisper.cpp + multilingual Whisper | Android 예제·PCM 처리 가능. `.en`이 아닌 다국어 모델에 한국어 포함. 전용 KWS는 아님 | whisper.cpp MIT, OpenAI Whisper 코드·가중치 MIT. 로컬 추론은 OpenAI API 사용과 다름 | 계정 없는 동일 발화 STT 대안 후보. 모델·APK 크기·메모리·지연·배터리 검증 전 보류 |
| Vosk | Android 오프라인 STT, PCM 입력, `vosk-model-small-ko-0.22` 82 MB 제공. 전용 KWS는 아님 | 런타임과 해당 한국어 모델 Apache-2.0. 다른 Vosk 모델은 라이선스가 다를 수 있음 | 소규모 모델 대안. 차량 소음·연속 문장·명령 오인식 실측 없이 주 경로로 확정하지 않음 |
| openWakeWord | 공식 사전학습 호출어 모델은 영어만 지원. 한국어 모델을 직접 준비해야 함 | 코드 Apache-2.0과 모델별 라이선스는 별도. 한국어 데이터·학습·Android 통합 필요 | 이번 한국어 즉시 도입 후보에서 제외 |
| sherpa-onnx + Moonshine Tiny Korean | Android·직접 PCM. 비스트리밍 단일 발화 추론 | 런타임 Apache-2.0, AAR 내 ONNX Runtime MIT, 한국어 모델은 **Moonshine AI Community License**(MIT 아님) | **v47~v49 채택, v0.50 제거**. 빈 결과·“브렁크” 오인식과 신뢰도 미제공으로 Android 온디바이스 `SpeechRecognizer`로 전환 |

Porcupine의 [현재 요금 페이지](https://picovoice.ai/pricing/)는 Free Trial과 영업 문의를 안내하며, 무료 영구 사용 조건을 확인해 주지 않는다. [이용 약관](https://picovoice.ai/docs/terms-of-use/)에는 제한된 trial·적용 요금·연결 시 usage data 전송 가능성이 명시돼 있다. 오디오가 로컬 처리된다는 설명을 “통신 없음·배포 제한 없음”으로 확대하지 않는다. 계정 생성·키 발급·요금·약관 동의·외부 SDK 도입은 사전 승인 대상이다.

전용 KWS 대신 접근 세션 안에서 STT로 전체 문장과 호출 문구를 함께 판정하는 것은 대안이지 이미 동등하게 검증된 구현이 아니다. [INFERENCE] 연산량·메모리·발화 종료 대기 비용이 늘 수 있으므로 기기 실측이 필요하다. 모델의 공개 벤치마크 수치를 S23·주머니·바람 환경의 성공률로 옮겨 쓰지 않는다. 어떤 대안도 현재 앱에 자동 fallback으로 넣지 않았다.

후보별 공식 근거:

- Porcupine [Android quick start](https://picovoice.ai/docs/quick-start/porcupine-android/), [low-level PCM API](https://github.com/Picovoice/porcupine/tree/master/binding/android), [한국어 모델 목록](https://github.com/Picovoice/porcupine/tree/master/lib/common).
- sherpa-onnx [Android](https://k2-fsa.github.io/sherpa/onnx/android/index.html), [KWS 모델 목록](https://k2-fsa.github.io/sherpa/onnx/kws/pretrained_models/index.html), [런타임 라이선스](https://github.com/k2-fsa/sherpa-onnx/blob/master/LICENSE), [한국어 ONNX 변환 출처](https://huggingface.co/k2-fsa/sherpa-onnx-zipformer-korean-2024-06-24), [원본 한국어 가중치 카드](https://huggingface.co/johnBamma/icefall-asr-ksponspeech-zipformer-2024-06-24).
- SenseVoice [Android·모델 안내](https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html), [가중치 카드](https://huggingface.co/FunAudioLLM/SenseVoiceSmall), [FunASR 모델 라이선스](https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE).
- Whisper [공식 코드·가중치 라이선스](https://github.com/openai/whisper#license), whisper.cpp [Android 예제](https://github.com/ggml-org/whisper.cpp/tree/master/examples/whisper.android), [런타임 라이선스](https://github.com/ggml-org/whisper.cpp/blob/master/LICENSE).
- Vosk [Android](https://alphacephei.com/vosk/android), [모델별 언어·크기·라이선스](https://alphacephei.com/vosk/models), [런타임](https://github.com/alphacep/vosk-api). openWakeWord [지원 언어와 라이선스](https://github.com/dscripka/openWakeWord).

### 과거 플랫폼 지원 진단(v0.2~v46)

**이 절은 v46까지의 Android 시스템 음성 인식기 진단 기록이며 v47에서 제거됐다.** 당시 채택한 것은 최종 인식 엔진이 아니라 Android 플랫폼 지원 진단 경로였다. `createOnDeviceSpeechRecognizer()`만 사용해 `ko-KR` 요청의 `checkRecognitionSupport()` 결과를 조회했다. 일반 `createSpeechRecognizer()`나 음성 인식 Activity를 열지 않았다. `EXTRA_PREFER_OFFLINE`만으로 오프라인을 보장할 수 없으므로 그것을 대체 경로로 삼지 않았다. v0.50은 같은 지원 조회를 `SpeechSupportProbe`로 다시 쓰며 현재 인식 경로는 아래 PCM 파이프다.

지원 조회의 네 목록은 서로 다른 뜻이다.

| API 결과 | 의미 | 설치 완료로 취급 |
| --- | --- | --- |
| `installedOnDeviceLanguages` | 해당 요청을 로컬에서 사용할 수 있다고 서비스가 보고 | 정확한 `ko-KR` 포함 여부만 설치 보고로 표시 |
| `pendingOnDeviceLanguages` | 다운로드 예정 | 아니오 |
| `supportedOnDeviceLanguages` | 지원하지만 먼저 다운로드해야 함 | 아니오 |
| `onlineLanguages` | 원격 구현으로 지원 | 아니오. 클라우드로 전환하지 않음 |

태그의 대소문자는 구별하지 않지만 `ko`, `ko-KP` 등은 정확한 `ko-KR` 설치 보고로 승격하지 않는다. 목록에 없거나 조회가 실패한 것을 실제 발화 시험의 실패/성공으로 꾸미지 않는다. 설치 보고가 있어도 네트워크 차단 상태의 한국어 인식·정확도·신뢰도·연속 발화는 별도 검증이다. 근거: [RecognitionSupport](https://developer.android.com/reference/android/speech/RecognitionSupport).

지원 조회는 오디오를 열지 않는다. `startListening()`·`triggerModelDownload()`를 호출하지 않으며 외부 SDK·모델을 추가하지 않는다. 모델 설치나 설정 변경은 자동으로 수행하지 않는다.

S23 Ultra의 `0.2.0-probe` 당시 실측: 온디바이스 서비스 있음, 정확한 `ko-KR` 설치 보고, 대기·다운로드 가능·온라인 보고 없음. 두 번의 지원 조회와 완료 후 화면 이탈·재진입을 확인했고 이 조회에서는 새 마이크 사용이 관측되지 않았다. 그 결과로 수동 STT·PCM 적합성 진단을 구현했지만, 당시에도 외부 엔진 자동 전환은 하지 않았고 지원 메타데이터만으로 최종 채택을 확정하지 않았다. v47~v49는 이 시스템 지원 경로를 쓰지 않았고 v0.50에서 다시 사용한다.

### Android 온디바이스 SpeechRecognizer PCM 파이프(v0.50)

`0.50.0-probe`는 v47~v49의 Moonshine 경로(`MoonshineRecognizer.kt`, sherpa AAR, 모델 자산, `assets/licenses`, `tools/prepare_moonshine.py`)를 제거했다. `.local-models/`는 보존하되 쓰지 않는다. API 키·계정을 쓰지 않는다.

- 데이터 흐름: `SpeechMicCapture`가 16 kHz·mono·PCM16을 최대 10초(320,000바이트) 캡처 → `AndroidPcmRecognizer`가 같은 PCM을 `EXTRA_AUDIO_SOURCE` 파이프에 non-blocking으로 씀 → `EXTRA_SEGMENTED_SESSION`의 `onSegmentResults`를 결합해 최종 후보 목록 생성. 비segmented 모드는 S23에서 결과가 null이었고 `EXTRA_BIASING_STRINGS`는 효과가 없었다. 타임아웃은 운영 15초, 재생 테스트 30초다.
- 입력 모드: 진단 UI는 직접 마이크·녹음 후 PCM·고정 합성 파일·무음 대조 네 모드를 제공하며 모두 같은 인식 경로를 쓴다. 파일·무음은 스피커나 앱 마이크를 열지 않고 무음만 0으로 채운다. 병렬 캡처를 금지한다.
- 결과 계약(`FrunkVoicePolicy`): S23 Google 인식 서비스는 `MAX_RESULTS`와 무관하게 2~3개 후보를 주고 confidence는 항상 0.0이었다. 후보 중 하나라도 정규화 후 `헤이테슬라프렁크열어줘`와 정확히 일치하면 수락하고, 하나라도 `취소`/`열지마`를 포함하면 차단한다. 점수 0.0·−1·null·비유한값은 “점수 미제공”으로 기록하고 신뢰도 게이트를 생략하며, 실제 점수는 0.85 이상이어야 한다. 발음 변형(페이/해이/해의 테슬라, 브렁크/프랑크)은 수락하지 않는다. 인식기 실패는 부분 세그먼트가 있어도 명령 없음이다.
- 실차 동의 회차: `FrunkVoiceProbe`도 같은 경로를 쓴다. P·HANDOFF 5초·명령 10초·안전 동의 게이트는 그대로이며 STT 일치는 차량 제어 허가가 아니다. 실차 성공은 미검증이다.
- 보존·정리: 일반 로그에는 원문을 남기지 않으며 마스킹 어휘에 “열어”, “줘”, “해이”, “페이”, “브렁크”, “프랑크”를 추가했다. v49부터 사용자가 직접 시작한 개발용 마이크 시험은 `no_backup/speech-recordings/<UUID>/`에 16 kHz mono PCM16 WAV·캡처 메타데이터·최종 원문 결과를 기본 보관한다. 별도 저장 동의 체크 없이 시작 버튼 근처에 안내하며 화면 진입·복원·복귀만으로 녹음하지 않는다. 실차 프렁크 1회 안전 동의는 유지하고 합성·무음 파일 시험은 자동 저장하지 않는다. 자동 업로드·백업·삭제는 하지 않는다. `tools/speech_recordings.py`로 ADB 회수·휴대폰 온디바이스 재인식이 가능하며 재인식은 마이크·차량 경로를 호출하지 않는다. 취소·화면 이탈·오류·시간 초과에서 캡처·파이프·recognizer·RAM·예약을 정리하고, 해제 불명은 `RESTART_REQUIRED`와 예약 유지로 새 시험을 막으며 성공으로 숨기지 않는다.
- 화면 후보(v0.51): `SttTranscript`(앞 3개 후보·전체 개수)를 `FrunkVoiceState.transcript`(판정·차단 사유 포함)와 `SpeechTrialState.transcript`에만 둔다. 사용자 취소 회차에는 붙이지 않고, 다음 같은 시험 시작은 새 상태로 교체하며 프로세스 종료 시 사라진다. 일반 로그·RAM 이벤트·`SpeechTrialSummary`·필드 스냅샷·새 파일로 내보내지 않는다. 기존 개발용 마이크 시험의 녹음 결과 파일 보관은 v49 정책 그대로다.
- 그림자 인식(v0.52): `SpeechRecognitionProbe`에서만 같은 PCM을 sherpa-onnx 오프라인 zipformer(`modified_beam_search`, 핫워드 "헤이 테슬라"·"프렁크 열어줘")로 한 번 더 인식한다. 실행 조건은 Android 결과를 받은 뒤, 시험이 취소되지 않았고 화면이 보이며 세션 마감 전일 때다. 인식기는 시험마다 로드하고 `finally`에서 해제한다. asset이 없으면 native 쪽 `exit`을 피하려고 로드 전에 asset 존재를 먼저 확인한다. 실패는 `SHADOW_MODEL_MISSING`/`SHADOW_LOAD_FAILED`/`SHADOW_DECODE_FAILED`로 표시한다. 결과는 `FrunkVoicePolicy`·`recognitionOutcome`·`FrunkVoiceProbe`에 넣지 않으며, 원문은 v0.51 후보와 같이 RAM 화면 상태에만 두고 로그·이벤트·요약·녹음 저장소에 쓰지 않는다.
- 현재 v78은 위 v0.52 모델·튜닝을 공통 `KoreanSpeechRecognizer`로 옮겨 제품 자동 음성에도 연결한다. 비교진단은 같은 decoder의 `ShadowTranscript`만 표시하며 그 진단 결과로 차량을 제어하지 않는다. native 정리 불명은 수동 진단에서도 예약을 유지하고 재시작 필요로 종료한다.
- 재생: `SpeechRecordingReplayDeviceTest`의 `replaySavedRecording`(인자 `recordingId`)은 저장 녹음을 재인식해 `runs/`에 추가하고, `replayAll`은 fixture와 모든 저장 녹음을 `HTSTT` 로그로만 남긴다.

v47~v49 Moonshine 경로의 구현·라이선스·빌드 기록은 [기기 검증 0.47.0-probe](Device-Validation.md#0470-probe--moonshine-tiny-korean-stt-전환)에 과거 기록으로 남는다.

### 과거 시스템 STT·PCM 진단(v0.3~v46)

`0.3.0-probe`에서 시작한 `SpeechRecognitionProbe`는 당시 지원 조회와 별도였고, `0.4.0-probe`는 여기에 고정 파일·무음 대조 입력을 추가했다. `createOnDeviceSpeechRecognizer()`와 `ko-KR`만 사용하며, 기본 비서용 `UnsupportedRecognitionService`는 계속 일반 요청을 거절한다. 아래는 v46까지의 기록이며 v47~v49에는 Moonshine 경로로 대체됐다가 v0.50에서 Android 온디바이스 인식기(PCM 파이프)로 돌아왔다.

- 직접 경로는 시스템 인식기만 마이크를 소유한다. PCM 경로는 Activity가 16 kHz·mono·PCM16을 최대 10초·320,000바이트 RAM에 모은 뒤 `AudioRecord.stop/release`를 끝내고 인식기를 시작한다. 두 캡처를 병렬 실행하지 않는다.
- 파일 경로는 `AudioRecord`나 스피커를 시작하지 않고 WAV의 PCM 부분만 읽는다. 파일과 무음 대조는 같은 35,549샘플을 사용하며 대조만 0으로 채운다. 기존 PCM 전송·취소·정리 경로를 공유한다. 디코더는 기존 320,000바이트 PCM 버퍼와 최대 8 KiB 헤더 예산 안에서 포맷·경계·EOF를 검증한다.
- `EXTRA_AUDIO_SOURCE`에 pipe의 읽기 FD와 포맷을 전달하고, 모든 외부 PCM 입력에 `EXTRA_SEGMENTED_SESSION=EXTRA_AUDIO_SOURCE`를 명시한다. [공식 분절 세션 계약](https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_SEGMENTED_SESSION)에 맞춰 `onSegmentResults`를 받고 `onEndOfSegmentedSession`에서 마무리한다. writer의 EOF로 입력을 닫고 쓰기는 비차단·취소 가능한 worker에서 처리한다. 인식은 10초 제한 정책이며 전송 바이트 자체는 소비 성공의 증거가 아니다.
- `DiagnosticRuntime`의 오디오 예약은 화면 표시·권한·기존 캡처 없음·접근 진단 OFF에서만 획득한다. 예약 중 기존 수동 마이크·자동 접근·기능 활성화를 UI뿐 아니라 실행 진입점에서도 막는다.
- 화면 이탈·취소는 콜백을 먼저 무효화한다. worker 종료, 인식 객체·FD 해제, RAM 덮어쓰기를 확인한다. `0.11.0-probe`부터는 입력 정리 뒤 같은 예약으로 오프라인 음성 안내를 수행하고, 출력·포커스 정리까지 끝난 뒤 예약을 해제한다. 실제 해제 불명은 `RESTART_REQUIRED`와 예약 유지로 새 입력을 막으며 성공으로 숨기지 않는다.
- 일반 최종 결과 또는 최종 분절별 첫 후보를 고정 시험 문장과 비교한다. 공백·구두점 차이만 무시한다. 분절 사이에는 일치 여부·정규화 문자 수와 함께, 상한(128자)을 넘지 않는 동안만 정규화된 누적 문자열을 RAM에 유지한다. 누적 문자열은 회차 정리에서 비우며 state·로그·파일로 나가지 않고, 인식 원문·후보 목록도 어디에도 남기지 않는다. 분절 하나는 유효한 첫 신뢰도를 표시하되 여러 분절의 점수를 문장 신뢰도로 합성하지 않는다. 누락·음수·범위 밖·낮은 점수를 성공 값으로 보충하지 않으며 문장 일치도 명령 실행 허가가 아니다. 호출어·명령 판정은 `SpeechCommandDecision` 이름으로만 남기고 원문은 담지 않는다.

### 명령 판정·로컬 응답(v47에서도 유지)

`SpeechCommandParser`, `DiagnosticCommandPolicy`, `DryRunVehicleGateway`, `SpeechResponse` 경계는 v47도 그대로 쓴다. 바뀐 것은 입력 엔진과 신뢰도 `null`뿐이며, 아래 v0.10~v0.11 기록의 판정·응답 계약은 현재도 유효하다.

`0.10.0-probe`는 사용자 선택에 따라 진단 버튼 시작 방식을 유지하며, 최종 한 문장에 `SpeechCommandParser`를 적용한다. 문장 시작 정확한 “헤이 테슬라” 뒤 “프렁크 열어줘” 하나만 `FRUNK_OPEN_CANDIDATE`, 호출어 없음·명령 없음·허용 외·취소/부정은 별도 enum이다. 신뢰도는 이번 진단 판정에서 제외하고 원래 값을 기록한다. 이 흐름은 이미 시작한 STT 결과의 문장 판별이며 저전력 KWS가 깨운 별도 STT 세션이나 차량 명령 실행이 아니다. 부분 결과로 후보를 확정하지 않고 취소·실패·정리 실패에는 후보를 남기지 않는다.

`0.11.0-probe`는 `SessionPolicy.startDiagnostic()`의 같은 ID·40초 monotonic 소유권 안에서 최종 판정→`DiagnosticCommandPolicy`→`DryRunVehicleGateway`→입력 해제→`SpeechResponse`→출력 해제를 연결한다. gateway는 로컬 진단 계약만 갖고 계정·키·네트워크·차량 전송 API를 받지 않는다. 후보만 한 번 처리하며 결과 불명은 재시도하지 않는다. 처리 뒤 취소는 이미 관측한 로컬 결과를 보존한다.

`SpeechResponse`는 Android `TextToSpeech`의 한국어 지원·설치된 비네트워크 voice를 확인한다. 초기화 5초·재생 10초 제한, utterance ID별 완료/오류, 취소·포커스 손실, `stop/shutdown`과 포커스 반납을 관리한다. 입력 해제 미확인 시 시작하지 않으며 실패·해제 불명은 성공 안내로 대체하지 않는다. 진단 UI·v4 파일에는 로컬 결과, 안내 상태와 입력·출력·포커스 해제 여부만 추가하고 원문·PCM은 저장하지 않는다. 실측에서는 오프라인 voice 선택·완료 콜백·해제를 확인했으며 물리 스피커 음질·가청성 평가는 하지 않았다.


`0.3.0-probe`의 스피커 재생 시험에서는 두 마이크 경로가 `NO_MATCH(7)`였고 진행 중 이탈 취소·해제를 확인했다. `0.4.0-probe`의 무음 파일 시험에서는 처음 일반 최종 콜백만 사용했을 때 결과가 없었으나, 위 분절 계약 적용 뒤 고정 문장 일치를 두 번 확인했다. 같은 길이의 무음 입력은 `NO_MATCH(7)`, 즉시 HOME은 `USER_CANCELED`였으며 그 뒤 재실행도 성공했다. 새 앱 마이크 사용은 관측되지 않았다. 당시 반환 신뢰도는 `0.0`이었고 이 결과는 Android 시스템 인식기 기준이다. v47 Moonshine은 신뢰도 `null`이며, 실제 발음·마이크·주변 소음·네트워크 차단·연속 문장 등은 여전히 별도 검증 항목이다.

### 과거 외부 PCM 인계 검토와 신뢰도 원칙(v0.3~v46, 은퇴)

v47~v49는 시스템 STT와 `EXTRA_AUDIO_SOURCE`를 쓰지 않고 앱이 소유한 Moonshine에 PCM을 넘겼다. v0.50은 다시 앱이 캡처한 PCM을 `EXTRA_AUDIO_SOURCE` 파이프(segmented session)로 Android 온디바이스 인식기에 넘기므로, 아래 인계 위험은 현재 경로에도 적용된다. 아래 본문은 v46까지의 검토 기록이다.

호출어 끝과 STT 시작 사이의 잘림을 줄이려면 동일 접근 세션 안에서만 짧은 RAM 내 PCM 버퍼를 인계하는 방식을 검토했다. [EXTRA_AUDIO_SOURCE 공식 계약](https://developer.android.com/reference/android/speech/RecognizerIntent#EXTRA_AUDIO_SOURCE)에 따르면 이 옵션이 없거나 인식기가 지원하지 않으면 **인식기가 자체 마이크를 연다**. 플래그를 넣었다는 사실이나 언어 지원 조회 성공만으로 기존 `AudioRecord`를 소비한다고 보장할 수 없다.

고정 합성 파일의 외부 PCM 인식은 당시 실측했지만, 호출어와 연결한 캡처 스트림의 첫 음절 보존·단일 오디오 소유권까지 입증한 것은 아니다. 이 조건을 확인하기 전에는 접근 마이크와 시스템 STT를 병렬로 실행하지 않는다. 원거리 버퍼 수집은 금지다. 인계가 불가능하면 사용자가 두 번 말해야 하는 흐름으로 합격 처리하지 않고 동일 스트림을 처리할 온디바이스 대안을 검토한다. v47~v49의 패키지 Moonshine 경로가 그 대안이었으나 v0.50에서 제거했으며, 어느 경로도 동일 PCM을 외부 서비스로 보내지 않는다.

당시 시스템 인식기의 `CONFIDENCE_SCORES`는 선택 사항이며 `-1`은 미제공 값이었다. 점수가 없거나 낮은 결과에 임의의 높은 신뢰도를 부여하지 않는다. v0.50은 사용자 결정에 따라 0.0·−1·null·비유한 점수를 "점수 미제공"으로 기록하고 신뢰도 게이트를 생략하되, n-best 후보의 정확 문장 일치와 나머지 안전 게이트는 그대로 요구한다. 실제 점수가 오면 0.85 이상이어야 한다. 호출어 감지는 발화자 인증이 아니고 지원 메타데이터는 명령 실행 권한이 아니다.

## 차량 게이트웨이 경계

일반 음성 진단은 차량 미전송 `DryRunVehicleGateway`이며 제품 제어에 연결하지 않는다. 별도 승인 `FrunkVoiceProbe`의 수동 경로와 제품 `ProductVoiceController`의 연결 경로는 기존 `FrunkVoicePolicy`·차량 프로토콜·fresh P·단발 명령 경계를 공유한다. 제품은 오디오 정리 후 기존 GATT를 그대로 사용하고 새 DRIVE→ACTION→BODY를 수행한다. 지난 P·SDK 접수·ACK·BODY OPEN·물리 개방은 별개다.

과거 앱 키 인증·상태 조회·감지 관측은 해당 버전 근거로 보존한다. v76 연결 음성 구현을 실차 개방 검증으로 승격하지 않는다. 만료·취소·중복·대상·권한·live 연결·P 신선도·오디오 실제 정리를 실행 진입점과 SDK 직전에도 검사하며 결과 불명 명령은 재전송하지 않는다. 검증 결과는 [단일 정본](Device-Validation.md#현재-소스설치검증-상태)을 따른다.

[공식 BLE 프로토콜](https://github.com/teslamotors/vehicle-command/blob/main/pkg/protocol/protocol.md)과 [CLI `frunk-open`](https://github.com/teslamotors/vehicle-command/blob/main/cmd/tesla-control/commands.go)은 차량 키 인증이 필요한 BLE 명령 경로를 지원하며 Fleet OAuth를 필수로 두지 않는다. 이것은 공식 SDK 지원이지 우리 앱 구현·실차 성공의 증거가 아니다. 로컬 등록 키는 Driver/android_device이며 Fleet Manager의 BLE 제한과 혼동하지 않는다.

Fleet 서버는 인터넷 기능의 필요성·인증 모델·비용·키/토큰 보관 경계를 확인하고 사용자가 승인한 경우에만 검토한다. 이 선택 분기에 한해 Node.js+TypeScript와 공식 Go `vehicle-command` 서명 프록시 재사용을 검토하며 로컬 AndroidKeyStore 개인키는 추출하지 않는다. [Fleet 자체키·도메인·`_ak` 온보딩](https://developer.tesla.com/docs/fleet-api/virtual-keys/developer-guide)은 BLE 필수 단계나 공식 앱 폰키 개인키 전달 절차가 아니다. Fleet을 선택해도 신선한 `P`·별도 실차 승인·동일한 안전 게이트를 약화하지 않는다.

### 과거 UWB 검증 한계

다음 문단은 v54~v61 당시의 구현·실측 한계 기록이다. v76에는 UWB 실행/전용 권한이 없으며 아래 클래스/측정을 현행 기능이나 최신 검증 수치로 읽지 않는다.

UWB는 v54 수동 OOB/RAW 진단과 v55+ 자동 제품 서비스로 구현했지만 실차 거리·각도 수신은 아직0이다. [Android UWB 공식 문서](https://developer.android.com/develop/connectivity/uwb)의 OOB 교환 구현·세션 열림·키 인증·capability 응답·GATT 연결 관측은 실제 유효 거리나 차량 수락을 대체하지 않는다. v60의 연결/원 관측 수정 뒤 실차1회는 키 인증·CCCD·RX까지 진행했지만 RF 전 로컬 `UNSUPPORTED_ENDPOINT`로 종료됐다. v61의 식별자 계약 정정은 위 별도 절을 따르며 설치·테스트·실차 효과는 미확인이다.

### 현재 진단과 실제 결과 구분

실제 게이트웨이와 독립된 mock/dry-run 계약은 미전송·거절·요청 승인·관측된 완료·`UNKNOWN`을 구분해야 한다. dry-run 안내는 “실제 차량 명령은 보내지 않았습니다”로 실제 성공과 구분한다. 실제 연동 실패 때 mock 성공으로 조용히 전환하지 않는다. 상세 권한·서명·비용은 [Tesla 연동](Tesla-Integration.md)을 따른다.
