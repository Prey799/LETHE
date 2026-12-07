"""Offline tests of optional Hysteria2 sidecar. No root, network, or VPS access."""
import importlib.util
import json
import os
import subprocess
from types import SimpleNamespace
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch, Mock

path = Path(__file__).parents[1] / 'server' / 'udp_sidecar.py'
spec = importlib.util.spec_from_file_location('udp_sidecar', path)
u = importlib.util.module_from_spec(spec)
spec.loader.exec_module(u)


class UdpSidecarTests(unittest.TestCase):
    def example(self):
        return dict(vpsDomain='vpn.example.org', vpsIp='93.184.216.34',
                    exitIp='1.1.1.1', udpPort=443,
                    udpPassword='long_private_password_0123456789_abcd')

    def test_invalid_config_rejected(self):
        for change in (
            {'vpsDomain': 'vpn.example.org;rm -rf /'},
            {'vpsDomain': 'vpn..example.org'},
            {'vpsIp': '127.0.0.1'},
            {'exitIp': '192.168.1.10'},
            {'udpPort': 4433},
            {'udpPort': -1},
            {'udpPassword': 'abc'},
            {'udpPassword': 'BAD\nPASSWORD_0123456789_0123456789'},
        ):
            with self.subTest(change=change), self.assertRaises(u.UdpError):
                u.validate({**self.example(), **change})

    def test_udp_systemd_unit_allows_netlink_without_touching_tcp(self):
        # Guard against the crash on Debian 13:
        # FATAL initialize network: create netlink socket:
        # address family not supported by protocol
        import inspect
        install_source = inspect.getsource(u.install)
        self.assertIn('RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX AF_NETLINK', install_source)
        self.assertIn('CapabilityBoundingSet=CAP_NET_BIND_SERVICE', install_source)
        self.assertIn('User=lethe-udp', install_source)
        self.assertIn('ExecStart=/opt/lethe-udp/sing-box run -c /etc/lethe-udp/config.json', install_source)
        self.assertNotIn('systemctl restart caddy', install_source.lower())

    def test_server_has_real_http3_masquerade(self):
        c = u.validate(self.example())
        cfg = u.make_config(c)
        ingress = cfg['inbounds'][0]
        self.assertEqual(ingress['type'], 'hysteria2')
        self.assertEqual(ingress['listen_port'], 443)
        self.assertEqual(ingress['masquerade'], {'type': 'file', 'directory': str(u.SITE)})
        self.assertTrue(ingress['tls']['enabled'])
        self.assertEqual(ingress['users'][0]['password'], c['udpPassword'])
        self.assertEqual(cfg['route']['final'], 'direct')
        self.assertNotIn('obfs', ingress)  # preserves recognizable QUIC/HTTP3 fingerprint
        self.assertNotIn('caddy', str(cfg).lower())

    def test_nat_does_not_touch_caddy(self):
        text = u.nft_config(12345, '1.1.1.1')
        self.assertIn('meta skuid 12345', text)
        self.assertIn('table ip lethe_udp_egress', text)
        self.assertNotIn('flush', text)
        self.assertNotIn('lethe_v060', text)
        with self.assertRaises(ValueError): u.nft_config(12345, '8.8.8.8; nft flush ruleset')

    def test_absent_status_is_readonly(self):
        with tempfile.TemporaryDirectory() as tmp, patch.multiple(
            u, BASE=Path(tmp) / 'etc', BIN_DIR=Path(tmp) / 'opt',
            SITE=Path(tmp) / 'site', STATE=Path(tmp) / 'state',
            SERVICE=Path(tmp) / 'unit', TIMER_SERVICE=Path(tmp) / 'cert.service',
            TIMER=Path(tmp) / 'cert.timer', EGRESS_SERVICE=Path(tmp) / 'egress.service'
        ):
            self.assertEqual(u.status()['status'], 'udp_absent')
            self.assertEqual(list(Path(tmp).iterdir()), [])

    def test_foreign_partial_install_is_not_claimed(self):
        with tempfile.TemporaryDirectory() as tmp, patch.multiple(
            u, BASE=Path(tmp) / 'etc', BIN_DIR=Path(tmp) / 'opt',
            SITE=Path(tmp) / 'site', STATE=Path(tmp) / 'state',
            SERVICE=Path(tmp) / 'unit', TIMER_SERVICE=Path(tmp) / 'cert.service',
            TIMER=Path(tmp) / 'cert.timer', EGRESS_SERVICE=Path(tmp) / 'egress.service'
        ):
            (Path(tmp) / 'etc').mkdir()
            self.assertEqual(u.status()['status'], 'udp_conflict')

    def test_incomplete_snat_is_a_conflict_not_an_installed_server(self):
        c = self.example()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            base = root / 'etc'
            base.mkdir()
            (base / 'manifest.json').write_text(json.dumps({
                'product': 'LETHE-UDP', 'port': 443, 'domain': c['vpsDomain'],
                'vpsIp': c['vpsIp'], 'exitIp': c['exitIp']
            }))
            with patch.object(u, 'BASE', base), patch.object(u, 'EGRESS_SERVICE', root / 'egress.unit'), \
                 patch.object(u, 'owned_layout', return_value=True), patch.object(u, 'active', return_value=False):
                self.assertEqual(u.status()['status'], 'udp_conflict')
                (base / 'egress.nft').write_text('our table')
                (root / 'egress.unit').write_text('our service')
                self.assertEqual(u.status()['status'], 'udp_installed')
                (root / 'egress.unit').unlink()
                self.assertEqual(u.status()['status'], 'udp_conflict')

    def test_foreign_file_blocks_udp_removal_without_side_effects(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            paths = dict(BASE=root / 'etc', BIN_DIR=root / 'opt', SITE=root / 'site',
                         STATE=root / 'state', SERVICE=root / 'unit',
                         TIMER_SERVICE=root / 'cert.service', TIMER=root / 'cert.timer',
                         EGRESS_SERVICE=root / 'egress.service')
            for key in ('BASE', 'BIN_DIR', 'SITE', 'STATE'):
                paths[key].mkdir()
            (paths['BASE'] / 'certs').mkdir()
            (paths['SITE'] / 'foreign.txt').write_text('keep me')
            with patch.multiple(u, **paths), patch.object(u, 'status', return_value={
                    'status': 'udp_installed', 'udpInstalled': True}), \
                 patch.object(u, 'run') as run, patch.object(u, 'owned_service', return_value=True):
                with self.assertRaisesRegex(u.UdpError, 'посторонний'):
                    u.remove()
                run.assert_not_called()
                self.assertEqual((paths['SITE'] / 'foreign.txt').read_text(), 'keep me')

    def test_existing_server_same_password_is_idempotent(self):
        c = self.example()
        with tempfile.TemporaryDirectory() as tmp, patch.object(u, 'BASE', Path(tmp)), patch.object(
            u, 'status', return_value={'status': 'udp_installed', 'domain': c['vpsDomain'],
                                      'udpPort': 443, 'udpRunning': True}
        ), patch.object(u, 'tls_check') as tls:
            (Path(tmp) / 'manifest.json').write_text(json.dumps({'vpsIp': c['vpsIp'], 'exitIp': c['exitIp']}))
            (Path(tmp) / 'config.json').write_text(json.dumps(u.make_config(c)))
            self.assertEqual(u.install(c)['status'], 'udp_installed')
            tls.assert_not_called()

    def test_existing_server_other_password_never_claims_success(self):
        c = self.example()
        with tempfile.TemporaryDirectory() as tmp, patch.object(u, 'BASE', Path(tmp)), patch.object(
            u, 'status', return_value={'status': 'udp_installed', 'domain': c['vpsDomain'], 'udpPort': 443}
        ), patch.object(u, 'run') as run:
            other = {**c, 'udpPassword': 'different_password_0123456789_abcd'}
            (Path(tmp) / 'manifest.json').write_text(json.dumps({'vpsIp': c['vpsIp'], 'exitIp': c['exitIp']}))
            (Path(tmp) / 'config.json').write_text(json.dumps(u.make_config(other)))
            with self.assertRaisesRegex(u.UdpError, 'Пароль UDP'): u.install(c)
            run.assert_not_called()

    def test_bad_download_hash_never_extracts(self):
        import io
        with tempfile.TemporaryDirectory() as tmp, patch.object(
            u.urllib.request, 'urlopen', return_value=io.BytesIO(b'NOT_VALID_SIGNED_ARCHIVE')
        ), patch.object(u.tarfile, 'open') as tar, patch.object(u, 'run') as run:
            with self.assertRaises(u.UdpError): u.download_singbox(Path(tmp) / 'sing-box')
            tar.assert_not_called()
            run.assert_not_called()


    def test_xdg_data_home_from_trusted_legacy_unit(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            units = base / 'units'
            units.mkdir()
            (units / 'https-tunnel-caddy.service').write_text(
                '[Service]\nUser=https-tunnel-caddy\n'
                'Environment="HOME=/var/lib/https-tunnel-caddy" '
                '"XDG_DATA_HOME=' + str(base / 'custom-data') + '"\n'
            )
            def lookup(name):
                if name == 'https-tunnel-caddy':
                    return SimpleNamespace(pw_uid=1020, pw_dir='/var/lib/https-tunnel-caddy')
                raise KeyError(name)
            with patch.object(u, 'CADDY_UNIT_DIR', units), patch.object(u, 'PROC_DIR', base / 'nonexistent-proc'), \
                 patch.object(u.pwd, 'getpwnam', side_effect=lookup):
                roots = u._caddy_certificate_roots()
            self.assertIn(base / 'custom-data/caddy/certificates', roots)
            self.assertIn(Path('/var/lib/https-tunnel-caddy/.local/share/caddy/certificates'), roots)

    def test_unrelated_unit_user_is_not_trusted(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            units = base / 'units'
            units.mkdir()
            (units / 'https-tunnel-caddy.service').write_text(
                '[Service]\nUser=nobody\nEnvironment=XDG_DATA_HOME=/untrusted/overwritten\n'
            )
            with patch.object(u, 'CADDY_UNIT_DIR', units), patch.object(u, 'PROC_DIR', base / 'nonexistent-proc'), \
                 patch.object(u.pwd, 'getpwnam', side_effect=lambda name: SimpleNamespace(pw_uid=1020, pw_dir='/var/lib/https-tunnel-caddy')):
                roots = u._caddy_certificate_roots()
            self.assertNotIn(Path('/untrusted/overwritten/caddy/certificates'), roots)

    def test_valid_ecdsa_certificate_from_custom_caddy_store(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / 'other-data/caddy/certificates'
            loc = root / 'acme-v02.api.letsencrypt.org-directory/vpn.example.org'
            loc.mkdir(parents=True)
            cert = loc / 'vpn.example.org.crt'
            key = loc / 'vpn.example.org.key'
            subprocess.run(['openssl','req','-x509','-newkey','ec','-pkeyopt','ec_paramgen_curve:P-256',
                            '-nodes','-days','30','-subj','/CN=vpn.example.org',
                            '-addext','subjectAltName=DNS:vpn.example.org',
                            '-keyout',str(key),'-out',str(cert)],
                           check=True, capture_output=True)
            self.assertTrue(u.matches_cert(cert, key, 'vpn.example.org'))
            with patch.object(u, '_caddy_certificate_roots', return_value=[root]):
                self.assertEqual(u.find_caddy_cert('vpn.example.org'), (cert, key))
            # A different key must never be accepted, even if the SAN is correct.
            other_key = base / 'bad.key'
            subprocess.run(['openssl','ecparam','-name','prime256v1','-genkey','-noout','-out',str(other_key)],
                           check=True, capture_output=True)
            other_key.replace(key)
            with patch.object(u, '_caddy_certificate_roots', return_value=[root]):
                with self.assertRaisesRegex(u.UdpError, 'не соответствует'):
                    u.find_caddy_cert('vpn.example.org')

    def test_cert_failure_explains_missing_store(self):
        with tempfile.TemporaryDirectory() as tmp:
            with patch.object(u, '_caddy_certificate_roots', return_value=[Path(tmp) / 'missing']):
                with self.assertRaisesRegex(u.UdpError, 'HOME/XDG_DATA_HOME'):
                    u.find_caddy_cert('vpn.example.org')

    def test_cert_failure_explains_existing_but_empty_store(self):
        with tempfile.TemporaryDirectory() as tmp:
            with patch.object(u, '_caddy_certificate_roots', return_value=[Path(tmp)]):
                with self.assertRaisesRegex(u.UdpError, 'нет файлов сертификата'):
                    u.find_caddy_cert('vpn.example.org')

    def test_unsupported_ed25519_certificate_is_reported(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            cert = base / 'ed.crt'
            key = base / 'ed.key'
            subprocess.run(['openssl','req','-x509','-newkey','ed25519','-nodes','-days','30',
                            '-subj','/CN=vpn.example.org','-addext','subjectAltName=DNS:vpn.example.org',
                            '-keyout',str(key),'-out',str(cert)], check=True, capture_output=True)
            ok, reason = u.certificate_verdict(cert, key, 'vpn.example.org')
            self.assertFalse(ok)
            self.assertIn('RSA или ECDSA', reason)


if __name__ == '__main__':
    unittest.main(verbosity=2)
