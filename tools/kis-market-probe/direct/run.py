"""One-shot local runner. Only the Java process can read credentials and connect to KIS."""
from datetime import datetime, timedelta, timezone
from pathlib import Path
import fcntl
import json
import os
import subprocess
import tempfile
import time

BASE = Path(__file__).resolve().parents[1]
BUNDLE = BASE / ".direct"
KST = timezone(timedelta(hours=9))
JOBS = {"202612281600":"NXT", "202612290905":"KRX"}


def now():
    return datetime.now(KST)


def window(at):
    for stamp, venue in JOBS.items():
        start = datetime.strptime(stamp,"%Y%m%d%H%M").replace(tzinfo=KST)
        if start <= at < start+timedelta(minutes=5):
            return stamp, venue
    return None


def busy():
    check = subprocess.run(["/usr/sbin/lsof","-nP","-a","-u",str(os.getuid()),
                            "-iTCP:21000","-sTCP:ESTABLISHED","-t"],
                           stdout=subprocess.PIPE, stderr=subprocess.PIPE,timeout=8)
    if check.returncode not in (0,1) or (check.returncode == 1 and check.stderr):
        raise RuntimeError("socket check")
    return bool(check.stdout.strip())


def jvm(mode):
    java = Path((BUNDLE/"jdk").read_text().strip())/"bin/java"
    agent, = (BUNDLE/"lib").glob("mockito-core-*.jar")
    cmd = [str(java), "-Xmx192m", "-javaagent:"+str(agent),
           "-cp", str(BUNDLE)+":"+str(BUNDLE/"lib"/"*")]
    if mode == "test":
        return cmd + ["com.stock.api.kis.DirectSelfTest"]
    if mode not in JOBS.values():
        raise ValueError("venue")
    return cmd+["com.stock.api.kis.DirectFeed",mode]


def execute(mode, path):
    with path.open("x", encoding="utf-8") as out:
        return subprocess.run(jvm(mode), cwd=BASE, env={"LANG":"en_US.UTF-8","TMPDIR":tempfile.gettempdir()},
                              stdout=out, stderr=subprocess.DEVNULL, timeout=185).returncode


def report(venue, path, status):
    records = {}
    if path.exists():
        for line in path.read_text(encoding="utf-8").splitlines():
            try:
                row = json.loads(line)
                records[row["event"]] = row["data"]
            except (ValueError,KeyError,TypeError):
                continue
    result = records.get("result",{})
    success = status == 0 and result.get("passed") and result.get("venue")==venue
    verdict = "통과" if success else "판정 보류"
    if result.get("invalid"):
        verdict = "가격 평가 차단 실패"
    lines = [f"005930 {venue} Java 직접 연결 · {verdict}", f"실행 결과 {status}"]
    for stage,title in (("before","단절 직전 표본"),("after","재연결 표본")):
        r = records.get(stage)
        if r:
            s = r["sample"]
            lines.append(f"{title} · 체결 {s['ticks']}건 / 호가 {s['books']}건 / 가격 평가 {r['canEvaluate']}")
    if result:
        lines.append(f"연결 {result['connections']}회 / REST {result['snapshots']}회 / 단절 시 평가 차단 {result['blocked']}")
        lines.append(f"그 외 체결 공백 신호 {result['otherGaps']}회 / 마지막 표본 {result['latest']}")
    if "after" in records:
        lines.append(f"종료 요청부터 재개 확인까지 {records['after']['resumeMs']}ms")
        lines.append(f"단절 전 마지막 체결과 재개 후 첫 체결 사이의 누적량 차이 {records['after']['unobservedVolume']}주 (첫 체결량 제외)")
    if "failed" in records:
        lines.append(f"오류 단계 {records['failed']['stage']} / {records['failed']['type']}")
    lines.append("단절 전후 수신 재개를 검증한다. 단절 중 모든 틱의 복원 여부는 별도 검증 대상이다.")
    return "\n".join(lines)+"\n"


def main():
    os.umask(0o077)
    job = window(now())
    if not job:
        print("Outside scheduled KST window. No network activity.")
        return
    stamp,venue = job
    folder = BASE/"runs"/f"direct-{stamp}-{venue}"
    try:
        folder.mkdir(mode=0o700, parents=True)
    except FileExistsError:
        return
    events = folder/"events.jsonl"
    status = "중복 실행 방지"
    try:
        with (BASE/"runs"/".direct.lock").open("a") as guard:
            fcntl.flock(guard,fcntl.LOCK_EX|fcntl.LOCK_NB)
            for _ in range(12):
                if window(now()) != job:
                    status = "실행 시간 경과"
                    break
                if not busy():
                    status = execute(venue,events)
                    break
                status = "한투 시세 소켓 사용 중"
                time.sleep(5)
    except Exception as exc:
        status = type(exc).__name__
    text = report(venue,events,status)
    (folder/"report.txt").write_text(text,encoding="utf-8")
    print(text, folder, sep="\n")


if __name__ == "__main__":
    main()
