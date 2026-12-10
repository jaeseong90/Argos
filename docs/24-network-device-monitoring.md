# Argos 네트워크 장비 모니터링(NDM, SNMP) 설계

상태: **초안 v0.1 (NDM 설계, 2026-12-08)**. 상위 구조는 `docs/20-integrated-monitoring-architecture.md`, 결정은 `docs/adr/0011-integrated-monitoring.md`의 C-307(PM 확정 전 초안)이다. 조사 원본은 PM 작업 기록 `ndm-research.md`(출처 링크 포함)이며, 이 문서는 그 결론을 Argos 결정으로 옮긴 것이다. 상용 제품 문서의 문구는 옮기지 않았고 출처는 맨 끝 "출처" 절에 URL로만 남긴다.

## 0. 범위와 기준

- 대상: SNMP로 읽을 수 있는 네트워크·인프라 장비.
  - 스위치, 라우터, 방화벽, 로드 밸런서, 무선 컨트롤러
  - 서버 관리 보드(BMC), NAS, UPS, 프린터
- 방식: 에이전트 없이 서버 내장 통합 실행기(C-287)가 장비마다 SNMP로 폴링하고, 선택하면 트랩을 받는다.
- 기준(C-294와 같은 기준):
  - Datadog NDM의 같은 기능만큼 자세하고 안정적이어야 한다.
  - 국내 NMS 운영 관행(짧은 주기 트래픽 그래프, 중복 이벤트 억제, 트랩 연동)을 함께 맞춘다.
  - 1장 패리티 표의 "v1" 항목을 다 채워야 출시한다.
- 원칙:

| # | 원칙 | 이 문서에서 지키는 곳 |
|---|---|---|
| 1 | 읽기 전용. SET을 만드는 코드 경로가 없다 | 2.4, 13 SEC-121 |
| 2 | 운영자가 넣은 주소·대역에만 패킷을 보낸다 | 3.3, 7, 13 SEC-122 |
| 3 | 장비를 해치지 않는다. 장비당 요청 상한, 큰 테이블은 기본 수집 제외 | 5.3, 5.4 |
| 4 | 커뮤니티 문자열·v3 비밀번호는 마스터 키 봉투로 저장하고 로그에 남기지 않는다 | 3.3, 13 SEC-120 |
| 5 | 숫자 OID만 쓴다. 벤더 MIB 원문은 동봉하지 않는다(PM 결정) | 4.4 |
| 6 | 알림은 상태 변화 기반이다. 처음부터 꺼져 있던 포트로 알림이 쏟아지지 않는다 | 6.5, 10 |
| 7 | 조용히 잃지 않는다. 버린 지표·트랩은 세고, 수집 상태 화면에 사유를 보인다 | 5.4, 8.3, 9.2 |

- 하지 않는 것(v1):
  - SET, 장비 설정 변경, 설정 백업·비교(NCM)
  - NetFlow·sFlow·IPFIX, syslog 수신(로그 관리 `docs/23`과 묶어 v1.x)
  - Network Path, 지도(Geomap). 토폴로지 지도와 전산실 보기는 `docs/25`(C-322)로 v1에 당겼다
  - SNMP v1 폴링(트랩 수신은 v1도 받는다)
  - MIB 파일 업로드·컴파일, 임의 OID walk 도구
  - IPv6 대역 스윕(IPv6 장비 개별 등록은 된다)
  - 호스트 이름으로 장비 등록(v1은 IP 주소만, 18장 미결 AS-6)

## 1. 패리티 표

"국내 NMS·JENNIFER 관행" 열은 조사 기록(`jennifer-research.md` §8~10)의 일반적 특성만 적는다. JENNIFER는 NMS 기능이 없고, 알림을 SNMP 트랩으로 상위 관제(EMS)에 보내는 연동이 관행이다.

| 기능 | Datadog NDM | 국내 NMS·JENNIFER 관행 | Argos v1 | v1.x로 미룸 |
|---|---|---|---|---|
| 장비 등록 | 설정 파일에 IP, 에이전트 재시작 | 화면에서 등록, 일괄 등록 | 화면 단건 + CSV 일괄(≤ 500행, 미리보기), API | 호스트 이름 등록 |
| 자동 발견 | 서브넷 지정, 워커 수만 조절 | 대역 스캔 + 수동 확인 | 관리자 대역만, 크기·속도 상한, 기본 꺼짐(7장) | LLDP 이웃 자동 추가 |
| SNMP 버전 | v1·v2c·v3 | v1·v2c 중심, v3 증가 | 폴링 v2c·v3, 트랩 v1·v2c·v3·inform | v1 폴링 |
| v3 암호 | SHA-2, AES-192/256 두 키 확장 | 장비별 상이 | SHA-224~512, AES-128, AES-192/256 Blumenthal·Cisco를 다른 이름으로(3.2) | — |
| 장비 프로필 | sysObjectID 매칭 YAML, 기본 프로필 다수 | 벤더별 템플릿 | 자체 YAML, 숫자 OID, 표준 12 + 벤더 19(4.3) | GUI 편집기, walk 도구 |
| 인터페이스 대역폭·사용률 | 64비트 카운터, ifHighSpeed | 짧은 주기 bps·pps 그래프 | 64비트 우선, 32비트 보정 규칙, 주기 15~300초(6.3) | 5초 주기 |
| 오류·폐기 | 수·비율 | 수 | 수·비율(방향별) | — |
| 인터페이스 상태 | admin·oper 조합 | 상태 + 변경 이벤트 | admin×oper 상태 표, 변화 기반 링크 다운, 플랩, 속도 저하(6.4~6.5) | — |
| CPU·메모리·온도·팬·전원 | 프로필별 | 벤더별 | 정규화한 이름·상태 값(6.6) | — |
| 도달성 | SNMP 응답 + 선택 ping | ping 기본 | SNMP + ping(ICMP 또는 TCP) 분리 판정(6.7) | — |
| BGP·HA·VPN | 일부 프로필 | 벤더별 | BGP 피어 상태, HA 역할·전환, 방화벽 세션 | VPN 터널 표, OSPF |
| 트랩 수신 | 에이전트 리스너, 트랩 해석 | 트랩 수신·중복 억제 | 리스너 9162, 남용 방어, 장비 매칭, 60초 중복 묶음(8장) | WebSocket 실시간 푸시 |
| 트랩 송신(알림 채널) | 해당 없음 | JENNIFER: EMS로 트랩 송신이 관행 | 별도 설계(알림 채널 SNMP 트랩)가 같은 라이브러리를 쓴다(15장) | — |
| syslog | 수신 | 수신 | v1 없음 | 로그 관리와 묶음 |
| 토폴로지 | LLDP·CDP 지도 | LLDP 자동 지도 | 이웃 표 수집·장비 상세 이웃 탭, 의존 관계 억제 | 지도 화면 |
| 알림 | 권장 모니터 | 임계·중복 억제·SMS | 템플릿 17종, 히스테리시스, 의존 억제(10장) | 회선 사용률 보고서 |
| 가용률 | 대시보드 | 월간 보고서 | 24시간·7일·30일 % 표시 | 보고서 내보내기 |
| 수집 상태 | 기본 상태 | 수집 실패 표시 | 항목별 상태·사유·힌트·소요·요청 수(12.2) | — |
| NetFlow·NCM·Network Path·Geomap | 있음 | 일부 | 없음 | 검토 |

## 2. 실행 위치와 구조

### 2.1 실행 위치

| 대안 | 판단 | 이유 |
|---|---|---|
| **서버 내장 통합 실행기에 SNMP 형식 추가** | **채택** | 설치 하나, 비밀은 기존 `SecretField`, 엔터티·메트릭·알림 그대로. ADR-0011 C-287의 기본 경로 |
| 별도 수집기 프로세스(원격 사이트용) | v1.x | 망 분리 구간·지점 장비에 필요. 장비 `namespace`를 이때 수집기 단위로 쓴다 |
| 호스트 에이전트에 OTel snmpreceiver 동봉 | 기각 | Argos 에이전트는 앱 JVM 안에서 돈다. 장비 폴링은 앱 부하·보안 경계에 맞지 않는다 |
| 외부 snmp_exporter 동봉 | 기각 | Go 바이너리 별도 배포, 설정과 비밀 저장이 이원화된다 |

서버 노드는 지금처럼 하나가 실행기를 돌린다고 가정한다(18장 AS-1).

### 2.2 SPI

기존 `CollectionItem`은 SQL 세션과 DB 대상 정보에 묶여 있다. SNMP는 형제 패키지 `io.argos.server.integrations.spi.snmp`를 둔다. SNMP4J 형식은 SPI에 드러내지 않는다.

| 형식 | 역할 |
|---|---|
| `SnmpItem` | 수집 항목. `id()`(`[a-z][a-z0-9_]{0,31}`), `defaultInterval`·`minimumInterval`, `optional`, `check(SnmpSession, DeviceInfo)` → `Capability`, `collect(SnmpContext)` → `ItemResult` |
| `SnmpContext` | `device()`, `session()`, `metrics()`(기존 `MetricSink`), `ndm()`(`NdmSink`), `clock`, `deadline`, `budget` |
| `SnmpSession` | `get(List<Oid>)`, `getNext`, `walk(Oid root, limit)`, `bulkTable(columns, limit)`. SET 메서드 없음 |
| `DeviceInfo` | 장비 엔터티 id, identity, 주소·포트, 버전, sysObjectID, 선택된 프로필, 엔진 ID |
| `NdmSink` | 인벤토리·이웃·하드웨어 갱신(PG), 상태 이벤트(CH `ndm_event`) |
| `Oid`, `VarBind`, `SnmpValue` | 값 형식(정수·Counter32/64·Gauge32·TimeTicks·OctetString·IpAddress·OID·noSuchObject 등) |
| `DeviceDirectory` | 트랩 매칭용 조회(엔진 ID·주소 → 장비). TRAP 갈래가 쓴다 |

`ItemResult`·`ItemStatus`·`Capability`·`MetricSink`·`Reasons` 형식은 그대로 재사용한다.

### 2.3 SnmpRunner

| 항목 | 값 | 비고 |
|---|---|---|
| 스레드 | 플랫폼 스레드 풀, 기본 32, 최대 128(`argos.ndm.workers`) | SNMP4J 동기 대기는 내부 `synchronized` 대기라 Java 21 가상 스레드를 캐리어에 고정한다. 가상 스레드는 측정 뒤 v1.x |
| 장비당 동시성 | 미해결 PDU 1개 | 장비 CPU 보호 |
| 장비당 요청률 | ≤ 20 요청/초 | 토큰 버킷(기존 `TokenBucket`) |
| 일정 | 장비마다 위상(장비 id 해시 mod 주기)을 두어 몰림을 막는다 | 저장 시각은 주기 격자(5.2) |
| 대상 다시 읽기 | 60초 | `IntegrationRunner`와 같음 |
| 실패 백오프 | 5초 → 5분, 지터 | 기존 `Backoff` |
| 능력 점검 | 1시간마다, 프로필 재선택 때 | 항목별 `Capability` |
| 상태 게이지 | `argos_integration_status{item}`, 엔터티 = network_device | 값 0 OK·1 WARNING·2 CRITICAL·3 UNKNOWN |

### 2.4 SNMP4J 사용 경계

- `org.snmp4j`는 어댑터 패키지 `io.argos.server.ndm.snmp4j`(하위 패키지 포함)에서만 import한다(ArchUnit, T-SEC-116). 트랩 수신(`…snmp4j.trap`)과 알림 채널의 트랩 송신(다른 설계)도 이 패키지 아래에 어댑터 클래스를 둔다.
- 어댑터는 `PDU.SET`을 만들지 않는다. `Snmp.set`·`PDU.SET` 상수 참조가 0개인지 ArchUnit으로 검사한다.
- 전송: 폴링용 공유 UDP 소켓 1~4개(`DefaultUdpTransportMapping`), 수신 버퍼 4 MiB 요청. 요청 id로 장비 응답을 구분한다.
- 트랩 수신은 별도 `Snmp` 인스턴스와 별도 USM을 쓴다(8장).
- SNMP4J 내부 로그는 자체 로거 어댑터로 받고 WARN 이상만 남긴다. 메시지에서 OctetString 값·커뮤니티·키 형태 문자열을 지운다.

## 3. SNMP 버전과 자격 증명

### 3.1 버전

| 버전 | 폴링 | 트랩 | 비고 |
|---|---|---|---|
| v1 | 안 함(v1.x) | 받음 | v1 트랩은 RFC 3584 규칙으로 v2 트랩 OID로 바꿔 저장(8.5) |
| v2c | 함 | 받음 | 커뮤니티만으로 인증. 설정 화면에 보안 경고 |
| v3 | 함 | 받음 + inform | authPriv 기본 |

### 3.2 v3 보안 수준과 프로토콜

| 보안 수준 | 허용 | 비고 |
|---|---|---|
| authPriv | 기본 | — |
| authNoPriv | 허용 + 경고 | 수집 상태에 `v3_no_privacy` 힌트 |
| noAuthNoPriv | 지원 안 함 | 저장 요청은 400 `invalid_request`(docs/14와 같음) |

| 설정 이름 | 의미 | SNMP4J 클래스 | snmpsim 이름(시험) | 기본 |
|---|---|---|---|---|
| `md5` | HMAC-MD5-96 | `AuthMD5` | MD5 | 경고 |
| `sha1` | HMAC-SHA-96 | `AuthSHA` | SHA | 경고 |
| `sha224` | HMAC-SHA-224 | `AuthHMAC128SHA224` | SHA224 | — |
| `sha256` | HMAC-SHA-256 | `AuthHMAC192SHA256` | SHA256 | **기본** |
| `sha384` | HMAC-SHA-384 | `AuthHMAC256SHA384` | SHA384 | — |
| `sha512` | HMAC-SHA-512 | `AuthHMAC384SHA512` | SHA512 | — |
| `des` | DES-CBC | `PrivDES` | DES | 경고(낡음) |
| `aes128` | AES-128-CFB(RFC 3826) | `PrivAES128` | AES | **기본** |
| `aes192-blumenthal` | AES-192, Blumenthal 키 확장 | `PrivAES192` | AES192BLMT | — |
| `aes256-blumenthal` | AES-256, Blumenthal 키 확장 | `PrivAES256` | AES256BLMT | — |
| `aes192-cisco` | AES-192, Reeder(Cisco) 키 확장 | `nonstandard.PrivAES192With3DESKeyExtension` | AES192 | — |
| `aes256-cisco` | AES-256, Reeder(Cisco) 키 확장 | `nonstandard.PrivAES256With3DESKeyExtension` | AES256 | — |

- 3DES와 확장 방식이 없는 `aes192`·`aes256` 이름은 받지 않는다. 장비마다 키 확장이 달라서, 이름만 보고 고르면 상호운용이 깨진다.
- 프로토콜을 비워 둘 수 없다. 미지정 시 MD5/DES로 떨어지는 동작을 따라 하지 않는다.
- 연결 시험(3.5)에서 `aes192/256-*` 복호화 오류가 나면, 다른 키 확장으로 한 번 더 시도하고 맞는 이름을 제안한다. 자동으로 바꿔 저장하지는 않는다.

### 3.3 자격 증명 모델

자격 증명은 장비와 따로 저장한다(PG `ndm_credentials`, V034). 장비 여러 대가 하나를 공유한다.

| 필드 | 내용 |
|---|---|
| `name` | 표시 이름(≤ 64자) |
| `version` | `v2c` 또는 `v3` |
| `usage` | `poll`, `trap`, 또는 둘 다 |
| `community_enc` | v2c 커뮤니티. `SecretField` 용도 `NDM_COMMUNITY` |
| `v3_user` | v3 사용자 이름(평문, ≤ 32자) |
| `auth_protocol`·`auth_key_enc` | 용도 `NDM_AUTH_KEY` |
| `priv_protocol`·`priv_key_enc` | 용도 `NDM_PRIV_KEY` |
| `context_name` | v3 컨텍스트(선택) |
| `scope_cidrs` | **필수**. 이 자격 증명을 보낼 수 있는 주소 대역(≤ 32개) |
| `priority` | 자동 선택 순서 |

- 비밀 열은 마스터 키 봉투(AAD `ndm_credentials:<열>:<id>`)로 저장한다. `secrets rekey`·`secrets verify`가 이 열을 함께 처리한다.
- API는 쓰기 전용이다. GET은 `set: true`만 보인다(SEC-100과 같은 형태).
- 장비 주소가 `scope_cidrs` 밖이면 그 자격 증명을 보내지 않는다. 사유 `credential_out_of_scope`.
- `scope_cidrs`를 넓히려면 비밀값을 다시 입력해야 한다. 좁히는 것은 바로 된다.
- 장비는 `credential_id`를 고정하거나 비워 둔다. 비우면 범위가 맞는 자격 증명을 `priority` 순서로 최대 5개까지 시도하고, 맞는 것을 기억한다.
- 복호화 실패(키 없음·형식 오류)는 409 `secret_unavailable`이고, 그 장비 수집 상태는 CRITICAL `secret_unavailable`이다.

### 3.4 USM 처리

| 항목 | 규칙 |
|---|---|
| 엔진 ID 발견 | 처음 연결 때 발견 요청(보고 PDU)으로 장비 엔진 ID를 얻고 장비 행에 저장 |
| 키 현지화 | 비밀번호에서 만든 키(Ku)는 자격 증명당 한 번 계산하고, 엔진 ID별 현지화 키만 메모리에 둔다. 원 비밀번호는 복호화 직후 버린다 |
| 같은 사용자 이름 | 장비마다 비밀번호가 달라도 (엔진 ID, 사용자) 쌍으로 구분 |
| 시간 창 | `notInTimeWindow` 보고를 받으면 boots·time을 갱신하고 한 번 재시도 |
| engineBoots 증가 | 재부팅으로 보고 증가분 기준선을 다시 잡는다(6.3) |
| 엔진 ID 바뀜 | 장비 교체로 보고 이벤트 `engine_id_changed`, 인벤토리 다시 읽기 |

### 3.5 연결 시험

관리자가 장비를 저장하기 전 `POST /api/v1/admin/network/devices/test`로 시험한다.

- 순서: 주소 검증(13 SEC-122) → 범위 확인 → v3 엔진 ID 발견 → sysObjectID·sysName·sysDescr·sysUpTime GET → 프로필 선택 → 프로필 OID 표본 GET.
- 결과: 단계별 성공·실패, 사유 코드, 응답 시간, 선택된 프로필, 누락 OID 수.
- 사용자당 분당 10회, 감사 기록.

### 3.6 사유 코드

| 코드 | 뜻 | 힌트 예 |
|---|---|---|
| `timeout` | 재시도 후에도 응답 없음 | 장비 ACL에 서버(또는 Docker 호스트) 주소가 있는지 |
| `usm_unknown_user` | 장비에 그 v3 사용자가 없음 | — |
| `usm_wrong_digest` | 인증 비밀번호·프로토콜 불일치 | — |
| `usm_decryption_error` | 암호 비밀번호·프로토콜·키 확장 불일치 | `aes256-cisco`로 시도해 보라 |
| `usm_not_in_time_window` | 재동기 실패 | 장비 시계·engineBoots 확인 |
| `usm_unsupported_security_level` | 장비가 그 보안 수준을 거부 | — |
| `credential_out_of_scope` | 주소가 자격 증명 범위 밖 | — |
| `secret_unavailable` | 비밀 복호화 불가 | 마스터 키 확인 |
| `no_such_object` | 프로필 OID가 장비에 없음(항목별) | 프로필·장비 설정 |
| `too_big` | 응답이 너무 큼(배치를 줄였는데도) | — |
| `poll_budget_exceeded` | 주기 안에 못 끝냄 | 주기를 늘리거나 인터페이스를 줄이라 |
| `series_cap` | 시리즈 상한으로 지표를 버림 | 9.2 |
| `icmp_unavailable` | ICMP 소켓을 열 수 없음 | 6.7 |
| `address_blocked` | 금지 주소(루프백·브로드캐스트 등) | — |

## 4. 장비 프로필

### 4.1 형식

자체 YAML 형식이다. Datadog 프로필을 복사하거나 변환하지 않는다. 예(표준 MIB만 사용):

```yaml
# SPDX-License-Identifier: Apache-2.0
profile: host-resources
version: 1
extends: [base]
match:
  sys_object_id: ["1.3.6.1.4.1.8072.3.2.*"]   # 비우면 extends 전용 프로필
device:
  vendor: net-snmp
  type: server        # router|switch|firewall|load_balancer|wireless|server|storage|ups|printer|other
metadata:
  os_version:
    oid: 1.3.6.1.2.1.1.1.0
    extract: 'Linux \S+ (\S+)'
metrics:
  - name: snmp_cpu_utilization_percent
    source: "HOST-RESOURCES-MIB::hrProcessorLoad"   # 출처 표기만
    ref: https://www.rfc-editor.org/rfc/rfc2790.html
    table: 1.3.6.1.2.1.25.3.3
    column: 1.3.6.1.2.1.25.3.3.1.2
    kind: gauge
    unit: percent
    labels:
      cpu:
        index: true
  - name: snmp_temperature_status
    source: "ENTITY-SENSOR-MIB::entPhySensorOperStatus"
    ref: https://www.rfc-editor.org/rfc/rfc3433.html
    table: 1.3.6.1.2.1.99.1.1
    column: 1.3.6.1.2.1.99.1.1.1.5
    filter: { column: 1.3.6.1.2.1.99.1.1.1.1, equals: 8 }   # celsius
    kind: gauge
    status_map: { 1: ok, 2: unknown, 3: critical }
    labels:
      sensor:
        lookup: { column: 1.3.6.1.2.1.47.1.1.1.1.7 }        # entPhysicalName, 같은 색인
```

계약(2026-12-08 NDM-CORE 확정, PROFILES가 데이터를, CORE가 엔진을 쓴다). 모르는 키는 오류다(그 파일만 건너뜀, 4.5). 문자열은 UTF-8, 정규식은 Java 문법(≤ 256자, 입력 ≤ 1 KiB에만 적용).

| 필드 | 형식 | 규칙 |
|---|---|---|
| `profile` | 문자열, 필수 | `[a-z0-9-]{1,64}`. 파일 안 프로필 1개 |
| `version` | 정수, 필수 | ≥ 1 |
| `description` | 문자열 | ≤ 256자 |
| `extends` | 이름 목록 | ≤ 8개, 깊이 ≤ 4, 순환 금지. 부모의 `metadata`·`metrics`를 물려받고, 같은 `name` + 같은 라벨 키 집합 + 같은 상수 라벨 값(`labels.<키>.value`)의 지표와 같은 `metadata` 키는 자식이 덮어쓴다(덮어쓰기 키, PROFILES R7). 상수 값이 다르면 한 프로필 안에 함께 둘 수 있다(`{fan=system}`·`{fan=cpu}`). 부모의 열·색인 라벨 지표를 자식이 대신하려면 라벨도 열·색인으로 적는다(예: `ucd`의 `pool`은 `index` + `map`) |
| `match.sys_object_id` | OID 패턴 목록 | 1~100개. 숫자 OID(그 값과 같을 때) 또는 끝이 `.*`인 접두(그 아래 OID일 때). 없으면 추상 프로필(`extends` 전용, 매칭 안 함) |
| `match.sys_descr_contains` | 문자열 목록 | 선택. 대소문자 무시 부분 문자열, 하나라도 맞으면 참. 있으면 sysObjectID 패턴과 **둘 다** 맞아야 한다 |
| `device.vendor` | 문자열 | `[a-z0-9-]{1,64}`. 없으면 PEN 표(`ndm/vendors.yaml`) |
| `device.type` | 열거 | `router`·`switch`·`firewall`·`load_balancer`·`wireless`·`server`·`storage`·`ups`·`printer`·`other` |
| `metadata.<키>` | 객체 | 키는 `vendor`·`model`·`os_name`·`os_version`·`serial`만. `oid`(스칼라, 인스턴스 `.0` 포함) 또는 `value`(상수) 중 하나 + 선택 `extract`(첫 그룹) + 선택 `map`(원값 문자열 → 결과 문자열) |
| `metrics[]` | 목록 | 프로필(상속 포함)당 ≤ 500. 장비 엔터티 지표만. 인터페이스 지표(6.2·6.3)·LLDP/CDP 이웃(5.1 `snmp_topology`)·IP 주소(트랩 매칭)는 엔진 내장 코드가 고정 OID로 읽는다(`if-mib`·`lldp`·`cdp`·`ip-mib` 프로필은 지표 없이 표시·출처용으로 둘 수 있다) |
| `metrics[].name` | 문자열, 필수 | `snmp_[a-z0-9_]{1,120}`. 6.6의 표준 이름 또는 `snmp_<vendor>_<name>` |
| `metrics[].source` | 문자열, 필수 | MIB 객체 이름(`MIB::object`). **출처 표기 전용**, 엔진은 읽지 않는다 |
| `metrics[].ref` | URL | 선택. 공개 참조(https) |
| `metrics[].scalar` | OID | 스칼라 인스턴스 OID(`.0` 포함). `table`·`column`과 함께 쓰지 않는다 |
| `metrics[].table`·`column` | OID | 테이블 OID와 값 열 OID. `column`은 `table`로 시작해야 한다. 행 색인 = 열 OID 뒤 부분 |
| `metrics[].kind` | 열거, 필수 | `gauge` 또는 `counter`(증가분, 6.1. 감소·재부팅이면 그 회차를 버린다) |
| `metrics[].unit` | 문자열 | ≤ 32자(`percent`·`bytes`·`celsius`·`seconds`·`rpm`·`watts`·`volts`·`amperes`·`dbm`·`1` 등) |
| `metrics[].scale`·`offset` | 수 | 값 = 원값 × `scale` + `offset`(기본 1, 0). `invert_percent`는 `scale: -1, offset: 100`과 같다 |
| `metrics[].scale_column` | OID | 같은 색인의 다른 열 값을 곱한다(예: hrStorageUsed × hrStorageAllocationUnits) |
| `metrics[].filter` | 객체 | `column`(같은 색인 열 OID) + `equals`(값 하나) 또는 `in`(목록) 또는 `not_in`(목록). 값은 정수 또는 문자열(원값 텍스트와 비교). 맞는 행만 쓴다 |
| `metrics[].status_map` | 맵 | 원값 → `ok`·`warning`·`critical`·`unknown`·`absent`. 쓰는 값은 0~3(6.1). `absent`·맵에 없는 원값은 쓰지 않는다(전에 있던 부품이 `absent`가 되면 1, 6.1) |
| `metrics[].value_map` | 맵 | 원값 → 수(예: `{5: 1, default: 0}`). `default` 키는 나머지. `status_map`과 함께 쓰지 않는다 |
| `metrics[].transform` | 열거 | 엔진 내장 변환만: `entity_sensor`(ENTITY-SENSOR-MIB 행의 단위 형식·배율(10^n)·정밀도 열을 적용, `table`은 entPhySensorTable), `percent_of`(아래), `difference`(아래), `change_count`(이전 회차 값과 다르면 1, `kind: counter`), `down_after_up`(아래) |
| `metrics[].percent_of` | 객체 | `transform: percent_of`일 때: `total`·`used`·`free`(열 OID) 중 **정확히 둘**(PROFILES R1). 값 = used/total×100, (total−free)/total×100 또는 used/(used+free)×100(사용·여유만 있는 Cisco 메모리 풀). 분모가 0이면 쓰지 않는다 |
| `metrics[].difference` | 객체 | `transform: difference`일 때: `minuend`·`subtrahend`(같은 색인 열 OID). 값 = (a − b) × scale |
| `metrics[].down_after_up` | 객체 | `transform: down_after_up`일 때: `up`(원값 목록, 예 BGP established `[6]`) + 선택 `admin`(`column` + `equals`/`in`). 값 1 = admin 조건 참 AND 이 행이 전에 `up` 값이었음 AND 지금 아님(6.6 BGP) |
| `metrics[].labels.<키>` | 객체 | 키는 `[a-z_][a-z0-9_]{0,31}`, 예약 태그 금지, 지표당 ≤ 8. 값 출처 하나: `index: true`(행 색인 전체, 점 표기) 또는 `index_part`(복합 색인의 n번째 부분, 1부터) 또는 `column`(같은 색인 열) 또는 `lookup`(`column` = 다른 테이블 열 OID, 선택 `index_from` = 이 행의 열 OID로 그 값을 조회 색인으로 씀) 또는 `value`(상수). 선택 `extract`·`map`. 값 ≤ 256자, 비면 `""` 대신 색인 |

- 같은 장비에서 같은 지표의 시리즈(이름 + 라벨 값)가 둘 이상 생기면 나중 정의를 버리고 프로필 오류 화면에 남긴다.
- 원값이 noSuchObject·noSuchInstance면 그 지표는 그 회차에 쓰지 않는다(`no_such_object`, 항목 상태 WARNING은 지표 전부가 없을 때만).

### 4.2 매칭 규칙

1. 장비에 프로필을 고정했으면 그것을 쓴다.
2. `sys_object_id` 패턴이 맞는 프로필 중, 고정 접두 길이가 가장 긴 것.
3. 같으면 `sys_descr_contains`가 있는 쪽.
4. 같으면 사용자 프로필이 내장 프로필보다 우선.
5. 그래도 같으면 내장끼리는 빌드 시험 실패(T-SV-350), 사용자 프로필끼리는 이름순 첫째 + WARN + 프로필 화면 경고.
6. 맞는 것이 없으면 `generic`(base + if-mib + host-resources + entity + entity-sensor, OID가 없으면 조용히 건너뜀).

- 재선택: 인벤토리 항목(5.8)이 돌 때, sysObjectID가 바뀌었을 때, 프로필 다시 읽기 때.
- 벤더 이름: sysObjectID의 PEN(`1.3.6.1.4.1.<n>`)을 자체 표 `ndm/vendors.yaml`(IANA 등록부에서 고른 번호)로 바꾼다. 국내 벤더(파이오링크·안랩·시큐아이·엑스게이트·유비쿼스·다산·한드림 등)를 넣는다.

### 4.3 내장 프로필 목록

| 묶음 | 프로필 | 근거 표준·문서 |
|---|---|---|
| 표준 | `base`(SNMPv2-MIB 시스템 그룹, sysUpTime, snmpEngine) | RFC 3418, RFC 3411 |
| 표준 | `if-mib` | RFC 2863 |
| 표준 | `ip-mib`(인터페이스 IP 주소, 트랩 매칭용) | RFC 4293 |
| 표준 | `host-resources` | RFC 2790 |
| 표준 | `ucd`(UCD-SNMP 부하·메모리) | net-snmp UCD-SNMP-MIB |
| 표준 | `entity`, `entity-sensor` | RFC 6933, RFC 3433 |
| 표준 | `bgp4` | RFC 4273 |
| 표준 | `ups-mib` | RFC 1628 |
| 표준 | `lldp`, `cdp` | IEEE 802.1AB, CDP 공개 OID |
| 표준 | `generic` | 위 조합 |
| 벤더 | `cisco-ios`, `cisco-nxos`, `cisco-asa` | 공개 OID 참조(출처 절) |
| 벤더 | `juniper-junos`, `arista-eos` | 〃 |
| 벤더 | `hpe-aruba-os-switch`, `hpe-aos-cx`, `aruba-controller`, `hpe-comware` | 〃 |
| 벤더 | `fortinet-fortigate`, `paloalto-panos`, `checkpoint-gaia`, `f5-bigip` | 〃 |
| 벤더 | `dell-idrac`, `dell-os10`, `synology-dsm`, `apc-ups`, `printer`(RFC 3805), `dasan` | 〃 |

프로필마다 합성 녹화(16.2)와 적합성 시험이 있어야 목록에 들어간다.

구현(NDM-PROFILES, 2026-12-08). 파일은 `server/src/main/resources/ndm/profiles/<프로필>.yaml` 31개(평면), 머리에 SPDX와 `# Sources:` 출처 줄을 둔다.

| 프로필 | 매칭(`sys_object_id`, `sys_descr_contains`) | 장비 유형 | 주요 지표 |
|---|---|---|---|
| `base`, `if-mib`, `ip-mib`, `lldp`, `cdp` | 없음(추상) | — | 없음. 엔진 내장 항목이 고정 OID로 읽는다(표시·출처용) |
| `entity` | 없음 | — | 메타데이터 model·serial(섀시 행 entPhysicalIndex 1) |
| `entity-sensor` | 없음 | — | 온도·팬 rpm·전압·전류·전력·습도 값과 온도·팬 상태(`entity_sensor`, 라벨 = entPhysicalName) |
| `host-resources` | 없음 | — | CPU(hrProcessorLoad), 메모리·저장소(hrStorage, 할당 단위 곱), 프로세스 수 |
| `ucd` | `1.3.6.1.4.1.8072.3.2.*`(net-snmp) | server | host-resources + UCD 메모리(가용 기준, `pool` = real)·스왑·버퍼·캐시·부하 평균 |
| `bgp4` | 없음 | — | 피어 상태·`snmp_bgp_peer_down`(admin start + 전에 established)·established 시간·수신 UPDATE·원격 AS |
| `ups-mib` | upsMIB 자체, Phoenixtec(935)·Eaton xupsMIB(534.1) | ups | 배터리 사용·상태·충전·잔여 시간·출력 원천·부하·입력 전압·경보 수·배터리 온도 |
| `generic` | 없음(4.2 규칙 6) | — | base + if-mib + ip-mib + host-resources + entity + entity-sensor + lldp |
| `cisco-ios` | `1.3.6.1.4.1.9.*` | switch | CPU 1분·5초(라벨 = entPhysicalName), 메모리 풀 사용·여유·사용률, ENVMON 온도·팬·PSU, 광 dBm·전압, 모듈 |
| `cisco-nxos` | `1.3.6.1.4.1.9.12.3.1.3.*` + "NX-OS" | switch | CPU, 시스템 메모리 %, 센서(온도·상태·dBm·팬 rpm), FRU PSU·팬 트레이·모듈 |
| `cisco-asa` | `1.3.6.1.4.1.9.1.*` + "Adaptive Security Appliance" | firewall | CPU, 메모리 풀, 연결 수·최고치, 페일오버 역할·전환 |
| `juniper-junos` | `1.3.6.1.4.1.2636.*` | router | RE·FPC CPU·버퍼·온도(0 = 해당 없음 제외), 부품 상태, 적색·황색 경보, SRX SPU 세션·CPU·메모리 |
| `arista-eos` | `1.3.6.1.4.1.30065.*` | switch | host-resources + entity-sensor + BGP |
| `hpe-aruba-os-switch` | `1.3.6.1.4.1.11.2.3.7.11.*` | switch | CPU, 슬롯별 메모리, PSU·팬·온도 센서 상태 |
| `hpe-aos-cx` | `1.3.6.1.4.1.47196.*` | switch | 모듈별 CPU·메모리 %, PSU 전력·상태, 팬 rpm·상태, 온도(밀리도) |
| `aruba-controller` | `1.3.6.1.4.1.14823.*` | wireless | CPU·메모리 %, 프로세서별 부하, 팬·PSU 상태 |
| `hpe-comware` | `1.3.6.1.4.1.25506.*` | switch | 보드 CPU·메모리(entPhysicalClass module 거르기), 온도, PSU·팬·모듈 오류 상태 |
| `fortinet-fortigate` | `1.3.6.1.4.1.12356.101.1.*` | firewall | CPU(전체·코어), 메모리, 로그 디스크, 세션(IPv4·IPv6·NPU)·생성률, HA 모드·멤버 동기화, 하드웨어 센서 경보 |
| `paloalto-panos` | `1.3.6.1.4.1.25461.*` | firewall | host-resources(관리·데이터 평면 CPU) + 세션·최대·사용률·프로토콜별, HA 역할·전환, GlobalProtect 터널 |
| `checkpoint-gaia` | `1.3.6.1.4.1.2620.*` | firewall | CPU(전체·코어), 메모리, 연결·한도·최고치·생성률, ClusterXL 역할·전환·상태 코드, 온도·팬·PSU |
| `f5-bigip` | `1.3.6.1.4.1.3375.*` | load_balancer | 호스트·TMM CPU, TMM·호스트 메모리, 클라이언트·서버 연결, 섀시 온도·팬·PSU, 페일오버 역할·전환·동기화, 가상 서버 가용 |
| `dell-idrac` | `1.3.6.1.4.1.674.10892.5`(+ 하위) | server | 전체·저장소 상태, 온도·팬·PSU(값·상태), PSU 출력 W |
| `dell-os10` | `1.3.6.1.4.1.674.11000.5000.*` | switch | host-resources + 섀시·카드 온도, PSU·팬 트레이 상태 |
| `synology-dsm` | `1.3.6.1.4.1.8072.3.2.10`·`1.3.6.1.4.1.6574.*` + "synology" | storage | ucd + 시스템·전원·팬(system·cpu) 상태, 온도, 디스크 상태·건강·온도·수명, RAID 상태·용량·사용 |
| `apc-ups` | `1.3.6.1.4.1.318.*` | ups | 배터리 사용·충전·잔여 시간(TimeTicks)·부하·배터리 온도·교체 필요·입력 전압·전환 원인 |
| `printer` | HP 주변기기 `1.3.6.1.4.1.11.2.3.9.*`, 프린터 벤더 PEN 11개(IANA) | printer | 소모품 %, 인쇄 매수(counter), 프린터·장치 상태 |
| `dasan` | `1.3.6.1.4.1.6296.*` | switch | CPU 5초·1분·10분, 메모리 사용률 |

- 값 규약: `snmp_ha_role`은 1 active·2 standby(passive)·0 그 밖. `snmp_ha_failovers`는 역할 원값이 바뀐 횟수(`change_count`). `snmp_ha_sync_ok`·`snmp_lb_vs_available`·`snmp_ups_on_battery`는 0/1.
- 스칼라 묶음(UCD 메모리, FortiGate 시스템, F5 전역 통계·호스트 메모리, Check Point 메모리, Dasan)은 `table` + 열(`table.N`)로 적어 색인 `0` 한 행으로 읽는다(`percent_of`·`difference`를 쓰기 위해, CORE 확인 C1).
- 6.6 표 밖의 표준 MIB 지표(벤더 접두 없음): `snmp_bgp_peer_established_seconds`·`snmp_bgp_peer_updates_received`·`snmp_bgp_peer_remote_as`(RFC 4273), `snmp_ups_output_source`·`snmp_ups_battery_status`·`snmp_ups_seconds_on_battery`·`snmp_ups_alarms`(RFC 1628), `snmp_printer_pages`·`snmp_printer_status`·`snmp_printer_device_status`(RFC 3805·2790), `snmp_host_processes`(RFC 2790). 벤더 고유 지표는 `snmp_<cisco|juniper|fortinet|paloalto|checkpoint|f5|dell|synology|apc|aruba|dasan|netsnmp>_…`.
- 벤더 표 `ndm/vendors.yaml`: IANA PEN 109개(2026-12-07 등록부에서 번호·이름 확인, 연락처 없음). 국내: 다산(6296·28937·30533), 파이오링크 10188, 안랩 11563, 시큐아이 9560, 엑스게이트 37288, 유비쿼스 36141, 한드림넷 27837, 윈스 8103, 펜타시큐리티 9772, 넥스지 26976, 모니터랩 26224, 이글루시큐리티 15706, 하우리 10058, 신도리코 27278, EFM 12874, 다보링크 20140, 삼성SDS 20442, 텔레필드 30117, 우리넷 38803 등.
- 국내 보안 장비(파이오링크·안랩·시큐아이·엑스게이트 등)는 공개 MIB가 없어 전용 프로필이 없다. 벤더 표로 이름만 붙고 `generic`으로 수집한다(리눅스 기반이면 host-resources·IF-MIB 값). 전용 프로필은 사내 장비 walk 확인 뒤(사람 확인).

### 4.4 출처와 MIB 원문

- 저장소에 벤더 MIB 원문(`DEFINITIONS ::= BEGIN`)을 두지 않는다. 빌드 시험이 저장소 전체를 검사한다(T-SV-351).
- MIB 객체 이름은 `source` 필드와 문서의 출처 표기로만 쓴다.
- 개발 중 MIB 컴파일러(pysmi 등)로 OID를 확인할 수는 있다. 빌드·시험·배포 경로 밖이며, 쓰면 `docs/licenses/dev-only.md`에 기록한다.

### 4.5 적재와 검증

| 항목 | 값 |
|---|---|
| 내장 위치 | `server/src/main/resources/ndm/profiles/**/*.yaml` |
| 사용자 위치 | `argos.ndm.profile-dir`(기본 `/data/ndm/profiles`) |
| 상한 | 파일 ≤ 1 MiB, 파일 ≤ 500개, 프로필당 지표 정의 ≤ 500 |
| 검증 | 스키마, 숫자 OID, 이름 규칙, 정규식 길이·컴파일, `extends` 순환, 예약 태그 충돌 |
| 실패 | 그 파일만 건너뛰고 프로필 화면·`GET /network/profiles`에 오류, 나머지는 적용 |
| 다시 읽기 | 관리자 `POST /api/v1/admin/network/profiles/reload`, 감사 `NDM_PROFILE_RELOADED` |
| 상태 | 프로필별 출처(내장·사용자), 적용 장비 수, 오류, 덮어쓴 내장 프로필 |

## 5. 수집 항목과 폴링

### 5.1 수집 항목

| 항목 id | 기본 주기 | 최소 | 필수 | 내용 |
|---|---|---|---|---|
| `snmp_reachability` | 15초 | 10초 | 예 | sysUpTime·sysObjectID GET, 응답 시간. 타임아웃 2초, 재시도 1 |
| `ping` | 30초 | 10초 | 아니오 | ICMP 또는 TCP 연결(6.7) |
| `snmp_if_state` | 30초 | 15초 | 아니오 | ifAdminStatus·ifOperStatus·ifLastChange 열 |
| `snmp_interfaces` | 60초 | 15초 | 아니오 | 카운터·속도(6.3) |
| `snmp_health` | 60초 | 15초 | 아니오 | 프로필의 CPU·메모리·센서·BGP·HA 등 |
| `snmp_inventory` | 3600초 | 300초 | 예 | 시스템 그룹, 인터페이스 목록, entPhysical, IP 주소, 프로필 재선택 |
| `snmp_topology` | 900초 | 300초 | 아니오 | LLDP·CDP 이웃 |

- 허용 주기: {10(도달성·ping만), 15, 20, 30, 60, 120, 300, 900, 3600} 초. 60의 약수이거나 배수라 1분 롤업 격자와 맞는다.
- 주기는 장비별로 바꿀 수 있다. 핵심 장비는 인터페이스 15초가 가능하다(국내 NMS 관행 대응).
- Datadog 기본값과 다른 점:

| 항목 | Datadog | Argos | 이유 |
|---|---|---|---|
| 지표 주기 | 15초 하나 | 도달성 15초, 상태 30초, 카운터·건강 60초 | 시리즈·저장량과 장비 CPU. 감지 속도는 도달성·상태 주기와 트랩이 맡는다 |
| 타임아웃 | 2초 | 2초 | 같음 |
| 재시도 | 3 | 데이터 2, 도달성 1, 무응답 장비 0 | 무응답 장비가 워커를 오래 잡지 않게 |
| GET 배치 | 5 | 10(최대 60), 자동 축소 | GETBULK 위주라 GET 배치는 소수 |
| 발견 | 워커 수만 | pps·대역 크기 상한, 기본 꺼짐 | 원칙 2·3 |

### 5.2 시각

- 저장 `ts` = 수신 시각을 주기 격자로 내린 값(예: 60초 주기면 그 분의 0초).
- 증가분·비율 계산은 PDU마다의 단조 수신 시각(`System.nanoTime`)으로 한다. 장비 시각·sysUpTime은 재시작 판정에만 쓴다.
- 한 격자 칸에 두 번 수집되면(지연 뒤 따라잡기) 나중 값만 쓴다.

### 5.3 요청 모양

| 항목 | 기본 | 상한 | 규칙 |
|---|---|---|---|
| GETBULK max-repetitions | 10 | 25 | `tooBig`이면 절반으로, 장비별로 기억(24시간 뒤 한 단계 복구 시도) |
| GET 배치 | 10 OID | 60 | 데이터 항목만: `tooBig`이면 절반. 배치 > 1에서 2회 연속 타임아웃 + 단건 GET 성공이면 절반. 도달성 GET(`REACHABILITY`·`UNRESPONSIVE`)은 줄이지 않고 5.1의 재시도만 한다(줄이면 막 응답을 멈춘 장비의 다운 판정이 한 회차 늦어진다, ADR-0011 C-307 갈래 결정) |
| 폴링 1회 varbind | 10,000 | 50,000(하드) | 항목 회차 하나(세션 하나)에 센다. 인터페이스 항목(`snmp_inventory`·`snmp_if_state`·`snmp_interfaces`)은 감시 인터페이스 1,024 × 열 수가 10,000을 넘으므로 하드 상한을 쓴다. 넘으면 나머지를 버리고 WARNING `poll_varbind_cap`. 잘린 인벤토리는 읽지 못한 인터페이스·주소·하드웨어를 지우지 않는다: 저장된 인터페이스가 있으면 그대로 두고(사실 `interfaces_kept`), 없을 때만 읽은 것으로 채운다. 64비트 카운터 여부는 표보다 먼저 1 varbind로 확인한다 |
| 감시 인터페이스 | 1,024/장비 | 4,096(하드) | 넘으면 우선순위(중요 인터페이스 먼저, 6.5) 뒤 잘림 |
| 인터페이스 읽기 방식 | 감시 인터페이스 < 25% 이고 ≤ 100개면 색인별 GET, 아니면 열 walk | — | 큰 스위치에서 일부 포트만 볼 때 장비 부하 감소 |
| 기본 제외 테이블 | 라우팅·ARP·MAC 주소 테이블 | — | 장비 CPU를 크게 올린다(Cisco 문서) |

### 5.4 예산과 초과

- 항목 예산: 주기의 절반, 최대 30초.
- 넘으면 그 회차를 끝내고 WARNING `poll_budget_exceeded`. 다음 회차는 테이블 순서를 돌려 같은 테이블만 매번 잘리지 않게 한다.
- 3회 연속 넘으면 수집 상태에 "주기 늘리기" 힌트를 보인다. 자동으로 주기를 바꾸지는 않는다.

### 5.5 무응답 장비

- `snmp_reachability`가 2회 연속 실패하면 장비를 "무응답"으로 본다.
- 무응답 동안 다른 항목은 멈추고, 도달성만 재시도 0으로 계속 확인한다.
- 회복하면 인벤토리를 먼저 다시 읽고(재부팅 여부 확인) 나머지 항목을 재개한다.

### 5.6 인터페이스 선택과 식별

- 기본 제외: `softwareLoopback`(ifType 24), 이름이 `Null*`·`lo`인 것.
- 한 번도 up이 아니었고 관리상 down인 인터페이스: 상태만 PG 인벤토리에 두고 지표·엔터티를 만들지 않는다.
- 운영자 규칙(장비 또는 전역): ifType, ifName 정규식, ifAlias 정규식으로 포함·제외, 인터페이스별 덮어쓰기(감시 여부, 사용자 속도 in/out, 중요 표시, 지표 묶음).
- 지표 묶음: `core`(항상)와 `extended`(기본 켜짐)로 나눈다(6.2). 시리즈를 아껴야 하면 `extended`를 끈다.
- 장비 식별: `<namespace>/<주소>[:포트]`(namespace 기본 `default`, IPv6는 RFC 5952 표기). 엔터티 identity는 `snmp://<그 값>`.
- 인터페이스 식별: `<장비 identity>#<기준>`. 기준은 처음 볼 때 정해 PG에 저장한다.
  1. 장비 안에서 유일하고 비어 있지 않은 ifName
  2. 아니면 유일한 ifDescr
  3. 아니면 `idx:<ifIndex>`
- ifIndex 재번호(재부팅·스택 변경)에도 이름 기준이면 엔터티와 이력이 이어진다. 그 회차 증가분은 버린다(6.3). Datadog은 ifIndex로 식별한다(다른 점).

### 5.7 자원 예산과 규모 목표

| 항목 | 목표 |
|---|---|
| 서버 메모리 | 장비당 ≤ 64 KiB(인터페이스 100개 기준, 상태·기준선·현지화 키 포함) |
| v1 규모 시험 | 장비 1,000대, 장비당 감시 인터페이스 평균 24, 카운터 60초 |
| 측정 공개 | 워커 사용률, 폴링 지연 p99, CPU, 힙, 스레드, 소켓 수, 시리즈 수(16.4) |

실행기가 기억하는 인터페이스 행에는 ifAlias·MAC이 없고(API·인벤토리는 PostgreSQL에서 읽는다) 행 사이에 같은 값(시각·상태 키·흔한 속도)은 하나를 함께 쓴다. API 인터페이스 행의 마지막 `rates`는 32비트 부동소수(유효 약 7자리)로 기억하고 정확한 값은 지표 저장소에 있다. 시리즈 상한과의 관계는 9.2에 적는다.

### 5.8 인벤토리 변화 감지

`snmp_inventory`는 1시간 주기 외에 다음 때 바로 돈다.

- sysUpTime이 줄었거나 engineBoots가 늘었다(재부팅). engineBoots가 그대로인데 sysUpTime만 줄면 32비트 순환이다(6.3 규칙 4).
- ifNumber 또는 ifTableLastChange가 바뀌었다.
- entLastChangeTime이 바뀌었다.
- sysObjectID가 바뀌었다(프로필 재선택).
- coldStart·warmStart·entConfigChange 트랩을 받았다(8.6).

## 6. 지표

### 6.1 이름 규칙

- 접두 `snmp_`, 소문자와 `_`, 단위 접미(`_percent`, `_bytes`, `_bits_per_second`, `_celsius`, `_seconds`, `_ms`).
- `kind=counter`는 기존 규칙대로 주기 동안의 증가분(재시작 보정 후)을 저장한다.
- 상태 값 정규화: 0 ok, 1 warning, 2 critical, 3 unknown.
  - 장비가 "없음"(notPresent)이라고 하면, 전에 있던 부품이면 1(warning), 처음부터 없던 부품이면 시리즈를 쓰지 않는다.
- 벤더 고유 지표: `snmp_<vendor>_<name>`.
- 자기 메트릭은 `argos_ndm_*`(6.8).

### 6.2 인터페이스 지표 (엔터티 network_interface)

| 이름 | 라벨 | 종류 | 묶음 | 비고 |
|---|---|---|---|---|
| `snmp_if_bits_per_second` | `direction`=in·out | gauge | core | 6.3 |
| `snmp_if_utilization_percent` | `direction` | gauge | core | 속도를 모르면 쓰지 않음 |
| `snmp_if_errors` | `direction` | counter | core | ifIn/OutErrors |
| `snmp_if_discards` | `direction` | counter | core | ifIn/OutDiscards |
| `snmp_if_status` | — | gauge | core | 0 up·1 degraded·2 down·3 off·4 absent·5 unknown(6.4) |
| `snmp_if_link_down` | — | gauge | core | 0/1, 변화 기반(6.5) |
| `snmp_if_speed_bits_per_second` | — | gauge | core | 쓰인 속도(in 기준). 비대칭 사용자 속도는 인벤토리에 |
| `snmp_if_packets_per_second` | `direction` | gauge | extended | 유니캐스트 + 비유니캐스트 |
| `snmp_if_error_percent` | `direction` | gauge | extended | 오류 / (패킷 + 오류) × 100 |
| `snmp_if_discard_percent` | `direction` | gauge | extended | 폐기 / (패킷 + 폐기) × 100 |
| `snmp_if_flaps` | — | counter | extended | 6.5 |
| `snmp_if_speed_degraded` | — | gauge | extended | 0/1, 6.5 |

인터페이스당 시리즈: core 11, extended 8, 합 19.

### 6.3 대역폭 계산

1. 카운터는 ifHCIn/OutOctets(64비트)를 먼저 쓴다. 없으면 ifIn/OutOctets(32비트)로 바꾸고 인벤토리에 `counter_bits=32`를 표시한다.
2. 32비트 감소는 한 번 넘침으로 보정한다. 단, `속도/8 × 경과초 < 2^32`일 때만. 아니면 그 회차를 버린다(두 번 넘쳤을 수 있다).
3. 64비트 카운터가 줄면 그 회차를 버린다(넘침이 아니라 초기화로 본다).
4. 다음이면 그 회차의 모든 증가분을 버리고 기준선을 다시 잡는다.
   - sysUpTime 감소. 단, 497일 넘침(TimeTicks 32비트)은 engineBoots가 그대로면 넘침으로 본다.
   - engineBoots 증가
   - ifCounterDiscontinuityTime 변경
   - 속도 변경
   - ifIndex와 식별 기준(5.6)의 대응 변경
5. 첫 표본은 기준선만 잡고 값을 쓰지 않는다.
6. 속도 우선순위: 사용자 속도 in/out(bit/s) → ifHighSpeed × 10^6 → ifSpeed(4,294,967,295 미만일 때) → 모름(사용률 없음).
7. 사용률이 100%를 넘으면: 110% 이하면 100으로 자르고 `argos_ndm_utilization_clamped_total`을 센다. 110% 초과면 버리고 인터페이스 힌트 `speed_mismatch`.
8. 비율의 분모 시간은 두 PDU의 단조 수신 시각 차이다(5.2).

### 6.4 인터페이스 상태 표 (admin × oper)

| admin \ oper | up | down | lowerLayerDown | dormant | testing | unknown | notPresent |
|---|---|---|---|---|---|---|---|
| up | up | down | down | degraded | degraded | unknown | absent |
| down | **degraded** | off | off | off | off | off | off |
| testing | degraded | down | degraded | degraded | degraded | degraded | degraded |

- admin down인데 oper up이면 degraded로 둔다. 설정과 실제가 어긋난 상태라 사람이 봐야 한다(Datadog은 down으로 본다, 다른 점).

### 6.5 링크 다운·플랩·속도 저하

- `snmp_if_link_down` = 1: admin up AND oper down AND 그 인터페이스가 한 번이라도 up이었다(`ever_up`, PG 인벤토리).
  - 처음부터 연결이 없던 포트는 알림을 만들지 않는다.
- 플랩: 상태 변화 1회를 1로 센다. 두 수집 사이 상태는 같은데 ifLastChange가 바뀌었으면 2회(하한)로 센다.
- 속도 저하 = 1: 이더넷 ifType(6, 62, 69, 117), oper up, 지금 속도 < 기대 속도. 기대 속도는 사용자 지정값, 없으면 지난 30일 up 상태에서 본 최대 속도.
- 중요 인터페이스(`interface_critical` 태그 true). 자동으로 다음 중 하나면 true이고, 운영자가 덮어쓸 수 있다.
  - LLDP·CDP 이웃이 Argos에 등록된 장비이다(업링크).
  - LAG(ifType 161), 터널·PPP·시리얼 등 WAN 형식이다.
  - IP 주소가 붙어 있다(라우티드 인터페이스).
- 링크 다운·플랩 템플릿의 기본 범위는 중요 인터페이스다(10장). 사용자 PC가 꺼질 때마다 알림이 나는 접속 포트 소음을 막는다.
- linkDown·linkUp 트랩을 받으면 그 장비의 `snmp_if_state`를 바로 한 번 돌린다(장비당 10초에 1회까지).

### 6.6 장비 지표 (엔터티 network_device)

| 이름 | 라벨 | 비고 |
|---|---|---|
| `snmp_device_reachable` | — | 이번 도달성 수집 성공 1/실패 0 |
| `snmp_device_response_ms` | — | 도달성 GET 응답 시간 |
| `snmp_device_snmp_unresponsive` | — | 2회 연속 실패면 1 |
| `snmp_device_ping_reachable` | `method`=icmp·tcp | ping 항목 |
| `snmp_device_ping_rtt_ms`, `snmp_device_ping_loss_percent` | `method` | 회당 3패킷 |
| `snmp_device_down` | — | 6.7 |
| `snmp_device_uptime_seconds` | — | sysUpTime(넘침 보정) |
| `snmp_device_reboots` | — | counter |
| `snmp_cpu_utilization_percent` | `cpu` | 프로필 |
| `snmp_memory_used_bytes`, `snmp_memory_total_bytes`, `snmp_memory_utilization_percent` | `pool` | 프로필, `percent_of` |
| `snmp_storage_used_bytes`, `snmp_storage_total_bytes`, `snmp_storage_utilization_percent` | `storage` | hrStorage 등 |
| `snmp_temperature_celsius`, `snmp_temperature_status` | `sensor` | |
| `snmp_fan_status`, `snmp_fan_speed_rpm` | `fan` | |
| `snmp_psu_status`, `snmp_psu_power_watts` | `psu` | |
| `snmp_module_status` | `module` | 라인 카드·스택 멤버 |
| `snmp_voltage_volts`, `snmp_current_amperes`, `snmp_power_watts`, `snmp_optical_power_dbm`, `snmp_humidity_percent` | `sensor` | entity-sensor |
| `snmp_bgp_peer_state`, `snmp_bgp_peer_down` | `peer` | down은 admin start + 전에 established + 지금 아님 |
| `snmp_ha_role`, `snmp_ha_sync_ok`, `snmp_ha_failovers` | — | 방화벽·로드 밸런서 프로필 |
| `snmp_firewall_sessions_active`, `snmp_firewall_sessions_max` | — | |
| `snmp_lb_vs_available` | `virtual_server` | 0/1 |
| `snmp_ups_on_battery`, `snmp_ups_battery_percent`, `snmp_ups_runtime_seconds`, `snmp_ups_load_percent` | — | UPS-MIB·APC |
| `snmp_printer_supply_percent` | `supply` | RFC 3805 |
| `snmp_trap_count` | `trap`, `severity` | 8.6. 장비당 `trap` 값 ≤ 200, 넘으면 `other` |

### 6.7 도달성

SNMP 응답만으로는 "장비가 죽었다"와 "SNMP 에이전트만 멈췄다"를 가르지 못한다. 그래서 ping을 따로 둔다.

| 판정 | 조건 |
|---|---|
| `snmp_device_down` = 1 | SNMP 무응답 AND (ping 실패 OR ping 없음) |
| SNMP만 무응답(경고) | SNMP 무응답 AND ping 성공 |

컨테이너 안 ICMP 문제:

| 방법 | 비root 컨테이너(uid 10001) | 판단 |
|---|---|---|
| `InetAddress.isReachable` | raw 소켓 실패 시 TCP 7(echo)로 대체한다. RST도 "도달"로 본다. 방화벽 정책에 따라 결과가 갈린다 | 기각 |
| raw ICMP 소켓 | `CAP_NET_RAW` 필요 | 기각(이미지 권한 추가 금지) |
| `ping` 실행 | 프로세스 실행, 이미지에 없음 | 기각 |
| ICMP 데이터그램 소켓(`SOCK_DGRAM`/`IPPROTO_ICMP`) | `net.ipv4.ping_group_range`가 gid를 포함하면 비root 가능. Docker Engine은 컨테이너에 넓은 범위를 기본 설정하는 것으로 알려져 있다(PoC 확인) | **후보**. JDK 21에 API가 없어 JNA(Apache-2.0 선택) 또는 FFM(JDK 22 정식)이 필요 |
| TCP 연결 | 권한 불필요 | **보조**. 운영자가 고른 포트(22·443 등)만, RST도 도달 |

- v1 결정(C-307 (13) PD-7): 새 의존성 없이 SNMP 응답과 운영자 지정 포트 TCP 확인만 쓴다. 장비 설정 `ping.method`는 `auto`(v1에서는 ICMP가 없어 ping 항목이 UNKNOWN `icmp_unavailable` + "TCP 포트를 고르라" 힌트), `tcp`(`ping.tcp_ports` 1~4개 필수, 회당 3번 연결 시도, 연결 거부(RST)도 도달), `off`(항목 꺼짐). ICMP는 서버 JDK를 다음 LTS로 올린 뒤 FFM(v1.x).
- ICMP 구현 수단(JNA 대 JDK 22 이상 FFM)은 PoC 뒤 PM이 정한다(18장 PD-7).

### 6.8 자기 메트릭

| 이름 | 뜻 |
|---|---|
| `argos_ndm_devices{state}` | 상태별 장비 수 |
| `argos_ndm_poll_duration_seconds{item}` | 항목 소요 히스토그램 |
| `argos_ndm_poll_lag_seconds` | 예정 대비 지연 |
| `argos_ndm_workers_busy` | 바쁜 워커 수 |
| `argos_ndm_requests_total{type,result}` | get·getnext·getbulk × ok·timeout·error |
| `argos_ndm_varbinds_total` | 받은 varbind 수 |
| `argos_ndm_dropped_total{reason}` | 버린 회차·지표(`counter_reset`, `budget`, `varbind_cap`, `series_cap`) |
| `argos_ndm_utilization_clamped_total` | 6.3 규칙 7 |
| `argos_ndm_events_written_total{table}` | 상태 이벤트(`ndm_event`) 기록기가 쓴 행 |
| `argos_ndm_events_dropped_total{reason}` | 상태 이벤트 기록기가 버린 행(큐 가득·영구 거부) |
| `argos_ndm_events_queue` | 상태 이벤트 기록기 큐 깊이 |
| `argos_ndm_traps_total{result}` | 8.3 |
| `argos_ndm_trap_queue_depth` | 8.3 |
| `argos_ndm_discovery_probes_total{result}` | 7장 |

12 §9.4 자기 메트릭 목록에 더해야 한다(18장 PD-11).

## 7. 발견

| 항목 | 값 |
|---|---|
| 기본 | **꺼짐**. 관리자가 대역을 넣어야 돈다 |
| 대역 | IPv4만. 접두 ≥ /20(4,096 주소), 전체 ≤ 65,536 주소, 대역 ≤ 50개 |
| 공인 대역 | 명시 플래그 + 경고가 있어야 저장 |
| 제외 목록 | ≤ 1,000 항목(주소·대역). 네트워크·브로드캐스트 주소는 자동 제외 |
| 속도 | 기본 50 pps, 최대 500. 동시 실행 1개. pps는 초당 탐침하는 주소 수다(한 주소에 보내는 요청 묶음이 탐침 1개: v2c GET + 일련번호 GETBULK, v3 엔진 발견 포함, 패킷 수는 최대 약 2배, ADR-0011 C-307 갈래 결정) |
| 탐침 | sysObjectID·sysName·sysDescr GET, 타임아웃 1초, 재시도 1. 엔진 ID가 없는(v1·v2c) 응답 장비에는 중복 판정용 entPhysicalSerialNum GETBULK 1회(≤ 10행)를 더 보낸다. 속도는 초당 탐침(주소 하나·자격 증명 하나의 요청 묶음) 수 |
| 자격 증명 | 범위가 맞는 것을 `priority` 순으로 최대 5개 |
| 일정 | 기본 24시간, 최소 1시간. 수동 실행은 주소 수·예상 시간을 보여 주고 확인을 받는다 |
| 자동 감시 | `auto_monitor` 기본 true(찾은 장비를 바로 감시) |
| 중복 | 엔진 ID가 같거나 같은 namespace에 관리 주소가 등록돼 있으면 그 장비(`known`). v1·v2c는 sysName(대소문자 무시) + 일련번호(처음 나오는 비어 있지 않은 entPhysicalSerialNum, 보통 섀시): 둘 다 알면 같아야, 한쪽을 모르면 sysName만으로 중복(`duplicate`). 같은 실행에서 등록한 장비와도 비교 |
| 사라짐 | 3회 연속 못 찾으면 "사라짐" 표시 |
| 정리 | 발견으로 들어와 7일 무응답(상태 down·unresponsive가 7일 넘음)이면 비활성(폴링 끔), 비활성 90일 뒤 삭제. 고정(pinned)·수동 등록 장비는 제외. 비활성 장비가 다음 발견에서 다시 답하면 폴링을 다시 켠다(운영자가 끈 장비는 그대로) |
| 감사 | 범위 변경·실행 시작·종료를 감사(`NDM_DISCOVERY_*`) |
| LLDP 이웃 | 대역 안 이웃은 "추가 제안"으로만 보인다. 자동 추가는 v1.x |

## 8. 트랩 수신

### 8.1 리스너와 포트

- 기본 **꺼짐**. 켜면 컨테이너가 `0.0.0.0:9162/udp`에서 듣는다(비root라 1024 미만 불가).
- Compose 오버레이 `compose.snmp-traps.yaml`이 호스트 `${ARGOS_SNMP_TRAP_BIND:-0.0.0.0}:${ARGOS_SNMP_TRAP_PORT:-162}/udp`를 컨테이너 9162로 게시한다. `.env`의 `ARGOS_SNMP_TRAPS=true`일 때만 `argos-compose.sh`가 이 파일을 더한다. 기존 `compose.mgmt.yaml` 패턴과 같다.
- 이것은 DSN-17-04(게시 포트 8080·9100만)의 예외다(PD-1 결정됨). `smoke.sh` 포트 집합 검사는 `ARGOS_SNMP_TRAPS=true`일 때만 UDP 하나(호스트 `ARGOS_SNMP_TRAP_BIND:ARGOS_SNMP_TRAP_PORT` → 컨테이너 9162)를 더 허용하고, 그때 그 포트가 없거나 TCP면 실패한다.
- 리스너 주소·포트는 `argos.ndm.trap-bind`(기본 `0.0.0.0`)·`argos.ndm.trap-port`(기본 9162). 켜기·끄기는 재기동 없이 트랩 설정 API로 바뀌고 소켓을 다시 연다.
- 설치 안내: `docs/install/compose.md` 18절(ko `compose.ko.md`): 출발지 보존(Linux Docker Engine IPv4 게시만 보존, 그 밖은 `source_rewritten`), 장비 쪽 트랩 대상 설정 표, v3 inform 엔진 ID.

### 8.2 인증

| 버전 | 받는 조건 |
|---|---|
| v1·v2c | 커뮤니티가 `usage`에 `trap`이 있는 자격 증명과 같고, 출발지 주소가 그 범위 안 |
| v3 트랩 | 트랩용 v3 사용자로 인증 성공(authNoPriv는 경고, noAuthNoPriv 거부) |
| v3 inform | 같음. Argos 엔진 ID(설정 `ndm.engine_id`, 설치 때 생성, 화면에 표시)로 현지화한 키 사용. 엔진 부트 횟수는 알림 채널의 트랩 송신과 같은 `settings` `snmp.engine_boots`(C-317, 12 §6)를 쓴다. 서버 하나에 엔진 ID 하나 |

- 모르는 커뮤니티·사용자는 응답 없이 버리고 센다.
- v3 트랩은 보내는 쪽 엔진 ID로 키를 현지화한다. 사용자별 Ku는 한 번만 만들고, 처음 보는 엔진 ID의 현지화는 전역 50회/초, 캐시 10,000개(LRU)로 막는다.
- inform 응답은 인증된 송신자에게만, 레이트 리밋 안에서만 보낸다. 응답은 요청보다 크지 않다(증폭 없음).

### 8.3 남용 방어

검사는 SNMP4J가 디코드하기 전에 한다. 전송 계층 수신 훅에서 바이트 수·출발지만 보고 거른다.

| 항목 | 값 |
|---|---|
| 출발지별 | 초당 20, 버스트 200 |
| 전역 | 초당 1,000, 버스트 5,000 |
| 출발지 추적 표 | 10,000개(LRU) |
| 패킷 크기 | ≤ 16 KiB |
| varbind | ≤ 128개, 값 ≤ 1 KiB, 합계 ≤ 16 KiB(넘는 값은 잘라 표시) |
| 처리 큐 | 10,000. 넘치면 버리고 센다 |
| ClickHouse 장애 | 메모리 60초 또는 50,000건까지 보관, 넘으면 버리고 센다(WAL 재사용은 18장 PD-8) |
| 결과 카운터 | `argos_ndm_traps_total{result}`: `accepted`, `rate_limited`, `too_big`, `auth_failed`, `unknown_community`, `malformed`, `queue_full`, `store_failed`, `deduplicated` |

### 8.4 장비 매칭

후보는 이 서버가 폴링하는 장비뿐이다. 역방향 DNS 조회는 하지 않는다.

| 순서 | 근거 | 비고 |
|---|---|---|
| 1 | v3 권한 엔진 ID = 폴링 때 얻은 snmpEngineID | 가장 강함 |
| 2 | v1 PDU의 agent-addr | v1만 |
| 3 | varbind `snmpTrapAddress.0` | 장비가 넣는 경우 |
| 4 | UDP 출발지 = 장비 관리 주소 또는 IP-MIB 인터페이스 주소 | 출발지가 "바뀐 주소"로 표시되면 건너뜀 |
| 5 | 못 맞춤 | `device_entity_id = 0`으로 저장(상한), 상위 미매칭 출발지 목록 |

- 출발지가 바뀌는 경우: Docker는 Linux IPv4 게시 포트에서 DNAT로 출발지를 보존한다. IPv6 게시(ip6tables 꺼짐 기본), Docker Desktop, 같은 호스트에서 보낸 경우에는 게이트웨이 주소로 바뀐다.
- 서버는 컨테이너 기본 게이트웨이 주소를 시작 때 읽어, 그 주소에서 온 트랩을 "바뀐 주소"로 표시한다(`flags`에 `source_rewritten`).
- 트랩 화면 설정 탭에 "최근 1시간 바뀐 주소 비율"을 보이고, 높으면 설치 안내(호스트 네트워크 또는 IPv4 게시)를 띄운다.
- 실제 Docker 출발지 보존 확인은 Linux에서 사람이 한다(16.3). 게이트웨이 판정 로직은 단위 시험한다.

### 8.5 트랩 정의

- 자체 YAML `ndm/traps/*.yaml`: OID, 이름(출처 표기), 심각도(`info`·`warning`·`critical`), varbind 이름, `sensitive` 플래그(값을 `****`로).
- 내장: 표준 트랩(coldStart, warmStart, linkDown, linkUp, authenticationFailure, entConfigChange, BGP 상태 변화, UPS-MIB 트랩)과 4.3 벤더의 주요 트랩.
- 운영자 정의는 `argos.ndm.trap-dir`(기본 `/data/ndm/traps`), 심각도·무시 덮어쓰기는 PG `ndm_trap_overrides`(V037).
- 정의가 없는 OID는 숫자 OID 그대로 저장한다.
- v1 트랩은 RFC 3584 규칙으로 바꾼다. 일반 트랩 0~5는 `snmpTraps.1~6`, 기업 고유 트랩은 `<enterprise>.0.<specific>`.

형식(NDM-PROFILES 제안 2026-12-08, 공유 메모로 TRAP 갈래와 합의함; 파서 `ndm/trap/TrapDefinitionParser`·카탈로그 `TrapCatalog`는 TRAP 몫, 내장 파일 정적 시험 T-SV-354가 그 파서로도 적재한다). 파일 `ndm/traps/<묶음>.yaml` 하나에 묶음 하나, 모르는 키는 오류(그 파일만 건너뜀).

| 필드 | 형식 | 규칙 |
|---|---|---|
| `traps_version` | 정수, 필수 | 1 |
| `group` | 문자열, 필수 | `[a-z0-9-]{1,64}`, 파일 이름과 같음 |
| `traps[]` | 목록 | ≤ 500 |
| `traps[].oid` | OID, 필수 | 숫자 OID, 내장 전체에서 유일. v1 기업 트랩은 RFC 3584 변환 형태 |
| `traps[].name`·`mib` | 문자열, 필수 | 출처 표기(MIB 객체·모듈 이름) |
| `traps[].ref` | URL | 선택. 공개 참조(https). 내장 정의는 모두 있음(T-SV-354), 운영자 정의는 없어도 된다 |
| `traps[].severity` | 열거, 필수 | `info`·`warning`·`critical` |
| `traps[].description` | 문자열 | 영어 ≤ 256자 |
| `traps[].varbinds[]` | 목록 | ≤ 32. `oid`(받은 varbind OID가 이것과 같거나 그 아래면 이 이름) + `name` + 선택 `sensitive`(true면 값을 `****`로) |

- 내장 묶음: `standard`(SNMPv2-MIB 5종, entConfigChange, BGP4-MIB 4종(RFC 4273·1657 형태), UPS-MIB 4종, lldpRemTablesChange), `cisco`(설정 변경, ENVMON 5종, FRU 4종, syslog 메시지, BGP 2종), `juniper`(섀시 장애·복구 15종), `fortinet`(CPU·메모리·디스크·온도·전압·전원·IP 변경·시험, VPN·HA·IPS·AV), `f5`(BIG-IP 공통 알림 20종), `apc`(PowerNet v1 트랩 13종). Palo Alto·Check Point·Aruba·Dell·Synology·Dasan 고유 트랩은 v1.x(공개 문서 확인 뒤).
- 개인정보 가능 varbind(ifAlias, Cisco syslog 메시지 본문 clogHistMsgText, APC 알림 문자열 mtrapargsString)는 `sensitive: true`(T-SV-354c).

### 8.6 중복 묶음과 연결

- 같은 (장비, 트랩 OID, varbind 해시) 트랩이 60초 안에 다시 오면 첫 건은 바로 저장한다. 이후 건은 세어 창 끝에 한 행(`repeat_count` = n, 플래그 `dedup_summary`)으로 저장한다.
  - varbind 해시에서 sysUpTime 같은 변하는 값은 뺀다.
- 지표: `snmp_trap_count{trap,severity}`(장비 엔터티).
- coldStart·warmStart: 장비 상태 이벤트 `reboot` + 인벤토리 다시 읽기.
- linkDown·linkUp: 상태 즉시 수집(6.5).
- 알림: "선택 트랩 수신" 템플릿(기본 꺼짐, 트랩 OID·심각도 필터, 10장).

## 9. 저장

### 9.1 엔터티와 관계

| 항목 | 값 |
|---|---|
| 새 `EntityKind` | `NETWORK_DEVICE`, `NETWORK_INTERFACE` |
| 새 `RelationKind` | `interface_of`(인터페이스 → 장비), `depends_on`(장비 → 상위 장비, 관리자 지정, LLDP는 제안만), `connected_to`(인터페이스 ↔ 인터페이스, LLDP·CDP) |
| 엔터티를 만드는 대상 | 장비 전부, **감시 인터페이스만**. 감시 안 하는 인터페이스는 PG 인벤토리에만 |
| 장비 태그 | `device`, `device_namespace`, `device_vendor`, `device_type`, `device_model`, `team`, 운영자 태그(≤ 32) |
| 인터페이스 태그 | `device`, `interface`, `if_type`, `interface_critical`, 장비 태그 상속 |
| 예약 태그 추가 제안 | `device`, `device_namespace`, `device_vendor`, `device_type`, `interface`(`MetricTags.RESERVED`, 18장 PD-2) |
| 엔터티 상한 | 지금 전체 50,000. 인터페이스용 별도 상한 100,000 제안(18장 PD-3) |

`device` 예약 태그가 있어야 "장비 다운이면 그 장비의 인터페이스 알림 억제"를 기존 같은 라벨 억제 규칙으로 만들 수 있다(10장).

### 9.2 메트릭 저장과 상한

- 값은 기존 `metric_point`(CH V006)와 1m·1h 롤업을 그대로 쓴다. 새 메트릭 테이블은 만들지 않는다.
- 지금 상한(`MetricStoreLimits`): 엔터티당 2,000, 이름당 50,000, 전체 200,000 시리즈.

| 규모 | 인터페이스 시리즈(19개) | 장비 시리즈(약 40개) | 합 |
|---|---|---|---|
| 장비 200 × 인터페이스 24 | 91,200 | 8,000 | 약 99,000 |
| 장비 500 × 24 | 228,000 | 20,000 | 약 248,000 |
| 장비 1,000 × 24 | 456,000 | 40,000 | 약 496,000 |

- 지금 상한으로는 감시 인터페이스 약 8,000개(다른 통합이 쓰는 몫 제외)가 한계다.
- 5.7의 v1 규모 목표(장비 1,000)를 맞추려면 전체 상한을 600,000으로 올려야 한다(시리즈당 약 100 B → 약 60 MB). PM 결정(18장 PD-3).
- 이름당 상한 50,000은 `direction` 시리즈 2개 기준 인터페이스 25,000개까지 버틴다.
- 상한에 걸리면 기존 규칙대로 새 시리즈를 버리고 센다. NDM은 그 장비 수집 상태를 WARNING `series_cap`으로 올린다.
- 점 유입: 장비 1,000 × 24 인터페이스, 60초 기준 약 7,600 점/초(인터페이스 456,000 시리즈 / 60). 기존 큐 200,000점, 2초 플러시로 소화된다.
- 저장량: 60초 시리즈는 1분 롤업 행 수가 원본과 같아 원본 보존 14일 동안 이중이 된다. 추정치는 벤치로 확정한다(18장 PD-9).

### 9.3 ClickHouse 테이블

CH V009 `ndm_trap`(착지 순서 번호, 파일 `deploy/clickhouse/schema/V009__ndm_trap.sql`):

| 열 | 형식 | 비고 |
|---|---|---|
| `id` | UUID | 행의 UUIDv7. 앞 48비트가 `ts`(ms)라 상세 조회가 하루 파티션 하나만 읽는다 |
| `ts` | DateTime64(3, 'UTC') | 수신 시각(요약 행은 마지막 반복) |
| `device_entity_id` | UInt64 | 0 = 미매칭(관리자만) |
| `namespace` | LowCardinality(String) | 미매칭이면 빈 값 |
| `source_ip` | IPv6 | UDP 출발지, IPv4는 매핑 주소. Docker가 바꾼 경우 컨테이너 게이트웨이 |
| `version` | Enum8(v1, v2c, v3) | |
| `credential_id` | UUID | 인증에 쓴 트랩 자격 증명(비밀값 아님) |
| `trap_oid` | String | v1은 RFC 3584 형태(`snmpTraps.n` 또는 `<enterprise>.0.<specific>`) |
| `trap_name`, `trap_mib` | LowCardinality(String) | 정의가 있을 때만 |
| `severity` | Enum8(info, warning, critical) | 덮어쓰기 > 정의 > info |
| `v1_enterprise`, `v1_generic`, `v1_specific`, `v1_agent_addr` | Nullable | v1만. agent-addr 0.0.0.0은 NULL |
| `engine_id` | String(소문자 hex) | v3 트랩의 권한 엔진 ID, 그 밖에는 빈 값 |
| `match_method` | Enum8(engine_id, agent_addr, trap_address, source, unmatched) | 8.4 순서 |
| `flags` | Array(LowCardinality(String)) | `source_rewritten`, `dedup_summary`, `truncated`, `auth_no_priv`, `inform` |
| `repeat_count` | UInt32 | 1, 요약 행은 반복 수 |
| `uptime_ticks` | Nullable(UInt32) | sysUpTime.0 또는 v1 time-stamp(1/100초) |
| `vb_oid`, `vb_name`, `vb_type`, `vb_value` | Array(String)·Array(LowCardinality(String)) | varbind를 받은 순서대로(sysUpTime.0·snmpTrapOID.0 제외) 네 개의 평행 배열로. 값은 마스킹 후(14장), 민감 varbind는 `****` |

- `ORDER BY (device_entity_id, ts)`, `PARTITION BY toDate(ts)`, TTL 기본 30일(설정 7~90일, `MODIFY TTL ... SETTINGS materialize_ttl_after_modify = 0`), `ttl_only_drop_parts = 1`. 운영자 보존 단계(RetentionPlanner)는 이 테이블을 건드리지 않고, 비상 보존은 로그와 같은 1군으로 하루 파티션을 지운다.
- 처음 설계의 `varbinds Array(Tuple(...))` 한 열은 기록기 하나가 쓰는 평행 배열 4개로 바꿨다(구현 결정: RowBinary 인코딩과 `arrayZip` 조회가 단순하고 열별 코덱을 줄 수 있다).

CH V010 `ndm_event`(상태 이벤트, 착지 순서 번호):

- 열: `ts`, `device_entity_id`, `interface_entity_id`(0 = 장비 이벤트), `type`(`device_down`, `device_up`, `snmp_unresponsive`, `reboot`, `if_state`, `speed_change`, `profile_changed`, `inventory_changed`, `engine_id_changed`, `discovered`, `missing`), `from_state`, `to_state`(문서의 `from`·`to`, 예약어를 피한 열 이름), `detail`(≤ 1 KiB).
- `ORDER BY (device_entity_id, ts)`, `PARTITION BY toDate(ts)`, TTL 90일(고정).
- 기록: 서버 자체 기록기 `NdmEventWriter`(WAL 없음, DBM 테이블과 같은 방식: 메모리 큐 50,000·1초 또는 10,000행마다 블록 1개, 프로세스별 `insert_deduplication_token`으로 재시도, 가득 차면 드롭 계수 `argos_ndm_events_dropped_total{reason}`, 비상 보존 0.95에서 멈춤). 이벤트 API는 이 테이블을 읽는다(`sql/ndm/events.sql`). 서버 메모리에도 장비당 최근 500건을 둔다(시험·기록기 없는 구성).

### 9.4 PostgreSQL 테이블

| 버전 | 테이블 | 핵심 열 |
|---|---|---|
| V034 | `ndm_credentials` | 3.3 |
| V034 | `ndm_devices` | id, entity_id, namespace, address(inet), port, display_name, credential_id, profile_pin, intervals(jsonb), enabled, source(`manual`·`csv`·`discovery`), pinned, discovery_range_id, sys_object_id, sys_name, sys_descr, sys_contact(모드별), sys_location(마스킹), vendor, model, os_version, serial, engine_id, engine_boots, profile_name, profile_version, state, last_poll_at. 고유 (namespace, address, port) |
| V034 | (팀 배정) | 별도 테이블 없이 기존 `team_entities`(장비 엔터티 ↔ 팀)를 쓴다(구현 결정: 카탈로그 가시성·`team` 태그가 그대로 동작). 쓰는 곳은 장비 쪽뿐이다: 장비 생성·수정 요청의 `teams`(≤ 16), CSV `teams` 열, 장비 설정 탭. 팀 화면의 `PUT /admin/teams/{id}/entities`는 그 팀의 데이터베이스 행만 교체하고 장비 행은 그대로 둔다. 주소·포트가 바뀌어 새 엔터티가 되면 팀 행이 따라가고, 장비를 지우면 행도 지운다(NDM-TEAMS 갈래) |
| V034 | `settings` 키 | `ndm.engine_id`, 트랩·개인정보 모드 설정 |
| V035 | `ndm_interfaces` | device_id, if_index, identity_basis, entity_id(감시만), if_name, if_descr, if_alias(마스킹), if_type, mac, speed, high_speed, custom_speed_in/out, counter_bits, monitored, filter_reason, admin/oper_status, ever_up, max_speed_30d, last_change, critical(auto/override), metric_groups |
| V035 | `ndm_hardware` | device_id, ent_index, class, name, descr, model, serial, firmware, software, parent_index, fru. 장비당 ≤ 2,000 |
| V035 | `ndm_neighbors` | device_id, local_if_index, protocol, remote_chassis_id, remote_sys_name, remote_port_id, remote_port_desc(마스킹), remote_mgmt_addr, matched_device_id, last_seen |
| V035 | `ndm_dependencies` | child_device_id, parent_device_id, source(`admin`·`lldp_suggested`), 순환 금지, 깊이 ≤ 8(트리거 `ndm_dependencies_check`) |
| V035 | `ndm_ip_addresses` | device_id, address(inet), if_index. IP-MIB 인터페이스 주소(트랩 매칭 4단계) |
| V036 | `ndm_discovery_ranges`, `ndm_discovery_runs`, `ndm_discovery_results` + 기본 억제 규칙 4행(`inhibition_rules`, 고정 id `6e646d00-…-0001~0004`, 4번째는 토폴로지 억제 PD-4) | 7장·10장. 결과 90일 |
| V037 | `ndm_trap_overrides` | trap_oid(숫자 OID, PK), severity(NULL이면 정의 따름), ignored, updated_by, updated_at. 2,000행 상한(API). 수신기 설정은 `settings` 키 `ndm.trap`(enabled, retention_days), varbind 개인정보 모드는 `ndm.privacy`의 `trap_varbinds` |

### 9.5 보존

| 데이터 | 보존 |
|---|---|
| `metric_point` 원본·1m·1h | 기존: 14일·90일·365일 |
| `ndm_trap` | 30일(7~90) |
| `ndm_event` | 90일 |
| 발견 결과 | 90일 |
| 장비·인터페이스·하드웨어·이웃 | 장비 삭제까지. 이웃은 last_seen 30일 지나면 삭제 |

## 10. 알림 템플릿과 억제

템플릿은 범용 메트릭 모니터(C-292)의 권장 규칙이다. 기본으로 만들지는 않고, 장비를 처음 등록하면 "권장 규칙 적용" 안내를 띄운다(DBM과 같은 방식).

| 템플릿 | 조건(기본) | 회복 | 그룹 |
|---|---|---|---|
| 장비 다운 | `snmp_device_down` 1분 평균 ≥ 0.75, 1분 지속 | 2분 동안 0 | device |
| SNMP 무응답(ping 정상) | `snmp_device_snmp_unresponsive` = 1 AND ping 정상, 3분 | — | device |
| 링크 다운 | `snmp_if_link_down` > 0, 1분. 범위 `interface_critical:true` | 0, 1분 | interface |
| 플랩 | `snmp_if_flaps` 10분 합 ≥ 4. 범위 중요 인터페이스 | 10분 합 < 2 | interface |
| 대역폭 사용률 | `snmp_if_utilization_percent` 5분 평균 > 80 경고, > 90 위험 | < 75 | interface, direction |
| 오류율 | `snmp_if_error_percent` 5분 > 0.1 경고, > 5 위험 | < 0.05 | interface, direction |
| 폐기율 | `snmp_if_discard_percent` 같은 기준 | | interface, direction |
| 속도 저하 | `snmp_if_speed_degraded` = 1, 5분 | 0 | interface |
| CPU | 5분 평균 > 80 경고, > 90 위험 | < 75 | device, cpu |
| 메모리 | 5분 평균 > 85 경고, > 95 위험 | < 80 | device, pool |
| 하드웨어 상태 | 온도·팬·PSU·모듈 상태 ≥ 2, 2분 | ≤ 0, 5분 | device, 부품 라벨 |
| 재부팅 | `snmp_device_reboots` 증가 | 즉시 해제(이벤트형) | device |
| BGP 피어 다운 | `snmp_bgp_peer_down` = 1, 1분 | 0 | device, peer |
| HA 전환 | `snmp_ha_failovers` 증가, `snmp_ha_sync_ok` = 0 5분 | | device |
| UPS | 배터리 사용 중 1분, 배터리 < 30% | | device |
| 수집 상태 | `argos_integration_status` ≥ 2, 10분 | | device, item |
| 선택 트랩 수신 | `snmp_trap_count{trap=…}` 증가(기본 꺼짐) | | device, trap |

- 구현(`alert/templates/NetworkTemplates`): 템플릿 키 `ndm_*` 17개, 전부 `manual`(서버 범위 메트릭 쿼리 규칙). 규칙마다 라벨 `ndm=<키에서 ndm_ 뺀 이름>`을 달아 아래 억제 규칙이 맞춘다. 그룹은 `device`(+ `interface`·`direction`·부품 라벨). 수집 상태 템플릿은 `item` 라벨을 NDM 항목 7개로 걸러 DB 상태와 겹치지 않는다.
- 히스테리시스: 기존 `recover.threshold`·`recover.for`로 회복 임계를 따로 둔다.
- 기본 억제 규칙(`inhibition_rules`, 관리자가 고칠 수 있음, V036가 고정 id로 넣음):
  1. 장비 다운 → 같은 `device`의 다른 NDM 알림 전부.
  2. 링크 다운 → 같은 `interface`의 사용률·오류·폐기·속도 저하 알림.
  3. SNMP 무응답 → 같은 `device`의 건강·인터페이스 지표 알림(값이 안 들어오는 동안).
- 토폴로지 억제: 상위 장비(`depends_on`, 전이 깊이 ≤ 8)가 다운이면 하위 장비 다운 알림을 억제하고 `inhibited_by`에 상위 알림을 남긴다. 지금 억제 규칙은 같은 라벨 값만 비교하므로 관계 기반 매칭을 알림 엔진에 더해야 한다(PM 결정, 18장 PD-4).
  - 구현(PD-4): V036의 기본 억제 4번째 행(고정 id `6e646d00-0000-4000-8000-000000000004`, 원천 `ndm=device_down`, 대상 `ndm` ∈ {`device_down`, `snmp_unresponsive`}, `equal` 없음)을 알림 엔진이 관계 규칙으로 다룬다: 라벨 조건에 더해 대상 `device`가 원천 `device`에 관리자 의존 관계(`ndm_dependencies` `admin`, ≤ 8단계)로 매달려 있어야 억제한다(`RoutingConfig.DeviceRelation`, NDM 쪽 `NdmTopology`가 장비 표시 이름 기준 상위 집합을 메모리에 두고 15초마다·의존 관계 변경 직후 갱신). 관계가 없으면(네트워크 모니터링 없음) 이 규칙은 아무것도 억제하지 않는다. 관리자가 다른 억제 규칙처럼 끄거나 조건을 고칠 수 있다(같은 id면 관계 조건 유지).
- 권장 규칙 적용(11장 `recommended-rules`): 템플릿은 `manual`이라 자동으로 생기지 않는다. 관리자 API가 17종의 생성 여부와 `show_hint`(장비 ≥ 1이고 권장 16종 중 없는 것 ≥ 1)를 주고, 적용하면 권장 16종(선택 트랩 템플릿 제외)의 서버 범위 규칙을 한 번 만든다(이미 있거나 만들었다 지운 템플릿은 `exists`로 건너뜀).
- 국내 NMS 관행 대응: 중복 이벤트 억제는 알림 엔진의 그룹·억제와 트랩 60초 묶음이 맡는다. SMS 등 채널은 알림 채널 설계 몫이다.

## 11. API 초안

모두 `/api/v1`. 조회는 가시성 규칙(13 SEC-124)을 따른다. 수집 문자열은 `x-argos-untrusted`.

| 메서드·경로 | 내용 |
|---|---|
| `GET /network/summary` | 장비 수(상태별), 다운 장비, 중요 링크 다운, 1시간 트랩 수, 수집 오류 |
| `GET /network/devices` | 목록. `q`, `namespace`, `vendor`, `type`, `state`, `team`, `tag`, `sort`, `limit` ≤ 200, `cursor` |
| `GET /network/devices/{entityId}` | 기본 정보, 상태, 프로필, 최근 지표 요약, 가용률 24h·7d·30d |
| `GET /network/devices/{entityId}/interfaces` | `monitored=true\|false\|all`, `state`, `critical`, `sort`(index·name·status·utilization·traffic·errors: 수치 정렬은 마지막 계산의 in·out 중 큰 값), 커서. 행마다 마지막 계산 `rates`(bps·사용률·pps·오류·폐기 %, 4분 넘게 묵으면 null) |
| `GET /network/devices/{entityId}/hardware` | entPhysical 트리, 센서 현재값 |
| `GET /network/devices/{entityId}/neighbors` | LLDP·CDP 이웃, 매칭된 Argos 장비 링크 |
| `GET /network/devices/{entityId}/events` | `ndm_event`, 시간 범위, `interface`(그 인터페이스만). 트랩 요약은 트랩 API |
| `GET /network/devices/{entityId}/monitoring` | 항목별 상태·사유·힌트·마지막 성공·소요·요청 수·varbind 수·배치 크기 |
| `GET /network/interfaces/{entityId}` | 인터페이스 상세, 가용률 24h·7d·30d(= 1 − `snmp_if_link_down` 평균). 상태 이력은 events의 `interface` |
| `GET /network/traps` | `from`·`to`(기본 최근 24시간, 범위 ≤ 90일), `device`, `severity`, `q`(숫자 OID면 접두사, 아니면 이름 부분 일치), `match`(8.4 방식), `unmatched=true`(미매칭만), `limit` ≤ 500(기본 100), `cursor`. 최신순, 보이는 장비의 트랩만. 미매칭(`unmatched=true`·`match=unmatched`)은 관리자만, 그 밖은 403 |
| `GET /network/traps/{id}` | id = 행의 UUIDv7. 헤더 필드 + v1 필드 + varbind 표(OID, 이름, 형식, 값) + 정의 설명·참조. 장비를 못 보면 404 |
| `GET /network/profiles` | 프로필 목록·출처·적용 장비 수·오류 |
| 차트 | 기존 `POST /metrics/query` |

관리 API(관리자):

| 메서드·경로 | 내용 | 감사 |
|---|---|---|
| `POST/PUT/DELETE /admin/network/devices[/{id}]` | 단건. `teams`(팀 UUID ≤ 16, 생략 = 그대로, 빈 목록 = 해제, 없는 팀 400 `teams: not_found`), 응답 `teams[{id, name}]` | `NDM_DEVICE_CREATED/UPDATED/DELETED`(before·after에 팀 id 목록) |
| `POST /admin/network/devices/import` | CSV ≤ 500행, `dry_run`. 머리 줄 `address,port,namespace,name,credential,profile,tags,teams`(`teams`는 선택, 팀 이름 `a;b`, 대소문자 무시, 없는 팀은 dry run에서도 그 줄 `team_not_found`) | `NDM_DEVICE_IMPORTED` |
| `POST /admin/network/devices/test` | 3.5 | `NDM_DEVICE_TESTED` |
| `GET/POST/PUT/DELETE /admin/network/credentials[/{id}]` | 쓰기 전용 비밀 | `NDM_CREDENTIAL_*` |
| `GET/POST/PUT/DELETE /admin/network/discovery/ranges[/{id}]` | 7장. `port`(1~65535, 기본 161: 탐색 포트이자 찾은 장비의 포트) | `NDM_DISCOVERY_RANGE_*` |
| `POST /admin/network/discovery/ranges/{id}/run`, `GET …/runs` | 실행·결과 | `NDM_DISCOVERY_RUN` |
| `POST /admin/network/profiles/reload` | 4.5 | `NDM_PROFILE_RELOADED` |
| `GET/PUT /admin/network/traps/settings` | 켜기(재기동 없이 소켓 열기·닫기), 보존 7~90일(`MODIFY TTL`, 실패하면 경고 `retention_not_applied`), 엔진 ID·리스너 상태·최근 1시간 수·`source_rewritten` 비율 표시, 개인정보 모드 4종(`ndm.privacy`, `if_alias`·`trap_varbinds`는 `off` 불가) | `NDM_TRAP_SETTINGS_CHANGED`(대상 `setting` `ndm.trap`) |
| `GET/PUT /admin/network/traps/overrides` | 전체 교체(≤ 2,000행): 숫자 OID마다 심각도 또는 무시(둘 중 하나 이상). 다음 트랩부터 적용 | `NDM_TRAP_SETTINGS_CHANGED`(대상 `setting` `ndm.trap_overrides`, 행 수 + 앞 100행) |
| `GET /admin/network/traps/unmatched-sources` | 미매칭 출발지 상위 `limit`(1~100, 기본 20): 주소, 수, 마지막 시각, 마지막 OID(서버 메모리, 재기동 때 비움) | — |
| `PUT /admin/network/interfaces/{entityId}` | 감시·속도·중요·묶음 덮어쓰기 | `NDM_INTERFACE_OVERRIDE` |
| `GET/PUT /admin/network/devices/{id}/dependencies` | 상위 장비 | `NDM_DEPENDENCY_CHANGED` |
| `GET /admin/network/recommended-rules`, `POST …/apply` | 권장 알림 규칙 상태·적용(10장) | 적용: 만든 규칙마다 `RULE_CREATED` |

## 12. 화면

> 네트워크 영역 메뉴(현황 `/network`·장비 `/network/devices`·인터페이스·토폴로지·이벤트·전산실·성능 분석)와 트랩 화면 합치기는 `docs/26` 3장(ADR-0011 C-327)이 이 절을 고쳐 쓴다. 12.2 표의 `/network`(장비 목록)는 `/network/devices`로, `/network/traps`는 이벤트 화면의 트랩 필터로 옮긴다.

### 12.1 위치

- 영역 `infrastructure`(지금 숨김, C-293)를 연다. 메뉴 "네트워크"(PM 결정, 18장 PD-6).
- 전체 현황에 네트워크 상태 한 줄(다운 장비·중요 링크 다운·수집 오류).
- 갱신: 15초 폴링(v1은 WebSocket 없음).

### 12.2 화면 목록

| 경로 | 내용 |
|---|---|
| `/network` | 요약 타일(장비·다운·경고·중요 링크 다운·1시간 트랩), 장비 표(상태, 이름, 주소, 벤더·모델, 유형, 프로필, CPU, 메모리, 가동 시간, 인터페이스 up/전체, 응답 ms, 마지막 수집, 팀), 필터·정렬 |
| `/network/devices/:id` 개요 | 상태, 기본 정보, CPU·메모리·응답·ping 차트, 사용률 상위 인터페이스 5, 최근 이벤트·트랩, 열린 알림, 가용률 |
| 〃 인터페이스 탭 | 상태, 이름, 별칭(마스킹), 속도, in/out 사용률·bps, 오류율, 폐기율, 마지막 변경, 중요 표시, 감시 안 함 사유 |
| 〃 하드웨어 탭 | 부품 트리, 센서·팬·PSU·모듈 상태 |
| 〃 이웃 탭 | LLDP·CDP 표, Argos 장비 링크, 의존 관계 제안 |
| 〃 이벤트 탭 | 상태 이벤트 + 트랩 |
| 〃 메트릭 탭 | 범용 메트릭 탐색(엔터티 고정) |
| 〃 설정 탭(관리자) | 자격 증명, 주기, 프로필 고정, 인터페이스 규칙, 팀(이름 표시 + 팀 다중 선택·저장), 상위 장비 |
| 〃 수집 상태 탭 | 항목별 상태·사유·힌트(3.6) |
| `/network/interfaces/:id` | bps in/out, 사용률, pps, 오류·폐기, 상태 타임라인, 플랩, 속도, 가용률 |
| `/network/traps` | 목록·필터·상세(varbind 표: OID, 이름, 형식, 값) |
| `/network/profiles` | 프로필 목록, 출처, 적용 장비, 오류, 다시 읽기(관리자) |
| 관리 | 장비 등록(단건·CSV 미리보기, 폼의 팀 다중 선택 ≤ 16), 자격 증명, 발견, 트랩 설정(엔진 ID 복사), 의존 관계 |
| 관리 › 팀(`/admin/teams`) 데이터베이스 탭 아래 | 그 팀에 배정된 장비 수(`GET /network/devices?team=<이름>&limit=1`의 `meta.total`)와 목록 링크 `/network?team=<이름>`, 읽기 전용(배정은 장비 쪽). `/network`는 URL `team`(팀 이름)이 있으면 상단 팀 필터 대신 그 팀으로 요청한다 |

- 가용률 = 1 − `snmp_device_down` 1분 롤업 평균(24시간·7일·30일).
- 문자열은 en 원본 + ko i18n. 수집 문자열은 텍스트로만, `title` 속성에 넣지 않는다.
- 화면별 필수 요소 기준(`docs/05` 2장)에 "네트워크 장비"를 더하는 것은 UI 갈래가 제안한다.

## 13. 보안

`docs/06` G3 절 SEC-120~124의 요약이다(단계 G2, 18장 PD-12).

| ID | 요구 |
|---|---|
| SEC-120 | 커뮤니티·v3 비밀은 `SecretField` 봉투, API 쓰기 전용, 로그·감사·진단 번들·오류 본문에 0. 범위 밖 주소로 보내지 않는다 |
| SEC-121 | 읽기 전용: GET·GETNEXT·GETBULK만. SET 경로 없음(ArchUnit). OID는 프로필·트랩 정의에서만, 임의 walk API 없음 |
| SEC-122 | 네트워크 범위: 등록 장비 주소와 발견 대역에만 보낸다. 루프백·링크 로컬·멀티캐스트·브로드캐스트·미지정 주소 거부. 발견 크기·속도 상한. 변경 감사 |
| SEC-123 | 트랩 리스너 남용: 디코드 전 레이트 리밋·크기 상한, 모르는 송신자 무응답, 현지화 레이트 리밋, inform 증폭 없음, 메모리 상한 |
| SEC-124 | 개인정보·표시·가시성: 14장 기본값, 텍스트 렌더, 팀 가시성 |

가시성(PM 결정, 18장 PD-5):

- 네트워크 장비는 관리자, 앱 범위가 `all`인 사용자, 장비가 배정된 팀의 구성원이 본다. 배정은 장비 쪽(관리 API·CSV·설정 탭)에서 하고 카탈로그에 즉시 반영된다(재적재 대기 없음).
- 인터페이스·트랩·이벤트는 장비를 따른다. 미매칭 트랩은 관리자만 본다.

## 14. 개인정보

| 필드 | 분류 | 기본 | 모드 |
|---|---|---|---|
| sysContact | 개인정보 가능(담당자 이름·전화·이메일) | **수집 안 함** | `off`·`masked`·`plain` |
| sysLocation | 개인정보 가능 | 마스킹 | `masked`·`plain`·`off` |
| ifAlias | 개인정보 가능(고객명·회선 번호·사람 이름) | 마스킹 | `masked`·`plain` |
| LLDP·CDP 원격 포트 설명 | 개인정보 가능 | 마스킹 | ifAlias와 같은 설정 |
| 트랩 varbind 값 | 개인정보 가능(사용자 이름·IP·자유 문자열) | 마스킹(기존 Masker 정규식), `sensitive` 정의는 `****` | `masked`·`plain` |
| sysName·sysDescr | 내부 | 수집 | untrusted 표시 |

- 마스킹은 저장 전에 한다. 모드를 `off`로 바꾸면 다음 인벤토리 수집 때 저장값을 지운다.
- varbind 안 IP 주소는 v1에서 남긴다(장애 분석에 필요). 개인정보 삭제 API의 IP 삭제는 `ndm_trap`의 varbind 값에 그 IP가 든 행도 지운다(18장 AS-7).
- `docs/02` 데이터 분류표에 행을 더했다.

## 15. 의존성과 라이선스

| 대상 | 범위 | 라이선스 | 비고 |
|---|---|---|---|
| `org.snmp4j:snmp4j:3.13.2` | 서버 배포물 | Apache-2.0 | 실행 의존성 없음, Java 9+. POM 라이선스 이름이 "Apache 2"라 `allowed-licenses.json` 이름 대응이 필요할 수 있다. jar의 NOTICE 유무를 확인해 `THIRD-PARTY-NOTICES`에 반영 |
| SNMP4J-SMI-PRO, AgentX, Model, CLT | **금지** | 상용·GPL | 빌드 검사로 좌표 차단 |
| SNMP4J-Agent | 쓰지 않음 | Apache-2.0 | 시험용 가짜 에이전트는 core의 `CommandResponder`로 직접 만든다(3.8.3에 CVE-2026-39006) |
| JNA | 조건부(ICMP PoC 채택 시) | Apache-2.0 / LGPL-2.1 이중 → Apache-2.0 선택 | 18장 PD-7 |
| snmpsim·pysnmp | 시험 이미지만 | BSD-2-Clause | `docs/licenses/dev-only.md` |
| net-snmp 도구(snmptrap 등) | 시험 이미지만 | BSD 계열 | 〃 |
| pysmi 등 MIB 컴파일러 | 개발자 손 작업만(쓸 경우) | BSD | 〃 |

- 트랩 송신(알림 채널 SNMP 트랩, 다른 설계 담당)도 같은 SNMP4J core를 쓴다. 두 기능이 버전·래퍼를 공유하도록 어댑터 패키지를 함께 쓴다.
- 서버 전용 의존성이라 에이전트 셰이딩 규칙과 무관하다.

## 16. 시험과 완료 조건

### 16.1 시험 도구

| 도구 | 쓰임 |
|---|---|
| JVM 안 가짜 에이전트 `FakeSnmpAgent`(testFixtures, SNMP4J core `CommandResponder`) | 결정적 시험: 넘침, 재부팅, 재번호, tooBig, 타임아웃, 느린 응답, 잘못된 PDU, 시간 창 |
| 자체 snmpsim 이미지 `test/ndm/snmpsim` | 우리가 빌드(`build.sh`, 베이스 `python:3.12.16-slim-bookworm` 다이제스트 고정, snmpsim 1.3.0·pysnmp 7.1.35 등 `pip --require-hashes`·휠만). 녹화마다 v2c 커뮤니티·v3 컨텍스트 이름 = 프로필 이름. v3 사용자 13명(인증 6종 × AES, 암호 6종 × SHA-1(Blumenthal `AES192BLMT`·`AES256BLMT`, Cisco `AES192`·`AES256`), authNoPriv 1). 암호 사용자가 SHA-1인 이유: 지역화 키 20바이트가 AES-192·256 키보다 짧아 키 확장이 실제로 쓰이고 Blumenthal·Cisco 사용자가 서로 다른 키가 된다(SHA-256이면 32바이트라 확장이 없어 둘을 구별할 수 없다), 사용자 이름 = Argos 설정 이름(`priv-aes256-cisco` 등). 비밀번호는 실행 때 파일·환경 변수로 주입, 이미지·명령줄·로그에 없음(snmpsim은 info 수준에서 USM 키를 찍으므로 error 수준만). uid 10001, UDP 1161 |
| net-snmp `snmptrap`·`snmpinform` | 같은 시험 이미지, 독립 구현의 트랩 송신 |
| 합성 녹화 `test/ndm/recordings/*.snmprec` | 자체 생성기(testFixtures `io.argos.server.testing.snmp.recording.SyntheticRecordings`)가 프로필 정의와 시드(307)로 만든 값. 내장 프로필마다 1개. Apache-2.0, 파일 머리와 폴더 README에 SPDX·자체 생성 표기. 주소는 RFC 5737 문서용, MAC은 로컬 관리, 엔진 ID는 PEN 32473 |
| 생성기 시나리오 | `generate(profile, seed, scenario, step)`(60초 간격): `STEADY`(카운터 증가), `COUNTER32_WRAP`(포트 1의 32비트 카운터가 step 0→1에 넘침), `REBOOT`(step 1 전에 재시작: sysUpTime 감소·engineBoots +1·카운터 재시작), `RENUMBER`(step 1부터 ifIndex +100, 이름 그대로), `LINK_DOWN`(포트 2가 step 1에 oper down). 메모리 세션 `MapSnmpSession`으로 네트워크 없이 엔진에 넣을 수 있다 |

- 시험은 루프백 주소의 가짜 에이전트·snmpsim 게시 포트를 쓴다. SEC-122는 루프백을 막으므로 개발 빌드 전용 키 `argos.testing.ndm-allow-loopback=true`(릴리스 빌드는 무시, 기존 `argos.testing.*` 규칙)로만 푼다.
- LibreNMS(GPL) 녹화와 Datadog 녹화는 가져오지 않는다(PM 결정).
- 사내 장비·사내 IP에 연결하는 시험은 두지 않는다. 시험 주소는 루프백과 컨테이너 네트워크뿐이다.

### 16.2 프로필 적합성

- 내장 프로필마다 합성 녹화가 있다.
- 시험은 녹화에서 프로필의 모든 지표가 값을 내는지(죽은 OID 0), OID가 숫자인지, `source` 표기가 있는지, 매칭 충돌이 없는지 본다.
- 저장소에 MIB 원문이 없는지 검사한다.

### 16.3 사람 확인

| 항목 | 이유 |
|---|---|
| Linux Docker IPv4 게시 포트의 트랩 출발지 보존 | 호스트 네트워크 구성 의존 |
| 실제 장비 상호운용(벤더별 v3·AES 확장) | 시험 장비 없음. 공개 문서·현장 보고로 |
| ICMP 데이터그램 소켓(Docker Engine, Podman, Kubernetes) | 런타임 sysctl 의존 |

### 16.4 벤치

- `ndmBench`(가칭): 가짜 장비 N대(포트 여러 개), 인터페이스 24, 60초. 1,000대 목표.
- 보고: 워커 사용률, 폴링 지연 p99, CPU, 힙, 스레드, 소켓, 시리즈 수, 점/초. 13 §7.1 장비에서만 판정, 그 밖은 INVALID.

### 16.5 완료 조건

- 1장 "Argos v1" 열 전부가 시험 ID에 묶여 통과한다(`docs/18` A.27).
- 3.2 표의 프로토콜 12종이 snmpsim 상호운용 시험을 통과한다.
- 6.3 규칙 1~8과 6.4 표 전 칸이 단위 시험으로 검증된다.
- 트랩 남용 시험(T-SEC-119)에서 다른 장비 트랩 처리 지연 ≤ 5초, 힙 증가 상한 안.
- 내장 프로필 전부 적합성 통과, MIB 원문 0.
- SEC-120~124 시험 통과. 지금 단계는 G2다(코드가 없어 Gate 1 보안 카탈로그 T-SEC-93을 깨지 않으려고). 구현이 끝나면 M으로 올리고 `test/security/sec-gate1.tsv`에 행을 더한다(18장 PD-12).
- 벤치 보고서(INVALID라도) 첨부.

## 17. 마이그레이션 번호·구현 갈래·범위

### 17.1 번호

| 저장소 | 번호 | 내용 |
|---|---|---|
| PostgreSQL | V034 | 자격 증명, 장비, 장비 팀, 설정 키 |
| PostgreSQL | V035 | 인터페이스, 하드웨어, 이웃, 의존 관계 |
| PostgreSQL | V036 | 발견 |
| PostgreSQL | V037 | 트랩 덮어쓰기 |
| ClickHouse | V009 | `ndm_trap` |
| ClickHouse | V010 | `ndm_event`. CH `schema/`는 001부터 연속이어야 하고 서버 기동 때 검사하므로(`MigrationCatalog`) 실제 파일 번호는 착지 순서의 다음 빈 번호를 쓴다(ADR-0011 C-307 구현 결정, 공유 메모: JP0-JDBC V008, TRAP `ndm_trap` V009, CORE `ndm_event` V010) |

### 17.2 갈래

순서: **PM 계약 → (CORE ‖ PROFILES) → TRAP → UI**. TRAP은 계약의 `DeviceDirectory`가 있으면 CORE와 겹쳐 시작할 수 있다. UI는 CORE API가 서면 시작한다.

| 갈래 | 범위 | 시험 ID |
|---|---|---|
| PM 계약 | `spi.snmp` 인터페이스, `EntityKind`·`RelationKind` 추가, 예약 태그, `DeviceDirectory`, 프로필 YAML 스키마, SNMP4J 의존성·잠금·라이선스 대응, 번호 배정 | — |
| NDM-CORE | 실행기, SNMP4J 어댑터, 자격 증명, 장비 API, 수집 항목 7개, 프로필 엔진, 지표 계산, 엔터티, 발견, 알림 템플릿·기본 억제, 자기 메트릭, 감사, PG V034~V036(의존 관계는 V035), CH V010 `ndm_event` | T-SV-300~339, T-SEC-115~118 |
| NDM-PROFILES | 내장 프로필·트랩 정의 YAML, 벤더 표, 합성 녹화 생성기·녹화, snmpsim 이미지, 적합성 시험 | T-SV-350~359 |
| NDM-TRAP | 리스너, 디코드 전 방어, 인증·현지화, inform, v1 변환, 매칭, 중복 묶음, CH V009, PG V037, 트랩 API, Compose 오버레이 | T-SV-340~349, T-SEC-119 |
| NDM-UI | 12장 화면, i18n, E2E, XSS 시드, 가시성 | T-E2E-ndm-*, T-UI-ndm-*, T-SEC-120 |

### 17.3 v1과 v1.x

| v1 | v1.x |
|---|---|
| 1장 "Argos v1" 열 전부, 토폴로지 지도·전산실 보기(`docs/25`, C-322) | syslog 수신, NetFlow·sFlow, NCM, Network Path, Geomap |
| | LLDP 이웃 자동 추가, ifAlias 구문 해석(회선·고객 태그) |
| | MAC·ARP·라우팅 테이블, PoE·LAG 멤버·OSPF·VPN 터널 상세 |
| | 원격 수집기(namespace 단위)·수집기 이중화 |
| | 가용률·회선 사용률 보고서 내보내기, 호스트 ↔ 스위치 포트 연결 |
| | GUI 프로필 편집기·walk 도구, 트랩 WebSocket 푸시, v1 폴링, 호스트 이름 등록, 5초 주기 |

## 18. 미결·가정

### 18.1 PM 결정(2026-12-08 확정)

아래 12개는 ADR-0011 C-307 (13)으로 정했다. 제안과 다른 것은 PD-7 하나다: v1은 새 의존성 없이 SNMP 응답과 운영자 지정 포트 TCP 확인만 쓰고, ICMP는 서버 JDK를 다음 LTS로 올린 뒤 FFM으로 넣는다(v1.x). PD-4 토폴로지 억제는 v1에 넣는다.

| # | 항목 | 제안 |
|---|---|---|
| PD-1 | DSN-17-04 예외: 트랩용 UDP 게시 포트(선택 오버레이) | 오버레이 `compose.snmp-traps.yaml`, 기본 꺼짐, `smoke.sh`는 오버레이가 켜졌을 때만 포트 허용 |
| PD-2 | 예약 태그 추가 `device`, `device_namespace`, `device_vendor`, `device_type`, `interface` | 추가. 억제 규칙의 같은 라벨 비교에 필요 |
| PD-3 | 상한: 엔터티(인터페이스 별도 100,000), 메트릭 전체 시리즈 200,000 → 600,000 | 둘 다 상향, 벤치로 메모리 확인. 안 올리면 v1 규모 목표를 장비 약 300대로 낮춘다 |
| PD-4 | 토폴로지 억제(관계 기반 억제 매칭) | 알림 엔진 확장. 안 하면 v1은 같은 라벨 억제만 |
| PD-5 | 네트워크 장비 가시성(관리자·`all` 범위·배정 팀) | 채택 |
| PD-6 | `infrastructure` 영역 공개, 메뉴 "네트워크" | NDM-UI 시작 때 공개 |
| PD-7 | ICMP 수단: JNA(지금) 대 서버 JDK 22+ 이전 후 FFM | PoC 뒤 결정. 그전 기본은 `auto`(불가 시 UNKNOWN) |
| PD-8 | 트랩 WAL: 메모리 60초 버퍼로 충분한지, 수집 WAL을 재사용할지 | v1 메모리 버퍼, 드롭 계수·화면 경고. WAL은 v1.x |
| PD-9 | 1m 롤업 이중 저장(60초 시리즈) | 우선 그대로 두고 저장량 벤치. 필요하면 원본 보존을 이름 접두별로 |
| PD-10 | SNMP4J 라이선스 이름 대응("Apache 2"), NOTICE 처리 | 계약 단계에서 처리 |
| PD-11 | 자기 메트릭 이름을 12 §9.4에 추가 | 계약 단계에서 처리 |
| PD-12 | SEC-120~124 단계: 지금 G2, 구현 완료 때 M으로 올릴지 | 각 갈래 완료 때 M + `sec-gate1.tsv` 행 추가 |

### 18.2 가정

| # | 가정 |
|---|---|
| AS-1 | 서버는 한 노드가 통합 실행기를 돈다(지금 구조). 다중 노드 분산은 원격 수집기(v1.x)와 함께 |
| AS-2 | Compose 브리지에서 장비 폴링의 출발지는 Docker 호스트 주소다(SNAT). 장비 ACL에 호스트 주소를 넣으라고 설치 문서에 쓴다 |
| AS-3 | `namespace`는 v1에서 라벨이다. 같은 주소를 다른 namespace로 등록하면 같은 장비를 두 번 폴링한다. 화면이 경고한다 |
| AS-4 | SNMP4J 3.13.2의 클래스 이름은 3.12.2 javadoc 기준으로 적었다. 계약 단계에서 실제 jar로 확인한다 |
| AS-5 | 장비 다운 감지 시간 목표: 약 2분(도달성 15초 × 2회 + 알림 1분). 측정은 E2E에서 |
| AS-6 | 장비는 IP 주소로만 등록한다. 호스트 이름(DNS)은 v1.x |
| AS-7 | 개인정보 삭제 API의 IP 삭제 범위를 `ndm_trap`까지 넓히는 것은 기존 삭제 경로에 테이블 하나를 더하는 수준이다 |
| AS-8 | 트랩 송신 채널(다른 설계)과 SNMP4J 버전·어댑터를 공유한다. 충돌 시 이 문서의 어댑터 경계(2.4)를 따른다 |
| AS-9 | 인터페이스 식별을 이름 기준으로 하는 것(5.6)은 Datadog과 다르다. 이름이 바뀌는 장비는 새 인터페이스로 보인다 |

## 출처

조사 기록 `ndm-research.md`의 출처 중 이 문서가 기댄 것.

- Datadog NDM: https://docs.datadoghq.com/network_monitoring/devices/setup/ , https://docs.datadoghq.com/network_monitoring/devices/snmp_metrics/ , https://docs.datadoghq.com/network_monitoring/devices/profiles/ , https://docs.datadoghq.com/network_monitoring/devices/snmp_traps/ , https://docs.datadoghq.com/network_monitoring/devices/ping/ , https://docs.datadoghq.com/network_monitoring/devices/topology/ , https://docs.datadoghq.com/network_monitoring/devices/troubleshooting/ , https://raw.githubusercontent.com/DataDog/datadog-agent/main/pkg/collector/corechecks/snmp/internal/report/interface_bandwidth_usage_rate.go , https://github.com/DataDog/integrations-core/tree/master/snmp/assets/monitors
- SNMP 표준: https://www.rfc-editor.org/rfc/rfc3411.html , https://www.rfc-editor.org/rfc/rfc3414.html , https://www.rfc-editor.org/rfc/rfc3418.html , https://www.rfc-editor.org/rfc/rfc3826.html , https://www.rfc-editor.org/rfc/rfc7860.html , https://www.rfc-editor.org/rfc/rfc2863.html , https://www.rfc-editor.org/rfc/rfc2790.html , https://www.rfc-editor.org/rfc/rfc4293.html , https://www.rfc-editor.org/rfc/rfc6933.html , https://www.rfc-editor.org/rfc/rfc3433.html , https://www.rfc-editor.org/rfc/rfc4273.html , https://www.rfc-editor.org/rfc/rfc1628.html , https://www.rfc-editor.org/rfc/rfc3805.html , https://datatracker.ietf.org/doc/draft-blumenthal-aes-usm
- AES 키 확장 차이: https://community.cisco.com/t5/network-management/snmpv3-aes192-256-key-localization-not-done-via-aes-draft/td-p/2954763
- SNMP4J: https://repo1.maven.org/maven2/org/snmp4j/snmp4j/3.13.2/snmp4j-3.13.2.pom , https://www.agentpp.com/download.html , https://javadoc.io/static/org.snmp4j/snmp4j/3.12.2/org.snmp4j/org/snmp4j/security/package-summary.html , https://javadoc.io/static/org.snmp4j/snmp4j/3.12.2/org.snmp4j/org/snmp4j/security/nonstandard/package-summary.html , https://nvd.nist.gov/vuln/detail/CVE-2026-39006
- 시험 도구: https://github.com/lextudio/snmpsim , https://docs.lextudio.com/snmpsim/documentation/command-line-options , https://www.net-snmp.org/about/license.html
- 보안 지침: https://cisa.gov/ncas/alerts/TA17-156A , https://media.defense.gov/2026/Jul/09/2003959459/-1/-1/0/CSI_REDUCING_RISK_OF_SNMP_ABUSE.PDF , https://www.cisco.com/c/en/us/support/docs/ip/simple-network-management-protocol-snmp/7270-ipsnmphighcpu.html
- Docker 출발지 주소: https://www.github.com/docker/docs/issues/17312 , https://forums.docker.com/t/source-ip-replaced-by-docker-network-gateway-ip-when-we-receive-udp-packets/68759 , https://blog.ipspace.net/kb/DockerSvc/40-userland-proxy/
- 벤더 OID 참조: https://oidref.com/ (프로필별 `ref` 필드), https://www.iana.org/assignments/enterprise-numbers/
