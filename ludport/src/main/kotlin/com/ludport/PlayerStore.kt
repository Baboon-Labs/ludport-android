package com.ludport

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * A player's identity in one game: the [id] other players see, and a [secret] that proves it. Created by the first
 * join and handed out once. Keep the secret private: never log it or send it to analytics.
 */
public class PlayerCredentials(public val id: String, public val secret: String) {
    override fun equals(other: Any?): Boolean = other is PlayerCredentials && other.id == id && other.secret == secret

    override fun hashCode(): Int = id.hashCode() * 31 + secret.hashCode()

    /** Leaves the secret out, so logging credentials by mistake doesn't leak it. */
    override fun toString(): String = "PlayerCredentials(id=$id)"
}

/**
 * Why credentials could not be read from or written to the device's store. Distinct from "no player saved yet"
 * (`null` from [PlayerStore.read]), which is the only case in which the SDK may register a new player.
 */
public class PlayerStorageException(
    public val kind: Kind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    public enum class Kind {
        /** The stored item exists but is damaged or cannot be decoded: it will not fix itself. */
        UNREADABLE,

        /**
         * The store could not be reached right now (storage full, file I/O error, storage unavailable). Trying again
         * later can work; the saved player must be kept until then.
         */
        UNAVAILABLE,
    }
}

/**
 * Where the client keeps the player's credentials between launches. Called off the main thread.
 *
 * [load]/[save]/[delete] are the original calls. The client itself uses [read] and [store]: [read] tells "no player
 * saved" (`null`) apart from a store that failed ([PlayerStorageException]), and [store] must make the credentials
 * durable and verified before returning, or throw [PlayerStorageException] with the previous value left in place.
 * The default implementations of [read]/[store] call [load]/[save], so existing stores still work while
 * [FilePlayerStore] implements the checked pair.
 */
public interface PlayerStore {
    public fun load(publicKey: String): PlayerCredentials?

    public fun save(credentials: PlayerCredentials, publicKey: String)

    public fun delete(publicKey: String)

    /** The saved credentials, `null` when none are saved, or throws [PlayerStorageException] when the store failed. */
    public fun read(publicKey: String): PlayerCredentials? = load(publicKey)

    /** Saves the credentials durably and verifies them; throws [PlayerStorageException] when they are not stored. */
    public fun store(credentials: PlayerCredentials, publicKey: String) {
        save(credentials, publicKey)
    }
}

/**
 * The default store: one small file per game in the app's no-backup directory ([Context.getNoBackupFilesDir]), which
 * only this app can read. Android leaves that directory out of Auto Backup and of device-to-device transfer, so a
 * restored or new phone does not become a second copy of the same player, and the app needs no backup rules for it.
 */
public class FilePlayerStore(private val directory: File) : PlayerStore {
    public constructor(context: Context) : this(File(context.noBackupFilesDir, "ludport"))

    private fun file(publicKey: String): File {
        // The key is not a secret, but a hash keeps the file name safe whatever the key holds.
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKey.toByteArray(Charsets.UTF_8))
        val name = digest.take(16).joinToString("") { "%02x".format(it) }
        return File(directory, "player-$name.json")
    }

    @Synchronized
    override fun load(publicKey: String): PlayerCredentials? {
        return try {
            read(publicKey)
        } catch (_: PlayerStorageException) {
            null
        }
    }

    @Synchronized
    override fun read(publicKey: String): PlayerCredentials? {
        val f = file(publicKey)
        if (!f.exists()) return null
        if (!f.isFile) {
            throw PlayerStorageException(PlayerStorageException.Kind.UNAVAILABLE, "player path is not a file")
        }
        val text = try {
            f.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            throw PlayerStorageException(PlayerStorageException.Kind.UNAVAILABLE, "read failed: ${e.message}", e)
        }
        val o = try {
            JsonValue.parse(text)
        } catch (e: IllegalArgumentException) {
            throw PlayerStorageException(PlayerStorageException.Kind.UNREADABLE, "stored player is not JSON", e)
        }
        val id = o["id"]?.string
        val secret = o["secret"]?.string
        if (id.isNullOrEmpty() || secret.isNullOrEmpty()) {
            throw PlayerStorageException(PlayerStorageException.Kind.UNREADABLE, "stored player is incomplete")
        }
        return PlayerCredentials(id, secret)
    }

    @Synchronized
    override fun save(credentials: PlayerCredentials, publicKey: String) {
        try {
            store(credentials, publicKey)
        } catch (_: PlayerStorageException) {
            // Best-effort call kept for compatibility; the client uses store() and reports failures.
        }
    }

    @Synchronized
    override fun store(credentials: PlayerCredentials, publicKey: String) {
        val f = file(publicKey)
        val tmp = File(directory, f.name + ".tmp")
        try {
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                throw PlayerStorageException(PlayerStorageException.Kind.UNAVAILABLE, "could not create the player directory")
            }
            val text = Json.encode(JsonValue.of(mapOf("id" to credentials.id, "secret" to credentials.secret)))!!
            // Write and flush to disk before replacing the old file, so a crash leaves either the old or the new
            // credentials and never a half-written file.
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(f)) {
                tmp.delete()
                // The previous file stays where it is: a failed save never destroys the saved identity.
                throw PlayerStorageException(PlayerStorageException.Kind.UNAVAILABLE, "rename failed")
            }
        } catch (e: PlayerStorageException) {
            tmp.delete()
            throw e
        } catch (e: IOException) {
            tmp.delete()
            throw PlayerStorageException(PlayerStorageException.Kind.UNAVAILABLE, "write failed: ${e.message}", e)
        }
        // Verified: the file must read back exactly as written before the caller may rely on it.
        val back = read(publicKey)
        if (back != credentials) {
            throw PlayerStorageException(PlayerStorageException.Kind.UNAVAILABLE, "stored player did not read back as written")
        }
    }

    @Synchronized
    override fun delete(publicKey: String) {
        file(publicKey).delete()
    }
}

/** Keeps credentials in memory only (tests, or games that manage identity themselves). */
public class MemoryPlayerStore : PlayerStore {
    private val items = HashMap<String, PlayerCredentials>()

    @Synchronized
    override fun load(publicKey: String): PlayerCredentials? = items[publicKey]

    @Synchronized
    override fun save(credentials: PlayerCredentials, publicKey: String) {
        items[publicKey] = credentials
    }

    @Synchronized
    override fun delete(publicKey: String) {
        items.remove(publicKey)
    }
}
