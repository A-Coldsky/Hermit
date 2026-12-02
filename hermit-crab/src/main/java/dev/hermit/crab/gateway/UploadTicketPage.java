package dev.hermit.crab.gateway;

import java.security.SecureRandom;
import java.util.Base64;

import dev.hermit.crab.files.FileStage;
import io.javalin.http.Context;

/**
 * 免登录控制台的极简一次性单文件上传页（{@code GET /api/-/uploads/{token}}）。
 * <ul>
 *   <li>不引用控制台脚本或样式，不读取控制台 Cookie，不暴露其他文件或系统信息；</li>
 *   <li>使用每次请求随机生成的 CSP nonce，禁用外链、内嵌框架与缓存；</li>
 *   <li>通过 {@code XMLHttpRequest} 将所选文件以原始二进制流 POST 回当前令牌地址，支持进度显示与失败重选。</li>
 * </ul>
 */
final class UploadTicketPage {

    private static final SecureRandom RANDOM = new SecureRandom();

    private UploadTicketPage() {
    }

    static void renderValid(Context ctx, FileStage.UploadTicket ticket) {
        String nonce = nonce();
        applySecurityHeaders(ctx, nonce);
        String limit = formatBytes(ticket.maxFileBytes());
        String suggested = ticket.suggestedName() == null ? "任意业务附件" : escapeHtml(ticket.suggestedName());
        String expiresAt = escapeHtml(ticket.expiresAt().toString());
        String html = """
                <!doctype html>
                <html lang="zh-CN">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width,initial-scale=1">
                  <title>Hermit Crab 临时文件上传</title>
                  <style nonce="%NONCE%">
                    :root { color-scheme: light; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Microsoft YaHei", sans-serif; }
                    body { margin: 0; background: #f4f7fb; color: #162436; min-height: 100vh; display: flex; align-items: center; justify-content: center; padding: 20px; box-sizing: border-box; }
                    .card { width: 100%; max-width: 480px; background: #fff; border: 1px solid #dde6f0; border-radius: 14px; padding: 28px; box-shadow: 0 12px 32px rgba(15, 36, 61, 0.08); }
                    h1 { margin: 0 0 8px; font-size: 20px; font-weight: 600; color: #0f243d; }
                    .sub { margin: 0 0 20px; font-size: 13px; color: #52657c; line-height: 1.6; }
                    .meta { background: #f7fafd; border: 1px solid #e4ecf5; border-radius: 10px; padding: 12px 14px; font-size: 13px; color: #364b63; margin-bottom: 18px; line-height: 1.7; }
                    .meta strong { color: #0f243d; }
                    .picker { display: block; border: 1.5px dashed #9fb7d3; border-radius: 10px; padding: 22px 16px; text-align: center; background: #fbfdff; cursor: pointer; margin-bottom: 14px; }
                    .picker:hover { border-color: #1f6feb; background: #f3f8ff; }
                    input[type=file] { width: 100%; font-size: 13px; }
                    .btn { width: 100%; border: 0; border-radius: 9px; padding: 11px 16px; font-size: 14px; font-weight: 600; color: #fff; background: #1f6feb; cursor: pointer; }
                    .btn:disabled { background: #9db8df; cursor: not-allowed; }
                    .progress-wrap { display: none; margin-top: 14px; height: 8px; background: #e6eef7; border-radius: 99px; overflow: hidden; }
                    .progress-bar { height: 100%; width: 0%; background: #1f6feb; transition: width 0.12s linear; }
                    .msg { display: none; margin-top: 14px; padding: 12px 14px; border-radius: 9px; font-size: 13px; line-height: 1.6; word-break: break-word; }
                    .msg.err { display: block; background: #fff2f0; border: 1px solid #ffccc7; color: #a8071a; }
                    .msg.ok { display: block; background: #f0fbf4; border: 1px solid #b7eb8f; color: #135200; }
                    .foot { margin-top: 16px; font-size: 12px; color: #6c7f95; line-height: 1.5; }
                  </style>
                </head>
                <body>
                  <main class="card">
                    <h1>临时文件上传</h1>
                    <p class="sub">此链接为一次性免密上传地址，上传完成后立即作废，文件仅归属发起本次请求的 AI 会话。</p>
                    <div class="meta">
                      <div>建议文件：<strong>%SUGGESTED%</strong></div>
                      <div>单文件上限：<strong>%LIMIT%</strong></div>
                      <div>链接有效期至：<strong id="exp">%EXPIRES%</strong></div>
                    </div>
                    <label class="picker">
                      <input id="fileInput" type="file">
                    </label>
                    <button id="uploadBtn" class="btn" type="button" disabled>上传到暂存区</button>
                    <div id="progressWrap" class="progress-wrap"><div id="progressBar" class="progress-bar"></div></div>
                    <div id="msg" class="msg"></div>
                    <p class="foot">上传不会暴露任何账号口令或控制台权限；无需复制 fileId，上传成功后直接返回对话告知 AI 继续即可。</p>
                  </main>
                  <script nonce="%NONCE%">
                    (function () {
                      var input = document.getElementById('fileInput');
                      var btn = document.getElementById('uploadBtn');
                      var wrap = document.getElementById('progressWrap');
                      var bar = document.getElementById('progressBar');
                      var msg = document.getElementById('msg');
                      var maxBytes = %MAX_BYTES%;
                      var done = false;

                      function show(kind, text) {
                        msg.className = 'msg ' + kind;
                        msg.textContent = text;
                      }

                      input.addEventListener('change', function () {
                        if (done) return;
                        msg.className = 'msg';
                        msg.textContent = '';
                        btn.disabled = !(input.files && input.files.length > 0);
                      });

                      btn.addEventListener('click', function () {
                        if (done || !input.files || !input.files.length) return;
                        var file = input.files[0];
                        if (file.size > maxBytes) {
                          show('err', '所选文件超过单文件上限（%LIMIT%），请重新选择更小的文件。');
                          return;
                        }
                        btn.disabled = true;
                        input.disabled = true;
                        wrap.style.display = 'block';
                        bar.style.width = '0%';
                        msg.className = 'msg';

                        var xhr = new XMLHttpRequest();
                        var target = window.location.pathname + '?name=' + encodeURIComponent(file.name || 'file');
                        xhr.open('POST', target, true);
                        xhr.setRequestHeader('Content-Type', file.type || 'application/octet-stream');
                        xhr.upload.onprogress = function (ev) {
                          if (ev.lengthComputable && ev.total > 0) {
                            bar.style.width = Math.min(100, Math.round((ev.loaded / ev.total) * 100)) + '%';
                          }
                        };
                        xhr.onload = function () {
                          var body = null;
                          try { body = JSON.parse(xhr.responseText); } catch (_) {}
                          if (xhr.status >= 200 && xhr.status < 300) {
                            done = true;
                            bar.style.width = '100%';
                            btn.textContent = '已完成上传';
                            show('ok', '上传成功（' + (file.name || 'file') + '）。此临时链接已自动作废，请返回对话告知 AI 继续执行。');
                          } else {
                            var reason = (body && body.error && body.error.message) ? body.error.message : ('上传失败（HTTP ' + xhr.status + '）');
                            show('err', reason + (xhr.status === 404 ? '' : '。可重新选择文件再试。'));
                            if (xhr.status !== 404) {
                              input.disabled = false;
                              btn.disabled = false;
                            }
                          }
                        };
                        xhr.onerror = function () {
                          show('err', '网络传输中断，请重试。');
                          input.disabled = false;
                          btn.disabled = false;
                        };
                        xhr.send(file);
                      });
                    })();
                  </script>
                </body>
                </html>
                """
                .replace("%NONCE%", nonce)
                .replace("%LIMIT%", escapeHtml(limit))
                .replace("%EXPIRES%", expiresAt)
                .replace("%MAX_BYTES%", String.valueOf(ticket.maxFileBytes()))
                .replace("%SUGGESTED%", suggested);
        ctx.status(200);
        ctx.header("Content-Type", "text/html; charset=utf-8");
        ctx.result(html);
    }

    static void renderMissing(Context ctx) {
        String nonce = nonce();
        applySecurityHeaders(ctx, nonce);
        String html = """
                <!doctype html>
                <html lang="zh-CN">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width,initial-scale=1">
                  <title>上传链接已失效 - Hermit Crab</title>
                  <style nonce="%NONCE%">
                    body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", sans-serif; background: #f4f7fb; color: #162436; min-height: 100vh; display: flex; align-items: center; justify-content: center; padding: 20px; box-sizing: border-box; }
                    .card { width: 100%; max-width: 440px; background: #fff; border: 1px solid #dde6f0; border-radius: 14px; padding: 28px; box-shadow: 0 12px 32px rgba(15, 36, 61, 0.08); }
                    h1 { margin: 0 0 10px; font-size: 19px; color: #0f243d; }
                    p { margin: 0; font-size: 14px; color: #52657c; line-height: 1.7; }
                  </style>
                </head>
                <body>
                  <main class="card">
                    <h1>上传链接不存在、已过期或已使用</h1>
                    <p>一次性上传链接完成上传后会立即作废，未上传时也会在到期或 API Key 吊销后失效。如需继续上传文件，请返回对话让 AI 重新生成一条新的上传链接。</p>
                  </main>
                </body>
                </html>
                """.replace("%NONCE%", nonce);
        ctx.status(404);
        ctx.header("Content-Type", "text/html; charset=utf-8");
        ctx.result(html);
    }

    private static void applySecurityHeaders(Context ctx, String nonce) {
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("X-Frame-Options", "DENY");
        ctx.header("Referrer-Policy", "no-referrer");
        ctx.header("Cache-Control", "no-store");
        ctx.header("Content-Security-Policy",
                "default-src 'none'; style-src 'nonce-" + nonce + "'; script-src 'nonce-" + nonce
                        + "'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
    }

    private static String nonce() {
        byte[] raw = new byte[16];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.2f GiB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= 1024L) {
            return String.format(java.util.Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    private static String escapeHtml(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
