# Argos 토폴로지 지도와 전산실 보기 설계

상태: **초안 v0.1 (PM, 2026-12-09)**. 결정은 `docs/adr/0011-integrated-monitoring.md`의 C-322다. 사용자 지시(2026-12-09): "장비 모니터링은 토폴로지나 전산실 형태로 대시보드 화면을 구성할 수 있게 기능을 구현하자." 장비 수집은 `docs/24-network-device-monitoring.md`(NDM)를 그대로 쓰고, 이 문서는 그 위에 얹는 보기와 편집, 대시보드 구성만 다룬다. `docs/24` 17.3의 v1.x 항목 "토폴로지 지도"를 이 문서로 v1에 당긴다.

## 0. 범위와 기준

- 목표: 관제실 벽 화면과 장애 대응 때 "어디가 끊겼고, 무엇이 영향을 받고, 그 장비가 어느 전산실 어느 랙에 있는가"를 한 화면에서 본다(장애 대응 가치 우선).
- 세 가지를 만든다.
  1. **토폴로지 지도**: LLDP·CDP 이웃으로 장비 사이 연결을 자동으로 그리고, 상태와 링크 사용률을 색으로 보인다. 자동 배치와 수동 배치(저장)를 함께 쓴다.
  2. **전산실 보기**: 상면도(전산실 격자 위 랙·구조물 배치)와 랙 실장도(U 단위 앞·뒤 장착, 장비 상태·핵심 지표·포트 패널).
  3. **대시보드 구성**: 사용자 정의 대시보드(F-U15)에 위젯 4종을 더하고, 관제(TV) 모드로 벽 화면에 띄운다.
- 기준: Datadog NDM Device Topology Map과 대시보드 TV 모드의 깊이, 국내 NMS 관제 관행(랙 실장도·상면도·토폴로지 관제 화면)을 함께 맞춘다. 상용 제품의 아이콘·그림·문구는 참고만 하고 복사하지 않는다. 장비 그림은 벤더 무관한 자체 도형이다.

| 기능 | Datadog | 국내 NMS 관행 | Argos v1 |
|---|---|---|---|
| 장비 토폴로지 지도(LLDP·CDP 자동 연결) | 있음(자동) | 수동 배치 + 자동 연결 | 자동 연결 + 자동 배치 + 수동 배치 저장 |
| 장비·링크 상태 색 | 장비 상태 | 장비·링크 색, 링크 굵기 | 장비 상태·열린 알림, 링크 다운·고사용률 색, 속도별 굵기 |
| 링크 상세 | 양 끝 인터페이스 | 양 끝 트래픽 | 양 끝 인터페이스·상태·bps·사용률·오류, 1시간 차트 |
| 미등록 이웃 | 표시 | 일부 | 점선 노드, 관리자에게 등록 바로가기 |
| 여러 지도 | 필터로 | 지도 여러 개 | 저장 지도 ≤ 100개, 범위 필터 |
| 상면도 | 없음 | 있음 | 격자 상면도, 랙·구조물, 랙 상태 색 |
| 랙 실장도 | 없음 | 있음 | U 단위 앞·뒤, 장비 상태·핵심 지표, 스위치 포트 패널 |
| 대시보드 위젯 | 있음 | 관제 화면 편집 | 지도·상면도·랙·상태판 위젯 4종 |
| 관제(TV) 모드 | 있음 | 있음 | 전체 화면, 대시보드 순환, 끊김 표시 |

- 하지 않는 것(v1):
  - 배경 이미지 업로드(파일 업로드 면이 생기고 SVG는 XSS 위험. v1.x에 PNG·JPEG만 검토)
  - 지리 지도(Geomap), 경로 추적(Network Path), L3 라우팅 토폴로지
  - 호스트 ↔ 스위치 포트 자동 연결(`docs/24` 17.3 v1.x 그대로). 랙에는 호스트·DB 엔터티를 손으로 넣을 수 있다
  - 3D 보기, 전력·온도 열지도(센서 값은 장비 지표로만 본다), 자산 관리 필드(구매일·보증)

## 1. 데이터 모델 (PostgreSQL V040)

모두 `argos` 스키마. 수집 데이터가 아니라 운영자가 넣는 배치 정보다. 각 행에 `version`(낙관적 잠금)과 `created_at`·`updated_at`·`updated_by`를 둔다.

| 표 | 주요 열 | 규칙 |
|---|---|---|
| `facility_sites` | `id`, `name`(≤ 64, 유일), `description`(≤ 256) | 사이트(건물·센터) |
| `facility_rooms` | `id`, `site_id`(삭제 시 연쇄), `name`(≤ 64, 사이트 안 유일), `grid_cols`(4~60), `grid_rows`(4~40), `notes`(≤ 256) | 전산실. 한 칸은 랙 하나 크기 |
| `facility_racks` | `id`, `room_id`(연쇄), `name`(≤ 32, 전산실 안 유일), `u_height`(1~60, 기본 42), `numbering`(`bottom_up` 기본·`top_down`), `x`·`y`(칸), `w`·`h`(1~2칸), `facing`(`N`·`E`·`S`·`W`, 앞면 방향), `notes` | 같은 전산실에서 랙·구조물이 겹치면 400 |
| `facility_structures` | `id`, `room_id`, `kind`(`aisle`·`door`·`ups`·`cooling`·`pillar`·`pdu`·`other`), `label`(≤ 32), `x`·`y`·`w`·`h` | 상면도 구조물. 상태 없음. 랙·다른 구조물과 겹치면 400(통로 위 문처럼 겹쳐 그리고 싶으면 칸을 나눈다, VIEWS-SERVER 결정) |
| `facility_rack_items` | `id`, `rack_id`(연쇄), `u_start`(≥ 1), `u_size`(1~20), `face`(`front`·`rear`·`full`), `entity_id`(엔터티 참조, 엔터티가 지워지면 NULL), `deleted_entity_id`(지워진 엔터티의 옛 id, 트리거가 채움), `label`(≤ 64, 엔터티가 없으면 필수), `kind`(`device`·`patch_panel`·`blank`·`pdu`·`other`), `notes` | 같은 면(또는 `full`)에서 U가 겹치면 400, 랙 높이 밖이면 400. 엔터티 병합(관리자 별칭)에서는 항목이 살아남는 엔터티로 옮겨 간다 |
| `topology_maps` | `id`, `name`(≤ 64, 유일), `description`, `scope`(JSON: `teams[]`·`namespaces[]`·`device_types[]`·`tags[]`·`devices[]` ≤ 500·`include_unmanaged`·`include_dependencies`·`util_threshold`(50~99, 기본 80)), `layout`(JSON: 노드 id → [x, y], ≤ 600개), `layout_mode`(`auto`·`manual`) | 저장 지도. "전체" 지도는 저장하지 않는 가상 지도다 |

- 상한: 사이트 ≤ 50, 전산실 ≤ 200, 랙 ≤ 2,000, 구조물 ≤ 2,000, 장착 항목 ≤ 20,000(랙당 ≤ 120), 지도 ≤ 100. 넘으면 400 `limit_exceeded`(`detail`에 어떤 상한인지).
- 랙 항목이 참조하는 엔터티 종류: `network_device`, `host`, `database`. 엔터티가 지워지면 항목은 남고(`entity_id` NULL, `deleted_entity_id` = 옛 id, `entities` AFTER DELETE 트리거) 화면에 "삭제된 대상"(`target: deleted`)과 마지막 이름(`label`이 비어 있으면 지울 때 채움)을 보인다. 카탈로그에서 아직 지워지지 않았지만 보이지 않는 엔터티도 `deleted`로 답한다.
- 상위 id(`site_id`·`room_id`·`rack_id`)는 만든 뒤 바꿀 수 없다(400 `immutable`). 옮기려면 지우고 다시 만든다. 격자·랙 높이를 줄여 안의 랙·구조물·항목이 밖에 남으면 400(`outside_grid`·`outside_rack`).
- 동시 편집: 쓰기 요청은 `version`을 함께 보낸다. 다르면 409 `version_conflict`. 화면은 다시 읽고 무엇이 바뀌었는지 알린다.
- 데이터 분류(02 분류표에 추가): 이름·설명·라벨·메모는 운영자 입력 텍스트다. 개인정보로 보지 않지만 텍스트로만 렌더하고(6장), 진단 번들에는 개수만 넣는다.

## 2. 토폴로지 그래프

### 2.1 노드와 링크

- **노드**: 범위 안의 Argos 장비(`network_device` 엔터티). 상태는 `/network/devices`와 같은 원천이고, 열린 알림 수와 `device_type`·벤더·주소·전산실 위치(있으면)를 함께 준다.
- **미등록 노드**: `ndm_neighbors`에서 원격 장비가 Argos 장비와 매칭되지 않은 이웃. 키는 원격 섀시 id다. 이름은 LLDP·CDP가 보낸 sysName(수집 문자열, 신뢰 안 함)이다. 지도 범위의 `include_unmanaged`가 켜져 있을 때만 넣는다(기본 켜짐).
- **물리 링크**: `ndm_neighbors` 행에서 만든다.
  - 수집을 끈 장비(`enabled = false`)의 이웃 행은 쓰지 않는다(ADR-0011 C-345 (5)): 노드는 남지만 그 장비가 본 링크와 미등록 이웃은 그리지 않고, 그 장비의 `neighbors_stale`도 세우지 않는다. 끄기 전 마지막 LLDP 행이 지도에 영영 남던 문제를 막는다. 다른 장비가 그 장비를 본 링크(상대편이 켜져 있으면)는 그대로 그린다. 다시 켜면 다음 계산(캐시 15초)부터 보인다.
  - 키는 (장비 A:인터페이스, 장비 B:인터페이스)를 정렬한 쌍이다. 양쪽에서 본 같은 링크는 하나로 합치고, 한쪽만 본 링크는 `observed: one_side`로 표시한다.
  - 같은 두 장비 사이의 평행 링크(LAG 구성원 등)는 묶음 링크 하나로 그리고 구성원 수와 최악 상태를 보인다. 클릭하면 구성원 표가 펼쳐진다.
- **링크 상태**(우선순위 순):
  1. `down`: 감시하는 한쪽 끝이라도 admin up·oper down
  2. `high_util`: 어느 끝이든 in·out 사용률이 지도의 `util_threshold` 이상(인터페이스 탭과 같은 마지막 계산값)
  3. `ok`: 감시하는 끝이 있고 문제 없음
  4. `unknown`: 감시하는 끝이 없음(미등록 장비 쪽만 있거나 인터페이스를 감시하지 않음)
- **의존 관계**: `ndm_dependencies`(`depends_on`)는 물리 링크가 없는 쌍에만 점선 화살표로 그린다(`include_dependencies`, 기본 켜짐).
- **신선도**: 이웃 표는 15분 주기다(`snmp_topology`). 장비마다 마지막 이웃 수집 시각을 주고, 주기의 3배를 넘으면 그 장비의 링크에 "오래됨"을 표시한다.

### 2.2 가시성과 상한

- 사용자가 볼 수 없는 장비(SEC-124 가시성)는 노드에서 빠지고, 그 장비와의 링크도 빠진다. 응답 본문의 `hidden_devices`에 개수만 준다(범위 필터에 맞는 숨은 장비 + 범위 안 장비와 연결된 숨은 장비). 그 장비가 이웃으로 보고한 이름·섀시 id로 미등록 노드를 만들지도 않는다.
- 저장 지도의 범위(`devices`)와 배치(`layout`)에 숨은 장비 id가 있으면 지도 그래프·상세·목록에서 빼고 `hidden_devices`로만 센다. 그 사용자가 지도를 바꿔도(PUT) 숨은 장비의 범위·좌표는 그대로 남는다(보지 못한 것을 지우지 않는다, VIEWS-SERVER 결정).
- 노드 ≤ 600(등록 500 + 미등록 100), 링크 ≤ 2,000. 넘으면 이름순으로 자르고 `truncated = true`.

### 2.3 배치

- 배치 계산은 화면(TypeScript 순수 함수, 결정적)이 한다. 서버는 그래프와 저장된 위치만 준다.
- 자동 배치(계층형):
  - 층은 의존 관계 깊이로 정한다. 의존 관계가 없으면 `device_type` 순서(라우터·방화벽 → 코어 스위치 → 스위치 → 무선·기타 → 미등록)로 정한다.
  - 층 안 순서는 무게중심법 2회로 교차를 줄인다. 같으면 이름순이다(같은 입력이면 같은 그림).
  - 노드가 200개를 넘으면 네임스페이스별로 묶어 격자로 채운다.
- 수동 배치: 편집 권한(6장)이 있으면 노드를 끌어 놓고(격자 맞춤) 저장한다. 저장된 위치가 없는 새 장비는 자동 배치 자리에 놓고 "새 장비" 표시를 붙인다.

### 2.4 API

| 메서드·경로 | 내용 |
|---|---|
| `GET /network/topology` | `map`(지도 id, 없으면 전체) 또는 필터(`team`·`namespace`·`type`·`tag`·`device` 반복, `include_unmanaged`·`include_dependencies`·`util_threshold`). 응답 `data: {nodes[], links[], dependencies[], hidden_devices, truncated, as_of, util_threshold, map}`(초안의 `meta{…}`는 다른 목록 API의 `meta`와 헷갈려 본문으로 옮겼다, VIEWS-SERVER 결정). 15초 서버 캐시(사용자 가시성 집합 + 범위가 키). 필드 전체는 `docs/14` 4.28 |
| `GET /network/topology/links/{linkId}` | 링크 상세: 양 끝 인터페이스(감시 여부·상태·속도·bps·사용률·오류), 묶음 구성원 |
| `GET /network/topology/maps`, `GET …/maps/{id}` | 저장 지도 목록·상세 |
| `POST/PUT/DELETE /network/topology/maps[/{id}]` | 편집 권한. 감사 `TOPOLOGY_MAP_CHANGED` |

- 성능 예산: 노드 500·링크 2,000에서 응답 ≤ 300ms(캐시 미스, 목표 하드웨어). 링크 사용률은 인터페이스 탭이 쓰는 마지막 계산값을 그대로 읽는다(ClickHouse 새 조회 없음).

## 3. 전산실 보기

### 3.1 상면도

- 전산실 격자에 랙과 구조물을 그린다. 랙 칸에는 이름과 상태 색(장착 항목의 최악 상태: 다운 > 경고 > 알 수 없음 > 정상, 빈 랙은 회색)을 칠하고, 다운·경고 수 배지를 단다. 랙 앞면 방향은 작은 표시로 보인다.
- 구조물은 회색 사각형과 라벨이다. 통로 라벨(`aisle`)은 글자만 보인다.
- 랙을 누르면 옆 패널에 랙 실장도가 열린다. 상면도 머리에는 전산실 전체의 상태별 장비 수가 나온다.

### 3.2 랙 실장도

- 앞면·뒷면 두 열을 나란히 그리고 U 번호를 붙인다(`numbering` 따라 아래→위 또는 위→아래). `full` 항목은 두 열에 같은 높이로 그린다.
- 항목 블록: 이름(엔터티 이름 또는 라벨), 왼쪽 상태 띠, 핵심 지표 한 줄. 지표는 서버가 종류별로 골라 준다.
  - `network_device`: CPU %, 메모리 %, 온도 최대(센서 지표가 있으면), 인터페이스 up/전체, 열린 알림 수. 원천은 NDM 실행기의 마지막 값(장비 목록과 같음)
  - `host`: CPU %, 메모리 %, 디스크 최대 %, 인스턴스 수. 원천은 범용 메트릭 저장소의 최근 10분(`system_cpu_usage_ratio`, `system_memory_used_bytes`/`total`, 마운트별 `system_disk_used_bytes`/`total`의 최대)과 그 호스트에서 도는 인스턴스(`RUNS_ON`)
  - `database`: 수집 상태(수집 대상 건강, 대상이 없으면 `not_monitored`), DB 부하(최근 10분 `db_active_sessions` 합), 차단 세션 수(`db_blocked_sessions`)
  - 원천이 없는 지표는 null이다(0으로 채우지 않는다). 상태 규칙: 장비 down → down, unresponsive → warning, up + 활성 알림 → warning, up → ok, 그 밖 unknown / 호스트 인스턴스 없음 → unknown, 전부 DOWN → down, UP 아닌 것이 있으면 warning / DB 연결 불가·critical 대상 → down, warning 대상 → warning, 대상 없음 → unknown
- 스위치를 고르면 **포트 패널**을 보인다. 인터페이스를 ifIndex 순서로 칸에 놓고(최대 96칸, 넘으면 "+n") up·down·admin down·감시 안 함을 색으로 구분한다. 칸을 누르면 인터페이스 화면으로 간다. 데이터는 기존 `GET /network/devices/{id}/interfaces?monitored=all`이다.
- 장비 화면 머리에 "위치: 사이트 / 전산실 / 랙 / U"와 "지도에서 보기" 링크를 더한다.

### 3.3 편집

- 편집 권한(6장)이 있으면 상면도에서 랙·구조물을 추가하고 끌어 옮기고 방향을 돌린다. 랙 실장도에서는 장비를 검색해(볼 수 있는 `network_device`·`host`·`database`) 넣거나 라벨 항목(패치 패널·블랭크·PDU·기타)을 넣고 U를 끌어 옮긴다. 겹침과 높이 초과는 화면에서 막고 서버가 다시 검사한다.
- CSV 가져오기(장비가 많을 때): 머리 줄 `site,room,rack,u_start,u_size,face,entity,label,kind`. `entity`는 엔터티 id, 장비 이름 또는 주소, 호스트 이름, DB 이름이다(같은 이름이 둘이면 `entity_ambiguous`). ≤ 2,000행, `dry_run`으로 줄마다 결과(생성·갱신·오류 사유)를 먼저 보인다. 없는 사이트·전산실(20×10)·랙은 만들고(랙은 빈 칸 첫 자리에 42U로), 이미 있는 항목은 같은 (랙, 면, U 시작)이면 갱신한다. 볼 수 없는 엔터티는 없는 것과 같은 `entity_not_found`, 숨은 항목 자리의 갱신은 `hidden_item`이다. 이름 비교는 대소문자를 무시한다.

### 3.4 API

| 메서드·경로 | 내용 |
|---|---|
| `GET /facility/sites` | 사이트와 전산실 목록, 전산실마다 랙 수·상태별 장비 수 |
| `GET /facility/rooms/{id}` | 격자, 랙(상태·배지), 구조물, 상태별 장비 수 |
| `GET /facility/racks/{id}` | 랙 속성과 항목(상태·핵심 지표·엔터티 링크). 볼 수 없는 엔터티는 6장 규칙 |
| `GET /facility/locate?entity={id}` | 그 엔터티가 장착된 자리(없으면 빈 목록, ≤ 50). 없거나 볼 수 없는 엔터티는 404 |
| `POST/PUT/DELETE /facility/sites·rooms·racks·structures·items[/{id}]` | 편집 권한, `version` 필수(생성 제외, PUT은 본문·DELETE는 `?version=`). 감사 `FACILITY_CHANGED`(대상 종류·id·전후 요약). 숨은 항목(6장)의 PUT·DELETE는 404 |
| `POST /facility/import` | CSV, `dry_run`(생략하면 적용). 감사 `FACILITY_IMPORTED`(행 수·결과 수, 사유 `dry_run`·`applied`) |
| `GET /status-grid` | 상태 격자 위젯의 데이터(4.1). `kind`, 필터, `sort` → 상태별 개수와 타일 ≤ 500 |

필드·오류 이름 전체는 `docs/14` 4.28에 있다.

## 4. 대시보드 위젯과 관제 모드

### 4.1 위젯

사용자 정의 대시보드 정의(서버 `DashboardDefinitions`, 화면 `definition.ts`)에 4종을 더한다. 참조한 대상이 지워지면 위젯은 "삭제됨" 상태를 보이고 대시보드는 그대로 열린다.

| 형식 | 옵션 | 최소 크기(열 × 행) |
|---|---|---|
| `network_topology` | `map`(지도 id 또는 `all`), `labels`(`always`·`auto`·`never`), `problems_only` | 6 × 4 |
| `facility_room` | `room`(전산실 id) | 4 × 3 |
| `facility_rack` | `racks`(1~4개), `face`(`front`·`rear`·`both`) | 3 × 4 |
| `status_grid` | `kind`(`network_device`·`database`·`host`), 필터(`team`·`namespace`·`type`·`tag`, `namespace`·`type`은 `network_device`만), `sort`(`problems_first`·`name`) | 3 × 2 |

- 위젯은 보기 전용이고 15초마다 갱신한다. 노드·랙·타일을 누르면 해당 화면으로 간다.
- `status_grid`는 상태별 개수 머리와 타일(≤ 500개, 넘으면 "+n")이다. 장비·DB·호스트를 한 판에 보는 관제용이다. 데이터는 새 API `GET /status-grid`(`docs/14` 4.28)이고 상태 규칙은 랙 항목과 같다. `namespace`·`type`은 장비에만 있어서 다른 종류에 주면 API는 400 `not_applicable`, 위젯 정의는 저장 때 `not_for_source`로 거부한다.
- 위젯 4종은 높이 8행까지 허용한다(다른 위젯 4). 지도·랙은 높이가 필요하다.
- 대시보드 템플릿 "Network operations"(관제용): 네트워크 요약 수치, 토폴로지 지도, 장비 상태판, 열린 알림, 사용률 상위 인터페이스(`metric_query`).

### 4.2 관제(TV) 모드

- `/dashboards/:id?tv=1`: 셸(메뉴·머리)을 숨기고 대시보드만 화면 가득 보인다. 사용자가 누르면 브라우저 전체 화면으로 바꾼다.
- 순환: `/dashboards/tv?ids=<id>,<id>…&interval=<초>`(30~600, 기본 60)로 대시보드 여러 개를 차례로 띄운다.
- 화면 구석에 시계, 마지막 갱신 시각, 연결 끊김 띠(갱신이 2회 연속 실패하면)를 둔다. 마우스가 3초 움직이지 않으면 커서를 숨긴다.
- 테마(ADR-0011 C-324, `docs/15` §13.2 "관제 표현"): 뷰어의 테마 선택이 "시스템"이면 관제 모드(키오스크 포함)는 어두운 테마로 연다. 뷰어가 밝게·어둡게를 골랐으면 그것을 따르고, 저장된 선택은 바꾸지 않는다. 바탕은 `--color-canvas`라 위젯 카드가 떠 보이고, 구석 막대의 제목·시계는 20px 700이다.
- 세션: 기존 세션 수명 규칙을 그대로 따른다. 이 문서는 보안 정책을 바꾸지 않는다. 벽 화면이 규칙 때문에 로그아웃되면 로그인 화면으로 가고, 다시 로그인하면 같은 TV 주소로 돌아온다. 관제용 장시간 세션이 필요해지면 별도 ADR로 정한다.

## 5. 화면 위치

> 토폴로지·전산실은 네트워크 영역 메뉴 항목이 된다(`docs/26` 3장, C-327). 전산실 편집(3.3)은 편집 세션·일괄 저장·랙 열·템플릿·끌어 그리기로 바뀐다(`docs/26` 4장, C-328). 토폴로지에는 영향 범위·수동 링크·지도 주석이 더해진다(`docs/26` 3.3).

- 인프라 영역 "Network" 메뉴 아래 화면 안 탭으로 둔다: 장비(지금 목록), **토폴로지**(`/network/topology`, `/network/topology/:mapId`), **전산실**(`/network/facility`, `/network/facility/rooms/:roomId`, `/network/facility/racks/:rackId`). 메뉴를 더하는지는 1366×768 한 화면 규칙(`docs/24` C-307 NDM-UI (1))을 지키는 범위에서 UI 갈래가 정한다.
- 갱신: 15초 폴링. 시간 범위는 "지금"이다(과거 시점 재생은 v1.x).
- 1366×768에서 지도·상면도는 화면 안에 맞추고, 랙 실장도는 세로 스크롤만 허용한다. 두 테마, en·ko.
- 색만으로 상태를 전하지 않는다(모양·글자 함께, 접근성). 상태 색은 15 §13.1 시각 규칙을 따른다.

## 6. 보안

| ID | 요구 | 시험 |
|---|---|---|
| SEC-131 | 지도·사이트·전산실·랙·항목의 이름·설명·라벨·메모와 LLDP·CDP 원격 이름은 텍스트로만 렌더한다. SVG도 `<text>`의 텍스트 노드로만 넣고 `innerHTML`·`dangerouslySetInnerHTML`을 쓰지 않는다. XSS 시드 순회(T-SEC-62)가 새 경로를 모두 방문한다 | T-SEC-131 |
| SEC-132 | 가시성: 볼 수 없는 장비는 지도에서 빠지고(개수만), 저장 지도의 범위·배치에서도 빠진다(교체해도 남음). 랙에서는 "숨김" 블록으로만 보인다(이름·주소·상태·지표 없음, 바꾸기·지우기·`locate`는 404). 위젯·TV 모드·CSV 가져오기 결과도 같다. 가져오기는 볼 수 없는 엔터티를 `entity_not_found`로 답한다(존재를 알리지 않음). 상세 행은 `docs/06` G5 | T-SEC-132 |
| SEC-133 | 편집 권한은 OPERATOR·ADMIN이다. VIEWER의 쓰기는 403. 모든 쓰기는 감사 기록(`TOPOLOGY_MAP_CHANGED`·`FACILITY_CHANGED`·`FACILITY_IMPORTED`)을 남기고, 상한과 검증은 서버가 강제한다. 파일 업로드 면(이미지)은 없다 | T-SEC-133 |

## 7. 시험과 완료 조건

- 서버 통합 시험(실제 PostgreSQL·ClickHouse, mock 금지) T-SV-400~419:
  - 그래프: 양쪽 관측 합치기, 한쪽 관측, 미등록 노드, 묶음 링크, 의존 관계 점선, 가시성 제외와 `hidden_devices`, 링크 상태 4종(인터페이스 상태·사용률), 상한과 `truncated`, 신선도
  - 전산실: 생성·수정·삭제, 겹침·높이 검증, `version_conflict`, 엔터티 삭제 뒤 항목 유지, 종류별 상태·지표, `locate`, CSV dry run·적용·갱신, 상한
  - 대시보드 정의: 새 위젯 4종 검증(옵션·크기), 삭제된 참조
- 화면 시험(Vitest) T-UI-400~429: 자동 배치 결정성, 링크 상태 색·모양, 편집기 겹침 방지, 랙 번호 두 방향, 포트 패널, 위젯 4종, TV 모드(순환·끊김 띠·커서).
- E2E(T-E2E-topo-*, T-E2E-facility-*): E2E 스택의 snmpsim 장비 사이에 LLDP 이웃이 보이도록 녹음 데이터를 더한다(자체 작성). 지도·상면도·랙·위젯·TV 모드를 페이지가 받은 응답과 같은 질문의 API로 대조한다. 필수 요소 `required/topology.yaml`·`facility.yaml`은 처음부터 실행 상태로 둔다.
- 보안: T-SEC-131~133(위 표), 권한 매트릭스(contractTest)에 새 경로.
- 성능 참고값: 노드 500·링크 2,000 첫 그리기 ≤ 1초, 끌기·확대 중 프레임 ≤ 32ms(노트북 값은 INVALID 참고).

## 8. 구현 갈래

| 갈래 | 범위 |
|---|---|
| VIEWS-SERVER | V040, 그래프·전산실·지도 서비스와 API, 대시보드 위젯 4종 서버 검증, 감사 이벤트, 데이터 분류표, OpenAPI 재생성, 통합·보안 시험. 먼저 DTO·컨트롤러 골격과 OpenAPI를 내고 "API 준비됨"을 알린다 |
| VIEWS-UI | 토폴로지·전산실 화면과 편집기, 장비 화면 위치 줄, 위젯 4종, 템플릿, TV 모드, i18n, Vitest, E2E와 snmpsim LLDP 녹음, required YAML, XSS 순회 계획 |

PostgreSQL 마이그레이션은 착지 순서로 번호를 받는다(C-28 빈칸 없음). 이 갈래는 V040을 쓴다. 같은 시기 다른 갈래가 먼저 착지하면 다음 번호로 옮긴다.
