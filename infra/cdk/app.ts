import { App } from 'aws-cdk-lib';
import { AlgorhythmStack } from './stack';

const app = new App();
new AlgorhythmStack(app, 'AlgorhythmBackend', {
  description: 'Algorhythm AWS backend used by the deploy/aws release workflow',
  terminationProtection: true,
});
