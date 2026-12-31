"""Test-only unary provider. No document storage, models or network fetches."""

from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from pathlib import Path
from threading import Event
import sys

import grpc
from grpc_tools import protoc

# Generate from the same schema as the Java consumer. Never modify source files.
schema = Path("../../contracts/parser-api/src/main/proto").resolve()
build = Path("target/parser-python").resolve()
build.mkdir(parents=True, exist_ok=True)
if protoc.main(["protoc", f"-I{schema}", f"--python_out={build}",
                f"--grpc_python_out={build}", "document_parser.proto"]):
    raise RuntimeError("Parser IDL compilation failed")
sys.path.insert(0, str(build))

import document_parser_pb2 as pb
import document_parser_pb2_grpc as api

BODY_LIMIT = 1 << 20
OUTPUT_LIMIT = 64_000


class SyntheticParser(api.DocumentParserServicer):
    """Only UTF-8 plain text is supported by this protocol fixture."""

    def Parse(self, request, context):
        if request.policy_version != "plain-v1" or not request.job_id or len(request.job_id) > 64:
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "INVALID_POLICY_OR_JOB")
        if not 0 < len(request.body) <= BODY_LIMIT:
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "INVALID_SIZE")
        if request.media_type != "text/plain":
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "UNSUPPORTED_TYPE")
        if sha256(request.body).digest() != request.sha256:
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "DIGEST_MISMATCH")

        try:
            text = request.body.decode("utf-8", errors="strict")
        except UnicodeDecodeError:
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "INVALID_TEXT")
        if not text.strip() or "\x00" in text:
            context.abort(grpc.StatusCode.INVALID_ARGUMENT, "INVALID_TEXT")
        if len(text.strip().encode("utf-8")) > min(OUTPUT_LIMIT, request.max_output_bytes):
            context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "OUTPUT_LIMIT")

        if request.job_id == "slow-fixture":
            # Probe a lost deadline without loading a real model. Observe remote termination.
            done = Event()
            context.add_callback(done.set)
            if done.wait(12):
                print("CALL_TERMINATED", flush=True)
                return pb.ParseResult()
            context.abort(grpc.StatusCode.INTERNAL, "CLIENT_FAILED_TO_CANCEL")

        result = pb.ParseResult(job_id=request.job_id, sha256=request.sha256,
                                policy_version=request.policy_version, engine_version="fixture/1")
        for line in text.splitlines():
            if not line.strip():
                continue
            if len(result.blocks) >= 100:
                context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "BLOCK_LIMIT")
            result.blocks.add(ordinal=len(result.blocks) + 1, kind=pb.Block.PARAGRAPH,
                              text=line.strip())
        return result


def main():
    with ThreadPoolExecutor(max_workers=2) as pool:
        server = grpc.server(pool, options=[("grpc.max_receive_message_length", BODY_LIMIT + 4096)])
        api.add_DocumentParserServicer_to_server(SyntheticParser(), server)
        port = server.add_insecure_port("127.0.0.1:0")
        server.start()
        try:
            print(f"READY {port}", flush=True)
            sys.stdin.buffer.read(1)
        finally:
            server.stop(grace=1).wait()


if __name__ == "__main__":
    main()
