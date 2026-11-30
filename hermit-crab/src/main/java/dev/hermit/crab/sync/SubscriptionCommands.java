package dev.hermit.crab.sync;

import java.time.Clock;
import java.util.concurrent.locks.Lock;

import javax.sql.DataSource;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.AuditKind;
import dev.hermit.crab.store.AuditLog;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.store.Origin;

/**
 * Unsubscribe shared by sync and by a Crab that has no {@code reef.url}.
 * The authorized ConchDoc already handed to the engine is not replaced (audit A01).
 */
public final class SubscriptionCommands {
    private SubscriptionCommands() {
    }

    public static void unsubscribe(
            Lock syncLock,
            CrabPaths paths,
            ConchRegistry registry,
            DisabledConches disabledConches,
            Subscriptions subscriptions,
            DataSource dataSource,
            String conch,
            String actor
    ) {
        unsubscribe(syncLock, paths, registry, disabledConches, subscriptions, dataSource, conch, actor, Clock.systemUTC());
    }

    public static void unsubscribe(
            Lock syncLock,
            CrabPaths paths,
            ConchRegistry registry,
            DisabledConches disabledConches,
            Subscriptions subscriptions,
            DataSource dataSource,
            String conch,
            String actor,
            Clock clock
    ) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        Clock resolvedClock = clock == null ? Clock.systemUTC() : clock;
        if (syncLock == null) {
            unsubscribeLocked(paths, registry, disabledConches, subscriptions, dataSource, conch, actor, resolvedClock);
            return;
        }
        syncLock.lock();
        try {
            unsubscribeLocked(paths, registry, disabledConches, subscriptions, dataSource, conch, actor, resolvedClock);
        } finally {
            syncLock.unlock();
        }
    }

    private static void unsubscribeLocked(
            CrabPaths paths,
            ConchRegistry registry,
            DisabledConches disabledConches,
            Subscriptions subscriptions,
            DataSource dataSource,
            String conch,
            String actor,
            Clock clock
    ) {
        if (!ConchValidator.isConchName(conch)) {
            throw new SubscriptionException(400, ErrorCode.INVALID_INPUT, SubscriptionException.NAME_INVALID);
        }
        if (!subscriptions.contains(conch)) {
            throw new SubscriptionException(404, ErrorCode.NOT_FOUND, SubscriptionException.NOT_SUBSCRIBED);
        }
        // A local package that shares the name is left on disk. Subscribe already rejects that name.
        if (registry.origin(conch) != Origin.LOCAL) {
            synchronized (ConchFileLocks.of(conch)) {
                registry.remove(conch);
                ConchFiles.clearCurrent(paths, conch);
                // Drop the install record so a later subscribe installs the manifest again.
                // A lost pointer while still subscribed leaves the record in place.
                SyncStore syncStore = new SyncStore(dataSource);
                syncStore.clearInstallHistory(conch);
                syncStore.clearVersionSuccess(conch);
            }
        }
        disabledConches.clear(conch);
        deleteOfficialSource(dataSource, conch);
        if (!subscriptions.delete(conch)) {
            return;
        }
        AuditLog.record(dataSource, clock.instant(), actor, AuditKind.CONCH_UNSUBSCRIBED, "OFFICIAL/" + conch, conch);
    }

    private static void deleteOfficialSource(DataSource dataSource, String conch) {
        dev.hermit.crab.store.Db.transaction(dataSource, connection -> {
            try (java.sql.PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM official_conch_sources WHERE conch = ?")) {
                statement.setString(1, conch);
                statement.executeUpdate();
            }
            return null;
        });
    }
}
