import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import {
  ArnFormat, Aws, CfnOutput, CfnParameter, Duration, RemovalPolicy, Stack, StackProps,
  aws_certificatemanager as acm, aws_ec2 as ec2, aws_ecr as ecr, aws_elasticache as cache,
  aws_elasticloadbalancingv2 as elb, aws_elasticloadbalancingv2_targets as targets,
  aws_iam as iam, aws_rds as rds, aws_secretsmanager as sm,
} from 'aws-cdk-lib';
import { Construct } from 'constructs';

const apiHost = 'edu.rssolplan.com';

export class AlgorhythmStack extends Stack {
  constructor(scope: Construct, id: string, props: StackProps = {}) {
    super(scope, id, props);
    const certificateArn = new CfnParameter(this, 'CertificateArn', {
      type: 'String', description: 'Issued ACM certificate for ' + apiHost + ' in the deployment region',
      allowedPattern: 'arn:aws:acm:[a-z0-9-]+:[0-9]{12}:certificate/[0-9a-f-]{36}',
    });
    const secretArn = new CfnParameter(this, 'RuntimeConfigArn', {
      type: 'String', description: 'Complete ARN of the existing runtime JSON secret (AWS-managed key)',
      allowedPattern: 'arn:aws:secretsmanager:[a-z0-9-]+:[0-9]{12}:secret:[a-zA-Z0-9/_+=.@-]+-[a-zA-Z0-9]{6}',
    });
    const runtime = sm.Secret.fromSecretCompleteArn(this, 'RuntimeConfiguration', secretArn.valueAsString);

    const vpc = new ec2.Vpc(this, 'Network', {
      maxAzs: 2, natGateways: 0,
      subnetConfiguration: [
        { name: 'Public', subnetType: ec2.SubnetType.PUBLIC, cidrMask: 24 },
        { name: 'Data', subnetType: ec2.SubnetType.PRIVATE_ISOLATED, cidrMask: 24 },
      ],
    });
    const publicSubnets = { subnetType: ec2.SubnetType.PUBLIC };
    const dataSubnets = { subnetType: ec2.SubnetType.PRIVATE_ISOLATED };
    const albSg = new ec2.SecurityGroup(this, 'AlbNetwork', { vpc, allowAllOutbound: false });
    const hostSg = new ec2.SecurityGroup(this, 'HostNetwork', { vpc, allowAllOutbound: false });
    const dbSg = new ec2.SecurityGroup(this, 'DatabaseNetwork', { vpc, allowAllOutbound: false });
    const cacheSg = new ec2.SecurityGroup(this, 'CacheNetwork', { vpc, allowAllOutbound: false });
    albSg.connections.allowTo(hostSg, ec2.Port.tcp(8080), 'API and health checks');
    hostSg.addEgressRule(ec2.Peer.anyIpv4(), ec2.Port.tcp(443), 'AWS APIs, package mirrors and external APIs');
    hostSg.connections.allowTo(dbSg, ec2.Port.tcp(3306), 'MySQL TLS');
    hostSg.connections.allowTo(cacheSg, ec2.Port.tcp(6379), 'Valkey TLS');

    const dbAdmin = new rds.DatabaseSecret(this, 'DatabaseAdmin', { username: 'dbadmin' });
    dbAdmin.applyRemovalPolicy(RemovalPolicy.RETAIN);
    const db = new rds.DatabaseInstance(this, 'Database', {
      vpc, vpcSubnets: dataSubnets, securityGroups: [dbSg], publiclyAccessible: false,
      engine: rds.DatabaseInstanceEngine.mysql({ version: rds.MysqlEngineVersion.VER_8_4_9 }),
      instanceType: new ec2.InstanceType('t4g.micro'), databaseName: 'algorhythm',
      credentials: rds.Credentials.fromSecret(dbAdmin),
      parameters: { character_set_server: 'utf8mb4', require_secure_transport: 'ON' },
      caCertificate: rds.CaCertificate.RDS_CA_RSA2048_G1,
      multiAz: false, storageEncrypted: true, storageType: rds.StorageType.GP3, allocatedStorage: 20,
      backupRetention: Duration.days(7), deleteAutomatedBackups: false,
      deletionProtection: true, removalPolicy: RemovalPolicy.SNAPSHOT,
    });

    const cacheSubnets = new cache.CfnSubnetGroup(this, 'CacheSubnets', {
      description: 'Isolated Algorhythm cache subnets', subnetIds: vpc.selectSubnets(dataSubnets).subnetIds,
    });
    const redis = new cache.CfnReplicationGroup(this, 'Cache', {
      replicationGroupDescription: 'Algorhythm Redis-compatible OTP and passkey state',
      engine: 'valkey', engineVersion: '7.2', cacheNodeType: 'cache.t4g.micro',
      clusterMode: 'disabled', numCacheClusters: 1, automaticFailoverEnabled: false,
      cacheSubnetGroupName: cacheSubnets.ref, securityGroupIds: [cacheSg.securityGroupId], port: 6379,
      atRestEncryptionEnabled: true, transitEncryptionEnabled: true, transitEncryptionMode: 'required',
      // CloudFormation resolves the Secrets Manager reference when it provisions the cache.
      authToken: runtime.secretValueFromJson('REDISPASSWORD').unsafeUnwrap(),
    });
    redis.applyRemovalPolicy(RemovalPolicy.SNAPSHOT);

    const repo = new ecr.Repository(this, 'Images', {
      imageTagMutability: ecr.TagMutability.IMMUTABLE, imageScanOnPush: true,
      removalPolicy: RemovalPolicy.RETAIN,
    });
    const hostRole = new iam.Role(this, 'HostRole', {
      assumedBy: new iam.ServicePrincipal('ec2.amazonaws.com'),
      managedPolicies: [iam.ManagedPolicy.fromAwsManagedPolicyName('AmazonSSMManagedInstanceCore')],
    });
    runtime.grantRead(hostRole);
    repo.grantPull(hostRole);
    const host = new ec2.Instance(this, 'ApiHost', {
      vpc, vpcSubnets: publicSubnets, securityGroup: hostSg, role: hostRole,
      associatePublicIpAddress: true, instanceType: new ec2.InstanceType('t3.small'),
      machineImage: ec2.MachineImage.latestAmazonLinux2023({ cpuType: ec2.AmazonLinuxCpuType.X86_64 }),
      httpTokens: ec2.HttpTokens.REQUIRED, httpPutResponseHopLimit: 1, userDataCausesReplacement: true,
      blockDevices: [{ deviceName: '/dev/xvda', volume: ec2.BlockDeviceVolume.ebs(24, {
        encrypted: true, volumeType: ec2.EbsDeviceVolumeType.GP3,
      }) }],
    });
    host.node.addDependency(vpc.internetConnectivityEstablished);
    host.instance.cfnOptions.creationPolicy = { resourceSignal: { count: 1, timeout: 'PT20M' } };
    host.userData.addSignalOnExitCommand(host);
    host.addUserData('set -Eeuo pipefail', `export AWS_REGION="${this.region}"`,
      readFileSync(join(__dirname, 'bootstrap-host.sh'), 'utf8'));

    const alb = new elb.ApplicationLoadBalancer(this, 'Alb', {
      vpc, vpcSubnets: publicSubnets, internetFacing: true, securityGroup: albSg,
      dropInvalidHeaderFields: true,
    });
    alb.addRedirect({ sourcePort: 80, targetPort: 443 });
    const https = alb.addListener('Https', {
      port: 443, certificates: [acm.Certificate.fromCertificateArn(this, 'Tls', certificateArn.valueAsString)],
      sslPolicy: elb.SslPolicy.RECOMMENDED_TLS, defaultAction: elb.ListenerAction.fixedResponse(404),
    });
    const group = https.addTargets('Api', {
      priority: 10, conditions: [elb.ListenerCondition.hostHeaders([apiHost])],
      protocol: elb.ApplicationProtocol.HTTP, port: 8080,
      targets: [new targets.InstanceTarget(host, 8080)],
      healthCheck: { path: '/actuator/health', healthyHttpCodes: '200' },
    });

    const issuer = 'token.actions.githubusercontent.com';
    const providerArn = this.formatArn({ service: 'iam', region: '', resource: 'oidc-provider', resourceName: issuer });
    const releaseRole = new iam.Role(this, 'ReleaseRole', {
      assumedBy: new iam.FederatedPrincipal(providerArn, { StringEquals: {
        [issuer + ':aud']: 'sts.amazonaws.com',
        [issuer + ':sub']: 'repo:OurSchoolSchedule/AlgoRhythm-BE:environment:aws-production',
      } }, 'sts:AssumeRoleWithWebIdentity'),
    });
    repo.grantPullPush(releaseRole);
    repo.grant(releaseRole, 'ecr:DescribeRepositories', 'ecr:DescribeImages');
    releaseRole.addToPolicy(new iam.PolicyStatement({
      actions: ['elasticloadbalancing:DescribeLoadBalancers', 'elasticloadbalancing:DescribeTargetGroups',
        'elasticloadbalancing:DescribeTargetHealth', 'ssm:GetCommandInvocation'], resources: ['*'],
    }));
    releaseRole.addToPolicy(new iam.PolicyStatement({
      actions: ['ssm:SendCommand'],
      resources: [
        this.formatArn({ service: 'ssm', account: '', resource: 'document', resourceName: 'AWS-RunShellScript' }),
        this.formatArn({ service: 'ec2', resource: 'instance', resourceName: host.instanceId, arnFormat: ArnFormat.SLASH_RESOURCE_NAME }),
      ],
    }));

    const outputs: Record<string, [string, string]> = {
      AwsRegion: ['AWS_REGION', Aws.REGION], AwsAccountId: ['AWS_ACCOUNT_ID', Aws.ACCOUNT_ID],
      AwsDeployRoleArn: ['AWS_DEPLOY_ROLE_ARN', releaseRole.roleArn], EcrRepository: ['ECR_REPOSITORY', repo.repositoryName],
      Ec2InstanceId: ['EC2_INSTANCE_ID', host.instanceId], TargetGroupArn: ['TARGET_GROUP_ARN', group.targetGroupArn],
      RuntimeSecret: ['RUNTIME_SECRET_ARN', runtime.secretArn],
      DatabaseHost: ['RDS endpoint for SPRING_DATASOURCE_URL', db.dbInstanceEndpointAddress],
      DatabaseAdminSecretArn: ['Separate RDS administrator credential ARN', dbAdmin.secretArn],
      RedisHost: ['REDISHOST', redis.attrPrimaryEndPointAddress], RedisPort: ['REDISPORT', redis.attrPrimaryEndPointPort],
      AlbDnsName: ['ALB CNAME target for the subsequent DNS cutover', alb.loadBalancerDnsName],
    };
    for (const [name, [description, value]] of Object.entries(outputs)) {
      new CfnOutput(this, name, { description, value });
    }
  }
}
