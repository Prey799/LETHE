#!/usr/bin/env python3
"""One-click LETHE server provisioning; supports an empty VPS and owned installs.

A current working TCP server is never reinstalled or reconfigured.
A failed optional UDP stage leaves TCP untouched and returns a partial result.
"""
import contextlib
import fcntl
import json
import os
import shutil
from pathlib import Path
import sys

import deploy
import firewall_manager as fw
import udp_sidecar as udp


class AutoError(Exception):
    pass


def step(text):
    deploy.step(text)


def dependencies():
    """Explicitly supported apt-based server OS; no system upgrade or reboot."""
    deploy.os_check()
    if (all(shutil.which(binary) for binary in ('curl', 'python3', 'openssl', 'nft', 'ip', 'xz'))
            and Path('/etc/ssl/certs/ca-certificates.crt').is_file()):
        step('Необходимые системные утилиты уже установлены.')
        return
    step('Проверяю и устанавливаю необходимые системные пакеты…')
    deploy.run(['apt-get', '-o', 'DPkg::Lock::Timeout=120', 'update'], timeout=600)
    deploy.run(['apt-get', '-o', 'DPkg::Lock::Timeout=120', 'install', '-y', '--no-install-recommends',
                'ca-certificates', 'curl', 'python3', 'openssl', 'xz-utils', 'iproute2', 'nftables'], timeout=900)


def _start_known_tcp(current):
    if current.get('running'):
        return current
    if not current.get('managed'):
        raise AutoError('Существующий HTTPS-сервер остановлен и не управляется LETHE.')
    name = 'https-tunnel-caddy.service' if current.get('kind') == 'legacy' else 'lethe-caddy.service'
    step('Запускаю ранее установленный HTTPS/TCP без переустановки…')
    deploy.run(['systemctl', 'start', name])
    updated = deploy.status()
    if updated.get('status') != 'installed' or not updated.get('running'):
        raise AutoError('Не удалось запустить существующий HTTPS/TCP. Его настройки не изменены.')
    return updated


def _repair_udp_unit():
    """Fix only the exact v0.7.3 NETLINK omission in our positively owned unit."""
    if not udp.owned_service():
        raise AutoError('Служба UDP изменена; автоматическое восстановление остановлено.')
    unit = udp.SERVICE.read_text(encoding='utf-8')
    old = 'RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX\n'
    if old in unit and 'AF_NETLINK' not in unit:
        step('Исправляю известное ограничение AF_NETLINK в собственной UDP-службе…')
        temp = udp.SERVICE.with_name('lethe-udp.service.lethe-tmp')
        if temp.exists() or temp.is_symlink():
            raise AutoError('В каталоге systemd обнаружен посторонний временный файл UDP.')
        try:
            temp.write_text(unit.replace(old, old.rstrip('\n') + ' AF_NETLINK\n'), encoding='utf-8')
            temp.chmod(0o644)
            os.replace(temp, udp.SERVICE)
        finally:
            temp.unlink(missing_ok=True)
        deploy.run(['systemctl', 'daemon-reload'])


def install(config):
    c_tcp = deploy.validate(config)
    c_udp = udp.validate(config)
    state = deploy.status()
    if state['status'] not in ('absent', 'installed'):
        raise AutoError('Обнаружена неполная или чужая установка HTTPS/TCP. Автодеплой остановлен: ' + state['message'])
    if state['status'] == 'installed':
        if config.get('tcpProfileCreated'):
            raise AutoError('Для существующего HTTPS/TCP нужен его рабочий профиль. Импортируйте доступ VPN в настройках Windows.')
        if not state.get('managed'):
            raise AutoError('Работающий сторонний Caddy не управляется LETHE. Для безопасности автодеплой запрещён.')
        if state.get('domain', '').lower() != c_tcp['vpsDomain'].lower():
            raise AutoError('Домен уже установленного HTTPS/TCP отличается от настроенного в LETHE.')
    udp_before = udp.status()
    if udp_before['status'] not in ('udp_installed', 'udp_absent'):
        raise AutoError('Найдена неполная/чужая UDP-служба. Автоматически перезаписывать её нельзя.')
    # Minimal system packages may be absent on a clean supported Debian/Ubuntu VPS.
    dependencies()
    # Validate firewall and secret reuse before altering the running VPN services.
    fw.plan('udp', c_udp['vpsIp'], c_udp['udpPort'])
    if state['status'] == 'absent':
        fw.plan('tcp', c_tcp['vpsIp'])
    if udp_before['status'] == 'udp_installed':
        # This also checks full endpoint and exact password without altering the live service.
        udp.install(c_udp)
    new_tcp = False
    if state['status'] == 'absent':
        deploy.network_check(c_tcp)
        step('Чистый VPS: настраиваю входящие TCP 80/443 в известном firewall…')
        new_tcp_rules = fw.ensure('tcp', c_tcp['vpsIp'])
        try:
            state = deploy.install(c_tcp)
            if state['status'] != 'installed' or not state.get('running'):
                raise AutoError('HTTPS/TCP не подтвердил установку; UDP не будет устанавливаться.')
            new_tcp = True
        except Exception:
            if new_tcp_rules:
                try: fw.forget('tcp')
                except fw.FirewallError: step('Не удалось убрать временное TCP-правило. Проверьте firewall.')
            raise
    else:
        step('Найден рабочий HTTPS/TCP LETHE; файлы, сертификат и учётные записи не изменяю…')
        state = _start_known_tcp(state)
    # No rollback of a successfully installed TCP: it may already serve users.
    udp_new = udp_before['status'] == 'udp_absent'
    try:
        if udp_new:
            step('Добавляю Hysteria 2 / HTTP3 параллельно существующему TCP…')
            result = udp.install(c_udp)
        else:
            result = udp.status()
            if not result.get('udpRunning'):
                _repair_udp_unit()
                step('Восстанавливаю ранее установленную UDP-службу…')
                deploy.run(['systemctl', 'restart', 'lethe-udp.service'])
        if udp.status()['status'] != 'udp_installed' or not udp.active('lethe-udp.service'):
            raise AutoError('UDP-служба не подтвердила запуск; HTTPS/TCP сохранён.')
        step('Открываю только адресный UDP-порт в известном firewall и закрепляю правило…')
        fw.ensure('udp', c_udp['vpsIp'], c_udp['udpPort'])
        if not udp.active('lethe-udp.service'):
            raise AutoError('UDP-служба завершилась после настройки firewall.')
    except Exception as exc:
        # Do not delete an installed UDP on an existing server, or a successfully installed TCP.
        # A partially completed stage is visible for retry, never falsely reported as success.
        raise AutoError('HTTPS/TCP сохранён. UDP не завершён: ' + str(exc))
    step('Серверные службы и правила проверены. Проверка пути через DPI выполняется клиентом.')
    return {'status': 'auto_installed', 'installed': True, 'managed': True,
            'removable': bool(state.get('removable')),
            'running': True, 'domain': c_tcp['vpsDomain'],
            'udpInstalled': True, 'udpRunning': True, 'udpPort': c_udp['udpPort'],
            'message': ('HTTPS/TCP сохранён или установлен. UDP/HTTP3 активен на UDP %d. '
                        'Разрешения серверного firewall применены. Проверьте подключение с Windows '
                        'и внешний firewall провайдера VPS.' % c_udp['udpPort'])}


def main():
    os.umask(0o077)
    if os.geteuid() != 0:
        raise AutoError('Для автоустановки нужен root или sudo без пароля.')
    if len(sys.argv) != 3 or sys.argv[1] != 'install':
        raise AutoError('Неизвестная операция автодеплоя.')
    source = Path(sys.argv[2])
    try:
        config = json.loads(source.read_text(encoding='utf-8'))
    finally:
        source.unlink(missing_ok=True)
    # One lock for native / legacy / UDP operations. No recursive use of CLI main().
    with contextlib.ExitStack() as stack:
        for filename in ('/run/lock/lethe-deploy.lock', '/run/lock/https-tunnel-lab.lock'):
            lock = stack.enter_context(open(filename, 'a'))
            try: fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise AutoError('На VPS уже выполняется операция с LETHE. Дождитесь завершения.')
        deploy.emit('result', **install(config))


if __name__ == '__main__':
    try:
        main()
    except (AutoError, deploy.DeployError, udp.UdpError, fw.FirewallError) as exc:
        deploy.emit('result', status='error', installed=False, message=str(exc)); sys.exit(1)
    except Exception as exc:
        deploy.emit('result', status='error', installed=False,
                    message='Автодеплой остановлен (%s); проверьте состояние служб.' % type(exc).__name__)
        sys.exit(1)
