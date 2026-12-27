"""Disposable lab. Chrome checks the actual page, including reviewer action bindings."""
import os
from pathlib import Path
import subprocess
from production_check import model, app, candidate

ref = model("ok")
key = app("ui-roll",ref,None)
candidate(key,ref)
subprocess.run(["node",str(Path(__file__).with_suffix(".cjs"))],
               env=dict(os.environ,CW14_APP=key),check=True)
