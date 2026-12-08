# 우리학교시간표 · Backend

[![Java 17](https://img.shields.io/badge/Java-17-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white)](build.gradle)
[![Spring Boot 3.5.5](https://img.shields.io/badge/Spring%20Boot-3.5.5-6DB33F?style=for-the-badge&logo=springboot&logoColor=white)](build.gradle)
[![Gradle Wrapper 8.14.3](https://img.shields.io/badge/Gradle%20Wrapper-8.14.3-02303A?style=for-the-badge&logo=gradle&logoColor=white)](gradle/wrapper/gradle-wrapper.properties)

우리학교시간표의 백엔드 서버입니다.
교사·과목·학급별 시수를 검증하고 시간표 후보를 생성합니다. 게시한 시간표를 기준으로 보결 요청과 수업 교환을 처리하며, 교사의 응답과 관리자 승인을 거쳐 변경사항을 반영합니다.

[프로젝트 소개](https://github.com/OurSchoolSchedule/AlgoRhythm#readme) · [프론트엔드](https://github.com/OurSchoolSchedule/AlgoRhythm/blob/main/frontend/README.md) · [BE 개발 저장소](https://github.com/OurSchoolSchedule/AlgoRhythm-BE/tree/develop)

## 주요 기능

| 기능 | 내용 |
| --- | --- |
| 인증·인가 | 이메일 인증, 패스키 등록·로그인, JWT, 학교·역할별 접근 권한 |
| 학교·교사 관리 | 학교 가입 신청·승인·거절, 교사 명부 등록, 가입 계정과 명부 연결 |
| 엑셀 검증 | 교사·과목·학급별 시수 확인, 행·열 단위 오류 안내 |
| 시간표 생성 | 필수 조건을 만족하는 후보 1~4개 생성, 교사 희망·기피 조건 평가 |
| 시간표 게시 | 선택한 후보를 게시하고 학기 중 날짜별 수업 생성 |
| 보결·교환 | 지정 요청·공개 보결 모집·1:1 교환, 교사 응답 후 관리자 승인 |
| 보결 이력 | 금학기·이전학기 확정 보결 횟수 제공 |
| AI 도우미 | 자연어로 시간표 조회와 보결·교환 업무 시작 |

## 기술 스택

| 구분 | 기술 |
| --- | --- |
| 언어·프레임워크 | Java 17, Spring Boot 3.5.5 |
| 빌드 | Gradle Wrapper 8.14.3 |
| 데이터베이스 | [![MySQL](https://img.shields.io/badge/MySQL-4479A1?style=flat-square&logo=mysql&logoColor=white)](src/main/resources/application.yml) · Spring Data JPA, JDBC |
| 임시 데이터 | [![Redis](https://img.shields.io/badge/Redis-DC382D?style=flat-square&logo=redis&logoColor=white)](src/main/resources/application.yml) |
| 인증·인가 | [![Spring Security](https://img.shields.io/badge/Spring%20Security-6DB33F?style=flat-square&logo=springsecurity&logoColor=white)](src/main/java/com/rssolplan/edu/global/config/SecurityConfig.java) [![JWT](https://img.shields.io/badge/JWT-000000?style=flat-square&logo=jsonwebtokens&logoColor=white)](src/main/java/com/rssolplan/edu/global/config/JwtTokenProvider.java) [![WebAuthn](https://img.shields.io/badge/WebAuthn-2563EB?style=flat-square)](src/main/java/com/rssolplan/edu/domain/auth/passkey/PasskeyRealm.java) |
| 엑셀 처리 | [![Apache POI](https://img.shields.io/badge/Apache%20POI-D22128?style=flat-square&logo=apache&logoColor=white)](build.gradle) |
| 이메일 | [![Resend](https://img.shields.io/badge/Resend-000000?style=flat-square&logo=resend&logoColor=white)](docs/resend-email-verification.md) · HTTP API |
| 자연어 해석 | 규칙 기반 해석, [![OpenAI API](https://img.shields.io/badge/OpenAI%20API-412991?style=flat-square)](src/main/resources/application.yml) |
| API 문서 | [![OpenAPI](https://img.shields.io/badge/OpenAPI-3B8739?style=flat-square&logo=swagger&logoColor=white)](#로컬-실행) |
| 테스트 | [![JUnit 5](https://img.shields.io/badge/JUnit%205-25A162?style=flat-square&logo=junit5&logoColor=white)](src/test/) · Spring Boot Test |
| 컨테이너 | [![Docker](https://img.shields.io/badge/Docker-2496ED?style=flat-square&logo=docker&logoColor=white)](Dockerfile) |

## 시간표 생성

**시수표 업로드 → 검증 → 후보 생성 → 비교 → 게시**

1. 교사·과목·학급 명부와 학기 정보를 등록합니다.
2. 엑셀 시수표를 검증하고 학년별 월~금 마지막 교시를 설정합니다.
3. 교사의 불가·희망·기피 교시를 반영해 생성을 요청합니다.
4. 생성 상태와 후보별 배치를 확인합니다.
5. 관리자가 후보와 적용일을 선택해 게시합니다.

편성 엔진은 간선 색칠로 초기 배치를 구한 뒤, CSP 기반 백트래킹과 가지치기로 후보를 탐색합니다. 후보를 채택할 때는 원본 시수, 교사·학급의 동시간 중복, 불가 교시, 학년별 운영 범위를 다시 검사합니다.

| 평가 기준 | 우선 비교하는 항목 |
| --- | --- |
| `BALANCED` | 희망 충족 수 → 희망이 하나도 반영되지 않은 교사 수 → 기피 충족 수 |
| `MIN_TEACHER_GAPS` | 교사 공강 수 |
| `PREFER_WANTS` | 희망 충족 수 → 기피 충족 수 |

탐색 예산은 60초입니다. 입력 조건과 탐색 결과에 따라 유효 후보를 1~4개 반환하며, 조건상 불가능한 경우와 제한 시간 내 후보를 찾지 못한 경우를 구분합니다.

생성 요청은 작업 ID를 반환합니다. 작업 상태·입력·결과는 MySQL에 저장하며, 화면의 진행률은 시간 예산을 기준으로 계산한 예상값입니다.

## 보결·교환 처리

**요청·모집 → 교사 수락·지원 → 관리자 승인 → 날짜별 수업 반영**

보결은 지정 교사에게 요청하거나 공개 모집으로 진행합니다. 1:1 교환은 실제 두 수업을 선택하고 상대 교사의 응답을 받습니다.

승인 시 요청과 수업의 버전, 교사·학급의 시간 충돌을 다시 확인합니다. 이미 변경된 수업에 대한 요청은 `409 Conflict`로 안내하고, 같은 승인 요청의 재전송은 멱등성 키로 중복 반영을 방지합니다.

금학기·이전학기 확정 보결 횟수를 함께 제공해 관리자가 승인할 때 참고할 수 있도록 했습니다.

## 인증과 AI 도우미

이메일 인증 후 패스키를 등록하거나 기존 패스키로 로그인할 수 있습니다. 다른 기기에서도 이메일 재인증을 통해 새 패스키를 추가할 수 있습니다. 현재 허용 이메일 도메인은 `ewha.ac.kr`, `gmail.com`입니다.

자연어 입력은 서버의 규칙으로 먼저 해석하고, 추가 해석이 필요한 경우 OpenAI API를 호출합니다. 변경 작업은 미리보기와 사용자 확인을 거친 뒤 서버에서 다시 검증합니다. 시간표 편성은 제약 탐색 엔진이 담당합니다.

## 배포 아키텍처

[![Railway: Test & Demo](https://img.shields.io/badge/Railway-Test%20%26%20Demo-0B0D0E?style=flat-square&logo=railway&logoColor=white)](docs/deployment/railway.md)
[![AWS: Infra Tested (2026-11-29)](https://img.shields.io/badge/AWS-Infra%20Tested%20%282026--11--29%29-232F3E?style=flat-square)](docs/deployment/aws.md)

테스트 환경에서는 Railway를 사용했습니다. 이후 가용성을 고려해 AWS 도입을 준비했고, 서울 리전에 인프라를 구축해 연결 테스트를 마쳤습니다.

| 환경 | 목적 | 구성 |
| --- | --- | --- |
| Railway | 기능 테스트와 시연 | Spring Boot, MySQL, Redis |
| AWS | 인프라 구축과 연결 검증 | ALB·ACM, EC2·Docker, RDS MySQL, ElastiCache for Valkey |
| AWS 확장안 | 가용성 개선 | 다중 AZ 앱 서버, RDS Multi-AZ, Valkey 복제본·자동 장애 전환 |

### Railway 테스트 환경

프론트엔드는 Vercel에서 배포하고, API 요청은 `edu.rssolplan.com`을 통해 Railway로 전달합니다. MySQL에는 업무 데이터를, Redis에는 이메일·패스키 인증 단계와 검증본·AI 초안을 저장합니다.

```mermaid
flowchart TD
    User["교사 · 관리자"] -->|"HTTPS"| Web["Vercel · React"]
    Web -->|"/api 프록시"| API

    subgraph Railway["Railway 테스트 환경"]
        API["Spring Boot API · 편성 실행기"]
        DB[("MySQL")]
        Redis[("Redis")]
        API -->|"업무 데이터 · 생성 작업"| DB
        API -->|"인증 단계 · 임시 데이터"| Redis
    end

    API -->|"인증 메일"| Mail["Resend"]
    API -.->|"추가 자연어 해석"| AI["OpenAI"]
```

기존 테스트 환경은 `AlgoRhythm-BE/develop`에서 배포했습니다. 통합 저장소를 배포 소스로 사용하려면 Railway의 저장소 연결과 Root Directory를 `/backend`로 변경해야 합니다.

### AWS 구축 및 연결 검증

AWS에서는 HTTPS 진입점, 애플리케이션 호스트, 데이터베이스와 캐시를 분리했습니다. ALB가 HTTPS를 종료하고, EC2의 8080 포트로 요청을 전달하는 구성입니다. RDS·Valkey는 격리 서브넷에 두고 EC2 보안 그룹에서만 접근하도록 설정했습니다.

아래는 **2026-11-29 구축 당시의 인프라**입니다. ALB에서 EC2 앱으로 이어지는 점선은 첫 애플리케이션 릴리스 후 사용할 경로입니다.

```mermaid
flowchart TD
    Client["검증 클라이언트"] -->|"DNS 우회 HTTPS"| ALB

    subgraph AWS["AWS 서울 리전"]
        subgraph Public["퍼블릭 서브넷 · 2개 AZ"]
            ALB["ALB · ACM 인증서"]
            EC2["EC2 1대 · Docker 호스트"]
        end
        subgraph Data["격리 데이터 서브넷"]
            DB[("RDS MySQL · Single-AZ")]
            Cache[("Valkey · 단일 노드")]
        end
        ALB -.->|"앱 릴리스 후 HTTP 8080"| EC2
        EC2 -->|"TLS 3306"| DB
        EC2 -->|"TLS 6379 · AUTH"| Cache
        SSM["Systems Manager"] -->|"호스트 관리"| EC2
    end
```

ALB 인증서, EC2의 SSM·Docker 상태, RDS TLS 연결, Valkey의 TLS·인증 설정을 확인했습니다. 검증 당시 운영 트래픽은 Railway가 처리했고, AWS 앱 릴리스와 DNS 전환은 후속 단계로 남겼습니다. AWS 테스트 리소스는 검증 후 정리했습니다.

가용성을 높이는 확장안은 앱 서버를 서로 다른 AZ에 배치하고, RDS Multi-AZ와 Valkey 복제본·자동 장애 전환을 적용하는 구성입니다. Figma의 다중 AZ·독립 워커 그림도 이 확장안에 해당합니다.

- [Railway 클라우드 설정](docs/deployment/railway.md)
- [AWS 클라우드 설정과 검증 범위](docs/deployment/aws.md)
- [Figma 배포 아키텍처](https://www.figma.com/design/z7YbFRf6MpuJcMXeVz8em6?node-id=2-200)

## 코드 구성

아래 `domain/`은 `src/main/java/com/rssolplan/edu/domain/` 기준입니다.

| 위치 | 내용 |
| --- | --- |
| `domain/auth/` | 이메일 인증, JWT, 패스키 |
| `domain/roster/` | 교사 명부와 학교 소속 연결 |
| `domain/schedule/` | 시수 검증, 후보 생성, 게시, 보결·교환 |
| `domain/voicecommand/` | 자연어 해석과 업무 실행 |
| `src/main/resources/db/migration/` | 기능별 SQL |
| `src/test/` | 단위·통합 테스트 |
| `demo/` | 로컬 실행 설정과 시연 데이터 |
| `docs/` | API와 기능별 문서 |

학교·학기·수업·승인 이력과 생성 결과는 MySQL에 저장합니다. Redis에는 엑셀 검증본, AI 초안, 패스키 인증 단계처럼 만료 시간이 있는 데이터를 보관합니다.

## 로컬 실행

JDK 17과 Docker Desktop을 준비합니다. 아래 명령은 Windows PowerShell 기준이며, `gradlew`와 `build.gradle`이 있는 백엔드 루트에서 실행합니다. `AlgoRhythm-BE`에서는 저장소 루트이고, 통합 저장소 `AlgoRhythm`에서는 먼저 `cd backend`로 이동합니다.

### 1. MySQL·Redis 실행

```powershell
$env:DEMO_DB_PASSWORD = Read-Host "로컬 데모 DB 비밀번호"
docker compose -f demo/compose.yml up -d --wait
```

MySQL은 `33306`, Redis는 `36379` 포트를 사용합니다. 기존 데이터 볼륨을 다시 사용할 때는 처음 설정한 비밀번호를 입력합니다.

### 2. 서버 실행

```powershell
.\demo\local.ps1 serve -DevLogin
```

- 서버: `http://localhost:8080`
- Swagger UI: `http://localhost:8080/swagger-ui/index.html`

Swagger의 **Servers에서 `http://localhost:8080`을 선택**합니다. 개발용 토큰은 `POST /api/auth/dev-token`으로 발급합니다. 계정과 API 요청 예시는 [로컬 시연 가이드의 2장부터](demo/README.md#2-시연-계정과-파일) 참고합니다.

개발용 토큰 발급이 필요하지 않으면 `-DevLogin`을 제외합니다.

```powershell
.\demo\local.ps1 serve
```

로컬 설정은 기본 테이블 생성 후 지정된 SQL과 시연 데이터를 적용합니다. 별도 환경에서는 필요한 SQL과 적용 순서를 확인해야 합니다.

### 로컬 시연 시 확인할 점

- 기본 `@example.invalid` 계정은 Swagger API 시연용입니다. 웹 로그인 화면의 허용 도메인과 다릅니다.
- `local.ps1`은 Resend·OpenAI 키를 시연용 값으로 설정합니다. 실제 이메일 발송·외부 AI 호출은 별도 실행 설정이 필요합니다.
- 로컬 패스키 설정은 `http://localhost:5173`을 기준으로 합니다.

## 주요 환경변수

| 변수 | 용도 |
| --- | --- |
| `SPRING_DATASOURCE_URL` | MySQL JDBC 주소 |
| `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | MySQL 계정·비밀번호 |
| `REDISHOST`, `REDISPORT`, `REDISPASSWORD` | Redis 연결 |
| `JWT_SECRET` | JWT 서명 키 |
| `RESEND_API_KEY`, `RESEND_FROM_EMAIL` | 인증 메일 발송 |
| `OPENAI_API_KEY` | 외부 자연어 해석 |
| `PASSKEY_ENVIRONMENT` | 패스키 실행 환경 |
| `PORT` | 서버 포트. 기본값 8080 |

전체 설정은 [application.yml](src/main/resources/application.yml), 로컬 설정은 [demo/local.yml](demo/local.yml)을 참고합니다. 비밀번호와 API 키는 환경변수로 관리합니다.

## 테스트

로컬 서버를 종료한 뒤 MySQL·Redis는 실행 상태로 두고, 백엔드 루트에서 실행합니다. 새 PowerShell 창을 사용한다면 같은 `DEMO_DB_PASSWORD`를 다시 설정합니다.

```powershell
.\demo\local.ps1 test
Invoke-Item .\build\reports\tests\test\index.html
```

별도 `algorhythm_test` DB에서 인증·명부·패스키·게시·승인 통합 테스트와 편성 성능 시험을 실행합니다. 기본 Gradle 테스트만 실행하면 환경변수로 제어되는 통합·성능 시험은 제외될 수 있습니다.

## 관련 문서

- [시간표 게시·보결·교환 API](docs/m3-frontend-api.md)
- [시간표 후보 생성과 알고리즘](docs/m2-schedule-candidates.md)
- [엑셀 시수표 검증과 DB 적용](sql/m1-load-import.md)
- [교사 명부 API](docs/be-r1-roster-api.md)
- [명부 일괄 등록](docs/be-r2-roster-import.md)
- [이메일 발송 설정](docs/resend-email-verification.md)
- [로컬 시연·검증](demo/README.md)

## 구현 범위

현재 편성 단위는 한 교사·한 학급·한 과목의 1교시 수업입니다. 학생별 선택과목 시간표, 분반·합반, 전용 교실, 연강, 교사 이동 시간은 편성 조건에 포함하지 않습니다.
