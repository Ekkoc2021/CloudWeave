"""Prepare an isolated pair of browser identities. Keep the short-lived test key off disk."""
from workflow_check import model, app, manager, TAG
import os
from pathlib import Path
import subprocess

ok = model("ok")
env = dict(os.environ, WF_LINE=app("uiline",ok,None), WF_DEVICE=app("uidevice",ok,None),
           WF_REVIEW=manager(), WF_TEST="ui-"+TAG)
subprocess.run(["node",str(Path(__file__).with_suffix(".cjs"))],env=env,check=True)
