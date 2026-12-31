"""Exercise installers in temporary directories. Only Compose config reaches the real Docker CLI."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
DOCKER = shutil.which('docker')
FIXTURE_CLI = r'''#!/usr/bin/env python3
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys

args = sys.argv[1:]
command = Path(sys.argv[0]).name
base = Path(os.environ['FIXTURE'])
state = json.loads((base / 'fixture.json').read_text())

def record(event):
    with (base / 'events').open('a') as out:
        out.write(event + '\n')

def model(config, output=None):
    result = subprocess.run([os.environ['REAL_DOCKER'], *config, 'config', '--format', 'json'], capture_output=True)
    if result.returncode != 0:
        raise SystemExit(result.returncode)
    if output:
        (base / output).write_bytes(result.stdout)
    return json.loads(result.stdout)

if command == 'systemctl':
    action = args[0]
    active, enabled = base / 'active', base / 'enabled'
    record('systemctl:' + action)
    if action == 'is-active':
        sys.exit(not active.exists())
    if action == 'is-enabled':
        sys.exit(not enabled.exists())
    if action == 'show':
        print(123)
    elif action == 'stop':
        active.unlink(missing_ok=True)
    elif action == 'enable':
        enabled.touch()
    elif action == 'disable':
        enabled.unlink(missing_ok=True)
    elif action == 'start':
        if state.get('agent_health_fails') and (base / 'agent/flux_agent').read_text() == 'new binary':
            sys.exit(0)  # allow start, then fail the health probe
        active.touch()
    elif action != 'daemon-reload':
        sys.exit(42)
    sys.exit(0)
if command == 'curl':
    if args[-1].endswith('/flow/test'):
        if state.get('unreachable_panel') and '//127.0.0.1:' not in args[-1]:
            sys.exit(22)
        print('test')
        sys.exit(0)
    if args[-1].endswith('/flow/upload'):
        local_panel = args[-1] == 'http://127.0.0.1:16365/flow/upload'
        if local_panel:
            assert '--noproxy' in args
        assert '@-' in args
        assert 'fixture-agent-secret-123' not in ' '.join(args)
        assert sys.stdin.read().startswith('X-Node-Secret: fixture-agent-secret-123')
        record('local-panel:authenticate' if local_panel else 'panel:authenticate')
        if state.get('reject_panel_secret'):
            sys.exit(22)
        print('ok')
        sys.exit(0)
    destination = args[args.index('-o') + 1]
    if destination != '/dev/null':
        if state.get('curl_failure'):
            sys.exit(22)
        url = args[-1]
        if url.endswith('/PANEL_SHA256SUMS'):
            assert url.startswith('https://raw.githubusercontent.com/liang0222/flux-panel/refs/tags/agent-')
            digest = hashlib.sha256(b'fixture archive').hexdigest() if state.get('valid_archive') else '0' * 64
            lines = [f'{digest}  flux-panel-linux-{arch}.tar.gz' for arch in ('amd64', 'arm64')]
            lines.append('# revision ' + 'a' * 40)
            Path(destination).write_text(state.get('checksums', '\n'.join(lines) + '\n'))
            sys.exit(0)
        if url.endswith('.tar.gz'):
            assert url.startswith('https://github.com/liang0222/flux-panel/releases/download/')
            assert '--proto-redir' in args and '--retry' in args
            record('archive:' + url.split('/')[-1])
            Path(destination).write_bytes(b'fixture archive')
            print('200')
            sys.exit(0)
        if url.endswith(('/gost-amd64', '/gost-arm64', '/gost-amd64.gz', '/gost-arm64.gz')):
            host = url.split('/')[2]
            record('agent-source:' + host)
            if host in state.get('agent_failed_hosts', []):
                sys.exit(28)
            bad_digest = state.get('bad_digest') or host in state.get('agent_bad_digest_hosts', [])
        else:
            bad_digest = state.get('bad_digest')
        if args[-1].startswith('https://github.com/docker/compose/releases/'):
            record('compose-download')
            data = b'bad bytes' if state.get('bad_compose_digest') else Path(__file__).read_bytes()
        else:
            data = ('bad bytes' if bad_digest else 'new binary').encode()
        if url.endswith('.gz'):
            data = gzip.compress(data)
            if host in state.get('agent_invalid_gzip_hosts', []):
                data = data[:-2]
        Path(destination).write_bytes(data)
    record('curl')
    sys.exit(0)

if command == 'apk':
    assert args[:2] == ['add', '--no-cache']
    record('apk:add:' + ' '.join(args[2:]))
    (base / 'dependencies-installed').touch()
    sys.exit(0)

if command == 'rc-update':
    if len(args) >= 2 and args[1] == 'flux_agent':
        record('openrc:' + args[0])
        enabled = base / 'enabled'
        if args[0] == 'add':
            enabled.touch()
        elif args[0] == 'del':
            enabled.unlink(missing_ok=True)
        else:
            sys.exit(42)
        sys.exit(0)
    if args == ['show', 'default']:
        if (base / 'enabled').exists():
            print('flux_agent | default')
        sys.exit(0)
    assert args == ['add', 'docker', 'default']
    record('rc-update:' + ' '.join(args))
    sys.exit(0)

if command == 'rc-service':
    if args[0] == 'flux_agent':
        action = args[1]
        record('openrc:' + action)
        active = base / 'active'
        if action == 'status':
            sys.exit(not active.exists())
        elif action == 'start':
            if not state.get('agent_health_fails') or (base / 'agent/flux_agent').read_text() != 'new binary':
                active.touch()
                (base / 'run/flux_agent.pid').write_text('123\n')
        elif action == 'stop':
            active.unlink(missing_ok=True)
            (base / 'run/flux_agent.pid').unlink(missing_ok=True)
        else:
            sys.exit(42)
        sys.exit(0)
    assert args == ['docker', 'start']
    record('rc-service:' + ' '.join(args))
    sys.exit(0)

if command == 'apt-get':
    action = args[2]
    record('apt:' + action)
    if action == 'install':
        assert args[3:6] == ['-y', '--no-upgrade', '--no-install-recommends']
        assert args[6:] == ['python3', 'openssl', 'docker.io']
        (base / 'dependencies-installed').touch()
    sys.exit(0)

assert command in ('docker', 'docker-compose')
if command == 'docker-compose':
    args.insert(0, 'compose')
containers = state.get('containers', [])
if args[:4] == ['--host', 'unix:///var/run/docker.sock', 'container', 'inspect']:
    assert args[-1] == 'springboot-backend'
    print('16365')
    sys.exit(0)
if args == ['info']:
    if state.get('docker_stopped'):
        record('docker:info')
    if state.get('docker_stopped') and 'rc-service:docker start' not in (base / 'events').read_text().splitlines():
        sys.exit(1)
    sys.exit(0)
if args == ['context', 'show']:
    print('default')
    sys.exit(0)
if args[:2] == ['version', '--format']:
    print(state.get('platform', 'linux/amd64'))
    sys.exit(0)
if args[:3] == ['image', 'load', '-i']:
    assert Path(args[3]).read_bytes() == b'fixture archive'
    record('image:load')
    sys.exit(1 if state.get('load_failure') else 0)
if args[:2] == ['image', 'inspect']:
    print(state.get('platform', 'linux/amd64'), state.get('revision', 'a' * 40))
    sys.exit(0)
if args[:2] == ['compose', 'version']:
    sys.exit(0)
if args[0] == 'compose':
    if args[1:] in (['config', '--help'], ['up', '--help']):
        if command == 'docker' and state.get('missing_compose'):
            sys.exit(1)
        print('--format' if args[1] == 'config' else '--wait-timeout')
        sys.exit(0)
    if 'config' in args:
        assert args[args.index('config') + 1:] in (['--format', 'json'], ['--quiet'])
        sys.exit(subprocess.run([os.environ['REAL_DOCKER'], *args]).returncode)
    for action in ('up', 'pull', 'rm', 'stop', 'build', 'ps'):
        if action in args:
            break
    else:
        sys.exit(42)
    record('compose:' + action)
    if action == 'pull':
        assert args[-1] in ('backend', 'frontend')
        if state.get('pull_failure') == args[-1]:
            print('pull access denied: https://fixture-agent-secret-123@example.test', file=sys.stderr)
            sys.exit(17)
        if args[-1] == 'frontend' and state.get('mounts_after_pull'):
            mounts = next(c['Mounts'] for c in containers if c['Name'] == '/springboot-backend')
            if state['mounts_after_pull'] == 'reordered':
                mounts.reverse()
            elif state['mounts_after_pull'] == 'changed':
                mounts[0]['Name'] = 'different_volume'
            (base / 'fixture.json').write_text(json.dumps(state))
        sys.exit(0)
    if action == 'up':
        assert '--wait' in args and '--no-build' in args
        if args[1].startswith('--project-'):
            assert args[args.index('--pull') + 1] == 'never'
            current = model(args[:args.index('up')])
            rollback = current['services']['backend']['image'].startswith('flux-panel-rollback/')
            (base / ('rollback-model.json' if rollback else 'attempted-model.json')).write_text(json.dumps(current))
            sys.exit(17 if state.get('up_failure') and (not rollback or state.get('rollback_failure')) else 0)
    sys.exit(0)
if args[:2] == ['container', 'inspect']:
    if not containers:
        sys.exit(1)
    if args[2:3] == ['--format']:
        assert args[3] == '{{index .Config.Labels "com.docker.compose.project.working_dir"}}'
        for name in args[4:]:
            container = next((c for c in containers if c['Name'] == '/' + name), None)
            if container is None:
                sys.exit(1)
            print(container['Config']['Labels'].get('com.docker.compose.project.working_dir', ''))
        sys.exit(0)
    # Docker's health timestamps may change between preflight and cutover.
    for c in containers:
        c['State']['Health'] = {'pid': os.getpid()}
    print(json.dumps(containers))
elif args[0] == 'ps':
    assert args[1] == '-aq'
    if state.get('docker_failure'):
        sys.exit(17)
    volume_filters = [x.split('=', 1)[1] for x in args if x.startswith('volume=')]
    if volume_filters:
        volume = volume_filters[0]
        rows = [c for c in containers if c['Name'] == '/springboot-backend']
        if state.get('shared_sqlite') and volume == 'sqlite_data':
            print('f' * 12)
        for user in state.get('volume_users', {}).get(volume, []):
            print(user)
    else:
        def matches(container, item):
            if item.startswith('label='):
                _, key, value = item.split('=', 2)
                return value == container['Config']['Labels'].get(key)
            if item.startswith('name='):
                return re.fullmatch(item.split('=', 1)[1], container['Name']) is not None
            return True
        rows = [c for c in containers if all(matches(c, x) for x in args[2:]
                                             if x.startswith(('label=', 'name=')))]
    removed = set((base / 'removed').read_text().splitlines()) if (base / 'removed').exists() else set()
    for c in rows:
        if not any(c['Id'].startswith(item) for item in removed):
            print(c['Id'][:12])
elif args[:2] == ['volume', 'ls']:
    if state.get('old_volume') and not (base / 'removed-volumes').exists():
        print('sqlite_data')
    if state.get('old_backend_logs') and not (base / 'removed-volumes').exists():
        print('backend_logs')
elif args[:2] in (['image', 'tag'], ['image', 'rm']):
    record('image:' + args[1])
elif args[0] == 'volume' and args[1] == 'rm':
    record('docker:volume-rm')
    (base / 'removed-volumes').touch()
elif args[0] in ('stop', 'rm'):
    ids = [x for x in args[1:] if x != '--' and not x.startswith('-')]
    if args[0] == 'rm':
        (base / 'removed').write_text('\n'.join(ids) + '\n')
    record('docker:' + args[0])
else:
    sys.exit(42)
'''


class Installers(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='flux-installer-test-')
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        self.bin = self.base / 'bin'
        self.bin.mkdir()
        self.state = self.base / 'fixture.json'
        self.cli = self.bin / 'docker'
        self.cli.write_text(FIXTURE_CLI)
        self.cli.chmod(0o700)
        for command in ('systemctl', 'curl', 'apt-get', 'apk', 'rc-service', 'rc-update'):
            (self.bin / command).symlink_to(self.cli)
        for command, text in [('tcpkill', 'exit 0'), ('supervise-daemon', 'exit 0'), ('sleep', 'exit 0'),
                              ('uname', 'if [[ $1 == -s ]]; then echo Linux; else echo x86_64; fi')]:
            stub = self.bin / command
            stub.write_text('#!/bin/bash\n' + text + '\n')
            stub.chmod(0o700)
        self.env = {key: value for key, value in os.environ.items()
                    if not key.startswith(('COMPOSE_', 'DOCKER_', 'FLUX_', 'JWT_SECRET'))}
        self.env.update(FIXTURE=str(self.base), REAL_DOCKER=DOCKER,
                        PATH=f'{self.bin}:{os.environ["PATH"]}', FLUX_PANEL_VARIANT='v4')
        self.set_state()

    def set_state(self, **values):
        self.state.write_text(json.dumps(values))

    def events(self):
        path = self.base / 'events'
        return path.read_text().splitlines() if path.exists() else []

    def exec_script(self, args, input_text, ok, cwd=None, **overrides):
        result = subprocess.run(['bash', *args], input=input_text, cwd=cwd or self.base,
                                env={**self.env, **overrides}, capture_output=True, text=True, timeout=30)
        # Output is deliberately not echoed on failures; it could contain a secret regression.
        self.assertEqual(result.returncode == 0, ok, f'exit {result.returncode}; events {self.events()}')
        for key in self.fixture_secrets():
            self.assertNotIn(key, result.stdout + result.stderr, 'fixture secret was echoed')
        return result

    @staticmethod
    def fixture_secrets():
        return ('fixture123456789', 'Aa1234567890%$fixture-test-material-00000', 'fixture-agent-secret-123')

    def panel(self, choice, ok=True, cwd=None, **env):
        return self.exec_script([str(ROOT / 'panel_install.sh')], choice, ok, cwd=cwd, **env)

    def panel_with_missing_dependencies(self, ok=True):
        return self.exec_script(['-c', r'''
            source "$1"
            panel_apt_supported() { return 0; }
            command() {
                if [[ $1 == -v && ! -f $FIXTURE/dependencies-installed ]]; then
                    case $2 in python3|openssl|docker) return 1;; esac
                fi
                builtin command "$@"
            }
            panel_sha256() {
                if [[ ${1##*/} == docker-compose ]] && cmp -s "$1" "$FIXTURE/bin/docker"; then
                    echo cf2713394ca63900da5d00e0be12045634cea93a504e1ab2f2ae24eed7f2d359
                else
                    sha256sum < "$1" | cut -d ' ' -f 1
                fi
            }
            main''', '_', str(ROOT / 'panel_install.sh')], '1\n\n\n', ok)

    def panel_alpine_bootstraps_local_docker(self):
        self.set_state(missing_compose=True, docker_stopped=True)
        return self.exec_script(['-c', '''source "$1"
            panel_apk_supported() { return 0; }
            command() {
                if [[ $1 == -v && ! -f $FIXTURE/dependencies-installed ]]; then
                    case $2 in python3|openssl|docker|rc-service|rc-update) return 1;; esac
                fi
                builtin command "$@"
            }
            panel_install_packages install''', '_', str(ROOT / 'panel_install.sh')], '', True)

    def test_panel_alpine_installs_dependencies_and_starts_docker(self):
        result = self.panel_alpine_bootstraps_local_docker()
        events = self.events()
        apk_event = next(event for event in events if event.startswith('apk:add:'))
        self.assertEqual(set(apk_event.split(':', 2)[2].split()), {
            'python3', 'openssl', 'docker', 'docker-openrc', 'docker-cli-compose', 'openrc',
        })
        enabled = events.index('rc-update:add docker default')
        first_probe = events.index('docker:info', enabled + 1)
        started = events.index('rc-service:docker start', first_probe + 1)
        ready = events.index('docker:info', started + 1)
        self.assertLess(enabled, first_probe)
        self.assertLess(first_probe, started)
        self.assertLess(started, ready)
        self.assertIn('正在安装依赖', result.stdout)

    def test_install_bootstraps_dependencies_then_starts_panel(self):
        self.set_state(missing_compose=True)
        self.panel_with_missing_dependencies()
        self.assertEqual(self.events(), ['apt:update', 'apt:install', 'compose-download', 'curl',
                                         'compose:pull', 'compose:pull', 'compose:up'])
        self.assertTrue((self.base / 'docker-compose.yml').exists())

    def test_install_rejects_unverified_compose_before_deploying(self):
        self.set_state(missing_compose=True, bad_compose_digest=True)
        result = self.panel_with_missing_dependencies(ok=False)
        self.assertIn('SHA-256', result.stderr)
        self.assertNotIn('compose:up', self.events())
        self.assertFalse((self.base / 'docker-compose.yml').exists())

    def agent(self, choice, ok=True, **env):
        # Source script, setting paths only inside the harness. Stub systemctl/tcpkill/curl via PATH.
        (self.base / 'agent').mkdir(exist_ok=True)
        (self.base / 'unit').mkdir(exist_ok=True)
        digest = hashlib.sha256(b'new binary').hexdigest()
        return self.exec_script(['-c', '''source "$1"; INSTALL_DIR="$FIXTURE/agent";
            SERVICE_DIR="$FIXTURE/unit"; AGENT_INIT=systemd; main''', '_', str(ROOT / 'install.sh')],
            choice, ok, FLUX_AGENT_SHA256=digest, **env)

    def agent_openrc(self, choice, ok=True, **env):
        for name in ('agent', 'unit', 'conf.d', 'run'):
            (self.base / name).mkdir(exist_ok=True)
        digest = hashlib.sha256(b'new binary').hexdigest()
        return self.exec_script(['-c', '''source "$1"; INSTALL_DIR="$FIXTURE/agent";
            SERVICE_DIR="$FIXTURE/unit"; OPENRC_CONF_DIR="$FIXTURE/conf.d";
            OPENRC_PIDFILE="$FIXTURE/run/flux_agent.pid"; AGENT_INIT=openrc;
            agent_openrc_supervisor_running() { [[ -f "$FIXTURE/active" ]]; }
            agent_service_pid() { agent_openrc_supervisor_running && printf '123\\n'; }
            main''', '_', str(ROOT / 'install.sh')],
            choice, ok, FLUX_AGENT_SHA256=digest, **env)

    def legacy_openrc_agent(self, **state):
        for name in ('agent', 'unit', 'conf.d', 'run'):
            (self.base / name).mkdir(exist_ok=True)
        (self.base / 'agent/flux_agent').write_text('old binary')
        (self.base / 'agent/config.json').write_text('{"config":true}')
        (self.base / 'agent/gost.json').write_text('{"historical":true}')
        (self.base / 'agent/device.id').write_text('fixture-device-id')
        (self.base / 'unit/flux_agent').write_text('#!/sbin/openrc-run\ncommand=/unused/flux_agent\n')
        (self.base / 'conf.d/flux_agent').write_text('export CUSTOM_SETTING="preserved"\n')
        (self.base / 'run/flux_agent.pid').write_text('123\n')
        (self.base / 'active').touch()
        (self.base / 'enabled').touch()
        self.set_state(**state)

    def legacy_panel(self, dual=False, strong=False, wrong_project=False, directory=None, **state):
        directory = directory or self.base
        name = 'v6' if dual else 'v4'
        template = (ROOT / f'docker-compose-{name}.yml').read_text()
        template = template.replace('${JWT_SECRET:?请先在 .env 设置随机 JWT_SECRET（openssl rand -hex 32）}', '${JWT_SECRET}')
        for role, default in [('BACKEND', 6365), ('FRONTEND', 6366)]:
            template = template.replace(f'${{{role}_BIND_IP-127.0.0.1}}:', '0.0.0.0:' if dual else '')
            template = template.replace(f'${{{role}_PORT:-{default}}}', f'${{{role}_PORT}}')
            template = template.replace(f'${{{role}_BIND_IPV6:-::1}}', '::')
        (directory / 'docker-compose.yml').write_text(template)
        secret = self.fixture_secrets()[int(strong)]
        dotenv = f"JWT_SECRET='{secret}'\nBACKEND_PORT=16365\nFRONTEND_PORT=16366\nPANEL_ALLOWED_ORIGINS=https://example.test\n"
        (directory / '.env').write_text(dotenv)
        containers = []
        for i, role, container_name, target, published in [(0, 'backend', 'springboot-backend', 6365, 16365),
                                                          (1, 'frontend', 'vite-frontend', 80, 16366)]:
            bindings = [{'HostIp': '0.0.0.0' if dual else '', 'HostPort': str(published)}]
            if dual:
                bindings += [{'HostIp': '::', 'HostPort': str(published)}]
            containers += [{
                'Id': str(i + 1) * 64, 'Name': '/' + container_name, 'Image': 'sha256:' + str(i + 3) * 64,
                'State': {'Running': True}, 'HostConfig': {'PortBindings': {f'{target}/tcp': bindings}},
                'Config': {'Env': ['JWT_SECRET=' + secret] if role == 'backend' else [], 'Labels': {
                    'com.docker.compose.project': 'historical-panel', 'com.docker.compose.service': role,
                    'com.docker.compose.project.config_files': str(directory / 'docker-compose.yml'),
                    'com.docker.compose.project.working_dir': '/different/project' if wrong_project else str(directory),
                    'com.docker.compose.oneoff': 'False',
                }},
                'Mounts': [{'Name': name, 'Destination': dest, 'Type': 'volume'}
                           for name, dest in [('sqlite_data', '/app/data'), ('backend_logs', '/app/logs')]]
                          if role == 'backend' else [],
            }]
        self.set_state(containers=containers, **state)
        return template, dotenv

    def legacy_new_owner_conflicts(self):
        container = {
            'Id': 'a' * 64, 'Name': '/gost-mysql', 'Image': 'mysql:5.7',
            'State': {'Running': True}, 'Config': {'Labels': {
                'com.docker.compose.project': 'flux-panel',
                'com.docker.compose.service': 'mysql',
                'com.docker.compose.oneoff': 'False',
            }}, 'HostConfig': {'PortBindings': {}}, 'Mounts': [],
        }
        self.set_state(containers=[container], old_backend_logs=True,
                       volume_users={'backend_logs': ['a' * 12]})

    def legacy_agent(self, **state):
        for name in ('agent', 'unit'):
            (self.base / name).mkdir()
        (self.base / 'agent/flux_agent').write_text('old binary')
        (self.base / 'agent/config.json').write_text('{"config":true}')
        (self.base / 'agent/gost.json').write_text('{"historical":true}')
        (self.base / 'unit/flux_agent.service').write_text('[Service]\nExecStart=/unused/flux_agent\n')
        (self.base / 'active').touch()
        (self.base / 'enabled').touch()
        self.set_state(**state)

    def model(self, name):
        return json.loads((self.base / name).read_text())

    def test_compose_templates(self):
        for file in ('docker-compose-v4.yml', 'docker-compose-v6.yml',
                     'deploy/docker-compose.yml', 'deploy/docker-compose.registry.yml'):
            with self.subTest(file=file):
                cmd = [DOCKER, 'compose', '-p', 'test-config', '--env-file', '/dev/null', '-f', file, 'config']
                env = {**self.env, 'JWT_SECRET': '', 'PANEL_ALLOWED_ORIGINS': 'https://example.test'}
                missing = subprocess.run([*cmd, '--quiet'], cwd=ROOT, env=env, capture_output=True)
                self.assertNotEqual(missing.returncode, 0)
                env['JWT_SECRET'] = self.fixture_secrets()[1]
                result = subprocess.run([*cmd, '--format', 'json'], cwd=ROOT, env=env, capture_output=True)
                self.assertEqual(result.returncode, 0)
                model = json.loads(result.stdout)
                binds = ['127.0.0.1', '::1'] if '-v6' in file else ['127.0.0.1']
                for role in ('backend', 'frontend'):
                    service = model['services'][role]
                    self.assertEqual([p['host_ip'] for p in service['ports']], binds)
                    self.assertIn('healthcheck', service)
                self.assertEqual(model['services']['backend']['environment']['PANEL_ALLOWED_ORIGINS'], env['PANEL_ALLOWED_ORIGINS'])
                self.assertEqual(model['services']['backend']['scale'], 1)
                self.assertEqual({key: v['name'] for key, v in model['volumes'].items()},
                                 {'sqlite_data': 'sqlite_data', 'backend_logs': 'backend_logs'})
                network = model['networks']['gost-network']
                self.assertEqual(network['name'], 'test-config_gost-network')
                self.assertEqual(network.get('ipam'), {})

    def test_panel_install_v4(self):
        self.panel('1\n\n\n')
        self.assertEqual((self.base / '.env').stat().st_mode & 0o777, 0o600)
        model = self.model('attempted-model.json')['services']
        self.assertTrue(len(model['backend']['environment']['JWT_SECRET']) == 64)
        self.assertEqual(model['backend']['ports'][0]['host_ip'], '127.0.0.1')

    def test_panel_public_install_only_exposes_frontend(self):
        result = self.panel('1\n16366\n16365\n', FLUX_PANEL_PUBLIC='1')
        model = self.model('attempted-model.json')['services']
        self.assertEqual(model['frontend']['ports'][0]['host_ip'], '0.0.0.0')
        self.assertEqual(model['backend']['ports'][0]['host_ip'], '127.0.0.1')
        self.assertIn('http://服务器IP:16366/', result.stdout)
        self.assertIn('admin_user', result.stdout)

    def test_standalone_panel_templates_match_repository(self):
        standalone = self.base / 'panel_install.sh'
        shutil.copyfile(ROOT / standalone.name, standalone)
        for variant in ('v4', 'v6'):
            with self.subTest(variant=variant):
                generated = self.base / 'generated.yaml'
                self.exec_script(['-c', 'source "$1"; panel_download_compose "$2" "$3"',
                                  '_', str(standalone), str(generated), variant], '', True)
                self.assertEqual(generated.read_bytes(), (ROOT / f'docker-compose-{variant}.yml').read_bytes())
        self.assertEqual(self.events(), [])

    def test_rebuild_requires_configured_secret(self):
        for name in ('rebuild.sh', 'docker-compose.yml', '.env.example'):
            shutil.copyfile(ROOT / 'deploy' / name, self.base / name)
        self.exec_script(['rebuild.sh'], '', False)
        self.assertEqual((self.base / '.env').stat().st_mode & 0o777, 0o600)
        self.exec_script(['rebuild.sh'], '', False)
        self.assertEqual(self.events(), [])
        (self.base / '.env').write_text("JWT_SECRET='" + self.fixture_secrets()[1] + "'\n")
        self.exec_script(['rebuild.sh'], '', True)
        self.assertEqual(self.events(), ['compose:build', 'compose:up', 'compose:ps'])

    def test_panel_install_failure(self):
        self.set_state(up_failure=True)
        self.panel('1\n\n\n', ok=False)
        self.assertFalse((self.base / '.env').exists())
        self.assertFalse((self.base / 'docker-compose.yml').exists())
        self.assertEqual(self.events(), ['compose:pull', 'compose:pull', 'compose:up', 'compose:rm'])

    def test_panel_migrate_weak_v4(self):
        self.legacy_panel()
        result = self.panel('2\n')
        self.assertIn('重新登录', result.stdout)
        model = self.model('attempted-model.json')
        self.assertEqual(model['name'], 'historical-panel')
        backend = model['services']['backend']
        self.assertTrue(len(backend['environment']['JWT_SECRET']) == 64)
        self.assertEqual(backend['environment']['PANEL_ALLOWED_ORIGINS'], 'https://example.test')
        self.assertEqual([(p.get('host_ip', ''), p['published']) for p in backend['ports']], [('', '16365')])

    def test_panel_migrate_strong_v6(self):
        self.legacy_panel(dual=True, strong=True)
        result = self.panel('2\n')
        self.assertNotIn('重新登录', result.stdout)
        backend = self.model('attempted-model.json')['services']['backend']
        self.assertTrue(backend['environment']['JWT_SECRET'] == self.fixture_secrets()[1].replace('$', '$$'))
        self.assertEqual([(p['host_ip'], p['published']) for p in backend['ports']],
                         [('0.0.0.0', '16365'), ('::', '16365')])

    def test_panel_update_discovers_directory_from_relative_standalone_script(self):
        deployment = self.base / 'panel with spaces'
        deployment.mkdir()
        self.legacy_panel(strong=True, directory=deployment)
        scripts = self.base / 'scripts'
        scripts.mkdir()
        shutil.copyfile(ROOT / 'panel_install.sh', scripts / 'panel_install.sh')
        result = self.exec_script(['scripts/panel_install.sh'], '2\n', True)
        self.assertIn('已自动定位面板安装目录', result.stdout)
        self.assertIn(str(deployment), result.stdout)
        self.assertEqual(self.model('attempted-model.json')['name'], 'historical-panel')
        self.assertFalse((self.base / 'docker-compose.yml').exists())
        self.assertFalse((self.base / '.env').exists())
        self.assertEqual(list(deployment.glob('.flux-panel*')), [])

    def test_panel_uninstall_discovers_directory_and_requires_confirmation(self):
        self.legacy_panel()
        caller = self.base / 'caller'
        caller.mkdir()
        self.panel('3\nn\n', cwd=caller)
        self.assertEqual(self.events(), [])
        self.panel('3\ny\n', cwd=caller)
        self.assertEqual(self.events(), ['docker:stop', 'docker:rm'])
        self.assertTrue((self.base / '.env').exists())

    def test_panel_discovery_rejects_mismatched_directory_labels(self):
        self.legacy_panel()
        state = json.loads(self.state.read_text())
        state['containers'][1]['Config']['Labels']['com.docker.compose.project.working_dir'] = '/different/project'
        self.set_state(**state)
        caller = self.base / 'caller'
        caller.mkdir()
        result = self.panel('2\n', ok=False, cwd=caller)
        self.assertIn('安装目录标签缺失或不一致', result.stderr)
        self.assertEqual(self.events(), [])
        self.assertEqual(list(self.base.glob('.flux-panel*')), [])

    def test_panel_discovery_reports_missing_original_configuration(self):
        self.legacy_panel()
        (self.base / '.env').unlink()
        caller = self.base / 'caller'
        caller.mkdir()
        result = self.panel('2\n', ok=False, cwd=caller)
        self.assertIn('请先恢复原配置', result.stderr)
        self.assertEqual(self.events(), [])

    def test_panel_discovery_preserves_explicit_partial_configuration(self):
        self.legacy_panel()
        caller = self.base / 'caller'
        caller.mkdir()
        (caller / '.env').write_text('FRONTEND_PORT=26366\n')
        result = self.panel('2\n', ok=False, cwd=caller)
        self.assertIn('当前目录缺少现有 Compose 或 .env', result.stderr)
        self.assertNotIn('已自动定位', result.stdout)
        self.assertEqual((caller / '.env').read_text(), 'FRONTEND_PORT=26366\n')
        self.assertEqual(self.events(), [])

    def test_panel_discovery_requires_existing_containers(self):
        result = self.panel('2\n', ok=False)
        self.assertIn('无法读取既有面板容器的安装目录', result.stderr)
        self.assertEqual(self.events(), [])
        self.assertEqual(list(self.base.glob('.flux-panel*')), [])

    def test_panel_discovery_still_checks_full_container_ownership(self):
        self.legacy_panel()
        state = json.loads(self.state.read_text())
        state['containers'][1]['Config']['Labels']['com.docker.compose.project'] = 'different-panel'
        self.set_state(**state)
        caller = self.base / 'caller'
        caller.mkdir()
        result = self.panel('2\n', ok=False, cwd=caller)
        self.assertIn('容器标签与当前目录、配置或服务不匹配', result.stderr)
        self.assertEqual(self.events(), [])

    def test_panel_discovered_directory_keeps_rollback_in_original_directory(self):
        original, dotenv = self.legacy_panel(up_failure=True, strong=True)
        caller = self.base / 'caller'
        caller.mkdir()
        self.panel('2\n', ok=False, cwd=caller)
        self.assertEqual((self.base / 'docker-compose.yml').read_text(), original)
        self.assertEqual((self.base / '.env').read_text(), dotenv)
        self.assertEqual(self.events().count('compose:up'), 2)
        self.assertEqual(list(caller.iterdir()), [])

    def test_panel_update_rollback(self):
        original, dotenv = self.legacy_panel(up_failure=True, strong=True)
        self.panel('2\n', ok=False)
        self.assertEqual((self.base / 'docker-compose.yml').read_text(), original)
        self.assertTrue((self.base / '.env').read_text() == dotenv)
        rollback = self.model('rollback-model.json')['services']['backend']
        self.assertTrue(rollback['environment']['JWT_SECRET'] == self.fixture_secrets()[1].replace('$', '$$'))
        self.assertTrue(rollback['image'].startswith('flux-panel-rollback/'))
        self.assertEqual(self.events().count('compose:up'), 2)
        self.assertEqual(self.events().count('image:rm'), 0)

    def test_panel_failed_rollback_keeps_backups(self):
        original, dotenv = self.legacy_panel(up_failure=True, rollback_failure=True)
        result = self.panel('2\n', ok=False)
        self.assertIn('自动回滚未完成', result.stderr)
        backups = list(self.base.glob('.flux-panel.*'))
        self.assertEqual(len(backups), 1)
        self.assertTrue((backups[0] / 'old.env').read_text() == dotenv)
        self.assertEqual((backups[0] / 'old.yml').read_text(), original)

    def test_panel_bad_template_checksum(self):
        self.panel('1\n\n\n', ok=False, FLUX_COMPOSE_SHA256_V4='0' * 64)
        self.assertTrue(self.events())
        self.assertTrue(all(event == 'curl' for event in self.events()))
        self.assertFalse((self.base / '.env').exists())

    def test_panel_accepts_reordered_mounts_after_pull(self):
        self.legacy_panel(mounts_after_pull='reordered')
        self.panel('2\n')
        self.assertIn('compose:up', self.events())

    def test_panel_rejects_changed_mount_after_pull(self):
        original, dotenv = self.legacy_panel(mounts_after_pull='changed')
        result = self.panel('2\n', ok=False)
        self.assertIn('拉取镜像期间部署文件已变化', result.stderr)
        self.assertNotIn('compose:up', self.events())
        self.assertEqual((self.base / 'docker-compose.yml').read_text(), original)
        self.assertTrue((self.base / '.env').read_text() == dotenv)

    def test_panel_pull_failure_keeps_deployment(self):
        original, dotenv = self.legacy_panel(pull_failure='frontend')
        result = self.panel('2\n', ok=False)
        self.assertIn('frontend 镜像拉取失败', result.stderr)
        self.assertIn('access denied', result.stderr)
        self.assertIn('SHA-256', result.stderr)
        self.assertNotIn('image:load', self.events())
        self.assertEqual((self.base / 'docker-compose.yml').read_text(), original)
        self.assertTrue((self.base / '.env').read_text() == dotenv)
        self.assertNotIn('compose:up', self.events())

    def panel_with_archive(self, ok=True, **env):
        state = json.loads(self.state.read_text())
        self.set_state(**state, valid_archive=True)
        return self.panel('2\n', ok, **env)

    def test_panel_rejects_missing_archive_checksum_before_download(self):
        self.legacy_panel(checksums='# revision ' + 'a' * 40)
        result = self.panel('2\n', ok=False, FLUX_PANEL_IMAGE_SOURCE='github')
        self.assertIn('SHA-256', result.stderr)
        self.assertFalse(any(event.startswith('archive:') for event in self.events()))
        self.assertNotIn('compose:up', self.events())

    def test_panel_pull_falls_back_to_verified_archive(self):
        self.legacy_panel(pull_failure='backend', platform='linux/arm64')
        self.panel_with_archive()
        self.assertIn('archive:flux-panel-linux-arm64.tar.gz', self.events())
        self.assertLess(self.events().index('image:load'), self.events().index('compose:up'))

    def test_panel_custom_images_require_explicit_switch(self):
        _, dotenv = self.legacy_panel(pull_failure='backend')
        dotenv += 'FLUX_BACKEND_IMAGE=local/flux-panel-backend:hotfix\n'
        (self.base / '.env').write_text(dotenv)
        result = self.panel('2\n', ok=False)
        self.assertIn('FLUX_PANEL_IMAGE_SOURCE=release', result.stdout)
        self.assertFalse(any(event.startswith('archive:') for event in self.events()))
        self.assertTrue((self.base / '.env').read_text() == dotenv)
        self.panel_with_archive(FLUX_PANEL_IMAGE_SOURCE='github')
        self.assertEqual(self.events().count('compose:pull'), 1)
        self.assertNotIn('FLUX_BACKEND_IMAGE', (self.base / '.env').read_text())
        self.assertIn('image:load', self.events())

    def test_panel_rejects_wrong_archive_revision_before_cutover(self):
        original, dotenv = self.legacy_panel(revision='wrong')
        self.panel_with_archive(ok=False, FLUX_PANEL_IMAGE_SOURCE='github')
        self.assertIn('image:load', self.events())
        self.assertNotIn('compose:up', self.events())
        self.assertEqual((self.base / 'docker-compose.yml').read_text(), original)
        self.assertTrue((self.base / '.env').read_text() == dotenv)

    def test_panel_failed_image_load_keeps_custom_pin(self):
        _, dotenv = self.legacy_panel(load_failure=True)
        dotenv += 'FLUX_BACKEND_IMAGE=local/flux-panel-backend:hotfix\n'
        (self.base / '.env').write_text(dotenv)
        result = self.panel_with_archive(ok=False, FLUX_PANEL_IMAGE_SOURCE='github')
        self.assertIn('镜像导入失败', result.stderr)
        self.assertNotIn('compose:up', self.events())
        self.assertTrue((self.base / '.env').read_text() == dotenv)

    def test_panel_override_restored_on_failed_update(self):
        _, dotenv = self.legacy_panel(up_failure=True)
        dotenv += 'export FLUX_FRONTEND_IMAGE="local/flux-panel-frontend:old"\n'
        (self.base / '.env').write_text(dotenv)
        self.panel('2\n', ok=False, FLUX_PANEL_IMAGE_SOURCE='release')
        image = self.model('attempted-model.json')['services']['frontend']['image']
        self.assertTrue(image.startswith('ahmadplayz721/flux-panel-frontend:'))
        self.assertTrue((self.base / '.env').read_text() == dotenv)

    def test_panel_uninstall_owned(self):
        original, dotenv = self.legacy_panel()
        self.panel('3\ny\n')
        self.assertEqual(self.events(), ['docker:stop', 'docker:rm'])
        self.assertTrue((self.base / '.env').read_text() == dotenv)
        self.assertEqual((self.base / 'docker-compose.yml').read_text(), original)

    def test_panel_rejects_wrong_dir_and_shared_volume(self):
        self.legacy_panel(wrong_project=True)
        self.panel('3\ny\n', ok=False)
        self.legacy_panel(shared_sqlite=True)
        self.panel('2\n', ok=False)
        self.assertEqual(self.events(), [])

    def test_panel_new_install_preserves_conflicts_without_confirmation(self):
        self.legacy_new_owner_conflicts()
        result = self.panel('1\n\n\nn\n', ok=False)
        self.assertIn('已保留旧资源', result.stderr)
        self.assertNotIn('docker:rm', self.events())
        self.assertNotIn('docker:volume-rm', self.events())
        self.assertFalse((self.base / 'docker-compose.yml').exists())

    def test_panel_new_install_can_clean_conflicts_and_continue(self):
        self.legacy_new_owner_conflicts()
        self.panel('1\ny\n\n\n')
        self.assertIn('docker:rm', self.events())
        self.assertIn('docker:volume-rm', self.events())
        self.assertIn('compose:pull', self.events())
        self.assertIn('compose:up', self.events())
        self.assertTrue((self.base / 'docker-compose.yml').exists())

    def test_agent_install_and_escape(self):
        secret = 'fixture-agent-secret-123' + r'\"'
        self.agent(f'1\n[::1]:6365\n{secret}\n')
        config = self.base / 'agent/config.json'
        self.assertEqual(config.stat().st_mode & 0o777, 0o600)
        self.assertTrue(json.loads(config.read_text()) == {'addr': '[::1]:6365', 'secret': secret})
        self.assertTrue((self.base / 'enabled').exists())

    def test_agent_falls_back_to_domestic_release_mirror(self):
        self.set_state(agent_failed_hosts=['github.com'])
        self.agent('1\n[::1]:6365\nfixture-agent-secret-123\n')
        sources = [event.split(':', 1)[1] for event in self.events()
                   if event.startswith('agent-source:')]
        self.assertEqual(sources, ['github.com', 'cdn.jsdelivr.net'])
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'new binary')

    def test_agent_can_prefer_domestic_release_mirrors(self):
        self.agent('1\n[::1]:6365\nfixture-agent-secret-123\n', FLUX_AGENT_DOWNLOAD='mirror')
        sources = [event.split(':', 1)[1] for event in self.events()
                   if event.startswith('agent-source:')]
        self.assertEqual(sources, ['cdn.jsdelivr.net'])
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'new binary')

    def test_agent_cdn_failure_falls_back_to_release_proxies(self):
        self.set_state(agent_failed_hosts=['cdn.jsdelivr.net', 'fastly.jsdelivr.net', 'ghproxy.net'])
        self.agent('1\n[::1]:6365\nfixture-agent-secret-123\n', FLUX_AGENT_DOWNLOAD='mirror')
        sources = [event.split(':', 1)[1] for event in self.events()
                   if event.startswith('agent-source:')]
        self.assertEqual(sources, ['cdn.jsdelivr.net', 'fastly.jsdelivr.net', 'ghproxy.net', 'ghfast.top'])

    def test_agent_rejects_truncated_cdn_gzip_and_tries_the_next_source(self):
        self.set_state(agent_invalid_gzip_hosts=['cdn.jsdelivr.net'])
        self.agent('1\n[::1]:6365\nfixture-agent-secret-123\n', FLUX_AGENT_DOWNLOAD='mirror')
        sources = [event.split(':', 1)[1] for event in self.events()
                   if event.startswith('agent-source:')]
        self.assertEqual(sources, ['cdn.jsdelivr.net', 'fastly.jsdelivr.net'])
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'new binary')

    def test_agent_valid_gzip_with_wrong_binary_digest_is_rejected(self):
        self.set_state(agent_bad_digest_hosts=['cdn.jsdelivr.net'])
        self.agent('1\n[::1]:6365\nfixture-agent-secret-123\n', FLUX_AGENT_DOWNLOAD='mirror')
        sources = [event.split(':', 1)[1] for event in self.events()
                   if event.startswith('agent-source:')]
        self.assertEqual(sources, ['cdn.jsdelivr.net', 'fastly.jsdelivr.net'])
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'new binary')

    def test_agent_custom_release_base_does_not_use_public_cdn(self):
        self.agent('1\n[::1]:6365\nfixture-agent-secret-123\n',
                   FLUX_AGENT_RELEASE_BASE='https://downloads.example.test')
        sources = [event.split(':', 1)[1] for event in self.events()
                   if event.startswith('agent-source:')]
        self.assertEqual(sources, ['downloads.example.test'])

    def test_agent_skips_release_mirror_digest_mismatch(self):
        self.set_state(agent_bad_digest_hosts=['github.com'])
        self.agent('1\n[::1]:6365\nfixture-agent-secret-123\n')
        sources = [event.split(':', 1)[1] for event in self.events()
                   if event.startswith('agent-source:')]
        self.assertEqual(sources, ['github.com', 'cdn.jsdelivr.net'])
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'new binary')

    def test_agent_uses_registered_local_panel_when_configured_address_is_unreachable(self):
        self.set_state(unreachable_panel=True)
        self.agent('1\nexample.test:6365\nfixture-agent-secret-123\n')
        config = json.loads((self.base / 'agent/config.json').read_text())
        self.assertEqual(config['addr'], '127.0.0.1:16365')
        self.assertEqual(self.events().count('local-panel:authenticate'), 1)

    def test_agent_rejects_unreachable_panel_without_altering_running_agent(self):
        self.legacy_agent(unreachable_panel=True, reject_panel_secret=True)
        result = self.agent('1\nexample.test:6365\nfixture-agent-secret-123\n', ok=False)
        self.assertIn('面板不可达', result.stderr)
        self.assertEqual((self.base / 'agent/config.json').read_text(), '{"config":true}')
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'old binary')
        self.assertTrue((self.base / 'active').exists())

    def test_agent_rejects_invalid_secret_without_altering_running_agent(self):
        self.legacy_agent(reject_panel_secret=True)
        result = self.agent('1\nexample.test:6366\nfixture-agent-secret-123\n', ok=False)
        self.assertIn('节点认证失败', result.stderr)
        self.assertEqual(self.events(), ['panel:authenticate'])
        self.assertEqual((self.base / 'agent/config.json').read_text(), '{"config":true}')
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'old binary')
        self.assertTrue((self.base / 'active').exists())

    def test_agent_update_retains_configuration(self):
        self.legacy_agent()
        self.agent('2\n')
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'new binary')
        self.assertEqual((self.base / 'agent/config.json').read_text(), '{"config":true}')
        self.assertEqual((self.base / 'agent/gost.json').read_text(), '{"historical":true}')

    def test_agent_bad_digest_keeps_service(self):
        self.legacy_agent(bad_digest=True)
        self.agent('2\n', ok=False)
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'old binary')
        self.assertNotIn('systemctl:stop', self.events())

    def test_agent_health_failure_restores_service(self):
        self.legacy_agent(agent_health_fails=True)
        self.agent('2\n', ok=False)
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'old binary')
        self.assertEqual((self.base / 'agent/config.json').read_text(), '{"config":true}')
        self.assertTrue((self.base / 'active').exists())
        self.assertFalse((self.base / 'unit/flux_agent.service.d/99-flux-agent-memory.conf').exists())
        self.assertEqual(self.events().count('systemctl:start'), 2)

    def test_openrc_install_and_update_keep_node_state(self):
        self.agent_openrc('1\n[::1]:6365\nfixture-agent-secret-123\n')
        service = self.base / 'unit/flux_agent'
        config = self.base / 'agent/config.json'
        gost = self.base / 'agent/gost.json'
        device = self.base / 'agent/device.id'
        conf = self.base / 'conf.d/flux_agent'
        self.assertEqual(service.stat().st_mode & 0o777, 0o755)
        self.assertIn('command="' + str(self.base / 'agent/flux_agent') + '"', service.read_text())
        self.assertIn('supervisor=supervise-daemon', service.read_text())
        self.assertEqual(conf.stat().st_mode & 0o777, 0o644)
        self.assertIn('FLUX_AGENT_MEMLIMIT="512MiB"', conf.read_text())
        self.assertTrue((self.base / 'enabled').exists())
        self.assertTrue((self.base / 'active').exists())

        device.write_text('fixture-device-id')
        gost.write_text('{"historical":true}')
        original_config = config.read_text()
        self.agent_openrc('2\n')
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'new binary')
        self.assertEqual(config.read_text(), original_config)
        self.assertEqual(gost.read_text(), '{"historical":true}')
        self.assertEqual(device.read_text(), 'fixture-device-id')
        self.assertTrue((self.base / 'enabled').exists())
        self.assertTrue((self.base / 'active').exists())
        self.assertEqual(self.events().count('openrc:add'), 1)
        self.assertGreaterEqual(self.events().count('openrc:start'), 2)
        self.assertFalse(any(event.startswith('systemctl:') for event in self.events()))

    def test_openrc_health_failure_restores_running_node_and_conf(self):
        self.legacy_openrc_agent(agent_health_fails=True)
        original_conf = (self.base / 'conf.d/flux_agent').read_text()
        self.agent_openrc('2\n', ok=False)
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'old binary')
        self.assertEqual((self.base / 'agent/config.json').read_text(), '{"config":true}')
        self.assertEqual((self.base / 'agent/gost.json').read_text(), '{"historical":true}')
        self.assertEqual((self.base / 'agent/device.id').read_text(), 'fixture-device-id')
        self.assertEqual((self.base / 'unit/flux_agent').read_text(),
                         '#!/sbin/openrc-run\ncommand=/unused/flux_agent\n')
        self.assertEqual((self.base / 'conf.d/flux_agent').read_text(), original_conf)
        self.assertTrue((self.base / 'active').exists())
        self.assertTrue((self.base / 'enabled').exists())
        self.assertGreaterEqual(self.events().count('openrc:start'), 2)

    def test_openrc_bad_digest_keeps_running_service(self):
        self.legacy_openrc_agent(bad_digest=True)
        self.agent_openrc('2\n', ok=False)
        self.assertEqual((self.base / 'agent/flux_agent').read_text(), 'old binary')
        self.assertEqual((self.base / 'agent/config.json').read_text(), '{"config":true}')
        self.assertTrue((self.base / 'active').exists())
        self.assertNotIn('openrc:stop', self.events())

    def test_openrc_uninstall_removes_service_and_runlevel(self):
        self.legacy_openrc_agent()
        self.agent_openrc('3\ny\n')
        self.assertFalse((self.base / 'unit/flux_agent').exists())
        self.assertFalse((self.base / 'conf.d/flux_agent').exists())
        self.assertFalse((self.base / 'agent').exists())
        self.assertFalse((self.base / 'enabled').exists())
        self.assertFalse((self.base / 'active').exists())
        self.assertIn('openrc:del', self.events())
        self.assertIn('openrc:stop', self.events())


if __name__ == '__main__':
    if not DOCKER:
        raise SystemExit('Docker CLI with Compose is required for config validation')
    unittest.main(verbosity=2)
