import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import test from 'node:test';
import { App } from 'aws-cdk-lib';
import { Match, Template } from 'aws-cdk-lib/assertions';
import { AlgorhythmStack } from './stack';

const template = Template.fromStack(new AlgorhythmStack(new App(), 'AlgorhythmBackend'));
const hostId = template.getResourceId('AWS::EC2::Instance');
const ref = (id: string) => ({ Ref: id });

test('release.sh can preflight its single target and verify this host before DNS cutover', () => {
  template.resourceCountIs('AWS::ElasticLoadBalancingV2::TargetGroup', 1);
  template.hasResourceProperties('AWS::ElasticLoadBalancingV2::TargetGroup', {
    TargetType: 'instance', Port: 8080, Protocol: 'HTTP', HealthCheckPath: '/actuator/health',
    Matcher: { HttpCode: '200' }, Targets: [{ Id: ref(hostId), Port: 8080 }],
  });
  template.hasResourceProperties('AWS::ElasticLoadBalancingV2::Listener', {
    Port: 80, DefaultActions: [{ Type: 'redirect', RedirectConfig: { Port: '443', Protocol: 'HTTPS', StatusCode: 'HTTP_301' } }],
  });
  template.hasResourceProperties('AWS::ElasticLoadBalancingV2::Listener', {
    Port: 443, Protocol: 'HTTPS', Certificates: [{ CertificateArn: ref('CertificateArn') }],
    DefaultActions: [{ Type: 'fixed-response', FixedResponseConfig: { StatusCode: '404' } }],
  });
  template.hasResourceProperties('AWS::ElasticLoadBalancingV2::ListenerRule', {
    Conditions: [{ Field: 'host-header', HostHeaderConfig: { Values: ['edu.rssolplan.com'] } }],
    Actions: [{ Type: 'forward', TargetGroupArn: ref(template.getResourceId('AWS::ElasticLoadBalancingV2::TargetGroup')) }],
  });
  template.resourceCountIs('AWS::Route53::RecordSet', 0);
});

test('only the ALB accepts public traffic and the host is the only data client', () => {
  const groups = template.findResources('AWS::EC2::SecurityGroup');
  const publicIngress = Object.values(groups).flatMap(g => g.Properties.SecurityGroupIngress ?? []);
  assert.deepEqual(publicIngress.map(rule => [rule.CidrIp, rule.FromPort, rule.ToPort]).sort(),
    [['0.0.0.0/0', 443, 443], ['0.0.0.0/0', 80, 80]]);
  const groupId = (name: string) => {
    const id = template.getResourceId('AWS::EC2::SecurityGroup', { Properties: { GroupDescription: 'AlgorhythmBackend/' + name } });
    return { 'Fn::GetAtt': [id, 'GroupId'] };
  };
  const expected = [
    ['AlbNetwork', 'HostNetwork', 8080], ['HostNetwork', 'DatabaseNetwork', 3306], ['HostNetwork', 'CacheNetwork', 6379],
  ] as const;
  template.resourceCountIs('AWS::EC2::SecurityGroupIngress', expected.length);
  for (const [from, to, port] of expected) {
    template.hasResourceProperties('AWS::EC2::SecurityGroupIngress', {
      SourceSecurityGroupId: groupId(from), GroupId: groupId(to), IpProtocol: 'tcp', FromPort: port, ToPort: port,
    });
  }
  template.resourceCountIs('AWS::EC2::NatGateway', 0);
  template.hasResource('AWS::EC2::Instance', {
    CreationPolicy: { ResourceSignal: { Count: 1, Timeout: 'PT20M' } },
    Properties: { MetadataOptions: { HttpTokens: 'required', HttpPutResponseHopLimit: 1 }, KeyName: Match.absent() },
  });
});

test('database and Redis use isolated subnets, encrypted storage and encrypted connections', () => {
  template.hasResource('AWS::RDS::DBInstance', {
    DeletionPolicy: 'Snapshot', Properties: { Engine: 'mysql', PubliclyAccessible: false, StorageEncrypted: true,
      DeletionProtection: true, BackupRetentionPeriod: 7, DBName: 'algorhythm' },
  });
  template.hasResourceProperties('AWS::RDS::DBParameterGroup', { Parameters: { require_secure_transport: 'ON' } });
  template.hasResource('AWS::SecretsManager::Secret', { DeletionPolicy: 'Retain' });
  template.hasResourceProperties('AWS::ElastiCache::ReplicationGroup', {
    Engine: 'valkey', ClusterMode: 'disabled', AtRestEncryptionEnabled: true, TransitEncryptionMode: 'required',
    TransitEncryptionEnabled: true, AuthToken: {
      'Fn::Join': ['', ['{{resolve:secretsmanager:', ref('RuntimeConfigArn'), ':SecretString:REDISPASSWORD::}}']],
    },
  });
  const dbSubnets = Object.values(template.findResources('AWS::RDS::DBSubnetGroup'))[0].Properties.SubnetIds;
  const cacheSubnets = Object.values(template.findResources('AWS::ElastiCache::SubnetGroup'))[0].Properties.SubnetIds;
  assert.equal(dbSubnets.length, 2);
  assert.deepEqual(dbSubnets, cacheSubnets);
  const albSubnets = Object.values(template.findResources('AWS::ElasticLoadBalancingV2::LoadBalancer'))[0].Properties.Subnets;
  assert.ok(dbSubnets.every((s: { Ref: string }) => !albSubnets.some((p: { Ref: string }) => p.Ref === s.Ref)));
});

test('GitHub has environment-bound OIDC trust and SendCommand is scoped to the release host and document', () => {
  const issuer = 'token.actions.githubusercontent.com';
  const role = template.getResourceId('AWS::IAM::Role', { Properties: { AssumeRolePolicyDocument: {
    Statement: [{ Action: 'sts:AssumeRoleWithWebIdentity', Condition: { StringEquals: {
      [issuer + ':aud']: 'sts.amazonaws.com', [issuer + ':sub']: 'repo:OurSchoolSchedule/AlgoRhythm-BE:environment:aws-production',
    } } }],
  } } });
  const policy = Object.values(template.findResources('AWS::IAM::Policy', { Properties: { Roles: [ref(role)] } }))[0];
  const statements = policy.Properties.PolicyDocument.Statement;
  const command = statements.find((s: { Action: string | string[] }) => [s.Action].flat().includes('ssm:SendCommand'));
  assert.equal(command.Resource.length, 2);
  assert.match(JSON.stringify(command.Resource), /::document\/AWS-RunShellScript/);
  assert.ok(JSON.stringify(command.Resource).includes(hostId));
  assert.ok(!JSON.stringify(command.Resource).includes('*'));
  assert.doesNotMatch(JSON.stringify(statements), /secretsmanager:GetSecretValue/);
  template.hasResourceProperties('AWS::ECR::Repository', { ImageTagMutability: 'IMMUTABLE', ImageScanningConfiguration: { ScanOnPush: true } });
});

test('exports every GitHub Environment variable read by the existing deployment workflow', () => {
  const workflow = readFileSync(join(__dirname, '../../.github/workflows/deploy.yml'), 'utf8');
  const variables = new Set([...workflow.matchAll(/vars\.([A-Z0-9_]+)/g)].map(m => m[1]));
  assert.equal(variables.size, 7);
  for (const variable of variables) template.hasOutput('*', { Description: variable, Value: Match.anyValue() });
});
