"""Firewall manager tests (offline; never execute nft/ufw/systemctl)."""
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch, Mock

sys.path.insert(0, str(Path(__file__).parents[1] / 'server'))
import firewall_manager as f

PANDA = [
    {'metainfo': {'version': '1.0'}},
    {'table': {'family': 'inet', 'name': 'panda_firewall'}},
    {'chain': {'family': 'inet', 'table': 'panda_firewall', 'name': 'input',
               'type': 'filter', 'hook': 'input', 'prio': -10, 'policy': 'drop'}},
    {'rule': {'family': 'inet', 'table': 'panda_firewall', 'chain': 'input',
              'expr': [{'match': {'left': {'payload': {'protocol': 'tcp', 'field': 'dport'}},
                                  'op': '==', 'right': 443}}, {'accept': None}]}}
]


class FirewallManagerTests(unittest.TestCase):
    def scan(self, rules, scope='udp'):
        with patch.object(f, '_ufw_active', return_value=False), patch.object(f, '_nft_ruleset', return_value=rules):
            return f.plan(scope, '93.184.216.34')

    def test_clean_firewall_does_not_create_rules(self):
        self.assertEqual(self.scan([]), [])
        self.assertEqual(self.scan([], 'tcp'), [])

    def test_panda_drop_gets_scoped_udp_allow(self):
        rules = self.scan(PANDA)
        self.assertEqual(len(rules), 1)
        self.assertEqual((rules[0]['family'], rules[0]['table'], rules[0]['chain']), ('inet', 'panda_firewall', 'input'))
        self.assertEqual((rules[0]['ip'], rules[0]['proto'], rules[0]['port']), ('93.184.216.34', 'udp', 443))
        self.assertRegex(rules[0]['marker'], r'^LETHEAUTO-[a-f0-9]{16}$')

    def test_panda_drop_gets_tcp_http_and_https(self):
        rules = self.scan(PANDA, 'tcp')
        self.assertEqual({(r['proto'], r['port']) for r in rules}, {('tcp', 80), ('tcp', 443)})

    def test_panda_with_fail2ban_ssh_reject_is_supported(self):
        f2b = [{'chain': {'family': 'inet', 'table': 'f2b-table', 'name': 'f2b-chain',
                           'type': 'filter', 'hook': 'input', 'policy': 'accept'}},
               {'rule': {'family': 'inet', 'table': 'f2b-table', 'chain': 'f2b-chain',
                         'expr': [{'match': {'left': {'payload': {'protocol': 'tcp', 'field': 'dport'}},
                                             'op': '==', 'right': 22}}, {'reject': {'type': 'icmpx'}}]}}]
        self.assertEqual(len(self.scan(PANDA + f2b)), 1)

    def test_multiple_drop_chains_each_get_allow(self):
        both = PANDA + [{'chain': {'family': 'ip', 'table': 'filter', 'name': 'INPUT',
                                   'type': 'filter', 'hook': 'input', 'policy': 'drop'}}]
        self.assertEqual(len(self.scan(both)), 2)

    def test_ufw_active_uses_native_provider(self):
        with patch.object(f, '_ufw_active', return_value=True), patch.object(f, '_nft_ruleset') as nft:
            rules = f.plan('udp', '93.184.216.34', 8443)
        self.assertEqual(rules[0]['provider'], 'ufw')
        self.assertEqual(rules[0]['port'], 8443)
        nft.assert_called_once_with()

    def test_unknown_drop_in_accept_chain_is_fail_closed(self):
        drop = [{'chain': {'family': 'inet', 'table': 'foreign', 'name': 'input',
                           'type': 'filter', 'hook': 'input', 'policy': 'accept'}},
                {'rule': {'family': 'inet', 'table': 'foreign', 'chain': 'input',
                          'expr': [{'jump': {'target': 'other'}}]}}]
        with self.assertRaises(f.FirewallError):
            self.scan(drop)

    def test_no_user_controlled_command_injection(self):
        for bad in ('1.2.3.4; flush ruleset', '127.0.0.1 and stuff', '0.0.0.0/0'):
            with self.subTest(ip=bad), self.assertRaises(ValueError):
                f.plan('tcp', bad)

    def test_apply_nft_is_idempotent_and_only_inserts_input_rule(self):
        entry = self.scan(PANDA)[0]
        with patch.object(f, '_nft_ruleset', return_value=PANDA), patch.object(f, 'run', return_value=Mock(returncode=0)) as run:
            self.assertTrue(f._apply(entry))
        call = run.call_args.args[0]
        self.assertEqual(call[:7], ['nft', 'insert', 'rule', 'inet', 'panda_firewall', 'input', 'ip'])
        self.assertIn(entry['marker'], call)
        self.assertNotIn('flush', call)
        listed = PANDA + [{'rule': {'family': 'inet', 'table': 'panda_firewall', 'chain': 'input',
                                    'comment': entry['marker'], 'handle': 23}}]
        with patch.object(f, '_nft_ruleset', return_value=listed), patch.object(f, 'run') as run:
            self.assertFalse(f._apply(entry)); run.assert_not_called()

    def test_delete_checks_our_comment_and_packet_match(self):
        entry = self.scan(PANDA)[0]
        listed = PANDA + [{'rule': {'family': 'inet', 'table': 'panda_firewall', 'chain': 'input',
                                    'comment': entry['marker'], 'handle': 23,
                                    'expr': [{'match': {'left': 'ip daddr', 'right': entry['ip']}},
                                             {'match': {'left': 'udp dport', 'right': 443}},
                                             {'accept': None}]}}]
        with patch.object(f, '_nft_ruleset', return_value=listed), patch.object(f, 'run') as run:
            f._remove(entry)
        self.assertEqual(run.call_args.args[0], ['nft', 'delete', 'rule', 'inet', 'panda_firewall', 'input', 'handle', '23'])
        with patch.object(f, '_nft_ruleset', return_value=PANDA), patch.object(f, 'run') as run:
            f._remove(entry)
            run.assert_not_called()

    def test_no_foreign_state_overwrite(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / 'firewall'; root.mkdir()
            (root / 'foreign').write_text('keep')
            with patch.object(f, 'ROOT', root), patch.object(f, 'STATE', root / 'state.json'), \
                 patch.object(f, 'plan', return_value=[]):
                with self.assertRaises(f.FirewallError):
                    f.ensure('udp', '93.184.216.34')
            self.assertTrue((root / 'foreign').exists())

    def test_idempotent_repeat(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / 'state';root.mkdir()
            e = self.scan(PANDA)[0]
            (root / 'state.json').write_text(json.dumps({'owner': f.OWNER, 'scopes': {'udp': [e]}}))
            with patch.object(f, 'ROOT', root), patch.object(f, 'STATE', root / 'state.json'), \
                 patch.object(f, 'plan', return_value=[e]), patch.object(f, '_apply', return_value=False) as apply, \
                 patch.object(f, '_setup_unit'), patch.object(f, '_write_state'):
                self.assertFalse(f.ensure('udp', '93.184.216.34'))
                apply.assert_called_once_with(e)

    def test_systemd_runs_owned_only_and_after_firewalls(self):
        unit = f._unit_text()
        self.assertIn('After=network-online.target nftables.service', unit)
        self.assertIn('panda-firewall.service', unit)
        self.assertIn('firewall_manager.py reapply', unit)
        self.assertNotIn('iptables -F', unit)


if __name__ == '__main__':
    unittest.main()
