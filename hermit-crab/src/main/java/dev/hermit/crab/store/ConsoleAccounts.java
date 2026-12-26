package dev.hermit.crab.store;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

/**
 * 本机控制台一次列表请求的账号状态。只为本次选中的来源检查凭证，不保留密文或明文。
 * 不跨请求缓存，不参与调用授权、登录或规则执行。
 */
public final class ConsoleAccounts {
    private record PackageKey(Origin origin, String conch) {}
    private record Owner(PackageKey pkg, String account) {}

    private final Map<PackageKey, List<Account>> accounts = new HashMap<>();
    private final Map<PackageKey, Map<String, String>> config = new HashMap<>();
    private final Map<Owner, Set<String>> fields = new HashMap<>();
    private final Set<Owner> unreadable = new HashSet<>();

    private ConsoleAccounts() {}

    public static ConsoleAccounts load(DataSource db, CredentialVault vault, Map<String, Origin> sources) {
        ConsoleAccounts result = new ConsoleAccounts();
        if (sources.isEmpty()) {
            return result;
        }
        return Db.transaction(db, connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT origin, conch, account, is_default, created_at FROM accounts
                    ORDER BY origin, conch, created_at, account
                    """); var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var account = AccountStore.read(rows);
                    if (account.origin() == sources.get(account.conch())) {
                        var pkg = new PackageKey(account.origin(), account.conch());
                        result.accounts.computeIfAbsent(pkg, ignored -> new ArrayList<>()).add(account);
                        result.fields.put(new Owner(pkg, account.account()), new HashSet<>());
                    }
                }
            }
            try (var statement = connection.prepareStatement("""
                    SELECT origin, conch, "key", "value" FROM conch_config
                    """); var rows = statement.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("conch");
                    Origin origin = sources.get(name);
                    if (origin != null && origin.name().equals(rows.getString("origin"))) {
                        result.config.computeIfAbsent(new PackageKey(origin, name), ignored -> new HashMap<>())
                                .put(rows.getString("key"), rows.getString("value"));
                    }
                }
            }
            if (!result.fields.isEmpty()) {
                try (var statement = connection.prepareStatement("""
                        SELECT origin, conch, account, field, ciphertext FROM credentials
                        """); var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        String name = rows.getString("conch");
                        Origin origin = sources.get(name);
                        if (origin == null || !origin.name().equals(rows.getString("origin"))) continue;
                        var owner = new Owner(new PackageKey(origin, name), rows.getString("account"));
                        Set<String> names = result.fields.get(owner);
                        if (names == null) continue;
                        String field = rows.getString("field");
                        names.add(field);
                        if (!result.unreadable.contains(owner)
                                && !vault.fieldReadable(origin, name, owner.account(), field, rows.getBytes("ciphertext"))) {
                            result.unreadable.add(owner);
                        }
                    }
                }
            }
            result.accounts.replaceAll((key, value) -> List.copyOf(value));
            result.config.replaceAll((key, value) -> Map.copyOf(value));
            result.fields.replaceAll((key, value) -> Set.copyOf(value));
            return result;
        });
    }

    public List<Account> accounts(Origin origin, String name) {
        return accounts.getOrDefault(new PackageKey(origin, name), List.of());
    }

    public Map<String, String> config(Origin origin, String name) {
        return config.getOrDefault(new PackageKey(origin, name), Map.of());
    }

    public Set<String> fields(Account account) {
        return fields.getOrDefault(new Owner(new PackageKey(account.origin(), account.conch()), account.account()), Set.of());
    }

    public boolean unreadable(Account account) {
        return unreadable.contains(new Owner(new PackageKey(account.origin(), account.conch()), account.account()));
    }
}
