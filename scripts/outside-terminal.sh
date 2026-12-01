#!/usr/bin/env bash
#
# outside-terminal.sh —— 在 macOS 沙箱外，通过真正的 Terminal.app 执行命令
#
# 为什么需要它：
#   Trae 的命令运行在 App 沙箱内，沙箱会重定向 macOS 钥匙串（Keychain）。
#   PICO CLI（pico-auth-cli-* / pico-release-cli-*）的登录态保存在「真实」钥匙串里，
#   沙箱内读取拿到的是隔离视图，于是 status 报 not_logged_in —— 哪怕你早就登录成功。
#   本脚本用 osascript 让系统自带的 Terminal.app（沙箱外进程）代为执行命令，
#   再把 stdout / stderr / 退出码经临时文件读回，从而绕过钥匙串重定向。
#
# 用法：
#   bash scripts/outside-terminal.sh <命令> [参数...]
# 例（本项目走 US 美区，统一用 -us 后缀）：
#   bash scripts/outside-terminal.sh /opt/homebrew/bin/pico-auth-cli-us --json status
#   bash scripts/outside-terminal.sh /opt/homebrew/bin/pico-release-cli-us --json state
#
# 区域无关：本包装器只负责在沙箱外执行，不绑定任何区域。切区只需更换命令后缀
#   （-us 美区 / -row 新加坡区），并保证同一条发布链路里 auth 与 release 后缀一致。
#
# 首次运行：macOS 可能弹出「Trae CN 想要控制 Terminal」授权框，点「好/允许」即可（一次性，
#   之后同一签名的调用通常不再提示）。
#
# 可选环境变量：
#   OUTSIDE_RUN_TIMEOUT=<秒>  等待 Terminal 完成的秒数（默认 600；超时不会杀掉命令，仅停止等待）
#   OUTSIDE_RUN_KEEP=1        保留临时目录便于排查（默认读完即清理）
#   OUTSIDE_RUN_DRYRUN=1      只打印将要执行的 payload / osascript，不真正拉起 Terminal
set -euo pipefail

if [ "$#" -eq 0 ]; then
  echo "用法: bash $0 <命令> [参数...]" >&2
  exit 2
fi

# 固定 homebrew 与系统路径在前：外部 Terminal 是全新 shell，需保证能找到 node 与全局 CLI。
export PATH="/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin:${PATH:-}"

WORK_DIR="$(pwd)"
RUN_DIR="/tmp/trae-osx-run.$$.$RANDOM"
PAYLOAD="$RUN_DIR/payload.sh"
OUT="$RUN_DIR/out.log"
ERR="$RUN_DIR/err.log"
EXITF="$RUN_DIR/exit.code"
DONE="$RUN_DIR/DONE"
TIMEOUT="${OUTSIDE_RUN_TIMEOUT:-600}"

mkdir -p "$RUN_DIR"

# 生成载荷脚本。用 printf %q 对整条命令逐个参数做 shell 安全转义，
# 这样 JSON、引号、空格、中文等都不会在二次解析时被破坏。
{
  printf '#!/usr/bin/env bash\n'
  printf 'export PATH=%q\n' "$PATH"
  printf 'cd %q\n' "$WORK_DIR"
  printf '{\n  '
  for arg in "$@"; do printf '%q ' "$arg"; done
  printf '\n} >%q 2>%q\n' "$OUT" "$ERR"
  printf 'echo $? > %q\n' "$EXITF"
  printf 'touch %q\n' "$DONE"
} > "$PAYLOAD"
chmod +x "$PAYLOAD"

if [ "${OUTSIDE_RUN_DRYRUN:-0}" = "1" ]; then
  echo "== DRYRUN 工作目录 ==="; echo "$WORK_DIR"
  echo "== DRYRUN payload（${PAYLOAD}）=="; cat "$PAYLOAD"
  echo "== DRYRUN 拟用 osascript（heredoc 形式）=="
  printf 'tell application "Terminal"\n  activate\n  do script "bash %q"\nend tell\n' "$PAYLOAD"
  echo "== DRYRUN 临时目录保留于: ${RUN_DIR} =="
  exit 0
fi

# 拉起沙箱外的 Terminal.app 执行载荷。do script 是异步的：启动后立即返回，不等待命令结束，
# 因此下面靠 DONE 标记轮询真实完成状态。
if ! osascript <<APPLESCRIPT
tell application "Terminal"
    activate
    do script "bash '$PAYLOAD'"
end tell
APPLESCRIPT
then
  echo "❌ 拉起 Terminal.app 失败（可能拒绝了自动化授权，或系统未允许控制 Terminal）。" >&2
  echo "   临时目录保留于: $RUN_DIR，可手动排查。" >&2
  exit 1
fi

# 轮询完成标记。超时只代表「不再等」，Terminal 里的命令仍会继续跑完并写出结果文件。
elapsed=0
while [ ! -f "$DONE" ]; do
  if [ "$elapsed" -ge "$TIMEOUT" ]; then
    echo "⚠️ 等待超时（${TIMEOUT}s）。Terminal 内命令仍在运行，未被终止。" >&2
    echo "   结果目录: $RUN_DIR（出现 DONE 后可手动读回 out.log / err.log / exit.code）" >&2
    exit 124
  fi
  sleep 1
  elapsed=$((elapsed + 1))
done

# 回灌输出与退出码，让本脚本的行为与「直接在本地跑命令」尽量一致。
[ -f "$OUT" ] && cat "$OUT"
[ -f "$ERR" ] && cat "$ERR" >&2
code=0
[ -f "$EXITF" ] && code="$(cat "$EXITF")"

if [ "${OUTSIDE_RUN_KEEP:-0}" != "1" ]; then
  rm -rf "$RUN_DIR"
fi
exit "$code"
