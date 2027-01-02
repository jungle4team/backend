import hashlib
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import local_web


class PlatformTest(unittest.TestCase):
    def test_windows_requires_posix_before_opening_secrets(self):
        with patch.object(local_web.os, 'name', 'nt'):
            with self.assertRaisesRegex(ValueError, 'WSL'):
                local_web.read_config(None)
            with self.assertRaisesRegex(ValueError, 'WSL'):
                local_web.environment({})


@unittest.skipUnless(os.name == 'posix', 'Launcher requires POSIX permissions')
class LaunchTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        vault = Path(tmp.name) / 'keys'
        vault.touch(mode=0o600)
        self.file = Path(tmp.name) / 'local.env'
        self.file.touch(mode=0o600)
        self.config = dict(DB_URL='jdbc:postgresql://127.0.0.1:5432/stock_web_fixture',
                           DB_USER='fixture', DB_PASSWORD='placeholder', KIS_KEYS_FILE=str(vault),
                           GOOGLE_CLIENT_ID='example', GOOGLE_CLIENT_SECRET='example',
                           MARKET_SERVER_APP_KEY='quotes', MARKET_SERVER_APP_SECRET='example',
                           MARKET_COLLECTOR_KEY_SHA256=hashlib.sha256(b'collector').hexdigest(),
                           ORDERS_LIVE_ENABLED='true', KIS_REST_CALLS_PER_SECOND='3')
        self.file.write_text(''.join(f'{k}={v}\n' for k, v in self.config.items()))

    def test_roles_are_separate_and_parent_secrets_not_inherited(self):
        with patch.dict(os.environ, {'KIS_APP_KEY': 'fixture', 'SPRING_APPLICATION_JSON': 'ignored',
                                     'JAVA_TOOL_OPTIONS': 'ignored'}):
            env, web, port = local_web.environment(local_web.read_config(self.file))
        self.assertEqual('local,google', env['SPRING_PROFILES_ACTIVE'])
        self.assertEqual('127.0.0.1', env['SERVER_ADDRESS'])
        self.assertEqual('http://127.0.0.1:'+port+'/login/oauth2/code/google', env['GOOGLE_REDIRECT_URI'])
        self.assertEqual('http://127.0.0.1:'+env['SERVER_PORT'], web['JAY_BACKEND'])
        self.assertFalse(set(web) & set(self.config))
        self.assertFalse({'KIS_APP_KEY','SPRING_APPLICATION_JSON','JAVA_TOOL_OPTIONS'} & set(env))

    def test_bad_inputs_stop_before_start(self):
        for key, value in [('MARKET_SERVER_APP_KEY', 'collector'), ('MARKET_COLLECTOR_KEY_SHA256', ''),
                           ('DB_URL','jdbc:postgresql://127.0.0.1:5432/stock'),
                           ('DB_URL','jdbc:postgresql://host:5432/stock_web'),
                           ('KIS_REST_CALLS_PER_SECOND','1'), ('WEB_PORT','8081')]:
            with self.subTest(key=key), self.assertRaises(ValueError):
                local_web.environment({**self.config, key: value})

    def test_no_environment_order_overrides(self):
        base = self.file.read_text()
        for name in ['SYMBOL', 'QUANTITY', 'ORDER_SIDE', 'ORDER_VENUE', 'SPRING_PROFILES_ACTIVE']:
            self.file.write_text(base+name+'=fixture\n')
            with self.assertRaises(ValueError):
                local_web.read_config(self.file)

    def test_jar_has_only_common_entry_point(self):
        from zipfile import ZipFile
        with ZipFile(local_web.common_jar()) as jar:
            self.assertIn(b'Start-Class: com.stock.api.BackendApplication', jar.read('META-INF/MANIFEST.MF'))
            self.assertIn('BOOT-INF/classes/com/stock/api/auth/LiveOrderController.class', jar.namelist())
            self.assertFalse(any('LocalLive' in f or 'VerifiedEntry' in f for f in jar.namelist()))


if __name__ == '__main__':
    unittest.main()
