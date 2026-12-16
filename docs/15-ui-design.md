# Argos UI 설계

| 항목 | 내용 |
|---|---|
| 문서 번호 | 15 |
| 문서 버전 | 0.1 (초안) |
| 작성일 | 2026-10-23 |
| 상태 | 설계 검토 중 |
| 만족시키는 요구 | F-U01~F-U21, N-14, S-01~S-18(화면 흐름), D-06·D-07·D-18·D-19·D-20(표시 규칙), SEC-40·43·44·46·60~64, O-A05·O-P03, 05 문서 2.0~2.11 |
| 의존 문서 | 02 아키텍처(§4.4, §6.3, §7, DSN-02-18·20·21), 14 API, 12 서버(WS), 16 보안(CSP·쿠키), 05 벤치마크 2장 |
| 이 문서에 의존하는 문서 | 14 API(응답 필드), 18 테스트(E2E 하네스), 19 빌드(pnpm·번들 검사) |

## 1. 범위와 원칙

이 문서는 `ui/`의 기술 스택, 정보 구조, 상태·URL 모델, 공통 컴포넌트, XLog 캔버스, 화면별 사양, 실시간 클라이언트, 인증·보안 구현, i18n, 디자인 토큰, 성능 예산, 테스트 전략을 정한다. Claude Code가 UI WO 하나를 받았을 때 이 문서와 05 문서 2장만으로 구현할 수 있어야 한다.

UI 설계 원칙(01 문서 5.2 원칙 7 "사용성"의 구체화)

| 원칙 | 의미 |
|---|---|
| URL이 진실이다 | 공유 가능한 모든 상태(앱·환경·시간·종류·필터·선택·탭)는 URL에 있다. 메모리 상태는 URL의 파생물이거나 일시적(연결 상태·접힘)이다 |
| 시간 범위는 하나다 | 화면·차트·XLog·딥링크가 같은 전역 시간 상태를 바꾼다 |
| 모든 값은 다음 화면으로 이어진다 | 목록 → 상세, 상세 → 통계, 표의 값 → 필터, 차트의 점 → 목록 |
| 숨기지 않는다 | 드롭·결측·샘플링·수집 중단·마스킹·"프로파일 미수집" 사유를 화면에 표시한다(D-06·D-07·D-18·D-19) |
| 수집 데이터는 신뢰하지 않는다 | 서비스 이름·SQL·예외·헤더·user_id 등 서버에서 온 문자열은 텍스트 노드로만 그린다(SEC-60) |
| 빈 화면은 다음 행동을 말한다 | 로딩·빈·에러 상태 문구에 "무엇을 하면 되는지"를 넣는다 |

## 2. 기술 스택과 폴더 구조

### 2.1 스택 결정

| 영역 | 선택 | 버전 기준 | 이유 |
|---|---|---|---|
| 프레임워크 | React 18+ (착수 시 안정 최신), TypeScript `strict` | | 함수 컴포넌트·훅만 사용. 클래스 컴포넌트 금지 |
| 빌드 | Vite, pnpm(workspace `ui`) | | 라우트 단위 코드 스플리팅, `vite-plugin-checker`(tsc·eslint) |
| 라우팅 | React Router(data router, `createBrowserRouter`) | | 로더로 URL 스키마 검증·초기 데이터 프리페치 |
| 서버 상태 | TanStack Query | | 캐시 키 = URL 상태. 실시간 토픽은 `setQueryData`로 병합 |
| 클라이언트 상태 | Zustand(일시 상태 전용: WS 연결 상태, 사이드바 접힘, 토스트) | | URL에 있는 것은 Zustand에 두지 않는다 |
| 컴포넌트 | Ant Design 6 (`ConfigProvider` + `csp={{ nonce }}`) | 6.7.0(React 19 공식 지원 최신 메이저, MIT, C-169 (2)·C-193 (1)) | 폼·모달·메뉴·관리 화면. 데이터 표는 자체 `DataTable`(TanStack Table) |
| 표 | TanStack Table + TanStack Virtual | | 정렬·열 필터·열 선택·값 클릭 필터·가상 스크롤을 한 컴포넌트로 |
| 시계열 차트 | uPlot | | 10만 점 시계열, 커서 동기화(`sync` 키), 플러그인으로 마커·음영·기준선 |
| 산점도 | 자체 Canvas 2D(`xlog/`) | | 10만 점 16ms, 드래그 선택·히트 테스트·실시간 스크롤은 범용 차트로 불가 |
| 트리·타임라인 | DOM + CSS(가상화) | | 1,000 step 트랜잭션도 60fps. 텍스트 선택·접근성 유지 |
| 스키마 검증 | zod | | URL 상태 복원·WS 프레임·API 응답(생성 클라이언트 보조) |
| API 클라이언트 | OpenAPI 생성(`openapi-typescript` + `openapi-fetch`) | | `fetch` 직접 호출 금지(03 문서 3.3) |
| i18n | i18next + react-i18next, `Intl` 포맷 | | en 원본, ko 번역 |
| 테스트 | Vitest + Testing Library, Playwright, axe-core(E2E 접근성 검사) | axe-core는 MPL-2.0 개발 전용(배포물 제외, `docs/licenses/dev-only.md` `npm:` 행, C-169 (3)) | 03 문서 3.3 |
| 린트 | ESLint(`react/no-danger` error, `i18next/no-literal-string`, 자체 규칙), Prettier | | |
| 폰트·아이콘 | 폰트는 번들하지 않고 설치된 글꼴만 부르는 한글 우선 스택(Pretendard가 설치돼 있으면 그것, 없으면 플랫폼 글꼴, §13.2, OFL-1.1은 허용 목록 밖, C-169 (1)), 아이콘 세트는 번들. 외부 로드 0 | | O-P03. 시각 회귀의 결정성은 다이제스트 고정 Linux Playwright 이미지(`e2e:docker`)로 얻는다 |

### 2.2 폴더 구조

```
ui/
  index.html                      서버가 nonce를 주입해 서빙(16 문서). 외부 리소스 참조 0
  src/
    app/                          App, 라우터, Provider(Query·AntD ConfigProvider·i18n·Auth), 전역 단축키
    routes/                       라우트 트리 정의, 로더(URL 스키마 검증), 레이아웃(Shell·Kiosk·Auth)
    features/
      overview/                   전체 현황
      dashboard/                  앱 대시보드(+ 인스턴스 비교 표)
      xlog/                       XLog 화면(캔버스 컴포넌트는 ../xlog 모듈 사용), 선택 요약, 트랜잭션 목록
      transaction/                트랜잭션 상세(타임라인·호출 트리·SQL·외부·에러·STACK·비교)
      trace/                      트레이스 뷰
      active/                     액티브 트랜잭션
      stats/                      서비스·SQL·외부 호출·에러 통계 + 상세
      instance/                   인스턴스 목록·상세(지표·환경·명령·덤프 뷰어)
      alerts/                     규칙·채널·이력·통계
      admin/                      앱·인스턴스·승인 대기·토큰·설정 변경·킬 스위치·사용자·감사·개인정보·라이선스·정보
      auth/                       로그인, 설치 마법사, 비밀번호 변경
      search/                     전역 검색(ID 조회·텍스트)
    components/                   공통 UI: DataTable, StatTile, StatusBadge, TimeRangePicker, FilterChipBar,
                                  SafeText, SafeLink, CodeBlock, EmptyState, ErrorState, KindFilter, EnvSelect, AppSelect
    charts/                       TimeSeriesChart(uPlot 래퍼), 플러그인(markers, gapShading, baseline, clickMenu, cursorSync)
    xlog/                         XLogCanvas, XLogBuffer(TypedArray), renderer, hitIndex, selectionSummary
    realtime/                     WsManager, topics, 병합 리듀서, 연결 상태 스토어
    api/                          생성 타입(generated/schema.ts만), 손코드 래퍼(openapi-fetch + csrf·401·에러 정규화), 쿼리 키 팩토리, zod 응답 보조, exportCsv.ts
    state/                        urlState(스키마·파서·직렬화·훅), timeRange, uiStore(Zustand)
    i18n/                         설정, locales/en/*.json(원본), locales/ko/*.json, 용어표 적용 가이드
    styles/                       tokens.css(디자인 토큰), antd-theme.ts(토큰 매핑), global.css
    utils/                        format(숫자·시간·바이트·기간), ids(tx_id → ts 복원), shortcuts
                                  (CSV 요청은 api/exportCsv.ts, 서버 내보내기만, C-193 (1))
  e2e/                            Playwright: fixtures(데모 시드), specs/<screen>.spec.ts, hooks(xss·csp·console), screenshots/
  public/                         없음(모든 자산은 번들). favicon은 inline data
```

규칙: `features/<screen>` 안에서만 그 화면의 컴포넌트·훅을 정의한다. 두 화면 이상이 쓰면 `components/`로 올린다. `api/generated/`는 손으로 수정하지 않는다(CI가 재생성 diff 0 검사).

## 3. 정보 구조와 내비게이션

### 3.1 라우트 트리

| 경로 | 화면 | 역할 | 비고 |
|---|---|---|---|
| `/login` | 로그인 | 공개 | `?next=` 복귀 경로(같은 출처 경로만 허용) |
| `/setup` | 설치 마법사 | 공개(설정 토큰 필요) | 관리자 존재 시 404 |
| `/` → `/live` | 실시간 관제(ADR-0011 C-329) | 조회자+ | 로그인 후 기본 화면(C-329 (1), 그 전에는 `/overview`). `apps`·`lines`·`color` 키, §9.24 |
| `/overview` | 전체 현황(F-U17) | 조회자+ | 전체 현황 영역의 두 번째 항목, 주소 그대로 |
| `/apps/:appId/dashboard` | 앱 대시보드(F-U01, F-U20) | 조회자+ | |
| `/apps/:appId/xlog` | XLog + 목록(F-U02) | 조회자+ | `sel=` 선택 영역 |
| `/apps/:appId/transactions/:txId` | 트랜잭션 상세(F-U02) | 조회자+ | `?ts=` 힌트 선택, `tab=`. 앱 범위 경로가 정본(C-166) |
| `/tx/:txId` | 트랜잭션 딥링크 별칭 | 조회자+ | 트랜잭션의 앱을 조회해 `/apps/:appId/transactions/:txId`로 바꾼다(`ts`·`tab`·`compare`와 전역 키 유지, C-166) |
| `/traces/:traceId` | 트레이스 뷰(F-U03) | 조회자+ | `?ts=` 힌트(없으면 최근 24h) |
| `/apps/:appId/active` | 액티브 트랜잭션(F-U04) | 조회자+ | 항상 실시간 |
| `/apps/:appId/stats/services`, `/services/:serviceId` | 서비스 통계·상세(F-U05) | 조회자+ | |
| `/apps/:appId/stats/sql`, `/sql/:sqlId` | SQL 통계·상세(F-U06) | 조회자+ | |
| `/apps/:appId/stats/external`, `/external/:hostId` | 외부 호출 통계·상세(F-U05) | 조회자+ | |
| `/apps/:appId/stats/errors`, `/errors/:groupId` | 에러 분석·그룹 상세(F-U07) | 조회자+ | |
| `/apps/:appId/instances`, `/instances/:instanceId` | 인스턴스 목록·상세(F-U08) | 조회자+ (명령 탭은 운영자+) | `tab=metrics|env|commands|dumps` |
| `/apps/:appId/map` | 애플리케이션 맵(F-U11, S) | 조회자+ | |
| `/alerts` | 알림 이력(전 앱)(F-U09) | 조회자+ | 앱 선택 시 `?app=` 필터 |
| `/alerts/rules`, `/alerts/rules/:ruleId`, `/alerts/rules/new` | 규칙 목록·편집(F-U09) | 운영자+ | |
| `/alerts/routing` | 알림 라우팅: 통지 정책·억제 규칙(C-274) | 조회자+(읽기), 운영자+(변경) | 탭은 화면 상태(URL 없음) |
| `/alerts/channels` | 채널(F-U09) | 운영자(선택)·관리자(URL 변경) | |
| `/admin/apps`, `/admin/instances` | 앱·인스턴스 관리(F-U10) | 운영자(조회)·관리자(변경) | `/admin/instances?tab=collection` 수집 상태 순위 |
| `/admin/pending` | 승인 대기(F-U10, F-S30) | 관리자 | 운영자 메뉴에 없음(14 §4.14·16 §7.10과 같음, C-241 (2)) |
| `/admin/tokens` | 토큰(F-U10) | 관리자 | |
| `/admin/config` | 설정 변경·킬 스위치(F-U10, F-S29) | 관리자 | |
| `/admin/users`, `/admin/audit`, `/admin/privacy` | 사용자·감사·개인정보(F-U10) | 관리자 | |
| `/admin/licenses`, `/admin/about` | 오픈소스 라이선스·버전 정보 | 조회자+ | |
| `/reports`, `/reports/:reportId` | 리포트 목록·예약 탭·리포트 보기(F-S12, C-275) | 조회자+ (예약 변경은 운영자+) | `?tab=reports\|schedules`, `app`, `allApps`, `rkind`. §9.17 |
| `/search` | 전역 검색(F-U14) | 조회자+ | `?q=`, `?type=` |
| `/account` | 내 계정(비밀번호 변경·세션) | 조회자+ | |
| `/databases` | 데이터베이스 목록(ADR-0011 C-295 (5)) | 조회자+(목록은 엔터티 가시성 C-289) | `q`(이름·주소, 서버 검색)·`vendor`·`monitoring`. §9.22 |
| `/databases/:entityId` | 데이터베이스 요약(2단계 DBM 탭 전까지) | 조회자+(볼 수 없으면 404) | 엔터티 id는 부호 없는 10진 문자열. §9.22 |
| `/metrics` | 메트릭 탐색(C-295 (2)) | 조회자+ | §9.21 |
| `/admin/integrations` | 관리 › 데이터베이스 모니터링 대상(C-295 (4)) | 관리자 | 메뉴 짧은 이름 "DB monitoring" |
| `/aws/resources`, `/aws/resources/:entityId` | AWS 리소스 목록·리소스 하나(ADR-0011 C-347) | 조회자+(엔터티 가시성 = 연결의 팀, 볼 수 없으면 404) | `q`(서버 검색)·`namespace`·`account`. 메뉴 항목은 보이는 리소스가 있을 때만. §9.25 |

모든 화면은 **영역**(전체 현황·APM·데이터베이스·인프라·로그·알림·대시보드·관리, ADR-0011 C-293, `routes/areas.ts`)에 속한다: 메뉴 항목은 그 영역 묶음에, 상세·편집 화면은 영역만 가진다(그 영역 묶음을 펼쳐 두고 상단 바의 엔터티 선택을 정한다). 영역 없는 화면은 내 계정·검색·버전 정보·라이선스 넷뿐이다. 모든 `/apps/:appId/*` 라우트는 `AppLayout`(앱·환경 컨텍스트) 아래에 있고, `appId`가 없는 화면(전체 현황·전 앱 알림·관리·검색)은 `GlobalLayout` 아래에 있다. 둘 다 `Shell`(상단 바 + 좌측 메뉴)을 공유하며 `?kiosk=1`이면 `KioskLayout`(상단 바·메뉴 숨김, 자동 갱신 배지만)으로 바뀐다.

### 3.2 상단 바 (Shell 공통)

```
┌──────────────────────────────────────────────────────────────────────────────────┐
│ ◉ Argos (메뉴 폭 남색) │ [● order-api  prod ▾] │ [◀ 최근 15분 ▾ ▶] [● 실시간] │        │ 🔍 트랜잭션 ID · 서비스 · SQL (Ctrl K) │ 🔔 3 │ 👤 │
└──────────────────────────────────────────────────────────────────────────────────┘
```

| 요소 | 동작 |
|---|---|
| 영역의 엔터티 선택(ADR-0011 C-293, C-295 (5)) | 상단 바의 같은 자리에 **지금 영역의 엔터티 선택 하나**: APM 영역 화면과 모든 앱 라우트(로그 영역의 로그 화면 포함)는 앱 선택, 데이터베이스 영역은 DB 인스턴스 선택, 그 밖의 영역(전체 현황·알림·대시보드·관리)과 영역 없는 화면은 없음. 환경·조직·시간은 영역과 무관하게 전역으로 남는다(화면이 쓰지 않으면 지금처럼 흐린 비활성 + 이유 툴팁). 묶음의 접근성 이름은 선택에 따라 "Application and environment"·"Database and environment"·"Environment" |
| 앱·환경 선택 | **이어 붙인 한 덩어리**(앱 선택 + 환경 선택, 경계 하나, C-263). 앱 목록은 환경별로 묶는다. 앱 라우트에서는 선택 시 같은 화면·같은 시간 범위로 `appId` 교체(같은 이름의 다른 env 앱으로 이동 포함). APM 영역의 전역 화면(전체 맵·리포트·트레이스)에서는 "모든 애플리케이션"이고 앱을 고르면 그 앱의 대시보드로 간다. 엔터티 선택이 없는 영역에서는 환경 선택만 남아 양쪽 모서리가 둥글다 |
| DB 인스턴스 선택(C-295 (5)) | 앱 선택과 같은 자리·폭·모양(이어 붙인 환경 선택, 고르면 강조색). 첫 항목 "모든 데이터베이스"(→ `/databases`), 나머지는 이름순 DB(이름 + 주소, SafeText, `title` 없음) → `/databases/:entityId`, 둘 다 전역 키 유지. 목록은 `GET /api/v1/entities?kind=database&limit=200`(조직 필터 `team=`, 조직 목록이 온 뒤 요청). 200개가 한 번에 다 오면 브라우저에서 거르고, 더 있으면 입력이 서버 검색(`q`, 마지막 입력 300ms 뒤)이 되고 목록 아래 "처음 200개만 보입니다. 입력하면 전체에서 찾습니다". 고른 DB가 목록에 없으면 그 DB 조회로 이름을 채운다 |
| 조직 필터(C-284 (3)) | 조직이 하나라도 있으면 앱 선택 왼쪽에 "모든 조직 / 내 조직 / 조직 이름" 선택(검색 가능, 조직 이름은 SafeText). 뷰어별 선택(`localStorage` `argos.ui.teamFilter`), 저장한 선택이 없으면 내 조직이 볼 수 있는 앱을 하나라도 담당하는 조직 구성원은 "내 조직", 아니면 "모든 조직"(앱 없는 조직의 구성원이 빈 화면에서 시작하지 않게. 없어진 조직·조직 없는 "내 조직"은 그 기본값으로, 직접 고른 "내 조직"은 비어도 유지). 범위를 좁히는 선택(조직 필터의 "모든 조직" 밖, 앱 선택의 앱)은 강조색 테두리·바탕·글자로 표시하고, 필터 때문에 빈 전체 현황은 "조직 필터 때문에 비었다"는 문구와 "모든 조직 보기" 버튼을 보인다. 열린 선택 목록은 고른 항목에 체크 표시와 강조색 글자(모든 선택 상자 공통). 앱 선택 목록(지금 연 앱은 남김)·전체 현황(앱 목록·KPI·발화 패널)·전 앱 알림 이력·리포트 목록(앱 지정 없음)을 서버 `team=` 질의로 그 조직의 볼 수 있는 앱으로 좁힌다(범위를 넓히지 않음). 조직 목록이 오기 전에는 이 화면들의 조회를 미뤄 구성원에게 전체 목록이 먼저 비치지 않게 한다 |
| 시간 범위 선택기 | 5장. **이전·[범위 ▾]·다음** 한 덩어리. 프리셋·절대·확대·축소·지금은 펼침 패널과 단축키(`[` `]` `+` `-` `n`)로 |
| 실시간 토글 | `live=1`. 켜지면 초록 바탕·점. 과거 범위를 드래그하면 자동 해제되고 "실시간 재개" 버튼이 선택기 옆에 나타난다 |
| 종류 필터 | 요청(기본)/배치/메시지. 전역 `kind=`(D-20). 상단 바의 작은 세그먼트(관리 화면까지 거의 모든 화면이 쓰므로 자리를 옮기지 않는다, C-263). 배치가 하나도 없는 앱은 비활성 표시 |
| 전역 검색 | `⌘K`/`Ctrl+K`. ID 조회(tx·trace·user·request id) 즉시 이동, 텍스트(서비스명·SQL)는 결과 목록 |
| 발생 중 알림 | 전 앱 FIRING 수. 클릭 → `/alerts?state=firing`. 옆에 소리 상태 단추(🔊/🔇, 가산 C-313): 누르면 이 기기에서만 소리 끄기·켜기(9.9a). 소리가 켜져 있는데 브라우저가 재생을 막고 있으면 "소리 켜려면 누르세요" 알약 |
| 계정 | 역할 표시, 내 계정, 언어(en/ko), 로그아웃 |

### 3.3 좌측 메뉴

**영역 메뉴(ADR-0011 C-293, C-295 (5))**: 위 C-263 묶음을 영역으로 바꿨다. 순서와 항목(역할에 따라 숨김):

| 영역 | 항목 | 비고 |
|---|---|---|
| 전체 현황 | 실시간 관제, 전체 현황 | C-329 (1): 실시간 관제가 첫 항목이라 머리 있는 묶음(그 전에는 항목 하나라 머리 없음) |
| APM | 대시보드, XLog, 액티브, 인스턴스, 애플리케이션 맵, 서비스, 트랜잭션 탐색, SQL, 외부 호출, 에러, 기간 비교, 리포트 | 관제 → 분석 순서 그대로. 상세(트랜잭션·트레이스·서비스·SQL·외부·에러 그룹·인스턴스·리포트 하나)와 전체 맵은 이 영역 |
| 데이터베이스 | 현황(목록), 실시간 세션, 쿼리, 변경, 분석, 권장 사항 | C-326(docs/26 2장). 머리 있는 묶음. DB 하나 `/databases/:entityId`와 그 쿼리·샘플, 옛 탭 주소(`tab=activity|blocking|deadlocks|plans` → 세션·잠금·계획 변경)는 이 영역 |
| 인프라(`infrastructure`) | 개요, 장비, 인터페이스, 토폴로지, 이벤트, 전산실, 성능, 호스트, Kafka 클러스터, AWS 리소스(조건부) | C-325·C-327(docs/26 3장). 장비 하나·인터페이스 하나·지도 하나·방·랙과 옛 주소(`/network?<목록 키>` → 장비, `/network/traps` → 이벤트 트랩 보기)는 이 영역. 호스트(`/hosts`, 호스트 하나 `/hosts/:entityId`)와 Kafka(`/kafka`, 클러스터 하나 `/kafka/:entityId`, 컨슈머 그룹 `/kafka/:entityId/groups/:groupEntityId`)는 C-333·C-335·C-336(docs/27 4장)으로 이 영역 끝에 더했고 Beta 배지. 그 뒤 "AWS 리소스"(`/aws/resources`, 리소스 하나 `/aws/resources/:entityId`, C-347, §9.25)는 보이는 AWS 리소스가 하나라도 있는 사용자에게만 메뉴에 나온다(`screens.ts` `menuWhen: 'awsResources'`, 목록 API를 10분마다 확인, 경로는 언제나 열림). 영역 이름은 "Infrastructure"(ko 인프라). 소제목 묶음은 아직 나누지 않았다(1366×768 메뉴 9항목 맞춤은 `required/networkAreaChecks.ts` `INFRA_AREA_MENU`, CI E2E. 조건부 "AWS 리소스"는 목록에 있되 스택이 AWS 계정을 시드하지 않아 보임 검사에서 뺀다 `INFRA_AREA_CONDITIONAL`) |
| 로그 | 로그 | 항목 하나(앱 화면이라 상단 바는 앱 선택) |
| 알림 | 알림 이력, 장애, SLO, 알림 규칙, 라우팅, 점검 시간, 채널 | |
| 대시보드 | 내 대시보드, 메트릭 탐색 | 사용자 정의 대시보드 하나도 이 영역 |
| 관리 | 애플리케이션, 승인 대기, 에이전트 인스턴스, 통합, 에이전트 토큰, 설정, 사용자, 조직, 감사 로그, 개인정보 | 통합(`/admin/integrations`, 이전 이름 DB 모니터링)은 관리자만. 탭 4개(`tab=databases\|aws\|kafka\|hosts`, 기본 databases): DB 모니터링 대상, AWS 계정(C-334), Kafka 클러스터(C-335), 호스트 에이전트(토큰·호스트·설치 안내, C-336) |

- **항목이 하나뿐인 영역**(지금 역할 기준)은 머리·접기 없이 그 항목만 보인다(1366×768에서 머리 줄을 아낀다). 둘 이상이면 `<section aria-labelledby>` + `h2` 머리의 접기 단추(`aria-expanded`·`aria-controls`).
- **접기(C-325, docs/26 1장)**: 지금 경로가 속한 영역만 항목을 펼치고 다른 영역은 머리만 보인다. 다른 영역 머리를 누르면 그 영역을 잠시 펼치고(하나만), 그 영역 화면으로 가면 그 영역이 지금 영역이 되며, 지금 영역이 바뀌면 잠시 펼친 것은 닫는다. 아무것도 저장하지 않는다(이전의 기본 접힘 `DEFAULT_FOLDED_AREAS`와 `argos.ui.sidebar.groups` 기억은 이 규칙으로 대체). 아래 이전 문장 중 이와 어긋나는 것은 이 줄이 우선한다. 이전: 기본은 알림·관리만 접힘, 지금 화면의 영역(상세 화면 포함)은 항상 펼침(그 화면에서 접은 것은 다른 영역 화면으로 갈 때까지), 사용자가 펼치거나 접은 선택은 `localStorage` `argos.ui.sidebar.groups`(영역 id: `apm`·`alerts`·`dashboards`·`admin` 등, 옛 묶음 id는 무시)에 남는다. 마지막 영역만 접기 단추 위 여백을 둔다.
- **앱 없는 라우트의 앱 화면**: 앱 화면 항목(APM의 앱 화면, 로그)은 같은 자리에 있고, **최근에 연 앱 중 지금 볼 수 있는 첫 앱**(`argos.ui.recentApps`, 앱 목록에 있는 것만)의 같은 화면으로 연결한다(g 단축키와 같은 규칙). 그 앱은 첫 앱 화면 영역 위에 한 줄 "Opens <앱> <환경>"으로 밝힌다(SafeText). 그런 앱이 없으면 지금처럼 흐린 `aria-disabled` 항목이고 안내는 "전체 현황에서 애플리케이션을 고르세요"(전체 현황에 앱 선택이 없으므로 C-271의 문구를 바꿨다).
- **키보드·화면 낭독기**: Tab 순서는 그대로(항목·영역 머리·접기 단추). 메뉴 안에서 ↑/↓는 보이는 항목·머리·"메뉴 접기" 사이를 옮기고 Home/End는 처음·끝, 접힌 영역 머리에서 →는 펼치고 펼친 머리에서 ←는 접으며, 묶음 안 항목에서 ←는 그 영역 머리로 간다. 지금 항목은 `aria-current="page"`, 지금 영역의 머리에는 보이지 않는 "(지금 영역)". 접은 메뉴(아이콘 레일)에서는 모든 항목이 보이고 머리는 글자만(숨은 접기 단추에 포커스가 가지 않게).
- **1366×768**: 머리 28px·항목 28px(+1px)·영역 사이 4px로, 관리자 기준 기본 접힘 상태에서 관리 머리까지 676px(768 − 상단 바 48 − 메뉴 위 여백 8 − 접기 단추 36) 안에 든다(T-UI-157, 두 줄 안내 포함). 지금 영역만 펼친 상태에서 가장 긴 영역(APM 12개, 두 줄 안내 포함)도 역할마다 같은 676px 안에 든다(T-UI-522).
- 아이콘: 데이터베이스 `DatabaseOutlined`(SQL은 `ConsoleSqlOutlined`로 바꿈), 메트릭 탐색 `LineChartOutlined`, DB 모니터링 `MonitorOutlined`, 실시간 관제 `FundProjectionScreenOutlined`.
- **메뉴 표시 설정(ADR-0011 C-332)**: `GET /api/v1/ui/menu`(모든 역할)를 세션마다 한 번 읽고(신선 60초, 재시도 없음) 관리자가 숨긴 영역(`hidden_areas`)과 화면(`hidden_screens`)을 메뉴에서 뺀다. 숨김은 메뉴 표시일 뿐 권한이 아니다: 숨긴 화면도 주소·링크·단축키로 그대로 열리고(라우트를 막지 않음) 그 화면 제목 위에 "This screen is hidden from the menu." 한 줄을 둔다(상황판·TV 모드에서는 없음). 읽기에 실패하면 아무것도 숨기지 않는다(전체 메뉴). 숨길 수 없는 것: 전체 현황·관리 영역, 실시간 관제·전체 현황·관리(`admin-*`) 화면(관리자가 설정을 되돌릴 길을 잃지 않게). 영역을 숨기면 그 화면 전부가 메뉴에서 빠진다.
- **Beta 배지(C-332 (2))**: 응답의 `beta_screens`(서버 기준: 네트워크 영역 전 화면·SLO)와 레지스트리의 `beta: true`(응답 전·실패 때의 기본값)를 합쳐 메뉴 이름 뒤에 작은 외곽선 태그 "Beta"(ko "베타", 상태색 아님)를 붙인다. 아이콘 레일에서는 이름처럼 시각적으로 숨기고 낭독·툴팁에는 남긴다.
- **관리 카드 "메뉴 표시"(C-332 (1))**: 관리 › 설정(`/admin/config`) 아래 앱과 무관한 카드. 영역마다 `fieldset`(영역 체크 = 보임)과 그 메뉴 화면 체크 상자, 숨길 수 없는 영역·화면은 체크된 채 비활성 + "Always shown", 숨긴 영역의 화면은 비활성 + "The whole area is hidden from the menu.". 저장은 `PUT /api/v1/admin/ui/menu`(숨길 수 있는 이름만 정렬·중복 제거, 감사 `UI_MENU_CHANGED`) 뒤 메뉴 질의를 무효화한다. 거부는 이름별(`hidden_screens[i]`·이름 필드)이면 그 상자 옆에, 목록 단위(서버의 `hidden_areas`·`hidden_screens` + `not_hideable`·`invalid_value`·`too_many_values`)면 버튼 아래 문장으로, 그 밖의 실패는 오류 상자로 보이고 고친 내용은 남긴다. 현재 설정을 못 읽으면 "저장하면 덮어씁니다" 안내.

아래는 C-293 전의 묶음 규칙이며, 위 영역 표와 어긋나는 부분은 위가 우선한다.

그룹(C-263): **전체**(전체 현황, 내 대시보드 목록), **관제**(대시보드, XLog, 액티브, 인스턴스, 애플리케이션 맵), **분석**(서비스, 트랜잭션 탐색, SQL, 외부 호출, 에러, 기간 비교, 리포트. 리포트는 앱 없이도 열리는 전역 화면, C-275), **로그**(로그 화면 하나, 분석 그룹의 항목이 아니라 자기 그룹, ADR-0010 C-280 (10). 쓸 수 있는 최근 앱이 없거나 지금 화면이 전체 로그 `/logs`면 항목이 흐려지지 않고 `/logs`를 연다, ADR-0011 C-340), **알림**(이력·장애·SLO·규칙·라우팅·점검 시간·채널, 라우팅은 C-274로 조회자에게도 보임, 장애·SLO·점검 시간 조회는 모든 역할 C-285 (2)·(8)·(9)), **설정**(관리: 역할에 따라 항목 노출, 조직 관리는 관리자만 C-284 (1), 하위는 접기 / 정보). 앱을 고르지 않은 전역 화면에서도 관제·분석 항목은 **같은 자리에 흐리게** 보이고 "앱을 고르면 열립니다" 안내를 둔다(메뉴 구성이 화면마다 바뀌지 않게; 링크가 아니라 `aria-disabled` 항목). 화면마다 아이콘(NavIcon), 접으면 아이콘 레일. 접힘 상태는 `localStorage`(일시 상태, 실패해도 무시). **묶음 접기**(C-283, 가독성 감사 O-03): '전체'를 뺀 모든 묶음 머리가 접기 단추, 기본은 알림·관리만 접힘(알림 이력은 상단 바 종으로도 감), 지금 화면의 묶음은 항상 펼침(그 화면에서 접은 것은 다른 묶음 화면으로 갈 때까지), 사용자가 다른 묶음을 펼치거나 접은 선택은 `localStorage` `argos.ui.sidebar.groups`에 남는다. 묶음 머리는 28px 줄이라 1366×768에서 관리 위 항목이 스크롤 없이 보인다. 200px에 안 들어가는 이름은 짧은 메뉴 라벨(`shell:menuLabel.*`: Approvals, Agent instances, Routing, Channels; 화면 제목은 그대로).

### 3.4 상황판 모드 (F-U21)

`?kiosk=1`: 상단 바·메뉴 숨김, 우측 상단에 "실시간 · 마지막 갱신 N초 전" 배지와 환경·앱 이름만. 실시간 관제(C-329 (3))·전체 현황·대시보드·액티브에서만 지원한다. 다른 화면에서는 키를 무시하고(일반 셸 유지) URL에는 남겨 두어, 지원 화면으로 돌아가면 상황판 모드가 복원된다(C-189 (3)). 자동 갱신은 실시간 토픽 + 5초 폴링 보충. 세션 만료는 서버 정책(SEC-42)을 따르며 UI는 만료 10분 전 배지로 경고하고 만료 시 로그인 화면이 아니라 "세션 만료, 재로그인 필요" 전체 화면 안내(상황판 TV에 로그인 폼이 뜨지 않게)로 바꾼다.

상황판 소리(JENNIFER P0, C-314): 상황판 배지에 소리 상태(켜짐·꺼짐·"재생 차단됨, 화면을 한 번 누르세요")와 확인 안 한 심각 알림 수를 함께 보인다. 상황판은 사용자 설정(9.9a)을 따르고 `alert_sound=on|off` URL 키로 이 화면만 바꿀 수 있다. 사람이 누를 수 없는 TV는 브라우저의 자동 재생 정책 때문에 소리가 막힐 수 있으므로 설치 문서에 브라우저 실행 옵션(예: Chromium `--autoplay-policy=no-user-gesture-required`)을 적는다. 시각 표시(배지 깜박임 대신 색 반전 1회 + `aria-live`)는 소리와 별개로 항상 한다.

### 3.5 데모 모드 배너

서버가 Compose 데모 프로파일로 돌 때(공개 `GET /setup/status`의 `demo_mode`, 17 §3.9) "평문 gRPC 사용·샘플 트래픽"을 알리는 배너를 보인다. 위치: 셸에서는 `main`의 첫 요소로 sticky, 로그인·설정 화면에서는 화면 상단, 상황판 모드(`?kiosk=1`)에서는 표시하지 않는다(C-243 (4)). 문구는 i18n 고정 문자열뿐(수집 데이터 없음)이고 닫을 수 없다. 상태를 읽는 중·실패·데모 아님이면 아무것도 그리지 않는다.

## 4. 전역 상태 모델과 URL 스키마

### 4.1 상태 분류

| 분류 | 예 | 저장 위치 |
|---|---|---|
| 공유 상태 | appId, env, 시간 범위, live, kind, 필터, 정렬, 선택 영역, 탭, 색 기준, y축, 비교 기준선, 검색어 | **URL**(경로 + 쿼리) |
| 서버 상태 | 조회 응답, 실시간 병합 데이터 | TanStack Query 캐시(키 = URL 상태) |
| 일시 상태 | WS 연결 상태, 마지막 메시지 시각, 사이드바 접힘, 토스트, 모달 열림, 포커스 행 | Zustand / 컴포넌트 로컬 |
| 사용자 선호 | 언어, 열 선택·너비, 접힘 | `localStorage`(try/catch, 실패 시 기본값). 공유되지 않는다 |

### 4.2 URL 쿼리 스키마 (zod)

쿼리 문법의 정본은 14 §6 DSN-14-17이다(C-166). UI가 쓰는 형식은 다음뿐이다.

| 키 | 형식 |
|---|---|
| 시간 범위 | `from=now-15m`(지금까지의 상대 범위, `to` 생략), `from=now/d`(오늘), `from=now-1d/d&to=now/d`(어제), `from=<ISO-8601 UTC>&to=<ISO>`(절대) |
| `kind` | `HTTP`·`BATCH`·`MESSAGE`·`ALL`(대문자로 쓰고 읽을 때는 대소문자 무시, 기본 `HTTP`는 생략) |
| 필터 | `f.<field>=값`(같음, 같은 필드 여러 값은 그중 하나), `f.<field>=!값`(제외), `f.<field>.<op>=값`(`op`는 `gt`·`gte`·`lt`·`lte`·`contains`, 열 범위·텍스트 필터, C-189 (1)). `!`·`\`로 시작하는 같음 값은 앞에 `\`를 붙인다 |
| `sel` | `ms:<min>-<max>,ts:<from>-<to>`(XLog 선택, 경과 ms와 epoch ms) |
| 그 밖 | `live=1`, `kiosk=1`, `env`, `tab` 등 14 §6 |

아래 zod 스케치의 옛 형식(`range=<preset>`, epoch ms `from`·`to`, `f=<field>:<op>:<value>`, `sel=<t1>,<t2>,<y1>,<y2>`, 소문자 `kind`)은 읽을 때만 받아 위 형식으로 정규화하고, 쓰지 않는다.

```ts
// state/urlState.ts
export const RelativeRange = z.enum(['5m','15m','1h','6h','24h','7d','30d','today','yesterday']);
export const TimeRangeQ = z.union([
  z.object({ range: RelativeRange }),                                  // 상대(기본 15m)
  z.object({ from: z.coerce.number().int().positive(), to: z.coerce.number().int().positive() }) // epoch ms, from < to
]);
export const Kind = z.enum(['http','batch','message']).default('http');
export const FilterOp = z.enum(['eq','ne','gt','gte','lt','lte','contains','in']);
export const Filter = z.object({
  field: z.string().regex(/^[a-z_][a-z0-9_]{0,31}$/),
  op: FilterOp,
  value: z.string().max(1024)                                          // SEC-64: 자유 텍스트 1KB 상한
});
export const CommonQ = z.object({
  env: z.string().max(64).optional(),
  live: z.literal('1').optional(),
  kind: Kind,
  f: z.array(z.string().max(1100)).max(20).default([]),                // 'field:op:value' 인코딩, 최대 20개
  kiosk: z.literal('1').optional(),
  sort: z.string().regex(/^-?[a-z_][a-z0-9_.]{0,63}$/).optional(),
  cols: z.string().max(512).optional(),
}).merge(TimeRangeQ.optional().default({ range: '15m' }));
// 화면별 확장
export const XLogQ = CommonQ.extend({
  sel: z.string().regex(/^\d+,\d+,\d+,\d+$/).optional(),               // t1,t2(ms),y1,y2(ms)
  color: z.enum(['status','instance','service']).default('status'),
  y: z.enum(['lin','log']).default('lin'),
});
export const TxDetailQ = z.object({ ts: z.coerce.number().int().optional(), tab: z.enum(['timeline','tree','sql','ext','error','stack','headers']).default('timeline'), compare: z.string().regex(/^\d{1,20}$/).optional() });
export const DashboardQ = CommonQ.extend({ baseline: z.enum(['none','1d','7d']).default('none'), tileRef: z.enum(['prev','7d']).default('prev') });
export const AlertsQ = CommonQ.extend({ state: z.enum(['firing','acked','resolved','nodata','all']).default('all'), severity: z.enum(['warn','critical','all']).default('all'), failedOnly: z.literal('1').optional(), app: z.coerce.number().int().optional() });
```

규칙

- 라우트 로더가 쿼리를 파싱한다. 검증 실패 항목은 **기본값으로 복원**하고 상단에 1회 안내("링크의 일부 조건을 적용하지 못해 기본값으로 열었습니다")를 띄운다(SEC-64). 읽는 쿼리 상한 8KB(넘으면 전체 무시), 쓰는 URL 상한 2KB(14 §6·§7.2).
- 필터 인코딩 `f.service=GET%20%2Fapi%2Forders%2F%7Bid%7D`. 값은 `encodeURIComponent`. 복원 시 zod `Filter`로 재검증(값 1,024 UTF-8 바이트, 최대 20개).
- 상태 변경은 `useUrlState()` 훅의 `set(partial, { replace })`로만 한다. 시간 범위·live 변경은 `replace: true`(히스토리 오염 방지), 화면·필터·선택 변경은 push.
- URL → 쿼리 키: `['xlog', appId, from, to, kind, filters, sel]`처럼 정규화된 값으로 만든다. 상대 범위는 로더에서 절대값으로 해석하되 캐시 키에는 "해석 시각을 10초 단위로 내림한 절대값"을 써서 폴링 재사용을 가능하게 한다.

### 4.3 딥링크 수락 기준 구현 (05 문서 2.0)

| 기준 | 구현 |
|---|---|
| 1. 로그인 복귀 | 401 → `/login?next=<현재 경로+쿼리>`. `next`는 같은 출처의 경로만 허용(`^/(?!/)`), 길이 8KB 이하. 로그인 성공 시 `next`로 이동 |
| 2. 고정 범위 | 알림 딥링크는 서버가 `from/to` 절대값(발화 ±15분)으로 생성하고 `live`를 넣지 않는다. UI는 절대 범위면 실시간 토글을 꺼진 상태로 렌더 |
| 3. 대상 필터 | 딥링크의 `f=` 필터(인스턴스·서비스·호스트)와 `env`를 그대로 적용. 필터 칩으로 보이고 제거 가능 |
| 4. 마커 | `alert=<eventId>` 쿼리가 있으면 해당 알림 이벤트의 상태 전이를 차트 마커로 강조하고 상단에 알림 요약 배너 |
| 5. 보존 기간 | 절대 범위이므로 보존 안이면 같은 데이터. 원본 보존(30일) 밖이면 롤업 소스 표시와 "원본 보존 기간 경과" 안내(D-03) |

## 5. 시간 범위 모델

```ts
type TimeRange = { kind: 'relative', range: RelativeRange } | { kind: 'absolute', from: number, to: number };
// 해석: relative → [now - d, now], today → [자정, now], yesterday → [어제 자정, 오늘 자정]
```

| 동작 | 규칙 | 단축키 |
|---|---|---|
| 프리셋 선택 | relative로 설정, `live` 유지 | `t` 후 숫자 |
| 절대 선택 | 달력·시각 입력, `live` 해제 | |
| 이전·다음 | 범위 길이만큼 이동, absolute로 전환, `live` 해제 | `[` / `]` |
| 확대 | 중심 유지 길이 1/2(최소 1분) | `-`(zoom in = `+`?) → `+` 확대, `-` 축소 |
| 축소 | 길이 2배(최대 30일) | `-` |
| 지금으로 | 같은 길이의 relative로 복귀, 실시간 가능 화면이면 `live=1` 복원 여부는 사용자가 마지막에 켠 상태 기억(localStorage) | `n` |
| 차트 드래그 확대 | 드래그 구간을 absolute 범위로 전역 설정(`replace`) | |
| XLog 드래그 | 전역 시간 범위는 바꾸지 않고 `sel=`만 설정(선택은 범위 안의 부분 영역) | |
| 실시간 중 과거 드래그 | `live` 해제 + "실시간 재개" 버튼 표시. 재개 시 relative 15m + live 복원, 공백은 REST 재조회 | `l` 토글 |
| 앱·화면 전환 | 시간 범위·kind·env·live 유지, 화면 전용 키(sel·tab·color)는 초기화 | |

실시간 모드의 데이터 흐름: 초기 REST 조회(범위 전체) → WS 구독 → 100ms 묶음 수신 → 캐시에 append → 범위 창을 1초마다 `now` 기준으로 이동(캔버스는 프레임마다 translate). 10초 이상 메시지가 없으면 "갱신 중단 N초" 배지. 연결 복구 시 `lastReceivedTs ~ now` 구간을 REST로 보충한 뒤 중복 제거(tx_id 기준).

## 6. 공통 컴포넌트 사양

### 6.1 TimeSeriesChart (uPlot 래퍼)

| 항목 | 사양 |
|---|---|
| 입력 | `series: {key, label, unit, data: [ts[], values[]], kind: 'line'|'area'|'bar', color?}[]`, `baseline?: {offset:'1d'|'7d', data}`, `markers: Event[]`, `gaps: [from,to][]`, `syncKey: string`, `onZoom(from,to)`, `onPointClick(ts)` |
| 커서 동기화 | 같은 화면의 차트는 `uPlot.sync(syncKey)`로 커서·호버 공유 |
| 드래그 확대 | uPlot `select` → `onZoom` → 전역 시간 범위 absolute 설정 |
| 범례 | 클릭 토글(시리즈 숨김), Shift+클릭 단독 표시. 상태는 컴포넌트 로컬 |
| 비교 기준선 | 같은 시리즈를 offset만큼 당긴 데이터를 점선(dash `[4,4]`, 투명도 0.6)으로 오버레이. 범례에 "7일 전" 접미. 선택 `label`(범례 접미를 바꿈)·`color`(모든 기준선을 한 색으로): 기간 비교(§9.16)가 비교 기간 이름과 회색으로 쓴다(C-266) |
| 이벤트 마커 | 플러그인 `markers`: x 위치에 세로선 + 상단 아이콘. 모양: 배포 ▲, 기동 ●, 종료 ○, 설정 변경 ◆, 알림 전이 ✱(심각도 색). 호버 툴팁에 제목·버전·시각. 겹치면 묶음 "+3". 작은 차트가 여럿 나란한 묶음은 표식 종류 범례를 묶음 위에 **한 번만**(`ChartMarkerLegend`, 차트는 `markerLegend="none"`): 대시보드 차트 9개 위 한 줄(가독성 감사 X-02, C-283) |
| 수집 중단 음영 | 플러그인 `gapShading`: `gaps` 구간을 회색 빗금 사각형으로. 범례 하단 "수집 중단 N건" |
| 결측 | `null` 값은 선을 끊는다(0으로 그리지 않음, D-09·D-16). `source: '1h'`면 x축 아래 "1시간 집계" 표기 |
| 점 클릭 | 가장 가까운 점 클릭 → 메뉴: "이 시각 XLog 보기"(±범위/60, 최소 1분), "관련 목록"(화면별) |
| 툴팁 | 시각(로컬), 시리즈별 값·단위, 기준선 값과 차이(%). 수집 데이터 문자열은 SafeText |
| 접근성 | 캔버스 아래 시각적으로 숨긴 `<table>`에 다운샘플된 값(≤ 100행) 제공 |

### 6.2 StatTile (요약 지표)

값, 단위, 증감(기준: 직전 구간 또는 7일 전 같은 시간, 전역 `tileRef`), 증감 색(좋음/나쁨은 지표별: 에러율·p95는 증가가 나쁨), 스파크라인(선택), 클릭 → 관련 차트로 스크롤. 결측은 "–"와 툴팁 "데이터 없음".

### 6.3 DataTable

| 기능 | 사양 |
|---|---|
| 기반 | TanStack Table(헤드리스) + TanStack Virtual(100행 초과 시 가상화). 열 정의는 화면별 `columns.ts` |
| 정렬 | 서버 정렬(`sort=-p95`)이 기본. 클라이언트 정렬은 응답이 전체일 때만 |
| 열 필터 | 열 헤더 필터 아이콘 → 텍스트/범위/선택. 필터는 URL `f=`로 |
| 값 클릭 필터 | 셀 우클릭 또는 호버 시 나타나는 ⊕/⊖ → "이 값으로 필터" / "이 값 제외". 필터 가능 열은 열 정의에 `filterable: true` |
| 열 선택·너비 | 헤더 메뉴. 선택은 URL `cols=`(공유), 너비는 localStorage |
| 변화율 열 | 열 정의 `delta: { ref: 'prev' }` → 값 옆에 ▲12% 표시(05 문서 2.5). 증감은 값 뒤 **고정 64px 칸**(`.data-table__delta`)이라 값이 오른쪽 정렬로 맞는다. `render`로 그리는 셀은 `ValueWithDelta`(같은 칸, 증감 없는 행도 칸 유지)를 쓰거나 증감을 별도 열로 둔다(X-04) |
| 키보드 | 위·아래 행 이동, Enter 상세, `/` 열 필터 포커스, `Esc` 선택 해제 |
| CSV | "CSV" 버튼 → **서버 내보내기 API** 호출(감사 로그 SEC-80·수식 주입 방지 SEC-63는 서버 책임) → 다운로드. 클라이언트는 CSV를 만들지 않는다 |
| 빈·로딩·에러 | 7장 상태 규칙 |
| 셀 렌더 | 수집 데이터 문자열은 모두 `SafeText`. 링크 열은 `SafeLink` |
| 시각 열 | (C-283, X-06) `kind: 'datetime'` 열과 `timeZone: true` 열(상대 시각이 아닌 절대 시각을 `render`로 그리는 열)은 머리 글자 뒤에 브라우저 시간대(`UTC+9`, `formatUtcOffsetShort`)를 라벨 크기·보통 굵기로 붙인다(머리 말줄임 밖이라 잘리지 않고, 머리 최소 폭이 그 글자를 셈). 셀은 시간대 없는 표 시각 그대로. 상대 시각 열("2분 전", 정확한 시각과 오프셋은 힌트)은 `timeZone: false` |

### 6.4 StatusBadge

| 상태 | 색 토큰 | 표시 |
|---|---|---|
| UP | `--status-up` 초록 | ● UP |
| STALE(화면 '다운 의심', C-320) | `--status-stale` 노랑 | ● 다운 의심(툴팁: 원인 "연결 끊김 N초 전"·"heartbeat N초 없음", 판정까지 남은 초) |
| BUSY(가산, C-320) | `--status-busy` 보라 + 모래시계 기호 | ⏳ 바쁨(GC) 또는 바쁨(툴팁: "살아 있으나 응답 없음 N초", 증거 "최근 GC 정지 14.2초·GC 뒤 힙 93%"·"정지 지연 3.1초"·"힙 덤프 진행 중") |
| DOWN | `--status-down` 빨강 | ● DOWN(툴팁: 원인 `state_cause`의 문구) |
| WARN | 테두리 `--status-warn` 주황 | 기본 상태 색 + 주황 테두리 + 툴팁(시계 차·드롭·구버전·모듈 비활성 중 사유) |

알림 상태 라벨은 부록 B 용어표(정상/대기/발생/확인/해제/데이터 없음).

상태 어휘는 화면 사이에 하나다(`STATUS_LABEL_KEYS`: Up/Warning/Suspected down/Busy/Down, 정상/경고/다운 의심/바쁨/장애. 2026-12-08 변경 C-320: STALE의 이전 이름 "Not responding/응답 없음"을 바꾸고 BUSY를 더함. 모르는 상태 값은 "Unknown/알 수 없음" 회색). 최악 순서 DOWN > STALE > BUSY > WARN > UP, 인스턴스 UP 수는 UP·WARN만. 차트의 수집 중단 띠(`outages[]`)와 따로 `pauses[]`는 보라 빗금 띠("앱 정지(GC)")로 그린다. 30행 전체 현황 표처럼 칸이 좁은 곳만 같은 말의 약어(`StatusBadge short`, `STATUS_SHORT_LABEL_KEYS`: 영어 "Suspect"·"Busy", 한국어는 "의심"·"바쁨")를 보이고 전체 이름은 툴팁·보조 기술 글로 둔다. DOWN·STALE·BUSY를 합친 "정상 아님"(not up)은 STALE의 "다운 의심"과 다른 말이다(가독성 감사 A-03, C-283).

### 6.5 TimeRangePicker, FilterChipBar, KindFilter, EnvSelect, AppSelect

- TimeRangePicker: 5장 규칙 구현. 프리셋 드롭다운 + 절대 입력(로컬 시간대, UTC 오프셋 표시) + 이전/다음/확대/축소/지금 버튼 + 실시간 토글. 시간대(C-283, X-06): 펼침 맨 위에 해석된 범위를 시각과 시간대로("12-04 14:15:00 – 14:30:00 UTC+9"), 절대 범위는 단추의 시각 뒤에도 `UTC+9`(상대 범위 단추에는 시각이 없어 붙이지 않음).
- FilterChipBar: 적용된 `f=` 필터를 칩으로. 칩 클릭 → 편집, × → 제거, "모두 지우기". 칩 텍스트는 SafeText.
- KindFilter: 요청/배치/메시지 세그먼트. 배치 데이터가 없는 앱은 비활성 + 툴팁.
- EnvSelect·AppSelect: 검색 가능 드롭다운, 최근 사용 상단, 환경별 그룹. 앱·환경 이름은 `title` 속성에 넣지 않는다(C-283 (3), X-08): Ant Design이 옵션·묶음의 `title`이나 문자열 라벨을 그 속성에 복사하므로 옵션은 빈 `title`, 환경 묶음은 `title` 없음, 공용 `Select`도 모든 옵션에 빈 `title`.

### 6.6 SafeText, SafeLink, CodeBlock

```tsx
// 수집 데이터 문자열은 이 두 컴포넌트로만 그린다. ESLint 자체 규칙 `argos/untrusted-text`가
// 서버 응답 타입(Untrusted<string> 브랜드 타입)을 JSX 자식·속성에 직접 쓰면 에러를 낸다.
export function SafeText({ value, maxLines = 1, mono = false }: { value: string; maxLines?: number; mono?: boolean }) {
  // 수집 데이터는 title 속성에 넣지 않는다(ADR-0010 C-283 (3)): 잘린 값은 TruncationPeek(전체 값 카드 + 복사)가 보여 준다. peek={false}면 열지 않음
  return <span className={cx('safe-text', mono && 'mono')} style={{ WebkitLineClamp: maxLines }} data-peek={peek ? undefined : 'off'}>{value}</span>;
}
export function SafeLink({ href, children }: { href: string; children: React.ReactNode }) {
  const ok = /^(https?:\/\/|\/(?!\/))/i.test(href);            // http(s) 또는 내부 경로만. javascript:·data: 차단
  return ok ? <a href={href} rel="noopener noreferrer" target={href.startsWith('/') ? undefined : '_blank'}>{children}</a> : <span>{children}</span>;
}
```

CodeBlock: SQL·스택·설정 스니펫. 하이라이트는 토크나이저 결과를 React 요소로 조립(HTML 문자열 금지). "복사" 버튼. 긴 내용은 접기.

이름 전용 표시(디자인 5차, C-283): **InstanceName**은 인스턴스 이름을 앞부분(잘림)과 구별 꼬리(항상 보임)로 나눠 텍스트 노드 둘로 그린다(`order-api-7d9…-x2k4p`; 파드 이름·`host:port`는 마지막 조각(숫자가 있거나 5자) + 포트, IPv4는 마지막 옥텟, 점 있는 DNS 이름은 앞부분이 구별되므로 포트만, `utils/instanceName.ts`, 감사 X-01). **QualifiedName**은 클래스·예외 이름을 단순 이름으로 보이고 패키지는 폭 0으로 접는다(`ResourceAccessException`, A-08). 둘 다 요소의 글이 전체 이름이라 TruncationPeek가 전체 값과 복사를 주고 `title`은 쓰지 않는다. ESLint `argos/untrusted-text`가 두 컴포넌트의 `name`을 SafeText `value`처럼 허용한다. **CopyValueButton**: ID·URL 바로 뒤 작은 복사 아이콘 버튼(이름 "Copy <무엇>", 결과는 live 영역).

### 6.7 EmptyState·ErrorState 문구 규칙

| 상태 | 구성 |
|---|---|
| 로딩 | 스켈레톤(표·차트 모양 유지). 2초 넘으면 "조회 중… (범위를 좁히면 빨라집니다)" |
| 빈 | 아이콘 + 한 줄 사실 + 한 줄 다음 행동 + 버튼. 예: "선택 기간에 트랜잭션이 없습니다. 기간을 넓히거나 필터·종류를 확인하세요. [기간 넓히기] [필터 지우기]". 제외 요청이 있으면 "이 기간에 제외된 요청 N건" 링크(D-19) |
| 에러 | 요청 id·상태 코드와 재시도 버튼. 403은 "권한이 없습니다. 관리자에게 역할을 요청하세요". 429는 `Retry-After` 반영 |
| 부분 | 샘플링("표시 N / 전체 M"), 롤업 소스("1분 집계 데이터"), 원본 보존 경과, 프로파일 미수집 사유(샘플링/유실)를 데이터 위에 띠로 표시 |

## 7. XLog 캔버스 아키텍처

### 7.1 데이터 구조 (`xlog/XLogBuffer.ts`)

```ts
export class XLogBuffer {
  // 열 저장(Struct of Arrays). capacity 기본 150_000, 실시간은 링 버퍼
  ts: Float64Array;        // epoch ms
  elapsed: Uint32Array;    // ms
  status: Uint8Array;      // 0 normal, 1 slow, 2 error
  instance: Uint16Array;   // 인스턴스 인덱스(로컬 사전)
  service: Uint32Array;    // service_id 로컬 인덱스
  txIdLo: Uint32Array; txIdHi: Uint32Array; // tx_id 64비트
  kind: Uint8Array;        // 1 http, 2 batch, 3 message
  size: number; head: number;             // 링 버퍼
  append(batch: XLogPoint[]): void;       // 실시간 100ms 묶음
  evictBefore(ts: number): void;          // 실시간 창 밖 제거
}
```

서버 응답은 열 지향 JSON + gzip(`GET /apps/{appId}/xlog`의 `data: {tx_id[], ts[], elapsed_ms[], status[], instance_id[], service_id[], kind[]}` + 로컬 사전, 14 §4.5·DSN-14-08)이고 WS `xlog` push도 같은 열이다. 이것을 TypedArray에 바로 복사한다(`features/xlog/data/columns.ts`, 64비트 키는 10진 문자열에서 상·하위 32비트로 파싱). 행 단위 객체 배열은 쓰지 않는다(GC 비용). 바이너리(`application/x-argos-xlog`)는 1.x 예약이고 구현하지 않았다.

### 7.2 렌더러 (`xlog/renderer.ts`)

| 항목 | 설계 |
|---|---|
| 캔버스 | 두 겹: `points`(점) + `overlay`(선택 사각형·호버·임계선·마커·음영). DPR 적용(`canvas.width = css * dpr`, `ctx.scale`) |
| 좌표 | x = (ts − from) / (to − from) × W, y = 선형 또는 log10(elapsed + 1) 스케일. y 상한은 자동(p99.9 × 1.2) 또는 고정 |
| 그리기 | 색별 3패스: 각 패스에서 `ctx.beginPath()` 후 해당 색 점을 `rect(x, y, 2, 2)`로 누적, `fill()` 1회. 10만 점 ≈ 3 fill → 측정 목표 8ms 이하. 상태 색 기준이 아닐 때(인스턴스·서비스)는 팔레트 12색 + 기타 회색, 색별 패스 ≤ 13 |
| 프레임 | `requestAnimationFrame` 루프는 변경(데이터·범위·크기·호버) 플래그가 있을 때만 그린다. 실시간 모드는 초당 10프레임(100ms 묶음 도착마다) + 1초마다 창 이동 |
| 오프스크린 | 점 레이어는 데이터·범위·크기 변경 시에만 재그리기. 호버·선택은 overlay만 |
| 임계선 | 지연 임계(서비스별 설정, 앱 기본 1,000ms)를 가로 점선. Apdex T·4T도 옵션 |
| 마커·음영 | 이벤트 마커(6.1과 같은 모양) 상단, 수집 중단 음영(D-18) |
| 샘플링 표기 | 응답 `shown/total`이 다르면 좌상단 "표시 100,000 / 전체 342,118" |
| 배치 단위 | `kind=batch`면 y축 라벨 단위 자동(ms → s → min) |
| 리사이즈 | `ResizeObserver` → 캔버스 크기 재설정 → 재그리기 |

### 7.3 히트 테스트 (`xlog/hitIndex.ts`)

렌더 후 화면 좌표 기준 8×8px 격자에 점 인덱스를 버킷팅(`Map<bucketKey, Int32Array>` 대신 `Uint32Array` 오프셋 테이블). 호버는 커서 버킷과 인접 8개에서 최근접 점. 드래그 선택은 사각형이 덮는 버킷 범위를 순회해 조건(`t1≤ts≤t2 && y1≤elapsed≤y2`) 확인. 10만 점 선택 계산 ≤ 5ms.

### 7.4 선택 영역 요약 (`xlog/selectionSummary.ts`)

클라이언트 계산(모든 점이 메모리에 있음): 선택 점 수, 서비스별 상위 10(건수·평균·최대·에러 수), 인스턴스별 분포, 상태(정상·지연·에러) 분포. 점 데이터는 `GET /apps/{appId}/xlog`의 열(ts·elapsed_ms·status·kind·service_id·instance_id·tx_id·로컬 사전)만 쓰고 점에 에러 클래스·HTTP 상태 열은 없다. HTTP 상태별·에러 클래스별 분포는 `POST /apps/{appId}/xlog/summary`의 `by_status`·`by_error_class`(서버 계산, 화면에 "서버 집계"로 표기)로 보인다(C-202 (1)). 서비스·인스턴스 이름은 로컬 사전(응답에 포함)으로 해석. 샘플링된 응답이면 클라이언트 계산 부분에 "표시된 점 기준"을 표기하고 서버의 영역 건수를 함께 보인다. 요약 행 클릭은 화면 공통 `f=` 필터를 토글한다(산점도와 목록이 함께 필터되고 선택 영역 `sel`은 유지, C-202 (2)).

트랜잭션 목록은 `sel`을 서버 검색 API(`transactions/search`, 영역 + 필터, ≤ 1,000행, 응답시간 내림차순)로 조회한다. 선택 점이 1,000개 넘으면 "상위 1,000건" 표기.

### 7.5 실시간

`live=1`: WS 토픽 `xlog` 구독 → 100ms 묶음 → `buffer.append` → 5분 창 밖 `evictBefore`. 창은 1초마다 `[now-5m, now]`로 이동(점 레이어는 translate만, 재그리기 없이 캔버스 `drawImage` 시프트 + 새 점만 그리기). 일시정지 버튼은 창 이동만 멈춘다(데이터는 계속 수신). 60초 이상 늦은 점은 서버가 실시간에 보내지 않으므로(D-15) 재조회 시에만 보인다.

## 8. 트랜잭션 상세 렌더링

### 8.1 데이터 모델 (14 문서 응답 기준)

```ts
type Step = { seq: number; parentSeq: number; type: 'SQL'|'DBC'|'COMMIT'|'ROLLBACK'|'HTTP'|'METHOD'|'ASYNC'|'ERROR'|'STACK'|'MESSAGE';
  startOffsetMs: number; elapsedMs: number; name: string /*사전 해석됨*/; nameId: string; target?: string; rows?: number;
  status?: number; error?: boolean; detail?: string; stack?: string[] /*프레임 사전 해석됨*/; failKind?: 'TIMEOUT'|'CONNECT_FAIL'|'HTTP_5XX'|'OTHER' };
```

### 8.2 트리 구성과 반복 접기

```
buildTree(steps): seq→node, parentSeq로 연결, 자식은 startOffset 순 정렬
collapseRepeats(children):
  key(step) = type + nameId + target
  연속 형제 중 key가 같은 run을 찾아 길이 ≥ 3이면 GroupNode{ count, sumMs, avgMs, maxMs, first, last, children } 로 치환
  GroupNode는 기본 접힘. 펼치면 개별 step(가상화). 배치 트랜잭션의 청크 반복도 같은 규칙
```

### 8.3 Self time

`self(node) = node.elapsed − Σ clip(child.interval, node.interval)`(겹치는 비동기 자식은 합집합 길이로). 루트(트랜잭션)는 `tx.elapsed − 최상위 step 합집합 길이`. 타임라인에서는 자식 사이 공백을 회색 세그먼트로 그린다. `Σ self time ≥ 20% × tx.elapsed`면 상단 요약에 "계측되지 않은 시간 N ms(M%)" 강조.

### 8.4 타임라인(워터폴)

DOM 가상 리스트(행 높이 24px). 행 = [들여쓰기 + 타입 아이콘 + 이름(SafeText, 말줄임)] | [막대 영역: `left = start/total%`, `width = elapsed/total%`, 최소 2px]. 막대 색은 타입별 토큰(SQL 파랑, DBC 하늘, HTTP 보라, METHOD 회청, ASYNC 점선, ERROR 빨강, STACK 아이콘). 상단 눈금(0 ~ total ms). 호버 → 툴팁(시간·비율·상세). 클릭 → 우측 패널(SQL 원문·파라미터·외부 URL·에러 스택). 비교 모드(`compare=<txId>`)는 같은 x 스케일(둘 중 긴 쪽) 또는 각자 100%를 토글.

### 8.5 STACK 뷰

연속 캡처 N개를 열로 나란히(각 열은 프레임 목록, 최상위가 위). 모든 캡처에 공통인 프레임을 강조색으로, 가장 깊은 공통 프레임을 "멈춰 있던 지점"으로 표시. 앱 패키지 프레임(설정 `app-packages`)은 굵게. 프레임은 SafeText(mono).

### 8.6 탭 구성

timeline(기본) · tree · sql(대기/실행 합계 분리, 풀 이름, 정규화·원문·파라미터(모드·권한 안내)) · ext(실패 분류 배지, 호스트 통계·트레이스 링크) · error(클래스·마스킹 메시지·스택, 에러 그룹 링크) · stack · headers(화이트리스트 헤더·요청 ID). 상단 요약 바는 05 문서 2.2 첫 항목 전부 + "같은 서비스 p50/p95와 이 요청의 백분위 위치" + "정상 요청 1건 나란히 보기" + "호출자로 이동" + "로그 열기" + "JSON 내보내기" + "링크 복사".

## 9. 화면별 사양

각 절은 05 문서 2.x와 1:1이며 끝의 체크표가 그 절의 필수 요소를 컴포넌트에 대응시킨다. 데이터 소스의 엔드포인트 이름은 14 문서에서 확정한다(19장에 요구).

### 9.1 전체 현황 `/overview` (05 §2.10)

```
타일 보기 (보이는 앱 12개 이하의 기본)
┌ 전체 현황  (앱 8) (정상 5) (경고 1) (장애 1) (응답 없음 1) (인스턴스 21/23 UP)            [타일|표] ┐
│ 그룹 [전체 ▾] 정렬 [상태|에러율|p95|알림]                          │ ┌ 발생 중 알림 ──────┐ │
│ ┌ ● 경고  경고 1 ┐ ┌ ● 장애 · 인스턴스 1대 응답 없음  심각 1 ┐ ┌ ● 정상 ┐ │ │ 심각 1 · 경고 2     │ │
│ │ order-api prod │ │ payment-api prod                    │ │ …      │ │ ├ 진행 중 배치 ──────┤ │
│ │ TPS p95 에러율 액티브 (p95·에러율 아래 1h 추이)             │ │        │ │ │ settlement 1건 진행 │ │
│ │ ▁▂▃▅▃▂▁ TPS·1h │ │ 인스턴스 2/3 · 배치 1 · v2.3.0 18분 전 │ │        │ │ ├ 수집 서버 ─────────┤ │
│ └────────────────┘ └─────────────────────────────────────┘ └────────┘ │ └────────────────────┘ │
├ 최근 이벤트: [배포] v2.3.0 · payment-api │ [알림] 발생 에러율 > 15% │ [설정] 변경 │ [재기동] 인스턴스 기동 ┤

표 보기 (12개 초과의 기본)
┌ 그룹 [전체 ▾] 정렬 …  [타일|표] ┐  ┌ (앱 30)(정상 27)(경고 1)… ┐
│ 상태 앱            인스턴스 TPS  p95   에러율  액티브 배치 알림      최근 배포    1h 추이 │  │ 발생 중 알림            │
│ ●  order-api       8/8    412  380ms 0.3%   37     0   ⚠1          v2.3.1 2h전  ▁▂▃▅▃▂▁ │  │ 진행 중 배치 · 수집 서버 │
│ ●  payment-api     3/4    88   1.2s  2.1%   12     1   ✖1 ⚠2       v1.9.0 1d전  ▁▁▂▇▆▃▂ │  │ 최근 이벤트(3건)        │
└──────────────────────────────────────────────────────────────────────────────────────┘  └─────────────────────────┘
```

- 데이터: 전체 현황 API(앱별 요약 + 스파크라인 1h) 10초 폴링 + WS `overview` 토픽(상태·알림 변경). 발생 중 알림 API. 서버 자기 상태 API. 상태 요약 알약은 보이는 행에서 센다(앱·정상·경고·장애·응답 없음, 인스턴스 Σup/Σtotal; 0인 상태는 색 없음). 진행 중 배치는 행의 `batch_running`(이름·평소 대비 경과는 응답에 없어 건수만, 서버 필드가 생기면 추가). 최근 이벤트(24시간, 1분마다): 표시 순서 앞 12개 앱의 `/apps/{id}/events?type=deploy,start,stop,config` + 모든 행의 `last_deploy`(같은 배포는 1번) + 알림 평가 중일 때 `/alerts/events`(같은 env, FIRING·RESOLVED 전이만). 모든 요청은 `src/api` 래퍼.
- 상호작용: 행·타일 클릭 → 대시보드(시간 범위 유지). 정렬 상태·에러율·p95·알림. 이상 앱 상단 고정(상태 DOWN/WARN 또는 FIRING). 타일/표 전환: 저장된 선택이 없으면 보이는 앱 12개 이하 타일, 넘으면 표(C-264 (1)); 고르면 localStorage(`argos.ui.overviewView`, 타일 값은 이전 카드 보기의 `cards`). 알림 패널 클릭 → `/alerts?state=firing`. 진행 중 배치 행 → 그 앱의 액티브(`kind=BATCH`). 이벤트 → 앱 대시보드, 알림 전이 → 그 알림(`/alerts?alert=`).
- 타일(§9.13·§13.1): 첫 줄은 상태 알약(+ 일부 인스턴스만 정상일 때 셀 수 있는 사유 "N대 정상 아님", 모두 정상이 아니면 사유 없이 바닥 줄 "인스턴스 0/4"가 장애 색)과 오른쪽 끝의 **발생 중 알림 배지 1개**(대시보드 머리와 같은 문법: 심각이 있으면 "심각 N", 없으면 "경고 N", 두 개수는 `data-critical`·`data-warn`·보조 기술 글·툴팁), 둘째 줄은 **이름이 자기 줄**(16px 700, 함께 두는 것은 env(줄지 않음, 최대 45%)와 그룹(먼저 줄어듦)뿐, 잘리면 peek), 그다음 TPS·p95·에러율·액티브(숫자 굵게 + 단위 작게 회색, 칸 사이 12px, p95·에러율 아래 1h 추이), TPS 1h 면 추이, 인스턴스·진행 중 배치(있을 때만 보이고 0·결측은 보조 기술에만)·최근 배포. 타일 폭은 최소 264px·한 줄 최대 4개(1366에서 3열, 1920에서 4열, 가독성 감사 A-01). 장애·경고·응답 없음 타일은 상태의 옅은 톤 바탕·테두리(왼쪽 색 띠 없음). 표의 상단 고정 행도 같은 옅은 톤. KPI 보조 줄은 2줄까지(A-04). 발생 중 알림 패널 행(AlertSummaryRow)은 상태·시각이 첫 줄, 규칙 이름이 둘째 줄 전체 폭, 앱·대상이 셋째 줄 전체 폭(행 폭 440px 이상이면 상태·규칙·시각 한 줄).
- 1366×768에서 표 모드 30행이 스크롤 없이 보이도록 행 높이 20px·헤더 28px·패널 높이 계산. E2E가 측정. 열 폭(디자인 5차, A-02): 앱 이름 열이 1366에서 160px 안팎을 갖도록 상태는 점 + 약어(88px, 알약 없음, WARN은 주황 점), 1h 추이는 22px 스파크라인 3개(90px), 최근 배포는 짧은 상대 시각 먼저("17h ago", 버전은 잘리면 peek), 머리 정렬 표시 없음(정렬은 툴바 버튼), env는 줄지 않고 이름이 먼저 잘린다. 그래서 표 보기에는 머리 줄을 두지 않고(제목은 보조 기술용 h1) 상태 요약 알약은 오른쪽 열 맨 위, 최근 이벤트는 오른쪽 열 맨 아래(최근 3건)에 둔다. 타일 보기는 머리 줄(제목·요약·전환)과 아래 이벤트 띠(최대 8건)를 두고 세로 스크롤을 허용한다.
- 체크표

| 05 §2.10 항목 | 구현 |
|---|---|
| 기본 화면, 환경·그룹 필터, 타일/표, 상황판 | 라우트 `/`, EnvSelect·GroupSelect, 토글(`viewPreference`), `?kiosk=1` |
| 앱 행·타일 필수 항목 10종 | `OverviewTable` 열 정의(status, instances, tps, p95, errorRate, active, batches, alerts, lastDeploy, sparkline), `OverviewCards` 타일(같은 셀 testid·`data-value`) |
| 정렬·상단 고정 | DataTable 정렬 + `pinAbnormal` |
| 전 앱 FIRING 요약, 서버 자기 상태 | `FiringPanel`, `ServerHealthPanel` |
| 상태 요약·진행 중 배치·최근 이벤트(§9.13) | `StatusSummary`, `BatchPanel`, `RecentEvents` |
| 클릭 → 대시보드(시간 유지) | `useUrlState` 경로 변경 시 공통 쿼리 보존 |
| 30개 앱 스크롤 없음 | 레이아웃 규칙(표 보기) + E2E `overview.spec` |

### 9.2 앱 대시보드 `/apps/:appId/dashboard` (05 §2.3)

```
  order-api  (● 장애 · 인스턴스 1대 응답 없음) [심각 1 에러율 > 15%]  인스턴스 3/4 UP · 1.4.2 · 배포 2시간 전   [증감 기준] [기준선]
┌ TPS 412 ▲3% │ 평균 120ms ▼2% │ p95 380ms ▲8% │ p99 1.1s │ 에러율 0.3% │ 액티브 37 ┐  ← 한 카드, 칸마다 작은 추이(+기준선 점선)
├ XLog (최근 5분, 3/5) ·  ·· ·  ✱  · · · [XLog 열기] ┬ 액티브 37 (2/5) order-1 ████▌ 31 / 가장 긴 요청 4건 ┤
│ [TPS 차트]            [응답시간 avg·p95·p99 + 기준선]        [에러율]            │
│ [액티브 수]           [힙 사용 / GC 정지 시간]                 [CPU 프로세스·시스템] │
│ [Tomcat 스레드 사용률] [풀 사용률(풀별)]                      [외부 호출 시간·에러] │
├ 인스턴스 타일 ●●●●●●●○  ─────────────────────────────────────────────────────────┤
│ 인스턴스 비교 표: 이름 상태 TPS p95 에러율 액티브 힙 CPU 풀 업타임 (이상치 강조)      │
├ 발생 중 알림(이 앱·환경) │ 수집 상태: 에이전트 유실 0 · 서버 유실 0 · 적재 지연 1.2s · 시간 오차 ⚠1 · 제외 1,204건 · 늦은 도착 0 · 배치 진행 0 │
```

- 데이터: 대시보드 시계열 API(`source` 포함, p99 포함), 인스턴스 요약 API, 발생 중 알림, 수집 상태, 이벤트(마커), 수집 중단 구간. 실시간: WS `counter` 토픽(5초). 기준선은 같은 API에 `baseline=7d`. 머리(§9.13): 앱 이름은 셸의 앱 목록 캐시, 상태·사유·인스턴스 UP은 응답의 `instances`(최악 상태, WARN은 `warn_reasons`, DOWN·STALE은 응답 없는 대수), 버전은 `/apps/{id}/instances`의 보관되지 않은 실행 중 인스턴스 `version`(최다 + 다른 버전 수), 최근 배포는 `/apps/{id}/events` 최근 30일의 최신 deploy, 알림 배지는 `firing[]`(심각 우선). 둘째 줄: XLog 패널은 실시간(live·키오스크이고 지금으로 끝나는 범위)이면 XLog 화면의 실시간 세션(WS `xlog` + 5분 REST 보충), 아니면 범위 끝 5분의 XLog 점 API(대시보드 인스턴스 필터 적용). 액티브 패널은 액티브 화면과 같은 스냅샷(`/apps/{id}/active`, 같은 캐시)과 실시간일 때만 WS `active`(5초), 실시간이 아니면 구독 없이 1분마다 다시 조회, 지나간 범위는 "진행 중 요청은 지금만 있음" 안내.
- 머리 상태(디자인 5차, 가독성 감사 A-03): 상태 알약은 전체 현황과 같은 앱 상태다. `GET /apps/{id}/instances`의 보관되지 않은 인스턴스의 최악 상태(DOWN > STALE > WARN > UP, 인스턴스 없으면 DOWN)와 UP·WARN 대수로 GET /overview `status`와 같은 규칙이고(대시보드 응답의 범위 인스턴스가 아님), WARN 사유만 대시보드 인스턴스의 `warn_reasons`에서 온다. 목록이 오기 전에는 알약을 그리지 않고, 목록이 실패하면 대시보드 인스턴스로 대신한다. 정상이 아닌 인스턴스가 있으면 "인스턴스 5/6 정상"이 버튼이라 누르면 인스턴스 타일로 스크롤해 첫 DOWN·STALE 타일에 초점(한 번에 답으로). 머리 오른쪽 비교 묶음은 보조 기술용 묶음 이름만 두고 화면에는 "증감 기준 [직전 구간|7일 전] │ 차트 기준선 [끄기|1일 전|7일 전]"처럼 각 선택이 바꾸는 것을 이름으로 단다(A-12). 차트 9개의 이벤트 표식 종류는 차트 위 한 줄에 한 번(X-02). 인스턴스 이름은 InstanceName(X-01).
- 상호작용: 모든 차트 커서 동기화(`syncKey='dashboard'`), 드래그 확대 전역, 점 클릭 → XLog. 인스턴스 타일 클릭 → 인스턴스 상세. 비교 표 정렬·이상치(앱 평균 대비 p95 ×2 또는 에러율 ×3) 강조. 타일 증감 기준 `tileRef`. 핵심 지표 칸 클릭 → 그 차트로 이동. XLog 패널 드래그 → `/apps/:appId/xlog?from&to(패널 창, 절대)&sel=`(live 끔, 종류·환경·필터 유지), 점 클릭 → 트랜잭션 상세. 액티브 막대 → 그 인스턴스로 거른 액티브 화면, "전체 보기" → 액티브 화면. 머리 알림 배지 → 그 알림. 화면 세로 스크롤은 1개(C-264 (2)).
- 체크표: 05 §2.3 8개 항목 → 핵심 지표 카드 6칸(`DashboardTiles`, `tileRef`, 기준선 점선 추이; testid `dashboard-tile-*`는 유지), TimeSeriesChart×9(`baseline`,`markers`,`gaps`), InstanceTiles(StatusBadge), InstanceCompareTable(F-U20), FiringPanel, IngestStatusPanel(D-06·D-18·D-19 필드), live 토글. §9.13 추가분 → `DashboardHeader`, `XLogPanel`(지연 로드, `src/xlog` 캔버스), `ActivePanel`(액티브 화면 `model`·임계값 선호 재사용, 문구는 dashboard 카탈로그). 대시보드 라우트의 지연 네임스페이스는 `dashboard`·`xlog`.
- 표시 규칙: 타일 증감은 TPS·평균·p95·p99·액티브가 상대 변화, 에러율이 절대 차이다(서버 `tiles.delta`, 액티브는 현재 값과 기준 구간 평균의 비교라 지금으로 끝나지 않는 범위에서는 없음, C-212 (1)·C-220 (5)). 비교 구간 값이 없거나 0이면 퍼센트 대신 "no comparison data", 10배 이상의 변화는 "×12"처럼 배수로 쓰고 두 구간의 원래 값은 툴팁에 둔다(C-211 (3), C-271 (5)). CPU 차트의 시스템 CPU는 `series.system_cpu`(C-220 (5)). WARN 인스턴스 타일은 서버의 `warn_reasons`를 이름 아래와 배지 툴팁에 글로 보인다(C-216 (2), C-217 (1)). 수집 상태의 "제외 N"은 `/admin/instances?tab=collection`(같은 시간 범위·종류·환경, 제외 수 내림차순)으로 간다(C-211 (2)). 비교 표의 인스턴스 제외(`exclude_instance`) UI는 아직 규정하지 않는다(WO-60, C-220 (10)).

- 대시보드 아래(인스턴스·수집 상태 구획 다음)에 관계 패널(9.8 끝의 공통 설명)을 둔다(ADR-0011 C-295 (1)).

### 9.3 XLog `/apps/:appId/xlog` (05 §2.1)

```
┌ 색 기준 [상태▾] y축 [선형|로그] 지연 임계 1,000ms  표시 100,000 / 전체 342,118  [실시간 ●] [⏸] ┐
│  ▲ elapsed                                                                                   │
│  │        ·    ·  ·          · ·  ✱                                                          │
│  │  · · ·  ·  ┌──────────┐ ·    ·                                                             │
│  │ ·········· │ 선택 영역 │···············                                                   │
│  └────────────┴──────────┴──────────────────────────────▶ time                               │
├ 선택 요약: 1,284점 │ 서비스 상위10 │ 인스턴스 분포 │ 상태 분포 │ 에러 클래스 ┤ 트랜잭션 목록(≤1,000) ┤
```

- 데이터: XLog 점 API(바이너리·열 지향, `shown/total`, 로컬 사전), 선택 시 검색 API, 이벤트·중단 구간. 실시간 WS `xlog`.
- 로그 축 제안(디자인 5차, 가독성 감사 A-11): 선형 축이고 점이 200개 이상이며 가장 느린 점이 중앙값의 100배 이상이면 차트 카드 머리에 "로그 축으로 보기" 버튼(사유는 툴팁·설명). 누르면 `scale=log`(선택은 사용자 몫, 자동 전환 없음. 응답시간 관점에서만 제안). 툴팁은 13px·표 줄 높이·그림자, 응답시간 굵게.
- 상호작용: 드래그 → `sel=` → 요약 + 목록. 요약 행 클릭 → 목록 필터. 점 호버 툴팁, 클릭 → 상세. 색 기준·y값 관점(`y`)·축 눈금(`scale`)·분석 탭(`group`)은 URL. 목록 키보드(↑↓ Enter), 상세에서 이전·다음(목록 순서 유지는 `sel`+정렬로 재조회). 목록 열 선택·정렬·CSV(서버). 선택 요약 머리의 **"탐색에서 열기"**는 같은 쿼리(시간·종류·환경·`f=`·정렬·`sel`, 보기 전용 키 `color`·`y`·`scale`·`group`·`live` 제외, 응답시간이 아닌 관점이면 `sel`의 y 경계도 빼고 시간 띠만)로 트랜잭션 탐색 `/apps/:appId/explore`를 연다(§9.13, C-265 (2)).
- 체크표: 05 §2.1 11개 항목 → XLogCanvas(축·색·임계선·호버·샘플링·배치 단위·음영·마커), SelectionSummary, TxListTable(필수 열 13개), 키보드, 실시간 모드(일시정지·보충).

**y값 관점·드래그 모드·그룹 탭·라이브 다중 앱(ADR-0011 C-331, C-329 (2))**

| 항목 | 설계 |
|---|---|
| y값 관점 | 도구 줄 "Y값" 선택(`xlog-perspective`): 응답시간(기본)·SQL 시간·외부 호출 시간·CPU 시간·커넥션 대기·SQL 수·외부 호출 수. URL `y=elapsed\|sql_time_ms\|ext_time_ms\|cpu_time_ms\|dbc_wait_ms\|sql_count\|ext_count`(기본은 쓰지 않음, 모르는 값은 기본 + 경고). 축 눈금은 따로 `scale=lin\|log`(옛 링크 `y=lin\|log`는 응답시간 + 그 눈금으로 읽고 정규형은 `scale=`). 점 API·WS `xlog`에는 그 열 하나만 `fields`로 청하고(응답시간은 늘 옴) 버퍼는 열마다 `Int32Array`를 처음 쓸 때 만든다(10만 점 예산 유지, 점마다 객체 없음). 축 이름·단위는 관점을 따르고 개수 관점은 정수 눈금·자동 상한 최소 10. 점 색은 늘 응답시간 상태(정상·지연·에러). 값이 −1(측정 안 됨: 이전 에이전트, 가상 스레드 CPU 등)인 점은 그리지 않고 차트 구석에 "N점 측정 안 됨"(`xlog-not-measured`). 호버·클릭·키보드 띠 선택·선택 요약(클라이언트 부분)은 고른 관점의 값을 쓴다 |
| 관점과 선택 | 관점을 바꾸면 `sel`의 시간 띠는 두고 y 경계는 0~무한으로 푼다. 응답시간 관점의 선택은 지금처럼 `min_ms`/`max_ms`, 다른 관점의 선택은 트랜잭션 검색 필터·서버 요약 본문에 `y`·`y_min`·`y_max`로 같은 사각형을 묻는다(C-331 (6), `f=`의 응답시간 필터는 `min_ms`/`max_ms`로 함께). 목록 미리보기(점 → 목록)는 응답시간 관점에서만이고 다른 관점은 서버 목록을 기다린다. "탐색에서 열기"는 탐색 화면이 관점을 모르므로 시간 띠만 넘긴다 |
| 드래그 모드 | 도구 줄 세그먼트 `영역 선택`(기본) / `시간 확대`(`xlog-drag-mode`), 단축키 `m`(XLog 화면에서만, §13 표). 시간 확대는 드래그한 시간 폭(최소 1초)으로 상단 시간 범위를 바꾸고(실시간이면 끄고 절대 범위) 이전 범위를 화면 안 스택(최대 20)에 쌓는다. 도구 줄 `뒤로`·`처음으로(N단계)`가 스택을 되돌린다. URL에는 현재 범위만(스택은 URL·새로 고침에 남지 않음), 사용자가 범위를 직접 바꾸면 스택은 더 쓰이지 않는다. 확대 모드에서는 키보드 띠 선택(Enter로 확정)도 같은 확대이고, 점 클릭은 모드와 상관없이 상세를 연다. 모드는 화면 상태(zustand), URL 아님 |
| 그룹 탭 | 목록 자리 탭(`xlog-analysis`): 트랜잭션(기본, 기존 목록)·서비스·인스턴스·사용자·IP·트레이스·에러, URL `group=`. 그룹 탭은 `GET /apps/{appId}/xlog/groups`(`group_by`, 선택의 시간 띠·`f=` 중 XLog API 필터·응답시간이면 `min_ms`/`max_ms`, 다른 관점이면 `y`·`y_min`·`y_max`, `limit` 50)로 열 키(이름)·건수·에러·평균·최대·합(관점 단위, 개수 관점은 개수). 서버 순서 그대로, 잘리면 "상위 N / 전체 M". 행을 누르면 그 값으로 필드 필터를 바꾸고(같은 필드의 `eq`만 교체, IP는 `f.remote_ip`, 에러는 `f.error_class`) 트랜잭션 탭으로 간다. 선택 없음은 안내, 빈 결과는 EmptyState, 사용자·IP가 앱의 개인정보 모드(마스킹·끔) 때문에 없으면 400 `group_by`/`not_collected`를 오류가 아니라 정보 안내(`xlog-groups-not-collected`)로, 다시 묻지 않음. 키·이름은 수집 데이터라 SafeText |
| 라이브 다중 앱 | `/live` 카드가 가져다 쓰는 `features/xlog/live/LiveXLogPanel`(C-329 (2)): 앱 최대 12개, 앱마다 컨트롤러 1개와 WS `xlog` 구독 1개(같은 `fields`)가 버퍼 하나에 쓰고 점마다 앱 번호(`source`)를 둔다. 사전은 공유. 앱 색 켜면 색 기준 `source`(위치 순서로 고정된 팔레트, 범례 = 앱 이름 텍스트). 드래그는 `onAnalyze({selection, yField, window, apps: 앱별 점 수})`로 알리고, `liveAnalysisHref`가 앱 하나의 XLog(절대 범위·실시간 끔·`sel`·`y`) 링크를 만든다. 일부 앱만 실패하면 남은 점을 그리고 실패 수를 보인다 |

### 9.4 트랜잭션 상세 `/apps/:appId/transactions/:txId` (05 §2.2)

8장 설계. 데이터: 트랜잭션 상세 API(헤더·step·사전 해석·stack 프레임 해석·같은 서비스 p50/p95·백분위 위치·호출자·`profileStatus: 'captured'|'sampled_out'|'lost'`), 정상 요청 1건 API(같은 서비스·기간·정상 중 중앙값 근처). 체크표: 05 §2.2 11개 항목 → SummaryBar(05 §2.2 상단 요약 열거 항목 전부, 개수가 아니라 그 열거로 판정, C-207 (4)), PercentilePosition, CompareButton, Timeline(selfTime·stackIcon), TreeTab(collapse), SqlTab(대기/실행 분리·풀 이름·링크), ExtTab(failKind 배지·링크), ErrorTab(그룹 링크), StackView, ProfileStatusBanner(D-07), CallerLink, LogLink(F-U18), ExportJson, CopyLink.

재설계 배치(§9.13, C-265 (3)), 위에서 아래로:

- **목록 이동 줄**: 연 목록으로 돌아가기(`back`이 XLog면 "XLog로 돌아가기", 탐색이면 "트랜잭션 탐색으로 돌아가기", 그 밖 같은 출처 경로는 "목록으로 돌아가기"), "목록 N / 전체"와 이전 ‹·다음 ›(아이콘 버튼, `aria-label`, 못 쓰면 비활성 + 이유 글자), 오른쪽 끝 트랜잭션 ID(mono)와 그 바로 뒤 복사 버튼(CopyValueButton, 디자인 5차). `back`은 `/apps/:appId/xlog`와 `/apps/:appId/explore`를 목록으로 읽는다(같은 XLogQ·같은 검색 변환).
- **ProfileStatusBanner**(D-07, 기존 그대로).
- **머리 카드**: 상태 알약(HTTP 상태 + 에러면 빨간 "에러", 정상이면 초록 "정상", HTTP 상태 없음은 그 문구), 서비스(`h1`, mono, 화면 제목), 도구 줄(주 버튼 "트레이스 열기"(트레이스 ID 없으면 `aria-disabled` + 툴팁 사유), "로그 열기"(템플릿 없으면 `aria-disabled` + 툴팁 사유, 사유는 접근 가능한 설명), "링크 복사", "더 보기" 메뉴(JSON 내보내기 = 서버 export, 트랜잭션 ID 복사), 결과 알림은 한 줄 live 영역). 버튼 사이에 설명 문장 없음. **사실 줄 7칸**: 응답시간(15px)·시각·인스턴스(인스턴스 상세 링크)·버전·스레드(mono)·트레이스 ID(mono, 복사)·원격 IP(수집 모드 짧게, 전체 문구는 툴팁). **시간 구성 막대**(14px): SQL `sql.time_ms`(`--step-sql`)·외부 `ext.time_ms`(`--step-http`)·커넥션 대기 `sql.wait_ms`(있을 때만, `--step-dbc`)·코드(나머지, 회색), 응답시간으로 잘라 넘치지 않음, 범례에 값·SQL 문장 종류 수·호출 수, 막대는 모든 부분을 말하는 `role="img"`. 오른쪽에 **PercentilePosition**을 작은 회색 상자로(같은 서비스 전후 30분, "그중 N%보다 느림", p50·p95·건수, 눈금, "정상 요청 1건 나란히 보기").
- **작업 영역**: 탭 카드(밑줄 탭, 개수, 에러 탭 빨강; 타임라인 탭에 **"임계 경로 강조"** 체크(기본 켬))와 오른쪽 **단계 패널 카드**(340px). 타임라인·호출 트리 탭은 패널 칸을 늘 두고 선택이 없으면 "선택한 단계 없음 + 행을 고르라는 안내"를 보인다. SQL·외부 탭은 행을 고르면 패널을 연다.
  - 타임라인: 유형 배지(단계 토큰의 옅은 바탕 + 왼쪽 색 + 본문색 글자. 색은 단계 종류, 글자는 외부 호출의 호스트가 `redis://`면 "Redis", MESSAGE의 호스트가 `kafka://`면 "Kafka", 그 밖 MESSAGE는 "Message". 트리·외부 호출 표·step 패널·요약 step과 트레이스의 외부 노드 배지·`kafka:<topic>` 피호출 호출 행("Kafka message to")도 같은 규칙, `model/stepLabel.ts`, C-279 (9). 외부 호출의 호스트가 `mongodb://`면 "MongoDB", MESSAGE의 호스트가 `amqp://`면 "RabbitMQ", `rabbitmq:<queue>` 피호출 호출 행은 "RabbitMQ message to", C-281 (1)(2). 외부 호출의 호스트가 `grpc://`면 "gRPC", 피호출이 `GRPC /…` 서버 트랜잭션이면 호출 행 "gRPC call to", C-281 (3)), 접힌 반복은 이름 뒤 `× N`(실행 수) 칩, 같은 SQL(`sql_id`)이 이 요청에서 **10회 이상**이면 그 접힌 반복·에이전트 접힘 step에 **N+1 배지**(툴팁에 횟수). 임계 경로(`model/criticalPath.ts`, UI 계산: 끝에서 거꾸로 가장 늦게 끝나는 자식 → 그 시작 전에 끝나는 자식…, 겹치는 자식은 잘라 포함, STACK·ERROR·SUMMARY 제외)는 막대 굵은 윤곽 + 시간 굵게. 접힌 반복을 활성화하면 펼침과 함께 패널에 선택된다.
  - 단계 패널: SQL은 원문(CodeBlock) → 시작·경과(비중)·자기 시간·반복·DB·행·exec·fetch·배치 → 바인드 값(ParamsView, 모드) → "SQL 통계"·"이 SQL을 실행한 트랜잭션"(탐색 `f.sql`) 링크 → 실패한 단계의 에러. N+1이면 위에 경고 문장. 접힌 반복 패널: `유형 × N`, "접힌 반복 실행", N+1 문장(횟수·합계·응답시간 비중), 실행 수·합계·회당 평균 · 최대·행(첫 실행)·DB·바인드 모드·에러 수, 같은 링크. 외부 호출·ERROR·STACK·SUMMARY는 기존 필드 그대로.
- 타임라인 이름 열 기본 폭은 타임라인의 45%(디자인 5차, A-07: 1366에서 풀 이름·SQL이 몇 글자만 남았음, 끌어서 바꾸면 `argos.ui.txTimelineLabelRatio`), 이름 쌍(풀·호스트 + URL·JDBC 대상)은 앞 이름이 최대 45%까지 줄지 않고 뒤 URL이 먼저 잘린다. 사실 줄의 인스턴스는 InstanceName. SQL 탭 표는 SQL 열이 남는 폭을 갖고 고정 열 합이 1366 카드 안(X-09).
- **요청 상세 카드**("요청 상세"): 요청 URL 뒤 복사 버튼. 05 §2.2 열거 중 머리 카드에 없는 항목(서비스·요청 URL·환경·종류·CPU·할당 메모리·SQL·커넥션 대기·외부 호출·에러·사용자 ID·헤더·요청 ID·호출자·계측되지 않은 시간·플래그). **CallerLink**는 호출자 칸의 "호출자로 이동"(호출 트랜잭션을 모르면 비활성 + 칸 안의 보이는 이유 글자를 `aria-describedby`).
- 로딩은 머리 카드·사실 7칸·타임라인·패널 모양의 스켈레톤(2초 뒤 "아직 불러오는 중", `data-slow`).

### 9.5 트레이스 뷰 `/traces/:traceId` (05 §2.8)

트리(좌) + 타임라인(우), 노드 = 트랜잭션 또는 외부 호출. 노드 라벨: 앱(환경)·서비스·인스턴스·시간·상태·버전. 호출자 HTTP step과 피호출자 트랜잭션을 둘 다 그리고 차이를 "네트워크·대기" 회색 구간으로(D-05). 누락 노드 3종 구분(미계측 외부 노드 / "아직 수집되지 않음 [다시 조회]" / 프로파일 미수집 사유). 임계 경로 강조(가장 긴 경로를 굵은 테두리). 노드 클릭 → 상세, 앱 노드 → 대시보드(같은 시간). trace id 복사, 로그 열기, JSON 내보내기. 머리(디자인 5차, X-07·A-06·A-07): 주 버튼은 "로그 열기" 하나(로그 링크가 없으면 aria-disabled + 사유 툴팁), "더 보기" 메뉴에 JSON 내보내기·다시 조회, 트레이스 ID 바로 뒤 복사 버튼. 타임라인/로그 전환은 공용 Segmented. 트리 쪽 라벨 열은 타임라인 폭의 57%(1366에서 약 640px, 넓은 화면에서 넓어짐), 인스턴스 열은 InstanceName. 데이터: 트레이스 API(`?ts` 힌트, 없으면 24h, 트랜잭션 ≤ 500, `missing` 표기). 앱 단위 권한(C-276): 서버가 `restricted: true`로 보낸 트랜잭션(볼 수 없는 앱)은 같은 자리·같은 시간 막대로 그리되 라벨은 "제한된 애플리케이션"(이름·환경·서비스 없음), 상세·대시보드 링크 없음, 툴팁·노드 패널은 시간만, 범례·앱 흐름·임계 경로의 그 앱도 같은 라벨.

### 9.6 액티브 트랜잭션 `/apps/:appId/active` (05 §2.6)

```
┌ 진행 중 142 · 8초 이상 7 · 인스턴스별 최대 31 │ [⏸] N초 전 기준 │ [알림 규칙] ┐
│ 인스턴스별 막대: order-1 ████████▌ 31   order-2 █████ 18 (색: <1s 초록 1~3s 노랑 3~8s 주황 ≥8s 빨강) │
├ 목록: 인스턴스 서비스 경과 상태(SQL 실행 중: SELECT … / 외부 호출 중: pg.example.com / 커넥션 대기: HikariPool-1 / 메서드) 스레드 사용자 IP 종류 시작 │
│ 행 선택 → [이 스레드 스택] [인스턴스 스레드 덤프] [같은 서비스 최근 완료] │
```

항상 실시간(WS `active` 토픽, 5초 스냅샷). 목록 열 순서(디자인 5차, A-09): 경과·현재 상태·서비스(남는 폭)·인스턴스(InstanceName, 파드 꼬리 유지)·스레드·사용자·IP·종류·시작, 고정 열 합은 1366 카드 안. 막대·요약의 인스턴스 이름도 InstanceName. 막대 클릭 → 인스턴스 필터. 기본 정렬 경과 내림차순. 필터 인스턴스·서비스·종류·상태. 끊김 배지. 체크표: 05 §2.6 7개 항목 → InstanceBars(4단계 색, 설정 가능), ActiveTable(필수 열 9개), 정렬·갱신·일시정지·필터, RowActions(단일 스레드 스택 명령 → 결과 모달), SummaryBar, WsStaleBadge, "N초 전 기준".

"N초 전 기준"은 표시 중인 스냅샷의 나이를 서버 시계(push `t` 또는 REST `meta.generated_at` − `snapshot_at`)로 잰 값이다. 에이전트 스냅샷 주기 5초와 서버 push 주기 5초가 서로 독립이므로 정상 동작에서의 상한은 11초다(서버 시계 ±2.5초 포함, T-E2E-active-21, C-225 (6)). 경과 색 임계는 뷰어별 `localStorage`(`argos.ui.activeThresholds`) > 운영자 기본값(`argos.ui.active-thresholds-ms`, REST `default_thresholds_ms`) > 1/3/8초 순이다(C-225 (3), C-241 (1)).

**실행 중 상세(JENNIFER P0 (5), C-319)**: 목록 위 세그먼트 `전체 | 실행 중 SQL | 실행 중 외부 호출`(URL `view=all|sql|http`).

| 보기 | 내용 |
|---|---|
| 실행 중 SQL | 상태 `SQL`·`FETCH`·`DBC` 행만. 열: 단계 경과(`step_elapsed_ms`, 색 임계는 경과와 같다)·단계(실행/읽는 중 N행/커넥션 대기)·SQL 요약(SafeText 한 줄, 툴팁 전문)·DB 대상·트랜잭션 경과·이 요청의 SQL 수(`sql_count`, 20 이상이면 'N+1 의심' 배지)·서비스·인스턴스. 묶음 토글(같은 SQL별 건수·최장, §9.7 '지금 실행 중인 SQL' 카드와 같은 규칙) |
| 실행 중 외부 호출 | 상태 `HTTP` 행만. 열: 단계 경과·호스트·"METHOD /path"(`http_detail`, SafeText)·트랜잭션 경과·서비스·인스턴스. 호스트별 묶음 토글 |
| 행 펼침 | 단건 `GET /apps/{appId}/active/{txId}`: 정규화 SQL(CodeBlock), 바인드(모드 배지 `masked`·`partial`·`full`, `masked_by_role`이면 "권한 필요" 안내), 버튼 [지금까지 프로파일] [이 스레드 스택] |
| 지금까지 프로파일 | 운영자 이상. `active_profile` 명령 → 결과를 트랜잭션 상세 step 트리(8장)를 '진행 중' 모드로 그린 모달: 상단에 "근사 사본, N초 전 기준"·`summarized`·`truncated` 표시, 끝나지 않은 step은 점선 막대와 "실행 중" 배지. [다시 가져오기](쿨다운 1초). 트랜잭션이 이미 끝났으면 "완료됨, 상세 보기" 링크 |

에이전트가 세부 필드를 보내지 않으면(이전 버전) 두 보기의 단계 열은 '-'이고 안내 한 줄("에이전트 X.Y 이상에서 표시")을 보인다.

### 9.7 통계: 서비스·SQL·외부 호출·에러 (05 §2.5)

공통: DataTable Top N(정렬 전환 세그먼트: 총 시간·횟수·평균·p95·에러), 값 클릭 필터, 변화율 열, 종류·환경 필터, CSV. 상세는 우측 드로어 또는 라우트.

| 화면 | 상세 구성 |
|---|---|
| 서비스 | §9.13 허브 구성(C-265 (1)). 위치 표시(앱 › 서비스 › 이름), 머리 알약(에러율·Apdex는 신호 색 단계 1%·5% / 0.85·0.7, 버전은 기간 안 마지막 배포와 경과, 배포가 없으면 유일한 버전), "목록으로"·"XLog에서 보기" 링크와 주 버튼 "느린 요청 탐색"(`/apps/:appId/explore`, XLog URL 스키마 `f.service`·`f.elapsed_ms.gte=1000`·시간·종류). 핵심 신호 4카드(요청 수 = 시리즈 합·초당, 에러율, 응답시간 p95 큰 값 + p50·p99, 시간 구성 SQL·외부·나머지 비중; 앞의 셋은 기간 추이 SVG와 배포 점선, 이전 같은 길이 대비 변화는 서비스 목록 `compare_prev`. API에 시간 구성·p50 시계열이 없어 시간 구성 카드는 막대, 응답시간 추이는 p95·p99). "시간은 어디에 쓰였나"(평균 요청을 `sql_time_ratio`·`ext_time_ratio`와 나머지 = 1 − 둘로 나눈 100% 막대 + ms·비중, 커넥션 대기 구획 없음, 비중 합 > 1이면 비동기 겹침 안내) + 버전 비교 표(`stats-by-version`, 배포 순서, 기간 이전 버전 먼저, 마지막 버전의 p95·에러율 변화, 버전 → XLog `f.version`). 응답시간 분포(원본 구간의 XLog 점으로 UI에서 계산, 24칸 + 열린 마지막 칸, 느린 기준부터 느림 색·실패는 위에 에러 색, p50·p95 점선, "1초 이상 N건 · 탐색", 서버 표본 추출이면 정상 점 가중 N과 "≈", 숨은 대체 표). 탭(`tab=`): SQL(`stats-top-sql`: 그 서비스 트랜잭션 중 실행 비중·건수, SQL 목록에서 대상 DB·실행당 평균·행 수. 요청당 실행 수는 서비스별로 기록되지 않아 N+1 배지 없음), 외부 호출(표본 안내), 에러 그룹, 인스턴스(이름은 인스턴스 목록, 인스턴스 상세 링크), 대표 트랜잭션(검색 API: 가장 느림·최근 실패·p50 ±10%, 탭을 열 때만 조회). 오른쪽 의존성: 부르는 곳은 서비스별 기록이 없어 안내 + 맵 링크, 부르는 곳 목록은 DB(SQL 목록 대상)·외부 호스트, 시간 비중은 유일한 DB·호스트일 때만, 문제 배지(SQL 에러·느린 SQL 평균 ≥ 1초, 호출 에러율 1%·5%·느린 호출). 아래 추이 차트(count·에러율, avg·p95·p99, 이벤트 마커·수집 중단, 드래그·점 → XLog). 부가 요청(서비스 목록 행, SQL 목록, XLog 점, 검색, 인스턴스)은 실패해도 그 카드만 '—'·안내, 화면 상태는 상세 응답이 정한다. 로딩은 카드 모양 스켈레톤 |
| SQL | 목록 위 **지금 실행 중인 SQL** 카드(§9.13, C-265 (4)): 액티브 스냅샷(REST + `active` 토픽, 액티브 화면과 같은 갱신)의 상태 `SQL` 요청을 SQL 문장(`state_detail`)별로 묶어 건수·최장 경과·인스턴스(2개 + "+N"), 동시 3건 이상·최장 3초 이상이면 "락 대기 의심" 배지(툴팁·보조 기술 문구: DB 내부 락·세션은 DB 모니터링 범위로 Argos가 보지 않음), 상위 5묶음 + "N개 더", 행·링크 → `/apps/:appId/active?f.state=SQL`, 빈 상태(아이콘·사실·다음 행동·버튼), 스냅샷 나이·갱신 멈춤 표시, 실패는 카드만. 상세: 추이, 실행 서비스 목록(건수·비중), 실행 인스턴스 분포, DB(데이터소스)별 분리, 커넥션 대기 합계, 정규화 SQL·원문(CodeBlock), 관련 트랜잭션(배너: "프로파일 수집 트랜잭션만 표시") |
| 외부 호출 | 호스트(+경로 패턴)별 호출수·p50/p95·에러·타임아웃·연결 실패, 추이, 호출 서비스, 관련 트랜잭션, 맵 노드 링크 |
| 에러 | 그룹별 횟수·최초·최근, "신규" 필터(최초 발생이 선택 기간 내), 대표 스택(앱 프레임 굵게), 마스킹된 메시지 패턴, 영향 서비스, 버전별·인스턴스별 분포, 최근 트랜잭션 10건. **이슈 상태**(C-266): 열림·해결됨(해결 버전 선택 가능)·무시, 해결 뒤 다시 발생하면 **회귀** 배지와 다시 열림(해결 버전이 있으면 그 버전 이후 발생만 회귀), 상태 필터, 변경자·시각·메모 이력(PG). 구현: 목록에 상태 알약 열(● 열림·회귀·해결됨·무시, 회귀는 DOWN 옅은 톤)과 운영자·관리자만 보는 동작 열(열림: 해결·무시, 회귀: 다시 해결·열림으로 두기·무시, 해결됨: 다시 열기, 무시: 무시 해제), 툴바의 상태 세그먼트(URL `status`, 기본 `open` = 열림 + 회귀, 회귀만·해결됨·무시·전체, API `status`로 서버가 좁힘). 동작은 모달(해결이면 해결 버전 입력, 메모 ≤ 500자 선택, 결과를 말하는 버튼)에서 `PUT .../status`를 보내고 목록·상세를 다시 묻는다. 상세: 머리 알약, 이슈 상태 카드(회귀면 DOWN 옅은 톤 + "다시 열린 이유" 문장, 마지막 변경자·시각·해결 버전·메모, 동작), 아래에 상태 이력(최신순 50개). 회귀 판정은 서버가 읽을 때 계산하고(14 §4.8) UI는 다시 계산하지 않는다. 메모·버전·사용자 이름은 텍스트로만 렌더 |

데이터: 각 통계 API(`source` 표기, 백분위, 변화율은 `compare=prev` 옵션으로 서버가 계산), 상세 API.

디자인 5차(ADR-0010 C-283, 감사 S-06·S-10·S-11·X-01·X-02·X-09): 목록 위 **앱 추이 띠는 기본 접힘**(머리 한 줄 + "차트 보기", 뷰어 선택은 localStorage `argos.ui.statsTrend`)이라 순위 표가 1366×768 첫 화면에서 시작하고, 펼치면 세 차트의 이벤트 표식 범례는 차트 위 한 곳(`ChartMarkerLegend` + `markerLegend="none"`). 에러 목록 기본 열은 1366 카드 안(예외 이름 256px, 영향 서비스 160px). 실행 중 SQL 카드의 인스턴스는 `InstanceName`(구별 꼬리 유지). 서비스·외부 호스트·예외 클래스 상세 제목 뒤에 복사 버튼(`CopyValueButton`), 에러 상세에 "에러 로그" 링크(§9.18). 허브 신호 카드의 아래 글(배포 점선·버전, Apdex 설명)은 두 줄까지. 절대 시각 열(관련·최근 트랜잭션 시각, 버전 비교의 배포 시각)은 `timeZone: true`로 머리에 시간대, 상대 시각 열(에러 목록 최근·최초 발생)은 `timeZone: false`.

**JDBC 자원 문제(JENNIFER P0 (2), C-310)**: SQL 통계 화면에 탭 `SQL | 자원 문제`(URL `tab=jdbc-issues`). `GET /apps/{appId}/jdbc-issues`.

| 구역 | 내용 |
|---|---|
| 머리 | 종류별 건수 알약 6개(커넥션 미반납·커밋 누락·장기 보유·Statement 미종료·ResultSet 미종료·과도한 fetch, 심각 둘은 위험 색), "지금 장기 보유 중 N"(풀별), 표본 안내("SQL별 수는 프로파일 표본 기준") |
| 묶음 표 | 묶기 `종류 | SQL | 풀 | 서비스`. 열: 종류·SQL 요약 또는 풀·서비스·건수·트랜잭션 수·최장 보유·최대 행·처음·마지막·예시 트랜잭션 링크·획득 스택 유무 |
| 트랜잭션 밖 | 배치·스케줄러가 쥔 커넥션(`outside_tx`) 목록 |
| 이동 | 행 → XLog(`f.jdbc_issue=<kind>`)·트랜잭션 상세 |

트랜잭션 상세(9.4): `jdbc_issues`가 있으면 머리에 경고 알약(종류 이름), step 트리에 `JDBC_ISSUE` 행(경고 아이콘, 종류·개수·보유 시간, 획득 스택이 있으면 펼침, 앱 프레임 굵게). XLog 점 툴팁에 "JDBC 자원 문제" 한 줄.

### 9.8 인스턴스 상세 `/instances/:instanceId` (05 §2.7)

탭 `metrics`(기본)·`env`·`commands`·`dumps`·`profiling`(C-279 (6))·`crashes`(C-282 (2)). 상단 헤더는 05 §2.7 첫 항목 전부(StatusBadge, 메타 16개, IP 수집 모드·가상 스레드 모드 배지). **머리 배치(C-283, 가독성 감사 O-01)**: 제목 줄에 상태 배지와 주의할 것의 알약(구버전·호환 불가, 시간 오차 1초 이상(설명은 힌트), 24시간 유실, 비활성 모듈 수; 용어집 용어), 사실은 '라벨 값' 한 줄씩 1366에서 4열(1920에서 6열) 격자(값은 한 줄, 잘리면 TruncationPeek, 주의 값은 경고 색), 마지막 비정상 종료(상대 시각, 누르면 비정상 종료 탭, `GET /instances/{id}/crashes` 최신)를 더해 탭이 1366×768 첫 화면 안에서 시작한다. metrics 탭 맨 위 **상태 띠**(`metrics/health.ts`·`HealthStrip`): 힙 마지막 값/최대(85% 높음·95% 매우 높음), 기간 GC 정지 합과 최장(GC 이벤트 요약, 1초 이상 정지가 있으면 높음; 요약이 없으면 정지 카운터 합), 스레드 live·peak, 프로세스 CPU(80%·95%), 가장 바쁜 커넥션 풀(대기 먼저, 다음 사용률; 대기 또는 90% 이상 높음, 둘 다 매우 높음). 같은 지표 응답을 쓰고(추가 요청 없음) 타일을 누르면 그 차트로 스크롤, 보고 안 된 값은 —. 모든 패널 범례에 선마다 마지막 값(O-04). 명령 탭의 버튼은 두 묶음(O-06): 'JVM 조회'(스레드 덤프·단일 스택·자가 진단·로드된 클래스·환경 덤프, 애플리케이션 영향 없음)와 'JVM 변경·부하'(설정 다시 읽기·힙 히스토그램·GC 실행, 경고 테두리와 결과 설명). metrics: TimeSeriesChart 11종(힙 영역별·GC 수집기별·스레드·클래스·CPU·FD·Tomcat 커넥터별(스레드·연결 두 패널, C-277 (3))·풀별·시스템 4종), 기준선·마커. Tomcat 스레드 패널에는 처리 중 HTTP 요청의 5초 구간 최대(`argos_http_inflight_max`), 커넥션 풀 패널에는 풀별 사용 중 커넥션의 구간 최대(`jdbc_pool_active_max`)를 '구간 최대' 선으로 더한다(C-279 (7)). 풀의 구간 최대는 그 풀 묶음의 선이라 풀 크기의 20배 규칙(13.1) 비교 대상에 들어간다. env: JVM 옵션, 마스킹된 환경변수·시스템 프로퍼티(관리자만, 아니면 "관리자 권한 필요" 안내), 유효 설정 표(값·출처 파일/환경변수/서버 푸시), 원격 변경 허용 키, 모듈 상태 표, 자가 진단 결과. commands: 이력 표 + 실행 버튼(역할별 노출: 스레드 덤프·단일 스택·자가 진단·로드된 클래스는 운영자, 설정 리로드·환경 덤프·힙 히스토그램·GC 실행은 관리자, C-279 (5)), 실행 확인 모달(영향 설명. 힙 히스토그램·GC 실행은 전체 GC로 앱이 멈춘다는 경고 Notice, 로드된 클래스는 선택 패키지 접두 입력과 검증), 쿨다운 표시(힙 히스토그램·GC 실행은 `GET .../commands/cooldowns`의 시각까지 버튼 비활성 + "HH:MM부터 다시 실행 가능"), 결과 폴링(명령 TTL 60초 → 만료 표시). 결과 보기: 힙 히스토그램은 순위·클래스·모듈·객체 수·바이트·힙 비율 표(상위 100), 로드된 클래스는 전체·일치 수와 이름 필터가 있는 목록(그리는 행 ≤ 1,000), GC 실행은 전후 힙·해제량·소요·GC 횟수. 실행 불가 JVM은 이력에 "이 JVM에서는 실행할 수 없음". dumps: 스레드 덤프 뷰어. profiling: 프로파일링 세션(F-A18). 인스턴스 화면에 둔다(세션은 JVM 하나에서 재변환되고 요약도 그 인스턴스의 트랜잭션을 읽으므로, 앱 화면이 아니라 여기). 관리자는 메서드 패턴 입력란(한 줄에 하나, ≤ 50, 형식·금지 접두를 입력 중 검사)과 기간(1·5·10·15·30분)으로 시작하고, 실행 중이면 남은 시간(1초 갱신)과 "지금 중지"를 본다. 운영자는 조회만("관리자만" 안내). 세션 이력(상태·시각·패턴 수·기간·거부 코드)에서 고른 세션의 메서드별 요약 표(메서드·호출 수·총·평균·최대·트랜잭션·가장 느린 호출의 트랜잭션 링크, 실행 중이면 5초 갱신). 메서드 이름은 SafeText(title 없음).

명령 탭의 '힙 덤프' 패널(ADR-0010 C-282 (3), SEC-94, `HeapDumpPanel`): **관리자에게만** 보인다(`commands.heap-dump`). 설명(분석은 Eclipse MAT·VisualVM, Argos는 분석하지 않음), '힙 덤프 받기' 버튼(실행 중·30분 쿨다운·저장 공간 가득 참이면 비활성, 쿨다운은 다시 가능 시각), 확인 대화상자의 경고 셋(수 초~수십 초 멈춤, 파일 ≈ 사용 힙·여유 공간 1.5배·8 MiB/s, 메모리의 비밀·개인정보를 마스킹 없이 담고 관리자만 내려받으며 N일 암호화 보관·감사), 저장 사용량 `used / max, N일`, DataTable(요청 시각·요청자·상태(올리는 중 % + 진행 막대, 실패 사유)·크기·만료·작업: 내려받기 링크 `<a download>`(같은 출처 GET, 메모리를 거치지 않음)·삭제(확인 대화상자)). 가장 최근 덤프가 `disabled`면 켜는 방법(에이전트 로컬 `argos-agent.yml`에 `diagnostics.heap-dump.enabled: true` 후 재시작, 서버에서 바꿀 수 없음), `unsupported`·`insufficient_space`는 각 안내, `too_large`는 에이전트가 남긴 경로를 텍스트로(SafeText, title 없음). 상태는 진행 중일 때 2초마다 다시 읽는다.

스레드 덤프 뷰어: 상태별 그룹(접기), 동일 스택 묶기(해시 기준, "×N"), 락 관계(보유 → 대기 화살표 목록, 데드락 배지), 가상 스레드 배지, 검색(스레드 이름·클래스·메서드), 진행 중 트랜잭션 매칭(스레드 → 트랜잭션 링크, 스냅샷 기준), 원문 다운로드(서버 API), 최근 20개 선택, 잘림 표시. **두 덤프 비교**(C-266): 같은 인스턴스의 덤프 둘을 골라 상태별 스레드 수 변화, 두 덤프에 모두 같은 스택으로 남은 스레드(멈춤 의심, 강조), 새로 생긴·사라진 스레드, 락 보유·대기 변화를 나란히 보인다(클라이언트에서 계산, 서버 변경 없음). 구현: 덤프 탭의 "두 덤프 비교" 버튼(열람 가능한 덤프가 둘 미만이면 비활성 + 사유)이 본문을 비교 보기로 바꾼다(화면 상태, 목록에서 고른 덤프가 뒤쪽 기본, 앞쪽은 그 직전 덤프, 두 선택은 시각 순으로 자동 정렬). 같은 스레드 판정은 JVM 스레드 id + 이름(재기동으로 id가 재사용돼도 섞이지 않게), id 없는 스레드는 이름과 그 이름 안의 순번. "멈춤 의심"은 같은 상태·같은 프레임이면서 BLOCKED, 같은 트랜잭션, RUNNABLE인 스레드만 강조(WARN 옅은 톤 + ● 알약)하고, 같은 스택으로 기다리는 나머지(대개 쉬는 풀 스레드)는 건수만 적는다. 락 표는 같은 보유자가 두 번 모두 잡고 대기자가 있는 락(계속되는 경합)을 먼저 보이고 대기자 수 변화를 증감으로 표시한다. 한쪽 덤프가 잘렸으면 비교가 남은 스레드만 다룬다고 알린다.

GC 이벤트(F-A38, ADR-0010 C-282 (1), `GcEventsPanel`): `metrics` 탭의 차트 아래 'GC 이벤트' 카드. `GET /instances/{id}/gc-events`(화면 범위의 최근 7일까지, 500행)로 표(시작·수집기·원인·소요(정지/사이클 표기)·회수량·GC 후 힙, 최신순)와 요약 줄(이벤트 수·최장 정지·총 정지·회수량·1초 이상 정지 수, 범위 전체)을 보인다. 1초 이상 stop-the-world 정지는 행 왼쪽 위험 색 막대와 '긴 정지' 배지로 강조하고, 스위치 '긴 정지만'은 `min_ms=1000`으로 다시 묻는다. major 수집과 1초 이상 정지는 GC 횟수·GC 정지 차트에 표식(`gc`, 긴 정지는 위험 색, 최대 200개 긴 것부터)으로도 그린다. 수집기·원인·풀 이름은 SafeText(title 없음).

비정상 종료 탭(`crashes`, F-A38, C-282 (2), `CrashesTab`): viewer 이상. `GET /instances/{id}/crashes` 표(충돌 시각·오류 첫 줄(위험 색)·PID·파일 이름·크기, 최신순, 행을 누르면 선택, 처음엔 최신 보고 선택) 아래에 선택한 보고의 메타(충돌 시각·파일·파일 수정 시각·수신 시각)와 본문. 본문은 운영자 이상(`crashes.view-body`)만 요청해 CodeBlock(60줄 접기, 복사)으로 보이고, 그 밖 역할은 안내만 보인다(요청하지 않음). 잘린 보고는 안내, 끝에 '레지스터·메모리·환경 변수·라이브러리는 수집하지 않고 VM 인수의 비밀값은 에이전트가 가린다' 문구. 크래시 이벤트(`events.type=crash`)는 그 인스턴스의 모든 차트에 위험 색 표식(`crash`)이다. 빈 상태는 보고가 어디서 오는지(-XX:ErrorFile·작업 디렉터리·임시 디렉터리, 최근 7일, 다음 기동이 한 번) 설명한다.

- 머리와 탭 사이에 관계 패널: 인스턴스의 호스트와 그 앱이 쓰는 DB(앱 관계를 한 번 더 읽음).
- 관계 패널(ADR-0011 C-293·C-295 (1)·C-301, 공통 컴포넌트 `features/entities/RelatedPanel`): 엔터티 카탈로그(14 §4.23)에서 "사용하는 데이터베이스"와 "호스트"를 나란히(1,100px 미만은 위아래) 보인다. DB 행: 이름(SafeText, 데이터베이스 영역 `/databases/:entityId` 링크), "모니터링 중/모니터링 안 됨", 엔진·`host:port[/SERVICE]`, 클러스터면 "클러스터 · 인스턴스 N개", 멤버면 "소속 클러스터 <이름>", 마지막 확인(상대 시각), 별칭이 있으면 "다른 주소" 목록. 호스트 행: 정규화 호스트 이름(고정폭)과 앱이면 그 위 인스턴스 수. 상태: 불러오는 중(표 골격), 카탈로그에 아직 없음(첫 에이전트 접속 전, 카탈로그 없는 서버의 404 포함), 목록마다 빈 상태와 그것을 만드는 것(첫 JDBC SQL, 호스트 이름), 오류(재시도), 관계 1,000개에서 잘림 안내. 사용자가 볼 수 없는 엔터티는 서버가 빼므로 "볼 수 있는 엔터티만 나옵니다" 안내를 붙인다. 수집 이름·주소는 텍스트로만(`title` 속성·HTML 없음).

### 9.9 알림 `/alerts/*` (05 §2.4, §2.9)

- 이력(`/alerts`): 상단 고정 패널(발생·확인 목록, 심각도 건수, 채널 상태), DataTable(필수 열은 05 §2.9의 10개: 시각·앱(환경)·대상·규칙·심각도·상태 전이·현재값/임계치·지속·전송 결과(채널별)·ACK 사용자. 전이 사유 `reason`은 별도 열이 아니라 상태 전이 열 안에 표시, C-228 (3)), 필터(기간·앱·환경·심각도·상태·규칙·전송 실패만), 행 동작(딥링크·규칙 편집·ACK 메모 모달·"이 대상 알림 일시 중지" 모달), 알림 통계 탭(규칙별 발화 수·평균 지속·ACK까지·해제까지, 7일·30일).
- 규칙 편집(`/alerts/rules/:id`): 05 §2.4 필드 전부를 가진 폼(AntD를 화면에서 직접 쓰지 않는 ESLint F-U16 규칙에 따라 일반 필드로 구현, C-228 (3)). 섹션: 대상·종류·지표 / 조건(평가 창, 지속, 단위, 경고·심각 임계치, 최소 표본, no-data, 복구 임계치·지속, 기동 유예) / 일정(활성 시간대, 반복 음소거) / 알림(심각도별 채널, 재알림, 런북, 템플릿 — 허용 변수만 자동완성, 금지 변수 입력 시 즉시 오류) / 미리보기(최근 7일 발화 차트·횟수·최대 지속, 변경 시 재계산 디바운스 500ms). "템플릿에서 만들기" 대화상자(알림 화면 공용 `AlertDialog`, 부록 A 목록 → 폼 채움, 달라진 필드 점 표시). 복제·비활성·변경 이력.
- 채널(`/alerts/channels`): 목록(종류·이름·마스킹된 대상·최근 전송 성공/실패), 편집(URL 재입력 방식, 목적지 검증 결과 즉시 표시: 금지 대역 오류 문구), 테스트 전송 버튼(결과 상태 코드만 표시).
- 라우팅(`/alerts/routing`, ADR-0010 C-274, 메뉴 그룹 "알림"의 규칙 다음): 머리(제목·설명, 운영자+에게 현재 탭의 "새 정책"·"새 억제 규칙" 주 버튼 1개, 조회자는 "라우팅은 운영자와 관리자만 바꿀 수 있습니다" 한 줄)와 세그먼트 탭 2개.
  - 통지 정책 탭: 카드(설명 = "위에서부터 평가, 처음 일치에서 멈춤·계속, 규칙 채널 ∪ 정책 채널, 채널은 한 번", 머리에 "정책 N / 100"), 정렬 없는 DataTable(순서(번호, 운영자+는 ↑·↓ 버튼: 누를 때마다 모든 id로 순서 변경 요청 1회, 409면 "그사이 바뀌었습니다" 경고와 다시 읽기), 이름(+ 꺼짐 알약), 조건(칩 `label op value`, 없으면 "모든 알림"), 채널(이름, 삭제된 채널은 흐린 글자), 계속, 묶음 기준(없으면 기본 `app, env, severity` 흐리게), 재알림(규칙의 간격·안 함·값), 행 동작 "편집" + "⋯"(삭제는 확인 대화상자)). 빈 상태는 "정책이 없으면 각 규칙의 채널로만 갑니다" + 운영자+에게 "새 정책".
  - 정책 편집 대화상자: 이름, 사용 스위치, 조건 행(라벨 입력(내장 라벨 자동완성)·연산자 선택 `=`·`!=`·`in`·`glob`·값(`in`은 쉼표 구분)·행 삭제, "조건 추가"는 8개까지), 도움말(모든 조건이 맞아야, glob `*`·`?`, 정규식 없음, 없는 라벨은 불일치, 내장 라벨 목록), 채널 체크박스(이름·종류, ≤ 10), "다음 정책도 평가" 스위치, 묶음 기준·재알림 간격 입력(둘 다 비우면 기본). 검사는 저장을 누른 뒤 필드 아래에(서버 400 상세도 같은 자리), 100개 한도는 대화상자 안 오류 줄.
  - 억제 규칙 탭: 카드(설명 = 원인이 발생·확인 중인 동안 대상 통지 보류, 상태·이력은 남음, 원인이 풀리면 아직 발생 중인 대상을 한 번 통지; 머리에 "규칙 N / 50"과 운영자+에게 "권장 규칙 추가"(인스턴스 DOWN → 같은 app·env·instance의 다른 알림, 이미 있으면 비활성) + 정보 툴팁), DataTable(이름·원인 조건 칩·대상 조건 칩·같아야 하는 라벨·행 동작). 빈 상태 주 버튼은 "권장 규칙 추가". 편집 대화상자는 이름·사용·원인 조건·대상 조건(각 1~8)·같아야 하는 라벨(쉼표 구분).
  - 1366·1920 폭과 라이트·다크 테마에서 가로 스크롤 없음(조건 칩은 줄바꿈, 13.1). 이름·조건 값·채널 이름은 SafeText.
- 규칙 편집의 라벨과 라우팅(C-274): "알림" 섹션 앞에 "라벨과 라우팅" 섹션(키 = 값 행 ≤ 10, 행 삭제·"라벨 추가", 키 규칙·내장 이름 예약·중복·값 1~64자 검사, 힌트에 예 `team = payments`), 메시지 템플릿 아래에 `{{labels.<key>}}` 안내 한 줄. 오른쪽 패널의 미리보기 아래 "라우팅": 규칙이 모두 유효하면(이름 없으면 자리 표시 이름) 500 ms 뒤 `POST /alerts/routing/preview`(이전 요청 취소), 심각도마다 카드(일치한 정책(계속 표시)·채널(이름 + 출처 규칙·정책)·지금 보류시키는 알림·보류될 수 있는 억제 규칙·접힌 라벨 목록), "instance·service·host 라벨은 표시하지 않음" 한 줄과 "알림 라우팅 열기" 링크. 유효하지 않으면 "규칙을 완성하면…", 실패는 흐린 한 줄(경고 역할 없음).
- 이력의 보류 표시(C-274 (3)): 억제가 통지를 보류한 전이는 전송 결과 열에 "보류: <원인 규칙 이름>"(경고 색, 툴팁 "억제 규칙이 통지를 보류했습니다…")을 보이고 "통지 없음"은 쓰지 않는다. 원인 이벤트가 보존 기간으로 사라졌으면 "알림(이력에 없음)".
- 조직·사람 통지(ADR-0010 C-284 (5)~(7)):
  - 정책 편집 대화상자: 채널 아래 "조직"(검색 선택으로 추가, 칩마다 제거 버튼, ≤ 10, 조직이 아무에게도 닿지 않으면 칩에 "아직 받을 사람 없음", 없어진 조직은 "더 이상 없는 조직")과 "사람(이메일)"(≤ 20, 주소 없는 사람은 "이메일 주소 없음"). 선택 목록은 `GET /alerts/routing/recipients`(이름과 주소 유무만). 도움말: 조직은 자기 알림 설정대로, 사람은 주소가 있고 앱을 볼 수 있을 때만.
  - 정책 표의 대상 열(열 이름 "대상"): 채널 이름 다음에 "조직 <이름>", "사람 <이름>"을 한 줄에 하나씩. 아무것도 없으면 "대상 없음".
  - 규칙 편집의 라우팅 미리보기: 채널 출처에 "조직"(담당 조직 채널)을 더하고, "조직"(출처: 담당 조직·정책, 구성원 이메일이면 "구성원 N명에게 이메일")과 "사람(이메일)"(출처: 정책·조직·개인 구독, ≤ 100명과 "외 N명", 아래에 "발송할 때 다시 확인" 안내) 두 목록을 보인다. 채널이 없어도 사람이 받으면 "채널 없음."만 쓴다.
  - 이력의 전송 결과: 대상마다 한 줄. 채널은 채널 이름(조직 채널이면 뒤에 흐린 "조직 <이름>"), 사람에게 간 메일은 "구성원에게 이메일 · 조직 <이름>", "사람에게 이메일", 자기에게 간 것은 "나에게 이메일". 주소는 보이지 않는다.
- 디자인 5차(ADR-0010 C-283, 감사 S-01~S-03·S-07·S-09·X-07·X-09):
  - 이력 상단 패널: 활성 알림이 카드 전체 폭의 공용 알림 행(`AlertSummaryRow`, 규칙 이름이 자기 줄, 행은 알림 위치 딥링크, 딥링크가 앱 밖이면 `/alerts?alert=<id>`) + 오른쪽 끝 자기 칸의 "확인"(또는 "확인: 사용자"), 값이 없는 규칙(인스턴스 다운)은 값 칸 없음. 채널 상태는 목록 아래 칩 띠(실패 채널 먼저·옅은 DOWN 톤, 상대 시각 + 정확한 시각·UTC 오프셋 툴팁, 실패가 없으면 "최근 실패" 생략).
  - 상태 전이 표(≤ 100행, 가상화 전): 행 높이가 내용을 따른다(최소 48px). 앱(환경) 위·대상 아래 두 줄, 규칙 이름 두 줄, 전이는 "이전 상태(흐린 글자) → 새 상태 알약" 위·사유 아래, 전송 결과는 채널마다 한 줄(상태는 색 점 + 숨은 글자, 시도 수는 2회 이상이거나 성공이 아닐 때만, 실패 오류는 아래로), 보류 표시는 전송 결과 위. 시각 열 머리에 시간대. 100행을 넘어 가상화되면 모든 칸이 한 줄(겹침 없음).
  - 라우팅 표: 행 높이가 조건 칩을 따른다(최대 100·50행이라 가상화 없음), 이름 두 줄, 채널은 한 줄에 하나, `in` 값은 한 칩 안에서 쉼표로 이어 줄바꿈, 개수 문구는 카드 머리 하나("정책 4 / 100"). 카드 설명은 한 줄 요약 + (i) 툴팁에 전체 설명.
  - 규칙 목록: 채널 칸은 한 줄에 하나, 행이 늘어난다(가상화되면 한 줄).
  - 규칙 편집 머리: 주 버튼은 저장 하나. 새 규칙은 "템플릿에서 만들기"만 옆에, 저장된 규칙은 켜기/끄기 + "⋯"(복제·템플릿에서 만들기·삭제). 기본 `<select>`는 공용 선택과 같은 32px·흰 바탕·토큰 색 꺾쇠(`alert-rule-native-select`), 도움말 13px·1.45.
  - 채널 목록: 최근 성공·실패는 상대 시각(정확한 시각은 툴팁), 열 폭을 줄여 1366 카드 안(가로 스크롤 없음). 상대 시각 열(채널 최근 성공·실패, 규칙 목록 마지막 변경)은 `timeZone: false`, 이력 시각 열은 `timeZone: true`.

- 장애 대비(ADR-0010 C-285 (2)~(7), 18 A.17):
  - 점검 시간(`/alerts/maintenance`, 메뉴 그룹 "알림"의 채널 다음, 모든 역할, 아이콘 공구): 구획 카드 4개 = 지금 진행 중(끝 시각 가까운 순, 없으면 빈 상태 한 줄)·예정(1회, 시작 가까운 순)·매주 반복(다음 회차 순)·지난 30일(끝 늦은 순), 비어 있는 구획(진행 중 제외)은 숨긴다. 표 열 = 이름(음소거에서 온 창은 "음소거" 칩)·범위(모든 앱·앱·그룹·조직·env·인스턴스·규칙, 이름은 SafeText)·일정(1회 `시작 – 끝`, 매주 "요일 HH:mm부터 N분(시간대)", 반복 끝 날짜)·시각(끝남·시작·다음·끝난 시각)·사유(SafeText)·운영자+의 "⋯"(수정·지금 종료(진행 중만)·삭제(확인 대화상자)). `?window=<id>`는 그 행을 강조한다.
  - 점검 편집 대화상자(운영자+): 이름(1~100자)·사유(≤ 512자)·범위("모든 애플리케이션"은 모든 앱 범위 사용자만, 아니면 앱·조직 칩 선택과 그룹 쉼표 입력, 하나 이상)·좁히기(env·인스턴스 id 쉼표, 규칙 칩, 각 ≤ 50)·일정(1회: 로컬 `datetime-local` 시작·끝, 기본 다음 5분부터 2시간, 30일 이하·새 창은 미래 끝 / 매주: 요일 토글·시작 HH:mm(서버 표시 시간대 표기)·길이 5~1,440분·반복 끝 날짜). 검사는 서버 상한과 같고 저장 버튼을 누른 뒤 필드 아래 문구로 보인다. 서버 400은 대화상자 안 ErrorState.
  - 점검의 뜻(도움말·빈 상태 문구): 점검 중에도 평가와 이력은 계속되고 통지(발화·재통지·에스컬레이션)만 보류된다. 끝날 때 아직 발화 중이고 확인되지 않은 알림은 한 번 "점검 뒤에도 발화 중"으로 통지된다. 1회 음소거(이력 행의 "이 대상 음소거")도 점검 창 하나로 남는다.
  - 대시보드·인스턴스 차트의 점검 띠: `events` type `maintenance` start·end 쌍이 차트에 흐린 띠(수집 중단 띠와 구별되는 색, 범례 "점검 N건")로 보이고, 표식 줄에는 넣지 않는다. 끝 이벤트가 없으면 범위 끝까지.
  - 이력 상단 패널 도구 줄: "발화 지속" 분절 선택(전체·15분·1시간·24시간 넘게, URL `firingFor`, 클라이언트 거름)과 운영자+의 일괄 동작(모두 선택/해제·"N개 선택됨"·"일괄 확인"·"일괄 음소거", 한 번에 ≤ 100). 행마다 선택 상자(운영자+). 일괄 대화상자는 확인 노트·만료 또는 음소거 기간·사유 하나를 모든 항목에 쓰고, 끝나면 결과를 종류별 건수(확인됨·음소거됨·없음·이미 발화 아님·중복 대상·상한)로 보인 뒤 닫는다.
  - 활성 알림 행 보강: 점검이 보류 중이면 "점검 중 <창 이름>" 표지(창 이름은 SafeText), ACKED 행은 "확인 만료 <시각>"과 운영자+의 "확인 취소"(즉시 요청, 통지 없음), critical 행의 "증거" 버튼은 발생 순간 수집 대화상자(종류·인스턴스(SafeText)·시각·명령 상태 또는 건너뜀 사유, 명령이 있는 행은 인스턴스 상세의 덤프 탭(`?tab=dumps&cmd=`) 또는 명령 탭 링크).
  - ACK 대화상자: 노트 아래 "만료" 선택(없음·1·4·8·24시간). 통지의 확인 링크 `/alerts?alert=<id>&action=ack`로 들어오면 그 알림이 활성 목록에 FIRING으로 있고 운영자+일 때 대화상자가 열리고, 닫거나 확인하면 URL에서 `action`이 빠진다(조회자·발화 아님이면 열지 않고 뺀다).
  - 설정 점검 탭(`/alerts?tab=health`, 이력·통계 옆): 표 = 심각도(위험·경고·정보 순)·항목 종류 문구·대상(이름 SafeText, 없으면 종류)·"고치기" 링크(규칙·채널·조직·점검·라우팅 화면). 전역 대상은 모든 앱 범위 사용자에게만 온다. 좌측 메뉴 "알림" 항목에 위험+경고 건수 배지(5분마다, 0이면 없음, 접근성 이름 "알림 설정 문제 N건").
  - 규칙 편집 "알림" 섹션: "재통지 최대 횟수"(0 = 제한 없음, 0~100), "critical 때 수집"(없음·스레드 덤프·스레드 덤프와 힙 히스토그램, 서버 규칙은 선택 불가 오류), "장애 선언"(끔·critical에서). 지표 목록에 `active_longest_ms`("가장 오래 실행 중인 요청", ms).
  - 에스컬레이션 단계 편집(정책 편집 대화상자 ≤ 3단계, 조직 통지 탭 ≤ 2단계): 단계마다 지연 분(5~1,440, 앞 단계보다 커야 함)·"warn도 포함"·채널·조직·사람 칩, 대상이 없으면 "이 단계는 아무에게도 가지 않습니다" 도움말, 단계 삭제·"단계 추가"(마지막 + 15분). 정책 편집에는 "재통지 최대 횟수"도 있다.

- 범용 메트릭 모니터(ADR-0011 C-295 (3), 12 §5.13, 18 A.20):
  - 규칙 편집: 지표 목록 끝의 "메트릭 쿼리"를 고르면 대상 칸(대상 종류·앱·환경·id)과 종류가 사라지고(대상 `metric`, 앱 없음) 대상 섹션 아래에 쿼리 칸이 생긴다. 창은 5분(1분 미만이면 5분으로), 최소 표본은 비활성. 쿼리 칸: "메트릭"(입력 + 메트릭 목록 `GET /metrics/names` 추천 ≤ 10, 힌트에 종류·단위·볼 수 있는 시리즈 수, 목록에 없으면 "아직 이 메트릭의 시리즈가 없습니다" 경고, 목록을 못 받으면 "지금은 추천 목록을 가져올 수 없습니다"·입력은 그대로), "창 안 집계"(평균·최소·최대·합계·마지막 값), "시리즈 간 집계"(평균·최소·최대·합계·시리즈 수), "필터"(행마다 키 입력 + 키 추천 `/tag-keys`, `=`, 값 칩 + 값 추천 `/tag-values`(Enter로 목록에 없는 값도), "삭제", "필터 추가" ≤ 20, 힌트에 엔터티 태그 키 목록), "알림 단위"(group-by 키 칩 ≤ 4, 추천은 그 메트릭의 키, 형식이 틀린 키는 넣지 않음, 힌트 "키 값의 조합마다 알림 하나, 값은 통지의 라벨"). 추천 목록은 입력 아래 버튼 목록(수집 텍스트는 SafeText, 속성에 넣지 않음). 클라이언트 검사는 서버와 같다(이름 형식, 필터 키 형식·중복·값 1~32개·256자, group-by ≤ 4·중복·내장 라벨 6종, 라벨 키 = group-by 키, `on_fire_capture` 불가). 서버 400 상세 `query.*`는 해당 칸에.
  - 저장된 메트릭 쿼리 규칙: 폼 위에 평가 상태 알림(평가 중 = 성공 색, 일치하는 시리즈 없음·그룹 500개 초과 = 경고, 평가 오류·규칙 수 상한 = 오류, 아직 평가 전 = 흐린 줄, 비활성 규칙은 "평가하지 않습니다")과 서버 문장(SafeText), "그룹 N개, 알림 중 M개 · 마지막 평가 <시각> · 쿼리 n ms".
  - 미리보기: 그룹마다 선(값이 큰 그룹 ≤ 8) + 임계치 점선, 발화 시작 표식, "그룹" 수, 그룹이 빠졌으면 "값이 큰 그룹 8개만 그립니다" 한 줄, 발화 목록 항목 앞에 그룹 텍스트 `key=value, …`.
  - 규칙 목록: 메트릭 쿼리 규칙은 앱 묶음 다음·서버 규칙 앞의 "메트릭 쿼리 그룹" 묶음(환경 칸 없음, 복제 없음). 지표 칸 = 질의한 메트릭(고정폭) + "<키>별" + 상태 알약(평가 중이면 "그룹 N개").
  - 이력: 앱 없음 칸이 "메트릭 쿼리", 대상은 "메트릭 그룹"과 그룹 값 `키 = 값` 쌍(규칙의 group-by 순서, 키는 흐린 글자, 값은 SafeText·줄바꿈 허용). 그룹 값이 없는 행은 대상 이름(그룹 텍스트). 활성 알림 행의 대상은 그룹 텍스트. 값·임계치 단위는 `number`(숫자만).

### 9.9a 알림 소리·데스크톱 알림·새 채널 (JENNIFER P0 (3)(4), C-313~C-318)

**소리**(`features/alerts/sound/`): 파일 에셋 없이 Web Audio로 만든다(`OscillatorNode` + `GainNode` 감쇠, 라이선스 부담·CSP 변경·외부 요청 없음).

| 사건 | 소리 | 조건 |
|---|---|---|
| 새 FIRING(경고) | 880Hz 짧은 삐 2번(각 120ms, 간격 80ms) | `alert_sound.enabled`, 심각도 ≥ `min_severity`, `held_by_maintenance`·`inhibited_by` 없음, 볼 수 있는 앱(+ `alert_scope = my_teams`면 내 조직 앱) |
| 새 FIRING(심각)·경고→심각·에스컬레이션 | 960/720Hz 번갈아 3회(각 180ms) | 위와 같음 |
| 확인 안 된 심각 반복 | 심각 소리 1회 | `repeat_s`(0·30·60·300초)마다, ACK·RESOLVED·음소거가 될 때까지 |
| RESOLVED(선택) | 660→880Hz 올림 1회 | `resolved_chime` |

- 탭이 여러 개면 소리·통지는 한 탭만 낸다: Web Locks(`navigator.locks`)로 지도자 탭을 정하고 `BroadcastChannel`로 같은 이벤트를 나눈다(둘 다 없으면 탭마다, 같은 `event_id`는 localStorage 표식으로 30초 안 한 번).
- 브라우저 자동 재생 정책: 첫 사용자 동작 전에는 `AudioContext`가 멈춰 있다. 그 상태에서 소리가 필요하면 상단 바에 "소리 켜려면 누르세요" 알약(3.2), 누르면 `resume()` 후 그 소리를 한 번 낸다.
- 기기별 끄기: 상단 바 🔇은 `localStorage` `argos.ui.alertMute`(이 기기만), 사용자 설정과 별개. 볼륨은 설정의 `volume`.
- 접근성: 소리와 함께 항상 시각 표시(벨 숫자 갱신, `aria-live="assertive"` 한 줄 "심각 알림: <규칙 이름>"). `prefers-reduced-motion`이면 색 반전 없음.

**데스크톱 알림**: `Notification` API(보안 문맥, 권한 요청은 설정 화면의 사용자 클릭에서만). 제목 "<심각도> · <앱>(<env>)", 본문 "<규칙 이름>: <현재값> (임계 <임계>)" ≤ 200자, `tag = event_id`(같은 알림 갱신), 심각은 `requireInteraction`. 누르면 창 포커스 + 그 알림 딥링크(`/alerts?alert=<id>`). 문자열은 텍스트로만 넘긴다(HTML 없음, 아이콘은 번들 파비콘). 서비스 워커·push 구독 없음 = 탭이 열려 있을 때만 동작한다는 것을 설정 화면에 적는다.

**설정 위치**: 내 계정(`/account`) "알림 소리·데스크톱 알림" 카드: 소리 켜기·최소 심각도·반복·볼륨(시험 재생 버튼)·해제 소리, 데스크톱 켜기(권한 상태 표시: 허용·차단·미정, 차단이면 브라우저 설정 안내)·최소 심각도, 범위(볼 수 있는 모든 앱·내 조직 앱). 저장 `PUT /auth/me/preferences`. 상황판은 3.4.

**새 채널 편집**(채널 화면, 관리자):

| 종류 | 폼 | 비고 |
|---|---|---|
| Microsoft Teams | URL(재입력) | 도움말: Teams Workflows의 웹훅 URL을 붙여 넣는다 |
| Telegram | 봇 토큰(재입력, 표시 안 함)·chat id·API 주소(고급, 기본 공식 주소) | 토큰은 저장 뒤 `****` |
| SNMP trap | 호스트·포트·버전(v2c/v3)·PDU(trap/inform)·v2c 커뮤니티(재입력) 또는 v3 사용자·인증(SHA-256 기본)·암호화(AES-128 기본)·보안 수준·두 암호(재입력)·base OID(고급) | 로컬 엔진 ID 표시(복사 버튼, EMS 사용자 등록용), v2c 선택 시 "커뮤니티가 평문으로 전송됨" 경고, MIB 내려받기 링크 |
| 웹훅(본문 템플릿) | URL(재입력)·메서드·형식(JSON/form/text)·헤더 ≤ 10(값마다 '비밀' 체크)·본문 템플릿(고정폭 편집기, 변수 목록 삽입 버튼, `{{var|N}}` 안내)·성공 문자열·서명 | [미리보기]: `POST /alerts/channels/template-preview`가 견본 값으로 렌더한 본문(텍스트로 표시, 보내지 않음). 저장 시 서버 검사 오류를 필드 아래에 |

목록의 종류 열은 아이콘 없이 이름(위 표 첫 열). 마스킹 대상·최근 결과는 기존 규칙. 국내 SMS·알림톡 중계기는 '웹훅(본문 템플릿)'으로 연결한다는 안내와 일반 예시(JSON·form) 두 개를 도움말에 둔다(업체 이름 없음).

### 9.10 관리 `/admin/*` (05 §2.11)

| 라우트 | 구성 |
|---|---|
| `/admin/apps` | 앱 표(이름·환경·그룹·인스턴스 수·토큰 수·등록 정책·권장 규칙·마지막 수신), 생성·편집 모달(Apdex T, 그룹, 등록 정책, 권장 규칙 적용) |
| `/admin/pending` | 승인 대기 표((name, env)·호스트·시도 시각·횟수), 승인(→ 앱 생성·토큰 발급 모달에 원문 1회 표시) / 거부 |
| `/admin/instances` | 인스턴스 표(상태·버전 경고·설정 해시 불일치 강조·heartbeat·드롭·시간 오차·모듈 비활성·IP 모드), 보관 목록 토글, 삭제. 수집 상태 순위 탭(`?tab=collection`, 05 §2.11-8): 선택한 앱의 인스턴스를 에이전트 드롭·적재 지연·시간 오차·제외 요청 수로 정렬, 행 → 인스턴스 상세. 대시보드 "제외 N" 링크의 도착지(C-211 (2), C-241 (2)) |
| `/admin/tokens` | 앱별 토큰(앞 8자·발급자·만료·마지막 사용·사용 인스턴스), 발급(만료일 기본 365일) → 원문 1회 모달("다시 볼 수 없음" + 복사), 회전(유예 7일 안내), 폐기(확인: 활성 세션 N개 즉시 종료 경고), 만료 임박 배지 |
| `/admin/config` | 앱 선택 → 현재 유효 설정(인스턴스별 drift 표시) → 변경 폼(원격 변경 허용 키만 편집 가능, 불허 키는 잠금 아이콘 + "로컬 yml에서만 변경") → 사유 입력(필수) → diff 미리보기 모달 → 적용 → 인스턴스별 결과 표(성공·실패·거부 키·미접속, 10초 내 갱신) → 변경 이력 → "이전 설정으로 되돌리기"(한 번의 확인). 킬 스위치 섹션(앱·인스턴스 단위, 영향 설명 모달, 결과·시각) |
| `/admin/users` | 사용자·역할 CRUD, 강제 세션 종료, 잠금 해제, 초기 비밀번호(강제 변경 플래그). 조직·이메일(C-284): 목록 열 "조직"(조직 이름을 쉼표로, 없으면 "조직 없음")과 "이메일"(개인정보라 기본 숨김, 열 선택에서 켬), 행 메뉴 "조직"(조직 체크박스, 사용자당 20개까지)·"이메일 주소"(형식 검사, 비우면 지움), 만들기 대화상자에도 두 필드. 애플리케이션 접근(C-276): 목록 열 "접근"(모든 애플리케이션 / 애플리케이션 N개, 그룹 M개), 만들기와 행 메뉴 "애플리케이션 접근"의 편집기 = "모든 애플리케이션 / 지정" 세그먼트 + 지정이면 거르기 입력과 애플리케이션 체크 목록(이름·환경)·앱 그룹 체크 목록(그룹은 나중에 든 앱도 포함, 부여했지만 앱이 없는 그룹도 남김), 아무것도 고르지 않으면 "사용자는 애플리케이션을 하나도 보지 못합니다" 안내. 관리자 행은 편집 불가("관리자는 늘 모든 애플리케이션"). 저장은 확인 대화상자(영향: 사용자의 세션이 끝남), 이름은 SafeText만 |
| `/admin/teams`(C-284) | 조직 표(이름·구성원 수·담당 서비스 수·변경 시각, 이름 검색)와 선택한 조직 카드(URL `team=`·`tab=`) 2단(1366에서 2:3, 1100 미만은 세로). 카드 머리: 이름·설명(2줄 SafeText)·더 보기(이름 변경·삭제, 삭제는 빨강·확인). 탭(WAI-ARIA, 화살표 이동): **구성원**(표: 이름·역할 칩·접근 "모든 애플리케이션/지정 접근"·비활성 표시, "구성원 편집" 대화상자 = 사용자 검색 + 체크박스, 저장하면 전체 집합 PUT), **담당 서비스**(애플리케이션·애플리케이션 그룹 두 목록, "담당 서비스 편집" = 사용자 앱 접근 편집과 같은 선택기에서 전체/지정 선택만 뺀 것), **알림**(조직 통지 설정, 통지 레인의 `TeamNotificationsTab`). 확인 문구는 "범위가 바뀐 구성원의 세션이 끝남"을 말한다. 빈 상태: 조직 없음("조직을 만들고 구성원과 담당 서비스를 배정"), 선택 없음("목록에서 조직을 고르세요")  알림 탭(통지 레인, C-284 (5)): 설명("담당 서비스의 알림은 이 설정대로, 통지 정책으로 다른 알림도"), 알림 채널 체크 목록(≤ 10, 이름 SafeText·종류, 없어진 채널은 해제 행), "구성원 모두에게 이메일 보내기" 스위치와 힌트("구성원 N명 중 M명이 이메일 주소를 등록", 켜져 있으면 "주소가 없는 구성원 K명은 받지 못합니다"), SMTP 없음 경고(구성원 이메일이 켜졌을 때), 최소 심각도 선택(경고와 심각 / 심각만), "복구 통지도 보내기" 스위치, 채널도 구성원 이메일도 없으면 "아무것도 받지 않습니다", 저장(바뀐 것이 있을 때만). |
| `/admin/audit` | 감사 로그 표(필터 기간·행위자·행위·대상), CSV(서버). 서버 카탈로그의 모든 작업 이름을 번역(코드는 힌트·필터·CSV, T-UI-097e), 행위자 종류는 아이콘(사용자·에이전트·서버, 이름은 힌트와 보조 기술), 대상 종류는 고정·이름이 잘림(C-283, O-02) |
| `/admin/privacy` | IP·user_id·쿼리스트링·파라미터 모드 현황(앱·인스턴스별 실제 적용값), 삭제 요청 폼(user_id 또는 IP + 기간, 대상 값은 요청 본문으로만 보냄: POST `/admin/privacy/deletions`, C-242 (1)) → 작업 상태 표, 보존 설정 패널(데이터 종류별 유효 보존 일수·출처·ClickHouse TTL, 단축은 명시 확인 뒤 적용, 14 §4.14 `/admin/settings/retention`, C-241 (2)) |
| `/admin/licenses` | 서버·UI·에이전트 서드파티 고지(빌드 산출물 로드, CodeBlock) |
| 1366 맞춤(C-283, X-09·O-07) | 토큰 표: 토큰 앞자리·발급자(늘어남)·발급·만료(만료 = 회전 중이면 유예 끝과 만료 중 이른 것, 만료 임박은 경고 색)·마지막 사용(상대 시각)·활성 세션·상태(상태 + '유예'·'만료 임박' 작은 배지)·동작(회전 + ⋯)이 가로 스크롤 없이 들어감. 인스턴스 관리 표: 상태 144px("Not responding" 안 잘림), 인스턴스 이름은 구별 꼬리 유지(`InstanceName`)·인스턴스 화면 링크, 버전 경고는 작은 배지("Update"·"Outdated"·"Unsupported"), 설정 해시 불일치는 경고 아이콘 + 힌트. 행 수가 적은 관리 표(설정 변경 이력·적용 결과·개인정보 모드·삭제 작업)는 기본 밀도(32px), 로그성 표(감사)와 편집 표(설정 키)는 촘촘하게 |
| `/admin/about` | 서버·UI 버전·커밋, 접속 에이전트 버전 분포, 프로토콜 버전, 지원 정책 링크 |
| 설치 안내(앱 상세 안) | 맨 위 "명령 한 줄로 설치"(ADR-0011 C-346, 관리자, 아래 글머리), 그 아래 수동 설치: 복사 가능한 `-javaagent` 라인·`argos-agent.yml`(앱 이름·환경·서버 주소 채워짐, 토큰은 자리표시)·`--check` 명령, 호환성 표 링크, 카나리 체크리스트 |

- 조직의 "호스트" 탭(ADR-0011 C-341 (1), 데이터베이스와 알림 사이, URL `tab=hosts`): 배정된 호스트 표(이름 = 호스트 화면 링크·환경·출처·마지막 확인, 이름 SafeText), "호스트 목록에서 보기"(`/hosts?team=<이름>`), "호스트 배정" 대화 상자(`GET /entities?kind=host&q=` 검색, 데이터베이스 탭과 같은 선택기·200개 상한), 저장은 `PUT /admin/teams/{teamId}/entities?kind=host` 전체 집합 1회(데이터베이스 목록은 건드리지 않음), 서버 거절(`not_host`·`not_found`·`too_many`)은 대화 상자 안에 이유. 안내 문구: 구성원은 배정된 호스트를 보고 호스트 다운 장애가 이 조직으로 간다, 호스트 토큰에 조직을 고르면 새 호스트도 자동으로 배정된다.
- 관리 > 통합 > 호스트 에이전트(C-336, ADR-0011 C-339 (3)·C-340·C-341 (1)): **토큰 발급** 폼 = 이름, 만료 일수(기본 365, 1~3650)와 명시 체크박스 "만료 없음"(켜면 일수 비활성 + 경고, 일수를 비우는 것은 무기한이 아니라 오류), 조직 체크 목록(0~20, 20개를 고르면 나머지 비활성, 조직이 없으면 안내). 토큰 표에 조직(이름 쉼표, 없으면 "없음")·묶인 호스트 수·만료("만료 없음" 또는 상대 시각). **호스트 표**에 묶인 토큰(이름 + 접두, 묶음이 풀렸으면 "묶이지 않음 — 다음 보고의 토큰에 묶임")과 행 메뉴 **다시 묶기**: 확인 대화 상자에서 "묶음 풀기"(기본, 본문 `{}`) 또는 다른 활성 토큰을 고르고, 고른 것에 따라 결과(다음 보고의 토큰에 묶임 / 지금 그 토큰에 묶이고 다른 토큰 보고는 거부)를 말한다(`POST /admin/host-agents/{entityId}/rebind`, 감사). **설치 안내**에 로그 입력: 파일 로그(줄마다 `<glob>[=<원천>]`, ≤ 20), nginx 접근·에러 로그(각 ≤ 8), 시스템 저널 체크 + 유닛(쉼표·공백, ≤ 50). 서버 규칙(절대 경로·금지 디렉터리·예약 원천·목록 사이 같은 경로·유닛 형식)을 브라우저가 먼저 검사해 그 칸 아래 오류를 쓰고 요청하지 않으며, 서버 400의 필드(`log`·`nginx_access_log`·`nginx_error_log`·`journald`)는 그 칸에 쓴다. 로그를 고르면 안내: 파일이면 `CAP_DAC_READ_SEARCH`, 저널이면 `systemd-journal` 그룹, 그리고 오프셋·디스크 큐(`/var/lib/argos-host-agent`, 1 GiB, 가득 차면 읽기 멈춤). 질의 매개변수 `log`·`nginx_access_log`·`nginx_error_log`·`journald`·`journald_unit`로 생성기 설정과 `install.sh` 명령이 같다.
- 관리 > 통합 > 호스트 에이전트의 원격 설정(ADR-0011 C-342·C-345 (1), HA-UI): 카드 순서는 토큰, **수집 프로파일**, 보고 호스트, 설치 안내. 프로파일 표 = 이름(기본 제공 Default는 "기본 제공" 배지·첫 줄·삭제 없음)·설명·버전 `vN`·옵션 줄 수·쓰는 호스트·토큰 수·바꾼 시각과 사람, 행 메뉴 편집·호스트에 할당·삭제(확인, 409 `in_use`는 대화 상자 안에 이유). **편집 서랍**은 옵션 빌더: 환경·상위 프로세스 수·감시 프로세스·nginx 상태 URL / 파일 로그·nginx 접근·에러 로그·시스템 저널과 유닛 / HTTP 검사·사용자 지표 OTLP·StatsD 포트, 모르는 줄은 "그 밖의 옵션 줄"에 그대로. 입력이 400ms 멈추면 `POST /admin/host-agents/profiles/preview`(유효성·정규화 줄·렌더 설정)를 부르고, 서버 문제는 그 줄의 칸 아래 빨강 `줄 N: 문구`, 경고(`log_root_not_default`·`log_name_not_default`)는 노랑으로 같은 칸에 쓰며 문제가 있으면 저장 비활성. 미리 보기에 호스트가 받을 옵션 줄과 렌더할 설정(CodeBlock). 메타 줄에 버전·바꾼 사람·시각·쓰는 수. 저장 400 `options[<줄>]`은 그 칸으로, 409 `already_exists`는 이름 칸, 409 `version_conflict`는 충돌 알림 + "다시 불러오기"(저장 비활성). 저장 뒤 알림이 저장 시점 `warnings`를 줄과 함께 나열한다(호스트 기본 로컬 정책은 그 경로를 거부). **호스트에 할당** 서랍: 프로파일 선택("자기 프로파일 없음" = 할당 해제), 보고 호스트 체크 목록(지금 프로파일·출처·동기화 상태, 거르기·"보이는 것 선택"·지우기, 1000개 상한), 한 요청 `PUT /admin/host-agents/profile-assignments`, 결과 "N개 바뀜 / 전체". 보고 호스트 카드에도 "프로파일 할당…". **토큰 기본 프로파일**: 발급 폼의 선택(기본 제공 Default면 보내지 않음), 토큰 표의 "기본 프로파일" 칸, 행 메뉴 "기본 프로파일…" 확인 대화 상자(`PUT …/tokens/{id}/default-profile`). 보고 호스트 표에 **설정** 칸(적용 vN·대기 vN·거부 vN + 힌트에 호스트의 이유·동기화 전·로컬 옵션, 프로파일 이름과 출처)과 에이전트 버전의 "Outdated"(고정 버전보다 오래됨). **설치 안내**는 모드 전환(로컬 옵션 = 기존 폼 그대로 / 원격 설정): 원격은 서버 주소·토큰 파일·EC2·TLS에 Argos 주소(`--api-url`, 필수, https 또는 평문일 때 http)·프로파일(토큰 기본값 대신 이 설치에 고정할 때)·허용 로그 루트(`--allow-log-root`)·패턴(`--allow-log-pattern`)·거부 기능 체크(`--deny-remote` logs·journald·process·http_check·custom_metrics)를 받고, 서버 규칙(주소 형식, 금지 디렉터리, 와일드카드뿐인 패턴, 각 20개)을 먼저 검사한 뒤 `GET /admin/host-agents/config?api_url=…`의 명령과 그 프로파일의 설정을 보인다. 두 모드 공통: 에이전트 지표 포트(`--telemetry-port`, 1024~65535, 4317·4318 제외. 생성기 매개변수 `telemetry_port`로 보내고 명령·설정은 서버 응답 그대로, 틀린 값은 칸 아래 오류이고 요청하지 않으며 서버 400 `telemetry_port`도 그 칸에, docs/27 3.3.11.9), 방화벽 안내(수집기 포트, 원격이면 Argos API 포트도), `sudo sh install.sh --upgrade --package <otelcol-contrib rpm>`, 지원 OS 표(Rocky·RHEL·Alma 8·9, AL2023, Ubuntu·Debian은 .tar.gz와 curl, Amazon Linux 2는 capabilities 없음·256 MB·`caps=none`).
- 명령 한 줄 설치(ADR-0011 C-346, SEC-147, `docs/27` 3.3.14 8·12): **관리 > 통합 > 호스트 에이전트** 맨 위 카드 "호스트 추가"(주 버튼, 권장 경로. 그 아래 토큰·프로파일·보고 호스트, 기존 설치 안내는 "수동 설치"). 서랍 양식 = 이름(1~64자, 호스트 토큰 이름 `<이름>/<호스트>`), 조직 체크 목록(≤ 20), 수집 프로파일(기본 제공 Default면 보내지 않음, 호스트 할당 > 이 값 > Default 순서 설명), 호스트 수(기본 50, 1~1000), 만료 시간(기본 24, 1~168), Argos 주소(기본 `window.location.origin`, 바꿀 수 있음, `api_url`로 보냄). 브라우저가 서버 규칙을 먼저 검사해 칸 아래 오류를 쓰고 요청하지 않는다. 만들면 같은 서랍이 결과로 바뀐다: "한 번만 보임" 경고, 서버의 `install_command`(CodeBlock, 복사 버튼에 초점·결과는 `role=status`), 접은 `<details>` 안 사설 CA 변형(`install_command_private_ca`, 경로를 바꾸라는 안내), 스크립트가 하는 일 한 문단, 실시간 계수 "N of M hosts installed with this code"(`aria-live=polite`, 코드 목록·`GET …/{id}/uses` 3초, 호스트 에이전트 목록 5초 폴링, 서랍이 열린 동안만)와 보고 중 호스트 수, 사용 표(시각·호스트 이름 = 호스트 화면 링크·주소·OS·CPU·결과·보고 여부, `bound_to_other_token`이면 다시 묶기 안내). 코드와 명령은 서랍의 컴포넌트 상태에만 있고(쿼리 캐시·스토리지·URL 없음) 완료·Esc·닫기에서 버린다. 카드 아래 **등록 코드 표**(두 종류): 이름·접두사·종류(Java는 앱·환경)·사용/최대(버튼: `aria-expanded`, 표 아래에 그 코드의 마지막 사용과 사용 기록 200건)·만료·상태(활성·만료됨·모두 사용·취소됨)·만든 사람·만든 시각, 행 메뉴 "취소"(활성만): 확인 대화 상자가 이미 발급한 토큰은 유효하다고 말하고 호스트 코드는 "호스트 토큰 보기"(토큰 카드로 스크롤), Java 코드는 앱 토큰 화면 링크. **앱 설치 안내**의 "명령 한 줄로 설치"(관리자, 운영자는 비활성 + 문장): 환경(기본 앱 환경)·실행 사용자(필수, root 불가, 토큰·에이전트 파일 소유자라는 설명)·호스트 수·만료·Argos 주소, 만들기 전에 "새 앱 토큰이 발급되고 활성 토큰 5개에 든다", 만든 뒤 같은 명령 블록·발급 안내와 `/admin/tokens?app=<id>` 링크·실시간 계수와 사용 표(호스트 링크 없음), 그 앱의 활성 Java 코드 목록과 취소. 이름이 설치 스크립트 규칙(`[A-Za-z0-9._-]{1,64}`) 밖인 앱은 수동 설치 안내와 비활성. 서버 거부는 문장으로: 409 `token_limit`(토큰 화면 링크)·`secret_unavailable`·`invalid_state`+`active_limit`, 400 칸 오류는 그 칸 아래, 401·403·404 각각의 문장, 429·5xx는 공용 오류 상태. 문자열은 admin 카탈로그(`admin:enroll.*`)만 쓴다(앱 설치 안내는 admin 이름공간만 싣는 라우트에도 있다). 수집 문자열(호스트 이름·OS·주소·코드 이름·만든 사람)은 SafeText.
- 호스트 목록·호스트 화면의 호스트 에이전트(ADR-0011 C-342~C-344, HA-UI): 목록에 "설정"(위와 같은 상태 배지, 거부 이유는 힌트)과 "에이전트"(버전 + Outdated) 칸. 호스트 화면은 호스트 에이전트가 있으면 프로세스 다음에 카드 다섯: **설정**(프로파일과 출처·상태·원하는 버전·적용 버전(0은 없음)·데이터에 실린 버전·모드·마지막 동기화·마지막 상태 보고·동기화 스크립트·에이전트 버전과 고정 버전, 거부면 이유 문단, 동기화 전이면 원인 안내, 로컬 정책 항목 칩, `caps=none`이면 권한 없음 경고), **에이전트 상태**(`GET /hosts/{id}/agent-health`: 메모리·가동 시간·신호별 송신 포기·수신 거부 1시간, 대기열 표의 80% 이상 노랑(크기 / 용량: 로그 대기열은 바이트 형식 `922MiB / 1GiB`, 지표 대기열은 요청 수, FIX2), 5분간 자기 지표가 없으면 경고), **상위 프로세스**(`GET /hosts/{id}/processes?sort=&at=`: CPU·메모리 정렬 전환, 시각 선택 8일 안·"지금", 스크레이프 시각, 실행 파일 이름만), **HTTP 검사**(`GET /hosts/{id}/checks`: 이름·정상/실패/결과 없음·마지막 상태(0은 응답 없음)·소요·이후(창 전체면 "12시간 넘게")·마지막 결과), **로그 원천**(`GET /hosts/{id}/log-sources`: 원천·옵션·경로·상태·마지막 줄·1시간/24시간 줄 수·파일 수(힌트에 파일 이름), 조용한 설정 원천은 노랑 행과 개수 경고). 머리의 "로그 보기" 링크는 그대로. 수집 문자열은 전부 SafeText.
- 조직의 "데이터베이스" 탭(ADR-0011 C-289·C-295 (1), 구성원·서비스와 통지 사이): 배정된 DB 표(이름·주소·엔진·모니터링·마지막 확인, 이름 SafeText), "데이터베이스 배정" 대화 상자(카탈로그 검색 `GET /entities?kind=database&q=`, 200개 넘으면 "검색어를 좁히세요", 지금 배정된 것은 검색과 무관하게 맨 위, 선택 수 표시, 200개 상한 초과 시 저장 비활성과 안내), 저장은 전체 집합 PUT 1회(감사 TEAM_ENTITIES_CHANGED), 서버 거절(`not_database`·`not_found`·`too_many`)은 대화 상자 안에 이유를 쓰고 선택을 유지한다. 안내 문구: 구성원은 배정된 DB와 그 모니터링 데이터를 보고 DB의 team 태그에 이 조직이 붙는다, 조직의 앱이 쓰는 DB는 배정 없이도 보인다.

### 9.11 로그인·설치 마법사·내 계정

- `/login`: 사용자명·비밀번호, 실패 메시지는 일반화("사용자명 또는 비밀번호가 올바르지 않습니다"), 잠금 시 남은 시간, 성공 → `next`.
- `/setup`: 1) 설정 토큰 입력 2) 관리자 계정 3) **IP 수집 모드 선택(필수, 기본 선택 `masked`, 각 모드 설명)** 4) 첫 앱 등록(선택) 5) 완료 → 설치 안내. 관리자 존재 시 404. 단계 표시는 번호 원 스테퍼(C-283, O-05): 지난 단계는 체크·채운 원(보조 기술 "(done)"), 현재 단계는 강조 테두리·`aria-current="step"`, 원 사이 선은 현재까지 채움, 라벨은 원 아래(카드 폭 374px에 다섯 단계 한 줄).
- `/account`: 비밀번호 변경(정책 안내), 내 세션 목록·종료(설명 끝에 "시각은 UTC+9 기준", X-06), 언어. 계정 카드에 "조직"(속한 조직 이름 목록, 없으면 "속한 조직이 없습니다", C-284 (3)), "이메일 주소" 카드(현재 주소가 채워진 입력 + 현재 비밀번호, 형식 검사 뒤 저장, 비우면 지움, 틀린 비밀번호는 제자리 오류, 세션은 끝나지 않음, C-284 (4)). 통지 레인의 "내 알림" 절이 그 아래. "내 알림" 카드(C-284 (6), 세션 카드 위 전체 폭): 항목마다 알림 대상(애플리케이션·애플리케이션 그룹·내 조직의 서비스, 공용 선택)·값(앱 선택은 볼 수 있는 앱만, 그룹은 볼 수 있는 앱들의 그룹, 내 조직은 조직 이름 목록)·최소 심각도·복구 통지·삭제, "추가"(≤ 50)·"알림 저장". SMTP가 없으면 "이메일을 보내지 않습니다", 주소가 없으면 "아직 이메일 주소가 없어…" + 이메일 카드로 가는 링크. 접근을 잃은 항목은 경고 테두리와 "더 이상 볼 수 없어 알림이 오지 않습니다". 1100px 미만은 항목이 두 열로 접힌다.

### 9.12 전역 검색 `/search`

입력값 패턴 판정: 숫자 20자리 이하 → tx id 후보, 32 hex → trace id, `user:`·`req:` 접두 → 기간 필수 검색, 그 외 텍스트 → 서비스명·SQL(S). ID 조회는 결과 1건이면 즉시 이동. 결과 목록은 DataTable. 검색어는 URL `q=`(1KB 상한).

디자인 5차(C-283, 감사 S-12): 빈 결과에 다음 행동 버튼 — 기간 검색(사용자·요청)은 "범위 넓히기", 텍스트·ID 검색은 같은 값을 "사용자 ID로 찾기"(텍스트는 "요청 ID로 찾기"도, URL `type=`).

### 9.13 재설계 화면 (ADR-0010 C-264, C-265)

관제는 한 화면에 촘촘하게(국내 관제 관행), 분석은 서비스에서 원인 SQL까지 이어지는 흐름(서비스 중심 탐색)으로 나눈다. 모든 화면은 §13.1을 따른다. 목업: Artifact "Argos UI 재설계 목업"(2026-12-02).

| 화면 | 구성 |
|---|---|
| 전체 현황 `/overview` | 머리 줄에 상태 요약 알약(앱 수·정상·경고·장애·응답 없음·인스턴스 UP/전체). **타일 보기**(앱마다 상태 알약·이름·env·TPS·p95·에러율·액티브·1시간 추이·인스턴스 수·최근 배포 또는 사유, 장애·경고 타일은 §13.1 상태 강조, 클릭 → 앱 대시보드)와 기존 **표 보기**(1366에서 30행 무스크롤 규칙 유지). 기본 보기는 보이는 앱이 12개 이하면 타일, 넘으면 표, 사용자가 고르면 `localStorage`. 오른쪽 열: 발생 중 알림, 진행 중 배치(평소 대비 경과), 수집 서버. 아래: 최근 이벤트 띠(배포·알림 전이·설정 변경·재기동, `/apps/{id}/events`와 전 앱 이벤트) |
| 앱 대시보드 `/apps/:appId/dashboard` | 머리: 앱 이름·상태 알약(사유)·인스턴스 UP·버전·최근 배포, 오른쪽에 종류 세그먼트·기준선. **핵심 지표 6개를 한 카드 안 칸 나눔**(값·증감·기준선 겹친 작은 추이). 둘째 줄: **XLog 실시간 패널**(3/5 폭, 최근 5분 흐름, 드래그 → `/apps/:appId/xlog?sel=`) + **액티브 패널**(2/5 폭, 인스턴스별 4단계 막대, 가장 오래 걸리는 진행 중 요청 4건과 상태). 셋째 줄: 기존 차트 9종(카드), 인스턴스 타일·비교 표, 알림·수집 상태(§9.2 체크표 유지) |
| 서비스 상세(허브) `/apps/:appId/stats/services/:serviceId` | 위치 표시(앱 › 서비스 › 이름), 머리 알약(에러율·Apdex·버전·배포 시각), 주 버튼 "느린 요청 탐색". **핵심 신호 4카드**(요청 수·에러율·응답시간 p50/p95/p99·시간 구성 SQL/외부/나머지, 배포 마커 점선). **시간은 어디에 쓰였나**(100% 막대 + 값·비중, `sql_time_ratio`·`ext_time_ratio` 기준) + **버전 비교 표**(배포 전후). **응답시간 분포 히스토그램**(XLog 점에서 계산, p50·p95 표시, 1초 이상 → 탐색). 탭: SQL(요청당 실행 수, N+1 배지 = 요청당 같은 SQL ≥ 10회), 외부 호출, 에러 그룹, 인스턴스, 대표 트랜잭션. 오른쪽: 의존성(부르는 곳·부르는 곳 목록, 시간 비중·문제 배지) |
| 트랜잭션 탐색 `/apps/:appId/explore` | 새 화면(`features/explore`). URL 스키마는 XLog와 같은 XLogQ(시간·종류·`f=`·`sel`·정렬·`cols`)라 XLog 선택 요약의 "탐색에서 열기"와 서비스 허브의 "느린 요청 탐색"(`f.service` + `f.elapsed_ms.gte=1000`, `slowRequestsHref`)이 그 조건으로 연다. 머리 줄: 제목, 어디서 열렸는지(선택 영역/시간 범위), "XLog로 돌아가기"(같은 쿼리), "보기 저장". **조건 칩 바**(흰 카드): 선택 영역 칩(시각·응답시간 범위, ×로 해제), 종류 칩(전체가 아니면, ×는 전체 종류), `f=` 칩(FilterChipBar: 키는 요약·행에서 이름으로, 응답시간은 `1s`처럼, 편집·제거·모두 지우기), "+ 조건 추가"(서비스·응답시간 범위·상태(에러/에러 없음)·HTTP 상태·인스턴스·에러 클래스·종류; 키 필드는 이 범위에서 본 값만 라디오로). 화면이 칩을 가지므로 셸의 칩 바는 이 화면에서 숨긴다(CSS). **패싯 패널**(240px): XLog 요약 API(`POST /xlog/summary`, 선택이 없으면 범위 전체)의 상태(에러/에러 없음, 에러 수를 알 때)·서비스·인스턴스·HTTP 상태·에러 클래스 상위 10개, 건수와 비중 막대, 체크 = 조건 추가/해제. 서비스·인스턴스 패싯은 자기 필드 조건을 뺀 요약으로 그려 다른 값도 고를 수 있다. 요약이 적용 못 하는 조건이 있으면 그 수를 알린다. 앱이 사용자 ID를 수집하지 않으면 그렇다고 적는다. **요약 카드**(5칸): 트랜잭션 수(검색 `meta.total`), p50·p95(최근접 순위: 목록이 응답시간 긴 순 상위 1,000행이므로 그 순위가 행 안에 있으면 행에서 정확히, 아니면 요약 API의 `p50_ms`·`p95_ms`(같은 최근접 순위, 200만 건 초과는 t-digest 추정이라 "추정" 표시, ADR-0010 C-270)를 요약 건수 = 검색 건수일 때만, 그것도 아니면 `—`와 사유 툴팁; 최근 순 정렬은 전체가 목록에 있을 때만 행에서), 에러(요약의 그룹 목록 하나가 전체를 덮고 요약 건수 = 검색 건수일 때 그 합, 아니면 전체 목록에서, 아니면 `—`)와 비율, 평균 시간 구성(행의 SQL/외부/코드를 응답시간 가중 평균, 일부만 목록에 있으면 "목록에 있는 행의"). **목록 카드**: DataTable(시각·응답시간 + **구성 막대**(`sql_time_ms`·`ext_time_ms`·나머지, 막대 길이는 가장 느린 행 대비)·서비스·HTTP·인스턴스·에러, 열 선택에 SQL·외부 횟수/시간·버전·ID, 포함/제외 → 조건; 디자인 5차 A-08: 응답시간 + 구성 막대 136px, 서비스 열이 남는 폭, 인스턴스는 InstanceName, 에러는 QualifiedName 단순 클래스 이름(패싯도 같음)), 묶기 세그먼트(목록·인스턴스별·에러별: 행을 그룹 순(큰 그룹 먼저, 에러 없음은 끝)으로 정렬하고 그룹 띠(건수·평균·최대·에러, 클릭하면 그 그룹만 남기는 조건)를 보인다; 묶기는 URL 밖 화면 상태), "응답시간 긴 순 · N건 중 M건", 1,000행 초과 안내, CSV(서버 export). 행 → 상세(`ts`·`back` = 탐색 URL), 보이는 순서를 목록 문맥에 기억해 상세의 이전·다음이 이 순서를 따른다(새로 고침 뒤에는 `back`의 검색 순서). 범위가 24시간을 넘으면 요청하지 않고 "이 범위의 마지막 24시간"·"최근 1시간"을 제안. **보기 저장**: 이름 붙은 탐색 쿼리를 이 브라우저 `localStorage`(`argos.ui.exploreViews`, 앱별, 최대 30개, 이름 64자)에. 사용자 ID·원격 IP 조건은 저장하지 않는다(SEC-40, 저장 시 안내). 서버 저장 없음 |
| 트랜잭션 상세 | 머리 카드: 상태(HTTP·에러)·서비스(mono)·주 버튼 "트레이스 보기"·로그 열기(설정 없으면 비활성 + 툴팁, 버튼 사이 설명 문장 금지)·링크 복사·더 보기(JSON 등). 사실 줄 7칸(응답시간·시각·인스턴스·버전·스레드·트레이스 ID·원격 IP). **시간 구성 막대**와 백분위 위치. 타임라인: 유형 배지, 접힌 반복(`×N`, N+1 배지), **임계 경로 강조** 토글, 선택 단계는 오른쪽 패널(SQL 원문·회당 평균·최대·행·DB·바인드 모드·통계 링크·에러). 구현 세부와 05 §2.2 체크표 배치는 §9.4 "재설계 배치"(목록 이동 줄, 요청 상세 카드의 호출자 이동, 접힌 반복 패널, "이 SQL을 실행한 트랜잭션" 탐색 링크) |
| SQL 통계 `/apps/:appId/stats/sql` | 기존 Top N 위에 **지금 실행 중인 SQL** 카드: 액티브 스냅샷의 `IN_SQL` 요청을 SQL별로 묶어 건수·최장 경과·인스턴스, 같은 SQL이 동시에 3건 이상이고 최장 경과 ≥ 3초면 **"락 대기 의심"** 배지(DB 내부 락 정보는 DB 모니터링 범위라 보지 않는다는 안내를 툴팁에) |
| 사용자 정의 대시보드 `/dashboards`, `/dashboards/:id` | §9.14 |
| 애플리케이션 맵 `/apps/:appId/map`, `/map` | §9.15 |
| 기간 비교 `/apps/:appId/compare` | §9.16 |

### 9.14 사용자 정의 대시보드 (F-U15, C-266)
공개 범위(C-284 (3)): 비공개 / **조직**(지정 조직 1~10개의 구성원·소유자·관리자, 고르면 조직 체크박스가 펼쳐짐, 하나도 안 고르면 저장 불가) / 공유(로그인한 모두). 목록·보기의 공개 범위 알약은 조직이면 파란 테두리 "조직".


목록 `/dashboards`(내 것·공유된 것, 이름·설명·수정 시각·소유자, 새로 만들기·복제·삭제)와 보기 `/dashboards/:id`. 보기 화면의 "편집"을 누르면 12칸 격자 편집 모드: 위젯을 끌어 옮기고 모서리로 크기(가로 2~12칸, 세로 1~4행)를 바꾸며, 오른쪽 "위젯 추가" 패널에서 종류와 데이터를 고른다. 위젯 종류: 시계열(앱 지표: 대시보드 API 시리즈, 인스턴스 지표: `/instances/{id}/metrics` 이름 목록), 숫자(단일 값 + 임계 색; 임계 줄은 값 위 한 줄 12px, 상태 글자는 값 옆이라 1행 위젯에서도 잘리지 않음, 디자인 5차 A-10), 상위 목록(서비스·SQL·외부 호스트 통계 API의 정렬 기준 상위 N), 표(같은 통계), XLog(앱 하나), 액티브 막대(앱 하나), 알림 상태(발생 중 알림 필터), 메모(일반 텍스트, 마크다운·HTML 해석 없음). 데이터는 **Argos가 수집하는 지표 목록에서 고른다**(자유 쿼리 언어 없음, 01 §6.4). 변수: 앱(복수)·환경·인스턴스, 위젯 대상에 `$앱` 같이 쓴다. 시간 범위·실시간은 전역 상태를 따른다. 저장은 서버(PG `dashboards`), 정의는 JSON(버전 필드 포함, 크기 상한 256 KiB, 위젯 ≤ 50). 공유: 비공개(소유자만) / 공유(모든 로그인 사용자 보기). 편집·삭제는 소유자와 관리자. 정의 안의 문자열은 표시할 때 텍스트로만 렌더한다(XSS, 16 §9). 빈 대시보드는 템플릿 3종(앱 관제·DB 커넥션·외부 호출)으로 시작할 수 있다. 키보드 편집: 위젯에 포커스 → 화살표 이동, Shift+화살표 크기, Delete 삭제(변화는 `aria-live`로 알림). 저장은 `PUT /api/v1/dashboards/{id}`(본문 `revision` 낙관적 잠금, 14 §4.18), 결정은 ADR-0010 C-268.

### 9.15 애플리케이션 맵 (F-U11)

앱 노드(상태 색 테두리, 이름·env·TPS·p95·에러율), DB 노드(데이터소스, SQL 시간 비중), 외부 호스트 노드(미계측 표시), 제한 노드(C-276: 볼 수 없는 앱 전부를 대신하는 이름 없는 작은 카드 "제한됨", 수치 없음, 서버가 `type: restricted`로 보냄), 간선(호출 수/분·p95·에러율, 굵기 = 호출 수, 색 = 에러율 단계). 데이터: 서버 맵 API(선택 기간의 앱→앱 간선은 트레이스 부모·자식 관계로, 앱→DB는 SQL 통계의 db, 앱→외부는 외부 호출 통계의 host). 전역 `/map`(환경별 전체)과 앱 `/apps/:appId/map`(그 앱 기준 1홉, 펼치기로 2홉). 노드 클릭 → 오른쪽 패널(핵심 수치·대시보드·서비스·SQL·외부 호출 링크), 간선 클릭 → 그 호출의 통계. 배치는 계층형 고정 배치(호출자 왼쪽 → 피호출자 오른쪽), 드래그로 노드 위치 조정(뷰어 `localStorage`). 노드 200개 상한, 넘으면 상위 호출량만 + 안내.

### 9.16 기간 비교 (F-U12)

두 기간(기준·비교: 프리셋 "어제 같은 시간"·"지난주 같은 시간"·"배포 전 1시간"·직접 지정)을 한 화면에: 핵심 지표 카드(두 값과 차이), 겹친 시계열(비교 기간은 회색), 서비스 표(두 기간 횟수·p95·에러율과 차이, 차이 큰 순), SQL·외부 호출 상위 변화, 에러 그룹 신규·소멸. 데이터: 기존 통계·대시보드 API를 두 기간으로 호출한다(서버 변경 없음).

구현(C-266): 기준 = 전역 범위, 비교 = URL `cmp`(`1d` 기본·`7d`·`deploy`·`custom`)와 `cfrom`·`cto`(직접 지정, 둘 다 있어야 함). "배포 전 1시간"은 기준 끝 이전 30일의 이벤트(`/apps/{id}/events`) 중 기준 끝 이하 가장 최근 배포 시각 기준 [배포 − 1시간, 배포)이고, 없으면 사실 한 줄 + "어제 같은 시간" 버튼. 두 기간의 길이가 다르면(배포 전 1시간·직접 지정) 비교 기간의 건수·시간 합계를 기준 길이로 환산해 차이를 계산하고 그렇다고 알린다(비율·백분위는 그대로). 핵심 지표 6칸(TPS·요청 수·평균·p95·p99·에러율, 22px 값 + "비교" 값 + 증감, 지연·에러율은 오르면 나쁨, 에러율은 %p 절대 차이), 시계열 3개(차트마다 제목 TPS·p95·에러율(디자인 5차 A-05), TPS `--series-1`·p95 `--series-5`·에러율 `--status-down`, 비교 기간은 같은 시간 축 위치(기간 시작으로부터의 경과)에 회색 점선, 범례에 비교 기간 이름), 서비스 표(DataTable, 두 값을 위·아래로, 차이 열: 요청 수 상대·p95 ms 절대·에러율 %p, p95 절대 차이 큰 순, 한쪽에만 있는 서비스는 "신규"·"사라짐" 표시 뒤쪽), SQL·외부 호출 카드(소요 시간 합계 차이 = 기준 − 환산 비교, 절대값 큰 순 10개, 호출 수·p95 두 값), 에러 그룹 카드(기준에만 = 신규, 비교에만 = 사라짐, 각 20개 + 상세 링크). 호출: 기간마다 대시보드·서비스(500)·SQL(100)·외부 호출(100)·에러 그룹(500, 서버 기본 필터 = 무시 제외) 1번씩, 카드마다 스켈레톤·오류(요청 ID·재시도)를 따로.

### 9.17 리포트 (F-S12, ADR-0010 C-275)

목록 `/reports`(메뉴 분석 그룹 마지막, 전역 화면이라 앱을 고르지 않아도 열림)와 보기 `/reports/:reportId`. 데이터는 14 §4.19, 규칙은 12 §5.7.

| 부분 | 구성 |
|---|---|
| 머리 | 제목 "리포트", 설명 한 줄(일간·주간, 앱 하나 또는 모든 애플리케이션, 365일 보관), 오른쪽에 탭 세그먼트(리포트·예약, URL `tab`) |
| 리포트 만들기(카드) | 애플리케이션 선택("모든 애플리케이션" + 환경별 앱, 검색), 모든 애플리케이션이면 환경 선택(모든 환경 + 앱 목록의 환경), 종류 세그먼트(일간·주간), 날짜(선택, 비우면 어제·지난주), 주 버튼 "리포트 만들기" → 만든 리포트 보기로 이동. 끝나지 않은 기간·62일 초과·분당 10건 초과는 무엇이 왜 안 됐는지 한 줄 |
| 리포트 목록(카드) | 범위 필터(모든 리포트·모든 애플리케이션·앱, URL `app`·`allApps`)와 종류 세그먼트(전체·일간·주간, URL `rkind`: `kind`는 전역 트랜잭션 종류), DataTable(기간 = 리포트 링크, 종류, 대상, 생성(예약 이름 또는 즉시 생성 + 사용자), 생성 시각), 서버 커서로 "더 보기" |
| 예약 탭 | 카드 "예약"(N/50, 운영자+에게 "새 예약"), DataTable(이름, 대상, 발송(매일 08:00 / 월요일 08:00 + 시간대), 채널(삭제·비활성 채널은 흐리게), 다음 발송, 마지막 발송 알약(아직 보내지 않음·보내는 중·보냄·일부 보냄·실패), 사용 스위치(운영자+만 조작), 행 작업(발송 기록·편집·삭제)). 조회자는 "예약은 운영자와 관리자가 만들고 고칩니다" 한 줄과 함께 읽기만 한다. 편집기는 목록 위 카드: 이름, 애플리케이션, 환경(모든 애플리케이션만), 종류, 발송 시각(`HH:mm`, 서버 표시 시간대), 요일(주간만), 받을 곳(알림 채널 체크박스 1~10), 사용 스위치, 저장·취소, 문제(이름·시각·채널)는 저장을 누른 뒤 한 목록으로. 발송 기록은 목록 아래 카드(최근 100건: 시각·채널·상태·시도 수·오류 코드) |
| 보기 머리 | 제목 "일간 리포트 · shop (prod)"(이름·환경은 SafeText), 설명 줄에 기간 날짜(`2026-12-03` 또는 `2026-11-23 – 2026-11-29`)·시간대·"전날과 비교"·트랜잭션 종류, 오른쪽 "리포트 목록"과 주 버튼 "PDF로 저장"(`window.print()`) |
| 핵심 지표(카드) | 한 카드 안 칸 나눔(기간 비교와 같은 모양): 요청 수·에러율·응답 시간 p95·Apdex·수집 중단(모든 애플리케이션은 요청 수·에러율·수집 중단 3칸: p95·Apdex는 앱 사이에 합칠 수 없음). 값(22px) + 변화(DeltaValue: §13.1 반올림 뒤 화살표·부호·색, 에러율은 %p, 10배 이상 ×N, 두 기간 중 하나라도 요청 30건 미만이면 회색 "표본 적음", 기준 없으면 "비교 데이터 없음") + "이전" 값 |
| 추이(카드) | 리포트 시간대의 시(일간 24칸, 서머타임 날 23·25칸)·요일(주간 7칸) 막대: 요청 수(`--series-1`)·에러율(`--status-down`)·평균 응답 시간(`--series-5`, 앱 하나만). 축 글자는 리포트 시간대(브라우저 시간대가 아님), 요청 없는 칸은 막대 없음. SVG 사각형(인쇄에서 선명), 차트 대체 표는 화면 밖 표 |
| 상위 5(카드 2열) | 시간을 가장 많이 쓴 서비스(총 시간·요청·p95·에러율, 요청 30건 이상), SQL(정규화 문장 2줄·총 시간·실행 수·평균), 가장 많은 에러(예외 클래스 단순 이름 + 패키지, "신규"·"회귀" 배지, 마스킹 메시지 한 줄, 건수), 외부 호출(에러 있는 호스트 먼저, 에러·호출 수·총 시간). 이름은 리포트 기간의 해당 통계 상세로 링크 |
| 모든 애플리케이션 | 상위 5 대신 애플리케이션 표(요청 많은 순: 요청·변화·에러율·p95·수집 중단·알림 수, 이름 → 그 기간의 앱 대시보드) |
| 알림·배포(카드 2열) | 알림: 심각·경고 발생 수, 평균 확인·복구 시간, "이전 기간 N건·기간 끝에 열린 알림 M건", 가장 많이 발생한 규칙 5개. 배포: 리포트 시간대 시각·앱·버전·제목 |
| 발송(예약 리포트만) | 채널·상태 알약·시도 수·오류 코드 |
| 인쇄(A4) | `@page { size: A4 }`, 셸(상단 바·메뉴·배너·칩 바)과 화면 버튼 숨김, 카드·표 행·차트는 쪽 사이에서 자르지 않음, 화면 테마와 무관하게 밝은 색 토큰(어두운 테마에서도), 링크는 본문 색. 브라우저의 "PDF로 저장"이 PDF가 된다(서버 PDF 없음, C-275 (5)) |

수집 문자열(앱·환경·서비스·SQL·예외·메시지·호스트·버전·배포 제목·규칙 이름·채널 이름)은 SafeText만 쓰고 HTML 문자열로 만들지 않는다(16 §9). 1366·1920 폭과 두 테마에서 가로 스크롤 없음.

디자인 5차(C-283, 감사 S-08·X-09): 수집 중단은 분·시간("14m", "0m", 응답 시간 형식 "0ms" 아님), 추이 막대 왼쪽에 값 축(가장 큰 값·0, 12px)과 위쪽 옅은 점선, 일간 눈금은 "14:00". 예약 표는 1366 카드 안(이름·대상·채널이 늘어나는 열, 보내는 시각 아래 예약의 시간대, 채널 한 줄에 하나, 행 높이가 내용을 따름 — 최대 50행이라 가상화 없음), 다음 전송 열과 리포트 목록의 생성 시각 열 머리에 브라우저 시간대(`timeZone: true`), 열 선택은 카드 머리.

### 9.18 로그 `/apps/:appId/logs`·`/logs` (F-S13, ADR-0010 C-280 (7)·(10), ADR-0011 C-340)

좌측 메뉴의 **로그** 그룹(3.3). 최근 앱이 있으면 그 앱의 로그(`/apps/:appId/logs`), 쓸 수 있는 최근 앱이 없으면 전체 로그(`/logs`, 메뉴 항목이 따로 없는 전역 화면 `global-logs`, 지금 화면이면 항목이 현재 표시)를 연다. 두 화면은 같은 구성이고 아래 표의 차이만 있다.

| 영역 | 동작 |
|---|---|
| 필터 줄 | 상단 바의 범위·환경 + 검색어(가장 넓게, 맨 앞)와 방식(단어 일치 = 서버 `match=token` 기본, 어디든 = `substring`), 로거 접두, 인스턴스, 검색·필터 지우기(걸린 필터가 없으면 비활성). **필터는 URL 상태**(`LogsQ`: `levels`·`instance`·`logger`·`q`·`match`, 디자인 5차): 새로고침·뒤로·공유 링크가 같은 조건. 레벨·인스턴스는 바로, 글자 필터는 검색 버튼(폼은 URL을 따르고 입력 중 글자는 유지) |
| 레벨 토글 | (디자인 5차, 감사 S-04) 레벨마다 알약 토글(`aria-pressed`): 레벨 색 사각 점 + 이름 + 범위의 줄 수(막대 응답 합, 천 단위 구분). 눌린 알약은 상태 옅은 톤, 꺼진 알약은 테두리만. 마지막 남은 레벨은 끌 수 없다. 이 토글이 막대의 범례다. 같은 줄 오른쪽에 "N / M줄"과 시간대("시각 기준 UTC+9 (Asia/Seoul)") |
| 레벨 막대 | 범위의 시간 버킷마다 ERROR·WARN·INFO 누적 막대(`/logs/histogram`, 약 60개). ERROR·WARN이 바닥, 값이 있으면 최소 3px(정보 줄 수천 개 옆 에러 1건도 보임). 값 축(가장 큰 버킷·0, 12px)과 "N분당 줄 수", 막대 아래 시각 눈금(24시간제, 날이 바뀌면 날짜). 줄이 있는 막대는 버튼: 누르면 그 버킷(최소 1분)으로 절대 범위. 막대는 숫자로도 읽힌다(`aria-label`·툴팁, 수집 글자 없음) |
| 목록 | 최신순 행(시각·레벨·인스턴스·로거·메시지 첫 줄). "더 보기"는 같은 질문의 다음 커서. 건수 = 응답 `meta.total` |
| 행 상세 | 펼치면 메시지 전문·예외 클래스·스택(`CodeBlock`)·MDC 값·스레드, 트랜잭션 링크(`/apps/:appId/tx/:txId?ts=…`)와 트레이스 링크. 트랜잭션 밖 줄은 링크 없음 |
| 새로고침 | 상대 범위면 10초마다 검색·막대를 다시 부른다(이전 데이터를 유지한 채, `keepPreviousData`). 절대 범위는 새로고침 없음 |
| CSV | 서버 내보내기(4.17, `POST /logs/export`, 감사) |
| 빈 상태 | "범위를 넓히거나 필터를 지우세요. `logs.enabled`를 켠 에이전트의 앱에만 줄이 있습니다"(전체 로그는 "…Java 에이전트의 앱과 호스트 에이전트가 파일·nginx·저널 로그를 보내는 호스트에만") |

**전체 로그 `/logs`**(C-340, docs/23 5장·docs/27 3.3.10.9): 보는 앱의 줄과 보는 호스트의 줄을 함께 본다.

| 영역 | 동작 |
|---|---|
| API | 전역 `POST /api/v1/logs/search`·`/histogram`·`/export`, `GET /api/v1/logs/facets?from&to`(범위의 원천·호스트·파일 상위 200, 분 단위로 1분 캐시). 앱 경로는 부르지 않는다. 범위 상한은 앱 화면과 같다(24시간) |
| 필터 줄 | 인스턴스 대신 **원천**(모든 원천 + 패싯의 원천: `java`·`file`·`nginx`·`nginx_error`·`journald`는 번역 이름, `--log …=<이름>`은 수집 글자 그대로, 줄 수 함께), **호스트**(모든 호스트 + 패싯 호스트 이름·줄 수, 검색 가능), **파일 접두**(글자, 검색 버튼으로 적용, 앞뒤 공백 제거, 255자). URL 상태 `GlobalLogsQ` = `LogsQ` + `source`(서버 형식 `[a-z][a-z0-9_.-]{0,31}`)·`host`(엔터티 id)·`file`(255자), 서버가 거부할 값은 URL에서 떨어진다. 요청 필터 `source[]`·`host_entity_id[]`·`file`. 패싯이 잘렸으면(`truncated`) "범위의 가장 바쁜 부분에서 고른 선택지" 안내. URL의 호스트가 패싯에 없으면 `GET /hosts/{id}`의 이름, 그것도 없으면 "Host <id>" |
| 목록 | 시각·레벨 다음에 **출처** 열: 원천 칩 + 어디서(호스트 줄은 호스트 이름, Java 줄은 앱 이름(없으면 인스턴스)) |
| 행 상세 | 호스트 줄(`host_entity_id`가 있음): 원천, 호스트(호스트 화면 `/hosts/:entityId` 링크), 파일, 로거, **속성**(키·값 목록, 고정 순서: `http.method`·`http.path`·`http.status`·`http.status_class`·`nginx.request_time`·`nginx.upstream_*`·`network.client.ip`·`http.x_forwarded_for`·`http.user_agent`·`http.referer`·…·`log.severity`·`journald.unit`·`syslog.*`, 나머지는 키 이름순, 키·값 모두 `SafeText`). 스레드·인스턴스·트랜잭션·트레이스 칸은 없다. Java 줄은 앱 화면과 같고 "애플리케이션 로그 열기"(그 앱 로그, 줄 시각 ±5분 절대 범위) |
| 앱 화면에서 | 앱 로그 머리에 "전체 로그" 링크: 같은 범위·레벨·로거·검색어로 `/logs`를 연다 |
| 호스트 화면에서 | 호스트 하나(`/hosts/:entityId`) 머리의 "로그 보기" → `/logs?host=<id>`(범위 유지) |

- 모든 메시지·스택·MDC·로거·스레드는 수집 데이터다: `SafeText`·`CodeBlock`으로 텍스트만 렌더(XSS 시드 시험 T-UI-087). 호스트 줄의 호스트 이름·파일 경로·원천 이름·속성 키와 값도 같다(T-UI-664). 수집 값은 속성(`data-testid`·`value`·`title`)에 넣지 않는다.
- 에러 그룹 상세의 "에러 로그" 링크가 같은 범위의 `levels=ERROR&q=<단순 클래스 이름>`으로 이 화면을 연다(디자인 5차, T-UI-096c·096d).
- 트랜잭션 상세(8.6)와 트레이스(9.5)에 **로그** 탭: 그 트랜잭션 id(시작 1분 전 ~ 끝 1분 뒤) 또는 트레이스 id의 줄(사용자가 볼 수 있는 앱만), 행 펼침은 로그 화면과 같고 "로그 화면에서 열기"는 같은 창으로 로그 화면을 연다.
- 알림 규칙 편집기의 지표 목록에 `log_errors`(분당 ERROR 로그 줄, 단위 per_minute).
- 관리 > 개인정보 > 보존에 "로그" 행(1~90일).

### 9.19 SLO `/slos`·`/slos/:sloId` (ADR-0010 C-285 (9))

좌측 메뉴 **알림** 그룹의 "SLO"(알림 이력 다음, 모든 역할). 전역 화면이고 데이터는 14 §4.21, 규칙은 12 §5.10. i18n 네임스페이스 `slos`.

| 부분 | 구성 |
|---|---|
| 목록 머리 | 제목 "SLO", 설명 한 줄(HTTP 요청의 서비스 수준 목표: 남은 오류 예산과 소진 속도), 운영자+에게 주 버튼 "새 SLO" |
| 목록(카드) | 애플리케이션 선택(모든 애플리케이션 + 앱, URL `app`)과 상태 세그먼트(전체·예산 소진·위험·정상·데이터 없음, URL `state`), 상단 바의 조직 필터(C-284 (3): 앱을 고르지 않았을 때 그 조직이 담당하거나 그 조직 서비스의 SLO). DataTable: SLO(이름 = 상세 링크), 애플리케이션 · 서비스(없으면 "모든 서비스"), 상태 배지(상태 배지와 같은 점·색: 소진 빨강·위험 주황·정상 초록·데이터 없음 회색, 툴팁에 기준), SLI(99.9% 이상은 소수 셋째 자리, 반올림 아닌 버림), 목표, 남은 예산(0 이하는 빨강 굵게, 음수 표시), 소진 속도 1시간(× 배수, 14.4 이상 빨강·6 이상 주황·1 초과 굵게), 창, 담당 조직. 서버 순서(소진 → 위험 → 정상 → 데이터 없음), 1분마다 다시 부른다. 빈 상태는 필터가 있을 때와 없을 때 문구가 다르다 |
| 편집기(대화상자) | 이름, 애플리케이션(수정 때 고정, 이유 문구), 서비스(최근 24시간 서비스 상위 500 + "모든 서비스", 검색), SLI(가용성·지연)와 지연이면 임계(Apdex T 이하·4T 이하, 롤업이 세는 임계라는 도움말), 목표(%, 90~99.99, 소수 둘째 자리), 창(7·28·30일), 담당 조직, 설명. 클라이언트 검사 뒤 서버 오류(이름 중복·상한·규칙 임계 초과·없는 서비스·조직)를 문구로 |
| 상세 머리 | 제목 = SLO 이름, 상태 배지, 설명 줄에 "SLO" 링크와 애플리케이션 · 서비스, 운영자+에게 "소진 속도 알림 만들기"·"수정"·"삭제" |
| 타일 | SLI, 목표, 남은 예산, 소진 속도(1시간), 창 안의 요청, 나쁜 요청(허용 N) |
| 정의(카드) | SLI 문장(지연이면 임계)과 범위, 지연 SLI면 지금의 Apdex T(요청은 도착 때의 T로 판정), 예산을 전면 장애 분으로("28일 중 약 40분"), 가능한 최대 소진 속도, 설명(평문, 줄바꿈 보존), 계산 시각(계산 못 했으면 그 사실) |
| 차트(2열) | 공용 시계열 차트(TimeSeriesChart, 1h 소스): 시간별 SLI와 목표선(점선), 창의 남은 예산(창 시작부터 누적, 마지막 점 = 남은 예산). 두 차트는 커서를 공유하고 창 범위의 배포 표식(`/apps/{appId}/events?type=deploy`)을 같이 그린다 |
| 소진 속도(카드) | 5분·30분·1시간·6시간·24시간 표: 배수와 수준(빠른 소진 ≥ 14.4, 느린 소진 ≥ 6, 예산 속도 초과 > 1, 이내), 설명에 다중 창 알림 규칙 |
| 알림 규칙(카드) | 대상이 이 SLO인 규칙: 이름(규칙 편집기 링크), 지표, 창, 임계(× 또는 %), 켜짐. 없으면 만들 방법 안내. "소진 속도 알림 만들기"는 만든 규칙 수와 건너뛴 이유(이미 있음·목표가 낮아 임계가 최대 소진 속도를 넘음)와 채널이 없다는 안내를 알림 줄로 보인다 |
| 삭제 | 확인 대화상자(연결 규칙 N개도 삭제, 알림 이력은 남음) → 목록으로 |
| 대시보드 줄 | 앱 대시보드 KPI 타일 아래 한 줄: "SLO" + 상태별 개수(0은 생략, 소진 빨강·위험 주황) + "SLO 열기"(`/slos?app=<id>`). SLO가 없으면 "SLO 없음"과 링크 |
| 규칙 편집기 | 대상 종류에 "SLO", 지표에 "SLO 소진 속도"(단위 ×)·"SLO 남은 예산"(%). 대상이 SLO면 SLO 선택기(그 앱의 SLO, 목표·상태 표시, 없으면 만들기 링크)와 도움말(소진 속도: 창 1h·6h·24h와 짧은 창, 그 SLO의 최대값 / 예산: 창의 남은 예산) |

앱·서비스·조직 이름은 SafeText, SLO 이름·설명은 운영자 입력이지만 같은 규칙으로 텍스트만 렌더한다(16 §9). 1366·1920 폭, 두 테마, en·ko에서 가로 스크롤 없음.

### 9.20 장애 `/incidents`·`/incidents/:incidentId` (ADR-0010 C-285 (8))

좌측 메뉴 **알림** 그룹의 "장애"(모든 역할). 전역 화면이고 상단 바의 앱·env·시간·종류 조절은 쓰지 않는다(조직 필터는 적용). 데이터는 14 §4.22, 규칙은 12 §5.11. i18n 네임스페이스 `incidents`(셸 배지 문구는 `shell`).

| 부분 | 구성 |
|---|---|
| 셸 배지 | 상단 바 검색 오른쪽, 알림 배지 왼쪽: 진행 중 장애(볼 수 있는 것만, 조직 필터 없음)가 있으면 "장애 N". active가 있으면 빨강(숫자 = active), stable만 있으면 주황(숫자 = stable). 접근성 이름 "활성 장애 N건(안정 M건)", `/incidents`로 이동, 30초마다 갱신. 404·403이면 숨김 |
| 목록 머리 | 제목 "장애", 설명 한 줄, 운영자+에게 주 버튼 "장애 선언" |
| 통계(카드) | 심각도마다 배지와 뜻(SEV1 전면 중단 등), 최근 30일 건수와 "30일 · 90일 N", 평균 해결 시간(30일·90일), 지금 진행 중(active·stable 수). 조직 필터 적용 |
| 목록(카드) | 상태 세그먼트(진행 중 기본·해결됨·전체)와 심각도 선택. 열: 장애(INC-n 링크 + 제목), 심각도, 상태, 지휘자(없으면 "지정 안 됨"), 애플리케이션(이름 + "+N 접근 제한", 앱 없으면 "Argos 전체"), 시작(로컬 시각, 열 머리에 시간대), 지속 시간(진행 중이면 지금까지), 알림 수. 서버 커서로 "더 보기" |
| 선언 대화상자 | 제목(≤ 200, 글자 수), 심각도 SEV1~SEV4 세그먼트와 선택한 심각도의 뜻, 애플리케이션 칩(추가 선택·빼기, ≤ 20, 담당 조직 통지 안내), 지휘자(기본 "나", 운영자·관리자 목록), 영향(≤ 2,000), 통지할 채널 체크(켜진 채널, ≤ 10). 알림에서 열면 "알림: <규칙 이름>"과 제목 = 규칙 이름, critical → SEV2·warn → SEV3, 알림의 앱이 채워지고 그 알림이 연결된다. 진행 중 100건·권한·없는 앱의 오류 문구. 성공하면 그 장애로 이동 |
| 알림 화면 연결 | 알림 이력 행의 "⋯" 메뉴에 "장애 선언", 고정(진행 중) 알림 행에 "장애 선언" 버튼(운영자+) |
| 상세 머리 | "모든 장애" 링크, 제목 = INC-n + 제목, 심각도 배지(뜻 포함)·상태 배지, 운영자+에게 "수정", 관리자에게 "장애 삭제"(확인 대화상자) |
| 요약(카드) | 심각도(운영자+는 선택), 상태 배지와 운영자+의 상태 버튼(active: "안정으로 표시"·"해결", stable: "다시 활성으로"·"해결", resolved: 7일 안이면 "재개"와 "…까지 재개할 수 있습니다", 지나면 안내), 지휘자(운영자+는 선택 + "내가 지휘"), 애플리케이션(+N 접근 제한), 시작(UTC 오프셋 포함), 지속 시간("진행 중"), 고객 영향 범위, 선언(직접·알림에서·자동), 영향 본문(줄바꿈 보존). 409·400 오류 문구 |
| 수정 대화상자 | 제목, 영향, 시작·고객 영향 시작·끝(`datetime-local`, 빈 값 = 지움), 볼 수 있는 앱 칩(숨긴 앱은 그대로 연결된다는 안내), 통지 채널 |
| 탭 | 타임라인, 연결 알림(N), 무엇이 바뀌었나, 사후 분석 |
| 타임라인 | 종류 필터 칩(노트·장애·알림·이벤트·명령·증거, 개수, 여러 개 선택, 아무것도 안 고르면 전체), 운영자+의 노트 입력(≤ 4,000, 선택 시각), 시각순 목록: 시각, 종류, 한 줄 설명(선언·상태·심각도·지휘자·앱·알림 연결/해제·통지 결과 "N건 전달, M건 실패", 알림 규칙과 상태, 이벤트 종류·버전, 명령 종류·상태, 수집·건너뜀 사유), 노트 본문(줄바꿈 보존), 앱·인스턴스·행위자. 자기 노트(관리자는 모두) 삭제. 창 설명 "…부터 …까지의 알림·이벤트·명령", 5,000개 넘으면 안내 |
| 연결 알림 | 표: 규칙(알림 이력 하이라이트 링크), 심각도, 애플리케이션(인스턴스), 발생, 현재 상태, 연결(자동·직접 + 사용자), 운영자+의 "연결 해제". 설명: 진행 중에는 새 발생 알림이 자동 연결 |
| 무엇이 바뀌었나 | 설명(시작 전 60분의 구체적 변경만, 증상은 나오지 않음), 가까운 순 목록: "N분 전", 시각, 종류(배포·설정 변경·킬 스위치·에이전트 재시작·인스턴스 DOWN·보존 비상 정리·디스크 알림)와 버전·규칙·앱·인스턴스·행위자. 없으면 "시작 전 1시간 동안 … 변경이 없었습니다" |
| 사후 분석 | 요약·원인·사후 분석 본문(운영자+는 편집기와 글자 수, 그 밖은 본문 또는 "아직 작성하지 않았습니다"), "초안 채우기"(빈 편집기에는 초안, 내용이 있으면 아래에 구분선 뒤 덧붙임), "저장", "Markdown 내려받기"(`<a download>`, 같은 출처 쿠키) |

제목·노트·영향·요약·원인·사후 분석은 운영자 입력이지만 텍스트로만 렌더하고(줄바꿈은 `white-space: pre-wrap`), 앱·인스턴스·규칙·사용자 이름과 이벤트 제목·버전은 SafeText(16 §9). 1366·1920 폭, 두 테마, en·ko에서 가로 스크롤 없음.

### 9.21 메트릭 탐색 `/metrics` (ADR-0011 C-290·C-295 (2))

좌측 메뉴 **대시보드** 영역의 "메트릭 탐색"(모든 역할, 메뉴 자리는 NAV 레인). 전역 화면이고 상단 바의 시간·env를 따르며 종류(kind)는 쓰지 않는다. 데이터는 14 §4.24, 엔진은 12 §3.11, i18n 네임스페이스 `metrics`. 사용자 정의 대시보드의 "메트릭 쿼리" 위젯이 같은 편집기·결과 화면을 쓴다(9.14).

| 부분 | 구성 |
|---|---|
| 머리 | 제목 "메트릭 탐색", 설명 한 줄(이름으로 조회, 엔터티 태그·라벨로 거르기, 집계·그룹, 볼 수 있는 엔터티만), 오른쪽에 간격 선택(자동 = 300스텝 이하, 10s~1d) |
| 쿼리 편집기(최대 4개, a~d) | 한 줄: 쿼리 글자, 메트릭(이름 앞부분 입력란 + 검색 선택: 이름·종류·엔터티 종류·시리즈 수, 서버 목록 200개, 더 있으면 "앞부분을 입력해 좁히세요"), 시간 집계(counter는 합계·평균만), 공간 집계, "쿼리 삭제". 둘째 줄: 필터 칩(키:값, ×) + 키 선택(예약 키는 "엔터티 태그", 라벨은 "라벨" 표시) + 값 선택(그 키의 값 목록, 검색). 셋째 줄: group-by 칩 + 키 추가(최대 4). "쿼리 추가"(4개면 비활성과 이유) |
| URL 상태 | `mq` = 이름이 있는 쿼리의 압축 JSON(`[{n, f?, t?, s?, g?}]`, 1,500자 이하, 엄격 검사: 잘못되면 빈 탐색과 "주소의 쿼리를 읽지 못했습니다"), `step`(auto 생략). 너무 길면 주소에 담지 않고 그 사실을 알린다. 상대 범위는 10초 쿼리 시계로 움직인다 |
| 결과(카드) | 공용 시계열 차트(TimeSeriesChart, 결과 시리즈마다 선, 최대 20개는 그리고 나머지는 "N개 중 20개" 안내) + 범례 표(시리즈: 쿼리 글자·그룹 값, 마지막·평균·최솟값·최댓값: null 스텝은 건너뜀, 0으로 세지 않음). 시리즈 순서는 서버 순위(마지막 값 내림차순) |
| 상태 | 쿼리 없음(안내), 로딩(차트 모양 스켈레톤), 요청 오류(ErrorState + 다시 시도, 이전 결과가 있으면 그 위에 작은 오류), 쿼리 하나의 오류(빨간 알림: 쿼리 글자·서버 메시지·필드·이유, 다른 쿼리는 그림), 그룹 잘림(파란 알림: 처음 N개 그룹, 필터·그룹 키 줄이기), 저장소가 버린 점(주황 알림: 최근 24시간 사유별 점 수 — 상한·종류 충돌·잘못된 점·저장 실패·사전 장애), 볼 수 있는 시리즈 없음, 데이터 없음 |
| 위젯(9.14) | 위젯 종류 "메트릭 쿼리": 쿼리 1~4개(같은 편집기, 저장 형식은 14 §4.24 쿼리와 같은 snake_case, 기본값 생략), 표시(선·영역·막대). 위젯은 대시보드 범위로 묻고 같은 알림을 위젯 안에 보인다. 공유 대시보드는 보는 사람마다 볼 수 있는 엔터티만 그린다 |

메트릭 이름·키·값·그룹 값은 수집된 문자열이라 SafeText로만 렌더한다(16 §9, `title` 속성 없음). 1366·1920 폭, 두 테마, en·ko에서 가로 스크롤 없음.

### 9.22 데이터베이스 영역 `/databases`·`/databases/:entityId` (ADR-0011 C-293·C-295 (5))

좌측 메뉴 **데이터베이스** 영역(§3.3), 상단 바는 DB 인스턴스 선택(§3.2). 1단계는 목록과 요약이고, 2단계 DBM 화면(21 §8: 개요·상위 쿼리·활성 세션·차단·대기·계획 등 탭)은 같은 경로에 더한다. 데이터는 엔터티 API(14 §4.23)와 연결 점검 메트릭 `argos_integration_status`(메트릭 조회 API 14 §4.24, C-295 고정 사실)뿐이고, 생성 타입이 생기기 전까지 `api/databases.ts`가 zod로 응답 형식을 검사한다(형식이 다르면 오류 상태, 반쯤 그린 행 없음). i18n 네임스페이스 `databases`, 상단 바 선택은 셸 번들 `shell:topbar.database.*`. 시간 범위·종류는 쓰지 않고(1단계 데이터는 시간 축이 없다), 환경은 DB 엔터티에 없어(02 §3 `entities.env`는 서비스·인스턴스만) 쓰지 않는다: 둘 다 흐린 비활성 + 이유 툴팁. 조직 필터는 서버 `team=`로 좁힌다.

| 부분 | 구성 |
|---|---|
| 목록 머리 | 제목 "데이터베이스", 설명 한 줄(에이전트로 발견한 서버 + 모니터링 등록 대상), 관리자에게 "데이터베이스 등록" 주 버튼(→ `/admin/integrations`). 아래 요약 줄: 불러온 수·"더 있음"·모니터링 수·모니터링 안 함 수 |
| 목록 표 | 이름(링크 → `/databases/:id`, 클러스터면 "Cluster · N members" 알약), 종류(PostgreSQL·MySQL·SQL Server·Oracle, 그 밖은 "Other <보고된 이름>"), 주소(`host:port[/SERVICE]`, 고정폭), 모니터링(아래 배지), 사용하는 서비스(앞 2개 이름 + 환경, 앱 대시보드 링크, "+N more"는 DB 화면), 마지막 확인(상대 시각, 정확한 시각 툴팁), 관리자만 "모니터링 설정" 열(등록 안 된 DB는 "Set up monitoring", 된 DB는 "Monitoring settings" → `/admin/integrations`). 기본 정렬 이름순, 열 정렬은 불러온 행 안에서. 행 키 = 엔터티 id |
| 모니터링 배지 | 모니터링 안 함: 흐린 알약 "Not monitored"(애플리케이션 접속으로 알게 된 DB, Argos가 접속하지 않음). 모니터링 중: 최근 15분 `argos_integration_status{item="connection"}`의 `db_instance`별 마지막 값(0 정상 OK·1 경고·2 위험·3 알 수 없음, 그 밖의 값도 알 수 없음)으로 점과 글자, 점이 없으면 "No recent check", 점검을 아직 못 읽었거나 읽기 실패면 "Monitored". 색만으로 알리지 않고 글자와 보조 기술용 "Monitored: OK" + 툴팁 문장. 정렬은 위험 → 경고 → 알 수 없음 → 최근 점검 없음 → 모니터링 → 정상 → 모니터링 안 함 |
| 검색·필터 | 검색 상자(이름·식별, 마지막 입력 300ms 뒤 URL `q` → 서버 `q`, 128자), 종류 선택(`vendor`), 모니터링 선택(`monitoring`: all·monitored·unmonitored). 종류·모니터링은 불러온 행에 적용하고, 더 불러올 행이 있으면 "필터는 불러온 데이터베이스에만 적용됩니다" 안내. 새 검색 동안 이전 행과 검색 상자를 유지(`aria-busy`) |
| 페이지·상한 | 서버 페이지 200개(`limit` 상한), "더 불러오기"로 이어 받고 1,000개(5쪽)에서 멈춘 뒤 "처음 1,000개만 불러왔습니다. 나머지는 이름이나 주소로 찾으세요". 다음 쪽 실패는 오류 알림(불러온 행은 유지) |
| 사용하는 서비스 | 엔터티 목록은 관계를 싣지 않으므로 보이는 순서의 **처음 25행만** `GET /entities/{id}/relations`(행마다 1건, 1분 캐시)로 읽는다: 한 화면이 API 레이트 리밋(16 §7.13 50/초·버스트 100)을 넘지 않게. 나머지 행은 "Open to see"(DB 화면). 셀 상태: 불러오는 중, 볼 수 없음(그 행만, 표는 유지), 보고 없음, 이름. 이름은 앱 id가 있으면 앱 목록의 현재 이름(SafeText) |
| 상태 | 로딩(표 스켈레톤), 빈 목록(제목 "아직 데이터베이스가 없습니다" + 생기는 방법; 관리자는 "데이터베이스 등록" 다음 단계), 조직 필터 때문에 빔("고른 조직의 데이터베이스가 없습니다" + "모든 조직 보기"), 검색·필터 때문에 빔(표 안 빈 상태 + 필터 지우기), 오류(ErrorState + 다시 시도), 부분(연결 점검을 못 읽으면 경고 알림 "…'Monitored'로만 보입니다", 행의 서비스를 못 읽으면 그 셀만) |
| DB 하나: 머리 | ← "전체 데이터베이스"(전역 키 유지), 제목 = 이름(SafeText), 알약: 종류·클러스터·모니터링 배지, 관리자 버튼(등록 안 됨: 주 버튼 "모니터링에 등록", 됨: "데이터베이스 모니터링 열기" → `/admin/integrations`) |
| DB 하나: 카드 4개(1200px 이상 두 칸) | **식별**: 종류, 주소, 식별 키(고정폭 + 복사 버튼), 다른 주소(별칭, C-301), 소속 클러스터(링크), 클러스터면 구성원 수, 환경, 조직(이름), 알게 된 경로(에이전트·애플리케이션 접속·모니터링 등록·관리자), 처음·마지막 확인. **모니터링**: 등록 안 됨이면 뜻과 켜는 법(관리자: "관리 › 데이터베이스 모니터링에서 읽기 전용 계정으로 등록", 그 밖: "관리자가 등록할 수 있습니다") + 관리자 등록 버튼; 등록됨이면 "읽기 전용 계정으로 주기마다 점검"과 마지막 점검(배지 + 상대 시각, 그 주소 하나만 조회, 1분마다 갱신), 15분 안 점검 없음·읽기 실패 문구; 등록 안 됨은 "모니터링에 등록하면 쿼리 지표·활성 세션·잠금·실행 계획을 수집합니다", 등록됨은 "위 탭에서 봅니다"(2단계, C-306). **관련 서비스**: 사용하는 서비스(앱 대시보드 링크, 없으면 "보고한 애플리케이션이 아직 없습니다"), 소속 클러스터·클러스터 구성원(DB 링크), 실행 호스트, 그 밖의 관계(종류 낱말 + 이름), 종류별 200개·응답 1,000개 상한과 잘림 문구, 읽기 실패는 이 카드만 오류 알림. **태그**: 키·값 표(계산된 예약 키 포함, 키 순), 없으면 "태그가 없습니다" |
| DB 하나: 상태 | 로딩, 찾을 수 없음(없음·90일 정리·볼 수 없음을 구별하지 않음: 404, 형식이 틀린 id는 요청 없이, 서버의 400 `entityId invalid`도 같은 상태, 다른 종류 엔터티도 같은 상태) + "전체 데이터베이스", 오류 + 다시 시도 |

이름·주소·식별 키·별칭·태그·조직 이름·서비스 이름은 수집되거나 입력된 문자열이라 SafeText로만 렌더한다(16 §9, `title` 속성 없음). 1366 폭에서 가로 스크롤 없음, en·ko, 두 테마.

#### 9.22.1 2단계: 데이터베이스 모니터링 화면 (ADR-0011 C-306, 21 §8)

목표는 장애 중인 운영자가 1분 안에 "DB가 원인인가, 어느 쿼리·세션인가"를 판단하는 것이다(Datadog DBM 깊이, JENNIFER 수준의 실시간). 데이터는 CORE의 DBM 조회 API(`/databases/{id}/dbm/*`, `/databases/dbm/summary`, `/admin/integrations/install-sql`, `/apps/{appId}/sql/dbm-links`)와 수집 상태(`/databases/{id}/monitoring`)이고, 생성 타입이 생기기 전까지 `api/dbm.ts`가 zod로 형식을 검사한다(다르면 그 패널만 오류). 서버가 아직 주지 않는 읽기(404·501)는 오류가 아니라 "이 서버는 아직 제공하지 않습니다" 문구로 패널만 비운다. i18n 네임스페이스 `dbm`(지연 로드, `routeNamespaces.ts`). 대기 묶음 색은 모든 화면에서 같다(`waitGroups.ts`: CPU·I/O·잠금·래치·네트워크·커밋·클라이언트·기타).

| 부분 | 구성 |
|---|---|
| 목록 열(모니터링 행만) | 최근 15분 요약 1회 읽기(`entity_ids` = 모니터링 행, 최대 200): **부하**(대기 묶음 누적 가로 막대, 목록 최댓값 기준 축척, 총합만 오면 "기타"), **평균 지연**(ms), **처리량**(/s), **차단 비율**(기본 숨김), **연결 사용률**(%, "(사용 중 N / 최대 M)", 80% 이상 경고색), **수집 상태**(기본 숨김: 정상·축소·불가·알 수 없음). 모니터링 안 하는 행은 대시. 요약 읽기 실패는 경고 알림, 서버에 없으면(404) 1단계 목록 그대로 |
| 목록 필터 | 태그(`tag=key=value`, 불러온 행의 태그 200개까지), 호출 애플리케이션(`caller=<appId>`, 관계를 읽은 처음 25행 안에서만 판정하고 나머지가 있으면 안내). 종류·팀 필터와 함께 쓰고 "필터 지우기"가 모두 지운다. Aurora 클러스터는 1단계 클러스터 알약·구성원 링크로 묶는다 |
| DB 하나: 탭 | 모니터링 중인 DB는 탭으로 연다(`tab=`, 기본 개요): 개요 · 쿼리 · 활성 세션 · 차단 · 대기 · 메트릭 · 계획 · 데드락(SQL Server, 다른 엔진은 링크로 열 때만) · 호출 서비스 · 설정 · 권장(서버가 줄 때만, 개수) · 수집 상태(축소·불가 항목 수). 탭은 화살표·Home·End로 이동(`role=tablist`). 머리 아래 사실 줄: 주소, 서버 버전, 호스팅, 수집 상태(축소면 "축소 항목 N개" → 수집 상태 탭), 마지막 점검 |
| 개요 | 핵심 수치(평균·최대 부하, 지금 차단된 세션, 가장 긴 차단, 가장 긴 쿼리(30초 넘으면 경고), 가장 긴 유휴 트랜잭션(300초 넘으면 경고)), 대기 묶음 누적 부하 차트(열을 누르거나 Enter → 그 시각의 활성 세션 스냅숏), 연결 대 한도·처리량과 에러·평균 지연·차단 세션 차트, 아래에 1단계 요약 카드 |
| 쿼리 | 상위 쿼리 표(정규화 문장, 호출·총 시간·평균·행·에러·비중, 엔진별 열은 열 선택: PG 공유 버퍼·임시, MySQL 잠금 시간·인덱스 없음·임시 디스크, SQL Server 논리 읽기·CPU, Oracle buffer gets·디스크 읽기·대기 시간 등), 묶음 전환(문장·프로시저), "기타"(서명 0)는 링크 없음, 문장은 쿼리 상세로 |
| 활성 세션 | "지금"은 10초마다 최신 스냅숏을 다시 읽고 "10초마다 갱신 · 마지막 HH:MM:SS"를 보인다. 갱신이 실패하면 "갱신 실패: 보이는 세션은 HH:MM:SS 것" 빨간 상태, 30초(3주기) 넘게 갱신이 없으면 "오래됨" 노란 상태: 옛 데이터가 현재처럼 보이지 않는다. "과거"는 스냅숏 목록(`at=`)에서 골라 그대로 머문다. 차단이 있으면 잠금 사슬 트리(근원 차단자 먼저, `role=tree`, 위·아래·좌·우·Home·End·Enter)가 표보다 먼저 나온다. 표: 세션·상태·대기·문장 경과·트랜잭션 경과·사용자·DB·앱·클라이언트(기본 숨김)·문장(쿼리 상세 링크). 유휴·백그라운드는 "유휴 포함"을 켜야 보이되 차단자는 항상 보인다 |
| 차단·대기·계획 | 차단: 차단 세션 수·최장 차단 차트, 근원 차단자 표, 기다린 쿼리 표. 대기: 묶음별 부하 차트, 대기 이벤트 표, 쿼리별 대기 묶음 막대. 계획: 쿼리 고르기 → 계획 목록(상대 비용) → 계획 트리 |
| 계획 트리 | 네 엔진 문서(PG·MySQL JSON, SQL Server showplan XML, Oracle 행)를 한 트리로: 연산(아이콘 범주)·대상·인덱스·추정 행·비용·자기 비용과 계획 전체 대비 비중 막대, 가장 비싼 노드 표시, 노드를 고르면 속성(조건 등) 표. SQL Server XML은 DOM 없이 읽는다(`xmlLite.ts`, SEC-60) |
| 쿼리 상세 `/databases/:entityId/queries/:signature` | 문장(복사), 합계 수치, 호출·평균 지연 차트, DB·사용자별 분해, 계획 목록과 계획 트리(`plan=`), 표본(세션) 목록 → 표본 상세, 이 문장을 실행하는 서비스(앱 대시보드와 APM SQL 상세 링크). 형식이 틀린 서명은 요청 없이 찾을 수 없음 |
| 표본 상세 `/databases/:entityId/samples/:sampleId?ts=` | 그 스냅숏의 세션 하나: 상태·대기·경과·사용자·앱·클라이언트·차단한 세션, 문장, 쿼리 상세 링크, 그 쿼리의 계획 트리. 스냅숏에 그 세션이 없으면 "더 이상 없음" |
| 수집 상태·설치 SQL | 인스턴스·항목별 가능·축소·불가와 이유, 축소·불가 항목은 그 항목을 고치는 SQL 단계만 펼침(관리자), 다른 역할은 "관리자에게 요청". 관리자에게 설치 SQL 카드: 호스팅(자체·RDS·Aurora)·버전(보고된 버전에서 시작, `16.4` → `16`) 선택, 단계마다 이유·실행 계정·대상 DB·켜는 항목, 단계별·전체 복사, "비밀번호는 여기서 입력하지 않습니다(`<password>` 자리에 DBA가 넣음)" 안내, 재시작이 필요한 메모 |
| 관리 등록 흐름 | 관리 › 데이터베이스 모니터링 등록 폼에 "데이터베이스 준비" 단계(접힘, 펼치면 폼의 엔진·호스팅 설치 SQL), 상세 서랍의 축소 항목마다 "고치는 SQL 보기" |
| APM 연결 | SQL 통계 목록·상세, 트랜잭션 SQL 탭·스텝 패널은 `dbm-links`로 DB 쿼리 상세 링크를 받는다. 링크가 하나도 없으면 열을 만들지 않고, 서버에 읽기가 없으면 화면이 그대로다. 서비스 화면 → DB 상세는 1단계 관련 패널(C-295) 링크가 탭 화면으로 연다 |

시간 범위는 전역 범위를 쓰고 "지금"(라이브)이면 개요 차트도 10초마다 다시 읽는다. 수집된 문자열(문장·사용자·앱·대기 이벤트·계획 속성·설정 값·데드락 보고서)은 SafeText·CodeBlock으로만 렌더하고 `title` 속성에 넣지 않는다. 표는 DataTable(열 선택·정렬·숫자 오른쪽 정렬), 1366×768에서 가로 스크롤 없음, en·ko, 두 테마, 차트는 키보드 한 정지점(`role=slider`)과 화면 판독기용 숨은 표.

C-323 보강(21 §8 6항, ADR-0011 C-323 DBM-UI 절): 목록의 클러스터 줄(펼치면 멤버)·역할 열, 머리의 역할·클러스터·최신 역할 변경(24시간 안 강조 → 이벤트 탭 `etype=role_change`), 이벤트 탭, 상위 쿼리 태그 묶음(`group`, 키 ≤ 3), 호출 서비스의 APM 요청률·에러율·지연·최근 배포, 샘플 탐색(패싯·보기·필터는 URL, ≤ 24시간), SQL Server 데드락 그래프(SVG 텍스트만 + 같은 내용의 표), 항상 있는 권장 사항 탭(마지막 계산 시각), 알림에서 연 쿼리 화면의 알림 줄, 지표 묶음 6개 초과면 검색 목록.

### 9.23 관리 > 데이터베이스 모니터링 `/admin/integrations` (ADR-0011 C-295 (4), SEC-100)

관리자 전용(`integrations.manage`). 서버 내장 통합 실행기(12 §6.5)가 접속하는 DB를 등록·시험·수정·삭제하고, 실행기의 상태와 JDBC 드라이버를 본다. 화면 문자열은 `integrations` 네임스페이스(en·ko).

| 영역 | 요소 |
|---|---|
| 머리 | 제목 "Database monitoring"·설명(등록된 서버에만 접속), "N of 200" 개수, "Add database" 주 버튼(200개면 비활성 + 상한 안내) |
| 목록 표 | 이름(누르면 상세 서랍), 엔진(+ AWS RDS·Aurora 배지), 주소(`host:port[/SERVICE]` 고정폭, 경고가 있으면 표시), 계정, 암호화(검증 TLS 외에는 경고색: "TLS, not verified"·"Encrypted by the server"·"Not encrypted"), 상태(점 + 정상·경고·실패·알 수 없음 또는 대기·꺼짐·이 서버에서 수집 꺼짐, 실패·경고는 이유 문구), 마지막 확인(상대 시각), 행 동작(수정 / 상세·삭제). 15초마다 새로 고침. 상태: 로딩·빈 목록(시작 안내)·오류(다시 시도). 목록이 실패해도 드라이버 카드는 따로 동작 |
| 드라이버 카드 | 드라이버 폴더 경로와 상태(읽을 수 있음·없음·폴더 아님·읽을 수 없음·다른 사용자가 쓸 수 있음), 업체마다 후보(포함 드라이버 또는 jar 이름, 버전, "Supports servers 19.0+", 크기·SHA-256 앞 12자(전체는 툴팁), orai18n 같은 동반 jar, 사용 대상 수, 쓸 수 없으면 이유), 무시한 파일 목록(이유), "Read again" |
| 등록·수정 서랍 | 엔진, 운영 형태(Aurora는 PostgreSQL·MySQL만), 이름, 호스트(AWS는 인스턴스 엔드포인트; 클러스터·리더 엔드포인트면 경고), 포트(빈칸 = 기본), Oracle 서비스(Oracle) 또는 초기 DB, 모니터링 계정(슈퍼유저·SYSDBA 불필요), 비밀번호(쓰기 전용: 수정 때 "저장됨, 바꿀 때만 입력", 목적지가 바뀌거나 암호화가 약해지면 다시 입력할 때까지 저장 비활성), 암호화(업체별 선택지와 설명, 약하면 경고), CA 번들(PEM 붙여넣기 또는 파일, 1 MiB, 저장된 번들은 개수·가장 이른 만료와 지우기), JDBC 드라이버(자동 = 서버 버전을 지원하는 가장 새 것, 또는 후보 하나), AWS(리전·클러스터 식별자·클러스터/리더 엔드포인트), 수집 항목(1단계 `connection`은 항상 켜짐, 주기 초), 수집 켜기. 서버의 필드 오류는 칸 아래에 |
| 연결 시험 | 입력한 값으로(저장 안 함, 수정 중 비밀번호를 비우면 저장된 비밀번호로 같은 목적지에만) 결과: 상태, 단계(드라이버·접속·서버 버전: 정상·경고·실패·건너뜀), 이유 문구와 힌트, 서버 버전 문자열, 드라이버와 지원 여부, DB 메시지(텍스트), 서버 버전에 없는 설정·거부된 설정, 배치 경고 |
| 상세 서랍 | 상태·연속 실패·다음 시도, 연결 시작, 서버, 드라이버와 지원, 항목마다 상태·이유·힌트·마지막 실행·마지막 성공·걸린 시간·DB 메시지·사실(키·값). Escape로 닫기 |
| 삭제 | 확인 대화상자(영향: 수집 멈춤·암호화 비밀번호 삭제, 수집된 데이터는 보존 기간까지), 이름을 똑같이 입력해야 "Delete" |

이름·호스트·계정·드라이버 파일 이름·인증서 주체·DB 메시지는 수집·운영자 텍스트: SafeText로만(HTML·`title` 속성 없음). 비밀번호는 서랍의 컴포넌트 상태에만 있고 닫으면 버린다(쿼리 캐시·저장소·URL에 없음). 1366×768에서 표 8열이 가로 스크롤 없이 들어간다.

### 9.24 실시간 관제 `/live` (ADR-0011 C-329)

**목적**: 장애를 가장 먼저 알아채는 벽 화면이자 로그인 뒤 첫 화면(`/` → `/live`). 고른 앱들의 "지금 1초"를 한 화면에 모은다: 어느 인스턴스에 실행 중 트랜잭션이 쌓이는지(이퀄라이저), 응답 분포(실시간 XLog), 최근 10분 흐름(1초 선 4개), 자원, 발생 중 알림. 분석은 하지 않고 분석 화면(액티브·XLog·대시보드)으로 넘긴다. 영역은 전체 현황(첫 항목), 화면 id `live`, 권한 `view`, 상단 바의 앱·시간·종류 선택은 쓰지 않음(흐린 비활성).

**URL 키**(`state/liveUrlState.ts`): `apps`(쉼표 목록, 양의 정수 id, 중복 제거, 최대 12개. 형식이 틀리면 키를 버리고 복원 안내, 13개 이상이면 앞 12개), `lines=apps|total`(기본 `apps`), `color=status|app`(실시간 XLog 점 색, 기본 `status`), 전역 키(`env`, `kiosk`). `apps`가 없으면 **볼 수 있는 앱을 최근 TPS 내림차순(같으면 이름·id)으로 최대 12개**, 넘치면 머리에 "12개만 표시" 표시와 앱 선택기. 고른 앱 중 볼 수 없는 id는 빼고 안내한다.

**배치**(12열 격자, `features/live/livePage.css`):

| 크기 | 구성 |
|---|---|
| 1366×768(표준, 페이지 스크롤 없음) | 머리(제목·지연 배지·12개 제한 표시 | 선 모드·앱 선택기) / 상태 띠 / 이퀄라이저 5열 + 실시간 XLog 7열 / 1초 선 4개(4열씩 가로) / 자원 4열 + 발생 중 알림 4열 + 최근 이벤트 4열 |
| 1920×1080 벽(`(min-width:1800px) and (min-height:1000px)`) | 이퀄라이저 4 + XLog 5 + 발생 중 알림 3 / 선 9 + 이벤트 3 / 자원 9 + 이벤트 3. 선 높이 150px(표준 92px), XLog 300px(표준 190px) |

`?kiosk=1`은 같은 내용을 셸 없이(§3.4 목록에 더함). 테마 선호가 "시스템"이면 이 화면을 여는 동안 어둡게(C-324 (8) 벽 화면 규칙을 일반 모드로 넓힘), 사용자가 고른 밝음·어두움은 그대로. 다른 화면으로 가면 원래 테마로 돌아간다.

**데이터**:
- **채움**: `GET /api/v1/live/pulse?app=..&seconds=600` 한 번(앱 선택이 바뀔 때마다). 응답 창(1초)은 zod로 검사하고 틀린 창은 통째로 버린다. `meta.since`(서버 재기동 뒤 첫 창)는 링 앞쪽이 빈 이유다.
- **푸시**: WS 토픽 `pulse`(params `{apps}`, 1초). 같은 초는 새 것이 이긴다. 재연결(resync)이면 REST를 다시 읽는다. 구독 거부(`forbidden`)는 안내 줄.
- **보충**: 푸시가 30초 넘게 없으면 10초마다 `seconds=60`으로 REST를 읽어 채운다(푸시가 돌아오면 멈춤).
- **링**: 앱 묶음 하나에 600초(10분). 빠진 초는 0이 아니라 **틈**(선이 끊긴다). 선의 오른쪽 끝은 브라우저 시계로 계속 나아가 지연이 눈에 보인다. 마지막 창이 10초보다 오래되면 머리에 "N초 지연" 배지.
- **값**: TPS = `tps`(없으면 `count`), 평균 응답 = `avg_ms`(그 초 건수 0이면 틈), 에러 = `error_count`, 액티브 = `active`(**null이면 모름**: 최근 15초 실행 중 값이 없음, 0과 구분해 틈·"-"). 합계 모드는 고른 앱의 합, 평균은 건수 가중 평균.
- **이퀄라이저**: 최신 창의 인스턴스마다 막대(앱별 묶음, 앱 색 띠). 높이는 `active`, 구간은 `active_elapsed_ms`(내림차순 ≤ 200)를 **뷰어의 경과 임계**(액티브 화면과 같은 `localStorage` 값, 없으면 1/3/8초)로 4색 쌓기. 목록에 없는 실행 중(목록보다 짧은 것)은 첫 구간. `active_truncated`이고 가장 짧은 목록 값이 첫 임계 이상이면 나눔이 추정이라 숫자 뒤 `~`. 막대 위 건수, 30초 평균선(창에 그 인스턴스가 있는 초만), `active_at`이 15초보다 오래면 흐리게(5초 스냅샷만 보내는 옛 에이전트), 인스턴스 상태가 UP 아니면 모양으로도 표시. 눈금은 가장 큰 막대·평균 이상 5 단위(최소 5).
- **드로어**: 막대를 누르면 그 인스턴스의 실행 중 목록(`GET /apps/:appId/active`, `useActiveSnapshot`, 인스턴스로 거름, 경과 내림차순), 행 동작(스택·프로파일 등 기존 액티브 상세·명령 재사용), 구간 범례, 기준 시각, "액티브 화면에서 열기"(인스턴스 필터를 실은 `/apps/:appId/active`). `role="dialog"`·`aria-modal`, Esc(맨 위 대화상자만)·닫기 단추, Tab 가둠, 닫으면 누른 막대로 포커스.
- **실시간 XLog**: C-331 레인의 여러 앱 패널(`features/xlog/live/LiveXLogPanel`, 앱마다 `xlog` 구독 ≤ 12). `color=app`이면 앱 색, 드래그하면 그 범위에 점이 가장 많은 앱의 XLog 분석 화면으로(실시간 끔, 같은 창).
- **1초 선 4개**: TPS·평균 응답·에러·액티브(uPlot, `syncKey` 공유 십자선, 앱별이면 앱 색 8개 + 9번째부터 점선, 합계면 지표 색, 합계 모드는 제목 옆 최신값).
- **자원**: 앱별 CPU(비율 막대)·힙·GC 정지(`counter` 토픽, 5초). WS 구독 예산(연결당 20 = pulse 1 + 알림 1 + xlog ≤ 12 + 드로어 active 1 + counter ≤ 5) 때문에 처음 5개 앱만, 나머지는 "N개 더" 안내. 인스턴스별 자원은 인스턴스 상세로.
- **상태 띠**: 앱마다 최악 인스턴스 상태 순(DOWN·STALE·WARN·BUSY·UP), 같은 상태면 발생 중 알림 수, 그다음 고른 순서. 인스턴스 칩 최대 16개 + "+N", 앱 이름은 대시보드 링크(전역 키 유지), 최신 TPS.
- **이벤트**: 발생 중 알림 패널(`FiringPanel`)과 최근 이벤트(고른 앱만). 알림 소리·데스크톱 알림(C-313)은 셸 설정 그대로.
- 앱·인스턴스 이름은 전체 현황·인스턴스 목록의 이름(수집 문자열, SafeText·`InstanceName`, `title` 없음). 펄스에는 id만 온다.

**상태**: 전체 현황 읽는 중(뼈대), 실패(ErrorState + 다시 시도), 볼 수 있는 앱 없음(카드: 관리자에게는 "애플리케이션 등록" 단추 → `/admin/apps`, 그 밖에는 관리자에게 요청하라는 안내), 고른 앱 없음(카드 + 기본 선택으로 돌아가기), 앱은 있으나 연결된 에이전트 없음(인스턴스 0이고 막대 없음: 관리자에게 "에이전트 설치" → 앱 관리, 그 밖에는 안내), 펄스 읽는 중(선 자리 뼈대), 지연(배지), 구독 거부·오류(안내 줄).

**접근성**: 영역마다 `h2` 카드 제목, 이퀄라이저는 앱마다 이름을 머리로 한 목록(`aria-labelledby`), 막대 단추의 낭독 문구는 "인스턴스 · N개 실행 중: 구간별 수; 30초 평균 M"(+ UP이 아니면 상태), 색만으로 구분하지 않는다(구간 범례·상태 모양·점선). `prefers-reduced-motion`이면 전환 없음.

**확인 목록**: (1) `/` → `/live`, 1366×768에서 페이지 스크롤 없음, 1920×1080 벽 배치. (2) 기본 선택 = TPS 상위 12, REST 채움·구독의 앱 = 상태 띠의 앱. (3) 빠진 초는 틈, 10초 넘으면 지연 배지. (4) 막대 구간 = 경과 목록 + 뷰어 임계, 잘린 목록은 `~`, `active` null은 "-". (5) 앱별·합계 전환과 `apps`·`lines`·`color`는 URL. (6) 막대 → 드로어 → Esc → 포커스 복귀. (7) 시스템 테마면 어둡게, 고른 테마 우선. (8) 빈 상태 카드의 다음 행동. (9) 수집 이름은 텍스트(XSS 순회에 `/live`). 시험: T-UI-550~569, T-E2E-live-1~8(docs/18 부록 A.43).

### 9.25 AWS CloudWatch 깊이: 계정 양식·EC2 호스트 차트·AWS 리소스 `/aws/resources` (ADR-0011 C-347, `docs/27` 3.1.8 10)

**목적**: 그룹사가 CloudWatch API로 EC2 지표를 읽어 Datadog에 넣던 일을 Argos가 대신한다. 운영자는 문서를 읽지 않고 관리 화면에서 수집을 설정하고, 결과를 호스트 화면과 "AWS 리소스" 화면에서 본다.

**AWS 계정 양식**(관리 > 통합 > AWS 계정, 서랍. `features/admin/integrations/AwsDepthSections.tsx`): 기본 칸(이름·인증·리전·서비스·태그 필터·주기·비용 상한) 아래에 절(`fieldset`) 일곱 개.
- **교차 계정 역할**: 역할 ARN, 외부 ID(복사 단추, 새 연결은 비우면 저장할 때 서버가 만든다는 자리 표시자, 저장된 연결은 "다시 만들기" → 확인 대화 상자(역할 신뢰 정책을 바꿀 때까지 읽기가 멈춘다는 영향, 저장 안 한 다른 편집은 양식에 남는다는 경고) → 저장된 값 그대로 `regenerate_external_id: true` PUT, 응답의 새 ID를 칸에). 접힌 `<details>`에 CloudFormation 템플릿(설치 안내 16장과 같은 YAML)과 배포 명령(입력한 외부 ID, 서버가 거부할 ID는 넣지 않고 `<external ID>`), 설치 안내 위치 문장(외부 링크 없음).
- **수집**: 기간 auto/60/300(각 설명: auto = 상세 모니터링 인스턴스 60초, 60은 상세 모니터링 필요, 300은 기본), 정착 시간 1~15분(기본 3, 설명), CloudWatch 주기에 따른 폴 비용 문장(주기 절반 = 비용 두 배).
- **CloudWatch 에이전트**(EC2 서비스일 때): 네임스페이스(기본 CWAgent, 비우면 끔), 켜짐·꺼짐 문장, `InstanceId` 차원 필요 설명.
- **추가 지표**: 미리 설정 선택(`GET /admin/aws-accounts/presets`, ALB·NLB·NAT·EBS·SQS·Lambda) + 더하기(지표마다 항목, 저장 이름이 겹치거나 50개를 넘는 것은 빼고 몇 개 뺐는지), 빈 항목 더하기, "n of 50" 계수, 표 편집기(네임스페이스·지표·통계(datalist, pNN)·차원 `Name=value`/`Name=*` 줄·자원 차원·초당(Sum만)·기간 60/300·이름(자리 표시자 = 파생 저장 이름 `aws_cw_<ns>_<metric>`)·항목별 찾은/읽은 시리즈·삭제). 1366 서랍(640px)에서는 표가 가로로 스크롤된다. 표 아래 마지막 폴의 추가·에이전트 시리즈 수·폴당 지표·월 비용, 비용 상한에서는 추가 지표부터 줄인다는 문장.
- **태그**(EC2): 가져오기 켜기/끄기, 제외 glob(줄마다, 끄면 비활성).
- **팀**: 체크박스(팀 이름은 SafeText), 최대 20.
- **엔드포인트(고급)**: 행마다 서비스(monitoring·ec2·sts·kafka)·리전(모든 리전 또는 연결의 리전)·URL, 서버 규칙 문장(https, 그 서비스의 AWS 이름(VPC 인터페이스·FIPS·중국 포함), 포트 443, 경로 없음).

검사는 서버 규칙(`AwsRules`·`AwsExtraMetrics`)과 같은 것을 브라우저가 먼저 한다(`depthProblems`, 서버 필드 이름 `extra_metrics[i].stat`·`endpoints[i].url` 등으로). 저장·시험을 누른 뒤부터 칸 아래 문장, 틀리면 요청 0. 서버 400 `invalid_request` 상세는 같은 칸 아래에(깊이 칸의 코드는 코드별 문장, 그 밖은 공용 문장). 422는 비용 상한만.

**계정 상태 서랍**(상태 칸 단추): 항목(ec2·msk·cloudwatch·cwagent·extra_metrics)마다 상태·사유(`cwagent_no_instance_id`, `extra_metrics_capped`, `aws_cost_limit`는 계정에서 "월 비용 상한" 문장)·IAM 권한·힌트·상세·**마지막 성공**(`last_ok_at`, 없으면 "아직 성공 없음")·확인 시각, 리전별 발견 수(인스턴스·MSK·에이전트 시리즈·추가 시리즈·폴당 지표), 추가 항목별 찾은/읽은 수(상한이면 경고 색).

**EC2 호스트의 CloudWatch 차트**(`features/hosts/CloudWatchCharts.tsx`, 호스트 화면): 호스트 태그 `host` 필터, 묶음마다 요청 하나(10개 이하). 묶음: CPU·상태 검사·네트워크 바이트·패킷 / EBS 작업·바이트·IO·바이트 잔량 / CPU 크레딧(t 계열이거나 유형 모름일 때, 점 있는 차트만) / CloudWatch 에이전트 메모리·스왑·경로별 디스크 사용률·경로별 남은 inode(점 있는 차트만, 없으면 에이전트 설치 안내 문장). 출처 문장 "Source: CloudWatch (period 60 s, delayed by a few minutes)"(인스턴스의 `period_seconds`, 모르면 60 또는 300). 호스트 에이전트 없는 EC2는 이 절이 주 차트, 호스트 에이전트가 있으면 에이전트 차트가 먼저이고 CloudWatch 절은 아래에 닫힌 채(보조 제목·비교용 설명, 열기 전에는 요청 0, `aria-expanded`).

**AWS 리소스 목록** `/aws/resources`(`features/aws/AwsResourcesPage.tsx`): 추가 지표가 읽는 리소스(로드 밸런서·NAT 게이트웨이·큐·함수 등, 자원 차원 값마다 하나)와 연결·리전마다의 수집 엔터티. `GET /api/v1/aws/resources`(최대 500, 잘리면 안내), 1분 갱신. 열: 이름(상세 링크, 수집 엔터티는 "계정·리전의 수집" 표시)·네임스페이스·자원 차원(식별 키 `aws:<계정>:<리전>:<ns>:<차원>=<값>`에서)·AWS 계정·리전·태그(3개 + "+N")·상태(열린 알림 N건 / 1시간 안 보임 / 정상)·마지막 확인. 열린 알림 먼저, 그다음 이름. URL 키: `q`(서버 검색: 이름·식별 키·태그 값, 300ms 지연), `namespace`·`account`(목록 안에서 좁힘). 상단 바의 환경·시간·종류는 쓰지 않음. 관리자에게 "AWS account settings"(통합 > AWS 탭). 빈 상태: 추가 지표(예: 로드 밸런서 미리 설정)를 넣으라는 문장과 관리자 단추, 뷰어에게는 관리자가 한다는 문장.

**AWS 리소스 하나** `/aws/resources/:entityId`(`AwsResourcePage.tsx`): 뒤로, 제목(이름)과 상태 배지, 사실(네임스페이스·자원 차원·계정(관리자는 계정 설정 링크)·리전·식별 키·마지막 확인), 태그, 열린 알림(심각도·규칙 이름 → 알림 딥 링크·그룹·값·시각), 지표 차트(`GET /aws/resources/{id}`의 최근 3시간 시리즈 이름마다 차트 하나, 엔터티 태그 `aws_resource` = 이름 필터, 같은 이름 시리즈끼리 다른 라벨(4개까지)로 `group_by`, 요청마다 10개, 40개 상한과 안내, 출처 문장), 최신 값 표(지표·라벨·값·시각). 404는 "찾을 수 없음"(볼 수 없는 것과 같음).

수집 문자열(리소스 이름·네임스페이스·차원·태그·라벨·알림 그룹·외부 ID·제외 glob·팀 이름)은 SafeText 또는 입력 값으로만(`argos/untrusted-text`), 외부 링크·외부 호출 없음. 메뉴 아이콘 `aws-resources`(구름). 시험: T-UI-740~759(docs/18 부록 A.58), 경로 목록·XSS 순회(`e2e/specs/routes.ts`·`e2e/fixtures/xssSeed.ts`).

## 10. 실시간 클라이언트

```ts
// realtime/WsManager.ts
class WsManager {
  connect(): void;                                  // wss://<host>/ws, 쿠키 세션. Origin은 브라우저가 붙임
  subscribe(topic: Topic, params: Record<string,string>, onData: (frame) => void): Unsubscribe;
  // 내부: 토픽+params 키로 참조 카운트. 첫 구독 시 sub 프레임, 마지막 해제 시 unsub 프레임
  // 재접속: 1s → 2 → 4 … 30s 상한, 지터 ±20%. 복구 시 활성 구독 전부 재전송 + 각 토픽 onResync(lastTs) 호출(REST 보충)
  // visibilitychange: hidden 30초 후 전체 unsub(연결 유지), visible 시 재구독 + 보충
  // close 4401 또는 서버 → 클라이언트 reauth 프레임(세션 만료·폐기, C-167 (2)): 재접속하지 않고 authStore.expire()
  //   → 현재 URL을 보존한 채 /login 복귀(상황판은 안내 화면)
  // ping/pong 30초, 10초 내 pong 없으면 끊고 재접속
}
type Topic = 'xlog' | 'counter' | 'active' | 'alert' | 'overview' | 'admin';   // 14 §5.3
```

연결 상태 스토어: `{ status: 'connecting'|'open'|'closed', lastMessageAt }`. 실시간 화면은 `lastMessageAt`가 10초 넘으면 "갱신 중단 N초" 배지, 30초 넘으면 폴링 보충 시작. 프레임·토픽·종료 코드의 정본은 14 §5다(`subscribe`·`unsubscribe`·`ping` / `ack`·`push`·`error`·`pong`·`notice`·`reauth`, C-167 (1)). UI는 서버 프레임을 zod로 검증한다(검증 실패 프레임은 버리고 카운트).

토픽 병합 규칙: `xlog` → XLogBuffer append(중복 tx_id 제거). `counter` → 대시보드 쿼리 캐시에 최신 버킷 append(분 경계 재조회는 D-03의 "최근 5분 재조회" 규칙으로 60초마다). `active` → 스냅샷 교체. `overview` → 앱 요약 병합. `alert` → 발생 중 목록·배지. `admin` → 설정 적용 결과 표 갱신(admin 전용 토픽).

## 11. 인증·보안 구현

| 항목 | 구현 |
|---|---|
| 세션 | 쿠키(`argos_at`, `argos_rt`, httpOnly). UI는 토큰을 읽지도 저장하지도 않는다. `localStorage`·`sessionStorage`에 토큰·사용자 식별 정보 금지(린트: `argos/no-token-storage` — `localStorage.setItem` 호출 시 키 허용 목록 검사) |
| CSRF | 서버가 비-httpOnly 쿠키 `argos_csrf`를 내려주면 API 래퍼가 상태 변경 요청에 `X-Argos-CSRF: <값>` 헤더를 붙인다(더블 서브밋). 생성 클라이언트의 `fetch` 미들웨어 한 곳에서 처리 |
| 401 | API 래퍼가 401을 받으면 1회 `/auth/refresh` 시도(서버가 쿠키로 처리) → 실패 시 `authStore.expire()` → `/login?next=`. 동시 요청은 refresh 프라미스 공유 |
| 403 | ErrorState "권한이 없습니다" + 요청 id. 메뉴·버튼은 `useCan(permission)`으로 미리 숨기지만 서버가 최종 집행 |
| 권한 모델 | `/auth/me` 응답 `{ user, role, permissions: string[], app_access: { scope, apps, groups } }`. 권한 키 예: `commands.thread-dump`, `commands.env-dump`, `config.push`, `tokens.manage`, `pii.view`, `audit.read`, `privacy.delete`, `channels.edit-url`, `kill-switch`. 앱 범위가 `all`이어야 하는 키(C-276): `alerts.routing.view`(라우팅 화면, 메뉴·URL 모두), `reports.all-apps`(리포트의 "모든 애플리케이션" 선택지·필터), `alerts.rules.server`(규칙 편집기의 "서버" 대상). `listed` 사용자의 목록·선택기·전체 현황은 서버가 이미 거른다. 계정 메뉴는 "애플리케이션: 전체" 또는 "애플리케이션: N개 지정"을 보인다. 볼 수 있는 앱이 하나도 없으면 전체 현황이 "아직 배정된 애플리케이션이 없습니다. 관리자에게 요청하세요" 빈 상태를 보인다. 사용자 정의 대시보드 위젯의 데이터가 404면(볼 수 없는 앱) 위젯은 "접근 권한 없음" |
| XSS | SafeText/SafeLink만으로 수집 데이터 렌더. ESLint `react/no-danger: error`, `no-restricted-syntax`로 `innerHTML`·`eval`·`new Function`·`document.write` 금지. 예외는 파일 allowlist(`eslint-allow.json`) + 사유 주석 |
| XSS 시드 E2E | 데모 시드(18 문서)에 심은 페이로드가 모든 화면에서 텍스트로 보이는지: Playwright 전역 훅이 각 페이지 로드 후 `window.__xss === undefined`와 `dialog` 이벤트 0을 단언 |
| CSP | 서버가 `index.html`에 요청별 nonce를 주입(`<script nonce>`·`<meta property="csp-nonce">`). AntD `ConfigProvider csp={{ nonce }}`로 CSS-in-JS 스타일 태그에 nonce 부여 → `style-src 'self' 'nonce-…'` 가능 목표. uPlot CSS는 번들 CSS 파일. `securitypolicyviolation` 이벤트를 전역에서 잡아 서버 report 엔드포인트와 콘솔에 기록(E2E는 0건 단언) |
| 외부 리소스 | 아이콘·스크립트 전부 번들. 폰트는 번들하지 않고 설치된 글꼴만 부르는 스택(§13.2, C-169 (1)). 빌드 후 `index.html`·CSS·JS에 `http(s)://` 참조가 없음을 19 문서 CI가 검사 |
| 딥링크 검증 | 4.2 zod 스키마, 길이 상한, 실패 시 기본값 + 안내 |
| CSV | 서버 내보내기 API만 사용(감사·수식 방지는 서버). UI는 다운로드 링크 처리 |
| 민감 표시 | 바인드 파라미터 `full`은 `pii.view` 권한 + 열람 시 서버가 감사 기록. UI는 "열람 기록됨" 안내 배지 |

## 12. i18n

| 항목 | 규칙 |
|---|---|
| 라이브러리 | i18next + react-i18next. 네임스페이스 = feature(`overview`, `dashboard`, `xlog`, `tx`, `trace`, `active`, `stats`, `instance`, `alerts`, `admin`, `auth`, `common`) |
| 키 규약 | `<ns>:<area>.<element>.<variant>` 소문자·점. 예 `xlog:summary.title`, `common:status.up`, `alerts:rule.field.minSamples.help` |
| 원본·번역 | `locales/en/*.json`이 원본(코드 리뷰 대상). `locales/ko/*.json`은 번역. 누락 키는 en 폴백 + 개발 모드 콘솔 경고. CI가 en·ko 키 집합 diff를 검사(누락 허용 0, 릴리스 전) |
| 용어표 | 01 문서 부록 B를 `locales/ko/common.json`의 `term.*`에 반영하고, 다른 네임스페이스는 `$t(common:term.xlog)` 참조로 재사용 |
| 하드코딩 금지 | `eslint-plugin-i18next/no-literal-string`(JSX 텍스트·`title`·`placeholder`·`aria-label`). 허용: 숫자·단위 기호·ID·코드 |
| 포맷 | `Intl.NumberFormat`(천 단위, 바이트는 자체 `formatBytes`), `Intl.DateTimeFormat`(브라우저 시간대, 초 단위), 기간 `formatDuration`(ms → "1.2s", "3m 12s"), 상대 시각("2h전"). 복수형은 i18next plural |
| 언어 선택 | 브라우저 언어가 `ko*`면 ko, 아니면 en(O-A05). 계정 메뉴에서 변경 → localStorage |
| 시간대 | 표시는 브라우저. 절대 시각 툴팁에 UTC 오프셋. 알림 메시지의 시간대는 서버 설정(UI 범위 밖) |

## 13. 디자인 토큰·레이아웃·접근성

```css
/* styles/tokens.css (AntD theme token과 antd-theme.ts에서 동기화). 값은 시각 언어 v2(§13.2, ADR-0011 C-324) */
:root {
  --color-bg: #ffffff; --color-surface: #f6f8fb; --color-border: #e1e6ee; --color-text: #18212f; --color-text-muted: #586377;
  --color-canvas: #edf0f5;          /* 페이지 바탕: 흰 카드가 떠 보이는 옅은 청회색 */
  --color-border-strong: #848ea0;   /* 컨트롤 경계: --color-bg·--color-surface 대비 3:1 이상(WCAG 1.4.11, C-192 (2)) */
  --color-primary: #2b67ee; --color-ink: #121d33;   /* 브랜드 파랑, 크롬(브랜드 블록·좌측 메뉴)은 남색 잉크 */
  --status-up: #1f9d55; --status-stale: #b98400; --status-down: #d92d20; --status-warn: #e8620c; --status-busy: #8146c7;
  --point-normal: #3b82f6; --point-slow: #f59e0b; --point-error: #dc2626;
  --sev-warn: #d97706; --sev-critical: #d92d20;
  --series-1..8: #2b67ee #e8620c #13a05f #7a4be8 #0e9aa7 #db2f78 #c17d06 #5f6d84;   /* 흰 바탕 3:1 이상, 서로 다른 색상각 */
  --step-sql: #2b67ee; --step-dbc: #0ea5e9; --step-http: #7c3aed; --step-method: #64748b; --step-async: #0d9488; --step-error: #dc2626;
  --space-1: 4px; --space-2: 8px; --space-3: 12px; --space-4: 16px; --space-6: 24px;
  --font-sans: 'Pretendard Variable', Pretendard, -apple-system, BlinkMacSystemFont, 'Segoe UI', 'Apple SD Gothic Neo', 'Noto Sans KR',
               'Noto Sans CJK KR', 'Malgun Gothic', Roboto, system-ui, sans-serif;   /* 설치된 글꼴만, 한글 우선(§13.2), 폰트 번들 없음(C-169 (1)) */
  --font-mono: ui-monospace, SFMono-Regular, Menlo, Consolas, 'D2Coding', 'Liberation Mono', monospace;
  --tracking-body: -0.01em; --tracking-title: -0.02em;   /* :lang(ko)에서만, 고정폭 글자는 0 */
  --fs-xs: 12px; --fs-sm: 13px; --fs-md: 14px; --fs-lg: 16px; --fs-xl: 20px; --fs-title: 15px; --fs-kpi: 26px; --fs-display: 36px;   /* 12px 미만 금지(C-283 (3)) */
  --lh-xs: 18px; --lh-sm: 20px; --lh-md: 22px; --lh-title: 22px; --lh-lg: 24px; --lh-tight: 1.25; --lh-table: 1.45; --lh-body: 1.5; --lh-prose: 1.6;   /* 한글 본문은 :lang(ko)에서 1.6 */
  --radius: 6px; --radius-card: 8px; --panel-head-h: 44px; --panel-pad-x: 16px;   /* 패널 머리 띠(§13.2) */
  --control-h: 32px; --control-h-dense: 22px; --row-h: 32px; --row-h-dense: 24px; --row-h-compact: 20px;   /* 기본 넉넉하게, compact는 전체 현황 표만(C-283 (4)) */
}
/* 테마(ADR-0010 C-271): 밝게·어둡게·시스템 따름. 어두운 값은 @media (prefers-color-scheme: dark)의 :root:not([data-theme='light'])와
   :root[data-theme='dark']에서 같은 토큰을 다시 정의한다(styles/tokens.css·tokens.ts, 대비 시험은 두 테마 모두). 선택은 localStorage argos.ui.theme.
   v2의 어두운 테마는 관제실 남색: 바탕 #0a101c, 카드 #111a29, 경계 #233049, 글자 #e4e9f2, 보조 #99a5ba, 계열은 밝은 같은 색상(#5b95ff …).
   벽 화면(키오스크·TV)은 선택이 "시스템"이면 어둡게(§13.2 "관제 표현") */
```

### 13.1 시각 규칙 (ADR-0010 C-262)

관리자·임원이 보는 화면이라는 전제로, 기능보다 **일관된 디테일**을 먼저 맞춘다. 새 화면과 고치는 화면은 아래를 모두 지킨다(위반은 리뷰에서 결함으로 센다).

| 항목 | 규칙 |
|---|---|
| 색의 역할 | 크롬(브랜드 블록·좌측 메뉴)은 `--color-ink*`, 페이지 바탕은 `--color-canvas`, 데이터를 담는 블록은 흰 카드(`--color-bg`). 색은 **신호에만** 쓴다: 상태(`--status-*`), 심각도(`--sev-*`), 증감(`--delta-*`), XLog 점(`--point-*`), 단계 유형(`--step-*`). 장식용 그라데이션·색 띠·이모지 금지(예외: 선이 1~2개인 시계열 차트·KPI 추이의 선 아래 옅은 세로 채움은 양(量)을 읽히게 하는 데이터 표현으로 허용, §13.2 "차트") |
| 카드 | `border: 1px solid var(--color-border)`, `border-radius: var(--radius-card)`(8px), `box-shadow: var(--shadow-card)`, 안쪽 여백 12~16px. 카드 안의 표 프레임은 그림자 없음. 카드 제목 15px 700(`--fs-title`), 보조 설명은 13px `--color-text-muted` 한 줄. 제목이 있는 카드·대시보드 패널·위젯은 **패널 머리 띠**(높이 `--panel-head-h` 44px, 촘촘한 카드·위젯 40px, 아래 1px 헤어라인)를 둔다(§13.2) |
| 상태 강조 | 상태 색조 토큰 `--status-{up,warn,stale,down}-{bg,border}`(두 테마)를 쓴다. 바탕을 옅은 색조로 칠하는 것은 장애(심각)뿐이고, 경고·응답 없음은 흰 바탕에 상태 테두리와 상태 알약(● 라벨)만 둔다(C-271). 왼쪽·위쪽 굵은 색 띠는 쓰지 않는다 |
| 글자 위계 | (ADR-0010 C-283 (3)) 화면 제목 20px 700(`h1`, 셸 공통, v2에서 22→20px), 섹션·카드 제목 15px 700, 본문·표 본문 14px, 보조 13px, 라벨·배지·표 머리·차트 축 12px(표 머리는 12px 600 muted라 본문을 키워도 열 너비가 그대로). **어떤 글자도 12px 미만 금지**(캔버스 글자 포함, `styles/tokens.ts` `canvasFont`, `tokens.test.ts`가 스타일시트 전수 검사). 크기는 토큰만(`--fs-*`), 줄 높이는 한 줄 상자는 px 토큰(`--lh-*`), 줄바꿈 글은 비율(본문 1.5, 한글 1.6, 표 1.45 이상). 숫자는 `font-variant-numeric: tabular-nums`. 핵심 수치(KPI)는 26px 700(v2에서 24→26px), 대형 단일 수치 위젯은 36px 700(`--fs-display`). 한국어에서는 본문 자간 -0.01em, 제목·핵심 수치 -0.02em(고정폭 글자는 0). 영문 라벨도 대문자 변환 금지 |
| 숫자·단위 | 값과 단위 사이 공백 없음(`166ms`, `48.6/s`, `7.0%`, `954MiB`; KPI·타일처럼 단위를 작게 그리는 곳도 간격 1px 이하, 감사 X-05), 단위는 모든 언어에서 라틴 문자(`50s`, `min`), 천 단위 구분, 표의 소수 자릿수는 열마다 고정(크기에 따라 유효 숫자 3자리: `7.00/s`, `45.3/s`, `1,234/s`), 증감은 **표시 정밀도로 반올림한 뒤** 화살표+부호+색(0으로 반올림되면 중립·화살표 없음, 10배 이상은 `×12`, 두 기간 중 하나라도 30건 미만이면 회색 "표본 적음"), 비율의 차이는 %p(`pp`), 값 없음은 `—`(0과 구분). 시각은 표에서 `2026-12-03 07:57:47`(24시간제, 시간대는 열 머리 `UTC+9`, X-06), 같은 날 범위의 목록은 `Dec 3 10:31:43`/`12월 3일 10:31:43`, 차트 시간축은 24시간제 `16:50`(1분 미만 간격은 초까지, 날짜가 바뀌는 눈금 아래 날짜) |
| 차트 | 같은 지표는 화면 사이에서 같은 색(`charts/metricColors.ts`: TPS·건수·평균 `--series-1`, p95 `--series-5`(청록), p99 `--series-4`(보라), 에러·에러율 `--status-down`, C-271 (5)). 격자는 `--chart-grid` 가로선만, 값 축 최댓값은 다음 눈금으로 올림, 0 눈금은 단위 없는 `0`, 축 하나에 단위 하나, 축 글자 12px muted(C-283 (3)). 막대는 선보다 먼저·반투명. 선이 1~2개인 차트는 선 아래 옅은 세로 채움(위 16% → 0), 영역 계열은 28% → 6%, 점선(한도·기준선)은 채우지 않음(§13.2). 응답 시간 차트의 p99는 기본 숨김(범례로 켬). 범위 끝이 지금이면 아직 채워지는 마지막 버킷은 점선. 이벤트 표시는 모든 차트에 두되 TPS·응답 시간·에러 차트만 기호·범례가 있는 full, 나머지는 조용한 눈금(alert= 딥링크 강조는 전부). 기준선은 회색 점선. 범례는 차트 아래 한 줄. 한 축에 크기가 20배 넘게 다른 계열을 섞지 않는다: 다른 양은 패널을 나누고(Tomcat 스레드·연결), 한도(최대·전체·풀 크기)는 그것이 묶는 값의 최댓값 20배 이하일 때만 점선으로 그리고 넘으면 범례·툴팁 글자(`최대 8,192`)로, 선이 겹치기 쉬운 패널(커넥션 풀·Tomcat·FD)은 범례에 현재값, 카운터 증가량은 버킷 길이로 나눈 초당 값(네트워크 `B/s`)으로 그린다(C-277 (3)) |
| 간격 | 4의 배수만(4·8·12·16·24). 카드 사이 12px, 화면 블록 사이 12~16px, 툴바 컨트롤 사이 8px |
| 표 밀도 | (C-283 (4)) 기본 넉넉하게: 표 행 32px(`--row-h`), 촘촘한 표 24px(`density="dense"`), 20px(`density="compact"`)는 1366×768에 앱 30개를 스크롤 없이 보여야 하는 전체 현황 표(T-E2E-090)만. 뷰어 선호 밀도(`argos.ui.density`)는 두지 않았다(기본값으로 맞음). 표 머리 36px·12px 600, 숫자 열 오른쪽 정렬·tabular-nums, 잘린 값은 TruncationPeek로 전체 보기·복사 |
| 컨트롤 | 높이 32px(표 안 22px), 반경 6px, 경계 `--color-border-strong`, 포커스 링 3px `--color-selected`. 같은 성격의 선택은 세그먼트 컨트롤(흰 알약 + 그림자)로. 주 버튼은 화면당 1개 |
| 빈·로딩·오류 | 빈 상태는 아이콘 + 사실 한 줄 + 다음 행동 한 줄 + 버튼(05 §2.0). 로딩은 카드 모양 그대로의 스켈레톤(회색 막대, 1.2초 은은한 펄스, `prefers-reduced-motion`이면 정지). "로딩 중…" 글자만 두지 않는다 |
| 움직임 | 사용자 동작에 대한 반응만(펼침·선택·저장 확인 150~200ms). 페이지 진입 애니메이션·호버 들썩임 금지 |
| 아이콘 | 번들 아이콘 세트(NavIcon·Ant Design 아이콘) 16px 선 아이콘, 장식은 `aria-hidden` |
| 문구 | 사용자 말로(“웹훅 설정” 대신 “알림 받을 곳”), 능동형, 버튼은 결과를 말함(“저장”, “규칙 만들기”), 오류는 무엇이 왜 안 됐고 어떻게 고치는지 |
| 검수 | 화면마다 1366×768과 1920×1080 캡처로 검수: 잘린 글자·겹침·정렬 어긋남·가로 스크롤·색 규칙 위반 0. 서버 없이 예시 데이터로 전 화면을 캡처·측정하는 개발 전용 도구는 `ui/e2e/design-review/`(`corepack pnpm design-review`, 락 아래, C-283 (2)), 감사 목록은 `docs/design/readability-audit.md` |

### 13.2 시각 언어 v2 (ADR-0011 C-324)

사용자 의견(2026-12-10): 대시보드의 구성과 색감이 JENNIFER에 비해 한국 사용자 기준으로 심미성이 떨어진다. JENNIFER·WhaTap·Datadog 공개 자료(제품 소개·문서의 화면)를 참고해 **Argos 고유의 시각 언어**로 보완한다. 아이콘·그림·문구·고유 배색은 가져오지 않는다. §13.1의 규칙은 그대로이고, 아래가 그 위에 더하거나 바꾼다.

**진단(화면별)**

| 화면 | 진단 | v2 조치 |
|---|---|---|
| 셸 | 남색 잉크 메뉴는 국내 APM 관행과 맞다. 다만 바탕(#f4f5f7 계열 회색)과 흰 카드의 차이가 작아 화면이 평평했고, 한국어 Windows에서 `system-ui`가 맑은 고딕으로 풀려 라틴·숫자가 고르지 않았다 | 바탕을 옅은 청회색 `--color-canvas`로, 글꼴은 한글 우선 스택(아래), 화면 제목 20px |
| 전체 현황 | 타일·표 구성은 JENNIFER 전체 현황과 같은 정보량을 갖췄다. 제목 아래 두 줄 설명이 첫 카드를 밀어 내렸다 | 설명을 제목 줄의 한 줄(말줄임, 전체는 툴팁)로, KPI 수치 26px |
| 앱 대시보드 | KPI 줄·XLog·액티브·9개 차트의 순서는 좋다. 그러나 패널 제목이 머리 띠 없이 본문 위에 떠 있고, 카드 사이에 맨 글자 줄(SLO 줄)이 끼어 "패널로 꽉 짜인" JENNIFER 대시보드보다 느슨해 보였다. 시계열은 1.5px 선만이라 양이 잘 읽히지 않았고 계열 색(Tailwind 700 계열)이 탁했다 | 모든 패널에 머리 띠, SLO 줄은 얇은 띠 패널, 선 1~2개 차트와 KPI 추이에 옅은 세로 채움, 계열 8색을 밝은 600 계열로 |
| 사용자 대시보드·TV | 위젯 머리(24px)가 카드 머리(32px)와 달랐다. TV 화면이 밝은 테마에서 흰 바탕(`--color-page`) 위 흰 카드라 경계가 사라졌고, 관제실 벽 화면인데도 밝은 테마로 열렸다 | 위젯 머리 40px 띠, TV·키오스크 바탕은 `--color-canvas`, 선택이 "시스템"이면 벽 화면은 어두운 테마, TV 시계·제목 20px |
| 토폴로지·설비 | 노드·랙 색은 상태 토큰을 따르므로 팔레트 교체로 함께 맑아진다. 구성은 유지 | 토큰만 |
| XLog·트랜잭션·트레이스 | XLog 점 색(`--point-*`)과 단계 색은 사용자 습관(JENNIFER X-View와 같은 정상·지연·에러 3색 의미)이 있어 바꾸지 않는다. 패널 머리·글꼴로 정돈 | 토큰·카드 머리 |
| 액티브·통계·에러·알림·인시던트·SLO·로그·메트릭·서비스 맵·네트워크·인스턴스·관리·로그인·설정 마법사 | 공통 카드·표·알약을 쓰므로 카드 머리 띠·팔레트·글꼴이 그대로 퍼진다. 화면별 고유 CSS의 패널 머리·맨 글자 줄은 2차에서 띠·띠 패널로(아래 "2차 정돈") | 공통 컴포넌트로, 2차에서 화면별 CSS |

**팔레트**

- 브랜드는 한 가지 파랑(`--color-primary` #2b67ee, 어두운 테마 글자용 #7eaaff). 크롬은 남색 잉크(`--color-ink` #121d33). 다른 색은 신호에만(§13.1).
- 중립: 밝은 테마는 흰 카드(#ffffff) · 옅은 청회색 바탕(#edf0f5) · 경계 #e1e6ee · 글자 #18212f/#586377. 어두운 테마는 관제실 남색: 바탕 #0a101c · 카드 #111a29 · 떠 있는 층 #172234 · 경계 #233049 · 글자 #e4e9f2/#99a5ba. 순흑·순백 없음(눈부심, TV 번인).
- 상태: 정상 #1f9d55 · 응답 없음 #b98400 · 바쁨 #8146c7 · 경고 #e8620c · 장애 #d92d20 · 알 수 없음 #6b7385(어두운 테마는 같은 색상의 밝은 값). 색만으로 뜻을 전하지 않는다(● 라벨·글리프 병기).
- 심각도: 경고 #d97706 · 심각 #d92d20(글자용은 더 진한 `-text` 토큰).
- 차트 계열 8색: 파랑 · 주황 · 초록 · 보라 · 청록 · 자홍 · 황토 · 회청. 이웃한 계열의 색상각이 30° 이상, p95(청록)는 TPS(파랑)·p99(보라)·장애(빨강)와 30° 이상. 색약(제1·2색맹)에서 주황·초록이 가까워지므로 같은 차트의 2·3번 계열은 범례·툴팁 글자로 구분하고, 점선은 한도·기준선에만.
- 대비: 글자 4.5:1, 상태 점·계열·포커스·컨트롤 경계 3:1을 두 테마 모두 `tokens.test.ts`가 검사한다(T-UI-460).

**글꼴**

- 스택: `Pretendard Variable` → `Pretendard` → 플랫폼 UI 라틴(`-apple-system`·`Segoe UI`) → 플랫폼 한글(`Apple SD Gothic Neo`·`Noto Sans KR`·`Malgun Gothic`) → `Roboto` → `system-ui` → `sans-serif`. Pretendard는 뷰어가 설치한 경우만 쓴다(번들하지 않음: OFL은 허용 목록 밖, C-169 (1)). 없으면 라틴·숫자는 Segoe UI·San Francisco, 한글은 맑은 고딕·Apple SD 고딕 Neo로 나뉘어 숫자 폭이 고르다. `system-ui`를 맨 뒤로 둔 이유: 한국어 Windows에서 맑은 고딕이 되어 라틴·숫자까지 가져간다.
- 숫자는 모두 `tabular-nums`. 위계: 화면 제목 20px 700 · 패널 제목 15px 700 · 본문 14px · 보조 13px · 라벨 12px · KPI 26px 700 · 대형 수치 36px 700.
- 한국어 자간: 본문 -0.01em, 제목·KPI -0.02em, 고정폭 0. 줄 높이 본문 1.6(한글), 한 줄 상자는 px 토큰.

**구성**

- 화면 머리: 제목 20px. 모니터링 화면(전체 현황·대시보드)은 설명을 제목 줄의 한 줄로(`PageHeader inlineDescription`, 말줄임·툴팁), 그 밖의 화면은 제목 아래 한 줄.
- 패널 머리 띠: 제목이 있는 카드·대시보드 패널·차트·위젯은 높이 44px(촘촘한 카드·위젯 40px)의 머리 띠에 제목(15px 700) · 보조 정보(13px muted) · 도구(오른쪽)를 두고 아래 1px 헤어라인. 본문은 선 아래 8~12px부터. 표를 담은 카드(flush)는 띠의 선이 표의 윗선(두 줄 겹침 없음).
- 맨 글자 금지: 카드 사이에 글자 줄을 두지 않는다. 한 줄짜리 요약(SLO 요약 등)은 36px 띠 패널로.
- 전체 현황의 오른쪽 패널(발생 중 알림·진행 중 배치·수집 서버·최근 이벤트)은 타일 보기에서 머리 띠를 쓰고, 표 보기는 30행 표와 768px 높이를 나누므로 작은 제목을 유지한다(T-E2E-090).
- 토폴로지·전산실 그림(SVG)의 글자도 12px 하한: 포트 칸 26×30px(상태 글리프 위, 번호 아래). 랙·평면도 이름의 잘림 기준(글자당 7px)은 12px 라틴 글자 평균 폭(약 6.6px) 안이라 그대로 둔다.
- KPI 타일: 라벨 13px 600 muted · 값 26px 700 · 증감 화살표+부호+색 · 아래 28px 추이(선 + 옅은 채움, 기준선은 회색 점선).
- 간격: 4의 배수, 카드 사이 12px, 패널 안 여백 좌우 16px(촘촘 12px).
- 그리드: 대시보드는 KPI 6칸 → XLog 3/5 + 액티브 2/5 → 차트 3열(1180px 미만 2열). 1366×768 가로 스크롤 0, 전체 현황 표 30행 무스크롤(T-E2E-090)은 그대로.

**차트**

- 축: 12px muted, 값 축 최댓값은 다음 눈금, 0은 `0`. 격자: 가로선만(`--chart-grid`). 범례: 차트 아래 한 줄.
- 선 1.5px. 선이 1~2개인 차트는 선 아래 위에서 아래로 옅어지는 채움(알파 16% → 0), 3개 이상은 맨 선(채움끼리 겹치면 탁해짐). 영역 계열 28% → 6%, 막대 30%·테두리 60%. 한도·기준선 점선은 채우지 않음.
- 임계선: 점선, 경고·심각 색, 글자 라벨 병기. 툴팁: 시각 + 계열별 값(단위 포함), 아직 채워지는 버킷 표시.

**관제 표현(벽 화면)**

- 키오스크·TV 레이아웃은 테마 선택이 "시스템"이면 어두운 테마로 연다(뷰어가 고른 밝게·어둡게는 그대로). 관제실 벽 화면은 어두운 바탕에서 상태 색이 가장 잘 읽히고 눈부심이 적다.
- TV 바탕은 `--color-canvas`(카드가 떠 보임), 모서리 막대는 제목·시계 20px 700, 아래 헤어라인.

**2차 정돈(전 화면, ADR-0011 C-324 2차)**

1차가 공통 컴포넌트(카드·대시보드 패널·차트·위젯)에 머리 띠를 준 뒤, 화면마다 자기 CSS로 그린 패널 머리와 카드 사이 맨 글자 줄이 남았다. 2차는 이것을 같은 규칙으로 맞춘다. 데이터 의미·동작·`data-testid`·URL·권한은 그대로다.

- 대시보드 머리는 두 줄로 고정한다: 첫 줄 제목·상태 알약·사실(버전·배포), 둘째 줄 설명(한 줄 말줄임)과 비교 컨트롤(오른쪽). 1366px에서 컨트롤만 홀로 둘째 줄로 떨어지던 모양을 없앤다(줄 나눔은 높이 0인 흐름 항목, 줄 사이 간격은 둘째 줄 위 여백 8px).
- 대시보드 9개 차트 위의 이벤트 표식 범례는 맨 글자 줄이 아니라 구역 막대 한 줄이다: 왼쪽에 묶음 이름("시계열", 15px 700, 보조 기술에는 묶음 이름이 이미 있어 숨김), 오른쪽에 범례.
- 좌측 메뉴 현재 항목: 밝은 잉크 줄(`--color-ink-active`)과 줄 안쪽 왼쪽 끝의 둥근 3px 강조 막대(위아래 6px 띄움, 오른쪽 모서리 2px 둥글게). 줄 전체 높이의 각진 선(inset 그림자) 대신이다. 고대비 모드에서는 시스템 `Highlight` 색.
- 화면 고유 패널의 머리 띠: 제목 줄이 패널 가장자리까지 닿고(띠의 음수 바깥 여백 = 패널 안쪽 여백) 높이 44px, 아래 1px 헤어라인, 제목 15px 700. 대상과 예외:
  - XLog 선택 요약·트랜잭션 목록은 촘촘한 40px 띠(1366×768에서 목록 첫 행이 접힘선 위, T-E2E-075). 선택이 없을 때 요약 패널은 제목 자체가 띠다.
  - 트랜잭션 비교 카드·단계 옆 패널, 서비스 맵 옆 패널: 옆 패널은 자기 안에서 스크롤하므로 띠가 위에 붙어 있다(sticky, 흰 바탕).
  - 트레이스 노드 패널, 인스턴스 메트릭·GC 이벤트·환경 구역, 서비스 허브 카드.
  - 인스턴스 명령 패널은 반경 6px 상자에서 카드(8px·그림자·좌우 16px)로 바꾸고 띠를 준다. 안의 읽기·변경 명령 묶음 상자는 그대로.
  - 인스턴스 스레드 덤프 탭: 덤프 목록과 고른 덤프(또는 비교)가 카드다. 목록 제목, 뷰어의 요약 줄(스레드 수·상태별 수·데드락 표시·내려받기), 비교 제목이 띠다. 안의 데드락·락·스택 상자는 안쪽 상자로 그대로.
  - 인스턴스 비정상 종료 탭: 보고 목록과 고른 보고가 띠가 있는 카드다. 안의 표는 헤어라인만(카드 안 카드 그림자 없음).
  - 로그인·설정 마법사·계정 카드: 브랜드 머리가 카드 가장자리까지 닿는 띠이고 아래 헤어라인이 바닥글 위 헤어라인과 짝을 이룬다(머리·본문·바닥글).
  - 알림 규칙 편집기의 구역(대상·조건·일정·라벨·알림·이력·미리보기)은 회색 상자(`--color-surface`)에서 바탕 위 흰 카드로 바꾸고 띠를 준다.
  - 관리 화면 패널은 첫 자식인 제목만 띠로(대화상자·본문 중간 제목은 그대로). 표 카드의 자체 도구줄은 띠 높이(44px)로(필터 줄 안에 넣은 표 도구는 그 줄 높이 그대로).
- 로그 화면은 패널로 짠다: 필터는 띠 패널, 레벨 토글·범위 사실 줄은 40px 띠 패널, 막대는 카드, 줄 목록(또는 그 자리의 빈·오류·로딩 상태)은 카드. 트랜잭션·인스턴스의 로그 탭은 이미 카드 안이라 그대로.
- 핵심 수치의 서체를 한 가지로: 라벨 13px 600 muted, 값 700 고정폭 숫자(대시보드·네트워크 요약 26px, SLO 상세·인시던트 통계·인스턴스 요약 타일 20px). 액티브·통계 상세·통계 머리·비교·리포트·네트워크·SLO 타일·인시던트 통계·인스턴스 요약 타일이 같다. 네트워크 요약 타일과 SLO 타일은 반경 6px 상자에서 카드(8px·그림자)로, 눌린 필터 타일은 아래 3px 파랑 선 + 카드 그림자.
- 메트릭 탐색기의 쿼리 편집기·차트 카드에 카드 그림자와 좌우 16px.
- 머리와 패널 사이의 한 줄 막대는 띠 패널로: 알림 이력·규칙 목록의 필터 막대(44px), 비교 화면의 두 기간·선 모양 줄(36px), 인스턴스 메트릭 탭의 옵션 줄(40px). 탐색기 조건 막대·SLO 요약 줄과 같은 모양이다.
- 데이터베이스 화면(DBM): 핵심 수치는 핵심 수치 카드(라벨 13px 600, 값 20px 700), 머리 사실 줄(주소·버전·수집 상태, 쿼리 상세의 엔진 수치, 샘플 상세의 사실)은 40px 띠 패널, 탭이 바탕 위에 둔 필터 줄은 44px 띠 패널, 권고 하나하나·인스턴스별 수집 상태·샘플 탐색 패싯은 카드(인스턴스의 사실 줄이 그 카드의 띠). 카드 안의 표·목록·안쪽 상자는 그대로. CloudWatch 화면은 그 갈래가 끝난 뒤(이번에 손대지 않음).
- 화면 단위 빈·오류·로딩 상태: 화면 바탕 위에 바로 놓인 빈 상태·오류 상태·스켈레톤(화면 뿌리의 자식, 전체 현황은 본문 열의 자식)은 둘레 패널과 같은 카드다(스켈레톤은 좌우 16px). 카드·표·패널 안의 상태는 테두리 없이 그대로라 카드 안 카드가 생기지 않는다. 빈 대시보드는 안내와 제외 요청 줄을 한 카드에 담는다.
- 표 밀도는 C-283(머리 12px 600 muted, 행 높이 토큰)을 그대로 둔다. 화면 머리의 한 줄 설명은 전체 현황·대시보드에만 쓴다: 서비스 맵·토폴로지·탐색기는 머리 높이로 화면 높이를 계산하므로 그 밖의 화면은 제목 아래 한 줄을 유지한다.

**움직임·아이콘·빈 상태·로딩**: §13.1 그대로(150~200ms 반응만, 16px 선 아이콘, 아이콘+사실+다음 행동, 카드 모양 스켈레톤).

레이아웃 규칙: 최소 1366×768. 상단 바 48px, 좌측 메뉴 200px(접힘 56px), 콘텐츠 패딩 16px. 세로 스크롤은 화면 단위 1개(중첩 스크롤 최소화). 표는 가상 스크롤로 자체 높이. 1366에서 가로 스크롤 금지(E2E 측정).

접근성 기본: 포커스 링 가시(2px primary), 대비 4.5:1 이상(상태 색은 텍스트 라벨과 병기, 색만으로 의미 전달 금지), 모든 아이콘 버튼 `aria-label`, 표 행 `role=row`·키보드 이동, 차트 대체 표, 모달 포커스 트랩, `prefers-reduced-motion` 시 애니메이션 제거.

전역 단축키(`?`로 목록): `⌘/Ctrl+K` 검색, `g o` 전체 현황, `g d` 대시보드, `g x` XLog, `g a` 액티브, `[`·`]` 시간 이동, `+`·`-` 확대·축소, `n` 지금, `l` 실시간 토글, `m` XLog 드래그 모드(영역 선택 ↔ 시간 확대, XLog 화면에서만, C-331 (4)), `Esc` 선택·모달 닫기, `↑↓ Enter` 목록.

## 14. 성능 예산 (N-14)

| 항목 | 예산 | 수단 |
|---|---|---|
| 초기 로드(로그인 → 전체 현황 표시) | 2초(사내망, 캐시 없음) | 라우트 lazy, 셸+전체 현황 청크 ≤ 350KB gzip, 벤더(React·AntD 핵심) 분리, AntD 트리셰이킹, 폰트 번들 없음(C-169 (1)), 서버 응답 압축·정적 자산 캐시(아래) |
| XLog 렌더 | 16ms/프레임, 10만 점 | 7장. Performance 측정 E2E(`performance.measure`) |
| 대시보드 | 초기 1.5초, 차트 9개 동시 | 서버 버킷 ≤ 720점, 단일 API로 묶음 조회, uPlot |
| 표 | 1,000행 스크롤 60fps | 가상화, 셀 메모 |
| 실시간 | 메시지 처리 ≤ 2ms/묶음 | TypedArray append, 배치 setState(묶음당 1회) |
| 메모리 | 탭 1시간 사용 후 힙 ≤ 300MB | 링 버퍼 상한, 쿼리 캐시 gcTime 5분, 화면 이탈 시 구독 해제 |
| 번들 전체 | ≤ 2.5MB gzip | CI 번들 크기 검사(19 문서), `rollup-plugin-visualizer` 리포트 |

정적 자산 전송(C-190): 서버가 UI 정적 자산을 압축해 보낸다(Spring Boot 응답 압축, MIME `text/html`·`text/css`·`text/javascript`·`application/javascript`·`image/svg+xml`, 2KB 이상). 조회 API JSON은 이 설정으로 압축하지 않는다(BREACH류 위험을 늘리지 않음, XLog 점 응답은 자체 gzip). 해시 파일명 `/assets/**`는 `Cache-Control: public, max-age=31536000, immutable`, nonce를 주입하는 `index.html`과 API는 `no-store`(SEC-45, 14 §3). 사전 압축 파일(.gz/.br)과 새 의존성은 쓰지 않는다. 번들 크기 보고에는 압축 전송 크기를 함께 적는다.

## 15. 테스트 전략

| 계층 | 대상 | 도구 |
|---|---|---|
| 단위 | 좌표 변환(선형·로그·DPR), 히트 인덱스, 선택 영역 계산, 선택 요약 집계, 반복 접기, self time, URL 스키마 파서·직렬화·복원 폴백, 시간 범위 연산, 포맷 함수, 권한 훅 | Vitest |
| 컴포넌트 | SafeText/SafeLink에 XSS 페이로드(`<img src=x onerror>`, `javascript:`, `"><svg/onload>`) → 텍스트 렌더 단언, DataTable 값 클릭 필터·정렬·열 선택, StatusBadge 4상태, EmptyState 문구, 규칙 폼 템플릿 변수 검증 | Vitest + Testing Library |
| 시각 회귀 | 화면별 로딩·빈·에러·정상 상태 스크린샷(데모 시드 고정) | Playwright `toHaveScreenshot` |
| E2E(화면별) | 05 문서 2.x 필수 요소 체크표 1:1(각 항목에 `data-testid`), S-xx 시나리오의 UI 구간, 딥링크 5항, 실시간 끊김·재접속·로그아웃 종료, 1366×768 가로 스크롤 0, 전체 현황 30행 무스크롤, 키보드 흐름 | Playwright |
| 전역 훅 | 모든 spec 페이지 로드 후: `window.__xss` 미정의, `dialog` 0, 콘솔 error 0, `securitypolicyviolation` 0, 네트워크 요청 출처가 자기 자신뿐 | Playwright fixture |
| 성능 | XLog 10만 점 프레임 시간(`performance.now` 루프 60프레임 평균 ≤ 16ms), 초기 로드 Navigation Timing ≤ 2초 | Playwright + 측정 스크립트 |
| 린트 | `react/no-danger`, `i18next/no-literal-string`, `argos/untrusted-text`, `argos/no-token-storage`, 생성 클라이언트 외 `fetch` 금지(`no-restricted-globals`) | ESLint(CI) |
| 접근성 | axe-core 스캔 Critical 0(화면별) | Playwright + axe |

03 문서 3.3 항목 ↔ 위 계층: E2E 핵심 시나리오(E2E), 필수 요소 표(E2E 체크표), URL 복원(단위+E2E), 전역 시간 범위(E2E), 상태 문구(시각 회귀), i18n 린트(린트), 1366 무스크롤(E2E), 생성 클라이언트만(린트), XSS·CSP(전역 훅), WS 시나리오(E2E), 키보드(E2E), 표 공통(컴포넌트).

## 16. 요구 ID 대응표

| 요구 | 구현 절 |
|---|---|
| F-U01 대시보드 | 9.2, 6.1, 6.2 |
| F-U02 XLog·목록·상세 | 7, 8, 9.3, 9.4 |
| F-U03 트레이스 | 9.5 |
| F-U04 액티브 | 9.6, 10 |
| F-U05 서비스·외부 호출 통계 | 9.7 |
| F-U06 SQL 통계 | 9.7 |
| F-U07 에러 분석 | 9.7 |
| F-U08 인스턴스 상세·덤프 뷰어 | 9.8 |
| F-S12 리포트(화면, C-275) | 9.17 |
| F-U09 알림 | 9.9 |
| F-U10 관리 | 9.10 |
| F-U11 애플리케이션 맵(S) | 라우트 자리(9.1 메뉴). 상세 설계는 1.0 후반 WO에서 이 문서 개정 |
| F-U13 다국어 en·ko | 12 |
| F-U14 ID 조회·딥링크·검색 | 4, 9.12 |
| F-U16 차트·표 공통 | 6.1, 6.3 |
| F-U17 전체 현황 | 9.1 |
| F-U18 로그 링크 | 9.4·9.5 LogLink(서버 설정 템플릿 치환은 API 응답 `logUrl`) |
| F-U19 비교 기준선 | 6.1 baseline, 9.2 |
| F-U20 인스턴스 비교 표 | 9.2 |
| F-U21 상황판 | 3.4 |
| N-14 | 14 |
| D-06·D-18·D-19 수집 상태·음영·제외 표시 | 6.1 gaps, 9.2 IngestStatusPanel, 6.7 |
| D-07 프로파일 사유 | 9.4 ProfileStatusBanner |
| D-20 종류 필터 기본 요청 | 3.2 KindFilter, 4.2 `kind` |
| SEC-40·43·44 | 11, 10 |
| SEC-46 | 11 CSP |
| SEC-60~62 | 6.6, 11, 15 |
| SEC-63 | 6.3 CSV(서버 위임) |
| SEC-64 | 4.2, 4.3 |
| O-A05 | 12 |
| O-P03 | 2.1, 11 |
| S-01~S-18 | 각 화면 흐름(9장)과 E2E(15) |

## 17. 설계 결정

| ID | 결정 | 대안 | 선택 이유 | 영향 요구 |
|---|---|---|---|---|
| DSN-15-01 | 공유 상태는 URL, 서버 상태는 TanStack Query, 일시 상태만 Zustand | 전역 스토어 중심 | 딥링크·공유·새로고침 복원이 설계 목표(F-U14). 상태 이중화 방지 | F-U14, SEC-64 |
| DSN-15-02 | 시간 범위는 상대(`range`)/절대(`from,to`) 두 표현. 드래그·이동은 절대로 전환, 알림 딥링크는 항상 절대 | 항상 절대 | 프리셋 공유 시 "최근 15분" 의미 보존, 알림은 고정 범위 | 05 §2.0 딥링크 2·5 |
| DSN-15-03 | XLog는 자체 Canvas 2D(SoA TypedArray, 색별 3패스 fill, 격자 히트 인덱스, 오프스크린 점 레이어) | uPlot 산점도, WebGL | 10만 점 16ms·드래그 선택·실시간 스크롤·요약을 통제 가능하게. WebGL은 복잡도·호환 비용 | N-14, F-U02 |
| DSN-15-04 | 시계열은 uPlot + 플러그인(마커·음영·기준선·클릭 메뉴·sync) | ECharts, Recharts | 성능과 커서 동기화. 플러그인으로 D-18·F-U19·F-S18 표현 | F-U01·U16·U19 |
| DSN-15-05 | 표는 TanStack Table + Virtual 기반 자체 `DataTable` 하나. AntD Table은 단순 관리 폼에만 | AntD Table 전면 | 값 클릭 필터·열 선택·가상화·변화율 열을 모든 통계 표에 동일 제공 | F-U16 |
| DSN-15-06 | CSV 내보내기는 서버 API 호출(클라이언트 생성 금지) | 클라이언트 CSV | 감사 로그(SEC-80)와 수식 주입 방지(SEC-63)를 서버 한 곳에서 보증 | SEC-63·80 |
| DSN-15-07 | 수집 데이터 문자열은 `Untrusted<string>` 브랜드 타입 + SafeText/SafeLink 전용 렌더, 린트로 강제 | 리뷰 규율만 | AI 구현 전제에서 기계 검사 필요 | SEC-60·61 |
| DSN-15-08 | CSRF는 더블 서브밋(`argos_csrf` 쿠키 → `X-Argos-CSRF` 헤더), API 래퍼 한 곳에서 처리 | 커스텀 헤더만 | SEC-43 두 방식 모두 충족, 서버 Origin 검사와 겹겹이 | SEC-43 |
| DSN-15-09 | CSP는 nonce 기반 목표: 서버가 index.html에 nonce 주입, AntD `csp={{nonce}}`. 검증 실패 시에만 `style-src 'unsafe-inline'` 타협(사유 문서화) | 처음부터 unsafe-inline | SEC-46 상한 달성 시도 | SEC-46 |
| DSN-15-10 | WS는 단일 연결 + 토픽 멀티플렉스 + 참조 카운트, 4401은 재접속 금지 | 토픽별 연결 | 연결 수 상한(SEC-44), 세션 폐기 즉시 반영 | SEC-44, F-U04 |
| DSN-15-11 | 트랜잭션 타임라인·트리는 DOM 가상 리스트(SVG 아님) | SVG/Canvas | 1,000 step 60fps + 텍스트 선택·접근성·툴팁 단순 | F-U02 |
| DSN-15-12 | 반복 step 접기는 연속 형제 run ≥ 3, 키 = type+nameId+target | 전역 그룹화 | 순서·구조 보존, N+1 식별(S-03) | F-U02 |
| DSN-15-13 | i18n은 en 원본 JSON + ko 번역, 용어표는 `common:term.*`로 단일화, 리터럴 금지 린트 | ko 원본 | O-A05, 부록 B 일관 적용 | F-U13 |
| DSN-15-14 | 전체 현황은 10초 폴링 + WS 변경 알림 혼합 | WS만 | 30개 앱 요약은 폴링이 단순·견고, 상태·알림 변화만 즉시 | F-U17 |
| DSN-15-15 | ~~다크 모드·사용자 정의 대시보드는 토큰·라우트 자리만 두고 1.x~~ → 사용자 정의 대시보드(C-266)와 테마(밝게·어둡게·시스템, C-271)를 1.0에 넣는다 | 1.x로 미룸 | 사용자 요청(2026-12) | 6.4 정정 |
| DSN-15-16 | (JENNIFER P0, C-313) 알림 소리는 Web Audio 합성, 데스크톱 알림은 열린 탭의 `Notification`만, 탭 하나만 울림(Web Locks) | 오디오 파일 에셋 / 서비스 워커 push | 라이선스·CSP·외부 요청 없음(DSN-02-22), 탭 중복 소음 방지 | F-S06, F-U21 |
| DSN-15-17 | (C-320) 인스턴스 상태 STALE의 화면 이름 '다운 의심', BUSY '바쁨', 정지 구간은 수집 중단 띠와 다른 빗금 띠 | 새 API 값 `SUSPECT` | API 값 유지(14 DSN-14-21), 사용자 승인 방향(의심·바쁨 분리 표시) | F-S28 |

## 18. 미결·가정

| # | 항목 | 가정 | 확인 방법 |
|---|---|---|---|
| 1 | Ant Design 6(6.7.0, C-193 (1)) `ConfigProvider csp.nonce`가 사용하는 모든 컴포넌트의 스타일 주입에 nonce를 붙이는지(일부 Portal·Motion 스타일 포함) | 붙인다고 가정. 안 되면 `style-src 'unsafe-inline'` 타협 + 사유 문서화 | WO-30 골격에서 CSP 위반 리포트 0 확인 |
| 2 | 색별 `rect` 누적 fill 방식이 10만 점에서 16ms 이내인지(저사양 노트북 기준) | 8ms 예상 | WO-04 PoC(P-5) 측정. 미달 시 `ImageData` 픽셀 플롯으로 전환 |
| 3 | XLog 점 응답 포맷(바이너리 vs 열 지향 JSON) | 종결(14 DSN-14-08): 1.0은 열 지향 JSON + gzip만 쓴다(REST·WS 같은 열, 7.1). 바이너리(`application/x-argos-xlog`)는 1.x 예약. WO-33 정식 화면 실측(공유 노트북, INVALID 참고)에서 비표본 약 10만 점 창 gzip 1,231KB·JSON 파싱 21~27ms(`docs/poc/xlog-ui.md`) | 14 §4.5 |
| 4 | 트랜잭션 상세 응답에 사전(서비스·SQL·프레임)이 해석되어 오는지 | 해석되어 온다고 가정(UI 사전 조회 왕복 없음) | 14 문서 확정 |
| 5 | 선택 영역 요약을 클라이언트에서 계산해도 되는지(에러 클래스 id가 점에 포함되는지) | 종결(C-202 (1)): 점에 에러 클래스 열을 더하지 않는다(14 §4.5 개정 없음). HTTP 상태·에러 클래스 분포는 `POST /xlog/summary`의 서버 집계, 나머지는 클라이언트 계산(7.4) | 14 문서 |
| 6 | TanStack Virtual과 AntD 레이아웃의 중첩 스크롤 간섭 | 화면 단위 스크롤 1개 규칙으로 회피 | WO-30 골격 |
| 7 | 상황판 긴 세션의 만료 안내 UX와 서버 정책(SEC-42) 결합 | 서버가 세션 만료 시각을 `/auth/me`에 내려준다고 가정 | 16 문서 |
| 8 | 브라우저 지원: Chrome·Edge 최신 2개(01 문서 8장), Firefox·Safari는 미검증 | `OffscreenCanvas` 미사용(호환), `ResizeObserver` 사용 | |
| 9 | 애플리케이션 맵(F-U11, S) 렌더링 라이브러리 | 1.0 후반 WO에서 결정(ELK 레이아웃 + SVG 후보) | 이 문서 개정 |
| 10 | 폰트: 한글 포함 subset 가변 폰트 번들 크기 | 종결(C-169 (1)): 폰트를 번들하지 않고 `system-ui` 스택을 쓴다 | - |
| 11 | (C-313) Web Locks·BroadcastChannel이 없는 브라우저에서 탭 중복 소리 | Chrome·Edge 최신 2개는 둘 다 있다. 없으면 localStorage 표식으로 30초 안 1회 | 단위 시험 |
| 12 | (C-314) 상황판 TV의 자동 재생 차단 | 사용자 동작 1회 또는 브라우저 실행 옵션으로 푼다. Argos가 정책을 우회하지 않는다 | 설치 문서·사람 확인 |
| 13 | (C-313) 탭이 닫혀 있을 때 데스크톱 알림 | 지원 안 함(서비스 워커·외부 push 없음, DSN-02-22) | 사용 피드백 |
| 14 | (C-320) STALE 화면 이름 "Not responding/응답 없음" → "Suspected down/다운 의심" 변경이 기존 E2E·시각 기준을 바꿈 | 설계 변경에 따른 기대값 갱신(약화 아님) | jp0 down-detect 갈래 |

## 19. 다른 설계 문서에 요구하는 것

| 대상 문서 | 요구 | 이유 |
|---|---|---|
| 14 API | 엔드포인트와 응답 필드: 전체 현황(앱별 요약·스파크라인·발생 알림·서버 상태), 대시보드 시계열(`series`에 p99 포함, `source`, `baseline` 옵션, `events`, `gaps`), 인스턴스 요약·비교 표, XLog 점(열 지향 JSON, `shown/total`, 로컬 사전. 바이너리는 1.x 예약, DSN-14-08), 트랜잭션 검색(영역 `sel` + 필터 `f` + 정렬, ≤1,000), 트랜잭션 상세(사전·프레임 해석, `profileStatus`, 같은 서비스 p50/p95·백분위 위치, 호출자, `logUrl`), 정상 요청 1건, 트레이스(`missing` 표기), 액티브 스냅샷, 서비스·SQL·외부 호출·에러 통계(백분위, `compare=prev` 변화율, 버전 분리, 교차 뷰), 인스턴스 상세(메타·유효 설정·출처·모듈 상태·자가 진단), 명령 요청·결과·덤프 원문 다운로드, 알림 규칙·채널·이력·통계·ACK·음소거·미리보기, 템플릿 목록, 관리 CRUD·토큰 발급(원문 1회)·회전·폐기, 설정 변경(유효 설정·diff·적용·결과·되돌리기), 킬 스위치, 사용자·감사·개인정보 삭제·라이선스·버전, 검색(ID 판정), **CSV 내보내기 엔드포인트**(감사·수식 방지), `/auth/{login,logout,refresh,me}`·CSRF 쿠키, 설치 마법사(설정 토큰). 모든 목록 응답에 `limit·truncated`, 에러 본문 표준 |
| 12 서버 | WebSocket 프레임 JSON 스키마(`sub/unsub/data/ping/pong/error`), 토픽 6종과 params, 100ms 묶음 규칙, 느린 구독자 드롭 표기, close 코드 4401, 연결당 구독 상한 20 |
| 16 보안 | `index.html` nonce 주입 방식(서버 템플릿)과 CSP 헤더 값(`style-src` nonce 또는 unsafe-inline 결정), 쿠키 이름(`argos_at`·`argos_rt`·`argos_csrf`)·속성, `/auth/me`에 세션 만료 시각·권한 키 목록, 상황판 긴 세션 정책 |
| 13 저장소 / 12 | 스택 프레임 사전·서비스·SQL 원문 해석을 API 응답 시점에 서버가 수행(UI 왕복 없음) |
| 18 테스트 | 데모 시드에 XSS 페이로드 심기(서비스 경로·SQL 리터럴·예외 메시지·헤더·user_id·스레드 이름), E2E 공통 fixture(로그인·시드·전역 훅), 시각 회귀 기준 이미지 관리, 성능 측정 스크립트 |
| 19 빌드 | pnpm workspace `ui`, Vite 빌드, OpenAPI 클라이언트 생성 태스크와 diff 검사, ESLint 자체 규칙 패키지, 번들 크기 CI 검사(≤ 2.5MB gzip, 셸 청크 ≤ 350KB), 외부 URL 참조 0 검사, en·ko 키 diff 검사(폰트는 번들하지 않으므로 폰트 subset 빌드 없음, C-169 (1)) |
| 01 기획(PM) | F-U16에 "CSV는 서버 내보내기"를 명시(현재 "표 CSV"로만 적힘). F-U14 전역 검색 결과 화면 라우트 `/search` 추가 명시. 5.6 S-12에 "user_id 해시 모드면 입력값을 해시해 검색"은 서버 책임임을 명확히 |
