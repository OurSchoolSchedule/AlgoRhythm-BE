# AWS 클라우드 설정

Railway에서 기능 테스트와 시연을 진행한 뒤, 가용성을 고려해 AWS 도입을 준비했습니다. 서울 리전에 ALB, EC2, RDS MySQL, ElastiCache for Valkey를 구축하고 네트워크·TLS 연결을 확인했습니다.

이 문서는 **2026-11-29에 테스트한 구성**, 재구성에 필요한 설정, 이후 가용성 확장안을 정리합니다. 당시 운영 트래픽은 Railway가 처리했으며, AWS 앱 릴리스와 DNS 전환은 후속 단계였습니다. 테스트 리소스는 같은 날 정리했습니다.

[BE README](../../README.md#배포-아키텍처) · [Railway 설정](railway.md) · [Figma AWS 구축도](https://www.figma.com/design/z7YbFRf6MpuJcMXeVz8em6?node-id=2-66) · [Figma 확장안](https://www.figma.com/design/z7YbFRf6MpuJcMXeVz8em6?node-id=2-200)

## 1. 테스트한 인프라

| 구분 | 구축 당시 설정 |
| --- | --- |
| 리전·AZ | 서울 `ap-northeast-2`, `2a`·`2c` |
| 네트워크 | 퍼블릭·격리 서브넷 각각 2개, NAT Gateway 없음 |
| ALB | Internet-facing, HTTP 80 → HTTPS 443 |
| HTTPS | 서울 리전 ACM 인증서, `edu.rssolplan.com` 호스트 규칙 |
| 대상 그룹 | EC2 instance, HTTP 8080, `/actuator/health`, 정상 코드 200 |
| EC2 | Amazon Linux 2023 x86_64, `t3.small` 1대, 암호화 gp3 24GiB |
| 호스트 관리 | SSM, Docker, AWS CLI, RDS CA 신뢰 저장소 |
| RDS | MySQL 8.4.9, `db.t4g.micro`, Single-AZ, 암호화 gp3 20GiB, 백업 7일 |
| ElastiCache | Valkey 7.2.6, `cache.t4g.micro` 1노드, cluster mode disabled |
| 캐시 보안 | TLS·AUTH·저장 암호화, primary endpoint 사용 |
| 이미지 | Private ECR, 불변 태그, digest 기준 배포 구성 |
| 배포 권한 | GitHub OIDC 역할, EC2 인스턴스 역할 |
| 런타임 설정 | Secrets Manager JSON |
| S3 | 비공개 CDK 배포 자산 보관 |

EC2는 NAT Gateway 없이 외부 API를 호출할 수 있도록 퍼블릭 IPv4를 사용했습니다. 인바운드는 ALB 보안 그룹의 8080만 허용했습니다. RDS·Valkey는 인터넷 경로가 없는 서브넷에 배치했습니다.

S3는 CDK 배포 자산을 보관하는 용도였습니다. 현재 앱의 엑셀 업로드 원본을 S3에 저장하는 기능으로 설명하지 않습니다.

### 네트워크와 보안 그룹

| 출발지 | 목적지 | 포트·조건 |
| --- | --- | --- |
| 인터넷 | ALB | TCP 80·443, 80은 443으로 전환 |
| ALB 보안 그룹 | EC2 보안 그룹 | TCP 8080 |
| EC2 보안 그룹 | RDS 보안 그룹 | TCP 3306, TLS |
| EC2 보안 그룹 | Valkey 보안 그룹 | TCP 6379, TLS·AUTH |
| EC2 | AWS 서비스·Resend·OpenAI | HTTPS 443 |
| 관리자 | EC2 | SSM 사용 |

ALB가 2개 AZ를 사용해도 앱·DB·캐시가 각각 한 대이면 각 계층의 장애 전환 구성이 완성되는 것은 아닙니다. 다중 AZ 확장은 아래 9장에 별도로 정리했습니다.

## 2. 소스 위치와 통합 준비

AWS 배포 설정은 기존 BE 저장소의 별도 브랜치에 있습니다.

| 원본 | 확인한 커밋 | 주요 파일 |
| --- | --- | --- |
| [deploy/aws](https://github.com/OurSchoolSchedule/AlgoRhythm-BE/tree/10cc4f39461cb200dc8a3a9b8c144e30acd05eb3) | `10cc4f3` | AWS 프로필, Dockerfile, OIDC·SSM 릴리스 |
| [infra/cdk-aws](https://github.com/OurSchoolSchedule/AlgoRhythm-BE/tree/d7bf82f7e198666ff4d063fb6cf3293ea31e5e50/infra/cdk) | `d7bf82f` | CDK 인프라 정의와 검증 |

현재 통합 저장소의 `main@7bbda6e`에는 `backend/src/main/resources/application-aws.yml`, `backend/deploy/aws/`, `backend/infra/cdk/`가 없습니다. AWS 문서 추가와 배포 구현의 이관은 별도 작업입니다.

최종 코드를 AWS로 배포할 때는 기존 앱 소스를 오래된 배포 브랜치로 바꾸지 않고, 배포 설정을 최신 통합 코드에 맞춥니다.

| 확인할 부분 | 통합 시 기준 |
| --- | --- |
| AWS 프로필·스키마 확인 SQL | 최종 엔티티와 12개 기능 SQL을 기준으로 대조 |
| Docker 빌드 | `backend/` 컨텍스트와 실행용 JAR를 명확히 선택 |
| 릴리스 스크립트·CDK | `backend/deploy/aws/`, `backend/infra/cdk/`를 기준으로 경로 조정 |
| GitHub workflow | 통합 저장소 루트의 `.github/workflows/`에서 실행 |
| OIDC trust | 통합 저장소와 `aws-production` Environment 기준 |
| GitHub 환경 변수 | 새 스택의 Outputs 사용 |

기존 CDK 소스는 `AlgorhythmBackend`와 AZ 자동 선택을 사용합니다. 실제 테스트는 AZ 선택 오류를 조정해 `2a`·`2c`를 지정한 `AlgorhythmBackendSeoul`로 생성했습니다. 원본 CDK가 당시 실제 배포 템플릿과 완전히 같은 상태는 아니므로, 재구성 전에 스택 이름·AZ·기존 리소스 참조를 대조합니다.

## 3. 인프라 준비 순서

1. 서울 리전의 ACM에 API 도메인을 포함한 인증서를 준비하고 DNS 검증을 완료합니다.
2. GitHub OIDC 공급자와 배포 역할을 준비합니다. 대상 저장소·Environment로 trust를 제한합니다.
3. Secrets Manager의 런타임 JSON에 캐시 AUTH 토큰을 준비합니다. 인프라 생성과 앱 실행에 같은 토큰을 사용합니다.
4. 2개 AZ의 VPC·서브넷·보안 그룹, ALB, EC2, RDS, Valkey를 구성합니다.
5. EC2의 SSM·Docker 상태, RDS 신뢰 저장소, DB·캐시 연결을 확인합니다.
6. DB 스키마·데이터를 준비하고 앱 계정과 런타임 설정을 완성합니다.
7. 앱을 릴리스하고 기능 확인을 마친 뒤 API 도메인의 전환 여부를 결정합니다.

CDK 원본을 로컬에서 읽고 검증하는 명령은 다음과 같습니다. Node.js 22 이상을 사용합니다.

```bash
git clone --branch infra/cdk-aws --single-branch \
  https://github.com/OurSchoolSchedule/AlgoRhythm-BE.git AlgoRhythm-BE-aws-infra
cd AlgoRhythm-BE-aws-infra
git switch --detach d7bf82f7e198666ff4d063fb6cf3293ea31e5e50
cd infra/cdk
npm ci
npm run check
npm test
npm run synth
```

위 명령은 원본 CDK의 로컬 검증입니다. 실제 재구성은 수정한 템플릿의 diff를 검토하고, 준비한 `CertificateArn`·`RuntimeConfigArn`을 전달하는 단계로 이어집니다. 상세 파라미터는 [원본 CDK README](https://github.com/OurSchoolSchedule/AlgoRhythm-BE/blob/d7bf82f7e198666ff4d063fb6cf3293ea31e5e50/infra/cdk/README.md)를 참고합니다.

기존 테스트 리소스는 삭제됐으므로 당시 리소스 ID·엔드포인트를 새 환경의 값으로 사용하지 않습니다.

## 4. 런타임 환경변수

검증한 AWS 배포 스크립트는 Secrets Manager의 JSON을 읽고, 허용한 값만 컨테이너 환경변수로 전달합니다. **값은 모두 한 줄 문자열**로 저장합니다.

### Secrets Manager JSON 예시

```json
{
  "SPRING_DATASOURCE_URL": "jdbc:mysql://<RDS_ENDPOINT>:3306/algorhythm",
  "SPRING_DATASOURCE_USERNAME": "<APP_DB_USER>",
  "SPRING_DATASOURCE_PASSWORD": "<APP_DB_PASSWORD>",
  "REDISHOST": "<VALKEY_PRIMARY_ENDPOINT>",
  "REDISPORT": "6379",
  "REDISPASSWORD": "<VALKEY_AUTH_TOKEN>",
  "JWT_SECRET": "<AT_LEAST_32_UTF8_BYTES>",
  "RESEND_API_KEY": "<RESEND_API_KEY>",
  "RESEND_FROM_EMAIL": "<VERIFIED_SENDER_ADDRESS>"
}
```

외부 자연어 해석을 사용할 때 `OPENAI_API_KEY`를 추가합니다. 검증기가 허용하는 선택값은 [runtime_env.py](https://github.com/OurSchoolSchedule/AlgoRhythm-BE/blob/10cc4f39461cb200dc8a3a9b8c144e30acd05eb3/deploy/aws/runtime_env.py)에서 확인합니다.

- JDBC URL에는 쿼리스트링을 붙이지 않습니다. TLS 옵션은 AWS 프로필에서 설정합니다.
- `REDISHOST`는 node-based Valkey의 primary endpoint입니다.
- `REDISPASSWORD`는 캐시에 설정한 AUTH 토큰과 일치해야 합니다. 시크릿 값만 바꿔서는 캐시의 토큰이 변경되지 않습니다.
- `JWT_SECRET`은 여러 앱 인스턴스에서 동일하게 사용합니다.
- 앱 DB 계정과 복원·마이그레이션용 계정을 구분합니다.
- API 키와 암호를 문서·저장소에 저장하지 않습니다.

배포 스크립트가 설정하는 값은 다음과 같습니다.

| 변수 | 값 |
| --- | --- |
| `SPRING_PROFILES_ACTIVE` | `aws` |
| `PASSKEY_ENVIRONMENT` | `production` |
| `DEV_LOGIN_ENABLED` | `false` |
| `PORT` | `8080` |
| `DEPLOY_RELEASE_ID` | 배포 실행을 식별하는 값 |

### AWS 프로필

[원본 application-aws.yml](https://github.com/OurSchoolSchedule/AlgoRhythm-BE/blob/10cc4f39461cb200dc8a3a9b8c144e30acd05eb3/src/main/resources/application-aws.yml)의 주요 설정입니다.

```yaml
spring:
  datasource:
    hikari:
      data-source-properties:
        sslMode: VERIFY_IDENTITY
        trustCertificateKeyStoreUrl: file:/etc/algorhythm/rds-truststore.p12
        trustCertificateKeyStoreType: PKCS12
        trustCertificateKeyStorePassword: changeit
  data:
    redis:
      ssl:
        enabled: true
      connect-timeout: 5s
      timeout: 5s
  jpa:
    hibernate:
      ddl-auto: validate
  sql:
    init:
      mode: always
      schema-locations: classpath:db/aws-schema-check.sql

management:
  endpoints:
    web:
      exposure:
        include: health
  endpoint:
    health:
      show-components: never
      show-details: never
```

`changeit`은 공개 RDS CA 인증서가 담긴 신뢰 저장소의 설정값입니다. DB 비밀번호가 아닙니다. 신뢰 저장소는 컨테이너에서 해당 경로로 읽을 수 있어야 합니다.

이 프로필은 스키마를 새로 만드는 용도가 아닙니다. `ddl-auto: validate`와 `aws-schema-check.sql`로 **미리 준비한 DB**를 확인합니다. 프로필과 확인 SQL을 이관하지 않은 현재 통합 코드에서 `SPRING_PROFILES_ACTIVE=aws`만 지정해도 같은 검사가 적용되는 것은 아닙니다.

## 5. GitHub Actions와 배포 권한

GitHub의 `aws-production` Environment에 다음 Variables를 설정합니다. DB 비밀번호와 API 키는 GitHub Variables에 넣지 않고 런타임 시크릿에 둡니다.

| Variable | 값 |
| --- | --- |
| `AWS_REGION` | `ap-northeast-2` |
| `AWS_ACCOUNT_ID` | 대상 AWS 계정 |
| `AWS_DEPLOY_ROLE_ARN` | GitHub OIDC 배포 역할 |
| `ECR_REPOSITORY` | ECR 저장소 이름 |
| `EC2_INSTANCE_ID` | SSM Online인 앱 호스트 |
| `TARGET_GROUP_ARN` | HTTP 8080 instance 대상 그룹 |
| `RUNTIME_SECRET_ARN` | 런타임 JSON 시크릿 |

OIDC의 audience는 `sts.amazonaws.com`입니다. 저장소 이름을 사용하는 기본 subject 형식의 예시는 다음과 같습니다.

```text
repo:OurSchoolSchedule/AlgoRhythm:environment:aws-production
```

저장소가 ID 기반 subject나 사용자 정의 형식을 사용한다면 실제 발급되는 `sub`에 맞춰 trust를 구성합니다.

기존 설정의 subject는 `AlgoRhythm-BE`를 가리킵니다. 저장소 이름만 문서에서 바꾸는 것으로 IAM trust가 변경되지는 않습니다. GitHub Environment의 허용 브랜치도 배포할 통합 브랜치에 맞춥니다.

### 준비한 릴리스 경로

| 순서 | 동작 |
| ---: | --- |
| 1 | Java 17 테스트·실행 JAR 빌드 |
| 2 | GitHub OIDC로 환경 전용 역할 수임 |
| 3 | 이미지를 ECR에 등록하고 digest 확인 |
| 4 | SSM Run Command로 지정 EC2에 릴리스 전달 |
| 5 | EC2가 런타임 시크릿을 읽고 새 컨테이너 실행 |
| 6 | 로컬 health, ALB 대상 상태, HTTPS 릴리스 헤더 확인 |
| 7 | 확인 실패 시 이전 컨테이너 복구 |

당시 스크립트는 **단일 호스트의 컨테이너를 교체하는 방식**입니다. 다중 호스트 순차 배포나 무중단 배포를 검증한 것으로 설명하지 않습니다. 첫 배포에는 복구할 이전 컨테이너가 없고, DB·DNS 변경은 컨테이너 복구 범위에 포함되지 않습니다.

## 6. MySQL 스키마와 데이터

AWS의 RDS는 앱을 올리기 전에 스키마·필요 데이터를 준비합니다.

1. 기존 DB의 스키마·버전·기능 SQL 적용 이력을 확인합니다.
2. 운영 원본과 분리한 RDS에 복원하고 MySQL 8.0 → 8.4 호환성을 확인합니다.
3. JPA 기본 테이블과 [12개 기능 SQL](railway.md#sql-적용-순서)의 적용 결과를 확인합니다.
4. 테이블뿐 아니라 열·인덱스·열거값 변경을 확인합니다.
5. 앱 전용 계정으로 AWS 프로필을 구동해 스키마 검사와 TLS 연결을 확인합니다.
6. 별도 검증 데이터로 실제 업무를 확인한 뒤 전환 데이터를 준비합니다.

12개 기능 SQL만 빈 DB에 실행하면 JPA 기본 테이블까지 모두 만들어지는 것은 아닙니다. 신규 DB의 기본 테이블 생성 순서는 [Railway의 DB 준비 설명](railway.md#5-데이터베이스-준비)을 참고하되, AWS 앱 실행은 미리 완성한 스키마를 검사하는 방식으로 유지합니다.

## 7. API 도메인과 패스키

기존 도메인은 가비아 DNS에서 Railway를 가리켰습니다. AWS로 옮길 때도 가비아를 유지하고 `edu` CNAME을 ALB로 바꿀 수 있습니다. Route 53은 필수 조건이 아닙니다.

DNS 전환 전에는 API 호스트명과 TLS SNI를 유지한 채 ALB에 요청해 이번 릴리스를 확인합니다. 예를 들어 새 ALB DNS를 준비한 뒤 다음 형식으로 검사합니다.

```bash
curl --fail --show-error --include \
  --connect-to "edu.rssolplan.com:443:<ALB_DNS_NAME>:443" \
  https://edu.rssolplan.com/actuator/health
```

확인할 항목은 인증서 유효성, health 200, 대상 그룹 `Healthy`, 이번 배포의 `X-Algorhythm-Release`입니다. 이 릴리스 헤더는 AWS 배포 브랜치의 구현을 이관한 경우에 적용됩니다.

FE의 API 프록시 목적지는 `https://edu.rssolplan.com`입니다. 이 API 도메인을 유지하면 인프라 전환에 맞춰 DNS를 바꾸는 방식으로 연결할 수 있습니다.

패스키는 FE 주소를 기준으로 하므로 production의 RP ID는 **`ourschoolschedule.vercel.app`**입니다. BE가 AWS로 바뀐다는 이유로 RP ID를 API 도메인으로 바꾸지 않습니다. 사용자·패스키 데이터와 JWT 설정도 함께 유지해야 합니다.

Figma의 Route 53 위임은 확장안입니다. 위임을 진행할 때는 기존 MX·TXT·ACM 검증 레코드까지 옮겨 확인한 뒤 네임서버를 변경합니다.

## 8. 확인한 테스트 범위

아래 결과는 [2026-11-28~29 검증 기록](https://app.notion.com/p/426c6d23b917815fbe82daf6560e8338)을 기준으로 합니다.

| 단계 | 확인한 결과 |
| --- | --- |
| 로컬 앱 검증 | 당시 배포 브랜치에서 174개 테스트 통과, 조건부 시험 12개 제외 |
| 로컬 AWS 프로필 | TLS MySQL·Redis 연결, health 200, 릴리스 헤더, 허용 Origin 검사 |
| CDK 로컬 검증 | 타입 검사, 배포 계약 테스트 5개, strict synth |
| AWS 인프라 | 스택 생성 완료, SSM Online, Docker active, RDS·Valkey available |
| AWS 보안 연결 | ALB 인증서 검증, EC2 → RDS TLS 1.3, Valkey TLS·무인증 요청 거부 |
| 당시 AWS 앱 | 실행 컨테이너 0개, API health 502. 첫 앱 릴리스 전 |
| 당시 운영 DNS | Railway 유지 |
| 테스트 종료 | 2026-11-29 테스트 리소스 정리 |

로컬 프로필의 health 200과 실제 AWS 앱의 상태는 서로 다른 검사입니다. 위 테스트 수치는 당시 배포 브랜치 기준이며, 현재 통합 저장소의 전체 CI 통과를 의미하지 않습니다.

새 앱 릴리스에서는 이메일 실제 수신, 패스키 등록·로그인, 시수표 검증, 시간표 생성·게시, 보결·교환까지 별도 확인합니다.

## 9. 가용성 확장안

목표는 앱 호스트나 데이터 계층에 장애가 생겼을 때 다른 자원으로 서비스를 이어갈 수 있도록 구성하는 것입니다.

```mermaid
flowchart TD
    Web["Vercel"] -->|"HTTPS"| ALB["ALB · ACM"]
    ALB --> AppA["앱 인스턴스 · AZ 2a"]
    ALB --> AppC["앱 인스턴스 · AZ 2c"]
    AppA --> DB[("RDS MySQL · Multi-AZ")]
    AppC --> DB
    AppA --> Cache[("Valkey · 복제본 및 자동 전환")]
    AppC --> Cache
```

위 그림은 **확장안**입니다. 테스트 당시의 단일 호스트·단일 DB·단일 캐시와 구분합니다.

| 계층 | 테스트 당시 | 확장 설정 |
| --- | --- | --- |
| 앱 | EC2 1대 | 서로 다른 AZ의 인스턴스, Auto Scaling, ALB |
| DB | Single-AZ | RDS Multi-AZ standby |
| 캐시 | Valkey 1노드 | 다른 AZ의 replica, Multi-AZ·자동 장애 전환 |
| 배포 | 한 호스트의 컨테이너 교체 | 대상 상태를 확인하며 인스턴스를 순차 교체 |
| 관측 | 개별 상태·연결 확인 | 앱 로그, ALB 5xx·대상 상태, DB·캐시 경보 |
| 검증 | 구성·TLS 연결 | 노드 장애, DB·캐시 전환, 배포 중 요청 처리 |

앱을 프라이빗 서브넷으로 옮기면 Resend·OpenAI 등 외부 HTTPS 호출에 필요한 송신 경로도 구성합니다.

현재 앱은 생성 작업의 입력·상태·완료 결과를 MySQL에 저장하고, 작업 소유권과 lease로 중복 결과 반영을 제어합니다. 중단된 워커의 작업은 최초 제한 시간이 남아 있을 때 다른 워커가 다시 처리할 수 있습니다. 탐색 중간 상태는 JVM 메모리에 있으므로, 재처리는 저장한 입력으로 새 탐색을 실행하는 방식입니다. 실제 다중 EC2 장애 전환 시험은 별도로 수행해야 합니다.

Figma의 SQS·독립 생성 워커는 추가 확장안입니다. 현재 구현은 MySQL 기반 작업 저장과 Spring Boot 내부 실행기를 사용하며, SQS나 독립 워커 배포는 포함하지 않습니다.

## 참고 자료

- [AWS 구축·검증·정리 기록](https://app.notion.com/p/426c6d23b917815fbe82daf6560e8338)
- [AWS 배포 브랜치](https://github.com/OurSchoolSchedule/AlgoRhythm-BE/tree/10cc4f39461cb200dc8a3a9b8c144e30acd05eb3)
- [CDK 인프라 소스](https://github.com/OurSchoolSchedule/AlgoRhythm-BE/tree/d7bf82f7e198666ff4d063fb6cf3293ea31e5e50/infra/cdk)
- [EC2 Auto Scaling 복원력](https://docs.aws.amazon.com/autoscaling/ec2/userguide/disaster-recovery-resiliency.html)
- [RDS Multi-AZ](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Concepts.MultiAZSingleStandby.html)
- [ElastiCache Multi-AZ·자동 장애 전환](https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/AutoFailover.html)
- [GitHub Actions OIDC와 AWS](https://docs.github.com/en/actions/security-for-github-actions/security-hardening-your-deployments/configuring-openid-connect-in-amazon-web-services)

문서 기준: 최종 앱 `AlgoRhythm/main@7bbda6e`, AWS 검증 이력 2026-11-28~29. 인프라를 다시 만들 때는 해당 시점의 리전 지원 버전과 리소스 설정을 확인합니다.
