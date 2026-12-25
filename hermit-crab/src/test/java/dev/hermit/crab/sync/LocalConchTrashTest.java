package dev.hermit.crab.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.parse.ConchParser;
import dev.hermit.crab.cli.CrabCommand;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.AuditKind;
import dev.hermit.crab.store.Origin;
import dev.hermit.crab.testing.MutableClock;

class LocalConchTrashTest {

    @TempDir
    Path temp;

    @Test
    void deleteMovesYamlAndIconToTrashAndFreshRestoreRestoresBoth() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T00:00:00Z"));
        try (OpenCrab crab = OpenCrab.open(temp.resolve("basic"))) {
            ConchRegistry registry = new ConchRegistry();
            ConchIcons icons = new ConchIcons(crab.paths);
            LocalConches local = new LocalConches(crab.paths, registry.scoped(Origin.LOCAL), crab.dataSource, () -> false, clock);
            local.onDeleted((name, actor) -> icons.deleteLocal(name));
            local.onLocalIcon(
                    name -> icons.readLocal(name).map(ConchIcons.StoredIcon::bytes),
                    icons::saveLocal,
                    name -> icons.localSha256(name).isPresent());

            byte[] yaml = pingAt("trash_oa", "1.0.0", "https://oa.example").getBytes(StandardCharsets.UTF_8);
            byte[] png = tinyPng();
            local.importBytes(yaml, Actors.CONSOLE);
            icons.saveLocal("trash_oa", png);
            assertThat(icons.localSha256("trash_oa")).isPresent();

            LocalConches.DeleteResult deleted = local.deleteToTrash("trash_oa", Actors.CONSOLE);
            assertThat(deleted.conch()).isEqualTo("trash_oa");
            assertThat(deleted.trashId()).isNotBlank();
            assertThat(deleted.expiresAt()).isEqualTo(Instant.parse("2026-12-18T00:00:00Z"));
            assertThat(crab.paths.localConches().resolve("trash_oa.yaml")).doesNotExist();
            assertThat(icons.localSha256("trash_oa")).isEmpty();
            assertThat(registry.find("trash_oa", Origin.LOCAL)).isEmpty();

            List<LocalConches.TrashEntry> items = local.trash();
            assertThat(items).hasSize(1);
            LocalConches.TrashEntry entry = items.get(0);
            assertThat(entry.id()).isEqualTo(deleted.trashId());
            assertThat(entry.conch()).isEqualTo("trash_oa");
            assertThat(entry.version()).isEqualTo("1.0.0");
            assertThat(entry.driver()).isEqualTo("http");
            assertThat(entry.hasIcon()).isTrue();
            assertThat(entry.broken()).isFalse();
            assertThat(entry.localConflict()).isFalse();
            assertThat(entry.officialExists()).isFalse();

            LocalConches.TrashRestoreResult restored = local.restoreFromTrash(entry.id(), Actors.CONSOLE, false);
            assertThat(restored.imported().conch()).isEqualTo("trash_oa");
            assertThat(restored.imported().version()).isEqualTo("1.0.0");
            assertThat(restored.imported().replaced()).isFalse();
            assertThat(restored.iconRestored()).isTrue();
            assertThat(restored.coexistsWithOfficial()).isFalse();
            assertThat(restored.activeSource()).isEqualTo("LOCAL");
            assertThat(Files.readAllBytes(crab.paths.localConches().resolve("trash_oa.yaml"))).isEqualTo(yaml);
            assertThat(icons.readLocal("trash_oa")).isPresent();
            assertThat(local.trash()).isEmpty();
            assertThat(auditCount(crab, AuditKind.LOCAL_CONCH_TRASH_RESTORED.name())).isEqualTo(1);
        }
    }

    @Test
    void trashExpiresAfterThreeDaysAndAutoPrunes() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T00:00:00Z"));
        try (OpenCrab crab = OpenCrab.open(temp.resolve("ttl"))) {
            LocalConches local = new LocalConches(crab.paths, new ConchRegistry().scoped(Origin.LOCAL), crab.dataSource, () -> false, clock);
            local.importBytes(pingAt("expire_oa", "1.0.0", "https://oa.example").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            LocalConches.DeleteResult deleted = local.deleteToTrash("expire_oa", Actors.CONSOLE);

            clock.advance(Duration.ofDays(3).minusMinutes(1));
            assertThat(local.trash()).hasSize(1);

            clock.advance(Duration.ofMinutes(1));
            // 到达 3 天到期线后，直接恢复抛 404 过期提示并自动删除目录
            assertThatThrownBy(() -> local.restoreFromTrash(deleted.trashId(), Actors.CONSOLE, false))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> {
                        LocalConchException lce = (LocalConchException) ex;
                        assertThat(lce.status()).isEqualTo(404);
                        assertThat(lce.code()).isEqualTo(ErrorCode.NOT_FOUND);
                        assertThat(lce.getMessage()).contains("3 天");
                    });
            assertThat(local.trash()).isEmpty();
            assertThat(crab.paths.localConches().resolve(".trash").resolve(deleted.trashId())).doesNotExist();
        }
    }

    @Test
    void restoreDetectsLocalConflictChecksStaleShaAndSwapsCurrentIntoTrash() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T00:00:00Z"));
        try (OpenCrab crab = OpenCrab.open(temp.resolve("conflict"))) {
            ConchRegistry registry = new ConchRegistry();
            ConchIcons icons = new ConchIcons(crab.paths);
            LocalConches local = new LocalConches(crab.paths, registry.scoped(Origin.LOCAL), crab.dataSource, () -> false, clock);
            local.onDeleted((name, actor) -> icons.deleteLocal(name));
            local.onLocalIcon(
                    name -> icons.readLocal(name).map(ConchIcons.StoredIcon::bytes),
                    icons::saveLocal,
                    icons::deleteLocal,
                    name -> icons.localSha256(name).isPresent());
            AtomicBoolean boundIdentity = new AtomicBoolean(true);
            AtomicInteger widenedCount = new AtomicInteger();
            local.onBoundCheck(name -> boundIdentity.get());
            local.onWidened(name -> widenedCount.incrementAndGet());

            // 1. 删除无图标但含额外地址的 v1.0.0 进入回收站
            byte[] v1 = pingAt("clash_oa", "1.0.0", "https://wider.example").getBytes(StandardCharsets.UTF_8);
            local.importBytes(v1, Actors.CONSOLE);
            LocalConches.DeleteResult deleted = local.deleteToTrash("clash_oa", Actors.CONSOLE);

            // 2. 期间导入了带自定义图标的同名 v2.0.0
            clock.advance(Duration.ofMinutes(5));
            byte[] v2 = pingAt("clash_oa", "2.0.0", "https://oa.example").getBytes(StandardCharsets.UTF_8);
            local.importBytes(v2, Actors.CONSOLE);
            icons.saveLocal("clash_oa", tinyPng());
            assertThat(icons.localSha256("clash_oa")).isPresent();

            // 3. 回收站列表实时标出冲突
            List<LocalConches.TrashEntry> listed = local.trash();
            assertThat(listed).hasSize(1);
            assertThat(listed.get(0).localConflict()).isTrue();
            assertThat(listed.get(0).currentLocalVersion()).isEqualTo("2.0.0");
            assertThat(listed.get(0).sameAsCurrentLocal()).isFalse();

            // 4. 未确认恢复返回 409 CONFLICT，提示用户选择保留哪一份
            Map<String, Object>[] captured = new Map[1];
            assertThatThrownBy(() -> local.restoreFromTrash(deleted.trashId(), Actors.CONSOLE, false))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> {
                        LocalConchException lce = (LocalConchException) ex;
                        assertThat(lce.status()).isEqualTo(409);
                        assertThat(lce.code()).isEqualTo(ErrorCode.CONFLICT);
                        assertThat(lce.replaceConch()).isEqualTo("clash_oa");
                        assertThat(lce.conflictData()).isNotNull();
                        assertThat(lce.conflictData().get("currentVersion")).isEqualTo("2.0.0");
                        assertThat(lce.conflictData().get("restoreVersion")).isEqualTo("1.0.0");
                        assertThat(lce.conflictData().get("widened")).isEqualTo(true);
                        assertThat(lce.conflictData().get("willClearSessions")).isEqualTo(true);
                        assertThat(lce.conflictData().get("boundIdentity")).isEqualTo(true);
                        assertThat(lce.conflictData().get("sameContent")).isEqualTo(false);
                        captured[0] = lce.conflictData();
                    });
            // 选择保留当前（不确认）时：回收站条目和当前本地文件都不变
            assertThat(local.trash()).hasSize(1);
            assertThat(registry.find("clash_oa", Origin.LOCAL).orElseThrow().version().toString()).isEqualTo("2.0.0");

            // 5. 传入过期 baseSha 被 TOCTOU 保护拦截，且不会在回收站里留下多余条目
            assertThatThrownBy(() -> local.restoreFromTrash(
                    deleted.trashId(), Actors.CONSOLE, true, "0".repeat(64)))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> assertThat(((LocalConchException) ex).status()).isEqualTo(409));
            assertThat(local.trash()).hasSize(1);

            // 6. 携带正确 baseSha 确认恢复：老版本 v1.0.0 恢复生效，原本地 v2.0.0（含图标）自动移入回收站保留 3 天
            String baseSha = (String) captured[0].get("baseSha");
            LocalConches.TrashRestoreResult restored = local.restoreFromTrash(
                    deleted.trashId(), Actors.CONSOLE, true, baseSha);
            assertThat(restored.imported().replaced()).isTrue();
            assertThat(restored.imported().version()).isEqualTo("1.0.0");
            assertThat(restored.imported().previousVersion()).isEqualTo("2.0.0");
            assertThat(restored.imported().backupId()).isNull();
            assertThat(restored.replacedTrashId()).isNotBlank();
            assertThat(restored.replacedExpiresAt()).isEqualTo(clock.instant().plus(LocalConches.TRASH_TTL));
            assertThat(widenedCount.get()).isGreaterThanOrEqualTo(2);
            assertThat(local.history("clash_oa")).isEmpty();
            // v1.0.0 原来没有图标，置换后当前不再残留 v2.0.0 的图标
            assertThat(icons.localSha256("clash_oa")).isEmpty();
            // v2.0.0（连同图标）现在就在回收站里，随时可一键换回
            List<LocalConches.TrashEntry> afterSwap = local.trash();
            assertThat(afterSwap).hasSize(1);
            assertThat(afterSwap.get(0).id()).isEqualTo(restored.replacedTrashId());
            assertThat(afterSwap.get(0).version()).isEqualTo("2.0.0");
            assertThat(afterSwap.get(0).hasIcon()).isTrue();
            assertThat(afterSwap.get(0).localConflict()).isTrue();

            // 7. 再次从回收站把 v2.0.0 换回来：图标对称还原，v1.0.0 回到回收站
            LocalConches.TrashRestoreResult swappedBack = local.restoreFromTrash(
                    restored.replacedTrashId(), Actors.CONSOLE, true);
            assertThat(swappedBack.imported().version()).isEqualTo("2.0.0");
            assertThat(swappedBack.iconRestored()).isTrue();
            assertThat(icons.localSha256("clash_oa")).isPresent();
            assertThat(local.trash()).hasSize(1);
            assertThat(local.trash().get(0).version()).isEqualTo("1.0.0");

            // 8. 若当前磁盘存在同名损坏文件，409 预检也会标出 willClearSessions=true，确认后损坏文件移入回收站并恢复好包
            Path diskFile = crab.paths.localConches().resolve("clash_oa.yaml");
            Files.writeString(diskFile, "conch: clash_oa\nversion: [broken\n");
            local.reload(Actors.CONSOLE);
            String v1TrashId = local.trash().get(0).id();
            assertThatThrownBy(() -> local.restoreFromTrash(v1TrashId, Actors.CONSOLE, false))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> {
                        LocalConchException lce = (LocalConchException) ex;
                        assertThat(lce.status()).isEqualTo(409);
                        assertThat(lce.conflictData().get("localBroken")).isEqualTo(true);
                        assertThat(lce.conflictData().get("willClearSessions")).isEqualTo(true);
                    });
            LocalConches.TrashRestoreResult overBroken = local.restoreFromTrash(v1TrashId, Actors.CONSOLE, true);
            assertThat(overBroken.imported().version()).isEqualTo("1.0.0");
            assertThat(overBroken.replacedTrashId()).isNotBlank();
            assertThat(local.trash()).hasSize(1);
            assertThat(local.trash().get(0).broken()).isTrue();
        }
    }

    @Test
    void restoreCoexistsWithSameNamedOfficialWithoutHijackingActiveSource() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T00:00:00Z"));
        try (OpenCrab crab = OpenCrab.open(temp.resolve("official-coexist"))) {
            ConchRegistry registry = new ConchRegistry();
            LocalConches local = new LocalConches(crab.paths, registry.scoped(Origin.LOCAL), crab.dataSource, () -> false, clock);

            local.importBytes(pingAt("corp_oa", "1.0.0", "https://oa.example").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            LocalConches.DeleteResult deleted = local.deleteToTrash("corp_oa", Actors.CONSOLE);

            // 删除后本机安装了同名 Reef 正式包 v2.3.0 并生效
            registry.put(ConchParser.parse(pingAt("corp_oa", "2.3.0", "https://oa.example")), Origin.OFFICIAL);
            assertThat(registry.installed("corp_oa").orElseThrow().origin()).isEqualTo(Origin.OFFICIAL);

            List<LocalConches.TrashEntry> items = local.trash();
            assertThat(items).hasSize(1);
            assertThat(items.get(0).localConflict()).isFalse();
            assertThat(items.get(0).officialExists()).isTrue();
            assertThat(items.get(0).officialVersion()).isEqualTo("2.3.0");

            // 直接恢复：与正式包并存，不抢占正式包生效来源
            LocalConches.TrashRestoreResult restored = local.restoreFromTrash(deleted.trashId(), Actors.CONSOLE, false);
            assertThat(restored.coexistsWithOfficial()).isTrue();
            assertThat(restored.officialVersion()).isEqualTo("2.3.0");
            assertThat(restored.activeSource()).isEqualTo("OFFICIAL");
            assertThat(restored.replacedTrashId()).isNull();
            assertThat(registry.installed("corp_oa").orElseThrow().origin()).isEqualTo(Origin.OFFICIAL);
            assertThat(registry.find("corp_oa", Origin.LOCAL)).isPresent();
        }
    }

    @Test
    void brokenFileInTrashStaysExportableOnValidationFailureAndSupportsMultipleDeletesAndPurge() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T00:00:00Z"));
        try (OpenCrab crab = OpenCrab.open(temp.resolve("broken-and-purge"))) {
            LocalConches local = new LocalConches(crab.paths, new ConchRegistry().scoped(Origin.LOCAL), crab.dataSource, () -> false, clock);

            // 写入损坏 YAML -> reload 记为 broken -> delete 移入回收站
            Path brokenFile = crab.paths.localConches().resolve("bad_oa.yaml");
            Files.writeString(brokenFile, "conch: bad_oa\nversion: [broken\n");
            local.reload(Actors.CONSOLE);
            LocalConches.DeleteResult brokenDeleted = local.deleteToTrash("bad_oa", Actors.CONSOLE);

            assertThat(local.trash()).hasSize(1);
            assertThat(local.trash().get(0).broken()).isTrue();

            // 尝试恢复坏包抛 400 且保留在回收站中可导出
            assertThatThrownBy(() -> local.restoreFromTrash(brokenDeleted.trashId(), Actors.CONSOLE, false))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> assertThat(((LocalConchException) ex).status()).isEqualTo(400));
            assertThat(local.trash()).hasSize(1);
            LocalConches.Export exported = local.exportTrash(brokenDeleted.trashId());
            assertThat(new String(exported.bytes(), StandardCharsets.UTF_8)).contains("conch: bad_oa");

            // 同一包多次删除各自独立保留
            clock.advance(Duration.ofSeconds(1));
            local.importBytes(pingAt("dup_oa", "1.0.0", "https://oa.example").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            LocalConches.DeleteResult del1 = local.deleteToTrash("dup_oa", Actors.CONSOLE);
            clock.advance(Duration.ofSeconds(1));
            local.importBytes(pingAt("dup_oa", "1.1.0", "https://oa.example").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            LocalConches.DeleteResult del2 = local.deleteToTrash("dup_oa", Actors.CONSOLE);
            assertThat(del1.trashId()).isNotEqualTo(del2.trashId());
            assertThat(local.trash()).hasSize(3);

            // 彻底删除单条 & 清空回收站
            local.purgeTrash(del1.trashId(), Actors.CONSOLE);
            assertThat(local.trash()).hasSize(2);
            int emptied = local.emptyTrash(Actors.CONSOLE);
            assertThat(emptied).isEqualTo(2);
            assertThat(local.trash()).isEmpty();
            assertThat(auditCount(crab, AuditKind.LOCAL_CONCH_TRASH_PURGED.name())).isEqualTo(2);
        }
    }

    @Test
    void cliLocalTrashCommandsWorkEndToEnd() throws Exception {
        Path home = temp.resolve("cli-trash");
        Files.createDirectories(home);
        Function<String, String> env = key -> "HERMIT_HOME".equals(key) ? home.toString() : null;
        Path file = home.resolve("v1.yaml");
        Files.writeString(file, pingAt("cli_oa", "1.0.0", "https://oa.example"));

        assertThat(runCli(env, new ByteArrayOutputStream(), new ByteArrayOutputStream(),
                "local", "import", file.toString())).isZero();

        ByteArrayOutputStream delOut = new ByteArrayOutputStream();
        assertThat(runCli(env, delOut, new ByteArrayOutputStream(), "local", "delete", "cli_oa")).isZero();
        assertThat(delOut.toString(StandardCharsets.UTF_8)).contains("cli_oa deleted").contains("trash:");

        ByteArrayOutputStream listOut = new ByteArrayOutputStream();
        assertThat(runCli(env, listOut, new ByteArrayOutputStream(), "local", "trash")).isZero();
        String line = listOut.toString(StandardCharsets.UTF_8).trim();
        assertThat(line).contains("cli_oa 1.0.0");
        String trashId = line.split("\\s+")[0];

        // 制造本地冲突后不带 --replace 应失败，带 --replace 成功置换恢复（v2.0.0 进入回收站）
        Path file2 = home.resolve("v2.yaml");
        Files.writeString(file2, pingAt("cli_oa", "2.0.0", "https://oa.example"));
        assertThat(runCli(env, new ByteArrayOutputStream(), new ByteArrayOutputStream(),
                "local", "import", file2.toString())).isZero();

        ByteArrayOutputStream conflictErr = new ByteArrayOutputStream();
        assertThat(runCli(env, new ByteArrayOutputStream(), conflictErr,
                "local", "trash-restore", trashId)).isEqualTo(1);
        assertThat(conflictErr.toString(StandardCharsets.UTF_8)).contains("已存在同名本地规则包");

        ByteArrayOutputStream restoreOut = new ByteArrayOutputStream();
        assertThat(runCli(env, restoreOut, new ByteArrayOutputStream(),
                "local", "trash-restore", "--replace", trashId)).isZero();
        assertThat(restoreOut.toString(StandardCharsets.UTF_8))
                .contains("cli_oa 1.0.0 已恢复")
                .contains("原本地版本已移入回收站");

        // 此时回收站里已有刚换进去的 v2.0.0；再删一次 v1.0.0 后回收站有 2 条，trash-empty 一次清空
        assertThat(runCli(env, new ByteArrayOutputStream(), new ByteArrayOutputStream(),
                "local", "delete", "cli_oa")).isZero();
        ByteArrayOutputStream emptyOut = new ByteArrayOutputStream();
        assertThat(runCli(env, emptyOut, new ByteArrayOutputStream(), "local", "trash-empty")).isZero();
        assertThat(emptyOut.toString(StandardCharsets.UTF_8)).contains("purged 2");
    }

    @Test
    void trashAndIconsRejectSymlinksAndRestoreGuardsNonRegularOrOversizedFiles() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T00:00:00Z"));
        try (OpenCrab crab = OpenCrab.open(temp.resolve("hardening"))) {
            ConchRegistry registry = new ConchRegistry();
            ConchIcons icons = new ConchIcons(crab.paths);
            LocalConches local = new LocalConches(crab.paths, registry.scoped(Origin.LOCAL), crab.dataSource, () -> false, clock);
            AtomicBoolean iconAlreadyGoneInOnDeleted = new AtomicBoolean(false);
            local.onDeleted((name, actor) -> iconAlreadyGoneInOnDeleted.set(icons.localSha256(name).isEmpty()));
            local.onLocalIcon(
                    name -> icons.readLocal(name).map(ConchIcons.StoredIcon::bytes),
                    icons::saveLocal,
                    icons::deleteLocal,
                    name -> icons.localSha256(name).isPresent());

            // 1. 删除时在锁内先清本地图标，再触发 onDeleted 回调，消除释放锁后删图标的竞态窗口
            local.importBytes(pingAt("race_oa", "1.0.0", "https://oa.example").getBytes(StandardCharsets.UTF_8), Actors.CONSOLE);
            icons.saveLocal("race_oa", tinyPng());
            LocalConches.DeleteResult deleted = local.deleteToTrash("race_oa", Actors.CONSOLE);
            assertThat(iconAlreadyGoneInOnDeleted).isTrue();
            assertThat(icons.localSha256("race_oa")).isEmpty();

            // 2. .trash 下没有合法 meta.json 的陌生目录：purgeTrash 报 404 且绝不删除
            Path rogueDir = crab.paths.localConches().resolve(".trash").resolve("rogue_entry");
            Files.createDirectories(rogueDir);
            Files.writeString(rogueDir.resolve("keep.txt"), "do-not-delete");
            assertThatThrownBy(() -> local.purgeTrash("rogue_entry", Actors.CONSOLE))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> assertThat(((LocalConchException) ex).status()).isEqualTo(404));
            assertThat(rogueDir.resolve("keep.txt")).exists();

            // 3. restoreFromTrash(confirm=false) 面对磁盘同名符号链接 / 目录 / 超 1 MiB 文件时均不得抛 NPE
            Path targetPath = crab.paths.localConches().resolve("race_oa.yaml");
            Path outsideYaml = temp.resolve("outside-race.yaml");
            Files.writeString(outsideYaml, pingAt("race_oa", "9.9.9", "https://outside.example"));
            Files.createSymbolicLink(targetPath, outsideYaml);
            assertThatThrownBy(() -> local.restoreFromTrash(deleted.trashId(), Actors.CONSOLE, false))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> assertThat(((LocalConchException) ex).status()).isEqualTo(400));
            Files.deleteIfExists(targetPath);

            Files.createDirectories(targetPath);
            assertThatThrownBy(() -> local.restoreFromTrash(deleted.trashId(), Actors.CONSOLE, false))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> assertThat(((LocalConchException) ex).status()).isEqualTo(400));
            Files.deleteIfExists(targetPath);

            Files.write(targetPath, new byte[LocalConches.MAX_BYTES + 16]);
            assertThatThrownBy(() -> local.restoreFromTrash(deleted.trashId(), Actors.CONSOLE, false))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> {
                        LocalConchException lce = (LocalConchException) ex;
                        assertThat(lce.status()).isEqualTo(409);
                        assertThat(lce.conflictData().get("localBroken")).isEqualTo(true);
                    });
            Files.deleteIfExists(targetPath);

            // 4. .trash 父目录被替换成符号链接时，trash/purgeTrash/emptyTrash 拒绝穿越且不动外部目录
            Path outsideTrash = temp.resolve("outside-trash");
            Path outsideEntry = outsideTrash.resolve(deleted.trashId());
            Files.createDirectories(outsideEntry);
            Files.writeString(outsideEntry.resolve("sentinel.txt"), "safe");
            Path realTrash = crab.paths.localConches().resolve(".trash");
            Path backupTrash = temp.resolve("real-trash-backup");
            Files.move(realTrash, backupTrash);
            Files.createSymbolicLink(realTrash, outsideTrash);
            assertThat(local.trash()).isEmpty();
            assertThat(local.emptyTrash(Actors.CONSOLE)).isZero();
            assertThatThrownBy(() -> local.purgeTrash(deleted.trashId(), Actors.CONSOLE))
                    .isInstanceOf(LocalConchException.class)
                    .satisfies(ex -> assertThat(((LocalConchException) ex).status()).isEqualTo(404));
            assertThat(outsideEntry.resolve("sentinel.txt")).exists();

            // 5. ConchIcons 对 .icons 符号链接在读/写/删全路径拒绝且不动外部文件
            Path outsideIcons = temp.resolve("outside-icons");
            Files.createDirectories(outsideIcons);
            Path outsideIcon = outsideIcons.resolve("race_oa.bin");
            Files.write(outsideIcon, tinyPng());
            Path iconsDir = crab.paths.localConches().resolve(".icons");
            if (Files.exists(iconsDir)) {
                Files.deleteIfExists(iconsDir);
            }
            Files.createSymbolicLink(iconsDir, outsideIcons);
            assertThat(icons.localSha256("race_oa")).isEmpty();
            assertThat(icons.readLocal("race_oa")).isEmpty();
            assertThat(icons.deleteLocal("race_oa")).isFalse();
            assertThat(outsideIcon).exists();
            assertThatThrownBy(() -> icons.saveLocal("race_oa", tinyPng()))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    private static int runCli(
            Function<String, String> env,
            ByteArrayOutputStream out,
            ByteArrayOutputStream err,
            String... args
    ) {
        return new CrabCommand().run(
                args,
                env,
                InputStream.nullInputStream(),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private static String pingAt(String conch, String version, String baseUrl) {
        return """
                conch: %s
                version: %s
                driver: http
                min_crab_version: 1.0.0
                title: 测试规则包
                description: 回收站测试
                base_url: %s
                credentials: {}
                actions:
                  ping:
                    title: 探测
                    description: 探测接口
                    steps:
                      - request:
                          method: GET
                          path: /ping
                    output:
                      ok: {type: string, description: 结果}
                    examples:
                      - input: {}
                        output: {ok: yes}
                    notes: 测试
                    related: []
                """.formatted(conch, version, baseUrl);
    }

    private static byte[] tinyPng() throws Exception {
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    private static int auditCount(OpenCrab crab, String kind) throws Exception {
        try (Connection conn = crab.dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM config_audit WHERE kind = ?")) {
            ps.setString(1, kind);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }
}
