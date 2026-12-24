package com.amgai.core

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Email/password account plus per-user cloud snapshot of AMGAI's durable local memory.
 * Passwords are passed directly to Firebase Auth and are never written to disk or Firestore.
 */
class FirebaseAccountSync(private val context: Context) {
    private val auth = FirebaseAuth.getInstance()
    private val firestore = FirebaseFirestore.getInstance()
    private val storage = FirebaseStorage.getInstance()

    val currentEmail: String?
        get() = auth.currentUser?.email

    val isSignedIn: Boolean
        get() = auth.currentUser != null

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

    fun signOut() {
        auth.signOut()
    }

    suspend fun uploadMemorySnapshot(): Long {
        val user = auth.currentUser ?: error("سجّل الدخول أولاً.")
        val archive = File(context.cacheDir, "amgai-cloud-snapshot.zip")
        createSnapshot(archive)
        val remotePath = "users/${user.uid}/backups/latest.zip"
        storage.reference.child(remotePath).putFile(android.net.Uri.fromFile(archive)).await()
        firestore.collection("users").document(user.uid)
            .collection("sync").document("latest")
            .set(
                mapOf(
                    "storagePath" to remotePath,
                    "bytes" to archive.length(),
                    "schemaVersion" to 1,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
        val bytes = archive.length()
        archive.delete()
        return bytes
    }

    suspend fun downloadMemorySnapshot(): Long {
        val user = auth.currentUser ?: error("سجّل الدخول أولاً.")
        val metadata = firestore.collection("users").document(user.uid)
            .collection("sync").document("latest").get().await()
        check(metadata.exists()) { "لا توجد نسخة سحابية لهذا الحساب بعد." }
        val path = metadata.getString("storagePath") ?: error("بيانات النسخة السحابية غير مكتملة.")
        check(path == "users/${user.uid}/backups/latest.zip") { "مسار النسخة السحابية غير صالح." }
        val pending = File(context.filesDir, PENDING_RESTORE_FILE)
        storage.reference.child(path).getFile(pending).await()
        check(pending.length() > 0L) { "النسخة السحابية فارغة." }
        return pending.length()
    }

    private fun createSnapshot(destination: File) {
        val roots = listOf("experience_memory", "checkpoints")
        ZipOutputStream(FileOutputStream(destination)).use { zip ->
            roots.forEach { rootName ->
                val root = File(context.filesDir, rootName)
                if (root.exists()) {
                    root.walkTopDown().filter { it.isFile }.forEach { file ->
                        val relative = file.relativeTo(context.filesDir).invariantSeparatorsPath
                        zip.putNextEntry(ZipEntry(relative))
                        FileInputStream(file).use { input -> input.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
        }
    }

    companion object {
        private const val PENDING_RESTORE_FILE = "amgai_cloud_restore_pending.zip"

        /**
         * Called before AmgaiRuntime loads its in-memory model and memory store.
         * A downloaded snapshot is staged, validated against path traversal, then installed.
         */
        fun applyPendingRestore(context: Context): Boolean {
            val pending = File(context.filesDir, PENDING_RESTORE_FILE)
            if (!pending.isFile || pending.length() <= 0L) return false
            val stage = File(context.cacheDir, "amgai-cloud-restore-stage")
            stage.deleteRecursively()
            stage.mkdirs()
            try {
                ZipInputStream(FileInputStream(pending)).use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val entry = input.nextEntry ?: break
                        val output = File(stage, entry.name)
                        val canonicalStage = stage.canonicalFile
                        val canonicalOutput = output.canonicalFile
                        check(canonicalOutput.path.startsWith(canonicalStage.path + File.separator)) {
                            "مسار غير صالح داخل النسخة السحابية."
                        }
                        if (entry.isDirectory) {
                            output.mkdirs()
                        } else {
                            output.parentFile?.mkdirs()
                            FileOutputStream(output).use { stream ->
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    stream.write(buffer, 0, count)
                                }
                            }
                        }
                        input.closeEntry()
                    }
                }

                listOf("experience_memory", "checkpoints").forEach { name ->
                    val staged = File(stage, name)
                    if (staged.exists()) {
                        val target = File(context.filesDir, name)
                        val previous = File(context.filesDir, "${name}.pre-cloud-restore")
                        previous.deleteRecursively()
                        if (target.exists() && !target.renameTo(previous)) {
                            error("تعذر حفظ نسخة محلية احتياطية من $name.")
                        }
                        if (!staged.renameTo(target)) {
                            previous.renameTo(target)
                            error("تعذر تثبيت بيانات $name المستعادة.")
                        }
                    }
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
