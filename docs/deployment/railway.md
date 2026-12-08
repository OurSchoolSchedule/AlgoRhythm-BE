# Railway 클라우드 설정

Railway는 기능 테스트와 시연 환경으로 사용했습니다. Spring Boot API, MySQL, Redis를 같은 프로젝트에 두고 연결했습니다. 프론트엔드는 Vercel에서 배포하고 API 요청을 백엔드로 전달합니다.

기존 배포는 `AlgoRhythm-BE/develop` 기준입니다. 이 문서는 그 구성을 정리하고, 최종 통합 저장소의 `backend/`를 배포 소스로 사용할 때의 설정을 함께 설명합니다.

[BE README](../../README.md#배포-아키텍처) · [AWS 설정](aws.md) · [Figma Railway 구조도](https://www.figma.com/design/z7YbFRf6MpuJcMXeVz8em6?node-id=2-2)

## 1. 서비스 구성

| 서비스 | 역할 | 연결 |
| --- | --- | --- |
| Backend | Java 17 · Spring Boot API | 공개 HTTPS, MySQL·Redis 내부 연결 |
| MySQL | 학교·교사·수업·승인 이력·생성 작업 저장 | Backend에서 접근 |
| Redis | 이메일·패스키 인증 단계, 엑셀 검증본, AI 초안 | Backend에서 접근 |
| Vercel | React 프론트엔드 | `/api` 요청을 API 도메인으로 프록시 |

Redis는 `GETDEL`을 지원하는 버전이 필요합니다. 프로젝트에서는 Redis 7 계열로 검증했습니다.

Railway의 기존 환경 이름은 `production`이지만, 프로젝트에서는 테스트·시연 용도로 사용했습니다. 서비스 기동과 인증 성공 기록은 2026-11-24~27 기준입니다. 이 문서를 작성하면서 현재 서비스에 재배포하거나 실시간 상태를 재검사하지는 않았습니다.

## 2. 저장소 연결

| 항목 | 기존 BE 저장소 | 통합 저장소 설정 |
| --- | --- | --- |
| Repository | `OurSchoolSchedule/AlgoRhythm-BE` | `OurSchoolSchedule/AlgoRhythm` |
| Branch | `develop` | `main` |
| Root Directory | `/` | `/backend` |
| Dockerfile | `Dockerfile` | 저장소 기준 `backend/Dockerfile` |
| Watch Paths | BE 소스 전체 | `/backend/**` |
| 설정 상태 | 배포 이력 있음 | 통합 소스로 전환한 배포는 별도 확인 필요 |

Railway의 Backend 서비스에서 **Settings → Source**의 저장소·브랜치를 맞추고, **Root Directory**를 `/backend`로 지정합니다. Subtree 통합만으로 Railway의 연결 설정까지 바뀌지는 않습니다.

현재 저장소에는 `railway.toml`이나 `application-railway.yml`이 없습니다. 아래 설정은 Railway의 서비스 설정과 Variables를 기준으로 합니다.

## 3. 빌드와 실행

[현재 Dockerfile](../../Dockerfile)은 백엔드 루트에서 빌드하도록 작성돼 있습니다.

| 항목 | 현재 설정 |
| --- | --- |
| 빌드 이미지 | `gradle:8.7-jdk17` |
| 빌드 명령 | `gradle build -x test` |
| 실행 이미지 | `eclipse-temurin:17` |
| 시작 명령 | `java -jar app.jar` |
| 애플리케이션 포트 | `PORT`, 기본 8080 |

Dockerfile을 사용할 때 Railway의 Start Command는 비워 두고 이미지의 시작 명령을 사용합니다. 테스트는 이미지 빌드에서 제외되므로 별도로 확인해야 합니다.

**다음 재배포 전에 실행 JAR 선택을 확인합니다.** 현재 Dockerfile은 `build/libs/*.jar`를 한 파일로 복사합니다. Spring Boot의 실행 JAR와 일반 `plain` JAR가 함께 생성되면 복사 단계가 실패할 수 있으므로, 실행용 JAR만 선택하도록 빌드 구성을 확인한 뒤 이미지를 검증합니다. 이번 문서 작업에서는 Dockerfile 수정이나 이미지 재빌드를 수행하지 않았습니다. 과거 Railway 배포에서 사용한 builder가 현재 Dockerfile과 같았는지도 기록만으로 확정하지 않습니다.

## 4. 환경변수

아래 예시는 DB 서비스 이름을 `MySQL`, Redis 서비스 이름을 `Redis`로 둔 경우입니다. 다른 이름을 사용하면 `${{서비스명.변수명}}`의 서비스명을 실제 이름에 맞춰 변경합니다.

### 연결과 인증

Railway Backend 서비스의 Variables에 입력합니다. `<...>`는 실제 값으로 바꿉니다.

```dotenv
SPRING_DATASOURCE_URL=jdbc:mysql://${{MySQL.MYSQLHOST}}:${{MySQL.MYSQLPORT}}/${{MySQL.MYSQLDATABASE}}
SPRING_DATASOURCE_USERNAME=${{MySQL.MYSQLUSER}}
SPRING_DATASOURCE_PASSWORD=${{MySQL.MYSQLPASSWORD}}

REDISHOST=${{Redis.REDISHOST}}
REDISPORT=${{Redis.REDISPORT}}
REDISPASSWORD=${{Redis.REDISPASSWORD}}

JWT_SECRET=<32바이트 이상의 무작위 서명 키>
RESEND_API_KEY=<Resend 발송 키>
RESEND_FROM_EMAIL=<검증된 발신 도메인의 이메일 주소>

PASSKEY_ENVIRONMENT=production
DEV_LOGIN_ENABLED=false
PORT=8080

MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS=never
MANAGEMENT_ENDPOINT_HEALTH_SHOW_COMPONENTS=never
```

MySQL·Redis 서비스와 Backend는 같은 환경의 내부 연결을 사용합니다. JDBC URL의 TLS·인증 옵션은 선택한 MySQL 설정에 맞춥니다. Railway의 `mysql://...` 주소를 JDBC 주소에 그대로 넣지 않습니다.

현재 애플리케이션이 읽는 Redis 변수는 **`REDISHOST`, `REDISPORT`, `REDISPASSWORD`**입니다. 옛 EC2 설정의 `REDIS_HOST`, `REDIS_PORT`와 구분합니다.

`RESEND_API_KEY`와 `RESEND_FROM_EMAIL`은 시작 시 검증됩니다. 실제 메일 수신까지 확인하려면 발신 도메인의 인증과 발송 권한도 준비해야 합니다. 자세한 값 설정은 [이메일 발송 문서](../resend-email-verification.md)를 참고합니다.

헬스 응답의 상세 정보를 숨기는 두 변수는 이번 문서의 권장 설정입니다. 기존 클라우드에 이미 적용돼 있었다는 의미는 아닙니다.

### 선택 기능

| 변수 | 용도 |
| --- | --- |
| `OPENAI_API_KEY` | 규칙 해석으로 처리하지 못한 자연어 입력을 외부 모델로 해석 |
| `OPENAI_MODEL` | 모델 변경 시 사용. 기본값 `gpt-4o-mini` |
| `SCHOOL42_ADMIN_HASH`, `SCHOOL42_TEACHER_HASH` | School42 전용 접근 기능을 구성할 때 사용 |

OpenAI 키는 서버 기동의 필수값이 아닙니다. 키가 없으면 외부 모델을 이용하는 해석을 사용할 수 없습니다.

시연 초기화용 변수는 일반 배포의 기본값으로 넣지 않습니다. 로컬 `demo/local.yml`과 `demo/seed.sql`도 클라우드 공용 데이터베이스에 그대로 적용하지 않습니다.

## 5. 데이터베이스 준비

현재 프로젝트는 `db/migration/`에 SQL을 보관하지만, Flyway·Liquibase가 자동으로 적용하는 구조는 아닙니다. 기본 `application.yml`에도 이 파일들의 실행 목록이 없습니다.

현재 설정의 기본 테이블은 JPA의 `ddl-auto: update`로 준비하고, 기능별 SQL을 이어서 적용합니다. **새로운 빈 테스트 DB의 초기 구성**과 **기존 데이터가 있는 DB의 업데이트**를 구분합니다.

### SQL 적용 순서

[demo/local.yml](../../demo/local.yml)에 정의된 순서입니다. 각 파일은 [db/migration](../../src/main/resources/db/migration)에 있습니다.

| 순서 | 파일 |
| ---: | --- |
| 1 | `V20261122_01__school_load_and_schedule_versions.sql` |
| 2 | `V20261124_01__generation_and_lesson_operations.sql` |
| 3 | `V20261125_11__school_teacher_roster.sql` |
| 4 | `V20261125_21__passkey_auth.sql` |
| 5 | `V20261125_22__roster_import_preview.sql` |
| 6 | `V20261126_31__school_roster_names.sql` |
| 7 | `V20261127_41__roster_teaching_link.sql` |
| 8 | `V20261127_42__lesson_change_notification_target.sql` |
| 9 | `V20261127_43__term_class_teacher_role.sql` |
| 10 | `V20261127_44__public_cover_recipients.sql` |
| 11 | `V20261127_45__term_excluded_date.sql` |
| 12 | `V20261127_46__dated_public_cover.sql` |

새 테스트 DB에 앱 시작 시 SQL을 적용하려면 다음 변수를 사용합니다.

```dotenv
SPRING_JPA_HIBERNATE_DDL_AUTO=update
SPRING_JPA_DEFER_DATASOURCE_INITIALIZATION=true
SPRING_SQL_INIT_MODE=always
SPRING_SQL_INIT_ENCODING=UTF-8
SPRING_SQL_INIT_CONTINUE_ON_ERROR=false
```

`SPRING_SQL_INIT_SCHEMA_LOCATIONS`에는 다음 12개 경로를 한 줄로 입력합니다.

```dotenv
SPRING_SQL_INIT_SCHEMA_LOCATIONS=classpath:db/migration/V20261122_01__school_load_and_schedule_versions.sql,classpath:db/migration/V20261124_01__generation_and_lesson_operations.sql,classpath:db/migration/V20261125_11__school_teacher_roster.sql,classpath:db/migration/V20261125_21__passkey_auth.sql,classpath:db/migration/V20261125_22__roster_import_preview.sql,classpath:db/migration/V20261126_31__school_roster_names.sql,classpath:db/migration/V20261127_41__roster_teaching_link.sql,classpath:db/migration/V20261127_42__lesson_change_notification_target.sql,classpath:db/migration/V20261127_43__term_class_teacher_role.sql,classpath:db/migration/V20261127_44__public_cover_recipients.sql,classpath:db/migration/V20261127_45__term_excluded_date.sql,classpath:db/migration/V20261127_46__dated_public_cover.sql
```

공용 클라우드에는 `SPRING_SQL_INIT_DATA_LOCATIONS`로 데모 seed를 지정하지 않습니다. `demo/local.yml`에는 loopback 바인딩, 로컬 패스키, seed, Swagger 활성화도 들어 있으므로 파일 전체를 클라우드 설정으로 사용하지 않습니다.

신규 테스트 DB의 스키마 확인을 마친 뒤에는 `SPRING_SQL_INIT_MODE=never`로 바꾸고, 이후 SQL 적용 내역을 기록하는 운영 방식을 권장합니다. 이 값은 SQL 파일의 자동 실행만 끕니다. Hibernate의 `ddl-auto: update`까지 중지하는 설정은 아닙니다.

기존 DB는 적용 이력과 현재 스키마를 먼저 확인한 뒤 미적용 SQL만 순서대로 반영합니다. `SET`·`PREPARE`·`EXECUTE`가 들어 있는 파일은 전체를 같은 DB 연결에서 실행합니다. 테이블 존재뿐 아니라 열·인덱스·열거값 변경도 확인해야 합니다. 확인할 대상에는 `generation_job`, `dated_lesson`, `passkey_account`, `passkey_credential`, `school_teacher_roster`, `roster_import_preview`, `roster_teaching_link`, `term_class_teacher_role`, `term_excluded_date` 등이 있습니다.

## 6. 도메인과 헬스체크

| Railway 설정 | 값 |
| --- | --- |
| 공개 도메인 | `edu.rssolplan.com` 또는 새 테스트용 도메인 |
| Target Port | 위 예시에서는 8080 |
| Healthcheck Path | `/actuator/health` |
| 정상 응답 | HTTP 200, `status: UP` |

커스텀 도메인의 DNS 값은 Railway가 현재 표시하는 연결 값과 소유권 확인 값을 사용합니다. 과거 배포 기록의 CNAME을 새 서비스에 그대로 복사하지 않습니다.

Railway가 주입하는 `PORT`를 사용할 수도 있습니다. 이때 애플리케이션, 도메인의 Target Port, 헬스체크 포트를 일치시킵니다.

Railway의 헬스체크는 배포 시 새 버전을 활성화하기 전 확인입니다. 배포 이후의 지속적인 상태 감시는 별도로 구성합니다.

## 7. Vercel과 패스키

현재 프론트엔드의 [vercel.json](https://github.com/OurSchoolSchedule/AlgoRhythm/blob/main/frontend/vercel.json)은 아래 요청을 백엔드로 전달합니다.

| 요청 경로 | 목적지 |
| --- | --- |
| `/api/:path*` | `https://edu.rssolplan.com/api/:path*` |
| `/oauth2/:path*` | `https://edu.rssolplan.com/oauth2/:path*` |

프로덕션 FE는 같은 Origin으로 API를 요청합니다. API 도메인을 바꾸면 rewrite 목적지를 확인합니다. `VITE_API_BASE_URL`만 바꾸는 것으로 프로덕션 목적지가 변경되지는 않습니다.

패스키 설정은 브라우저에서 접속하는 FE 주소를 기준으로 합니다.

| `PASSKEY_ENVIRONMENT` | Origin |
| --- | --- |
| `production` | `https://ourschoolschedule.vercel.app` |
| `preview` | `https://algo-rhythm-git-fe-develop-sihyes-projects.vercel.app` |
| `local` | `http://localhost:5173` |

RP ID는 각 Origin의 호스트명입니다. 현재 매핑은 [PasskeyRealm](../../src/main/java/com/rssolplan/edu/domain/auth/passkey/PasskeyRealm.java)에 정의돼 있습니다. 임의의 새 FE 주소를 쓰려면 코드의 매핑도 변경해야 합니다.

BE를 AWS로 옮겨도 FE 주소가 같으면 패스키 RP ID는 그대로 유지합니다.

## 8. 배포 확인 순서

1. 저장소·브랜치·Root Directory와 이미지 빌드를 확인합니다.
2. DB·Redis 연결, SQL 적용 상태, Resend·JWT·패스키 설정을 확인합니다.
3. 배포가 성공한 뒤 **백엔드 주소**의 `/actuator/health`를 확인합니다.
4. Vercel 화면에서 인증 메일 수신 → 코드 확인 → 패스키 등록 → 재로그인을 확인합니다.
5. 별도 시연 데이터로 엑셀 검증 → 후보 생성 → 게시 → 보결·교환을 확인합니다.
6. 클라우드에서 개발용 토큰 발급이 차단되는지 확인합니다.

아래 도메인은 이번 배포에 연결한 API 주소로 바꿉니다. 새 테스트 도메인을 사용했다면 기존 서비스의 응답과 구분합니다.

```bash
curl --fail --show-error "https://<API_DOMAIN>/actuator/health"
```

헬스 응답만으로 이메일·패스키·편성 기능까지 검증됐다고 판단하지 않습니다. 통합 저장소로 소스를 바꾸는 배포는 위 과정을 다시 확인합니다.

## 참고 자료

- [프로젝트 배포 기록](https://app.notion.com/p/41dc6d23b917819ebe5ef80a5ddae10b)
- [Railway 모노레포 설정](https://docs.railway.com/deployments/monorepo)
- [Railway Dockerfile](https://docs.railway.com/builds/dockerfiles)
- [Railway 변수 참조](https://docs.railway.com/variables)
- [Railway 헬스체크](https://docs.railway.com/deployments/healthchecks)
- [Spring Boot 데이터베이스 초기화](https://docs.spring.io/spring-boot/3.5/how-to/data-initialization.html)
- [Spring Boot 실행 JAR 구성](https://docs.spring.io/spring-boot/3.5/gradle-plugin/packaging.html)
- [Redis GETDEL](https://redis.io/docs/latest/commands/getdel/)

구성 확인 기준: `AlgoRhythm/main@7bbda6e`. 클라우드의 실제 설정값과 상태는 재배포 시 확인합니다.
