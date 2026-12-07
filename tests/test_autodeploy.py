"""Universal deploy orchestration regression tests. Offline, all side effects mocked."""
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parents[1] / 'server'))
import autodeploy as a

IP = '93.184.216.34'
DOMAIN = 'vpn.example.net'


def request():
    return {'vpsDomain': DOMAIN, 'vpsIp': IP, 'exitIp': '1.1.1.1',
            'email': 'admin@example.net', 'vpnUser': 'lethe',
            'vpnPassword': 'really-long-password-1234',
            'udpPort': 443, 'udpPassword': '1234567890_1234567890_1234567890'}


def installed():
    return {'status': 'installed', 'installed': True, 'managed': True,
            'removable': True, 'running': True, 'domain': DOMAIN, 'kind': 'legacy'}


def absent():
    return {'status': 'absent', 'installed': False, 'message': 'empty'}


def udp_installed(running=True):
    return {'status': 'udp_installed', 'udpInstalled': True, 'udpRunning': running,
            'udpPort': 443, 'domain': DOMAIN}


class AutoDeployTests(unittest.TestCase):
    def mocks(self):
        import contextlib
        st = contextlib.ExitStack()
        def p(module, name, **args):
            return st.enter_context(patch.object(module, name, **args))
        p(a, 'dependencies')
        p(a.deploy, 'step')
        p(a.deploy, 'validate', side_effect=lambda c: c)
        p(a.udp, 'validate', side_effect=lambda c: c)
        p(a.fw, 'plan', return_value=[])
        p(a.fw, 'ensure', return_value=True)
        p(a.fw, 'forget')
        p(a.deploy, 'network_check')
        p(a.deploy, 'install', return_value=installed())
        p(a.udp, 'install', return_value=udp_installed())
        p(a.udp, 'active', return_value=True)
        return st

    def test_clean_debian_installs_tcp_then_udp(self):
        with self.mocks(), patch.object(a.deploy, 'status', return_value=absent()), \
             patch.object(a.udp, 'status', side_effect=[{'status': 'udp_absent'}, udp_installed()]), \
             patch.object(a.deploy, 'install', return_value=installed()) as tcp, \
             patch.object(a.udp, 'install', return_value=udp_installed()) as udp:
            result = a.install(request())
            self.assertEqual(result['status'], 'auto_installed')
            tcp.assert_called_once(); udp.assert_called_once()

    def test_existing_legacy_tcp_is_never_reinstalled(self):
        with self.mocks(), patch.object(a.deploy, 'status', return_value=installed()), \
             patch.object(a.udp, 'status', side_effect=[{'status': 'udp_absent'}, udp_installed()]), \
             patch.object(a.deploy, 'install') as tcp, patch.object(a.udp, 'install', return_value=udp_installed()) as udp:
            result = a.install(request())
            self.assertTrue(result['udpRunning'])
            tcp.assert_not_called(); udp.assert_called_once()

    def test_repeat_install_checks_password_without_reinstalling(self):
        with self.mocks(), patch.object(a.deploy, 'status', return_value=installed()), \
             patch.object(a.udp, 'status', side_effect=[udp_installed(), udp_installed(), udp_installed()]), \
             patch.object(a.deploy, 'install') as tcp, patch.object(a.udp, 'install', return_value=udp_installed()) as udp:
            result = a.install(request())
            self.assertEqual(result['status'], 'auto_installed')
            tcp.assert_not_called(); udp.assert_called_once()

    def test_foreign_tcp_stops_before_apt(self):
        other = {**installed(), 'managed': False}
        with self.mocks(), patch.object(a.deploy, 'status', return_value=other), \
             patch.object(a, 'dependencies') as apt:
            with self.assertRaises(a.AutoError): a.install(request())
            apt.assert_not_called()

    def test_missing_existing_tcp_profile_is_reported_before_changes(self):
        cfg = {**request(), 'tcpProfileCreated': True}
        with self.mocks(), patch.object(a.deploy, 'status', return_value=installed()), \
             patch.object(a, 'dependencies') as apt:
            with self.assertRaisesRegex(a.AutoError, 'профиль'):
                a.install(cfg)
            apt.assert_not_called()

    def test_wrong_domain_blocks_install(self):
        with self.mocks(), patch.object(a.deploy, 'status', return_value={**installed(), 'domain': 'different.net'}):
            with self.assertRaisesRegex(a.AutoError, 'Домен'):
                a.install(request())

    def test_udp_failure_preserves_tcp(self):
        with self.mocks(), patch.object(a.deploy, 'status', return_value=installed()), \
             patch.object(a.udp, 'status', return_value={'status': 'udp_absent'}), \
             patch.object(a.udp, 'install', side_effect=RuntimeError('simulated')), \
             patch.object(a.deploy, 'install') as tcp:
            with self.assertRaisesRegex(a.AutoError, 'HTTPS/TCP сохранён'):
                a.install(request())
            tcp.assert_not_called()

    def test_stopped_owned_udp_can_restart(self):
        with self.mocks(), patch.object(a.deploy, 'status', return_value=installed()), \
             patch.object(a.udp, 'status', side_effect=[udp_installed(False), udp_installed(False), udp_installed(True)]), \
             patch.object(a.udp, 'install', return_value=udp_installed(False)), \
             patch.object(a, '_repair_udp_unit') as repair, patch.object(a.deploy, 'run') as run:
            self.assertEqual(a.install(request())['status'], 'auto_installed')
            repair.assert_called_once(); run.assert_called_once_with(['systemctl', 'restart', 'lethe-udp.service'])

    def test_tcp_install_failure_removes_only_new_tcp_exception(self):
        with self.mocks(), patch.object(a.deploy, 'status', return_value=absent()), \
             patch.object(a.udp, 'status', return_value={'status': 'udp_absent'}), \
             patch.object(a.deploy, 'install', side_effect=RuntimeError('simulated')), \
             patch.object(a.fw, 'forget') as forget:
            with self.assertRaises(RuntimeError): a.install(request())
            forget.assert_called_once_with('tcp')

    def test_conflicting_udp_does_not_mutate_existing_tcp(self):
        with self.mocks(), patch.object(a.deploy, 'status', return_value=installed()), \
             patch.object(a.udp, 'status', return_value={'status': 'udp_conflict'}), \
             patch.object(a, 'dependencies') as apt:
            with self.assertRaises(a.AutoError): a.install(request())
            apt.assert_not_called()


if __name__ == '__main__':
    unittest.main()
