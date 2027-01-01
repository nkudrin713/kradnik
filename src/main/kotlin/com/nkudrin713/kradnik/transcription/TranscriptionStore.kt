package com.nkudrin713.kradnik.transcription

import com.nkudrin713.kradnik.localization.BotLanguage
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

data class GroupSettings(val enabled: Boolean, val admin: Boolean, val revision: Long)

data class Recording(
    val chat: Long,
    val message: Int,
    val thread: Long?,
    val file: String,
    val kind: String,
    val protected: Boolean,
    val language: BotLanguage,
)

data class Transcription(val id: Long, val owner: UUID, val recording: Recording)

@Repository
class TranscriptionStore(private val db: JdbcTemplate) {
    fun settings(chat: Long) = db.query(
        "SELECT enabled, admin, revision FROM group_transcription_settings WHERE chat_id=? AND migrated_to IS NULL",
        { rs, _ -> GroupSettings(rs.getBoolean(1), rs.getBoolean(2), rs.getLong(3)) },
        chat,
    ).firstOrNull()

    @Transactional
    fun membership(chat: Long, admin: Boolean, joined: Boolean, date: Long): GroupSettings? {
        val changed = db.update(
            """
            INSERT INTO group_transcription_settings AS g (chat_id,enabled,admin,event_time,active_since)
            VALUES (?,?,?,?,?)
            ON CONFLICT (chat_id) DO UPDATE SET admin=excluded.admin, event_time=excluded.event_time,
              revision=g.revision+1, active_since=greatest(g.active_since, excluded.active_since)
            WHERE g.migrated_to IS NULL AND g.event_time<=excluded.event_time
              AND (g.admin<>excluded.admin OR (g.event_time<excluded.event_time AND ?))
            """.trimIndent(),
            chat,
            joined,
            admin,
            date,
            date,
            joined,
        )
        if (changed == 0) return null
        cancel(chat)
        return settings(chat)
    }

    @Transactional
    fun change(chat: Long, revision: Long, enabled: Boolean): Boolean {
        val changed = db.update(
            """
            UPDATE group_transcription_settings SET enabled=?, revision=revision+1,
              active_since=floor(extract(epoch from clock_timestamp()))::bigint
            WHERE chat_id=? AND revision=? AND migrated_to IS NULL AND enabled<>?
            """.trimIndent(),
            enabled,
            chat,
            revision,
            enabled,
        )
        if (changed != 0) cancel(chat)
        return changed != 0
    }

    @Transactional
    fun migrate(old: Long, new: Long) {
        if (old == new) return
        db.update(
            "INSERT INTO group_transcription_settings (chat_id,enabled,admin) VALUES (?,false,false) ON CONFLICT DO NOTHING",
            old,
        )
        val enabled = db.query(
            """
            UPDATE group_transcription_settings SET migrated_to=?, admin=false, revision=revision+1
            WHERE chat_id=? AND migrated_to IS NULL RETURNING enabled
            """.trimIndent(),
            { rs, _ -> rs.getBoolean(1) },
            new,
            old,
        ).firstOrNull() ?: return
        db.update(
            """
            INSERT INTO group_transcription_settings AS g (chat_id,enabled,admin) VALUES (?,?,false)
            ON CONFLICT (chat_id) DO UPDATE SET enabled=g.enabled AND excluded.enabled, revision=g.revision+1
            """.trimIndent(),
            new,
            enabled,
        )
        cancel(old)
        cancel(new)
    }

    private fun cancel(chat: Long) {
        db.update(
            "UPDATE transcription_jobs SET status='cancelled', file_id=NULL WHERE chat_id=? AND file_id IS NOT NULL",
            chat,
        )
    }

    @Transactional
    fun enqueue(r: Recording, date: Long): Boolean {
        val eligible = db.query(
            """
            SELECT chat_id FROM group_transcription_settings
            WHERE chat_id=? AND enabled AND admin AND migrated_to IS NULL AND active_since<=? FOR UPDATE
            """.trimIndent(),
            { rs, _ -> rs.getLong(1) },
            r.chat,
            date,
        )
        if (eligible.isEmpty()) return false
        // The single polling owner serializes admissions. Retain terminal rows for duplicate updates.
        val accepted = db.update(
            """
            INSERT INTO transcription_jobs (chat_id,message_id,thread_id,file_id,kind,protected_content,language,expires_at)
            SELECT ?,?,?,?,?,?,?,to_timestamp(?) + interval '5 minutes'
            WHERE to_timestamp(?) > now()-interval '5 minutes'
              AND (SELECT count(*) FROM transcription_jobs WHERE file_id IS NOT NULL AND chat_id=?) < 10
              AND (SELECT count(*) FROM transcription_jobs WHERE file_id IS NOT NULL) < 100
            ON CONFLICT DO NOTHING
            """.trimIndent(),
            r.chat, r.message, r.thread, r.file, r.kind, r.protected, r.language.code, date, date, r.chat,
        ) == 1
        if (accepted) db.execute("NOTIFY transcription_ready")
        return accepted
    }

    @Transactional
    fun claim(): Transcription? {
        if (db.queryForObject("SELECT pg_try_advisory_xact_lock(7262824436563972)", Boolean::class.java) != true) return null
        db.update(
            """
            UPDATE transcription_jobs SET owner=NULL, lease_until=NULL,
              status=CASE WHEN status='sending' THEN 'unknown' WHEN file_id IS NULL THEN status ELSE 'queued' END,
              file_id=CASE WHEN status='sending' THEN NULL ELSE file_id END
            WHERE owner IS NOT NULL AND lease_until<now()
            """.trimIndent(),
        )

        val owner = UUID.randomUUID()
        val job = db.query(
            """
            UPDATE transcription_jobs SET status='processing',owner=?,lease_until=now()+interval '45 seconds'
            WHERE id=(
              SELECT j.id FROM transcription_jobs j JOIN group_transcription_settings g USING(chat_id)
              WHERE j.status='queued' AND g.enabled AND g.admin AND j.expires_at>now()
                AND (g.next_send IS NULL OR g.next_send<=now())
                AND NOT EXISTS (SELECT FROM transcription_jobs WHERE owner IS NOT NULL)
              ORDER BY g.last_claim NULLS FIRST,j.id LIMIT 1 FOR UPDATE OF g
            ) AND status='queued' RETURNING *
            """.trimIndent(),
            { rs, _ ->
                val recording = Recording(
                    rs.getLong("chat_id"),
                    rs.getInt("message_id"),
                    rs.getObject("thread_id") as Long?,
                    rs.getString("file_id"),
                    rs.getString("kind"),
                    rs.getBoolean("protected_content"),
                    BotLanguage.fromCode(rs.getString("language")) ?: BotLanguage.EN,
                )
                Transcription(rs.getLong("id"), owner, recording)
            },
            owner,
        ).firstOrNull() ?: return null
        db.update("UPDATE group_transcription_settings SET last_claim=now() WHERE chat_id=?", job.recording.chat)
        return job
    }

    fun renew(job: Transcription, sending: Boolean = false) = db.update(
        """
        UPDATE transcription_jobs SET lease_until=now()+interval '45 seconds',
          status=CASE WHEN ? THEN 'sending' ELSE status END
        WHERE id=? AND owner=? AND file_id IS NOT NULL AND lease_until>now()
        """.trimIndent(),
        sending,
        job.id,
        job.owner,
    ) == 1

    fun sent(chat: Long) {
        db.update("UPDATE group_transcription_settings SET next_send=now()+interval '4 seconds' WHERE chat_id=?", chat)
    }

    // Only pre-send work may be replayed after a graceful shutdown.
    fun release(job: Transcription) {
        db.update(
            """
            UPDATE transcription_jobs SET owner=NULL,lease_until=NULL,
              status=CASE WHEN file_id IS NULL THEN 'cancelled' ELSE 'queued' END
            WHERE id=? AND owner=? AND status IN ('processing','cancelled')
            """.trimIndent(),
            job.id,
            job.owner,
        )
    }

    fun finish(job: Transcription, result: String) {
        db.update(
            """
            UPDATE transcription_jobs SET owner=NULL,lease_until=NULL,file_id=NULL,
              status=CASE WHEN status='cancelled' THEN status ELSE ? END WHERE id=? AND owner=?
            """.trimIndent(),
            result,
            job.id,
            job.owner,
        )
    }

    fun cancelPending() = db.update("UPDATE transcription_jobs SET status='cancelled',file_id=NULL WHERE file_id IS NOT NULL")

    fun expire() = db.update("UPDATE transcription_jobs SET status='expired',file_id=NULL WHERE status='queued' AND expires_at<=now()")

    fun purge() = db.update("DELETE FROM transcription_jobs WHERE created_at<now()-interval '48 hours' AND owner IS NULL")
}
