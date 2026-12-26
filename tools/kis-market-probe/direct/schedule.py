"""Create two exact-date launchers. Do not edit or reload the 08:20 agent."""
from pathlib import Path
import plistlib
from datetime import datetime,timedelta
import shlex
from run import JOBS

here = Path(__file__).resolve().parent
for stamp, venue in JOBS.items():
    at = datetime.strptime(stamp, "%Y%m%d%H%M")
    end = (at+timedelta(minutes=5)).strftime("%Y%m%d%H%M")
    label = f"local.kis-direct.{stamp}"
    script = f"""set -eu
stamp=$(TZ=Asia/Seoul /bin/date +%Y%m%d%H%M)
if (( stamp < {stamp} )); then exit 0; fi
if (( stamp < {end} )); then
  /usr/bin/open -g -a Terminal {shlex.quote(str(here/"quotes.command"))}
fi
agent="$HOME/Library/LaunchAgents/{label}.plist"
if [[ -f "$agent" ]] && [[ "$(/usr/bin/plutil -extract Label raw "$agent")" == "{label}" ]]; then
  /bin/unlink "$agent"
fi
/bin/launchctl bootout "gui/$(/usr/bin/id -u)/{label}"
"""
    log = str(Path.home()/"Library/Logs"/(label+".log"))
    job = dict(Label=label,ProgramArguments=["/bin/zsh","-fc",script],RunAtLoad=True,
               StandardErrorPath=log,StandardOutPath=log,Umask=0o077,
               StartCalendarInterval=dict(Month=at.month,Day=at.day,Hour=at.hour,Minute=at.minute))
    (here/(label+".plist")).write_bytes(plistlib.dumps(job))
