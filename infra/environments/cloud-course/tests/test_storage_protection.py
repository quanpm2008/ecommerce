"""Run the real destroy planner on disposable local state, without AWS reads or writes."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


REPO = Path(__file__).resolve().parents[4]
FIXTURE = {
    "aws_account_id": "123456789012", "domain_name": "example.test",
    "project_start_at": "2026-12-01T00:00:00Z", "project_end_at": "2027-01-01T00:00:00Z",
    "frontend_origin": "https://shop.example.test", "contact_email": "operator@example.test",
    "image_release": "a" * 40, "ubuntu_ami_id": "ami-0123456789abcdef0",
    "postgres_engine_version": "16.6", "final_snapshot_identifier": "fixture-final",
    "forecast_total_usd": 100, "retain_legacy_app_hosts": True,
    "retain_legacy_simulator_volume": True,
}


class StorageProtectionTests(unittest.TestCase):
    def refuse_destroy(self, source, protected, fixture_overrides=None):
        self.assertTrue((source / '.terraform/providers').is_dir(),
                        f'Run terraform -chdir={source.relative_to(REPO)} init -backend=false first')
        with tempfile.TemporaryDirectory(prefix='ecommerce-protection-') as directory:
            root = Path(directory)
            target = root / 'infra' / 'environments' / 'cloud-course'
            target.mkdir(parents=True)
            for path in source.glob('*.tf'):
                # The environment's S3 backend/provider are replaced only in this
                # disposable fixture; protected resource declarations stay intact.
                if path.name != 'versions.tf':
                    shutil.copy2(path, target / path.name)
            shutil.copy2(source / '.terraform.lock.hcl', target / '.terraform.lock.hcl')
            if (source / 'templates').exists():
                shutil.copytree(source / 'templates', target / 'templates')
            aws_assets = root / 'infra' / 'aws'
            aws_assets.mkdir(parents=True)
            for asset in ('fargate-services.json.tftpl', 'fargate-entrypoint.sh', 'start-service.sh'):
                shutil.copy2(REPO / 'infra' / 'aws' / asset, aws_assets / asset)
            # Use only the already-installed provider as an unpacked filesystem mirror.
            # No registry discovery, AWS credentials, or real remote state participates.
            mirror = target / 'terraform.rc'
            mirror.write_text("""provider_installation {
  filesystem_mirror {
    path = """ + json.dumps(str(source / '.terraform/providers')) + """
    include = ["registry.terraform.io/hashicorp/aws"]
  }
}
""")
            (target / 'proof_override.tf').write_text('''
terraform {
  required_providers {
    aws = { source = "hashicorp/aws", version = "~> 6.0" }
  }
}
provider "aws" {
  region = "ap-southeast-1"
  profile = null
  allowed_account_ids = []
  access_key = "offline-fixture-key"
  secret_key = "offline-fixture-secret"
  skip_credentials_validation = true
  skip_requesting_account_id = true
  skip_metadata_api_check = true
}
''')
            env = {key: value for key, value in os.environ.items()
                   if not key.startswith(('AWS_', 'TF_VAR_', 'TF_CLI_ARGS'))}
            env.update(AWS_EC2_METADATA_DISABLED='true', AWS_CONFIG_FILE=os.devnull,
                       AWS_SHARED_CREDENTIALS_FILE=os.devnull, TF_IN_AUTOMATION='true',
                       HTTPS_PROXY='http://127.0.0.1:9', HTTP_PROXY='http://127.0.0.1:9', NO_PROXY='',
                       TF_CLI_CONFIG_FILE=str(mirror))
            def run(*args):
                return subprocess.run(['terraform', f'-chdir={target}', *args],
                                      env=env, text=True, capture_output=True, timeout=30)
            initialized = run('init', '-input=false', '-lockfile=readonly', '-no-color')
            self.assertEqual(initialized.returncode, 0, initialized.stdout + initialized.stderr)
            schema_result = run('providers', 'schema', '-json')
            self.assertEqual(schema_result.returncode, 0, schema_result.stderr)
            schemas = json.loads(schema_result.stdout)['provider_schemas']['registry.terraform.io/hashicorp/aws']['resource_schemas']
            resources = {}
            for resource_type, name, index in protected:
                key = (resource_type, name)
                resource = resources.setdefault(key, {
                    'mode': 'managed', 'type': resource_type, 'name': name,
                    'provider': 'provider["registry.terraform.io/hashicorp/aws"]', 'instances': []})
                instance = {'schema_version': schemas[resource_type]['version'],
                            'attributes': {'id': 'offline-fixture'}, 'sensitive_attributes': []}
                if index is not None:
                    instance['index_key'] = index
                resource['instances'].append(instance)
            state = {'version': 4, 'terraform_version': '1.10.0', 'serial': 1,
                     'lineage': '12345678-1234-1234-1234-123456789012',
                     'outputs': {}, 'resources': list(resources.values())}
            state_file = target / 'protected.tfstate'
            state_file.write_text(json.dumps(state))
            if source.name == 'cloud-course':
                inputs = dict(FIXTURE)
                inputs.update(fixture_overrides or {})
            else:
                inputs = {'aws_account_id': FIXTURE['aws_account_id']}
            (target / 'inputs.tfvars.json').write_text(json.dumps(inputs))
            result = run('plan', '-destroy', '-refresh=false', '-input=false', '-no-color',
                         '-state=' + str(state_file), '-var-file=inputs.tfvars.json')
            output = result.stdout + result.stderr
            self.assertNotEqual(result.returncode, 0, output)
            self.assertIn('lifecycle.prevent_destroy', output)
            for resource_type, name, index in protected:
                address = f'{resource_type}.{name}' + (f'["{index}"]' if index is not None else '')
                self.assertIn(address, output)

    def test_state_bucket_cannot_be_destroyed(self):
        self.refuse_destroy(REPO / 'infra/bootstrap', [('aws_s3_bucket', 'state', None)])

    def test_disabling_retention_cannot_destroy_existing_simulator_volume(self):
        self.refuse_destroy(REPO / 'infra/environments/cloud-course',
                            [('aws_ebs_volume', 'data', 'c')],
                            {'retain_legacy_simulator_volume': False})

    def test_database_media_artifacts_and_both_data_volumes_cannot_be_destroyed(self):
        self.refuse_destroy(REPO / 'infra/environments/cloud-course', [
            ('aws_db_instance', 'main', None), ('aws_s3_bucket', 'media', None),
            ('aws_s3_bucket', 'artifacts', None), ('aws_ebs_volume', 'data', 'c'),
            ('aws_ebs_volume', 'data', 'd')])


if __name__ == '__main__':
    unittest.main()
