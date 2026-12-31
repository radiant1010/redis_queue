# Redis 순차 작업 큐

[![Java CI](https://github.com/radiant1010/redis_queue/actions/workflows/ci.yml/badge.svg)](https://github.com/radiant1010/redis_queue/actions/workflows/ci.yml)

**앞 작업이 끝나야 다음 작업을 실행하는** Spring Boot 비동기 작업 큐입니다. 프로세스 강제 종료, Redis 연결 단절, 롤링 배포 중 인스턴스 겹침 상황에서도 작업을 유실하지 않고 순서대로 이어서 처리하는 데 초점을 맞췄습니다.

`Java 25`, `Spring Boot 4.2.1`, `Redis 6.2 (Lua)`, `Testcontainers`, `Micrometer`, `Prometheus`

![운영 대시보드: 큐 상태, DLQ 실패 코드와 재처리 가능 여부, 최근 작업](docs/dashboard.jpg)

| 검증 시나리오 | 결과 |
|---|---|
| 1,000건 처리 중 앱 프로세스 3회 강제 종료 | 유실 0건, 중복 저장 0건 |
| Redis 연결 단절 후 복구 | 재시작 없이 자동 재개 |
| 롤링 배포 중 인스턴스 2대 동시 기동 | 1대만 활성 처리, 작업 순서 유지 |
| 대기 10,000건 순차 처리 | 50.5초 (초당 198건), 등록 API p95 1.9ms |

## 배경

사내 데이터 연동에서 동기 API의 504 타임아웃과 DB 락 경합을 해결하며 적용한 순차 작업 큐 패턴을 운영 관점으로 다시 설계한 프로젝트입니다. 요청은 즉시 접수하고, 실제 처리는 큐별로 한 건씩 순서대로 수행합니다.

## 왜 Redis List인가

| 선택지 | 장점 | 이 문제에서 고르지 않은 이유 |
|---|---|---|
| **Redis List + Lua** (선택) | 기존 Redis 인프라를 그대로 쓰고, 상태 변경(State Transition)을 한 번에 원자적으로 처리 | - |
| Redis Streams | Consumer Group, 미확인 메시지 추적 | 그룹 내 Consumer를 늘리면 순서가 깨져 결국 Consumer를 하나로 제한해야 함 |
| RabbitMQ | 재시도, DLQ, ACK 내장 | 순차 큐 하나를 위해 별도 브로커를 새로 운영해야 함 |
| Kafka | 파티션 키 단위 순서 보장과 수평 확장 | 처리량이 병목이 아니고 브로커 운영 비용이 가장 큼 |

## 처리 흐름

```mermaid
flowchart LR
    A[작업 등록] --> B[Pending]
    B -->|Lease 보유 인스턴스만| C[Processing]
    C --> D[Handler]
    D -->|성공| E[완료, 작업 데이터 삭제]
    D -->|최종 실패| F[DLQ]
    F -->|수동 재처리, 영구 실패 제외| B
    C -.->|강제 종료, 연결 단절| B
```

## 핵심 설계

### 1. 상태 변경은 Lua 한 번으로, 검증은 쓰기 전에

작업의 상태가 변경될 때 목록, 메타데이터, 작업 데이터(Staging), 만료 예약, 집계가 함께 바뀝니다. 여러 명령으로 나눠 호출하면 중간 장애 시 상태가 어긋나므로 [workflow.lua](src/main/resources/queue/workflow.lua) 한 번의 실행으로 처리합니다.

Redis Lua 스크립트는 실행 중 오류가 나도 이전 쓰기를 자동 롤백하지 않습니다. 그래서 키 타입, 현재 상태, 작업이 있어야 할 큐에 있는지, 이후 쓰기에 필요한 필드까지 먼저 검증하고 어긋나면 아무것도 쓰지 않고 중단합니다.

### 2. 롤링 배포로 인스턴스가 겹쳐도 한 곳에서만 처리

롤링 배포 중에는 서버를 한 대만 운영해도 잠시 두 대가 동시에 뜹니다. [QueueJobConsumer](src/main/java/com/test/redis/demo/queue/consumer/QueueJobConsumer.java)는 Redis Lease(만료 시간이 있는 소유권 락)를 확보한 인스턴스에서만 작업을 가져오고, 나머지는 `STANDBY`로 대기합니다.

Lease만으로는 GC 정지 등으로 지연된 인스턴스의 뒤늦은 완료 처리를 막을 수 없습니다. 그래서 상태 변경을 수행하는 Lua 안에서 Lease 소유자를 다시 확인하고, Lease를 잃은 인스턴스의 요청은 거부합니다.

### 3. Redis보다 먼저 멈추는 종료 순서

작업 처리 중에 Redis 연결이 먼저 닫히면 완료 기록이 누락됩니다([이슈 #1](https://github.com/radiant1010/redis_queue/issues/1)). [JobConsumerExecutor](src/main/java/com/test/redis/demo/queue/consumer/executor/JobConsumerExecutor.java)는 `SmartLifecycle` 종료 단계 중 가장 먼저 멈춥니다. 진행 중 작업 완료를 45초, 취소 후 정리를 5초 기다리며, 합이 Spring 종료 제한 시간 60초보다 짧지 않으면 기동 시 설정 오류로 차단합니다.

취소를 무시하고 뒤늦게 성공을 반환한 작업은 완료 처리하지 않고 `Processing`에 남겨 재시작 시 복구합니다.

### 4. 순서를 지키는 복구와 중복 저장 방지

중단된 작업은 일반 등록(`LPUSH`)과 반대쪽 끝(`RPUSH`)에 넣어 대기 중인 작업보다 먼저 실행합니다. DB 커밋 직후 Redis 완료 처리 전에 프로세스가 죽으면 같은 작업이 재실행됩니다. [UserWriter](src/main/java/com/test/redis/demo/user/service/UserWriter.java)는 업무 데이터와 처리 이력(`processed_job`)을 한 트랜잭션으로 저장해, 다시 실행돼도 DB에는 한 번만 반영합니다.

### 5. 장애와 개인정보 격리

- 상태 점검과 Webhook 알림은 큐와 별도 스레드에서 실행해, 알림이 지연돼도 작업 처리에 영향을 주지 않습니다.
- 운영 토큰이 없으면 API를 열지 않고 503으로 차단하며, 토큰은 상수 시간(`MessageDigest.isEqual`)으로 비교합니다.
- API, 알림, 기본 로그에는 실패 코드만 남기고 사용자가 제출한 값은 남기지 않습니다.
- 실패 코드마다 재처리 가능 여부(`retryable`)를 기록해, 데이터 오류나 4xx처럼 다시 실행해도 실패할 작업은 재처리를 막습니다.
- DLQ 작업 데이터는 30일 보존하며, 영구 실패와 중복 재처리, 시도 횟수 초과는 409로 거부합니다.

## 장애 시나리오 재현 및 해결

기본 기능 테스트 통과 후 프로세스 강제 종료, Redis 네트워크 단절, 이중 기동 같은 장애 상황을 인위적으로 재현해 발견하고 수정한 문제입니다. 모두 [재현 테스트](src/test/java/com/test/redis/demo/queue/QueueReliabilityIntegrationTest.java)로 검증합니다.

| 재현한 장애 | 원인 | 해결 |
|---|---|---|
| 1,000건 처리 중 강제 종료 시 Redis에는 완료, DB에는 누락 (1회 64건, 3회 166건) | H2 기본 설정(`WRITE_DELAY`)으로 커밋을 디스크에 지연 기록 | 커밋마다 즉시 디스크 기록(`WRITE_DELAY=0`) |
| Redis 연결 일시 단절 후 복구돼도 큐가 영구 정지 | 연결 오류와 데이터 오류를 구분하지 않고 Consumer를 중지 | 연결 오류는 `RECONNECTING` 자동 재시도, 데이터 오류만 중지 |
| 롤링 배포 겹침 시 같은 작업 동시 실행 및 새 인스턴스 정지 | 기동 직후 실행 중인 `Processing` 작업까지 무조건 복구 | Lease와 Lua 소유자 검증 도입 |

## 테스트와 성능 측정

전체 테스트는 69개이며, 그중 54개는 Testcontainers 실제 Redis 환경에서 검증합니다.

| 항목 | 1,000건 | 10,000건 |
|---|---|---|
| 등록 API 응답 p50 / p95 / p99 | 1.8 / 2.4 / 3.5 ms | 1.5 / 1.9 / 2.4 ms |
| 작업 단건 실행 p50 / p95 / p99 | 2 / 3 / 3 ms | 2 / 3 / 3 ms |
| 대기 작업 전체 처리 시간 | 5.2초 (초당 192건) | 50.5초 (초당 198건) |
| 대기 작업 Redis 메모리 사용량 | 0.6 MB | 6.5 MB |

작업을 모두 등록한 뒤 Consumer를 켜서 측정했습니다. 순차 큐에서 대기 시간은 앞에 쌓인 작업 수에 비례하므로 실행 시간과 나눠 확인했습니다. Handler는 DB 저장만 수행하므로 실제 운영 처리량은 연동 대상 시스템의 응답 시간에 좌우됩니다.

개선 전 처리량은 초당 129건이었습니다. `BLMOVE` 같은 blocking 명령은 호출할 때마다 전용 연결을 새로 열어 작업 수만큼 연결 비용이 발생하는 것이 원인이었습니다. 쌓인 작업은 공유 연결을 쓰는 `LMOVE`로 바로 가져오고, 큐가 비었을 때만 `BLMOVE`로 대기하도록 바꿔 초당 198건으로 개선했습니다.

> 로컬 단일 환경(Docker Redis 6.2, 파일 H2) 기준 측정값이며 `./gradlew benchmark`로 재현할 수 있습니다.

## 실행

JDK 25와 실행 중인 Docker가 필요합니다.

```powershell
# Windows
.\scripts\run-demo.bat
```

```sh
# macOS / Linux
./scripts/run-demo.sh
```

<http://127.0.0.1:8080>을 열고 토큰 `dev-token`을 입력하면 작업 등록부터 DLQ 재처리까지 바로 확인할 수 있습니다. 기본 모드에서 Redis는 실제로 사용하고, 외부 호출과 메일은 로그로 대체합니다. DB 저장까지 보려면 `database`, 전체 테스트는 `test`를 인자로 넘깁니다.

## 한계와 확장 방향

- **순서는 실행 순서 기준입니다.** 앞 작업이 최종 실패하면 DLQ로 보내고 다음 작업을 진행합니다. 선행 작업 성공 여부에 따라 후속 작업을 중단해야 하는 도메인이라면 실패 시 큐를 멈추는 정책이 필요합니다.
- **처리량은 인스턴스를 늘려도 그대로입니다.** 큐당 한 건씩 처리하는 Active-Standby 구조입니다. 처리량을 확장하려면 순서가 필요한 단위(예: 조직 ID)로 큐를 나누고 큐마다 Consumer를 하나씩 두거나, 규모가 더 커지면 같은 키를 Kafka 파티션 키로 옮길 수 있습니다.
- **중복 방지가 보장되는 범위는 DB 저장까지입니다.** 외부 HTTP 호출이나 메일은 복구 시 재실행될 수 있어 연동 대상 서비스에서 `jobId` 기반 중복 방지가 필요합니다.
- **Handler 자체 실행 시간 제한은 두지 않았습니다.** 끝나지 않는 작업은 뒤 작업을 모두 막으므로 외부 연동 호출에 타임아웃을 반드시 설정해야 합니다.
- standalone Redis 기준이며, Redis 자체 장애 시 데이터 보호는 AOF 설정 범위를 따릅니다.

세부 설정, 운영 API, 보존 정책, 장애별 동작은 [운영 가이드](docs/operations.md)에 정리했습니다.
