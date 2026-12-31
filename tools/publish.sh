#!/bin/bash
# =============================================================
# 發佈一個手機 App 到 https://taoank-apps.dan-tw.workers.dev/<app名稱>/
#（備用：https://taoank.github.io/apps/<app名稱>/）
#
# 用法：
#   tools/publish.sh <app名稱> <來源> [選項]
#
#   <app名稱>  小寫英文/數字/減號，也就是網址最後一段，例如 stock
#   <來源>     單一 HTML 檔，或含 index.html 的資料夾（多檔 App）
#
# 選項：
#   --encrypt          加密（只支援單一 HTML 檔），打開時要輸入密碼
#   --own-password     搭配 --encrypt：改用這個 App 專屬的密碼
#                      ~/.config/mobile-apps/passwords/<app名稱>（檔案不存在就中止）
#   --title "名稱"     主畫面上顯示的名稱（預設 = app名稱）
#   --color "#1f3a5f"  圖示底色與主題色
#   --icon 圖片.png    自訂圖示（建議正方形 512x512），不給就用「底色 + 標題第一個字」
#   --no-push          只更新本機，不 commit / push
#
# 例：
#   tools/publish.sh stock ~/Documents/BitBucket/stock-tracker/output/stock-report.html --encrypt --title 股票報表
#   tools/publish.sh todo ~/projects/todo-app --title 待辦
#
# 加密密碼：~/.config/mobile-apps/password（或環境變數 MOBILE_APPS_PASSWORD）
# 雲端（GitHub Actions）改用環境變數：MOBILE_APPS_PASSWORD、MOBILE_APPS_SALT、
#   MOBILE_APPS_PASSWORD_<APP>（專屬密碼，例如 stock-yvonne → MOBILE_APPS_PASSWORD_STOCK_YVONNE）
# =============================================================
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

usage() { sed -n '3,/^# =====/p' "$0" | sed '$d' | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }
[ $# -ge 1 ] && { [ "$1" = "-h" ] || [ "$1" = "--help" ]; } && usage 0
[ $# -lt 2 ] && usage 1

APP="$1"; SRC="$2"; shift 2
ARGS=(--root "$ROOT" --app "$APP" --src "$SRC")
PUSH=1
while [ $# -gt 0 ]; do
  case "$1" in
    --encrypt) ARGS+=(--encrypt); shift ;;
    --own-password) ARGS+=(--own-password); shift ;;
    --title|--color|--icon)
      [ $# -ge 2 ] || { echo "錯誤：$1 缺少值" >&2; exit 1; }
      ARGS+=("$1" "$2"); shift 2 ;;
    --no-push) PUSH=0; shift ;;
    *) echo "錯誤：不認得的選項 $1" >&2; usage 1 ;;
  esac
done

# launchd 等精簡環境下也找得到 Java 21+
if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 21+ 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)"
fi
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"

# 雲端排程也會推到這個 repo，先拉最新版本，避免 push 被拒絕
if [ "$PUSH" -eq 1 ]; then
  git -C "$ROOT" -c http.lowSpeedLimit=1 -c http.lowSpeedTime=30 pull -q --rebase --autostash origin main
fi

"$JAVA" "$ROOT/tools/AppKit.java" "${ARGS[@]}"

[ "$PUSH" -eq 1 ] || exit 0

cd "$ROOT"
git add -A
if git diff --cached --quiet; then
  echo "沒有變更，不需要上傳"
  exit 0
fi
git commit -q -m "publish $APP $(date '+%Y-%m-%d %H:%M')"
git -c http.lowSpeedLimit=1 -c http.lowSpeedTime=30 push -q origin main
echo "已上傳：https://taoank-apps.dan-tw.workers.dev/$APP/（Cloudflare 約 1 分鐘後更新）"
