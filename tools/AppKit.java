import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 手機 App 集合的共用工具（單一檔案，用 {@code java AppKit.java ...} 直接執行，不需要 Maven）。
 *
 * <p>由 tools/publish.sh 呼叫：把一個 App 放進 repo 的子資料夾，視需要加密，
 * 產生圖示、manifest、app.json，最後重建首頁的 App 清單。</p>
 *
 * <p>加密：AES-256-GCM，金鑰由密碼經 PBKDF2-SHA256（600,000 次）推導。密碼放在
 * {@code ~/.config/mobile-apps/password}（或環境變數 MOBILE_APPS_PASSWORD），
 * salt 固定存在 {@code ~/.config/mobile-apps/salt}（或環境變數 MOBILE_APPS_SALT），所有 App 共用，
 * 瀏覽器「記住我」才能沿用。App 專屬密碼放在 {@code ~/.config/mobile-apps/passwords/<app>}
 *（或環境變數 MOBILE_APPS_PASSWORD_<APP>，例如 stock-yvonne → MOBILE_APPS_PASSWORD_STOCK_YVONNE）。
 * 環境變數是給雲端（GitHub Actions）用的。</p>
 */
public class AppKit {

    private static final int PBKDF2_ITERATIONS = 600_000;
    private static final int MIN_PASSWORD_LENGTH = 12;
    private static final Path CONFIG_DIR = Paths.get(System.getProperty("user.home"), ".config", "mobile-apps");
    private static final Pattern APP_NAME = Pattern.compile("[a-z0-9][a-z0-9-]*");
    private static final Pattern COLOR = Pattern.compile("#[0-9a-fA-F]{6}");
    /** publish.sh 產生、不屬於 App 原始內容的檔案 */
    private static final List<String> GENERATED = List.of(
            "app.json", "manifest.webmanifest", "apple-touch-icon.png", "icon-192.png", "icon-512.png");

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        Map<String, String> opt = parseArgs(args);
        Path root = Paths.get(require(opt, "root")).toAbsolutePath().normalize();
        if (opt.containsKey("app")) {
            publishApp(root, opt);
        }
        writeLauncher(root);
        Files.writeString(root.resolve(".nojekyll"), "", StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 發佈單一 App

    private static void publishApp(Path root, Map<String, String> opt) throws Exception {
        String app = require(opt, "app");
        if (!APP_NAME.matcher(app).matches() || app.equals("tools")) {
            fail("App 名稱只能用小寫英文、數字、減號，且不能叫 tools：" + app);
        }
        Path src = Paths.get(require(opt, "src")).toAbsolutePath().normalize();
        boolean encrypt = opt.containsKey("encrypt");
        String title = opt.getOrDefault("title", app);
        String color = opt.getOrDefault("color", "#1f3a5f");
        if (!COLOR.matcher(color).matches()) {
            fail("顏色格式要像 #1f3a5f：" + color);
        }
        Path dest = root.resolve(app);
        Path customIcon = opt.containsKey("icon") ? Paths.get(opt.get("icon")) : null;
        Map<String, byte[]> keptIcons = customIcon == null ? reusableIcons(dest, title, color) : null;

        if (Files.isDirectory(src)) {
            if (encrypt) {
                fail("加密只支援單一 HTML 檔（請把 CSS/JS 內嵌在 HTML 裡）");
            }
            if (!Files.isRegularFile(src.resolve("index.html"))) {
                fail("資料夾裡要有 index.html：" + src);
            }
            deleteRecursively(dest);
            copyRecursively(src, dest);
        } else if (Files.isRegularFile(src)) {
            deleteRecursively(dest);
            Files.createDirectories(dest);
            String html = Files.readString(src, StandardCharsets.UTF_8);
            String out = encrypt ? lockedPage(html, app, opt.containsKey("own-password"), title, color)
                    : injectAppMeta(html, title, color);
            Files.writeString(dest.resolve("index.html"), out, StandardCharsets.UTF_8);
        } else {
            fail("找不到來源：" + src);
        }
        if (!encrypt && Files.isDirectory(src)) {
            Path index = dest.resolve("index.html");
            Files.writeString(index, injectAppMeta(Files.readString(index, StandardCharsets.UTF_8), title, color),
                    StandardCharsets.UTF_8);
        }

        if (keptIcons != null) {
            for (Map.Entry<String, byte[]> icon : keptIcons.entrySet()) {
                Files.write(dest.resolve(icon.getKey()), icon.getValue());
            }
        } else {
            writeIcons(dest, title, color, customIcon);
        }
        Files.writeString(dest.resolve("manifest.webmanifest"), manifest(title, color), StandardCharsets.UTF_8);
        Files.writeString(dest.resolve("app.json"),
                "{\"title\":" + json(title) + ",\"color\":" + json(color) + ",\"encrypted\":" + encrypt + "}\n",
                StandardCharsets.UTF_8);
        System.out.println("已發佈 App：" + app + (encrypt ? "（加密）" : ""));
    }

    // ------------------------------------------------------------------ 加密

    private static String lockedPage(String html, String app, boolean requireOwnPassword,
                                     String title, String color) throws Exception {
        Path appPasswordFile = CONFIG_DIR.resolve("passwords").resolve(app);
        String appPasswordEnv = "MOBILE_APPS_PASSWORD_" + app.toUpperCase().replace('-', '_');
        String envPassword = System.getenv(appPasswordEnv);
        boolean fromEnv = envPassword != null && !envPassword.isBlank();
        boolean ownPassword = fromEnv || Files.isRegularFile(appPasswordFile);
        if (requireOwnPassword && !ownPassword) {
            fail("指定了 --own-password，但找不到 " + appPasswordFile + " 或環境變數 " + appPasswordEnv
                    + "（請建立並只放一行密碼，至少 " + MIN_PASSWORD_LENGTH + " 個字元）");
        }
        char[] password = fromEnv ? checkLength(envPassword.strip())
                : ownPassword ? readPassword(appPasswordFile) : loadPassword();
        if (ownPassword) {
            System.out.println("使用這個 App 專屬的密碼：" + (fromEnv ? appPasswordEnv : appPasswordFile));
        }
        byte[] salt = loadOrCreateSalt();
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new PBEKeySpec(password, salt, PBKDF2_ITERATIONS, 256)).getEncoded();
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] data = cipher.doFinal(html.getBytes(StandardCharsets.UTF_8));

        Base64.Encoder b64 = Base64.getEncoder();
        return LOCK_TEMPLATE
                .replace("%TITLE%", escapeHtml(title))
                .replace("%APP_META%", appMeta(title, color))
                .replace("%COLOR%", color)
                .replace("%AUTO_RELOAD%", AUTO_RELOAD_JS)
                // 專屬密碼的 App 另存一把「記住我」的金鑰，才不會蓋掉共用密碼的那把
                .replace("%STORE_SUFFIX%", ownPassword ? ":" + app : "")
                .replace("%SALT%", b64.encodeToString(salt))
                .replace("%IV%", b64.encodeToString(iv))
                .replace("%ITER%", String.valueOf(PBKDF2_ITERATIONS))
                .replace("%DATA%", b64.encodeToString(data));
    }

    private static char[] loadPassword() throws IOException {
        String pw = System.getenv("MOBILE_APPS_PASSWORD");
        if (pw == null || pw.isBlank()) {
            Path file = CONFIG_DIR.resolve("password");
            if (!Files.isRegularFile(file)) {
                fail("沒有設定密碼：請建立 " + file + "（只放一行密碼）");
            }
            pw = Files.readString(file, StandardCharsets.UTF_8).strip();
        }
        return checkLength(pw);
    }

    private static char[] readPassword(Path file) throws IOException {
        return checkLength(Files.readString(file, StandardCharsets.UTF_8).strip());
    }

    private static char[] checkLength(String pw) {
        if (pw.length() < MIN_PASSWORD_LENGTH) {
            fail("密碼太短，至少要 " + MIN_PASSWORD_LENGTH + " 個字元");
        }
        return pw.toCharArray();
    }

    private static byte[] loadOrCreateSalt() throws IOException {
        String envSalt = System.getenv("MOBILE_APPS_SALT");
        if (envSalt != null && !envSalt.isBlank()) {
            return Base64.getDecoder().decode(envSalt.strip());
        }
        Path file = CONFIG_DIR.resolve("salt");
        if (Files.isRegularFile(file)) {
            return Base64.getDecoder().decode(Files.readString(file, StandardCharsets.UTF_8).strip());
        }
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        Files.createDirectories(CONFIG_DIR);
        Files.writeString(file, Base64.getEncoder().encodeToString(salt), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        return salt;
    }

    // ------------------------------------------------------------------ 主畫面 App 設定

    private static String appMeta(String title, String color) {
        return "<meta name=\"apple-mobile-web-app-capable\" content=\"yes\">\n"
             + "<meta name=\"mobile-web-app-capable\" content=\"yes\">\n"
             + "<meta name=\"apple-mobile-web-app-title\" content=\"" + escapeHtml(title) + "\">\n"
             + "<meta name=\"apple-mobile-web-app-status-bar-style\" content=\"default\">\n"
             + "<meta name=\"theme-color\" content=\"" + color + "\">\n"
             + "<link rel=\"apple-touch-icon\" href=\"apple-touch-icon.png\">\n"
             + "<link rel=\"icon\" type=\"image/png\" href=\"icon-192.png\">\n"
             + "<link rel=\"manifest\" href=\"manifest.webmanifest\">\n";
    }

    /** 未加密的 HTML：若還沒有 manifest 連結，就把主畫面設定插進 &lt;head&gt; */
    /**
     * iOS 主畫面 App 切到背景再回來時只會恢復畫面、不會重新載入，會一直顯示舊資料。
     * 離開超過 5 分鐘再回來就自動重新載入（加密頁有「記住我」時會自動解鎖，不用再輸入密碼）。
     */
    private static final String AUTO_RELOAD_JS =
            "function watchResume(){ var away=0; document.addEventListener('visibilitychange', function(){"
            + " if(document.hidden){ away=Date.now(); } else if(away && Date.now()-away>5*60*1000){ location.reload(); } }); }";

    private static String injectAppMeta(String html, String title, String color) {
        if (html.contains("rel=\"manifest\"")) {
            return html;
        }
        String meta = appMeta(title, color) + "<script>" + AUTO_RELOAD_JS + " watchResume();</script>\n";
        Matcher m = Pattern.compile("<head[^>]*>", Pattern.CASE_INSENSITIVE).matcher(html);
        if (!m.find()) {
            return meta + html;
        }
        return html.substring(0, m.end()) + "\n" + meta + html.substring(m.end());
    }

    private static String manifest(String title, String color) {
        return "{\n"
             + "  \"name\": " + json(title) + ",\n"
             + "  \"short_name\": " + json(title) + ",\n"
             + "  \"start_url\": \"./\",\n"
             + "  \"scope\": \"./\",\n"
             + "  \"display\": \"standalone\",\n"
             + "  \"background_color\": \"#f4f5f7\",\n"
             + "  \"theme_color\": \"" + color + "\",\n"
             + "  \"icons\": [\n"
             + "    { \"src\": \"icon-192.png\", \"sizes\": \"192x192\", \"type\": \"image/png\" },\n"
             + "    { \"src\": \"icon-512.png\", \"sizes\": \"512x512\", \"type\": \"image/png\" }\n"
             + "  ]\n"
             + "}\n";
    }

    /**
     * 標題、顏色都沒變時沿用舊圖示：避免每次發佈都產生新的 PNG，
     * 也避免在沒有中文字型的機器（例如 GitHub Actions 的 Linux）畫出亂碼圖示。
     */
    private static Map<String, byte[]> reusableIcons(Path dest, String title, String color) throws IOException {
        Path meta = dest.resolve("app.json");
        if (!Files.isRegularFile(meta)) {
            return null;
        }
        String existing = Files.readString(meta, StandardCharsets.UTF_8);
        if (!existing.contains("\"title\":" + json(title)) || !existing.contains("\"color\":" + json(color))) {
            return null;
        }
        Map<String, byte[]> icons = new java.util.LinkedHashMap<>();
        for (String name : List.of("apple-touch-icon.png", "icon-192.png", "icon-512.png")) {
            Path file = dest.resolve(name);
            if (!Files.isRegularFile(file)) {
                return null;
            }
            icons.put(name, Files.readAllBytes(file));
        }
        return icons;
    }

    /** 有指定圖片就縮放使用；否則畫「底色 + 標題第一個字」的預設圖示（iOS 會自動裁成圓角） */
    private static void writeIcons(Path dir, String title, String color, Path customIcon) throws IOException {
        BufferedImage source = null;
        if (customIcon != null) {
            source = ImageIO.read(customIcon.toFile());
            if (source == null) {
                fail("讀不到圖示圖片：" + customIcon);
            }
        }
        int[][] sizes = {{180}, {192}, {512}};
        String[] names = {"apple-touch-icon.png", "icon-192.png", "icon-512.png"};
        for (int i = 0; i < sizes.length; i++) {
            int size = sizes[i][0];
            BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            if (source != null) {
                g.drawImage(source, 0, 0, size, size, null);
            } else {
                g.setColor(Color.decode(color));
                g.fillRect(0, 0, size, size);
                String letter = title.isEmpty() ? "?" : title.substring(0, title.offsetByCodePoints(0, 1));
                g.setColor(Color.WHITE);
                g.setFont(new Font("PingFang TC", Font.BOLD, Math.round(size * 0.5f)));
                FontMetrics fm = g.getFontMetrics();
                int x = (size - fm.stringWidth(letter)) / 2;
                int y = (size - fm.getHeight()) / 2 + fm.getAscent();
                g.drawString(letter, x, y);
            }
            g.dispose();
            ImageIO.write(img, "png", dir.resolve(names[i]).toFile());
        }
    }

    // ------------------------------------------------------------------ 首頁 App 清單

    private record AppInfo(String dir, String title, boolean encrypted) { }

    private static void writeLauncher(Path root) throws IOException {
        List<AppInfo> apps = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path d : dirs.filter(Files::isDirectory).sorted().toList()) {
                Path meta = d.resolve("app.json");
                if (!Files.isRegularFile(meta)) {
                    continue;
                }
                String j = Files.readString(meta, StandardCharsets.UTF_8);
                apps.add(new AppInfo(d.getFileName().toString(),
                        jsonString(j, "title", d.getFileName().toString()),
                        j.contains("\"encrypted\":true")));
            }
        }
        apps.sort(Comparator.comparing(AppInfo::title));
        StringBuilder items = new StringBuilder();
        for (AppInfo a : apps) {
            items.append("  <a class=\"app\" href=\"").append(a.dir()).append("/\">")
                 .append("<img src=\"").append(a.dir()).append("/apple-touch-icon.png\" alt=\"\">")
                 .append("<span>").append(escapeHtml(a.title())).append(a.encrypted() ? " 🔒" : "").append("</span></a>\n");
        }
        if (apps.isEmpty()) {
            items.append("  <p class=\"empty\">還沒有任何 App</p>\n");
        }
        Files.writeString(root.resolve("index.html"), LAUNCHER_TEMPLATE.replace("%ITEMS%", items), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 小工具

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> opt = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                fail("無法解析參數：" + args[i]);
            }
            String k = args[i].substring(2);
            if (k.equals("encrypt") || k.equals("own-password")) {
                opt.put(k, "true");
            } else if (i + 1 < args.length) {
                opt.put(k, args[++i]);
            } else {
                fail("參數缺少值：" + args[i]);
            }
        }
        return opt;
    }

    private static String require(Map<String, String> opt, String key) {
        String v = opt.get(key);
        if (v == null || v.isBlank()) {
            fail("缺少參數 --" + key);
        }
        return v;
    }

    private static void fail(String msg) {
        System.err.println("錯誤：" + msg);
        System.exit(1);
    }

    private static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p)) {
            return;
        }
        try (Stream<Path> s = Files.walk(p)) {
            for (Path x : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(x);
            }
        }
    }

    private static void copyRecursively(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path x : s.toList()) {
                Path rel = from.relativize(x);
                if (rel.toString().startsWith(".") || GENERATED.contains(rel.toString())) {
                    continue;
                }
                Path target = to.resolve(rel);
                if (Files.isDirectory(x)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(x, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String json(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private static String jsonString(String json, String key, String fallback) {
        Matcher m = Pattern.compile("\"" + key + "\":\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1).replace("\\\"", "\"").replace("\\\\", "\\") : fallback;
    }

    // ------------------------------------------------------------------ 範本

    private static final String LAUNCHER_TEMPLATE = """
            <!DOCTYPE html>
            <html lang="zh-Hant">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta name="robots" content="noindex, nofollow">
            <title>我的 App</title>
            <style>
              body{ margin:0; background:#f4f5f7; color:#222; font-family:-apple-system,BlinkMacSystemFont,"PingFang TC","Microsoft JhengHei",sans-serif; }
              .wrap{ max-width:720px; margin:0 auto; padding:28px 16px; }
              h1{ font-size:22px; margin:0 0 20px; }
              .grid{ display:grid; grid-template-columns:repeat(auto-fill,minmax(96px,1fr)); gap:18px; }
              .app{ display:flex; flex-direction:column; align-items:center; gap:8px; text-decoration:none; color:#222; font-size:13px; text-align:center; }
              .app img{ width:72px; height:72px; border-radius:16px; box-shadow:0 1px 4px rgba(0,0,0,.15); }
              .empty{ color:#888; }
              .hint{ color:#888; font-size:12px; margin-top:28px; line-height:1.6; }
            </style>
            </head>
            <body>
            <div class="wrap">
            <h1>我的 App</h1>
            <div class="grid">
            %ITEMS%</div>
            <p class="hint">點進 App 後，用 Safari 的「分享 → 加入主畫面」就能像 App 一樣從主畫面開啟。</p>
            </div>
            </body>
            </html>
            """;

    private static final String LOCK_TEMPLATE = """
            <!DOCTYPE html>
            <html lang="zh-Hant">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <meta name="robots" content="noindex, nofollow">
            <title>%TITLE%</title>
            %APP_META%<style>
              body{ margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center; background:#f4f5f7;
                    font-family:-apple-system,BlinkMacSystemFont,"PingFang TC","Microsoft JhengHei",sans-serif; color:#222; }
              form{ background:#fff; padding:28px 22px; border-radius:14px; box-shadow:0 1px 6px rgba(0,0,0,.1); width:min(340px,90vw); }
              h1{ font-size:19px; margin:0 0 16px; }
              input[type=password]{ width:100%; box-sizing:border-box; font-size:16px; padding:11px 12px; border:1px solid #cfd8e3; border-radius:9px; }
              label{ display:flex; align-items:center; gap:6px; font-size:14px; color:#555; margin:12px 0 16px; }
              button{ width:100%; font-size:16px; padding:11px; border:0; border-radius:9px; background:%COLOR%; color:#fff; }
              button:disabled{ opacity:.6; }
              .err{ color:#d32f2f; font-size:14px; min-height:20px; margin-top:10px; }
            </style>
            </head>
            <body>
            <form id="f" hidden>
              <h1>%TITLE%</h1>
              <input type="text" name="username" value="mobile-apps" autocomplete="username" hidden>
              <input id="pw" type="password" placeholder="請輸入密碼" autocomplete="current-password" required>
              <label><input id="rm" type="checkbox" checked> 在這台裝置記住我</label>
              <button id="btn" type="submit">解鎖</button>
              <div class="err" id="err"></div>
            </form>
            <script>
            (function(){
              var SALT='%SALT%', IV='%IV%', ITER=%ITER%, DATA='%DATA%';
              var STORE='appKey:'+SALT+'%STORE_SUFFIX%';
              function b64(s){ var b=atob(s), a=new Uint8Array(b.length); for(var i=0;i<b.length;i++)a[i]=b.charCodeAt(i); return a; }
              function toB64(buf){ var a=new Uint8Array(buf), s=''; for(var i=0;i<a.length;i++)s+=String.fromCharCode(a[i]); return btoa(s); }
              function decryptWith(raw){
                return crypto.subtle.importKey('raw', raw, 'AES-GCM', false, ['decrypt'])
                  .then(function(k){ return crypto.subtle.decrypt({name:'AES-GCM', iv:b64(IV)}, k, b64(DATA)); })
                  .then(function(p){ return new TextDecoder().decode(p); });
              }
              %AUTO_RELOAD%
              // document.open() 會清掉舊的事件監聽，所以寫入報表後再掛一次
              function show(html){ document.open(); document.write(html); document.close(); watchResume(); }
              function derive(pw){
                return crypto.subtle.importKey('raw', new TextEncoder().encode(pw), 'PBKDF2', false, ['deriveBits'])
                  .then(function(k){ return crypto.subtle.deriveBits({name:'PBKDF2', hash:'SHA-256', salt:b64(SALT), iterations:ITER}, k, 256); });
              }
              var f=document.getElementById('f'), err=document.getElementById('err'), btn=document.getElementById('btn');
              function ask(){ f.hidden=false; document.getElementById('pw').focus(); }
              if(!window.crypto || !crypto.subtle){ f.hidden=false; err.textContent='此瀏覽器不支援解密（需要 HTTPS）'; return; }
              var saved=null; try{ saved=localStorage.getItem(STORE); }catch(e){}
              if(saved){ decryptWith(b64(saved)).then(show, function(){ try{ localStorage.removeItem(STORE); }catch(e){} ask(); }); }
              else ask();
              f.addEventListener('submit', function(e){
                e.preventDefault(); err.textContent=''; btn.disabled=true; btn.textContent='解鎖中…';
                var raw;
                derive(document.getElementById('pw').value)
                  .then(function(bits){ raw=bits; return decryptWith(bits); })
                  .then(function(html){
                    if(document.getElementById('rm').checked){ try{ localStorage.setItem(STORE, toB64(raw)); }catch(e){} }
                    show(html);
                  }, function(){ err.textContent='密碼錯誤'; btn.disabled=false; btn.textContent='解鎖'; });
              });
            })();
            </script>
            </body>
            </html>
            """;
}
