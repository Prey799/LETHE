#!/usr/bin/env python3
"""Internal root CLI. Not imported by the public HTTP service."""
import argparse
import contextlib
import json
import os
from pathlib import Path
import secrets
import sys

from access_core import Store, clean_settings, make_profile
from server_adapter import Adapter, AdapterError, atomic_write, command, safe_regular

ETC = Path('/etc/lethe-access')
STATE = Path('/var/lib/lethe-access')
APP = Path('/opt/lethe-access')
UNIT = Path('/etc/systemd/system/lethe-access.service')
SCRIPTS = ('access_core.py', 'access_http.py', 'server_adapter.py', 'access_admin.py')


def require_root():
    if not hasattr(os, 'geteuid') or os.geteuid() != 0:
        raise AdapterError('Run this internal administrator command as root on the VPN server')


@contextlib.contextmanager
def admin_lock():
    import fcntl
    fd = os.open('/run/lock/lethe-access-admin.lock', os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    try:
        info = os.fstat(fd)
        if info.st_uid != 0 or info.st_mode & 0o077:
            raise AdapterError('Unsafe administration lock')
        fcntl.flock(fd, fcntl.LOCK_EX)
        yield
    finally:
        os.close(fd)


def service_user(create=False):
    import pwd
    try:
        account = pwd.getpwnam('lethe-access')
    except KeyError:
        if not create:
            raise AdapterError('Activation service account is missing')
        command(['useradd', '--system', '--user-group', '--home-dir', str(STATE), '--no-create-home', '--shell', '/usr/sbin/nologin', 'lethe-access'])
        account = pwd.getpwnam('lethe-access')
    if account.pw_uid == 0 or account.pw_dir != str(STATE) or account.pw_shell not in ('/usr/sbin/nologin', '/sbin/nologin', '/bin/false'):
        raise AdapterError('Existing lethe-access account is not an isolated service account')
    if any(p.pw_gid == account.pw_gid and p.pw_name != account.pw_name for p in pwd.getpwall()):
        raise AdapterError('Activation group is shared by another account')
    return account


@contextlib.contextmanager
def database_user(account):
    """No root open of service-writable SQLite, WAL or SHM paths."""
    original_groups = os.getgroups()
    original_gid, original_uid = os.getegid(), os.geteuid()
    old_umask = os.umask(0o077)
    try:
        os.setgroups([account.pw_gid])
        os.setegid(account.pw_gid)
        os.seteuid(account.pw_uid)
        yield
    finally:
        os.seteuid(original_uid)
        os.setegid(original_gid)
        os.setgroups(original_groups)
        os.umask(old_umask)


def root_file(path, max_size=4 * 1024 * 1024):
    path = safe_regular(path, max_size=max_size)
    info = path.stat()
    if info.st_uid != 0 or info.st_mode & 0o022:
        raise AdapterError('Configuration must be owned by root and not writable by other users')
    return path


def resolve_binary(path, project):
    """A known release/current symlink is allowed, but only within its owned project."""
    original, project = Path(path), Path(project).resolve(strict=True)
    resolved = original.resolve(strict=True)
    if project not in resolved.parents:
        raise AdapterError('Server executable points outside its known project')
    root_file(resolved, max_size=None)
    for parent in resolved.parents:
        if parent == project.parent:
            break
        info = parent.stat()
        if info.st_uid != 0 or info.st_mode & 0o022:
            raise AdapterError('Server executable directory is writable by other users')
    if not os.access(resolved, os.X_OK):
        raise AdapterError('Server executable is not executable')
    return str(resolved)


def checked_unit(unit, binary, config):
    data = command(['systemctl', 'show', unit, '--property=LoadState,ActiveState,ExecStart,User']).decode()
    fields = dict(line.split('=', 1) for line in data.splitlines() if '=' in line)
    start = fields.get('ExecStart', '')
    if fields.get('LoadState') != 'loaded' or fields.get('ActiveState') != 'active' or ('path=' + binary + ' ;') not in start or config not in start:
        raise AdapterError('Expected an active project-owned service: ' + unit)
    return fields


def discover(settings):
    candidates = []
    native = Path('/etc/lethe/manifest.json')
    legacy = Path('/opt/https-tunnel-lab/PROJECT')
    if native.exists():
        meta = json.loads(root_file(native).read_text())
        if meta.get('product') != 'LETHE':
            raise AdapterError('Unrecognized native installation marker')
        candidates.append((meta, {'format': 'json', 'caddyConfig': '/etc/lethe/config.json',
            'caddyBinary': '/opt/lethe/caddy', 'caddyProject': '/opt/lethe', 'caddyUnit': 'lethe-caddy.service'}))
    if legacy.exists():
        if root_file(legacy).read_text().strip() != 'HTTPS Tunnel Lab':
            raise AdapterError('Unrecognized legacy installation marker')
        meta = json.loads(root_file('/etc/https-tunnel-lab/lab.json').read_text())
        candidates.append((meta, {'format': 'caddyfile', 'caddyConfig': '/etc/https-tunnel-lab/Caddyfile',
            'caddyBinary': '/opt/https-tunnel-lab/current/bin/caddy', 'caddyProject': '/opt/https-tunnel-lab', 'caddyUnit': 'https-tunnel-caddy.service'}))
    if len(candidates) != 1:
        raise AdapterError('Exactly one existing LETHE or HTTPS Tunnel Lab installation is required')
    meta, layout = candidates[0]
    if meta.get('domain', '').lower() != settings['vpsDomain'] or meta.get('vpsIp', meta.get('experiment_ip')) != settings['vpsIp']:
        raise AdapterError('Base settings do not match the existing VPN installation')
    root_file(layout['caddyConfig'])
    unit = checked_unit(layout['caddyUnit'], layout['caddyBinary'], layout['caddyConfig'])
    import pwd
    caddy_account = pwd.getpwnam(unit.get('User') or 'root')
    layout['caddyGid'] = caddy_account.pw_gid
    layout['caddyBinary'] = resolve_binary(layout['caddyBinary'], layout.pop('caddyProject'))
    udp_manifest = Path('/etc/lethe-udp/manifest.json')
    if udp_manifest.exists():
        udp_meta = json.loads(root_file(udp_manifest).read_text())
        if udp_meta.get('product') != 'LETHE-UDP' or udp_meta.get('domain') != settings['vpsDomain']:
            raise AdapterError('Existing UDP installation does not match base settings')
        udp_config = json.loads(root_file('/etc/lethe-udp/config.json').read_text())
        from server_adapter import udp_users
        udp_users(udp_config)
        inbound = next(item for item in udp_config['inbounds'] if item.get('type') == 'hysteria2' and item.get('tag') == 'lethe-http3')
        actual_port = inbound.get('listen_port')
        if actual_port not in (443, 8443) or int(udp_meta.get('port', 0)) != actual_port:
            raise AdapterError('UDP configuration and installation marker disagree')
        # Saved desktop defaults can be stale. Publish the existing live port;
        # never change the installed UDP listener to match a desktop preference.
        settings['udpPort'] = actual_port
        checked_unit('lethe-udp.service', '/opt/lethe-udp/sing-box', '/etc/lethe-udp/config.json')
        layout.update(udpConfig='/etc/lethe-udp/config.json', udpBinary=resolve_binary('/opt/lethe-udp/sing-box', '/opt/lethe-udp'), udpUnit='lethe-udp.service')
    if settings['transportMode'] == 'udp-h3' and not layout.get('udpConfig'):
        raise AdapterError('Selected transport requires the existing LETHE UDP service')
    return layout


def owned_directory(path, mode, uid=0, gid=0, must_be_new=False):
    if any(p.is_symlink() for p in (path, *path.parents)):
        raise AdapterError('Symlink in installation directory')
    if must_be_new and path.exists():
        raise AdapterError('Activation destination already exists; inspect it before installing')
    if path.exists() and (not path.is_dir() or path.stat().st_uid not in (0, uid)):
        raise AdapterError('Installation directory ownership is not recognized')
    path.mkdir(mode=mode, parents=False, exist_ok=True)
    os.chown(path, uid, gid)
    os.chmod(path, mode)


UNIT_CONTENT = '''[Unit]
Description=LETHE one-time activation
After=network.target

[Service]
Type=simple
User=lethe-access
Group=lethe-access
ExecStart=/usr/bin/python3 -B /opt/lethe-access/access_http.py
WorkingDirectory=/opt/lethe-access
Restart=on-failure
RestartSec=3
UMask=0077
NoNewPrivileges=true
PrivateTmp=true
PrivateDevices=true
ProtectSystem=strict
ProtectHome=true
ProtectKernelTunables=true
ProtectKernelModules=true
ProtectControlGroups=true
RestrictSUIDSGID=true
RestrictRealtime=true
LockPersonality=true
CapabilityBoundingSet=
AmbientCapabilities=
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
ReadWritePaths=/var/lib/lethe-access
TasksMax=32
MemoryMax=128M
LimitNOFILE=128

[Install]
WantedBy=multi-user.target
'''


def install(base_settings):
    source = json.loads(Path(base_settings).read_text(encoding='utf-8-sig'))
    settings = clean_settings(source.get('settings', source))
    # Inspect everything before creating files/accounts or restarting services.
    layout = discover(settings)
    if any(path.exists() for path in (ETC, STATE, APP, UNIT)):
        raise AdapterError('Activation installation paths already exist; automatic replacement is disabled')
    if not Path('/usr/bin/python3').is_file():
        raise AdapterError('Python 3 is required')
    scripts = {name: safe_regular(Path(__file__).resolve().parent / name).read_bytes() for name in SCRIPTS}
    account = service_user(create=True)
    owned_directory(ETC, 0o755, must_be_new=True)
    owned_directory(APP, 0o755, must_be_new=True)
    owned_directory(STATE, 0o700, account.pw_uid, account.pw_gid, must_be_new=True)
    pepper = secrets.token_bytes(32)
    atomic_write(ETC / 'pepper', pepper, 0o640, 0, account.pw_gid)
    configuration = {'product': 'LETHE-ACCESS', 'version': 1, 'phase': 'installing', 'settings': settings, 'layout': layout}
    atomic_write(ETC / 'admin.json', json.dumps(configuration, indent=2).encode(), 0o600)
    for name, content in scripts.items():
        atomic_write(APP / name, content, 0o644)
    store = Store(STATE / 'access.sqlite', pepper)
    with database_user(account):
        store.initialize()
    atomic_write(UNIT, UNIT_CONTENT.encode(), 0o644)
    try:
        command(['systemctl', 'daemon-reload'])
        command(['systemctl', 'enable', '--now', 'lethe-access.service'])
        command(['systemctl', 'is-active', '--quiet', 'lethe-access.service'])
        # Verify the actual HTTP worker before changing the public server route.
        import http.client
        import time
        ready = False
        for attempt in range(20):
            connection = http.client.HTTPConnection('127.0.0.1', 9284, timeout=2)
            try:
                connection.request('GET', '/lethe-access/v1/health')
                response = connection.getresponse()
                ready = response.status == 200 and json.loads(response.read()).get('service') == 'lethe-access'
                if ready:
                    break
            except (OSError, ValueError):
                pass
            finally:
                connection.close()
            time.sleep(0.25)
        if not ready:
            raise AdapterError('Activation service did not become ready')
        # The public route is the final mutation. A failed route transaction
        # restores its old config; no fallible file write follows its success.
        configuration['phase'] = 'installed'
        atomic_write(ETC / 'admin.json', json.dumps(configuration, indent=2).encode(), 0o600)
        Adapter(layout).install_route(settings['vpsDomain'])
    except Exception:
        configuration['phase'] = 'failed'
        try:
            atomic_write(ETC / 'admin.json', json.dumps(configuration, indent=2).encode(), 0o600)
        finally:
            command(['systemctl', 'disable', '--now', 'lethe-access.service'])
        raise
    return {'status': 'installed', 'endpoint': 'https://' + settings['vpsDomain'] + '/lethe-access/v1/'}


def load():
    configuration = json.loads(root_file(ETC / 'admin.json').read_text())
    if configuration.get('product') != 'LETHE-ACCESS' or configuration.get('version') != 1 or configuration.get('phase') != 'installed':
        raise AdapterError('Activation installation is not complete')
    account = service_user()
    store = Store(STATE / 'access.sqlite', root_file(ETC / 'pepper').read_bytes())
    return configuration, account, store


def issue(configuration, account, store, name, ttl=900):
    account_id = secrets.token_hex(12)
    tcp_password = secrets.token_urlsafe(36)
    udp_password = secrets.token_urlsafe(36) if configuration['layout'].get('udpConfig') else None
    profile = make_profile(configuration['settings'], account_id, tcp_password, udp_password)
    adapter = Adapter(configuration['layout'])
    with database_user(account):
        code = store.reserve(name, profile, ttl)
    provisioned = False
    try:
        adapter.add(account_id, tcp_password, udp_password)
        provisioned = True
        with database_user(account):
            store.ready(account_id)
    except Exception:
        if provisioned:
            adapter.remove(account_id)
        with database_user(account):
            store.set_state(account_id, 'failed')
        raise
    # No credential/password is printed; the code becomes usable only after both servers accepted it.
    return {'status': 'issued', 'id': account_id, 'name': name, 'code': code, 'expiresIn': ttl}


def revoke(configuration, account, store, account_id):
    with database_user(account):
        previous = store.account(account_id)
        if previous['state'] == 'revoked':
            return {'status': 'revoked', 'id': account_id}
        store.set_state(account_id, 'revoking')
    try:
        Adapter(configuration['layout']).remove(account_id)
    except Exception:
        with database_user(account):
            store.set_state(account_id, previous['state'])
        raise
    with database_user(account):
        store.set_state(account_id, 'revoked')
    return {'status': 'revoked', 'id': account_id}


def main():
    parser = argparse.ArgumentParser(description='Internal LETHE access administration; run on the VPN server as root')
    sub = parser.add_subparsers(dest='action', required=True)
    install_parser = sub.add_parser('install')
    install_parser.add_argument('--base-settings', required=True)
    issue_parser = sub.add_parser('issue')
    issue_parser.add_argument('--name', required=True)
    issue_parser.add_argument('--ttl', type=int, default=900)
    sub.add_parser('list')
    revoke_parser = sub.add_parser('revoke')
    revoke_parser.add_argument('--id', required=True)
    args = parser.parse_args()
    try:
        require_root()
        with admin_lock():
            if args.action == 'install':
                result = install(args.base_settings)
            else:
                configuration, account, store = load()
                if args.action == 'issue':
                    result = issue(configuration, account, store, args.name, args.ttl)
                elif args.action == 'revoke':
                    result = revoke(configuration, account, store, args.id)
                else:
                    with database_user(account):
                        result = {'accounts': store.list_accounts()}
        print(json.dumps(result, ensure_ascii=False))
    except (AdapterError, ValueError, OSError) as error:
        # Never print subprocess output, configuration contents, profiles or traceback.
        print(json.dumps({'status': 'error', 'message': str(error) if isinstance(error, AdapterError) else 'Invalid configuration or local operation failed'}), file=sys.stderr)
        raise SystemExit(1)


if __name__ == '__main__':
    main()
