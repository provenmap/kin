#!/bin/sh
# Regenerates kin_robot/_proto from the repository's robot_link.proto.
# The proto file is not copied: it is read from kin/robot-gateway.
# Needs grpcio-tools, which is in the dev dependency group: run `uv sync` first.
set -eu

here="$(cd "$(dirname "$0")/.." && pwd)"
repo="$(cd "$here/../.." && pwd)"
proto_root="$repo/kin/robot-gateway/src/main/proto"
proto="kin/robot/v1/robot_link.proto"
out="$here/kin_robot/_proto"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

cd "$here"
uv run python -m grpc_tools.protoc -I "$proto_root" \
    --python_out="$tmp" --pyi_out="$tmp" --grpc_python_out="$tmp" "$proto"

mkdir -p "$out"
cp "$tmp/kin/robot/v1/robot_link_pb2.py" "$tmp/kin/robot/v1/robot_link_pb2.pyi" "$out/"
# The generated gRPC module imports the messages by the proto's package path. Point it at this package.
sed 's/^from kin\.robot\.v1 import robot_link_pb2/from . import robot_link_pb2/' \
    "$tmp/kin/robot/v1/robot_link_pb2_grpc.py" > "$out/robot_link_pb2_grpc.py"
[ -f "$out/__init__.py" ] || printf '"""Generated from robot_link.proto by scripts/gen_proto.sh. Do not edit."""\n' > "$out/__init__.py"
echo "wrote $out"
