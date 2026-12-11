# Argos 에이전트 상세 설계

| 항목 | 내용 |
|---|---|
| 문서 번호 | 10 |
| 문서 버전 | 0.1 (초안) |
| 작성일 | 2026-10-23 |
| 상태 | 설계 검토 중 |
| 만족시키는 요구 | F-A01~F-A36, D-01·D-04·D-08·D-11·D-12·D-19~D-26, N-01~N-04·N-26~N-30, SEC-06·20·23·24·25·26·31·32·34·35·36·37·38, O-P01 |
| 의존 문서 | 02 아키텍처(DSN-02-01~07·09·11·16·17·20·22), 11 프로토콜, 06 보안 요구 |
| 이 문서에 의존하는 문서 | 11 프로토콜, 12 서버, 13 저장소(사전 kind·frame), 18 테스트(하네스), 19 빌드(셰이딩·classdata) |

## 1. 범위와 원칙

이 문서는 `argos-agent.jar`의 내부 구조를 Claude Code가 작업 지시서 하나로 구현할 수 있는 수준으로 정한다. 프로토콜 메시지의 필드는 11 문서, 서버 측 처리는 12 문서가 정하며 여기서는 이름만 참조한다.

설계가 따르는 순서는 02 문서 2장 원칙과 같다. 안전성(앱 스레드 비블로킹, 예외·반환값·객체 동일성 불변경, 상한 있는 메모리) > 정확성(1요청 1트랜잭션, 1 SQL 1 step, 전수 통계) > 프라이버시 기본값 > 즉시성 > 단순성.

## 2. 모듈·패키지 구조

```
agent/
├─ agent-bootstrap/   JDK 8 타겟, 의존성 0. jar 루트에 .class로 배치 → bootstrap 클래스로더
│   io.argos.agent.AgentPremain              premain/agentmain/main(--check) 진입. 20줄. 리플렉션으로 AgentBootstrap 호출
│   io.argos.agent.bootstrap.AgentBootstrap  AgentClassLoader 생성, core 기동 위임
│   io.argos.agent.bootstrap.AgentClassLoader  inst/**.classdata 로더(package-private. 코어를 싣는 로더라 코어 패키지에 둘 수 없다, C-93)
│   io.argos.agent.bootstrap.AgentControl    core → bootstrap 상태(tracer·킬 스위치·모듈 상태·CaptureConfig) 변경의 유일한 통로. AgentBootstrap만 만든다(C-93)
│   io.argos.agent.bootstrap.Argos           정적 홀더: tracer(), enabled(), skip()
│   io.argos.agent.bootstrap.Tracer          Advice·helper가 쓰는 유일한 API(인터페이스)
│   io.argos.agent.bootstrap.TraceContext    트랜잭션 핸들(final). bootstrap 타입·primitive·String만 보관
│   io.argos.agent.bootstrap.Scope           activate()의 반환. close()로 이전 컨텍스트 복원
│   io.argos.agent.bootstrap.CallDepth       스레드·키별 중첩 카운터
│   io.argos.agent.bootstrap.ArgosThread     에이전트 스레드 마커(extends Thread)
│   io.argos.agent.bootstrap.KillSwitch      enabled 플래그(volatile)
│   io.argos.agent.bootstrap.ContextStore    필드 주입 + 약참조 맵 폴백 추상(VirtualField 상당)
│   io.argos.agent.bootstrap.StepType        int 상수: SQL=1 DBC=2 COMMIT=3 ROLLBACK=4 HTTP=5 METHOD=6 ASYNC=7 ERROR=8 STACK=9 MESSAGE=10 SUMMARY=11
│   io.argos.agent.bootstrap.Kind            int 상수: HTTP=1 BATCH=2 MESSAGE=3
│   io.argos.agent.bootstrap.DictKind        int 상수: SERVICE=1 SQL=2 CLASS=3 METHOD=4 THREAD=5 HOST=6 FRAME=7 METRIC=8 ERROR_GROUP=9 DB_TARGET=10 APP_VERSION=11 POOL=12(C-101)
│   io.argos.agent.bootstrap.CaptureConfig   수집 모드 불변 스냅샷(3장)
│   io.argos.agent.bootstrap.SqlState·FetchState·DbInfo·PoolKind  JDBC store 값(숫자·String만)과 풀 종류 상수(6.3·6.4, C-184)
│   io.argos.agent.bootstrap.ModuleHealth    모듈별 활성 플래그·에러 카운터(volatile boolean[], AtomicIntegerArray)
├─ agent-core/        JDK 8 타겟. inst/**.classdata → AgentClassLoader
│   io.argos.agent.core.boot        AgentStarter, ModuleReadEdgeListener, IgnoreMatchers, PoolStrategyCache
│   io.argos.agent.core.trace       TracerImpl, Transaction, StepBuffer, ActiveRegistry, Sampler, ServiceNameResolver, IgnoreRules, TxIdGenerator, TraceIds
│   io.argos.agent.core.stats       StatsAggregator, StatWindow(SQL), StatWindow(EXT)
│   io.argos.agent.core.sql         SqlNormalizer, SqlTokenizer, BindParameterCapturer, JdbcUrlParser, DbIdentity
│   io.argos.agent.core.context     AsyncContextCarrier, Propagation(W3C), TraceStateCodec, VirtualThreads, ThreadNames
│   io.argos.agent.core.metric      MetricRegistry, JvmMetrics, GcNameMapper, PoolRegistry, TomcatRegistry, MicrometerRegistry, SystemMetrics, CgroupReader, ActiveSnapshotter
│   io.argos.agent.core.transport   Sender, BatchAssembler, Queues(TransactionQueue, ProfileQueue, StatsQueue, MetricQueue, ActiveQueue), GrpcTransport, SessionClient, Backoff, DictionaryCache, ClockSync
│   io.argos.agent.core.config      AgentConfig, ConfigKeys, ConfigLoader, RemoteConfigGate, EffectiveConfig, ConfigHash
│   io.argos.agent.core.command     CommandDispatcher, ThreadDumpCommand, ThreadStackCommand, SelfDiagCommand, ReloadCommand, EnvDumpCommand, EnvMasker, Cooldown
│   io.argos.agent.core.watch       SlowStackWatcher, OverheadMonitor
│   io.argos.agent.core.guard       TransformErrorListener, SelfProtection
│   io.argos.agent.core.log         AgentLogger, RollingFileSink, StderrFallbackSink
│   io.argos.agent.core.check       CheckCommand, CheckReport
│   io.argos.agent.core.masking     Masker(정규식 세트), MaskPatterns
│   io.argos.agent.core.hash        Xxh3
├─ agent-instrumentation/   JDK 8 타겟. inst/**.classdata
│   io.argos.agent.instrumentation.api      InstrumentationModule, TypeInstrumentation, TypeTransformer, SafeMatchers, Witness, HelperClasses
│   io.argos.agent.instrumentation.servlet          javax·jakarta 두 벌 매처, 공통 helper ServletHelper(주입)
│   io.argos.agent.instrumentation.springwebmvc
│   io.argos.agent.instrumentation.jdbc
│   io.argos.agent.instrumentation.pool              hikari, tomcatjdbc, dbcp2
│   io.argos.agent.instrumentation.tomcat
│   io.argos.agent.instrumentation.httpclient.{jdk,apache4,apache5,okhttp,jdk11,reactornetty}
│   io.argos.agent.instrumentation.executor
│   io.argos.agent.instrumentation.servletasync
│   io.argos.agent.instrumentation.scheduler         spring, quartz, springbatch
│   io.argos.agent.instrumentation.logging           logback, log4j2, log4j1
│   io.argos.agent.instrumentation.custom
│   io.argos.agent.instrumentation.{redislettuce,redisjedis}   Redis 명령 = 외부 호출(6.11, C-279 A)
│   io.argos.agent.instrumentation.kafka             송신 step·헤더 전파, Spring Kafka 리스너 = MESSAGE 트랜잭션(6.12)
│   io.argos.agent.instrumentation.jms               javax·jakarta MessageListener, Spring @JmsListener = MESSAGE 트랜잭션(6.13)
│   io.argos.agent.instrumentation.micrometer        MeterRegistry 생성자 → core 등록(6.14)
│   io.argos.agent.instrumentation.{mongodb,rabbitmq}   Mongo 명령 = 외부 호출, RabbitTemplate 송신·Spring AMQP 리스너 = MESSAGE(6.15)
│   io.argos.agent.instrumentation.grpc              gRPC 클라이언트 호출 = 외부 호출, 서버 호출 = HTTP 트랜잭션 `GRPC /pkg.Service/Method`(6.16)
├─ agent-dist/        셰이딩·단일 jar 조립(19 문서)
└─ agent-testing/     하네스(18 문서)
```

패키지 경계 규칙(ArchUnit으로 검사)

| 규칙 | 내용 |
|---|---|
| B-1 | `bootstrap`은 JDK 외 어떤 패키지도 import하지 않는다 |
| B-2 | `instrumentation.*`의 Advice 클래스는 `bootstrap.*`과 같은 모듈의 helper만 참조한다. `core.*` 참조 금지(helper는 대상 CL에 주입되어 core를 볼 수 없다) |
| B-3 | `core.*`는 `instrumentation.api`만 참조하고 개별 모듈 패키지는 참조하지 않는다(모듈은 ServiceLoader 아닌 `ModuleRegistry` 정적 목록으로 등록) |
| B-4 | 셰이딩 대상(`io.argos.agent.shaded.*`)은 `core.*`에서만 참조한다. helper·Advice에서 금지 |

## 3. bootstrap API

```java
// io.argos.agent.bootstrap
public final class Argos {
  private static volatile Tracer TRACER = NoopTracer.INSTANCE;
  public static Tracer tracer() { return TRACER; }
  public static boolean enabled() { return KillSwitch.ENABLED; }
  /** 모든 Advice의 첫 문장. 에이전트 스레드·킬 스위치·모듈 비활성이면 true */
  public static boolean skip(int moduleId) {
    return !KillSwitch.ENABLED || !ModuleHealth.enabled(moduleId) || Thread.currentThread() instanceof ArgosThread;
  }
  static void install(Tracer t) { TRACER = t; }   // core만 호출
}

public interface Tracer {
  TraceContext current();                                             // 현재 스레드 컨텍스트(없으면 null)
  TraceContext begin(int kind, String entryName, long startNanos);   // 새 트랜잭션 생성 + 현재 스레드 바인딩
  void end(TraceContext ctx, int status, String errorClass, String errorMessage, Throwable error, long endNanos);
  void endStreaming(TraceContext ctx, int status, Throwable error, long endNanos); // 스트리밍 응답 첫 flush·101로 종료(6.7). 이긴 end만 streaming 표시(C-161 (4))
  Scope activate(TraceContext ctx);                                   // 비동기 복원. close()로 이전 상태
  int  stepStart(TraceContext ctx, int type, long nameId, long targetId, long startNanos); // seq 또는 -1(상한). targetId는 long 사전 id(C-93)
  void stepEnd(TraceContext ctx, int seq, int status, boolean error, long rows, long endNanos);
  void stepFetch(TraceContext ctx, int seq, long rows, long fetchNanos);  // ResultSet fetch 행·시간을 SQL step에 더함(6.3)
  void stepBatch(TraceContext ctx, int seq, int batchSize);            // executeBatch 건수 = ProfileStep.batch_size(C-184)
  void stepDetail(TraceContext ctx, int seq, String detail);          // 4KB 상한, 마스킹은 호출자가
  void stepStack(TraceContext ctx, int seq, StackTraceElement[] frames, int maxDepth);
  void setServiceName(TraceContext ctx, String name, boolean fix);   // fix=true면 이후 변경 불가
  void setHttp(TraceContext ctx, String method, String path, String remoteIp, String userId);
  void setHttpRequest(TraceContext ctx, String method, String requestUri, String queryString, String socketAddress, String forwardedFor); // 원값을 넘기면 core가 모드 적용(C-161 (4))
  void setUserId(TraceContext ctx, String rawUserId);                   // core가 capture.user-id.mode 적용, 첫 값 유지(C-161 (4))
  void setHeaders(TraceContext ctx, String[] namesAndValues);           // 화이트리스트 헤더 ≤10쌍(C-161 (4))
  void setRequestId(TraceContext ctx, String value);                    // capture.request-id-header 값, 128B 절단(C-124)
  void countUnanchored();                                               // 앵커 없는 비REQUEST 디스패치(7.1, C-161 (4))
  void setStatus(TraceContext ctx, int status);
  void recordSqlStat(long sqlId, long dbId, long elapsedNanos, boolean error, long rows);   // 전수 통계(D-12). dbId는 long 사전 id(C-93)
  void recordSqlFetch(TraceContext ctx, long sqlId, long dbId, long fetchNanos, long rows); // ResultSet 1개의 fetch 행·시간을 전수 통계 키에 합산(C-229 (3))
  void recordExtStat(long hostId, long elapsedNanos, int failureKind);                       // 0 ok,1 timeout,2 connect_fail,3 http5xx,4 other
  void connectionWait(TraceContext ctx, boolean waiting);            // 최외곽 getConnection enter true / exit false → 액티브 IN_DBC_WAIT(C-229 (3))
  long dict(int kind, String text);                                   // xxh3_64 + 사전 캐시 등록(미등록이면 전송 예약). kind=SQL이면 원문을 core가 정규화한 뒤 해시(9.4, C-93)
  long dbId(String jdbcUrl);                                          // DB_TARGET 사전 id, DbIdentity 캐시(C-93)
  long sqlId(String rawSql, long dbId);                               // 대상 방언으로 core가 정규화한 SQL id(9.4, C-183)
  void sqlParam(SqlState state, int index, Object value, String setter); // 바인드 값을 모드대로 렌더링해 state에 보관(6.3, C-184)
  TraceContext begin(int kind, String entryName, long startNanos, String traceparent, String tracestate); // 수신 W3C 컨텍스트 채택(8장)
  String[] outgoingHeaders(TraceContext ctx, String host, String existingTraceparent, String existingTracestate); // [traceparent, tracestate] 또는 null(컨텍스트 없음·exclude-hosts). 6.5·8장
  long hostId(String scheme, String host, int port);                 // HOST 사전 id, 텍스트 scheme://host:port(C-142)
  int  httpStart(TraceContext ctx, long hostId, String method, String hostPort, String rawPath, String preservedTraceparent, long startNanos); // HTTP step 시작, seq 또는 -1
  void httpEnd(TraceContext ctx, int seq, long hostId, int status, Throwable error, long startNanos, long endNanos); // 실패 분류(6.5) + ext 합계 + recordExtStat
  default int callStart(TraceContext ctx, int stepType, long hostId, String operation, long startNanos); // HTTP 아닌 외부 호출 step(HTTP=Redis, MESSAGE=Kafka 송신), detail = 연산, httpEnd(status 0)로 닫음(6.11·6.12, C-279 A)
  default boolean redisCaptureKey();                                 // redis.capture-key(로컬, 기본 false)
  default void registerMeterRegistry(Object registry);               // Micrometer 레지스트리 약한 참조 등록, 메트릭 스레드가 읽음(6.14, C-279 A (4))
  String traceparent(TraceContext ctx, long childSpanId);            // WO-02 호환용. 새 코드는 outgoingHeaders
  String tracestate(TraceContext ctx, String incoming);              // WO-02 호환용. 새 코드는 outgoingHeaders
  boolean shouldPropagate(String host);                              // WO-02 호환용(exclude-hosts). 새 코드는 outgoingHeaders
  long newSpanId();
  void moduleError(int moduleId, Throwable t);                        // 카운터 → 임계 초과 시 비활성
  String ignoreReason(String method, String path, String userAgent);  // 제외 규칙(7.2) 판정. 규칙은 core에 있어 helper는 이것으로 묻는다(B-2, C-93)
  void countIgnored(String reason);                                   // 제외 요청 카운터(D-19)
  void countOrphan(int stepType);                                     // 컨텍스트 없는 step(D-20)
  void registerPool(Object pool, int poolKind);                       // 풀 생성 Advice가 등록(6.4, 약참조·getter만, C-184)
  long poolNameId(Object dataSourceOrPool);                           // DBC step name_id = POOL 사전 id, 모르면 0(6.3, C-184)
  default void poolAcquired(Object dataSourceOrPool) {}               // DBC 획득 성공: 등록 풀이면 사용 중 수를 읽어 구간 최대에(11, C-279 (7))
  void registerConnector(Object endpoint);                            // Tomcat 커넥터 등록 → 메트릭·InstanceUpdate(6.4, C-184)
  CaptureConfig capture();                                            // 현재 수집 모드(volatile 스냅샷)
}

public final class TraceContext {
  public final long txId, traceIdHi, traceIdLo, spanId, parentSpanId;
  public final int kind;                      // Kind.*
  public final long startNanos, startEpochMs;
  public volatile String serviceName; public volatile boolean serviceFixed;
  public volatile int status; public volatile boolean error;
  public volatile int dispatchDepth;          // servlet 중첩 깊이
  public volatile boolean asyncStarted, streaming, timedOut, asyncTimedOut;
  public boolean markEnded();                 // 첫 end만 true(CAS). ended 상태는 private(C-93)
  public final java.lang.ref.WeakReference<Thread> thread;   // 느린 스택 캡처용
  public final boolean virtualThread;
  public final long cpuStartNanos, allocStartBytes;           // -1이면 측정 불가(D-23)
  public int sqlCount, extCount; public long sqlNanos, extNanos;
  public volatile long dbcNanos;              // 커넥션 대기 합 → dbc_wait_ms(C-184)
  public volatile Object coreRef;             // core의 Transaction(스텝 버퍼). bootstrap은 열지 않는다
}

public interface Scope { void close(); }      // AutoCloseable 아님(Advice에서 try-with-resources 금지)

public final class CallDepth {                // 키는 기동 시 등록된 작은 정수
  public static final int JDBC_STATEMENT=0, JDBC_CONNECTION=1, JDBC_DATASOURCE=2, HTTP_CLIENT=3, SERVLET=4, EXECUTOR=5, LOGGING=6, REDIS=7; // REDIS: Jedis 송신 중첩(C-279 A)
  public static int enter(int key);           // 증가 후 값 반환(1이면 최외곽)
  public static int exit(int key);            // 감소 후 값
  public static int depth(int key);
  public static boolean outsideJdbc();        // JDBC 키 3개의 깊이가 모두 0(앱 자신의 JDBC 호출, 6.3, C-184)
  public static long value(int key); public static void setValue(int key, long value);  // 키별 값 슬롯(6.6 표지 등, C-184)
  // 구현: ThreadLocal<long[16]>(깊이 8 + 값 슬롯 8); 가상 스레드에서도 ThreadLocal 동작
}

public class ArgosThread extends Thread {     // 모든 에이전트 스레드의 공통 상위. ThreadFactory도 제공
  public static ThreadFactory factory(String name);
}

public final class KillSwitch { public static volatile boolean ENABLED = true; }

public abstract class ContextStore<K, V> {    // VirtualField 상당
  public static <K, V> ContextStore<K, V> of(Class<K> k, Class<V> v);   // 기동 시 FieldInjector가 등록한 접근자 또는 WeakMap 폴백
  public abstract V get(K key);
  public abstract void put(K key, V value);
  public abstract V remove(K key);
  public abstract V computeIfAbsent(K key, Factory<V> f);
}

public final class ModuleHealth {
  public static boolean enabled(int moduleId);
  static void disable(int moduleId, String reason);   // core
}
```

`CaptureConfig`(bootstrap, 불변 스냅샷): `queryStringMode`, `queryStringWhitelist`, `headerWhitelist`, `remoteIpMode`, `trustedProxies`, `userIdMode`, `userIdSource`(파싱한 `userIdSourceType`·`userIdSourceKey`), `userIdMaxLength`(128), `sqlParamMode`, `sqlParamWhitelistColumns`, `errorMessageMax`, `stackDepth`, `asyncStep`(executor Advice가 bootstrap 상태만 읽을 수 있어서, C-93), `requestIdHeader`(C-124). 동적 설정 적용 시 core가 `AgentControl.setCapture`로 새 객체로 교체(volatile, C-93).

`SqlState`(bootstrap, `Statement` store 값): 원문 SQL 참조(정규화 전까지), `sqlId`·`dbId`, core가 렌더링한 바인드 값(상한), 배치 건수, 실행 시작·seq, 마지막 `FetchState`. `DbInfo`(`Connection`·`DataSource` store 값): `dbId`와 해석 여부. `PoolKind`: HIKARI=1, TOMCAT_JDBC=2, DBCP2=3(C-184).

`FetchState`(bootstrap, `ResultSet` store 값, 숫자만): `seq`·`txId`(SQL step), `sqlId`·`dbId`(그 실행의 전수 통계 키, `recordSqlFetch`에 넘긴다, C-229 (3)), `rows`, `firstNextNanos`.

HTTP 클라이언트 모듈은 `outgoingHeaders`·`hostId`·`httpStart`·`httpEnd`만 쓴다. W3C 파서, `propagation.*` 호스트 글롭, HOST 텍스트, 실패 분류기가 core 한 곳에 있어 모든 클라이언트가 같은 방식으로 기록·전파한다(B-2, C-223).

## 4. 패키징·기동

### 4.1 단일 jar 구조 (DSN-02-02, F-A31)

```
argos-agent.jar
├─ META-INF/MANIFEST.MF        Premain-Class: io.argos.agent.AgentPremain
│                              Agent-Class: io.argos.agent.AgentPremain      (1.x 동적 attach)
│                              Main-Class: io.argos.agent.AgentPremain       (--check)
│                              Can-Retransform-Classes: true
│                              Can-Redefine-Classes: false
│                              Implementation-Version: X.Y.Z, Argos-Protocol-Version: N, Argos-Commit: <sha>
│                              (Add-Opens·Boot-Class-Path·Launcher-Agent-Class 없음)
├─ io/argos/agent/AgentPremain.class
├─ io/argos/agent/bootstrap/*.class          bootstrap 클래스로더에서 로드됨(jar 자체를 append)
├─ inst/io/argos/agent/core/**.classdata     AgentClassLoader만 읽는다
├─ inst/io/argos/agent/instrumentation/**.classdata
├─ inst/io/argos/agent/shaded/**.classdata    ByteBuddy, gRPC, Netty, protobuf, JCTools 등 relocate 결과
├─ inst/META-INF/services/**                  셰이딩 의존성의 ServiceLoader 파일(이름도 relocate)
├─ META-INF/LICENSE, NOTICE, THIRD-PARTY-NOTICES, argos-deps.txt, sbom/agent.cdx.json
└─ argos-agent-default.yml                    기본값 문서(참조용, 로드 안 함)
```

`.classdata` 확장자는 bootstrap·앱 클래스로더가 `inst/` 아래 클래스를 리소스로도 보지 못하게 한다. 임시 디렉터리 추출은 없다.

### 4.2 AgentClassLoader (DSN-10-01)

| 항목 | 결정 |
|---|---|
| 부모 | JDK 9+: `ClassLoader.getPlatformClassLoader()`(MethodHandle로 조회), JDK 8: `null`(bootstrap). 플랫폼 로더는 bootstrap에 위임하므로 `io.argos.agent.bootstrap.*`가 보이고, `java.sql`·`java.net.http` 같은 플랫폼 모듈 타입도 보인다 |
| 로딩 | `findClass(name)` → `inst/<name>.classdata` 읽어 `defineClass`. 부모 우선 위임이되 `io.argos.agent.core`·`instrumentation`·`shaded`는 자기 것만 |
| 리소스 | `getResource(s)`는 `inst/` 접두를 붙여 jar에서 찾는다. `META-INF/services/<relocated>`도 같은 규칙 |
| 보안 | `ProtectionDomain`은 jar의 CodeSource. 앱에서 `Class.forName("io.argos.agent.core...")`은 실패해야 한다(앱 CL은 inst/를 볼 수 없다) |
| 중복 방지 | `AgentPremain`은 시스템 CL이 로드하지만 bootstrap 타입은 참조하지 않고 `Class.forName("io.argos.agent.bootstrap.AgentBootstrap", true, null)`로 bootstrap 사본을 명시 로드한다 |

### 4.3 premain 시퀀스 (N-30)

| 단계 | 동작 | 예산 |
|---|---|---|
| P0 | `-Dargos.agent.disabled=true`면 아무것도 하지 않고 return(킬 스위치 2단, F-A15) | 0 |
| P1 | `inst.appendToBootstrapClassLoaderSearch(new JarFile(self))` | 5ms |
| P2 | `AgentBootstrap.start(inst, jarFile)`: AgentClassLoader 생성 → `core.boot.AgentStarter.start(inst, jar)` | 20ms |
| P3 | `AgentLogger` 초기화(파일 디렉터리 생성·권한 0700, 실패 시 stderr 폴백 제한 모드) | 10ms |
| P4 | `ConfigLoader`: yml → `-Dargos.*` → `ARGOS_*` 병합, 토큰 로딩(token > token-file > env), 유효성 검사(필수: `server.address`, `app.name`; `app.env` 없으면 `default` + WARN), `ConfigHash`(토큰 제외) | 30ms |
| P5 | `Argos.install(new TracerImpl(...))`, `CallDepth` 키 등록, `ContextStore` 폴백 맵 준비, `ModuleHealth` 초기화 | 10ms |
| P6 | `AgentBuilder` 조립: ignore 목록, PoolStrategy 캐시, `assureReadEdgeFromAndTo(inst, Argos.class)`, `TransformErrorListener`, 변환 목록 리스너(디버그), 모듈별 TypeInstrumentation 등록(witness는 CL별 지연 평가), `RedefinitionStrategy.RETRANSFORMATION` + `disableClassFormatChanges()`는 **이미 로드된 JDK 허용목록 클래스에만** 적용 → `installOn(inst)` | 200ms |
| P7 | 비동기 시작(모두 `ArgosThread`): `SessionClient`(DNS·TCP·TLS·Hello), `Sender`, 메트릭 스케줄러, `SlowStackWatcher`, `CommandDispatcher`. premain은 기다리지 않는다 | 5ms |
| P8 | 기동 배너 1줄(INFO): 버전·커밋·프로토콜·app/env·설정 해시(토큰 마스킹) | - |

측정: `-Dargos.debug.transform-timing=true`면 P0~P8 각 소요와 클래스별 매칭·변환 시간을 로그에 남긴다. P2~P7 합계 ≤ 500ms가 N-30 기준(클래스 변환은 앱 로딩 시점 비용이라 별도 N-27).

### 4.4 JPMS (DSN-02-03)

- `AgentBuilder.assureReadEdgeFromAndTo(instrumentation, Argos.class, CallDepth.class, ContextStore.class, ModuleHealth.class)`: 변환되는 타입의 모듈(`java.base`, `java.net.http`, `java.sql`, 앱의 자동 모듈)에서 bootstrap unnamed 모듈로 read edge를 추가한다. 누락 시 JDK 클래스에 인라인된 Advice가 `IllegalAccessError`.
- helper 주입: `ClassInjector.UsingReflection`(대상 CL의 `defineClass` 리플렉션). JDK 9+는 사전에 `inst.redefineModule(java.base, …, extraOpens = {"java.lang" → AgentClassLoader의 unnamed 모듈})`로 열어 둔다. `UsingUnsafe`는 쓰지 않는다(F-A35).
- `java.net.http` 모듈 클래스 계측(httpclient-jdk11)은 `jdk.internal.net.http` 패키지에 Advice가 인라인되므로 `redefineModule(java.net.http, extraReads = {unnamed})`도 필요하다. 리스너가 변환 직전 모듈 단위로 1회 수행한다.
- `Instrumentation.isModifiableModule()`가 false면 해당 모듈 계측을 건너뛰고 WARN 1회.

### 4.5 ignore 목록 (N-27)

`AgentBuilder.ignore()` 순서대로:

1. `nameStartsWith("io.argos.")` (shaded 포함), `isSynthetic()`, `AgentClassLoader`가 로드한 클래스 전부(`isLoadedBy`).
2. 생성 클래스: `$$Lambda`, `$Proxy`, `$$SpringCGLIB$$`, `$$EnhancerBy`, `$HibernateProxy$`, `ByteBuddy$`, `$$FastClassBy`, `_$$_jvst`.
3. `java.*`, `javax.*`(단 `javax.servlet.*`·`javax.sql.*`는 허용), `jdk.*`, `sun.*`, `com.sun.*`, `jakarta.*`(단 `jakarta.servlet.*` 허용) → **단, JDK 허용목록 명시 클래스는 ignore에서 제외**: `java.net.HttpURLConnection` 하위(`sun.net.www.protocol.http.HttpURLConnection`, `sun.net.www.protocol.https.*`), `java.util.concurrent.ThreadPoolExecutor`, `ScheduledThreadPoolExecutor`, `ForkJoinPool`, `ForkJoinTask`(어댑터 `$Adapted*`·`$RunnableExecuteAction` 포함), `FutureTask`, `AbstractExecutorService`, `ScheduledThreadPoolExecutor$ScheduledFutureTask`, `CompletableFuture` 및 내부 클래스(`$AsyncSupply`, `$AsyncRun`, `$Uni*`), `java.util.concurrent.ThreadPerTaskExecutor`(`$TaskRunner`·`$ThreadBoundFuture` 포함, 6.6, C-232 (1)), `jdk.internal.net.http.HttpClientImpl`, `jdk.internal.net.http.MultiExchange`(`sendAsync` 완료 지점, 6.5, C-223). 목록의 원본은 `IgnoreMatchers.JDK_ALLOWLIST`·`JDK_ALLOWLIST_PREFIXES`.
4. 다른 에이전트·툴: `org.jacoco.*`, `io.opentelemetry.javaagent.*`, `net.bytebuddy.*`(앱 것), `org.groovy.*`, `org.codehaus.groovy.*`, `kotlin.reflect.jvm.internal.*`.
5. 로깅 프레임워크 내부(logging 모듈 대상 클래스 제외): `ch.qos.logback.*`, `org.apache.logging.log4j.*`, `org.slf4j.*`.

TypePool: 클래스로더별 `WeakConcurrentMap<ClassLoader, TypePool>`(`PoolStrategyCache`), `ClassFileLocator`는 해당 CL 리소스 + bootstrap. 기동 후 5분 미사용 캐시는 비운다(메모리 예산 16MB).

## 5. 계측 프레임워크

### 5.1 인터페이스

```java
package io.argos.agent.instrumentation.api;

public interface InstrumentationModule {
  String id();                     // "servlet", "jdbc", "httpclient-okhttp" … 설정 키 instrumentation.disabled 값과 일치
  int moduleId();                  // 0..63, ModuleHealth 인덱스
  ElementMatcher<ClassLoader> witness();        // 예: hasClassesNamed("javax.servlet.http.HttpServlet"). 리소스 존재 확인만, 클래스 로딩 없음
  List<TypeInstrumentation> types();
  List<String> helperClassNames(); // 대상 CL에 주입할 helper. 순서 = 의존 순서
  String[] libraryVersionRange();  // README용 "javax.servlet 3.1~4.0, jakarta.servlet 5~6.1"
}

public interface TypeInstrumentation {
  ElementMatcher<TypeDescription> typeMatcher();          // SafeMatchers만 사용
  void transform(TypeTransformer t);                      // t.advice(methodMatcher, "…ServletServiceAdvice")
  default boolean requiresFieldInjection() { return false; }
  default ContextStoreSpec[] contextStores() { return NONE; }   // (keyType, valueType) → FieldInjector
}
```

`SafeMatchers`: `safeHasSuperType(named(...))`, `safeImplements(named(...))`는 TypePool 해석 실패(`ClassCircularityError`, 미해석 타입)를 잡아 false를 반환하고 `TransformErrorListener`에 센다. `named()`·`nameStartsWith()`만 쓰는 매처를 우선하고 서브타입 매칭은 jdbc·executor·servlet(Filter)에만 허용한다.

### 5.2 등록·활성화 순서

1. `ModuleRegistry.ALL`(정적 목록, 순서 고정) → `instrumentation.disabled`에 있으면 `DISABLED_BY_CONFIG`.
2. 클래스로더마다 첫 변환 요청 시 `witness()` 평가(결과를 CL별 약참조 맵에 캐시). 실패하면 그 CL에서는 매칭하지 않는다.
3. 매칭된 타입에 helper 주입(CL별 1회, `HelperInjector`), `ContextStoreSpec`이 있으면 대상 타입에 필드·접근자 인터페이스 추가(아직 로드되지 않은 타입만. 이미 로드된 JDK 타입은 `disableClassFormatChanges` 경로라 폴백 맵).
4. Advice 적용. `Listener.onTransformation`으로 변환 목록 기록(베이스라인 diff, N-27).
5. 런타임 상태: `ENABLED` / `DISABLED_BY_CONFIG` / `DISABLED_BY_ERRORS`(Advice 예외 ≥ `instrumentation.error-threshold`=100 또는 transform 오류 ≥ 10) / `DISABLED_BY_REMOTE`. 비활성은 `ModuleHealth.enabled()`가 false가 되어 Advice 첫 줄 `Argos.skip(moduleId)`에서 즉시 return(변환은 유지). 전이는 WARN 1회 + 자가 진단 + `InstanceUpdate`.

### 5.3 Advice 작성 규칙 (DSN-02-01, ArchUnit)

| # | 규칙 | 검사 |
|---|---|---|
| A-1 | Advice 클래스는 `*Advice`로 끝나고 `static` 메서드만, `@Advice.OnMethodEnter(suppress = Throwable.class)` / `@Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)` 필수 | 애너테이션 검사 |
| A-2 | 첫 문장은 `if (Argos.skip(MODULE_ID)) return;` | 바이트코드 패턴 |
| A-3 | 람다·메서드 참조·`String.format`·스트림·try-with-resources·`synchronized`·`new Throwable()`·리플렉션 조회(`Class.forName`, `getMethod`) 금지. 로직은 helper 또는 bootstrap API에 위임 | invokedynamic·monitorenter·호출 대상 검사 |
| A-4 | `@Advice.OnMethodEnter(skipOn = …)` 금지(원본 본문 건너뛰기 불가) | 애너테이션 |
| A-5 | `@Advice.Return/@Advice.Thrown/@Advice.Argument/@Advice.FieldValue`의 `readOnly=false`는 **allowlist 파일**(`agent-instrumentation/src/main/resources/argos-advice-allowlist.txt`)에 모듈·클래스·메서드·사유가 있을 때만 허용. 허용 목적은 "관찰 데이터 부가(전파 헤더·MDC 키)"뿐이며 앱 인자·반환값·예외의 의미 변경 금지 | allowlist 대조 |
| A-6 | `MethodDelegation`·`Implementation`·`ClassWriter.COMPUTE_FRAMES` 사용 금지 | 참조 검사 |
| A-7 | 생성자 계측은 `OnMethodExit`만 | 매처 검사 |
| A-8 | Advice·helper는 `io.argos.agent.core.*`·`shaded.*`를 참조하지 않는다(B-2·B-4) | 의존성 검사 |
| A-9 | `TraceContext`·`ContextStore` 값에 앱 클래스 인스턴스를 넣지 않는다. 허용 타입: bootstrap 타입, primitive 박싱, String, `long[]`, `WeakReference` | 타입 검사(ContextStoreSpec 값 타입) |

1.0의 allowlist(A-5): `httpclient-jdk11`(`HttpClientImpl.send/sendAsync` `@Argument(0, readOnly=false)` → 헤더 추가 래퍼), `logging/logback`(`LoggingEvent.getMDCPropertyMap` `@Return(readOnly=false)` → 키 추가 맵), `logging/log4j1`(`LoggingEvent.<init>` `@FieldValue("mdcCopy", readOnly=false)`), `httpclient-reactornetty`(5.5절, 필요 시). 추가는 PM 승인.

### 5.4 helper 주입

helper는 대상 라이브러리 타입(`HttpServletRequest` 등)을 직접 다루는 클래스다. `HelperInjector`가 CL별 1회 `defineClass`하며, helper는 `bootstrap.*`만 참조한다. helper 안에서 `Tracer`를 호출해 core로 넘긴다. helper에 상태를 두지 않는다(정적 필드 금지, CL마다 사본이 생긴다).

Advice 메서드의 매개변수·반환 타입은 primitive, `java.*`, bootstrap 타입, 같은 모듈의 helper만 쓴다(archTest ADV-04b, C-223 (8)). 라이브러리 타입(`HttpRequest`, `Interceptor.Chain` 등)이 Advice 시그니처에 있으면 에이전트 jar의 TypePool이 그 타입을 보지 못해 변환이 `NoSuchTypeException`으로 실패하고, witness 클래스가 없는 앱에서는 링크도 깨진다. 그래서 Advice는 앱 값을 `Object`로 받아 helper에 넘기고 helper가 캐스트한다(WO-14 통합 발견: apache4·apache5·okhttp).

## 6. 계측 모듈 사양

공통: 모든 Advice 첫 줄 `Argos.skip(MODULE_ID)`. 시간은 `System.nanoTime()`. 예외는 억제 후 `Tracer.moduleError()`.

### 6.1 servlet (F-A01, F-A28, F-A23, D-04, D-21, D-26)

| 항목 | 내용 |
|---|---|
| 대상 | `javax.servlet.http.HttpServlet.service(ServletRequest, ServletResponse)` / `jakarta.…`; `safeImplements(named("javax.servlet.Filter")).and(not(isInterface()))`의 `doFilter(ServletRequest, ServletResponse, FilterChain)` / `jakarta.…`. 두 네임스페이스는 helper 두 벌(`ServletHelperJavax`, `ServletHelperJakarta`), Advice 공통 로직은 helper에 |
| witness | `hasClassesNamed("javax.servlet.http.HttpServlet")` 또는 jakarta |
| enter | `ctx = request.getAttribute("argos.tx")`; 없고 `getDispatcherType()==REQUEST`이면: `tracer.ignoreReason(method, path, userAgent)`(규칙은 core `IgnoreRules`, C-93) → 제외면 `countIgnored(reason)` + 속성 `argos.ignored`=TRUE 후 return; 아니면 `ctx = tracer.begin(HTTP, method+" "+path, now)`, 속성 저장, `setHttpRequest(method, requestUri, queryString, remoteAddr, XFF)`(원값을 넘기고 core가 쿼리스트링·IP 모드와 trusted-proxies를 적용)·`setUserId`·`setHeaders`(화이트리스트)·`setRequestId`(C-161 (4)), `dispatchDepth=1`. 있으면 `dispatchDepth++` + `activate(ctx)`(스레드가 다를 수 있음: ASYNC 디스패치) |
| exit | `dispatchDepth--`; 0이고 `!request.isAsyncStarted()`이면: 상태 = `response.getStatus()`; `@Thrown`이 있고 status<400이면 500(D-21); 서비스 이름 미확정이면 `ServiceNameResolver.resolve(request)`(6.2 → `HttpServletMapping.getPattern()`(Servlet 4+) → 폴백); `tracer.end(...)`, 속성 제거. `isAsyncStarted()`면 이 바깥 exit에서 `AsyncListener`를 등록하고(servlet-async 스위치를 따른다. 이름 매칭(5.1)과 B-2 아래에서 컨테이너 독립인 유일한 지점, C-161 (1)) 종료는 6.7을 따른다. ERROR·FORWARD·INCLUDE 디스패치 종료는 `dispatchDepth`만 줄인다 |
| 금지 | `getParameter*`, `getReader`, `getInputStream`, `getSession(true)`, `getSession()` 호출 금지(D-26). user-id source가 session이면 `getSession(false)`가 null이 아닐 때만 |
| 수집 항목 | method, path(≤2KB), status, elapsed, remote_ip, user_id, 헤더(화이트리스트, 값 ≤1KB), dispatch 횟수, streaming·timeout 플래그 |
| 설정 | `instrumentation.ignore-paths/-extensions/-user-agents/-methods`, `capture.query-string`, `capture.remote-ip`, `capture.trusted-proxies`, `capture.user-id.*`, `capture.http-headers`, `transaction.max-duration-ms` |
| 버전 | javax.servlet 3.1·4.0, jakarta.servlet 5·6·6.1. Tomcat 9/10.1/11, Jetty ee8/ee10, Undertow 2.3 |
| 테스트 | 디스패치 5종 × 1트랜잭션, `/error` 서비스 이름 없음, 상태 최종값, 제외 규칙·카운터, 헤더 화이트리스트, 쿼리스트링 제거, IP 3모드, user_id 3모드, XFF 스푸핑, `getParameter` 비호출(Mock 요청 단언), 잔존 컨텍스트 정리 |

### 6.2 spring-webmvc (F-A02, F-A29, F-A36)

| 항목 | 내용 |
|---|---|
| 대상 | Spring 어댑터 5종을 **이름으로** 매칭(5.1, WO-02 D-5, C-123): `org.springframework.web.servlet.mvc.method.AbstractHandlerMethodAdapter`, `…mvc.HttpRequestHandlerAdapter`, `…mvc.SimpleControllerHandlerAdapter`, `…handler.SimpleServletHandlerAdapter`, `…function.support.HandlerFunctionAdapter`의 `handle(HttpServletRequest, HttpServletResponse, Object)` enter. 서브타입 매칭(`safeImplements(HandlerAdapter)`)은 하지 않으므로 커스텀 `HandlerAdapter`는 폴백 이름(F-A29)을 받는다(모듈 README) |
| 동작 | `pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)`("org.springframework.web.servlet.HandlerMapping.bestMatchingPattern"); 있으면 `setServiceName(ctx, method+" "+contextPath접두?+pattern, fix=true)`; 없고 handler가 `HandlerMethod`면 `Controller#method`로 fix=false(종료 시 폴백 재시도). `@RequestMapping`에 메서드 제한이 없어도 실제 요청 메서드를 쓴다. 멀티 웹앱이면 `contextPath`를 접두(`/shop GET /api/orders/{id}`, F-A36) |
| 폴백(F-A29) | 패턴 없음(404·필터 거부): `METHOD + path`에서 세그먼트가 숫자·UUID·16진 32자 이상이면 `{*}`. 앱당 서비스 사전 10,000 상한, 초과는 `_other_` + `service_dictionary_overflow_total`. Spring Boot 기본 `spring.web.resources.add-mappings=true`에서는 정적 핸들러(`ResourceHttpRequestHandler`)가 처리한 요청과 404도 패턴 `/**`를 받아 동작 행대로 `GET /**`로 묶인다(카디널리티 방지, C-164 (1)) |
| 버전 | Framework 5.3·6.x·7.x. 7.x에서 속성 유지 여부 착수 시 확인 |
| 테스트 | 패턴 서비스명, 메서드 제한 없는 매핑, 404 폴백 정규화, 사전 상한, 컨텍스트 경로 접두, FORWARD 후 이름 불변 |

### 6.3 jdbc (F-A03, F-A04, D-22, D-24, SEC-35, SEC-3A)

| 항목 | 내용 |
|---|---|
| 대상 | `safeImplements(named("javax.sql.DataSource"))`.`getConnection()`/`(String,String)`; `safeImplements(named("java.sql.Connection"))`.`prepareStatement(String,…)`·`prepareCall(String,…)`·`commit()`·`rollback()`; `safeImplements(named("java.sql.Statement"))`.`execute*(String…)`·`executeBatch()`·`addBatch(String)`; `safeImplements(named("java.sql.PreparedStatement"))`.`execute()`·`executeQuery()`·`executeUpdate()`·`executeLargeUpdate()`·`addBatch()`·`clearParameters()`·`set*(int, …)`; `safeImplements(named("java.sql.ResultSet"))`.`next()`·`close()`. C-184 (3)로 더한 것: `Statement.getResultSet()`(MyBatis식 `execute()` 결과 연결)·`clearBatch()`·`executeLargeBatch()`, `Connection.setAutoCommit(boolean)`(`AutoCommitGuardAdvice`: step 없이 중첩만 표시해 드라이버의 복원 `commit()`을 COMMIT으로 세지 않음), Tomcat JDBC `org.apache.tomcat.jdbc.pool.DataSourceProxy.getConnection()`(이름 매칭, `javax.sql.DataSource` 미구현). 제외: `nameStartsWith("com.sun.proxy")`, `nameStartsWith("jdk.proxy")`(JDK Proxy), `io.argos.` |
| ContextStore | `Connection→DbInfo`, `DataSource→DbInfo`, `Statement→SqlState`(원문 참조·sqlId·dbId·바인드 값·batchCount·execStartNanos·seq), `ResultSet→FetchState`(rows·firstNextNanos). 값 타입은 3장 bootstrap 클래스(C-184) |
| getConnection | `CallDepth.enter(JDBC_DATASOURCE)==1`일 때만 DBC step(name = `tracer.poolNameId(dataSource)`의 POOL 사전 id(C-101, C-143 (4)), 없으면 클래스명; target = 그 DataSource에서 마지막으로 읽은 DB_TARGET, 전에는 0). 풀을 모르는 체인이 돌려준 JDK 프록시 커넥션(Spring `LazyConnectionDataSourceProxy` 등 지연 핸들)은 DBC step을 만들지 않고 첫 사용 때의 풀 획득이 DBC step이다(C-184 (3)). exit에서 Connection에 `DbInfo` 지연 설정(아래). 성공한 획득은 단계마다 `tracer.poolAcquired(dataSource)`(등록 풀의 단계만 사용 중 수를 읽어 `jdbc_pool_active_max`에, C-279 (7)) |
| DbInfo | 최초 `prepareStatement`/`execute` 시 `connection.getMetaData().getURL()`을 **1회** 호출(CallDepth 가드, 예외 시 dbId=0) → `JdbcUrlParser`(벤더·호스트·포트·DB명; Oracle thin/TNS, MySQL/MariaDB, PostgreSQL, SQL Server, Tibero, Altibase, CUBRID, DB2, H2) → `dbId = tracer.dbId(url)`(DB_TARGET 사전 `"<vendor>://<host>:<port>/<db>"`, C-93). `SqlState`가 없는 평문 Statement는 대상을 알려고 `Statement.getConnection()`을 객체당 1회 부른다(`JDBC_CONNECTION` 가드 안, 예외면 dbId 0, C-184 (1)) |
| prepareStatement | exit: `SqlInfo.raw = sql`(참조만, 정규화 지연) |
| execute* | `CallDepth.enter(JDBC_STATEMENT)==1`이고 `CallDepth.outsideJdbc()`일 때만(최외곽, D-24, C-184): `sqlId = tracer.sqlId(raw 또는 인자 sql, dbId)`(대상 방언으로 core 정규화, 9.4, C-183. LRU 캐시 raw→(sqlId, normalized) 10,000), `seq = stepStart(SQL, sqlId, dbId)`; exit: `stepEnd(seq, status, error, rows=0)`, `recordSqlStat(sqlId, dbId, elapsed, error, rows)`(전수, 컨텍스트 없어도 호출? → 컨텍스트 없으면 `countOrphan`만, 통계는 **트랜잭션 내 SQL만**(D-20). 1.x에 백그라운드 SQL 통계), 파라미터 모드≠masked면 `stepDetail(마스킹된 파라미터 문자열)`. executeBatch는 `stepBatch`로 `batch_size`(C-184) |
| ResultSet | `next()` enter: `FetchInfo.rows++`(ThreadLocal 접근 없음, 주입 필드 int 증가), 첫 호출 시각 기록; `close()` 또는 같은 Statement의 다음 execute에서 `fetch_ms`·`rows`를 직전 SQL step에 합산(`stepEnd`의 rows 갱신 API: `tracer.stepFetch(ctx, seq, rows, fetchNanos)` — 11 문서에 `fetch_ms` 필드 요구) |
| commit/rollback | `CallDepth.enter(JDBC_CONNECTION)==1`일 때 COMMIT/ROLLBACK step(name = dbId 호스트) |
| 바인드 파라미터 | `set*(int idx, …)` Advice는 항상 설치, `capture().sqlParamMode==MASKED`면 즉시 return. 렌더링은 core `tracer.sqlParam(state, idx, value, setter)`(C-184). 허용 타입: `String`, `Number`, `Boolean`, `java.util.Date`·`java.sql.Date/Time/Timestamp`, `java.time.*`, `UUID`, `byte[]`(길이만). 그 외(`InputStream`·`Reader`·`Blob`·`Clob`·`Array`·엔티티)는 `<type>`. 임의 `toString()` 금지. 값 ≤256자, 인덱스 ≤64, 배치는 첫 세트만. `partial`: 컬럼 화이트리스트(정규화 SQL의 `col = ?` 패턴에서 추출 가능할 때) 외는 마스킹 + `Masker` 정규식. `full`: 그대로(서버가 `pii.view` 권한으로만 노출) |
| 자원 추적 | 커넥션 반납·Statement 닫기·커밋 누락·과도한 fetch·장기 보유 판정은 20.1(JENNIFER P0, C-309~C-312) |
| 설정 | `capture.sql-parameters`, `capture.sql-parameters.whitelist-columns`, `capture.mask-patterns`, `sql.max-length`(65536) |
| 버전 | JDBC 4.0~4.3. 드라이버: MySQL 8, MariaDB 3, PostgreSQL 42, MSSQL 12, Oracle 19/21/23, Tibero 6/7, Altibase 7, CUBRID 10/11, DB2 11, H2(테스트) |
| 테스트 | Hikari+드라이버별 SQL 1회 = step 1, `sql_count` 1; 라우팅 DataSource 중첩 `getConnection` DBC 1개; 정규화 50케이스(D-22 + PII 시드); 실패 안전(`<unparsed>`); 파라미터 3모드·타입 화이트리스트·LOB 비접근; fetch 분리; 트랜잭션 밖 SQL 고아 카운터 |

### 6.4 pool · tomcat (F-A10)

| 모듈 | 대상 | 등록·수집 |
|---|---|---|
| pool/hikari | `com.zaxxer.hikari.pool.HikariPool.<init>` exit | `PoolRegistry.register(poolName=config.getPoolName(), adapter)`; 5초마다 `getActiveConnections/getIdleConnections/getThreadsAwaitingConnection/getTotalConnections`, `config.getMaximumPoolSize()` |
| pool/tomcatjdbc | `org.apache.tomcat.jdbc.pool.ConnectionPool.<init>` exit | `getActive/getIdle/getWaitCount/getSize`, `getPoolProperties().getMaxActive()` |
| pool/dbcp2 | `org.apache.commons.dbcp2.BasicDataSource.createDataSource()` exit(풀 생성 시점) | `getNumActive/getNumIdle/getMaxTotal`, waiting은 결측 |
| tomcat | `org.apache.tomcat.util.net.AbstractEndpoint.start()` exit | `TomcatRegistry.register(endpoint)`; `getCurrentThreadsBusy/getCurrentThreadCount/getMaxThreads/getConnectionCount/getMaxConnections`, 커넥터 이름 `getName()`. 가상 스레드 실행기면 `maxThreads` 결측 |
| 공통 | 약참조 레지스트리(GC되면 자동 제거), 풀 이름 없으면 `<클래스 단순명>-<순번>`, 풀당 시리즈 4개, JMX 비사용. Advice는 `tracer.registerPool(pool, PoolKind)`로 등록한다. DataSource→풀 이름 역매핑(`PoolRegistry.nameOf`, `tracer.poolNameId`)은 호출 없이 동일성으로 한다: Hikari는 풀의 `config`(= 그 풀을 만든 `HikariDataSource`) 별칭, Tomcat JDBC는 `DataSourceProxy.getPoolProperties()`(필드 읽기)와 풀 속성 객체의 동일성. Tomcat `getPool()`은 풀을 만드는 부작용이 있어 쓰지 않는다(C-184 (2)) |
| 테스트 | Spring Boot 기본(MBean off)에서 수집, 풀 2개 이름 구분, 재기동 풀 재등록 |

### 6.5 httpclient-* (F-A05, F-A06, F-A32, F-A33)

공통 helper 흐름(3장 WO-14 API): `headers = outgoingHeaders(ctx, host, 앱의 traceparent, 앱의 tracestate)`가 null이 아니면(컨텍스트 있음, `propagation.exclude-hosts` 밖) `traceparent`(앱 값이 있으면 **보존**, F-A32)·`tracestate`(Argos 엔트리는 `propagation.argos-state.hosts` 매칭 시만) 주입; `hostId = hostId(scheme, host, port)`(HOST 사전 `scheme://host:port`, C-142); `seq = httpStart(ctx, hostId, method, hostPort, rawPath, 보존한 traceparent, now)` — step 이름·target = hostId, detail = `METHOD host[:port]/path`(쿼리·`;` 경로 매개변수 제거, 보존한 앱 `traceparent`를 뒤에 붙임); 종료 시 `httpEnd(ctx, seq, hostId, status, error, …)`가 실패 분류·`stepEnd`·트랜잭션 `ext_count`·`ext_time_ms`·`recordExtStat`을 한 번에 한다. 따라간 리다이렉트·재시도는 최종 상태의 step 1개.

실패 분류는 core `HttpFailures` 한 곳에서 원인 기준으로 한다(C-223 (3)): 원인 사슬 앞 8개 링크(각 링크는 상위 클래스까지)에서 처음 맞는 것이 결정한다. 연결·응답을 가리지 않고 시간 초과는 TIMEOUT(`SocketTimeoutException`, `java.net.http.HttpTimeoutException`(`HttpConnectTimeoutException` 포함), Netty `io.netty.handler.timeout.TimeoutException`(`ReadTimeoutException`), Netty `ConnectTimeoutException`(`ConnectException` 하위지만 먼저 검사), `java.util.concurrent.TimeoutException`), 거부·도달 불가는 CONNECT_FAIL(그 밖의 `ConnectException`, `UnknownHostException`, `NoRouteToHostException`), 그 외 예외는 OTHER, 예외 없이 status ≥ 500이면 HTTP_5XX. 클래스 이름으로만 비교해 앱·JDK 모듈 클래스를 로드하지 않는다. 외부 호출 통계 키는 host이고 경로 패턴은 저장하지 않는다(C-223 (5), C-178 (3)).

| 모듈 | 대상 | 비고 |
|---|---|---|
| jdk | `safeHasSuperType(named("java.net.HttpURLConnection"))`(실제 `sun.net.www.protocol.http(s).HttpURLConnection`)의 `connect()`, `getOutputStream()`, `getInputStream()`, `getResponseCode()`, `getErrorStream()`. `ContextStore<HttpURLConnection, HttpUrlState>` 상태 머신(미시작→헤더 주입+step 시작(최초 호출 시 `connected`가 false일 때 `setRequestProperty`)→응답 수신(`getResponseCode` 또는 `getInputStream` 성공/예외)→종료 1회) | JDK 클래스: read edge, 이미 로드됐을 수 있어 폴백 맵. `CallDepth(HTTP_CLIENT)` |
| apache4 | `org.apache.http.impl.client.CloseableHttpClient.doExecute(HttpHost, HttpRequest, HttpContext)`(구현 `InternalHttpClient`·`MinimalHttpClient`·`AbstractHttpClient` 계열에 이름으로) | 단일 관문. `HttpRequest.setHeader`. 위임 클라이언트 중첩은 `CallDepth`로 1회. 4.5.x |
| apache5 | `org.apache.hc.client5.http.impl.classic.CloseableHttpClient.doExecute(HttpHost, ClassicHttpRequest, HttpContext)`(`InternalHttpClient`·`MinimalHttpClient`) | 동기만. async는 1.x. 대상 호스트가 없으면 요청 URI에서 |
| okhttp | (1) `okhttp3.OkHttpClient$Builder` 생성자 exit와 `build()` enter → 인터셉터 목록 0번에 `OkHttpInterceptorHelper`(helper, `okhttp3.Interceptor` 구현)를 정확히 1개 둔다(`new OkHttpClient()`는 `build()` 없이 `new Builder()`로 만들므로 생성자도 필요, `newBuilder()` 복사 중복 제거). (2) `RealCall.<init>` exit(3.x `okhttp3.RealCall`, 4.x `okhttp3.internal.connection.RealCall`): 생성 스레드의 컨텍스트를 `ContextStore<Call, TraceContext>`로 붙이고, 인터셉터는 `chain.call()`에서 꺼낸다(꺼내면 제거). 인터셉터가 헤더 주입(`Request.newBuilder().header`)·step·분류를 한다 | OkHttp 3.10~4.12(`Chain.call()`은 3.10+). `enqueue`는 디스패처 스레드에서도 호출 트랜잭션에 기록(U-11 확인). 재시도·리다이렉트 전 1회라 최종 상태. `callTimeout`은 취소된 호출 + `Call.timeout()` 설정 + 경과 ≥ timeout − min(20ms, timeout/2)이면 TIMEOUT, 앱 예외는 불변(C-224 (1)·C-229 (2)) |
| jdk11 | `jdk.internal.net.http.HttpClientImpl.send(HttpRequest, BodyHandler)`·`sendAsync(HttpRequest, BodyHandler)`·`sendAsync(HttpRequest, BodyHandler, PushPromiseHandler)` enter(스레드 최외곽, `CallDepth.HTTP_CLIENT`): `@Argument(0, readOnly=false)`(allowlist)로 `HttpRequest`를 헤더 추가 래퍼(`Jdk11RequestHelper extends HttpRequest`, 원본 위임 + `headers()` 합성)로 교체. 래퍼가 step 상태(ctx·seq·hostId·시작)를 인스턴스 필드로 들고 있어 ContextStore를 쓰지 않는다. `send`는 exit에서 종료. `sendAsync`는 반환 `CompletableFuture`를 건드리지 않고(반환값 변경 금지) `jdk.internal.net.http.MultiExchange.responseAsync(Executor)` exit(`MultiExchangeAdvice`)에서 내부 future를 래퍼에 넘기고, 래퍼가 그 future에 `whenComplete`를 두 번(MultiExchange 쪽과 `sendAsync` exit) 등록해 먼저 실행되는 쪽에서 step을 1회 닫는다. 앱이 `join()`한 시점에는 step이 닫혀 있다(U-10 확인, C-230 (2)) | `java.net.http`는 플랫폼 CL: helper를 플랫폼 CL에 주입하고 `java.net.http`에 helper·bootstrap 모듈 read edge. 유일한 인자 교체 예외. 컴파일은 ADR-0003(C-223 (4)): JDK 8에서는 witness 실패로 모듈 비활성 |
| reactornetty | 범위는 F-A33: Servlet MVC 안의 WebClient. (1) `HttpClientConnect$HttpClientHandler.<init>` exit: `MonoHttpConnect.subscribe`가 구독 스레드(= `block()/toFuture()/subscribe()` 호출자)에서 handler를 만들므로 그 스레드의 ctx와 시작 시각을 `ContextStore<HttpClientHandler, …>`로 붙인다. (2) `HttpClientHandler.requestWithBody(HttpClientOperations)` **exit**(이벤트 루프): `HttpClientRequest.requestHeaders().set(...)`로 전파 헤더 주입(entry에서는 이 메서드가 기본 헤더를 `HttpHeaders.set(HttpHeaders)`로 통째로 덮어 사라진다), 첫 요청에서 step 시작(ctx에 `activate` 없이 직접 전달), 리다이렉트 요청은 자기 호스트 기준으로 헤더 재주입. (3) `HttpClientConnect$HttpObserver.onStateChange(Connection, State)` entry, `RESPONSE_RECEIVED` → 최종 status로 `httpEnd`. (4) `HttpClientHandler.test(Throwable)` exit가 false(오류가 앱에 전달됨) → 그 오류로 `httpEnd`(요청을 못 쓴 연결 거부·연결 타임아웃이면 step을 먼저 연다). true(따라간 리다이렉트, 재사용 연결 재시도 1회)면 step 유지. `onUncaughtException`은 연결 실패를 보지 못해 쓰지 않는다. WebFlux 서버 앱·Reactor 스케줄러 스레드 구독은 ctx=null → 아무것도 하지 않는다(메트릭만) | reactor-netty 1.0~1.3 내부 클래스(검증 1.2.18·1.3.8, U-9). witness가 클래스 파일을 읽어(로드 없음) 바인딩 메서드·필드 존재를 확인, 없으면 그 CL은 모듈 비활성 + WARN 1회. 알려진 제약(C-223 (6)): 앱이 `ClientRequest`에 넣은 `traceparent`·`tracestate`는 Spring이 에이전트 뒤에 적용해 앱 값이 그대로 나가고(`argos` 엔트리 없음 → 피호출 `caller_app_id` 없음), 응답 전에 취소된 요청(`Mono.timeout` 등)은 step이 닫히지 않는다. 헤더 커밋 지점 계측은 Phase 1 범위 밖 |
| 공통 테스트 | 클라이언트 6종 각각 step 1개·헤더 주입·기존 traceparent 보존·exclude-hosts 미주입·실패 분류 4종·`recordExtStat` 호출; shop-boot3→shop-boot3 trace 결합 |

### 6.6 executor (F-A07, DSN-02-05)

| 항목 | 내용 |
|---|---|
| 제출 측 대상(허용목록) | `java.util.concurrent.ThreadPoolExecutor`(`execute`; `submit`·`invokeAll`·`CompletableFuture.*Async(.., pool)`은 `execute`를 거친다), `ForkJoinPool`(`execute/submit/invoke`의 `ForkJoinTask`), `ForkJoinTask.fork()`, Spring `SimpleAsyncTaskExecutor`(`execute`), Tomcat `org.apache.tomcat.util.threads.ThreadPoolExecutor.execute`. Spring `ThreadPoolTaskExecutor`는 자기가 만든 JDK `ThreadPoolExecutor`에 위임하므로 별도 제출 Advice가 없다. **생성자 exit에서 붙이는 대상**(C-232 (1)(c)): `ScheduledThreadPoolExecutor$ScheduledFutureTask`(`schedule*`·`execute`·`submit`), `ForkJoinTask$Adapted*`·`$RunnableExecuteAction`(`ForkJoinPool`에 `Runnable`/`Callable`, `ForkJoinTask.adapt`), `ThreadPerTaskExecutor$TaskRunner`·`$ThreadBoundFuture`(JDK 21+) |
| 제출 동작 | `ctx = tracer.current()`; ctx≠null이고 task가 `ArgosThread` 소유가 아니면 작업 저장소 하나(`ContextStore.of(Runnable, TraceContext)`, 키는 `Runnable`·`Callable`·`ForkJoinTask`)에 `put(task, ctx)`. **래핑 없음.** 작업(함수) 클래스가 `java.lang.`·`jdk.`·`sun.`·`io.netty.`·`reactor.`·`io.argos.agent.`(에이전트 자신. 샘플 앱 `io.argos.sample.`은 앱이므로 전파 대상, C-232 (1)(e))·컨테이너(`org.apache.tomcat.`·`org.apache.coyote.`·`org.apache.catalina.`)면 붙이지 않는다. Netty `EventExecutor`, Reactor `Scheduler`, 그 밖의 `Executor`는 허용목록 밖이라 변환하지 않는다 |
| 실행 측 대상 | `FutureTask.run()`, `ForkJoinTask.doExec()`(모든 fork/join 작업, JDK 8~25), `CompletableFuture$AsyncSupply/AsyncRun.run()`, `CompletableFuture$Uni*.tryFire(int)`의 `ASYNC`(1) 모드만, `ThreadPerTaskExecutor$TaskRunner/ThreadBoundFuture.run()`, 앱 `Runnable`/`Callable` 구현 클래스(인터페이스 제외)의 `run()`/`call()`, 람다 작업용으로 JDK·Tomcat `ThreadPoolExecutor`와 Spring `ThreadPoolTaskExecutor`·`ThreadPoolTaskScheduler`의 풀(Spring 6.1+는 `super` 없이 오버라이드) `beforeExecute`/`afterExecute` 훅(숨은 클래스인 람다는 계측할 수 없다)(C-232 (1)(b)). 바깥 실행 지점이 먼저 컨텍스트를 꺼내면 안쪽 지점은 빈 저장소를 보므로 작업은 1회만 활성화되고, `super`를 부르는 훅 오버라이드의 중첩은 `CallDepth.EXECUTOR` 깊이로 무시한다. ignore 목록이 JDK 내부·프레임워크 내부 Runnable을 걸러 변환 수를 제한한다(베이스라인으로 감시) |
| 실행 동작 | enter: `ctx = store.remove(this)`; ctx≠null이고 종료되지 않았으면 `scope = activate(ctx)`; `stepStart(ASYNC, dict(CLASS, 클래스명), 0)`는 `async.step=true`(기본 false — 비용)일 때만. exit: `scope.close()`. CPU·alloc은 스레드가 바뀌었으므로 결측(D-23) |
| CompletableFuture | `supplyAsync/runAsync/completeAsync`: `$AsyncSupply/$AsyncRun.<init>` exit에서 스테이지에 붙인다(허용목록 밖 실행기에서도 동작). `thenApplyAsync/thenAcceptAsync/thenRunAsync/thenComposeAsync/whenCompleteAsync/handleAsync` enter는 사용자 함수 객체 대신 스레드 1회용 표지(`CallDepth.EXECUTOR` 값 슬롯)를 세우고, 그 호출이 만드는 첫 `Uni*` 스테이지(`<init>` exit)가 ctx를 가져간다. 공유 비캡처 람다에 붙이면 두 트랜잭션이 섞이므로 함수 객체에는 붙이지 않는다(C-232 (1)(a)). 복원은 `run()`·`tryFire(ASYNC)`. 1.0 범위: 단일 소스 `*Async` 계열(`thenCombineAsync` 등 두 소스는 범위 밖). 동기 `thenApply`는 호출 스레드라 표지를 세우지 않는다 |
| 필드 주입 | 아직 로드되지 않은 앱 작업 클래스: `argos$ctx` 필드 + 접근자 인터페이스 주입. 제외(C-232 (1)(d)): `Serializable`·record·enum·인터페이스·named module 클래스, 플랫폼/bootstrap 로더 클래스, `java.`·`jdk.`·`sun.`·`com.sun.`·`io.argos.` 접두. 제외 대상·JDK 타입(`FutureTask` 등)·이미 로드된 타입·람다는 `WeakContextStore`(약참조 identity 맵) 폴백 |
| 테스트 | 허용목록 밖 Executor 미변환(베이스라인), `remove()`·`ScheduledFuture.cancel()` 보존, 풀 스레드 재사용 시 오염 0, `commonPool` 병렬 스트림, `ThreadPerTaskExecutor`, 1만 작업 후 폴백 맵 GC 후 0 |

### 6.7 servletasync (F-A07, F-A34)

| 항목 | 내용 |
|---|---|
| 대상 | 컨테이너 구현 클래스를 이름으로 매칭(5.1, C-127): `org.apache.catalina.connector.Request.startAsync(ServletRequest, ServletResponse)` exit → `ctx.asyncStarted=true`, 응답 상태 보존; `org.apache.catalina.core.AsyncContextImpl.start(Runnable)` enter → `ContextStore<Runnable, TraceContext>.put`(래핑 없음); `AsyncContext.dispatch*()`는 ASYNC 디스패치로 servlet 모듈이 참여. 종료용 `AsyncListener`(helper, javax/jakarta 두 벌)는 요청을 비동기로 남긴 디스패치의 servlet 모듈 바깥 exit에서 등록하고 이 모듈의 스위치를 따른다(6.1, C-161 (1)) |
| 종료 | `onComplete/onError` 중 먼저 오는 것에서 상태 결정 후 `tracer.end()`(한 번만, `markEnded()` CAS). `onTimeout`은 표시만 하고(`asyncTimedOut`) 컨테이너의 ERROR 디스패치 exit 또는 `onComplete`에서 끝내며, 그때 상태가 400 미만이면 500이다. servlet-async를 끄고 에러 페이지도 없으면 `max-duration`까지 열려 있는 것은 문서화된 한계다(C-161 (3)). `DeferredResult`·`Callable` 반환은 Spring이 startAsync를 쓰므로 자동 커버 |
| 스트리밍(F-A34) | 응답 101(`response.getStatus()==101` 또는 `Upgrade` 헤더)이면 즉시 종료 + `streaming` 플래그. `SseEmitter`·`StreamingResponseBody`·`ResponseBodyEmitter`: startAsync 후 첫 `response.flushBuffer()`/`getOutputStream().flush()` 또는 `onTimeout/onComplete` 중 먼저 → 종료(`endStreaming`), `streaming=true`. flush는 servlet 모듈이 서브타입이 아니라 **컨테이너 구현 클래스 이름**으로 계측한다(C-127): Tomcat 9·10.1·11 `org.apache.catalina.connector.ResponseFacade.flushBuffer()`·`CoyoteOutputStream.flush()`·`CoyoteWriter.flush()`, WO-50이 더한 Jetty 9.4·12(ee10·ee11)·Undertow 2.2·2.3의 응답·출력 스트림·writer 클래스. 목록에 없는 컨테이너에서는 `onComplete/onTimeout`에서 끝나고(F-A34 S 등급) `max-duration`이 상한이다(모듈 README) |
| 상한 | `core.watch.MaxDurationEnforcer`가 `argos-watch` 틱(1초)마다 `transaction.max-duration-ms`(3,600,000) 초과 트랜잭션을 `timed_out=true`·leaked 플래그로 강제 종료하고 레지스트리에서 제거(C-161 (2)) |
| 테스트 | `DeferredResult`·`Callable`·`SseEmitter`·`StreamingResponseBody`·WebSocket 업그레이드 각각 트랜잭션 1건·수명 규칙, 타임아웃 시 상태 |

### 6.8 scheduler (F-A24, D-20)

| 대상 | 트랜잭션 |
|---|---|
| Spring `org.springframework.scheduling.support.ScheduledMethodRunnable.run()` | `begin(BATCH, "BATCH " + <사용자 클래스> + "#" + method.getName())`, exit에서 `end`. 서비스 이름 fix. 사용자 클래스는 프록시를 걷어 낸 이름이다: CGLIB 하위 클래스(`$$SpringCGLIB$$0`, `$$EnhancerBySpringCGLIB$$…`)는 `$$` 앞에서 자르고, JDK 프록시는 메서드의 선언 클래스로 바꾼다(프록시가 서비스 이름을 늘리지 않게, C-237 (7)) |
| Quartz `safeImplements(named("org.quartz.Job"))`.`execute(JobExecutionContext)` | `"BATCH " + jobDetail.getKey()`(group.name) |
| Spring Batch `org.springframework.batch.core.step.AbstractStep.execute(StepExecution)` | `"BATCH " + jobName + "." + stepName`. 청크 반복으로 step 상한(1,000) 초과 시 `StepBuffer`가 **요약 모드**로 전환: name_id별 (count, sum) 집계 step 1개씩만 유지 |
| 설정 루트(`instrumentation.custom-methods[].as-transaction: true`, C) | `"BATCH <class#method>"` |
| 공통 | 이미 컨텍스트가 있으면(HTTP 안에서 Job 수동 실행) 새 트랜잭션을 만들지 않고 METHOD step. kind=BATCH는 Apdex·HTTP 통계에서 제외(서버, D-20). 배치 안의 SQL·외부 호출 통계는 `kind` 태그와 함께 전송(11 문서 StatRecord.kind) |
| 테스트 | `@Scheduled` 1회 = 트랜잭션 1건 kind=BATCH, Quartz 이름, Spring Batch 청크 5,000 → 요약 모드, HTTP 안 수동 실행은 step |

### 6.9 logging (F-A20, SEC-26)

| 프레임워크 | 대상 | 방식 |
|---|---|---|
| Logback | `ch.qos.logback.classic.spi.LoggingEvent.getMDCPropertyMap()` exit | `@Return(readOnly=false)`(allowlist): 반환 맵에 `argos.trace_id`(32 hex)·`argos.tx_id`(16 hex)가 없으면 두 키를 추가한 새 `Map`(원본 + 2)으로 교체. 컨텍스트 없으면 그대로. `LoggingEvent.getMdc()`(구버전) 동일 |
| Logback(AsyncAppender) | `ch.qos.logback.classic.spi.LoggingEvent.prepareForDeferredProcessing()` entry | 읽기 전용(C-237 (3)): `AsyncAppender`는 로깅 스레드에서 이벤트 맵을 스냅숏하고 컨텍스트 없는 워커 스레드에서 포맷하므로, entry에서 로깅 스레드의 컨텍스트를 이벤트에 붙인다(`ContextStore`, 약한 키, 상한). 워커의 `getMDCPropertyMap()`이 거기서 찾는다 |
| Log4j2 | `org.apache.logging.log4j.core.impl.ThreadContextDataInjector$ForDefaultThreadContextMap.injectContextData(List, StringMap)` 및 `ForGarbageFreeThreadContextMap`·`ForCopyOnWriteThreadContextMap` 동명 메서드 exit | 반환된 `StringMap`이 가변일 때만 `putValue("argos.trace_id", …)`. frozen 맵은 바꾸지 않는다. 기본 컨텍스트 맵(2.17 CopyOnWrite, 2.25 Default, 웹앱 모드 Default)은 frozen 맵을 돌려주므로 키가 들어가지 않고, garbage-free 맵(`log4j2.garbagefree.threadContextMap=true`)에서만 키가 찍힌다(U-13). 반환값을 복사본으로 바꾸는 exit advice(`@Return` 쓰기)는 앱 반환값 변경이라 승인하지 않는다. 1.0에서 T-AG-065 Log4j2는 garbage-free 맵으로 충족하고, 기본 맵에서 상관 키가 없음과 설정 방법은 `docs/agent-config.md`에 적는다. `ContextDataProvider` 등록 방식은 1.x에 별도 ADR(C-237 (1)) |
| Log4j 1.x / reload4j | `org.apache.log4j.spi.LoggingEvent.<init>(…)` exit | `getMDCCopy()` 호출 후 `@FieldValue("mdcCopy", readOnly=false)`(allowlist)에 두 키를 추가한 `Hashtable` 설정 |
| user_id `mdc:<key>` | 이벤트 생성 시점에 읽기만(Logback은 생성자 exit에서 helper의 `org.slf4j.MDC.get`, Log4j2는 주입된 context data(frozen이어도), Log4j1은 `mdcCopy`) | 앱 MDC를 바꾸지 않고 로그를 쓰지 않는다. 트랜잭션의 첫 유효 값 우선, 끝날 때까지 없으면 user_id 없음 + `argos_agent_user_id_skipped_total{reason="mdc_absent"}`(C-237 (4), C-125 (3)) |
| 공통 | 앱이 `MDC.clear()`를 해도 영향 없음(이벤트 생성 시점 주입). 가상·비동기 스레드도 활성 컨텍스트 기준. `CallDepth(LOGGING)`로 재진입 방지. 키 이름은 공개 계약 |
| 테스트 | 3 프레임워크 × 패턴 `%X{argos.trace_id}` 출력 단언, `MDC.clear()` 후에도 출력, 비동기 스레드 로그, 컨텍스트 없을 때 키 없음 |

#### 6.9.1 로그 수집 (F-S13, ADR-0010 C-280)

`logs.enabled: true`(기본 false, 원격 변경 기본 허용)면 같은 `logging` 모듈이 로그 줄을 수집기로 보낸다. 앱 스레드는 참조만 링에 넣고, 포맷 이후 일(마스킹·인코딩)은 에이전트 스레드가 한다.

| 프레임워크 | 대상 | 앱 스레드에서 하는 일 |
|---|---|---|
| Logback | `ch.qos.logback.classic.spi.LoggingEvent.<init>(String, Logger, Level, String, Throwable, Object[])` exit | 레벨·로거 게이트와 속도 토큰을 먼저 보고, 통과한 줄만 SLF4J `MessageFormatter`(앱의 SLF4J API, helper)로 메시지를 만든다. Logback 타입은 참조하지 않는다 |
| Log4j 2 | `org.apache.logging.log4j.core.Logger.logMessage(…)`·`log(…, location, …)` 와 `AsyncLogger` 같은 메서드 entry | 활성 레벨이면 `Message.getFormattedMessage()`. 비동기 로거도 로깅 스레드에서 잡으므로 트랜잭션 id가 맞다 |
| Log4j 1.2 / reload4j | `org.apache.log4j.spi.LoggingEvent.<init>(…)` exit | `getRenderedMessage()`(Log4j가 어차피 캐시하는 값) |

- 레벨: ERROR(Log4j FATAL 포함)·WARN·INFO만. `logs.level`(기본 WARN, INFO까지, DEBUG·TRACE는 값 오류)과 `logs.exclude-loggers`(접두 ≤ 64)를 이벤트마다 할당 없이 검사한다.
- 속도: 인스턴스당 `logs.max-per-second`(기본 200, 1~1,000) + 버스트 1,000(GCRA, `AtomicLong` CAS 최대 16회, 실패는 드롭). 넘친 줄은 `argos_agent_dropped_total{queue="log"}`.
- 링: `LogCollector` MPSC 배열 링 2,048(JCTools atomic). 가득 차면 새 줄 드롭 + 같은 카운터. 앱 스레드는 메시지·Throwable·MDC 값 배열·트랜잭션 id 참조만 넣는다(복사·마스킹 없음).
- MDC: `logs.mdc-keys`(≤ 16, 원격 기본 불허)의 값만 이벤트 생성 시점에 읽는다.
- 에이전트 스레드: `argos-metrics` 1초 틱마다 링을 비워 마스킹(6.9.2)·절단(메시지 8 KiB, 스택 64프레임·원인 3개·16 KiB, 잘리면 `truncated`) 뒤 `LogBatch`(≤ 1,000줄, 약 1 MiB)로 `LogQueue`(10.1)에 넣는다. 종료 훅에서 남은 줄을 한 번 더 비운다.
- 전송: `SendLogs`(11 §3), `AgentHello.log_batches = true`. 서버가 `UNIMPLEMENTED`면(이전 서버) 그 세션 동안 로그 배치를 버리고 센다.
- 줄마다 `tx_id`·`trace_id`·`span_id`(트랜잭션 밖이면 0)를 싣는다. 트랜잭션 화면·트레이스 화면의 로그 탭이 이것으로 찾는다.

#### 6.9.2 로그 마스킹 (C-280 (4))

`LogMasker`(에이전트)와 서버 `LogMasking`이 같은 내장 규칙을 같은 순서로 적용한다(서버는 `logs.mask-keys` 없이, 세션의 IP 모드로). 사용자 정규식은 받지 않는다(앱 JVM에서 임의 정규식을 돌리지 않는다). 모든 규칙은 입력 길이에 선형이다(64 KiB 적대 입력 시험).

| 규칙 | 결과 |
|---|---|
| 비밀 키 이름(`password`·`passwd`·`pwd`·`passphrase`·`secret`·`token`·`api_key`·`access_key`·`authorization`·`credential(s)`·`private_key`·`cookie`·`session_id`·`jsessionid`, 접미 일치) + `logs.mask-keys`의 `key=value`·`key: value`·JSON `"key": "value"` | 값 `****` |
| `Bearer …`, JWT(`eyJ…`), 에이전트 토큰 `argos_…` | `Bearer ****`, `<jwt>`, `argos_****` |
| 이메일, 한국 휴대전화, 주민등록번호, 카드 번호(13~19자리, Luhn) | `<email>`, `<phone>`, `<rrn>`, `<card>` |
| IPv4(`capture.remote-ip`) | `full` 유지, `masked` 마지막 옥텟 0, `off` `<ip>`. IPv6는 1.0에서 마스킹하지 않는다 |

`logs.mask-keys`는 원격으로 추가만 된다(줄이는 푸시는 `invalid_value`, `capture.mask-patterns`와 같은 규칙).

#### 6.9.3 표준 출력 캡처 (C-280 (11), 모듈 `console`)

`logs.enabled`와 `logs.capture-stdout`(기본 false, 원격 허용)이 모두 켜지면 앱이 `System.out`·`System.err`에 쓴 줄을 로거 `System.out`(INFO)·`System.err`(WARN)의 로그 줄로 수집한다. 기본 `logs.level: WARN`에서는 `System.err`만 모인다.

| 항목 | 설계 |
|---|---|
| 설치 | 기동 때 `logs.enabled`와 `logs.capture-stdout`이 모두 켜져 있을 때만 premain에서 설치한다. 기본값(꺼짐)이면 premain에 아무것도 더하지 않는다(모듈 클래스 로드·`PrintStream` 재변환 없음, N-30). 원격으로 둘 다 켜지면 그때 `java.io.PrintStream`을 한 번 재변환해 설치한다(`AgentStarter.installConsole`, 커스텀 메서드와 같은 재변환 한도: 1클래스, 거부면 두 키를 `retransform_limit`로 거부). 다시 끄면 재변환 없이 advice 게이트가 바로 반환한다. 캡처 대상 스트림 참조는 기동 때 `AgentLogger`가 잡아 둔다 |
| 대상 | `java.io.PrintStream.write(byte[], int, int)`·`write(int)` entry(부트스트랩 클래스, 설치 때 재변환, 5.4 JDK 허용 목록에 추가). `print`·`println`·`printf`·`printStackTrace()`는 인코더가 스트림 자신에게 쓰므로 모두 여기로 온다. helper 없음(부트스트랩 API만) |
| 원래 스트림만 | `this`를 에이전트 기동 때의 `System.out`·`System.err`와 **동일성**으로 비교한다. 다른 `PrintStream`, 앱이 나중에 `System.setOut`으로 바꾼 스트림은 대상이 아니다. 에이전트는 `System.setOut`을 부르지 않는다(앱이 보는 `System.out` 객체 불변) |
| 앱 스레드 | 게이트(켜짐·레벨·제외 로거) → 스레드·스트림별 줄 버퍼(256 B에서 시작, 최대 8 KiB)에 바이트 추가 → `\n`(앞의 `\r` 제거)이나 8 KiB가 차면 그 바이트 복사본을 링에 넣는다. 디코딩·마스킹 없음. 5초 넘은 미완성 줄은 그 스레드의 다음 쓰기 때 내보낸다. 버퍼는 스레드 로컬이라 스레드와 함께 사라진다 |
| 재귀·중복 없음 | 캡처 안의 쓰기는 스레드 플래그로 건너뛴다. 프레임워크 스트림 어펜더(Logback `OutputStreamAppender.subAppend`, Log4j 2 `AbstractOutputStreamAppender.append`, Log4j 1 `WriterAppender.subAppend`)가 쓰는 동안은 `logging` 모듈의 `AppenderWriteAdvice`가 센 깊이로 캡처하지 않는다(프레임워크 줄은 6.9.1로 이미 수집). 에이전트는 stdout·stderr에 쓰지 않는다 |
| 속도·드롭 | 레코드를 시작하는 줄은 `logs.max-per-second` 토큰을 쓰고, 스택 줄은 쓰지 않는다. 링이 차면 드롭 + `queue="log"` |
| 스택 결합(에이전트 스레드) | 스트림 문자셋(`stdout.encoding`·`stderr.encoding`, 없으면 `sun.stdout.encoding`·`sun.stderr.encoding`, 없으면 기본 문자셋)으로 디코딩한 뒤, 같은 스레드의 앞 줄에서 100 ms 안에 온 `\tat `·`Caused by:`·`Suppressed:`·`\t... n more` 줄을 그 레코드의 스택으로 붙인다(64프레임·원인 3개·16 KiB). 마지막 줄이 100 ms보다 새로운 레코드는 다음 틱까지 기다린다(열린 레코드 ≤ 256). 첫 줄이 `패키지.클래스: 메시지` 꼴이면 `exception_class` |
| 비용 | 원래 스트림이 아닌 쓰기: 부트스트랩 `Argos.tracer()` + 동일성 비교 2번. 수집 꺼짐: + volatile 읽기 1번 |
| 테스트 | T-AG-080m~q(`ConsoleCaptureTest` JDK 8·17·21·25, `LogCollectorTest`, `LogCaptureTest`, 종단 `LogCollectionTest`) |

### 6.10 custom (F-A14, SEC-25)

| 항목 | 내용 |
|---|---|
| 설정 | `instrumentation.custom-methods[]`: `pattern: "com.example.service.*Service#*"`, `step-type: METHOD`, `as-transaction: false`. 글롭(`*`, `**`, `?`) |
| 매처 | 패턴을 `nameMatches(regex)`로 변환. **금지 접두사** `java.`·`javax.`·`jakarta.`·`jdk.`·`sun.`·`com.sun.`·`io.argos.`는 패턴이 포함해도 매칭에서 제외(에이전트 고정, 원격·로컬 모두 우회 불가). 생성 클래스 패턴은 ignore 목록이 제외. 패턴당 매칭 클래스 500 초과 시 패턴 비활성 + WARN |
| 동작 | enter: ctx 없으면 `countOrphan(METHOD)` 후 return(`as-transaction`이면 BATCH 트랜잭션 시작); `stepStart(METHOD, dict(METHOD, "Class#method"), 0)`; exit: `stepEnd` |
| 동적 추가 | `remote-config.allow`에 `instrumentation.custom-methods`가 있을 때만 서버 푸시로 변경. retransform은 명령당 클래스 50개·분당 1회 상한(F-A15), 결과(클래스 수·ms)를 `ConfigApplyResult`에 |
| 테스트 | 금지 접두사 무시·WARN, CGLIB 프록시 이중 step 없음, 상한 초과 비활성, retransform 상한 |

### 6.11 redis-lettuce · redis-jedis (F-A16, ADR-0010 C-279 A (1))

| 모듈 | 대상 | 방식 |
|---|---|---|
| redis-lettuce | `RedisClient`·`RedisClusterClient` `connectStatefulAsync(connection, endpoint, redisURI, …)` entry | 연결 객체에 HOST id(`redis://host:port`, Sentinel은 첫 sentinel, Unix 소켓은 `redis://localhost`)를 `ContextStore<StatefulConnection, Long>`로 붙인다. 이 경로로 만들지 않은 연결(Master/Replica 래퍼)은 `redis://unknown` |
| redis-lettuce | `AbstractRedisAsyncCommands.dispatch(RedisCommand)` entry·exit | 동기 API도 지나는 깔때기. entry에서 `callStart(ctx, HTTP, hostId, 명령 이름)`, step 상태(`long[]{seq, hostId, start}`·ctx)를 받은 명령에 `ContextStore`로 붙인다. dispatch가 던지면 exit에서 닫는다 |
| redis-lettuce | `AsyncCommand.completeResult()`·`completeExceptionally(Throwable)`·`cancel(boolean)` entry | future가 대기 스레드를 깨우기 전에 step을 닫는다(명령 자신 또는 감싼 명령의 키, 먼저 지운 쪽만). 오류 응답은 OTHER, Lettuce 타임아웃·취소(동기 API의 시간 초과 취소)는 TIMEOUT(SocketTimeoutException 대역) |
| redis-jedis | `Connection.sendCommand(CommandArguments)`(Jedis 4+) 또는 `sendCommand(ProtocolCommand, byte[][])`(Jedis 3) entry·exit | 가장 바깥 송신(`CallDepth.REDIS`)에서 연결에 남은 step을 닫고(파이프라인) 새 step을 연다. HOST는 `@FieldValue("socketFactory")`의 `DefaultJedisSocketFactory.getHostAndPort()`. 송신 안의 핸드셰이크(AUTH·SELECT)는 기록하지 않는다 |
| redis-jedis | `Connection.readProtocolWithCheckingBroken()` exit | 연결의 대기 step을 닫는다(오류 응답 OTHER, 읽기 타임아웃 TIMEOUT, 거부 CONNECT_FAIL은 원인 체인) |
| 공통 | 연산(step detail) = 명령 이름만(안전 문자 32자). `redis.capture-key=true`(로컬 전용)일 때만 첫 키 이름(Lettuce `CommandArgs.getFirstEncodedKey`, Jedis 4+ `CommandArguments.getKeys`, Jedis 3은 키를 구분하지 못해 이름만), 값은 읽지 않는다. 외부 호출 통계·트랜잭션 `ext_count`는 HTTP와 같다(`httpEnd`). Lettuce 리액티브 API는 다른 경로라 기록하지 않는다 |
| 테스트 | T-AG-081a~d(테스트용 RESP 서버, Lettuce 6.1.10·7.5.2, Jedis 3.8.0·7.4.1), 종단 T-AG-081j(shop-messaging, Valkey 컨테이너) |

### 6.12 kafka (F-A16, C-279 A (2)(3))

| 대상 | 방식 |
|---|---|
| `KafkaProducer(ProducerConfig, …)` 생성자 exit | `bootstrap.servers` 첫 항목 → HOST `kafka://host:port`(`ContextStore<KafkaProducer, Long/String>`), 에이전트 이전에 만든 producer는 `kafka://unknown` |
| `KafkaProducer.doSend(ProducerRecord, Callback)` entry·exit | 인터셉터 뒤 레코드에 `outgoingHeaders(ctx, bootstrap 호스트, …)`대로 `traceparent`·`tracestate` 헤더(C-142, exclude-hosts·preserve-incoming 그대로, read-only 헤더는 건드리지 않음), `callStart(ctx, MESSAGE, hostId, 토픽)`. exit에서 던진 예외 또는 이미 실패한 future(`FutureFailure`, 메타데이터 대기 시간 초과는 TIMEOUT)로 닫는다. step은 producer에 넘기는 시간이고 브로커 ack가 아니다(ack는 I/O 스레드에서 트랜잭션 뒤에 오고, 콜백을 바꾸지 않고는 잴 수 없음) |
| Spring Kafka `GenericMessageListener` 구현 클래스의 `onMessage(ConsumerRecord|List, …)`(브리지·인터페이스 제외) entry·exit | 스레드에 트랜잭션이 없을 때만 `begin(MESSAGE, "kafka:<topic>", traceparent, tracestate)`(레코드 헤더, 배치는 첫 레코드), 서비스 이름 fix, status 0. 어댑터 사슬은 바깥 하나. 원시 `KafkaConsumer.poll()` 반복은 경계가 없어 트랜잭션을 만들지 않는다 |
| 테스트 | T-AG-081e·f(kafka-clients 3.1.2·4.2.2, Spring Kafka 2.8.11·4.1.2), 종단 T-AG-081j(apache/kafka 컨테이너: 송신 → 소비 한 트레이스) |

### 6.13 jms (F-A16, C-279 A (3))

| 대상 | 방식 |
|---|---|
| `javax.jms.MessageListener`·`jakarta.jms.MessageListener` 구현의 `onMessage(Message)`, Spring `SessionAwareMessageListener` 구현의 `onMessage(Message, Session)`(`@JmsListener`의 `MessagingMessageListenerAdapter`) | 매개변수 `Message`의 이름공간으로 advice를 고른다. 트랜잭션이 없을 때만 `begin(MESSAGE, "jms:<queue|topic 이름>", traceparent 속성, tracestate 속성)`, 목적지가 없으면 `jms:unknown`. 다른 `onMessage`에 위임하는 어댑터는 하나. JMS 송신은 계측하지 않는다 |
| 테스트 | T-AG-081g(javax Spring JMS 5.3.31, jakarta 6.2.19·7.0.10, 프록시 메시지), 종단 T-AG-081j(앱 안 Artemis) |

### 6.14 micrometer (F-A16, C-279 A (4))

| 항목 | 내용 |
|---|---|
| 대상 | `io.micrometer.core.instrument.MeterRegistry` 생성자 exit → `Tracer.registerMeterRegistry(this)`. helper·라이브러리 타입 없음 |
| 읽기 | core `MicrometerRegistry`가 메트릭 수집(5초)마다 `argos-metrics`에서 공개 인터페이스 메서드로 읽는다(advice 밖). 메서드 핸들은 미터·Id·Tag 클래스의 `ClassValue`에 둬 로더를 붙잡지 않는다(PoolRegistry와 같은 규칙). 약한 참조, 레지스트리 16개, 레지스트리당 미터 5,000개 |
| 시리즈 | 11장 표의 `app_` 행 |
| 테스트 | T-AG-081h(core, Micrometer 1.9.17), T-AG-081i(모듈, 1.9.17·1.17.2), 종단 T-AG-081j |

### 6.15 mongodb · rabbitmq (F-A37, ADR-0010 C-281 (1)(2))

| 모듈 | 대상 | 방식 |
|---|---|---|
| mongodb | `MongoClientSettings.Builder.build()` entry(`@FieldValue("commandListeners")` 읽기만) | 빌더의 리스너 목록에 이 로더의 에이전트 `CommandListener`(helper `MongoCommandListenerHelper`, 주입)가 없으면 하나 추가한다. 4.0~5.x 공개 API라 버전별 훅이 하나다(내부 `InternalStreamConnection`·실행기는 5.x·5.2에서 바뀜). 복사한 빌더·두 번째 `build()`는 추가하지 않는다 |
| mongodb | 리스너 `commandStarted`·`commandSucceeded`·`commandFailed`(동기 드라이버는 앱 스레드) | 트랜잭션이 있으면 `callStart(ctx, HTTP, hostId, "<명령> <컬렉션>")`, HOST `mongodb://host:port`(연결의 `ServerAddress`, `ContextStore<ServerAddress, Long>`), 대기 step은 `ContextStore<ConnectionDescription, long[]·TraceContext>`(연결은 한 번에 명령 하나, requestId 대조). 컬렉션은 명령 키(`getMore`는 `collection`)의 문자열 값만, 필터·문서·값은 읽지 않는다. 실패: 이름이 `…TimeoutException`이면 TIMEOUT(소켓 읽기·`timeoutMS`·서버 `maxTimeMS`), 그 밖은 원인 체인 |
| mongodb | `com.mongodb.internal.connection.Cluster` 구현의 서버 대기: `selectServer(..)`(4.x 인수 1개, 5.x 2개, 이름으로 매칭)와 4.x의 블로킹 `getDescription()`(암시 세션의 연결 확인, 5.x는 비블로킹 `getCurrentDescription()`만) entry·exit | 트랜잭션 안에서 대기가 던지면(서버 없음, `serverSelectionTimeoutMS`) 명령이 나가지 않았으므로 대기마다 실패 step `(server selection)` 하나(4.x는 1개, 5.x는 세션 확인과 연산의 선택이 각각 기다려 최대 2개, 같은 예외가 중첩 대기를 지나면 하나: `ContextStore<Throwable, Boolean>`), HOST 첫 시드(SRV면 SRV 이름), 시간 초과는 CONNECT_FAIL(ConnectException 대역) |
| rabbitmq | `RabbitTemplate.doSend(Channel, exchange, routingKey, Message, mandatory, CorrelationData)` entry·exit | 메시지 속성 헤더에 `outgoingHeaders(ctx, 브로커 호스트, …)`대로 `traceparent`·`tracestate`(C-142, exclude-hosts·preserve-incoming 그대로, 같은 트레이스의 기존 값은 재송신이라 교체), `callStart(ctx, MESSAGE, hostId, "<exchange>/<routing key>")`(빈 exchange `(default)`, null이면 템플릿 기본값). HOST `amqp://host:port`는 채널 연결의 `InetAddress`(이름 그대로, 역조회 없음)·포트, 연결별 `ContextStore`. step은 채널에 넘기는 시간(publisher confirm 아님) |
| rabbitmq | `RabbitTemplate.send(exchange, routingKey, Message, CorrelationData)` entry·exit | 원인 체인에 `ConnectException`·`UnknownHostException`·`NoRouteToHostException`·`SocketTimeoutException`(연결 시간 초과)이 있으면(연결을 못 열어 `doSend`가 없었음, 열린 채널의 publish는 응답을 기다리지 않아 이 예외가 없다) 연결 팩토리 `getHost()`·`getPort()`로 실패 step 하나(CONNECT_FAIL, 연결 시간 초과는 TIMEOUT) |
| rabbitmq | Spring AMQP `MessageListener` 구현 클래스(`RabbitTemplate`·`AsyncRabbitTemplate` 제외)의 `onMessage(Message[, Channel])`·`onMessageBatch(List[, Channel])`(브리지·인터페이스 기본 메서드 제외) entry·exit | 트랜잭션이 없을 때만 `begin(MESSAGE, "rabbitmq:<consumerQueue>", traceparent, tracestate)`(배치는 첫 메시지), 서비스 이름 fix, status 0. 어댑터 사슬은 바깥 하나. Spring 없는 amqp-client `Consumer.handleDelivery`는 1.x(큐 이름이 `basicConsume`에만 있고 Spring 내부 소비자·`DeliverCallback` 래퍼를 따로 빼야 함) |
| 공통 | 모듈 on/off·범위 | `instrumentation.disabled`에 `mongodb`·`rabbitmq`(기본 켜짐, 원격 on/off 가능). MongoDB reactive streams 드라이버·3.x 레거시 드라이버, Spring 없는 amqp-client 송신·소비는 1.0 밖 |
| 테스트 | T-AG-083a~f(mongodb, 가짜 wire 프로토콜 서버, 드라이버 4.0.6·5.8.1), T-AG-083g~l(rabbitmq, 테스트 채널·거부 포트, Spring AMQP 2.4.17·4.1.2), 종단 T-AG-083m~q(shop-messaging, mongo·rabbitmq 컨테이너 각각, 512 MiB) |

### 6.16 grpc (F-A37, ADR-0010 C-281 (3))

| 대상 | 방식 |
|---|---|
| `io.grpc.internal.ManagedChannelImplBuilder.build()` entry(이 클래스가 `interceptors` 필드를 선언할 때만, 1.36~: Netty·Netty shaded·OkHttp·in-process 채널 빌더가 모두 위임) | 빌더마다 한 번(`ContextStore<ManagedChannelBuilder, Boolean>`) `intercept(<에이전트 ClientInterceptor>)`(helper `GrpcClientHelper`, 주입). 목록 끝에 붙으므로 앱 인터셉터보다 먼저 돈다 |
| 클라이언트 호출(`ForwardingClientCall`·`ForwardingClientCallListener` helper) | `start`에서 호출을 만든 스레드의 트랜잭션(없으면 시작 스레드의 트랜잭션)에 `callStart(ctx, HTTP, hostId, "pkg.Service/Method")`, HOST `grpc://<authority>`(`CallOptions` authority 우선, 포트 없으면 생략). Metadata에 `outgoingHeaders(ctx, authority 호스트, …)`대로 `traceparent`·`tracestate`(C-142, exclude-hosts·preserve-incoming·argos-state.hosts 그대로, 앱의 traceparent는 연산 뒤에). `onClose`(어느 스레드든)에서 `httpEnd`: 상태 = gRPC 코드의 HTTP 상태, 실패 = DEADLINE_EXCEEDED TIMEOUT(`SocketTimeoutException` 대역), UNAVAILABLE은 원인 그대로(ConnectException·UnknownHost면 CONNECT_FAIL), 그 밖은 OTHER. OK가 아니면 연산 뒤에 코드, 스트리밍 호출은 `(sent n, received m)` |
| `io.grpc.internal.ServerImplBuilder.build()` entry(`interceptors` 필드 선언 시만) | 빌더마다 한 번 `intercept(<에이전트 ServerInterceptor>)`(`GrpcServerHelper`). 앱 인터셉터 뒤에 붙어 가장 바깥에서 돈다 |
| 서버 호출(`interceptCall`, `ForwardingServerCall`·`ForwardingServerCallListener` helper) | 스레드에 트랜잭션이 없을 때만: 제외 규칙(`GRPC`, `/pkg.Service/Method`, `user-agent`는 판정에만), `begin(HTTP, "GRPC /pkg.Service/Method", traceparent, tracestate)`(Metadata), `setHttpRequest(GRPC, 경로, remote-ip 모드대로 주소)`, 서비스 이름 fix. `startCall` 뒤 `activate(null)`로 이 스레드에서 풀고 리스너 콜백(onMessage·onHalfClose·onReady·onCancel·onComplete)마다 `activate(ctx)`. 끝: `ServerCall.close`(이미 취소된 호출이면 취소 상태), `onCancel`(기한 지남 DEADLINE_EXCEEDED, 그 밖 CANCELLED), 콜백 예외(UNKNOWN + 예외, 취소된 호출이면 취소 상태). 상태 = 아래 표. 대응 상태가 500 이상(UNKNOWN·DEADLINE_EXCEEDED·UNIMPLEMENTED·INTERNAL·UNAVAILABLE·DATA_LOSS)일 때만 오류: 에러 클래스 `grpc.<CODE>`, 메시지 = status description, 오류 = cause(OpenTelemetry 서버 규칙, PM 결정). 4xx·499는 상태만 남기고 오류가 아니다(HTTP 404와 같음) |
| 상태 대응 | OK 200, INVALID_ARGUMENT·FAILED_PRECONDITION·OUT_OF_RANGE 400, UNAUTHENTICATED 401, PERMISSION_DENIED 403, NOT_FOUND 404, ALREADY_EXISTS·ABORTED 409, RESOURCE_EXHAUSTED 429, CANCELLED 499, UNIMPLEMENTED 501, UNAVAILABLE 503, DEADLINE_EXCEEDED 504, 그 밖 500. 서버 트랜잭션은 500 이상만 오류, 클라이언트 구간은 OK 외 모두 실패(OpenTelemetry 클라이언트 규칙) |
| 셰이딩 | 에이전트 전송의 gRPC는 `io.argos.agent.shaded.io.grpc`로 재배치되고 무시 규칙(`io.argos.`·에이전트 로더)으로 계측되지 않는다. Shadow는 이 모듈의 `io.grpc` 참조·문자열도 재배치하므로 agent-dist 1b 단계 `restoreAppLibraryReferences`가 모듈 클래스의 상수 풀(클래스 이름·디스크립터·문자열)을 되돌리고 `checkAppLibraryReferences`가 jar를 검사한다(`AgentShading.APP_LIBRARY_REFERENCES`, archTest B-4는 이 모듈에만 `io.grpc` 허용) |
| 범위 | grpc-java 1.36~1.85, 메시지·메타데이터 값 수집 안 함, 서버 측 메시지 수는 필드가 없어 없음(1.x). 1.36 이전 빌더, Reactor gRPC·코루틴 스텁 문맥 전달은 1.x |
| 테스트 | T-AG-084a~j(grpc-java 1.36.0 in-process·1.85.1 in-process와 Netty), T-AG-084k·l(종단 shop-grpc 두 JVM), T-AG-084m(재배치 복원·검사, B-4 예외) |

## 7. 요청 경계·서비스 이름·제외 규칙

### 7.1 요청 경계 상태 머신 (F-A28)

| 상태 | 진입 | 전이 |
|---|---|---|
| NONE | 요청 도착 | `REQUEST` 디스패치 + 제외 아님 → ACTIVE(dispatchDepth=1). 제외 → IGNORED(속성 `argos.ignored`, 이후 디스패치 모두 무시). REQUEST가 아닌데 속성 없음(필터 체인 밖에서 들어온 ERROR) → 무시 + 카운터 `transactions_unanchored_total` |
| ACTIVE | 필터·서블릿 중첩, FORWARD·INCLUDE·ERROR·ASYNC 디스패치 | 각 enter에서 depth++, exit에서 depth--. depth==0 & !asyncStarted → ENDING. `startAsync` → ASYNC_PENDING |
| ASYNC_PENDING | 요청 스레드 반환 | `AsyncListener.onComplete/onError` → ENDING. `onTimeout`은 표시만 하고, 이어지는 컨테이너 ERROR 디스패치의 exit 또는 `onComplete`에서 ENDING(상태 < 400이면 500, C-161 (3)). `dispatch()` → ACTIVE(ASYNC 디스패치 참여) |
| ENDING | 최종 상태 결정 | status = `response.getStatus()`; thrown & status<400 → 500; 서비스 이름 fix(6.2 폴백); `end()`; 속성 제거; ThreadLocal 정리 |
| ENDED | - | 레지스트리 제거. 두 번째 end는 무시(`TraceContext.markEnded()` CAS, C-93) |

잔존 컨텍스트: REQUEST 디스패치 enter 시 ThreadLocal에 다른 트랜잭션이 남아 있으면(이전 요청 누수) 그것을 `status=599, error=true, flag=leaked`로 강제 종료하고 `transactions_leaked_total` 카운트 후 진행.

### 7.2 제외 규칙 평가 순서 (F-A23, D-19)

1. HTTP 메서드 ∈ `ignore-methods`(기본 `OPTIONS`) → reason `method`
2. 경로가 `ignore-paths` 글롭(기본 `/actuator/health`, `/actuator/health/**`, `/health`, `/healthz`, `/ready`, `/favicon.ico`) → `path`
3. 확장자 ∈ `ignore-extensions`(기본 `css js map png jpg jpeg gif svg ico woff woff2 ttf eot`) → `extension`
4. `User-Agent`가 `ignore-user-agents` 글롭(기본 비어 있음; 예 `kube-probe/*`, `ELB-HealthChecker/*`) → `user_agent`
5. 통과 → 트랜잭션 생성. 제외는 `argos_agent_ignored_total{reason}`로 5초 메트릭에 포함. "XLog 100%"는 제외 규칙 밖의 100%다.

규칙은 `IgnoreRules`(불변, volatile 교체)로 컴파일되고 동적 설정(`instrumentation.ignore-paths` 등은 기본 allow)으로 바뀐다.

## 8. 컨텍스트 전파

| 경로 | 설계 |
|---|---|
| 스레드 내 | `TracerImpl`의 `ThreadLocal<TraceContext>`(bootstrap `Argos` 경유 접근). 요청 속성이 진실, ThreadLocal은 캐시. `Scope.close()`가 이전 값을 복원한다 |
| 서블릿 비동기 | 6.7 |
| Executor·CompletableFuture | 6.6. 필드 주입 → 폴백 약참조 맵 |
| 가상 스레드(F-A30) | `VirtualThreads.isVirtual(Thread)`: 기동 시 `MethodHandles.lookup().findVirtual(Thread.class, "isVirtual", …)` 1회 조회·캐시(JDK 8 타겟). 가상이면 `cpuStartNanos=allocStartBytes=-1`(결측, D-23). `ActiveRegistry`·`SlowStackWatcher`는 스레드가 아니라 `TraceContext`를 키로 하고 `WeakReference<Thread>`만 보관. 스레드 이름은 `ThreadNames.normalize()`: 끝의 `-\d+`·UUID·16진 8자 이상 제거(`tomcat-handler-1234` → `tomcat-handler-`), 사전 상한 1,000 초과는 `_other_`. `Thread.startVirtualThread`·`Thread.ofVirtual()` 직접 생성은 전파하지 않는다(문서화) |
| 분산(F-A06, F-A32) | 서블릿 REQUEST 디스패치에서 `begin(kind, name, now, traceparent, tracestate)`. 들어오는 `traceparent`가 유효하면(55자, 버전 `00`, 소문자 hex, trace id·parent id가 전부 0이 아님) `traceId`를 채택하고 `parentSpanId`=수신 span, 새 `spanId`. 아니면 무시하고 `TraceIds.newTraceId()`(상위 4B Unix 초 + 12B 랜덤). 들어온 `tracestate`는 512자·32개 엔트리 이하이고 W3C 형식일 때만 보관(아니면 통째로 버림, 유효한 `traceparent` 없이는 무시)하고, 형식이 맞는 `argos=` 엔트리에서 `callerAppId`를 얻는다. 나가는 요청: 앱이 이미 `traceparent`를 넣었으면 **보존**(`propagation.preserve-incoming`)하고 그 값을 step detail에 기록; 없으면 `00-<traceId>-<spanId>-01`이며 parent-id는 **호출자 트랜잭션 자신의 span id**다. 외부 호출 step은 span이 아니다(C-223 (2)). `tracestate`: 앱 값, 없으면 들어온 값 + `argos=<app_id>:<instance_id>:<service_id>` 엔트리는 `propagation.argos-state.hosts` 매칭 호스트에만 맨 앞에(기본 비어 있음 = 미주입, 기존 `argos` 엔트리는 교체). `propagation.exclude-hosts` 글롭에 맞으면 둘 다 미주입. 호출자 식별은 서버가 `tracestate`의 `caller_app_id`로 하고, 기본 설정처럼 `caller_app_id = 0`이면 서버가 피호출 트랜잭션의 `parent_span_id` = 호출자 트랜잭션 span id로 트리를 잇는다(C-223 (1), 12 문서) |
| WebClient | 6.5 reactornetty. WebFlux 서버·코루틴은 비지원(메트릭만). 앱이 `ClientRequest`에 넣은 전파 헤더가 에이전트 값을 덮는 한계는 6.5(C-223 (6)) |
| 보관 타입(A-9) | `TraceContext`·store 값은 bootstrap 타입·primitive·String·`long[]`·`WeakReference`만. `HttpServletRequest`·`Connection`·앱 객체 참조 금지(독립 Tomcat 재배포 누수 방지, F-A36) |

## 9. 데이터 모델·샘플링·통계·정규화

### 9.1 core 측 Transaction / StepBuffer

| 구조 | 필드 |
|---|---|
| `Transaction`(core, `TraceContext.coreRef`) | ctx 참조, `kind`, `env`(설정), `versionId`, `serviceId`(종료 시 dict), `httpMethod`, `path`, `remoteIp`(모드 적용 후), `userId`(모드 적용 후), `headers[]`, `errorClassId`, `errorMessage`(마스킹·1KB), `topAppFrameId`(`instrumentation.app-packages` 첫 매칭 프레임, 지문용), `steps: StepBuffer`, `stackCaptures`, `flags(streaming, timeout, leaked, profileCaptured)`, `cpuNanos`, `allocBytes`(-1 결측) |
| `StepBuffer` | 구조체-배열(SoA): `int[] type, parentSeq, status; long[] nameId, startOffsetNanos, elapsedNanos, rows; int[] targetId; byte[] errorFlag; String[] detail(지연 생성); long[][] stack`. 초기 64, 2배 성장, 상한 `sampling.profile.max-steps`(1,000). 상한 도달 시 **요약 모드**: 이후 step은 `(type, nameId)`별 `SummaryStep(count, sumNanos, maxNanos)`로만 집계하고 `summarized=true` 플래그 |
| 부모·자식 | `parentSeq`는 현재 열린 step 스택(`int[] openStack`)의 top. 비동기 복원 시 스택은 비어 있으므로 ASYNC step 아래에 붙는다 |

### 9.2 종료 시 결정

1. `elapsed = endNanos - startNanos`, `cpu`·`alloc` 차분(결측이면 -1).
2. `TransactionRecord`(XLog 1점) 생성 → `TransactionQueue.offer`. 항상.
3. 프로파일 전송 여부(`Sampler`): `error` → 전송; `elapsedMs ≥ slowThreshold(service)` → 전송; 그 외 `ThreadLocalRandom < normalRate`(기본 1.0, ADR-0011 C-330)이고 그 벽시계 초의 정상 프로파일이 `normal-max-per-second`(기본 50, 0 = 상한 없음) 미만이면 → 전송(초 번호와 개수를 `AtomicLong` 하나에 담은 CAS, 락 없음, 앱 스레드에서 끝 시점에만. 에러·느림·강제(`JDBC_ISSUE`, 20.1)는 상한을 거치지 않고 세지도 않는다. 상한 때문에 프로파일 없이 끝난 정상 트랜잭션은 `argos_agent_profiles_capped_total`(레이블 없는 시리즈 1개, `LongAdder` 증가 1회, 할당 없음)과 자가 진단 `counters`에 센다(C-330 (6), 상한에 걸렸어도 `JDBC_ISSUE`로 보낸 것은 제외). 원격 throttle·오버헤드 1/2가 만든 파생 샘플러는 같은 카운터를 공유하고, 원격 설정으로 기본 샘플러가 바뀌면 그 초부터 새로 센다). 전송이면 `profileCaptured=true`, `ProfileRecord(steps, stacks)` → `ProfileQueue.offer`(실패 시 `profileCaptured`는 true로 남기고 `profile_dropped_total`, 서버가 D-07 "유실"로 표시).
4. 통계는 step 종료 시점에 이미 `StatsAggregator`에 반영됨(샘플링과 무관, D-12).
5. `ActiveRegistry.remove(ctx)`, ThreadLocal·요청 속성 정리.

### 9.3 전수 통계 집계기 (F-A22, D-12)

| 항목 | 설계 |
|---|---|
| 창 | 10초(`stats.window-seconds`), 벽시계 기준 정렬(`ts = floor(epoch/10)*10`) |
| SQL 창 | `ConcurrentHashMap<Long key=(sqlId*31+dbId), long[6]{count, errors, sumNanos, maxNanos, rows, kindBits}>` — CAS 없이 `AtomicLongArray` 대신 striped: 키별 `long[]`에 `synchronized`는 Advice 경로가 아니므로 허용(stat 기록은 Advice가 아니라 core `TracerImpl.recordSqlStat`에서 호출되지만 앱 스레드다 → 락 경합 회피를 위해 `LongAdder` 5개 묶음 사용). 상한 `stats.max-keys`(5,000). 초과 키는 `<overflow>` 키(sqlId=0)에 합산 + `stats_overflow_total` |
| EXT 창 | 키 `hostId`, 값 `{count, errors, sumNanos, maxNanos, timeouts, connectFails}` |
| 플러시 | `argos-metrics` 스레드가 창 경계 +1초에 스냅샷·교체(새 맵) → `StatsBatch{window_ts, kind, sql[], ext[]}` → `StatsQueue` |
| kind 분리 | HTTP/BATCH 트랜잭션의 통계는 키에 kind를 포함해 서버가 분리 집계(D-20) |
| 메모리 | 5,000키 × 2창 × ~120B ≈ 1.2MB |

### 9.4 SQL 정규화기 (D-22, SEC-35)

| 항목 | 규칙 |
|---|---|
| 입력 | 원문 ≤ `sql.max-length`(65,536자, 초과는 절단 + `truncated` 플래그), 1ms 시간 예산(문자 수 상한으로 보장, 정규식 미사용) |
| 토크나이저 상태 | DEFAULT, SQUOTE(`'…'`, `''` 이스케이프, `\'`는 `sql.backslash-escape`(기본 true, MySQL)일 때), DQUOTE 식별자(`"…"`, 보존), BACKTICK 식별자(보존), BRACKET 식별자 `[…]`(보존), LINE_COMMENT(`--`, `#`(MySQL)), BLOCK_COMMENT(`/* */`, Oracle 힌트 `/*+ */`도 제거. `sql.keep-hints=false`), DOLLAR_QUOTE(PostgreSQL `$tag$…$tag$`), NUMBER |
| 방언(C-183) | JDBC 대상 벤더(`JdbcUrlParser`)로 `core.sql.SqlDialect`를 정하고 DB 기본 세션 설정을 가정한다. `Tracer.sqlId(raw, dbId)`가 대상 방언으로 정규화한다. MYSQL(MySQL·MariaDB): `"…"`는 문자열, `#`는 주석, `--`는 뒤가 ASCII 공백·제어 문자일 때만 주석. UNKNOWN(대상 모름): MySQL식으로 읽되 `--`는 항상 주석이고, 문자열 안 홀수 백슬래시 뒤 따옴표, 공백 조건 밖이면서 따옴표·`$`·`/*`를 품은 `#`·`--` 주석은 `<unparsed>`. POSTGRESQL: `"…"` 식별자, `#` 연산자, `$1` 마커 보존은 이 방언만, 문자열 안 따옴표 앞 백슬래시가 홀수 개면 `<unparsed>`(`standard_conforming_strings=off` 대비 안 B). ORACLE(Oracle·Tibero)·SQLSERVER·ANSI(H2·DB2·Altibase)·CUBRID: `"…"` 식별자, 백슬래시는 일반 문자. SQL Server `[…]`는 무엇을 담든 식별자, `$<숫자>`는 money 상수로 `?`(UNKNOWN은 소수부가 있을 때만). SQL Server·CUBRID에서 내용이 식별자 꼴(영문자·`_`로 시작, 이후 영숫자·`_`·`$`·`#`, 128자 이하)이 아닌 `"…"`는 리터럴로 보고 `?`(`QUOTED_IDENTIFIER OFF`·`ansi_quotes=no` 대비. 식별자 꼴 한 단어가 남을 수 있는 잔여 위험은 `docs/agent-config.md` Known limitations). UNKNOWN·ANSI·CUBRID fail-safe: SQL Server식 `[…]`의 `]`를 가로지르는 리터럴·주석, 백틱 안 따옴표·달러 인용 시작·숫자 앞 `$`는 `<unparsed>`. 같은 벤더의 같은 문장은 항상 같은 텍스트다(D-22) |
| 치환 | 문자열 리터럴 → `?`; 숫자 리터럴(정수·소수·지수·16진 `0x…`, 앞 부호는 직전 토큰이 연산자·`(`·`,`일 때만 포함) → `?`; `N'…'`·`E'…'`·`X'…'` 접두 리터럴 → `?`; 바인드 마커 `?`, `:name`, `:1`, `$1`, `@p1`, `@name`은 보존; `IN (` 뒤 요소가 모두 `?`이면 `IN (?)`로 축약(VALUES 다중 행 `(?,?),(?,?)` → `(?,?)`); 주석 제거; 공백·개행·탭 연속 → 공백 1개; 식별자 안 숫자(`col1`, `t_2024`) 보존; 대소문자 보존; `{call proc(?)}`·PL/SQL `BEGIN … END;` 블록은 내부 리터럴만 치환 |
| 출력 | `normalized`, `sqlId = Xxh3.hash64(normalized)`, `norm_version = 1`. 캐시 raw→(sqlId, normalized) LRU 10,000(식별자 동일성 키 + 해시) |
| 실패 안전 | 예외·상한 초과·미지원 상태 → `sqlId = dict(SQL, "<unparsed>")`, 원문 미전송, `sql_unparsed_total` |
| 사전 전송 | 새 sqlId는 `DictionaryCache`가 `(SQL, sqlId, normalized, norm_version)`를 세션 스트림으로 선전송(11 문서 `DictionaryEntry`) |
| 테스트 | 50케이스(단순 SELECT, IN 리스트, 다중 VALUES, 바인드 마커 5종, `''`·`\'`·`N'…'`, 주석·힌트, 한글 리터럴, 16진·지수, 달러 쿼팅, MERGE·CTE·배열 리터럴, `{call}`, PL/SQL 블록, 식별자 숫자, MyBatis 공백 변형 동일 id, 64KB 절단, 실패 주입) 전부 리터럴 0건 |

### 9.5 tx_id·trace_id (D-11, DSN-02-09)

`TxIdGenerator`: `((nowMs - EPOCH_2026_01_01) << 23) | (nodeId << 11) | seq`. `nodeId` = `ServerHello.instance_id mod 4096`(Hello 전에는 `SecureRandom` 12비트, 접속 후 교체). `seq`는 같은 ms 안 0~2047, 초과 시 다음 ms까지 스핀(`Thread.onSpinWait` 없음, `LockSupport.parkNanos(1000)`). 시계 역행은 마지막 ms를 유지. `TraceIds.newTraceId()`: 상위 32비트 Unix 초 + 96비트 `SplittableRandom`(스레드별). `newSpanId()`: 64비트 랜덤(0 제외).

## 10. 큐·배치·전송

### 10.1 큐 (A-12)

| 큐 | 타입 | 상한 | 드롭 정책 |
|---|---|---|---|
| TransactionQueue | MPSC 배열 큐(JCTools `MpscArrayQueue`, `atomic` 패키지 변형 — Unsafe 미사용) | `buffer.transaction.capacity`(20,000) **그리고** 오래된 항목 `buffer.max-age-seconds`(120) 초과 시 송신 전 폐기 **그리고** 전체 `buffer.max-bytes`(32MB, 추정 바이트 카운터) | 가득 차면 `poll()`로 가장 오래된 것 1개 버리고 `offer` 재시도 1회. 드롭은 `argos_agent_dropped_total{queue="transaction"}` |
| ProfileQueue | MPSC | `buffer.profile.max-bytes`(16MB) | 동일 |
| StatsQueue | MPSC | 60창(10분) | 동일 |
| MetricQueue | MPSC | 120 스냅샷(10분) | 동일 |
| ActiveQueue | 단일 슬롯(최신만) | 1 | 덮어쓰기 |
| LogRing(C-280) | MPSC 배열 링(앱 스레드 → `argos-metrics`) | 2,048줄 | 가득 차면 새 줄 드롭, `argos_agent_dropped_total{queue="log"}` |
| LogQueue(C-280) | MPSC(`LogBatch`) | 배치 60개, 추정 8 MiB | 가장 오래된 배치 드롭, 배치의 줄 수만큼 `queue="log"` |

앱 스레드는 `offer`만 하고 절대 대기하지 않는다(N-05).

### 10.2 송신 (DSN-02-11)

| 항목 | 설계 |
|---|---|
| 스레드 | `argos-sender` 1개. 루프: 100ms(`sender.flush-interval-ms`) 또는 500건(`sender.batch-size`) 도달 시 `BatchAssembler`가 큐별 배치(proto) 생성 |
| RPC | 배치 단위 unary: `SendTransactions`, `SendProfiles`, `SendStats`, `SendMetrics`, `SendActiveSnapshot`(11 문서). deadline 5초(`server.deadline-ms`). in-flight ≤ `sender.max-in-flight`(4, 세마포어). 상한 도달 시 배치는 큐에 남긴다(큐 드롭 정책이 적용) |
| 멱등 | `seq`: 배치 종류별 `AtomicLong`, 1부터 단조 증가(프로세스 수명, 세션 재수립과 무관). 모든 `BatchHeader`에 `agent_epoch`(프로세스마다 `SecureRandom` u64). 일시 실패(`UNAVAILABLE`·`DEADLINE_EXCEEDED` 등)는 같은 배치·같은 seq로 최대 3회(200ms → 1s → 3s) 재전송하고 그 뒤 드롭 + 카운터(11 §6·§16, C-105). 서버는 `(instance_id, agent_epoch, 종류, seq)` 창으로 중복 제거(11 §6, 12 문서) |
| 압축 | gRPC `gzip`(`sender.compression`). 배치 직렬화 후 4MB 초과 시 반으로 분할 |
| 재접속 | (세션 스트림이 뜻밖에 끊긴 경우는 20.3의 빠른 스케줄, C-320) `Backoff` 1s→2s→…→30s + 지터. 접속 전·끊김 중에도 큐는 쌓이고 정책대로 드롭. 세션 끊김 시 in-flight 배치는 실패 처리. `UNAUTHENTICATED`·Hello `TOKEN_*` 거부·`SessionClose{TOKEN_REVOKED_CLOSE}`는 `retry_after_s`와 무관하게 5분 고정(지터 없음, WARN 시간당 1회, C-102·C-140 (1)). `SessionClose{REPLACED}`를 받으면 재접속하지 않고 중복 기동 WARN 1회 후 재시작까지 전송을 멈춘다(C-140 (2), 12 §16) |
| 종료 훅 | `Runtime.addShutdownHook(ArgosThread)`: `AgentBye`(deadline 1초) → 큐에 남은 배치를 최대 1초 동안 **훅 스레드에서** 직접 전송(블로킹 호출 없이 deadline으로) → `channel.shutdownNow()`. 앱 훅과 동시 실행되므로 앱 객체에 접근하지 않는다 |

### 10.3 gRPC·Netty 고정 설정 (F-A35, N-26)

| 항목 | 값 |
|---|---|
| 채널 | `NettyChannelBuilder.forTarget(server.address)`, `channelType(NioSocketChannel)`, `eventLoopGroup(new NioEventLoopGroup(1, ArgosThread.factory("argos-io")))`, `executor(directExecutor)`, `maxInboundMessageSize(4MB)`, `keepAliveTime(60s)`, `keepAliveWithoutCalls(true)`, `idleTimeout(Long.MAX)` |
| TLS | `GrpcSslContexts.forClient().sslProvider(SslProvider.JDK)`; `server.tls.ca-file`가 있으면 `trustManager(file)`, 없으면 JDK 기본 신뢰 저장소. 호스트명 검증은 gRPC 기본(HTTPS 엔드포인트 식별) 유지. `insecure-skip-verify: true`면 `InsecureTrustManagerFactory` + 접속마다 WARN(SEC-08). `server.tls: false`면 `usePlaintext()` + 접속마다 WARN(skip-verify와 같이 매 접속, C-102); 서버가 `allow-plaintext`가 아니면 Hello가 거부된다. Java 8은 8u252+(ALPN) 필수, 미달이면 기동 시 ERROR 1줄 + 전송 비활성(계측은 유지) |
| Netty 시스템 프로퍼티(클래스 로딩 전 설정) | `noUnsafe=true`, `allocator.type=unpooled`, `noPreferDirect=true`, `maxDirectMemory=8388608`, `tryReflectionSetAccessible=false`, `eventLoopThreads=1`, `allocator.numDirectArenas=0`. **셰이딩이 프로퍼티 문자열을 relocate하므로 실제 키는 `io.argos.agent.shaded.io.netty.noUnsafe` 형태가 될 수 있다** → 19 문서 빌드가 relocate 여부를 확정하고 상수 클래스 `NettyProps`에 반영(P-3 확인) |
| 인증 | `CallCredentials`로 모든 RPC 메타데이터에 `authorization: Bearer <token>` |
| 스레드 총수 | argos-sender, argos-metrics, argos-watch, argos-io(Netty 1), argos-logger, argos-command = 6(힙 덤프가 진행 중일 때만 `argos-artifact` 1개 더, C-282 (3)) |
| 직접 메모리 | ≤ 8MB(unpooled + maxDirectMemory). Unsafe를 끈 Netty에서는 정확히 셀 수 없으므로 상한은 구조로 지킨다: in-flight 4 × ≤ 1 MiB, 인바운드 4 MiB, 세션 대기 4 MiB(실측 최대 375,513 B). `OutOfMemoryError: Direct buffer`가 나면 `moduleError`가 아니라 전송 비활성 + ERROR 1줄. 자기 진단 `direct_memory_bytes`는 JVM 전체 풀 값이다(C-145 (1)) |

### 10.4 세션·시계·사전 (11 문서 참조)

`SessionClient`(argos-io 루프 위 비동기 스트림): `AgentHello{agent_version, protocol_version, jvm, os, host, pid, app.name, app.env, app.version, instance_name, config_hash, remote_config_allow[], capture_modes, virtual_threads, cgroup, sent_at}` → `ServerHello{accepted, reason, app_id, instance_id, clock_offset_ms, config_push[], min_agent_version}`. 거부 사유(버전·토큰·미등록·상한)는 ERROR 1줄 + `retry_after_s` 뒤 재시도(0이면 전송 중지; 미등록은 서버가 300초, 상한은 60초를 준다). `TOKEN_*`는 5분 고정, `REPLACED`는 재접속 안 함(10.2, C-140). 수락되면 Hello에 없는 커넥터와 Hello를 쓴 뒤 바뀐 필드를 담은 `InstanceUpdate`를 최대 1개 곧바로 보낸다(11 §4.2, 서버는 멱등 처리, C-146 (1)). heartbeat 30초마다 `sent_at/received_at`으로 NTP식 오프셋 측정 → 이동 중앙값(5개) → `ClockSync.offsetMs`(에이전트는 자기 시계로 ts를 찍고 서버가 보정·표시, D-02). `DictionaryCache`: kind별 LRU(서비스 10,000 / SQL 10,000 / 클래스·메서드 20,000 / 호스트 1,000 / 스레드 1,000 / 프레임 50,000), 신규 항목은 `DictionaryEntry` 배치로 선전송, 서버 `DictionaryRequest`에 재전송. `InstanceUpdate`: 포트 확정(Tomcat `AbstractEndpoint.start`), 가상 스레드 감지, 버전 변경, 모듈 상태 변화.

## 11. 메트릭 수집기 (F-A09~F-A11, D-16, D-25)

`argos-metrics` 스레드, 5초 격자. 각 메트릭은 `MetricRegistry`에 (이름, 라벨, 종류 gauge/counter, 단위)로 등록되고 11 문서 `MetricBatch`로 전송. 인스턴스당 시리즈 상한 500(`metrics.max-series`) 초과는 드롭 + `argos_agent_metric_series_dropped_total`.

counter `delta`(C-15, 13 §4.6): 직전 샘플 대비 증가분, 값이 줄면(리셋) 현재값. 첫 샘플(만료 뒤 돌아온 시리즈 포함)은 카운터의 기원에 따라 다르다(ADR-0010 C-277 (2)). JVM·에이전트 카운터(GC 횟수·시간, 클래스 언로드, `jdbc_pool_wait_*`, `argos_agent_*_total`)는 프로세스와 함께 0에서 시작하므로 첫 delta = 값. JVM보다 먼저 세기 시작한 **기준점 카운터**(`system_network_receive_bytes_total`·`system_network_transmit_bytes_total`(`/proc/net/dev`, 인터페이스가 올라온 뒤 = 보통 호스트 부팅 이후), `container_cpu_throttled_seconds_total`(cgroup 생성 이후))는 첫 샘플이 기준점만 잡고 delta 0, 다음부터 같은 규칙. 목록은 `MetricRegistry` 클래스 주석과 `MetricNamesSnapshotTest`가 고정한다. 서버·저장 형식은 그대로다.

| 그룹 | 메트릭(OpenMetrics) | 소스 |
|---|---|---|
| JVM 메모리 | `jvm_memory_used_bytes{area="heap|nonheap"}`, `jvm_memory_max_bytes{area}`, `jvm_memory_pool_used_bytes{pool}`, `jvm_memory_pool_max_bytes{pool}`, `jvm_buffer_memory_used_bytes{buffer="direct|mapped"}` | `MemoryMXBean`, `MemoryPoolMXBean`, `BufferPoolMXBean` |
| GC | `jvm_gc_collection_count_total{gc,gc_type}`, `jvm_gc_collection_seconds_total{gc,gc_type}`, `jvm_gc_pause_seconds_total{gc}`(pause 계열만) | `GarbageCollectorMXBean` + `GcNameMapper`(아래 표) |
| 스레드·클래스 | `jvm_threads_live`, `jvm_threads_daemon`, `jvm_threads_peak`, `jvm_classes_loaded`, `jvm_classes_unloaded_total`. `jvm_threads_virtual_started_total`은 원천 MXBean이 없어 Phase 1에서 뺐다(C-229 (3)) | `ThreadMXBean`, `ClassLoadingMXBean` |
| CPU·FD | `process_cpu_usage_ratio`, `system_cpu_usage_ratio`, `process_open_fds`, `process_max_fds`, `jvm_uptime_seconds` | `OperatingSystemMXBean`(com.sun), `UnixOperatingSystemMXBean` |
| Tomcat | `tomcat_threads_busy{connector}`, `tomcat_threads_current{connector}`, `tomcat_threads_max{connector}`, `tomcat_connections_current{connector}`, `tomcat_connections_max{connector}` | `TomcatRegistry` |
| 구간 최대(C-279 (7)) | `argos_http_inflight_max`: 5초 주기 안에서 동시에 처리 중이던 HTTP 트랜잭션 수의 최댓값(`TracerImpl`이 HTTP 트랜잭션 begin에 더하고 단 한 번의 끝에 뺀다, `PeakGauge`. 첫 HTTP 트랜잭션 전에는 보내지 않는다). `jdbc_pool_active_max{pool}`: 풀별 사용 중 커넥션 수의 주기 최댓값. 사용 중 수는 획득 때만 늘어나므로 트랜잭션 안의 DBC 획득(`Tracer.poolAcquired`, 등록 풀 또는 그 데이터 소스)마다 풀 getter로 읽은 값과 수집기 표본 중 최대(트랜잭션 밖 획득은 표본으로만 보인다) | `PeakGauge`, `PoolRegistry.noteAcquired`·`drainActivePeaks` |
| 앱 Micrometer(C-279 A (4)) | `Counter`·`FunctionCounter` → `app_<name>_total`, `Gauge` → `app_<name>`, `TimeGauge` → `app_<name>_seconds`, `Timer` → `app_<name>_seconds_count`·`_sum`(counter)·`_max`(gauge), `FunctionTimer` → `_seconds_count`·`_sum`, `DistributionSummary` → `app_<name>_count`·`_sum`·`_max`. 이름은 snake case + 단어인 기본 단위, 태그는 라벨(값 64자). 태그 키에 `user`·`email`·`session`·`token`·`password`·`secret`·`cookie`·`phone`이 있거나 단어 `ip`면 그 태그를 버림. `jvm.`·`process.`·`system.`·`tomcat.`·`hikaricp.`·`jdbc.`·`http.server.`·`disk.` 계열, 에이전트가 step·통계로 이미 재는 클라이언트 계열(`kafka.`·`spring.kafka.`·`lettuce.`·`spring.data.redis.`·`jedis.`·`rabbitmq.`·`mongodb.driver.`), executor 미터(`executor.`), 로그 이벤트 카운터(`logback.`·`log4j2.`, 에러 수는 로그 기능이 셈, C-279 (9)), long task timer·기타 타입, no-op 미터, step 레지스트리 미터(누적 아님)는 제외. composite 레지스트리는 읽지 않고(자식이 등록됨) 같은 시리즈는 한 번. `metrics.micrometer.max-series` 200(에이전트 시리즈 뒤, 전체 500 안), 초과는 `argos_agent_registry_overflow_total{registry="micrometer"}`, 실패한 메서드는 `argos_agent_registry_getter_errors_total{registry="micrometer"}`. `metrics.micrometer.enabled`(원격 가능)가 false면 보내지 않음 | `MicrometerRegistry`(앱 레지스트리, getter만) |
| 풀 | `jdbc_pool_active{pool}`, `jdbc_pool_idle{pool}`, `jdbc_pool_waiting{pool}`, `jdbc_pool_max{pool}`, `jdbc_pool_wait_count_total{pool}`, `jdbc_pool_wait_seconds_total{pool}`(DBC step의 커넥션 대기 건수·시간, C-229 (3)) | `PoolRegistry`, DBC step(`PoolWaitCounters`) |
| 시스템(Linux) | `system_cpu_usage_ratio`(cgroup 한도 분모), `system_memory_used_bytes`(컨테이너는 작업 집합: v2 `memory.current` − `memory.stat` `inactive_file`, v1 `memory.usage_in_bytes` − `total_inactive_file`. 페이지 캐시로 한도 가까이 보이는 것을 막는다, C-229 (8)), `system_memory_total_bytes`(한도), `system_disk_used_bytes{mount}`, `system_disk_total_bytes{mount}`, `system_network_receive_bytes_total{iface}`, `system_network_transmit_bytes_total{iface}`, `container_cpu_limit_cores`, `container_memory_limit_bytes`, `container_cpu_throttled_seconds_total` | `/proc/stat`, `/proc/meminfo`, `/proc/diskstats`, `/proc/net/dev`; cgroup v2 `/sys/fs/cgroup/cpu.max`·`cpu.stat`·`memory.max`·`memory.current`·`memory.stat`, v1 `cpu/cpu.cfs_quota_us`·`cpu.cfs_period_us`·`cpuacct.usage`·`memory/memory.limit_in_bytes`·`memory.usage_in_bytes`·`memory.stat`. 한도 없으면 호스트 값. 인스턴스 메타 `cgroup=v1|v2|none`. Windows는 1.x |
| 에이전트 자기 | `argos_agent_dropped_total{queue}`, `argos_agent_ignored_total{reason}`, `argos_agent_orphan_steps_total{type}`, `argos_agent_module_errors_total{module}`, `argos_agent_transform_errors_total{reason="error|circularity"}`, `argos_agent_cpu_seconds_total`(ArgosThread 합), `argos_agent_heap_bytes_estimated`, `argos_agent_queue_bytes_estimated{queue}`(큐별 추정 바이트), `argos_agent_dictionary_bytes_estimated`(사전 문자열 추정 바이트), `argos_agent_queue_size{queue}`, `argos_agent_stack_capture_seconds_total`, `argos_agent_sql_unparsed_total`, `argos_agent_dictionary_overflow_total{kind}`, `argos_agent_clock_offset_ms`, `argos_agent_metric_series_dropped_total`, `argos_agent_registry_overflow_total{registry="pool|tomcat"}`, `argos_agent_registry_getter_errors_total{registry}`, `argos_agent_stats_overflow_total{kind="sql|ext"}`(상한 밖 키의 실행 수, 실행당 1), `argos_agent_stats_windows_dropped_total`, `argos_agent_sql_outside_tx_total`, `argos_agent_scope_chain_cut_total`(한 스레드에서 끝나지 않은 activate 64개에서 체인 절단)·`argos_agent_transactions_leaked_total`·`argos_agent_transactions_unanchored_total`·`argos_agent_service_dictionary_overflow_total`·`argos_agent_profile_dropped_total`(C-122), `argos_agent_profiles_capped_total`(초당 상한이 프로파일 없이 남긴 정상 트랜잭션 수, ADR-0011 C-330 (6)), `argos_agent_user_id_skipped_total{reason="no_salt|mdc_absent"}`(C-237 (4)), 전송 자기 카운터(`argos_agent_batches_sent_total{kind}`·`argos_agent_batch_retries_total{kind}`·`argos_agent_batches_dropped_total{kind}`·`argos_agent_server_dropped_items_total{kind}`·`argos_agent_session_established_total`·`argos_agent_session_rejected_total`·`argos_agent_session_messages_dropped_total`·`argos_agent_dictionary_entries_sent_total`·`argos_agent_transport_up`), 로그 자기 카운터(`argos_agent_log_dropped_total`·`argos_agent_library_log_suppressed_total`)(C-229 (3)), GC 이벤트 상한 밖 수 `argos_agent_gc_events_dropped_total`(C-282 (1), §11.2). 자기 카운터는 이 `MetricBatch`로만 보낸다(11 §4.4, C-229 (5)) | 내부 카운터 |

GC 이름 매핑(`GcNameMapper`)

| MXBean 이름 | `gc` | `gc_type` | pause 집계 |
|---|---|---|---|
| `G1 Young Generation` / `G1 Old Generation` / `G1 Concurrent GC` | g1 | young / old / concurrent | young·old |
| `PS Scavenge` / `PS MarkSweep` | parallel | young / old | 둘 다 |
| `Copy` / `MarkSweepCompact` | serial | young / old | 둘 다 |
| `ParNew` / `ConcurrentMarkSweep` | cms | young / old | young만 |
| `ZGC Pauses` / `ZGC Cycles` / `ZGC Major|Minor Pauses` / `ZGC Major|Minor Cycles` | zgc | pause / cycle | Pauses만 |
| `Shenandoah Pauses` / `Shenandoah Cycles` | shenandoah | pause / cycle | Pauses만 |
| 그 외 | 원문 | unknown | 제외, WARN 1회 |


### 11.2 GC 이벤트 (F-A38, ADR-0010 C-282 (1))

`GcEvents`: 첫 수집(`argos-metrics`, premain 아님)에 `metrics.gc-events.enabled`면 `NotificationEmitter`인 모든 `GarbageCollectorMXBean`(≤ 16)에 리스너를 단다(플랫폼 `MBeanServer`는 건드리지 않는다). 알림은 JVM의 알림 스레드(HotSpot Service/Notification Thread, 앱 스레드 아님)에서 `GarbageCollectionNotificationInfo.from()`으로 읽어 `GcEvent` 하나로 바꾸고 락 없는 상한 큐(512, 넘치면 버리고 셈)에 넣기만 한다. 막지 않고 예외를 던지지 않는다.

| 필드 | 출처 |
|---|---|
| `start_ms` | `RuntimeMXBean.getStartTime()` + `GcInfo.getStartTime()` |
| `duration_ms` | `GcInfo.getDuration()`(pause 빈은 정지, cycle 빈은 사이클 전체) |
| `collector`·`gc`·`gc_type`·`pause` | 빈 이름과 위 `GcNameMapper` 표(D-25, 메트릭과 같은 라벨) |
| `action`·`cause`·`major` | `getGcAction()`·`getGcCause()`, `major` = action에 major가 있거나 `gc_type=old` |
| `heap_before_bytes`·`heap_after_bytes` | `MemoryType.HEAP` 풀의 used 합 |
| `pools` | GC 전 used가 큰 힙 풀 4개(이름·전·후) |
| `gc_id` | `GcInfo.getId()` |

수집(5초)마다 큐를 비우고 `GcEventSelector`가 인스턴스당 분(격자 분)당 120개 상한을 적용한다: major와 1초 이상 정지는 분의 남은 몫 전부를 쓸 수 있고(긴 것부터), 나머지는 남은 몫 ÷ 그 분의 남은 수집 횟수만큼 긴 것부터. 보내지 못한 것은 `argos_agent_gc_events_dropped_total`(카운터, `dropped_total`과 별도라 인스턴스 WARN을 만들지 않음, GC 메트릭은 그대로 완전). 이벤트는 그 주기의 `MetricBatch.gc_events`로 나가며 샘플 없이 이벤트만 있는 배치도 보낸다. 알림을 쓸 수 없는 JVM(`com.sun.management` 알림 클래스나 `NotificationEmitter` 없음)은 INFO 1줄 후 꺼진다. 원격으로 끄면 알림을 바로 무시하고 큐를 비운다. GC 로그 파일은 읽지 않는다.

`ActiveSnapshotter`(5초): `ActiveRegistry`의 진행 중 트랜잭션 → `ActiveTransactionSnapshot{tx_id, service_id, kind, elapsed_ms, state(11 `ActiveState`: IN_METHOD|IN_SQL|IN_DBC_WAIT|IN_HTTP|IN_ASYNC|IN_FETCH), state_name_id, thread_name_id, user_id, remote_ip, start_ts}` (11 문서, C-229 (3)). 현재 단계 세부(`step_elapsed_ms`·`step_target_id`·`step_rows`·`step_detail`·`sql_count`)는 20.2(C-319). 1초 요약(ADR-0011 C-329 (5)): 같은 `argos-metrics` 틱에서 `active.summary-interval-ms`(기본 1,000, 0 = 끔, 1,000~5,000, 원격 가능) 격자마다 `summary_only=true` 메시지를 만든다. 항목·문자열 없이 `total_active`(전부)와 경과 ms 내림차순 ≤ 500(`elapsed_ms`, 같은 고정 크기 힙)만 담고, 전체 스냅샷이 나가는 틱에는 만들지 않는다. 현재 세션의 `ServerHello.features`에 `active_summary`가 있을 때만 만들고(세션 손실 시 기능 비트를 지워 다음 hello까지 끈다), 보낼 때도 다시 확인하며 재전송하지 않는다(이전 서버는 요약을 항목 없는 전체 스냅샷으로 읽는다). `active` 큐는 단일 슬롯이라 요약은 아직 안 보낸 전체 스냅샷을 밀어내지 않는다(`LatestSlot.offerUnless`). 비용은 레지스트리 순회 + 힙 정렬 + uint32 ≤ 500개(약 1KB)이고 앱 스레드에는 아무것도 더하지 않는다.

## 12. 원격 명령·동적 설정 (F-A12, F-A13, SEC-20~25)

### 12.1 명령

`CommandDispatcher`(`argos-command` 스레드, 세션 스트림 `Command{id(UUID), type, args, ttl_ms, issued_at}` 수신). 권한은 서버가 강제하고 에이전트는 종류·쿨다운·크기만 통제한다. `issued_at + ttl`(기본 60초)이 지난 명령은 실행하지 않고 `CommandResult{status=EXPIRED}`.

| 종류 | 동작 | 상한·쿨다운 |
|---|---|---|
| THREAD_DUMP | 모든 JDK: 플랫폼 스레드는 `ThreadMXBean.getThreadInfo(ids, lockedMonitors, lockedSynchronizers)`(이름·상태·락·스택 ≤64, 데드락 순환 포함). JDK 21+: 가상 스레드를 더하려고 `com.sun.management.HotSpotDiagnosticMXBean.dumpThreads(path, JSON)`(리플렉션)로 `log.dir/td-<id>.json`에 쓴 뒤 읽고 즉시 삭제. 결과(JSON)의 `virtual_threads_source`는 `dumpThreads`(JDK 21·25에서 확인) / `unavailable`(JDK 8·11·17, 가상 스레드 출처 없음) / `failed`(JDK 덤프를 쓰거나 읽지 못함, 플랫폼 스레드는 보고)(U-2 결과, C-235 (10)). 결과에 진행 중 트랜잭션의 `tx_id↔thread` 매핑 첨부 | 1MB 초과 시 절단 + `truncated`. 인스턴스당 동시 1건, 쿨다운 5초(`commands.thread-dump.cooldown-seconds`) |
| THREAD_STACK | `ActiveRegistry.find(tx_id)` → `WeakReference<Thread>` → `getStackTrace()`(가상 스레드도 동일) | 깊이 64, 쿨다운 1초 |
| SELF_DIAG | JSON: 버전·커밋·프로토콜, 업타임, 설정 해시·유효 설정(출처 포함, 토큰 마스킹), `remote-config.allow`, 캡처 모드, 모듈 상태·에러 카운터, 변환 클래스 수, 큐 길이·드롭, 사전 크기·오버플로, 에이전트 CPU(ArgosThread 합)·추정 힙, 스레드 목록(6), 느린 스택 캡처 비용, 시계 오프셋, 가상 스레드·cgroup 여부 | 256KB |
| RELOAD_CONFIG | yml 재로딩 → 로컬 키 전부 적용(로컬은 하드 캡 대상 아님) → `ConfigApplyResult` | 분당 1회 |
| HEAP_HISTOGRAM(C-279 (5)) | 플랫폼 MBean 서버의 `com.sun.management:type=DiagnosticCommand` `gcClassHistogram`(= `jcmd GC.class_histogram`, 전체 GC 선행, 살아 있는 객체만) 출력을 파싱해 바이트 상위 100 클래스(순위·객체 수·바이트·이름·JDK 9+ 모듈)와 합계를 JSON으로. 플랫폼 MBean 서버는 이 명령이 처음 만든다(기동 때는 만들지 않음). MBean·연산이 없으면(HotSpot 아님) `REJECTED` `unsupported: ...` | 1MB, 쿨다운 600초(서버도 10분) |
| GC_RUN(C-279 (5)) | `MemoryMXBean.gc()` 1회. 전후 힙 사용량·해제량·소요·GC 횟수 증가를 JSON으로. `-XX:+DisableExplicitGC`(HotSpotDiagnosticMXBean `getVMOption`)면 `REJECTED` `unsupported: ...` | 쿨다운 600초(서버도 10분) |
| LOADED_CLASSES(C-279 (5)) | `Instrumentation.getAllLoadedClasses()`의 이름만(로드·초기화·검사 없음, 배열 클래스 제외). 인자 `prefix`(패키지 접두, `[A-Za-z0-9_$.]` ≤ 256자)로 거르고 정렬해 ≤ 5,000개 + 전체 수·일치 수. Instrumentation이 없으면 `REJECTED` `unsupported: ...` | 이름 5,000(초과는 `truncated`), 쿨다운 5초 |
| HEAP_DUMP(C-282 (3), SEC-94) | `diagnostics.heap-dump.enabled`(로컬 전용, 기본 false, `diagnostics.heap-dump.*`는 원격 불변 접두)가 아니면 `REJECTED disabled: …`. HotSpot(`HotSpotDiagnosticMXBean`, J9 제외) 아니면 `unsupported`, 실행 중이면 `busy`, `diagnostics.heap-dump.dir`(기본 `<java.io.tmpdir>/argos-heapdumps`, POSIX 0700) 여유 공간 < 사용 힙 × 1.5면 `insufficient_space`. 통과하면 곧바로 `OK {"state":"dumping",…}`로 답하고 **`argos-artifact` 스레드**(덤프 동안만 있는 7번째 에이전트 스레드)가 `dumpHeap(argos-heap-<id>.hprof, live=true)` → 0600 → `ArtifactStreamer`(gzip BEST_SPEED, `ArtifactData` ≤ 1 MiB, `max-rate` 8 MiB/s 페이싱, `isReady` 흐름 제어, 60초 넘게 준비 안 되면 중단, SHA-256) → `UploadArtifact` 트레일러 → 확인 응답(2분) → 로컬 파일 삭제(`keep-local` 제외). 압축본이 `max-bytes`(2 GiB)를 넘으면 그 앞에서 멈추고 `TOO_LARGE`+경로(파일 유지), 덤프·읽기 실패는 `FAILED`+사유(파일 삭제). 로그는 크기·ms·gRPC 상태 이름만 | 쿨다운 1,800초(서버도 30분), 압축본 2 GiB |
| ENV_DUMP | `System.getenv()`, `System.getProperties()`, `RuntimeMXBean.getInputArguments()` → `EnvMasker`: 키 정규식 `(?i)(pass|pwd|secret|token|key|credential|auth|cert|private|session|cookie|salt|argos)` 또는 값 정규식(JWT `^[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.`, `AKIA[0-9A-Z]{16}`, 32자 이상 base64/hex 연속) → `****(len=N)`. 사용자 추가 `commands.env-dump.mask-patterns`. **끄는 설정 없음** | 256KB |
| ACTIVE_PROFILE(JENNIFER P0, C-319) | 실행 중 트랜잭션의 `StepBuffer` 근사 사본(20.2, 11 §8.2). 끝났으면 `FAILED not_active` | step 1,000개, 쿨다운 1초 |
| 공통 | 모든 결과는 `CommandResult{id, status, started_at, duration_ms, payload(bytes), truncated}`. 실행 중 예외는 `status=FAILED` + 메시지(스택 없음). 핸들러가 이 JVM에서 실행할 수 없다고 판단하면(`CommandRejectedException`) `status=REJECTED` + `unsupported: <사유>`이고 그 종류의 쿨다운은 시작하지 않는다(C-279 (5)). 진단 명령 핸들러도 `core.command`의 ST-91-1(스크립트·프로세스·동적 클래스 로딩 없음, 상수 이름만)을 지킨다 |

### 12.2 동적 설정 (DSN-02-17)

`ConfigPush{change_id, entries[{key, value}], issued_by}` → `RemoteConfigGate`:

1. 키가 `remote-config.allow` 글롭에 매칭되지 않으면 거부(`reason=not_allowed`). 기본 allow는 15장 `remote-config.allow` 기본값 목록이다(06 SEC-23의 5패턴 `sampling.*`·`instrumentation.disabled`·`instrumentation.ignore-paths`·`log.level`·`enabled`를 포함, C-92·C-242 (3)). 운영자는 로컬 `remote-config.allow`로 좁히거나 넓힌다.
2. 기본 불허(allow에 명시해야만 가능): `capture.sql-parameters`, `capture.http-headers`, `capture.user-id.*`, `capture.query-string`, `capture.remote-ip`, `capture.request-id-header`(C-124), `instrumentation.custom-methods`, `server.*`, `app.*`, `remote-config.*`, `agent.disabled`.
3. 값 검증 실패 → `reason=invalid`. 실행 중 반영기가 없는 키는 allow 목록에 있어도 `NOT_ALLOWED` `restart_required: read only at agent start`로 거부한다(적용됐다고 보고하지 않는다, C-235 (1)): `instrumentation.exclude-classes`, `instrumentation.service-dictionary-max`, `instrumentation.error-threshold`·`.transform-error-threshold`, `propagation.*`, `buffer.*`·`sender.*`·`sql.*`·`stats.*` 등, 그리고 시작 때 꺼져 설치되지 않은 모듈을 켜는 `instrumentation.disabled` 변경. 실행 중 반영 키와 시작 시만 읽는 키의 목록 원본은 `docs/agent-config.md`("Keys applied while the agent runs"). `instrumentation.app-packages`는 WO-19부터 실행 중 반영한다(이후 끝나는 에러부터, C-237 (6)). 적용 → 새 `AgentConfig`·`CaptureConfig`·`IgnoreRules`를 volatile 교체, `ConfigHash` 재계산.
4. `instrumentation.custom-methods` 변경은 retransform: 매칭 클래스 ≤50/명령, 분당 1회, 초과는 `reason=retransform_limit`.
4a. **프로파일링 세션**(F-A18, C-279 (6)): `instrumentation.profiling.methods`(커스텀 메서드 항목 형식, 접미사 없음, ≤ 50)와 `instrumentation.profiling.ttl-seconds`(60~1,800, 기본 600)는 둘 다 Remote N 키라 로컬 allow가 이름을 줘야 한다(예: `instrumentation.profiling.*`). 게이트·금지 접두(`FORBIDDEN_PATTERN`)·접미사(`INVALID_VALUE`) 검사를 거친 뒤 **오버레이가 아니라** `ProfilingSession`(id = 그 푸시의 `change_id`)이 된다: 설정 해시·유효 설정·서버 보관 값이 바뀌지 않고, `ServerHello.config`·`CONFIG_RELOAD`가 건드리지 않는다(Hello에 실려 오면 `NOT_ALLOWED`). 정책은 커스텀 메서드 + 세션 항목. 시작은 4의 상한을 그대로 받고, 빈 목록(조기 중지)과 TTL 만료는 advice를 지우기만 하므로 상한이 거부하지 않는다(`RetransformLimiter.acquireRevert`, 다음 추가 변경은 1분을 기다림). TTL은 `argos-command` 스레드가 대기 시간으로 재므로(`lock.wait(남은 ms)`) 서버가 꺼져 있어도 끝나고, 끝나면 연결돼 있을 때 `AgentEvent PROFILING_ENDED`(detail `<세션 id> ttl`)를 보낸다. 두 키는 함께 적용되거나 함께 거부된다. 자가 진단 `profiling_active`·`profiling_items`·`profiling_remaining_seconds`·`profiling_sessions_ended`. 앱 재시작은 세션을 끝낸다.
5. `ConfigApplyResult{change_id, applied_keys[], rejected[{key, reason}], effective_hash, retransformed_classes, duration_ms}` 응답 + 로그 INFO(거부는 WARN).

킬 스위치 2단(F-A15): ① `enabled=false`(동적·로컬) → `KillSwitch.ENABLED=false`, 모든 Advice 즉시 return, 메트릭·세션은 유지(복구 가능). ② `-Dargos.agent.disabled=true` → premain이 아무것도 설치하지 않음(현장에서 `-javaagent`를 못 지울 때).

### 12.3 비정상 종료 로그 (F-A38, ADR-0010 C-282 (2))

`CrashLogTask`(`argos-metrics` 틱, 에이전트 시작 60초 뒤 처음 만들어짐): `diagnostics.crash-log.enabled`(실행 중 설정)가 켜져 있으면 시작당 한 번 `CrashLogScanner`가 찾고, 꺼져 있으면 켜질 때까지 기다린다(원격으로 켜면 그때 한 번).

- 위치: `-XX:ErrorFile`의 디렉터리(파일 이름의 `%p`는 pid, `%%`는 `%`, 기본 이름 `hs_err_pid<pid>.log`도), `user.dir`, `java.io.tmpdir`, `diagnostics.crash-log.paths`(로컬 전용, ≤ 16), 디렉터리마다 한 번, 항목 10,000개까지 본다.
- 대상: 일반 파일(`NOFOLLOW_LINKS`, 심볼릭 링크 제외), 최근 7일 수정, 이름의 pid ≠ 현재 pid, 수정 시각 최신순 ≤ 5개. 원본은 읽기만 한다(지우거나 바꾸지 않음).
- `HsErrFilter`(허용 목록): 머리 `#` 줄, SUMMARY의 `Command Line:`·`Host:`·`Time:`, THREAD의 `Current thread`·`Stack: [`·`siginfo:`·`Native frames:`/`Java frames:` 블록, PROCESS의 `Heap:` 블록·`Heap address:`·`VM Arguments:`의 `jvm_args:`·`java_command:`·`java_class_path (initial):`·`Launcher Type:`, SYSTEM의 `OS:` 블록·`uname:`·`libc:`·`CPU:`·`Memory:`·`vm_info:`·JDK 8의 `time:`·`elapsed time:`·`END.`. 모르는 구획·줄은 버린다(레지스터·스택 상단·명령어·메모리 매핑·스레드 목록·이벤트 로그·전역 플래그·환경 변수·시그널 처리기·동적 라이브러리·`/proc/meminfo`·cpuinfo).
- 마스킹: 남는 모든 줄을 공백 단위 항목으로 나눠 `EnvMasker`(SEC-20, `commands.env-dump.mask-patterns` 포함) 규칙을 적용한다. `-Dkey=value`·`--key=value`에 더해 대시 없는 `key=value`도 키 규칙을 본다.
- 상한: 본문 256 KiB(넘으면 `truncated`), 줄 4,096자, 파일 16 MiB까지 읽음. 충돌 시각은 `Time:`/`time:` 줄(영역 없으면 이 JVM의 시간대), 요약은 머리의 첫 오류 줄(1 KiB).
- 전송: 세션이 성립하면 `AgentSession.crashReport` → 세션 스트림 `AgentMessage.crash_report`(배치 큐 아님). 30분 안에 세션이 없거나 그 사이 설정이 꺼지면 버린다(다음 시작이 다시 보고, 서버가 중복 제거).

## 13. 느린 스택·MDC·사전 점검

### 13.1 SlowStackWatcher (F-A19)

`argos-watch` 스레드 1초 틱. `ActiveRegistry` 순회: `elapsed ≥ slowThreshold(service)`(서비스별 `sampling.profile.slow-threshold-ms`, 기본 1,000)이고 `captures < max-captures`(5)이고 마지막 캡처 후 `interval-ms`(3,000) 경과한 트랜잭션을 모은다 → 플랫폼 스레드는 `ThreadMXBean.getThreadInfo(ids[], depth=64)` **1회 일괄**, 가상 스레드는 `Thread.getStackTrace()` 개별 → 각 트랜잭션에 `STACK` step(`stepStack`, 프레임은 `dict(FRAME, "class.method(file:line)")` id 배열 ≤64). 사이클당 최대 `max-threads-per-cycle`(10). 소요 ms를 `argos_agent_stack_capture_seconds_total`에 더하고, 10사이클 연속 50ms 초과면 자동 비활성 + WARN. 설정이 다시 켤 때 복귀한다(C-240 (2)): `transaction.slow-stack.enabled`를 `false`로 본 뒤 `true`로 보거나, 원격 `transaction.slow-stack.enabled=true`를 싣는 새 원격 설정 상태(`ConfigPush` 재지정)가 오면. 원격 overlay에 `true`가 남아 있으면 상관없는 키의 push로도 재활성되는 한계는 1.0에서 수용한다. 같은 틱에서 `max-duration-ms` 초과 트랜잭션 강제 종료(6.7)와 `OverheadMonitor`(ArgosThread CPU 합산, 1분 창 1% 초과 시 `normal-rate` 자동 1/2(기본 1.0 → 0.5, 초당 상한은 유지), 복귀는 5분 후)도 수행한다. 정상 프로파일 전수 기본값(C-330)의 실제 오버헤드(N-01·N-03)는 전용 벤치 장비에서 다시 잰다(사람 확인).

### 13.2 MDC 주입

6.9. 키 `argos.trace_id`(32 hex), `argos.tx_id`(16 hex). 공개 계약(O-R03).

### 13.3 `--check` (F-A27)

`java -jar argos-agent.jar --check [--config argos-agent.yml] [--json] [--classpath <dir|jar>...]`. `AgentPremain.main`이 AgentClassLoader로 `CheckCommand`를 실행한다(앱에 붙지 않음).

| # | 항목 | 판정 |
|---|---|---|
| 1 | 설정 파일 파싱·필수 키·알 수 없는 키 | PASS / FAIL(필수 누락) / WARN(알 수 없는 키) |
| 2 | 토큰 존재·형식(`argos_` 접두, 길이) · 보관 방식(평문이면 WARN) | |
| 3 | DNS 해석, TCP 연결(5초), TLS 핸드셰이크(체인·만료일, 30일 이내 WARN), 호스트명 검증 | |
| 4 | `AgentHello` 인증·등록 결과(서버 버전·프로토콜 호환, 앱 등록 여부·승인 대기) | |
| 5 | 시계 차이(1초 이상 WARN) | |
| 6 | JDK 버전·벤더 → 호환성 표 대조(8u252 미만 FAIL, 미검증 벤더 WARN) | |
| 7 | `--classpath`가 있으면 jar 매니페스트에서 Spring Boot·Framework·Tomcat·Servlet API·드라이버 버전 감지 → 표 대조(지원/미검증/비지원) | |
| 8 | `log.dir` 쓰기 가능, `token-file` 권한(0600 아니면 WARN) | |

출력: 표(또는 `--json`). 종료 코드 0(전부 PASS·WARN), 1(FAIL 있음), 2(사용법 오류).

## 14. 자기 보호·로그·예산 (F-A15, F-A35, N-02, N-26)

| 영역 | 설계 |
|---|---|
| 재진입 | `Argos.skip()`의 `ArgosThread` 검사; `CallDepth` 키별 최외곽; `io.argos.*`·AgentClassLoader 클래스 변환 제외; 매처·Advice 로딩 중 `ClassCircularityError`는 `SafeMatchers`가 포착 → skip + `transform_errors_total{reason=circularity}` |
| 변환 실패 | `TransformErrorListener.onError(typeName, cl, module, throwable)`: 모듈별 카운터 ≥10 → `ModuleHealth.disable(moduleId, "transform_errors")`. `instrumentation.exclude-classes`(글롭)로 특정 클래스를 변환에서 제외(현장 우회). `VerifyError`는 정의 시점이라 런타임 포착 불가 → 통합 테스트 `-XX:+BytecodeVerificationLocal`(18 문서) |
| Advice 예외 | `suppress`로 억제 → `Tracer.moduleError()` → 카운터 ≥100 → 모듈 비활성 + WARN 1회 + `InstanceUpdate` |
| 상한 | 모든 큐·캐시·사전·문자열(detail 4KB, 메시지 1KB, 경로 2KB, 헤더 값 1KB)·스택(30/64)·step(1,000)·시리즈(500)·통계 키(5,000) |
| 로그 | `AgentLogger`: 비동기(`argos-logger`), 파일 `log.dir/argos-agent.log` 10MB×5(`log.max-file-mb`, `log.max-files`), 디렉터리 0700 생성. 디렉터리 쓰기 불가 → stderr 폴백 **분당 10줄**, 같은 메시지 분당 1회. INFO 이하에서 수집 데이터(SQL·파라미터·헤더·URL 쿼리·user_id) 출력 금지(정적 검사: 로그 호출 인자 타입 allowlist). DEBUG는 문서에 PII 경고. 토큰은 항상 `argos_****`. 정상 운영에서 stdout/stderr 출력 0(F-A35). 비동기 대기열(`LogPipeline`)은 건수 상한과 함께 대기 중 텍스트 합계 1MiB 바이트 상한을 두고, 넘으면 버리고 `argos_agent_log_dropped_total`로 센다(C-120 (3)) |
| 로그 디렉터리 기본 | `log.dir` 미설정 시 jar 위치의 `../logs`가 쓰기 가능하면 그곳, 아니면 `java.io.tmpdir/argos-agent-<pid>`(0700) |
| 스레드 예산(6) | `argos-sender`(배치·전송), `argos-metrics`(메트릭·통계 플러시·액티브 스냅샷·사전 선전송), `argos-watch`(느린 스택·max-duration·오버헤드 모니터·모듈 상태), `argos-io`(Netty NIO 1), `argos-logger`, `argos-command`. 모두 데몬·`ArgosThread` |
| 힙 예산(≤64MB) | 큐 32MB + 프로파일 16MB(겹침 포함 최대 40MB로 조정: `buffer.max-bytes`는 두 큐 합산 상한), 사전 캐시 8MB, TypePool 캐시 8MB(5분 후 축소), 기타 12MB(측정 추정에 맞춤, C-120 (2)). N-02 64MB 전체 추정은 52.1MB |
| 비힙(N-26) | 직접 메모리 ≤8MB(unpooled), 메타스페이스 증가 ≤32MB(셰이딩 클래스 수 상한을 19 문서가 minimize로 관리), 스레드 6 |
| Unsafe | 셰이딩 의존성 설정으로 `sun.misc.Unsafe` 메모리 접근 미사용(Netty `noUnsafe`, JCTools `atomic` 큐, protobuf-javalite 또는 `UnsafeUtil` 비활성). `javap` 검사 테스트(03 문서 3.1). JDK 25 `--sun-misc-unsafe-memory-access=deny` 통과 |
| CDS | bootstrap 검색 경로 추가로 앱 CDS가 비활성되고 JVM 경고가 날 수 있다(JVM 출력, 에이전트 출력 아님). "알려진 제약"에 문서화, N-04는 CDS on/off 병기 |

## 15. 설정 레퍼런스

파일 `argos-agent.yml`(키는 아래 경로) → 시스템 프로퍼티 `-Dargos.<key>`(`.` 그대로) → 환경변수 `ARGOS_<KEY>`(`.`·`-` → `_`, 대문자) 순으로 뒤의 것이 이긴다. 알 수 없는 키는 WARN. "원격" 열: Y = 기본 allow, N = 기본 불허(로컬 allow에 추가해야 가능), - = 원격 불가(서버·앱·remote-config 자체).

| 키 | 타입 | 기본값 | 원격 | 설명 |
|---|---|---|---|---|
| `server.address` | string | (필수) | - | `host:port`, 기본 포트 9100 |
| `server.tls` | bool | true | - | false면 평문(WARN, 서버 allow-plaintext 필요) |
| `server.tls.ca-file` | path | - | - | 자체 CA PEM |
| `server.tls.insecure-skip-verify` | bool | false | - | true면 매 접속 WARN |
| `server.token` / `server.token-file` | string / path | - | - | 셋 중 하나(또는 `ARGOS_TOKEN`). 평문이면 WARN |
| `server.connect-timeout-ms` / `server.deadline-ms` | int | 5000 / 5000 | - | |
| `app.name` | string | (필수) | - | |
| `app.env` | string | `default` | - | 없으면 WARN |
| `app.instance` | string | 자동(`host:port` → `host:pid`) | - | |
| `app.version` | string | jar 매니페스트 `Implementation-Version` | - | |
| `app.group` | string | - | - | 전체 현황 그룹 |
| `enabled` | bool | true | Y | 킬 스위치 1단 |
| `agent.disabled` | bool(sysprop만) | false | - | 킬 스위치 2단 |
| `sampling.profile.slow-threshold-ms` | int 또는 `{default, services{}}` | 1000 | Y | 서비스별 가능 |
| `sampling.profile.normal-rate` | 0..1 | 1.0 | Y | ADR-0011 C-330(이전 0.1). 오버헤드 모니터가 1/2로 낮춘다 |
| `sampling.profile.normal-max-per-second` | int 0..10000 | 50 | Y | 인스턴스·벽시계 초당 정상 프로파일 상한, 0 = 없음(C-330). 에러·느림·`JDBC_ISSUE`는 제외 |
| `sampling.profile.max-steps` | int | 1000 | Y | 초과는 요약 모드 |
| `capture.query-string` | off/whitelist/full | off | N | |
| `capture.query-string.whitelist` | list | [] | N | |
| `capture.http-headers` | list | [] | N | 값 ≤1KB |
| `capture.remote-ip` | full/masked/off | masked | N | 설치 마법사가 선택 강제(서버 측 안내) |
| `capture.trusted-proxies` | CIDR list | [] | N | 비면 XFF 무시 |
| `capture.user-id.mode` | off/plain/hashed | off | N | |
| `capture.user-id.source` | `header:<name>` / `session:<attr>` / `mdc:<key>` | - | N | |
| `capture.sql-parameters` | masked/partial/full | masked | N | |
| `capture.sql-parameters.whitelist-columns` | list | [] | N | |
| `capture.mask-patterns` | regex list | 기본 세트(이메일·휴대전화·주민번호·카드·IPv4) + 추가 | N | 예외 메시지·partial 파라미터 공용 |
| `capture.error-message-max-length` | int | 1024 | Y | |
| `capture.stack-depth` | int | 30 | Y | ERROR step 스택 |
| `capture.request-id-header` | string | (없음 = 수집 안 함) | N | 요청 ID 헤더 이름 1개. 값은 128B에서 잘라 `request_id`로만 보낸다(C-124) |
| `instrumentation.disabled` | list | [] | Y | 모듈 id |
| `instrumentation.exclude-classes` | glob list | [] | N | 변환 제외(현장 우회). 기본 allow 밖, 기동 때만 읽어 실행 중 원격 변경은 `restart_required`(C-242 (3), C-235 (1), ADR-0010 C-261) |
| `instrumentation.ignore-paths` | glob list | `/actuator/health`, `/actuator/health/**`, `/health`, `/healthz`, `/ready`, `/favicon.ico` | Y | |
| `instrumentation.ignore-extensions` | list | css js map png jpg jpeg gif svg ico woff woff2 ttf eot | Y | |
| `instrumentation.ignore-user-agents` | glob list | [] | Y | |
| `instrumentation.ignore-methods` | list | [OPTIONS] | Y | |
| `instrumentation.custom-methods` | list of {pattern, step-type, as-transaction} | [] | N | 금지 접두사 고정 |
| `instrumentation.custom-methods.max-classes-per-pattern` | int | 500 | N | |
| `instrumentation.profiling.methods` | list(≤ 50, `<class glob>#<method glob>`) | [] | N | 프로파일링 세션 항목, 푸시 전용(로컬 값은 쓰지 않음, 12.2 4a, C-279 (6)) |
| `instrumentation.profiling.ttl-seconds` | int [60, 1800] | 600 | N | 세션 TTL, 푸시에 없으면 이 값 |
| `instrumentation.app-packages` | list | 자동(main 클래스 패키지 상위 2단계) | Y | 지문용 최상위 앱 프레임 |
| `instrumentation.service-dictionary-max` | int | 10000 | N | |
| `instrumentation.error-threshold` / `.transform-error-threshold` | int | 100 / 10 | N | |
| `transaction.max-duration-ms` | int | 3600000 | Y | |
| `transaction.slow-stack.enabled` / `.interval-ms` / `.max-captures` / `.max-threads-per-cycle` / `.depth` | bool/int | true / 3000 / 5 / 10 / 64 | Y | |
| `propagation.exclude-hosts` | glob list | [] | N | traceparent·tracestate 미주입 |
| `propagation.argos-state.hosts` | glob list | [] | N | Argos tracestate 엔트리 허용 호스트 |
| `propagation.preserve-incoming` | bool | true | N | 기존 traceparent 보존 |
| `async.step` | bool | false | Y | ASYNC step 기록 여부 |
| `redis.capture-key` | bool | false | N | Redis 명령 연산에 첫 키 이름(값은 수집 안 함, C-279 A (1)) |
| `buffer.transaction.capacity` | int | 20000 | N | |
| `buffer.max-age-seconds` | int | 120 | N | |
| `buffer.max-bytes` | bytes | 32MB | N | 트랜잭션+프로파일 합산 |
| `sender.flush-interval-ms` / `.batch-size` / `.max-in-flight` / `.compression` | int/int/int/gzip|none | 100 / 500 / 4 / gzip | N | |
| `metrics.interval-seconds` / `.max-series` | int | 5 / 500 | Y / N | |
| `metrics.micrometer.enabled` / `.max-series` | bool/int | true / 200 | Y / N | 앱 Micrometer 미터 `app_` 시리즈(6.14, C-279 A (4)), 상한은 `metrics.max-series` 안 |
| `stats.window-seconds` / `.max-keys` | int | 10 / 5000 | N | |
| `active.snapshot-interval-seconds` | int | 5 | Y | |
| `active.summary-interval-ms` | int 0 또는 1000..5000 | 1000 | Y | 1초 액티브 요약 간격(C-329 (5)), 0 = 끔, 범위 밖은 WARN + 기본값. 기본 `remote-config.allow`에 포함 |
| `sql.max-length` / `sql.backslash-escape` / `sql.keep-hints` | int/bool/bool | 65536 / true / false | N | |
| `commands.env-dump.mask-patterns` | regex list | 기본 세트 + 추가 | N | 제거 불가 |
| `commands.thread-dump.cooldown-seconds` / `.max-bytes` | int | 5 / 1048576 | N | |
| `diagnostics.heap-dump.enabled` | bool | false | - | 힙 덤프 명령 허용(C-282 (3), SEC-94). 로컬 파일만, `diagnostics.heap-dump.*`는 원격 불변 접두 |
| `diagnostics.heap-dump.dir` | path | `<java.io.tmpdir>/argos-heapdumps` | - | 0700으로 만든다 |
| `diagnostics.heap-dump.max-bytes` / `.max-rate` | bytes | 2GB / 8MB | - | 압축본 상한(넘으면 올리지 않고 경로만 보고)·업로드 초당 바이트 |
| `diagnostics.heap-dump.keep-local` | bool | false | - | 올린 뒤에도 파일을 남김 |
| `remote-config.allow` | glob list | `sampling.**`, `instrumentation.disabled`, `instrumentation.ignore-*`, `log.level`, `enabled`, `transaction.slow-stack.*`, `capture.error-message-max-length`, `capture.stack-depth`, `instrumentation.app-packages`, `async.step`, `active.snapshot-interval-seconds`, `metrics.interval-seconds`, `transaction.max-duration-ms`, `metrics.micrometer.enabled` | - | 하드 캡. 20.4의 추가분과 `active.summary-interval-ms`(ADR-0011 C-329 (5))도 기본값에 든다 |
| `logs.enabled` | bool | false | Y | 로그 수집(6.9.1, C-280) |
| `logs.level` | enum ERROR/WARN/INFO | WARN | Y | DEBUG·TRACE 불가 |
| `logs.exclude-loggers` | list(≤ 64) | [] | Y | 로거 이름 접두 |
| `logs.max-per-second` | int 1~1,000 | 200 | Y | 인스턴스당, 버스트 1,000 |
| `logs.mask-keys` | list(≤ 32) | [] | Y | 추가 비밀 키 이름(원격은 추가만, 6.9.2) |
| `logs.mdc-keys` | list(≤ 16) | [] | N | 함께 보낼 MDC 키 |
| `logs.capture-stdout` | bool | false | Y | `System.out`·`System.err` 캡처(6.9.3, C-280 (11)) |
| `log.level` / `log.dir` / `log.max-file-mb` / `log.max-files` | string/path/int/int | INFO / 자동 / 10 / 5 | Y / - / - / - | |
| `debug.transform-timing` | bool | false | - | 클래스별 매칭·변환 시간 로그 |

## 16. 요구 대응과 테스트 포인트

### 16.1 요구 → 절

| 요구 | 절 |
|---|---|
| F-A01·A28·A23 | 6.1, 7 |
| F-A02·A29·A36 | 6.2 |
| F-A03·A04 | 6.3, 9.4 |
| F-A05·A06·A32·A33 | 6.5, 8 |
| F-A07 | 6.6, 6.7, 8 |
| F-A08 | 9.1(errorMessage 마스킹, topAppFrame), 6.1 exit |
| F-A09·A10·A11 | 11, 6.4 |
| F-A12·A13 | 12 |
| F-A14 | 6.10 |
| F-A15·A35 | 4.5, 5.2, 5.3, 12.2(킬 스위치), 14 |
| F-A19 | 13.1 |
| F-A20 | 6.9 |
| F-A21·A25 | 10.4(Hello), 9.1(env·versionId) |
| F-A22 | 9.3 |
| F-A24 | 6.8 |
| F-A26 | 10.2(종료 훅 AgentBye) |
| F-A27 | 13.3 |
| F-A30 | 8, 11, 12.1(dumpThreads) |
| F-A31 | 4 |
| F-A34 | 6.7 |
| D-01 | 9.2(nanoTime) |
| D-04·D-21 | 7.1 |
| D-08 | 9.4, 10.4(사전) |
| D-11 | 9.5 |
| D-12 | 9.3 |
| D-19 | 7.2 |
| D-20 | 6.8, 6.3(고아), 9.3(kind) |
| D-22 | 9.4 |
| D-23 | 8(가상 스레드), 6.6(스레드 전환) |
| D-24 | 6.3(CallDepth) |
| D-25 | 11(GC 매핑) |
| D-26 | 6.1(금지 호출) |
| N-01~04·N-26~30 | 4.3, 10.3, 14; 측정은 01 문서 7.3 |
| SEC-06 | 10.3(토큰), 14(로그) |
| SEC-20·24 | 12.1 |
| SEC-23·25 | 12.2, 6.10 |
| SEC-26 | 14 |
| SEC-31·32·34·37 | 6.1, 15 |
| SEC-35·3A | 9.4, 6.3 |
| SEC-36 | 9.1(Masker) |
| SEC-38 | 8 |

### 16.2 03 문서 3.1 항목 → 검증 위치

| 03 §3.1 항목 | 테스트(18 문서 하네스) |
|---|---|
| major version 52 | `agent-dist` 빌드 검사 |
| 셰이딩·META-INF 파일 | `check-shading.sh` |
| Unsafe 참조 0, JDK 25 deny | `javap` 스캔 테스트, 매트릭스 JDK 25 |
| 모듈 README 버전 범위·경계 테스트·witness | 모듈별 통합 테스트(2 버전 이상) |
| 변환 목록 베이스라인, onError 0 | `agent-testing` TransformListener 녹화 → `baseline/<app>-<jdk>.txt` diff |
| `-XX:+BytecodeVerificationLocal` | 통합 테스트 JVM 옵션 |
| JDK 클래스 계측 IllegalAccessError 0 | P-6, JDK 17·21·25 |
| 1요청 1트랜잭션 5종 | servlet 통합 테스트 |
| JDBC 중첩 제거, DBC·COMMIT | jdbc 통합 테스트(Hikari + 드라이버) |
| JMX off 메트릭 | pool·tomcat 통합 테스트(Spring Boot 기본) |
| 가상 스레드 모드 | JDK 21·25 `spring.threads.virtual.enabled=true` 반복 |
| 재진입 | 에이전트 스레드 작업 미기록 단언 |
| Executor 허용목록·동작 보존 | executor 통합 테스트 |
| fail-safe·exclude-classes | 예외 주입(테스트 전용 모듈)·transform 오류 주입 |
| 누수 4종 | 1만 요청 후 레지스트리·ThreadLocal·폴백 맵, Tomcat 재배포 50회 |
| 오버헤드·72h·스레드·직접 메모리·메타스페이스 | 01 문서 7.3 프로토콜 벤치 |
| 로그 ERROR 0·WARN 허용목록·stdout 0 | 로그 fixture 대조 |
| PII·토큰 grep 0 | INFO 1만 요청 후 grep |
| ArchUnit | `agent-instrumentation` 테스트 |
| 환경 덤프 마스킹·하드 캡·금지 접두사 | command 단위·가짜 서버 통합 테스트 |

## 17. 설계 결정

| ID | 결정 | 대안 | 선택 이유 | 영향 요구 |
|---|---|---|---|---|
| DSN-10-01 | AgentClassLoader 부모 = 플랫폼 CL(JDK 9+) / null(8) | 항상 null | `java.sql`·`java.net.http`는 플랫폼 모듈. 플랫폼 CL은 bootstrap에 위임하므로 bootstrap API도 보인다 | F-A31 |
| DSN-10-02 | 요청 앵커 = `ServletRequest` 속성 `argos.tx`, ThreadLocal은 캐시 | ThreadLocal 단독 | ERROR·ASYNC 디스패치가 다른 스레드·재진입이어도 1요청 1트랜잭션 | D-04 |
| DSN-10-03 | 서블릿 계측 지점 = `Filter.doFilter` 최초 진입 + `HttpServlet.service`(두 네임스페이스), Tomcat Valve는 1.x 옵션 | Valve만 | Tomcat·Jetty·Undertow 공통, Security 거부 요청도 기록 | F-A01 |
| DSN-10-04 | Advice 인라인만, `readOnly=false`는 allowlist(관찰 데이터 부가 목적)로 제한 | 전면 금지 | jdk11 HttpClient·Logback MDC·Log4j1은 인자·반환 교체 없이는 불가능. 범위를 좁혀 허용 | F-A15, 원칙 1 |
| DSN-10-05 | Executor 허용목록 + 필드 주입/약참조 폴백, 실행 측은 `Runnable.run`·`Callable.call`·`ForkJoinTask.exec`·`FutureTask.run` 계측 | 래핑 | 객체 동일성 보존. 변환 수는 ignore 목록과 베이스라인으로 통제 | F-A07, N-27 |
| DSN-10-06 | JDBC는 인터페이스 서브타입 매칭 + `CallDepth` 최외곽, `DbInfo`는 Connection당 `getMetaData().getURL()` 1회 | 드라이버별 계측 | 드라이버 무관, 래퍼 중첩 제거 | D-24 |
| DSN-10-07 | 전수 통계는 트랜잭션 컨텍스트 안의 SQL·외부 호출만(배치 포함), 컨텍스트 밖은 카운터 | 백그라운드 SQL 포함 | 풀 검증 쿼리 등 노이즈 배제. 1.x에 별도 통계 | D-12, D-20 |
| DSN-10-08 | 프로파일 샘플링은 종료 시 결정, step은 항상 메모리 기록, 상한 초과는 요약 모드 | 시작 시 결정 | 느림·에러는 종료 시에만 안다. 요약 모드로 메모리 상한 유지 | A-3 |
| DSN-10-09 | 큐는 건수·시간(120초)·바이트 삼중 상한, 앱 스레드 비대기 | 건수만 | 계획 정지 10분의 일부라도 보존하되 힙 64MB 안에 | A-12, N-02, N-05 |
| DSN-10-10 | 전송은 배치 unary, in-flight 4, deadline 5초, batch_seq 단조 | 클라이언트 스트리밍 | 배치별 ack·재전송, gRPC 내부 버퍼 무제한 증가 방지 | DSN-02-11 |
| DSN-10-11 | gRPC/Netty NIO·JDK TLS·이벤트 루프 1·unpooled·direct 8MB·Unsafe off, 스레드 6 | 기본 설정 | N-26, 앱 로그 경고 0 | F-A35 |
| DSN-10-12 | 풀·Tomcat 메트릭은 생성 Advice 레지스트리 + getter, JMX 비사용 | JMX | Spring Boot 기본이 MBean off | F-A10 |
| DSN-10-13 | 가상 스레드: 레지스트리 키 = TraceContext, Thread는 약참조, CPU·alloc 결측, 이름 정규화 | 미지원 | Boot 3.2+ 확산 | F-A30, D-23 |
| DSN-10-14 | WebClient는 reactor-netty 내부 `HttpClientHandler` 지점에 ContextStore로 전파, WebFlux 서버는 비지원 | Reactor Context 전면 연동 | 1.0 범위 한정, 1.x 확장 | F-A33 |
| DSN-10-15 | MDC 주입은 로그 이벤트 생성 시점(프레임워크별) | `MDC.put` | 앱 `MDC.clear()`·비동기 영향 없음 | F-A20 |
| DSN-10-16 | 환경 덤프 마스킹은 에이전트 측 고정(끄기 불가), 원격 변경은 로컬 allow 하드 캡 | 서버 측 | 서버 침해 시 피해 범위 축소 | SEC-20, SEC-23 |
| DSN-10-17 | SQL 정규화 실패는 원문 미전송 `<unparsed>`, 64KB 상한, 1ms 예산 | 원문 전송 | PII 보호, 핫패스 보호 | SEC-35, D-22 |
| DSN-10-18 | 사전 키 xxh3_64(자체 구현 또는 zero-allocation-hashing 셰이딩), 선전송 + 서버 요청 재전송 | 서버 발급 순번 | 적재 경로 비결합 | D-08 |
| DSN-10-19 | 스레드 덤프 JDK 21+는 `HotSpotDiagnosticMXBean.dumpThreads`를 log.dir에 쓰고 즉시 삭제 | `dumpAllThreads`만 | 가상 스레드 포함 | F-A30 |
| DSN-10-20 | 로그 디렉터리 쓰기 불가 시 stderr 폴백은 분당 10줄 | 무제한 폴백 | 고객 로그 오염 방지 | F-A35 |

## 18. 미결·가정

| # | 항목 | 가정 | 확인 방법 |
|---|---|---|---|
| U-1 | 가상 스레드에서 `ThreadMXBean.getCurrentThreadCpuTime()`·`getCurrentThreadAllocatedBytes()` 반환값 | -1 반환(예외 아님) | JDK 21·25 실측 |
| U-2 | `HotSpotDiagnosticMXBean.dumpThreads(String, ThreadDumpFormat)` 가용 버전·가상 스레드 포함 | JDK 21+ | 실측 |
| U-3 | `ClassInjector.UsingReflection`이 `redefineModule(extraOpens java.lang)` 후 JDK 17·21·25에서 동작 | 동작 | P-6 |
| U-4 | Java 8 ALPN 내장 최소 빌드 | 8u252 | 릴리스 노트 |
| U-5 | ByteBuddy 최소 버전(JDK 25 class file 69)과 `net.bytebuddy.experimental` 프로퍼티의 셰이딩 후 유효성 | 1.17.x 이상 | 빌드·`strings` 확인 |
| U-6 | Shadow가 `io.netty.noUnsafe` 등 프로퍼티 문자열을 relocate하는지 | relocate됨 | P-3 `javap -c` |
| U-7 | HikariCP·Tomcat JDBC·DBCP2 getter 이름이 지원 버전 범위에서 안정적인지 | 안정 | 모듈 통합 테스트 |
| U-8 | Spring MVC `BEST_MATCHING_PATTERN_ATTRIBUTE`가 Framework 7에서도 설정되는지 | 유지 | 실측 |
| U-9 | reactor-netty `HttpClientHandler.requestWithBody`·`HttpObserver.onStateChange` 시그니처(1.0~1.2) | 존재 | 소스 확인, witness로 방어 |
| U-10 | jdk11 `HttpClientImpl.sendAsync` 응답 완료 지점 계측 방법 | `MultiExchange` 또는 반환 CF 완료 콜백 없이 가능 | 착수 시 OTel 소스 참고 |
| U-11 | OkHttp `enqueue` 콜백 스레드에서 인터셉터 실행 시 `Call`→컨텍스트 매핑의 안정성 | `RealCall.<init>`에서 붙이면 안정 | 통합 테스트 |
| U-12 | `CompletableFuture` 내부 클래스 이름·필드(`fn`)가 JDK 8~25에서 동일한지 | 동일 | 매트릭스 |
| U-13 | `Log4j2 ThreadContextDataInjector` 구현 3종의 `injectContextData` 시그니처(2.17~2.24) | 동일 | 테스트. 결과(WO-18): 2.17.2·2.25.5에서 시그니처 동일. 단 기본 컨텍스트 맵(2.17 CopyOnWrite, 2.25 Default, 웹앱 Default)은 frozen 맵을 돌려줘 키가 들어가지 않고 garbage-free 맵에서만 들어간다. 반환값 교체는 불승인, 1.0은 garbage-free 맵으로 충족(6.9, C-237 (1)) |
| U-14 | 세대형 ZGC MXBean 이름 | `ZGC Major/Minor Pauses|Cycles` | JDK 21·25 실측 |
| U-15 | `-XX:+BytecodeVerificationLocal` product 플래그 유지(JDK 25) | 유지 | 닫힘: JDK 25에서는 진단 플래그라 `-XX:+UnlockDiagnosticVMOptions`가 앞에 필요하다. 하네스가 함께 넣는다(C-27, C-122) |
| U-16 | Spring Boot 가상 스레드 Tomcat 스레드 이름 접두 | `tomcat-handler-` | 소스 |
| U-17 | xxh3_64 자체 구현 vs `zero-allocation-hashing` 셰이딩(Apache-2.0, Unsafe 사용 여부) | ZAH는 Unsafe 사용 가능성 → 자체 구현 우선 | 닫힘: `core.hash.Xxh3` 자체 구현, Unsafe 없음(C-122) |
| U-18 | Tomcat 멀티 웹앱에서 `contextPath` 접두 시 서비스 사전 상한과의 상호작용 | 웹앱 수 × 서비스 수 ≤ 10,000 | 도그푸딩 |
| U-19 | Spring Batch `AbstractStep.execute` 계측 단위가 청크 수천 개 배치에서 요약 모드로 충분한지 | 충분 | 사내 배치 검증 |
| U-20 | `instrumentation.app-packages` 자동 추정(main 클래스 패키지) 정확도 | 대부분 맞음 | 도그푸딩 |

## 19. 다른 설계 문서에 요구하는 것

| 대상 | 요구 | 이유 |
|---|---|---|
| 11 프로토콜 | `AgentHello`에 `remote_config_allow[]`, `capture_modes{remote_ip, user_id, query_string, sql_parameters}`, `virtual_threads`, `cgroup`, `config_hash`, `app.version`, `app.group`; `ServerHello`에 `clock_offset_ms`, `config_push[]`, `reject_reason` enum(VERSION, TOKEN, UNREGISTERED, LIMIT, PLAINTEXT_DENIED); `TransactionRecord`에 `kind`, `env`, `version_id`, `error_group 입력(error_class_id, error_message, top_frame_id)`, `flags(streaming, timeout, leaked, profile_captured, summarized)`, `cpu_time_ms`·`alloc_bytes`는 -1 결측 표현; `Step`에 `fetch_ms`, `rows`, `target_id`, `stack[]`(frame id), `SummaryStep`; `StatsBatch{window_ts, kind, sql[], ext[{host_id, count, errors, sum_ms, max_ms, timeouts, connect_fails}]}`; `DictionaryEntry{kind, hash64, text, norm_version, truncated}`; `ConfigPush`/`ConfigApplyResult{rejected[{key, reason}], retransformed_classes}`; `Command{ttl_ms, issued_at}`/`CommandResult{status enum(OK, FAILED, EXPIRED, THROTTLED), truncated}`; `InstanceUpdate{port, virtual_threads, version, module_states[]}`; `AgentBye{reason}`; `Ack{last_seq}` | 10장·12장 |
| 12 서버 | `(instance_id, batch_seq)` 중복 제거 윈도 1,000; Hello 거부 사유·재시도 간격 안내; `tracestate` `argos=` 엔트리에서 `caller_app_id` 추출; `kind=BATCH` 통계 분리; 명령 권한·TTL·동시 1건은 서버가 강제(에이전트는 쿨다운만); 모듈 자동 비활성·누수 카운터를 인스턴스 WARN 사유에 포함; `argos_agent_ignored_total`·`orphan`·`leaked`·`unanchored`를 수집 상태 패널에 | 12장·7장 |
| 13 저장소 | 사전 `kind`에 FRAME(7)·METRIC(8)·ERROR_GROUP(9) 추가, `norm_version`·`truncated` 컬럼; `profile_step.type`에 DBC·COMMIT·ROLLBACK 추가(Enum8 재정의: SQL=1 DBC=2 COMMIT=3 ROLLBACK=4 HTTP=5 METHOD=6 ASYNC=7 ERROR=8 STACK=9 MESSAGE=10 SUMMARY=11), `fetch_ms` 컬럼, `xlog.flags` 비트 컬럼, `cpu_time_ms`·`alloc_bytes` Nullable 또는 -1 규약 | 9장 |
| 16 보안 | `EnvMasker` 기본 패턴 세트와 `Masker` 정규식 세트의 최종 목록·테스트 케이스 30건; `token-file` 권한 검사 정책 | 12.1, 9.1 |
| 18 테스트 | `agent-testing` 하네스: 샘플 앱 기동(JDK×Boot 매트릭스), 수집 결과 JSONL/가짜 서버 단언 DSL, 변환 목록 베이스라인 녹화·diff, fail-safe 주입용 테스트 모듈, `BytecodeVerificationLocal`, 재배포 50회, 가짜 gRPC 서버(지연·거부·명령 발행), 벤치 러너(01 문서 7.3) | 16.2 |
| 19 빌드 | `inst/*.classdata` 재패키징 태스크, 셰이딩 relocate 규칙(`io.argos.agent.shaded.`), ServiceLoader 파일 relocate, Netty 프로퍼티 relocate 확정, `minimize`, `--release 8`, `check-shading.sh`(클래스·META-INF 파일·Unsafe 참조), 매니페스트 속성, SBOM·NOTICE·deps.txt 동봉, ArchUnit·allowlist 파일 위치 | 4장, 14장 |
| 02 아키텍처(PM) | DSN-02-01의 "readOnly=false 금지"를 "allowlist로 제한(관찰 데이터 부가 목적)"으로 완화 반영(DSN-10-04). `StepType`에 DBC·COMMIT·ROLLBACK·SUMMARY 추가 | 5.3, 9.1 |

## 20. JENNIFER 수준 P0 확장 (2026-12-08, ADR 초안 C-308~C-321)

국내 표준 APM 수준의 장애 대응 기능 다섯 묶음 중 에이전트 몫이다. 묶음 전체는 22 §5. 프로토콜은 가산만(11 DSN-11-12). 시험은 18 부록 A.28.

### 20.1 JDBC 자원 추적 (F-A03 확장, C-309~C-312)

목적: 커넥션 풀 고갈의 직접 원인(반납 안 한 커넥션, 커밋 없이 반납, 닫지 않은 Statement, 과도한 fetch)을 트랜잭션·SQL·획득 위치와 함께 잡는다.

**판정 항목**

| 종류(`JdbcIssueKind`) | 조건 | 판정 시점 | 기본 임계 | 오탐 방지 |
|---|---|---|---|---|
| `CONNECTION_NOT_CLOSED` | 트랜잭션이 빌린 커넥션이 트랜잭션 종료 때 닫히지 않음 | 트랜잭션 종료(`tracer.end`) | - | 비동기로 넘긴 커넥션(빌린 스레드 ≠ 트랜잭션 스레드)은 제외. 지연 핸들(C-184 (3))은 실제 풀 획득만 센다 |
| `STATEMENT_NOT_CLOSED` | 반납 때 이번 대여에서 만든 Statement 중 닫히지 않은 것이 있음 | 커넥션 `close()` | 1개 이상 | 같은 커넥션의 Statement만. 풀이 반납 때 대신 닫아도 코드 결함으로 기록(경고 등급) |
| `RESULTSET_NOT_CLOSED` | 반납 때 Statement도 ResultSet도 열려 있음 | 커넥션 `close()` | 1개 이상 | Statement를 닫으면 ResultSet도 닫히므로(JDBC 규약) Statement가 닫힌 경우는 세지 않는다 |
| `COMMIT_MISSING` | autocommit=false(이번 대여에서 `setAutoCommit(false)`를 봤거나 풀 기본값이 false) + 마지막 commit·rollback 뒤 쓰기 SQL 실행 + commit·rollback 없이 반납 | 커넥션 `close()` | - | XA·JTA 데이터소스 제외(아래 표), `jdbc.leak.commit-missing.ignore-pools`, `setAutoCommit(true)`는 커밋으로 본다(JDBC 규약). 읽기만 한 대여는 세지 않는다 |
| `FETCH_EXCESS` | 한 Statement 실행에서 읽은 행 수 ≥ 임계 | 임계 도달 때 표시, fetch 마감(close·다음 execute·트랜잭션 종료) 때 기록 | `jdbc.fetch.excess-rows` 10,000 | 실행당 1건 |
| `CONNECTION_HELD_LONG` | 대여 뒤 임계 시간 넘게 반납 안 함 | `argos-watch` 1초 틱 | `jdbc.leak.held-threshold-ms` 60,000 | 대여당 1회. 트랜잭션 밖 대여도 본다(배치·스케줄러·직접 만든 스레드) |

쓰기 SQL 판정: 정규화 때 첫 키워드로 분류해 sqlId 캐시에 1바이트로 둔다. `INSERT`·`UPDATE`·`DELETE`·`MERGE`·`UPSERT`·`REPLACE`·`CALL`·`EXEC`·`{call`·DDL, 그리고 `SELECT … FOR UPDATE`·`FOR SHARE`는 쓰기, 그 밖은 읽기, 해석 실패(`<unparsed>`)는 쓰기로 본다(놓치는 것보다 낫다).

XA·JTA 자동 제외(데이터소스 클래스 이름 접두): `com.atomikos.`, `com.arjuna.`·`org.jboss.jca.`, `bitronix.`, `weblogic.jdbc.jta.`, `com.ibm.ws.rsadapter.jdbc.`, `org.apache.geronimo.connector.`, 그리고 `javax.sql.XADataSource`·`XAConnection`을 구현한 객체가 돌려준 커넥션. 이 목록은 판정에서만 빼고 나머지 종류는 그대로 본다.

**계측 추가**(6.3 표에 더함)

| 지점 | 동작 | 비용 상한 |
|---|---|---|
| `DataSource.getConnection` exit(최외곽, 기존 Advice) | 돌려받은 커넥션에 `ConnTrack`(3장 bootstrap 값 타입) 부착: 대여 시각(ns)·트랜잭션 id(long, A-9: 값 타입은 bootstrap 타입만)·빌린 스레드 id·풀 id·autocommit 관찰값·dirty·열린 Statement 수와 sqlId 슬롯 `long[8]`·`WeakReference<Connection>`. 전역 대여 등록부(`AtomicReferenceArray` 1,024칸, 빈칸 CAS, 가득 차면 `argos_agent_jdbc_track_overflow_total`만 세고 추적 안 함)에 올린다. 트랜잭션은 자기 대여의 `ConnTrack` 참조를 core 쪽에 8개까지 둔다(넘으면 수만) | 대여당 ≤ 150ns(객체 1개, CAS 1회) |
| `Connection.close()`(새 Advice, 깊이 제한 없음) | `ConnTrack`이 있으면 닫힘 표시(멱등) → 반납 판정(STATEMENT·RESULTSET·COMMIT) → 등록부 칸 비움. 래퍼가 안쪽 커넥션을 닫는 중첩 호출도 표시만 하므로 해가 없다. close가 예외를 던져도 닫힘으로 본다 | 반납당 ≤ 100ns + 열린 Statement 수 |
| `createStatement`·`prepareStatement`·`prepareCall` exit(기존 Advice 확장) | `SqlState.owner = ConnTrack`, 열린 수 +1, sqlId 슬롯 기록(8개 넘으면 수만) | ≤ 20ns |
| `Statement.close()`(새 Advice) | `SqlState.closed`, 소유 `ConnTrack` 열린 수 −1 | ≤ 20ns |
| `setAutoCommit`·`commit`·`rollback`(기존 Advice 확장) | autocommit 관찰값 갱신, dirty 지움 | ≤ 5ns |
| execute*(기존) | 쓰기 SQL이고 autocommit=false면 dirty | ≤ 2ns |
| `ResultSet.next()`(기존) | 기존 `rows++` 뒤 `rows == 임계`이면 FETCH_EXCESS 표시(정수 비교 1회) | ≤ 2ns |
| `argos-watch` 틱(기존 1초) | 등록부 1,024칸 훑기: 임계 넘은 대여는 `ConnTrack.heldLong` 표시(앱 스레드가 반납·종료 때 step으로 기록), 트랜잭션 밖이면 `JDBC_LEAK_SUSPECTED`(분당 1건, 그 분의 수 합산). 약참조가 비었으면(닫지 않고 버려져 GC됨) 칸을 비우고 `CONNECTION_NOT_CLOSED`(where=`gc`)로 센다 | 틱당 ≤ 20µs |

풀 기본 autocommit은 풀 레지스트리(6.4)가 이미 읽는 getter로 1회 읽는다(Hikari `isAutoCommit()`, DBCP2 `getDefaultAutoCommit()`, Tomcat `getDefaultAutoCommit()`). 커넥션마다 `getAutoCommit()`을 부르지 않는다. 다른 스레드가 같은 커넥션을 쓰면 수는 근사가 될 수 있고(JDBC 커넥션은 스레드 간 공유를 권하지 않는다) 예외는 내지 않는다.

**획득 위치 스택**(`jdbc.leak.capture-stack`, 기본 `on-leak`): `off` | `on-leak`(그 풀에서 최근 10분 안에 CONNECTION_NOT_CLOSED·HELD_LONG·COMMIT_MISSING이 한 번이라도 나왔으면 다음 대여 1,000건의 획득 스택을 잡는다) | `sampled`(대여 100건마다 1건). 잡는 것은 앱 스레드에서 `Thread.getStackTrace()` 1회, 에이전트·`java.`·`javax.`·`jdk.`·`sun.`·풀·드라이버·Spring `datasource` 프레임을 건너뛴 위 30개를 FRAME 사전 id로. 인스턴스당 초당 10건 상한, `OverheadMonitor`(13.1)와 같은 방식으로 1분 비용이 앱 CPU의 0.5%를 넘으면 10분 동안 끄고 자가 진단·WARN 1줄.

**보내는 것**

| 대상 | 내용 |
|---|---|
| `ProfileStep` `JDBC_ISSUE` | 11 §4.3 주석. 트랜잭션당 8개 상한(넘으면 수만 `jdbc_issue_flags`와 카운터에). 서버 `features`에 `jdbc_issue_step`이 없으면 만들지 않는다 |
| `TransactionRecord.jdbc_issue_flags` | 비트 합. 0이 아니면 프로파일 강제 수집 대상(에러와 같은 취급, 인스턴스당 분당 `jdbc.leak.profile-per-minute` 60건) |
| 메트릭(`MetricBatch`, 새 시리즈) | `jdbc_resource_issues_total{kind,pool}` counter(kind 소문자, 풀 16개 넘으면 `_other_`), `jdbc_connections_held_long{pool}` gauge(지금 임계를 넘은 대여 수), `argos_agent_jdbc_track_overflow_total` counter |
| `AgentEvent` `JDBC_LEAK_SUSPECTED` | 트랜잭션 밖 대여만. detail에 풀 이름·최장 보유 초·수(11 §4.2) |

### 20.2 액티브 상세 (F-U04 확장, C-319)

| 항목 | 내용 |
|---|---|
| 스냅샷 필드 | `ActiveTransaction` 13~17(11 §4.3). 트랜잭션에 평범한 필드 `stepStartNanos`·`stepTargetId`·`stepFetch`(현재 `FetchState` 참조)·`stepDetailRef`(HTTP 원문 URL 문자열 또는 현재 `SqlState` 참조)를 두고, 기존 `active(state, nameId)`의 volatile `activeState` 쓰기 **앞에** 쓴다(쓰기 순서로 공개, volatile 쓰기 추가 없음). 스냅샷 스레드는 `activeState`를 먼저 읽고 나머지를 읽는다. 어긋나도 값 하나가 한 주기 늦을 뿐이다 |
| `IN_FETCH` | `executeQuery`가 ResultSet을 돌려주면 `leave` 대신 `IN_FETCH`(이름 = sqlId), ResultSet `close`·같은 Statement의 다음 execute·Statement `close`에서 `IN_METHOD`. volatile 쓰기는 질의당 1회 늘어난다 |
| `step_detail` | 스냅샷 스레드(`argos-metrics`)가 만든다. 현재 단계 경과 ≥ `active.detail-min-ms`(기본 1,000)인 항목만. HTTP: 원문 URL에서 쿼리를 버리고 xlog `url_path`와 같은 경로 마스킹을 적용한 "METHOD /path". SQL: `capture.sql-parameters`가 `masked`가 아니면 `SqlState`에 이미 모드대로 렌더된 바인드 문자열 ≤ 16개(다른 스레드에서 읽으므로 비었거나 이전 값일 수 있다). `masked`면 비운다 |
| `sql_count` | 트랜잭션의 SQL 카운터(이미 있음)를 그대로 |
| `ACTIVE_PROFILE` 명령 | `argos-command` 스레드: `ActiveRegistry.find(tx_id)` → `StepBuffer` 근사 사본. 앱 스레드는 step을 쓸 때마다 개수를 순서 보장 쓰기(`lazySet`)로 공개한다(그 밖 변화 없음). 읽는 쪽은 배열 참조를 먼저, 개수를 나중에 읽고 개수를 배열 길이로 자른다(성장 중이면 이전 배열의 앞부분). 끝나지 않은 step은 `running = true`, 경과 = 지금 − 시작. 요약 모드의 집계 맵(`HashMap`)은 다른 스레드에서 읽지 않고 `summarized = true`만 알린다. 결과 형식은 11 §8.2 |
| 비용 | 핫 경로: step당 `lazySet` 1회, 질의당 volatile 쓰기 1회. 나머지는 스냅샷 주기(5초)·명령(쿨다운 1초)에서만 |

### 20.3 생존 신호 (F-S28, C-320, 사용자 승인 2026-12-08)

| 항목 | 내용 |
|---|---|
| 주기 | `ServerHello.heartbeat_interval_s`를 따른다(새 서버 5초, 이전 서버 30초) |
| GC 증거 필드 | GC 알림 리스너(11.2)를 `metrics.gc-events.enabled`와 관계없이 생존 신호용으로 단다(이벤트 전송은 그 설정일 때만). 리스너는 직전 heartbeat 뒤 `gc_pause_max_ms`·`gc_pause_total_ms`(D-25 pause만)와 마지막 GC 뒤 힙 사용률 ‰을 원자 변수에 둔다. `stall_max_ms`는 `argos-watch` 틱의 (실제 − 예정) 최댓값 |
| 즉시 heartbeat | 단일 정지 ≥ 1,000ms의 GC 알림이나 틱 지연 ≥ 2,000ms를 보면 `argos-io` 루프에 heartbeat 작업을 넣는다(`early = true`, 초당 1회 상한, 큐잉만 하고 기다리지 않는다) |
| 재접속(10.2 보강) | 세션 스트림이 뜻밖에 끊기면(`REPLACED`·토큰 거부·`SERVER_SHUTDOWN{retry_after}` 제외) 0.5 → 1 → 2 → 4 → 8초(±20% 지터), 그 뒤 8초 간격을 10분, 이후 기존 30초 상한. `LIVENESS_TIMEOUT`도 같은 스케줄. 데이터 배치 백오프는 그대로 |
| 비용 | heartbeat 5초에 1건(약 100B), GC 알림당 원자 갱신 몇 개. 새 스레드 없음 |

### 20.4 설정 키 (15장에 더함)

| 키 | 타입 | 기본값 | 원격 | 설명 |
|---|---|---|---|---|
| `jdbc.leak.enabled` | bool | true | Y | JDBC 자원 추적 전체(킬 스위치). 꺼도 기존 SQL·DBC 계측은 그대로 |
| `jdbc.leak.held-threshold-ms` | int | 60000 | Y | CONNECTION_HELD_LONG 임계(5,000~3,600,000) |
| `jdbc.leak.capture-stack` | enum | `on-leak` | Y | `off` \| `on-leak` \| `sampled` |
| `jdbc.leak.commit-missing.enabled` | bool | true | Y | |
| `jdbc.leak.commit-missing.ignore-pools` | list | [] | Y | POOL 이름(≤ 32개) |
| `jdbc.leak.profile-per-minute` | int | 60 | Y | 자원 문제 트랜잭션 프로파일 강제 수집 상한 |
| `jdbc.fetch.excess-rows` | int | 10000 | Y | FETCH_EXCESS 임계(100~10,000,000) |
| `active.detail-min-ms` | int | 1000 | Y | 액티브 `step_detail`을 채우는 최소 단계 경과(0~60,000). 바인드 값은 이 키와 무관하게 `capture.sql-parameters`(원격 불가)가 정한다 |

`remote-config.allow` 기본값에 `jdbc.leak.*`·`jdbc.fetch.*`·`active.detail-min-ms`를 더한다(수집 범위를 넓히지 않는 키). 설정 키 스냅숏(`agent-config-keys.txt`, T-API-009)과 `docs/agent-config.md`를 함께 고친다.

### 20.5 결정과 미결

| ID | 결정 | 대안 | 선택 이유 |
|---|---|---|---|
| DSN-10-21 | 커넥션 반납은 `Connection.close()`를 깊이 제한 없이 표시만 하고, 판정은 `ConnTrack`이 붙은 객체(최외곽 대여 결과)에서만 | 최외곽 close만 계측 | 지연 핸들·라우팅 프록시가 안쪽 풀 커넥션을 중첩 호출로 닫으므로 최외곽만 보면 반납을 놓쳐 오탐이 된다 |
| DSN-10-22 | COMMIT_MISSING은 autocommit=false 관찰 + 쓰기 SQL + 반납까지 commit·rollback 없음, XA·JTA 제외 | 모든 autocommit=false 반납 | 읽기 전용·전역 트랜잭션 관리자 경로의 오탐 제거 |
| DSN-10-23 | 보유 시간 판정은 `argos-watch`가 표시만 하고 step 기록은 앱 스레드가 | 감시 스레드가 step 추가 | `StepBuffer`는 단일 작성자 |
| DSN-10-24 | 액티브 세부는 기존 volatile 쓰기 앞의 평범한 쓰기로 공개, 바인드·URL 렌더는 스냅샷 스레드 | 단계마다 문자열 생성 | 핫 경로 비용 0에 가깝게 |
| DSN-10-25 | 부분 프로파일은 명령으로 받는 근사 사본 | 주기 전송 | 필요한 순간에만 비용, 결과는 기존 명령 결과 암호화 경로 |

| # | 항목 | 가정 | 확인 방법 |
|---|---|---|---|
| U-21 | HikariCP가 반납 때 열린 Statement를 닫는 동작(STATEMENT_NOT_CLOSED가 풀 누수가 아닌 경우) | 닫는다. 그래도 코드 결함으로 경고 등급 기록 | 모듈 시험(Hikari·Tomcat·DBCP2) |
| U-22 | 풀 getter `isAutoCommit`·`getDefaultAutoCommit` 이름이 지원 범위에서 안정 | 안정(U-7과 같은 근거) | 모듈 시험 |
| U-23 | `StepBuffer` 성장 중 근사 사본이 앞부분을 잃지 않는지 | 잃지 않는다(이전 배열 앞부분이 유효) | 동시성 단위 시험(T-AG-118) |
| U-24 | OpenJ9 등 GC 알림 정보가 다른 JVM에서 `gc_pause_max_ms` 정확도 | HotSpot 계열 정확, 그 밖은 0(증거 없음)으로 남음 | 매트릭스 |
| U-25 | 프레임워크가 쓰기 SQL 뒤 의도적으로 롤백하는 패턴(시험용 롤백 등)이 COMMIT_MISSING 오탐을 만드는지 | 롤백을 부르면 오탐 아님. 풀이 대신 롤백하는 경로만 잡는다 | 도그푸딩 |
