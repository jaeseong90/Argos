# Argos 수집 서버 설계

| 항목 | 내용 |
|---|---|
| 문서 번호 | 12 |
| 문서 버전 | 0.1 (초안) |
| 작성일 | 2026-10-23 |
| 상태 | 설계 검토 중 |
| 만족시키는 요구 | F-S01~F-S08, F-S10, F-S16~F-S33, D-02, D-03, D-06, D-08, D-12~D-19, N-05, N-06, N-08, N-15, N-18, N-22~N-25, SEC-01~05, SEC-07·09, SEC-11~15, SEC-21~24, SEC-30·33·36·39, SEC-40~56, SEC-51~54, SEC-80~84 |
| 의존 문서 | 02 아키텍처(DSN-02-08·10~20·22, §4.2·§4.3·§6·§7), 11 프로토콜, 06 보안 요구 |
| 이 문서에 의존하는 문서 | 13 저장소(테이블·컬럼), 14 API(엔드포인트 계약), 15 UI(WebSocket 프레임), 16 보안(구현 세부), 17 배포(설정 파일·메모리 예산), 18 테스트(하네스) |

## 1. 범위와 구성

`argos-server`는 Spring Boot(JDK 21) 단일 JVM이다. 역할 프로파일 `collector`·`web`·`alert`·`admin`·`ops`를 하나의 프로세스(`all`, 1.0 공식 구성)에서 모두 켠다(DSN-02-19). 역할 분리는 1.x이며, 그때를 위해 역할 간 통신은 인터페이스(`RealtimeBus`, `SessionRegistry`, `CommandRouter`)로만 한다.

```
io.argos.server
├─ bootstrap/      ServerApplication, 역할 프로파일, 기동 순서(마이그레이션 → 키 로드 → 리스너)
├─ config/         ArgosProperties(argos.*), 검증(금지 비밀번호·필수 키), 유효 설정 노출
├─ collector/      gRPC 서버, 인터셉터(인증·세션·상한·쿼터·레이트), AgentServiceImpl, SessionHandler
├─ wal/            WalWriter, WalSegment, WalReader, BlockIndex, WalRecovery
├─ ingest/         Decoder, DictionaryResolver, TimestampGuard, ErrorGroupFingerprinter, ApdexStamper, IngestPipeline
├─ storage/        ClickHouseWriter(테이블별), InsertBlock, DedupToken, RollupDefinitions, ClickHouseAdmin, PostgresRepositories
├─ session/        SessionRegistry, InstanceStateMachine, ClockSync, InstanceNaming, RegistrationPolicy
├─ realtime/       RealtimeBus(Reactor Sinks), Topic, WebSocketHandler, SubscriptionManager
├─ api/            REST 컨트롤러(14 문서 계약), SourceSelector(원본/1m/1h), QueryLimits, ErrorBody
├─ alert/          RuleModel, MetricProvider(Window·ClickHouse·Registry·Self), Evaluator, StateMachine, Grouper, Notifier, Channel(Email·Slack·Webhook), DestinationValidator, TemplateRenderer, DefaultTemplates
├─ admin/          AppService, InstanceService, TokenService, CommandRouter, ConfigChangeService, KillSwitchService, ApprovalQueue
├─ auth/           LoginService, SessionCookieService, RefreshRotation, CsrfFilter, RoleMatrix, SetupTokenBootstrap, PasswordPolicy, Lockout
├─ audit/          AuditEvent(enum), AuditService, AuditSink(PG·syslog·file)
├─ secrets/        MasterKey, EnvelopeCipher(AES-256-GCM), SecretField
├─ privacy/        DeletionJobService(뮤테이션), DataClassification 상수
├─ ops/            ReconcileJob, RollupRebuilder, StorageHealth, EmergencyRetention, MigrationRunner(CH), SelfMetrics, CertReloader, DiagnosticBundle
└─ cli/            argos-admin (rollup rebuild, reconcile, master-key rotate, token issue, setup-token print)
```

## 2. 핵심 인터페이스

```java
// collector → ingest 경계. WAL에 기록된 뒤 호출된다.
public interface IngestPipeline {
  void onTransactions(SessionContext s, WalPosition pos, TransactionBatch b);
  void onProfiles(SessionContext s, WalPosition pos, ProfileBatch b);
  void onMetrics(SessionContext s, WalPosition pos, MetricBatch b);
  void onStats(SessionContext s, WalPosition pos, StatBatch b);
  void onActive(SessionContext s, ActiveTransactionSnapshot snap);   // WAL 미경유(휘발)
}

public record SessionContext(int appId, int instanceId, String env, UUID sessionId, long agentEpoch,
                             IpMode ipMode, UserIdMode userIdMode, int apdexTMs, long receivedAtMs) {}

public record WalPosition(int segmentId, long offset, int length) {
  public String dedupToken() { return "wal:" + segmentId + ":" + offset; }
}

public interface WalWriter extends AutoCloseable {
  /** 레코드를 append하고 그룹 fsync가 끝난 뒤 반환한다(≤ 10ms 대기). 상한 초과면 WalFullException */
  WalPosition append(WalRecordType type, int instanceId, long agentEpoch, long seq, byte[] payload) throws WalFullException;
  long bytesInUse();
}

public interface ClickHouseWriter {
  /** 테이블별 큐에 넣는다. 블록 플러시는 2초 또는 50,000행. 반환 즉시 */
  void enqueue(Table table, WalPosition pos, List<Row> rows);
}

public interface RealtimeBus {
  void publish(Topic topic, RealtimeFrame frame);
  Flux<RealtimeFrame> subscribe(Topic topic, Subscriber who);   // 느린 구독자는 최신 우선 드롭
}

public interface SessionRegistry {
  Optional<AgentSession> find(int instanceId);
  AgentSession register(AgentHello hello, TokenRecord token, Channel control);   // REPLACED 처리 포함
  void closeByToken(long tokenId, CloseReason reason);                           // 폐기 → 즉시 종료
  Collection<AgentSession> byApp(int appId);
  void onHeartbeat(int instanceId, Heartbeat hb, long t2, long t3);
}

public interface CommandRouter {
  CommandHandle issue(Principal who, int instanceId, CommandType type, Map<String,String> args);  // 권한·TTL·동시성 검사
  void onResult(int instanceId, CommandResult chunk);
}

public interface ConfigChangeService {
  ConfigChange propose(Principal who, int appId, Set<Integer> instances, Map<String,String> values, String reason);
  ConfigChange apply(UUID changeId);        // ConfigPush 전송, 인스턴스별 결과 수집
  ConfigChange revert(Principal who, UUID changeId, String reason);
  EffectiveConfig effective(int instanceId);  // 출처(file/env/push)별
}

public interface MetricProvider {           // 알림 평가용
  OptionalDouble value(RuleTarget target, MetricRef metric, Duration window, Instant at, TransactionKind kind);
  long sampleCount(RuleTarget target, Duration window, Instant at, TransactionKind kind);
}

public interface AuditService {
  void record(AuditEvent event, Actor actor, Target target, Result result, Map<String,Object> before, Map<String,Object> after);
}

public interface EnvelopeCipher {
  SecretField encrypt(String plaintext, String aad);     // {key_id, nonce, ciphertext}
  String decrypt(SecretField f, String aad);
}
```

## 3. 수집 파이프라인

### 3.1 gRPC 서버

| 항목 | 값 |
|---|---|
| 구현 | grpc-java Netty 서버, 포트 `argos.collector.port=9100`, 별도 `NettyServerBuilder` |
| 스레드 | boss 1, worker = 코어 수, 호출 executor 고정 8(`argos-grpc-exec-N`). 핸들러는 WAL append까지만 하고 반환하므로 짧다 |
| TLS | `argos.collector.tls.{enabled,cert-file,key-file,ca-file(mTLS 1.x)}`. 암호군 허용 목록 고정(11 문서 2장). 인증서 파일 변경 감지 시 `SslContext` 리로드(`CertReloader`, 9.5) |
| 상한 | `maxInboundMessageSize = argos.collector.max-message-bytes(4 MiB)`, `maxInboundMetadataSize 8 KiB`, `maxConcurrentCallsPerConnection 8`, `permitKeepAliveTime 60s`, `handshakeTimeout 10s`, `maxConnectionIdle 10m` |
| 압축 | gzip 디코더 등록. 해제 후 크기는 `maxInboundMessageSize`로 제한(가정 — 15장 1번). 안전망으로 `BoundedInputStream` 래퍼가 해제 바이트를 세어 초과 시 즉시 `RESOURCE_EXHAUSTED` |
| 리플렉션·헬스 | reflection 미등록. gRPC health 서비스도 등록하지 않는다. HTTP health는 관리 포트 8081(C-130 (5)) |

인터셉터 체인(순서 고정):

| 순서 | 인터셉터 | 동작 | 실패 코드 |
|---|---|---|---|
| 1 | `IpRateLimitInterceptor` | 원격 IP별 인증 실패 카운터(분당 20 → 10분 차단). 차단 IP는 즉시 거부 | `RESOURCE_EXHAUSTED` |
| 2 | `TokenAuthInterceptor` | `authorization` 파싱 → `argos_` 접두 검사 → SHA-256 → `TokenCache.get(hash)`(60초, 폐기 이벤트로 즉시 무효) → 만료·상태 검사. `TokenRecord`를 Context에 | `UNAUTHENTICATED` |
| 3 | `SessionInterceptor` | 데이터 RPC만: `argos-instance-id`·`argos-session-id` → `SessionRegistry.find` → 세션 토큰 id == 요청 토큰 id, session_id 일치. `Session` RPC는 통과 | `FAILED_PRECONDITION(SESSION_REQUIRED)` / `PERMISSION_DENIED` |
| 4 | `QuotaInterceptor` | 인스턴스별 토큰 버킷(트랜잭션 2,000/s, step 20,000/s, 메트릭 1,000/5s, 통계 행 6,000/10s, 사전 10,000/h). 메시지 전체가 아니라 항목 단위로 초과분을 계산해 Context에 "허용 개수"를 둔다(3.3) | — |
| 5 | `MetricsInterceptor` | `argos_collector_received_total{type}`, 지연 히스토그램 | — |

### 3.2 AgentServiceImpl

```java
public Ack sendTransactions(TransactionBatch b) {
  var s = SessionContextHolder.get();
  limits.check(b);                                   // 3.3. 위반 → RESOURCE_EXHAUSTED/INVALID_ARGUMENT
  var key = DedupKey.of(s.instanceId(), b.getHeader().getAgentEpoch(), WalRecordType.TX, b.getHeader().getSeq());
  if (dedup.seen(key)) return Ack.duplicate(dedup.lastSeq(key.type()));            // D-13
  int allowed = quota.allow(s.instanceId(), QuotaKind.TX, b.getRecordsCount());      // 3.3
  TransactionBatch kept = allowed == b.getRecordsCount() ? b : trim(b, allowed);
  WalPosition pos;
  try { pos = wal.append(WalRecordType.TX, s.instanceId(), key.epoch(), key.seq(), kept.toByteArray()); }
  catch (WalFullException e) { metrics.dropped("wal_full", b.getRecordsCount()); return Ack.ok(dedup.lastSeq(key.type())).withDropped(b.getRecordsCount()); }  // DSN-11-09
  dedup.mark(key, pos);
  ingestExecutor.execute(() -> pipeline.onTransactions(s, pos, kept));              // ack는 기다리지 않는다
  return Ack.ok(key.seq()).withDropped(b.getRecordsCount() - allowed).withThrottle(throttle.hint(s));
}
```

- ack는 **WAL fsync 완료 직후** 반환한다. 디코드·적재는 비동기다. 따라서 "ack = 유실 없음"이 WAL 내구성에 의해 보장된다(D-13).
- `SendActiveSnapshot`은 WAL을 거치지 않는다(휘발 데이터). 세션 메모리의 최신 스냅샷을 교체하고 실시간 버스에 publish한다. `summary_only` 요약(ADR-0011 C-329 (5): 1초마다 `total_active`와 경과 시간 내림차순 ≤ 500개, 항목 없음)은 세션의 **최신 요약**만 바꾸고 전체 스냅샷·`series.active` 게이지(`ActiveGauge`)·REST `/active`·WS `active`에는 닿지 않으며 어디에도 저장하지 않는다. 서버는 이 경로가 있을 때만 `ServerHello.features`에 `active_summary`를 싣고, 에이전트는 그때만 요약을 보낸다(실패한 요약은 다시 보내지 않는다). 쿼터는 없다(인스턴스당 초당 1건, 상한은 3.3의 `max-active-items` 500을 `elapsed_ms`에도 적용).
- 중복 제거 윈도: `DedupWindow`는 (instance_id, epoch, type)별로 최근 1,000개 seq를 비트셋+링으로 보관하고 `last_seq`를 기억한다. 서버 재시작 시 `WalRecovery`가 WAL에서 (instance, epoch, type, seq)를 복원한다(3.4).

### 3.3 상한·쿼터 (SEC-11·12·13·14)

| 검사 | 값(설정 키) | 위치 | 위반 시 |
|---|---|---|---|
| 메시지 크기(해제 후) | `argos.collector.max-message-bytes` 4 MiB | gRPC + BoundedInputStream | `RESOURCE_EXHAUSTED` 디코드 전 |
| 배치 항목 수 | tx 5,000 / step 50,000 / series 500 / sql 5,000 / ext 1,000 / active 500 / dictionary 1,000 | `LimitsChecker` 디코드 후 | `RESOURCE_EXHAUSTED` |
| 문자열 길이 | detail 4 KiB, 일반 2 KiB, url_path 2 KiB, error_message 1 KiB, user_id 128, header 10×1 KiB, SQL_TEXT 64 KiB, 사전 일반 8 KiB | `LimitsChecker` | `RESOURCE_EXHAUSTED` |
| 반복 길이 | frame_ids 30/64, sql_ids 64, headers 10, args 8 | `LimitsChecker` | `RESOURCE_EXHAUSTED` |
| 형식 | 해시 0, trace_id 길이 ≠ 16, enum 범위 밖 필수값, ts < now − 7d | `LimitsChecker` | `INVALID_ARGUMENT` |
| 처리량 쿼터 | 인스턴스당 tx 2,000/s, step 20,000/s, metric 1,000/5s, 통계 행 6,000/10s(`stats-per-10s`, 버킷 용량 2배, C-130 (4)·C-157 (3)) (`argos.collector.quota.*`) | `QuotaInterceptor` 토큰 버킷 | 초과 항목만 제거, `ACK_PARTIAL_DROP`, `argos_collector_dropped_total{reason="quota"}`. 배치 전체 드롭·`argos_server_dropped_total`은 쓰지 않는다(C-130 (1)) |
| 사전 폭증 | 인스턴스당 시간당 신규 10,000, 앱당 총 100만 | `DictionaryResolver` | `<overflow>` 매핑 + 경고 메트릭 |
| 인스턴스 상한 | 앱당 1,000, 시간당 신규 100 | `SessionHandler` | `INSTANCE_LIMIT` |
| 세션 레이트 | 토큰당 동시 100, 분당 신규 60 | `SessionHandler` | `RATE_LIMITED`, `retry_after 60` |

쿼터로 잘린 항목은 배치 뒤쪽부터 제거한다(오래된 것이 앞에 있으므로 최신을 버리는 셈이지만, 쿼터는 비정상 상황이고 단순성이 우선). 잘린 수는 Ack와 메트릭에 기록되어 D-06 패널에 "서버 드롭(쿼터)"로 보인다.

상한(항목 수·문자열·반복 길이) 위반은 11 §4.4·SEC-11대로 메시지(배치) 전체 거부다. 에이전트가 먼저 자르므로 위반은 비정상 에이전트이고, detail을 서버가 잘라 플래그를 다는 처리는 하지 않는다(C-130 (2)). gRPC health 서비스는 등록하지 않고 HTTP health는 관리 포트 8081에 있다(C-130 (5)).

### 3.4 WAL

목적: ack 전에 내구성을 확보하고(D-13), ClickHouse 장애 중 스풀 역할을 하며, 재시작 후 중복 제거 상태와 미적재 블록을 복원한다.

| 항목 | 설계 |
|---|---|
| 위치 | `argos.wal.dir`(기본 `data/wal`), 디렉터리 0700 |
| 세그먼트 | `seg-<id 8자리>.wal`, 256 MiB에서 회전(`argos.wal.segment-bytes`). 파일 헤더 16B: magic `ARGW`, format version u16(=1), flags u16, created_ms u64 |
| 레코드 | `[len u32][crc32c u32][type u8][instance_id u32][epoch u64][seq u64][received_ms u64][ts_correction_ms i64][payload]`. `type`: TX=1, PROFILE=2, METRIC=3, STAT=4, BLOCK_INTENT=16, BLOCK_COMMIT=17. `ts_correction_ms`는 수신 때 정한 시계 보정량(3.5 (3), 블록 레코드는 0)이고 복구·재적재는 다시 계산하지 않는다. 형식 버전은 1 그대로다(C-129 (3)) |
| 쓰기 | 단일 `argos-wal-writer` 스레드. 호출자는 `append()`에서 `CompletableFuture`로 fsync 완료를 기다린다. 그룹 fsync: 10ms(`argos.wal.fsync-interval-ms`) 또는 4 MiB 누적 중 먼저. fsync는 `FileChannel.force(false)` |
| 상한 | `argos.wal.max-bytes` 10 GiB. 초과 시 `WalFullException` → 서버 드롭(wal_full). 80%에서 경고 메트릭·이벤트 |
| 회수 | 세그먼트의 모든 레코드가 `BLOCK_COMMIT`로 덮이면(3.8) 세그먼트 삭제. 삭제는 `argos-wal-gc` 1분 주기 |
| 블록 인덱스 | 적재 블록 경계를 WAL 자체에 `BLOCK_INTENT{table, first_pos, last_pos, token}`·`BLOCK_COMMIT{token}` 레코드로 남긴다(3.8). 별도 파일 없음 |
| 복구 | 기동 시 `WalRecovery`: 세그먼트 순회 → crc 불일치 레코드에서 그 세그먼트 뒤를 절단(마지막 부분 쓰기) → (instance, epoch, type, seq)로 `DedupWindow` 복원 → INTENT만 있고 COMMIT 없는 블록은 **같은 token으로 재삽입** → INTENT 뒤의 데이터 레코드는 새 블록으로 적재 → 모두 끝난 뒤 수신 시작. 복구 시간 상한 없음(진행률 로그). 10 GiB 기준 수 분 |
| 디스크 | WAL 디스크는 ClickHouse 디스크와 분리 권장(17 문서). 같은 디스크면 비상 보존 단축(F-S23)이 WAL 여유도 계산에 포함 |

### 3.5 디코드·정규화 (`IngestPipeline`)

`argos-ingest-N`(4 스레드) 풀에서 배치 단위로 실행한다. 순서:

1. **디코드** 후 세션 컨텍스트(app_id, env, instance_id, 모드, Apdex T)를 붙인다.
2. **사전 해석**(`DictionaryResolver`): 레코드의 해시가 캐시에 없으면 `unresolved` 집합에 넣고 `DictionaryRequest`를 예약(100ms 묶음, 3회 상한). 적재는 기다리지 않는다(DSN-11-06). PG upsert는 `argos-dict-writer` 1 스레드가 500건/500ms 배치로 `INSERT … ON CONFLICT (app_id, kind, hash) DO UPDATE SET last_seen = now()`.
3. **타임스탬프 가드**(D-15, C-84·C-129): 먼저 세션 보정을 한다. 에이전트 시계가 서버보다 5초 넘게 앞선 세션(11 §9 offset 이동 중앙값 < −5,000ms, 첫 heartbeat 라운드 전에는 Hello 1차 추정)은 그 차이를 10초 단위로 반올림한 보정량을 xlog `ts`·`profile_step.ts`·통계 `window_start`·메트릭 `ts`에서 똑같이 뺀다(`argos_ts_clamped_total{kind="session_offset"}`). 보정량은 수신 때 정해 WAL 레코드 헤더 `ts_correction_ms`에 쓰고(3.4) 복구·재적재는 그 값을 쓴다. 뒤처진 시계는 보정하지 않고 `tx_id`는 바꾸지 않는다(C-129 (5)(6)). 아래 가드는 보정한 값에 적용한다. `ts > received + 5s` → `received`로 보정(통계·메트릭은 자기 격자로 내림) + `argos_ts_clamped_total{kind="record_clamp"}`. `ts < received − 7d` → 레코드 거부 + `argos_ts_rejected_total`(`INVALID_ARGUMENT`는 배치 전체가 아니라 레코드 단위로 적용하기 위해 디코드 후 처리). `received − ts > 60s` → `late = true`(실시간 미발행) + `argos_late_arrivals_total`.
4. **에러 그룹 지문**(F-S19, `ErrorGroupFingerprinter`):
   - 입력: 사전 텍스트가 아니라 내용 해시 id `error_class_id`·`error_top_frame_id`(사전이 늦게 와도 같은 오류는 같은 그룹, C-131)와 `error_message`(에이전트 마스킹분에 서버 기본 마스킹 세트를 한 번 더 적용 — SEC-36 이중 안전).
   - 메시지 정규화: 숫자 연속 → `#`, 따옴표 문자열 → `'?'`, 16진 8자 이상·UUID → `?`, 공백 압축, 256자 절단.
   - `error_group_id = xxh3_64(error_class_id 8B big-endian ‖ 정규화 메시지 UTF-8 ‖ error_top_frame_id 8B big-endian)`(원값 0은 1로 바꾼다. 0은 '에러 그룹 없음'. 고정 벡터 테스트, WO-27도 같은 규칙, C-131). `error_groups`(PG)에 upsert(first/last_seen, count_total 증가, message_pattern). 대표 스택은 ERROR step이 있는 첫 프로파일에서 1회 채운다.
5. **Apdex T 기록**(D-17): 서비스별 T(기본 앱 T `apps.apdex_t_ms`, 서비스 오버라이드 `service_apdex_overrides`(PG V006, 앱당 최대 1,000행))를 조회해 `apdex_t_ms` 컬럼에 쓴다. `ApdexStamper`가 두 값을 메모리에 두고 5초마다·변경 직후 다시 읽으며, 수신 시점 값을 세션 컨텍스트와 WAL 레코드에 실어 재적재도 수신 때의 T를 유지한다(전진 적용만). 오버라이드는 `PUT/DELETE /apps/{appId}/services/{serviceId}/apdex`로 바꾼다(14 §4.3, C-220 (1)). 과거 데이터 소급은 자동으로 하지 않고 운영자 CLI `argos-admin apdex reapply`만 둔다(9.1, C-220 (2)).
6. **env·kind·version**: env는 세션에서, kind·version_id는 레코드에서. `app_version_id = 0`이면 인스턴스 메타의 버전 해시.
7. **IP 정규화**: 4B → IPv4-mapped IPv6로 변환해 `IPv6` 컬럼에. 빈 값은 `::`.
8. **실시간 publish**(3.7): `late = false`인 XLog 점·카운터만.
9. **행 변환** → `ClickHouseWriter.enqueue(table, pos, rows)`. 메트릭 레코드 하나는 `metric`과 `gc_events`(ADR-0010 C-282 (1): `GcEvent` 하나 = 한 행, 시각은 이벤트 시작에 같은 타임스탬프 가드·`late` 적용, 이벤트 없는 레코드는 빈 표시) 두 테이블에 행을 낸다.

### 3.6 전수 통계 적재 (F-S21)

`StatBatch`는 그대로 `sql_stat_raw`·`ext_stat_raw` 행이 된다(window_start를 `ts`로). `CounterDelta`는 서버가 `argos_agent_*` 메트릭으로 변환해 `metric` 테이블에 5초 격자로 쓴다(인스턴스 라벨). SQL 통계·외부 호출 통계 화면은 이 테이블과 그 롤업만 읽는다(D-12). `kind`별로 분리 저장해 D-20을 만족한다.

### 3.7 실시간 버스

| 항목 | 설계 |
|---|---|
| 구현 | Reactor `Sinks.many().multicast().onBackpressureBuffer(1024)` 토픽별. 토픽 키 `(kind, app_id, env)`: `xlog`, `counter`, `active`, `event`, `instance_state`, `alert`, `pulse`(키 하나 `(pulse, 0, "")`, 앱은 구독이 고른다) |
| 묶음 | XLog 점은 100ms 윈도로 모아 `XlogPoints{points[]}` 프레임 하나로. 카운터는 5초 격자. 액티브는 스냅샷 교체 |
| 카운터 JVM 값 | counter 프레임의 `heap_used`·`gc_pause_ms`·`cpu`는 수집 경로의 `MetricBatch` 표본을 `RealtimePublisher` 메트릭 포트로 받아 트랜잭션 카운터와 같은 5초 창(`ts` 기준)으로 닫는다. 정의는 REST 대시보드 `series`(14 §4.4)와 같고(인스턴스별 게이지 평균 → `heap_used` 합, `cpu` 평균, `gc_pause_ms` 증가분 합 × 1000), 창에 표본이 없으면 0이 아니라 null이다(D-23). 큐 가득·배치 상한·창 밖 표본은 버리고 `argos_realtime_dropped_total{reason="metric"}`으로 센다(C-212 (1), C-220 (9)) |
| 백프레셔 | 구독자별 버퍼 256 프레임. 넘치면 가장 오래된 프레임을 버리고 `dropped` 카운터를 다음 프레임에 실어 UI가 "갱신 중단 N초"를 표시 |
| 늦은 행 | `late = true`(60초 이상) 행은 발행하지 않는다(D-15) |
| 실시간 TPS | 도착 시각이 아니라 `ts` 버킷(1초)으로 집계한 카운터를 발행한다 |
| 1초 펄스(`pulse`, ADR-0011 C-329 (4)) | 같은 1초 버킷을 초마다 닫는다: 초 끝 + 1,500ms에 주기 스레드(250ms)가 닫고, 닫힌 초에 늦게 온 행은 펄스에서 빼 따로 센다(D-15. 5초 `counter` 창은 끝 + 2,000ms라 같은 행을 그대로 센다). 한 번에 최대 10초까지 따라잡는다. 창마다 추적 중이거나 `pulse`로 구독된 앱별로 트랜잭션 수(모든 종류)·평균·에러 수와 인스턴스 행을 만든다. 인스턴스는 살아 있는 세션(id 순) → 세션을 잃은 알려진 인스턴스 → 그 밖에 트랜잭션이 있던 인스턴스(초당 최대 1,000) 순이고, 액티브는 15초 안의 최신 요약과 전체 스냅샷 중 새 것의 `total_active`, 경과 시간은 내림차순 ≤ 200개(`active_truncated`)다. 창은 앱별 600초 링(`PulseHistory`, 앱 ≤ 500, 경과 시간 목록은 최신 10초 창만 보관)에 넣어 `GET /live/pulse`가 쓰고, 구독자가 있으면 싱크 하나로 내보낸다. 구독마다 자기 앱 순서로, 푸시 시점에 보이는 앱만 담는다. latest-only가 아니며 구독당 대기 30개(넘으면 오래된 것부터 버림), 연결 예산을 넘으면 `xlog` 다음으로 버린다 |

WebSocket(`/ws`, `WebSocketHandler`):

| 항목 | 규칙 |
|---|---|
| 인증 | 핸드셰이크에서 `argos_at` 쿠키(Path `/`, C-107) 검증 + `Origin` == 서버 자신(설정 `argos.web.public-url`). 실패는 WS close 코드가 아니라 핸드셰이크 거부 HTTP 401(쿠키 없음·위조)·403(교차 Origin)이다(14 §5.3). 토큰 없는 쿼리스트링 인증은 없다(SEC-44) |
| 프레임 | JSON 텍스트. 프레임·토픽·close 코드의 정본은 14 §5다(C-167 (1)). 클라이언트 → `subscribe`·`unsubscribe`·`ping`, 서버 → `ack`·`push`·`error`·`pong`·`notice`·`reauth` |
| 상한 | 연결당 구독 20, 수신 메시지 4 KiB, 사용자당 연결 5 |
| 세션 폐기 | `SessionCookieService`의 폐기 이벤트를 구독해 해당 사용자 연결에 `{"op":"reauth"}` 프레임을 보내고 1초 내 close 4401. 클라이언트는 현재 URL을 보존한 채 `/login`으로 간다(C-167 (2)) |
| 권한 | 역할 검사(조회자 이상, `admin` 토픽은 관리자) + 앱 범위(ADR-0010 C-276): 구독 때 `xlog`·`counter`·`active`와 앱을 지정한 `alert`는 볼 수 없는 앱이면 모르는 앱과 같은 `error invalid_params`, `pulse`는 볼 수 없는 앱이 하나라도 있으면 구독 전체를 `error forbidden`(SEC-137. 범위가 제한된 세션에는 모르는 id도 같은 답, 모든 앱을 보는 세션의 모르는 id는 `invalid_params`), `overview` push는 볼 수 있는 앱의 행만, `alert` push는 볼 수 있는 앱의 알림만(서버 자기 알림은 `all` 범위만). 세션 점검(1초)이 그룹 변경으로 바뀐 가시 집합을 다시 계산해 보이지 않게 된 앱의 구독을 끝낸다 |

### 3.8 ClickHouse 배치 라이터

| 항목 | 설계 |
|---|---|
| 큐 | 테이블별 `ArrayBlockingQueue<PendingRows>`(상한 200,000행). 테이블: xlog, profile_step, metric, sql_stat_raw, ext_stat_raw, gc_events(메트릭 WAL 레코드의 `MetricBatch.gc_events`, ADR-0010 C-282 (1)) |
| 플러시 | 테이블당 1 스레드(`argos-ch-writer-<table>`). 2초(`argos.writer.flush-interval-ms`) 또는 50,000행 중 먼저 |
| 블록 | 플러시 대상 행들의 WAL 위치 범위 `[first_pos, last_pos]`를 계산 → `BLOCK_INTENT{table, first, last, token}` WAL 기록(fsync) → `INSERT INTO <table> (col, …) FORMAT RowBinaryWithNamesAndTypes` + `SETTINGS insert_deduplication_token = token, deduplicate_blocks_in_dependent_materialized_views = 1, async_insert = 0` → 성공 시 `BLOCK_COMMIT{token}` 기록 |
| 토큰 | `token = "wal:" + table + ":" + first.segment + ":" + first.offset + "-" + last.segment + ":" + last.offset`. 재시작 복구 시 같은 범위로 재구성되므로 같은 토큰이 나온다(DSN-02-12) |
| 실패 | insert 예외 → 지수 백오프(1s → 30s) 재시도, 같은 토큰. 큐가 차면 `IngestPipeline`이 블록되지 않도록 `enqueue`는 즉시 반환하고 WAL에만 남긴다(WAL = 스풀). ClickHouse 복구 후 `WalReplayer`가 INTENT 없는 레코드부터 다시 블록을 만든다 |
| 컬럼 | 항상 명시 컬럼 목록. 스키마에 새 컬럼이 추가돼도 구버전 서버가 깨지지 않는다(DS-27) |
| 사용자 | `argos_writer`(INSERT만). 조회 경로는 `argos_reader` |
| 메트릭 | `argos_writer_rows_total{table}`, `argos_writer_inserts_total{table,result}`, `argos_writer_queue_rows{table}`, `argos_ingest_lag_seconds`(수신 → insert ack, 히스토그램 p50/p99) |

### 3.9 실패 모드

| 상황 | 동작 | 사용자 가시성 |
|---|---|---|
| ClickHouse 다운 | 라이터 재시도, WAL 누적(≤ 10 GiB), ack는 계속 OK. 복구 시 자동 재적재 | 적재 지연 메트릭·알림, 수집 상태 패널 "적재 지연", 대시보드 최근 구간 공백 → 복구 후 채워짐 |
| WAL 디스크 풀 / 10 GiB | 서버 드롭(wal_full), `ACK_OK + dropped` | D-06 패널 "서버 드롭", 심각 알림, 수집 중단 음영(D-18) |
| PostgreSQL 다운 | 수집은 계속(사전 upsert·세션 등록 캐시로 버팀), 새 세션 수락은 토큰 캐시 적중 시만, UI 로그인·관리 불가 | 서버 자기 알림, UI 에러 배너 |
| 토큰 캐시 미스 + PG 다운 | Hello 거부 `UNAVAILABLE retry_after 30` | 에이전트 재접속 백오프 |
| 알림 채널 실패 | 재시도 3회 → 다른 채널로 자기 알림(F-S27) | 알림 이력 전송 결과, 관리 배지 |
| 서버 종료 | `SessionClose{SERVER_SHUTDOWN}` 브로드캐스트 → gRPC `shutdown` 10초 drain → WAL 플러시 → 라이터 마지막 플러시 시도(5초) → 종료. 미적재분은 WAL에 남아 재기동 시 복구 | 재기동 후 공백 없음(수집 중단 구간은 에이전트 큐 초과분만) |
| 디코드 예외 | 레코드 단위 skip + `argos_ingest_errors_total{stage}`. 배치 전체를 버리지 않는다 | 수집 상태 패널 |

### 3.10 로그 구성 요소 (F-S13, ADR-0010 C-280 (6)·(10))

로그 파이프라인은 트랜잭션 파이프라인(WAL → `IngestPipeline` → 테이블별 라이터)과 **분리된 서비스 경계**다. 로그 폭주나 느린 `logs` insert가 트랜잭션 적재를 늦추지 않고, 반대도 그렇다.

| 항목 | 설계 |
|---|---|
| 경계 | 내부 인터페이스 `io.argos.server.logs.api.LogIntake.accept(LogOrigin, List<LogLine>)`. `LogOrigin`은 앱·env·인스턴스·IP 모드(서버 마스킹용), `LogLine`은 **이미 디코딩된** 레코드(ts·레벨·로거·스레드·메시지·tx/trace/span·예외·스택·잘림·MDC). 수신 경로는 이 인터페이스만 안다 |
| gRPC 수신 | `AgentServiceImpl.sendLogs`: 세션·토큰·상한(`LimitsChecker`: 줄 수 1,000, 문자열 상한, MDC 16쌍)·레벨 enum 검사 → `LogLines`로 디코딩 → `LogIntake`. 배치 단위 중복 제거는 로그 전용 창(`(instance, agent_epoch, seq)`, Caffeine 15분)으로, WAL을 거치지 않는다. Ack는 받은·거부한 줄 수 |
| 1.x 수집기 자리 | 파일 수집기·HTTP 수집(1.x)은 같은 `LogIntake`에 `LogOrigin`을 만들어 넘기면 된다. gRPC 경로·`AgentServiceImpl`을 고치지 않는다 |
| 호스트 로그 수신(ADR-0011 C-340, docs/27 3.3.10) | 수집 포트의 OTLP `LogsService/Export`(`OtlpLogsServiceDefinition`, 호스트 토큰 `HostTokenAuthInterceptor`) → `HostLogIntake`: 요청 전체 검사(레코드 10,000, 토큰·호스트 줄·바이트 예산 `LogBudget`, 호스트당 요청 속도, `LogIntake.hasRoom`) → 호스트마다 `HostAgentTracker.claim`·`HostEntityResolver`·`admit`(지표와 같은 묶기·상한) → `HostLogConverter`(파일·nginx·저널 → `LogLine` + `source`·`file`·`attributes`, nginx 접근 줄은 `NginxLogMetrics`에도) → `LogIntake.accept(LogOrigin.host(...))`. `LogOrigin.host`는 앱 0·인스턴스 0·호스트 엔터티 id·서버 기본 IP 모드(1분 캐시)이고, `LogIngestService`는 호스트 원천에 앱·인스턴스 쿼터를 쓰지 않는다(호스트 예산이 대신). 예산·큐 거부는 `RESOURCE_EXHAUSTED` + `RetryInfo`(수집기 재시도), 너무 큰 요청은 재시도 정보 없음. 이유별 `argos_collector_rejected_total{reason=host_log_records\|host_log_token_rate\|host_log_host_rate\|host_log_queue_full}`, 빈 레코드 `argos_collector_dropped_total{reason=host_log_empty}`, 큐에서 버린 줄 `host_log_intake`. `NginxLogMetricsJob`이 10초마다 닫힌 칸을 범용 메트릭 저장(3.11)에 쓴다 |
| 구성 요소 `LogIngestService` | `accept`(호출 스레드, ClickHouse를 기다리지 않음): 쿼터(`LogQuotas`: 인스턴스 `argos.logs.instance-rows-per-second` 1,000, 앱 `argos.logs.app-rows-per-second` 5,000, 토큰 버킷 용량 = 2배) → 메모리 큐(`argos.logs.queue-rows` 200,000줄·`queue-max-bytes` 64 MiB). 넘친 줄은 드롭 + `argos_logs_dropped_total{reason}` |
| 라이터 | 전용 스레드 `argos-log-writer`: `flush-rows` 20,000 또는 `flush-interval` 1초마다 D-15 시각 검사(거부 `reason="timestamp"`) → 2차 마스킹(`LogMasking`, 에이전트와 같은 내장 규칙, 세션 IP 모드. 호스트 줄은 속성 값도, C-340) → `RowBinaryWithNamesAndTypes` 블록 1개를 `argos_writer`로 `logs`에 insert(`insert_deduplication_token` = 프로세스 토큰 + 블록 순번). 실패는 같은 토큰으로 백오프(1초부터 2배, 최대 30초) 재시도(최대 10회, 그 뒤 `reason="write_failed"`) |
| 보존 | `argos.retention.logs`(7일, 1~90, `ARGOS_RETENTION_LOGS_DAYS`). 하루 파티션 TTL(13 §3.6·§8), 보존 API·`argos-admin retention`이 다른 테이블과 같이 다룬다. 비상 보존(9.2)은 `logs`를 `profile_step`과 같은 첫 묶음으로 줄인다 |
| 비상 정지 | 디스크 0.95 삽입 정지(9.2) 때 라이터도 멈추고 큐가 차면 `queue_full`로 드롭한다 |
| 잃는 경우 | 메모리 큐라 서버 프로세스가 죽으면 큐의 줄(최대 1초 + 재시도분)은 사라진다. 로그는 정합 대상(D-03·D-13 xlog 정합)이 아니며 드롭은 모두 카운터로 남는다 |
| 조회 | 14 §4.20. 앱 범위(C-276 `AppAccessPolicy`)·뷰어 이상. 전역 `/logs/*`(C-340)는 보는 앱 + 보는 호스트 엔터티(C-289 `EntityCatalog.visibility`, 호스트 ≤ 10,000)를 `scope_*.sql` 템플릿의 `app_id`·`entity_id` 조건으로 |

### 3.11 범용 메트릭 저장소 (ADR-0011 C-290·C-291·C-295 (2))

에이전트 없는 대상(통합 실행기, 나중의 수집기)이 쓰는 엔터티 기반 시리즈 저장소. 에이전트 메트릭(`metric`)의 쓰기 경로는 바꾸지 않고(C-291), 조회만 읽기 어댑터로 같은 API에 붙인다. 패키지 `io.argos.server.metricstore`, 계약 `io.argos.server.metricstore.api`.

| 항목 | 설계 |
|---|---|
| 쓰기 경계 | `MetricSink.write(List<MetricPoint>)`(`MetricStore`): 호출 스레드에서 ClickHouse·PostgreSQL을 기다리지 않는다. 예외를 던지지 않고 버린 점은 `WriteResult`(`accepted`·`droppedInvalid`·`droppedByCap`)와 카운터로 돌려준다. `queue_full`·`write_failed`·`store_unavailable`은 `accepted`에서 빠지고 카운터에만 남는다 |
| 검증 | 이름 `MetricTags.NAME`, 라벨 ≤ 16개·키 `MetricTags.KEY`·예약 키 금지·값 1~256자·제어 문자 없음, 단위 `[A-Za-z0-9_%/.]{1,32}`, 값 유한, 시각 `now − 24h` ~ `now + 5분`, 엔터티는 엔터티 카탈로그에 있어야 한다(`EntityRegistry.find`, 새 시리즈만 묻는다). 이름의 종류(gauge·counter)·단위는 첫 점이 정하고 다른 종류는 `kind_conflict`. 에이전트 메트릭 이름(어댑터 카탈로그에 있는 이름)은 `apm_name`으로 거절해 한 이름이 두 저장소에 나뉘지 않게 한다 |
| 시리즈 id | `xxh3_64("<entity id>|<name>|<k>=<len>:<v>|...")`(라벨 키 정렬, `MetricSeriesIds`). 생산자마다 같은 시리즈 = 같은 id |
| 카디널리티 상한 | **활성 시리즈**(최근 24시간 안에 점이 온 시리즈)를 센다: 엔터티당 2,000, 이름당 50,000, 전체 600,000(메모리 상한, 시리즈당 약 100바이트 → 약 60 MB. 네트워크 장비 모니터링 때문에 200,000에서 올림, ADR-0011 C-307 (13) PD-3), 이름 10,000. 넘는 새 시리즈의 점은 버리고 `argos_metricstore_dropped_total{reason=cap_entity|cap_name|cap_total|name_limit}`로 센다. **출처별 몫**(ADR-0011 C-339 (3)): 이름 접두사가 출처(`MetricOrigins`, `host_`·`nginx_` = 호스트 에이전트)이고, 호스트 에이전트 출처는 전체 상한의 절반(`cap_origin`)과 호스트당 500(`argos.host-agent.max-series-per-host`, `cap_origin_entity`)까지만 활성 시리즈를 갖는다. 호스트의 로컬 사용자 지표 `custom_`(ADR-0011 C-343 (3), docs/27 3.3.12.4)도 호스트 에이전트 출처로 그 절반에 함께 세지만 호스트당 몫은 따로(`argos.host-agent.max-custom-series-per-host` 기본 1,000, `cap_custom_entity`)이고, 서로 다른 `custom_` 이름은 2,000까지(`custom_name_limit`, 사전 10,000을 앱이 다 쓰지 않게). DB·네트워크(`snmp_`, 약 50만까지 쓸 수 있음)·AWS·Kafka는 나머지를 쓰며 따로 몫이 없다. 게이지 `argos_metricstore_series_host_agent`. 개발 빌드 키 `argos.testing.metric-series-total`은 시험에서 전체 상한을 줄인다(몫도 같은 비율). 이름·엔터티별 최근 24시간 드롭은 메모리(`DropLog`, 키 5,000개 상한)에 두어 조회 API의 `warnings`와 이름 목록의 `dropped_points_24h`로 화면에 보인다(조용히 잃지 않음). 24시간 점이 없던 시리즈는 10분마다 상한 계산에서 빠지고(사전 행은 남아 과거 점을 계속 읽는다), 다시 점이 오면 새로 센다 |
| 사전 | PostgreSQL V029 `metric_names`(이름·종류·단위)·`metric_series`(시리즈 id·엔터티·이름·라벨·first/last_seen). 기동 뒤 첫 쓰기 때 이름 전부와 최근 24시간 활성 시리즈를 읽는다(실패하면 10초 뒤 다시, 그동안 점은 `store_unavailable`). 새 이름·시리즈 행은 라이터 스레드가 다음 플러시에 쓰고(실패하면 다음 회차에 다시), `last_seen`은 1분마다 확인해 1시간 이상 앞선 시리즈만 쓰고(실패하면 다음 확인에 다시, 저장된 값의 지연 ≤ 1시간 1분 < 조회 여유 65분. 예전 1시간 확인은 지연이 2시간까지 늘어 짧은 조회가 살아 있는 시리즈를 놓쳤다, ADR-0011 C-345 구현 정정 2026-12-15), 1h 보존(365일)보다 오래된 행은 하루 1번 지운다 |
| 라이터 | 전용 스레드 `argos-metric-writer`: 2초(`FLUSH_INTERVAL`, C-295 (2)의 1~5초) 또는 50,000점마다 `metric_point`에 `RowBinaryWithNamesAndTypes` 블록 1개를 `argos_writer`로 넣는다. `insert_deduplication_token = metrics-<프로세스 난수>:<기동 ms>:<seq>-<seq>`라 같은 블록의 재시도는 중복되지 않는다(1초부터 2배씩 30초까지, 10회 뒤 버리고 `write_failed`). 메모리 버퍼 200,000점, 넘으면 `queue_full`. 비상 보존 0.95(9.2)에서는 삽입을 멈춘다 |
| 잃는 경우 | **WAL을 쓰지 않는다**(서버 내부 수집분, C-295 (2)). 서버 프로세스가 죽으면 버퍼의 점(최대 2초 + 재시도분)은 사라지고 생산자의 다음 수집 주기부터 다시 채워진다. 정상 종료는 최대 5초 동안 버퍼를 비운다. 그 밖의 손실은 모두 카운터로 남는다 |
| 조회 | `MetricQueryService.query(MetricQuery, principal)`(`MetricQueryEngine`): 이름이 `metric_names`에 있으면 저장소, 없으면 읽기 어댑터. 엔터티 먼저: 예약 태그 필터는 `EntityRegistry.matching`, 없으면 그 이름의 시리즈를 가진 엔터티 → `EntityAccess.visible`(principal null이면 전부) → 라벨 필터로 시리즈(PG, 어댑터는 `metric_1h` 기본 키 앞부분) → ClickHouse는 그 시리즈만 읽는다. 상한: 엔터티 5,000·시리즈 5,000(넘으면 400 `limit_exceeded`), 결과 그룹 500(스텝이 380개 넘으면 190,000값 안으로 줄임), 필터 키 20·값 32, group-by 4. 원본·1m·1h 선택과 스텝은 APM 조회와 같은 `SourceSelector`(자동 스텝은 300개 이하). 저장소 이름의 자동 스텝은 그 시리즈의 수집 간격보다 잘게 나누지 않는다(ADR-0011 C-345 (2), `SeriesIntervals`): 간격은 설정이 아니라 데이터에서 잰다. 범위 끝 최대 6시간의 원본 점(시리즈 50개까지)에서 연속한 점 간격의 90번째 백분위(`sql/metricstore/interval.sql`, 간격 3개 미만이면 모름), 이름·시리즈별 5분 기억(512개, 모름은 기억하지 않음). 평균이 아니라 90번째 백분위인 것은 29·31초처럼 흔들리는 30초 시리즈에 30초 버킷을 주면 가끔 빈 버킷이 생기기 때문이다. 원인은 화면이 아니라 서버의 스텝 선택이다: 15초 호스트 점을 10초 버킷으로 나누면 세 칸에 한 칸이 비고, 화면은 null을 끊긴 선으로 그린다(D-09·D-16, 실제 공백을 숨기지 않으려고 화면 쪽 공백 허용은 두지 않는다). 명시한 스텝은 바꾸지 않고, 스텝이 1시간 이상이면 재지 않는다. 시간 집계(avg·sum·min·max·last) 뒤 공간 집계(avg·sum·min·max·count), counter는 sum·avg만. 13 §6.5 |
| 읽기 어댑터 (C-291) | `metric`의 (앱, 인스턴스, 저장 이름)을 인스턴스 엔터티의 시리즈로 보인다: 이름 = 저장 이름의 라벨 앞부분, 라벨 = `{...}` 부분(예약 키·키 규칙 밖 라벨은 뺀다), 엔터티 = `instance:<instance_id>`. gauge는 표본 평균·최소·최대·마지막, counter는 증가량(`delta`·`increase`) 합 — `GET /instances/{id}/metrics`와 같은 값. 카탈로그(`ApmMetricCatalog`)는 `metric_1h` 최근 24시간을 5분마다 한 번 읽어 메모리에 둔다((인스턴스, 시리즈) 150,000쌍 상한) |
| 자기 메트릭 | 9.4 범용 메트릭 저장소 줄 |

## 4. 세션 레지스트리·인스턴스 상태

### 4.1 레지스트리

- `ConcurrentHashMap<Integer, AgentSession>`(instance_id → 세션). `AgentSession`: 토큰 id, app_id, env, session_id, 제어 스트림 `StreamObserver<ServerMessage>`(동기화된 send), 마지막 heartbeat, 시계 오프셋 이력(5), 최신 액티브 스냅샷, 유효 설정 해시, `remote_config_allow`, 모드 필드, 에이전트 버전, 상태.
- 같은 (app_id, instance_name) 재접속 시 기존 세션에 `SessionClose{REPLACED}`를 보내고 교체한다(11 문서 5장 7번).
- 토큰 폐기 이벤트(`TokenRevoked`) → `closeByToken` → 해당 세션 전부 `SessionClose{TOKEN_REVOKED_CLOSE}` + 스트림 `onError(UNAUTHENTICATED)` + 레지스트리 제거(SEC-04, 5초 이내).

### 4.2 인스턴스 상태 머신 (F-S28)

| 상태 | 진입 조건 | 이탈 |
|---|---|---|
| UP | Hello 수락, heartbeat 정상(12초 이내), WARN 조건 없음 | — |
| STALE(화면 '다운 의심') | 세션 스트림이 `AgentBye` 없이 닫힘(**즉시**, cause `stream_closed`) **또는** heartbeat 공백 ≥ **12초**이고 바쁨 증거 없음(cause `heartbeat_missed`) | heartbeat·Hello 수락 → UP, `stream_closed`는 닫힌 뒤 **15초**·`heartbeat_missed`는 공백 **20초** → DOWN |
| BUSY(화면 '바쁨', 가산) | heartbeat 공백 ≥ 12초이고 최근 10분 바쁨 증거 있음(아래 표, cause `gc_pressure`·`stall`·`command`) | heartbeat 수신 → UP, 공백 **60초** → DOWN(cause `busy_timeout`), 스트림이 Bye 없이 닫힘 → STALE(`stream_closed`) |
| DOWN | 위 시간 경과 **또는** `AgentBye` 후 5분 내 미재접속(`agent_bye`) **또는** 서버 기동 유예 60초 안에 재접속 없음(`no_reconnect_after_restart`) | 재접속 → UP |
| WARN | UP이면서 다음 중 하나: `|clock_offset| ≥ 1,000ms`, 최근 5분 드롭 > 0(에이전트·서버), 에이전트 버전이 호환 범위 하한·`MODULE_DISABLED`·`KILL_SWITCH_ON` 이벤트, 설정 해시가 앱 내 다수와 불일치(drift), 최근 5분 누수 컨텍스트 카운터 증가(01 F-S28) | 조건 해소 → UP |

- 저장: `instances.status`는 `UP|STALE|DOWN|WARN|BUSY` 다섯 값이고(BUSY는 C-320 가산), WARN 사유는 `instances.warn_flags`에 `clock_skew|drops|old_version|module_disabled|kill_switch|config_drift|context_leak|liveness_flap`로 둔다(C-255 (4), `liveness_flap`은 C-320 가산). STALE·DOWN 전이의 사유는 `session_lost`(연결·heartbeat 잃음) 또는 `agent_bye`(Bye 유예 5분 만료), BUSY 전이의 사유는 `busy`다. 세부 원인은 새 열 `instances.status_cause`(`stream_closed|heartbeat_missed|gc_pressure|stall|command|busy_timeout|no_reconnect_after_restart`, 그 밖 NULL)와 이벤트 detail `cause`에 둔다.
- 상태 전이는 `events` 테이블에 `type = state`로 기록하고 실시간 버스 `instance_state` 토픽과 알림 엔진(`instance_down` 규칙)에 전달한다.
- 수집 중단 구간(D-18, 14 §4.4 `outages[]`)은 이 전이 이벤트에서 만든다: STALE·DOWN 전이가 구간을 열고 UP·WARN 전이가 닫는다. `agent_bye` 사유의 DOWN(Bye 뒤 유예 5분 만료)은 계획된 종료라 수집 중단이 아니다(인스턴스 상태는 DOWN 유지, 화면 음영 없음). 사유는 `session_lost`와 서버 정지·기동 이벤트의 `server_down`이고, `queue_overflow`는 열거값으로 예약만 하고 Phase 1에는 생산자가 없다(C-214).
- 보관(archived)·삭제된 인스턴스의 `instance_down` FIRING은 알림 엔진 정리 주기가 '대상 없음'으로 해제한다(RESOLVED, reason `target_gone`). DOWN 전이·저장된 DOWN은 발화 조건일 뿐 해제하지 않는다(C-236 (2), C-226 (12)).
- `AgentBye{SHUTDOWN}`은 "정상 종료" 이벤트를 남기고 5분 유예 타이머를 건다. 유예 안에 재접속하면 다운 알림이 발화하지 않는다(S-17).
- 상태 평가는 `argos-session-monitor` 1 스레드가 **1초**마다 전체 세션을 훑는다(이전 10초). 스트림 종료는 gRPC 콜백(onError·onCompleted·cancel)에서 바로 전이한다.

**생존 판정 (2026-12-08 변경, 사용자 승인, ADR 초안 C-320·C-321)**. 이전 수치(STALE 60초·DOWN 180초·평가 10초)는 이력이다. 근거 분석은 PM 보관 문서, 수치는 아래.

| 설정 키 | 기본 | 뜻 |
|---|---|---|
| `argos.collector.heartbeat-interval` | 5s(이전 30s) | `ServerHello.heartbeat_interval_s` |
| `argos.collector.suspect-after`(이전 `stale-after`는 별칭) | 12s(이전 60s) | 공백 → STALE·BUSY |
| `argos.collector.down-after` | 20s(이전 180s) | 공백 → DOWN(증거 없음) |
| `argos.collector.down-after-close` | 15s | Bye 없는 스트림 종료 뒤 재접속 없음 → DOWN |
| `argos.collector.busy-max` | 60s | BUSY 상한 |
| `argos.collector.busy-evidence-window` | 10m | 증거 유효 기간 |
| `argos.collector.bye-grace` | 5m(변경 없음) | S-17 |
| `argos.collector.startup-grace` | 60s | 서버 기동 뒤 재접속 대기(이전 에이전트 백오프 상한 30초 + 지터) |
| `argos.collector.session-idle-timeout` | 90s | 주기와 무관한 고정값(11 §15 #6). 바쁨 상한보다 길어야 한다 |
| `argos.collector.outage-min` | 10s | 이보다 짧은 비정상 구간은 수집 중단 구간이 아니다 |

설정 검증(기동 거부, `ConfigValidation`): `2s ≤ heartbeat-interval`, `2 × heartbeat-interval ≤ suspect-after < down-after`, `5s ≤ down-after-close ≤ down-after`, `down-after < busy-max < session-idle-timeout`, `startup-grace ≥ 30s`.

바쁨 증거(최근 `busy-evidence-window`, 하나라도 참):

| # | 조건 | 원천 |
|---|---|---|
| E1 | 단일 GC 정지 ≥ 2,000ms | heartbeat `gc_pause_max_ms`(11 §4.2) 또는 실시간 카운터의 인스턴스 5초 `gc_pause_ms`(C-212 (1), 이전 에이전트도 보냄) |
| E2 | 틱 지연 ≥ 2,000ms | heartbeat `stall_max_ms` |
| E3 | GC 뒤 힙 ≥ 90%, 연속 2회 보고 | heartbeat `heap_after_gc_permille`, 없으면 카운터 `heap_used/heap_max` |
| E4 | GC 정지 비율 ≥ 30%(1분 창) | heartbeat `gc_pause_total_ms` 합 또는 카운터 |
| E5 | `HEAP_DUMP`·`GC_RUN` 명령 결과 대기 중 | 명령 라우터(§6) |

- 회복 확인: STALE·BUSY·DOWN에서 UP으로 갈 때 전이 이벤트 detail에 `recovered_after_ms`와 `confirmed_cause`(회복 heartbeat의 `gc_pause_max_ms` 또는 `stall_max_ms`가 공백의 60% 이상이면 `gc_pause`·`stall`, 새 Hello면 `reconnect`, 그 밖 `unknown`)를 남긴다. 이미 보낸 알림은 되돌리지 않고 RESOLVED 통지에 원인을 적는다.
- 공백 경로로 DOWN을 정하면 서버는 `SessionClose{LIVENESS_TIMEOUT}`(11 §4.2 가산) 뒤 세션을 취소한다. 깨어난 에이전트는 Hello로 다시 붙는다.
- 흔들림: 10분 안에 STALE·BUSY 구간이 5번 이상이면 WARN 사유 `liveness_flap`을 마지막 구간 뒤 10분 동안 단다(`warn_flags` 닫힌 목록에 가산). 상태 이벤트는 인스턴스당 시간당 30건 상한, 넘친 전이는 `argos_session_state_events_suppressed_total`로 센다.
- 서버 기동: `startup-grace` 동안 세션이 없는 인스턴스는 판정하지 않고 저장된 상태를 보인다. 지나도 재접속이 없으면 STALE을 거치지 않고 DOWN(`no_reconnect_after_restart`).
- 수집 중단 구간(D-18): 비정상 생존 상태(STALE·BUSY·DOWN)의 연속을 한 구간으로 본다. STALE 또는 DOWN을 포함하고 길이 ≥ `outage-min`이면 `outages[]`(사유 `session_lost`, 시작 = 구간 시작). BUSY만으로 된 구간은 앱 정지이므로 `pauses[]`(14, 가산)에 넣는다. 위 '수집 중단 구간' 항목의 STALE 전이 규칙은 이 규칙으로 바뀐다. `agent_bye`·`server_down`은 그대로.
- 죽은 인스턴스는 수집 중단이 아니다(ADR-0011 C-345 (4)): 구간은 첫 DOWN 전이(`agent_bye` 제외)에서 끝난다. 'Bye 없이 죽은 인스턴스'가 앱 화면 전체를 끝없이 빗금 치던 문제를 막는다. 다만 DOWN 뒤 **같은 에이전트 프로세스**가 돌아오면(UP·WARN 전이 사이에 그 인스턴스의 `start` 이벤트가 없음: 네트워크 분할·VM 일시 정지) 살아 있던 것이므로 구간은 예전처럼 그 재접속까지 이어진다. DOWN 뒤 `start` 이벤트(새 프로세스 = 재시작)가 오면 DOWN에서 끝난 채로 둔다. `start` 이벤트는 구간을 열지 않는다. 보관된 인스턴스는 `instances.archived_at`에서, 지워진 인스턴스(이벤트는 남고 `instances` 행은 없음)는 마지막 상태 이벤트에서 구간을 닫는다(보관은 상태 전이 없이 추적을 끝내므로 DOWN 전에 보관하면 구간이 영영 열려 있었다). 범위 끝에 걸친 구간은 범위 뒤 첫 상태·`start` 이벤트를 함께 읽어 정하므로(인스턴스당 1행), 짧은 범위와 긴 범위의 빗금이 같다. 인스턴스가 DOWN인 채로 돌아오지 않은 동안 구간은 DOWN에서 끝나 보이고, 같은 프로세스가 나중에 돌아오면 그때부터 재접속까지로 보인다. 입력은 `CatalogRepository#stateEvents`(범위 안 `state`·`start`, 범위 앞 마지막 `state`, 범위 뒤 첫 `state`·`start`, 보관·삭제 표지, 서버 `start`·`stop`), 규칙은 `api.events.Outages`(T-SV-840~845).
- 알림(§5): `instance_down`은 DOWN 전이로 FIRING, UP·WARN으로 RESOLVED(이전과 같다). 이벤트 규칙(`instance_state`)도 규칙의 `for`를 따른다(기본 0 = 즉시, 운영자가 `30s` 등으로 짧은 끊김 알림을 줄일 수 있다). 새 이벤트 지표 `instance_busy`(BUSY = 1)와 템플릿 `instance_busy`(§5.6). STALE은 알리지 않는다. 경고 워밍업(`warmup_grace`)은 세션이 있는 인스턴스의 지표 규칙에만 적용되므로(DOWN은 세션 없음) 이벤트 규칙과 무관하다. Bye 유예 5분은 그대로다.
- 부하: heartbeat 5,000 인스턴스 × 0.2/초 = 초당 1,000건(메시지 약 100B, PG 쓰기 없음: `instances`는 60초마다), 1초 훑기는 5,000 비교. 서버 재기동 뒤 재접속 몰림은 새 에이전트 8초 상한 + 지터(10 §20.3)로 퍼진다(부하 시험 재기동 장면, 18 A.28).

### 4.3 인스턴스 이름·보관

- 이름 우선순위: 설정 `app.instance` → `InstanceUpdate.instance_name`(`host:port`) → Hello의 `host:pid`. 포트 확정 전에 들어온 데이터는 같은 instance_id로 이어진다(이름만 갱신).
- 이름 병합(재기동 연속성, 11 §5, C-158 (2)): 임시 이름 `host:pid`로 등록한 세션의 `InstanceUpdate`가 준 `host:port`가 같은 앱의 다른 인스턴스(살아 있는 세션 없음, 재기동 전의 같은 JVM)의 이름이면, 서버가 그 세션을 `SessionClose`(reason `UNSPECIFIED`, 재시도 0)로 닫고 임시 인스턴스를 상태 이벤트 없이 보관한다. 에이전트는 현재 이름을 담은 Hello로 바로 재접속해 기존 instance_id로 이어진다. 병합은 서버만으로 하며 프로토콜·에이전트 변경은 없다(`argos_collector_sessions_closed_total{reason="instance_merged"}`). 전용 종료 사유 `INSTANCE_MERGED`는 다음 프로토콜 개정 후보다(C-215 (3)). 같은 이름의 인스턴스에 살아 있는 세션이 있으면 병합하지 않고 이름 충돌로 둔다.
- `argos.instance.archive-after=7d` 미접속 → `archived = true`(목록 기본 숨김), `argos.instance.purge-after=30d` → 행 삭제(ClickHouse 데이터는 TTL에 맡김).

### 4.4 등록 정책 (F-S30)

`argos.agent.auto-register.<env>`(기본 `default: true`, 운영자가 `prod: false` 권장).

토큰 범위(C-155, 06 SEC-01): 토큰의 앱을 **홈 앱**이라 하고, 토큰이 쓸 수 있는 앱은 홈 앱과 홈 앱에서 자동 등록된 env 변형 앱(`apps.registered_from_app_id = 홈 앱`)뿐이다. `hello.app_name` ≠ 홈 앱 이름이거나, (name, env) 앱이 있는데 홈 앱도 그 변형도 아니면 `PERMISSION_DENIED` + `APP_MISMATCH`(재시도 0). (name, env) 앱이 없으면 auto-register가 켜져 있고 홈 앱의 변형이 8개 미만일 때 `registered_from_app_id = 홈 앱`으로 만든다(상한 판정은 홈 앱 행을 잠가 동시 Hello에도 정확, 상한 도달은 `argos_collector_rejected_total{reason="app_variant_limit"}`). env는 자르지 않고 32자를 넘으면 거부한다. 토큰을 회전해도 홈 앱이 같아 변형 앱을 계속 쓰고, 홈 앱이 지워지면 변형 앱은 자기 토큰으로만 쓴다(`ON DELETE SET NULL`).

auto-register가 꺼진 env이거나 변형 상한에 이른 미등록 (name, env) Hello는 `pending_registrations`에 (name, env, host, 시도 횟수, 마지막 시각, `home_app_id`(PG V004)) upsert 후 `APP_NOT_REGISTERED, retry_after 300`. 관리자 승인 → 홈 앱의 변형 앱 생성(`registered_from_app_id = home_app_id`, 관리자 승인은 변형 상한을 받지 않는다) → 같은 토큰의 다음 재시도에 수락(새 토큰 없음). 승인 대기 목록은 1,000건 상한(초과 시 가장 오래된 것 교체).

### 4.5 JVM 비정상 종료 보고 (F-A38, ADR-0010 C-282 (2))

세션 스트림의 `CrashReport`는 `LimitsChecker`(본문 256 KiB·요약 1 KiB·이름 256 B, 경로 구분자 없는 파일 이름)를 지나면 `CrashReportSink`(`CrashReportService`)로 간다. 서비스는 받은 스레드를 막지 않도록 작업 스레드 하나(`argos-crash-reports`, 큐 64, 넘치면 버림: 다음 에이전트 기동이 다시 보고)에서:

1. 지문 (instance_id, file_name, file_size, file_mtime)이 이미 있으면 아무것도 쓰지 않는다(중복 제거).
2. 본문(UTF-8)을 gzip 후 `EnvelopeCipher`로 봉투 암호화(AAD `crash_reports:body_enc:<id>`, `SecretField.CRASH_REPORT`, 명령 결과와 같은 방식, 16 §8.3). 마스터 키가 없으면 저장하지 않고 WARN.
3. 한 트랜잭션에서 PG `crash_reports`(V021) 행과 `events` 행 `type = 'crash'`(title `JVM crash`, detail `{crash_id, file_name, pid, summary}`, 시각 = 충돌 시각: 파일의 `Time:`, 없으면 수정 시각, 서버보다 5분 넘게 미래면 서버 시각)를 쓴다.
4. 보존: 매일 수신 후 90일 지난 행을 지운다. 앱·인스턴스 삭제는 CASCADE.

조회(14 §4.10): 목록은 viewer 이상·앱 범위(C-276), 본문은 운영자 이상이며 복호화할 때마다 `SENSITIVE_VIEW`(type `crash_report`) 감사. 알림 지표 `jvm_crashes`(§5)는 윈도 안의 충돌 시각 행 수를 센다. `argos-admin secrets rekey`·`secrets verify`가 이 열도 다룬다.

### 4.6 엔터티 카탈로그 (ADR-0011 C-288·C-289·C-295 (1)·C-301)

패키지 `io.argos.server.entity`. 계약 `entity.api`의 `EntityRegistry`·`EntityAccess`는 `EntityCatalog` 하나가, `EntityAliases`는 `EntityAliasService`가 구현한다. 저장은 PG V028(13 §12).

- **메모리 모델**: 엔터티·출처별 상태(source, first/last seen, 태그)·관계(양방향 색인)·별칭·조직 배정을 읽기-쓰기 락 하나 뒤에 둔다. 읽기(`find`·`matching`·API·가시성)는 PostgreSQL에 가지 않는다. 뷰(`EntityView`)는 엔터티 변경 또는 카탈로그 세대(관계·문맥·배정 변경)가 바뀔 때만 다시 계산해 캐시한다.
- **기동**: 시작 단계 `entity-catalog`(LISTENERS, `bootstrap-apps` 다음·`grpc-collector` 앞)가 문맥(앱·인스턴스·조직·조직 담당 앱·구성원)과 V028 전체를 읽어 올리고, 쓰기 스레드와 동기화 스케줄러를 시작한다. 읽기 실패는 기동을 막지 않는다(WARN 1줄, 빈 카탈로그로 시작해 재조정이 다시 읽음).
- **쓰기(write-behind)**: 생산자 호출은 메모리만 바꾸고 변경을 대기열에 둔다. `argos-entity-writer`가 1초마다 대기분을 한 트랜잭션으로 쓴다(엔터티 삭제 → 엔터티 → 출처 → 태그 교체 → 관계 삭제 → 관계, `last_seen`은 큰 값 유지). 실패한 배치는 더 새로운 변경 아래로 되돌리고 5초부터 60초까지 지수 백오프, WARN은 분당 1줄. 대기분이 10만 행을 넘으면 그 배치는 버리고(`argos_entity_dropped_total{reason="write_backlog"}`) 다음 재조정이 메모리 상태를 다시 쓴다. 내용이 같고 시간만 바뀐 갱신은 엔터티·출처·관계마다 5분에 한 번만 쓴다(Hello·수집 주기마다 호출해도 쓰기 부하가 없다).
- **생산자**:
  - 에이전트 Hello(`HelloService` → `SessionStartListener`, gRPC 스레드, 메모리만): `service`(`app:<app_id>`)·`instance`(`instance:<instance_id>`)·`host`(호스트 이름 소문자·끝 점 제거, `unknown`·공백·호스트 이름에 없는 문자는 호스트 없음)와 `instance_of`·`runs_on`. 다른 호스트로 옮긴 인스턴스는 옛 `runs_on`을 지운다.
  - `db_target` 사전 항목(`DictionaryResolver` → `DbTargetListener`, 사전 상한 판단 전, 메모리만): `vendor://host:port/name`을 `DbTargets`로 읽어 `database`(출처 `discovery`)와 `service uses database`. 업체는 PostgreSQL·MySQL(MariaDB)·SQL Server·Oracle 넷만, 포트 없으면 업체 기본, Oracle은 서비스 이름(대문자)을 정체성에 넣고 나머지 업체의 논리 DB는 넣지 않는다. 루프백 호스트(localhost·127/8·::1)는 보낸 인스턴스의 호스트로 바꾸고, 모르면 엔터티를 만들지 않는다(서로 다른 서버를 "localhost" 하나로 합치지 않음). 등록 전에 별칭을 먼저 푼다(C-301): 별칭(두 번째 호스트 이름, Aurora·RDS 클러스터·리더 엔드포인트)은 언제나 그 엔터티로 센다. 앱당 데이터베이스 ≤ 200(넘으면 버리고 `app_database_limit`로 계수).
  - 통합 실행기(C-295 (4)): `upsert`(출처 `integration`)·`relate`(`member_of` 등)·`EntityAliases.addAlias`.
- **재조정(`argos-entity-sync`)**: 15초마다(그리고 문맥에 없는 인스턴스의 Hello 뒤 약 1초에 한 번 더) 문맥을 다시 읽고(계산 태그·가시성; 그 전까지 새 인스턴스의 `service`·`env` 태그는 Hello가 등록한 서비스 엔터티에서), 기동 직후 한 번(V028 전에 있던 앱·인스턴스·`db_target`의 일회 backfill)과 10분마다 재조정한다: PG에서 카탈로그를 다시 읽고(다른 서버 노드가 쓴 것), 살아 있는 앱마다 `service`, 인스턴스 행마다 `instance`·`host`·관계를 그 행의 마지막 확인 시각으로, `db_target` 행(최근 순 ≤ 20,000, 부분 색인 `ix_dictionary_db_target`)마다 `database`·`uses`. 앱이 지워졌거나 인스턴스 행이 없어진 `service`·`instance`는 관계와 함께 지운다(이름이 바뀐 앱: 앱 삭제 뒤 같은 이름으로 다시 등록되면 새 `app_id`의 새 엔터티). 루프백 `db_target`은 사전에 인스턴스가 없으므로 앱의 호스트가 하나일 때만 푼다.
- **정리**: 하루 한 번, 90일 동안 갱신되지 않은 `agent`·`discovery` 출처 관계와, 그런 출처만 있는 `host`·`database` 중 90일 동안 갱신되지 않은 것을 지운다. `admin`·`integration` 출처, 운영자 태그, 조직 배정, 별칭이 있는 엔터티는 남는다. `service`·`instance`는 앱·인스턴스 행을 따른다(앱 목록과 어긋나지 않게).
- **계산 태그**(예약 키, 생산자·운영자 값은 받지 않음): `env`(서비스·인스턴스는 앱, 호스트는 인스턴스들의 환경이 하나일 때, DB는 생산자 값), `service`·`instance`·`host`·`version`(인스턴스 `version_tag`), `db_vendor`·`db_instance`(정체성의 `host:port[/SERVICE]`)·DB의 `host`, `team`(서비스·인스턴스는 `team_apps`의 앱·그룹, 호스트는 그 위 인스턴스들의 조직 합, DB는 `team_entities`와 소속 클러스터의 배정). 조직 여럿은 뷰에서 이름순 `", "`로 잇고 `matching`·`team` 필터는 각각을 맞춘다. 생산자 태그는 discovery < agent < integration < admin 순으로 덮는다.
- **가시성(`EntityAccess`, C-289, 16 §7.11)**: `all` 범위는 전부. `listed`는 볼 수 있는 앱의 서비스·인스턴스, 그 인스턴스의 호스트, 볼 수 있는 서비스가 쓰거나 자기 조직에 배정된 DB, 그런 DB와 `member_of` 한 단계로 이어진 클러스터·멤버.
- **상한**: 엔터티 50,000(넘는 새 엔터티는 버리고 `entity_limit`로 계수), 관계 200,000, 출처당 태그 32, 엔터티당 운영자 태그 32·별칭 20, 조직당 DB 200, API 목록 200·관계 1,000.
- **자기 메트릭**(9.4): `argos_entity_catalog_entities{kind}`, `argos_entity_catalog_relations`, `argos_entity_catalog_pending`, `argos_entity_dropped_total{reason}`, `argos_entity_tags_dropped_total{reason}`, `argos_entity_write_failures_total`.

## 5. 알림 엔진

### 5.1 규칙 모델

```yaml
rule:
  id: uuid
  name: "p95 latency"                 # ≤ 128
  enabled: true
  env: [prod]                          # 비면 전체
  target: { type: app | instance | service | ext_host | server | slo | metric, ids: [...] }   # server = 자기 규칙, slo = SLO 하나(5.10), metric = 범용 메트릭 쿼리의 그룹(5.13)
  kind: HTTP                           # HTTP | BATCH (D-20). server 규칙은 무시
  metric: response_time_p95            # 5.3 지표 목록
  window: 1m                           # 평가 창
  for: 5m                              # 지속 시간
  evaluation_unit: app | instance      # 인스턴스별이면 상태 머신이 인스턴스마다
  condition: { operator: ">=", warn: 3000, critical: 10000 }   # warn 생략 가능
  recover: { threshold: 2000, for: 2m }
  min_samples: 20                      # 창 안 요청 수 미만이면 평가하지 않음(요청 지표만)
  no_data: ignore | warn | critical    # 요청 지표 기본 ignore
  warmup_grace: 3m                     # 인스턴스 process_start 후 제외
  active_time: [{ days: [MON..SUN], from: "00:00", to: "24:00" }]
  mute_schedules: [{ cron: "0 2 * * *", duration: 2h, reason: "nightly batch" }]
  channels: { warn: [ch-slack-ops], critical: [ch-slack-ops, ch-webhook-sms] }
  renotify_interval: 30m
  runbook_url: "https://..."
  message_template: "..."              # 허용 변수만(SEC-39), labels.<key> 포함(C-274)
  template_id: "p95_latency"           # 기본 템플릿에서 만든 경우(F-S24 차이 표시용)
  labels: { team: payments }           # 규칙 자체 라벨 ≤ 10(키 [a-z_][a-z0-9_]{0,31}, 내장 이름 예약, 값 1~64자). 5.8
  query:                               # metric: metric_query만(5.13, ADR-0011 C-295 (3))
    name: argos_integration_status     # 범용 메트릭 이름
    filters: { db_vendor: [postgresql] }   # 키 ≤ 20, 값 1~32개
    time_aggregation: last             # 창 안 시리즈별: avg|min|max|sum|last
    space_aggregation: max             # 그룹 안 시리즈 사이: avg|min|max|sum|count
    group_by: [db_instance]            # ≤ 4, 그룹마다 알림 단위 하나(≤ 500)
```

저장은 PG `alert_rules`(JSONB `spec` + 인덱스 컬럼 app·env·enabled). 변경 이력은 `alert_rule_history`(13 §12, C-111 (3)). 스키마 검증은 JSON Schema(14 문서가 공개).

### 5.2 지표 공급 (`MetricProvider`)

| 공급자 | 지표 | 소스 | 지연 |
|---|---|---|---|
| `WindowProvider` | 요청 지표(TPS, p50/p95/p99, 에러율, Apdex, 외부 호스트별 p95·에러·타임아웃 비율, 배치 경과) | 수집 파이프라인이 유지하는 메모리 윈도: (app, env, kind, [service|instance|host]) × 1초 버킷 15분 링. 백분위는 창 안 샘플의 `HdrHistogram` 병합 | 실시간 |
| `CounterProvider` | 힙·GC·스레드·Tomcat·풀·시스템·에이전트 드롭 | 최근 15분 메모리 링(5초 격자) | 실시간 |
| `RegistryProvider` | 인스턴스 상태, 액티브 수, 에이전트 버전 | `SessionRegistry` | 실시간 |
| `ClickHouseProvider` | window > 15분인 모든 지표 | `*_1m` 롤업 쿼리(`argos_reader`) | 적재 지연 포함 |
| `SelfProvider` | 서버 자기 지표(적재 지연, 디스크, parts, 채널 실패, 인증서·토큰 만료) | Micrometer 레지스트리 | 실시간 |
| `LogErrorsProvider` | `log_errors`(분당 ERROR 로그 줄, C-280) | ClickHouse `logs`(`argos_reader`, 창 평균) | 적재 지연 포함 |
| `JvmCrashesProvider` | `jvm_crashes`(창 안의 JVM 비정상 종료 보고 수, C-282 (2)) | PostgreSQL `crash_reports`(충돌 시각 기준, 10초 캐시) | 다음 에이전트 기동 약 1분 뒤 |
| `SloMetricProvider` | `slo_burn_rate`·`slo_budget_remaining`(C-285 (9), 5.10) | `SloEvaluator`의 메모리 스냅샷(1분마다 `*_1m`·`*_1h` 롤업에서 계산, 평가 스레드에서 쿼리 없음). 5분 넘게 갱신되지 않은 값·모르는 SLO·지원하지 않는 창은 unavailable(상태 유지) | 최대 1분 + 적재 지연 |

### 5.3 지표 목록 (F-S31)

`response_time_p50|p95|p99`, `tps`, `error_rate`, `apdex`, `active_transactions`, `active_ratio_to_max_threads`, `jvm_heap_used_ratio`, `jvm_old_gen_after_gc_ratio`(가능 시), `jvm_gc_pause_ratio`(pause만, D-25), `jvm_threads_live`, `tomcat_threads_usage_ratio`, `jdbc_pool_waiting`, `jdbc_pool_usage_ratio`, `ext_call_p95{host}`, `ext_call_error_ratio{host}`, `ext_call_timeout_ratio{host}`, `batch_elapsed_seconds{job}`, `system_cpu_ratio`(컨테이너 한도 기준), `system_memory_ratio`, `system_disk_usage_ratio`, `argos_agent_dropped_total`, `argos_server_dropped_total`, `argos_server_ingest_lag_seconds`, `argos_server_disk_usage_ratio`, `argos_notification_failures_total`, `argos_server_tls_cert_expiry_days`, `agent_token_expiry_days`, `instance_state`(DOWN 판정), `error_group_new`(S), `log_errors`(분당 ERROR 로그 줄, 로그 수집을 켠 앱만, C-280), `jvm_crashes`(창 안의 JVM 비정상 종료 보고 수, C-282 (2)), `slo_burn_rate`(SLO 대상, 단위 factor ×, 규칙 창 1h·6h·24h와 그 1/12 짧은 창 중 작은 값, C-285 (9)), `slo_budget_remaining`(SLO 대상, 비율, 규칙 창 미사용), `metric_query`(범용 메트릭 쿼리, 대상 `metric`, 단위 number = 질의한 메트릭의 단위, 5.13), 가산(JENNIFER P0, 5.14): `instance_busy`(BUSY 판정, 이벤트 규칙), `jdbc_connection_leaks`·`jdbc_commit_missing`·`jdbc_statement_leaks`·`jdbc_fetch_excess`(창 안의 JDBC 자원 문제 수, 인스턴스·앱 단위, 단위 count), `jdbc_connections_held_long`(지금 임계를 넘어 쥔 커넥션 수, 풀 라벨, 5초). 템플릿 `jvm_crash`('JVM crash', `jvm_crashes` ≥ 1, 10분 창, 인스턴스 단위)는 `applies_when: manual`이라 권장 규칙 일괄 적용에서 빠지고(`manual_only`) 고를 때만 만든다.

### 5.4 평가 루프와 상태 머신

- `argos-alert-eval` 1 스레드, 10초 주기(`argos.alert.evaluation-interval`). 규칙 × 평가 단위(앱 또는 인스턴스)마다 `AlertState`를 메모리에 두고 PG `alert_states`에 전이만 기록한다.
- 평가: 활성 시간대·규칙 자체 음소거 일정(`mute_schedules`) 밖이면 skip(상태 유지). 대상 인스턴스가 `warmup_grace` 안이면 skip. `min_samples` 미만이면 skip(요청 지표). 값 없음 → `no_data` 정책. 1회 음소거(`/alerts/mutes`)와 점검 시간은 평가를 멈추지 않고 통지만 보류한다(5.12, ADR-0010 C-285 (2)).
- 전이:

```
OK ──(조건 참)──▶ PENDING ──(for 지속)──▶ FIRING ──(ACK)──▶ ACKED
 ▲                  │(조건 거짓)             │                    │
 └──────────────────┘                        │(recover 조건 recover.for 지속)
 ◀────────────── RESOLVED ◀──────────────────┴────────────────────┘
어느 상태 ──(no_data=warn|critical)──▶ NO_DATA ──(데이터 복귀)──▶ 이전 상태 재평가
```

- 2단계: `critical` 충족이면 심각, 아니고 `warn` 충족이면 경고. FIRING 중 심각도 상승은 즉시 재통지, 하강은 다음 renotify 때 반영.
- 복구 임계치(히스테리시스): `recover.threshold`를 `recover.for` 동안 만족해야 RESOLVED. 없으면 `condition` 거짓이 `for/2` 지속.
- 재알림: FIRING 유지 중 `renotify_interval`마다. ACKED면 중지, RESOLVED는 항상 전송.
- NO_DATA: 요청 지표는 기본 ignore(저트래픽 오탐 방지). `instance_state` 규칙은 상태 머신이 아니라 레지스트리 전이 이벤트로 직접 FIRING/RESOLVED.
- 그룹핑: `Grouper`가 (app, env, severity) 단위로 30초(`argos.alert.group-window`) 모아 한 통지로 합친다(최대 20건, 초과는 "외 N건"). 통지 정책이 더한 채널은 정책마다 그 `group_by` 라벨 값으로 따로 묶는다(5.8).
- 억제(5.8): 통지만 보류하고 상태 전이·`alert_events`는 그대로 쓴다. 보류한 전이의 행에 `inhibited_by`(원인 발화의 이벤트 id).
- 보류 판정은 한 곳(`AlertEngine.hold`)이 한다: 점검 시간(5.12)이 먼저, 그다음 억제. RESOLVED는 그 발화의 통지가 나갔을 때만 보낸다(점검·억제 중 시작해 그 안에서 끝난 발화는 조용히 끝남).

### 5.5 통지

| 구성 | 설계 |
|---|---|
| 템플릿 | 변수: `app`, `env`, `instance`, `service`, `host`, `metric`, `value`, `threshold`, `severity`, `duration`, `started_at`(서버 TZ + UTC 오프셋), `link`(딥링크, 발화 시각 ±15분 고정, 필터 적용), `runbook`, `rule`, `ack_link`(그 알림의 ACK 대화상자 `/alerts?alert=<id>&action=ack`, RESOLVED에는 없음, C-285 (3)), `group`(`metric_query` 알림의 그룹 `key=value, …`, 그 밖에는 없음, ADR-0011 C-295 (3)), `labels.<key>`(통지의 라벨, C-274). 그 외 변수 참조는 저장 시 422(SEC-39). 수집 원문은 변수로 제공하지 않는다 |
| 채널 | `EmailChannel`(SMTP STARTTLS 기본·인증서 검증, 끄기는 플래그+WARN), `SlackChannel`(Incoming Webhook, 목적지 검증 적용), `WebhookChannel`(JSON `{schema_version:1, alert:{…}, link}`, `X-Argos-Signature: t=<unix>,v1=<hmac-sha256(t + "." + body)>`, 채널별 서명 키). 가산 채널 `TeamsChannel`·`TelegramChannel`·`SnmpTrapChannel`·`TemplatedWebhookChannel`은 5.14.2(C-315~C-318) |
| 목적지 검증(SEC-51) | `DestinationValidator.validate(url)`: ① 스킴 https(또는 `allow-http`) ② 호스트의 모든 A/AAAA 해석 ③ 하나라도 거부 대역(127/8, ::1, 10/8, 172.16/12, 192.168/16, 169.254/16, fe80::/10, fc00::/7, 224/4, ff00::/8, 169.254.169.254, 서버 자신의 모든 주소)이면 거부, 단 `allow-cidrs`에 있으면 통과 ④ 전송은 해석한 IP에 고정 연결(`Host` 헤더 유지, 커스텀 `Dns` 리졸버) ⑤ 리다이렉트 미추종 ⑥ 타임아웃 연결 2초·읽기 3초 ⑦ 응답 본문 폐기, 상태 코드만 기록. 저장·테스트 전송·실제 전송 모두 같은 경로 |
| 재시도·실패 | 전송 실패 3회(1s·5s·30s) 후 `notification_deliveries{status=failed}`. 채널 연속 실패 3회 → 채널 상태 `failing` + 다른 활성 채널 전부로 자기 알림 `channel_failure`(심각) + 관리 배지(F-S27) |
| 비밀값 | 웹훅 URL 전체·SMTP 비밀번호·서명 키는 `EnvelopeCipher`로 암호화 저장, API는 `https://hooks.slack.com/****`로 마스킹 반환(SEC-52) |
| 이력 | `alert_events`(전이, 억제로 보류했으면 `inhibited_by`), `notification_deliveries`(채널별 결과·응답 코드·재시도 수, 정책 채널이면 `policy_id`). 1년 보존 |
| 웹훅 라벨 | 본문 `alert.labels`(모든 항목에 같은 값인 라벨)와 `items[].labels`(항목의 라벨 전부)를 더한다. `schema_version` 1 유지(가산, C-274 (5)) |
| 통지 표지(C-285) | 항목 `items[].notice`(`after_maintenance`·`ack_expired`·`escalation`, 없으면 생략), `items[].repeat`(재통지 n회째, 0이면 생략), `alert.escalation_step`(에스컬레이션 단계 1~3), 최상위 `ack_link`(RESOLVED 외). 메일 본문 끝에 `Acknowledge: <ack_link>`, Slack에 `<ack_link\|Acknowledge>`. 제목은 표지 이름(`STILL FIRING AFTER MAINTENANCE`, `ACK EXPIRED`, `ESCALATION n`)과 `(repeat #n)`. 모두 가산 |

### 5.6 기본 템플릿 (F-S24)

`DefaultTemplates`는 01 문서 부록 A의 14종과 '멈춘 요청'(C-285 (7), 추천)·'JVM 크래시'(C-282 (2), 수동)·'데이터베이스 상태'(`db_status`, ADR-0011 C-295 (3), 수동·서버 범위, 5.13)를 코드 상수(JSON)로 가진다. 응답 시간 p95·액티브·커넥션 풀·멈춘 요청 템플릿은 `on_fire_capture: thread_dump`이고 앞의 셋은 이 변경으로 버전 2가 됐다(기존 규칙은 '템플릿과 차이'로 보인다). JENNIFER P0 템플릿 5종(JDBC 자원 문제 4·`instance_busy`)은 5.14.1(01 부록 A의 '인스턴스 바쁨' 행은 이 5종에 셈, 14종 셈은 그대로). 앱 등록 시 `apply_recommended_rules = true`(기본)면 앱 범위 규칙을 생성한다(`template_id`, `template_version` 기록). 서버 자기 규칙(디스크·적재 지연·채널 실패·인증서·토큰 만료)은 최초 기동 시 1회 생성. 템플릿 버전이 오르면 관리 화면이 "템플릿과 차이"를 표시하고 운영자가 갱신을 선택한다(자동 덮어쓰기 없음). 배치 템플릿은 앱에 `kind=BATCH` 트랜잭션이 처음 관측될 때 생성한다.

### 5.7 리포트 (F-S12, ADR-0010 C-275)

| 구성 | 설계 |
|---|---|
| 기간(`ReportPeriods`) | 표시 시간대 `argos.server.timezone`(`ARGOS_TZ_DISPLAY`) 기준. 일간 = 그날 0시~다음 날 0시(서머타임 날은 23·25시간), 주간 = 월요일 0시~다음 월요일 0시. 비교 기간 = 바로 앞의 같은 길이 기간(대시보드 `prev`와 같음). 즉시 생성은 끝난 기간만(`day: not_complete`), 시작일이 62일 이내(`day: too_old`, 비교 기간까지 1m 롤업 보존 90일 안) |
| 만들기(`ReportBuilder`) | 새 무거운 쿼리 없이 기존 조회 서비스만: 앱 하나는 `TxSeries`(`app_stat_1m` + 원본 꼬리, DD 병합 p95), 서비스 목록(총 시간 순 500개, Apdex = 서비스별 T의 요청 가중 평균, 상위 5는 요청 30건 이상), SQL·에러 그룹(신규·회귀)·외부 호스트 목록 서비스. 모든 애플리케이션은 전체 현황 템플릿 `overview/apps_*`(앱 ≤ 500, 기간당 1문장). 기간 계획은 분 단위 패밀리(`transactionsMinuteOnly`)라 30·45분 오프셋 시간대도 경계가 정확하다. 추이는 모든 경계가 배수가 되는 가장 큰 간격(1시간·30분·15분)으로 읽어 지역 시간·날짜 버킷으로 더한다(합·건수는 정확, 버킷 백분위는 합칠 수 없어 평균만). 수집 중단 분(D-18 `Outages`, 서버 중단은 한 번만), 알림(첫 FIRING 심각도별·직전 기간 수·상위 규칙 5·평균 확인·복구 시간·기간 끝에 열린 알림, 서버 자기 알림 제외), 배포(최대 50)는 PG에서 |
| 스냅숏(`reports`) | JSON `schema_version: 1`(`ReportBody`, 14 §4.19), ≤ 512 KiB(넘으면 요청 적은 앱 행부터 잘라 `notes.apps_truncated`). 수집 문자열은 이름 512바이트·SQL 2 KiB·메시지 1 KiB로 자르고 제어 문자 치환. 사용자 ID·IP·바인드 값·URL 원문은 넣지 않는다. 보낸 것과 나중에 여는 것이 같다(다시 계산하지 않음) |
| 예약(`ReportScheduler`) | `argos-reports` 1스레드가 매분(정각 + 5초) 활성 예약(앱 삭제된 예약 제외)마다: 최근 발송 시각(`latestDue`)이 24시간 넘게 지났으면 건너뜀(재기동 뒤 24시간 안이면 한 번 보냄), 그 기간을 이미 점유했으면 건너뜀, 빌드 실패 뒤 10분 안이면 건너뜀. 점유는 `UPDATE … SET last_period_from = ? WHERE last_period_from < ?` 한 문장(다중 노드·재기동에도 기간당 1회). 저장 때 최근 발송 기간을 보낸 것으로 표시해 저장 직후 과거 기간을 보내지 않는다. 빌드 실패면 점유를 되돌리고 `last_status = build_failed` |
| 발송(`ReportDelivery`·`PayloadSender`) | 채널마다 `report_deliveries` 1행. 알림과 같은 목적지 검증·IP 고정·서명(`X-Argos-Signature`)·SMTP 정책, 재시도 1s·5s·30s(개발 빌드 `argos.testing.notify-retry-delays`). 이메일 = `multipart/alternative`(텍스트 + HTML, 모든 값 이스케이프, 수집 문자열 ≤ 120자, 이미지·외부 참조 없음, 링크는 `argos.web.public-url`의 리포트 화면만), Slack = 요약 몇 줄 + 링크, 웹훅 = `{schema_version:1, report:{id, kind, app, env, period, kpis, alerts}, link}`. 삭제·비활성 채널은 `dropped`. 리포트 발송은 알림 채널 상태(`failing`)를 바꾸지 않는다. 재기동으로 끊긴 `pending`은 다음 틱이 `failed`(`interrupted`) |
| 정리(`ReportCleanupJob`) | `argos.ops.report-cleanup.cron`(기본 `0 10 4 * * *`, `enabled` 기본 true)에 `argos.retention.reports`(365일)보다 오래된 리포트를 지운다(발송 기록 CASCADE) |
| PDF | 서버에서 만들지 않는다(C-275 (5)). 리포트 화면의 A4 인쇄 스타일 + 브라우저 인쇄 |

### 5.8 라벨 라우팅·억제 (ADR-0010 C-274)

| 구성 | 설계 |
|---|---|
| 라벨(`AlertLabels`) | 통지마다 내장 라벨 `app`(앱 이름)·`env`·`app_group`·`severity`·`rule`(규칙 이름)·`metric`·`target_type`과, 단위에 따라 `instance`·`service`·`host`(통계 차원 이름 = 저장된 대상 이름) + 규칙 자체 `labels`. 수집 원문은 라벨 값이 되지 않는다. 내장 이름은 규칙 라벨 키로 쓸 수 없다(400 `labels.<key>`/`reserved_key`) |
| 일치 조건(`LabelMatcher`) | `=`·`!=`·`in`(값 ≤ 20)·`glob`(`*` 아무 문자열·`?` 한 글자, 1~64자). 정규식 없음(ReDoS·새 의존성 회피). glob은 `*`로 나눈 조각을 앞·뒤는 고정 비교, 가운데는 shift-and 비트 병렬로 왼쪽부터 한 번만 훑어 값 길이에 선형(`GlobPattern`). 통지에 없는 라벨의 조건은 `!=`를 포함해 항상 거짓(C-274 (7): 서버 자기 알림에는 `app`이 없다) |
| 통지 정책(`NotificationPolicy`) | PG `notification_policies`(순서 `position` 0부터 연속, ≤ 100). 정책 = 이름·사용 여부·조건(AND, ≤ 8, 없으면 모든 통지)·채널(≤ 10, 기존 알림 채널)·`continue`(기본 false)·`group_by`(라벨 ≤ 10, 없으면 app·env·severity)·`renotify_interval`(없으면 규칙 값, `0s` 안 함, 그 밖 ≥ 5m). 위에서부터 평가해 처음 일치에서 멈추고 `continue`면 계속. 통지 대상 = 규칙의 심각도별 채널 ∪ 일치한 정책 채널. 같은 채널은 한 번, 처음 이름을 올린 쪽(규칙, 아니면 먼저 일치한 정책)의 채널로 센다. 정책이 없으면 지금과 같다 |
| 묶음 | 규칙 채널은 지금처럼 (app, env, severity) 창. 정책 채널은 (정책, `group_by` 값) 창마다 같은 리딩 에지 규칙(30초). 앱·환경·심각도가 섞인 창의 제목·웹훅 `alert.app`·`env`는 공통 값만(없으면 null), 심각도는 높은 쪽. 통지(`AlertNotification.policyId`)가 정책을 알고 `notification_deliveries.policy_id`에 남긴다 |
| 정책 재알림 | 정책의 `renotify_interval`은 그 정책 채널에서 규칙 간격을 대신한다. 엔진이 (단위, 정책)마다 마지막 통지 시각을 메모리에 두고 평가 때 FIRING(ACKED·억제 중 아님) 단위에 RENOTIFY를 그 정책 채널로만 보낸다. 규칙 간격의 RENOTIFY는 재정의한 정책 채널을 건너뛴다. 이벤트 규칙(`instance_state`·채널 실패)은 지금처럼 재알림 없음. 재기동 뒤 첫 기준은 `last_notified_at` |
| 억제(`InhibitionRule`) | PG `inhibition_rules`(≤ 50). 규칙 = 원인 조건(1~8)·대상 조건(1~8)·같아야 하는 라벨(≤ 10, 둘 다 없으면 같음). 통지가 생길 때(FIRING·ESCALATED·RENOTIFY·NO_DATA 발화) 대상 조건과 맞고, 원인 조건과 맞는 FIRING·ACKED 단위(자기 자신 제외)가 `equal` 라벨 값이 같으면 통지를 보류한다. 상태 머신·`alert_events`·WS `alert` push는 그대로이고 전이 행에 `inhibited_by`(원인 발화의 이벤트 id)를 쓴다. 보류는 `alert_states.inhibited_by`·`firing_notified`(V017)로 재기동 뒤에도 유지. 보류한 통지 수는 카운터 `argos_alert_notifications_inhibited_total` |
| 해제 | 매 평가 끝(`releaseHeld`)에 보류 중이고 아직 FIRING인 단위를 다시 검사해, 억제하는 원인이 더 없으면(원인 RESOLVED·규칙 비활성·억제 규칙 삭제) 한 번 통지한다: 그 발화가 한 번도 통지되지 않았으면 FIRING, 아니면 RENOTIFY. 다른 원인이 여전히 억제하면 그 원인으로 바꿔 기다린다. ACKED는 통지하지 않는다(재알림 없음 규칙). 음소거·활성 시간대 밖이면 다음 평가로 미룬다 |
| RESOLVED | 한 번도 통지되지 않은 발화(`firing_notified = false`)의 RESOLVED는 보내지 않고 행에 `inhibited_by`를 남긴다. 통지된 발화의 RESOLVED는 억제와 관계없이 보낸다(5.4 "RESOLVED는 항상") |
| 제외 | `channel_failure` 자기 알림(5.5, 실패 채널을 뺀 모든 채널)은 라우팅·억제를 타지 않는다. 그 밖의 서버 자기 규칙은 같은 라우팅을 탄다(`app` 조건은 불일치) |
| 미리보기 | `RoutingService.preview`: 규칙(저장 전, `RuleCodec`으로 검증) 또는 라벨 집합 → 규칙의 심각도마다 라벨·일치 정책·최종 채널(출처)·대상으로 삼는 억제 규칙, 엔진에 물어 지금 보류시킬 활성 알림. `instance`·`service`·`host`는 단위마다 달라 요청 `labels`로만 준다. 아무것도 저장·전송하지 않는다 |
| 변경 | 생성·수정·삭제·순서 변경은 트랜잭션 안에서 `alert_policy_history` 행을 쓰고(감사 이벤트 없음, C-274 (6)) 엔진의 `reloadRouting`을 부른다. 엔진은 기동·매분 하우스키핑에서도 다시 읽는다. 저장 형식이 깨진 행은 WARN과 함께 건너뛴다. 정책이 쓰는 채널은 삭제 409(`channel`/`referenced_by_policy`) |

### 5.9 조직·사용자 통지 (ADR-0010 C-284 (5)~(7))

| 구성 | 설계 |
|---|---|
| 조직 통지 설정 | PG `team_notification_settings`(조직당 한 행, 없으면 기본값)·`team_notification_channels`(≤ 10, 순서). 필드: 구성원 이메일(기본 꺼짐)·최소 심각도(`warn`\|`critical`, 기본 warn)·복구 통지(기본 켬). "조직에 알린다" = 그 설정대로 채널과(켜졌으면) 구성원 이메일. 최소 심각도·복구 통지는 담당 서비스 자동 통지와 정책이 조직을 지목한 경우 모두에 적용한다. 조직이 쓰는 채널 삭제는 409(`channel`/`referenced_by_team`) |
| 정책 대상 | 정책 spec에 `teams`(≤ 10)·`users`(≤ 20)를 더한다(가산, 없으면 빈 목록). 저장 시 조직은 존재, 사용자는 삭제되지 않음을 확인(400 `teams`/`team_not_found`, `users`/`user_not_found`) |
| 개인 구독 | PG `user_alert_subscriptions`(사용자당 ≤ 50): 대상 `app`(앱 id)·`group`(앱 그룹, 나중에 든 앱 포함)·`my_teams`(통지 시점에 속한 조직들의 담당 서비스), 최소 심각도, 복구 포함. 저장 때 볼 수 있는 앱만(`app`: `canUserSeeApp`, `group`: 그 그룹의 앱 하나 이상을 볼 수 있음, 아니면 400 `not_found`) |
| 최종 대상 | `RoutingConfig.route(labels, 규칙 채널, Audience, app, app_group, 심각도, 종류)`: 규칙 채널 → 일치 정책마다(채널, 지목 조직의 채널·구성원, 사용자) → 앱을 담당하는 조직(이름순, 설정대로) → 개인 구독. 같은 채널·같은 사용자는 첫 출처로 한 번. 서버 자기 알림(앱 없음)은 담당 조직·구독이 없고 정책 대상만 |
| 사람 스냅샷 | `Audience`(조직·구성원(활성 사용자)·담당 서비스·통지 설정·활성 사용자의 구독)를 엔진 스레드가 들고, 통지 설정·구독 변경·조직 삭제·사용자 삭제 때 즉시, 그 밖(구성원·담당 서비스 변경)은 늦어도 30초(`AUDIENCE_RELOAD_MS`) 안에 다시 읽는다 |
| 묶음 | 사용자 메일은 언제나 앱 하나의 창에 든다: 담당 조직 구성원·구독자는 규칙 채널의 (app, env, severity) 창, 정책 사용자는 (정책, `group_by` 값 + 앱) 창(`GroupKey.people`). 조직 채널은 채널과 같다(담당 조직 채널은 규칙 창, 정책이 지목한 조직 채널은 정책 창). 창 안의 대상은 합집합(채널과 같은 기존 규칙) |
| 발송 시점 확인 | `PersonalMail.plan`: 사용자마다 활성·이메일 있음·(조직 구성원으로 받았으면) 아직 구성원·`AppAccessPolicy.canUserSeeApp`(서버 자기 알림은 관리자 또는 `all`)·허용 도메인을 확인하고, 통지 안에서 같은 주소는 한 번. 건너뛴 사용자는 행 없이 카운터 `argos_alert_user_notifications_skipped_total{reason}`만. SMTP(`argos.alert.smtp.host`)가 없으면 전원 `smtp_not_configured` |
| 주소당 상한 | 주소(소문자 SHA-256)마다 최근 1시간 60통(슬라이딩, 추적 ≤ 1만 주소, LRU). 넘으면 버리고 `rate_limited`, 처음 넘을 때 `channel_failure` 자기 규칙을 가상 채널 `00000000-0000-4000-8000-00000000c284`("Personal e-mail (rate limit)")로 한 번 발화(모든 활성 채널로), 1시간 동안 상한이 없으면 해제 |
| 메일 | 서버 SMTP 설정·TLS 정책·`allowed-recipient-domains`를 채널 메일과 같이 쓰고 주소 하나에 메시지 하나(다른 수신자가 보이지 않음). 본문·제목은 채널 메일과 같다. 재시도 1·5·30초 3회, 채널 상태(failing)에는 들어가지 않는다 |
| 기록 | `notification_deliveries`에 `target_kind`(`channel`·`team`·`user`)·`target_id`(채널·조직·사용자)·`recipient_user_id`(메일만)를 남기고 주소는 남기지 않는다(V024). `policy_id`는 정책 출처. 사람에게 간 메일 행은 `channel_id`가 null |
| 참조 | 정책이 지목한 조직·사용자 삭제는 409 `invalid_state`(detail `team`/`user` `in_use`, 메시지에 정책 이름 ≤ 10개, `NotificationReferences`). 사용자 삭제는 구독을 지운다 |

### 5.10 SLO와 오류 예산 (ADR-0010 C-285 (9))

| 구성 | 설계 |
|---|---|
| 모델 | PG `slos`(V027, `BIGSERIAL` id: 알림 규칙 대상 id와 `alert_states`·`alert_events`의 `target_id BIGINT`에 그대로 들어간다). 이름 1~100자(한 줄, 앱 안에서 대소문자 무시 유일, 409 `already_exists` `name: taken`), 설명 ≤ 1,000자(평문), 앱·선택 서비스(`service_id`, 사전 키, 64비트 비트 그대로 BIGINT)·선택 env(주면 앱의 env와 같아야 한다: 앱은 env 하나, DSN-02-14), SLI `availability`(에러 아닌 요청/전체, `error_count` = 에러율의 에러) 또는 `latency`(임계 이하/전체), 지연 임계 `apdex_t`(`apdex_satisfied`: 도착 때 찍힌 그 서비스의 Apdex T 이하) 또는 `apdex_4t`(`apdex_satisfied + apdex_tolerating`: 4T 이하), 목표 90.00~99.99(소수 둘째 자리), 창 7·28·30일, 담당 조직(선택, 조직 삭제 시 NULL). HTTP만(`kind = 'HTTP'`, 배치·메시지 제외). 상한 전체 500(advisory lock)·앱당 50(400 `limit_exceeded` `slos: too_many`·`too_many_for_app`). 삭제된(soft) 앱의 SLO는 목록·평가에서 빠진다 |
| 계산 | `SloMath`: SLI = good/total, 허용 나쁨 = (1 − 목표) × total, 남은 예산 = 1 − 나쁨/허용 나쁨(음수 = 초과), 소진 속도 = (나쁨/total)/(1 − 목표), 최대 소진 속도 = 1/(1 − 목표). 요청이 없으면 SLI·예산·소진 속도는 null(데이터 없음, 100%가 아님). 상태: 남은 예산 ≤ 0 `exhausted`, < 25% 또는 1시간 소진 속도 > 1 `at_risk`, 그 밖 `healthy`, 창에 요청이 없으면 `no_data` |
| 창 | 모든 창의 끝 = 다음 분의 시작(진행 중인 분 포함). 소진 속도 창 5분·30분·1시간·2시간(24시간 알림의 짧은 창, API 미노출)·6시간·24시간은 `*_1m`에서. SLO 창은 현재 시각의 정시로부터 N일 전 정시부터: 그 전 정시까지는 `*_1h`, 현재 시(時)는 `*_1m`(현재 시의 1h 행은 읽지 않아 이중 계산 없음). 따라서 창은 N일 + 현재 시의 경과분(최대 1시간 더) |
| 평가기 | `SloEvaluator`(`argos-slo`, 60초마다, 첫 실행은 기동 15초 뒤): SLO 수와 무관하게 문장 2개(`slos/minutes`: `app_stat_1m`·`service_stat_1m` 24시간을 창별 `sumIf`로, `slos/hours`: `app_stat_1h`·`service_stat_1h` 30일을 7·28·30일 `sumIf`로; SLO 앱의 `app_id` 정렬 키 접두와 SLO 서비스만 읽고 결과는 앱당·서비스당 한 행, ≤ 5,000행). 결과는 메모리 스냅샷(SLO당 수백 바이트)이고 목록·상세·대시보드 줄·알림 지표가 읽는다. 요청마다 계산하면 SLO·화면마다 문장 2개(목록은 500개)이고 알림 평가 스레드에 쿼리가 들어가므로 택하지 않았다. 스냅샷에 없는 SLO(방금 만들거나 바꾼 것)는 요청 때 한 묶음으로 계산해 넣는다. 실패하면 이전 스냅샷을 두고(`evaluated_at`이 나이를 보인다) WARN은 분당 1줄 |
| 알림 지표 | `slo_burn_rate`: 규칙 창(1h·6h·24h만, 그 밖은 400 `window: unsupported_for_slo`)과 1/12 짧은 창(5분·30분·2시간)의 소진 속도 중 작은 값 → 두 창이 함께 임계를 넘어야 조건이 참(빠름 14.4 = 1h·5분 critical, 느림 6 = 6h·30분 warn). 표본 = 규칙 창의 요청 수(`min_samples` 적용, 요청 지표). 긴 창에 요청이 없으면 no data, 짧은 창에 요청이 없으면 0(트래픽이 멈추면 해소). `slo_budget_remaining`: SLO 창의 남은 예산(규칙 창 미사용, 요청 없으면 no data). 대상 `slo` 규칙은 `target.ids`에 SLO id 정확히 하나(400 `one_slo_required`), 규칙 앱의 SLO여야 하고(400 `slo_not_found`), 소진 속도 임계(warn·critical·recover)는 0 초과·최대 소진 속도 이하(400 `above_max_burn_rate`), 예산 임계는 −1~1(`RuleTargetCheck` 훅, `AlertRuleService`가 모든 생성·수정에서 부른다). 엔진의 평가 단위 키 `slo:<id>`, 대상 이름은 SLO 이름 |
| 소진 속도 알림 만들기 | `POST /slos/{id}/alert-rules`: 빠름(`slo_burn_rate` 1h, critical > 14.4)·느림(6h, warn > 6) 두 규칙을 기존 규칙 서비스(`AlertRuleService.create`: 검증·이력·엔진 재적재)로 만들고 각각 `RULE_CREATED`를 남긴다. 채널 없음(규칙에 더하거나 통지 정책·조직 통지 설정이 보낸다), `for` 0(짧은 창이 소음을 막는다), `min_samples` 20. 같은 창의 소진 속도 규칙이 이미 있으면 `exists`, 임계가 최대 소진 속도를 넘으면(목표 < 93.06%의 빠름) `threshold_above_max_burn_rate`로 건너뛴다 |
| 변경·삭제 | 앱은 바꿀 수 없다(400 `app_id: immutable`). 목표를 바꿔 연결된 소진 속도 규칙 임계가 새 최대 소진 속도를 넘으면 400 `target_percent: rule_threshold_above_max_burn_rate`. 삭제는 연결 규칙(대상 `slo`가 그 id)을 먼저 soft 삭제(`RULE_DELETED`, reason `slo_deleted`)하고 SLO를 지운다 |
| 권한·감사 | VIEWER 읽기, OPERATOR 생성·수정·삭제·알림 만들기. 앱 범위는 `AppAccessPolicy`(보이지 않는 앱의 SLO는 404, 목록에서 빠짐). 조직 필터 `team=<id>\|mine`은 그 조직이 담당 조직인 SLO와 그 조직 담당 서비스의 SLO를 남긴다(보이는 앱과 교집합). 감사 `SLO_CREATED`(필드)·`SLO_CHANGED`(바뀐 필드 전후)·`SLO_DELETED`(필드 + 지운 규칙 id) |

### 5.11 장애 건 (ADR-0010 C-285 (8))

| 구성 | 설계 |
|---|---|
| 모델 | PG V026: `incidents`(번호 `incident_number_seq` → `INC-<n>`, 제목 1~200자 한 줄, 심각도 SEV1 전면 중단·SEV2 주요 기능 장애·SEV3 일부 저하·SEV4 경미, 상태 active·stable·resolved, 지휘자, 선언자, 출처 manual·alert·auto와 출처 알림 이벤트, 시작·stable·해결 시각, 영향 ≤ 2,000자, 고객 영향 시작·끝, 요약·원인·사후 분석 각 ≤ 20,000자), `incident_apps`(≤ 20), `incident_channels`(선언 때 고른 채널 ≤ 10, 순서), `incident_alerts`(연결 알림 ≤ 500: FIRING 이벤트 `alert_events.id`·`ts`, 규칙, 앱, `auto`), `incident_timeline`(노트 ≤ 1,000개·각 ≤ 4,000자, 자동 행 ≤ 2,000개: declared·status·severity·commander·apps·alert_attached·alert_detached·notification, `detail`은 id·열거 값·건수만). 상한은 쓰기 트랜잭션 안에서 확인하고(진행 중 100건은 advisory lock `argos.incidents.open`, 나머지는 장애 행 잠금), 넘으면 400 `limit_exceeded`(`incidents: too_many_open`·`notes: too_many`·`alerts: too_many`·`app_ids: too_many`·`channel_ids: too_many`) |
| 상태 | `IncidentRules.transition`: active ↔ stable, active·stable → resolved, resolved → active(재개)는 `resolved_at` + 7일까지(경계 포함), resolved → stable은 409 `status: not_allowed`, 기한 뒤 409 `status: reopen_window_passed`. 상태 변경은 `UPDATE … WHERE id = ? AND status = <읽은 값>`(행 잠금)으로 동시 변경을 409 `status: conflict`로 막는다. 재개도 진행 중 100건 상한 안에서만 |
| 보는 범위 | 연결 앱 중 볼 수 있는 앱이 하나라도 있으면 보이고, 앱 없는 장애는 `all` 범위만(`IncidentRules.visible`). 그 밖은 404 `not_found`(C-276). 보이는 장애의 숨긴 앱은 `restricted_apps` 개수로만 알리고 이름·알림·이벤트·명령·증거는 응답에서 뺀다. 수정의 `app_ids`는 보이는 앱 부분만 바꾸고 숨긴 앱은 그대로 둔다. 목록·통계는 `TeamDirectory.visibility(team)`(C-284 (3))을 SQL 조건으로 넣고, 조직 필터가 걸리면 앱 없는 장애는 빠진다. 셸 배지 `GET /incidents/open-count`는 조직 필터를 쓰지 않는다(필터 때문에 장애를 놓치지 않게) |
| 선언 | 직접(목록), 알림 행·고정 알림에서(`alert_event_id`: 그 알림을 연결하고 제목 = 규칙 이름, critical → SEV2, warn → SEV3, 앱·시작 = 알림의 값이 기본값), 자동(`IncidentAlertListener` → `IncidentService.onAlertTransition`). 지휘자 기본값은 선언자이고, 지휘자는 활성 OPERATOR·ADMIN이면서 장애를 볼 수 있어야 한다(`AppAccessPolicy.canUserSeeApp`, 앱 없는 장애는 `all`). 시작은 미래(1분 허용) 불가, 30일 전까지 |
| 알림 엔진 연동 | `AlertTransitionListener`(엔진이 전이 저장 뒤 평가 스레드 밖에서 호출) 구현. 앱 있는 FIRING 전이만 본다. 새 발생(이전 상태가 FIRING·ACKED가 아님)은 그 앱이 연결된 진행 중 장애(active·stable) 모두에 `auto` 연결. `declare_incident = on_critical`이고 critical이면 그 앱의 가장 최근 진행 중 장애 하나에 붙이고, 없을 때만 새 장애를 선언한다(출처 auto, SEV2, 제목 = 규칙 이름, 지휘자 없음, 시작 = 전이 시각, 감사 행위자 system). 경고 → 심각 승격은 진행 중 장애가 없을 때만 선언한다. 같은 JVM 안의 동시 전이는 잠금 하나로 직렬화해 중복 선언을 막는다. 서버 자기 알림(앱 없음)은 자동 연결·선언 대상이 아니다. 자동 연결은 감사하지 않고 타임라인 행으로 남긴다 |
| 타임라인 | `IncidentTimeline.merge`: 자체 행 + 연결 알림의 같은 규칙·대상 전이(`alert_events`, ≤ 1,000) + 연결 앱과 서버의 `events`(≤ 1,000: 배포·설정·킬 스위치·크래시·상태·시작/중지·점검·보존 비상 정리) + 연결 앱 인스턴스의 명령(`commands`, 종류·행위자·상태만, ≤ 500) + 자동 수집 증거(`alert_event_captures` V025, 종류·인스턴스·명령 id·건너뛴 사유, ≤ 500. 표가 없으면 빈 목록) 를 시각 순으로 합친다(≤ 5,000, 넘으면 `meta.truncated`). 읽기 전용 원천의 창은 [시작 − 30분, 해결(또는 지금) + 10분]. 볼 수 없는 앱의 행은 빼고, 서버 자기 알림은 `all` 범위만, 서버 자신의 이벤트(앱 없음)는 모두에게 보인다. 노트 시각은 시작 24시간 전까지 소급, 노트 삭제는 작성자·관리자 |
| 무엇이 바뀌었나 | `IncidentChanges`: [시작 − 60분, 시작]의 배포·설정 변경·킬 스위치·에이전트 재시작(`start` 이벤트 중 인스턴스가 있는 것)·인스턴스 DOWN(`state` 이벤트 to = DOWN)·보존 비상 정리(서버 이벤트)·디스크 알림(지표 `system_disk_usage_ratio`, 서버 디스크 `argos_server_disk_usage_ratio`는 `all` 범위만의 FIRING 시작)만, 가까운 순으로 ≤ 200. 응답 시간·에러율 같은 증상 알림, 서버 시작·중지, 에이전트 중지, DOWN이 아닌 상태 변화는 넣지 않는다 |
| 통지 | `IncidentNotifier`(`argos-incident-notify` 스레드 1개): 선언·심각도 변경·상태 변경 때 커밋 뒤 장애를 다시 읽어 보낸다. 대상 = 선언 때 고른 채널 + 연결 앱을 담당하는 조직의 통지 설정(C-284 (5): 채널, 구성원 이메일). 조직 최소 심각도 critical은 SEV1·SEV2만, 복구 통지 끔이면 해결 통지 제외, 같은 채널은 한 번. 채널 발송은 알림 통지기와 같은 `ChannelVault`·`ChannelSenders`(목적지 재검증·TLS·서명), 구성원 메일은 `PersonalMail`(발송 시점 접근 재확인·주소당 시간당 60통·주소 중복 제거)을 재사용하고, 점검 시간·음소거와 무관하다. 시도 3회(즉시, 5초 뒤, 30초 뒤. 개발 빌드는 `argos.testing.notify-retry-delays`의 앞 두 값). 메시지는 장애 필드만(번호·제목·심각도와 뜻·상태·지휘자·앱 이름·시작·해결·영향 텍스트·링크 `<public-url>/incidents/<id>`), 웹훅 `alert.kind` = `incident`, `alert.labels` = `incident`·`incident_severity`·`incident_status`(schema_version 1 가산). 모든 대상이 끝나면 `notification` 타임라인 행(사유·채널/메일 성공·실패 수·실패 채널 id와 오류 코드). 카운터 `argos_incident_notifications_total{result}` |
| 사후 분석 | `PostmortemWriter`: 초안(요약·영향·고객 영향·타임라인 요약 ≤ 100줄·원인·변경 ≤ 30줄·연결 알림 ≤ 50줄·복구·조치 항목)과 Markdown 문서(필드 표, 영향·요약·원인, 사후 분석 본문 또는 초안, 타임라인·연결 알림·변경). 서버가 만든 문장·운영자 텍스트·이름(앱·인스턴스·버전·규칙)만 넣고 이벤트 제목·상세·명령 결과 같은 수집 텍스트는 넣지 않는다(SEC-39). 내려받기는 `<`·`>`를 이스케이프한 `text/markdown` 첨부(`INC-<n>-postmortem.md`, `Cache-Control: no-store`) |
| 통계 | 볼 수 있는 장애(조직 필터 적용)의 심각도별 최근 30·90일 시작 건수, 그 안에서 해결된 건의 평균 해결 시간(시작 → 해결), 지금 active·stable 수 |
| 권한·감사 | VIEWER 읽기(목록·상세·타임라인·연결 알림·변경·초안·내려받기·통계·배지), OPERATOR 선언·수정·노트·연결/해제·지휘자 목록, ADMIN 삭제. INCIDENT_DECLARED·INCIDENT_UPDATED·INCIDENT_DELETED(16 §11.1, 텍스트는 길이만). 카운터 `argos_incidents_total{event,source}` |

### 5.12 장애 대비: 점검 시간·에스컬레이션·ACK·설정 점검·증거 수집 (ADR-0010 C-285 (2)~(7))

**점검 시간**(`maintenance_windows`, V025, ≤ 200개). 이름 1~100자·사유 ≤ 512자(운영자 텍스트). 범위 = `all_apps`(모든 앱과 서버 자기 규칙, `all` 범위 사용자만) 또는 `app_ids`·`app_groups`·`team_ids`(평가 시점에 조직의 담당 서비스로 풀림) 중 하나 이상 + 선택 `envs`·`instance_ids`·`rule_ids`(목록마다 ≤ 50, 목록 사이 AND, 목록 안 OR). 일정 = 1회(`starts_at`~`ends_at`, 끝 제외, ≤ 30일) 또는 주간(요일 비트, `argos.server.timezone`의 `start_time`, 5~1,440분, 선택 `until` = 마지막 시작일). 주간 발생은 자정을 넘길 수 있고 DST 공백 시각은 공백만큼 뒤로(`ZonedDateTime.of`), 길이는 실제 시간이다(`MaintenanceSchedule`).
- 엔진은 평가마다 창을 읽어 지금 활성인 창의 스냅샷(`MaintenanceCoverage`)을 만든다. 덮인 알림은 평가·전이·이력이 그대로이고 발화·재통지·에스컬레이션·ACK 만료 통지만 보류하며, 보류한 전이의 `alert_events.maintenance_id`에 창 id를 남긴다. 덮인 FIRING 단위는 보류할 통지가 없어도 `alert_states.maintenance_id`로 표시해 둔다.
- 창이 더는 덮지 않으면(자연 종료·지금 종료·삭제·범위 변경, 재기동 뒤에도 `alert_states`로 이어짐) 아직 FIRING이고 ACK 안 된 알림마다 '점검 뒤에도 발생 중' 통지를 1회 보낸다(발화가 창 안에서 시작했으면 첫 통지이므로 kind FIRING, 아니면 RENOTIFY). 억제가 잡고 있으면 억제 해제 때 보낸다. ACKED는 표시만 지운다.
- 창 안의 복구는 그 발화의 통지가 창 전에 나갔을 때만 RESOLVED를 보낸다.
- 지금 종료: 1회 창은 `ends_at = now`, 주간 창은 그 발생 끝까지 `skip_until`(다음 발생은 그대로). `ended_early_at` 기록.
- 이벤트: 발생 시작·끝마다 범위의 앱(현재 풀이, `all_apps`는 앱 ≤ 500개)에 `events` 형식 `maintenance`(detail `{"phase":"start|end","window_id","origin"}`)를 쓰고 `start_event_for`·`end_event_for`로 한 번만 쓴다. 대시보드 차트는 짝지은 띠로 그린다.
- 1회 음소거(`/alerts/mutes`)는 origin `mute`인 1회 창이다(대상 앱 = 자기 앱, 없으면 인스턴스·규칙의 앱, 그것도 없으면 `all_apps`). V025가 기존 `mutes` 행(끝난 지 30일 안)을 옮기고 표를 지운다. 끝난 지 30일 넘은 1회 창과 `until`이 30일 지난 주간 창은 매시간 정리한다.
- 규칙 자체의 `mute_schedules`(cron)는 지금처럼 평가 게이트로 남는다.

**에스컬레이션**(C-285 (3)): 통지 정책 `escalation` ≤ 3단계, 조직 통지 설정 `team_notification_settings.escalation` ≤ 2단계. 단계 = `after_minutes`(5~1,440, 단계마다 증가)·`include_warn`(기본 critical만)·채널 ≤ 10·조직 ≤ 10(그 조직 설정의 채널·구성원 메일)·사용자 ≤ 20. 매 평가 끝에 FIRING이고 첫 통지가 나갔고 점검·억제가 잡지 않은 단위마다, 일치한 정책과 그 알림을 받는 조직(담당 조직·정책이 지목한 조직)의 단계를 시계 기준점(`escalation_base_at`)에서 지연이 지나면 한 번씩 보낸다(그룹 창을 거치지 않음, `alert_states.escalation_sent`에 `p:<정책>:<n>`·`t:<조직>:<n>`). 시계는 발화·ACK 취소·ACK 만료·점검 종료 때 다시 시작하고, ACK·복구·점검이 멈춘다(보낸 단계는 다시 보내지 않음). 전달 기록 `notification_deliveries.escalation_step`.

**재통지 상한**: 규칙 `renotify_max`(0 = 무제한, ≤ 100)와 정책 `renotify_max`(정책 자체 간격의 재통지). 보낸 재통지만 센다(`alert_states.renotify_count`, 정책 몫은 메모리). 항목 `repeat` = n.

**ACK 보강**(C-285 (4)): `expires_in_hours` ∈ {1, 4, 8, 24}이면 `alert_states.ack_expires_at`(ACKED 행 `alert_events.ack_expires_at`). 만료 때 아직 ACKED면 FIRING으로(사유 `ack_expired`) 'ACK 만료' 통지(보류 규칙 그대로). ACK 취소 `POST /alerts/events/{id}/unack`(OPERATOR, 사유 `unacked`, 통지 없음, 감사 `RULE_UNACKED`). 둘 다 재통지·에스컬레이션 시계를 다시 시작한다. 일괄 ACK·음소거는 요청당 ≤ 100, 볼 수 있는 앱만, 항목별 결과(음소거는 (규칙, 앱, env, 인스턴스)마다 1회 창, 같은 대상은 `duplicate`).

**알림 설정 점검**(C-285 (5)): `AlertHealthService`가 요청마다 규칙·엔진 상태·라우팅·조직·채널·SMTP·점검 창·앱을 읽어 발견 사항(kind, severity, 대상, 고칠 화면 경로)을 낸다. 규칙의 받는 곳은 단위 없이 알 수 있는 라벨(app, env, app_group, severity, rule, metric, target_type, 사용자 라벨)로 라우팅해 본다(인스턴스·서비스 라벨 조건만 있는 정책은 일치하지 않은 것으로 본다). 평가 데이터 없음 = 생성 1시간 뒤에도 값이 한 번도 없음(이벤트 규칙·채널 실패 규칙 제외) 또는 NO_DATA 24시간 초과. 전역 객체(채널·정책·조직·SMTP)는 `all` 범위만, 나머지는 볼 수 있는 앱만. 발견 ≤ 500.

**발생 순간 증거**(C-285 (6)): 규칙 `on_fire_capture` = none·thread_dump·thread_dump_and_histogram(서버·SLO 규칙 불가). 단위가 critical FIRING에 들어갈 때(발화 또는 warn→critical 상승) 발화 에피소드당 1회(`alert_states.captured`) 엔진이 `FireCaptureService`(`argos-alert-capture`, 큐 ≤ 200)에 넘긴다. 인스턴스 단위는 그 인스턴스, 그 밖은 세션이 있는 인스턴스 중 최신 액티브 수 순 ≤ 3개. 서버 전체 10분당 ≤ 20건(`CapturePlan.Budget`) 뒤 `CommandRouter.issueAsSystem`(행위자 `system`, `commands.requested_by` NULL, 인스턴스당 동시 1·분당 10·쿨다운 그대로). 히스토그램은 덤프가 끝나 인스턴스에 실행 중 명령이 없을 때(≤ 130초 대기). 시도마다 `alert_event_captures` 행(명령 id 또는 `skip_reason`: no_instance·server_cap·in_flight·rate_limited·cooldown·instance_offline·secret_unavailable·maintenance·error). 점검이 덮은 알림은 `maintenance`로 건너뛴다. 결과 열람은 SEC-97(운영자 이상 + 앱 범위, 히스토그램은 관리자). 보존 30일.

**멈춘 요청 지표**(C-285 (7)): `active_longest_ms`(REGISTRY, ms) = 신선한 5초 액티브 스냅샷에서 규칙 `kind`(HTTP 기본)의 가장 긴 경과. 인스턴스 단위는 그 인스턴스, 앱은 워밍업 제외 인스턴스 최댓값. 스냅샷은 있는데 실행 중이 없으면 0, 스냅샷이 없으면 값 없음. 템플릿 '멈춘 요청': warn 30초·critical 60초·1분 지속·복구 10초·critical에 thread_dump.

**전이 리스너**(교차 레인 계약): 저장된 전이마다 `AlertTransition`(이벤트 id·시각·규칙·앱·env·대상·전후 상태·심각도·`declare_incident == on_critical`)을 `AlertTransitionListener` 빈들에 별도 스레드(`argos-alert-transition`, 큐 ≤ 10,000, 넘치면 버리고 `argos.alert.transitions.dropped`)로 넘긴다. 리스너 실패는 로그만 남기고 평가·통지에 영향이 없다. 리스너는 첫 전이 때 지연 해석한다(엔진에 의존하는 빈 순환 방지).

**카운터**: `argos.alert.notifications.maintenance`, `argos.alert.transitions.dropped`, `argos.alert.captures{outcome=issued|skipped|dropped}`.

### 5.13 범용 메트릭 모니터 (ADR-0011 C-292, C-295 (3))

규칙 지표 `metric_query`는 범용 메트릭 저장소(20 문서 4장)의 쿼리 하나를 평가한다. 대상은 `target.type: metric`(앱 없음·환경 없음·ids 없음, 범위는 쿼리 필터가 정한다)이고, 만들고 고치는 것은 `all` 앱 범위의 운영자만(앱 범위 `listed` 사용자에게는 서버 규칙과 같이 403·목록 제외). 기존 지표 규칙의 동작은 바뀌지 않는다.

- **쿼리**: `query.name`(메트릭 이름), `filters`(키 → 허용 값, 예약 키 `env`·`team`·`service`·`instance`·`host`·`db_instance`·`db_vendor`·`version`은 엔터티 태그, 그 밖은 시리즈 라벨), `time_aggregation`(창 안 시리즈별, avg·min·max·sum·last, 기본 avg), `space_aggregation`(그룹 안 시리즈 사이, avg·min·max·sum·count, 기본 avg), `group_by`(≤ 4). `group_by`에 `app`·`app_group`·`severity`·`rule`·`metric`·`target_type`은 쓸 수 없고(내장 라벨), 규칙 자체 라벨 키가 그룹 키와 같으면 400(`labels.<key>/conflicts_with_group_by`). 창은 1분~24시간(기본 5분).
- **평가**: 60초마다(`AlertEngine.METRIC_QUERY_INTERVAL_MS`) 활성 시간대·자체 음소거 일정 안이면 별도 스레드 2개(`argos-alert-metric`)가 `MetricQueryService.query(쿼리, principal = null)`를 부른다(창 = 지금 이전 `window`, 단계 자동). 결과는 엔진 스레드로 돌아와 그룹마다 값 = 그룹의 단계 값들을 `time_aggregation`으로 다시 모은 값(avg는 값 있는 단계의 평균, last는 마지막 값 있는 단계), 값 있는 단계가 없으면 값 없음(`no_data` 정책). 쿼리가 3분 넘게 답하지 않으면 취소(`query_timeout`). 평가 루프(10초)는 쿼리를 기다리지 않는다.
- **알림 단위**: `group_by` 값 조합마다 하나. 단위 키는 `query`(그룹 없음) 또는 `group:<xxh3 16진 16자>`(값 원문은 `alert_states.group_values`·`alert_events.group_values`, PG V031), 표시 텍스트 `target_name` = `key=value, …`(≤ 256자). 상태 머신·조건·창·지속·no_data·복구·재통지·점검 시간·억제·에스컬레이션·장애 건 연결은 다른 단위와 같은 코드다. 그룹의 `env`는 그룹 값(없으면 쿼리 필터의 `env`가 하나일 때 그 값)이다.
- **라벨·통지**: 그룹 값은 통지 라벨이 된다. `env`·`service`·`instance`·`host` 키는 그 이름의 내장 라벨에, 다른 키(`db_instance` 등)는 규칙 자체 라벨 앞에 더한다(라우팅 C-274의 매처가 그대로 쓴다). `metric` 라벨은 `metric_query`, `target_type`은 `metric`. 템플릿 변수 `metric`은 질의한 메트릭 이름, `group`은 그룹 텍스트, `value`·`threshold`는 결과 단위(`ms`, `%` 등)로. 템플릿이 없으면 기본 메시지 `[{{severity}}] {{rule}}: {{metric}} {{group}} {{value}} (threshold {{threshold}}) for {{duration}} {{link}}`. 딥링크는 알림 이력(앱 없음).
- **사라진 그룹**: 결과에 없는 단위는 값 없음으로 평가한다(`no_data: warn|critical`이면 그룹별 NO_DATA, `ignore`면 상태 유지). `ignore`에서 OK·RESOLVED인 사라진 단위는 기억할 것이 없으니 바로 메모리·`alert_states`에서 지운다. 다른 그룹은 보고하는데 24시간(`METRIC_GROUP_EXPIRY_MS`) 동안 빠진 그룹은 RESOLVED(사유 `target_gone`, 발화·NO_DATA 통지가 나갔으면 RESOLVED 통지)로 끝내고 지운다. 쿼리가 시리즈를 하나도 돌려주지 않으면(메트릭 중단·없는 메트릭) 만료하지 않는다(규칙 상태 `no_series`). 재기동 뒤 만료 시계는 다시 시작한다.
- **쿼리 변경**: 메트릭 이름이나 `group_by`가 바뀌면 그 규칙의 단위는 더는 평가할 수 없으므로 활성 단위를 RESOLVED(`rule_disabled`)로 끝내고 모두 지운다. 필터·집계만 바뀌면 단위를 유지한다. 버전이 바뀐 규칙은 다음 주기에 바로 평가한다.
- **상한**: 규칙당 그룹 ≤ 500(`MAX_METRIC_GROUPS`): 저장소는 마지막 값 내림차순으로 주므로 큰 값 500개를 평가하고 규칙 상태 `group_limit`, 이때는 결과에 없는 단위를 '사라짐'으로 다루지 않는다. 메모리의 단위는 규칙당 ≤ 1,000(넘으면 가장 오래 안 보인 사라진 단위부터 만료). `metric_query` 규칙 ≤ 200: API는 201번째 생성·변경을 400 `limit_exceeded`(`metric/max_metric_query_rules`)로 거부하고, 그래도 넘는 활성 규칙(생성 순)은 상태 `rule_limit`로 평가하지 않는다.
- **오류**: 저장소가 거부한 쿼리(`IllegalArgumentException`)는 `invalid_query`(저장소의 고정 문구 포함), 그 밖의 예외는 `query_failed`(예외 이름만, 메시지는 로그·API에 넣지 않음), 저장소 빈이 없으면 `store_unavailable`, 대기열이 차면 `overloaded`. 오류는 어떤 단위도 바꾸지 않는다(열린 알림이 잘못 RESOLVED되지 않는다). `argos.alert.evaluation.errors`가 늘고 로그는 분당 1줄.
- **규칙 상태**(`AlertEngine.metricRuleStatus()`, 다른 스레드에서 기다림 없이 읽는 스냅샷): `pending`·`ok`·`no_series`·`group_limit`·`rule_limit`·`error`, 오류 코드·문장, 마지막 성공 평가의 그룹 수, 지금 FIRING·ACKED 단위 수, 마지막 성공·시도 시각, 쿼리 소요 ms, 결과 단위. 규칙 API(14 §4.13 `evaluation`)와 규칙 화면이 보인다. 한 시간 넘게 값이 없으면 설정 점검(5.12)의 `rule_no_data`가 잡는다.
- **미리보기**: `POST /alerts/rules/preview`는 같은 쿼리를 요청한 사용자의 principal로(볼 수 있는 엔터티의 시리즈만) 범위 전체에 한 번 부른다. 버킷 = 규칙 창을 분으로 올림, 최소 `days × 1440 / 300`분. 그룹마다 버킷 판정·발화를 계산하고, 마지막 값 상위 20개 그룹의 값과 모든 그룹의 발화(≤ 1,000)를 돌려준다.
- **상태 체크 템플릿** `db_status`('Database status', 수동, 서버 범위): `argos_integration_status`(0 정상·1 경고·2 위험·3 알 수 없음, 엔터티 = DB)를 `db_instance`로 묶어 5분 창 last·항목 사이 max, `>=` 경고 1·위험 2(3 알 수 없음도 위험: 상태를 확인할 수 없음, 21 문서 7장 '≥ 2'), `for` 2분, `no_data: ignore`(대상 삭제 뒤 24시간 경고를 피함. 수집 실행기 자체의 중단은 규칙 상태 `no_series`와 설정 점검이 보인다). 서버 규칙 최초 생성(5.6)에서 빠지고 규칙 편집기의 '템플릿에서 만들기'로만 만든다.

### 5.14 JENNIFER 수준 P0 확장 (2026-12-08, ADR 초안 C-308~C-321)

묶음 전체는 22 §5, 에이전트는 10 §20, 보안은 16 §8.6~8.9, 시험은 18 A.28. 생존 판정은 §4.2.

#### 5.14.1 JDBC 자원 문제 (C-310·C-311)

| 단계 | 설계 |
|---|---|
| Hello | `ServerHello.features`에 `jdbc_issue_step`(11 §4.2). 이 이름이 없는 서버에는 에이전트가 JDBC_ISSUE step을 보내지 않는다 |
| 적재 | `TransactionRecord.jdbc_issue_flags` → `xlog.jdbc_issues UInt8`(ClickHouse 가산 열, 기본 0). `JDBC_ISSUE` step → `profile_step.type` Enum8에 `'JDBC_ISSUE' = 12` 가산(13 §3.2 표, 가산 목록은 13 §3.9), 필드 뜻은 11 §4.3 주석. 에이전트 이벤트 `JDBC_LEAK_SUSPECTED` → 기존 에이전트 이벤트 경로(`events`, 실시간 `event` 토픽) |
| 지표 | 에이전트 counter `jdbc_resource_issues_total{kind,pool}`·gauge `jdbc_connections_held_long{pool}`는 범용 메트릭 경로(3.11)로 저장. 알림 지표(5.3): `jdbc_connection_leaks` = connection_not_closed + connection_held_long, `jdbc_commit_missing`, `jdbc_statement_leaks` = statement_not_closed + resultset_not_closed, `jdbc_fetch_excess`의 창 합(인스턴스·앱 단위), `jdbc_connections_held_long`(5초 last, 풀 라벨) |
| 조회 | 14 §4.8 `GET /apps/{appId}/jdbc-issues`(종류·SQL·풀·서비스별 묶음, `profile_step` type=12 + `xlog.jdbc_issues`), XLog·트랜잭션 검색 필터 `jdbc_issue`, 트랜잭션 상세 step(이름은 사전으로 풂, 획득 스택은 FRAME 사전) |
| 실시간 | XLog push 점에 `jdbc_issues`(비트, 0이면 생략, 가산) |

템플릿(5.6에 더함, 이름은 영어 원본, ko는 i18n):

| id | 이름 | 지표·조건 | 창 / 지속 | 복구 | 심각도 | 적용 |
|---|---|---|---|---|---|---|
| `jdbc_connection_leak` | JDBC connection leak | `jdbc_connection_leaks` ≥ 1(인스턴스) | 5분 / 즉시 | 0, 10분 | 심각 | 권장(JDBC 풀이 보고된 앱) |
| `jdbc_commit_missing` | Uncommitted work returned to pool | `jdbc_commit_missing` ≥ 1(앱) | 5분 / 즉시 | 0, 10분 | 심각 | 권장 |
| `jdbc_statement_leak` | JDBC statements not closed | `jdbc_statement_leaks` ≥ 10(앱) | 10분 / 즉시 | 0, 10분 | 경고 | 수동 |
| `jdbc_fetch_excess` | Excessive JDBC fetch | `jdbc_fetch_excess` ≥ 1(앱) | 10분 / 즉시 | 0, 10분 | 경고 | 수동 |
| `instance_busy` | Instance unresponsive (busy) | `instance_busy`(BUSY 전이) | 상태 모델 / 즉시 | UP 복귀 | 경고 | 권장 |

`jdbc_connection_leak`·`jdbc_commit_missing`은 `on_fire_capture: thread_dump`(C-285 (6)): 쥐고 있는 스레드가 보인다. 이미 있는 앱에는 자동으로 만들지 않고 템플릿 목록에 '새 템플릿'으로 보인다(5.6 규칙).

#### 5.14.2 새 통지 채널 (C-315~C-318)

`ChannelType`에 `TEAMS`(`teams`), `TELEGRAM`(`telegram`), `SNMP_TRAP`(`snmp_trap`), `TEMPLATED_WEBHOOK`(`webhook_template`)을 가산한다(`notification_channels.type` VARCHAR(16) 그대로). 공통 규칙:

| 규칙 | 내용 |
|---|---|
| 목적지 | 운영자가 저장한 목적지만 호출한다(DSN-02-22). 저장·시험 전송·실제 전송·(HTTP) 리다이렉트 응답의 네 지점에서 `DestinationValidator`(5.5, 16 §8.1)를 같은 코드로 지난다. SNMP는 UDP 목적지에 같은 IP 규칙을 쓴다. 허용 대역 키는 `argos.alert.allow-cidrs`(새 공통 키, 이전 `argos.alert.webhook.allow-cidrs`는 별칭. 사내 EMS·SMS 중계기는 보통 사설 대역이라 운영자가 여기에 넣는다) |
| 비밀값 | 아래 표의 '비밀' 필드는 `config_enc`(EnvelopeCipher, AAD `notification_channels:config_enc:<id>`)에만, API·화면은 마스킹 값(16 §8.6). 마스터 키가 없으면 409 `secret_unavailable`(기존과 같다) |
| 재시도 | 1s·5s·30s 3회(기존). HTTP 408·429·5xx·연결 실패·타임아웃만 재시도, 그 밖 4xx는 즉시 실패. 429의 `Retry-After`(Telegram은 본문 `parameters.retry_after`)가 30초 이하면 그 시간을 기다린 뒤 다음 시도, 넘으면 실패. 연속 실패 3회 → `failing`(기존) |
| 본문 | 수집 원문 없음. 변수는 SEC-39 목록(5.5) + 아래 추가 변수. 모든 값은 채널 형식의 이스케이프를 거친다(16 §8.8) |
| 기록 | `notification_deliveries`(기존): HTTP는 상태 코드, SNMP는 0(보냄)·inform 응답의 error-status. 오류 문자열에 URL·토큰·커뮤니티·암호 없음 |
| 시험 전송 | `POST /alerts/channels/{id}/test`(기존)는 고정 견본 값(`kind = test`)으로 실제 형식 그대로 보낸다 |

| 종류 | 설정 필드(비밀은 ★) | 보내는 것 | 성공 판정 | 상한 |
|---|---|---|---|---|
| `teams` | `url`★(Teams Workflows 웹훅 또는 이전 커넥터 URL, https만) | `{"type":"message","attachments":[{"contentType":"application/vnd.microsoft.card.adaptive","content":<Adaptive Card 1.4>}]}`. 카드: 제목 TextBlock(심각도 색), FactSet(앱·env·대상·지표·값·임계·시작·심각도), 항목 TextBlock ≤ 10줄, `Action.OpenUrl`(link·ack_link) | 200·202 | 본문 ≤ 28KB(넘으면 항목을 줄이고 '외 N건') |
| `telegram` | `bot_token`★, `chat_id`(숫자 또는 `@채널`, ≤ 64자), `api_base`(기본 `https://api.telegram.org`, 자체 Bot API 서버 주소로 바꿀 수 있음), `silent_warn`(경고는 무음 통지, 기본 true) | `POST {api_base}/bot<token>/sendMessage` JSON `{chat_id, text, disable_web_page_preview: true, disable_notification}`. `parse_mode` 없음(평문) | 200 + 본문 `"ok":true`(본문은 64KB까지 읽고 `ok`만 보고 버림) | text ≤ 4,096자 |
| `snmp_trap` | `host`, `port`(기본 162), `version`(`v2c`·`v3`), `pdu`(`trap` 기본·`inform`), v2c `community`★, v3 `user`·`auth_protocol`(SHA-256 기본, SHA-224·384·512, SHA-1은 경고와 함께 허용, MD5 거부)·`auth_passphrase`★(≥ 8자)·`priv_protocol`(AES-128 기본, AES-192·256, DES 거부)·`priv_passphrase`★·`security_level`(`authPriv` 기본, `authNoPriv`는 경고, `noAuthNoPriv` 거부)·`context_name`, `base_oid`(기본 아래) | 항목마다 SNMPv2-Trap 또는 InformRequest 1개(≤ 20, 넘으면 요약 1개): `sysUpTime.0`, `snmpTrapOID.0` = `<base>.0.1`(firing)·`.0.2`(resolved)·`.0.3`(test), 변수 `<base>.1.1` eventId, `.2` severity(1 warn·2 critical), `.3` state(1 firing·2 resolved·3 renotify), `.4` app, `.5` env, `.6` target, `.7` rule, `.8` metric, `.9` value, `.10` threshold, `.11` startedAt(ISO-8601), `.12` title, `.13` link, `.14` labels(`k=v;…`), `.15` itemCount, `.16` escalationStep | trap: UDP 송신 성공. inform: 3초 안 응답 error-status 0 | 문자열 OCTET STRING UTF-8 각 ≤ 255B(문자 경계에서 자름), PDU ≤ 1,400B(넘으면 title·labels부터 줄임) |
| `webhook_template` | `url`★, `method`(POST·PUT), `content_type`(`json`·`form`·`text`), `headers`(≤ 10, 이름 `[A-Za-z0-9-]{1,64}`, 값 ≤ 1KiB, 값마다 `secret` 표시 시 ★), `body_template`(≤ 8KiB, 16 §8.8 문법), `per_item`(true면 항목마다 1요청 ≤ 20), `success_match`(선택, ≤ 128자 리터럴), `sign`(true면 `X-Argos-Signature`, 채널 서명 키) | 렌더한 본문. `Content-Type`은 `application/json; charset=utf-8`·`application/x-www-form-urlencoded; charset=utf-8`·`text/plain; charset=utf-8` | 2xx, `success_match`가 있으면 응답 본문(≤ 64KB, 저장·로그 안 함)에 그 문자열 포함 | 렌더 결과 ≤ 16KiB |

목적지가 바뀌는 수정(Telegram `api_base`, `webhook_template` `url`, `snmp_trap` `host`·`port`)은 그 채널의 ★ 비밀값을 다시 받아야 한다. 비워 두면 422 `secret_required`(ADR-0011 C-339 (4), 16 §8.6). `teams`의 URL은 그 자체가 비밀이라 새 URL을 넣어야만 바뀐다.

SNMP 세부:

- 라이브러리: SNMP4J 3.13.2(Apache-2.0) 코어만. 애드온(에이전트·SMI 모듈) 미사용. 네트워크 장비 모니터링(24 문서)과 같은 버전·같은 의존성 항목을 쓴다(배포물 하나). `org.snmp4j` import는 24 §2.4 규칙대로 `io.argos.server.ndm.snmp4j` 아래 어댑터(예 `…snmp4j.notify.TrapSender`)에서만 하고, 채널 클래스(`alert.channel.SnmpTrapChannel`)는 SNMP4J 형식이 없는 인터페이스로 부른다. 어댑터는 SET PDU를 만들지 않는다(24 ArchUnit 규칙 그대로).
- v3 trap은 보내는 쪽이 authoritative다. 서버 엔진 ID는 24 문서와 같은 `settings` `ndm.engine_id`(설치 때 생성, 서버 하나에 엔진 ID 하나)를 쓰고, 엔진 부트 횟수 `settings` `snmp.engine_boots`를 기동마다 올려 **첫 송신 전에** 저장한다(24 문서가 같은 값을 쓰면 공유). 채널 설정 화면에 엔진 ID를 보여 수신기(EMS)에 사용자 등록을 할 수 있게 한다. inform은 수신기가 authoritative라 SNMP4J 발견 절차 결과를 채널별로 메모리에 캐시한다. 트랩 송신은 NDM 폴링·트랩 수신과 다른 `Snmp` 인스턴스·USM을 쓴다.
- `base_oid` 기본 `1.3.6.1.4.1.32473.1`. 32473은 RFC 5612의 문서용 기업 번호로, 감사 syslog SD-ID `argos@32473`과 같은 임시 선택이다. 프로젝트 IANA PEN을 받으면 기본값과 MIB를 바꾼다(미결). 운영자는 채널마다 `1.3.6.1.4.1.`·`1.3.6.1.3.` 아래 값으로 바꿀 수 있다(형식 검사, 길이 ≤ 32 아크).
- MIB 파일 `docs/snmp/ARGOS-ALERT-MIB.txt`(구현 갈래가 작성, 위 OID와 같아야 한다는 시험 T-SV-376).
- UDP만(TCP 전송은 미결). 송신 소켓은 `argos.alert.snmp.bind-address`(기본 모든 주소), 임시 포트. v2c 커뮤니티는 평문으로 실린다는 경고를 화면에 둔다.

스크립트 실행 채널(서버에서 운영자 스크립트 실행)은 이번 범위 밖이다. 하려면 보안 설계(실행 계정·샌드박스·인자 주입·감사)가 먼저다(C-315).

#### 5.14.3 브라우저 소리·데스크톱 알림 설정 (C-313·C-314)

| 구성 | 설계 |
|---|---|
| 저장 | PG `user_preferences`(user_id PK·FK, `prefs` JSONB ≤ 4KiB, updated_at). 사용자 삭제 시 함께 삭제 |
| API | 14 §4.1 `GET·PUT /auth/me/preferences`. 서버는 알려진 키만 받고 값 범위를 검사한다(16 §8.9) |
| 판정 | 서버는 소리·통지를 결정하지 않는다. 클라이언트가 WS `alert` push(14 §4.13 이벤트 스키마: 상태·심각도·`held_by_maintenance`·`inhibited_by`·`escalation_step`)와 자기 설정으로 정한다(15 §9.9a). 서버 push 서비스·서비스 워커·외부 push 중계 없음 |

#### 5.14.4 액티브 상세 (C-319)

| 구성 | 설계 |
|---|---|
| 스냅샷 | `ActiveTransaction` 13~17을 최신 스냅샷(메모리, 저장 안 함)에 그대로 둔다. `step_target_id`·이름은 사전으로 푼다 |
| 바인드 값 | SQL `step_detail`(바인드)은 WS `active` push와 목록 REST에서 빼고, 단건 `GET /apps/{appId}/active/{txId}`에서만 준다. 인스턴스의 `sql_param_mode`가 `full`이면 `pii.view`가 없는 사용자에게는 비우고 `step_detail_restricted: true`, 있으면 감사 `SENSITIVE_VIEW`(type `active_binds`). `partial`은 트랜잭션 상세와 같이 모두에게 |
| 부분 프로파일 | `ACTIVE_PROFILE` 결과는 기존 명령 결과 경로(청크 조립 → `EnvelopeCipher` → `command_results`, 보존 30일). `GET /commands/{id}/result`가 사전 id를 이름으로 풀어 트랜잭션 상세 step 형식으로 돌려준다(`approximate: true`, `running` step 표시). step `detail`의 바인드는 트랜잭션 상세와 같은 `pii.view` 규칙(`full`이면 `masked_by_role` 강등, 열람 감사) |

## 6. 명령·설정 변경·킬 스위치

### 6.1 명령 라우팅 (`CommandRouter`)

1. `issue()`: 권한 검사(운영자: THREAD_DUMP·THREAD_STACK·SELF_DIAGNOSTICS·LOADED_CLASSES·ACTIVE_PROFILE(C-319, 인자 `tx_id` 10진 u64 필수, 그 인스턴스의 최신 액티브 스냅샷에 있는 tx만, 없으면 409 `invalid_state` detail `not_active`), 관리자: CONFIG_RELOAD·ENV_DUMP·HEAP_HISTOGRAM·GC_RUN, C-279 (5)) → 인자 검사(LOADED_CLASSES는 선택 `prefix` `[A-Za-z0-9_$.]{0,256}`) → **서버 쿨다운**: HEAP_HISTOGRAM·GC_RUN은 그 인스턴스에서 에이전트가 시작한(보냄·완료·`agent_failed`) 같은 종류 명령의 `sent_at`에서 10분 안이면 429 `rate_limited`(`details.type=cooldown`, `Retry-After`), `COMMAND_REJECTED` `cooldown`. 거부·쿨다운·미전달 명령은 세지 않는다(`GET /instances/{id}/commands/cooldowns`가 다시 가능한 시각을 준다) → 인스턴스 세션 존재 → 인스턴스당 동시 1건(실행 중이면 409) → 분당 10건 → `commands` 행(UUID, 요청자, type, args, issued_at, ttl 60s, status QUEUED) → 감사 → 세션 스트림으로 `Command` 전송 → status SENT.
2. 에이전트 `CommandResult` 청크 수신 → 조립(≤ 1 MiB) → `EnvelopeCipher.encrypt(payload, aad = command_id)` → `command_results` 저장 → status DONE/FAILED/EXPIRED/COOLDOWN → 감사 → 실시간 `event` 토픽. `REJECTED`의 사유가 `unsupported`로 시작하면(이 JVM이 실행할 수 없음: HotSpot DiagnosticCommand 없음·명시적 GC 비활성·Instrumentation 없음) `error_code = unsupported`(PG V020), 그 밖의 거부는 `rejected`.
3. TTL 만료(서버 타이머 60초 + 10초 여유)면 EXPIRED. 세션이 끊기면 QUEUED/SENT 명령은 EXPIRED.
4. 결과 조회(`GET /commands/{id}`)는 요청자 본인 또는 관리자(SEC-50). 열람은 감사(`COMMAND_RESULT_VIEWED`). 보존 30일(`argos.retention.command-results`) 후 삭제.

### 6.2 설정 변경 통제 (`ConfigChangeService`, F-S29)

- `propose()`: 사유 필수(≤ 1 KiB), 대상(앱 전체 또는 인스턴스 집합), 값 집합. 검증: 키는 서버 측 스키마(허용 키 목록·타입·범위)에 있어야 하고, **대상 인스턴스들의 `remote_config_allow` 교집합**에 있어야 한다(밖이면 400 + 어느 인스턴스가 불허인지). diff = 현재 서버 보관 값 vs 새 값. `config_changes` 행(status PROPOSED).
- `apply()`: 서버 보관 값(`app_config`) 갱신 → 접속 중 인스턴스마다 `ConfigPush{change_id}` → `ConfigApplyResult`를 `config_change_results`(instance_id, applied, rejected, hash, duration)에 기록 → 미접속 인스턴스는 `pending`으로 두고 다음 Hello의 `ServerHello.config`로 전달 → 10초 내 결과 집계가 UI 목표(N-25). 감사 `CONFIG_PUSHED`(키·전후값).
- `revert()`: 해당 change의 이전 값 세트를 새 change(`revert_of`)로 `apply()`.
- `effective()`: 인스턴스의 Hello/Update `config_hash`와 마지막 ApplyResult의 키별 출처(file/env/push)를 합쳐 반환. 앱 내 해시 불일치는 WARN(drift).
- 킬 스위치(`KillSwitchService`): `argos.enabled=false` 푸시의 특수 경로. 관리자 전용, 확인 사유, 인스턴스별 결과, 감사 `KILL_SWITCH`. 되돌리기 = `argos.enabled=true`.
- `instrumentation.profiling.*`는 설정 변경으로 제안할 수 없다(400 `use_profiling_session`): 프로파일링 세션은 서버 보관 값이 아니다(6.3).

### 6.3 프로파일링 세션 (`ProfilingService`, F-A18, ADR-0010 C-279 (6))

- `start()`(관리자, 바이트코드 변경): 메서드 1~50개(`<클래스 glob>#<메서드 glob>`, 접미사 없음, 중복 제거, 금지 접두 JDK·javax·jakarta·jdk·sun·com.sun·io.argos·net.bytebuddy는 400 `forbidden_pattern`, SEC-25 서버 몫), TTL 1~30분(기본 10) → 인스턴스 존재(404) → 라이브 세션(409 `instance_offline`) → 그 세션의 `remote_config_allow`가 `instrumentation.profiling.methods`·`.ttl-seconds`를 모두 허용(아니면 409 `invalid_state` `profiling_not_allowed`) → `profiling_sessions` 행 `starting`(인스턴스당 살아 있는 세션 1개, 부분 유일 인덱스, 위반 409 `profiling_running`) → `ConfigPush{change_id = 세션 id, values = {methods: YAML 흐름 목록, ttl-seconds}}` → 감사 `CUSTOM_METHOD_CHANGED`(target `profiling_session`, `after.profiling=start`, 메서드·TTL. 16 §11.1 닫힌 목록이라 새 이벤트를 만들지 않음).
- 결과: `ConfigApplyResultFilter`가 결과를 설정 변경 서비스보다 먼저 받는다(메모리 대기 목록, 재기동 뒤에는 세션 id·중지 change id로 PG 조회). `applied_keys`에 methods가 있으면 `active`(`started_at` = 수신 시각, `ends_at` = + TTL, `retransformed_classes`), 없으면 `failed`(`end_reason=rejected`, `reject_code` = 첫 거부 코드 소문자). 30초 안에 답이 없으면 `failed`(`no_result`).
- `stop()`(관리자): `active`만 → `stopping` + 새 change id로 `methods = []` 푸시 → 적용이면 `stopped`, 거부·무응답(30초)이면 `active`로 되돌림(TTL이 끝냄). 감사 `CUSTOM_METHOD_CHANGED`(`stop`).
- 종료: 에이전트가 TTL에 스스로 되돌리고(서버 없이도) `AgentEvent PROFILING_ENDED`를 보내면 `agent_reverted_at`을 기록한다(`AgentEventSink`). 서버 시계로도 5초 틱(`argos-profiling`)이 `ends_at`이 지난 `active`·`stopping`을 `expired`(`ended_at = ends_at`, `end_reason=ttl`)로 바꾸고 감사 `CUSTOM_METHOD_CHANGED`(`end`, Actor system). 에이전트가 재시작되면 세션은 사라지지만 서버 행은 TTL까지 `active`로 남는다(1.0 수용).
- 요약 `summary()`: 창 = `started_at` ~ `ended_at`(또는 지금, `ends_at` 상한). `profile_step`에서 그 인스턴스·`type='METHOD'`·창 안에 시작한 트랜잭션의 단계를 `name_id`별로 호출 수(`repeat_count` 합)·총(`elapsed_ms` 합)·평균·최대(접힌 단계는 평균으로)·트랜잭션 수·가장 느린 단계의 `tx_id`와 `ts`, 총 시간 순 ≤ 200(`sql/profiling/summary.sql`). 이름은 METHOD 사전. 프로파일이 수집된 트랜잭션만이므로 표본이다.
- 보존: 끝난 세션은 `argos.retention.command-results`(30일) 뒤 시간당 정리.

### 6.4 힙 덤프 (`HeapDumpService`, F-A39, ADR-0010 C-282 (3), SEC-94)

- 명령: `CommandKind.HEAP_DUMP`(관리자, 서버 쿨다운 30분). `CommandRouter`의 훅(`CommandHooks`)으로 `beforeIssue`(저장 공간이 `argos.artifacts.max-total-bytes`에 닿았으면 `409 invalid_state` `artifacts: storage_full`, 디렉터리 없음 503), `issued`(PG `heap_dumps` 행 `requested`, 감사 `HEAP_DUMP_REQUESTED`), `ended`(에이전트 OK → `dumping`, 그 밖 → `failed` + 명령 오류 코드: `disabled`·`unsupported`·`insufficient_space`·`rejected` 등).
- 업로드: `ArtifactUploadCall`(수집기, `UploadArtifact` 클라이언트 스트리밍, 토큰·세션 인터셉터 뒤 `CollectorCalls.SESSION`)이 `ArtifactReceiver`(= `HeapDumpService`)에 넘긴다. 헤더 검사(종류·`gzip`·UUIDv4) → 그 세션 인스턴스의 `requested|dumping` 행을 `uploading`으로 원자적으로 차지(명령 id당 1회) → 무작위 데이터 키를 마스터 키 봉투로 `key_enc`에 → `<id>.argos-artifact.part`(0600)에 `SegmentedAead`로 암호화하며 기록. 메시지 1 MiB, 산출물 2 GiB, 전체 상한, 60초 무메시지면 `DEADLINE_EXCEEDED`(`upload_timeout`). 트레일러 `COMPLETE`는 크기·SHA-256 확인 뒤 이름 바꾸고 `available`(만료 = 완료 + `argos.retention.heap-dumps-days`), `TOO_LARGE`는 경로만 남기고 `too_large`, `FAILED`는 `dump_failed`. 진행률은 2초마다 `received_source_bytes`.
- 내려받기·삭제: `HeapDumpsController`(관리자, 앱 범위) — 세그먼트마다 인증하며 스트리밍 복호화, 감사 `HEAP_DUMP_DOWNLOADED`·`HEAP_DUMP_DELETED`.
- 보존: `argos-artifacts` 스레드가 10분마다(첫 회 1분 뒤) 만료(파일·키 삭제 `expired`), 15분 넘게 업로드 없는 요청 `no_upload`, 이 프로세스가 돌리지 않는 `uploading` 행 `server_restarted`, 행 없는 파일 삭제, 끝난 행은 `argos.retention.command-results`(30일) 뒤 삭제. 자기 메트릭은 9.4.

### 6.5 서버 내장 통합 실행기 (`io.argos.server.integrations`, ADR-0011 C-287·C-295 (4), SEC-100)

관리자가 등록한 DB(PostgreSQL·MySQL·SQL Server·Oracle, 자체 운영·AWS RDS·AWS Aurora)에 읽기 전용 모니터링 계정으로 JDBC 접속해 항목을 수집한다. 1단계 항목은 `connection`(접속 + 서버 버전 조회)뿐이고 2단계 DBM 수집기는 SPI(`integrations.spi`: `CollectionItem`·`CollectionContext`·`SqlSession`·`FixedSql`·`Capability`)로 붙는다.

- **이식 경계**: `integrations`·`.runner`·`.jdbc`·`.items`·`.spi`는 JDK(JDBC 포함)·SLF4J·JSpecify·`entity.api`·`metricstore.api`만 쓴다(Spring·다른 서버 패키지 없음, `IntegrationRulesTest`). 서버는 얇은 어댑터 `.embedded`(Spring 구성, PG 대상 소스, 관리 서비스)로 묶고, 나중 독립 수집기는 같은 핵심을 다른 어댑터로 띄운다. SRV-01은 이 핵심에 한해 `java.sql`(감시 대상 접속)만 허용한다.
- **실행기**: 1초 타이머(`argos-integrations-timer`)가 기한이 된 대상을 최대 8개 작업자(`argos-integrations-<n>`)에 넘긴다. 대상마다 한 번에 한 주기, 연결 하나를 재사용(대상 변경·드라이버 선택 변경·연결 끊김 때 다시 연결). 실패하면 5초에서 두 배씩 최대 5분(10% 퍼짐) 뒤 재시도. 주기 안의 항목은 차례로, 항목마다 예산(주기의 절반, 30초 이하)과 문장 타임아웃(5초와 남은 예산 중 작은 값). 대상 목록은 기동·60초마다·관리 변경 때 다시 읽는다. 상태는 메모리(재기동 때 비움)이고, 항목 실행마다 `argos_integration_status`(GAUGE, 단위 1, 0 정상·1 경고·2 위험·3 알 수 없음, 라벨 `item`, 엔터티 = 인스턴스 DATABASE 엔터티)를 `MetricSink`로 쓴다.
- **연결**: 드라이버 속성으로만 계정·비밀번호(URL에 없음), 연결 10~15초·소켓 30초, 프로그램 이름 `argos-dbm`, autocommit·읽기 전용(Oracle 제외: 읽기 전용 트랜잭션이 읽기 시점을 고정), 세션 제한(PostgreSQL `statement_timeout` 5s·`lock_timeout` 100ms·`idle_in_transaction_session_timeout` 30s·읽기 전용, MySQL `max_execution_time`·`lock_wait_timeout`·`innodb_lock_wait_timeout`·읽기 전용, SQL Server `LOCK_TIMEOUT` 1000·`DEADLOCK_PRIORITY LOW`·READ UNCOMMITTED, Oracle은 JDBC 타임아웃). 서버 버전에 없는 변수(MySQL 5.6의 `max_execution_time` 등)는 사실로만 남기고, 그 밖의 거부는 경고 `session_settings_partial`. 슈퍼유저·SYSDBA·X$를 가정하지 않는다. SQL Server는 `ApplicationIntent=ReadOnly`를 쓰지 않는다(AG 리스너가 다른 복제본으로 보냄).
- **TLS**: `verify_full`(기본, JVM 신뢰 저장소 또는 대상의 CA 번들만), `require`(검증 없음, Oracle 불가), `native_encryption`(Oracle 네이티브 암호화·체크섬 REQUIRED), `disable`. CA 번들은 `argos.integrations.work-dir/trust/<대상>-<digest>.pem|.p12`(0700·0600)로 써서 드라이버가 읽는다(pgjdbc `sslrootcert`, mssql-jdbc `trustStore`, Connector/J `trustCertificateKeyStoreUrl`, ojdbc `javax.net.ssl.trustStore`).
- **드라이버**: PostgreSQL(pgjdbc)·SQL Server(mssql-jdbc 13.4, MIT)는 포함. MySQL Connector/J·Oracle ojdbc는 운영자가 `argos.integrations.driver-dir`(기본 `/data/drivers`, Compose는 `./drivers`를 읽기 전용으로 묶음)에 둔다. 업체마다 여러 버전 가능(ojdbc8 19.x는 11g부터, ojdbc11 23.x는 19c부터, Connector/J 8.0은 5.6·5.7부터, 9.x는 8.0부터), 오래된 pgjdbc·mssql-jdbc는 포함 드라이버를 대신할 수 있다(SQL Server 2012·2014에는 mssql-jdbc 10.2·11.2 권장: Microsoft는 지원 중인 서버 버전만 보장하므로 12.x 이상에서 2012·2014는 "검증 안 됨"). jar마다 격리 클래스로더(부모 = 플랫폼 로더, Oracle `orai18n`은 같은 주 버전 드라이버에), `Driver.connect` 직접 호출. 대상의 선택이 없으면 자동: 서버 버전을 지원하는 가장 새 드라이버(지원 표 `DriverSupport`), 버전을 모르면 가장 새 것, 그 드라이버가 `driver_incompatible`(ORA-28040·MySQL 1251)로 실패하면 다음 후보. 마지막 서버 버전은 `integration_targets.server_version`에 남겨 재기동 뒤에도 선택에 쓴다. 폴더는 30초마다(드라이버 API는 즉시) 다시 읽고, jar가 바뀌면 새 로더(세대 증가 → 세션 재연결), 옛 로더는 10분 뒤 닫는다. POSIX에서 그룹·타인 쓰기 가능한 jar·폴더는 읽지 않는다.
- **엔터티**: 대상마다 인스턴스 DATABASE 엔터티(정체성 `DatabaseIdentity.key`, 이름 = 대상 이름, 생산자 태그 `db_variant`·`aws_region`·`db_cluster`, 출처 `integration`. 예약 태그 `db_vendor`·`db_instance`(= `host:port[/SERVICE]`)는 카탈로그가 정체성에서 계산하므로 보내지 않는다. 메트릭 점은 엔터티 id로 DB에 묶인다). AWS 대상에 클러스터 식별자와 리전이 있으면 클러스터 엔터티(`<vendor>://aws-cluster/<region>/<cluster>`), 인스턴스 `member_of` 클러스터, 클러스터·리더 엔드포인트를 클러스터의 별칭(`EntityAliases`)으로 등록하고 바뀌거나 지우면 별칭을 뺀다. 엔터티 카탈로그·메트릭 싱크 빈이 없으면 그 부분만 건너뛴다.
- **관리**: 등록·변경·삭제·연결 시험은 관리자만(14 §4.25, 감사 `INTEGRATION_TARGET_*`). 대상 200개 이하, 대상당 한 서버 인스턴스, 이름은 대소문자 무시 고유. 저장된 비밀번호는 같은 목적지에만(SEC-100 (2)). 연결 시험은 저장하지 않는 값으로 접속·`connection` 항목 한 번·닫기, 2스레드(`argos-integrations-test`)·90초, 세 번째 동시 요청은 429.
- **설정**: `argos.integrations.enabled`(기본 true: false면 대상 관리·시험만 되고 수집 안 함), `argos.integrations.driver-dir`(기본 `/data/drivers`), `argos.integrations.work-dir`(기본 `data/integrations`, Compose `/data/integrations`).
- **Kafka 실행기**(ADR-0011 C-335, `docs/27` 3.2, SEC-140): JDBC·CloudWatch 실행기와 따로 `io.argos.server.integrations.kafka`(이식 코어, Kafka 클라이언트 없음)가 `kafka_clusters`의 사용 중인 클러스터를 주기마다 수집한다. 스케줄러 1개(`argos-kafka-scheduler`, 1초 틱 + 60초마다 설정 재읽기)와 작업자 4개(`argos-kafka-<n>`, 동시 수집 4개 이하, 클러스터당 동시 1), 실패는 5초에서 두 배씩 5분까지 백오프(주기보다 이르지 않음). Admin 클라이언트는 `integrations.embedded.kafka.client`에만 있고(ArchUnit `KafkaClientRulesTest`) 클러스터마다 열어 두고 재사용하며 실패·설정 변경 때 닫는다(클라이언트 id `argos-monitor-<클러스터 UUID 앞 8자>`). 상태는 수집 항목 `kafka`(`argos_integration_status{item=kafka}`), 연결 시험은 `argos-kafka-test-<n>` 2개. `argos.integrations.kafka.enabled`(기본 true)가 false면 등록·시험만 되고 수집하지 않는다. 클러스터 엔터티는 등록(생성·수정) 때 팀 배정과 함께 만든다(정체성 MSK ARN 또는 `kafka-reg:<등록 uuid>`, 알게 된 cluster.id는 별칭 `kafka:<id>`, `docs/27` 2.1). 그래서 한 번도 응답하지 않은 클러스터도 실패한 수집마다 `kafka_cluster_up` 0을 쓰고, 지운 등록은 즉시 재읽기에서 빠져 더 쓰지 않는다.
- **AWS 계정 실행기**(ADR-0011 C-334, `docs/27` 3.1, SEC-141): `io.argos.server.integrations.aws.account`(이식 코어, AWS SDK 없음)의 `AwsAccountRunner`가 `aws_accounts`의 사용 중인 계정을 계정×리전마다 수집한다. 스케줄러 1개(`argos-aws-scheduler`, 1초 틱 + 60초마다 계정 재읽기, 저장·삭제 때 즉시)와 작업자 4개(`argos-aws-<n>`, 대기 256), 한 계정×리전의 수집은 겹치지 않는다. 상태 주기(기본 60초): EC2 `DescribeInstances`(태그 필터)·`DescribeInstanceStatus`(`IncludeAllInstances`), MSK `ListClustersV2`·`ListNodes`, 15분마다 `ListMetrics`(AWS/Kafka `EstimatedMaxTimeLag`)로 소비자 그룹×토픽 발견. CloudWatch 주기(기본 300초): `GetMetricData` 500개 묶음. 상태 주기의 발견과 CloudWatch 폴마다 계정의 모든 리전이 찾은 것으로 월 추정(요청 메트릭 수 × 월 실행 수 × USD 0.01/1,000)을 다시 내고, 상한을 넘으면 정해진 순서(장애 선언 템플릿 계열 → 다른 템플릿 계열 → 나머지, 층 안은 리전·대상 키 순, docs/27 3.1.5)로 상한이 사는 수까지만 요청한다(비용 상태 `cost_limited`, `cloudwatch` 항목 `aws_cost_limit` 경고, `argos_aws_cost_limited` 1, 변경마다 WARN 1줄). 그 계정을 한 번도 발견하지 못했으면 CloudWatch를 부르지 않는다(`pending`). 같은 시각 점은 다시 쓰지 않는다. 실패는 항목(ec2·msk·cloudwatch)마다 사유·IAM 동작·마지막 성공 시각, 자격 증명 실패면 클라이언트를 닫고 백오프(5초에서 300초, 주기 이상). 인벤토리(인스턴스·클러스터 사실)는 메모리에만 있고 재기동 뒤 한 주기 안에 다시 채운다. 종료된 인스턴스는 처음 본 뒤 24시간 `aws_ec2_running` 0, 그 뒤 호스트 태그 `ec2_state=archived`로 보관(쓰기 중지). SDK 호출은 `embedded.aws`의 `SdkAwsAccountGateway`만(읽기 전용 허용 목록, ArchUnit T-SV-652). 켜기·끄기는 CloudWatch 수집과 같은 `argos.integrations.enabled`·`argos.integrations.cloudwatch.enabled`.
  - **CloudWatch 깊이**(ADR-0011 C-347, `docs/27` 3.1.8): CloudWatch 폴은 RDS `CloudWatchPoller`와 공통 창 `CloudWatchWindow`(`integrations.aws`)를 쓴다(완성된 점만, 시리즈의 마지막으로 쓴 시각 뒤만, 정착 기본 3분·계정 설정 1~15, 실패 뒤·재기동 뒤 3시간까지 메우기, 재기동 뒤 첫 폴은 포트 `MetricLastPoints`로 저장된 마지막 점을 읽음, Sum ÷ 점의 기간). EC2 기간은 `period`(auto면 `Monitoring.State`로 60·300초), EC2 지표 11개 + t 계열 3개. 15분마다(설정 변경 때 즉시) 리전별 `ListMetrics`(`RecentlyActive=PT3H`)로 CloudWatch 에이전트(`cwagent_namespace`, 기본 `CWAgent`, 빈 값 끔: 메모리·스왑·디스크·inode, `InstanceId` → 호스트, 디스크 `path` 16개)와 추가 지표 항목(≤ 50, 항목당 500·계정당 5,000 시리즈, `aws_cw_<ns>_<metric>`, 자원 차원 값마다 `aws_resource` 엔터티에 연결의 `teams` 배정, 비용 상한에서 먼저 줄임)을 찾는다. 상태 주기에 EC2 태그 가져오기(`import_tags`, `exclude_tag_keys`). 1초 틱이 분이 바뀔 때마다 계정×리전×항목(ec2·msk·cloudwatch·cwagent·extra_metrics)의 `aws_collection_ok`(1·0, 라벨 `item`·`connection`)를 계정·리전 `aws_resource` 수집 엔터티에 쓴다(템플릿 `aws_collection_failing`). 서비스별 엔드포인트 덮어쓰기(`monitoring`·`ec2`·`sts`·`kafka`, 그 서비스의 AWS 이름만, SEC-141)는 `AwsAccountGatewayFactory.open(access, endpoints)`가 받아 다시 검사하고 서명 리전은 연결의 리전이다. 외부 id는 만들 때 UUID(다시 만들기·직접 입력 가능).

### 6.6 호스트 에이전트 원격 수집 설정 (`HostSettingsService`, ADR-0011 C-342, SEC-145)

호스트 에이전트의 수집 옵션을 서버의 수집 프로필로 관리한다(docs/27 3.3.11). Java 에이전트의 원격 설정(6.2)과는 다른 경로다: 세션 스트림이 아니라 호스트의 동기화 스크립트가 60초마다 HTTP로 가져가고, 적용은 호스트가 한다.

| 항목 | 설계 |
|---|---|
| 구성 요소 | `io.argos.server.hostagent.settings`: `HostSettingsService`(프로필·지정·호스트 끝점·화면용 보기), `HostSettingsOptions`(옵션 텍스트 파서·정규형·검사, 값 규칙은 `HostAgentConfigRenderer`의 정적 검사기 재사용), `HostLogPolicy`(고정 거부 목록·원격 경로의 `[ ]` 거부·기본 로컬 정책·glob 일치, 값은 `deploy/host-agent/lib.sh`와 같고 T-SV-784가 대조), `HostSettingsRendering`(프로필 → 렌더러 옵션, `argos.settings.version`·`mode=remote`). 저장은 `storage.postgres.hostagent.HostAgentSettingsRepository`(PG V052, 문장 제한 5초) |
| 끝점 | 관리 `api.admin.hostagents.HostAgentProfilesController`(관리자), 호스트 `api.hostagent.HostAgentSettingsController`(`@RequiresRole(PUBLIC)` + 처리기의 호스트 토큰 인증, GET은 `HttpServletResponse`에 `text/plain`을 직접 쓴다), 화면 `api.hosts.HostLogSourcesController`(viewer, CH 질의 `sql/hosts/log_sources.sql`) |
| 인증·상한 | `HostTokenService.find`(해시) → 폐기·만료는 `HostAgentAudit.tokenRefused`(OTLP와 같은 시간당 키) 후 401. 주소당 인증 실패(분당 20, `SlidingWindowCounter`), 토큰당 초당 100, (토큰, 호스트, 끝점)당 10초 1회, 새 동기화 호스트 토큰당 분당 60, 토큰당 동기화 행 2×`argos.host-agent.max-hosts-per-token`. 묶기는 `HostAgentTracker.claim`(같은 판정, 묶지는 않음: 묶기는 첫 OTLP 보고), 엔터티는 `EntityCatalog.resolveId(HOST, 정규화 이름)` |
| 유효 프로필·ETag | 호스트 지정 → 토큰 기본 → Default. ETag `"<profile id>-<version>"`, 버전은 옵션 정규형이 바뀔 때만 +1(이름·설명은 ETag를 바꾸지 않음). GET마다 `host_agent_sync`의 제공 프로필·버전·마지막 확인을 갱신(304는 마지막 확인만) |
| 상태 | 상태 보고가 적용·거부 버전을 쓴다(`unchanged`는 `applied`로 저장). 표시 상태(`never`·`pending`·`applied`·`rejected`)는 저장값이 아니라 유효 프로필과 비교해 읽을 때 계산한다(프로필이 바뀌면 곧바로 `pending`). 거부 감사는 Caffeine(호스트·프로필·버전 → 마지막 기록 시각, 1시간)으로 시간당 1행 |
| 보낸 표지 | `observeReported(entityId, host, version, mode)`: 지표 파이프라인이 리소스 표지를 넘기면 메모리(호스트 수 ≤ 추적기 상한)에 두고, `ReportedSettingsJob`(10초, 종료 때 한 번 더)이 바뀐 것만 `host_agent_sync.reported_*`에 일괄 upsert |
| 화면 보기 | `views(Map<entity, token>)`: 호스트 목록·상세·관리 목록이 한 번에(동기화 행·지정·토큰 기본을 IN 조회). 읽기 실패는 설정 칸만 비우고 목록은 그대로(분당 1줄 WARN). `outdated(version)`: 점으로 나뉜 숫자 비교, `v`·`-`/`+` 뒤는 무시 |
| 설정 생성기 | `HostAgentsController.config`: `api_url`이 있으면 원격 모드(설치 명령 = 설치 옵션 + `--api-url` + 정책 플래그, 설정 = 프로필 렌더), 없으면 기존 로컬 모드. `--ec2`는 선택(on·off) 또는 auto(C-345 (1)) |
| 렌더러 | 목록 치환 순서를 전역 → 항목으로 바꿨다(install.sh awk와 같음, 항목 값이 자리표시자로 읽히지 않음). 템플릿 자리표시자 `SETTINGS_VERSION`·`SETTINGS_MODE`·`REMOTE`·`TOP`·`TOP_PROCESSES`·`HTTP_CHECK`(목록 `H_ID`·`H_NAME`·`H_URL`)·`CUSTOM`·`CUSTOM_OTLP`·`CUSTOM_STATSD`·`STATSD_PORT`(`HostAgentConfigRenderer.Extras`) |

### 6.7 명령 한 줄 설치: 등록 코드 (`EnrollmentService`, ADR-0011 C-346, SEC-147)

화면에서 복사한 명령 한 줄(`curl … /install/<host|java>.sh | sudo sh -s -- --url … --code …`)로 호스트·Java 에이전트를 설치한다(docs/27 3.3.14). 오래 쓰는 토큰은 서버가 교환 응답으로만 준다.

| 항목 | 설계 |
|---|---|
| 구성 요소 | `io.argos.server.enrollment`: `EnrollmentService`(만들기·목록·사용 기록·취소·교환·지우기·정리), `EnrollmentCodes`(형식·생성·해시·접두사), `InstallCommands`(설치 명령·`api_url`·사용자 이름 검사), `EnrollmentFailureLimiter`(주소별 거부 계수), `EnrollmentConfiguration`(빈과 잡). 저장은 `storage.postgres.enrollment.EnrollmentRepository`(PG V054, 문장 제한 5초). 끝점 `api.admin.enrollment.EnrollmentCodesController`(관리자), `api.enroll.EnrollController`(`@RequiresRole(PUBLIC)`, 코드가 인증), 파일 `web.InstallFilesController`·`web.HostAgentDownloads` |
| 코드 | `argos_e_` + base32 32자(`SecureRandom` 20바이트). PG에는 SHA-256(`code_hash` UNIQUE)과 12자 접두사만, 찾기는 해시 조회 뒤 상수 시간 비교. 상태는 저장하지 않고 읽을 때 계산(취소 > 만료 > 소진 > 활성) |
| 교환 순서 | 주소 차단이면 429(감사 `blocked`) → 본문 형식(400, 세지 않음) → 형식이 틀리거나 모르는 코드 401 `unknown` → 종류 불일치 400 → 활성이 아니면 봉투를 지우고 401(사유) → 빌드에 파일이 없으면 404 → 원자적 `UPDATE … SET uses = uses + 1 WHERE … uses < max_uses AND revoked_at IS NULL AND expires_at > now`(실패면 그 시점 상태로 401) → 호스트: `HostTokenService.issue`(이름 `<코드 이름>/<호스트>` 64자, 지금 있는 팀, 365일) + 기본 프로필(`HostSettingsService.setTokenDefault`) + `HostAgentTracker.boundToken`으로 `bound_to_other_token`, 발급 중 실패면 사용 수를 돌려놓음. Java: 봉투 복호화 → 반환, 소진되면 봉투를 곧바로 지움 → 사용 기록·감사 `ENROLLMENT_USED` |
| 거부 | `EnrollmentFailureLimiter`(`SlidingWindowCounter`, 주소당 1분 10번 → 10분 차단, Caffeine 10만 주소). 감사 `ENROLLMENT_REFUSED`는 (주소, 사유) 키로 1시간에 1행(Caffeine), 행위자는 `AGENT`(아는 코드면 접두사, 아니면 `argos_e_****`) |
| Java 토큰 | 만들 때 `TokenService.issue`(앱 활성 5개면 409 `token_limit`) → 봉투 `SecretField.ENROLLMENT_APP_TOKEN`(AAD 행 id = 코드 id) → 저장 실패면 토큰 폐기. 봉투 지우기: `EnrollmentJobs.clearEnded`(1분) + 목록·교환 때 + 소진·취소 즉시 |
| 수집 주소 | `argos.collector.public-address`(포트가 없으면 수집 포트를 붙임), 없으면 요청 호스트 이름 + 수집 포트. 결과가 `host:port` 형식이 아니면 400 `invalid_request` detail `collector_address: invalid`(평평한 값만 내보냄, 사용 수를 쓰기 전) |
| 파일 | 빌드 태스크 `:server:installDownloads`(build-logic `BuildInstallDownloads`·`HostAgentBundle`)가 `argos/install/{host,java}.sh`, `argos/downloads/argos-host-agent.tar.gz`(재현 가능한 ustar+gzip), `argos/downloads/host-agent-packages.txt`(`install.sh`의 `COLLECTOR_VERSION`·`SHA256_*`)를 jar(bootJar·이미지·통합·보안 시험 클래스 경로)에 넣는다. `HostAgentDownloads`는 클래스 경로 파일을 한 번 읽어 SHA-256과 함께 캐시하고, 패키지는 `argos.downloads.host-agent-dir`(`ARGOS_DOWNLOADS_HOST_AGENT_DIR`)의 고정 이름 파일을 크기·수정 시각 키로 해시해 고정값과 같을 때만 준다(다르면 WARN 1줄, 404). 동시 전송 8개(`Semaphore`) |
| 정리 | `EnrollmentJobs.deleteEnded`(6시간, 첫 실행 17분 뒤): 끝난(만료·취소 중 이른 것) 지 90일 지난 코드와 사용 기록(CASCADE). 잡 실패는 WARN 1줄(예외 클래스 이름만) |
| 로그 | 코드·토큰은 접두사로만(`EnrollmentCodes.displayPrefix`, 토큰 접두사). DTO·명령 레코드의 `toString`은 원문을 가린다(`@Sensitive`) |

## 7. 인증·세션·권한·토큰

### 7.1 에이전트 토큰 (`TokenService`, SEC-01~06)

| 동작 | 구현 |
|---|---|
| 발급 | `SecureRandom` 32B → base64url(43자) → 원문 `argos_<43자>`. 저장: `token_hash = SHA-256(원문 전체)` hex, `prefix = 원문 앞 14자`("argos_" + 8), app_id, 발급자, `expires_at`(1~3,650일, 생략 시 365일. 만료 없음은 없다), 저장 status ACTIVE. 원문은 응답에 1회. 앱당 활성 토큰(ACTIVE + 회전 유예 중) ≤ 5, 한도에 걸리면 409(`invalid_state`, detail `app_id: token_limit`) |
| 조회 | `TokenCache`(Caffeine, 60초, 최대 10,000) hash → `TokenRecord`. 미스 시 PG. 폐기·만료 변경 이벤트로 즉시 `invalidate(hash)` |
| 회전 | `POST /admin/tokens/{tokenId}/rotate`: 새 토큰 발급(이전 토큰의 만료 시각을 이어받음) + 구 토큰 저장 status GRACE, `grace_until = now + grace`(기본 7일, 1~30일). 둘 다 유효. 회전도 한도 5에 들어가므로 활성 5개면 409 |
| 폐기 | `POST /admin/tokens/{tokenId}/revoke`(이름 없음, 사유 텍스트): status REVOKED → 캐시 무효 → `SessionRegistry.closeByToken` → 감사 `TOKEN_REVOKED`. 5초 내 세션 종료(테스트 기준). 이미 폐기된 토큰의 재폐기는 409 |
| 만료 | 만료 잡(60초 주기)이 `expires_at`이 지난 토큰과 `grace_until`이 지난 GRACE 토큰을 EXPIRED로 바꾸고 세션을 폐기와 같이 닫는다. 프로토콜에 만료 사유가 없으므로 종료 사유는 `TOKEN_REVOKED_CLOSE`다. 감사 `TOKEN_EXPIRED` |
| API 상태 | 14 §4.14: 저장 status ACTIVE·GRACE·REVOKED·EXPIRED를 API는 `active|rotating|revoked|expired`로 보인다. 목록은 prefix 14자만(C-231 (1)) |
| 레이트 | 토큰당 동시 세션 100, 분당 신규 60(`argos.collector.session.*`), IP당 인증 실패 분당 20 → 10분 차단 |
| 만료 경고 | `argos_agent_token_expiry_seconds{token_prefix}` + 기본 규칙(30일 경고·7일 심각) |
| 로그 | 토큰 원문은 어떤 로그에도 쓰지 않는다. `prefix`만. Error Prone 커스텀 체크 + 로그 appender 정규식 `argos_[A-Za-z0-9_-]{43}` → `argos_****` 치환(최후 안전망) |

### 7.2 사용자 인증·세션 (SEC-40~48)

| 항목 | 구현 |
|---|---|
| 로그인 | `POST /api/v1/auth/login` {username, password} → bcrypt(cost 12) 검증 → `user_sessions` 행(id UUID, user_id, refresh_hash, created, last_seen, expires_abs = +24h, ua, ip) → 쿠키 설정 → 감사 `LOGIN_SUCCESS`. 실패 → `LOGIN_FAILED`(감사 이름은 16 §11.1, C-106 (7)), 카운터, 10회 → 잠금 15분(누진 30·60분, `locked_until`), 관리자 해제 |
| 쿠키 | `argos_at`: JWT(EdDSA, 서버 키 `conf/jwt.key` 자동 생성) 15분, claims `sub, sid, role, iat, exp`. `argos_rt`: 불투명 32B, Path `/api/v1/auth/refresh`, Max-Age 86400, 8시간 비활동·24시간 절대(16 §7.1, C-106 (3)). `argos_at`의 Path는 `/`(C-107). 둘 다 `HttpOnly; Secure; SameSite=Strict`. `argos_csrf`: 비-httpOnly 랜덤 32B |
| 검증 | 매 요청: `argos_at` 서명·만료 → `sid`의 세션이 유효한지 `SessionStatusCache`(DSN-12-10 5초 TTL) 확인(폐기·역할 변경은 16 §7.3 무효화 이벤트로 캐시를 즉시 비움, C-106 (4)) → `role`과 앱 범위(`users.app_scope`·`user_app_grants`, C-276)는 세션 레코드의 현재 값으로 덮어쓴다(JWT 클레임은 힌트) |
| 리프레시 | `POST /auth/refresh`: `argos_rt` 해시 조회 → 유효하면 새 rt 발급(회전), 구 rt는 `rotated_from`에 보관 → 재사용 탐지(이미 회전된 rt 제시) 시 그 사용자의 세션 전부 폐기 + 감사 `SESSION_REUSE_DETECTED` |
| 무효화 | 로그아웃·비밀번호 변경·역할 변경·앱 범위 변경(C-276, 사유 `role_changed`)·관리자 강제 종료·계정 비활성화 → 세션 행 `revoked_at` + 이벤트 → WS 종료(3.7) |
| 동시 세션 | 사용자당 5. 초과 시 가장 오래된 세션 폐기 |
| CSRF | 상태 변경 메서드에 `X-Argos-CSRF` 헤더 == `argos_csrf` 쿠키(더블 서브밋) **그리고** `Origin`(없으면 `Sec-Fetch-Site`) 검사. 실패는 403 `csrf_invalid`(14, C-106 (2)). 로그인 성공 시 csrf·sid 재발급(세션 고정 방지) |
| 비밀번호 | 12~128자, 금지 목록(흔한 비밀번호 1만, 사용자명 포함), 복잡도 규칙 없음, 최초 로그인 강제 변경(`must_change_password`) |
| 설정 토큰 부트스트랩(SEC-47) | 기동 시 `users`가 비어 있으면 32B 토큰 생성 → 서버 로그 1줄 + `conf/setup-token`(`argos.auth.setup-token-file`, 0600) → 경로는 14 §4.1의 `GET /api/v1/setup/status`·`POST /api/v1/setup/admin`이고, 관리자 생성은 `X-Argos-Setup-Token`(또는 본문) 일치 시만. 토큰 없음·틀림·만료·재사용은 모두 403(T-SEC-47, C-106 (1)). 30분 또는 관리자 생성 즉시 무효(파일 삭제). `ARGOS_ADMIN_PASSWORD_FILE`이 있으면 무인 생성 후 마법사 비활성 |
| 상황판(F-U21) | 16 §15 #15(C-106 (5)): `argos.security.kiosk.enabled`(기본 false)가 켜져 있고 관리자가 조회자 계정에 `users.kiosk_allowed`·`kiosk_ip_allowlist`를 설정하면, 그 IP에서 로그인한 세션만 비활동 24시간(`argos.security.kiosk.idle-ttl`)·절대 30일(`max-ttl`). 조건을 잃은 세션은 리프레시 때 폐기. 로그인 때 감사 `KIOSK_SESSION_ISSUED` |

### 7.3 권한 매트릭스 (`RoleMatrix`, SEC-49·50)

- 컨트롤러 메서드에 `@RequiresRole(ADMIN|OPERATOR|VIEWER)` 필수. OpenAPI 생성기가 이를 `x-argos-role`로 내보내고, 스펙 린트가 누락을 실패시킨다. `RoleMatrix`는 기동 시 핸들러 매핑을 훑어 미주석 엔드포인트가 있으면 **기동 실패**.
- 관리자 전용: 사용자·역할, 토큰, 앱 삭제, 채널 URL·비밀값, ENV_DUMP·CONFIG_RELOAD, 설정 변경, 킬 스위치, 감사 로그, 삭제 API, 보존·개인정보 설정. `pii.view`(바인드 파라미터 full)는 역할이 아니라 관리자별 부여 권한이다(`user_permissions`, 기본 미부여, C-106 (6)). 운영자: 조회 + THREAD_DUMP·THREAD_STACK·SELF_DIAGNOSTICS + 규칙·음소거·ACK + 채널 선택. 조회자: 조회, CSV(감사).
- 객체 수준: `command_results`는 요청자·관리자.
- 앱 단위 권한(ADR-0010 C-276, SEC-50): 사용자마다 앱 범위 `all`(기본, 관리자는 늘 이것) 또는 `listed`(부여한 앱 id와 앱 그룹 이름, 그룹 부여는 나중에 그 그룹에 든 앱도 포함). 판정은 `AppAccessPolicy` 한 지점이다. `check(principal, appId)`: 볼 수 없는 앱은 존재하지 않는 앱과 같은 404 `not_found`(`AppScope.app`은 정책을 카탈로그보다 먼저 묻는다). `visibility(principal)`: 목록·전역 화면이 쿼리에서 거르는 가시 앱 집합(앱 목록·전체 현황과 KPI·전 앱 알림 이력·알림 통계·검색·전역 맵·리포트 목록). `requireAll(principal)`: 앱이 없는 전역 객체(서버 자기 규칙·자기 알림, 통지 정책·억제, 전체 리포트·예약)는 `all`만, `listed`는 403 `forbidden`(`app_access: all_required`)이고 목록에서는 빠진다. 다른 id로 가리키는 자원은 앱을 풀어 같은 판정을 한다: `/instances/{instanceId}/**`(지표·명령·유효 설정·보관), `/commands/{id}`(요청자 검사 뒤 인스턴스의 앱), `/transactions/{txId}`(찾은 행의 앱, 다른 앱 호출자·중복 행은 지움), `/traces/{traceId}`(루트 앱이 숨겨지면 404, 다른 숨김 앱 스팬은 시간만 남긴 `restricted`), 알림 규칙·이벤트 ACK·음소거(대상 앱), 리포트·예약(앱 없으면 `all`만). 맵은 숨김 앱을 이름 없는 `restricted` 노드 하나로 바꾸고 그 앱만 부르는 DB·호스트 노드를 뺀다. 앱 그룹 지도는 5초 캐시이고 관리자가 앱 그룹을 바꾸면 즉시 비운다. 범위·부여 변경은 역할 변경처럼 사용자의 세션을 모두 폐기한다(`role_changed`, WS `reauth` 뒤 4401, 감사 `APP_ACCESS_CHANGED`).

### 7.4 레이트 리밋·Actuator (SEC-55·56)

- `RateLimitFilter`: 로그인 IP당 분당 20, 사용자당 API 초당 50(버스트 100), 검색·CSV 분당 10. 초과 429 + `Retry-After`. 메트릭 `argos_ratelimit_rejections_total{scope}`.
- Actuator: 관리 포트 `management.server.port=8081`(기본 127.0.0.1, C-7)에만 둔다. `health`(상세 숨김, 무인증), `prometheus`(베어러 토큰 필수 `argos.metrics.token-file` + `argos.metrics.allow-cidrs`, 베이직 인증은 없음, C-115 (b)~(d)), `info`(버전). 컨테이너 설치는 Compose가 `MANAGEMENT_SERVER_ADDRESS=0.0.0.0`을 주고 호스트에는 기본 `127.0.0.1:8081`로만 게시한다(C-114). API 응답 `Cache-Control`은 항상 `no-store`(SEC-45, C-106 (9)). `env`·`heapdump`·`threaddump`·`loggers`·`shutdown` 비활성.

## 8. 감사·비밀값·개인정보 삭제

### 8.1 감사 (`AuditService`, SEC-80~83)

- `AuditEvent` enum(카탈로그 74개, 16 §11.1과 같은 닫힌 목록, 스냅샷 `audit-catalog.txt` 테스트 대상, C-238 (5)): `LOGIN_SUCCESS, LOGIN_FAILED, ACCOUNT_LOCKED, ACCOUNT_UNLOCKED, LOGOUT, SESSION_REVOKED, SESSION_REUSE_DETECTED, KIOSK_SESSION_ISSUED, PASSWORD_CHANGED, PASSWORD_RESET, MUST_CHANGE_ENFORCED, TOKEN_ISSUED, TOKEN_ROTATED, TOKEN_REVOKED, TOKEN_EXPIRED, AGENT_AUTH_FAILED, AGENT_AUTH_BLOCKED, AGENT_SESSION_REJECTED, USER_CREATED, USER_UPDATED, USER_DISABLED, ROLE_CHANGED, USER_DELETED, APP_CREATED, APP_UPDATED, APP_DELETED, APP_APPROVED, APP_REJECTED, INSTANCE_ARCHIVED, INSTANCE_DELETED, EVENT_CREATED, EVENT_DELETED, COMMAND_REQUESTED, COMMAND_SENT, COMMAND_COMPLETED, COMMAND_REJECTED, COMMAND_EXPIRED, COMMAND_RESULT_VIEWED, CONFIG_PUSH, CONFIG_ROLLBACK, KILL_SWITCH, CUSTOM_METHOD_CHANGED, CONFIG_CHANGE_CREATED, CONFIG_CHANGE_APPLIED, SENSITIVE_VIEW, EXPORT_CSV, AUDIT_LOG_VIEWED, AUDIT_LOG_EXPORTED, PRIVACY_SETTING_CHANGED, RETENTION_CHANGED, RETENTION_EMERGENCY_DROP, PRIVACY_DELETE_REQUESTED, PRIVACY_DELETE_COMPLETED, RULE_CREATED, RULE_UPDATED, RULE_DELETED, RULE_DISABLED, RULE_ACKED, MUTE_CREATED, MUTE_DELETED, CHANNEL_CREATED, CHANNEL_UPDATED, CHANNEL_DELETED, CHANNEL_TEST_SENT, CHANNEL_SIGNING_KEY_ROTATED, SETUP_COMPLETED, TLS_RELOADED, MASTER_KEY_ROTATED, SERVER_STARTED, MIGRATION_APPLIED, ROLLUP_REBUILT, CONSISTENCY_CHECKED, APDEX_REAPPLIED, ADMIN_COMMAND_EXECUTED`. 되돌리기는 `CONFIG_ROLLBACK` 하나다(`CONFIG_CHANGE_ROLLED_BACK` 없음). 목록·단건 내보내기는 전부 `EXPORT_CSV`(detail `format=csv|json`). 전용 이벤트가 없는 `argos-admin` 하위 명령은 `ADMIN_COMMAND_EXECUTED`(target_type `cli`)로 남긴다.
- 레코드: `ts(UTC), actor_type(user|system|agent_token), actor_id, actor_name, ip, user_agent, event, target_type, target_id, target_name, result(SUCCESS|FAILURE), reason, before(jsonb, 마스킹), after(jsonb, 마스킹), request_id`. 개인정보 열람은 `target_id`에 user_id·tx_id.
- 불변성: `audit_logs`에 대한 애플리케이션 DB 역할은 INSERT·SELECT만(DDL에서 REVOKE UPDATE/DELETE). 보존 만료 삭제는 `argos_audit_retention` 역할로 별도 잡(`argos.retention.audit=365d`). REST에 수정·삭제 엔드포인트 없음(스펙 린트).
- 싱크: PG 필수 + 선택 `syslog`(RFC 5424 UDP/TCP)·파일(JSON Lines, 롤링). 설정 `argos.audit.sinks`.

### 8.2 비밀값 암호화 (`EnvelopeCipher`, SEC-22·52)

- 마스터 키: `ARGOS_MASTER_KEY`(base64 32B) 또는 `argos.master-key-file`(기본 `conf/master.key`, 0600, 설치 시 생성). 없으면 기동 거부(설치 스크립트가 만든다).
- AES-256-GCM, 96비트 랜덤 nonce, AAD = `<table>.<column>:<row id>`. 저장 형식 `v1:<key_id>:<nonce b64>:<ciphertext b64>`.
- 대상: `notification_channels.secret`, `command_results.payload`, `webhook_signing_keys`. 복호화는 전송·열람 시점에만, 메모리 보관 최소.
- 교체: 정식 명령은 `argos-admin secrets rekey [--new-key <path>] [--batch <n>]`, `argos-admin master-key rotate --new-key-file …`는 같은 명령의 별칭이다(C-238 (2)). `--new-key`가 없으면 설정된 현재 키(`argos.master-key-file`)로, 이전 키(`argos.security.master-key.previous-file`)로 암호화된 행을 다시 암호화하고, 있으면 그 파일의 키로 다시 암호화한다(이후 그 키를 `master-key-file`로 서버 재기동). 대상은 저장된 비밀값 전부(채널 설정·웹훅 서명 키·명령 결과·앱 user_id 솔트), 배치 트랜잭션(기본 100행)·진행률 → 감사 `MASTER_KEY_ROTATED`(key id·행 수만). 종료 코드 0 완료, 1 실패 또는 복호화 못 한 행 남음, 2 인자 오류.

### 8.3 개인정보 삭제 (`DeletionJobService`, SEC-33)

- `POST /api/v1/admin/privacy/deletions` 본문 `{user_id | ip, from, to(≤ 30일), app_id?}`(대상 값은 본문으로만 받는다. 쿼리스트링 형태와 `DELETE /admin/privacy/subjects`는 없다 — 서버·프록시 액세스 로그에 대상 값이 남지 않게, C-241 (3)·C-242 (1)) → 202 + 작업 id(`GET /api/v1/admin/privacy/jobs/{jobId}`) → `privacy_jobs`(UUID, 대상의 SHA-256만, 범위, status QUEUED) → 감사 `PRIVACY_DELETE_REQUESTED` → `argos-privacy-job` 스레드:
  1. `SELECT tx_id FROM xlog WHERE app_id IN (전체) AND ts BETWEEN … AND user_id = ?`(해시 모드면 입력을 같은 HMAC으로) → tx_id 목록(청크 10,000).
  2. `ALTER TABLE profile_step DELETE WHERE tx_id IN (…)` 청크별, `ALTER TABLE xlog DELETE WHERE … AND user_id = ?`.
  3. `system.mutations`를 폴링해 완료 확인 → status DONE, 삭제 행수 기록.
- 롤업·통계는 집계값이라 대상에서 제외하고 문서·응답에 명시한다. `dictionary`의 서비스 이름에 user_id가 들어간 경우는 F-A29 정규화로 예방하고, 남은 것은 관리자 사전 삭제 API.

## 9. ops

### 9.1 야간 정합 검사·재구축 (F-S22, D-14)

- `ReconcileJob`(`argos.ops.reconcile.cron`, 기본 `0 0 3 * * *` 서버 TZ, `argos.ops.reconcile.enabled=false`면 예약하지 않음, C-220 (3)): 전날 UTC 일자를 롤업 락(PG advisory lock, CLI와 공유) 아래에서 한 번에 검사한다. 비교마다 쿼리 1개로 전체 앱을 훑고 차이가 있는 앱만 돌려준다(`ConsistencyChecks`, 13 §6.3 (13)(14)).
  - D-03: `xlog` 대 `app_stat_1m`·`service_stat_1m`·`instance_stat_1m`, 전 kind, 분 × 롤업 키(시간을 뺀 `GROUP BY` 열) 단위로 행 수를 비교한다. 같은 방식으로 `rollup_1m`(`error_stat_1m`·`sql_stat_1m`·`ext_stat_1m`·`metric_1m` 대 원본)과 `rollup_1h`(각 1h 롤업 대 1m 원천, 시 단위)도 본다(C-220 (6)). 불일치 분 수 → `reconcile_results`(PG V005: day, app_id, check_name, table_name, mismatch_minutes, rebuilt, rebuild_result, detail) + 게이지 `argos_reconcile_mismatch_minutes{app}`(재구축 전 첫 검사의 D-03 분 수 합, 다음 실행까지 유지, C-220 (7)).
  - D-12: `Σ xlog.sql_count` 대 `Σ sql_stat_raw.count`(`ext_count` 대 `ext_stat_raw`도). 분 단위 비교에 C-57 상한(그 분에 걸치고 분 경계를 넘는 트랜잭션의 수)을 분 경계로 적용하고, 일 단위(자정을 넘는 트랜잭션 수 상한) 판정은 `detail`에 둔다(C-220 (6)). 불일치는 "수집 유실 의심"으로 기록만(재구축 대상 아님 — 서로 다른 스트림).
  - 불일치 롤업은 그날 파티션을 `RollupRebuilder`로 자동 재구축하고 다시 검사한다(늦게 온 행이 경합하면 한 번 더, 최대 2회). 실행마다 감사 `CONSISTENCY_CHECKED`(actor system).
- `RollupRebuilder`: `rollups/<table>.sql`(MV와 공유하는 SELECT)을 `INSERT INTO <table>_rebuild SELECT … WHERE toDate(ts) = D` → `ALTER TABLE <table> REPLACE PARTITION D FROM <table>_rebuild` → 같은 달 1h 롤업을 1m에서 같은 방식으로(`REPLACE PARTITION`은 MV를 거치지 않으므로 1h 이중 집계가 없다, 13 §13.2). 파티션 전체(전 앱)를 재구축하며 앱 단위 재구축은 없다(C-59 (c)). 전후 digest(키 수 + 키별 `cityHash64` 합)를 비교·출력한다. CLI `argos-admin rollup rebuild --date <d> [--table …]`, 수동 정합 `argos-admin consistency check --date <d> [--rebuild]`, Apdex 소급 `argos-admin apdex reapply --app <id> [--service <id>] --from <d> --to <d>`(원본 보존 안의 `xlog.apdex_t_ms` 뮤테이션 후 그날들 재구축, D-17, 수동만). 감사 `ROLLUP_REBUILT`·`CONSISTENCY_CHECKED`·`APDEX_REAPPLIED`.

### 9.2 저장소 상태·비상 보존 (F-S23)

- `StorageHealth` 1분 주기: `system.parts`(테이블·파티션별 활성 수), `system.merges`, `system.events`(InsertedRows, DelayedInserts, RejectedInserts), `system.disks`, `system.query_log` p99(최근 5분), `MemoryTracking`(`argos_ch_memory_tracking_bytes`, C-239 (1)). 메트릭 `argos_ch_*`. 임계: parts/파티션 300 경고·1,000 심각, DelayedInserts > 0 경고.
- `EmergencyRetention`(DROP 순서는 13 §8이 정본, C-238 (1)): ClickHouse 디스크 사용률 80%(`argos.ops.disk.warn-ratio`) 경고 → 90%(`emergency-ratio`)부터 85%(`argos.ops.emergency.target-ratio`) 아래가 될 때까지 상태 주기마다 일 파티션 1개씩 `DROP PARTITION`: `profile_step` 가장 오래된 파티션 → `metric`·`sql_stat_raw`·`ext_stat_raw` 중 가장 오래된 파티션 → `xlog` 가장 오래된 파티션 순. 오늘(UTC) 파티션과 롤업은 건드리지 않는다. 각 DROP은 `events{type=retention_emergency}` + 심각 알림 + 감사 `RETENTION_EMERGENCY_DROP` + `argos_retention_emergency_drops_total{table}`. 95%(`stop-ratio`)에서는 ClickHouse insert를 멈추고 WAL만 쓴다(WAL 상한 내, 초과분 서버 드롭), 93% 아래에서 재개. DROP 뒤 `old_parts_lifetime`(480초) 동안 디스크가 바로 줄지 않아 추가 DROP이 날 수 있다(운영 문서에 명시, 예상 회수량 판정은 1.x).

### 9.3 마이그레이션 러너 (N-22)

기동 순서: ① 설정 검증 → ② 마스터 키·JWT 키 로드 → ③ PG Flyway(`db/pg/V*.sql`, 13 §13.1, PG 소유자 계정 `argos.postgres.owner.*`로 기동 중에만, C-115 (e)(f)·C-97) → ④ CH 러너 → ⑤ WAL 복구 → ⑥ gRPC·HTTP 리스너. CH 러너(`MigrationRunner`): `deploy/clickhouse/schema/V<n>__<name>.sql`을 번호순으로 읽어 `ch_schema_history(version, checksum, applied_at, duration_ms, success)`(PG)와 대조. 적용된 버전의 체크섬이 다르면 기동 거부(`--repair`로만 우회). 스크립트는 `;` 분리 문장 단위 실행, 문장 타임아웃 10분, 멱등(`IF NOT EXISTS`). MV 교체는 스크립트 안에서 4단계(새 MV 생성 → 백필 `INSERT … SELECT` 범위 → 읽기 전환은 테이블 이름 설정으로 → 구 MV DROP)를 따르며 각 단계가 별도 버전이다.

### 9.4 자기 메트릭 (F-S10·F-S20)

Micrometer → Prometheus 레지스트리. 전체 목록: `argos_collector_received_total{type}`, `argos_collector_rejected_total{reason}`(사유는 소문자 토큰이고 트레일러 `argos-reject-reason`과 같다. 토큰 판정 `token_unknown`·`token_expired`·`token_revoked`·`token_store_unavailable`, 세션 `server_sessions`·`session_limit`·`session_rate`, WAL 지연 `wal_slow` 등. 토큰 인증 실패는 이 카운터의 `token_*` 사유로 센다(별도 인증 실패 카운터는 없다, C-159 (3)·(6))), `argos_collector_dropped_total{reason=quota|wal_full|dead_letter}`(`dead_letter`: ClickHouse가 결정적으로 거부한 블록을 3회 뒤 dead-letter 영역으로 옮긴 행 수, 서버 드롭 알림이 같은 카운터를 읽는다, C-158 (3)·C-238 (6)), `argos_collector_unknown_enum_total{field}`, `argos_collector_session_messages_total{type}`(세션 스트림 메시지 종류별 수, 에이전트가 스트림을 읽지 않아 답하지 않은 heartbeat는 `type="heartbeat_ack_skipped"`, C-159 (3)), `argos_sessions_active`, `argos_instances{state}`, `argos_wal_bytes`, `argos_wal_segments`, `argos_wal_queued_bytes`(게이지, 라이터 큐에서 적재를 기다리는 데이터 바이트, C-157 (6)), `argos_wal_fsync_seconds`(히스토그램), `argos_ingest_lag_seconds`(히스토그램. 외부 계약은 버킷 시리즈 `_bucket{le}`·`_sum`·`_count`이고 quantile 시리즈는 노출되지 않는다(percentile histogram과 함께 쓰는 라이브러리 동작). p99는 `histogram_quantile(0.99, sum by (le) (rate(argos_ingest_lag_seconds_bucket[5m])))`처럼 계산하며 노드 간 합산이 된다. 서버 내부 p99(수집 상태·자기 알림)는 Timer를 직접 읽는다, C-255 (3)), `argos_ingest_errors_total{stage}`(`stage=active_gauge`: 액티브 게이지 표본 기록 실패, C-178 (1) 포함), `argos_ts_clamped_total{kind=session_offset|record_clamp}`(3.5 (3), C-129 (7)), `argos_ts_rejected_total`, `argos_late_arrivals_total`, `argos_dictionary_unresolved`, `argos_dictionary_overflow_total`, `argos_writer_rows_total{table}`, `argos_writer_inserts_total{table,result}`, `argos_writer_queue_rows{table}`, `argos_realtime_subscribers{topic}`, `argos_realtime_dropped_total{reason=late|bus_full|sink|backpressure|counter_late|metric}`(늦은 점·버스 가득·싱크 실패·느린 구독자 드롭·카운터 창 밖 늦은 점, WO-22; `metric`은 counter push의 JVM 표본 드롭(큐 가득·배치 상한·창 밖), C-220 (9)), `argos_instance_state_events_dropped_total`(상태 이벤트 큐 상한 초과), `argos_instance_state_write_failures_total`(상태·이벤트 PG 기록 실패), `argos_collector_sessions_closed_total{reason=idle_timeout|instance_merged}`(세션 idle 90초 종료·재기동 이름 병합, C-19·C-158 (2)), `argos_alert_evaluations_total`, `argos_alert_states{severity,state}`, `argos_notifications_total{channel,result}`, `argos_notification_failures_total{channel}`, `argos_alert_user_notifications_skipped_total{reason}`(개인 알림 메일을 받지 못한 사용자 수, 사유 `smtp_not_configured`·`user_inactive`·`no_email`·`not_member`·`no_access`·`duplicate_address`·`recipient_not_allowed`·`rate_limited`, ADR-0010 C-284 (6). 개인 메일의 발송 결과는 `argos_notifications_total{channel="user_email"}`), `argos_commands_finished_total{type,status}`(완료·실패·만료), `argos_commands_refused_total{type,reason}`(거부 사유), `argos_config_pushes_total{kind}`(변경 종류 config·kill_switch별 푸시 수, 변경 결과는 `config_changes`와 감사 `CONFIG_CHANGE_APPLIED`)(WO-26 구현 이름, C-238 (9)), `argos_ratelimit_rejections_total{scope}`, `argos_server_tls_cert_expiry_seconds`, `argos_agent_token_expiry_seconds{token_prefix}`, `argos_ch_parts_active{table}`, `argos_ch_delayed_inserts_total`, `argos_ch_disk_free_bytes`, `argos_ch_query_p99_seconds`, `argos_ch_memory_tracking_bytes`(ClickHouse `MemoryTracking`, 9.2, C-239 (1)), `argos_server_disk_usage_ratio{mount}`, `argos_reconcile_mismatch_minutes{app}`, `argos_privacy_jobs{state}`, `argos_clock_offset_ms{instance}`(게이지, 상위 50만). 서버 자기 메트릭은 `metric` 테이블에도 5초 격자로 기록해(`app_id = 0` 서버 가상 앱) UI 전체 현황이 쓴다.

로그 구성 요소(3.10, ADR-0010 C-280): `argos_logs_received_total`, `argos_logs_written_total`, `argos_logs_dropped_total{reason=quota|queue_full|timestamp|write_failed}`, `argos_logs_insert_errors_total`, `argos_logs_queue_rows`, `argos_logs_queue_bytes`.

힙 덤프(6.4, ADR-0010 C-282 (3)): `argos_heap_dumps_total{outcome=requested|upload_started|available|too_large|failed|expired}`(사건이 있을 때), `argos_artifacts_stored_bytes`(저장한 힙 덤프 파일 바이트, 기동부터).

범용 메트릭 저장소(3.11, ADR-0011 C-295 (2), 기동부터): `argos_metricstore_points_received_total`, `argos_metricstore_points_written_total`, `argos_metricstore_dropped_total{reason=invalid_name|invalid_label|invalid_unit|invalid_value|invalid_timestamp|unknown_entity|kind_conflict|apm_name|name_limit|cap_entity|cap_name|cap_total|cap_origin|cap_origin_entity|cap_custom_entity|custom_name_limit|queue_full|store_unavailable|write_failed}`, `argos_metricstore_insert_errors_total`, `argos_metricstore_queue_points`, `argos_metricstore_series_active`, `argos_metricstore_series_host_agent`(C-339 (3)). 호스트 에이전트 OTLP 수신(docs/27 3.3.9)의 거부는 `argos_collector_rejected_total{reason}`의 `host_token_missing|host_token_wrong_kind|host_token_unknown|host_token_revoked|host_token_expired|host_token_store_unavailable|host_data_points|host_rate|host_bound_to_other_token|host_new_hosts|host_token_hosts|host_limit|host_token_points|host_label_too_long|host_label_values|host_no_host_name|host_pipeline|host_check_name|host_custom_labels|host_custom_label_too_long|host_custom_unsupported`(C-343: 모르는 `argos.pipeline`, 검사 이름 규칙·20개 초과, 사용자 지표 라벨 10개·값 128자 초과·summary 등 지원하지 않는 종류)와 크기 위반 `host_<사유>`, 차단 `auth_blocked`(OTLP 전용 주소 계수기도 같은 사유).

네트워크 장비 모니터링(ADR-0011 C-307 (13) PD-11, docs/24 6.8, `argos.ndm.enabled`면 기동부터): `argos_ndm_devices{state=unknown|up|unresponsive|down|disabled}`, `argos_ndm_poll_duration_seconds{item}`(항목 실행 소요, 첫 실행부터), `argos_ndm_poll_lag_seconds`(가장 늦은 예정 대비 지연), `argos_ndm_workers_busy`, `argos_ndm_requests_total{type=get|getnext|getbulk,result=ok|timeout|error}`, `argos_ndm_varbinds_total`, `argos_ndm_dropped_total{reason=counter_reset|budget|varbind_cap|series_cap}`, `argos_ndm_utilization_clamped_total`, `argos_ndm_discovery_probes_total{result=found|no_answer|error}`, `argos_ndm_events_written_total{table=ndm_event}`·`argos_ndm_events_dropped_total{reason=queue_full|write_failed}`·`argos_ndm_events_queue`(장비 상태 이벤트 기록기 `NdmEventWriter`, docs/24 9.3: 넣은 행, 큐가 가득 차거나 쓰기가 끝내 실패해 버린 이벤트, 쓰기 대기 수. 기동부터), `argos_ndm_traps_total{result=accepted|rate_limited|too_big|auth_failed|unknown_community|malformed|queue_full|store_failed|deduplicated}`(트랩 수신, docs/24 8.3: 데이터그램마다 리스너 결과 1개, `deduplicated`·`store_failed`는 알림·행마다 추가로 센다), `argos_ndm_trap_queue_depth`(디코딩 뒤 처리 대기 알림 수, 상한 10,000). 트랩 계수 둘은 리스너가 꺼져 있어도 기동부터 있다.

AWS 계정 연결(ADR-0011 C-334, docs/27 3.1, 기동부터): `argos_aws_cloudwatch_metrics_requested_total`(계정 연결이 CloudWatch `GetMetricData`로 요청한 메트릭 수. CloudWatch는 요청한 메트릭 수로 과금하므로 계정 화면의 월 비용 추정과 맞춰 본다. RDS 대상의 CloudWatch 수집(docs/21 5.4) 요청은 세지 않는다), `argos_aws_cost_limited{account}`(계정 연결마다, 월 상한 때문에 CloudWatch 요청을 줄이고 있으면 1, 아니면 0. 러너가 그 계정을 처음 발견한 뒤부터 있고 계정을 지우거나 끄면 사라진다, docs/27 3.1.5).

호스트 에이전트 상위 프로세스(ADR-0011 C-343 (1), docs/27 3.3.12, 기동부터): `argos_host_processes_written_total`(기록기 `HostProcessWriter`가 `host_processes`(CH V012)에 넣은 행), `argos_host_processes_dropped_total{reason=queue_full|write_failed}`(큐 10만 행이 가득 차거나 쓰기가 10회 끝내 실패해 버린 행), `argos_host_processes_queue`(쓰기 대기 행 수). 수신 단계에서 버린 것은 `argos_collector_dropped_total{reason=host_process_name|host_process_queue_full}`(이름 없는 프로세스 리소스, 기록기 큐가 거절한 행).

### 9.5 인증서·진단 번들

- `CertReloader`(16 §3.1, C-238 (9)): `argos.collector.tls.reload.watch=true`(기본)면 cert·key·키 비밀번호 파일 디렉터리의 `WatchService`(`argos-tls-watch`)가 마지막 변경 5초 뒤(디바운스) 파일을 확인해 내용이 바뀌었으면 `SslContext`를 교체한다(새 연결부터, 디렉터리 교체형 갱신 포함). `false`면 수동 리로드만: `POST /api/v1/admin/tls/reload`, 또는 `argos-admin tls reload`가 남기는 요청 파일(`<data>/tls/reload.request`, 5초마다 확인). 실패하면 이전 컨텍스트를 유지하고 ERROR 1줄. 리로드 시도마다 감사 `TLS_RELOADED`. 만료 게이지 `argos_server_tls_cert_expiry_seconds{listener}`(만료 뒤 음수)와 알림용 `argos_server_tls_cert_expiry_days`.
- `DiagnosticBundle`(`argos-admin bundle`): 서버 로그 최근 7일, 유효 설정(비밀값·토큰 마스킹), 버전, `ch_schema_history`, 저장소 상태 스냅샷, 세션 목록(토큰 prefix만), 시스템 정보 → tar.gz.

### 9.6 사전 정리 야간 잡 (SEC-13)

- `DictionaryCleanupJob`(`argos.ops.dictionary-cleanup.cron`, 기본 `0 30 3 * * *` 서버 TZ, `argos.ops.dictionary-cleanup.enabled`(기본 true)가 false면 예약하지 않음, C-244 (4)): `last_seen`이 90일 넘게 지난 사전 항목을 배치로 지우고(`argos-admin cleanup dictionary`와 같은 문장), 지운 키를 수집 경로 `DictionaryResolver` 캐시에서도 뺀다. 그 키를 다시 쓰는 행이 오면 에이전트에 `DictionaryRequest`로 다시 받아 저장한다. 실행마다 INFO 1줄(건수·소요, 사전 텍스트 없음), 실패는 WARN 1줄 후 다음 밤에 다시. 여러 노드에서 돌아도 무해하다.
- 1.0 한계(수용): `last_seen`은 `DictionaryEntries` 수신 때만 갱신되므로 90일 넘게 도는 에이전트의 사용 중 항목도 지워질 수 있다(위의 재요청으로 복구). CLI `cleanup dictionary`는 실행 중 서버·다른 노드의 캐시를 비우지 못한다. 운영 문서(`docs/ops/admin-cli.md`)에 적는다.

## 10. 설정 레퍼런스 (`argos.*`, 환경변수는 Spring 규칙 `ARGOS_…`)

| 키 | 기본값 | 설명 |
|---|---|---|
| `argos.collector.port` | 9100 | gRPC 포트 |
| `argos.collector.bind` / `server.address` | `0.0.0.0` / (모든 인터페이스) | 컨테이너 안 gRPC·HTTP 리슨 주소. `ARGOS_GRPC_BIND`·`ARGOS_HTTP_BIND`는 Compose의 호스트 게시 주소(`ports:` 보간)이고 서버는 읽지 않는다(C-113) |
| `argos.collector.tls.enabled` / `cert-file` / `key-file` | true / `conf/tls/server.crt` / `conf/tls/server.key` | |
| `argos.collector.allow-plaintext` | false | SEC-08 |
| `argos.collector.max-message-bytes` | 4194304 | 해제 후. 범위 1KiB~63MiB(상한 승인), -Xmx4g 기준 권장 상한 16MiB(C-157 (5)) |
| `argos.collector.limits.*` | 11 문서 `Limits` 값 | ServerHello로 전달 |
| `argos.collector.quota.tx-per-second` / `steps-per-second` / `metrics-per-5s` / `stats-per-10s` | 2000 / 20000 / 1000 / 6000 | 인스턴스당. 통계 행 버킷 용량은 2배(12,000, C-130 (4)·C-157 (3)) |
| `argos.collector.session.max-per-token` / `new-per-minute` / `instances-per-app` / `new-instances-per-hour` | 100 / 60 / 1000 / 100 | |
| (설정 키 없음) 서버 전체 동시 세션 | 5000 | 상수 `HelloService.MAX_SESSIONS`(C-157 (1)). 초과 Hello는 `RESOURCE_EXHAUSTED`(사유 `server_sessions`, retry-after 60초), 활성 세션이 있는 인스턴스의 재접속(REPLACED)은 상한과 무관. 세션당 힙 약 14.6KiB(5,000개 약 71MiB, 공유 머신 INVALID 실측)로 상수를 유지한다(C-244 (5)) |
| `argos.collector.auth-fail.per-ip-per-minute` / `block-minutes` | 20 / 10 | |
| `argos.collector.heartbeat-interval` / `suspect-after`(별칭 `stale-after`) / `down-after` / `down-after-close` / `busy-max` / `busy-evidence-window` / `bye-grace` / `startup-grace` / `session-idle-timeout` / `outage-min` | 5s / 12s / 20s / 15s / 60s / 10m / 5m / 60s / 90s / 10s (2026-12-08 변경, 사용자 승인, C-320. 이전 30s / 60s / 180s / - / - / - / 5m) | F-S28, §4.2 |
| `argos.wal.dir` / `max-bytes` / `segment-bytes` / `fsync-interval-ms` / `warn-ratio` | `data/wal` / 10GiB / 256MiB / 10 / 0.8 | |
| `argos.writer.flush-interval-ms` / `flush-rows` / `queue-rows` | 2000 / 50000 / 200000 | |
| `argos.clickhouse.url` / `database` / `table-prefix` / `writer.user` / `writer.password-file` / `reader.user` / `reader.password-file` / `migrator.user` / `migrator.password-file` / `timezone` | `http://clickhouse:8123` / `argos` / `""` / `argos_writer` / … / `argos_reader` / … / `argos_migrator` / … / UTC | migrator는 기동 중 CH 러너만(C-96, DSN-13-11·13-12) |
| `argos.postgres.url` / `user` / `password-file` | (없음) / `argos_app` / (없음) | 서버 런타임 계정 |
| `argos.postgres.owner.user` / `owner.password-file` / `audit.user` / `audit.password-file` | `argos` / (없음) / `argos_audit` / (없음) | 소유자 계정은 기동 중 Flyway·CH 이력에만, `argos_audit`는 감사 파티션 보존 작업(8.1)만. 역할 생성은 `deploy/postgres/roles.sql`(C-96·C-97) |
| `argos.master-key-file` | `conf/master.key` | 또는 `ARGOS_MASTER_KEY` |
| `argos.web.public-url` | (필수) | Origin 검사·딥링크 생성 |
| `argos.auth.access-ttl` / `refresh-idle-ttl` / `refresh-max-ttl` / `max-sessions-per-user` | 15m / 8h / 24h / 5 | |
| `argos.auth.password.min-length` / `max-length` / `banned-list-file` | 12 / 128 / 내장 | |
| `argos.auth.lockout.failures` / `base-minutes` | 10 / 15 | 누진 ×2 |
| `argos.auth.setup-token-ttl` | 30m | |
| `argos.ratelimit.login-per-ip-per-minute` / `api-per-user-per-second` / `export-per-user-per-minute` | 20 / 50 / 10 | |
| `argos.alert.evaluation-interval` / `group-window` / `window-retention` | 10s / 30s / 15m | |
| `argos.alert.webhook.allow-http` / `allow-cidrs` / `timeout` | false / [] / 5s | SEC-51 |
| `argos.alert.smtp.*` | STARTTLS 필수 | SEC-54 |
| `argos.alert.recommended-rules.enabled` | true | F-S24 |
| `argos.agent.auto-register.<env>` | `default: true` | F-S30 |
| `argos.instance.archive-after` / `purge-after` | 7d / 30d | |
| `argos.retention.xlog` / `profile` / `stat` / `metric` / `rollup-1m` / `rollup-1h` / `command-results` / `audit` / `alert-events` | 30d / 7d / 14d / 14d / 90d / 365d / 30d / 365d / 365d | 기동 시 TTL 적용(13 문서 절차) |
| `argos.retention.reports` | 365d | PG `reports`(+ `report_deliveries`) 보존, 야간 정리 5.7(C-275) |
| `argos.retention.logs` | 7d | ClickHouse `logs` 보존(1~90일, C-280). `ARGOS_RETENTION_LOGS_DAYS` |
| `argos.retention.heap-dumps-days` | 7 | 저장한 힙 덤프 파일 보관 일수(1~30, C-282 (3), SEC-94). `ARGOS_RETENTION_HEAP_DUMPS_DAYS` |
| `argos.artifacts.dir` | data/artifacts | 힙 덤프 암호화 파일 디렉터리(0700, 파일 0600, C-282 (3)) |
| `argos.artifacts.max-total-bytes` | 10GB | 저장 힙 덤프 전체 상한. 넘으면 업로드 거부(`storage_full`)·요청 409 |
| `argos.logs.instance-rows-per-second` / `app-rows-per-second` | 1000 / 5000 | 로그 줄 쿼터(3.10) |
| `argos.logs.queue-rows` / `queue-max-bytes` | 200000 / 64MB | 로그 메모리 큐 상한 |
| `argos.logs.flush-interval` / `flush-rows` | 1s / 20000 | 로그 라이터 블록 |
| `argos.privacy.default-ip-mode` | masked | 설치 마법사 기본 선택(미결 18) |
| `argos.ops.reconcile.cron` | `0 0 3 * * *` | |
| `argos.ops.dictionary-cleanup.cron` / `enabled` | `0 30 3 * * *` / true | 9.6 사전 정리 야간 잡(C-244 (4)) |
| `argos.ops.report-cleanup.cron` / `enabled` | `0 10 4 * * *` / true | 5.7 리포트 야간 정리(C-275) |
| `argos.ops.disk.warn-ratio` / `emergency-ratio` / `stop-ratio` | 0.8 / 0.9 / 0.95 | F-S23 |
| `argos.ops.storage-health-interval` | 1m | |
| `argos.audit.sinks` | `[postgres]` | + `syslog://host:514`, `file:logs/audit.jsonl` |
| `argos.ui.log-link-template` | (없음) | F-U18 |
| `argos.ui.active-thresholds-ms` | 1000,3000,8000 | 액티브 트랜잭션 화면 경과시간 색 기준(ms 3개, 양수·오름차순·최대 1일). 틀리면 기동 WARN 1줄 + 기본값. `GET /apps/{id}/active`의 `default_thresholds_ms`로만 전달(REST 전용, WS push에는 없음). 화면은 뷰어 브라우저 값 > 이 값 > 1/3/8초(C-225 (3), C-241 (1)) |
| `argos.ndm.enabled` / `workers` / `sockets` / `receive-buffer-bytes` / `profile-dir` / `max-devices` | true / 32 / 1 / 4194304 / `/data/ndm/profiles` / 5000 | 네트워크 장비 모니터링(ADR-0011 C-307, docs/24 2.3·2.4·4.5): 폴링 켜기(등록·API는 꺼져도 동작), 플랫폼 작업자 1~128, 공유 UDP 소켓 1~4, 소켓당 요청 수신 버퍼, 사용자 프로필 디렉터리, 장비 상한 |
| `argos.testing.ndm-allow-loopback` | false | 개발 빌드 전용(릴리스 무시): 루프백 주소 장비를 허용(JVM 안 가짜 SNMP 에이전트 시험) |
| `argos.server.timezone` | UTC | 알림 메시지 표기용(저장은 항상 UTC, `ARGOS_TZ_DISPLAY`, C-115 (a)) |
| `management.server.port` / `management.server.address` / `argos.metrics.allow-cidrs` / `argos.metrics.token-file` | 8081 / 127.0.0.1 / [] / (없음) | SEC-55, C-7. 스크랩은 베어러 토큰 필수(베이직 없음, C-115 (b)~(d)). 컨테이너는 `MANAGEMENT_SERVER_ADDRESS=0.0.0.0` + 호스트 게시 기본 `127.0.0.1:8081`(C-114) |
| `argos.security.kiosk.enabled` / `idle-ttl` / `max-ttl` | false / 1d / 30d | 상황판 세션(7.2, 16 §15 #15, C-106 (5)) |

금지 비밀번호(`changeme`, `argos`, `password`, 빈 값)로 DB 접속 설정이 오면 기동 거부(SEC-74). 알 수 없는 `argos.*` 키는 WARN(O-R03).

## 11. 스레드·실행기·메모리

| 풀 | 스레드 | 역할 |
|---|---|---|
| gRPC boss/worker | 1 / 코어 수 | 네트워크 I/O |
| `argos-grpc-exec` | 8 고정 | 인터셉터·상한 검사·WAL append 대기 |
| `argos-wal-writer` | 1 | append·그룹 fsync |
| `argos-ingest` | 4 | 디코드·정규화·행 변환 |
| `argos-ch-writer-<table>` | 5(테이블당 1) | 블록 insert |
| `argos-dict-writer` | 1 | PG 사전 upsert |
| `argos-realtime` | 1 (Reactor `Schedulers.single`) | 100ms 묶음 |
| `argos-session-monitor` | 1 | 상태 전이 10초 |
| `argos-alert-eval` / `argos-notify` | 1 / 4 | 평가 / 채널 전송 |
| `argos-command` | 1 | TTL·결과 조립 |
| `argos-profiling` | 1 | 프로파일링 세션 응답·5초 틱·보존(C-279 (6)) |
| `argos-integrations-timer` / `argos-integrations-<n>` / `argos-integrations-test-<n>` | 1 / 8 / 2 | 통합 실행기 1초 틱 / 대상 수집 주기(동시 대상 8개 이하) / 연결 시험(동시 2, 6.5) |
| `argos-kafka-scheduler` / `argos-kafka-<n>` / `argos-kafka-test-<n>` | 1 / 4 / 2 | Kafka 실행기 1초 틱 / 클러스터 수집(동시 4개 이하) / 연결 시험(C-335) |
| `argos-aws-scheduler` / `argos-aws-<n>` | 1 / 4 | AWS 계정 실행기 1초 틱 / 계정×리전 수집(동시 4개 이하, C-334). 연결 시험은 요청 스레드(동시 2) |
| `argos-ops` | 1 | 정합·상태·보존·GC |
| `argos-privacy-job` | 1 | 삭제 뮤테이션 |
| `argos-log-writer` | 1 | 로그 블록 insert(3.10, C-280) |
| `argos-reports` / `argos-report-send` / `argos-report-cleanup` | 1 / 2 / 1 | 리포트 예약 틱(매분) / 리포트 발송·재시도(대기 ≤ 1,000) / 야간 정리(5.7) |
| web(Tomcat) | 가상 스레드(`spring.threads.virtual.enabled=true`) | REST·WS |

메모리: JVM `-Xmx4g`(17 문서 예산 5 GiB 중 1 GiB는 Netty 직접 메모리·메타스페이스). 알림 윈도(`WindowProvider`)는 앱당 서비스 시리즈 500·외부 호스트 시리즈 500으로 제한하고(넘는 시리즈의 표본은 버리고 센다), 1초 슬롯은 HdrHistogram 객체 대신 비어 있지 않은 버킷만 long 목록(버킷 최저값<<40 | count)으로 두며 창을 읽을 때 같은 설정(1ms~1h, 유효 숫자 2)의 히스토그램 하나에 합친다. 백분위는 원시 표본을 직접 기록한 히스토그램과 비트 단위로 같다(`WindowPercentileEquivalenceTest`). 예산은 30앱 × 500서비스 외삽 400 MiB(힙의 10%) 이하이고 실측 외삽 339.4 MiB(슬롯 48바이트)를 `WindowHeapBudgetTest`가 단언한다(N-06 5,000 TPS 기준). 노드당 약 15,000 TPS 이상(N-06의 약 3배)에서는 점유 슬롯이 늘어 이 예산을 넘을 수 있다. 목표 장비 full 실행(WO-51·WO-53)의 class histogram으로 다시 확인한다(C-244 (1), C-245 (1)). 라이터 큐 200,000행 × 5 테이블 ≈ 300 MB 상한.

## 12. 테스트 포인트 (03 문서 3.2·3.5 대응)

| 테스트 | 검증 | 03 항목 |
|---|---|---|
| WAL 내구성 | 1,000 배치 ack 후 `kill -9` → 재기동 → count(xlog) = 보낸 수, 중복 0 | 3.2 D-13 |
| 중복 재전송 | 같은 (epoch, seq) 100회 → `ACK_DUPLICATE`, 행 수 불변, 롤업 불변 | 3.2 |
| ClickHouse 30분 중단 | WAL 누적 → 복구 → 재적재 → 정합 0, INTENT/COMMIT 복구 경로 | 3.2 |
| 늦은 도착 | 1시간 전 ts 2만 행 → 롤업 갱신, 실시간 미발행, late 카운터 | 3.2 D-15 |
| 타임스탬프 가드 | +10s clamp, −8d 거부, 카운터 | D-15 |
| 쿼터 | 과다 전송 → `ACK_PARTIAL_DROP`, 다른 인스턴스 지연 영향 없음 | 3.5 SEC-12 |
| 상한 5종·gzip 폭탄 | 1MB→1GB 거부, 메모리 상한 유지 | 3.5 SEC-11 |
| 토큰 수명주기 | 발급 원문 1회·해시 보관·회전 동시 유효·폐기 5초 내 세션 종료·만료 거부 | 3.5 SEC-01~06 |
| 생존 판정(C-320) | 스트림 종료 즉시 STALE·15초 DOWN, 공백 12초 STALE·20초 DOWN, 증거 있으면 BUSY·60초 DOWN, 기동 유예 60초, Bye 5분, 흔들림 WARN, 수집 중단 구간·`pauses[]` | 18 A.28 T-SV-386~399 |
| JENNIFER P0 서버(C-310~C-319) | JDBC 자원 문제 적재·조회·템플릿, 새 채널 4종(형식·목적지 검증·비밀값·재시도), 사용자 설정, 액티브 상세·부분 프로파일 | 18 A.28 T-SV-360~385 |
| 세션 검사 순서 | 11 문서 5장 7개 경로 각각의 코드·사유 | 3.5 |
| 상태 머신 | heartbeat 중단 12s → STALE, 20s → DOWN(2026-12-08 변경, 이전 60s·180s, C-320), Bye 후 5분 내 재접속 → 알림 0 | 3.2 F-S28 |
| 알림 | 지속·복구 임계치·NO_DATA·기동 유예·최소 표본·그룹핑·재알림·ACK 전이 테스트 | 3.2 |
| SSRF | 금지 대역 10종 저장 400, 리다이렉트 미추종, allow-cidrs 통과, 응답 본문 비노출 | 3.5 SEC-51 |
| 채널 비밀값 | DB 평문 부재, GET 마스킹, 키 교체 후 복호화 | 3.5 SEC-52 |
| 권한 매트릭스 | OpenAPI(springdoc 런타임 스펙과 커밋된 `docs/api/openapi.yaml`, C-110)에서 생성한 (엔드포인트 × 역할) 전수, 미주석 엔드포인트 기동 실패 | 3.5 SEC-49 |
| 세션 쿠키 | 플래그, 15분 만료, 회전·재사용 탐지 → 전체 폐기, 역할 변경 즉시 403, 로그아웃 후 401, WS 1초 내 종료 | 3.5 SEC-40~44 |
| CSRF·Origin | 헤더 없는 POST 403, 교차 Origin 403 | 3.5 SEC-43 |
| 설정 토큰 | 없이 403, 재사용 403, 관리자 존재 시 404 | 3.5 SEC-47 |
| 명령 | 권한 매트릭스 3×5, 타인 결과 403, TTL 만료, 동시 1, 암호화 저장 | 3.5 SEC-21~24 |
| 하드 캡 | 불허 키 propose 400(인스턴스 명시), 에이전트 거부 결과 기록 | 3.5 SEC-23 |
| 감사 카탈로그 | enum 전부 발생 → 행 단언, UPDATE/DELETE 권한 없음 | 3.5 SEC-80~82 |
| 삭제 API | user_id·IP 기준 삭제 후 0건, 뮤테이션 상태 | 3.5 SEC-33 |
| 소스 선택 | 범위별 raw/1m/1h + 마지막 2분 raw, 분 경계 미정렬 D-03 일치 | 3.2 |
| 읽기 전용 | 모든 조회가 `argos_reader`·쿼리 설정 경유(`system.query_log`) | 3.2 |
| 마이그레이션 | 빈 DB·이전 버전+1/100 데이터 두 경로, 체크섬 불일치 기동 거부 | 3.2 N-22 |
| 부하 | 1,000 TPS 5분 적재 지연 p99 ≤ 5초(커밋), 5,000 TPS 1시간(릴리스 전, N-06) | 3.2 |
| 정합 잡 | 합성 불일치 주입 → 탐지 → 재구축 → 바이트 동일 | D-14 |
| 자기 메트릭 | 9.4 목록 전부 노출, Actuator env 404, prometheus 무인증 401 | SEC-55 |

## 13. 요구 ID 대응표

| 요구 | 대응 절 |
|---|---|
| F-S01, SEC-01~08, SEC-15 | 3.1, 7.1 |
| F-S02, D-13, D-14 | 3.4, 3.8, 9.1 |
| F-S03, SEC-44 | 3.7 |
| F-S04 | 14 문서(계약), 3.7 소스 선택은 `api.SourceSelector` |
| F-S05, SEC-40~48 | 7.2 |
| F-S06, F-S17, F-S24, F-S25, F-S26, F-S27, F-S31, SEC-39, SEC-51~54 | 5장 |
| F-S07, F-S29, SEC-21~24 | 6장 |
| F-S08, SEC-80~84 | 8.1 |
| F-S10, D-06, D-15, D-18, D-19 | 3.3, 3.5, 9.4 |
| F-S12(C-275) | 5.7 |
| F-S16, D-17 | 3.5 (5) |
| F-S19, SEC-36 | 3.5 (4) |
| F-S20, SEC-55 | 9.4, 7.4 |
| F-S21, F-A22, D-12, D-20 | 3.6 |
| F-S22 | 9.1 |
| F-S23, N-18 | 9.2 |
| F-S28, D-02 | 4장, 11 문서 9장 |
| F-S30 | 4.4 |
| F-S32, SEC-33 | 8.3 |
| F-S33, SEC-11~14 | 3.3, 9.6(SEC-13 사전 정리) |
| N-05 | 3.2(ack 비동기), 3.9 |
| N-06, N-15 | 3.8, 12장 부하 |
| N-08 | 10장 retention, 13 문서 |
| N-22 | 9.3 |
| N-23 | 5.4 (10초 평가 + 통지 ≤ 20초) |
| N-25 | 6.2 |
| SEC-22, SEC-52 | 8.2 |
| SEC-49·50 | 7.3 |
| SEC-56 | 7.4 |

## 14. 설계 결정

| ID | 결정 | 대안 | 선택 이유 | 영향 요구 |
|---|---|---|---|---|
| DSN-12-01 | ack는 WAL fsync 직후, 적재는 비동기 | insert 후 ack | 에이전트 지연·버퍼와 서버 적재를 분리, 내구성은 WAL이 보장 | D-13, N-05 |
| DSN-12-02 | 블록 경계를 WAL 자체의 INTENT/COMMIT 레코드로 기록 | 별도 인덱스 파일 | 단일 fsync 경로, 복구 로직 단순 | D-13 |
| DSN-12-03 | 중복 제거 윈도는 메모리 + WAL 복원(PG 미사용) | PG 테이블 | 핫패스에 DB 왕복 없음 | D-13, N-06 |
| DSN-12-04 | 쿼터 초과는 배치 뒤쪽 항목부터 제거, 배치 전체 거부 아님 | 전체 거부 | 정상 트래픽 보존, 드롭 수 정확 집계 | SEC-12, D-06 |
| DSN-12-05 | 사전 해석을 기다리지 않고 id만 적재, PG upsert 비동기 | 동기 해석 | 적재 지연·결합도 | D-08, N-15 |
| DSN-12-06 | 에러 그룹 지문은 서버가 insert 전에 계산해 `xlog.error_group_id`에 저장 | 조회 시 계산 | 30일 관련 트랜잭션 조회를 원본 컬럼으로 | F-S19 |
| DSN-12-07 | 알림 지표는 15분 메모리 윈도(HdrHistogram) + 그 이상은 1m 롤업 쿼리 | 전부 ClickHouse | 10초 평가·30초 통지(N-23)를 적재 지연과 무관하게 | N-23 |
| DSN-12-08 | 상태 모델 STALE 60초 / DOWN 180초 / Bye 유예 5분 → **2026-12-08 변경(사용자 승인, ADR 초안 C-320)**: 스트림 종료 즉시 STALE('다운 의심'), heartbeat 5초·공백 12초 STALE·20초 DOWN, 종료 뒤 15초 DOWN, GC·정지 증거가 있으면 BUSY(최대 60초), Bye 유예 5분 유지, 서버 기동 유예 60초 | 이전 값 유지 / TCP 탐침 / 서버 PING | 프로세스 종료를 0초에, 다운을 20초 안에 판정하면서 긴 GC를 다운과 구분. 탐침은 DSN-02-22 위반, PING은 GC 정지를 다운으로 만든다. 롤링 재기동(Bye) 오탐 0 유지 | F-S28, S-17 |
| DSN-12-09 | 설정 변경은 대상 인스턴스 `remote_config_allow` 교집합으로 서버에서 선검증, 에이전트가 재검증 | 서버 검증만 | 하드 캡 이중 안전 | SEC-23 |
| DSN-12-10 | 사용자 세션은 JWT 15분 + 서버 세션 레코드(5초 캐시) 조합 | 순수 JWT / 순수 세션 | 즉시 무효화와 무상태 검증 비용의 균형 | SEC-40~42 |
| DSN-12-11 | 권한은 `@RequiresRole` 주석 → OpenAPI `x-argos-role` → 기동 시 전수 검사 | 설정 파일 매트릭스 | 누락이 컴파일·기동 단계에서 잡힘 | SEC-49 |
| DSN-12-12 | 웹훅 전송은 DNS 해석 결과 IP에 고정 연결, 리다이렉트 금지 | 호스트명 연결 | DNS 리바인딩 차단 | SEC-51 |
| DSN-12-13 | 감사 로그 불변성은 DB 역할 권한으로 강제(앱 역할 INSERT·SELECT만) | 앱 코드 규약만 | 코드 결함이 있어도 삭제 불가 | SEC-82 |
| DSN-12-14 | 서버 자기 메트릭을 `metric` 테이블에 `app_id = 0`으로도 기록 | Prometheus만 | 전체 현황이 외부 Prometheus 없이 서버 상태를 보여줌 | F-S10, F-U17 |
| DSN-12-15 | 기동 순서: 설정 → 키 → PG Flyway → CH 러너 → WAL 복구 → 리스너 | 리스너 먼저 | 복구 전 수신 금지로 중복·순서 문제 제거 | N-22, D-13 |

## 15. 미결·가정

| # | 항목 | 가정 | 확인 |
|---|---|---|---|
| 1 | grpc-java 해제 후 크기 제한 적용 지점 | `maxInboundMessageSize`가 해제 후 적용 + `BoundedInputStream` 안전망 | SEC-11 gzip 폭탄 테스트로 실측 |
| 2 | ClickHouse `insert_deduplication_token` + `deduplicate_blocks_in_dependent_materialized_views`가 비복제 MergeTree에서 번들 버전대로 동작 | 동작 | WO-03 Q15 |
| 3 | HdrHistogram 메모리(서비스 500 × 15분) | 닫음(C-245 (1)): 압축 슬롯으로 30앱 × 500서비스 외삽 339.4 MiB ≤ 예산 400 MiB(11장). 노드당 약 15,000 TPS 이상은 예산 초과 가능 | 목표 장비 full 실행 class histogram 재확인(WO-51·WO-53) |
| 4 | Tomcat 가상 스레드로 REST·WS 처리 시 핀닝 이슈 | 없음(JDK 21+) | 부하 테스트 |
| 5 | EdDSA JWT 서명(Ed25519) 라이브러리 | Nimbus JOSE 또는 JDK 15+ 내장 | 19 문서 의존성 허용 목록 |
| 6 | `system.mutations` 폴링으로 삭제 완료 판정 | 가능 | 13 문서 |
| 7 | 알림 윈도 백분위를 HdrHistogram으로 할 때 롤업(tDigest/BFloat16/DD)과의 값 차이 | 알림 평가용이므로 허용 | 문서에 "알림 p95는 메모리 윈도 기준" 명시 |
| 8 | 서버 TZ 기본 `Asia/Seoul` | 알림 메시지 표기용만, 저장은 UTC | — |
| 9 | gRPC health 서비스 미인증 노출 | 닫음(C-130 (5)): 등록하지 않는다. HTTP health는 관리 포트 8081 | - |
| 10 | (C-320) 5,000 인스턴스 서버 재기동 뒤 재접속 몰림에서 IP당 Hello 상한(T-SEC-15)이 NAT 뒤 다수 에이전트를 막는지 | 상한 안 | 부하 시험 재기동 장면(T-SV-396) |
| 11 | (C-320) 증거 없는 첫 긴 GC가 DOWN 오탐을 만드는 빈도 | 드묾(대개 힙 압박 보고가 앞선다) | 도그푸딩 1주: `confirmed_cause = gc_pause`인 DOWN 수 |
| 12 | (C-317) SNMP `base_oid` 기본값을 문서용 PEN 32473 아래에 둠 | 임시. 프로젝트 IANA PEN을 받으면 바꾼다 | PM |
| 13 | (C-315) Teams 수신 URL이 Workflows(Power Automate)와 이전 Office 365 커넥터에서 같은 본문을 받는지 | 둘 다 `type: message` + Adaptive Card 첨부를 받는다 | 시험 수신기 형식 시험 + 사람 확인(실제 Teams 테넌트) |
| 14 | (C-318) 본문 템플릿의 EUC-KR 등 비 UTF-8 인코딩 | 지원 안 함(UTF-8만) | 국내 SMS 중계기 수요가 생기면 `charset` 필드 가산 |
| 15 | (C-310) SQL별 FETCH_EXCESS 집계(롤업) | 하지 않음. `profile_step` 표본 기준 묶음만 | 사용 피드백 |

## 16. 다른 설계 문서에 요구하는 것

| 대상 문서 | 요구 | 이유 |
|---|---|---|
| 13 저장소 | 테이블: `xlog`에 `error_group_id`·`apdex_t_ms`·`env`·`kind`·`dbc_wait_ms`·`request_id`·`dispatch_count`·`streaming`·`timed_out`·`incoming_trace`·`app_version_id(UInt64)`·`late UInt8`, `profile_step`에 DBC/COMMIT/ROLLBACK enum·`fetch_ms`·`repeat_count`·`batch_size`, `metric`에 `app_id=0` 서버 가상 앱 허용, `sql_stat_raw.kind·dbc_wait_sum_ms`, `ext_stat_raw.kind·timeout_count·connect_fail_count`. PG: `user_sessions`, `pending_registrations`, `config_changes`·`config_change_results`, `alert_rules(spec jsonb)`·`alert_rule_history`·`alert_states`·`notification_deliveries`·`webhook_signing_keys`, `privacy_jobs`, `reconcile_results`, `service_apdex_overrides`, `audit_logs` 역할 권한(INSERT·SELECT만), `ch_schema_history`. 롤업 SELECT를 `rollups/*.sql`로 분리(MV·재구축 공용). `REPLACE PARTITION` 재구축 절차. TTL 변경 절차 | 3.5·3.6·3.8·5·6·7·8·9장 |
| 14 API | 3.7 WebSocket 프레임 스키마, `source` 필드, `SourceSelector` 규칙(≤6h raw / ≤7d 1m / 그 이상 1h, 마지막 2분 raw), `/api/v1/auth/*`·`/setup/*`·`/admin/privacy/*`·`/commands/*`·`/config-changes/*`·`/alerts/{rules,events,channels,acks,mutes}`·`/apps/{id}/storage/health`·`/events` 계약, 에러 본문 `{code, message, details, request_id}`, `x-argos-role` 표기, 429 `Retry-After`, 알림 규칙 JSON Schema 공개 | 5·6·7·8장 |
| 15 UI | 토큰 발급 1회 표시 UX, 설정 변경 diff·인스턴스별 결과·되돌리기, 승인 대기, ACK, 채널 상태 배지, "갱신 중단 N초"(dropped 프레임), 설정 토큰 입력 마법사, IP 모드 선택 강제 | 3.7·4.4·5·6·7장 |
| 16 보안 | 7.1 토큰 캐시 무효화·IP 차단 구현 검토, 7.2 쿠키·JWT 키 관리·세션 캐시 5초의 수용 가능성, 8.2 봉투 암호화 포맷·키 교체 절차, DestinationValidator 테스트 벡터, 로그 토큰 치환 appender | 7·8장 |
| 17 배포 | 10장 설정 키를 Compose·tar 템플릿에 반영, WAL 디렉터리 분리 권장, `management.server.port 8081` 내부 전용(C-7, C-115 (d)), 마스터 키·JWT 키·설정 토큰 파일 생성·권한, 메모리 예산(JVM 4g + 1g) | 10·11장 |
| 18 테스트 | 12장 테스트 포인트의 하네스: 가짜 에이전트(5,000 TPS·쿼터·gzip 폭탄·재전송·epoch 리셋), `kill -9` 재시작, ClickHouse 중단 시나리오, SSRF 벡터, 권한 매트릭스 생성기, 감사 카탈로그 스냅샷 | 12장 |
| 10 에이전트 | 쿼터 `ACK_PARTIAL_DROP`·`Throttle` 처리, `SESSION_REQUIRED` 재수립, `REPLACED` 수신 시 재접속 금지(중복 기동 경고 로그), `remote_config_allow`·모드를 Hello에 정확히 보고 | 3.2·4.1 |
| 02 아키텍처(PM) | DSN-02-12 보강 제안: "블록 경계는 WAL INTENT/COMMIT 레코드로 기록"(DSN-12-02)을 전역 결정으로 승격할지 | 3.8 |
