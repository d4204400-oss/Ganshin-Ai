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
        require(spec.screens.all { screen -> screen.controls.size <= 20 && screen.controls.all { it.kind in setOf("BUTTON", "NAVIGATION", "INPUT_FIELD", "MULTILINE_INPUT", "CHECKBOX", "SWITCH", "SELECT_FIELD", "LIST_ITEM", "RADIO_OPTION", "DATE_FIELD") } })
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
            import android.widget.CheckBox;
            import android.widget.Switch;
            import android.widget.Spinner;
            import android.widget.ArrayAdapter;
            import android.widget.LinearLayout;
            import android.widget.ScrollView;
            import android.widget.TextView;
            import android.widget.Toast;
            import java.util.ArrayList;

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
                private final ArrayList<android.widget.EditText> inputFields = new ArrayList<>();
                private final ArrayList<CheckBox> checkBoxes = new ArrayList<>();
                private final ArrayList<Switch> switches = new ArrayList<>();
                private final ArrayList<Spinner> selectors = new ArrayList<>();
                private android.widget.RadioGroup radioOptions;
                private String selectedRadioOption = "";
                private final ArrayList<String> selectedDates = new ArrayList<>();
                private LinearLayout localItems;
                private String selectedListItem = "";
                private final ArrayList<String> savedItems = new ArrayList<>();
                @Override public void onCreate(Bundle state) {
                    super.onCreate(state);
                    String[] stored = getSharedPreferences("amgai_prototype_data", MODE_PRIVATE)
                        .getString("items", "").split("\\n");
                    for (String item : stored) if (!item.trim().isEmpty()) savedItems.add(item);
                    showScreen(0);
                }
                private void showScreen(int index) {
                    lastInput = null;
                    inputFields.clear();
                    checkBoxes.clear();
                    switches.clear();
                    selectors.clear();
                    radioOptions = null;
                    selectedRadioOption = "";
                    selectedDates.clear();
                    selectedListItem = "";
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
                        if ("LIST_ITEM".equals(control.kind)) {
                            TextView observedItem = new TextView(this);
                            observedItem.setText("• " + control.label);
                            observedItem.setTextColor(Color.WHITE);
                            observedItem.setPadding(16, 16, 16, 16);
                            observedItem.setClickable(true);
                            observedItem.setOnClickListener(v -> {
                                selectedListItem = control.label;
                                Toast.makeText(this, "تم اختيار العنصر المرئي: " + control.label, Toast.LENGTH_SHORT).show();
                            });
                            page.addView(observedItem);
                        } else if ("RADIO_OPTION".equals(control.kind)) {
                            if (radioOptions == null) {
                                radioOptions = new android.widget.RadioGroup(this);
                                radioOptions.setOrientation(android.widget.RadioGroup.VERTICAL);
                                page.addView(radioOptions);
                            }
                            android.widget.RadioButton option = new android.widget.RadioButton(this);
                            String optionLabel = control.label.replaceFirst("(?i)^radio\\s+button\\s*[:：-]\\s*", "").replaceFirst("^[◯○◉●]\\s*", "").replaceFirst("^زر\\s+اختيار\\s*[:：-]\\s*", "");
                            option.setText(optionLabel);
                            option.setTextColor(Color.WHITE);
                            radioOptions.addView(option);
                            radioOptions.setOnCheckedChangeListener((group, checkedId) -> {
                                android.view.View checked = group.findViewById(checkedId);
                                selectedRadioOption = checked instanceof android.widget.RadioButton
                                    ? ((android.widget.RadioButton) checked).getText().toString() : "";
                            });
                        } else if ("DATE_FIELD".equals(control.kind)) {
                            Button dateButton = new Button(this);
                            dateButton.setText(control.label);
                            dateButton.setOnClickListener(v -> {
                                java.util.Calendar calendar = java.util.Calendar.getInstance();
                                new android.app.DatePickerDialog(this, (picker, year, month, day) -> {
                                    String selected = String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year, month + 1, day);
                                    if (!selectedDates.contains(selected)) selectedDates.add(selected);
                                    dateButton.setText(selected);
                                }, calendar.get(java.util.Calendar.YEAR), calendar.get(java.util.Calendar.MONTH), calendar.get(java.util.Calendar.DAY_OF_MONTH)).show();
                            });
                            page.addView(dateButton);
                        } else if ("SELECT_FIELD".equals(control.kind)) {
                            Spinner selector = new Spinner(this);
                            String[] choices = new String[]{control.label, "خيار 1", "خيار 2"};
                            ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, choices);
                            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
                            selector.setAdapter(adapter);
                            selectors.add(selector);
                            page.addView(selector);
                        } else if ("SWITCH".equals(control.kind)) {
                            Switch toggle = new Switch(this);
                            toggle.setText(control.label);
                            toggle.setTextColor(Color.WHITE);
                            switches.add(toggle);
                            page.addView(toggle);
                        } else if ("CHECKBOX".equals(control.kind)) {
                            CheckBox checkBox = new CheckBox(this);
                            checkBox.setText(control.label);
                            checkBox.setTextColor(Color.WHITE);
                            checkBoxes.add(checkBox);
                            page.addView(checkBox);
                        } else if ("INPUT_FIELD".equals(control.kind) || "MULTILINE_INPUT".equals(control.kind)) {
                            android.widget.EditText field = new android.widget.EditText(this);
                            boolean multiline = "MULTILINE_INPUT".equals(control.kind);
                            field.setSingleLine(!multiline);
                            if (multiline) {
                                field.setMinLines(3);
                                field.setGravity(android.view.Gravity.TOP);
                            }
                            field.setHint(control.label);
                            field.setTextColor(Color.WHITE);
                            field.setHintTextColor(Color.LTGRAY);
                            field.setTag(control.label);
                            lastInput = field;
                            inputFields.add(field);
                            page.addView(field);
                        } else {
                            Button observed = new Button(this);
                            observed.setText(control.label);
                            observed.setOnClickListener(v -> runLocalAction(control.label));

                            page.addView(observed);
                        }
                    }
                    TextView dataTitle = new TextView(this);
                    dataTitle.setText("بيانات النموذج المحلي");
                    dataTitle.setTextColor(Color.CYAN);
                    dataTitle.setPadding(0, 24, 0, 8);
                    page.addView(dataTitle);
                    localItems = new LinearLayout(this);
                    localItems.setOrientation(LinearLayout.VERTICAL);
                    page.addView(localItems);
                    renderLocalItems("");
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
                private String readInputValues() {
                    StringBuilder values = new StringBuilder();
                    for (android.widget.EditText field : inputFields) {
                        String value = field.getText().toString().trim();
                        if (!value.isEmpty()) {
                            if (values.length() > 0) values.append(" | ");
                            values.append(value);
                        }
                    }
                    for (CheckBox checkBox : checkBoxes) {
                        if (checkBox.isChecked()) {
                            if (values.length() > 0) values.append(" | ");
                            values.append(checkBox.getText().toString());
                        }
                    }
                    if (!selectedListItem.isEmpty()) {
                        values.append(selectedListItem);
                    }
                    if (!selectedRadioOption.isEmpty()) {
                        if (values.length() > 0) values.append(" | ");
                        values.append(selectedRadioOption);
                    }
                    for (Spinner selector : selectors) {
                        Object selected = selector.getSelectedItem();
                        if (selected != null && selector.getSelectedItemPosition() > 0) {
                            if (values.length() > 0) values.append(" | ");
                            values.append(selected.toString());
                        }
                    }
                    for (String date : selectedDates) {
                        if (values.length() > 0) values.append(" | ");
                        values.append(date);
                    }
                    for (Switch toggle : switches) {
                        if (values.length() > 0) values.append(" | ");
                        values.append(toggle.getText()).append(": ").append(toggle.isChecked() ? "ON" : "OFF");
                    }
                    return values.toString();
                }
                private void runLocalAction(String label) {
                    String normalized = label.toLowerCase(java.util.Locale.ROOT);
                    String entered = readInputValues();
                    if (normalized.contains("إضافة") || normalized.contains("اضافة") ||
                        normalized.contains("add") || normalized.contains("حفظ") ||
                        normalized.contains("save")) {
                        if (entered.isEmpty()) {
                            Toast.makeText(this, "أدخل نصاً أولاً لإضافته إلى بيانات النموذج.", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        savedItems.add(entered);
                        persistSavedItems();
                        for (android.widget.EditText field : inputFields) field.setText("");
                        for (CheckBox checkBox : checkBoxes) checkBox.setChecked(false);
                        renderLocalItems("");
                        Toast.makeText(this, "أُضيف العنصر إلى بيانات التطبيق المستقل.", Toast.LENGTH_SHORT).show();
                    } else if (normalized.contains("بحث") || normalized.contains("search")) {
                        renderLocalItems(entered);
                        Toast.makeText(this, "اكتمل البحث في البيانات المحلية.", Toast.LENGTH_SHORT).show();
                    } else {
                        String message = entered.isEmpty()
                            ? "نموذج مستقل: تم تفعيل العنصر «" + label + "». وظيفته الأصلية غير مؤكدة."
                            : "نموذج مستقل — " + label + ": " + entered;
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                    }
                }
                private void renderLocalItems(String query) {
                    if (localItems == null) return;
                    localItems.removeAllViews();
                    int shown = 0;
                    for (int itemIndex = 0; itemIndex < savedItems.size(); itemIndex++) {
                        String value = savedItems.get(itemIndex);
                        if (!query.isEmpty() && !value.toLowerCase(java.util.Locale.ROOT)
                            .contains(query.toLowerCase(java.util.Locale.ROOT))) continue;
                        LinearLayout row = new LinearLayout(this);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        TextView itemText = new TextView(this);
                        itemText.setText(value);
                        itemText.setTextColor(Color.WHITE);
                        itemText.setPadding(0, 8, 8, 8);
                        row.addView(itemText, new LinearLayout.LayoutParams(0, -2, 1f));
                        final int selectedIndex = itemIndex;
                        Button edit = new Button(this);
                        edit.setText("تعديل");
                        edit.setOnClickListener(v -> showEditDialog(selectedIndex, query));
                        row.addView(edit);
                        Button remove = new Button(this);
                        remove.setText("حذف");
                        remove.setOnClickListener(v -> {
                            if (selectedIndex < savedItems.size()) {
                                savedItems.remove(selectedIndex);
                                persistSavedItems();
                                renderLocalItems(query);
                            }
                        });
                        row.addView(remove);
                        localItems.addView(row);
                        shown++;
                    }
                    if (shown == 0) {
                        TextView empty = new TextView(this);
                        empty.setText(query.isEmpty() ? "لا توجد عناصر محفوظة بعد." : "لا توجد نتائج مطابقة.");
                        empty.setTextColor(Color.LTGRAY);
                        localItems.addView(empty);
                    }
                }
                private void showEditDialog(int itemIndex, String query) {
                    if (itemIndex < 0 || itemIndex >= savedItems.size()) return;
                    android.widget.EditText editor = new android.widget.EditText(this);
                    editor.setSingleLine(true);
                    editor.setText(savedItems.get(itemIndex));
                    new android.app.AlertDialog.Builder(this)
                        .setTitle("تعديل العنصر")
                        .setView(editor)
                        .setPositiveButton("حفظ", (dialog, which) -> {
                            String updated = editor.getText().toString().trim();
                            if (updated.isEmpty()) {
                                Toast.makeText(this, "لا يمكن حفظ عنصر فارغ.", Toast.LENGTH_SHORT).show();
                                return;
                            }
                            if (itemIndex < savedItems.size()) {
                                savedItems.set(itemIndex, updated);
                                persistSavedItems();
                                renderLocalItems(query);
                            }
                        })
                        .setNegativeButton("إلغاء", null)
                        .show();
                }
                private void persistSavedItems() {
                    StringBuilder serialized = new StringBuilder();
                    for (String item : savedItems) {
                        if (serialized.length() > 0) serialized.append((char) 10);
                        serialized.append(item.replace(String.valueOf((char) 10), " "));
                    }
                    getSharedPreferences("amgai_prototype_data", MODE_PRIVATE).edit()
                        .putString("items", serialized.toString()).apply();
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
