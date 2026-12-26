package com.amgai.core

import android.content.Context
import android.util.Base64
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Email/password accounts, Firestore-only cloud snapshots, and durable local backups. */
class FirebaseAccountSync(private val context: Context) {
    private val auth = FirebaseAuth.getInstance()
    private val firestore = FirebaseFirestore.getInstance()

    val currentEmail: String? get() = auth.currentUser?.email
    val isSignedIn: Boolean get() = auth.currentUser != null

    suspend fun register(email: String, password: String) {
        require(email.isNotBlank()) { "أدخل البريد الإلكتروني." }
        require(password.length >= 6) { "يجب أن تتكون كلمة المرور من 6 أحرف على الأقل." }
        auth.createUserWithEmailAndPassword(email.trim(), password).await()
    }

    suspend fun signIn(email: String, password: String) {
        require(email.isNotBlank() && password.isNotEmpty()) { "أدخل البريد الإلكتروني وكلمة المرور." }
        auth.signInWithEmailAndPassword(email.trim(), password).await()
    }

    suspend fun sendPasswordReset(email: String) {
        require(email.isNotBlank()) { "أدخل البريد الإلكتروني أولاً." }
        auth.sendPasswordResetEmail(email.trim()).await()
    }

    fun signOut() = auth.signOut()

    /** Durable on-device ZIP backup; no account or network is required. */
    fun createLocalMemoryBackup(): Long {
        val directory = File(context.filesDir, LOCAL_BACKUP_DIR).apply { mkdirs() }
        val temporary = File(directory, "latest.tmp")
        val destination = File(directory, "latest.zip")
        createSnapshot(temporary)
        val previous = File(directory, "latest.previous.zip")
        previous.delete()
        if (destination.exists() && !destination.renameTo(previous)) {
            temporary.delete()
            error("تعذر الاحتفاظ بالنسخة المحلية السابقة أثناء التحديث.")
        }
        if (!temporary.renameTo(destination)) {
            val expectedLength = temporary.length()
            runCatching { temporary.copyTo(destination, overwrite = true) }
            temporary.delete()
            if (!destination.exists() || destination.length() != expectedLength) {
                destination.delete()
                if (previous.exists()) previous.renameTo(destination)
                error("تعذر تثبيت النسخة المحلية الجديدة؛ تمت استعادة النسخة السابقة إن وجدت.")
            }
        }
        previous.delete()
        return destination.length()
    }

    /** Stage a local restore without replacing a previously valid pending archive on copy failure. */
    fun stageLocalMemoryRestore(): Long {
        val source = File(context.filesDir, "$LOCAL_BACKUP_DIR/latest.zip")
        check(source.isFile && source.length() > 0L) { "لا توجد نسخة محلية محفوظة بعد." }
        val pending = File(context.filesDir, PENDING_RESTORE_FILE)
        val temporary = File(context.filesDir, "$PENDING_RESTORE_FILE.local-stage")
        val previous = File(context.filesDir, "$PENDING_RESTORE_FILE.local-previous")
        val hadPendingRestore = pending.exists()
        var previousMoved = false
        try {
            temporary.delete()
            source.copyTo(temporary, overwrite = true)
            check(temporary.length() == source.length() && temporary.length() > 0L) {
                "تعذر نسخ النسخة المحلية كاملة إلى مساحة الاستعادة."
            }
            previous.delete()
            if (pending.exists()) {
                check(pending.renameTo(previous)) {
                    "تعذر الاحتفاظ بملف الاستعادة السابق قبل تجهيز النسخة المحلية."
                }
                previousMoved = true
            }
            if (!temporary.renameTo(pending)) {
                val expectedLength = temporary.length()
                temporary.copyTo(pending, overwrite = true)
                check(pending.length() == expectedLength) {
                    "تعذر تثبيت ملف الاستعادة المحلي كاملاً."
                }
                temporary.delete()
            }
            previous.delete()
            return pending.length()
        } catch (error: Throwable) {
            temporary.delete()
            if (previousMoved) {
                pending.delete()
                previous.renameTo(pending)
            } else if (!hadPendingRestore) {
                // A failed fallback copy must not leave a partial first-time restore staged.
                pending.delete()
            }
            throw error
        }
    }

    /** Firestore chunk upload. The metadata pointer is committed only after every chunk. */
    suspend fun uploadMemorySnapshot(): Long {
        val user = auth.currentUser ?: error("سجّل الدخول أولاً.")
        val archive = File(context.cacheDir, "amgai-cloud-snapshot.zip")
        try {
            createSnapshot(archive)
            val byteCount = archive.length()
            require(byteCount in 1..MAX_CLOUD_SNAPSHOT_BYTES) {
                "حجم النسخة يتجاوز الحد الحالي لمزامنة Firestore (10 MB). أنشئ نسخة محلية على الهاتف."
            }
            val bytes = archive.readBytes()
            val versionId = UUID.randomUUID().toString()
            val latest = firestore.collection("users").document(user.uid)
                .collection("sync").document("latest")
            val chunks = latest.collection("chunks")
            val chunkCount = (bytes.size + CHUNK_BYTES - 1) / CHUNK_BYTES

            try {
                repeat(chunkCount) { index ->
                    val part = bytes.copyOfRange(index * CHUNK_BYTES, minOf((index + 1) * CHUNK_BYTES, bytes.size))
                    chunks.document(chunkDocumentId(versionId, index)).set(
                        mapOf(
                            "versionId" to versionId,
                            "index" to index,
                            "payload" to Base64.encodeToString(part, Base64.NO_WRAP),
                            "schemaVersion" to SNAPSHOT_SCHEMA_VERSION
                        )
                    ).await()
                }

                val previousVersion = latest.get().await().getString("versionId")
                latest.set(
                    mapOf(
                        "versionId" to versionId,
                        "chunkCount" to chunkCount,
                        "bytes" to byteCount,
                        "schemaVersion" to SNAPSHOT_SCHEMA_VERSION,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()

                if (!previousVersion.isNullOrBlank() && previousVersion != versionId) {
                    deleteVersionChunks(chunks, previousVersion)
                }
                return byteCount
            } catch (error: Throwable) {
                // A failed upload can leave partial chunks. Only remove them after
                // confirming that the latest pointer does not reference this version.
                // If the pointer read itself fails, preserve the chunks rather than
                // risk deleting a snapshot whose publish acknowledgement was lost.
                val latestAfterFailure = runCatching { latest.get().await() }.getOrNull()
                if (latestAfterFailure != null &&
                    latestAfterFailure.getString("versionId") != versionId
                ) {
                    runCatching { deleteVersionChunks(chunks, versionId) }
                }
                throw error
            }
        } finally {
            archive.delete()
        }
    }

    suspend fun downloadMemorySnapshot(): Long {
        val user = auth.currentUser ?: error("سجّل الدخول أولاً.")
        val latest = firestore.collection("users").document(user.uid)
            .collection("sync").document("latest")
        val metadata = latest.get().await()
        check(metadata.exists()) { "لا توجد نسخة سحابية لهذا الحساب بعد." }
        check(metadata.getLong("schemaVersion")?.toInt() == SNAPSHOT_SCHEMA_VERSION) {
            "إصدار النسخة السحابية غير مدعوم من هذا الإصدار من AMGAI."
        }
        val versionId = metadata.getString("versionId") ?: error("بيانات النسخة السحابية غير مكتملة.")
        check(runCatching { UUID.fromString(versionId) }.isSuccess) { "معرّف النسخة السحابية غير صالح." }
        val chunkCount = metadata.getLong("chunkCount")?.toInt() ?: error("عدد أجزاء النسخة غير صالح.")
        val expectedBytes = metadata.getLong("bytes") ?: error("حجم النسخة غير صالح.")
        check(chunkCount in 1..MAX_CLOUD_CHUNKS && expectedBytes in 1..MAX_CLOUD_SNAPSHOT_BYTES) {
            "حجم النسخة السحابية أو عدد أجزائها خارج الحدود المدعومة."
        }

        val pending = File(context.filesDir, PENDING_RESTORE_FILE)
        val temporary = File(context.filesDir, "$PENDING_RESTORE_FILE.download")
        val previous = File(context.filesDir, "$PENDING_RESTORE_FILE.previous")
        val hadPendingRestore = pending.exists()
        var previousMoved = false
        try {
            FileOutputStream(temporary).use { output ->
                repeat(chunkCount) { index ->
                    val chunk = latest.collection("chunks")
                        .document(chunkDocumentId(versionId, index)).get().await()
                    check(
                        chunk.exists() &&
                            chunk.getString("versionId") == versionId &&
                            chunk.getLong("schemaVersion")?.toInt() == SNAPSHOT_SCHEMA_VERSION
                    ) {
                        "جزء من النسخة السحابية مفقود أو لا يطابق إصدارها."
                    }
                    check(chunk.getLong("index")?.toInt() == index) { "ترتيب أجزاء النسخة السحابية غير صالح." }
                    val encoded = chunk.getString("payload") ?: error("بيانات أحد أجزاء النسخة مفقودة.")
                    val decoded = Base64.decode(encoded, Base64.NO_WRAP)
                    check(decoded.isNotEmpty() && decoded.size <= CHUNK_BYTES) { "حجم أحد أجزاء النسخة غير صالح." }
                    output.write(decoded)
                }
            }
            check(temporary.length() == expectedBytes) { "حجم النسخة المنزّلة لا يطابق بياناتها." }
            previous.delete()
            if (pending.exists()) {
                check(pending.renameTo(previous)) {
                    "تعذر الاحتفاظ بملف الاستعادة السابق أثناء تنزيل النسخة الجديدة."
                }
                previousMoved = true
            }
            if (!temporary.renameTo(pending)) {
                val expectedLength = temporary.length()
                temporary.copyTo(pending, overwrite = true)
                check(pending.length() == expectedLength) { "تعذر تثبيت ملف الاستعادة المنزّل كاملاً." }
                temporary.delete()
            }
            previous.delete()
            return pending.length()
        } catch (error: Throwable) {
            temporary.delete()
            if (previousMoved) {
                pending.delete()
                previous.renameTo(pending)
            } else if (!hadPendingRestore) {
                // A failed copy fallback may have left a partial new pending archive.
                // Remove it so startup cannot repeatedly attempt to restore corrupt data.
                pending.delete()
            }
            throw error
        }
    }

    private suspend fun deleteVersionChunks(
        chunks: com.google.firebase.firestore.CollectionReference,
        versionId: String
    ) {
        val old = chunks.whereEqualTo("versionId", versionId).get().await()
        old.documents.chunked(400).forEach { page ->
            val batch = firestore.batch()
            page.forEach { batch.delete(it.reference) }
            batch.commit().await()
        }
    }

    private fun createSnapshot(destination: File) {
        val roots = listOf("experience_memory", "checkpoints")
        destination.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(destination)).use { zip ->
            roots.forEach { rootName ->
                val root = File(context.filesDir, rootName)
                if (root.exists()) root.walkTopDown().filter { it.isFile }.forEach { file ->
                    val relative = file.relativeTo(context.filesDir).invariantSeparatorsPath
                    zip.putNextEntry(ZipEntry(relative))
                    FileInputStream(file).use { input -> input.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }

    companion object {
        private const val PENDING_RESTORE_FILE = "amgai_cloud_restore_pending.zip"
        private const val LOCAL_BACKUP_DIR = "local_memory_backups"
        private const val CHUNK_BYTES = 512 * 1024
        private const val MAX_CLOUD_CHUNKS = 20
        private const val MAX_CLOUD_SNAPSHOT_BYTES = CHUNK_BYTES * MAX_CLOUD_CHUNKS.toLong()
        private const val SNAPSHOT_SCHEMA_VERSION = 2
        private const val MAX_RESTORE_ENTRIES = 20_000
        private const val MAX_RESTORE_FILE_BYTES = 32L * 1024L * 1024L
        private const val MAX_RESTORE_TOTAL_BYTES = 128L * 1024L * 1024L

        private fun chunkDocumentId(versionId: String, index: Int) =
            "${versionId}_${index.toString().padStart(3, '0')}"

        /** Called before AmgaiRuntime loads its model and memory store. */
        fun applyPendingRestore(context: Context): Boolean {
            val pending = File(context.filesDir, PENDING_RESTORE_FILE)
            if (!pending.isFile || pending.length() <= 0L) return false
            val stage = File(context.cacheDir, "amgai-cloud-restore-stage")
            stage.deleteRecursively()
            check(stage.mkdirs() || stage.isDirectory) { "تعذر إنشاء مساحة استعادة مؤقتة." }

            val allowedRoots = setOf("experience_memory", "checkpoints")
            val seenEntries = HashSet<String>()
            var totalExpandedBytes = 0L
            var entryCount = 0

            try {
                ZipInputStream(FileInputStream(pending)).use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val entry = input.nextEntry ?: break
                        entryCount++
                        check(entryCount <= MAX_RESTORE_ENTRIES) {
                            "تحتوي النسخة على عدد ملفات يتجاوز الحد الآمن."
                        }
                        val entryName = entry.name
                        check(entryName.isNotBlank() && !entryName.startsWith("/") &&
                            !entryName.startsWith("\\") && !entryName.contains('\\')) {
                            "مسار غير صالح داخل النسخة الاحتياطية."
                        }
                        val segments = entryName.split('/')
                        check(segments.none { it.isBlank() || it == "." || it == ".." }) {
                            "مسار غير صالح داخل النسخة الاحتياطية."
                        }
                        check(segments.firstOrNull()?.let { it in allowedRoots } == true) {
                            "تحتوي النسخة على مسار خارج مجلدات AMGAI المسموح بها."
                        }
                        check(seenEntries.add(entryName)) { "تحتوي النسخة على مسارات مكررة." }

                        val output = File(stage, entryName)
                        val canonicalStage = stage.canonicalFile
                        val canonicalOutput = output.canonicalFile
                        check(canonicalOutput.path.startsWith(canonicalStage.path + File.separator)) {
                            "مسار غير صالح داخل النسخة الاحتياطية."
                        }
                        if (entry.isDirectory) {
                            check(output.mkdirs() || output.isDirectory) { "تعذر إنشاء مجلد في النسخة." }
                        } else {
                            output.parentFile?.let { parent ->
                                check(parent.mkdirs() || parent.isDirectory) { "تعذر إنشاء مجلد الاستعادة." }
                            }
                            var entryBytes = 0L
                            FileOutputStream(output).use { stream ->
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    entryBytes += count
                                    totalExpandedBytes += count
                                    check(entryBytes <= MAX_RESTORE_FILE_BYTES &&
                                        totalExpandedBytes <= MAX_RESTORE_TOTAL_BYTES) {
                                        "حجم النسخة بعد فك الضغط يتجاوز الحد الآمن."
                                    }
                                    stream.write(buffer, 0, count)
                                }
                            }
                        }
                        input.closeEntry()
                    }
                }

                check(entryCount > 0) { "النسخة الاحتياطية فارغة أو غير صالحة." }

                // Install both data roots as one recoverable transaction.
                val backups = linkedMapOf<String, File>()
                val installed = mutableListOf<String>()
                try {
                    for (name in listOf("experience_memory", "checkpoints")) {
                        val staged = File(stage, name)
                        if (!staged.exists()) continue
                        val target = File(context.filesDir, name)
                        val previous = File(context.filesDir, "$name.pre-cloud-restore")
                        previous.deleteRecursively()
                        if (target.exists()) {
                            check(target.renameTo(previous)) {
                                "تعذر حفظ نسخة محلية احتياطية من $name."
                            }
                            backups[name] = previous
                        }
                        check(staged.renameTo(target)) {
                            "تعذر تثبيت بيانات $name المستعادة."
                        }
                        installed.add(name)
                    }
                    backups.values.forEach { it.deleteRecursively() }
                } catch (installError: Throwable) {
                    installed.asReversed().forEach { name ->
                        File(context.filesDir, name).deleteRecursively()
                    }
                    backups.entries.toList().asReversed().forEach { (name, previous) ->
                        val target = File(context.filesDir, name)
                        if (previous.exists()) previous.renameTo(target)
                    }
                    throw installError
                }

                pending.delete()
                stage.deleteRecursively()
                return true
            } catch (error: Throwable) {
                stage.deleteRecursively()
                throw error
            }
        }
    }
}
