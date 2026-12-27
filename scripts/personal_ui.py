"""Run Playwright as a subprocess so credentials stay out of arguments and files."""
import os
import subprocess
import sys
from pathlib import Path
from personal_check import prepare

agent, member, _ = prepare()
subprocess.run(["node", Path(__file__).with_suffix(".cjs"), *sys.argv[1:]], check=True,
               env=dict(os.environ, CW_PERSONAL_AGENT=agent, CW_PERSONAL_USER=member))
