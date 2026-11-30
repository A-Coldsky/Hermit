package dev.hermit.crab.mcp;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SearchTokenizerTest {

    @Test
    void splitsCamelCaseAcronymsUnderscoresAndKeepsOAuthIntact() {
        assertThat(SearchTokenizer.tokenizeText("listLeaveRequests"))
                .containsExactly("list", "leave", "requests");
        assertThat(SearchTokenizer.tokenizeText("getHTTPUrl"))
                .containsExactly("get", "http", "url");
        assertThat(SearchTokenizer.tokenizeText("OAuthToken"))
                .containsExactly("oauth", "token");
        assertThat(SearchTokenizer.tokenizeText("useOAuthToken"))
                .containsExactly("use", "oauth", "token");
        assertThat(SearchTokenizer.tokenizeText("IDCard_number"))
                .containsExactly("id", "card", "number");
        assertThat(SearchTokenizer.tokenizeText("oa__leave_apply"))
                .containsExactly("oa", "leave", "apply");
    }

    @Test
    void generatesCjkBigramsSingleHanAndMixedTokens() {
        assertThat(SearchTokenizer.tokenizeText("请假审批"))
                .containsExactly("请假", "假审", "审批");
        assertThat(SearchTokenizer.tokenizeText("查OA待办"))
                .containsExactly("查", "oa", "待办");
        assertThat(SearchTokenizer.tokenizeText("　ＯＡ　待办 "))
                .containsExactly("oa", "待办");
        assertThat(SearchTokenizer.isSingleHanToken("查")).isTrue();
        assertThat(SearchTokenizer.isSingleHanToken("查询")).isFalse();
        assertThat(SearchTokenizer.isSingleHanToken("a")).isFalse();
    }

    @Test
    void dropsConversationalFillersOnlyWhenMeaningfulTokensExist() {
        SearchTokenizer.QuerySpec sentence = SearchTokenizer.parseQuery("帮我查看一下请假审批");
        assertThat(sentence.allTokens())
                .doesNotContain("帮我", "一下")
                .contains("查看", "请假", "审批");

        SearchTokenizer.QuerySpec onlyFiller = SearchTokenizer.parseQuery("帮我 一下");
        assertThat(onlyFiller.allTokens()).containsExactly("帮我", "一下");

        SearchTokenizer.QuerySpec punctuationOnly = SearchTokenizer.parseQuery("   ，。！？  ");
        assertThat(punctuationOnly.isEmpty()).isTrue();
    }

    @Test
    void capsClausesAndTokensForHugeInputs() {
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            huge.append("keyword").append(i).append(' ');
        }
        SearchTokenizer.QuerySpec spec = SearchTokenizer.parseQuery(huge.toString());
        assertThat(spec.clauses().size()).isLessThanOrEqualTo(SearchTokenizer.MAX_CLAUSES);
        assertThat(spec.allTokens().size()).isLessThanOrEqualTo(SearchTokenizer.MAX_QUERY_TOKENS);

        // 单条超长中文也会被总 token 上限截断。
        StringBuilder longCjk = new StringBuilder();
        for (int i = 0; i < 120; i++) {
            longCjk.append((char) (0x4e00 + i));
        }
        SearchTokenizer.QuerySpec cjkSpec = SearchTokenizer.parseQuery(longCjk.toString());
        assertThat(cjkSpec.allTokens().size()).isEqualTo(SearchTokenizer.MAX_QUERY_TOKENS);
    }

    @Test
    void parsesCommaAndWhitespaceSeparatedClauses() {
        SearchTokenizer.QuerySpec spec = SearchTokenizer.parseQuery("OA，待办、请假;审批");
        assertThat(spec.clauses()).extracting(SearchTokenizer.QueryClause::rawNormalized)
                .containsExactly("oa", "待办", "请假", "审批");
        assertThat(spec.allTokens()).isEqualTo(List.of("oa", "待办", "请假", "审批"));
    }
}
