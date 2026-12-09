package dev.hermit.crab.runtime;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.function.Function;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

import dev.hermit.crab.CrabMain;

/**
 * 判断当前 Crab 进程是否处于「受控模式」（Managed Mode）：
 * <ul>
 *   <li>若 {@link CrabMain} 所在 JAR 的 {@code META-INF/MANIFEST.MF} 含 {@code Hermit-Managed-Mode: true}
 *       （由 Maven shade 打包独立可执行 {@code -all.jar} 时写入），则强制开启，不可由配置或环境变量关闭；</li>
 *   <li>否则（开发环境 {@code target/classes}、单元测试或普通 JAR）回退检查环境变量
 *       {@code HERMIT_CRAB_MANAGED}（{@code true} 或 {@code 1} 开启）。</li>
 * </ul>
 */
public final class ManagedMode {

    public static final String MANIFEST_HEADER = "Hermit-Managed-Mode";
    public static final String ENV = "HERMIT_CRAB_MANAGED";

    private static volatile Boolean cachedManifestValue;

    private ManagedMode() {
    }

    public static boolean detect(Function<String, String> environment) {
        if (isManifestManaged()) {
            return true;
        }
        if (environment == null) {
            return false;
        }
        String raw = environment.apply(ENV);
        if (raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        return "true".equalsIgnoreCase(trimmed) || "1".equals(trimmed);
    }

    public static boolean isManifestManaged() {
        Boolean cached = cachedManifestValue;
        if (cached != null) {
            return cached;
        }
        boolean detected = readOwnJarManifestManaged();
        cachedManifestValue = detected;
        return detected;
    }

    private static boolean readOwnJarManifestManaged() {
        CodeSource source = CrabMain.class.getProtectionDomain().getCodeSource();
        if (source == null) {
            return false;
        }
        URL location = source.getLocation();
        if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) {
            return false;
        }
        Path path;
        try {
            path = Path.of(location.toURI());
        } catch (URISyntaxException | IllegalArgumentException ex) {
            return false;
        }
        if (!Files.isRegularFile(path)) {
            return false;
        }
        String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (!name.endsWith(".jar")) {
            return false;
        }
        try (JarFile jar = new JarFile(path.toFile())) {
            Manifest manifest = jar.getManifest();
            if (manifest == null || manifest.getMainAttributes() == null) {
                return false;
            }
            String value = manifest.getMainAttributes().getValue(MANIFEST_HEADER);
            return value != null && "true".equalsIgnoreCase(value.trim());
        } catch (IOException ex) {
            return false;
        }
    }
}
