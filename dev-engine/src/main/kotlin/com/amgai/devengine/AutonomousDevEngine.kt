package com.amgai.devengine

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class CodeLanguage(val ext: String, val displayName: String) {
    KOTLIN("kt", "Kotlin"),
    JAVA("java", "Java"),
    JAVASCRIPT("js", "JavaScript"),
    PYTHON("py", "Python")
}

data class CodeIssue(
    val line: Int,
    val severity: String, // ERROR, WARNING, SECURITY
    val message: String,
    val suggestion: String
)

data class CodeAnalysisReport(
    val language: CodeLanguage,
    val lineCount: Int,
    val functionCount: Int,
    val classCount: Int,
    val issues: List<CodeIssue>,
    val safeToExecute: Boolean
)

data class GeneratedProject(
    val projectName: String,
    val packageName: String,
    val rootDir: File,
    val filesCreated: List<File>,
    val includesDatabase: Boolean,
    val includesTests: Boolean
)

/**
 * Autonomous Development Engine supporting Kotlin, Java, JavaScript, and Python.
 * Features:
 *  - Code generation & refactoring
 *  - Static syntax, bracket, and security safety scanner
 *  - Automatic timestamped backups before modifying existing files
 *  - Unit test generation
 *  - Complete Android project scaffolding (with optional SQLite DB helper & mini-game/app UI)
 */
class AutonomousDevEngine(
    val workspaceDir: File,
    val backupsDir: File = File(workspaceDir, "_backups")
) {
    init {
        workspaceDir.mkdirs()
        backupsDir.mkdirs()
    }

    /** Scoped permissions for AMGAI's private generated-app workspace. */
    val workspacePermissions = WorkspacePermissions(workspaceDir)

    /** Persistent registry that lets AMGAI propose new internal capabilities as needs emerge. */
    val capabilityEvolution = CapabilityEvolutionManager(workspaceDir, workspacePermissions)

    /** Converts observed build/runtime gaps into reviewable capability proposals. */
    val capabilityGapDetector = CapabilityGapDetector(this)

    fun detectCapabilityGaps(signals: List<CapabilityGapSignal>): List<CapabilityProposal> =
        capabilityGapDetector.detectAndPropose(signals)

    /** Convert structured diagnostics from trusted adapters into persistent proposals. */
    fun detectCapabilityGapsFromDiagnostics(
        diagnostics: List<CapabilityDiagnostic>
    ): List<CapabilityProposal> =
        capabilityGapDetector.detectAndPropose(
            CapabilityDiagnosticMapper().toGapSignals(diagnostics)
        )

    /**
     * Run the supplied project's real test adapter, then activate only from its
     * runner-issued evidence. Android builds should inject a platform-supported
     * runner; the Gradle adapter is for environments where Gradle is installed.
     */
    fun validateAndActivateCapability(
        capabilityId: String,
        projectDir: File,
        runner: CapabilityValidationRunner,
        userApproved: Boolean = false
    ): CapabilityProposal {
        val evidence = runner.runTests(projectDir)
        return capabilityEvolution.activate(capabilityId, evidence, userApproved)
    }

    /**
     * Turn a capability gap discovered during development into a persistent proposal.
     * This records the need; it does not silently grant a permission or claim that
     * an implementation already exists.
     */
    fun proposeCapabilityForGap(
        capabilityId: String,
        reason: String,
        scope: CapabilityScope = CapabilityScope.WORKSPACE_INTERNAL
    ): CapabilityProposal {
        require(reason.isNotBlank()) { "A concrete capability gap must be described." }
        return capabilityEvolution.propose(
            id = capabilityId,
            description = reason.trim().take(500),
            scope = scope
        )
    }

    /** Review proposals so the app's future capability UI can display their state. */
    fun pendingCapabilityProposals(): List<CapabilityProposal> =
        capabilityEvolution.all().filter { it.state == CapabilityProposalState.PROPOSED }

    private val dangerousPatterns = listOf(
        Regex("""rm\s+-rf\s+/""") to "محاولة حذف مسارات النظام الجذرية",
        Regex("""/system/(bin|app|priv-app|etc)""") to "محاولة تعديل ملفات نظام Android",
        Regex("""Runtime\.getRuntime\(\)\.exec\(.*su\b""") to "محاولة تصعيد صلاحيات Root",
        Regex("""pm\s+install\s+-r""") to "محاولة تثبيت صامت بدون موافقة المستخدم",
        Regex("""chmod\s+777\s+/""") to "تغيير صلاحيات غير آمن لمسارات حساسة"
    )

    fun createBackup(file: File): File? {
        if (!file.exists() ||
            !workspacePermissions.isInsideWorkspace(file) ||
            !workspacePermissions.canRead(file) ||
            !workspacePermissions.isInsideWorkspace(backupsDir)
        ) return null
        if (!backupsDir.exists() &&
            (!workspacePermissions.canCreate(backupsDir) || !backupsDir.mkdirs())
        ) return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val target = File(backupsDir, "${file.name}.$stamp.bak")
        if (!workspacePermissions.canCreate(target)) return null
        file.copyTo(target, overwrite = false)
        return target
    }

    fun writeFileSafely(target: File, content: String, language: CodeLanguage): Pair<Boolean, String> {
        if (!workspacePermissions.canGenerateCode()) {
            return false to "رُفضت الكتابة: قدرة توليد الشيفرة غير ممنوحة داخل مساحة عمل AMGAI."
        }
        if (!workspacePermissions.canWrite(target)) {
            return false to "رُفضت الكتابة: الملف خارج مساحة عمل AMGAI أو أن صلاحية التعديل غير متاحة."
        }
        val analysis = analyzeCode(content, language)
        if (!analysis.safeToExecute) {
            val reasons = analysis.issues.filter { it.severity == "SECURITY" }.joinToString("; ") { it.message }
            return false to "رُفضت الكتابة أمنياً: $reasons"
        }
        if (target.exists()) {
            val backup = runCatching { createBackup(target) }.getOrNull()
            if (backup == null) {
                return false to "رُفضت الكتابة: تعذر إنشاء نسخة احتياطية آمنة قبل استبدال الملف."
            }
        }
        target.parentFile?.mkdirs()
        if (!workspacePermissions.isInsideWorkspace(target)) {
            return false to "رُفضت الكتابة: تغيّر مسار الملف خارج مساحة عمل AMGAI."
        }
        return runCatching {
            target.writeText(content)
            true to "تم حفظ ${target.name} بنجاح (مع نسخة احتياطية عند التعديل)."
        }.getOrElse {
            false to "تعذرت كتابة الملف: ${it.message ?: "خطأ غير معروف"}"
        }
    }

    fun analyzeCode(code: String, language: CodeLanguage): CodeAnalysisReport {
        val lines = code.lines()
        val issues = mutableListOf<CodeIssue>()
        var braceBalance = 0
        var parenBalance = 0
        var fnCount = 0
        var classCount = 0

        lines.forEachIndexed { idx, raw ->
            val ln = idx + 1
            val trimmed = raw.trim()
            if (trimmed.contains("fun ") || trimmed.contains("function ") || trimmed.startsWith("def ") ||
                Regex("""(public|private|protected)?\s*(static\s+)?[\w<>\[\]]+\s+\w+\s*\(""").containsMatchIn(trimmed)
            ) {
                if (!trimmed.startsWith("if ") && !trimmed.startsWith("for ") && !trimmed.startsWith("while ")) {
                    fnCount++
                }
            }
            if (Regex("""\bclass\s+\w+""").containsMatchIn(trimmed)) classCount++

            for (ch in trimmed) {
                when (ch) {
                    '{' -> braceBalance++
                    '}' -> braceBalance--
                    '(' -> parenBalance++
                    ')' -> parenBalance--
                }
            }
            for ((regex, reason) in dangerousPatterns) {
                if (regex.containsMatchIn(raw)) {
                    issues.add(CodeIssue(ln, "SECURITY", reason, "أزل العملية الخطرة أو استبدلها بواجهة Android الرسمية."))
                }
            }
            if (trimmed.contains("TODO(") || trimmed.contains("NotImplementedError")) {
                issues.add(CodeIssue(ln, "WARNING", "يوجد جزء غير مكتمل", "استبدل الدالة غير المكتملة بتنفيذ فعلي."))
            }
        }
        if (language != CodeLanguage.PYTHON && braceBalance != 0) {
            issues.add(CodeIssue(lines.size, "ERROR", "عدم توازن الأقواس المعقوفة ({}) بمقدار $braceBalance", "تحقق من إغلاق جميع الكتل البرمجية."))
        }
        if (parenBalance != 0) {
            issues.add(CodeIssue(lines.size, "ERROR", "عدم توازن الأقواس () بمقدار $parenBalance", "تحقق من إغلاق جميع المعاملات."))
        }
        val safe = issues.none { it.severity == "SECURITY" }
        return CodeAnalysisReport(language, lines.size, fnCount, classCount, issues, safe)
    }

    fun generateSnippet(language: CodeLanguage, taskTitle: String, className: String = "GeneratedTool"): String {
        val cleanClass = className.replace(Regex("[^A-Za-z0-9_]"), "").ifEmpty { "GeneratedTool" }
        return when (language) {
            CodeLanguage.KOTLIN -> """
                // Task: $taskTitle
                package com.amgai.generated

                class $cleanClass {
                    fun execute(input: String): String {
                        val cleaned = input.trim()
                        require(cleaned.isNotEmpty()) { "Input must not be empty" }
                        return "[$cleanClass] Processed: ${'$'}cleaned (len=${'$'}{cleaned.length})"
                    }

                    fun scoreProgress(done: Int, total: Int): Double {
                        if (total <= 0) return 0.0
                        return (done.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
                    }
                }
            """.trimIndent() + "\n"

            CodeLanguage.JAVA -> """
                // Task: $taskTitle
                package com.amgai.generated;

                public class $cleanClass {
                    public String execute(String input) {
                        if (input == null || input.trim().isEmpty()) {
                            throw new IllegalArgumentException("Input must not be empty");
                        }
                        String cleaned = input.trim();
                        return "[$cleanClass] Processed: " + cleaned + " (len=" + cleaned.length() + ")";
                    }

                    public double scoreProgress(int done, int total) {
                        if (total <= 0) return 0.0;
                        double ratio = (double) done / (double) total;
                        return Math.max(0.0, Math.min(1.0, ratio));
                    }
                }
            """.trimIndent() + "\n"

            CodeLanguage.JAVASCRIPT -> """
                // Task: $taskTitle
                class $cleanClass {
                  execute(input) {
                    const cleaned = String(input ?? "").trim();
                    if (!cleaned) throw new Error("Input must not be empty");
                    return `[${cleanClass}] Processed: ${'$'}{cleaned} (len=${'$'}{cleaned.length})`;
                  }

                  scoreProgress(done, total) {
                    if (total <= 0) return 0;
                    return Math.max(0, Math.min(1, done / total));
                  }
                }

                module.exports = { $cleanClass };
            """.trimIndent() + "\n"

            CodeLanguage.PYTHON -> """
                # Task: $taskTitle
                class $cleanClass:
                    def execute(self, text: str) -> str:
                        cleaned = (text or "").strip()
                        if not cleaned:
                            raise ValueError("Input must not be empty")
                        return f"[$cleanClass] Processed: {cleaned} (len={len(cleaned)})"

                    def score_progress(self, done: int, total: int) -> float:
                        if total <= 0:
                            return 0.0
                        return max(0.0, min(1.0, done / total))
            """.trimIndent() + "\n"
        }
    }

    fun generateUnitTest(language: CodeLanguage, className: String = "GeneratedTool"): String = when (language) {
        CodeLanguage.KOTLIN -> """
            package com.amgai.generated
            import org.junit.Assert.assertEquals
            import org.junit.Assert.assertTrue
            import org.junit.Test

            class ${className}Test {
                @Test fun verifiesExecuteAndProgress() {
                    val tool = $className()
                    assertTrue(tool.execute("hello").contains("hello"))
                    assertEquals(0.5, tool.scoreProgress(1, 2), 1e-6)
                }
            }
        """.trimIndent() + "\n"
        CodeLanguage.JAVA -> """
            package com.amgai.generated;
            import org.junit.Test;
            import static org.junit.Assert.*;

            public class ${className}Test {
                @Test public void verifiesExecuteAndProgress() {
                    $className tool = new $className();
                    assertTrue(tool.execute("hello").contains("hello"));
                    assertEquals(0.5, tool.scoreProgress(1, 2), 1e-6);
                }
            }
        """.trimIndent() + "\n"
        CodeLanguage.JAVASCRIPT -> """
            const assert = require("assert");
            const { $className } = require("./$className");
            const tool = new $className();
            assert(tool.execute("hello").includes("hello"));
            assert.strictEqual(tool.scoreProgress(1, 2), 0.5);
            console.log("PASS");
        """.trimIndent() + "\n"
        CodeLanguage.PYTHON -> """
            import unittest
            from ${className.lowercase()} import $className

            class Test$className(unittest.TestCase):
                def test_execute_and_progress(self):
                    tool = $className()
                    self.assertIn("hello", tool.execute("hello"))
                    self.assertAlmostEqual(tool.score_progress(1, 2), 0.5)

            if __name__ == "__main__":
                unittest.main()
        """.trimIndent() + "\n"
    }

    /**
     * Generates a complete, self-contained, Gradle + standalone-aapt2/javac/d8 buildable Android app project
     * with SQLite storage helper, Arabic UI, and unit tests.
     */
    fun scaffoldAndroidApp(
        projectName: String,
        packageName: String = "com.amgai.sampleapp",
        appTitleAr: String = "تطبيق مهام ذكي تجريبي",
        includeDatabase: Boolean = true,
        includeTests: Boolean = true,
        targetDir: File = File(workspaceDir, projectName.replace(Regex("[^A-Za-z0-9_-]"), "_"))
    ): GeneratedProject {
        require(workspacePermissions.isInsideWorkspace(targetDir)) {
            "Generated projects must stay inside AMGAI's isolated workspace."
        }
        require(workspacePermissions.canGenerateCode()) {
            "AMGAI does not have permission to generate project code."
        }
        require(workspacePermissions.canCreate(targetDir)) {
            "AMGAI does not have permission to create projects in this workspace."
        }
        val pkgPath = packageName.replace('.', '/')
        val srcDir = File(targetDir, "app/src/main/java/$pkgPath").apply { mkdirs() }
        val resValues = File(targetDir, "app/src/main/res/values").apply { mkdirs() }
        val resLayout = File(targetDir, "app/src/main/res/layout").apply { mkdirs() }
        val created = mutableListOf<File>()

        fun emit(file: File, content: String) {
            require(workspacePermissions.isInsideWorkspace(file)) {
                "Generated file escaped AMGAI's workspace."
            }
            require(workspacePermissions.canWrite(file)) {
                "AMGAI does not have permission to write generated project files."
            }
            if (file.exists()) {
                require(createBackup(file) != null) {
                    "Could not create a safe backup before replacing an existing file."
                }
            }
            file.parentFile?.mkdirs()
            require(workspacePermissions.isInsideWorkspace(file)) {
                "Generated file path changed outside AMGAI's workspace."
            }
            file.writeText(content)
            created.add(file)
        }

        // Root Gradle files (minimal zero-dependency AndroidX-free Activity so it builds fast AND cleanly on standalone javac/d8/aapt2 too!)
        emit(
            File(targetDir, "settings.gradle"),
            """
            pluginManagement {
                repositories { google(); mavenCentral(); gradlePluginPortal() }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories { google(); mavenCentral() }
            }
            rootProject.name = "$projectName"
            include ':app'
            """.trimIndent() + "\n"
        )
        emit(
            File(targetDir, "build.gradle"),
            """
            plugins {
                id 'com.android.application' version '8.5.2' apply false
            }
            """.trimIndent() + "\n"
        )
        emit(
            File(targetDir, "gradle.properties"),
            "org.gradle.jvmargs=-Xmx1024m -Dfile.encoding=UTF-8\nandroid.useAndroidX=false\n"
        )
        emit(
            File(targetDir, "app/build.gradle"),
            """
            plugins {
                id 'com.android.application'
            }
            android {
                namespace '$packageName'
                compileSdk 34
                defaultConfig {
                    applicationId '$packageName'
                    minSdk 26
                    targetSdk 34
                    versionCode 1
                    versionName '1.0'
                }
                buildTypes {
                    debug { minifyEnabled false }
                }
                compileOptions {
                    sourceCompatibility JavaVersion.VERSION_17
                    targetCompatibility JavaVersion.VERSION_17
                }
            }
            dependencies {
                testImplementation 'junit:junit:4.13.2'
            }
            """.trimIndent() + "\n"
        )
        emit(
            File(targetDir, "app/src/main/AndroidManifest.xml"),
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android"
                package="$packageName">
                <application
                    android:allowBackup="true"
                    android:label="@string/app_name"
                    android:supportsRtl="true"
                    android:theme="@android:style/Theme.Material.NoActionBar">
                    <activity
                        android:name=".MainActivity"
                        android:exported="true">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
            """.trimIndent() + "\n"
        )
        emit(
            File(resValues, "strings.xml"),
            """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <string name="app_name">$appTitleAr</string>
                <string name="btn_add">إضافة عنصر</string>
            </resources>
            """.trimIndent() + "\n"
        )
        emit(
            File(resLayout, "activity_main.xml"),
            """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent"
                android:layout_height="match_parent"
                android:orientation="vertical"
                android:padding="20dp"
                android:background="#0F172A">
                <TextView
                    android:id="@+id/tvTitle"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:text="@string/app_name"
                    android:textSize="22sp"
                    android:textColor="#38BDF8"
                    android:paddingBottom="12dp" />
                <EditText
                    android:id="@+id/etNote"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:hint="اكتب مهمة أو ملاحظة..."
                    android:textColor="#F8FAFC"
                    android:textColorHint="#94A3B8" />
                <Button
                    android:id="@+id/btnAdd"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:text="@string/btn_add"
                    android:layout_marginTop="10dp" />
                <TextView
                    android:id="@+id/tvList"
                    android:layout_width="match_parent"
                    android:layout_height="0dp"
                    android:layout_weight="1"
                    android:textColor="#E2E8F0"
                    android:textSize="15sp"
                    android:paddingTop="14dp" />
            </LinearLayout>
            """.trimIndent() + "\n"
        )

        if (includeDatabase) {
            emit(
                File(srcDir, "NotesDbHelper.java"),
                """
                package $packageName;

                import android.content.ContentValues;
                import android.content.Context;
                import android.database.Cursor;
                import android.database.sqlite.SQLiteDatabase;
                import android.database.sqlite.SQLiteOpenHelper;
                import java.util.ArrayList;
                import java.util.List;

                public class NotesDbHelper extends SQLiteOpenHelper {
                    private static final String DB_NAME = "amgai_notes.db";
                    private static final int DB_VERSION = 1;

                    public NotesDbHelper(Context context) {
                        super(context, DB_NAME, null, DB_VERSION);
                    }

                    @Override
                    public void onCreate(SQLiteDatabase db) {
                        db.execSQL("CREATE TABLE notes (id INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT NOT NULL)");
                    }

                    @Override
                    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
                        db.execSQL("DROP TABLE IF EXISTS notes");
                        onCreate(db);
                    }

                    public void addNote(String body) {
                        ContentValues cv = new ContentValues();
                        cv.put("body", body);
                        getWritableDatabase().insert("notes", null, cv);
                    }

                    public List<String> getAllNotes() {
                        List<String> list = new ArrayList<>();
                        Cursor c = getReadableDatabase().rawQuery("SELECT body FROM notes ORDER BY id DESC", null);
                        try {
                            while (c.moveToNext()) list.add(c.getString(0));
                        } finally {
                            c.close();
                        }
                        return list;
                    }
                }
                """.trimIndent() + "\n"
            )
        }

        emit(
            File(srcDir, "MainActivity.java"),
            """
            package $packageName;

            import android.app.Activity;
            import android.os.Bundle;
            import android.view.View;
            import android.widget.Button;
            import android.widget.EditText;
            import android.widget.TextView;
            import java.util.List;

            public class MainActivity extends Activity {
                ${if (includeDatabase) "private NotesDbHelper db;" else ""}
                private TextView tvList;
                private EditText etNote;

                @Override
                protected void onCreate(Bundle savedInstanceState) {
                    super.onCreate(savedInstanceState);
                    setContentView(R.layout.activity_main);
                    ${if (includeDatabase) "db = new NotesDbHelper(this);" else ""}
                    tvList = findViewById(R.id.tvList);
                    etNote = findViewById(R.id.etNote);
                    Button btnAdd = findViewById(R.id.btnAdd);
                    btnAdd.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            String txt = etNote.getText().toString().trim();
                            if (!txt.isEmpty()) {
                                ${if (includeDatabase) "db.addNote(txt);" else "tvList.append(\"• \" + txt + \"\\n\");"}
                                etNote.setText("");
                                refreshList();
                            }
                        }
                    });
                    refreshList();
                }

                private void refreshList() {
                    ${if (includeDatabase) """
                    List<String> items = db.getAllNotes();
                    StringBuilder sb = new StringBuilder();
                    for (String s : items) sb.append("• ").append(s).append("\n");
                    tvList.setText(sb.toString());
                    """.trimIndent() else "// No database configured"}
                }
            }
            """.trimIndent() + "\n"
        )

        if (includeTests) {
            val testDir = File(targetDir, "app/src/test/java/$pkgPath").apply { mkdirs() }
            emit(
                File(testDir, "SampleLogicTest.java"),
                """
                package $packageName;
                import org.junit.Test;
                import static org.junit.Assert.*;

                public class SampleLogicTest {
                    @Test public void projectSanityCheck() {
                        String name = "$projectName";
                        assertTrue(name.length() > 0);
                    }
                }
                """.trimIndent() + "\n"
            )
        }

        return GeneratedProject(
            projectName = projectName,
            packageName = packageName,
            rootDir = targetDir,
            filesCreated = created,
            includesDatabase = includeDatabase,
            includesTests = includeTests
        )
    }
}
