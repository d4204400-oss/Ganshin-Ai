package com.amgai.devengine

import java.io.File

data class FunctionalScreenSpec(
    val id: String,
    val title: String,
    val possiblePurpose: String,
    val visibleLabels: List<String> = emptyList(),
    val controls: List<FunctionalControlSpec> = emptyList()
)

data class FunctionalControlSpec(
    val kind: String,
    val label: String
)

data class FunctionalTransitionSpec(
    val fromScreenId: String,
    val toScreenId: String,
    val observations: Int = 1
)

data class FunctionalAppSpec(
    val projectName: String,
    val packageName: String,
    val appTitle: String,
    val screens: List<FunctionalScreenSpec>,
    val transitions: List<FunctionalTransitionSpec> = emptyList()
)

class FunctionalPrototypeGenerator(private val engine: AutonomousDevEngine) {
    fun generate(spec: FunctionalAppSpec, targetDir: File = File(engine.workspaceDir, safeName(spec.projectName))): GeneratedProject {
        validate(spec, targetDir)
        val scaffold = engine.scaffoldAndroidApp(
            projectName = safeName(spec.projectName),
            packageName = spec.packageName,
            appTitleAr = cleanText(spec.appTitle, 48),
            includeDatabase = false,
            includeTests = true,
            targetDir = targetDir
        )
        val source = buildActivitySource(spec)
        val activity = File(targetDir, "app/src/main/java/${spec.packageName.replace('.', '/')}/MainActivity.java")
        val (written, message) = engine.writeFileSafely(activity, source, CodeLanguage.JAVA)
        check(written) { "Could not write generated prototype activity: $message" }
        val generated = scaffold.copy(filesCreated = scaffold.filesCreated + activity)
        val inspection = GeneratedProjectInspector(engine.workspacePermissions).inspect(generated)
        check(inspection.valid) {
            "Generated project failed static inspection: ${inspection.errors.joinToString("; ")}"
        }
        return generated
    }

    private fun validate(spec: FunctionalAppSpec, targetDir: File) {
        require(spec.projectName.isNotBlank() && spec.projectName.length <= 60)
        require(spec.packageName.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")))
        require(spec.screens.isNotEmpty() && spec.screens.size <= 30)
        require(spec.screens.map { it.id }.distinct().size == spec.screens.size)
        val ids = spec.screens.map { it.id }.toSet()
        require(spec.screens.all { it.id.matches(Regex("[a-fA-F0-9]{1,64}")) })
        require(spec.screens.all { it.visibleLabels.size <= 20 })
        require(spec.screens.all { screen -> screen.controls.size <= 20 && screen.controls.all { it.kind in setOf("BUTTON", "NAVIGATION", "INPUT_FIELD") } })
        require(spec.transitions.size <= 200)
        require(spec.transitions.all { it.fromScreenId in ids && it.toScreenId in ids })
        require(engine.workspacePermissions.isInsideWorkspace(targetDir))
        require(engine.workspacePermissions.canGenerateCode())
        require(engine.workspacePermissions.canCreate(targetDir))
    }

    private fun buildActivitySource(spec: FunctionalAppSpec): String {
        val screenRows = spec.screens.joinToString(",\n") { screen ->
            "new Screen(${javaString(screen.id)}, ${javaString(cleanText(screen.title, 64))}, " +
                "${javaString(cleanText(screen.possiblePurpose, 120))}, " +
                "new String[]{${screen.visibleLabels.take(20).joinToString(",") { javaString(cleanText(it, 64)) }}}, " +
                "new Control[]{${screen.controls.take(20).joinToString(",") { "new Control(${javaString(it.kind)}, ${javaString(cleanText(it.label, 64))})" }}})"
        }
        val transitionRows = spec.transitions.joinToString(",\n") { transition ->
            "new Transition(${javaString(transition.fromScreenId)}, ${javaString(transition.toScreenId)}, ${transition.observations.coerceIn(1, 10000)})"
        }
        return """
            package ${spec.packageName};

            import android.app.Activity;
            import android.os.Bundle;
            import android.graphics.Color;
            import android.view.View;
            import android.widget.Button;
            import android.widget.LinearLayout;
            import android.widget.ScrollView;
            import android.widget.TextView;
            import android.widget.Toast;

            public class MainActivity extends Activity {
                private static class Screen {
                    final String id, title, purpose;
                    final String[] labels;
                    final Control[] controls;
                    Screen(String id, String title, String purpose, String[] labels, Control[] controls) {
                        this.id=id; this.title=title; this.purpose=purpose; this.labels=labels; this.controls=controls;
                    }
                }
                private static class Control {
                    final String kind, label;
                    Control(String kind, String label) { this.kind=kind; this.label=label; }
                }
                private static class Transition {
                    final String from, to; final int observations;
                    Transition(String from, String to, int observations) {
                        this.from=from; this.to=to; this.observations=observations;
                    }
                }
                private final Screen[] screens = new Screen[]{
                    $screenRows
                };
                private final Transition[] transitions = new Transition[]{
                    $transitionRows
                };
                private android.widget.EditText lastInput;
                @Override public void onCreate(Bundle state) {
                    super.onCreate(state);
                    showScreen(0);
                }
                private void showScreen(int index) {
                    Screen screen = screens[index];
                    ScrollView scroll = new ScrollView(this);
                    LinearLayout page = new LinearLayout(this);
                    page.setOrientation(LinearLayout.VERTICAL);
                    page.setPadding(32, 32, 32, 32);
                    page.setBackgroundColor(Color.rgb(15, 23, 42));
                    TextView title = new TextView(this);
                    title.setText(screen.title);
                    title.setTextSize(24);
                    title.setTextColor(Color.WHITE);
                    page.addView(title);
                    TextView purpose = new TextView(this);
                    purpose.setText(screen.purpose);
                    purpose.setTextSize(16);
                    purpose.setTextColor(Color.LTGRAY);
                    page.addView(purpose);
                    for (String label : screen.labels) {
                        TextView item = new TextView(this);
                        item.setText("• " + label);
                        item.setTextColor(Color.WHITE);
                        item.setPadding(0, 12, 0, 12);
                        page.addView(item);
                    }
                    for (Control control : screen.controls) {
                        if ("INPUT_FIELD".equals(control.kind)) {
                            android.widget.EditText field = new android.widget.EditText(this);
                            field.setSingleLine(true);
                            field.setHint(control.label);
                            field.setTextColor(Color.WHITE);
                            field.setHintTextColor(Color.LTGRAY);
                            field.setTag(control.label);
                            lastInput = field;
                            page.addView(field);
                        } else {
                            Button observed = new Button(this);
                            observed.setText(control.label);
                            observed.setOnClickListener(v -> {
                                String entered = lastInput == null ? "" : lastInput.getText().toString().trim();
                                String message = entered.isEmpty()
                                    ? "نموذج مستقل: تم تفعيل العنصر «" + control.label + "». وظيفته الأصلية غير مؤكدة."
                                    : "نموذج مستقل — " + control.label + ": " + entered;
                                Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                            });
                            page.addView(observed);
                        }
                    }
                    TextView navTitle = new TextView(this);
                    navTitle.setText("التنقل بين الشاشات المستنتجة");
                    navTitle.setTextColor(Color.CYAN);
                    navTitle.setPadding(0, 24, 0, 8);
                    page.addView(navTitle);
                    boolean hasLinks = false;
                    for (Transition transition : transitions) {
                        if (transition.from.equals(screen.id)) {
                            int target = findScreen(transition.to);
                            if (target >= 0) {
                                hasLinks = true;
                                Button next = new Button(this);
                                next.setText(screens[target].title + " (" + transition.observations + ")");
                                final int destination = target;
                                next.setOnClickListener(v -> showScreen(destination));
                                page.addView(next);
                            }
                        }
                    }
                    if (!hasLinks) {
                        TextView note = new TextView(this);
                        note.setText("لا توجد انتقالات مرئية مسجلة من هذه الشاشة.");
                        note.setTextColor(Color.LTGRAY);
                        page.addView(note);
                    }
                    scroll.addView(page);
                    setContentView(scroll);
                }
                private int findScreen(String id) {
                    for (int i=0; i<screens.length; i++) if (screens[i].id.equals(id)) return i;
                    return -1;
                }
            }
        """.trimIndent() + "\n"
    }

    private fun cleanText(value: String, max: Int): String =
        value.replace(Regex("[\\u0000-\\u001F]"), " ").trim().take(max)

    private fun javaString(value: String): String =
        "\"" + value.replace("\\\\", "\\\\\\\\")
            .replace("\"", "\\\"")
            .replace("\n", " ").replace("\r", " ") + "\""

    private fun safeName(value: String): String =
        value.replace(Regex("[^A-Za-z0-9_-]"), "_").take(48).ifBlank { "RebuiltPrototype" }
}
