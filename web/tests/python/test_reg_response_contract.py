"""Local PHP CLI tests of response filtering; no HTTP, TLS, Core or real credentials."""
import base64
import json
import os
from pathlib import Path
import shutil
import subprocess
import unittest

ROOT=Path(__file__).resolve().parents[3]
SOURCES=[ROOT/'web/reg-hosting/api-login-only.php', ROOT/'web/reg-hosting/api-private.php']
TOKEN=base64.urlsafe_b64encode(b'X'*32).decode().rstrip('=')
CSRF=base64.urlsafe_b64encode(b'Y'*32).decode().rstrip('=')
COOKIE='__Host-chrdk_session='+TOKEN+'; Path=/; Secure; HttpOnly; SameSite=Strict'
CLEARED='__Host-chrdk_session=; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=0'


class ResponseContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.php=os.environ.get('PHP_RESPONSE_TEST_PHP') or shutil.which('php')
        if not cls.php:
            if os.getenv('REQUIRE_PHP')=='1': raise RuntimeError('PHP CLI required')
            raise unittest.SkipTest('PHP CLI unavailable')

    def filter(self, source, route, status, response, cookies=()):
        text=source.read_text()
        # Use the actual PHP validation and response block, only replacing the
        # network inputs with synthetic values. This is not a bridge integration test.
        functions=text[text.index('function reject('):text.index('if (!PRIVATE_BRIDGE_ENABLED)')]
        tail=text[text.index('// Do not pass error details'):]
        encoded=base64.b64encode(response.encode()).decode()
        cookie_php='['+','.join("'"+cookie+"'" for cookie in cookies)+']'
        constant=next(line for line in text.splitlines() if line.startswith('const COOKIE_NAME = '))
        code=(constant+'\n'+functions+f"\n$route='route={route}'; $status={status}; $response=base64_decode('{encoded}'); "
              f"$data=json_decode($response,true); $cookies={cookie_php};\n"+tail)
        result=subprocess.run([self.php,'-r',code],capture_output=True,text=True,timeout=15)
        self.assertEqual(result.returncode,0,result.stderr)
        self.assertFalse(result.stderr,result.stderr)
        return result.stdout

    def test_errors_never_reflect_upstream_details_or_duplicate_keys(self):
        body='{"ok":false,"private":"FAKE-SECRET","private":"FAKE-SECRET-2"}'
        for source in SOURCES:
            for route,status in zip(('bind','login','session','logout','forum','feedback'),(400,403,429,503,403,403)):
                with self.subTest(source=source.name,route=route,status=status):
                    self.assertEqual('{"ok":false}',self.filter(source,route,status,body))
            self.assertEqual('{"ok":false}',self.filter(source,'login',403,body,[COOKIE]))

    def test_successful_identity_response_has_no_duplicate_keys(self):
        for source in SOURCES:
            with self.subTest(source=source.name,route='bind'):
                out=self.filter(source,'bind',200,'{"ok":true,"ok":true}')
                self.assertEqual('{"ok":true}',out)
            with self.subTest(source=source.name,route='login'):
                raw='{"ok":true,"ok":true,"csrf":"'+CSRF+'","csrf":"'+CSRF+'"}'
                out=self.filter(source,'login',200,raw,[COOKIE])
                self.assertEqual({'ok':True,'csrf':CSRF},json.loads(out))
                self.assertEqual(1,out.count('"ok"')); self.assertEqual(1,out.count('"csrf"'))
            with self.subTest(source=source.name,route='session'):
                raw='{"ok":true,"name":"Alice","name":"Alice","csrf":"'+CSRF+'"}'
                out=self.filter(source,'session',200,raw)
                self.assertEqual({'ok':True,'name':'Alice','csrf':CSRF},json.loads(out))
                self.assertEqual(1,out.count('"name"'))
            with self.subTest(source=source.name,route='logout'):
                out=self.filter(source,'logout',200,'{"ok":true,"ok":true}',[CLEARED])
                self.assertEqual('{"ok":true}',out)

    def test_success_rejects_unexpected_fields_or_cookie(self):
        for source in SOURCES:
            self.assertEqual('{"ok":false}',self.filter(source,'bind',200,
                '{"ok":true,"debug":"FAKE-SECRET"}'))
            self.assertEqual('{"ok":false}',self.filter(source,'bind',200,'{"ok":true}',[COOKIE]))
            self.assertEqual('{"ok":false}',self.filter(source,'login',200,
                '{"ok":true,"csrf":"'+CSRF+'","debug":"FAKE-SECRET"}',[COOKIE]))
            self.assertEqual('{"ok":false}',self.filter(source,'session',200,
                '{"ok":true,"name":"Alice","csrf":"'+CSRF+'"}',[COOKIE]))
            self.assertEqual('{"ok":false}',self.filter(source,'logout',200,'{"ok":true}',[COOKIE]))


if __name__=='__main__': unittest.main()
