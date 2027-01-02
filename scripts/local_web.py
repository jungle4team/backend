"""Launch the regular Spring Boot JAR with a separate local web environment."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import tempfile

ROOT = Path(__file__).resolve().parents[1]
REQUIRED = {
    'DB_URL', 'DB_USER', 'DB_PASSWORD', 'KIS_KEYS_FILE', 'GOOGLE_CLIENT_ID',
    'GOOGLE_CLIENT_SECRET', 'MARKET_SERVER_APP_KEY', 'MARKET_SERVER_APP_SECRET',
    'MARKET_COLLECTOR_KEY_SHA256', 'ORDERS_LIVE_ENABLED', 'KIS_REST_CALLS_PER_SECOND',
}
OPTIONAL = {'SERVER_PORT', 'WEB_PORT', 'AI_PORT', 'JAVA_HOME'}


def require_posix():
    if os.name != 'posix':
        raise ValueError('POSIX file permissions required. Use Linux, macOS or a WSL Linux filesystem.')


def read_config(path):
    require_posix()
    if path.is_symlink() or not path.is_file() or path.stat().st_mode & 0o077:
        raise ValueError('Use an owner-only configuration file (chmod 600)')
    values = {}
    for line in path.read_text().splitlines():
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        key, sep, value = line.partition('=')
        if not sep or key not in REQUIRED | OPTIONAL or key in values:
            raise ValueError('Unexpected or duplicate setting')
        values[key] = value.strip()
    missing = {key for key in REQUIRED | values.keys() if not values.get(key)}
    if missing:
        raise ValueError('Missing settings: ' + ', '.join(sorted(missing)))
    return values


def localhost_port(value):
    if not re.fullmatch('[1-9][0-9]{3,4}', value) or not 1024 <= int(value) <= 65535:
        raise ValueError('Invalid local port')
    return value


def environment(cfg):
    require_posix()
    port = localhost_port(cfg.get('SERVER_PORT', '8081'))
    web = localhost_port(cfg.get('WEB_PORT', '5174'))
    ai = localhost_port(cfg.get('AI_PORT', '8000'))
    if len({port, web, ai}) != 3:
        raise ValueError('Separate ports required')
    db = re.fullmatch(r'jdbc:postgresql://127[.]0[.]0[.]1:([0-9]+)/stock_web[a-z0-9_]*', cfg['DB_URL'])
    if not db or localhost_port(db[1]) in {port, web, ai}:
        raise ValueError('Use a separate loopback stock_web database')
    vault = Path(cfg['KIS_KEYS_FILE'])
    if not vault.is_absolute() or vault.is_symlink() or not vault.is_file() or vault.stat().st_mode & 0o077:
        raise ValueError('Use an absolute, private KIS vault path')
    blocked = cfg['MARKET_COLLECTOR_KEY_SHA256']
    if not re.fullmatch('[0-9a-f]{64}', blocked) or hashlib.sha256(cfg['MARKET_SERVER_APP_KEY'].encode()).hexdigest() == blocked:
        raise ValueError('Collector and web quote grants must be separate')
    if cfg['ORDERS_LIVE_ENABLED'] not in {'true', 'false'}:
        raise ValueError('Set ORDERS_LIVE_ENABLED explicitly')
    if not re.fullmatch('[1-9][0-9]{0,4}', cfg['KIS_REST_CALLS_PER_SECOND']):
        raise ValueError('Invalid REST request budget')
    if cfg['ORDERS_LIVE_ENABLED'] == 'true' and int(cfg['KIS_REST_CALLS_PER_SECOND']) < 3:
        raise ValueError('Insufficient REST budget for the common live order checks')
    base = {k: os.environ[k] for k in ('HOME', 'PATH', 'TMPDIR', 'LANG') if k in os.environ}
    backend = {**base, **{k: cfg[k] for k in REQUIRED},
               'SERVER_PORT': port, 'SERVER_ADDRESS': '127.0.0.1',
               'SPRING_PROFILES_ACTIVE': 'local,google', 'SPRING_CONFIG_LOCATION': 'classpath:/',
               'GOOGLE_REDIRECT_URI': f'http://127.0.0.1:{web}/login/oauth2/code/google',
               'SERVER_SERVLET_SESSION_COOKIE_NAME': 'JAYWEB' + web,
               'MARKET_SERVER_SHARING_ENABLED': 'true', 'MARKET_WEBSOCKET_ENABLED': 'true',
               'MARKET_EXECUTIONS_ENABLED': 'true'}
    frontend = {**base, 'JAY_BACKEND': f'http://127.0.0.1:{port}', 'JAY_AI': f'http://127.0.0.1:{ai}'}
    return backend, frontend, web


def common_jar():
    jars = [p for p in (ROOT / 'build/libs').glob('*.jar') if not p.name.endswith('-plain.jar')]
    if len(jars) != 1:
        raise ValueError('Build one common bootJar first')
    return jars[0]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('service', choices=('frontend', 'backend', 'check'))
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--frontend', type=Path)
    args = parser.parse_args()
    require_posix()
    os.umask(0o077)
    cfg = read_config(args.config)
    backend, frontend, port = environment(cfg)
    if args.service == 'frontend':
        if not args.frontend:
            raise ValueError('Specify frontend directory')
        os.chdir(args.frontend)
        os.execvpe('node', ['node', 'node_modules/vite/bin/vite.js', '--host', '127.0.0.1',
                            '--strictPort', '--port', port], frontend)
    jar = common_jar()
    home = cfg.get('JAVA_HOME') or os.environ.get('JAVA_HOME')
    java = str(Path(home)/'bin/java') if home else shutil.which('java')
    if not java or not os.access(java, os.X_OK):
        raise ValueError('Java 21 is required')
    if args.service == 'check':
        print('Local web configuration valid. No server or broker connection started.')
        return
    # application-local imports a relative .env. An empty working directory prevents cross-project reads.
    import signal
    import subprocess
    with tempfile.TemporaryDirectory(prefix='stock-web-') as cwd:
        with subprocess.Popen([java, '-jar', str(jar)], cwd=cwd, env=backend) as child:
            signal.signal(signal.SIGTERM, lambda *_: child.terminate())
            try:
                raise SystemExit(child.wait())
            except KeyboardInterrupt:
                child.terminate()
                try:
                    child.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait()


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError) as e:
        raise SystemExit(str(e))
