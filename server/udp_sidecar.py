#!/usr/bin/env python3
"""LETHE 0.7.3 experimental HTTP/3 sidecar.

Never edits Caddy, its unit, certificate store, SSH or TCP firewall rules.
Operates only on /etc/lethe-udp, /opt/lethe-udp, /var/www/lethe-udp,
/var/lib/lethe-udp and the explicitly named lethe-udp-* systemd units.
"""
import contextlib
import fcntl
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import platform
import pwd
import re
import shlex
import shutil
import socket
import ssl
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request

BASE = Path('/etc/lethe-udp')
BIN_DIR = Path('/opt/lethe-udp')
SITE = Path('/var/www/lethe-udp')
STATE = Path('/var/lib/lethe-udp')
SERVICE = Path('/etc/systemd/system/lethe-udp.service')
TIMER_SERVICE = Path('/etc/systemd/system/lethe-udp-cert.service')
TIMER = Path('/etc/systemd/system/lethe-udp-cert.timer')
EGRESS_SERVICE = Path('/etc/systemd/system/lethe-udp-egress.service')
USER = 'lethe-udp'
TABLE = 'lethe_udp_egress'
VERSION = '1.14.3'
ARCHIVE_URL = 'https://github.com/SagerNet/sing-box/releases/download/v1.14.3/sing-box-1.14.3-linux-amd64.tar.gz'
ARCHIVE_SHA256 = 'e2bdf179c15a3652955dc44867e33ca0965c9c9b91b34267dcc5a5d639a5feee'
CERT_HOMES = (Path('/var/lib/lethe-caddy'), Path('/var/lib/https-tunnel-caddy'))
CADDY_USERS = ('lethe-caddy', 'https-tunnel-caddy')
CADDY_UNIT_DIR = Path('/etc/systemd/system')
PROC_DIR = Path('/proc')

class UdpError(Exception):
    pass

def emit(event, **items):
    print(json.dumps({'event': event, **items}, ensure_ascii=False), flush=True)

def run(args, timeout=35, check=True):
    # Never report stderr: sing-box config and openssl diagnostics can contain secrets.
    p = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    if check and p.returncode:
        raise UdpError('Команда %s завершилась с ошибкой (%d).' % (Path(args[0]).name, p.returncode))
    return p

def active(name):
    return run(['systemctl', 'is-active', '--quiet', name], check=False).returncode == 0

def present(path):
    """Treat dangling symlinks as existing foreign content, never overwrite them."""
    return path.exists() or path.is_symlink()


def owned_service():
    """Do not trust a product manifest alone as authority to remove a systemd unit."""
    if SERVICE.is_symlink() or not SERVICE.is_file():
        return False
    try:
        unit = SERVICE.read_text(encoding='utf-8')
    except OSError:
        return False
    return (re.search(r'(?m)^User=lethe-udp$', unit) is not None and
            re.search(r'(?m)^Group=lethe-udp$', unit) is not None and
            re.search(r'(?m)^ExecStart=/opt/lethe-udp/sing-box run -c /etc/lethe-udp/config\.json$', unit) is not None)


def owned_layout():
    if any(not path.is_dir() or path.is_symlink() for path in (BASE, BIN_DIR, SITE, STATE, BASE / 'certs')):
        return False
    if any(not path.is_file() or path.is_symlink() for path in (
            BASE / 'config.json', BASE / 'manifest.json', BASE / 'certs/server.crt',
            BASE / 'certs/server.key', BIN_DIR / 'sing-box', BIN_DIR / 'udp_sidecar.py',
            SITE / 'index.html', SERVICE, TIMER_SERVICE, TIMER)):
        return False
    if any(present(path) and (path.is_symlink() or not path.is_file())
           for path in (EGRESS_SERVICE, BASE / 'egress.nft')):
        return False
    return owned_service()


def status():
    manifest = BASE / 'manifest.json'
    if present(manifest):
        try:
            if manifest.is_symlink() or not manifest.is_file():
                raise ValueError()
            meta = json.loads(manifest.read_text())
            if (meta.get('product') != 'LETHE-UDP' or
                    not isinstance(meta.get('port'), int) or meta['port'] not in (443, 8443) or
                    not isinstance(meta.get('domain'), str) or not owned_layout()):
                raise ValueError()
            if meta.get('vpsIp') != meta.get('exitIp'):
                if not present(EGRESS_SERVICE) or not present(BASE / 'egress.nft'):
                    raise ValueError('UDP SNAT resources are missing')
            elif present(EGRESS_SERVICE) or present(BASE / 'egress.nft'):
                raise ValueError('Unexpected UDP SNAT resources')
            return {'status': 'udp_installed', 'udpInstalled': True,
                    'udpRunning': active('lethe-udp.service'),
                    'udpPort': meta['port'], 'domain': meta['domain'],
                    'message': 'Экспериментальный UDP/HTTP3 установлен.'}
        except (KeyError, ValueError, TypeError, OSError):
            return {'status': 'udp_conflict', 'udpInstalled': False,
                    'message': 'Неполная или изменённая установка UDP: автоматические изменения запрещены.'}
    if any(present(p) for p in (BASE, BIN_DIR, SITE, STATE, SERVICE, TIMER_SERVICE, TIMER, EGRESS_SERVICE)):
        return {'status': 'udp_conflict', 'udpInstalled': False,
                'message': 'Найдены чужие или незавершённые файлы UDP-службы. Ничего не изменено.'}
    return {'status': 'udp_absent', 'udpInstalled': False, 'udpRunning': False,
            'message': 'Дополнительная UDP-служба не установлена.'}


def assert_remove_inventory():
    """No recursive deletion of unrecognized or symlinked files/directories."""
    allowed = {
        BASE: {'manifest.json', 'config.json', 'certs', 'egress.nft'},
        BASE / 'certs': {'server.crt', 'server.key'},
        BIN_DIR: {'sing-box', 'udp_sidecar.py'},
        SITE: {'index.html'},
        STATE: set(),
    }
    for directory, names in allowed.items():
        if directory.is_symlink() or not directory.is_dir():
            raise UdpError('Найден чужой каталог UDP. Удаление остановлено.')
        for child in directory.iterdir():
            if child.name not in names or child.is_symlink():
                raise UdpError('В UDP-каталоге обнаружен посторонний файл. Удаление остановлено.')
    for unit in (TIMER_SERVICE, TIMER, EGRESS_SERVICE):
        if present(unit) and (unit.is_symlink() or not unit.is_file()):
            raise UdpError('Служба UDP изменена. Автоудаление остановлено.')
    if not owned_service():
        raise UdpError('Служба UDP отличается от установленной LETHE. Автоудаление остановлено.')
    for path, fragments in ((TIMER_SERVICE, ('ExecStart=/usr/bin/python3 /opt/lethe-udp/udp_sidecar.py cert-sync',)),
                            (TIMER, ('Unit=lethe-udp-cert.service',)),
                            (EGRESS_SERVICE, ('ExecStart=/usr/sbin/nft -f /etc/lethe-udp/egress.nft',))):
        if present(path):
            text = path.read_text()
            if not all(fragment in text for fragment in fragments):
                raise UdpError('Файл службы UDP изменён. Автоудаление остановлено.')

def validate(c):
    try:
        host = str(c['vpsDomain']).lower()
        if (len(host) > 253 or '.' not in host or
                not all(re.fullmatch(r'[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?', label) for label in host.split('.'))):
            raise ValueError()
        for key in ('vpsIp', 'exitIp'):
            if not ipaddress.IPv4Address(c[key]).is_global:
                raise ValueError()
        port = int(c['udpPort'])
        if port not in (443, 8443):
            raise ValueError()
        password = c['udpPassword']
        if not isinstance(password, str) or not re.fullmatch(r'[A-Za-z0-9_-]{32,128}', password):
            raise ValueError()
    except (KeyError, ValueError, TypeError):
        raise UdpError('Некорректные параметры экспериментального UDP-профиля.')
    return {'vpsDomain': host, 'vpsIp': str(c['vpsIp']), 'exitIp': str(c['exitIp']),
            'udpPort': port, 'udpPassword': password}

def _caddy_certificate_roots():
    """Find Caddy's storage without modifying Caddy or reading private key contents.

    Caddy defaults to $HOME/.local/share/caddy, but XDG_DATA_HOME can
    relocate storage. Resolve both the known service units and live Caddy
    processes, because older HTTPS Tunnel Lab installations vary in layout.
    """
    roots = []
    def add(home, xdg=''):
        home, xdg = str(home or ''), str(xdg or '')
        if xdg.startswith('/') and '\x00' not in xdg:
            candidate = Path(xdg) / 'caddy/certificates'
        elif home.startswith('/') and '\x00' not in home:
            candidate = Path(home) / '.local/share/caddy/certificates'
        else:
            return
        if candidate not in roots:
            roots.append(candidate)

    for home in CERT_HOMES:
        add(home)

    users = {}
    for name in CADDY_USERS:
        try:
            account = pwd.getpwnam(name)
        except KeyError:
            continue
        if account.pw_uid <= 0:
            continue
        users[name] = account.pw_uid
        add(account.pw_dir)
        # These are known product-owned unit names, not arbitrary systemd units.
        unit = CADDY_UNIT_DIR / (name + '.service')
        try:
            if unit.is_symlink() or not unit.is_file() or unit.stat().st_size > 32768:
                continue
            lines = unit.read_text(encoding='utf-8').splitlines()
            section, service_user, env = '', '', {}
            for line in lines:
                line = line.strip()
                if line.startswith('[') and line.endswith(']'):
                    section = line
                elif section == '[Service]' and line.startswith('User='):
                    service_user = line[5:].strip()
                elif section == '[Service]' and line.startswith('Environment='):
                    for value in shlex.split(line[len('Environment='):]):
                        k, sep, v = value.partition('=')
                        if sep and k in ('HOME', 'XDG_DATA_HOME'):
                            env[k] = v
            if service_user == name:
                add(env.get('HOME', account.pw_dir), env.get('XDG_DATA_HOME', ''))
        except (OSError, ValueError, UnicodeError):
            pass

    if users:
        allowed_uids = set(users.values())
        # /proc/PID/environ gives the *effective* service environment, including
        # EnvironmentFile and systemd overrides not visible in the unit itself.
        try:
            processes = PROC_DIR.glob('[0-9]*')
            for process in processes:
                try:
                    if process.stat().st_uid not in allowed_uids:
                        continue
                    if (process / 'comm').read_text().strip() != 'caddy':
                        continue
                    raw = (process / 'environ').read_bytes()[:131072]
                    env = {}
                    for token in raw.split(b'\x00'):
                        key, sep, value = token.partition(b'=')
                        if sep and key in (b'HOME', b'XDG_DATA_HOME'):
                            env[key.decode('ascii')] = value.decode('utf-8', 'replace')
                    add(env.get('HOME', ''), env.get('XDG_DATA_HOME', ''))
                except (OSError, UnicodeError):
                    continue
        except OSError:
            pass
    return roots


def certificate_verdict(cert, key, domain):
    """Return (valid, Russian explanation). Never emit any private key bytes."""
    if cert.is_symlink() or key.is_symlink():
        return False, 'сертификат или ключ является символической ссылкой'
    if not cert.is_file():
        return False, 'отсутствует файл сертификата'
    if not key.is_file():
        return False, 'отсутствует парный приватный ключ'
    try:
        validity = run(['openssl', 'x509', '-in', str(cert), '-noout', '-checkend', '259200'], check=False)
        if validity.returncode != 0:
            return False, 'сертификат повреждён, истёк или истечёт в течение 3 суток'
        names = run(['openssl', 'x509', '-in', str(cert), '-noout', '-ext', 'subjectAltName']).stdout.decode('ascii', 'replace')
        dns_names = [x.strip()[4:].lower() for x in names.replace('\n', ',').split(',') if x.strip().startswith('DNS:')]
        if domain.lower() not in dns_names:
            return False, 'имя домена отсутствует в SAN сертификата'
        details = run(['openssl', 'x509', '-in', str(cert), '-noout', '-text']).stdout.decode('utf-8', 'replace')
        if ('Public Key Algorithm: id-ecPublicKey' not in details and
                'Public Key Algorithm: rsaEncryption' not in details):
            return False, 'тип ключа не подходит для Chrome-подобного QUIC (нужен RSA или ECDSA)'
        leaf_public = run(['openssl', 'x509', '-in', str(cert), '-pubkey', '-noout']).stdout
        key_public = run(['openssl', 'pkey', '-in', str(key), '-pubout']).stdout
        if not leaf_public or leaf_public.strip() != key_public.strip():
            return False, 'приватный ключ не соответствует сертификату'
        return True, ''
    except (OSError, UdpError, subprocess.TimeoutExpired):
        return False, 'ошибка чтения сертификата или приватного ключа через OpenSSL'


def matches_cert(cert, key, domain):
    """Backward compatible validator, used by independent unit tests."""
    return certificate_verdict(cert, key, domain)[0]


def find_caddy_cert(domain):
    roots = _caddy_certificate_roots()
    existing = 0
    found = 0
    issues = []
    for root in roots:
        if not root.is_dir():
            continue
        existing += 1
        # Caddy's default file storage uses <issuer>/<domain>/<domain>.crt.
        for cert in sorted(root.glob('*/' + domain + '/' + domain + '.crt')):
            found += 1
            key = cert.with_suffix('.key')
            ok, reason = certificate_verdict(cert, key, domain)
            if ok:
                return cert, key
            if reason not in issues:
                issues.append(reason)
    if found:
        raise UdpError('Сертификат Caddy найден, но не подходит для UDP: %s. HTTPS/TCP не менялся.' % '; '.join(issues[:3]))
    if not existing:
        raise UdpError('Не обнаружено хранилище TLS работающего Caddy (проверено вариантов: %d). Уточните HOME/XDG_DATA_HOME его службы. HTTPS/TCP не менялся.' % len(roots))
    raise UdpError('Хранилище Caddy найдено, но нет файлов сертификата для домена в стандартном формате. Возможен другой домен или отдельное хранилище TLS. HTTPS/TCP не менялся.')

def atomic_bytes(path, data, mode, gid=None):
    temp = path.with_name(path.name + '.new')
    if temp.exists():
        raise UdpError('Найден неожиданный временный файл UDP: установка остановлена.')
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
    fd = os.open(temp, flags, mode)
    try:
        os.fchmod(fd, mode)
        if gid is not None:
            os.fchown(fd, 0, gid)
        with os.fdopen(fd, 'wb', closefd=False) as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
    finally:
        os.close(fd)
    os.replace(temp, path)

def sync_cert(domain, restart=True):
    meta = BASE / 'manifest.json'
    if not meta.is_file():
        raise UdpError('UDP ещё не установлен: сертификат обновлять нечего.')
    cert, key = find_caddy_cert(domain)
    cert_data, key_data = cert.read_bytes(), key.read_bytes()
    target_cert = BASE / 'certs/server.crt'
    target_key = BASE / 'certs/server.key'
    changed = (not target_cert.is_file() or not target_key.is_file() or
               target_cert.read_bytes() != cert_data or target_key.read_bytes() != key_data)
    if changed:
        group = pwd.getpwnam(USER).pw_gid
        atomic_bytes(target_cert, cert_data, 0o640, group)
        atomic_bytes(target_key, key_data, 0o640, group)
        if restart and active('lethe-udp.service'):
            run(['systemctl', 'restart', 'lethe-udp.service'])
    return changed

def make_config(c):
    # Standard QUIC + genuine HTTP/3 response (rather than encrypted random-looking UDP).
    return {
        'log': {'level': 'warn', 'timestamp': True},
        'inbounds': [{
            'type': 'hysteria2', 'tag': 'lethe-http3', 'listen': c['vpsIp'],
            'listen_port': c['udpPort'],
            'users': [{'name': 'lethe', 'password': c['udpPassword']}],
            'tls': {'enabled': True,
                    'certificate_path': str(BASE / 'certs/server.crt'),
                    'key_path': str(BASE / 'certs/server.key')},
            'masquerade': {'type': 'file', 'directory': str(SITE)},
        }],
        'outbounds': [{'type': 'direct', 'tag': 'direct'}],
        'route': {'final': 'direct'},
    }

def nft_config(uid, exit_ip):
    ipaddress.IPv4Address(exit_ip)
    return ('table ip %s {\n chain postrouting {\n  type nat hook postrouting priority srcnat; policy accept;\n'
            '  meta skuid %d ct direction original counter snat to %s\n }\n}\n') % (TABLE, int(uid), exit_ip)

def tls_check(c):
    context = ssl.create_default_context()
    with socket.create_connection((c['vpsIp'], 443), timeout=6) as raw:
        with context.wrap_socket(raw, server_hostname=c['vpsDomain']) as conn:
            return conn.version() in ('TLSv1.2', 'TLSv1.3')

def port_available(ip, port):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.bind((ip, port))
    except OSError:
        return False
    finally:
        sock.close()
    return True

def download_singbox(dest):
    with tempfile.TemporaryDirectory(prefix='lethe-udp-download-') as d:
        archive = Path(d) / 'download.tar.gz'
        hash_value = hashlib.sha256()
        req = urllib.request.Request(ARCHIVE_URL, headers={'User-Agent':'LETHE-UDP/0.7.3'})
        with urllib.request.urlopen(req, timeout=60) as response, archive.open('wb') as out:
            total = 0
            while True:
                chunk = response.read(1024 * 1024)
                if not chunk: break
                total += len(chunk)
                if total > 50 * 1024 * 1024:
                    raise UdpError('Размер архива sing-box превышает 50 МиБ.')
                hash_value.update(chunk); out.write(chunk)
        if hash_value.hexdigest() != ARCHIVE_SHA256:
            raise UdpError('SHA256 официального sing-box не совпал; установка отменена.')
        with tarfile.open(archive, 'r:gz') as tar:
            member = tar.getmember('sing-box-' + VERSION + '-linux-amd64/sing-box')
            if not member.isfile() or member.size > 100 * 1024 * 1024:
                raise UdpError('Неверный архив sing-box.')
            with tar.extractfile(member) as source, dest.open('xb') as output:
                shutil.copyfileobj(source, output)
        dest.chmod(0o755)
        version = run([str(dest), 'version']).stdout.decode('utf-8', 'replace')
        if ('sing-box version ' + VERSION) not in version:
            raise UdpError('Версия серверного sing-box не подтверждена.')

def _unit(name, body):
    target = Path('/etc/systemd/system') / name
    target.write_text(body, encoding='utf-8')
    target.chmod(0o644)

def install(config):
    c = validate(config)
    existing = status()
    if existing['status'] == 'udp_installed':
        if existing['domain'] != c['vpsDomain'] or existing['udpPort'] != c['udpPort']:
            raise UdpError('UDP уже установлен с другими параметрами. Сначала удалите экспериментальный UDP.')
        try:
            saved = json.loads((BASE / 'manifest.json').read_text())
        except (OSError, ValueError):
            raise UdpError('Не читается манифест UDP. Автоматическое обновление запрещено.')
        if saved.get('vpsIp') != c['vpsIp'] or saved.get('exitIp') != c['exitIp']:
            raise UdpError('Изменились IP входа/выхода UDP. Сначала удалите только UDP и установите заново.')
        # Never falsely confirm installation for a client using a different password.
        try:
            live = json.loads((BASE / 'config.json').read_text())
            known = live['inbounds'][0]['users'][0]['password']
        except (OSError, KeyError, ValueError, TypeError, IndexError):
            raise UdpError('Не удалось проверить существующий UDP-профиль. Автообновление остановлено.')
        if known != c['udpPassword']:
            raise UdpError('Пароль UDP на VPS отличается от Windows. Сначала удалите UDP, затем установите заново.')
        return existing
    if existing['status'] != 'udp_absent':
        raise UdpError(existing['message'])
    if os.geteuid() != 0 or platform.machine() not in ('x86_64', 'amd64'):
        raise UdpError('Установка требует root и x86-64.')
    if not shutil.which('openssl') or not shutil.which('nft'):
        raise UdpError('На VPS нужны openssl и nftables; действующий Caddy не изменён.')
    if not tls_check(c):
        raise UdpError('HTTPS на действующем домене не подтверждён. UDP не установлен.')
    cert, key = find_caddy_cert(c['vpsDomain'])
    if not port_available(c['vpsIp'], c['udpPort']):
        raise UdpError('UDP %d уже занят. Установка не затронула действующий VPN.' % c['udpPort'])
    if run(['nft', 'list', 'table', 'ip', TABLE], check=False).returncode == 0:
        raise UdpError('Таблица UDP SNAT уже существует. Установка остановлена.')
    if run(['systemctl', 'show', '-p', 'LoadState', '--value', 'lethe-udp.service'], check=False).stdout.strip() == b'loaded':
        raise UdpError('Служба lethe-udp уже зарегистрирована. Ничего не изменено.')
    try:
        pwd.getpwnam(USER)
    except KeyError:
        pass
    else:
        raise UdpError('Системный пользователь lethe-udp уже существует.')
    emit('progress', message='Готовлю отдельный UDP/HTTP3, TCP/Caddy не изменяются…')
    # Download and validate before writing permanent server resources.
    with tempfile.TemporaryDirectory(prefix='lethe-udp-prepare-') as work:
        binary = Path(work) / 'sing-box'
        emit('progress', message='Загружаю sing-box 1.14.3 и сверяю официальный SHA256…')
        download_singbox(binary)
        created = False
        enabled = []
        try:
            run(['useradd', '--system', '--user-group', '--home-dir', str(STATE),
                 '--no-create-home', '--shell', '/usr/sbin/nologin', USER])
            created = True
            account = pwd.getpwnam(USER)
            for path, mode in ((BASE, 0o750), (BIN_DIR, 0o755), (SITE, 0o755), (STATE, 0o750), (BASE / 'certs', 0o750)):
                path.mkdir(mode=mode); path.chmod(mode)
            os.chown(BASE, 0, account.pw_gid)
            os.chown(BASE / 'certs', 0, account.pw_gid)
            os.chown(STATE, account.pw_uid, account.pw_gid)
            shutil.copy2(binary, BIN_DIR / 'sing-box')
            (BIN_DIR / 'sing-box').chmod(0o755)
            page = '<!doctype html><html lang="en"><meta charset="utf-8"><title>Welcome</title><h1>Welcome</h1></html>\n'
            # For managed LETHE, use the same static landing content as TCP if present.
            current_page = Path('/var/www/lethe/index.html')
            if current_page.is_file() and current_page.stat().st_size <= 1024 * 1024:
                page = current_page.read_text(encoding='utf-8')
            (SITE / 'index.html').write_text(page, encoding='utf-8')
            (SITE / 'index.html').chmod(0o644)
            config_json = json.dumps(make_config(c), indent=2, ensure_ascii=False) + '\n'
            atomic_bytes(BASE / 'config.json', config_json.encode('utf-8'), 0o640, account.pw_gid)
            # Temporary manifest before first certificate sync, removed on rollback.
            atomic_bytes(BASE / 'manifest.json', json.dumps({'product': 'LETHE-UDP',
                'domain': c['vpsDomain'], 'vpsIp': c['vpsIp'], 'exitIp': c['exitIp'],
                'port': c['udpPort'], 'version': '0.7.3', 'protocol': 'hysteria2-http3'}, indent=2).encode(), 0o640, account.pw_gid)
            sync_cert(c['vpsDomain'], restart=False)
            run([str(BIN_DIR / 'sing-box'), 'check', '-c', str(BASE / 'config.json')])
            needs_snat = c['exitIp'] != c['vpsIp']
            if needs_snat:
                atomic_bytes(BASE / 'egress.nft', nft_config(account.pw_uid, c['exitIp']).encode(), 0o600)
                run(['nft', '-c', '-f', str(BASE / 'egress.nft')])
                _unit('lethe-udp-egress.service', '''[Unit]
Description=LETHE UDP dedicated-user SNAT
After=network-online.target
Wants=network-online.target
Before=lethe-udp.service
[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/sbin/nft -f /etc/lethe-udp/egress.nft
ExecStop=/usr/sbin/nft delete table ip lethe_udp_egress
[Install]
WantedBy=multi-user.target
''')
            extra = 'Requires=lethe-udp-egress.service\nAfter=lethe-udp-egress.service\n' if needs_snat else ''
            _unit('lethe-udp.service', '''[Unit]
Description=LETHE experimental Hysteria2 HTTP/3 sidecar
After=network-online.target
Wants=network-online.target
%s[Service]
Type=simple
User=lethe-udp
Group=lethe-udp
ExecStart=/opt/lethe-udp/sing-box run -c /etc/lethe-udp/config.json
Restart=on-failure
RestartSec=5
LimitNOFILE=1048576
UMask=0077
# The service runs unprivileged, but UDP 443 is a privileged port on Linux.
AmbientCapabilities=CAP_NET_BIND_SERVICE
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
NoNewPrivileges=true
PrivateTmp=true
ProtectHome=true
ProtectSystem=strict
ReadWritePaths=/var/lib/lethe-udp
# sing-box reads interface and routing information using Linux NETLINK_ROUTE.
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX AF_NETLINK
[Install]
WantedBy=multi-user.target
''' % extra)
            # cert-sync service runs as root to read Caddy-owned key, then updates only UDP copy.
            _unit('lethe-udp-cert.service', '''[Unit]
Description=LETHE UDP certificate copy from existing Caddy
[Service]
Type=oneshot
ExecStart=/usr/bin/python3 /opt/lethe-udp/udp_sidecar.py cert-sync
''')
            _unit('lethe-udp-cert.timer', '''[Unit]
Description=LETHE UDP certificate refresh timer
[Timer]
OnBootSec=5min
OnUnitActiveSec=2h
Persistent=true
Unit=lethe-udp-cert.service
[Install]
WantedBy=timers.target
''')
            shutil.copy2(Path(__file__), BIN_DIR / 'udp_sidecar.py')
            (BIN_DIR / 'udp_sidecar.py').chmod(0o644)
            run(['systemctl', 'daemon-reload'])
            if needs_snat:
                run(['systemctl', 'enable', '--now', 'lethe-udp-egress.service']); enabled.append('lethe-udp-egress.service')
            run(['systemctl', 'enable', '--now', 'lethe-udp.service']); enabled.append('lethe-udp.service')
            if not active('lethe-udp.service'):
                raise UdpError('UDP-служба не запустилась; выполнен откат.')
            run(['systemctl', 'enable', '--now', 'lethe-udp-cert.timer']); enabled.append('lethe-udp-cert.timer')
            emit('progress', message='UDP-служба запущена. Снаружи ещё требуется проверка доступности UDP %d.' % c['udpPort'])
            result = status(); result['message'] = ('UDP/HTTP3 установлен параллельно TCP, UDP %d. '
                                                    'Проверьте UDP в firewall хостинга и выполните подключение с Windows.' % c['udpPort'])
            return result
        except Exception:
            # Never disable/restart/modify lethe-caddy.service.
            for name in reversed(enabled):
                run(['systemctl', 'disable', '--now', name], check=False)
            # If enable failed AFTER a service started, still stop our named units.
            for name in ('lethe-udp-cert.timer','lethe-udp.service','lethe-udp-egress.service'):
                run(['systemctl', 'disable', '--now', name], check=False)
            if active('lethe-udp.service') or active('lethe-udp-egress.service'):
                emit('progress', message='Откат UDP неполный: служба ещё работает. Файлы оставлены, Caddy/TCP сохранены.')
                raise UdpError('UDP-служба не остановилась после ошибки установки. Нужна ручная проверка.')
            if run(['nft', 'list', 'table', 'ip', TABLE], check=False).returncode == 0:
                run(['nft', 'delete', 'table', 'ip', TABLE], check=False)
            for path in (SERVICE, TIMER_SERVICE, TIMER, EGRESS_SERVICE):
                path.unlink(missing_ok=True)
            for path in (BASE, BIN_DIR, SITE, STATE):
                if path.exists(): shutil.rmtree(path)
            if created:
                run(['userdel', USER], check=False)
                run(['groupdel', USER], check=False)
            run(['systemctl', 'daemon-reload'], check=False)
            raise

def remove():
    current = status()
    if current['status'] == 'udp_absent':
        return current
    if current['status'] != 'udp_installed':
        raise UdpError('UDP не опознан как наш модуль. Автоудаление запрещено.')
    assert_remove_inventory()
    emit('progress', message='Удаляю только экспериментальный UDP. Caddy/TCP не затрагиваются…')
    for name in ('lethe-udp-cert.timer', 'lethe-udp-cert.service', 'lethe-udp.service', 'lethe-udp-egress.service'):
        run(['systemctl', 'disable', '--now', name], check=False)
    if active('lethe-udp.service') or active('lethe-udp-egress.service'):
        raise UdpError('UDP-службу не удалось остановить. Файлы и TCP сохранены, повторите удаление после проверки.')
    # Remove only managed input rules. Never remove someone else's firewall permissions.
    from firewall_manager import forget as forget_firewall
    forget_firewall('udp')
    # Delete only our known nftables table.
    if run(['nft', 'list', 'table', 'ip', TABLE], check=False).returncode == 0:
        run(['nft', 'delete', 'table', 'ip', TABLE])
    for path in (SERVICE, TIMER_SERVICE, TIMER, EGRESS_SERVICE):
        path.unlink(missing_ok=True)
    for path in (BASE, BIN_DIR, SITE, STATE):
        if path.exists(): shutil.rmtree(path)
    run(['userdel', USER], check=False)
    run(['groupdel', USER], check=False)
    run(['systemctl', 'daemon-reload'])
    return {'status': 'udp_absent', 'udpInstalled': False, 'udpRunning': False,
            'message': 'UDP удалён. HTTPS/TCP и Caddy сохранены.'}

def main():
    os.umask(0o077)
    if os.geteuid() != 0:
        raise UdpError('UDP-операции выполняются только от root/sudo.')
    action = sys.argv[1] if len(sys.argv) > 1 else 'status'
    # Serialize against both native LETHE deployment and legacy HTTPS Tunnel Lab.
    with contextlib.ExitStack() as stack:
        for name in ('/run/lock/lethe-deploy.lock', '/run/lock/https-tunnel-lab.lock'):
            lock = stack.enter_context(open(name, 'a'))
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise UdpError('Другая операция деплоя LETHE ещё не закончилась.')
        if action == 'status':
            result = status()
        elif action == 'install':
            request = Path(sys.argv[2])
            try: c = json.loads(request.read_text())
            finally: request.unlink(missing_ok=True)
            result = install(c)
        elif action == 'remove':
            result = remove()
        elif action == 'cert-sync':
            current = status()
            if not current['udpInstalled']:
                raise UdpError('Нет активного UDP-модуля.')
            changed = sync_cert(current['domain'])
            result = {'status': 'udp_installed', 'udpInstalled': True, 'message': 'Сертификат обновлён.' if changed else 'Сертификат актуален.'}
        else:
            raise UdpError('Неизвестное действие UDP.')
        emit('result', **result)

if __name__ == '__main__':
    try:
        main()
    except UdpError as exc:
        emit('result', status='error', udpInstalled=False, message=str(exc)); sys.exit(1)
    except Exception as exc:
        emit('result', status='error', udpInstalled=False,
             message='UDP-операция завершилась ошибкой (%s); действующий Caddy не изменялся.' % type(exc).__name__)
        sys.exit(1)
