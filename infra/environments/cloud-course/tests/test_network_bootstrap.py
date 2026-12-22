import contextlib
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch
import urllib.error


TEMPLATE = Path(__file__).resolve().parents[1] / 'templates/host-bootstrap.sh.tftpl'


class BootstrapNetworkTests(unittest.TestCase):
    def gate(self):
        return TEMPLATE.read_text().split("<<'ECOMMERCE_NETWORK'\n", 1)[1].split('\nECOMMERCE_NETWORK', 1)[0]

    def test_eip_association_delay_is_waited_out_before_package_downloads(self):
        with patch('urllib.request.urlopen', side_effect=[urllib.error.URLError('EIP pending'), contextlib.nullcontext()]) as request:
            with patch('time.sleep') as sleep:
                exec(compile(self.gate(), str(TEMPLATE), 'exec'), {})
        self.assertEqual(request.call_count, 2)
        sleep.assert_called_once_with(5)

    def test_unavailable_network_aborts_with_a_bounded_actionable_error(self):
        with patch('urllib.request.urlopen', side_effect=urllib.error.URLError('network unavailable')) as request:
            with patch('time.sleep') as sleep:
                with self.assertRaisesRegex(SystemExit, 'waiting for EIP association'):
                    exec(compile(self.gate(), str(TEMPLATE), 'exec'), {})
        self.assertEqual(request.call_count, 12)
        self.assertEqual(sleep.call_count, 11)

    def test_rendered_bootstrap_has_valid_shell_syntax(self):
        text = TEMPLATE.read_text()
        values = {'host_key': 'c', 'region': 'ap-southeast-1',
                  'data_volume_id': 'vol-0123456789abcdef0',
                  'data_mount_path': '/srv/ecommerce/simulator',
                  'cloudwatch_config': '{"agent":{},"metrics":{"namespace":"CWAgent"}}'}
        for key, value in values.items():
            text = text.replace('${' + key + '}', value)
        result = subprocess.run(['bash', '-n'], input=text, text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)


if __name__ == '__main__':
    unittest.main()
