"""Mac workspace only. Run a closed capture against the built JAR and a fresh backend-verify database."""
import argparse
import base64
import http.client
import importlib.util
import json
import os
from pathlib import Path
import secrets
import socket
import ssl
import subprocess as sp
import sys
import time
import websockets
from websockets.sync.client import connect
from websockets.exceptions import InvalidStatus
from relay import Capture, PATH, require

HERE = Path(__file__).resolve().parent
TREE = HERE.parents[1]


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def get(p, path, tls=None):
    conn = (http.client.HTTPSConnection("127.0.0.1", p, context=tls, timeout=3) if tls else
            http.client.HTTPConnection("127.0.0.1",p,timeout=3))
    try:
        conn.request("GET", path)
        return conn.getresponse().status
    finally:
        conn.close()


def run(args, env):
    root = Path(env["TMPDIR"])
    require(root.name.startswith("stockverify-") and env["DB_URL"].startswith("jdbc:postgresql://127.0.0.1:"),
            "expected isolated database")
    java = Path(sp.check_output(["/usr/libexec/java_home", "-v", "21"],text=True).strip())/"bin"
    jar, = [p for p in (TREE/"build/libs").glob("backend-*.jar") if not p.name.endswith("-plain.jar")]
    cert, ca, keys = root/"private.p12", root/"ca.pem", root/"keys"
    pw = secrets.token_urlsafe(32)
    for cmd in (["-genkeypair","-keyalg","EC","-dname","CN=localhost","-ext","SAN=ip:127.0.0.1","-validity","1"],
                ["-exportcert","-rfc","-file",ca]):
        sp.run([java/"keytool",*cmd,"-alias","test","-storetype","PKCS12","-keystore",cert,"-storepass:env","PASS"],
               cwd=root,env=dict(env,PASS=pw),check=True,timeout=25)
    def rand():
        return base64.b64encode(secrets.token_bytes(32)).decode()
    keys.write_text(f"activeVersion=1\nfingerprint={rand()}\naes.1={rand()}\n")
    keys.chmod(0o600)
    ctx = ssl.create_default_context(cafile=str(ca))
    shared = dict(MARKET_COMPARE_TOKEN=secrets.token_urlsafe(36), MARKET_COMPARE_SECRET=secrets.token_urlsafe(36),
                  MARKET_COMPARE_ID="sample")
    for name in ["first","restart"]:
        p, tls = port(), port()
        uri = f"wss://127.0.0.1:{tls}{PATH}"
        backend = dict(env, **shared, SPRING_PROFILES_ACTIVE="prod,google",SERVER_ADDRESS="127.0.0.1",
                       SERVER_PORT=str(p), MARKET_COMPARE_PORT=str(tls), MARKET_COMPARE_ENABLED="true",
                       MARKET_COMPARE_KEYSTORE=str(cert), MARKET_COMPARE_PASSWORD=pw, KIS_KEYS_FILE=str(keys),
                       GOOGLE_CLIENT_ID="fixture",GOOGLE_CLIENT_SECRET="fixture",
                       GOOGLE_REDIRECT_URI="https://example.test/login/oauth2/code/google",
                       ORDERS_LIVE_ENABLED="false", MARKET_PROVIDER="kiwoom", MARKET_SERVER_SHARING_ENABLED="true",
                       MARKET_COLLECTOR_ENABLED="false",MARKET_EXECUTIONS_ENABLED="false",
                       TRADE_HISTORY_ENABLED="false",
                       ASSET_SNAPSHOT_ENABLED="false", LOSS_LIMIT_OBSERVATION_ENABLED="false",
                       JAVA_TOOL_OPTIONS="-Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=1 -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=1")
        logfile = root/(name+".log")
        with logfile.open("w") as log:
            process = sp.Popen([java/"java","-Xmx512m","-jar",jar], cwd=root,env=backend,stdout=log,stderr=sp.STDOUT)
            try:
                for _ in range(200):
                    if process.poll() is not None:
                        print([s[:160] for s in logfile.read_text().splitlines() if "Caused by:" in s][-4:])
                        raise RuntimeError("backend startup failed")
                    try:
                        if get(p,"/api/health/ready")==200:
                            break
                    except OSError:
                        pass
                    time.sleep(.3)
                else:
                    raise RuntimeError("backend not ready")
                require(get(p,PATH)==404 and get(tls,"/api/health/live",ctx)==404 and
                        get(tls,"/internal/kiwoom/v1",ctx)==404, "listener isolation")
                bad = {"X-Collector-Id":"sample", "Authorization":"Bearer "+shared["MARKET_COMPARE_TOKEN"],
                       "X-Live-Feed-Token":"wrong"}
                try:
                    with connect(uri,ssl=ctx,proxy=None,additional_headers=bad,open_timeout=5):
                        raise RuntimeError("invalid client accepted")
                except InvalidStatus as err:
                    require(err.response.status_code == 403, "expected auth failure")
                relay = dict(**shared, PATH=env["PATH"], HOME=str(root),TMPDIR=str(root),
                             PYTHONPATH=str(Path(websockets.__file__).parent.parent),
                             MARKET_COMPARE_WSS=uri, MARKET_COMPARE_CA=str(ca))
                out = args.output/name
                proc = sp.run([sys.executable,"-Bu",HERE/"relay.py",args.folder,"--send","--output",out],
                              cwd=root,env=relay)
                require(proc.returncode in (0,2), "relay failed")
                data = json.loads((out/"summary.json").read_text())
                require(data["database"]=="MATCH","server totals differ")
                print(name,"private port isolation, auth, summary OK",flush=True)
            finally:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=50)
                    except sp.TimeoutExpired:
                        process.kill()
                        process.wait()
                        raise
    first, restart = [json.loads((args.output/run/"summary.json").read_bytes()) for run in ("first","restart")]
    require(first == restart, "restart changed summary")
    print("Restart identical. Market comparison:",data["result"])
    return 0 if data["result"]=="MATCH" else 2


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("folder",type=Path)
    parser.add_argument("--output",type=Path,required=True)
    args=parser.parse_args()
    args.folder=args.folder.resolve()
    args.output=args.output.resolve()
    require(args.output.is_relative_to(TREE/"build") and not args.output.exists()
            and args.folder not in args.output.parents, "use a new report directory inside this worktree's build/")
    require((Capture(args.folder).folder/"finish.txt").exists(),"closed recording required")
    spec=importlib.util.spec_from_file_location("backend_verify", Path.home()/".agents/skills/backend-verify/verify.py")
    verify=importlib.util.module_from_spec(spec)
    spec.loader.exec_module(verify)
    verify.check_scope(TREE)
    with verify.isolated() as env:
        code=run(args,env)
    raise SystemExit(code)
