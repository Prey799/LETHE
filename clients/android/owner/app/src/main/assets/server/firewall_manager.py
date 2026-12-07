#!/usr/bin/env python3
"""Minimal, owned IPv4 firewall exceptions for LETHE 0.7.4 auto-deploy.

No flushing/changing policy, default SSH rules, other projects or forwarding.
Recognizes UFW and nftables input base chains with policy drop (including Panda).
Never treats a complex/unknown firewall as safely open.
"""
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path('/etc/lethe-auto-firewall')
BIN = Path('/opt/lethe-auto-firewall')
UNIT = Path('/etc/systemd/system/lethe-auto-firewall.service')
STATE = ROOT / 'state.json'
OWNER = 'LETHE-AUTO-FIREWALL-v1'

class FirewallError(Exception):
    pass


def run(args, check=True):
    p = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=50)
    if check and p.returncode:
        raise FirewallError('Не удалось применить правило firewall (%s, код %s).' % (Path(args[0]).name, p.returncode))
    return p


def _absent(path):
    return not path.exists() and not path.is_symlink()


def _owned_state():
    if not STATE.is_file() or STATE.is_symlink() or ROOT.is_symlink() or BIN.is_symlink():
        raise FirewallError('Файлы firewall LETHE изменены: автоматическая правка запрещена.')
    try:
        saved = json.loads(STATE.read_text(encoding='utf-8'))
    except (ValueError, OSError):
        raise FirewallError('Повреждён журнал правил firewall LETHE.')
    if saved.get('owner') != OWNER or not isinstance(saved.get('scopes'), dict):
        raise FirewallError('Неизвестный владелец правил firewall.')
    for scope, entries in saved['scopes'].items():
        if scope not in ('tcp', 'udp') or not isinstance(entries, list):
            raise FirewallError('Некорректный журнал правил firewall.')
        for entry in entries:
            _validate_entry(entry)
    return saved


def _validate_entry(entry):
    if not isinstance(entry, dict) or entry.get('provider') not in ('nft', 'ufw'):
        raise FirewallError('Неизвестное правило firewall.')
    try:
        ipaddress.IPv4Address(entry['ip'])
        if entry['proto'] not in ('tcp', 'udp') or entry['port'] not in (80, 443, 8443):
            raise ValueError()
        if not re.fullmatch(r'LETHEAUTO-[a-f0-9]{16}', entry['marker']):
            raise ValueError()
        if entry['provider'] == 'nft':
            if entry['family'] not in ('inet', 'ip') or any(
                not re.fullmatch(r'[A-Za-z_][A-Za-z0-9_.-]{0,63}', entry[k]) for k in ('table', 'chain')
            ):
                raise ValueError()
    except (KeyError, TypeError, ValueError):
        raise FirewallError('Некорректный журнал правил firewall LETHE.')


def _marker(scope, provider, family, table, chain, ip, proto, port):
    raw = '|'.join(map(str, (scope, provider, family, table, chain, ip, proto, port)))
    return 'LETHEAUTO-' + hashlib.sha256(raw.encode('ascii')).hexdigest()[:16]


def _ufw_active():
    if not shutil.which('ufw'):
        return False
    p = run(['ufw', 'status'], check=False)
    return p.returncode == 0 and p.stdout.decode(errors='replace').lstrip().lower().startswith('status: active')


def _nft_ruleset():
    if not shutil.which('nft'):
        raise FirewallError('Не найдена утилита nft. Установите пакет nftables.')
    p = run(['nft', '-j', 'list', 'ruleset'])
    try:
        return json.loads(p.stdout)['nftables']
    except (ValueError, KeyError, TypeError):
        raise FirewallError('Не удалось прочитать структуру nftables.')


def plan(scope, ip, port=443):
    """Inspect only; return exact rules needed, or refuse an unknown firewall."""
    if scope not in ('tcp', 'udp'):
        raise FirewallError('Неизвестный компонент firewall.')
    ip = str(ipaddress.IPv4Address(ip))
    ports = (('tcp', 80), ('tcp', 443)) if scope == 'tcp' else (('udp', int(port)),)
    if scope == 'udp' and int(port) not in (443, 8443):
        raise FirewallError('UDP должен использовать 443 или 8443.')
    if _ufw_active():
        # UFW may coexist with a separately managed Panda input chain. In that case,
        # allowing traffic in UFW alone will NOT override Panda's base-chain drop.
        extras = [e.get('chain', {}) for e in _nft_ruleset()]
        if any(c.get('table') == 'panda_firewall' and c.get('hook') == 'input'
               and c.get('policy') == 'drop' for c in extras):
            raise FirewallError('Одновременно активны UFW и Panda. Их совместные правила требуют ручной проверки.')
        return [{'provider': 'ufw', 'ip': ip, 'proto': proto, 'port': p,
                 'marker': _marker(scope, 'ufw', '', '', '', ip, proto, p)} for proto, p in ports]
    items = _nft_ruleset()
    bases = []
    for item in items:
        chain = item.get('chain', {})
        if chain.get('hook') != 'input' or chain.get('family') not in ('inet', 'ip'):
            continue
        if chain.get('type') != 'filter':
            continue
        bases.append(chain)
    # If all native input chains have default accept, still refuse opaque unconditional
    # drops/jumps. These cannot safely be overridden in a different chain.
    for chain in bases:
        if chain.get('policy') == 'drop':
            continue
        if chain.get('policy') != 'accept':
            raise FirewallError('Неизвестная политика входного firewall: нужна ручная проверка.')
        for item in items:
            rule = item.get('rule', {})
            if (rule.get('family'), rule.get('table'), rule.get('chain')) == (chain.get('family'), chain.get('table'), chain.get('name')):
                expr = rule.get('expr', [])
                dangerous = any(any(key in expression for key in ('drop', 'reject', 'jump', 'goto'))
                                for expression in expr if isinstance(expression, dict))
                if not dangerous:
                    continue
                # A separate Fail2Ban hook often rejects *only* TCP 22; that
                # cannot affect our TCP 80/443 or UDP 443. Do not let this hook
                # disable automatic deploy, but fail closed on unknown matches.
                exact_dports = []
                for expression in expr:
                    match = expression.get('match', {}) if isinstance(expression, dict) else {}
                    left = match.get('left', {}) if isinstance(match, dict) else {}
                    payload = left.get('payload', {}) if isinstance(left, dict) else {}
                    if (payload.get('field') == 'dport' and
                            payload.get('protocol') in ('tcp', 'udp') and
                            match.get('op') == '==' and type(match.get('right')) is int):
                        exact_dports.append((payload['protocol'], match['right']))
                if exact_dports and all(match not in ports for match in exact_dports):
                    continue
                raise FirewallError('Найден нестандартный firewall с перенаправлением/блокировкой; автоматическое открытие остановлено.')
    result = []
    for chain in bases:
        if chain.get('policy') != 'drop':
            continue
        for proto, p in ports:
            result.append({'provider': 'nft', 'family': chain['family'], 'table': chain['table'],
                           'chain': chain['name'], 'ip': ip, 'proto': proto, 'port': p,
                           'marker': _marker(scope, 'nft', chain['family'], chain['table'], chain['name'], ip, proto, p)})
    return result


def _matching_nft_rule(entry, items):
    for item in items:
        rule = item.get('rule', {})
        if (rule.get('family'), rule.get('table'), rule.get('chain')) != (
                entry['family'], entry['table'], entry['chain']):
            continue
        if rule.get('comment') == entry['marker']:
            return rule
    return None


def _apply(entry):
    _validate_entry(entry)
    if entry['provider'] == 'ufw':
        output = run(['ufw', 'status', 'verbose']).stdout.decode(errors='replace')
        if entry['marker'] in output:
            return False
        run(['ufw', 'allow', 'in', 'to', entry['ip'], 'port', str(entry['port']),
             'proto', entry['proto'], 'comment', entry['marker']])
        return True
    rules = _nft_ruleset()
    if _matching_nft_rule(entry, rules):
        return False
    base = any(x.get('chain', {}).get('family') == entry['family'] and
               x.get('chain', {}).get('table') == entry['table'] and
               x.get('chain', {}).get('name') == entry['chain'] and
               x.get('chain', {}).get('hook') == 'input' and
               x.get('chain', {}).get('policy') == 'drop' for x in rules)
    if not base:
        raise FirewallError('Firewall изменился после проверки. Новые правила не добавлены.')
    run(['nft', 'insert', 'rule', entry['family'], entry['table'], entry['chain'],
         'ip', 'daddr', entry['ip'], entry['proto'], 'dport', str(entry['port']),
         'counter', 'accept', 'comment', entry['marker']])
    return True


def _remove(entry):
    _validate_entry(entry)
    if entry['provider'] == 'ufw':
        # Remove only a rule still carrying our unique comment; never delete other allows.
        output = run(['ufw', 'status', 'verbose']).stdout.decode(errors='replace')
        if entry['marker'] in output:
            run(['ufw', '--force', 'delete', 'allow', 'in', 'to', entry['ip'],
                 'port', str(entry['port']), 'proto', entry['proto']])
        return
    rule = _matching_nft_rule(entry, _nft_ruleset())
    if rule:
        expr_text = json.dumps(rule.get('expr', []), sort_keys=True)
        if (entry['ip'] not in expr_text or str(entry['port']) not in expr_text or 'accept' not in expr_text):
            raise FirewallError('Правило LETHE было вручную изменено. Удаление запрещено.')
        handle = rule.get('handle')
        if not isinstance(handle, int) or handle < 1:
            raise FirewallError('Не удалось определить идентификатор правила firewall.')
        run(['nft', 'delete', 'rule', entry['family'], entry['table'], entry['chain'], 'handle', str(handle)])


def _write_state(saved):
    if not ROOT.exists():
        ROOT.mkdir(mode=0o700)
    tmp = ROOT / ('state.%d.tmp' % os.getpid())
    try:
        with tmp.open('x', encoding='utf-8') as fp:
            json.dump(saved, fp, ensure_ascii=False, indent=2)
            fp.flush(); os.fsync(fp.fileno())
        tmp.chmod(0o600)
        os.replace(tmp, STATE)
    finally:
        tmp.unlink(missing_ok=True)


def _unit_text():
    return '''[Unit]
Description=LETHE managed input firewall exceptions (TCP/UDP)
After=network-online.target nftables.service ufw.service panda-firewall.service
Wants=network-online.target
[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=/usr/bin/python3 /opt/lethe-auto-firewall/firewall_manager.py reapply
[Install]
WantedBy=multi-user.target
'''


def _setup_unit(saved):
    if not any(e['provider'] == 'nft' for rules in saved['scopes'].values() for e in rules):
        return
    if UNIT.exists():
        if UNIT.is_symlink() or UNIT.read_text(encoding='utf-8') != _unit_text():
            raise FirewallError('Чужая служба с именем lethe-auto-firewall.service.')
    else:
        UNIT.write_text(_unit_text(), encoding='utf-8'); UNIT.chmod(0o644)
    BIN.mkdir(mode=0o755, exist_ok=True)
    binary = BIN / 'firewall_manager.py'
    if binary.is_symlink():
        raise FirewallError('Чужой файл программы firewall.')
    shutil.copy2(Path(__file__), binary)
    binary.chmod(0o644)
    run(['systemctl', 'daemon-reload'])
    run(['systemctl', 'enable', '--now', 'lethe-auto-firewall.service'])


def ensure(scope, ip, port=443):
    """Add only owned scoped allow rules; idempotent and persistent when necessary."""
    desired = plan(scope, ip, port)
    if not _absent(ROOT) and not STATE.exists():
        raise FirewallError('Обнаружены чужие/незавершённые файлы LETHE firewall.')
    if STATE.exists():
        saved = _owned_state()
    else:
        if not _absent(UNIT) or not _absent(BIN):
            raise FirewallError('Обнаружены чужие файлы или служба LETHE firewall.')
        saved = {'owner': OWNER, 'scopes': {}}
    old = saved['scopes'].get(scope)
    if old is not None and old != desired:
        raise FirewallError('Адрес/порт или структура firewall изменились. Старые правила не перезаписываются.')
    created = []
    try:
        for entry in desired:
            if _apply(entry):
                created.append(entry)
        saved['scopes'][scope] = desired
        if desired or STATE.exists():
            _write_state(saved)
            _setup_unit(saved)
        return old is None
    except Exception:
        for entry in reversed(created):
            try:
                _remove(entry)
            except FirewallError:
                pass
        raise


def reapply():
    saved = _owned_state()
    for entries in saved['scopes'].values():
        for entry in entries:
            if entry['provider'] == 'nft':
                _apply(entry)


def forget(scope):
    if _absent(STATE):
        return
    saved = _owned_state()
    for entry in saved['scopes'].get(scope, []):
        _remove(entry)
    saved['scopes'].pop(scope, None)
    remaining = [e for entries in saved['scopes'].values() for e in entries]
    if not remaining:
        if UNIT.exists() and UNIT.read_text(encoding='utf-8') == _unit_text():
            run(['systemctl', 'disable', '--now', 'lethe-auto-firewall.service'], check=False)
            UNIT.unlink()
            run(['systemctl', 'daemon-reload'], check=False)
        STATE.unlink(missing_ok=True)
        if ROOT.is_dir() and not list(ROOT.iterdir()): ROOT.rmdir()
        binary = BIN / 'firewall_manager.py'
        if binary.is_file() and not binary.is_symlink(): binary.unlink()
        if BIN.is_dir() and not list(BIN.iterdir()): BIN.rmdir()
    else:
        _write_state(saved)


def main():
    if os.geteuid() != 0:
        raise FirewallError('Нужны права root.')
    if len(sys.argv) == 2 and sys.argv[1] == 'reapply':
        reapply()
    else:
        raise FirewallError('Неизвестная операция.')

if __name__ == '__main__':
    try:
        main()
    except FirewallError as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(1)
