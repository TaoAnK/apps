# 我的手機 App

網址（主要，Cloudflare）：https://taoank-apps.dan-tw.workers.dev/
備用（GitHub Pages）：https://taoank.github.io/apps/

push 到 `main` 後兩邊都會自動更新：Cloudflare 依 `wrangler.jsonc` 部署（約 1 分鐘，`.assetsignore`
列出不上傳的檔案）；GitHub Pages 有時會排隊很久，所以只當備用。

每個子資料夾是一個 App（例如 `stock/` → https://taoank-apps.dan-tw.workers.dev/stock/），
首頁 `index.html` 是自動產生的 App 清單。

## 發佈 / 更新一個 App

```
tools/publish.sh <app名稱> <HTML檔或資料夾> [--encrypt] [--title "名稱"] [--color "#1f3a5f"] [--icon 圖片.png]
```

會自動：放進子資料夾（需要時加密）→ 產生圖示與 manifest → 更新首頁清單 → commit 並 push。
約 1 分鐘後手機上就是新版本。`tools/publish.sh --help` 看完整說明。

- 不需要 Maven / Node，只要 Java 21+。
- 有私人資料的 App 一定要加 `--encrypt`：repo 是公開的，只有加密後才看不到內容。
- 加密只支援單一 HTML 檔（CSS / JS 請內嵌）。多檔 App 可以傳資料夾，但不會加密。
- 所有加密 App 共用一組密碼：`~/.config/mobile-apps/password`。
  salt 在 `~/.config/mobile-apps/salt`，不要刪，刪掉的話所有裝置都要重新輸入密碼。
- 要給別人看的 App 可以用專屬密碼：建立 `~/.config/mobile-apps/passwords/<app名稱>`（一行密碼，至少 12 字元），
  發佈時加 `--own-password`。知道這組密碼的人打不開其他用共用密碼的 App；「記住我」也分開存，互不影響。
- 下架 App：刪掉該資料夾後執行 `java tools/AppKit.java --root .` 重建首頁，再 commit / push。

## 手機上使用

Safari 打開 App 網址 →（加密的輸入一次密碼）→ 分享 → **加入主畫面**。

## 新 App 的注意事項

- GitHub Pages 只能放靜態網頁：可以用 JS 呼叫支援 CORS 的公開 API、把資料存在 localStorage，
  但不能有後端程式。
- 需要 Mac 端計算的資料（例如股票報表），由 Mac 排程產生 HTML 後呼叫 `publish.sh` 上傳。
- 所有 App 共用同一個網域，localStorage 也共用，key 名稱請加上 App 前綴避免互相覆蓋。
