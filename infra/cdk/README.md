# Algorhythm 백엔드 AWS CDK

`deploy/aws`의 [릴리스 워크플로](../../.github/workflows/deploy.yml)가 사용할 인프라를 만든다. Vercel은 기존처럼 API 요청을 `edu.rssolplan.com`으로 프록시한다. 스택의 역할은 ALB와 호스트, 데이터 계층, 배포 권한을 준비하는 데까지다. 애플리케이션 릴리스와 가비아 CNAME 전환은 각각 별도 단계다.

## 로컬 검증

Node.js 22 이상에서 저장소 루트 기준으로 실행한다. 이 과정에는 AWS 계정이나 인증 정보가 필요하지 않다.

```sh
cd infra/cdk
npm ci
npm run check
npm test
npm run synth
```

CloudFormation 템플릿은 `cdk.out/AlgorhythmBackend.template.json`에 생성된다. 테스트는 대상 그룹, HTTPS 호스트 규칙, 보안 그룹, 데이터 암호화, GitHub OIDC 신뢰 조건과 워크플로 변수 7개를 확인한다.

## 리소스와 선택한 기본값

| 리소스 | 구성 |
| --- | --- |
| ALB | 2개 AZ의 퍼블릭 서브넷, HTTP 80 → HTTPS 443, 인증서와 호스트 규칙 적용. HTTP 8080의 EC2 한 대에서 `/actuator/health`가 200인지 확인 |
| EC2 | Amazon Linux 2023 x86_64 `t3.small`, 암호화 gp3 24 GiB, IMDSv2, SSH 키 없이 SSM 관리. Docker·배포 도구·RDS 루트 CA 신뢰 저장소를 준비한 뒤 CloudFormation에 결과 전달 |
| 네트워크 | 데모의 NAT Gateway 비용을 줄이기 위해 EC2에 퍼블릭 IPv4 할당. 외부 HTTPS 호출을 허용하고, 수신은 ALB 보안 그룹의 8080으로 제한. 데이터 계층은 인터넷 경로가 없는 서브넷 2개 사용 |
| RDS | MySQL 8.4.9, `db.t4g.micro`, 단일 AZ, 암호화 gp3 20 GiB, 백업 7일, 삭제 방지, `algorhythm` DB, TLS 강제. 생성된 관리자 자격증명은 별도 시크릿에 보관 |
| ElastiCache | Valkey 7.2 `cache.t4g.micro` 한 대, 클러스터 모드 비활성, 기본 엔드포인트, TLS·AUTH·저장 암호화. 접근은 EC2 보안 그룹으로 제한 |
| 릴리스 | 불변 태그·푸시 스캔을 사용하는 ECR, 저장소 전용 GitHub OIDC 역할, 지정 EC2와 `AWS-RunShellScript`로 제한된 SSM 배포 |

EC2·RDS·캐시는 각 한 대다. EC2 교체 동안 API가 중단될 수 있고, DB·캐시는 장애 시 자동으로 전환할 복제본이 없다. 배포하면 ALB, 퍼블릭 IPv4, 컴퓨팅, DB·캐시, 스토리지 등에 요금이 발생한다.

## 실제 배포 준비

1. 서울 리전 계정에서 `edu.rssolplan.com`을 포함하는 **ISSUED** ACM 인증서와 GitHub OIDC 공급자 `token.actions.githubusercontent.com`(audience `sts.amazonaws.com`)를 준비한다. 저장소의 GitHub Environment `aws-production`은 `deploy/aws` 브랜치로 제한한다. 역할의 신뢰 조건은 `repo:OurSchoolSchedule/AlgoRhythm-BE:environment:aws-production`이다. 조직이 ID 기반 또는 사용자 정의 subject를 쓰면 발급 형식을 확인해 이 정확 일치 조건을 수정한다.
2. 같은 계정·리전의 Secrets Manager에 JSON 시크릿을 만든다. 이 스택은 AWS 관리 키 `aws/secretsmanager` 사용을 전제로 한다. 첫 배포 시점에 `REDISPASSWORD`가 필요하다. 예를 들어 암호 관리 도구에서 무작위 영숫자 48자를 생성해 저장한다. CloudFormation 실행 역할이 이 시크릿을 읽을 수 있어야 한다. CDK에는 시크릿의 **전체 ARN**만 전달한다.
3. AWS 프로필과 대상 계정·리전을 확인하고 아래 명령을 사용한다. bootstrap은 해당 계정·리전에 CDK 도구 스택이 처음 필요할 때만 실행한다.

```sh
export AWS_PROFILE=your-profile AWS_REGION=ap-northeast-2 AWS_DEFAULT_REGION=ap-northeast-2
account=$(aws sts get-caller-identity --query Account --output text)
npm run cdk -- bootstrap "aws://$account/$AWS_REGION"
npm run cdk -- diff AlgorhythmBackend --no-change-set
npm run cdk -- deploy AlgorhythmBackend \
  --parameters "CertificateArn=$CERTIFICATE_ARN" \
  --parameters "RuntimeConfigArn=$RUNTIME_SECRET_ARN"
```

`CERTIFICATE_ARN`과 `RUNTIME_SECRET_ARN`에는 준비한 리소스 ARN을 설정한다. 스택이 성공하면 EC2 초기 준비가 끝난 상태다. 대상 그룹은 첫 앱 릴리스 이후에 Healthy가 된다.

## 첫 앱 릴리스

1. SSM을 통해 비공개 RDS에 접근한다. `DatabaseAdminSecretArn`의 관리 계정으로 복원·마이그레이션 담당 계정과 최소 권한 앱 계정을 분리한다. 대상 `algorhythm` DB에 검증된 스키마·필요 데이터를 복원하고 [버전별 SQL](../../src/main/resources/db/migration) 적용 이력을 확인한다. AWS 프로필의 Hibernate 설정은 `validate`다. MySQL 8.0에서 이전할 경우 8.4 호환성과 실제 앱 기동을 복원본에서 확인한다.
2. 같은 런타임 시크릿을 완성한다. `SPRING_DATASOURCE_URL`은 `jdbc:mysql://<DatabaseHost>:3306/algorhythm`, `REDISHOST`와 `REDISPORT`는 스택 출력 `RedisHost`, `RedisPort`의 **문자열** 값이다. `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`에는 앱 계정을 넣고 `JWT_SECRET`, `RESEND_API_KEY`, `RESEND_FROM_EMAIL`을 채운다. **기존 REDISPASSWORD를 그대로 보존한다.** 시크릿 값만 변경하면 이미 실행 중인 캐시의 AUTH 토큰과 컨테이너 설정은 자동 갱신되지 않는다. 선택 기능과 전체 입력 규칙은 [검증기](../../deploy/aws/runtime_env.py)를 따른다.
3. 아래 출력을 GitHub의 `aws-production` Environment variables로 등록한다.

| CloudFormation 출력 | GitHub 변수 |
| --- | --- |
| AwsRegion | AWS_REGION |
| AwsAccountId | AWS_ACCOUNT_ID |
| AwsDeployRoleArn | AWS_DEPLOY_ROLE_ARN |
| EcrRepository | ECR_REPOSITORY |
| Ec2InstanceId | EC2_INSTANCE_ID |
| TargetGroupArn | TARGET_GROUP_ARN |
| RuntimeSecret | RUNTIME_SECRET_ARN |

4. `deploy/aws`에서 기존 릴리스 절차를 실행한다. 워크플로는 ECR digest를 SSM으로 배포하고, 공용 DNS를 우회해 이번 릴리스 헤더와 HTTPS 응답을 확인한다. 그 뒤 가비아의 `edu` CNAME 전환과 패스키·인증 메일 검증을 진행한다. 전환·복구 순서는 [프로젝트 AWS 배포 가이드](https://app.notion.com/p/426c6d23b917815fbe82daf6560e8338)에 있다.
5. 스택 업데이트 전에는 diff에서 EC2·RDS·캐시 교체 여부를 확인한다. EC2가 교체되면 새 인스턴스 ID를 GitHub에 반영하고 앱을 다시 릴리스한다. 스택 종료 방지와 RDS 삭제 방지가 켜져 있다. 의도적으로 정리할 때는 보존할 데이터와 비용을 확인한다. DB·캐시의 삭제 정책은 스냅샷이며 ECR과 DB 관리자 시크릿은 보존된다.
