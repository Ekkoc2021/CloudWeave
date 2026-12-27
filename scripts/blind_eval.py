"""Offline evaluation CLI. Keep the input, packets, votes and private manifest on this machine."""
import argparse
import os
from pathlib import Path
import sys

from blind.metrics import report
from blind.offline import generate
from blind.rounds import load, prepare, reconcile, resolve, write


def local_path(name):
    if name.startswith(("//","\\\\")) or "://" in name:
        raise argparse.ArgumentTypeError("只允许本机文件")
    path = Path(name)
    if os.name == "nt":
        # Reject UNC and mapped network drives, including resolved directory junctions.
        from ctypes import windll
        try:
            path = path.resolve()
        except (OSError, RuntimeError):
            raise argparse.ArgumentTypeError("无法解析本机路径") from None
        if path.drive.startswith("\\\\") or windll.kernel32.GetDriveTypeW(path.anchor) != 3:
            raise argparse.ArgumentTypeError("请使用本机固定磁盘")
    return path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="command",required=True)
    make = modes.add_parser("prepare")
    make.add_argument("source",type=local_path)
    make.add_argument("--local-terms", type=int, metavar="N", help="Use three offline lexical baselines on unranked material")
    make.add_argument("directory",type=local_path)
    merge = modes.add_parser("reconcile")
    merge.add_argument("directory",type=local_path)
    merge.add_argument("a",type=local_path)
    merge.add_argument("b",type=local_path)
    calculate = modes.add_parser("score")
    calculate.add_argument("directory",type=local_path)
    calculate.add_argument("output",type=local_path)
    calculate.add_argument("--arbitration",type=local_path)
    calculate.add_argument("--k",type=int,default=3)
    calculate.add_argument("--min-recall",type=float)
    calculate.add_argument("--max-false",type=float)
    calculate.add_argument("--min-each",type=int,default=1)
    args = parser.parse_args()
    if args.command=="prepare":
        source=load(args.source)
        if args.local_terms is not None:
            source=generate(source,args.local_terms)
        prepare(source,args.directory)
        print("已生成两份独立盲评包。private 目录只供评测负责人使用。")
    elif args.command=="reconcile":
        stats=reconcile(args.directory,load(args.a),load(args.b))
        print("已核对",stats["pairs"],"条评分，需独立裁决",stats["disagreements"],"条。")
    else:
        votes=load(args.arbitration) if args.arbitration is not None else None
        data=report(resolve(args.directory,votes),args.k,args.min_recall,args.max_false,args.min_each)
        write(args.output,data)
        print("已生成仅含汇总指标的本地报告，共",data["cases"],"题。")


if __name__=="__main__":
    try:
        main()
    except (OSError,ValueError,KeyError,TypeError,RecursionError):
        # Parser exceptions can contain customer input or paths.
        sys.exit("评测停止。请核对本机权限、文件格式、评审包归属、评分完整性和输出是否已存在。")
