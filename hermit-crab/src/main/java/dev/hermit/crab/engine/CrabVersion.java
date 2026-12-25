package dev.hermit.crab.engine;

import dev.hermit.common.version.SemVer;

public final class CrabVersion {

    /**
     * 加载 Conch 时交给校验器的当前版本。1.1.0 起可以载入 {@code driver: mcp}，
     * 1.2.0 起可以载入脚本库，1.3.0 起可载入 {@code login} 与 {@code auth.cookies}，
     * 1.4.0 起可载入登录步骤 {@code ask}。1.5.0 起 query 默认按 URL 编码，
     * 规则可以用 {@code query_style: form} 退回表单编码。1.6.0 起可以载入引号下标。
     * 1.7.0 起可以载入 request 的原始 {@code body} 和 {@code xml_escape}。
     * 1.8.0 起可以载入 {@code type: file} 入参和 request 的 {@code multipart}、{@code download}。
     * 1.9.0 起可以载入步骤 {@code if}、{@code repeat}、request 的 {@code retry} 和 {@code auth.concurrent_reads}。
     * 1.10.0 起可以载入顶层 {@code groups} 与能力 {@code group}（一级与二级目录）。
     * 1.11.0 起可以载入 {@code auth.origins}：登录步骤可以访问声明的认证地址（门户、SSO）。
     * 1.12.0 起可以载入 {@code auth.expired_when}、{@code auth.alive_check.expect}，
     * 以及 {@code assert} 的 {@code on_fail: session_expired} 和变量断言键。
     * 1.13.0 起可以载入授权器（{@code driver: auth}）和引用它的业务包（{@code auth.use}）。
     * 1.14.0 起可以载入 {@code hermit} 加解密与 GBK 编解码辅助函数，以及声明 {@code credential: true}
     * 的 {@code script} 步骤读取 {@code vars.login} 与授权器 {@code vars.auth}。
     * 1.15.0 起可以载入能力步骤 {@code assert} 的 {@code on_fail: business_error} 和 {@code message}。
     * 1.16.0 起可以载入入参文件元数据 {@code input_files}、原始二进制上传 {@code request.body_file}
     * 以及 {@code request.download.fallback_text_types}。
     * 1.17.0 起可以载入 {@code request.download.from_json}（及可选 {@code filename_json}、{@code content_type_json}），
     * 支持从 JSON 响应的 Base64 或 Data URI 字段单遍流式解码存进文件暂存区。
     * 1.18.0 起可以载入 {@code extract.parse: xml}、{@code extract.from} 点路径、{@code ask.from} 变量验证码图、
     * {@code repeat.delay_ms}、{@code retry.on: 429}、模板过滤器布尔字面量与惰性 {@code default}、
     * 以及脚本 {@code hermit.desEncrypt}/{@code desDecrypt}/{@code des3Encrypt}/{@code des3Decrypt} 与 {@code AES/CBC/NoPadding}、{@code AES/ECB/NoPadding}。
     * 1.19.0 起可载入能力级人工使用说明 {@code actions.<name>.manual}（仅页面向人类展示，绝不注入 MCP 或 OpenAPI；
     * {@code driver: http} 与 {@code driver: mcp} 均支持，{@code min_crab_version >= 1.19.0} 缺失时给出不阻断警告）。
     * 1.20.0 起正式接入 {@code health_check} 端到端健康检查执行与可选静态 {@code input} 参数（限定 {@code driver: http}
     * 同包只读能力且不含 {@code type: file} 入参，{@code min_crab_version >= 1.20.0} 严格校验 {@code health_check}）。
     * 1.21.0 起可载入高风险能力控制台带外强确认 {@code actions.<name>.mcp.console_confirm}（{@code driver: http} 与
     * {@code driver: mcp} 均支持，仅用于敏感能力；调用前须由真人在 Crab 控制台「待办事项」核对入参并手动批准后，
     * 再以完全相同的参数重试放行执行）。
     */
    public static final SemVer CURRENT = SemVer.parse("1.21.0");

    private CrabVersion() {
    }
}
