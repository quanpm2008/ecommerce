"""Check Terraform's actual resource graph, without initializing the remote S3 backend."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from test_storage_protection import FIXTURE, REPO


class MaintenanceOrderingTests(unittest.TestCase):
    def test_no_serving_rule_can_be_created_before_the_maintenance_gate(self):
        source = REPO / 'infra/environments/cloud-course'
        with tempfile.TemporaryDirectory(prefix='ecommerce-edge-graph-') as directory:
            root = Path(directory)
            target = root / 'infra' / 'environments' / 'cloud-course'
            target.mkdir(parents=True)
            for path in source.glob('*.tf'):
                if path.name != 'versions.tf':
                    shutil.copy2(path, target / path.name)
            shutil.copytree(source / 'templates', target / 'templates')
            shutil.copy2(source / '.terraform.lock.hcl', target / '.terraform.lock.hcl')
            aws_assets = root / 'infra' / 'aws'
            aws_assets.mkdir(parents=True)
            for asset in ('fargate-services.json.tftpl', 'fargate-entrypoint.sh', 'start-service.sh'):
                shutil.copy2(REPO / 'infra' / 'aws' / asset, aws_assets / asset)
            # Keep resource declarations intact; replace only backend/provider setup in this fixture.
            (target / 'versions.tf').write_text('''terraform {
  required_providers {
    aws = { source = "hashicorp/aws", version = "~> 6.0" }
    archive = { source = "hashicorp/archive" }
  }
}
''')
            (target / 'fixture.auto.tfvars.json').write_text(json.dumps(FIXTURE))
            mirror = target / 'terraform.rc'
            mirror.write_text('''provider_installation {
  filesystem_mirror {
    path = ''' + json.dumps(str(source / '.terraform/providers')) + '''
    include = ["registry.terraform.io/hashicorp/aws", "registry.terraform.io/hashicorp/archive"]
  }
}
''')
            env = {key: value for key, value in os.environ.items()
                   if not key.startswith(('AWS_', 'TF_VAR_', 'TF_CLI_ARGS'))}
            env.update(TF_CLI_CONFIG_FILE=str(mirror), TF_IN_AUTOMATION='true',
                       AWS_EC2_METADATA_DISABLED='true', AWS_CONFIG_FILE=os.devnull,
                       AWS_SHARED_CREDENTIALS_FILE=os.devnull, HTTPS_PROXY='http://127.0.0.1:9',
                       HTTP_PROXY='http://127.0.0.1:9', NO_PROXY='')
            for arguments in (['init', '-input=false', '-lockfile=readonly', '-no-color'], ['graph']):
                result = subprocess.run(['terraform', f'-chdir={target}', *arguments],
                                        env=env, capture_output=True, text=True, timeout=30)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            for rule in ('api',):
                self.assertIn(f'"aws_lb_listener_rule.{rule}" -> "aws_lb_listener_rule.maintenance"',
                              result.stdout, f'{rule} could be created before the503 gate: {result.stdout}')


if __name__ == '__main__':
    unittest.main()
