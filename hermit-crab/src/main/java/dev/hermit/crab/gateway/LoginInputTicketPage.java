package dev.hermit.crab.gateway;

import java.security.SecureRandom;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import dev.hermit.crab.engine.LoginInputTickets;
import dev.hermit.crab.engine.PendingLogins;
import dev.hermit.crab.runtime.ApiJson;
import io.javalin.http.Context;

/**
 * 免登录控制台的极简一次性登录验证页（{@code GET /api/-/login-inputs/{token}}）。
 * <ul>
 *   <li>不引用控制台脚本或样式，不读取控制台 Cookie，不暴露授权器名称、账号名或其他规则包信息；</li>
 *   <li>使用每次请求随机生成的 CSP nonce，禁用外链、内嵌框架与缓存；</li>
 *   <li>支持图形验证码（{@code kind: image}）、手机短信/邮箱/动态码（{@code kind: code}）、刷新/重发冷却倒计时，
 *       以及两步 {@code ask}（如先图形后短信）在同一页面内无缝衔接。</li>
 * </ul>
 */
final class LoginInputTicketPage {

    private static final SecureRandom RANDOM = new SecureRandom();

    private LoginInputTicketPage() {
    }

    static void renderValid(Context ctx, LoginInputTickets.Live live) {
        String nonce = nonce();
        applySecurityHeaders(ctx, nonce);
        LoginInputTickets.Ticket ticket = live.ticket();
        PendingLogins.View view = live.view();
        String titleDisplay = ticket.displayTitle() == null || ticket.displayTitle().isBlank()
                ? ticket.displayConch()
                : ticket.displayTitle();
        String initJson = escapeScriptJson(ApiJson.write(stepStateJson(ticket.token(), view)));
        String html = """
                <!doctype html>
                <html lang="zh-CN">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width,initial-scale=1">
                  <title>Hermit Crab 登录验证</title>
                  <style nonce="%NONCE%">
                    :root { color-scheme: light; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Microsoft YaHei", sans-serif; }
                    body { margin: 0; background: #f4f7fb; color: #162436; min-height: 100vh; display: flex; align-items: center; justify-content: center; padding: 20px; box-sizing: border-box; }
                    .card { width: 100%; max-width: 440px; background: #fff; border: 1px solid #dde6f0; border-radius: 14px; padding: 28px; box-shadow: 0 12px 32px rgba(15, 36, 61, 0.08); }
                    h1 { margin: 0 0 6px; font-size: 20px; font-weight: 600; color: #0f243d; }
                    .sub { margin: 0 0 18px; font-size: 13px; color: #52657c; line-height: 1.6; }
                    .meta { background: #f7fafd; border: 1px solid #e4ecf5; border-radius: 10px; padding: 12px 14px; font-size: 13px; color: #364b63; margin-bottom: 16px; line-height: 1.7; }
                    .meta strong { color: #0f243d; }
                    .hint { margin: 0 0 14px; font-size: 13px; color: #475b72; line-height: 1.5; }
                    .captcha-box { text-align: center; background: #f8fafd; border: 1px solid #e2ebf5; border-radius: 10px; padding: 14px; margin-bottom: 14px; }
                    .captcha-box img { max-width: 100%; max-height: 120px; border-radius: 6px; border: 1px solid #d7e2ef; background: #fff; vertical-align: middle; }
                    .captcha-err { margin: 6px 0 0; font-size: 12px; color: #a8071a; }
                    .hidden { display: none !important; }
                    .field-label { display: block; font-size: 13px; font-weight: 600; color: #0f243d; margin-bottom: 6px; }
                    .code-input { width: 100%; box-sizing: border-box; border: 1.5px solid #c5d4e5; border-radius: 9px; padding: 11px 13px; font-size: 16px; letter-spacing: 1px; color: #0f243d; background: #fff; outline: none; margin-bottom: 14px; }
                    .code-input:focus { border-color: #1f6feb; box-shadow: 0 0 0 3px rgba(31, 111, 235, 0.14); }
                    .btn { width: 100%; border: 0; border-radius: 9px; padding: 11px 16px; font-size: 14px; font-weight: 600; color: #fff; background: #1f6feb; cursor: pointer; }
                    .btn:disabled { background: #9db8df; cursor: not-allowed; }
                    .sub-actions { display: flex; gap: 10px; margin-top: 10px; }
                    .btn-ghost { flex: 1; border: 1px solid #d0dceb; border-radius: 8px; padding: 8px 12px; font-size: 13px; color: #314761; background: #fff; cursor: pointer; }
                    .btn-ghost:hover:not(:disabled) { background: #f4f8fd; border-color: #9fb7d3; }
                    .btn-ghost:disabled { color: #95a5b8; background: #f8fafc; cursor: not-allowed; }
                    .btn-danger { color: #a8071a; border-color: #f3c2c2; }
                    .btn-danger:hover:not(:disabled) { background: #fff2f0; border-color: #e69595; }
                    .msg { display: none; margin-top: 14px; padding: 12px 14px; border-radius: 9px; font-size: 13px; line-height: 1.6; word-break: break-word; }
                    .msg.err { display: block; background: #fff2f0; border: 1px solid #ffccc7; color: #a8071a; }
                    .msg.ok { display: block; background: #f0fbf4; border: 1px solid #b7eb8f; color: #135200; }
                    .msg.info { display: block; background: #f0f6ff; border: 1px solid #bdd7ff; color: #1449a6; }
                    .foot { margin-top: 16px; font-size: 12px; color: #6c7f95; line-height: 1.5; }
                  </style>
                </head>
                <body>
                  <main class="card">
                    <h1>登录验证</h1>
                    <p class="sub">此链接为一次性免登验证地址，提交成功后立即作废；验证码仅由本机 Crab 发往目标系统，绝不经过 AI。</p>
                    <div class="meta">
                      <div>规则包：<strong>%TITLE%</strong></div>
                      <div>剩余有效期：<strong id="countdown">--</strong></div>
                    </div>
                    <form id="verifyForm" autocomplete="off">
                      <div id="captchaBox" class="captcha-box hidden">
                        <img id="captchaImg" alt="验证码图片">
                        <p id="captchaErr" class="captcha-err hidden">验证码图片加载失败，可点击下方「换一张」重试。</p>
                      </div>
                      <label id="promptLabel" class="field-label" for="codeInput"></label>
                      <p id="promptHint" class="hint hidden"></p>
                      <input id="codeInput" class="code-input" type="text" autocomplete="one-time-code" maxlength="64" placeholder="请输入验证码" autofocus>
                      <button id="submitBtn" class="btn" type="submit">提交验证</button>
                      <div class="sub-actions">
                        <button id="resendBtn" class="btn-ghost hidden" type="button"></button>
                        <button id="abandonBtn" class="btn-ghost btn-danger" type="button">放弃本次登录</button>
                      </div>
                    </form>
                    <div id="msg" class="msg"></div>
                    <p class="foot">不会暴露账号密码或控制台权限；验证通过后关闭此页面并回到对话让 AI 继续即可。</p>
                  </main>
                  <script nonce="%NONCE%">
                    (function () {
                      var state = %INIT_JSON%;
                      var prefix = '%ROUTE_PREFIX%';
                      var form = document.getElementById('verifyForm');
                      var captchaBox = document.getElementById('captchaBox');
                      var captchaImg = document.getElementById('captchaImg');
                      var captchaErr = document.getElementById('captchaErr');
                      var promptLabel = document.getElementById('promptLabel');
                      var promptHint = document.getElementById('promptHint');
                      var input = document.getElementById('codeInput');
                      var submitBtn = document.getElementById('submitBtn');
                      var resendBtn = document.getElementById('resendBtn');
                      var abandonBtn = document.getElementById('abandonBtn');
                      var countdownEl = document.getElementById('countdown');
                      var msg = document.getElementById('msg');
                      var busy = false;
                      var finished = false;
                      var resendLeft = 0;

                      function showMsg(kind, text) {
                        msg.className = 'msg ' + kind;
                        msg.textContent = text;
                      }

                      function clearMsg() {
                        msg.className = 'msg';
                        msg.textContent = '';
                      }

                      function setControlsDisabled(disabled) {
                        input.disabled = disabled;
                        submitBtn.disabled = disabled;
                        abandonBtn.disabled = disabled;
                        updateResendButton();
                      }

                      function updateResendButton() {
                        if (!state.canResend) {
                          resendBtn.classList.add('hidden');
                          return;
                        }
                        resendBtn.classList.remove('hidden');
                        var baseText = state.kind === 'image' ? '换一张' : '重新发送';
                        if (finished || busy) {
                          resendBtn.disabled = true;
                          resendBtn.textContent = baseText;
                        } else if (resendLeft > 0) {
                          resendBtn.disabled = true;
                          resendBtn.textContent = baseText + ' (' + resendLeft + 's)';
                        } else {
                          resendBtn.disabled = false;
                          resendBtn.textContent = baseText;
                        }
                      }

                      function loadCaptchaImage() {
                        if (state.kind === 'image' && state.hasImage) {
                          captchaBox.classList.remove('hidden');
                          captchaErr.classList.add('hidden');
                          captchaImg.src = prefix + encodeURIComponent(state.token) + '/image?t=' + Date.now();
                        } else {
                          captchaBox.classList.add('hidden');
                          captchaImg.removeAttribute('src');
                        }
                      }

                      captchaImg.addEventListener('error', function () {
                        if (!finished && state.kind === 'image' && state.hasImage) {
                          captchaErr.classList.remove('hidden');
                        }
                      });
                      captchaImg.addEventListener('load', function () {
                        captchaErr.classList.add('hidden');
                      });

                      function applyStep(next) {
                        state = next;
                        resendLeft = Math.max(0, Number(next.resendAfter || 0));
                        promptLabel.textContent = next.label || '请输入验证码';
                        if (next.hint) {
                          promptHint.textContent = next.hint;
                          promptHint.classList.remove('hidden');
                        } else {
                          promptHint.textContent = '';
                          promptHint.classList.add('hidden');
                        }
                        input.value = '';
                        input.placeholder = next.kind === 'image' ? '请输入图中验证码' : '请输入收到的验证码';
                        loadCaptchaImage();
                        updateCountdown();
                        updateResendButton();
                        if (!finished) {
                          input.focus();
                        }
                      }

                      function updateCountdown() {
                        if (finished) return;
                        var exp = Date.parse(state.expiresAt);
                        if (isNaN(exp)) {
                          countdownEl.textContent = '--';
                          return;
                        }
                        var secs = Math.max(0, Math.ceil((exp - Date.now()) / 1000));
                        if (secs <= 0) {
                          countdownEl.textContent = '已过期';
                          finished = true;
                          setControlsDisabled(true);
                          showMsg('err', '本次验证已过期，请返回对话让 AI 重新发起以获取新的验证链接。');
                          return;
                        }
                        var m = Math.floor(secs / 60);
                        var s = secs % 60;
                        countdownEl.textContent = (m > 0 ? m + ' 分 ' : '') + (s < 10 && m > 0 ? '0' : '') + s + ' 秒';
                      }

                      setInterval(function () {
                        if (finished) return;
                        if (resendLeft > 0) {
                          resendLeft -= 1;
                          updateResendButton();
                        }
                        updateCountdown();
                      }, 1000);

                      form.addEventListener('submit', function (ev) {
                        ev.preventDefault();
                        if (busy || finished) return;
                        var val = input.value;
                        if (!val || !val.length) {
                          showMsg('err', '请输入验证码后再提交。');
                          input.focus();
                          return;
                        }
                        busy = true;
                        clearMsg();
                        submitBtn.textContent = '正在验证…';
                        setControlsDisabled(true);
                        fetch(prefix + encodeURIComponent(state.token), {
                          method: 'POST',
                          headers: { 'Content-Type': 'application/json' },
                          body: JSON.stringify({ value: val })
                        })
                          .then(function (resp) {
                            return resp.json().catch(function () { return null; }).then(function (body) {
                              return { status: resp.status, body: body };
                            });
                          })
                          .then(function (res) {
                            busy = false;
                            submitBtn.textContent = '提交验证';
                            var body = res.body;
                            if (res.status >= 200 && res.status < 300 && body && body.success) {
                              var data = body.data || {};
                              if (data.nextStep && data.nextStep.token) {
                                if (window.history && window.history.replaceState) {
                                  window.history.replaceState(null, '', prefix + encodeURIComponent(data.nextStep.token));
                                }
                                setControlsDisabled(false);
                                applyStep(data.nextStep);
                                showMsg('info', '上一步已通过，请继续完成下一步验证。');
                                return;
                              }
                              finished = true;
                              form.classList.add('hidden');
                              countdownEl.textContent = '已完成';
                              showMsg('ok', '验证成功，已建立登录态。现在可以关闭本页，返回对话告知 AI 继续执行。');
                              return;
                            }
                            var code = body && body.error && body.error.code ? body.error.code : '';
                            var text = body && body.error && body.error.message ? body.error.message : ('提交失败（HTTP ' + res.status + '）');
                            if (code === 'INVALID_INPUT') {
                              setControlsDisabled(false);
                              showMsg('err', text);
                              input.focus();
                              return;
                            }
                            finished = true;
                            setControlsDisabled(true);
                            showMsg('err', text + ' 请返回对话让 AI 重试以获取新的验证链接。');
                          })
                          .catch(function () {
                            busy = false;
                            submitBtn.textContent = '提交验证';
                            setControlsDisabled(false);
                            showMsg('err', '网络异常或连接中断，请重试。');
                          });
                      });

                      resendBtn.addEventListener('click', function () {
                        if (busy || finished || resendLeft > 0 || !state.canResend) return;
                        busy = true;
                        clearMsg();
                        setControlsDisabled(true);
                        fetch(prefix + encodeURIComponent(state.token) + '/resend', {
                          method: 'POST',
                          headers: { 'Content-Type': 'application/json' },
                          body: '{}'
                        })
                          .then(function (resp) {
                            return resp.json().catch(function () { return null; }).then(function (body) {
                              return { status: resp.status, body: body };
                            });
                          })
                          .then(function (res) {
                            busy = false;
                            var body = res.body;
                            if (res.status >= 200 && res.status < 300 && body && body.success && body.data) {
                              setControlsDisabled(false);
                              applyStep(Object.assign({}, state, body.data, { token: state.token }));
                              showMsg('info', state.kind === 'image' ? '已刷新验证码图片。' : '已重新发送验证码，请注意查收。');
                              return;
                            }
                            var text = body && body.error && body.error.message ? body.error.message : ('操作失败（HTTP ' + res.status + '）');
                            if (res.status === 404 || res.status === 423) {
                              finished = true;
                              setControlsDisabled(true);
                            } else {
                              setControlsDisabled(false);
                            }
                            showMsg('err', text);
                          })
                          .catch(function () {
                            busy = false;
                            setControlsDisabled(false);
                            showMsg('err', '网络异常，请稍后再试。');
                          });
                      });

                      abandonBtn.addEventListener('click', function () {
                        if (busy || finished) return;
                        busy = true;
                        clearMsg();
                        setControlsDisabled(true);
                        fetch(prefix + encodeURIComponent(state.token), { method: 'DELETE' })
                          .then(function () {
                            busy = false;
                            finished = true;
                            form.classList.add('hidden');
                            countdownEl.textContent = '已放弃';
                            showMsg('info', '已放弃本次登录验证，此链接已失效。');
                          })
                          .catch(function () {
                            busy = false;
                            setControlsDisabled(false);
                            showMsg('err', '网络异常，请重试。');
                          });
                      });

                      applyStep(state);
                    })();
                  </script>
                </body>
                </html>
                """
                .replace("%NONCE%", nonce)
                .replace("%TITLE%", escapeHtml(titleDisplay))
                .replace("%INIT_JSON%", initJson)
                .replace("%ROUTE_PREFIX%", LoginInputTickets.ROUTE_PREFIX);
        ctx.status(200);
        ctx.contentType("text/html; charset=utf-8");
        ctx.result(html);
    }

    static void renderMissing(Context ctx) {
        renderErrorPage(ctx, 404, "验证链接已失效",
                "此一次性登录验证链接不存在、已过期、已完成验证或所属 API Key 已吊销。请返回对话让 AI 重新发起调用以获取新链接。");
    }

    static void renderLocked(Context ctx, String detail) {
        String text = detail == null || detail.isBlank()
                ? "当前 Crab 客户端处于锁定状态，无法继续登录验证。请先前往 Crab 控制台完成升级或重新连接 Reef。"
                : detail;
        renderErrorPage(ctx, 423, "客户端已锁定", text);
    }

    static Map<String, Object> stepStateJson(String token, PendingLogins.View view) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("token", token);
        out.put("kind", view.kind());
        out.put("label", view.label());
        out.put("hint", view.hint());
        out.put("expiresAt", DateTimeFormatter.ISO_INSTANT.format(view.expiresAt()));
        out.put("hasImage", view.hasImage());
        out.put("canResend", view.canResend());
        out.put("resendAfter", view.resendAfterSeconds());
        return out;
    }

    private static void renderErrorPage(Context ctx, int status, String heading, String bodyText) {
        String nonce = nonce();
        applySecurityHeaders(ctx, nonce);
        String html = """
                <!doctype html>
                <html lang="zh-CN">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width,initial-scale=1">
                  <title>Hermit Crab 登录验证</title>
                  <style nonce="%NONCE%">
                    :root { color-scheme: light; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Microsoft YaHei", sans-serif; }
                    body { margin: 0; background: #f4f7fb; color: #162436; min-height: 100vh; display: flex; align-items: center; justify-content: center; padding: 20px; box-sizing: border-box; }
                    .card { width: 100%; max-width: 440px; background: #fff; border: 1px solid #dde6f0; border-radius: 14px; padding: 28px; box-shadow: 0 12px 32px rgba(15, 36, 61, 0.08); }
                    h1 { margin: 0 0 10px; font-size: 20px; color: #0f243d; }
                    p { margin: 0; font-size: 14px; color: #52657c; line-height: 1.7; }
                  </style>
                </head>
                <body>
                  <main class="card">
                    <h1>%HEADING%</h1>
                    <p>%BODY%</p>
                  </main>
                </body>
                </html>
                """
                .replace("%NONCE%", nonce)
                .replace("%HEADING%", escapeHtml(heading))
                .replace("%BODY%", escapeHtml(bodyText));
        ctx.status(status);
        ctx.contentType("text/html; charset=utf-8");
        ctx.result(html);
    }

    private static void applySecurityHeaders(Context ctx, String nonce) {
        ctx.header("Cache-Control", "no-store");
        ctx.header("Pragma", "no-cache");
        ctx.header("Referrer-Policy", "no-referrer");
        ctx.header("X-Frame-Options", "DENY");
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Content-Security-Policy",
                "default-src 'none'; img-src 'self' data:; style-src 'nonce-" + nonce
                        + "'; script-src 'nonce-" + nonce
                        + "'; connect-src 'self'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'");
    }

    private static String nonce() {
        byte[] bytes = new byte[18];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String escapeHtml(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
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

    /** 防止 JSON 中出现 `</script>` 或 U+2028/U+2029 破坏内联脚本块。 */
    private static String escapeScriptJson(String json) {
        return json.replace("<", "\\u003c")
                .replace(">", "\\u003e")
                .replace("&", "\\u0026")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }
}
