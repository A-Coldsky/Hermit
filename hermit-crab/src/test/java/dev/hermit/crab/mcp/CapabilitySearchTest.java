package dev.hermit.crab.mcp;

import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.hermit.common.model.CapabilityKind;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.store.ApiKeyPrincipal;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.Origin;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CapabilitySearchTest {
    private static final ApiKeyPrincipal ALL_KEY = new ApiKeyPrincipal(
            "k-all", "all", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, false));
    private static final ApiKeyPrincipal READ_ONLY_KEY = new ApiKeyPrincipal(
            "k-ro", "ro", ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), true, false));

    @Test
    @SuppressWarnings("unchecked")
    void bm25fRanksRareDomainKeywordAboveUbiquitousVerbAcrossHundredsOfCapabilities() {
        ConchRegistry registry = new ConchRegistry();
        StringBuilder actions = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            actions.append("""
                      query_item_%03d:
                        title: 查询通用台账 %d
                        description: 按编号查询第 %d 类常规台账记录
                        mcp: { read_only: true }
                        steps: []
                        output: { ok: { type: string, description: 结果 } }
                        examples: [{ input: {}, output: { ok: yes } }]
                    """.formatted(i, i, i));
        }
        actions.append("""
                  approve_reimburse:
                    title: 报销单审批
                    description: 审核员工费用报销明细
                    steps: []
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                  list_reimburse:
                    title: 报销记录列表
                    description: 查看本人历史费用报销
                    mcp: { read_only: true }
                    steps: []
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                """);
        registry.put(ConchParser.parse("""
                conch: corp_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8080
                title: 企业办公
                description: 综合内部系统
                credentials: {}
                actions:
                %s
                """.formatted(actions)), Origin.OFFICIAL);

        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);
        // 「差旅」在库中不存在，触发降级打分；「查询」出现 200 次（低 IDF），「报销」仅出现 2 次（高 IDF）。
        Map<String, Object> res = catalog.search(ALL_KEY, "查询 差旅报销", null, null, false);
        List<Map<String, Object>> matches = (List<Map<String, Object>>) res.get("matches");
        assertThat(matches).hasSize(20);
        assertThat(matches.subList(0, 2)).extracting(row -> (String) row.get("name"))
                .containsExactlyInAnyOrder("corp_oa__approve_reimburse", "corp_oa__list_reimburse");
    }

    @Test
    @SuppressWarnings("unchecked")
    void fieldWeightPrefersTitleAndNameOverDescriptionNotesAndConch() {
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse("""
                conch: finance_portal
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8080
                title: 发票管理平台
                description: 电子发票归档与核验系统
                credentials: {}
                actions:
                  misc_notice:
                    title: 系统公告
                    description: 读取平台公告通知
                    mcp: { read_only: true }
                    steps: []
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                  audit_record:
                    title: 审计日志
                    description: 读取流水记录
                    notes: 仅包含发票相关的操作流水
                    mcp: { read_only: true }
                    steps: []
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                  check_doc:
                    title: 单据核验
                    description: 校验电子发票真伪与抬头信息
                    mcp: { read_only: true }
                    steps: []
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                  upload_receipt:
                    title: 发票上传
                    description: 上传图片附件
                    steps: []
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                """), Origin.OFFICIAL);

        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);
        List<Map<String, Object>> matches = (List<Map<String, Object>>)
                catalog.search(ALL_KEY, "发票", null, null, false).get("matches");
        assertThat(matches).extracting(row -> (String) row.get("name"))
                .containsExactly(
                        "finance_portal__upload_receipt", // TITLE
                        "finance_portal__check_doc",      // DESCRIPTION
                        "finance_portal__audit_record",   // PARAMS_NOTES
                        "finance_portal__misc_notice");   // CONCH only
    }

    @Test
    @SuppressWarnings("unchecked")
    void handlesUnsegmentedChineseReversedWordOrderSingleHanAndCamelCase() {
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse("""
                conch: hr_oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8080
                title: 人事办公
                description: 考勤与请假流程
                credentials: {}
                actions:
                  list_leave_requests:
                    title: 请假审批列表
                    description: 查看待处理的员工请假审批进度（对应接口 listLeaveRequests）
                    input:
                      employee_badge_no: { type: string, description: 员工工号 }
                      approvalFlowId: { type: string, description: 流程编号 }
                    mcp: { read_only: true }
                    steps: []
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                  delete_draft:
                    title: 删除草稿
                    description: 删除未提交的草稿单据
                    mcp: { destructive: true }
                    steps: []
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                """), Origin.OFFICIAL);

        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);

        // 整句无空格中文 + 词序颠倒（delete_draft 仅从规则包说明继承了「请假」，list_leave_requests 必须排第一）
        assertThat(names(catalog.search(ALL_KEY, "帮我查一下请假审批进度", null, null, false)))
                .containsExactly("hr_oa__list_leave_requests", "hr_oa__delete_draft");
        assertThat(names(catalog.search(ALL_KEY, "审批请假", null, null, false)))
                .containsExactly("hr_oa__list_leave_requests", "hr_oa__delete_draft");
        // 驼峰英文切分（来自说明与入参字段名）
        assertThat(names(catalog.search(ALL_KEY, "leave requests", null, null, false)))
                .containsExactly("hr_oa__list_leave_requests");
        assertThat(names(catalog.search(ALL_KEY, "approval flow", null, null, false)))
                .containsExactly("hr_oa__list_leave_requests");
        // HTTP 入参字段名本身也能搜到
        assertThat(names(catalog.search(ALL_KEY, "employee_badge_no", null, null, false)))
                .containsExactly("hr_oa__list_leave_requests");
        // 单字中文兜底检索
        assertThat(names(catalog.search(ALL_KEY, "删", null, null, false)))
                .containsExactly("hr_oa__delete_draft");
    }

    @Test
    @SuppressWarnings("unchecked")
    void indexesMcpUpstreamToolNameAndNestedInputSchemaProperties() {
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse("""
                conch: git_mcp
                version: 1.0.0
                driver: mcp
                min_crab_version: 1.1.0
                title: 代码平台
                description: 远端代码协作 MCP
                credentials:
                  token: { type: secret, label: 令牌, required: true }
                upstream:
                  url: https://git.example.com/mcp
                  transport: streamable_http
                  auth: { type: headers }
                actions:
                  find_pr:
                    tool: searchPullRequests
                    title: 搜索合并请求
                    description: 检索仓库变更
                    mcp: { read_only: true }
                    input_schema:
                      type: object
                      properties:
                        repositoryOwner:
                          type: string
                          description: 仓库所属组织
                        filters:
                          type: object
                          properties:
                            milestoneTag:
                              type: string
                              description: 里程碑版本标签
                """), Origin.OFFICIAL);

        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);

        // 按上游 MCP 工具名（驼峰或完整名）
        assertThat(names(catalog.search(ALL_KEY, "searchPullRequests", null, null, false)))
                .containsExactly("git_mcp__find_pr");
        assertThat(names(catalog.search(ALL_KEY, "pull requests", null, null, false)))
                .containsExactly("git_mcp__find_pr");
        // 按 MCP input_schema 属性名与嵌套描述
        assertThat(names(catalog.search(ALL_KEY, "repositoryOwner", null, null, false)))
                .containsExactly("git_mcp__find_pr");
        assertThat(names(catalog.search(ALL_KEY, "里程碑版本", null, null, false)))
                .containsExactly("git_mcp__find_pr");
        assertThat(names(catalog.search(ALL_KEY, "milestoneTag", null, null, false)))
                .containsExactly("git_mcp__find_pr");
    }

    @Test
    @SuppressWarnings("unchecked")
    void producesSummaryAndTruncatedNarrowByFacetsWithGroupDrillDownAndKeyIsolation() {
        ConchRegistry registry = new ConchRegistry();
        StringBuilder oaActions = new StringBuilder();
        for (int i = 0; i < 15; i++) {
            oaActions.append(simpleAction("leave_" + i, "approval/leave", "请假单 " + i,
                    "处理员工第 " + i + " 类请假流程", true, false));
        }
        for (int i = 0; i < 10; i++) {
            oaActions.append(simpleAction("expense_" + i, "approval/expense", "报销单 " + i,
                    "报销单 " + i, false, false)); // description == title 时省略 summary
        }
        oaActions.append(simpleAction("purge_log", "approval/expense", "清理归档",
                "这是一段非常长非常长的能力说明用于验证超过八十字时的自动截断效果，确保单条摘要既能帮助模型快速区分相似能力，又不会占用过多上下文空间影响检索效率与后续参数查询体验。",
                false, true));
        oaActions.append(simpleAction("whoami", null, "当前用户", "查看当前登录账号信息", true, false));

        registry.put(ConchParser.parse("""
                conch: oa
                version: 1.0.0
                driver: http
                min_crab_version: 1.10.0
                base_url: http://127.0.0.1:8080
                title: 办公系统
                description: 内部办公门户
                credentials: {}
                groups:
                  approval:
                    title: 审批管理
                    description: 各类审批
                    children:
                      leave: { title: 请假审批, description: 请假相关 }
                      expense: { title: 报销审批, description: 报销相关 }
                actions:
                %s
                """.formatted(oaActions)), Origin.OFFICIAL);

        StringBuilder erpActions = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            erpActions.append(simpleAction("order_" + i, null, "订单 " + i, "查询财务订单 " + i, true, false));
        }
        registry.put(ConchParser.parse("""
                conch: erp
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8081
                title: 财务系统
                description: 财务订单系统
                credentials: {}
                actions:
                %s
                """.formatted(erpActions)), Origin.OFFICIAL);

        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);

        // 1) 跨系统宽查询截断：conches + groups + ungroupedCount + kinds 均按全部命中聚合
        Map<String, Object> broad = catalog.search(ALL_KEY, null, null, null, false, CapabilityKind.READ, false);
        assertThat(broad.get("total")).isEqualTo(24); // 15 leave + 1 whoami + 8 order
        assertThat(broad.get("truncated")).isEqualTo(true);
        assertThat((String) broad.get("hint")).contains("24").contains("narrowBy");
        Map<String, Object> broadNarrow = (Map<String, Object>) broad.get("narrowBy");
        assertThat((List<Map<String, Object>>) broadNarrow.get("conches"))
                .extracting(m -> m.get("conch") + ":" + m.get("count"))
                .containsExactly("oa:16", "erp:8");
        assertThat((List<Map<String, Object>>) broadNarrow.get("groups"))
                .extracting(m -> m.get("group") + ":" + m.get("count"))
                .containsExactly("approval/leave:15");
        assertThat(broadNarrow.get("ungroupedCount")).isEqualTo(9); // 1 whoami + 8 order
        // 已经按 kind=read 筛选，不应重复输出 kinds
        assertThat(broadNarrow).doesNotContainKey("kinds");

        // 2) 指定一级分组 approval 后仍截断（26 条）：自动下钻展示二级子分组，且不输出 conches
        Map<String, Object> drill = catalog.search(ALL_KEY, null, "oa", "approval", false, null, false);
        assertThat(drill.get("total")).isEqualTo(26);
        assertThat(drill.get("truncated")).isEqualTo(true);
        Map<String, Object> drillNarrow = (Map<String, Object>) drill.get("narrowBy");
        assertThat(drillNarrow).doesNotContainKey("conches");
        assertThat((List<Map<String, Object>>) drillNarrow.get("groups"))
                .extracting(m -> m.get("group") + ":" + m.get("count"))
                .containsExactly("approval/leave:15", "approval/expense:11");
        assertThat((Map<String, Object>) drillNarrow.get("kinds"))
                .containsEntry("read", 15)
                .containsEntry("write", 10)
                .containsEntry("sensitive", 1);

        // 3) summary 截断至 80 字，且与 title 相同时省略
        Map<String, Object> expenseRes = catalog.search(ALL_KEY, null, "oa", "approval/expense", false, null, false);
        assertThat(expenseRes).doesNotContainKey("truncated").doesNotContainKey("narrowBy").doesNotContainKey("hint");
        List<Map<String, Object>> expenseMatches = (List<Map<String, Object>>) expenseRes.get("matches");
        assertThat(expenseMatches.get(0)).doesNotContainKey("summary");
        Map<String, Object> purgeRow = expenseMatches.stream()
                .filter(r -> "oa__purge_log".equals(r.get("name"))).findFirst().orElseThrow();
        String summary = (String) purgeRow.get("summary");
        assertThat(summary).endsWith("…");
        assertThat(summary.codePointCount(0, summary.length())).isLessThanOrEqualTo(SearchDocument.SUMMARY_MAX_CODE_POINTS);

        // 4) 权限隔离：只读 Key 查 write/sensitive 返回 0 命中且不泄露写能力，给出只读提示
        Map<String, Object> roWrite = catalog.search(READ_ONLY_KEY, null, "oa", null, false, CapabilityKind.WRITE, false);
        assertThat(roWrite.get("total")).isEqualTo(0);
        assertThat(roWrite.get("hint")).isEqualTo(CapabilitySearch.READ_ONLY_KIND_HINT);

        // 5) 未知分组提示：仅列出当前 Key 可见的分组
        Map<String, Object> badGroup = catalog.search(READ_ONLY_KEY, null, "oa", "nonexistent", false, null, false);
        assertThat(badGroup.get("total")).isEqualTo(0);
        assertThat((String) badGroup.get("hint"))
                .contains("approval/leave")
                .doesNotContain("approval/expense"); // 只读 Key 看不到全是写能力的 expense 组

        // 6) 误把规则包名拼进 group（oa/approval 或 oa:approval/leave）时给出直接纠偏提示，且不泄露不可见包名
        Map<String, Object> slashPrefix = catalog.search(ALL_KEY, null, null, "oa/approval", false, null, false);
        assertThat(slashPrefix.get("total")).isEqualTo(0);
        assertThat((String) slashPrefix.get("hint"))
                .contains("不要带规则包名前缀")
                .contains("conch=\"oa\"")
                .contains("group=\"approval\"");

        Map<String, Object> colonPrefix = catalog.search(ALL_KEY, null, null, "oa:approval/leave", false, null, false);
        assertThat(colonPrefix.get("total")).isEqualTo(0);
        assertThat((String) colonPrefix.get("hint"))
                .contains("conch=\"oa\"")
                .contains("group=\"approval/leave\"");

        ApiKeyPrincipal erpOnly = new ApiKeyPrincipal(
                "k-erp", "erp-only", ApiKeyScope.explicit(false, Set.of("erp"), Set.of(), Set.of(), false, false));
        Map<String, Object> hiddenConchPrefix = catalog.search(erpOnly, null, null, "oa/approval", false, null, false);
        assertThat(hiddenConchPrefix.get("total")).isEqualTo(0);
        assertThat((String) hiddenConchPrefix.get("hint")).doesNotContain("conch=\"oa\"");
    }

    @Test
    @SuppressWarnings("unchecked")
    void rollsUpGroupsToFirstLevelWhenMoreThanEightSubgroupsTruncate() {
        ConchRegistry registry = new ConchRegistry();
        StringBuilder groups = new StringBuilder();
        StringBuilder actions = new StringBuilder();
        for (int p = 0; p < 3; p++) {
            groups.append("  p").append(p).append(":\n")
                    .append("    title: 一级").append(p).append("\n")
                    .append("    children:\n");
            for (int c = 0; c < 4; c++) {
                groups.append("      c").append(c).append(": { title: 二级").append(c).append(" }\n");
                for (int k = 0; k < 2; k++) {
                    actions.append(simpleAction("a_" + p + "_" + c + "_" + k,
                            "p" + p + "/c" + c, "操作 " + p + c + k, "业务处理", true, false));
                }
            }
        }
        registry.put(ConchParser.parse("""
                conch: big_sys
                version: 1.0.0
                driver: http
                min_crab_version: 1.10.0
                base_url: http://127.0.0.1:8080
                title: 大型系统
                description: 多分组系统
                credentials: {}
                groups:
                %s
                actions:
                %s
                """.formatted(groups, actions)), Origin.OFFICIAL);

        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);
        Map<String, Object> res = catalog.search(ALL_KEY, null, "big_sys", null, false, null, false);
        assertThat(res.get("total")).isEqualTo(24);
        assertThat(res.get("truncated")).isEqualTo(true);
        Map<String, Object> narrowBy = (Map<String, Object>) res.get("narrowBy");
        // 12 个二级子组超过 8 个上限，自动上卷到 3 个一级分组
        assertThat((List<Map<String, Object>>) narrowBy.get("groups"))
                .extracting(m -> m.get("group") + ":" + m.get("count"))
                .containsExactly("p0:8", "p1:8", "p2:8");
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchesFiveHundredCapabilitiesAcrossTenSystemsQuicklyAndAccurately() {
        ConchRegistry registry = new ConchRegistry();
        for (int s = 0; s < 10; s++) {
            StringBuilder actions = new StringBuilder();
            for (int a = 0; a < 50; a++) {
                boolean target = (s == 7 && a == 33);
                String title = target ? "差旅报销单提交" : "常规单据查询 " + s + "-" + a;
                String desc = target ? "员工提交出差差旅费与打车票报销申请" : "查询系统常规业务数据列表 " + a;
                actions.append(simpleAction("act_" + a, null, title, desc, !target, false));
            }
            registry.put(ConchParser.parse("""
                    conch: sys_%02d
                    version: 1.0.0
                    driver: http
                    min_crab_version: 1.0.0
                    base_url: http://127.0.0.1:8080
                    title: 系统 %d
                    description: 企业业务系统 %d
                    credentials: {}
                    actions:
                    %s
                    """.formatted(s, s, s, actions)), Origin.OFFICIAL);
        }

        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);
        // 预热缓存后验证亚毫秒～毫秒级检索与精准排第一
        Map<String, Object> first = catalog.search(ALL_KEY, "帮我提交出差差旅报销单", null, null, false);
        long startNs = System.nanoTime();
        Map<String, Object> res = catalog.search(ALL_KEY, "帮我提交出差差旅报销单", null, null, false);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

        List<Map<String, Object>> matches = (List<Map<String, Object>>) res.get("matches");
        assertThat(matches).isNotEmpty();
        assertThat(matches.get(0).get("name")).isEqualTo("sys_07__act_33");
        assertThat(first.get("matches")).isEqualTo(matches);
        assertThat(elapsedMs).isLessThan(100L);
    }

    @SuppressWarnings("unchecked")
    private static List<String> names(Map<String, Object> result) {
        return ((List<Map<String, Object>>) result.get("matches")).stream()
                .map(row -> (String) row.get("name"))
                .toList();
    }

    /**
     * 回归：缓存用整个 ConchDoc 做键时，每个能力查一次缓存都要把整个规则包算一遍哈希，
     * 一个包 1000 个能力时每次搜索约 400 毫秒。改成按对象身份做键后与能力数成线性关系。
     */
    @Test
    @SuppressWarnings("unchecked")
    void searchStaysFastWhenOnePackageHasAThousandCapabilities() {
        StringBuilder actions = new StringBuilder();
        for (int a = 0; a < 1000; a++) {
            boolean target = a == 777;
            actions.append(simpleAction("act_" + a, null,
                    target ? "差旅报销单提交" : "常规单据查询 " + a,
                    target ? "员工提交出差差旅费报销申请" : "查询系统常规业务数据列表 " + a, !target, false));
        }
        ConchRegistry registry = new ConchRegistry();
        registry.put(ConchParser.parse("""
                conch: big_system
                version: 1.0.0
                driver: http
                min_crab_version: 1.0.0
                base_url: http://127.0.0.1:8080
                title: 大系统
                description: 能力很多的企业业务系统
                credentials: {}
                actions:
                %s
                """.formatted(actions)), Origin.OFFICIAL);
        McpCatalog catalog = new McpCatalog(registry, (c, a) -> false, () -> false, 0);
        catalog.search(ALL_KEY, "差旅报销", null, null, false);
        long best = Long.MAX_VALUE;
        Map<String, Object> res = null;
        for (int i = 0; i < 3; i++) {
            long startNs = System.nanoTime();
            res = catalog.search(ALL_KEY, "差旅报销", null, null, false);
            best = Math.min(best, (System.nanoTime() - startNs) / 1_000_000L);
        }
        List<Map<String, Object>> matches = (List<Map<String, Object>>) res.get("matches");
        assertThat(matches.get(0).get("name")).isEqualTo("big_system__act_777");
        assertThat(best).isLessThan(150L);
    }

    private static String simpleAction(
            String name, String group, String title, String description, boolean readOnly, boolean destructive) {
        String groupLine = group == null ? "" : "    group: " + group + "\n";
        return """
                  %s:
                %s    title: %s
                    description: %s
                    mcp: { read_only: %s, destructive: %s }
                    steps: []
                    output: { ok: { type: string, description: 结果 } }
                    examples: [{ input: {}, output: { ok: yes } }]
                """.formatted(name, groupLine, title, description, readOnly, destructive);
    }
}
