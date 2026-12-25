package dev.hermit.reef.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ReefPropertiesTest {

    private static final String CONFIGURED = "configured-agent-token";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(EnableReef.class);

    @EnableConfigurationProperties(ReefProperties.class)
    static class EnableReef {
    }

    @Test
    void blankTokenDoesNotWarnFromPropertiesOrEchoTheValue() {
        assertThat(warningTexts("")).isEmpty();
        assertThat(warningTexts(null)).isEmpty();
        List<String> messages = capture("   ").stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertThat(messages).noneMatch(message -> message.contains("   "));
        assertThat(warningTexts("   ")).isEmpty();
    }

    @Test
    void configuredTokenDoesNotWarnOrAppearInTheLog() {
        List<ILoggingEvent> events = capture(CONFIGURED);
        assertThat(events).noneMatch(event -> event.getLevel() == Level.WARN);
        assertThat(events).noneMatch(event -> event.getFormattedMessage().contains(CONFIGURED));
    }

    @Test
    void blankTokenIsUnsetAndARealTokenIsKept() {
        ReefProperties blank = new ReefProperties();
        blank.setAgentToken("   ");
        assertThat(blank.configuredAgentToken()).isNull();

        ReefProperties configured = new ReefProperties();
        configured.setAgentToken(CONFIGURED);
        assertThat(configured.configuredAgentToken()).isEqualTo(CONFIGURED);
    }

    @Test
    void retentionCronDefaultsToThreeUtcAndRejectsBlankOrInvalidExpressions() {
        ReefProperties defaults = new ReefProperties();
        defaults.validate();
        assertThat(defaults.getRetentionCron()).isEqualTo("0 0 3 * * *");

        assertThatThrownBy(() -> {
            ReefProperties blank = new ReefProperties();
            blank.setRetentionCron("   ");
            blank.validate();
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hermit.reef.retention-cron");

        runner.withPropertyValues("hermit.reef.retention-cron=0 3 * * *").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .rootCause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("hermit.reef.retention-cron");
        });
        runner.withPropertyValues("hermit.reef.retention-cron=0 30 4 * * *").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ReefProperties.class).getRetentionCron()).isEqualTo("0 30 4 * * *");
        });
    }

    @Test
    void blankDataDirUsesTheSameMessageAsDirectoryCreation() {
        ReefProperties blank = new ReefProperties();
        blank.setDataDir("   ");
        assertThatThrownBy(blank::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(ReefProperties.BLANK_DATA_DIR_MESSAGE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "1.2", "v1.0.0", "1.0.0+build"})
    void latestCrabVersionMustBeSemver(String version) {
        assertThatThrownBy(() -> {
            ReefProperties properties = new ReefProperties();
            properties.setLatestCrabVersion(version);
            properties.validate();
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hermit.reef.latest-crab-version");

        runner.withPropertyValues("hermit.reef.latest-crab-version=" + version).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .rootCause()
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("hermit.reef.latest-crab-version");
        });
    }

    @Test
    void blankLatestCrabVersionStillMeansNoUpgradeHint() {
        ReefProperties defaults = new ReefProperties();
        defaults.validate();
        assertThat(defaults.latestCrabVersionOrNull()).isNull();

        ReefProperties spaces = new ReefProperties();
        spaces.setLatestCrabVersion("   ");
        spaces.validate();
        assertThat(spaces.latestCrabVersionOrNull()).isNull();

        ReefProperties current = new ReefProperties();
        current.setLatestCrabVersion("1.2.3");
        current.validate();
        assertThat(current.latestCrabVersionOrNull()).isEqualTo("1.2.3");

        // 回归：首尾空格能过校验，取值时也要去掉，否则设置页会把它当成改过的值写进库。
        ReefProperties padded = new ReefProperties();
        padded.setLatestCrabVersion(" 1.2.3 ");
        padded.validate();
        assertThat(padded.latestCrabVersionOrNull()).isEqualTo("1.2.3");

        ReefProperties prerelease = new ReefProperties();
        prerelease.setLatestCrabVersion("1.2.3-alpha.1");
        prerelease.validate();
        assertThat(prerelease.latestCrabVersionOrNull()).isEqualTo("1.2.3-alpha.1");

        runner.withPropertyValues("hermit.reef.latest-crab-version=").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ReefProperties.class).latestCrabVersionOrNull()).isNull();
        });
        runner.withPropertyValues("hermit.reef.latest-crab-version=1.2.3").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ReefProperties.class).latestCrabVersionOrNull()).isEqualTo("1.2.3");
        });
    }

    @Test
    void nonHttpDownloadUrlIsOmittedWithoutFailingStartup() {
        ReefProperties javascript = new ReefProperties();
        javascript.setLatestCrabVersion("1.2.3");
        javascript.setCrabDownloadUrl("javascript:alert(1)");
        javascript.validate();
        assertThat(javascript.crabDownloadUrlOrNull()).isNull();
        assertThat(javascript.latestCrabVersionOrNull()).isEqualTo("1.2.3");

        ReefProperties disguised = new ReefProperties();
        disguised.setCrabDownloadUrl("javascript:alert(\"https://example.invalid\")");
        disguised.validate();
        assertThat(disguised.crabDownloadUrlOrNull()).isNull();

        ReefProperties https = new ReefProperties();
        https.setCrabDownloadUrl("https://example.invalid/crab.jar");
        https.validate();
        assertThat(https.crabDownloadUrlOrNull()).isEqualTo("https://example.invalid/crab.jar");

        ReefProperties http = new ReefProperties();
        http.setCrabDownloadUrl("http://127.0.0.1:9/crab.jar");
        http.validate();
        assertThat(http.crabDownloadUrlOrNull()).isEqualTo("http://127.0.0.1:9/crab.jar");

        runner.withPropertyValues(
                        "hermit.reef.latest-crab-version=1.2.3",
                        "hermit.reef.crab-download-url=javascript:alert(1)")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ReefProperties.class).crabDownloadUrlOrNull()).isNull();
                    assertThat(context.getBean(ReefProperties.class).latestCrabVersionOrNull()).isEqualTo("1.2.3");
                });
    }

    @Test
    void authorDefaultsToNullTrimsValidValuesAndRejectsTooLongOrControlChars() {
        ReefProperties defaults = new ReefProperties();
        defaults.validate();
        assertThat(defaults.authorOrNull()).isNull();

        ReefProperties spaces = new ReefProperties();
        spaces.setAuthor("   ");
        spaces.validate();
        assertThat(spaces.authorOrNull()).isNull();

        ReefProperties trimmed = new ReefProperties();
        trimmed.setAuthor("  A-Coldsky  ");
        trimmed.validate();
        assertThat(trimmed.authorOrNull()).isEqualTo("A-Coldsky");

        String exactLimit = "a".repeat(ReefProperties.MAX_AUTHOR_LENGTH);
        ReefProperties maxLen = new ReefProperties();
        maxLen.setAuthor(exactLimit);
        maxLen.validate();
        assertThat(maxLen.authorOrNull()).isEqualTo(exactLimit);

        assertThatThrownBy(() -> {
            ReefProperties tooLong = new ReefProperties();
            tooLong.setAuthor("a".repeat(ReefProperties.MAX_AUTHOR_LENGTH + 1));
            tooLong.validate();
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hermit.reef.author");

        assertThatThrownBy(() -> {
            ReefProperties withNewline = new ReefProperties();
            withNewline.setAuthor("Alice\nBob");
            withNewline.validate();
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hermit.reef.author");

        assertThatThrownBy(() -> {
            ReefProperties withTab = new ReefProperties();
            withTab.setAuthor("Alice\tBob");
            withTab.validate();
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hermit.reef.author");

        runner.withPropertyValues("hermit.reef.author=  Hermit Author  ").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(ReefProperties.class).authorOrNull()).isEqualTo("Hermit Author");
        });
        runner.withPropertyValues("hermit.reef.author=" + "x".repeat(ReefProperties.MAX_AUTHOR_LENGTH + 1))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("hermit.reef.author");
                });
    }

    @Test
    void minCrabVersionAndOfflineGraceHoursValidateRangeAndRelationship() {
        ReefProperties defaults = new ReefProperties();
        defaults.validate();
        assertThat(defaults.minCrabVersionOrNull()).isNull();
        assertThat(defaults.getOfflineGraceHours()).isEqualTo(8);

        ReefProperties valid = new ReefProperties();
        valid.setLatestCrabVersion("1.18.0");
        valid.setMinCrabVersion(" 1.15.0 ");
        valid.setOfflineGraceHours(24);
        valid.validate();
        assertThat(valid.minCrabVersionOrNull()).isEqualTo("1.15.0");
        assertThat(valid.getOfflineGraceHours()).isEqualTo(24);

        assertThatThrownBy(() -> {
            ReefProperties badSemver = new ReefProperties();
            badSemver.setMinCrabVersion("v1.15.0");
            badSemver.validate();
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hermit.reef.min-crab-version");

        assertThatThrownBy(() -> {
            ReefProperties inverted = new ReefProperties();
            inverted.setLatestCrabVersion("1.15.0");
            inverted.setMinCrabVersion("1.16.0");
            inverted.validate();
        }).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("hermit.reef.min-crab-version");

        for (int badHours : new int[] {0, -5, 721}) {
            assertThatThrownBy(() -> {
                ReefProperties badGrace = new ReefProperties();
                badGrace.setOfflineGraceHours(badHours);
                badGrace.validate();
            }).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("hermit.reef.offline-grace-hours");
        }
    }

    @Test
    void retentionDaysValidateDefaultsZeroDisableAndBounds() {
        ReefProperties defaults = new ReefProperties();
        defaults.validate();
        assertThat(defaults.getReportRetentionDays()).isEqualTo(90);
        assertThat(defaults.getHourlyCountRetentionDays()).isEqualTo(365);
        assertThat(defaults.getAuditRetentionDays()).isEqualTo(365);
        assertThat(defaults.getAlertRetentionDays()).isEqualTo(180);
        assertThat(defaults.getIssueReportRetentionDays()).isEqualTo(180);

        ReefProperties disabled = new ReefProperties();
        disabled.setReportRetentionDays(1);
        disabled.setHourlyCountRetentionDays(0);
        disabled.setAuditRetentionDays(0);
        disabled.setAlertRetentionDays(0);
        disabled.setIssueReportRetentionDays(0);
        disabled.validate();

        ReefProperties upperBound = new ReefProperties();
        upperBound.setReportRetentionDays(ReefProperties.MAX_RETENTION_DAYS);
        upperBound.setHourlyCountRetentionDays(ReefProperties.MAX_RETENTION_DAYS);
        upperBound.setAuditRetentionDays(ReefProperties.MAX_RETENTION_DAYS);
        upperBound.setAlertRetentionDays(ReefProperties.MAX_RETENTION_DAYS);
        upperBound.setIssueReportRetentionDays(ReefProperties.MAX_RETENTION_DAYS);
        upperBound.validate();

        for (int bad : new int[] {0, -1, ReefProperties.MAX_RETENTION_DAYS + 1}) {
            assertThatThrownBy(() -> {
                ReefProperties p = new ReefProperties();
                p.setReportRetentionDays(bad);
                p.validate();
            }).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("hermit.reef.report-retention-days");
        }

        for (String key : List.of(
                "hermit.reef.hourly-count-retention-days",
                "hermit.reef.audit-retention-days",
                "hermit.reef.alert-retention-days",
                "hermit.reef.issue-report-retention-days")) {
            for (int bad : new int[] {-1, ReefProperties.MAX_RETENTION_DAYS + 1}) {
                runner.withPropertyValues(key + "=" + bad).run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(key);
                });
            }
            runner.withPropertyValues(key + "=0").run(context -> assertThat(context).hasNotFailed());
        }
    }

    private static List<String> warningTexts(String token) {
        return capture(token).stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    private static List<ILoggingEvent> capture(String token) {
        Logger logger = (Logger) LoggerFactory.getLogger(ReefProperties.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ReefProperties properties = new ReefProperties();
            properties.setAgentToken(token);
            properties.validate();
            return List.copyOf(appender.list);
        } finally {
            logger.detachAppender(appender);
        }
    }
}
