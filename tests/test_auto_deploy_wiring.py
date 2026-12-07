"""Local contract checks for binary-compatible Windows auto-deploy CLI wiring."""
from pathlib import Path
import ipaddress
import json
import unittest

BASE = Path(__file__).parents[1]


class AutoDeployWiringTests(unittest.TestCase):
    def content(self, name):
        return (BASE / name).read_text(encoding='utf-8-sig')

    def test_existing_binary_is_still_compatible_with_env_action_hint(self):
        host = self.content('src/AppHost.cs')
        worker = self.content('scripts/Deploy-Worker.ps1')
        panel = self.content('scripts/Deployment-Panel.ps1')
        self.assertIn('"--deploy"', host)
        self.assertIn("$psi.Arguments='--deploy status '+$ctx.jobId", panel)
        self.assertIn('LETHE_ONE_UDP_DEPLOY_ACTION', panel)
        self.assertIn('^(udp-install|udp-remove|auto-install):', worker)
        self.assertIn("if($Action -eq 'auto-install')", worker)

    def test_server_stage_uploads_all_python_dependencies(self):
        worker = self.content('scripts/Deploy-Worker.ps1')
        for name in ('autodeploy.py', 'firewall_manager.py', 'deploy.py', 'removal.py', 'udp_sidecar.py'):
            self.assertIn(name, worker)
        bootstrap = self.content('server/bootstrap.sh')
        self.assertIn('if [ "$action" = auto-install ]', bootstrap)
        self.assertIn('$stage/autodeploy.py', bootstrap)

    def test_gui_has_working_auto_button(self):
        panel = self.content('scripts/Deployment-Panel.ps1')
        self.assertIn("$d.Controls.AddRange(@($check,$install,$remove,$close))", panel)
        self.assertIn("$install.Add_Click({Launch-Deploy 'auto-install'})", panel)
        self.assertIn("$r.status -ne 'auto_installed'", panel)
        self.assertIn('Start-Udp-H3.ps1', self.content('scripts/02-Start-One.ps1'))

    def test_default_profile_no_longer_contains_users_server_ip(self):
        conf = json.loads(self.content('settings.json'))
        networks = [ipaddress.ip_network(cidr) for cidr in ('192.0.2.0/24', '198.51.100.0/24', '203.0.113.0/24')]
        for key in ('vpsIp', 'exitIp'):
            self.assertTrue(any(ipaddress.ip_address(conf[key]) in net for net in networks))
        self.assertEqual(conf['transportMode'], 'https')
        self.assertEqual(conf['physicalInterface'], '')
        self.assertEqual(conf['udpPort'], 443)
        template = json.loads(self.content('scripts/tun.template.json'))
        self.assertEqual(template['inbounds'][0]['route_exclude_address'][0], conf['vpsIp'] + '/32')

    def test_existing_tcp_path_kept_separate(self):
        init = self.content('scripts/02-Start-One.ps1')
        self.assertIn("if([string]$c.transportMode -eq 'udp-h3')", init)
        self.assertIn('NaiveProxy', init)

    def test_documentation_installer_exists(self):
        self.assertTrue((BASE / 'docs/AUTO-DEPLOY-RU.md').is_file())
        self.assertIn('Установить сервер', self.content('docs/AUTO-DEPLOY-RU.md'))


if __name__ == '__main__':
    unittest.main()
